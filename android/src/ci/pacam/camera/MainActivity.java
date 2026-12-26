package ci.pacam.camera;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONObject;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity implements Server.Listener, Engine.Listener {
    private static final int INK = 0xFFF4F1EA, AMBER = 0xFFFFB000, PANEL = 0xB3101214;

    private Settings settings;
    private Server server;
    private Engine engine;
    private Mic mic;
    private List<Lens> lenses = new ArrayList<Lens>();
    private Lens lens;
    private static MainActivity current;
    /** running : PACAM est en marche ; visible : l'app est à l'écran ; resumed : elle est au premier plan. */
    private boolean running, visible, resumed, permissionAsked, surfaceReady, previewInUse;
    private Server.Client pending;
    private float zoom = 1;
    private int exposure;
    private boolean torch, aeLock, orientationLocked;
    private AlertDialog approval, quality;

    private FrameLayout root;
    private SurfaceView preview;
    private Size previewSize = new Size(16, 9);
    private TextView state, address, message;
    private View controls, black;
    private TextView bLens, bQuality, bMic, bTorch, bExpo, bFocus, bOrient, bBack;
    private TextView zoomText, expoText;
    private SeekBar zoomBar, expoBar;

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            showAddress();
            root.postDelayed(this, 3000);
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { }
        @Override public void onDisplayRemoved(int id) { }
        @Override public void onDisplayChanged(int id) { // aussi pour un demi-tour, que onConfigurationChanged ignore
            updateRotation();
        }
    };

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        current = this;
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            try { // image jusque sous l'encoche
                WindowManager.LayoutParams a = getWindow().getAttributes();
                a.getClass().getField("layoutInDisplayCutoutMode").setInt(a, 1);
                getWindow().setAttributes(a);
            } catch (Exception ignored) {
            }
        }
        settings = new Settings(this);
        String maker = Build.MANUFACTURER, model = Build.MODEL;
        String name = model.toLowerCase(Locale.ROOT).startsWith(maker.toLowerCase(Locale.ROOT)) ? model
                : maker.substring(0, Math.min(1, maker.length())).toUpperCase(Locale.ROOT)
                + maker.substring(Math.min(1, maker.length())) + " " + model;
        server = new Server(this, name);
        engine = new Engine((CameraManager) getSystemService(Context.CAMERA_SERVICE), server, this);
        mic = new Mic(server);
        buildUi();
        ((DisplayManager) getSystemService(Context.DISPLAY_SERVICE)).registerDisplayListener(displayListener, null);
    }

    @Override protected void onDestroy() {
        ((DisplayManager) getSystemService(Context.DISPLAY_SERVICE)).unregisterDisplayListener(displayListener);
        shutdown();
        engine.quit();
        if (current == this) current = null;
        super.onDestroy();
    }

    /** Bouton « Arrêter » de la notification. */
    static void stopFromNotification() {
        MainActivity a = current;
        if (a == null) return;
        a.shutdown();
        a.finishAndRemoveTask();
    }

    /** Arrête la caméra, le micro et la liaison. */
    private void shutdown() {
        if (!running) return;
        running = false;
        FilmService.hide(this);
        if (approval != null) approval.dismiss();
        pending = null;
        server.stop();
        mic.stop();
        engine.stop();
    }

    @Override public void onBackPressed() {
        if (running && settings.background) moveTaskToBack(true);
        else super.onBackPressed();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        updateRotation();
    }

    @Override protected void onPause() {
        // En quittant l'app, l'écran repasse en portrait : l'image envoyée à OBS ne doit pas tourner.
        resumed = false;
        super.onPause();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        root.post(tick);
        if (pending != null) askApproval(pending);
        if (granted(Manifest.permission.CAMERA)) {
            begin();
            if (Build.VERSION.SDK_INT >= 33 && !permissionAsked && !granted("android.permission.POST_NOTIFICATIONS")) {
                permissionAsked = true; // mise à jour depuis une version sans notification
                requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 3);
            }
        } else if (!permissionAsked) {
            permissionAsked = true;
            List<String> p = new ArrayList<String>();
            p.add(Manifest.permission.CAMERA);
            p.add(Manifest.permission.RECORD_AUDIO);
            if (Build.VERSION.SDK_INT >= 33) p.add("android.permission.POST_NOTIFICATIONS");
            requestPermissions(p.toArray(new String[0]), 1);
        } else {
            say("PACAM a besoin de la caméra. Autorise-la dans Paramètres > Applications > PACAM > Autorisations.");
        }
    }

    @Override protected void onStop() {
        visible = false;
        root.removeCallbacks(tick);
        if (!settings.background) shutdown();
        else if (running) restart(); // continue sans aperçu
        super.onStop();
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        if (!visible) return;
        if (granted(Manifest.permission.CAMERA)) begin();
        else say("PACAM a besoin de la caméra. Autorise-la dans Paramètres > Applications > PACAM > Autorisations.");
    }

    private boolean granted(String p) {
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED;
    }

    private void begin() {
        if (lenses.isEmpty()) lenses = Lens.all((CameraManager) getSystemService(Context.CAMERA_SERVICE));
        if (lenses.isEmpty()) {
            say("Aucune caméra utilisable sur ce téléphone.");
            return;
        }
        say(null);
        if (running) { // retour à l'écran : la liaison n'a pas été coupée
            showState();
            restart();
            return;
        }
        running = true;
        lens = null;
        for (Lens l : lenses) if (l.id.equals(settings.cameraId)) lens = l;
        if (lens == null) for (Lens l : lenses) if (lens == null || (lens.front && !l.front)) lens = l;
        server.start();
        resetLensUi();
        showState();
        restart();
    }

    // -------------------------------------------------------- Caméra et envoi

    /** Relance la caméra avec les réglages du moment. */
    private void restart() {
        if (!running || lens == null) return;
        int height = lens.nearestHeight(settings.height);
        if (!visible) {
            refreshButtons();
            open(height, null);
            return;
        }
        Size want = lens.previewSize(height);
        refreshButtons();
        if (!want.equals(previewSize)) {
            previewSize = want;
            preview.getHolder().setFixedSize(want.getWidth(), want.getHeight());
            preview.requestLayout();
            return; // surfaceChanged rappellera restart()
        }
        SurfaceHolder holder = preview.getHolder();
        if (!surfaceReady || holder.getSurface() == null || !holder.getSurface().isValid()
                || !holder.getSurfaceFrame().equals(new android.graphics.Rect(0, 0, want.getWidth(), want.getHeight())))
            return;
        updateRotation();
        open(height, holder.getSurface());
    }

    private void open(int height, android.view.Surface surface) {
        Engine.Plan p = new Engine.Plan();
        p.lens = lens;
        p.height = height;
        p.fps = lens.nearestRate(height, settings.fps);
        p.hevc = "hevc".equals(settings.codec);
        // Repli si le format choisi n'est pas possible à cette qualité
        if (!Engine.canEncode(p.hevc, p.height, p.fps) && Engine.canEncode(!p.hevc, p.height, p.fps)) p.hevc = !p.hevc;
        p.bitrate = settings.bitrate(p.height, p.fps, p.hevc);
        p.stream = server.client() != null;
        p.preview = surface;
        previewInUse = surface != null;
        server.maxQueued = Math.max(8, p.fps * 2 / 5); // 0,4 s de retard au plus
        engine.set(zoom, exposure, torch, aeLock);
        engine.start(p);
        if (p.stream && settings.mic && granted(Manifest.permission.RECORD_AUDIO)) mic.start();
        else mic.stop();
    }

    private void updateRotation() {
        if (lens == null || !resumed) return;
        int d = getWindowManager().getDefaultDisplay().getRotation() * 90;
        int r = lens.front ? (lens.sensorOrientation + d) % 360 : (lens.sensorOrientation - d + 360) % 360;
        if (r != engine.rotation) {
            engine.rotation = r;
            engine.sendFormat();
        }
    }

    // ------------------------------------------------------ Rappels du serveur

    @Override public boolean isApproved(String id) {
        return settings.isApproved(id);
    }

    @Override public void askApproval(final Server.Client c) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (!running) return;
                if (approval != null) approval.dismiss();
                pending = c;
                if (!visible) { // la question sera posée au retour dans l'app
                    FilmService.show(MainActivity.this, "« " + c.name + " » demande l'accès : touche ici pour répondre", false);
                    return;
                }
                wake();
                approval = new AlertDialog.Builder(MainActivity.this)
                        .setTitle("Autoriser cet ordinateur ?")
                        .setMessage("« " + c.name + " » veut utiliser la caméra et le micro de ce téléphone dans OBS.")
                        .setCancelable(false)
                        .setPositiveButton("Autoriser", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                pending = null;
                                settings.approve(c.id);
                                c.accept();
                            }
                        })
                        .setNegativeButton("Refuser", new DialogInterface.OnClickListener() {
                            @Override public void onClick(DialogInterface d, int w) {
                                pending = null;
                                c.refuse();
                            }
                        }).show();
            }
        });
    }

    @Override public void onReady(final Server.Client c) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                showState();
                restart();
            }
        });
    }

    @Override public void onGone(final Server.Client c) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (!running) return;
                if (pending == c) pending = null;
                if (approval != null) approval.dismiss();
                showState();
                restart();
            }
        });
    }

    @Override public void onCommand(final JSONObject o) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                int height = o.optInt("height", settings.height), fps = o.optInt("fps", settings.fps);
                int mbps = o.optInt("mbps", settings.mbps);
                String codec = o.optString("codec", settings.codec);
                if (!"hevc".equals(codec)) codec = "h264";
                boolean change = height != settings.height || fps != settings.fps || mbps != settings.mbps
                        || !codec.equals(settings.codec);
                if (o.has("torch") && o.optBoolean("torch") != torch && lens != null && lens.torch) {
                    torch = o.optBoolean("torch");
                    push();
                }
                if (change) {
                    settings.height = height;
                    settings.fps = fps;
                    settings.mbps = Math.max(0, Math.min(100, mbps));
                    settings.codec = codec;
                    settings.save();
                    restart();
                }
            }
        });
    }

    @Override public void onKeyframeWanted() {
        engine.requestKeyframe();
    }

    @Override public void onCongestion() {
        engine.congestion();
    }

    @Override public void onServerError(final String m) {
        say(m);
    }

    @Override public void onEngineError(final String m) {
        say(m);
    }

    // --------------------------------------------------------------- Interface

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable round(int color, float radius) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radius));
        return g;
    }

    private TextView text(String s, float sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        return t;
    }

    private TextView button(LinearLayout row, String label, View.OnClickListener l) {
        TextView t = text(label, 15, INK);
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(48));
        t.setPadding(dp(16), 0, dp(16), 0);
        t.setBackground(round(0xFF24282C, 10));
        t.setOnClickListener(l);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-2, dp(48));
        p.rightMargin = dp(8);
        row.addView(t, p);
        return t;
    }

    private void lit(TextView t, boolean on) {
        t.setBackground(round(on ? AMBER : 0xFF24282C, 10));
        t.setTextColor(on ? 0xFF17130A : INK);
    }

    private SeekBar slider(LinearLayout parent, String label, TextView value) {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView l = text(label, 14, INK);
        row.addView(l, new LinearLayout.LayoutParams(dp(76), -2));
        SeekBar s = new SeekBar(this);
        s.setContentDescription(label);
        row.addView(s, new LinearLayout.LayoutParams(0, dp(40), 1));
        value.setGravity(Gravity.END);
        row.addView(value, new LinearLayout.LayoutParams(dp(52), -2));
        parent.addView(row);
        return s;
    }

    @SuppressLint("ClickableViewAccessibility")
    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new SurfaceView(this) {
            @Override protected void onMeasure(int ws, int hs) {
                int w = MeasureSpec.getSize(ws), h = MeasureSpec.getSize(hs);
                float r = w >= h ? 16f / 9 : 9f / 16;
                if (w > h * r) w = Math.round(h * r);
                else h = Math.round(w / r);
                setMeasuredDimension(w, h);
            }
        };
        preview.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) {
                surfaceReady = true;
            }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
                restart();
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) {
                surfaceReady = false;
                if (!previewInUse) return; // déjà passée sans aperçu
                engine.stop();
                previewInUse = false;
                if (!visible) restart();
            }
        });
        preview.setOnTouchListener(new View.OnTouchListener() {
            @Override public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_UP)
                    tapFocus(e.getX() / v.getWidth(), e.getY() / v.getHeight());
                return true;
            }
        });
        root.addView(preview, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));

        LinearLayout top = new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(14), dp(8), dp(14), dp(8));
        top.setBackground(round(PANEL, 12));
        LinearLayout lines = new LinearLayout(this);
        lines.setOrientation(LinearLayout.VERTICAL);
        state = text("", 15, INK);
        state.setTypeface(Typeface.DEFAULT_BOLD);
        address = text("", 14, INK);
        lines.addView(state);
        lines.addView(address);
        top.addView(lines);
        FrameLayout.LayoutParams tp = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.START);
        tp.setMargins(dp(12), dp(12), dp(12), 0);
        root.addView(top, tp);

        message = text("", 16, INK);
        message.setBackground(round(0xE6101214, 12));
        message.setPadding(dp(18), dp(14), dp(18), dp(14));
        message.setMaxWidth(dp(420));
        message.setVisibility(View.GONE);
        message.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                say(null);
            }
        });
        FrameLayout.LayoutParams mp = new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER);
        mp.setMargins(dp(20), 0, dp(20), 0);
        root.addView(message, mp);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.VERTICAL);
        bottom.setPadding(dp(12), dp(6), dp(12), dp(10));
        bottom.setBackgroundColor(PANEL);
        zoomText = text("1,0x", 14, INK);
        zoomBar = slider(bottom, "Zoom", zoomText);
        expoText = text("0", 14, INK);
        expoBar = slider(bottom, "Lumière", expoText);
        zoomBar.setMax(1000);
        zoomBar.setOnSeekBarChangeListener(new Bar() {
            @Override void moved(int v) {
                // Échelle logarithmique : même geste, même effet à tout niveau de zoom
                zoom = (float) (lens.zoomMin * Math.pow(lens.zoomMax / lens.zoomMin, v / 1000.0));
                push();
            }
        });
        expoBar.setOnSeekBarChangeListener(new Bar() {
            @Override void moved(int v) {
                exposure = v + lens.exposure.getLower();
                push();
            }
        });
        HorizontalScrollView scroll = new HorizontalScrollView(this);
        scroll.setHorizontalScrollBarEnabled(false);
        LinearLayout row = new LinearLayout(this);
        row.setPadding(0, dp(4), 0, 0);
        bLens = button(row, "Caméra", new View.OnClickListener() {
            @Override public void onClick(View v) {
                pickLens();
            }
        });
        bQuality = button(row, "Qualité", new View.OnClickListener() {
            @Override public void onClick(View v) {
                pickQuality();
            }
        });
        bFocus = button(row, "Net auto", new View.OnClickListener() {
            @Override public void onClick(View v) {
                engine.autofocus();
                refreshButtons();
            }
        });
        bExpo = button(row, "Bloquer la lumière", new View.OnClickListener() {
            @Override public void onClick(View v) {
                aeLock = !aeLock;
                push();
            }
        });
        bMic = button(row, "Micro", new View.OnClickListener() {
            @Override public void onClick(View v) {
                toggleMic();
            }
        });
        bTorch = button(row, "Lampe", new View.OnClickListener() {
            @Override public void onClick(View v) {
                torch = !torch;
                push();
            }
        });
        bOrient = button(row, "Bloquer la rotation", new View.OnClickListener() {
            @Override public void onClick(View v) {
                orientationLocked = !orientationLocked;
                setRequestedOrientation(orientationLocked ? ActivityInfo.SCREEN_ORIENTATION_LOCKED
                        : ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR);
                refreshButtons();
            }
        });
        bBack = button(row, "Arrière-plan", new View.OnClickListener() {
            @Override public void onClick(View v) {
                settings.background = !settings.background;
                settings.save();
                refreshButtons();
                showState();
                say(settings.background ? "PACAM continuera de filmer si tu quittes l'app. Une notification le rappellera."
                        : "PACAM s'arrêtera de filmer dès que tu quittes l'app.");
            }
        });
        button(row, "Écran noir", new View.OnClickListener() {
            @Override public void onClick(View v) {
                sleep();
            }
        });
        button(row, "Oublier les PC", new View.OnClickListener() {
            @Override public void onClick(View v) {
                settings.forgetPcs();
                say("Les ordinateurs autorisés ont été oubliés. PACAM redemandera ton accord.");
            }
        });
        scroll.addView(row);
        bottom.addView(scroll);
        controls = bottom;
        root.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        TextView b = text("PACAM continue de filmer.\nTouche l'écran pour le rallumer.", 15, 0xFF4A4A4A);
        b.setGravity(Gravity.CENTER);
        b.setBackgroundColor(Color.BLACK);
        b.setVisibility(View.GONE);
        b.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                wake();
            }
        });
        black = b;
        root.addView(b, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);
        showState();
        immersive();
    }

    private abstract class Bar implements SeekBar.OnSeekBarChangeListener {
        abstract void moved(int v);

        @Override public void onProgressChanged(SeekBar s, int v, boolean user) {
            if (user && lens != null) moved(v);
        }

        @Override public void onStartTrackingTouch(SeekBar s) { }
        @Override public void onStopTrackingTouch(SeekBar s) { }
    }

    @SuppressWarnings("deprecation")
    private void immersive() {
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    @Override public void onWindowFocusChanged(boolean f) {
        super.onWindowFocusChanged(f);
        if (f) immersive();
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        updateRotation();
    }

    private void sleep() {
        black.setVisibility(View.VISIBLE);
        WindowManager.LayoutParams a = getWindow().getAttributes();
        a.screenBrightness = 0.01f;
        getWindow().setAttributes(a);
    }

    private void wake() {
        black.setVisibility(View.GONE);
        WindowManager.LayoutParams a = getWindow().getAttributes();
        a.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
        getWindow().setAttributes(a);
    }

    private void push() {
        engine.set(zoom, exposure, torch, aeLock);
        refreshButtons();
    }

    private void resetLensUi() {
        zoom = Math.max(lens.zoomMin, Math.min(1, lens.zoomMax));
        exposure = 0;
        aeLock = false;
        if (!lens.torch) torch = false;
        engine.autofocus();
        double range = Math.log(lens.zoomMax / lens.zoomMin);
        zoomBar.setEnabled(range > 0);
        zoomBar.setProgress(range > 0 ? (int) (1000 * Math.log(zoom / lens.zoomMin) / range) : 0);
        boolean e = lens.exposure != null && lens.exposure.getUpper() > lens.exposure.getLower();
        expoBar.setEnabled(e);
        if (e) {
            expoBar.setMax(lens.exposure.getUpper() - lens.exposure.getLower());
            expoBar.setProgress(-lens.exposure.getLower());
        }
    }

    private void refreshButtons() {
        if (lens == null) return;
        int h = lens.nearestHeight(settings.height);
        bLens.setText(lens.label);
        bQuality.setText((h == 2160 ? "4K" : h + "p") + "  " + lens.nearestRate(h, settings.fps) + " i/s");
        lit(bMic, settings.mic);
        bMic.setText(settings.mic ? "Micro activé" : "Micro coupé");
        lit(bTorch, torch);
        bTorch.setVisibility(lens.torch ? View.VISIBLE : View.GONE);
        lit(bExpo, aeLock);
        bFocus.setText(engine.focusLocked() ? "Netteté bloquée" : "Netteté auto");
        lit(bFocus, engine.focusLocked());
        bFocus.setVisibility(lens.autofocus ? View.VISIBLE : View.GONE);
        lit(bOrient, orientationLocked);
        lit(bBack, settings.background);
        zoomText.setText(String.format(Locale.FRANCE, "%.1fx", zoom));
        expoText.setText(String.format(Locale.FRANCE, "%+.1f", exposure * lens.exposureStep));
    }

    private void tapFocus(float u, float v) {
        if (lens == null || !lens.autofocus) return;
        if (lens.front) u = 1 - u; // l'aperçu avant est en miroir
        float x, y;
        switch (engine.rotation) {
            case 90: x = v; y = 1 - u; break;
            case 180: x = 1 - u; y = 1 - v; break;
            case 270: x = 1 - v; y = u; break;
            default: x = u; y = v;
        }
        engine.focusAt(x, y);
        refreshButtons();
    }

    private void pickLens() {
        if (lens == null) return;
        String[] names = new String[lenses.size()];
        int cur = 0;
        for (int i = 0; i < names.length; i++) {
            names[i] = lenses.get(i).label;
            if (lenses.get(i) == lens) cur = i;
        }
        new AlertDialog.Builder(this).setTitle("Caméra")
                .setSingleChoiceItems(names, cur, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        lens = lenses.get(w);
                        settings.cameraId = lens.id;
                        settings.save();
                        resetLensUi();
                        restart();
                        d.dismiss();
                    }
                }).show();
    }

    private void toggleMic() {
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 2);
            return;
        }
        settings.mic = !settings.mic;
        settings.save();
        if (settings.mic && server.client() != null) mic.start();
        else mic.stop();
        refreshButtons();
    }

    private void pickQuality() {
        if (lens == null) return;
        final List<int[]> values = new ArrayList<int[]>();
        List<String> names = new ArrayList<String>();
        int cur = -1, h0 = lens.nearestHeight(settings.height), f0 = lens.nearestRate(h0, settings.fps);
        for (int h : lens.heights())
            for (int f : lens.rates(h)) {
                if (!Engine.canEncode(false, h, f) && !Engine.canEncode(true, h, f)) continue;
                if (h == h0 && f == f0) cur = values.size();
                values.add(new int[]{h, f});
                names.add((h == 2160 ? "4K (2160p)" : h + "p") + "  à  " + f + " images/s");
            }
        boolean hevc = "hevc".equals(settings.codec);
        quality = new AlertDialog.Builder(this)
                .setTitle("Qualité (" + (hevc ? "H.265" : "H.264") + ")")
                .setSingleChoiceItems(names.toArray(new String[0]), cur, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        settings.height = values.get(w)[0];
                        settings.fps = values.get(w)[1];
                        settings.save();
                        restart();
                        d.dismiss();
                    }
                })
                .setNeutralButton(hevc ? "Passer en H.264" : "Passer en H.265", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) {
                        settings.codec = "hevc".equals(settings.codec) ? "h264" : "hevc";
                        settings.save();
                        restart();
                    }
                })
                .setNegativeButton("Fermer", null).show();
    }

    private void say(final String m) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                message.setText(m == null ? "" : m);
                message.setVisibility(m == null ? View.GONE : View.VISIBLE);
            }
        });
    }

    private void showState() {
        Server.Client c = server.client();
        state.setText(c == null ? "PACAM  en attente d'OBS" : "PACAM  filme pour " + c.name + (c.cable ? " (câble)" : ""));
        state.setTextColor(c == null ? INK : AMBER);
        showAddress();
        if (!running) return;
        if (settings.background) FilmService.show(this, c == null ? "En attente d'OBS" : "Filme pour " + c.name, c != null);
        else FilmService.hide(this);
    }

    private void showAddress() {
        List<String> ips = new ArrayList<String>();
        try {
            for (NetworkInterface n : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                String name = n.getName();
                // Les réseaux mobiles ne sont pas joignables par le PC.
                if (!n.isUp() || n.isLoopback() || name.startsWith("rmnet") || name.startsWith("ccmni")
                        || name.startsWith("tun") || name.startsWith("dummy") || name.startsWith("v4-")) continue;
                for (InetAddress a : Collections.list(n.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) ips.add(a.getHostAddress());
            }
        } catch (Exception ignored) {
        }
        StringBuilder b = new StringBuilder();
        for (String s : ips) b.append(b.length() > 0 ? "  ou  " : "Adresse : ").append(s);
        address.setText(b.length() > 0 ? b.toString() : "Pas de Wi-Fi : utilise le câble");
    }
}
