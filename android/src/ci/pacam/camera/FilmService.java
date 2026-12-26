package ci.pacam.camera;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Garde PACAM en marche en arrière-plan, avec une notification toujours visible.
 * La caméra elle-même reste gérée par MainActivity.
 */
public final class FilmService extends Service {
    static final String STOP = "ci.pacam.camera.ARRETER";
    private static final String CHANNEL = "film";
    private static final int ID = 1;

    private PowerManager.WakeLock cpu;
    private WifiManager.WifiLock wifi;

    /** À appeler quand l'app est à l'écran, puis à chaque changement d'état. */
    static void show(Context c, String text, boolean filming) {
        try {
            c.startService(new Intent(c, FilmService.class).putExtra("text", text).putExtra("filming", filming));
        } catch (RuntimeException ignored) {
            // Android refuse le démarrage depuis l'arrière-plan : la notification déjà affichée reste.
        }
    }

    static void hide(Context c) {
        c.stopService(new Intent(c, FilmService.class));
    }

    @Override public IBinder onBind(Intent i) {
        return null;
    }

    @Override public int onStartCommand(Intent i, int flags, int startId) {
        if (i != null && STOP.equals(i.getAction())) {
            MainActivity.stopFromNotification();
            stopSelf();
            return START_NOT_STICKY;
        }
        String text = i == null ? null : i.getStringExtra("text");
        boolean filming = i != null && i.getBooleanExtra("filming", false);
        try {
            foreground(notification(text == null ? "PACAM est ouvert" : text));
        } catch (RuntimeException e) {
            stopSelf();
            return START_NOT_STICKY;
        }
        hold(filming);
        return START_NOT_STICKY;
    }

    @Override public void onDestroy() {
        hold(false);
        super.onDestroy();
    }

    /** Empêche le téléphone et son Wi-Fi de s'endormir pendant que PACAM filme. */
    private void hold(boolean on) {
        if (on && cpu == null) {
            cpu = ((PowerManager) getSystemService(POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pacam:film");
            cpu.acquire();
            wifi = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "pacam:film");
            wifi.acquire();
        } else if (!on && cpu != null) {
            cpu.release();
            wifi.release();
            cpu = null;
            wifi = null;
        }
    }

    // Les fonctions apparues après Android 6 sont appelées par leur nom (voir outils/construire-android.sh).

    private Notification notification(String text) {
        NotificationManager m = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        Notification.Builder b;
        try {
            Class<?> k = Class.forName("android.app.NotificationChannel");
            Object channel = k.getConstructor(String.class, CharSequence.class, int.class)
                    .newInstance(CHANNEL, "Caméra active", 2 /* discret : sans son */);
            NotificationManager.class.getMethod("createNotificationChannel", k).invoke(m, channel);
            b = Notification.Builder.class.getConstructor(Context.class, String.class).newInstance(this, CHANNEL);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | 0x04000000; // immuable
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), flags);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, FilmService.class).setAction(STOP), flags);
        b.setSmallIcon(R.drawable.ic_notif).setColor(0xFFFFB000).setContentTitle("PACAM : caméra active")
                .setContentText(text).setContentIntent(open).setOngoing(true).setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE).setVisibility(Notification.VISIBILITY_PUBLIC)
                .addAction(new Notification.Action.Builder(null, "Arrêter", stop).build());
        if (Build.VERSION.SDK_INT >= 31) {
            try { // affichage immédiat, sans les 10 s de délai d'Android 12
                Notification.Builder.class.getMethod("setForegroundServiceBehavior", int.class).invoke(b, 1);
            } catch (Exception ignored) {
            }
        }
        return b.build();
    }

    private int shownType = -1;

    private void foreground(Notification n) {
        int type = 64; // caméra
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) type |= 128; // micro
        if (type == shownType) { // déjà au premier plan : on change seulement le texte
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(ID, n);
            return;
        }
        if (Build.VERSION.SDK_INT < 30) { // types caméra et micro : Android 11
            startForeground(ID, n);
        } else {
            try {
                Service.class.getMethod("startForeground", int.class, Notification.class, int.class).invoke(this, ID, n, type);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        shownType = type;
    }
}
