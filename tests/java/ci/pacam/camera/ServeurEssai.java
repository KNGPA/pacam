package ci.pacam.camera;

import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/** Fait tourner le serveur de l'app Android sur PC, avec un flux H.264 enregistré (720p, 30 i/s, avec AUD). */
public class ServeurEssai {
    static Server server;
    static volatile Server.Client live;
    static int congestions, keyframes;

    public static void main(String[] a) throws Exception {
        byte[] f = Files.readAllBytes(Paths.get(a[0]));
        List<byte[]> aus = new ArrayList<>();
        int last = -1;
        for (int i = 0; i + 5 <= f.length; i++)
            if (f[i] == 0 && f[i + 1] == 0 && f[i + 2] == 0 && f[i + 3] == 1 && f[i + 4] == 9) {
                if (last >= 0) aus.add(java.util.Arrays.copyOfRange(f, last, i));
                last = i;
            }
        aus.add(java.util.Arrays.copyOfRange(f, last, f.length));
        server = new Server(new Server.Listener() {
            public boolean isApproved(String id) { return false; }
            public void askApproval(final Server.Client c) {
                System.out.println("accord demandé pour " + c.name + " câble=" + c.cable);
                new Thread() { public void run() { try { sleep(2000); } catch (Exception e) { } c.accept(); } }.start();
            }
            public void onReady(Server.Client c) { System.out.println("prêt câble=" + c.cable); live = c;
                c.send(new Packet(Packet.FORMAT, false, 0, "{\"codec\":\"h264\",\"width\":1280,\"height\":720,\"fps\":30,\"rotation\":0,\"audioRate\":48000,\"audioChannels\":1}".getBytes())); }
            public void onGone(Server.Client c) { System.out.println("parti"); live = null; }
            public void onCommand(JSONObject o) { System.out.println("commande " + o); }
            public void onKeyframeWanted() { keyframes++; }
            public void onCongestion() { congestions++; }
            public void onServerError(String m) { System.out.println("erreur " + m); }
        }, "Serveur Android");
        server.start();
        int pad = a.length > 1 ? Integer.parseInt(a[1]) : 0; // remplissage pour saturer la liaison
        for (long n = 0, t0 = System.nanoTime(); ; n++) {
            byte[] au = aus.get((int) (n % aus.size()));
            byte[] b = java.util.Arrays.copyOf(au, au.length + pad);
            server.send(new Packet(Packet.VIDEO, n % aus.size() == 0, n * 33333, b));
            if (n % 150 == 149) System.out.println("images " + (n + 1) + " saturations " + congestions + " clés " + keyframes);
            long w = t0 + (n + 1) * 33333333L - System.nanoTime();
            if (w > 0) Thread.sleep(w / 1000000, (int) (w % 1000000));
        }
    }
}
