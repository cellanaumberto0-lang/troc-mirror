package it.troc.mirror;

import android.content.Intent;

import androidx.annotation.NonNull;
import androidx.car.app.CarContext;
import androidx.car.app.CarToast;
import androidx.car.app.Screen;
import androidx.car.app.constraints.ConstraintManager;
import androidx.car.app.model.Action;
import androidx.car.app.model.CarIcon;
import androidx.car.app.model.ItemList;
import androidx.car.app.model.ListTemplate;
import androidx.car.app.model.Row;
import androidx.car.app.model.Template;
import androidx.core.graphics.drawable.IconCompat;

import java.util.List;

/** Elenco delle app preferite da aprire sul telefono. */
public class AppsScreen extends Screen {

    AppsScreen(@NonNull CarContext ctx) {
        super(ctx);
    }

    private int maxItems() {
        try {
            return getCarContext().getCarService(ConstraintManager.class)
                    .getContentLimit(ConstraintManager.CONTENT_LIMIT_TYPE_LIST);
        } catch (RuntimeException e) {
            return 6;
        }
    }

    @NonNull
    @Override
    public Template onGetTemplate() {
        List<Favorites.AppEntry> apps = Favorites.forCar(getCarContext());
        int max = Math.max(1, maxItems());
        ItemList.Builder list = new ItemList.Builder();
        for (int i = 0; i < apps.size() && i < max; i++) {
            Favorites.AppEntry a = apps.get(i);
            CarIcon icon = new CarIcon.Builder(IconCompat.createWithBitmap(
                    Favorites.icon(getCarContext(), a.packageName, 96))).build();
            list.addItem(new Row.Builder()
                    .setTitle(a.label)
                    .setImage(icon)
                    .setOnClickListener(() -> open(a))
                    .build());
        }
        if (apps.isEmpty()) list.setNoItemsMessage("Nessuna app trovata");
        return new ListTemplate.Builder()
                .setTitle("Apri app")
                .setHeaderAction(Action.BACK)
                .setSingleList(list.build())
                .build();
    }

    private void open(Favorites.AppEntry a) {
        Intent i = Favorites.launchIntent(getCarContext(), a.packageName);
        if (i == null || !MirrorState.launch(i)) {
            CarToast.makeText(getCarContext(),
                    "Per aprire le app attiva \"Comandi touch\" sul telefono",
                    CarToast.LENGTH_LONG).show();
            return;
        }
        getScreenManager().pop();
    }
}
