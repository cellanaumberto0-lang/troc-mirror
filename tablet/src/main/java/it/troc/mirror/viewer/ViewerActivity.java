package it.troc.mirror.viewer;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.view.Gravity;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * Tablet dei passeggeri: trova il telefono con T-Roc Mirror sulla stessa rete Wi-Fi
 * (o sull'hotspot del telefono), riceve il video e lo mostra a schermo intero.
 */
public class ViewerActivity extends Activity {
    private static final int PORT = 27183;
    private static final String SERVICE_TYPE = "_trocmirror._tcp";
    private static final String MIME = "video/avc";

    private FrameLayout root;
    private SurfaceView surfaceView;
    private LinearLayout panel;
    private TextView status;
    private EditText ipField;

    private final Object lock = new Object();
    private volatile android.view.Surface surface;
    private MediaCodec decoder;
    private int decW, decH;
    private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();

    private volatile boolean active;
    private volatile boolean streaming;
    private volatile Socket socket;
    private volatile InetAddress nsdAddress;
    private volatile Thread loop;

    private NsdManager nsd;
    private NsdManager.DiscoveryListener discovery;
    private WifiManager.MulticastLock multicastLock;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.CENTER));
        surfaceView.getHolder().addCallback(new SurfaceHolder.Callback() {
            @Override public void surfaceCreated(SurfaceHolder h) { surface = h.getSurface(); }
            @Override public void surfaceChanged(SurfaceHolder h, int f, int w, int hh) {
                surface = h.getSurface();
            }
            @Override public void surfaceDestroyed(SurfaceHolder h) {
                synchronized (lock) {
                    surface = null;
                    releaseDecoder();
                }
                closeSocket();
            }
        });

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setGravity(Gravity.CENTER);
        panel.setPadding(48, 48, 48, 48);
        panel.setBackgroundColor(Color.argb(220, 20, 20, 20));

        TextView title = new TextView(this);
        title.setText("T-Roc Mirror Tablet");
        title.setTextSize(28);
        title.setTextColor(Color.WHITE);
        panel.addView(title);

        status = new TextView(this);
        status.setTextSize(18);
        status.setTextColor(Color.WHITE);
        status.setPadding(0, 24, 0, 24);
        panel.addView(status);

        TextView help = new TextView(this);
        help.setText("Collega questo tablet al Wi-Fi o all'hotspot del telefono.\n"
                + "Sul telefono, in T-Roc Mirror, attiva \"Invia lo schermo anche al tablet\" e avvia il mirroring.\n"
                + "Il collegamento è automatico. Se non parte, scrivi qui l'indirizzo mostrato dal telefono:");
        help.setTextColor(Color.LTGRAY);
        help.setTextSize(16);
        panel.addView(help);

        ipField = new EditText(this);
        ipField.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        ipField.setTextColor(Color.WHITE);
        ipField.setHint("es. 192.168.43.1");
        ipField.setHintTextColor(Color.GRAY);
        ipField.setText(prefs().getString("ip", defaultGateway()));
        panel.addView(ipField);

        Button connect = new Button(this);
        connect.setText("COLLEGA");
        connect.setOnClickListener(v -> {
            prefs().edit().putString("ip", ipField.getText().toString().trim()).apply();
            closeSocket(); // il ciclo riprova subito con il nuovo indirizzo
        });
        panel.addView(connect);

        root.addView(panel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.setOnClickListener(v -> {
            if (streaming) panel.setVisibility(panel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        });
        root.addOnLayoutChangeListener((v, l, t, r, btm, ol, ot, or, ob) -> fitVideo());
        setContentView(root);
        setStatus("In attesa del telefono…");
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemBars();
        active = true;
        startDiscovery();
        loop = new Thread(this::connectLoop, "TRocViewer");
        loop.start();
    }

    @Override
    protected void onPause() {
        active = false;
        stopDiscovery();
        closeSocket();
        if (loop != null) loop.interrupt();
        super.onPause();
    }

    @SuppressWarnings("deprecation")
    private void hideSystemBars() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
              | View.SYSTEM_UI_FLAG_FULLSCREEN
              | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
              | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
              | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
              | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
    }

    private SharedPreferences prefs() {
        return getSharedPreferences("viewer", Context.MODE_PRIVATE);
    }

    // ---------------------------------------------------------------- collegamento

    private void connectLoop() {
        int attempt = 0;
        while (active && loop == Thread.currentThread()) {
            InetAddress target = null;
            try {
                InetAddress found = nsdAddress;
                String manual = prefs().getString("ip", defaultGateway());
                if (found != null && (attempt % 2 == 0 || manual.isEmpty())) {
                    target = found;
                } else if (!manual.isEmpty()) {
                    target = InetAddress.getByName(manual);
                }
            } catch (IOException ignored) {
            }
            attempt++;

            if (surface != null && target != null) {
                setStatus("Collegamento a " + target.getHostAddress() + "…");
                Socket s = new Socket();
                socket = s;
                try {
                    s.connect(new InetSocketAddress(target, PORT), 3000);
                    s.setTcpNoDelay(true);
                    streaming = true;
                    runOnUiThread(() -> panel.setVisibility(View.GONE));
                    stream(new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16)));
                } catch (IOException ignored) {
                } finally {
                    streaming = false;
                    socket = null;
                    try { s.close(); } catch (IOException ignored) {}
                    synchronized (lock) { releaseDecoder(); }
                    runOnUiThread(() -> panel.setVisibility(View.VISIBLE));
                    setStatus("In attesa del telefono…");
                }
            }
            try {
                Thread.sleep(1500);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private void stream(DataInputStream in) throws IOException {
        byte[] buf = new byte[0];
        while (active) {
            int type = in.readUnsignedByte();
            int w = in.readInt();
            int h = in.readInt();
            long pts = in.readLong();
            int len = in.readInt();
            if (len < 0 || len > 32 * 1024 * 1024 || w <= 0 || h <= 0) throw new IOException("dati non validi");
            if (buf.length < len) buf = new byte[len];
            in.readFully(buf, 0, len);

            synchronized (lock) {
                if (surface == null) throw new IOException("schermo non pronto");
                if (type == 0) {
                    if (decoder == null || w != decW || h != decH) {
                        releaseDecoder();
                        createDecoder(w, h);
                    }
                    queue(buf, len, pts, MediaCodec.BUFFER_FLAG_CODEC_CONFIG);
                } else if (decoder != null) {
                    queue(buf, len, pts, 0);
                }
                drainOutput();
            }
        }
    }

    // ---------------------------------------------------------------- decoder video

    private void createDecoder(int w, int h) throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat(MIME, w, h);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, Math.max(w * h, 1 << 20));
        if (Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        MediaCodec d = MediaCodec.createDecoderByType(MIME);
        try {
            d.configure(f, surface, null, 0);
            d.start();
        } catch (RuntimeException e) {
            d.release();
            throw new IOException(e);
        }
        decoder = d;
        decW = w;
        decH = h;
        runOnUiThread(this::fitVideo);
    }

    private void queue(byte[] buf, int len, long pts, int flags) {
        int idx = decoder.dequeueInputBuffer(50_000);
        if (idx < 0) {
            drainOutput();
            idx = decoder.dequeueInputBuffer(50_000);
        }
        if (idx < 0) return; // decoder in ritardo: salta questo fotogramma
        ByteBuffer ib = decoder.getInputBuffer(idx);
        if (ib == null || ib.capacity() < len) {
            decoder.queueInputBuffer(idx, 0, 0, pts, 0);
            return;
        }
        ib.clear();
        ib.put(buf, 0, len);
        decoder.queueInputBuffer(idx, 0, len, pts, flags);
    }

    private void drainOutput() {
        if (decoder == null) return;
        while (true) {
            int idx = decoder.dequeueOutputBuffer(info, 0);
            if (idx >= 0) {
                decoder.releaseOutputBuffer(idx, true);
            } else if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            }
            // altri codici (formato cambiato ecc.): continua
        }
    }

    private void releaseDecoder() {
        if (decoder == null) return;
        try { decoder.stop(); } catch (RuntimeException ignored) {}
        decoder.release();
        decoder = null;
    }

    /** Ridimensiona il video per stare tutto nello schermo senza deformarsi. */
    private void fitVideo() {
        int pw = root.getWidth(), ph = root.getHeight();
        int vw = decW, vh = decH;
        if (pw <= 0 || ph <= 0 || vw <= 0 || vh <= 0) return;
        float s = Math.min(pw / (float) vw, ph / (float) vh);
        int w = Math.round(vw * s), h = Math.round(vh * s);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (lp.width == w && lp.height == h) return;
        lp.width = w;
        lp.height = h;
        lp.gravity = Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
    }

    private void closeSocket() {
        Socket s = socket;
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }

    private void setStatus(String text) {
        runOnUiThread(() -> status.setText(text));
    }

    // ---------------------------------------------------------------- ricerca del telefono

    @SuppressWarnings("deprecation")
    private String defaultGateway() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int g = wm.getDhcpInfo().gateway;
            if (g == 0) return "";
            return (g & 0xff) + "." + ((g >> 8) & 0xff) + "." + ((g >> 16) & 0xff) + "." + ((g >> 24) & 0xff);
        } catch (RuntimeException e) {
            return "";
        }
    }

    private void startDiscovery() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            multicastLock = wm.createMulticastLock("TRocViewer");
            multicastLock.setReferenceCounted(false);
            multicastLock.acquire();
        } catch (RuntimeException ignored) {
        }
        nsd = (NsdManager) getSystemService(Context.NSD_SERVICE);
        discovery = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) {}
            @Override public void onStopDiscoveryFailed(String t, int e) {}
            @Override public void onDiscoveryStarted(String t) {}
            @Override public void onDiscoveryStopped(String t) {}
            @Override public void onServiceFound(NsdServiceInfo service) { resolve(service); }
            @Override public void onServiceLost(NsdServiceInfo service) { nsdAddress = null; }
        };
        try {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discovery);
        } catch (RuntimeException e) {
            discovery = null;
        }
    }

    @SuppressWarnings("deprecation")
    private void resolve(NsdServiceInfo service) {
        try {
            nsd.resolveService(service, new NsdManager.ResolveListener() {
                @Override public void onResolveFailed(NsdServiceInfo s, int e) {}
                @Override public void onServiceResolved(NsdServiceInfo s) {
                    InetAddress a = s.getHost();
                    if (a != null) nsdAddress = a;
                }
            });
        } catch (RuntimeException ignored) {
        }
    }

    private void stopDiscovery() {
        if (nsd != null && discovery != null) {
            try { nsd.stopServiceDiscovery(discovery); } catch (RuntimeException ignored) {}
        }
        discovery = null;
        if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
    }
}
