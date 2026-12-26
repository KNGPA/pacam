package ci.pacam.camera;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

/** Micro du téléphone, en PCM 48 kHz mono. */
final class Mic {
    static final int RATE = 48000;
    private final Server server;
    private volatile Thread thread;

    Mic(Server s) {
        server = s;
    }

    synchronized void start() {
        if (thread != null) return;
        thread = new Thread("pacam-micro") {
            @Override public void run() {
                record(this);
            }
        };
        thread.start();
    }

    synchronized void stop() {
        Thread t = thread;
        thread = null;
        if (t != null) {
            try {
                t.join(1000);
            } catch (InterruptedException ignored) {
            }
        }
    }

    private void record(Thread me) {
        int min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord r = null;
        try {
            r = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER, RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(min, 9600) * 2);
            if (r.getState() != AudioRecord.STATE_INITIALIZED) return;
            r.startRecording();
            byte[] buf = new byte[RATE / 50 * 2]; // 20 ms
            long next = -1;
            while (thread == me) {
                int off = 0;
                while (off < buf.length) {
                    int n = r.read(buf, off, buf.length - off);
                    if (n <= 0) return;
                    off += n;
                }
                long start = System.nanoTime() / 1000 - 20000;
                // Horodatage régulier, recalé seulement s'il dérive.
                if (next < 0 || Math.abs(start - next) > 60000) next = start;
                server.send(new Packet(Packet.AUDIO, false, next, buf));
                next += 20000;
            }
        } catch (RuntimeException ignored) {
            // Micro occupé ou refusé : l'image continue sans le son.
        } finally {
            if (r != null) r.release();
        }
    }
}
