package ci.pacam.camera;

import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.util.Range;
import android.util.Size;
import android.util.SizeF;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/** Une caméra du téléphone et ce qu'elle sait faire. */
final class Lens {
    static final int[] HEIGHTS = {720, 1080, 1440, 2160};
    static final int[] FPS = {24, 25, 30, 50, 60};

    String id, label;
    boolean front, torch;
    int sensorOrientation;
    Rect active;
    float zoomMin = 1, zoomMax = 1;
    boolean zoomRatio;
    boolean autofocus;
    int maxAfRegions, maxAeRegions;
    Range<Integer> exposure;
    float exposureStep;
    CameraCharacteristics chars;
    private StreamConfigurationMap map;

    @SuppressWarnings("unchecked")
    static <T> T hidden(CameraCharacteristics c, String field) {
        try { // clés apparues avec Android 11
            Object k = CameraCharacteristics.class.getField(field).get(null);
            return (T) c.get((CameraCharacteristics.Key<T>) k);
        } catch (Exception e) {
            return null;
        }
    }

    static List<Lens> all(CameraManager m) {
        List<Lens> out = new ArrayList<Lens>();
        int backs = 0, fronts = 0;
        try {
            for (String id : m.getCameraIdList()) {
                try {
                    Lens l = new Lens();
                    CameraCharacteristics c = m.getCameraCharacteristics(id);
                    l.id = id;
                    l.chars = c;
                    l.map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                    l.active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                    if (l.map == null || l.active == null || l.heights().isEmpty()) continue;
                    Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                    l.front = facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT;
                    Integer so = c.get(CameraCharacteristics.SENSOR_ORIENTATION);
                    l.sensorOrientation = so == null ? 0 : so;
                    l.torch = Boolean.TRUE.equals(c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
                    Range<Float> zr = hidden(c, "CONTROL_ZOOM_RATIO_RANGE");
                    if (zr != null) {
                        l.zoomRatio = true;
                        l.zoomMin = zr.getLower();
                        l.zoomMax = zr.getUpper();
                    } else {
                        Float z = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
                        if (z != null) l.zoomMax = z;
                    }
                    l.zoomMax = Math.min(l.zoomMax, 10);
                    int[] af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
                    if (af != null) for (int a : af)
                        if (a == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO) l.autofocus = true;
                    Integer n = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF);
                    l.maxAfRegions = n == null ? 0 : n;
                    n = c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE);
                    l.maxAeRegions = n == null ? 0 : n;
                    l.exposure = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
                    android.util.Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
                    l.exposureStep = step == null ? 0 : step.floatValue();
                    int num = l.front ? ++fronts : ++backs;
                    l.label = (l.front ? "Avant" : "Arrière") + (num > 1 ? " " + num : "") + l.kind();
                    out.add(l);
                } catch (RuntimeException ignored) {
                    // caméra annoncée mais inutilisable
                }
            }
        } catch (CameraAccessException ignored) {
        }
        return out;
    }

    private String kind() {
        float[] f = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        SizeF s = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        if (front || f == null || f.length == 0 || s == null || s.getWidth() <= 0) return "";
        float eq = f[0] * 36 / s.getWidth();
        return eq < 20 ? " (ultra grand-angle)" : eq > 45 ? " (téléobjectif)" : "";
    }

    static Size size(int h) {
        return new Size(h * 16 / 9, h);
    }

    private boolean has(Size s) {
        Size[] all = map.getOutputSizes(MediaCodec.class);
        if (all != null) for (Size x : all) if (x.equals(s)) return true;
        return false;
    }

    List<Integer> heights() {
        List<Integer> out = new ArrayList<Integer>();
        for (int h : HEIGHTS) if (has(size(h))) out.add(h);
        return out;
    }

    /** Résolution disponible la plus proche, sans dépasser la demande si possible. */
    int nearestHeight(int want) {
        int best = 0;
        for (int h : heights()) if (h <= want || best == 0) best = h;
        return best;
    }

    List<Integer> rates(int h) {
        long min = map.getOutputMinFrameDuration(MediaCodec.class, size(h));
        TreeSet<Integer> set = new TreeSet<Integer>();
        Range<Integer>[] rs = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (rs != null) for (Range<Integer> r : rs)
            for (int f : FPS)
                if (r.getUpper() == f && (min <= 0 || 1000000000L / f >= min - 200000)) set.add(f);
        if (set.isEmpty()) set.add(30);
        return new ArrayList<Integer>(set);
    }

    int nearestRate(int h, int want) {
        int best = 0;
        for (int f : rates(h)) if (f <= want || best == 0) best = f;
        return best;
    }

    Range<Integer> range(int fps) {
        Range<Integer> best = null;
        Range<Integer>[] rs = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (rs != null) for (Range<Integer> r : rs)
            if (r.getUpper() == fps && (best == null || r.getLower() > best.getLower())) best = r;
        return best;
    }

    /** Taille d'aperçu : 16/9, 1080p au plus. */
    Size previewSize(int streamHeight) {
        Size s = size(Math.min(streamHeight, 1080));
        Size[] all = map.getOutputSizes(android.view.SurfaceHolder.class);
        if (all != null) {
            for (Size x : all) if (x.equals(s)) return s;
            for (Size x : all) if (x.equals(size(720))) return x;
        }
        return s;
    }
}
