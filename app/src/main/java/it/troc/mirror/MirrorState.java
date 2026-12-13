package it.troc.mirror;

import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Display;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Stato centrale: cattura dello schermo, display dell'auto, tablet e comandi touch. */
final class MirrorState {
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final int MAX_SIDE = 1280;
    private static final String START_CHANNEL = "start";
    private static final int START_NOTIFICATION = 2;

    private static Context app;
    private static GlRenderer renderer;
    private static MediaProjection projection;
    private static VirtualDisplay virtualDisplay;
    private static TabletStreamer streamer;
    private static DisplayManager.DisplayListener displayListener;
    private static int vdW, vdH, vdDpi, realW, realH;
    private static final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    private MirrorState() {}

    static synchronized void init(Context c) {
        if (app != null) return;
        app = c.getApplicationContext();
        renderer = new GlRenderer();
        renderer.setFill(prefs().getBoolean("fill", false));
        showIdleMessage();
    }

    static SharedPreferences prefs() {
        return app.getSharedPreferences("settings", Context.MODE_PRIVATE);
    }

    static synchronized boolean isRunning() { return projection != null; }

    static void addListener(Runnable r) { listeners.add(r); }

    static void removeListener(Runnable r) { listeners.remove(r); }

    private static void notifyChanged() {
        for (Runnable r : listeners) MAIN.post(r);
    }

    // ------------------------------------------------------------ cattura

    static synchronized void startProjection(MediaProjection mp) {
        stopInternal(false);
        projection = mp;
        mp.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                synchronized (MirrorState.class) {
                    if (projection == mp) {
                        projection = null;
                        stopInternal(true);
                    }
                }
            }
        }, MAIN);

        computeSize();
        renderer.setContentSize(vdW, vdH);
        virtualDisplay = mp.createVirtualDisplay("TRocMirror", vdW, vdH, vdDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                renderer.getInputSurface(), null, MAIN);
        renderer.setLive(true);

        DisplayManager dm = app.getSystemService(DisplayManager.class);
        displayListener = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int id) {}
            @Override public void onDisplayRemoved(int id) {}
            @Override public void onDisplayChanged(int id) {
                if (id == Display.DEFAULT_DISPLAY) onRotation();
            }
        };
        dm.registerDisplayListener(displayListener, MAIN);

        if (isTabletEnabled()) startTablet();
        app.getSystemService(NotificationManager.class).cancel(START_NOTIFICATION);
        notifyChanged();
    }

    static synchronized void stopProjection() {
        stopInternal(true);
    }

    private static void stopInternal(boolean notify) {
        if (displayListener != null) {
            app.getSystemService(DisplayManager.class).unregisterDisplayListener(displayListener);
            displayListener = null;
        }
        stopTablet();
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (projection != null) {
            MediaProjection p = projection;
            projection = null;
            p.stop();
        }
        renderer.setLive(false);
        showIdleMessage();
        if (notify) notifyChanged();
    }

    /** Il telefono è stato ruotato: adegua le dimensioni della cattura. */
    private static synchronized void onRotation() {
        if (projection == null || virtualDisplay == null) return;
        int oldW = vdW, oldH = vdH;
        computeSize();
        if (oldW == vdW && oldH == vdH) return;
        renderer.setContentSize(vdW, vdH);
        virtualDisplay.resize(vdW, vdH, vdDpi);
        if (streamer != null) streamer.setSize(vdW, vdH);
    }

    private static void computeSize() {
        Display d = app.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        Point p = new Point();
        d.getRealSize(p);
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        realW = p.x;
        realH = p.y;
        float k = Math.min(1f, MAX_SIDE / (float) Math.max(p.x, p.y));
        vdW = even(p.x * k);
        vdH = even(p.y * k);
        vdDpi = Math.max(72, Math.round(m.densityDpi * k));
    }

    private static int even(float v) {
        int i = Math.round(v);
        return Math.max(2, i - (i % 2));
    }

    private static void showIdleMessage() {
        renderer.setMessage("T-Roc Mirror",
                "Premi ▶ qui sul display,",
                "poi sul telefono scegli \"Schermo intero\" e \"Avvia\".");
    }

    // ------------------------------------------------------------ display dell'auto

    static void attachCarSurface(android.view.Surface s, int w, int h) {
        renderer.setCarOutput(s, w, h);
    }

    static void detachCarSurface() {
        renderer.setCarOutput(null, 0, 0);
    }

    static boolean isFill() { return prefs().getBoolean("fill", false); }

    static boolean toggleFill() {
        boolean f = !isFill();
        prefs().edit().putBoolean("fill", f).apply();
        renderer.setFill(f);
        notifyChanged();
        return f;
    }

    /** Apre l'app sul telefono per chiedere il permesso di cattura (richiesto da Android). */
    static void requestStartFromCar() {
        Intent i = new Intent(app, MainActivity.class)
                .putExtra(MainActivity.EXTRA_AUTOSTART, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            app.startActivity(i);
        } catch (RuntimeException ignored) {
            // Android può impedire l'apertura dallo sfondo: c'è la notifica qui sotto.
        }
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                START_CHANNEL, "Avvio mirroring", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent pi = PendingIntent.getActivity(app, 1, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(app, START_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_menu_view)
                .setContentTitle("T-Roc Mirror")
                .setContentText("Tocca qui per avviare il mirroring")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(START_NOTIFICATION, n);
        } catch (SecurityException ignored) {
            // Notifiche non consentite.
        }
    }

    // ------------------------------------------------------------ comandi touch

    /** @return null se tutto ok, altrimenti un messaggio da mostrare in auto. */
    static synchronized String tap(float carX, float carY) {
        if (projection == null) return "Mirroring non attivo: premi ▶";
        TouchService ts = TouchService.instance;
        if (ts == null) return "Attiva \"Comandi touch\" nell'app sul telefono";
        float[] uv = renderer.carToContent(carX, carY);
        if (uv == null) return null;
        ts.tap(uv[0] * realW, uv[1] * realH);
        return null;
    }

    /** Trascinamento sul display auto: distanceX/Y come nei gesti Android (vecchia - nuova). */
    static synchronized String scroll(float distanceX, float distanceY) {
        if (projection == null) return null;
        TouchService ts = TouchService.instance;
        if (ts == null) return "Attiva \"Comandi touch\" nell'app sul telefono";
        float[] size = renderer.contentSizeOnCar();
        if (size[0] <= 0 || size[1] <= 0) return null;
        float dx = -distanceX / size[0] * realW;
        float dy = -distanceY / size[1] * realH;
        float sx = realW / 2f, sy = realH / 2f;
        float ex = clamp(sx + dx, 1, realW - 1);
        float ey = clamp(sy + dy, 1, realH - 1);
        ts.swipe(sx, sy, ex, ey);
        return null;
    }

    static String globalAction(int action) {
        TouchService ts = TouchService.instance;
        if (ts == null) return "Attiva \"Comandi touch\" nell'app sul telefono";
        ts.performGlobalAction(action);
        return null;
    }

    static String back() { return globalAction(AccessibilityService.GLOBAL_ACTION_BACK); }

    static String home() { return globalAction(AccessibilityService.GLOBAL_ACTION_HOME); }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    // ------------------------------------------------------------ tablet

    static boolean isTabletEnabled() { return prefs().getBoolean("tablet", false); }

    static synchronized void setTabletEnabled(boolean on) {
        prefs().edit().putBoolean("tablet", on).apply();
        if (projection == null) return;
        if (on) startTablet(); else stopTablet();
    }

    private static void startTablet() {
        if (streamer != null) return;
        streamer = new TabletStreamer(app, renderer, vdW, vdH);
        streamer.start();
    }

    private static void stopTablet() {
        if (streamer == null) return;
        streamer.stop();
        streamer = null;
    }
}
