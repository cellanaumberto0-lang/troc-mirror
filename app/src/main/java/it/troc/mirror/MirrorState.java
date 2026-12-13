package it.troc.mirror;

import android.accessibilityservice.AccessibilityService;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.graphics.Point;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Stato centrale: cattura dello schermo, display dell'auto, comandi e impostazioni. */
final class MirrorState {
    static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final String START_CHANNEL = "start";
    private static final int START_NOTIFICATION = 2;
    private static final long LONG_PRESS_MS = 800;

    /** Qualità: lato più lungo della cattura in pixel. */
    static final String[] QUALITY_NAMES = {"Fluida", "Bilanciata", "Nitida"};
    private static final int[] QUALITY_SIZES = {960, 1280, 1920};

    private static Context app;
    private static GlRenderer renderer;
    private static MediaProjection projection;
    private static VirtualDisplay virtualDisplay;
    private static DisplayManager.DisplayListener displayListener;
    private static int vdW, vdH, vdDpi, realW, realH;
    private static boolean longPressNext;
    private static final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    private MirrorState() {}

    static synchronized void init(Context c) {
        if (app != null) return;
        app = c.getApplicationContext();
        renderer = new GlRenderer();
        renderer.setFill(isFill());
        renderer.setBlur(isBlur());
        restoreBrightness(); // nel caso l'app si sia chiusa male con la luminosità abbassata
        computeSize();
        updateCrop();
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

    // ================================================================ cattura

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
        updateCrop();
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
                if (id == Display.DEFAULT_DISPLAY) onDisplayChange();
            }
        };
        dm.registerDisplayListener(displayListener, MAIN);

        if (isBatterySaver()) lowerBrightness();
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
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
        if (projection != null) {
            MediaProjection p = projection;
            projection = null;
            p.stop();
        }
        longPressNext = false;
        renderer.resetZoom();
        renderer.setLive(false);
        restoreBrightness();
        showIdleMessage();
        if (notify) notifyChanged();
    }

    /** Telefono ruotato o qualità cambiata: adegua le dimensioni della cattura. */
    private static synchronized void onDisplayChange() {
        if (projection == null || virtualDisplay == null) return;
        int oldW = vdW, oldH = vdH;
        computeSize();
        updateCrop();
        if (oldW == vdW && oldH == vdH) return;
        renderer.setContentSize(vdW, vdH);
        virtualDisplay.resize(vdW, vdH, vdDpi);
        notifyChanged();
    }

    private static Display defaultDisplay() {
        return app.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
    }

    private static void computeSize() {
        Display d = defaultDisplay();
        Point p = new Point();
        d.getRealSize(p);
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        realW = p.x;
        realH = p.y;
        int max = QUALITY_SIZES[getQuality()];
        float k = Math.min(1f, max / (float) Math.max(p.x, p.y));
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

    // ================================================================ impostazioni immagine

    static boolean isFill() { return prefs().getBoolean("fill", false); }

    static void setFill(boolean f) {
        prefs().edit().putBoolean("fill", f).apply();
        renderer.setFill(f);
        notifyChanged();
    }

    static boolean isBlur() { return prefs().getBoolean("blur", true); }

    static void setBlur(boolean b) {
        prefs().edit().putBoolean("blur", b).apply();
        renderer.setBlur(b);
        notifyChanged();
    }

    static boolean isHideBars() { return prefs().getBoolean("hideBars", false); }

    static void setHideBars(boolean b) {
        prefs().edit().putBoolean("hideBars", b).apply();
        updateCrop();
        notifyChanged();
    }

    static int getQuality() {
        int q = prefs().getInt("quality", 1);
        return (q < 0 || q >= QUALITY_SIZES.length) ? 1 : q;
    }

    static void setQuality(int q) {
        prefs().edit().putInt("quality", q).apply();
        synchronized (MirrorState.class) {
            if (projection == null) computeSize();
        }
        onDisplayChange();
        notifyChanged();
    }

    static void cycleQuality() { setQuality((getQuality() + 1) % QUALITY_SIZES.length); }

    /** Calcola quanta parte in alto/basso nascondere (barra di stato e di navigazione). */
    private static synchronized void updateCrop() {
        if (!isHideBars() || realH <= 0) {
            renderer.setCrop(0, 0);
            return;
        }
        Resources res = app.getResources();
        boolean landscape = realW > realH;
        int status = systemDimen(res, "status_bar_height");
        boolean gestures = Settings.Secure.getInt(app.getContentResolver(), "navigation_mode", 0) == 2;
        int nav;
        if (!landscape) {
            nav = systemDimen(res, "navigation_bar_height");
        } else {
            // Con i tasti la barra in orizzontale sta di lato: in basso non c'è niente da togliere.
            nav = gestures ? systemDimen(res, "navigation_bar_height_landscape") : 0;
        }
        renderer.setCrop(status / (float) realH, nav / (float) realH);
    }

    private static int systemDimen(Resources res, String name) {
        int id = res.getIdentifier(name, "dimen", "android");
        return id > 0 ? res.getDimensionPixelSize(id) : 0;
    }

    // ================================================================ display dell'auto

    static void attachCarSurface(Surface s, int w, int h) {
        renderer.setCarOutput(s, w, h);
        notifyChanged();
    }

    static void detachCarSurface() {
        renderer.setCarOutput(null, 0, 0);
    }

    /** Apre l'app sul telefono per chiedere il permesso di cattura (richiesto da Android). */
    static void requestStartFromCar() {
        Intent i = new Intent(app, MainActivity.class)
                .putExtra(MainActivity.EXTRA_AUTOSTART, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if (!launch(i)) {
            try {
                app.startActivity(i);
            } catch (RuntimeException ignored) {
                // Android può impedire l'apertura dallo sfondo: c'è la notifica qui sotto.
            }
        }
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                START_CHANNEL, "Avvio mirroring", NotificationManager.IMPORTANCE_HIGH));
        PendingIntent pi = PendingIntent.getActivity(app, 1, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(app, START_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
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

    /**
     * Apre un'app sul telefono. Passa dal servizio touch, che Android lascia aprire app anche
     * mentre si usa l'auto; senza servizio prova direttamente.
     */
    static boolean launch(Intent i) {
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        TouchService ts = TouchService.instance;
        try {
            if (ts != null) {
                ts.startActivity(i);
                return true;
            }
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    // ================================================================ comandi touch

    private static final String NEED_TOUCH = "Attiva \"Comandi touch\" nell'app sul telefono";

    /** @return null se tutto ok, altrimenti un messaggio da mostrare in auto. */
    static synchronized String tap(float carX, float carY) {
        if (projection == null) return "Mirroring non attivo: premi ▶";
        TouchService ts = TouchService.instance;
        if (ts == null) return NEED_TOUCH;
        float[] uv = renderer.carToContent(carX, carY);
        if (uv == null) return null;
        boolean longPress = longPressNext;
        longPressNext = false;
        if (longPress) notifyChanged();
        ts.press(uv[0] * realW, uv[1] * realH, longPress ? LONG_PRESS_MS : 60);
        return null;
    }

    /** Trascinamento con zoom attivo: sposta la vista. @return false se non c'è zoom. */
    static boolean pan(float distanceX, float distanceY) {
        return isRunning() && renderer.pan(distanceX, distanceY);
    }

    /** Fine di un trascinamento senza zoom: lo invia al telefono come un unico gesto. */
    static synchronized String swipe(float totalDistanceX, float totalDistanceY) {
        if (projection == null) return null;
        TouchService ts = TouchService.instance;
        if (ts == null) return NEED_TOUCH;
        float[] k = renderer.carPixelToContent();
        if (k[0] <= 0 || k[1] <= 0) return null;
        float dx = -totalDistanceX * k[0] * realW;
        float dy = -totalDistanceY * k[1] * realH;
        float sx = realW / 2f, sy = realH / 2f;
        ts.swipe(sx, sy, clamp(sx + dx, 1, realW - 1), clamp(sy + dy, 1, realH - 1));
        return null;
    }

    static boolean isZoomed() { return renderer.getZoom() > 1f; }

    static void scale(float focusX, float focusY, float factor) {
        if (projection == null) return;
        boolean was = isZoomed();
        renderer.scale(focusX, focusY, factor);
        if (was != isZoomed()) notifyChanged();
    }

    static void resetZoom() {
        renderer.resetZoom();
        notifyChanged();
    }

    static synchronized boolean toggleLongPress() {
        longPressNext = !longPressNext;
        notifyChanged();
        return longPressNext;
    }

    static synchronized boolean isLongPressNext() { return longPressNext; }

    static String globalAction(int action) {
        TouchService ts = TouchService.instance;
        if (ts == null) return NEED_TOUCH;
        ts.performGlobalAction(action);
        return null;
    }

    static String back() { return globalAction(AccessibilityService.GLOBAL_ACTION_BACK); }

    static String home() { return globalAction(AccessibilityService.GLOBAL_ACTION_HOME); }

    static String recents() { return globalAction(AccessibilityService.GLOBAL_ACTION_RECENTS); }

    static String notifications() {
        return globalAction(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS);
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    // ================================================================ risparmio batteria

    static boolean isBatterySaver() { return prefs().getBoolean("battery", false); }

    static boolean canChangeBrightness() { return Settings.System.canWrite(app); }

    static void setBatterySaver(boolean on) {
        prefs().edit().putBoolean("battery", on).apply();
        if (isRunning()) {
            if (on) lowerBrightness(); else restoreBrightness();
        }
        notifyChanged();
    }

    /** Luminosità del telefono al minimo: tanto lo schermo si guarda in auto. */
    private static void lowerBrightness() {
        if (!canChangeBrightness() || prefs().contains("savedBrightness")) return;
        ContentResolver cr = app.getContentResolver();
        try {
            int mode = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            int level = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128);
            prefs().edit().putInt("savedBrightness", level).putInt("savedMode", mode).commit();
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, 1);
        } catch (RuntimeException ignored) {
        }
    }

    private static void restoreBrightness() {
        SharedPreferences p = prefs();
        if (!p.contains("savedBrightness")) return;
        if (canChangeBrightness()) {
            ContentResolver cr = app.getContentResolver();
            try {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, p.getInt("savedBrightness", 128));
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE,
                        p.getInt("savedMode", Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC));
            } catch (RuntimeException ignored) {
            }
        }
        p.edit().remove("savedBrightness").remove("savedMode").apply();
    }

    // ================================================================ diagnostica

    static synchronized String diagnostics() {
        int[] car = renderer.getCarSize();
        StringBuilder sb = new StringBuilder();
        sb.append("Mirroring: ").append(projection != null ? "attivo" : "fermo");
        sb.append("\nCattura: ").append(vdW).append("×").append(vdH)
          .append(" (qualità ").append(QUALITY_NAMES[getQuality()]).append(")");
        sb.append("\nFotogrammi al secondo: ").append(renderer.getFps());
        sb.append("\nDisplay auto: ").append(car[0] > 0 ? car[0] + "×" + car[1] : "non collegato");
        sb.append("\nComandi touch: ").append(TouchService.instance != null ? "attivi" : "spenti");
        sb.append("\nZoom: ").append(String.format(java.util.Locale.ITALY, "%.1f×", renderer.getZoom()));
        sb.append("\nRisparmio batteria: ").append(!isBatterySaver() ? "spento"
                : canChangeBrightness() ? "acceso" : "manca il permesso");
        return sb.toString();
    }

    static synchronized String shortDiagnostics() {
        return vdW + "×" + vdH + " · " + renderer.getFps() + " fps · touch "
                + (TouchService.instance != null ? "attivo" : "spento");
    }
}
