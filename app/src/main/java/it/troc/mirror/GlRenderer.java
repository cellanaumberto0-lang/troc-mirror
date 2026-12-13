package it.troc.mirror;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Riceve lo schermo catturato (tramite SurfaceTexture) e lo ridisegna con OpenGL:
 * - sul display dell'auto, in modalità "adatta" o "riempi";
 * - sulla superficie dell'encoder video che lo invia al tablet.
 * Tutto il lavoro OpenGL avviene su un thread dedicato.
 */
final class GlRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "TRocGl";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    private static final String VERTEX =
            "attribute vec4 aPos;\n"
          + "attribute vec4 aTex;\n"
          + "uniform mat4 uTexM;\n"
          + "varying vec2 vTex;\n"
          + "void main() {\n"
          + "  gl_Position = aPos;\n"
          + "  vTex = (uTexM * aTex).xy;\n"
          + "}\n";
    private static final String FRAG_OES =
            "#extension GL_OES_EGL_image_external : require\n"
          + "precision mediump float;\n"
          + "varying vec2 vTex;\n"
          + "uniform samplerExternalOES sTex;\n"
          + "void main() { gl_FragColor = texture2D(sTex, vTex); }\n";
    private static final String FRAG_2D =
            "precision mediump float;\n"
          + "varying vec2 vTex;\n"
          + "uniform sampler2D sTex;\n"
          + "void main() { gl_FragColor = texture2D(sTex, vTex); }\n";

    private final HandlerThread thread = new HandlerThread("TRocGl");
    private final Handler handler;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private EGLSurface carEgl = EGL14.EGL_NO_SURFACE;
    private EGLSurface encEgl = EGL14.EGL_NO_SURFACE;
    private volatile int carW, carH;
    private int encW, encH;

    private int oesTex, msgTex, oesProgram, texProgram;
    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;
    private final float[] stMatrix = new float[16];
    /** Capovolge verticalmente la texture del messaggio (le bitmap partono dall'alto). */
    private static final float[] FLIP = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};

    private volatile int contentW = 1, contentH = 1;
    private volatile boolean fill;
    private boolean live, hasFrame;
    private String[] message = {"T-Roc Mirror"};
    private boolean msgDirty = true;
    private int msgW, msgH;

    private final FloatBuffer quadPos = floats(-1, -1, 1, -1, -1, 1, 1, 1);
    private final FloatBuffer quadTex = floats(0, 0, 1, 0, 0, 1, 1, 1);

    GlRenderer() {
        thread.start();
        handler = new Handler(thread.getLooper());
        runSync(this::initGl);
    }

    // ---------------------------------------------------------------- API pubblica

    /** Superficie su cui la VirtualDisplay della cattura deve disegnare. */
    Surface getInputSurface() { return inputSurface; }

    void setContentSize(int w, int h) {
        runSync(() -> {
            surfaceTexture.setDefaultBufferSize(w, h);
            contentW = w;
            contentH = h;
        });
    }

    void setCarOutput(Surface s, int w, int h) {
        runSync(() -> {
            carEgl = replaceWindow(carEgl, s);
            carW = w;
            carH = h;
            msgDirty = true;
            drawCar();
        });
    }

    void setEncoderOutput(Surface s, int w, int h) {
        runSync(() -> {
            encEgl = replaceWindow(encEgl, s);
            encW = w;
            encH = h;
        });
    }

    void setLive(boolean b) {
        runSync(() -> {
            live = b;
            if (!b) hasFrame = false;
            drawCar();
        });
    }

    void setMessage(String... lines) {
        handler.post(() -> {
            message = lines;
            msgDirty = true;
            drawCar();
        });
    }

    void setFill(boolean b) {
        fill = b;
        handler.post(this::drawCar);
    }

    /**
     * Converte un punto del display dell'auto in coordinate relative (0..1) dell'immagine del
     * telefono. Restituisce null se il punto cade fuori dall'immagine (bande nere).
     */
    float[] carToContent(float x, float y) {
        float[] r = contentRect(carW, carH);
        if (r[2] <= 0 || r[3] <= 0) return null;
        float u = (x - r[0]) / r[2];
        float v = (y - r[1]) / r[3];
        if (u < 0 || u > 1 || v < 0 || v > 1) return null;
        return new float[]{u, v};
    }

    /** Dimensioni (larghezza, altezza) dell'immagine del telefono come appare sul display auto. */
    float[] contentSizeOnCar() {
        float[] r = contentRect(carW, carH);
        return new float[]{r[2], r[3]};
    }

    // ---------------------------------------------------------------- interno

    /** {x, y, larghezza, altezza} dell'immagine dentro un'uscita w x h. */
    private float[] contentRect(int w, int h) {
        float cw = contentW, ch = contentH;
        if (w <= 0 || h <= 0 || cw <= 0 || ch <= 0) return new float[]{0, 0, 0, 0};
        float s = fill ? Math.max(w / cw, h / ch) : Math.min(w / cw, h / ch);
        float dw = cw * s, dh = ch * s;
        return new float[]{(w - dw) / 2f, (h - dh) / 2f, dw, dh};
    }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        // Siamo sul thread GL (listener registrato con il suo handler).
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context);
        try {
            st.updateTexImage();
        } catch (RuntimeException e) {
            Log.w(TAG, "updateTexImage", e);
            return;
        }
        st.getTransformMatrix(stMatrix);
        if (!live) return;
        hasFrame = true;
        drawCar();
        drawEncoder(st.getTimestamp());
    }

    private void drawCar() {
        if (carEgl == EGL14.EGL_NO_SURFACE || carW <= 0 || carH <= 0) return;
        if (!EGL14.eglMakeCurrent(display, carEgl, carEgl, context)) return;
        GLES20.glViewport(0, 0, carW, carH);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        if (live && hasFrame) {
            float[] r = contentRect(carW, carH);
            GLES20.glViewport(Math.round(r[0]), Math.round(r[1]), Math.round(r[2]), Math.round(r[3]));
            drawQuad(oesProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, stMatrix);
        } else if (!live) {
            updateMessageTexture();
            drawQuad(texProgram, GLES20.GL_TEXTURE_2D, msgTex, FLIP);
        }
        EGL14.eglSwapBuffers(display, carEgl);
    }

    private void drawEncoder(long timestampNs) {
        if (encEgl == EGL14.EGL_NO_SURFACE || encW <= 0 || encH <= 0) return;
        if (!EGL14.eglMakeCurrent(display, encEgl, encEgl, context)) return;
        GLES20.glViewport(0, 0, encW, encH);
        drawQuad(oesProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, stMatrix);
        EGLExt.eglPresentationTimeANDROID(display, encEgl, timestampNs);
        EGL14.eglSwapBuffers(display, encEgl);
    }

    private void updateMessageTexture() {
        if (!msgDirty && msgW == carW && msgH == carH) return;
        msgDirty = false;
        msgW = carW;
        msgH = carH;
        Bitmap bmp = Bitmap.createBitmap(carW, carH, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.BLACK);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.CENTER);
        float size = Math.max(16f, carH / 18f);
        float lineH = size * 1.6f;
        float y = carH / 2f - (message.length - 1) * lineH / 2f;
        for (int i = 0; i < message.length; i++) {
            p.setTextSize(i == 0 ? size * 1.4f : size);
            p.setFakeBoldText(i == 0);
            c.drawText(message[i], carW / 2f, y + i * lineH, p);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, msgTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
    }

    private void drawQuad(int program, int target, int tex, float[] texMatrix) {
        GLES20.glUseProgram(program);
        int aPos = GLES20.glGetAttribLocation(program, "aPos");
        int aTex = GLES20.glGetAttribLocation(program, "aTex");
        int uTexM = GLES20.glGetUniformLocation(program, "uTexM");
        int sTex = GLES20.glGetUniformLocation(program, "sTex");
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(target, tex);
        GLES20.glUniform1i(sTex, 0);
        GLES20.glUniformMatrix4fv(uTexM, 1, false, texMatrix, 0);
        quadPos.position(0);
        quadTex.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadPos);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, quadTex);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    private EGLSurface replaceWindow(EGLSurface old, Surface s) {
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context);
        if (old != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, old);
        if (s == null || !s.isValid()) return EGL14.EGL_NO_SURFACE;
        EGLSurface e = EGL14.eglCreateWindowSurface(
                display, config, s, new int[]{EGL14.EGL_NONE}, 0);
        if (e == null || e == EGL14.EGL_NO_SURFACE) {
            Log.e(TAG, "eglCreateWindowSurface fallita: 0x" + Integer.toHexString(EGL14.eglGetError()));
            return EGL14.EGL_NO_SURFACE;
        }
        return e;
    }

    private void initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        EGL14.eglInitialize(display, version, 0, version, 1);
        config = chooseConfig(true);
        if (config == null) config = chooseConfig(false);
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        pbuffer = EGL14.eglCreatePbufferSurface(display, config,
                new int[]{EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context);

        oesProgram = buildProgram(VERTEX, FRAG_OES);
        texProgram = buildProgram(VERTEX, FRAG_2D);

        int[] t = new int[2];
        GLES20.glGenTextures(2, t, 0);
        oesTex = t[0];
        msgTex = t[1];
        setupTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex);
        setupTexture(GLES20.GL_TEXTURE_2D, msgTex);

        surfaceTexture = new SurfaceTexture(oesTex);
        surfaceTexture.setOnFrameAvailableListener(this, handler);
        inputSurface = new Surface(surfaceTexture);
    }

    private EGLConfig chooseConfig(boolean recordable) {
        int[] attribs = recordable
                ? new int[]{
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE}
                : new int[]{
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                    EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
            return null;
        }
        return configs[0];
    }

    private static void setupTexture(int target, int tex) {
        GLES20.glBindTexture(target, tex);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    }

    private static int buildProgram(String vs, String fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs));
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs));
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("link: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("shader: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private static FloatBuffer floats(float... v) {
        FloatBuffer b = ByteBuffer.allocateDirect(v.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(v).position(0);
        return b;
    }

    /** Esegue sul thread GL e aspetta la fine (serve quando una superficie sta per sparire). */
    private void runSync(Runnable r) {
        if (Looper.myLooper() == thread.getLooper()) {
            r.run();
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            try { r.run(); } finally { done.countDown(); }
        });
        try {
            done.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
