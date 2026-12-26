package ci.pacam.camera;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.HashSet;
import java.util.Set;

/** Réglages gardés sur le téléphone. */
final class Settings {
    private final SharedPreferences p;
    String cameraId;
    int height, fps, mbps;
    String codec;
    boolean mic, background;

    Settings(Context c) {
        p = c.getSharedPreferences("pacam", Context.MODE_PRIVATE);
        cameraId = p.getString("camera", "");
        height = p.getInt("height", 1080);
        fps = p.getInt("fps", 30);
        mbps = p.getInt("mbps", 0);
        codec = p.getString("codec", "h264");
        mic = p.getBoolean("mic", true);
        background = p.getBoolean("background", true);
    }

    void save() {
        p.edit().putString("camera", cameraId).putInt("height", height).putInt("fps", fps)
                .putInt("mbps", mbps).putString("codec", codec).putBoolean("mic", mic)
                .putBoolean("background", background).apply();
    }

    boolean isApproved(String id) {
        return id.length() >= 16 && p.getStringSet("pcs", new HashSet<String>()).contains(id);
    }

    void approve(String id) {
        Set<String> s = new HashSet<String>(p.getStringSet("pcs", new HashSet<String>()));
        s.add(id);
        p.edit().putStringSet("pcs", s).apply();
    }

    void forgetPcs() {
        p.edit().remove("pcs").apply();
    }

    /** Débit en bits par seconde ; automatique selon l'image si l'utilisateur n'a rien choisi. */
    int bitrate(int h, int f, boolean hevc) {
        if (mbps > 0) return mbps * 1000000;
        double m = h >= 2160 ? 45 : h >= 1440 ? 26 : h >= 1080 ? 16 : 8;
        if (f > 30) m *= 1.5;
        if (hevc) m *= 0.65;
        return (int) (m * 1000000);
    }
}
