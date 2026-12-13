package it.troc.mirror;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MainActivity extends Activity {
    static final String EXTRA_AUTOSTART = "autostart";
    private static final int REQ_CAPTURE = 1;

    private TextView status, touchStatus, batteryStatus, favoritesInfo, diagnostics;
    private Switch fillSwitch, barsSwitch, blurSwitch, batterySwitch;
    private RadioGroup qualityGroup;
    private Button batteryPermission;
    private boolean captureRequested, updatingUi;
    private final Runnable stateListener = this::refresh;
    private final Runnable diagnosticsTick = new Runnable() {
        @Override public void run() {
            diagnostics.setText(MirrorState.diagnostics());
            diagnostics.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        MirrorState.init(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(48, 120, 48, 48);

        root.addView(text("T-Roc Mirror", 28));
        status = text("", 18);
        root.addView(status);
        root.addView(button("AVVIA MIRRORING", this::requestCapture));
        root.addView(button("FERMA", () -> startService(
                new Intent(this, ProjectionService.class).setAction(ProjectionService.ACTION_STOP))));

        // ---- Immagine
        root.addView(title("Immagine sul display"));
        fillSwitch = toggle("Riempi tutto lo schermo (taglia i bordi)", MirrorState::setFill);
        root.addView(fillSwitch);
        barsSwitch = toggle("Nascondi barre del telefono (stato e navigazione)", MirrorState::setHideBars);
        root.addView(barsSwitch);
        blurSwitch = toggle("Sfondo sfocato al posto delle bande nere", MirrorState::setBlur);
        root.addView(blurSwitch);

        root.addView(text("Qualità", 16));
        qualityGroup = new RadioGroup(this);
        String[] hints = {" – più scorrevole", " – consigliata", " – più definita, scalda di più"};
        for (int i = 0; i < MirrorState.QUALITY_NAMES.length; i++) {
            RadioButton rb = new RadioButton(this);
            rb.setId(1000 + i);
            rb.setText(MirrorState.QUALITY_NAMES[i] + hints[i]);
            rb.setTextColor(Color.WHITE);
            qualityGroup.addView(rb);
        }
        qualityGroup.setOnCheckedChangeListener((g, id) -> {
            if (!updatingUi && id >= 1000) MirrorState.setQuality(id - 1000);
        });
        root.addView(qualityGroup);

        // ---- Comandi
        root.addView(title("Comandi dal display"));
        touchStatus = text("", 15);
        root.addView(touchStatus);
        root.addView(button("ATTIVA COMANDI TOUCH",
                () -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
        favoritesInfo = text("", 15);
        root.addView(favoritesInfo);
        root.addView(button("SCEGLI LE APP PREFERITE", this::pickFavorites));

        // ---- Batteria
        root.addView(title("Batteria"));
        batterySwitch = toggle("Risparmio batteria: luminosità del telefono al minimo durante il mirroring",
                MirrorState::setBatterySaver);
        root.addView(batterySwitch);
        batteryStatus = text("", 15);
        root.addView(batteryStatus);
        batteryPermission = button("CONCEDI PERMESSO LUMINOSITÀ", () -> startActivity(
                new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                        Uri.parse("package:" + getPackageName()))));
        root.addView(batteryPermission);

        // ---- Diagnostica
        root.addView(title("Diagnostica"));
        diagnostics = text("", 15);
        root.addView(diagnostics);

        root.addView(text(
                "\nCome si usa\n"
              + "1. Collega il telefono alla T-Roc (cavo o adattatore wireless).\n"
              + "2. Sul display apri Android Auto > T-Roc Mirror: sul telefono si apre questa app.\n"
              + "3. Scegli \"Schermo intero\" e premi Avvia.\n"
              + "4. Tocca e trascina sul display per comandare il telefono. Due dita per lo zoom; "
              + "con lo zoom attivo il trascinamento sposta la vista.\n"
              + "5. In alto: app preferite, indietro, home, impostazioni. Di lato: sposta/zoom, "
              + "app recenti, notifiche (annulla zoom quando ingrandito), pressione lunga.\n"
              + "6. Gira il telefono in orizzontale per riempire meglio il display.\n\n"
              + "Netflix, Prime Video, Disney+ e simili appaiono neri: bloccano la cattura dello schermo.\n\n"
              + "Usala solo a veicolo fermo.", 15));

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.rgb(18, 18, 18));
        scroll.addView(root);
        setContentView(scroll);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        }
        handleAutostart(getIntent());
    }

    // ---------------------------------------------------------------- costruzione interfaccia

    private interface BoolSetter { void set(boolean b); }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(Color.WHITE);
        t.setPadding(0, 16, 0, 16);
        return t;
    }

    private TextView title(String s) {
        TextView t = text("\n" + s, 20);
        t.setTextColor(Color.rgb(100, 181, 246));
        return t;
    }

    private Button button(String label, Runnable r) {
        Button b = new Button(this);
        b.setText(label);
        b.setOnClickListener(v -> r.run());
        return b;
    }

    private Switch toggle(String label, BoolSetter setter) {
        Switch s = new Switch(this);
        s.setText(label);
        s.setTextColor(Color.WHITE);
        s.setPadding(0, 12, 0, 12);
        s.setOnCheckedChangeListener((CompoundButton v, boolean on) -> {
            if (!updatingUi) setter.set(on);
        });
        return s;
    }

    // ---------------------------------------------------------------- stato

    @Override
    protected void onResume() {
        super.onResume();
        MirrorState.addListener(stateListener);
        refresh();
        diagnostics.post(diagnosticsTick);
    }

    @Override
    protected void onPause() {
        MirrorState.removeListener(stateListener);
        diagnostics.removeCallbacks(diagnosticsTick);
        super.onPause();
    }

    private void refresh() {
        updatingUi = true;
        status.setText(MirrorState.isRunning() ? "Stato: ATTIVO" : "Stato: fermo");
        fillSwitch.setChecked(MirrorState.isFill());
        barsSwitch.setChecked(MirrorState.isHideBars());
        blurSwitch.setChecked(MirrorState.isBlur());
        blurSwitch.setEnabled(!MirrorState.isFill());
        qualityGroup.check(1000 + MirrorState.getQuality());
        batterySwitch.setChecked(MirrorState.isBatterySaver());
        updatingUi = false;

        touchStatus.setText(isTouchServiceEnabled()
                ? "Comandi touch: attivi"
                : "Comandi touch: spenti. Premi il tasto qui sotto, apri \"App installate\" > "
                + "\"T-Roc Mirror – comandi touch\" e attivalo. Se è grigio: Impostazioni > App > "
                + "T-Roc Mirror > ⋮ > \"Consenti impostazioni con restrizioni\", poi riprova.\n"
                + "Servono anche per aprire le app dal display.");

        int favCount = Favorites.get(this).size();
        favoritesInfo.setText(favCount == 0
                ? "App preferite: nessuna scelta, sul display compaiono tutte in ordine alfabetico."
                : "App preferite: " + favCount);

        boolean canWrite = MirrorState.canChangeBrightness();
        batteryStatus.setText(canWrite
                ? "Permesso luminosità: concesso. La luminosità torna com'era quando fermi il mirroring."
                : "Per abbassare la luminosità serve il permesso \"Modifica impostazioni di sistema\".");
        batteryPermission.setEnabled(!canWrite);
        diagnostics.setText(MirrorState.diagnostics());
    }

    private boolean isTouchServiceEnabled() {
        if (TouchService.instance != null) return true;
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String me = new ComponentName(this, TouchService.class).flattenToString();
        return enabled != null && enabled.contains(me);
    }

    private void pickFavorites() {
        List<Favorites.AppEntry> apps = Favorites.launchableApps(this);
        Set<String> chosen = new HashSet<>(Favorites.get(this));
        String[] labels = new String[apps.size()];
        boolean[] checked = new boolean[apps.size()];
        for (int i = 0; i < apps.size(); i++) {
            labels[i] = apps.get(i).label;
            checked[i] = chosen.contains(apps.get(i).packageName);
        }
        new AlertDialog.Builder(this)
                .setTitle("App da mostrare sul display")
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> {
                    String pkg = apps.get(which).packageName;
                    if (isChecked) chosen.add(pkg); else chosen.remove(pkg);
                })
                .setPositiveButton("Salva", (d, w) -> {
                    Favorites.set(chosen);
                    refresh();
                })
                .setNegativeButton("Annulla", null)
                .show();
    }

    // ---------------------------------------------------------------- avvio cattura

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAutostart(intent);
    }

    private void handleAutostart(Intent intent) {
        if (intent != null && intent.getBooleanExtra(EXTRA_AUTOSTART, false)) {
            intent.removeExtra(EXTRA_AUTOSTART);
            if (!MirrorState.isRunning()) requestCapture();
        }
    }

    private void requestCapture() {
        if (captureRequested) return;
        captureRequested = true;
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req != REQ_CAPTURE) return;
        captureRequested = false;
        if (result == RESULT_OK && data != null) {
            startForegroundService(new Intent(this, ProjectionService.class)
                    .putExtra(ProjectionService.EXTRA_CODE, result)
                    .putExtra(ProjectionService.EXTRA_DATA, data));
            // Torna alla schermata precedente: in auto si vede subito il telefono.
            moveTaskToBack(true);
        }
    }
}
