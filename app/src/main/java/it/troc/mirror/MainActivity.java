package it.troc.mirror;

import android.Manifest;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class MainActivity extends Activity {
    static final String EXTRA_AUTOSTART = "autostart";
    private static final int REQ_CAPTURE = 1;

    private TextView status, touchStatus, tabletInfo;
    private Switch fillSwitch, tabletSwitch;
    private boolean captureRequested;
    private final Runnable stateListener = this::refresh;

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

        Button start = new Button(this);
        start.setText("AVVIA MIRRORING");
        start.setOnClickListener(v -> requestCapture());
        root.addView(start);

        Button stop = new Button(this);
        stop.setText("FERMA");
        stop.setOnClickListener(v -> startService(
                new Intent(this, ProjectionService.class).setAction(ProjectionService.ACTION_STOP)));
        root.addView(stop);

        root.addView(text("\nDisplay dell'auto", 20));
        fillSwitch = new Switch(this);
        fillSwitch.setText("Riempi tutto lo schermo (taglia i bordi)");
        fillSwitch.setTextColor(Color.WHITE);
        fillSwitch.setOnClickListener(v -> {
            if (fillSwitch.isChecked() != MirrorState.isFill()) MirrorState.toggleFill();
        });
        root.addView(fillSwitch);

        touchStatus = text("", 15);
        root.addView(touchStatus);
        Button touch = new Button(this);
        touch.setText("ATTIVA COMANDI TOUCH");
        touch.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(touch);

        root.addView(text("\nTablet dei passeggeri", 20));
        tabletSwitch = new Switch(this);
        tabletSwitch.setText("Invia lo schermo anche al tablet");
        tabletSwitch.setTextColor(Color.WHITE);
        tabletSwitch.setOnCheckedChangeListener((v, on) -> {
            MirrorState.setTabletEnabled(on);
            refresh();
        });
        root.addView(tabletSwitch);
        tabletInfo = text("", 15);
        root.addView(tabletInfo);

        root.addView(text(
                "\nCome si usa\n"
              + "1. Collega il telefono alla T-Roc (cavo o adattatore wireless).\n"
              + "2. Sul display apri Android Auto > T-Roc Mirror: sul telefono si apre questa app.\n"
              + "3. Scegli \"Schermo intero\" e premi Avvia.\n"
              + "4. Sul display: ◀ indietro, ⌂ home, ⤢ adatta/riempi. Tocca e trascina "
              + "per comandare il telefono (serve \"Comandi touch\").\n"
              + "5. Gira il telefono in orizzontale per riempire meglio il display.\n\n"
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

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(Color.WHITE);
        t.setPadding(0, 16, 0, 16);
        return t;
    }

    @Override
    protected void onResume() {
        super.onResume();
        MirrorState.addListener(stateListener);
        refresh();
    }

    @Override
    protected void onPause() {
        MirrorState.removeListener(stateListener);
        super.onPause();
    }

    private void refresh() {
        status.setText(MirrorState.isRunning() ? "Stato: ATTIVO" : "Stato: fermo");
        fillSwitch.setChecked(MirrorState.isFill());
        boolean touchOn = isTouchServiceEnabled();
        touchStatus.setText(touchOn
                ? "Comandi touch: attivi"
                : "Comandi touch: spenti. Premi il tasto qui sotto, apri \"App installate\" > "
                + "\"T-Roc Mirror – comandi touch\" e attivalo. Se è grigio: Impostazioni > App > "
                + "T-Roc Mirror > ⋮ > \"Consenti impostazioni con restrizioni\", poi riprova.");
        tabletSwitch.setOnCheckedChangeListener(null);
        tabletSwitch.setChecked(MirrorState.isTabletEnabled());
        tabletSwitch.setOnCheckedChangeListener((v, on) -> {
            MirrorState.setTabletEnabled(on);
            refresh();
        });
        if (MirrorState.isTabletEnabled()) {
            List<String> ips = localIps();
            tabletInfo.setText("Collega il tablet al Wi-Fi o all'hotspot di questo telefono e apri "
                    + "T-Roc Mirror Tablet: si collega da solo.\nSe chiede l'indirizzo: "
                    + (ips.isEmpty() ? "(nessuna rete attiva)" : String.join(" oppure ", ips)));
        } else {
            tabletInfo.setText("");
        }
    }

    private boolean isTouchServiceEnabled() {
        if (TouchService.instance != null) return true;
        String enabled = Settings.Secure.getString(getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        String me = new ComponentName(this, TouchService.class).flattenToString();
        return enabled != null && enabled.contains(me);
    }

    private static List<String> localIps() {
        List<String> out = new ArrayList<>();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) out.add(a.getHostAddress());
                }
            }
        } catch (Exception ignored) {
        }
        return out;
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
