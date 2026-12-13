package it.troc.mirror;

import androidx.annotation.NonNull;
import androidx.car.app.AppManager;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.NavigationTemplate;
import androidx.core.graphics.drawable.IconCompat;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;

/** Schermata in auto: come app "navigazione" riceve una superficie libera su cui disegnare. */
public class MirrorScreen extends Screen {
    private static final long SCROLL_DELAY_MS = 90;

    private final Runnable stateListener = this::invalidate;
    private float scrollX, scrollY;
    private final Runnable flushScroll = this::flushScroll;

    MirrorScreen(@NonNull CarContext ctx) {
        super(ctx);
        MirrorState.init(ctx);
        MirrorState.addListener(stateListener);
        getLifecycle().addObserver((LifecycleEventObserver) (owner, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY) {
                MirrorState.removeListener(stateListener);
                MirrorState.MAIN.removeCallbacks(flushScroll);
            }
        });

        ctx.getCarService(AppManager.class).setSurfaceCallback(new SurfaceCallback() {
            @Override
            public void onSurfaceAvailable(@NonNull SurfaceContainer sc) {
                if (sc.getSurface() != null) {
                    MirrorState.attachCarSurface(sc.getSurface(), sc.getWidth(), sc.getHeight());
                }
            }

            @Override
            public void onSurfaceDestroyed(@NonNull SurfaceContainer sc) {
                MirrorState.detachCarSurface();
            }

            @Override
            public void onClick(float x, float y) {
                if (!MirrorState.isRunning()) {
                    startFromCar();
                    return;
                }
                toast(MirrorState.tap(x, y));
            }

            @Override
            public void onScroll(float distanceX, float distanceY) {
                // Android Auto manda tanti piccoli spostamenti: li uniamo in un unico gesto.
                scrollX += distanceX;
                scrollY += distanceY;
                MirrorState.MAIN.removeCallbacks(flushScroll);
                MirrorState.MAIN.postDelayed(flushScroll, SCROLL_DELAY_MS);
            }
        });

        if (!MirrorState.isRunning()) MirrorState.requestStartFromCar();
    }

    private void flushScroll() {
        float dx = scrollX, dy = scrollY;
        scrollX = 0;
        scrollY = 0;
        if (Math.abs(dx) < 4 && Math.abs(dy) < 4) return;
        toast(MirrorState.scroll(dx, dy));
    }

    private void startFromCar() {
        MirrorState.requestStartFromCar();
        toast("Sul telefono scegli \"Schermo intero\" e premi Avvia");
    }

    private void toast(String text) {
        if (text != null) CarToast.makeText(getCarContext(), text, CarToast.LENGTH_LONG).show();
    }

    private Action iconAction(int icon, androidx.car.app.model.OnClickListener l) {
        return new Action.Builder()
                .setIcon(new CarIcon.Builder(
                        IconCompat.createWithResource(getCarContext(), icon)).build())
                .setOnClickListener(l)
                .build();
    }

    @NonNull
    @Override
    public Template onGetTemplate() {
        ActionStrip.Builder strip = new ActionStrip.Builder();
        if (!MirrorState.isRunning()) {
            strip.addAction(iconAction(R.drawable.ic_play, this::startFromCar));
        }
        strip.addAction(iconAction(R.drawable.ic_back, () -> toast(MirrorState.back())));
        strip.addAction(iconAction(R.drawable.ic_home, () -> toast(MirrorState.home())));
        strip.addAction(iconAction(R.drawable.ic_fit, () -> toast(
                MirrorState.toggleFill() ? "Riempi schermo" : "Adatta allo schermo")));

        ActionStrip mapStrip = new ActionStrip.Builder().addAction(Action.PAN).build();

        return new NavigationTemplate.Builder()
                .setActionStrip(strip.build())
                .setMapActionStrip(mapStrip)
                .setPanModeListener(isInPanMode -> { })
                .build();
    }
}
