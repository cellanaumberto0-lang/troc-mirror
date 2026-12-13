package it.troc.mirror;

import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.model.Action;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.Template;
import androidx.car.app.model.Toggle;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleEventObserver;

/** Impostazioni rapide sul display dell'auto. */
public class MenuScreen extends Screen {
    private final Runnable stateListener = this::invalidate;

    MenuScreen(@NonNull CarContext ctx) {
        super(ctx);
        MirrorState.addListener(stateListener);
        getLifecycle().addObserver((LifecycleEventObserver) (owner, event) -> {
            if (event == Lifecycle.Event.ON_DESTROY) MirrorState.removeListener(stateListener);
        });
    }

    private Row toggleRow(String title, boolean checked, Toggle.OnCheckedChangeListener l) {
        return new Row.Builder()
                .setTitle(title)
                .setToggle(new Toggle.Builder(l).setChecked(checked).build())
                .build();
    }

    @NonNull
    @Override
    public Template onGetTemplate() {
        ItemList.Builder list = new ItemList.Builder();
        list.addItem(toggleRow("Riempi tutto lo schermo", MirrorState.isFill(), MirrorState::setFill));
        list.addItem(toggleRow("Nascondi barre del telefono", MirrorState.isHideBars(),
                MirrorState::setHideBars));
        list.addItem(toggleRow("Sfondo sfocato ai lati", MirrorState.isBlur(), MirrorState::setBlur));
        list.addItem(new Row.Builder()
                .setTitle("Qualità: " + MirrorState.QUALITY_NAMES[MirrorState.getQuality()])
                .addText("Tocca per cambiare")
                .setOnClickListener(MirrorState::cycleQuality)
                .build());
        list.addItem(toggleRow("Risparmio batteria", MirrorState.isBatterySaver(), on -> {
            MirrorState.setBatterySaver(on);
            if (on && !MirrorState.canChangeBrightness()) {
                CarToast.makeText(getCarContext(),
                        "Concedi \"Modifica impostazioni di sistema\" nell'app sul telefono",
                        CarToast.LENGTH_LONG).show();
            }
        }));
        list.addItem(new Row.Builder()
                .setTitle("Diagnostica")
                .addText(MirrorState.shortDiagnostics())
                .setOnClickListener(this::invalidate)
                .build());

        return new ListTemplate.Builder()
                .setTitle("Impostazioni")
                .setHeaderAction(Action.BACK)
                .setSingleList(list.build())
                .build();
    }
}
