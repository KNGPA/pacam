package ci.pacam.camera;

import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.MeteringRectangle;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Caméra + encodeur vidéo. Tout ce qui touche à la caméra passe par un seul fil. */
final class Engine {
    interface Listener {
        void onEngineError(String message);
    }

    /** Ce qu'il faut ouvrir ; ne change plus une fois créé. */
    static final class Plan {
        Lens lens;
        int height, fps, bitrate;
        boolean hevc, stream;
        Surface preview;
    }

    private final CameraManager manager;
    private final Server server;
    private final Listener listener;
    private final HandlerThread thread = new HandlerThread("pacam-camera");
    private final Handler h;

    // Réglages à chaud, écrits par l'interface, lus par le fil caméra
    private volatile float zoom = 1;
    private volatile int exposure;
    private volatile boolean torch, aeLock, afLocked;
    private volatile float focusX = -1, focusY = -1;
    volatile int rotation;

    // Numéro de la dernière demande : les rappels de la caméra ne doivent jamais être effacés de la file.
    private final AtomicInteger order = new AtomicInteger();
    private int epoch;
    private Plan plan;
    private CameraDevice device;
    private CameraCaptureSession session;
    private CaptureRequest.Builder request;
    private Encoder encoder;
    private int retries;

    Engine(CameraManager m, Server s, Listener l) {
        manager = m;
        server = s;
        listener = l;
        thread.start();
        h = new Handler(thread.getLooper());
    }

    void start(final Plan p) {
        final int n = order.incrementAndGet();
        h.post(new Runnable() {
            @Override public void run() {
                if (n != order.get()) return; // une demande plus récente arrive
                retries = 0;
                open(p);
            }
        });
    }

    void stop() {
        order.incrementAndGet();
        final Object done = new Object();
        final boolean[] ok = {false};
        h.post(new Runnable() {
            @Override public void run() {
                close();
                synchronized (done) {
                    ok[0] = true;
                    done.notifyAll();
                }
            }
        });
        synchronized (done) {
            try {
                long end = SystemClock.uptimeMillis() + 2000;
                while (!ok[0] && SystemClock.uptimeMillis() < end) done.wait(200);
            } catch (InterruptedException ignored) {
            }
        }
    }

    void quit() {
        thread.quitSafely();
    }

    private void close() {
        epoch++;
        if (session != null) {
            try {
                session.close();
            } catch (RuntimeException ignored) {
            }
            session = null;
        }
        if (device != null) {
            device.close();
            device = null;
        }
        if (encoder != null) {
            encoder.stop();
            encoder = null;
        }
        request = null;
    }

    private void retry(final int e, final String why) {
        if (e != epoch) return;
        final Plan p = plan;
        final int n = order.get();
        close();
        if (retries++ < 4) {
            h.postDelayed(new Runnable() {
                @Override public void run() {
                    if (n == order.get()) open(p);
                }
            }, 400 * retries);
        } else {
            listener.onEngineError(why);
        }
    }

    private void open(Plan p) {
        close();
        plan = p;
        final int e = epoch;
        // Sans aperçu, la caméra ne tourne que si OBS regarde (arrière-plan).
        if (p.preview == null ? !p.stream : !p.preview.isValid()) return;
        try {
            if (p.stream) encoder = new Encoder(p);
        } catch (Exception x) {
            listener.onEngineError("Ce téléphone ne peut pas encoder en " + p.height + "p à " + p.fps
                    + " images/s. Choisis une qualité plus basse.");
            if (p.preview == null) return;
            // l'aperçu reste utilisable
        }
        try {
            manager.openCamera(p.lens.id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    if (e != epoch) {
                        d.close();
                        return;
                    }
                    device = d;
                    configure(e);
                }

                @Override public void onDisconnected(CameraDevice d) {
                    d.close();
                    retry(e, "La caméra est utilisée par une autre app.");
                }

                @Override public void onError(CameraDevice d, int code) {
                    d.close();
                    retry(e, "La caméra ne répond pas (erreur " + code + ").");
                }
            }, h);
        } catch (CameraAccessException x) {
            retry(e, "La caméra est utilisée par une autre app.");
        } catch (SecurityException x) {
            listener.onEngineError("Autorise PACAM à utiliser la caméra.");
        } catch (RuntimeException x) {
            retry(e, "Caméra impossible à ouvrir.");
        }
    }

    private void configure(final int e) {
        try {
            List<Surface> out = new ArrayList<Surface>();
            if (plan.preview != null) out.add(plan.preview);
            request = device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
            if (plan.preview != null) request.addTarget(plan.preview);
            if (encoder != null) {
                out.add(encoder.input);
                request.addTarget(encoder.input);
            }
            device.createCaptureSession(out, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    if (e != epoch) return;
                    session = s;
                    retries = 0;
                    apply();
                }

                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    if (e != epoch) return;
                    close();
                    listener.onEngineError("Cette caméra n'accepte pas ce réglage. Choisis une qualité plus basse.");
                }
            }, h);
        } catch (CameraAccessException x) {
            retry(e, "La caméra ne répond pas.");
        } catch (RuntimeException x) {
            retry(e, "La caméra ne répond pas.");
        }
    }

    // ------------------------------------------------------- Réglages à chaud

    void set(float zoom, int exposure, boolean torch, boolean aeLock) {
        this.zoom = zoom;
        this.exposure = exposure;
        this.torch = torch;
        this.aeLock = aeLock;
        postApply();
    }

    /** Fait le point à cet endroit de l'image du capteur (0 à 1), et y reste. */
    void focusAt(float x, float y) {
        focusX = x;
        focusY = y;
        afLocked = true;
        h.post(new Runnable() {
            @Override public void run() {
                trigger();
            }
        });
    }

    void autofocus() {
        afLocked = false;
        focusX = -1;
        postApply();
    }

    boolean focusLocked() {
        return afLocked;
    }

    private void postApply() {
        h.post(new Runnable() {
            @Override public void run() {
                apply();
            }
        });
    }

    private void fill() {
        Lens l = plan.lens;
        request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
        Range<Integer> r = l.range(plan.fps);
        if (r != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, r);
        boolean region = afLocked && focusX >= 0;
        if (l.autofocus)
            request.set(CaptureRequest.CONTROL_AF_MODE, region ? CaptureRequest.CONTROL_AF_MODE_AUTO
                    : CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO);
        Rect crop = new Rect(l.active);
        float z = Math.max(l.zoomMin, Math.min(l.zoomMax, zoom));
        if (l.zoomRatio) {
            setHidden("CONTROL_ZOOM_RATIO", z);
        } else {
            int w = (int) (l.active.width() / z), hh = (int) (l.active.height() / z);
            int cx = (l.active.width() - w) / 2, cy = (l.active.height() - hh) / 2;
            crop = new Rect(cx, cy, cx + w, cy + hh);
            request.set(CaptureRequest.SCALER_CROP_REGION, crop);
        }
        MeteringRectangle[] m = null;
        if (region) {
            // La vidéo 16/9 est centrée dans le capteur, souvent en 4/3.
            float vw = crop.width(), vh = crop.height();
            if (vw / vh > 16f / 9) vw = vh * 16 / 9;
            else vh = vw * 9 / 16;
            float px = crop.exactCenterX() + (focusX - 0.5f) * vw, py = crop.exactCenterY() + (focusY - 0.5f) * vh;
            int half = (int) (vw * 0.06f);
            Rect a = new Rect((int) px - half, (int) py - half, (int) px + half, (int) py + half);
            if (a.intersect(crop)) m = new MeteringRectangle[]{new MeteringRectangle(a, 1000)};
        }
        MeteringRectangle[] none = {new MeteringRectangle(0, 0, 0, 0, 0)};
        if (l.maxAfRegions > 0) request.set(CaptureRequest.CONTROL_AF_REGIONS, m != null ? m : none);
        if (l.maxAeRegions > 0) request.set(CaptureRequest.CONTROL_AE_REGIONS, m != null ? m : none);
        if (l.exposure != null) request.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
                Math.max(l.exposure.getLower(), Math.min(l.exposure.getUpper(), exposure)));
        request.set(CaptureRequest.CONTROL_AE_LOCK, aeLock);
        request.set(CaptureRequest.CONTROL_AWB_LOCK, aeLock);
        if (l.torch) request.set(CaptureRequest.FLASH_MODE,
                torch ? CaptureRequest.FLASH_MODE_TORCH : CaptureRequest.FLASH_MODE_OFF);
    }

    @SuppressWarnings("unchecked")
    private void setHidden(String field, Object value) {
        try {
            Object k = CaptureRequest.class.getField(field).get(null);
            request.set((CaptureRequest.Key<Object>) k, value);
        } catch (Exception ignored) {
        }
    }

    private void apply() {
        if (session == null || request == null) return;
        try {
            fill();
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
            session.setRepeatingRequest(request.build(), null, h);
        } catch (CameraAccessException ignored) {
        } catch (RuntimeException ignored) {
            // session en train de fermer
        }
    }

    private void trigger() {
        if (session == null || request == null || !plan.lens.autofocus) return;
        apply();
        try {
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START);
            session.capture(request.build(), null, h);
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
        } catch (CameraAccessException ignored) {
        } catch (RuntimeException ignored) {
        }
    }

    // -------------------------------------------------------------- Encodeur

    void requestKeyframe() {
        h.post(new Runnable() {
            @Override public void run() {
                if (encoder != null) encoder.keyframe();
            }
        });
    }

    void congestion() {
        h.post(new Runnable() {
            @Override public void run() {
                if (encoder != null) encoder.slowDown();
            }
        });
    }

    /** Renvoie la description du flux, par exemple après une rotation. */
    void sendFormat() {
        h.post(new Runnable() {
            @Override public void run() {
                if (encoder != null) encoder.sendFormat();
            }
        });
    }

    static boolean canEncode(boolean hevc, int height, int fps) {
        String mime = hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        for (MediaCodecInfo i : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!i.isEncoder()) continue;
            for (String t : i.getSupportedTypes()) {
                if (!t.equalsIgnoreCase(mime)) continue;
                MediaCodecInfo.VideoCapabilities v = i.getCapabilitiesForType(t).getVideoCapabilities();
                Size s = Lens.size(height);
                try {
                    if (v.areSizeAndRateSupported(s.getWidth(), s.getHeight(), fps)) return true;
                } catch (RuntimeException ignored) {
                }
            }
        }
        return false;
    }

    private final class Encoder {
        final Surface input;
        private final MediaCodec codec;
        private final Plan p;
        private final int full;
        private int current;
        private volatile boolean running = true;
        private volatile byte[] config = new byte[0];
        private long offset = Long.MIN_VALUE;
        private final Runnable recover = new Runnable() {
            @Override public void run() {
                // Remonte doucement quand la liaison tient.
                if (current < full) {
                    setBitrate(Math.min(full, current + full / 8));
                    h.postDelayed(this, 5000);
                }
            }
        };

        Encoder(Plan p) throws IOException {
            this.p = p;
            full = current = p.bitrate;
            MediaCodec c = create(true);
            if (c == null) c = create(false);
            if (c == null) throw new IOException("encodeur");
            codec = c;
            input = surface;
            codec.start();
            worker = new Thread("pacam-encodeur") {
                @Override public void run() {
                    drain();
                }
            };
            worker.start();
        }

        private Surface surface;
        private final Thread worker;

        /** Certains appareils refusent les réglages avancés : second essai sans eux. */
        private MediaCodec create(boolean advanced) {
            MediaCodec c = null;
            try {
                String mime = p.hevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
                c = MediaCodec.createEncoderByType(mime);
                Size s = Lens.size(p.height);
                MediaFormat f = MediaFormat.createVideoFormat(mime, s.getWidth(), s.getHeight());
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                f.setInteger(MediaFormat.KEY_BIT_RATE, p.bitrate);
                f.setInteger(MediaFormat.KEY_FRAME_RATE, p.fps);
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2);
                if (advanced) {
                    f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
                    if (!p.hevc) f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                    f.setInteger("priority", 0);
                    f.setInteger("latency", 1);
                    f.setInteger("max-bframes", 0);
                    f.setInteger("color-standard", 1); // BT.709
                    f.setInteger("color-range", 2);    // limité
                    f.setInteger("color-transfer", 3); // SDR
                }
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                surface = c.createInputSurface();
                return c;
            } catch (IOException e) {
                if (c != null) c.release();
                return null;
            } catch (RuntimeException e) {
                if (c != null) c.release();
                return null;
            }
        }

        private void param(String k, int v) {
            try {
                Bundle b = new Bundle();
                b.putInt(k, v);
                codec.setParameters(b);
            } catch (RuntimeException ignored) {
            }
        }

        void keyframe() {
            if (running) param(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
        }

        private void setBitrate(int b) {
            current = b;
            if (running) param(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, b);
        }

        void slowDown() {
            setBitrate(Math.max(full / 5, current * 7 / 10));
            h.removeCallbacks(recover);
            h.postDelayed(recover, 8000);
        }

        void sendFormat() {
            try {
                JSONObject o = new JSONObject();
                Size s = Lens.size(p.height);
                o.put("codec", p.hevc ? "hevc" : "h264").put("width", s.getWidth()).put("height", s.getHeight());
                o.put("fps", p.fps).put("rotation", rotation).put("audioRate", Mic.RATE).put("audioChannels", 1);
                server.send(new Packet(Packet.FORMAT, false, 0, o.toString().getBytes(StandardCharsets.UTF_8)));
            } catch (JSONException ignored) {
            }
        }

        private void takeConfig(MediaFormat f) {
            int n = 0;
            byte[][] parts = new byte[3][];
            for (int i = 0; i < 3; i++) {
                ByteBuffer b = f.containsKey("csd-" + i) ? f.getByteBuffer("csd-" + i) : null;
                parts[i] = new byte[0];
                if (b != null) {
                    b = b.duplicate();
                    parts[i] = new byte[b.remaining()];
                    b.get(parts[i]);
                }
                n += parts[i].length;
            }
            byte[] all = new byte[n];
            int at = 0;
            for (byte[] x : parts) {
                System.arraycopy(x, 0, all, at, x.length);
                at += x.length;
            }
            if (n > 0) config = all;
        }

        private void drain() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try {
                while (running) {
                    int i = codec.dequeueOutputBuffer(info, 20000);
                    if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        takeConfig(codec.getOutputFormat());
                        sendFormat();
                    } else if (i >= 0) {
                        ByteBuffer b = codec.getOutputBuffer(i);
                        if (b != null && info.size > 0) {
                            b.position(info.offset);
                            b.limit(info.offset + info.size);
                            boolean cfg = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                            boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                            byte[] pre = key && !cfg ? config : new byte[0];
                            byte[] data = new byte[pre.length + info.size];
                            System.arraycopy(pre, 0, data, 0, pre.length);
                            b.get(data, pre.length, info.size);
                            if (cfg) config = data;
                            else server.send(new Packet(Packet.VIDEO, key, clock(info.presentationTimeUs), data));
                        }
                        codec.releaseOutputBuffer(i, false);
                    }
                }
            } catch (RuntimeException e) {
                if (running) listener.onEngineError("L'encodeur vidéo s'est arrêté. Choisis une qualité plus basse.");
            } finally {
                running = false;
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                }
                codec.release();
                input.release();
            }
        }

        /** Met l'image sur la même horloge que le micro. */
        private long clock(long pts) {
            if (offset == Long.MIN_VALUE) {
                long now = System.nanoTime() / 1000;
                offset = Math.abs(now - pts) > 1000000 ? now - 50000 - pts : 0;
            }
            return pts + offset;
        }

        void stop() {
            h.removeCallbacks(recover);
            running = false;
            try { // l'encodeur matériel doit être libre avant d'en ouvrir un autre
                worker.join(1000);
            } catch (InterruptedException ignored) {
            }
        }
    }
}
