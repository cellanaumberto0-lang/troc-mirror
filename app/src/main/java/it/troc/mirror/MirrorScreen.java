package it.troc.mirror;

import androidx.annotation.NonNull;
import androidx.car.app.AppManager;
import androidx.car.app.CarContext;
import androidx.car.app.Screen;
import androidx.car.app.SurfaceCallback;
import androidx.car.app.SurfaceContainer;
import androidx.car.app.model.Action;
import androidx.car.app.model.ActionStrip;
import androidx.car.app.model.Template;
import androidx.car.app.navigation.model.NavigationTemplate;

/** Schermata in auto: l'app "navigazione" riceve una superficie libera su cui disegnare. */
public class MirrorScreen extends Screen {

    MirrorScreen(@NonNull CarContext ctx) {
        super(ctx);
        ctx.getCarService(AppManager.class).setSurfaceCallback(new SurfaceCallback() {
            @Override
            public void onSurfaceAvailable(@NonNull SurfaceContainer sc) {
                if (sc.getSurface() != null) {
                    MirrorState.attachSurface(sc.getSurface(), sc.getWidth(), sc.getHeight(), sc.getDpi());
                }
            }

            @Override
            public void onSurfaceDestroyed(@NonNull SurfaceContainer sc) {
                MirrorState.detachSurface();
            }
        });
    }

    @NonNull
    @Override
    public Template onGetTemplate() {
        ActionStrip strip = new ActionStrip.Builder()
                .addAction(new Action.Builder()
                        .setTitle("Mirror")
                        .setOnClickListener(this::invalidate)
                        .build())
                .build();
        return new NavigationTemplate.Builder().setActionStrip(strip).build();
    }
}
