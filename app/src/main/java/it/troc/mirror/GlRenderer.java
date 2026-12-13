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
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Riceve lo schermo catturato (tramite SurfaceTexture) e lo ridisegna con OpenGL sul display
 * dell'auto. Gestisce: adatta/riempi, ritaglio delle barre del telefono, zoom, sfondo sfocato.
 * Tutto il lavoro OpenGL avviene su un thread dedicato.
 *
 * Coordinate "normalizzate" = 0..1 sull'immagine intera del telefono, con l'origine in alto
 * a sinistra.
 */
final class GlRenderer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "TRocGl";
    static final float MAX_ZOOM = 5f;
    private static final int BLUR_W1 = 160, BLUR_W2 = 40;
    private static final float BLUR_DIM = 0.45f;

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
          + "uniform float uDim;\n"
          + "void main() { gl_FragColor = vec4(texture2D(sTex, vTex).rgb * uDim, 1.0); }\n";
    private static final String FRAG_2D =
            "precision mediump float;\n"
          + "varying vec2 vTex;\n"
          + "uniform sampler2D sTex;\n"
          + "uniform float uDim;\n"
          + "void main() { gl_FragColor = vec4(texture2D(sTex, vTex).rgb * uDim, 1.0); }\n";

    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    /** Capovolge verticalmente (le bitmap partono dall'alto, OpenGL dal basso). */
    private static final float[] FLIP = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};

    private final HandlerThread thread = new HandlerThread("TRocGl");
    private final Handler handler;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private EGLSurface carEgl = EGL14.EGL_NO_SURFACE;

    private int oesTex, msgTex, oesProgram, texProgram;
    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;
    private final float[] stMatrix = new float[16];

    // Sfondo sfocato: due passaggi di rimpicciolimento in texture fuori schermo.
    private final int[] blurTex = new int[2];
    private final int[] blurFbo = new int[2];
    private final int[] blurW = new int[2];
    private final int[] blurH = new int[2];

    private boolean live, hasFrame;
    private String[] message = {"T-Roc Mirror"};
    private boolean msgDirty = true;
    private int msgW, msgH;

    // Contatore fotogrammi per la diagnostica.
    private int frames;
    private long fpsStart = SystemClock.elapsedRealtime();
    private volatile int fps;

    // ---- Vista (protetta da viewLock, letta anche dal thread principale per i tocchi).
    private final Object viewLock = new Object();
    private int carW, carH;
    private int contentW = 1, contentH = 1;
    private boolean fill, blur;
    private float cropTop, cropBottom;
    private float zoom = 1f, zoomX, zoomY; // finestra di zoom: angolo in alto a sx, frazione 0..1

    private final FloatBuffer quadPos = floats(-1, -1, 1, -1, -1, 1, 1, 1);
    private final FloatBuffer fullTex = floats(0, 0, 1, 0, 0, 1, 1, 1);
    private final FloatBuffer srcTex = floats(0, 0, 1, 0, 0, 1, 1, 1);

    GlRenderer() {
        thread.start();
        handler = new Handler(thread.getLooper());
        runSync(this::initGl);
    }

    // ================================================================ API pubblica

    Surface getInputSurface() { return inputSurface; }

    int getFps() { return live ? fps : 0; }

    void setContentSize(int w, int h) {
        runSync(() -> {
            surfaceTexture.setDefaultBufferSize(w, h);
            synchronized (viewLock) {
                contentW = w;
                contentH = h;
            }
        });
    }

    void setCarOutput(Surface s, int w, int h) {
        runSync(() -> {
            EGL14.eglMakeCurrent(display, pbuffer, pbuffer, context);
            if (carEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, carEgl);
            carEgl = EGL14.EGL_NO_SURFACE;
            if (s != null && s.isValid()) {
                EGLSurface e = EGL14.eglCreateWindowSurface(
                        display, config, s, new int[]{EGL14.EGL_NONE}, 0);
                if (e == null || e == EGL14.EGL_NO_SURFACE) {
                    Log.e(TAG, "eglCreateWindowSurface: 0x" + Integer.toHexString(EGL14.eglGetError()));
                } else {
                    carEgl = e;
                }
            }
            synchronized (viewLock) {
                carW = w;
                carH = h;
            }
            msgDirty = true;
            drawCar();
        });
    }

    int[] getCarSize() {
        synchronized (viewLock) { return new int[]{carW, carH}; }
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
        synchronized (viewLock) { fill = b; resetZoomLocked(); }
        redraw();
    }

    void setBlur(boolean b) {
        synchronized (viewLock) { blur = b; }
        redraw();
    }

    /** Parte alta e bassa dell'immagine (0..1) da nascondere: barre del telefono. */
    void setCrop(float top, float bottom) {
        synchronized (viewLock) {
            cropTop = Math.max(0f, Math.min(0.3f, top));
            cropBottom = Math.max(0f, Math.min(0.3f, bottom));
        }
        redraw();
    }

    float getZoom() {
        synchronized (viewLock) { return zoom; }
    }

    void resetZoom() {
        synchronized (viewLock) { resetZoomLocked(); }
        redraw();
    }

    /** Zoom con due dita: il punto sotto le dita resta fermo. */
    void scale(float focusX, float focusY, float factor) {
        synchronized (viewLock) {
            float[] r = carRectLocked();
            if (r[2] <= 0 || r[3] <= 0) return;
            float fx = clamp01((focusX - r[0]) / r[2]);
            float fy = clamp01((focusY - r[1]) / r[3]);
            float w = 1f / zoom;
            float px = zoomX + fx * w, py = zoomY + fy * w;
            zoom = Math.max(1f, Math.min(MAX_ZOOM, zoom * factor));
            if (zoom < 1.02f) {
                resetZoomLocked();
            } else {
                float nw = 1f / zoom;
                zoomX = clamp(px - fx * nw, 0, 1 - nw);
                zoomY = clamp(py - fy * nw, 0, 1 - nw);
            }
        }
        redraw();
    }

    /**
     * Sposta la vista ingrandita. distanceX/Y in pixel dell'auto (vecchia - nuova posizione).
     * @return false se non c'è zoom (allora il trascinamento va inviato al telefono).
     */
    boolean pan(float distanceX, float distanceY) {
        synchronized (viewLock) {
            if (zoom <= 1f) return false;
            float[] r = carRectLocked();
            if (r[2] <= 0 || r[3] <= 0) return true;
            float w = 1f / zoom;
            zoomX = clamp(zoomX + distanceX / r[2] * w, 0, 1 - w);
            zoomY = clamp(zoomY + distanceY / r[3] * w, 0, 1 - w);
        }
        redraw();
        return true;
    }

    /** Punto del display auto -> coordinate normalizzate del telefono; null se fuori immagine. */
    float[] carToContent(float x, float y) {
        synchronized (viewLock) {
            float[] r = carRectLocked();
            if (r[2] <= 0 || r[3] <= 0) return null;
            float u = (x - r[0]) / r[2];
            float v = (y - r[1]) / r[3];
            if (u < 0 || u > 1 || v < 0 || v > 1) return null;
            float[] s = sourceLocked();
            return new float[]{s[0] + u * (s[2] - s[0]), s[1] + v * (s[3] - s[1])};
        }
    }

    /** Quanti pixel del telefono (in frazione 0..1) corrispondono a un pixel dell'auto. */
    float[] carPixelToContent() {
        synchronized (viewLock) {
            float[] r = carRectLocked();
            float[] s = sourceLocked();
            if (r[2] <= 0 || r[3] <= 0) return new float[]{0, 0};
            return new float[]{(s[2] - s[0]) / r[2], (s[3] - s[1]) / r[3]};
        }
    }

    // ================================================================ geometria

    private void resetZoomLocked() {
        zoom = 1f;
        zoomX = 0f;
        zoomY = 0f;
    }

    /** Parte dell'immagine mostrata: {x0, y0, x1, y1} normalizzati. */
    private float[] sourceLocked() {
        float ch = 1f - cropTop - cropBottom;
        float w = 1f / zoom;
        float x0 = zoomX * 1f;
        float y0 = cropTop + zoomY * ch;
        return new float[]{x0, y0, x0 + w, y0 + w * ch};
    }

    /** Dove disegnare sul display auto: {x, y, larghezza, altezza} in pixel, y dall'alto. */
    private float[] carRectLocked() {
        float[] s = sourceLocked();
        float sw = (s[2] - s[0]) * contentW, sh = (s[3] - s[1]) * contentH;
        return fitRect(carW, carH, sw, sh, fill);
    }

    private static float[] fitRect(int w, int h, float sw, float sh, boolean fill) {
        if (w <= 0 || h <= 0 || sw <= 0 || sh <= 0) return new float[]{0, 0, 0, 0};
        float k = fill ? Math.max(w / sw, h / sh) : Math.min(w / sw, h / sh);
        float dw = sw * k, dh = sh * k;
        return new float[]{(w - dw) / 2f, (h - dh) / 2f, dw, dh};
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(Math.max(min, max), v));
    }

    private static float clamp01(float v) { return clamp(v, 0f, 1f); }

    // ================================================================ disegno (thread GL)

    private void redraw() { handler.post(this::drawCar); }

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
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
        frames++;
        long now = SystemClock.elapsedRealtime();
        if (now - fpsStart >= 1000) {
            fps = Math.round(frames * 1000f / (now - fpsStart));
            frames = 0;
            fpsStart = now;
        }
        drawCar();
    }

    private void drawCar() {
        int w, h;
        float[] src, rect;
        boolean useBlur;
        synchronized (viewLock) {
            w = carW;
            h = carH;
            src = sourceLocked();
            rect = carRectLocked();
            useBlur = blur && !fill;
        }
        if (carEgl == EGL14.EGL_NO_SURFACE || w <= 0 || h <= 0) return;
        if (!EGL14.eglMakeCurrent(display, carEgl, carEgl, context)) return;

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, w, h);
        GLES20.glClearColor(0f, 0f, 0f, 1f);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);

        if (live && hasFrame) {
            setSourceTex(src);
            if (useBlur && (rect[2] < w - 1 || rect[3] < h - 1)) drawBlurBackground(w, h, src);
            GLES20.glViewport(Math.round(rect[0]), Math.round(h - rect[1] - rect[3]),
                    Math.round(rect[2]), Math.round(rect[3]));
            drawQuad(oesProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, stMatrix, srcTex, 1f);
        } else if (!live) {
            updateMessageTexture(w, h);
            drawQuad(texProgram, GLES20.GL_TEXTURE_2D, msgTex, FLIP, fullTex, 1f);
        }
        EGL14.eglSwapBuffers(display, carEgl);
    }

    /** Immagine ingrandita a tutto schermo, rimpicciolita due volte (= sfocata) e scurita. */
    private void drawBlurBackground(int w, int h, float[] src) {
        int contentWv, contentHv;
        synchronized (viewLock) { contentWv = contentW; contentHv = contentH; }
        ensureBlurTargets(w, h);
        // Passo 1: immagine -> texture piccola, in modalità "riempi".
        float sw = (src[2] - src[0]) * contentWv, sh = (src[3] - src[1]) * contentHv;
        float[] r = fitRect(blurW[0], blurH[0], sw, sh, true);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFbo[0]);
        GLES20.glViewport(Math.round(r[0]), Math.round(r[1]), Math.round(r[2]), Math.round(r[3]));
        drawQuad(oesProgram, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, stMatrix, srcTex, 1f);
        // Passo 2: ancora più piccola.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFbo[1]);
        GLES20.glViewport(0, 0, blurW[1], blurH[1]);
        drawQuad(texProgram, GLES20.GL_TEXTURE_2D, blurTex[0], IDENTITY, fullTex, 1f);
        // Passo 3: ingrandita sul display, scurita.
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glViewport(0, 0, w, h);
        drawQuad(texProgram, GLES20.GL_TEXTURE_2D, blurTex[1], IDENTITY, fullTex, BLUR_DIM);
    }

    private void ensureBlurTargets(int w, int h) {
        int w1 = BLUR_W1, h1 = Math.max(1, Math.round(BLUR_W1 * h / (float) w));
        int w2 = BLUR_W2, h2 = Math.max(1, Math.round(BLUR_W2 * h / (float) w));
        if (blurFbo[0] != 0 && blurW[0] == w1 && blurH[0] == h1) return;
        if (blurFbo[0] != 0) {
            GLES20.glDeleteFramebuffers(2, blurFbo, 0);
            GLES20.glDeleteTextures(2, blurTex, 0);
        }
        GLES20.glGenTextures(2, blurTex, 0);
        GLES20.glGenFramebuffers(2, blurFbo, 0);
        int[][] sizes = {{w1, h1}, {w2, h2}};
        for (int i = 0; i < 2; i++) {
            blurW[i] = sizes[i][0];
            blurH[i] = sizes[i][1];
            setupTexture(GLES20.GL_TEXTURE_2D, blurTex[i]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, blurW[i], blurH[i], 0,
                    GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, blurFbo[i]);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0,
                    GLES20.GL_TEXTURE_2D, blurTex[i], 0);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }

    /** Coordinate texture per mostrare solo la parte src {x0,y0,x1,y1} (y dall'alto). */
    private void setSourceTex(float[] s) {
        srcTex.position(0);
        srcTex.put(new float[]{
                s[0], 1 - s[3],
                s[2], 1 - s[3],
                s[0], 1 - s[1],
                s[2], 1 - s[1]});
        srcTex.position(0);
    }

    private void updateMessageTexture(int w, int h) {
        if (!msgDirty && msgW == w && msgH == h) return;
        msgDirty = false;
        msgW = w;
        msgH = h;
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        c.drawColor(Color.BLACK);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTextAlign(Paint.Align.CENTER);
        float size = Math.max(16f, h / 18f);
        float lineH = size * 1.6f;
        float y = h / 2f - (message.length - 1) * lineH / 2f;
        for (int i = 0; i < message.length; i++) {
            p.setTextSize(i == 0 ? size * 1.4f : size);
            p.setFakeBoldText(i == 0);
            c.drawText(message[i], w / 2f, y + i * lineH, p);
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, msgTex);
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0);
        bmp.recycle();
    }

    private void drawQuad(int program, int target, int tex, float[] texMatrix,
                          FloatBuffer texCoords, float dim) {
        GLES20.glUseProgram(program);
        int aPos = GLES20.glGetAttribLocation(program, "aPos");
        int aTex = GLES20.glGetAttribLocation(program, "aTex");
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(target, tex);
        GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "sTex"), 0);
        GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uDim"), dim);
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(program, "uTexM"), 1, false, texMatrix, 0);
        quadPos.position(0);
        texCoords.position(0);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quadPos);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, texCoords);
        GLES20.glEnableVertexAttribArray(aTex);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glDisableVertexAttribArray(aPos);
        GLES20.glDisableVertexAttribArray(aTex);
    }

    // ================================================================ inizializzazione

    private void initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        EGL14.eglInitialize(display, version, 0, version, 1);
        int[] attribs = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0);
        config = configs[0];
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
