package it.troc.mirror;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.view.Surface;

/** Collega la cattura dello schermo del telefono alla superficie del display dell'auto. */
final class MirrorState {
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static MediaProjection projection;
    private static VirtualDisplay virtualDisplay;
    private static Surface surface;
    private static int width, height, dpi;
    private static Runnable onStopped;

    private MirrorState() {}

    static synchronized boolean isRunning() { return projection != null; }

    static synchronized void setOnStopped(Runnable r) { onStopped = r; }

    static synchronized void startProjection(MediaProjection mp) {
        stopProjection();
        projection = mp;
        mp.registerCallback(new MediaProjection.Callback() {
            @Override public void onStop() {
                synchronized (MirrorState.class) {
                    if (projection == mp) {
                        releaseDisplay();
                        projection = null;
                        drawMessage();
                        if (onStopped != null) onStopped.run();
                    }
                }
            }
        }, MAIN);
        if (surface != null) createDisplay();
    }

    static synchronized void stopProjection() {
        releaseDisplay();
        if (projection != null) {
            MediaProjection p = projection;
            projection = null;
            p.stop();
        }
        drawMessage();
    }

    static synchronized void attachSurface(Surface s, int w, int h, int d) {
        surface = s; width = w; height = h; dpi = d;
        if (projection == null) { drawMessage(); return; }
        if (virtualDisplay == null) {
            createDisplay();
        } else {
            virtualDisplay.resize(w, h, d);
            virtualDisplay.setSurface(s);
        }
    }

    static synchronized void detachSurface() {
        if (virtualDisplay != null) virtualDisplay.setSurface(null);
        surface = null;
    }

    private static void createDisplay() {
        if (projection == null || surface == null || width <= 0 || height <= 0) return;
        virtualDisplay = projection.createVirtualDisplay(
                "TRocMirror", width, height, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                surface, null, MAIN);
    }

    private static void releaseDisplay() {
        if (virtualDisplay != null) {
            virtualDisplay.release();
            virtualDisplay = null;
        }
    }

    /** Messaggio mostrato in auto quando la cattura non è attiva. */
    private static void drawMessage() {
        if (surface == null || !surface.isValid() || virtualDisplay != null) return;
        Canvas c = null;
        try {
            c = surface.lockCanvas(null);
            c.drawColor(Color.BLACK);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(Color.WHITE);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(Math.max(18f, height / 16f));
            float x = width / 2f, y = height / 2f;
            c.drawText("T-Roc Mirror", x, y - p.getTextSize() * 1.2f, p);
            p.setTextSize(Math.max(14f, height / 24f));
            c.drawText("Apri l'app sul telefono e premi AVVIA", x, y + p.getTextSize(), p);
        } catch (Exception ignored) {
        } finally {
            if (c != null) {
                try { surface.unlockCanvasAndPost(c); } catch (Exception ignored) {}
            }
        }
    }
}
