package it.troc.mirror;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.graphics.Path;
import android.view.accessibility.AccessibilityEvent;

/**
 * Servizio di accessibilità: trasforma i tocchi sul display dell'auto in tocchi sul telefono.
 * L'utente deve attivarlo a mano in Impostazioni > Accessibilità.
 */
public class TouchService extends AccessibilityService {
    static volatile TouchService instance;

    @Override
    protected void onServiceConnected() {
        instance = this;
    }

    @Override
    public boolean onUnbind(Intent intent) {
        instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        instance = null;
        super.onDestroy();
    }

    /** Tocco (breve) o pressione lunga nel punto indicato. */
    void press(float x, float y, long durationMs) {
        Path p = new Path();
        p.moveTo(x, y);
        dispatch(p, durationMs);
    }

    void swipe(float x1, float y1, float x2, float y2) {
        Path p = new Path();
        p.moveTo(x1, y1);
        p.lineTo(x2, y2);
        dispatch(p, 250);
    }

    private void dispatch(Path p, long durationMs) {
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, durationMs))
                .build();
        dispatchGesture(g, null, null);
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {}

    @Override public void onInterrupt() {}
}
