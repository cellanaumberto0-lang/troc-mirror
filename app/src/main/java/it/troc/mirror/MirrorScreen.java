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

/** Schermata principale in auto: lo schermo del telefono più i pulsanti di comando. */
public class MirrorScreen extends Screen {
    private static final long SWIPE_DELAY_MS = 90;

    private final Runnable stateListener = this::invalidate;
    private float swipeX, swipeY;
    private final Runnable flushSwipe = this::flushSwipe;

    MirrorScreen(@NonNull CarContext ctx) {
        super(ctx);
        MirrorState.init(ctx);
        MirrorState.addListener(stateListener);
        getLifecycle().addObserver((LifecycleEventObserver) (owner, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY) {
                MirrorState.removeListener(stateListener);
                MirrorState.MAIN.removeCallbacks(flushSwipe);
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
                if (MirrorState.pan(distanceX, distanceY)) return; // zoom attivo: sposta la vista
                // Android Auto manda tanti piccoli spostamenti: li uniamo in un unico gesto.
                swipeX += distanceX;
                swipeY += distanceY;
                MirrorState.MAIN.removeCallbacks(flushSwipe);
                MirrorState.MAIN.postDelayed(flushSwipe, SWIPE_DELAY_MS);
            }

            @Override
            public void onScale(float focusX, float focusY, float scaleFactor) {
                MirrorState.scale(focusX, focusY, scaleFactor);
            }
        });

        if (!MirrorState.isRunning()) MirrorState.requestStartFromCar();
    }

    private void flushSwipe() {
        float dx = swipeX, dy = swipeY;
        swipeX = 0;
        swipeY = 0;
        if (Math.abs(dx) < 4 && Math.abs(dy) < 4) return;
        toast(MirrorState.swipe(dx, dy));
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
        boolean running = MirrorState.isRunning();

        // Barra in alto: avvio o app, indietro, home, impostazioni.
        ActionStrip.Builder strip = new ActionStrip.Builder();
        if (running) {
            strip.addAction(iconAction(R.drawable.ic_apps,
                    () -> getScreenManager().push(new AppsScreen(getCarContext()))));
        } else {
            strip.addAction(iconAction(R.drawable.ic_play, this::startFromCar));
        }
        strip.addAction(iconAction(R.drawable.ic_back, () -> toast(MirrorState.back())));
        strip.addAction(iconAction(R.drawable.ic_home, () -> toast(MirrorState.home())));
        strip.addAction(iconAction(R.drawable.ic_settings,
                () -> getScreenManager().push(new MenuScreen(getCarContext()))));

        // Barra laterale: sposta/zoom, app recenti, notifiche (o annulla zoom), tocco lungo.
        ActionStrip.Builder side = new ActionStrip.Builder().addAction(Action.PAN);
        side.addAction(iconAction(R.drawable.ic_recents, () -> toast(MirrorState.recents())));
        if (MirrorState.isZoomed()) {
            side.addAction(iconAction(R.drawable.ic_zoom_out, () -> {
                MirrorState.resetZoom();
                toast("Zoom annullato");
            }));
        } else {
            side.addAction(iconAction(R.drawable.ic_notifications,
                    () -> toast(MirrorState.notifications())));
        }
        side.addAction(iconAction(
                MirrorState.isLongPressNext() ? R.drawable.ic_long_press_on : R.drawable.ic_long_press,
                () -> toast(MirrorState.toggleLongPress()
                        ? "Il prossimo tocco sarà una pressione lunga"
                        : "Pressione lunga annullata")));

        return new NavigationTemplate.Builder()
                .setActionStrip(strip.build())
                .setMapActionStrip(side.build())
                .setPanModeListener(isInPanMode -> { })
                .build();
    }
}
