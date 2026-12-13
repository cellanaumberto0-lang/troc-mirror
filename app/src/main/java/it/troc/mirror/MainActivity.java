package it.troc.mirror;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

public class MainActivity extends Activity {
    private static final int REQ_CAPTURE = 1;
    private TextView status;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        root.setPadding(48, 160, 48, 48);
        root.setBackgroundColor(Color.rgb(18, 18, 18));

        TextView title = text("T-Roc Mirror", 28);
        status = text("", 18);
        Button start = new Button(this);
        start.setText("AVVIA MIRRORING");
        start.setOnClickListener(v -> requestCapture());
        Button stop = new Button(this);
        stop.setText("FERMA");
        stop.setOnClickListener(v -> startService(
                new Intent(this, ProjectionService.class).setAction(ProjectionService.ACTION_STOP)));
        TextView help = text(
                "1. Collega il telefono alla T-Roc con il cavo USB.\n"
              + "2. Sul display dell'auto apri Android Auto e poi l'app T-Roc Mirror.\n"
              + "3. Qui premi AVVIA e scegli \"Schermo intero\".\n"
              + "4. Gira il telefono in orizzontale per riempire meglio lo schermo.\n\n"
              + "Usala solo a veicolo fermo.", 15);

        root.addView(title);
        root.addView(status);
        root.addView(start);
        root.addView(stop);
        root.addView(help);
        setContentView(root);

        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
        }
    }

    private TextView text(String s, int sp) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(Color.WHITE);
        t.setPadding(0, 24, 0, 24);
        return t;
    }

    @Override protected void onResume() { super.onResume(); refresh(); }

    private void refresh() {
        status.setText(MirrorState.isRunning() ? "Stato: ATTIVO" : "Stato: fermo");
    }

    private void requestCapture() {
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        startActivityForResult(mpm.createScreenCaptureIntent(), REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int req, int result, Intent data) {
        super.onActivityResult(req, result, data);
        if (req == REQ_CAPTURE && result == RESULT_OK && data != null) {
            startForegroundService(new Intent(this, ProjectionService.class)
                    .putExtra(ProjectionService.EXTRA_CODE, result)
                    .putExtra(ProjectionService.EXTRA_DATA, data));
            status.postDelayed(this::refresh, 500);
        }
    }
}
