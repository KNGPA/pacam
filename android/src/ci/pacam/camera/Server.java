package ci.pacam.camera;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Iterator;

/** Attend OBS sur le port 5757 et lui envoie l'image et le son. Un seul OBS à la fois. */
final class Server {
    static final int PORT = 5757;
    static final int PROTO = 1;

    interface Listener {
        boolean isApproved(String pcId);
        void askApproval(Client c);
        void onReady(Client c);
        void onGone(Client c);
        void onCommand(JSONObject o);
        void onKeyframeWanted();
        /** La liaison ne suit pas : des images ont été sautées. */
        void onCongestion();
        void onServerError(String message);
    }

    final class Client {
        final Socket socket;
        String id = "", source = "", name = "OBS";
        boolean cable;
        private final ArrayDeque<Packet> queue = new ArrayDeque<Packet>();
        private int videoQueued;
        private boolean waitKey = true;
        private volatile boolean closed;
        volatile boolean ready;

        Client(Socket s) {
            socket = s;
        }

        void send(Packet p) {
            boolean congested = false;
            synchronized (queue) {
                if (closed) return;
                if (p.type == Packet.VIDEO) {
                    if (videoQueued >= maxQueued) {
                        // Trop de retard : on repart d'une image clé au lieu d'accumuler.
                        for (Iterator<Packet> i = queue.iterator(); i.hasNext(); )
                            if (i.next().type == Packet.VIDEO) i.remove();
                        videoQueued = 0;
                        waitKey = true;
                        congested = true;
                    }
                    if (waitKey && !p.key) {
                        p = null;
                    } else {
                        waitKey = false;
                        videoQueued++;
                    }
                } else if (p.type == Packet.AUDIO && queue.size() > 400) {
                    p = null;
                }
                if (p != null) {
                    queue.add(p);
                    queue.notifyAll();
                }
            }
            if (congested) {
                listener.onCongestion();
                listener.onKeyframeWanted();
            }
        }

        void accept() {
            synchronized (Server.this) {
                if (closed || active != this) return;
                ready = true;
            }
            hello("ok");
            listener.onReady(this);
        }

        void refuse() {
            hello("refused");
            closeSoon();
        }

        void hello(String state) {
            try {
                JSONObject o = new JSONObject();
                o.put("app", "PACAM").put("proto", PROTO).put("platform", "android");
                o.put("name", deviceName).put("state", state);
                send(new Packet(Packet.HELLO, false, 0, o.toString().getBytes(StandardCharsets.UTF_8)));
            } catch (JSONException ignored) {
            }
        }

        private void closeSoon() {
            new Thread("pacam-fin") {
                @Override public void run() {
                    try {
                        Thread.sleep(500);
                    } catch (InterruptedException ignored) {
                    }
                    close();
                }
            }.start();
        }

        void close() {
            synchronized (queue) {
                if (closed) return;
                closed = true;
                queue.clear();
                queue.notifyAll();
            }
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            boolean mine;
            synchronized (Server.this) {
                mine = active == this;
                if (mine) active = null;
            }
            if (mine) listener.onGone(this);
        }

        private void writeLoop() {
            try {
                OutputStream out = socket.getOutputStream();
                while (true) {
                    Packet p;
                    synchronized (queue) {
                        while (queue.isEmpty() && !closed) queue.wait();
                        if (closed) return;
                        p = queue.poll();
                        if (p.type == Packet.VIDEO) videoQueued--;
                    }
                    out.write(p.bytes);
                }
            } catch (IOException e) {
                close();
            } catch (InterruptedException e) {
                close();
            }
        }

        private void readLoop() {
            try {
                socket.setTcpNoDelay(true);
                socket.setSoTimeout(5000);
                DataInputStream in = new DataInputStream(socket.getInputStream());
                byte[] h = new byte[16];
                boolean greeted = false;
                while (!closed) {
                    in.readFully(h);
                    int len = (h[4] & 255) << 24 | (h[5] & 255) << 16 | (h[6] & 255) << 8 | (h[7] & 255);
                    if (h[0] != 'P' || h[1] != 'C' || len < 0 || len > 65536) break;
                    byte[] body = new byte[len];
                    in.readFully(body);
                    int type = h[2];
                    if (!greeted) {
                        if (type != Packet.C_HELLO || !greet(json(body))) break;
                        greeted = true;
                    } else if (type == Packet.C_PING) {
                        send(new Packet(Packet.PONG, false, 0, new byte[0]));
                    } else if (type == Packet.C_KEYFRAME && ready) {
                        listener.onKeyframeWanted();
                    } else if (type == Packet.C_COMMAND && ready) {
                        listener.onCommand(json(body));
                    }
                }
            } catch (IOException ignored) {
            } catch (JSONException ignored) {
            }
            close();
        }

        private boolean greet(JSONObject o) {
            if (!"PACAM".equals(o.optString("app"))) return false;
            id = o.optString("id");
            source = o.optString("source");
            name = o.optString("name", "OBS");
            if (name.length() > 40) name = name.substring(0, 40);
            cable = socket.getInetAddress().isLoopbackAddress();
            Thread w = new Thread("pacam-envoi") {
                @Override public void run() {
                    writeLoop();
                }
            };
            w.start();
            Client old;
            synchronized (Server.this) {
                old = active;
                if (old != null && !old.source.equals(source)) {
                    old = null;
                } else {
                    active = this;
                }
            }
            if (active != this) {
                hello("busy");
                closeSoon();
                return true;
            }
            if (old != null) old.close();
            if (cable || listener.isApproved(id)) {
                accept();
            } else {
                hello("waiting");
                listener.askApproval(this);
            }
            return true;
        }
    }

    private static JSONObject json(byte[] b) throws JSONException {
        return new JSONObject(new String(b, StandardCharsets.UTF_8));
    }

    private final Listener listener;
    private final String deviceName;
    private volatile ServerSocket server;
    private volatile Client active;
    volatile int maxQueued = 12;

    Server(Listener l, String deviceName) {
        listener = l;
        this.deviceName = deviceName;
    }

    void start() {
        if (server != null) return;
        final ServerSocket s;
        try {
            s = new ServerSocket();
            s.setReuseAddress(true);
        } catch (IOException e) {
            listener.onServerError("" + e.getMessage());
            return;
        }
        server = s;
        new Thread("pacam-attente") {
            @Override public void run() {
                try {
                    s.bind(new InetSocketAddress(PORT), 4);
                } catch (IOException e) {
                    listener.onServerError("Le port " + PORT + " est occupé. Ferme PACAM et rouvre-le.");
                    return;
                }
                while (server == s) {
                    try {
                        final Client c = new Client(s.accept());
                        new Thread("pacam-reception") {
                            @Override public void run() {
                                c.readLoop();
                            }
                        }.start();
                    } catch (IOException e) {
                        if (s.isClosed()) return;
                    }
                }
            }
        }.start();
    }

    void stop() {
        ServerSocket s = server;
        server = null;
        Client c = active;
        if (c != null) c.close();
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** Le client autorisé, ou null. */
    Client client() {
        Client c = active;
        return c != null && c.ready ? c : null;
    }

    void send(Packet p) {
        Client c = client();
        if (c != null) c.send(p);
    }
}
