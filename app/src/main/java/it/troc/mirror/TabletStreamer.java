package it.troc.mirror;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.util.Log;
import android.view.Surface;

import java.io.BufferedOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Invia lo schermo al tablet via Wi-Fi (rete o hotspot del telefono) come video H.264.
 *
 * Protocollo (TCP, porta {@link #PORT}), ogni pacchetto:
 *   byte tipo (0 = configurazione codec, 1 = fotogramma), int larghezza, int altezza,
 *   long tempo in microsecondi, int lunghezza, poi i dati.
 * Il tablet trova il telefono da solo con il servizio di rete {@link #SERVICE_TYPE}.
 */
final class TabletStreamer {
    static final int PORT = 27183;
    static final String SERVICE_TYPE = "_trocmirror._tcp";
    private static final String TAG = "TRocTablet";

    private final Context ctx;
    private final GlRenderer renderer;
    /** Tutte le operazioni di controllo girano qui, una alla volta. */
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private volatile boolean running;
    private int width, height;

    private ServerSocket server;
    private NsdManager nsd;
    private NsdManager.RegistrationListener registration;

    private Socket client;
    private MediaCodec encoder;
    private Surface encoderInput;
    private Thread drainThread;

    TabletStreamer(Context ctx, GlRenderer renderer, int width, int height) {
        this.ctx = ctx.getApplicationContext();
        this.renderer = renderer;
        this.width = width;
        this.height = height;
    }

    void start() {
        running = true;
        Thread accept = new Thread(this::acceptLoop, "TRocAccept");
        accept.start();
        registerNsd();
    }

    void stop() {
        running = false;
        unregisterNsd();
        worker.execute(() -> {
            disconnect();
            closeQuietly(server);
        });
        worker.shutdown();
    }

    void setSize(int w, int h) {
        worker.execute(() -> {
            width = w;
            height = h;
            if (client != null) {
                // Se il vecchio invio non si è chiuso in tempo, meglio ricollegarsi da capo
                // che mescolare due flussi video sullo stesso collegamento.
                if (stopEncoder()) startEncoder(); else disconnect();
            }
        });
    }

    private void acceptLoop() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(PORT));
            server = ss;
            if (!running) { closeQuietly(ss); return; }
            while (running) {
                Socket s = ss.accept();
                s.setTcpNoDelay(true);
                worker.execute(() -> {
                    if (!running) { closeQuietly(s); return; }
                    disconnect();
                    client = s;
                    startEncoder();
                });
            }
        } catch (IOException e) {
            if (running) Log.w(TAG, "server", e);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            // Streamer già fermato.
        }
    }

    // ---------------------------------------------------------------- encoder

    private void startEncoder() {
        Socket s = client;
        if (s == null) return;
        try {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 6_000_000);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            f.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L);
            MediaCodec enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface input = enc.createInputSurface();
            enc.start();
            encoder = enc;
            encoderInput = input;
            renderer.setEncoderOutput(input, width, height);

            DataOutputStream out = new DataOutputStream(
                    new BufferedOutputStream(s.getOutputStream(), 1 << 16));
            int w = width, h = height;
            drainThread = new Thread(() -> drain(enc, out, w, h), "TRocEncoder");
            drainThread.start();
        } catch (IOException | RuntimeException e) {
            Log.e(TAG, "encoder", e);
            disconnect();
        }
    }

    private void drain(MediaCodec enc, DataOutputStream out, int w, int h) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] chunk = new byte[0];
        try {
            while (true) {
                int idx = enc.dequeueOutputBuffer(info, 100_000);
                if (idx < 0) continue;
                ByteBuffer b = enc.getOutputBuffer(idx);
                if (b != null && info.size > 0) {
                    if (chunk.length < info.size) chunk = new byte[info.size];
                    b.position(info.offset);
                    b.get(chunk, 0, info.size);
                    boolean config = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    out.writeByte(config ? 0 : 1);
                    out.writeInt(w);
                    out.writeInt(h);
                    out.writeLong(info.presentationTimeUs);
                    out.writeInt(info.size);
                    out.write(chunk, 0, info.size);
                    out.flush();
                }
                enc.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
        } catch (IOException e) {
            // Il tablet si è scollegato.
            try {
                worker.execute(() -> { if (encoder == enc) disconnect(); });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
            }
        } catch (IllegalStateException e) {
            // Encoder fermato: uscita normale.
        }
    }

    /** @return true se il thread di invio si è fermato del tutto. */
    private boolean stopEncoder() {
        renderer.setEncoderOutput(null, 0, 0);
        MediaCodec enc = encoder;
        encoder = null;
        if (enc != null) {
            try { enc.stop(); } catch (RuntimeException ignored) {}
        }
        boolean clean = true;
        if (drainThread != null) {
            try { drainThread.join(1000); } catch (InterruptedException ignored) {}
            clean = !drainThread.isAlive();
            drainThread = null;
        }
        if (enc != null) enc.release();
        if (encoderInput != null) {
            encoderInput.release();
            encoderInput = null;
        }
        return clean;
    }

    private void disconnect() {
        Socket s = client;
        client = null;
        closeQuietly(s); // sblocca anche un'eventuale scrittura in corso
        stopEncoder();
    }

    // ---------------------------------------------------------------- scoperta in rete

    private void registerNsd() {
        try {
            nsd = ctx.getSystemService(NsdManager.class);
            NsdServiceInfo info = new NsdServiceInfo();
            info.setServiceName("T-Roc Mirror");
            info.setServiceType(SERVICE_TYPE);
            info.setPort(PORT);
            registration = new NsdManager.RegistrationListener() {
                @Override public void onRegistrationFailed(NsdServiceInfo i, int err) {
                    Log.w(TAG, "NSD registrazione fallita " + err);
                }
                @Override public void onUnregistrationFailed(NsdServiceInfo i, int err) {}
                @Override public void onServiceRegistered(NsdServiceInfo i) {}
                @Override public void onServiceUnregistered(NsdServiceInfo i) {}
            };
            nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, registration);
        } catch (RuntimeException e) {
            Log.w(TAG, "NSD", e);
            registration = null;
        }
    }

    private void unregisterNsd() {
        if (nsd != null && registration != null) {
            try { nsd.unregisterService(registration); } catch (RuntimeException ignored) {}
        }
        registration = null;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (IOException ignored) {}
    }
}
