package com.cadlite.viewer;

import android.opengl.GLES20;
import android.opengl.GLSurfaceView;

import com.cadlite.viewer.core.Drawing;
import com.cadlite.viewer.core.Geo;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * GPU renderer. All geometry is uploaded once into vertex buffers; each frame only sends a
 * 4-float transform and issues one draw call per (layer, color) chunk. Pan/zoom cost is
 * therefore independent of how much the CPU had to tessellate.
 */
public final class GlRenderer implements GLSurfaceView.Renderer {

    public interface FrameListener { void onFrame(long nanos); }

    private static final String VS =
            "attribute vec2 aPos;\n" +
            "uniform vec4 uXf;\n" +
            "void main(){ gl_Position = vec4(aPos.x*uXf.x+uXf.z, aPos.y*uXf.y+uXf.w, 0.0, 1.0); }\n";
    private static final String FS =
            "precision mediump float;\n" +
            "uniform vec4 uColor;\n" +
            "void main(){ gl_FragColor = uColor; }\n";

    private static final String TVS =
            "attribute vec2 aPos;\n" +
            "attribute vec2 aUv;\n" +
            "uniform vec4 uXf;\n" +
            "varying vec2 vUv;\n" +
            "void main(){ vUv = aUv; gl_Position = vec4(aPos.x*uXf.x+uXf.z, aPos.y*uXf.y+uXf.w, 0.0, 1.0); }\n";
    private static final String TFS =
            "precision mediump float;\n" +
            "varying vec2 vUv;\n" +
            "uniform sampler2D uTex;\n" +
            "void main(){ gl_FragColor = texture2D(uTex, vUv); }\n";

    /** Like VS, with an extra 2D affine transform (live preview of move/rotate/mirror). */
    private static final String HVS =
            "attribute vec2 aPos;\n" +
            "uniform vec4 uXf;\n" +
            "uniform vec3 uR0;\n" +
            "uniform vec3 uR1;\n" +
            "void main(){ vec3 p = vec3(aPos, 1.0); vec2 q = vec2(dot(uR0, p), dot(uR1, p));\n" +
            " gl_Position = vec4(q.x*uXf.x+uXf.z, q.y*uXf.y+uXf.w, 0.0, 1.0); }\n";

    private static final int CHUNK_TRI_FLOATS = 6 * 4096;
    /** Largest overview-cache texture side, in texels. */
    private static final int CACHE_MAX = 4096;
    private static final int GL_DEPTH24_STENCIL8_OES = 0x88F0;

    /** A contiguous range of vertices drawn with one color. */
    private static final class Range {
        int layer, color, first, count;
        float minX, minY, maxX, maxY;
        boolean inCache; // fully inside the overview-cache rectangle
    }

    /** Non-convex or holed fill drawn with the stencil even-odd technique. */
    private static final class StencilFill {
        int layer, color;
        int[] loopFirst, loopCount;
        int quadFirst;
        float minX, minY, maxX, maxY;
        boolean inCache;
    }

    private final Viewport vp;
    private volatile Drawing pending;
    private volatile boolean dark = true;
    public volatile FrameListener frameListener;
    public volatile long frames;

    private Drawing scene;
    private boolean uploaded;
    /** Set if the drawing was too large to upload completely. */
    public volatile boolean uploadFailed;
    private int prog, aPos, uXf, uColor;
    /** GPU copy of one Drawing. */
    private static final class Scene {
        Drawing d;
        final int[] vbo = new int[3]; // lines, triangles, stencil fans
        final List<Range> lines = new ArrayList<>(), tris = new ArrayList<>();
        final List<StencilFill> sfills = new ArrayList<>();
        boolean uploaded = true;
        void clear() { lines.clear(); tris.clear(); sfills.clear(); }
    }
    private final Scene main = new Scene();
    /** Editing: edited objects, and the highlighted selection. Always drawn on top of the main scene. */
    private final Scene over = new Scene(), hi = new Scene();
    private final Object lock = new Object();
    private Drawing nextOver, nextHi;
    private boolean overChanged, hiChanged;
    private volatile int hiColor;
    private volatile float[] hiXf;
    private volatile boolean mainDirty;
    private int hprog, hXf, hR0, hR1, hColor, colorLoc, forceColor;

    /** Replaces the layer of edited objects (null = none). */
    public void setOverlay(Drawing d) { synchronized (lock) { nextOver = d; overChanged = true; } contentVersion++; }
    /** Replaces the highlighted objects, drawn in one colour (null = none), and resets the preview transform. */
    public void setHighlight(Drawing d, int argb) { synchronized (lock) { nextHi = d; hiChanged = true; hiColor = argb; hiXf = null; } }
    /** Live preview: draws the highlight transformed by {a,b,c,d,e,f} (null = in place). */
    public void setHighlightTransform(float[] m) { hiXf = m; }
    /** Objects were erased from the main drawing: refresh the changed parts of its buffers. */
    public void refreshMain() { mainDirty = true; contentVersion++; }

    private int width = 1, height = 1;
    private final float[] st = new float[3];

    // Overview cache: the whole drawing rendered once into a mipmapped texture. Used whenever the
    // view is zoomed out far enough that one texel covers at least one screen pixel.
    private int tprog, taPos, taUv, tuXf, tuTex;
    private final int[] fbo = new int[1], tex = new int[1], rb = new int[1];
    private boolean cacheTried, cacheOk, cacheValid;
    private int texW, texH, cacheVersion = -1;
    private float cx0, cy0, cx1, cy1;
    private volatile int contentVersion;
    private FloatBuffer quad;
    /** True when the last frame used the overview cache (for diagnostics). */
    public volatile boolean lastFrameCached;
    /** Benchmark switch: never use the overview cache. */
    public volatile boolean cacheDisabled;
    /** True while the user is panning/zooming. */
    public volatile boolean interacting;
    /**
     * Set when full-geometry frames are too slow on this GPU while moving. Only then is the
     * overview cache used, and only during motion: a still view is always drawn from the real
     * geometry, so lines stay crisp.
     */
    public volatile boolean slowGpu;
    private long prevFrameStart;
    private boolean prevFrameGeometry;
    private float frameEma;
    private int frameSamples;
    private static final float SLOW_FRAME_MS = 28f;

    public GlRenderer(Viewport vp) { this.vp = vp; }

    public void setDrawing(Drawing d) {
        if (d == null) clearPending = true; else pending = d;
        setOverlay(null); setHighlight(null, 0);
        slowGpu = false; frameSamples = 0; frameEma = 0;
    }
    private volatile boolean clearPending;
    public void setDark(boolean d) { dark = d; contentVersion++; }
    /** Layer visibility changed: the overview cache must be redrawn. */
    public void invalidateCache() { contentVersion++; }

    // ------------------------------------------------------------------ lifecycle
    @Override
    public void onSurfaceCreated(GL10 unused, EGLConfig cfg) {
        prog = link(compile(GLES20.GL_VERTEX_SHADER, VS), compile(GLES20.GL_FRAGMENT_SHADER, FS));
        hprog = link(compile(GLES20.GL_VERTEX_SHADER, HVS), compile(GLES20.GL_FRAGMENT_SHADER, FS));
        hXf = GLES20.glGetUniformLocation(hprog, "uXf");
        hR0 = GLES20.glGetUniformLocation(hprog, "uR0");
        hR1 = GLES20.glGetUniformLocation(hprog, "uR1");
        hColor = GLES20.glGetUniformLocation(hprog, "uColor");
        aPos = GLES20.glGetAttribLocation(prog, "aPos");
        uXf = GLES20.glGetUniformLocation(prog, "uXf");
        uColor = GLES20.glGetUniformLocation(prog, "uColor");
        tprog = link(compile(GLES20.GL_VERTEX_SHADER, TVS), compile(GLES20.GL_FRAGMENT_SHADER, TFS));
        taPos = GLES20.glGetAttribLocation(tprog, "aPos");
        taUv = GLES20.glGetAttribLocation(tprog, "aUv");
        tuXf = GLES20.glGetUniformLocation(tprog, "uXf");
        tuTex = GLES20.glGetUniformLocation(tprog, "uTex");
        for (Scene q : new Scene[]{main, over, hi}) { GLES20.glGenBuffers(3, q.vbo, 0); q.uploaded = q.d == null; }
        GLES20.glDisable(GLES20.GL_DEPTH_TEST);
        GLES20.glDisable(GLES20.GL_DITHER);
        uploaded = false; // context is new: buffers must be re-uploaded
        cacheTried = cacheOk = cacheValid = false;
    }

    @Override
    public void onSurfaceChanged(GL10 unused, int w, int h) {
        width = Math.max(1, w);
        height = Math.max(1, h);
        GLES20.glViewport(0, 0, w, h);
    }

    @Override
    public void onDrawFrame(GL10 unused) {
        long t0 = System.nanoTime();
        // Measure throughput of full-geometry frames during continuous interaction.
        if (interacting && prevFrameGeometry && prevFrameStart != 0) {
            float ms = (t0 - prevFrameStart) / 1e6f;
            if (ms < 500) {
                frameEma = frameSamples == 0 ? ms : frameEma * 0.8f + ms * 0.2f;
                if (++frameSamples >= 8 && frameEma > SLOW_FRAME_MS) slowGpu = true;
            }
        }
        prevFrameStart = interacting ? t0 : 0;
        if (clearPending) {
            // Drop the old drawing and its GPU buffers before a new one is loaded.
            clearPending = false;
            scene = null;
            main.clear();
            main.d = null;
            for (int b : main.vbo) {
                GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, b);
                GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, 4, null, GLES20.GL_STATIC_DRAW);
            }
            cacheValid = false;
            uploadFailed = false;
        }
        Drawing p = pending;
        if (p != null) { pending = null; scene = p; uploaded = false; }
        synchronized (lock) {
            if (overChanged) { over.d = nextOver; nextOver = null; over.uploaded = false; overChanged = false; }
            if (hiChanged) { hi.d = nextHi; nextHi = null; hi.uploaded = false; hiChanged = false; }
        }
        if (mainDirty) {
            mainDirty = false;
            if (scene != null && uploaded) refresh();
        }
        for (Scene q : new Scene[]{over, hi}) {
            if (q.uploaded) continue;
            q.clear();
            try { if (q.d != null) upload(q); } catch (OutOfMemoryError oom) { q.clear(); uploadFailed = true; }
            q.uploaded = true;
        }
        if (scene != null && !uploaded) {
            try {
                main.d = scene;
                planMain(scene);
                upload(main);
            } catch (OutOfMemoryError oom) {
                // Not enough memory for the vertex buffers: keep the app alive with what was uploaded.
                android.util.Log.w("CadLite", "GPU upload out of memory", oom);
                uploadFailed = true;
            }
            uploaded = true;
        }

        boolean dk = dark;
        if (dk) GLES20.glClearColor(0x1E / 255f, 0x1E / 255f, 0x1E / 255f, 1);
        else GLES20.glClearColor(1, 1, 1, 1);
        GLES20.glClearStencil(0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_STENCIL_BUFFER_BIT);
        Drawing d = scene;
        if (d != null) {
            vp.get(st);
            float sc = st[0], tx = st[1], ty = st[2];
            float vx0 = -tx / sc, vx1 = (width - tx) / sc, vy0 = (ty - height) / sc, vy1 = ty / sc;
            float texelsPerUnit = cacheOk || !cacheTried ? texW / Math.max(cx1 - cx0, 1e-9f) : 0;
            boolean useCache = !cacheDisabled && slowGpu && interacting && sc <= texelsPerUnit;
            if (useCache && (!cacheValid || cacheVersion != contentVersion)) useCache = buildCache(d, dk);
            GLES20.glUseProgram(prog);
            GLES20.glUniform4f(uXf, 2 * sc / width, 2 * sc / height, 2 * tx / width - 1, 1 - 2 * ty / height);
            if (useCache) {
                drawCacheQuad(sc, tx, ty);
                GLES20.glUseProgram(prog);
            }
            colorLoc = uColor;
            drawScene(main, dk, vx0, vy0, vx1, vy1, 1 / sc, useCache);
            if (over.d != null) drawScene(over, dk, vx0, vy0, vx1, vy1, 1 / sc, false);
            if (hi.d != null) {
                float[] m = hiXf;
                GLES20.glUseProgram(hprog);
                GLES20.glUniform4f(hXf, 2 * sc / width, 2 * sc / height, 2 * tx / width - 1, 1 - 2 * ty / height);
                if (m == null) { GLES20.glUniform3f(hR0, 1, 0, 0); GLES20.glUniform3f(hR1, 0, 1, 0); }
                else { GLES20.glUniform3f(hR0, m[0], m[2], m[4]); GLES20.glUniform3f(hR1, m[1], m[3], m[5]); }
                colorLoc = hColor;
                forceColor = hiColor;
                GLES20.glLineWidth(3);
                float big = Float.MAX_VALUE;
                if (m == null) drawScene(hi, dk, vx0, vy0, vx1, vy1, 1 / sc, false);
                else drawScene(hi, dk, -big, -big, big, big, 1 / sc, false);
                GLES20.glLineWidth(1);
                forceColor = 0;
            }
            lastFrameCached = useCache;
            prevFrameGeometry = !useCache;
        }
        frames++;
        FrameListener fl = frameListener;
        if (fl != null) fl.onFrame(System.nanoTime() - t0);
    }

    /** Draws fills then lines. With skipCached, only geometry outside the cache rectangle is drawn. */
    private void drawScene(Scene q, boolean dk, float vx0, float vy0, float vx1, float vy1, float px, boolean skipCached) {
        Drawing d = q.d;
        if (d == null) return;
        boolean[] vis = d.layerVisible;
        GLES20.glEnableVertexAttribArray(aPos);
        // 1. convex fills (batched triangles)
        bind(q.vbo[1]);
        for (Range r : q.tris) {
            if ((skipCached && r.inCache) || !vis[r.layer] || out(r, vx0, vy0, vx1, vy1)) continue;
            color(d.resolve(r.color, r.layer, dk));
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, r.first, r.count);
        }
        // 2. other fills via stencil even-odd
        if (!q.sfills.isEmpty()) {
            bind(q.vbo[2]);
            GLES20.glEnable(GLES20.GL_STENCIL_TEST);
            GLES20.glStencilMask(1);
            for (StencilFill f : q.sfills) {
                if ((skipCached && f.inCache) || !vis[f.layer]) continue;
                if (f.maxX < vx0 || f.minX > vx1 || f.maxY < vy0 || f.minY > vy1) continue;
                if (f.maxX - f.minX < px && f.maxY - f.minY < px) continue; // sub-pixel
                GLES20.glColorMask(false, false, false, false);
                GLES20.glStencilFunc(GLES20.GL_ALWAYS, 0, 1);
                GLES20.glStencilOp(GLES20.GL_KEEP, GLES20.GL_KEEP, GLES20.GL_INVERT);
                for (int i = 0; i < f.loopFirst.length; i++)
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, f.loopFirst[i], f.loopCount[i]);
                GLES20.glColorMask(true, true, true, true);
                GLES20.glStencilFunc(GLES20.GL_EQUAL, 1, 1);
                GLES20.glStencilOp(GLES20.GL_ZERO, GLES20.GL_ZERO, GLES20.GL_ZERO);
                color(d.resolve(f.color, f.layer, dk));
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, f.quadFirst, 4);
            }
            GLES20.glDisable(GLES20.GL_STENCIL_TEST);
        }
        // 3. lines
        bind(q.vbo[0]);
        for (Range r : q.lines) {
            if ((skipCached && r.inCache) || !vis[r.layer] || out(r, vx0, vy0, vx1, vy1)) continue;
            color(d.resolve(r.color, r.layer, dk));
            GLES20.glDrawArrays(GLES20.GL_LINES, r.first, r.count);
        }
        GLES20.glDisableVertexAttribArray(aPos);
    }

    // ------------------------------------------------------------------ overview cache
    /** Picks power-of-two texture dimensions and the world rectangle they cover. */
    private void planCache(Drawing d) {
        float ew = Math.max(d.maxX - d.minX, 1e-6f), eh = Math.max(d.maxY - d.minY, 1e-6f);
        float pad = 0.03f * Math.max(ew, eh);
        ew += 2 * pad; eh += 2 * pad;
        int[] mx = new int[1];
        GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, mx, 0);
        int max = Math.min(CACHE_MAX, Math.max(1024, Integer.highestOneBit(Math.max(mx[0], 1))));
        if (ew >= eh) {
            texW = max;
            texH = Math.min(max, pot((int) Math.ceil(max * eh / ew)));
        } else {
            texH = max;
            texW = Math.min(max, pot((int) Math.ceil(max * ew / eh)));
        }
        // square texels: grow the world rectangle to the texture's aspect ratio
        float unit = Math.max(ew / texW, eh / texH);
        float mxc = (d.minX + d.maxX) / 2, myc = (d.minY + d.maxY) / 2;
        cx0 = mxc - unit * texW / 2; cx1 = mxc + unit * texW / 2;
        cy0 = myc - unit * texH / 2; cy1 = myc + unit * texH / 2;
    }

    private static int pot(int v) {
        int p = 1;
        while (p < v) p <<= 1;
        return Math.max(p, 64);
    }

    private boolean inside(float x0, float y0, float x1, float y1) {
        return x0 >= cx0 && x1 <= cx1 && y0 >= cy0 && y1 <= cy1;
    }

    /** Renders the whole drawing into the cache texture. Returns false if caching is unavailable. */
    private boolean buildCache(Drawing d, boolean dk) {
        if (!cacheTried) {
            cacheTried = true;
            cacheOk = createCacheTarget();
            if (!cacheOk) return false;
        }
        if (!cacheOk) return false;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glViewport(0, 0, texW, texH);
        if (dk) GLES20.glClearColor(0x1E / 255f, 0x1E / 255f, 0x1E / 255f, 1);
        else GLES20.glClearColor(1, 1, 1, 1);
        GLES20.glClearStencil(0);
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT | GLES20.GL_STENCIL_BUFFER_BIT);
        GLES20.glUseProgram(prog);
        float sx = 2 / (cx1 - cx0), sy = 2 / (cy1 - cy0);
        GLES20.glUniform4f(uXf, sx, sy, -1 - cx0 * sx, -1 - cy0 * sy);
        colorLoc = uColor;
        drawScene(main, dk, cx0, cy0, cx1, cy1, (cx1 - cx0) / texW, false);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D);
        GLES20.glViewport(0, 0, width, height);
        if (dk) GLES20.glClearColor(0x1E / 255f, 0x1E / 255f, 0x1E / 255f, 1);
        else GLES20.glClearColor(1, 1, 1, 1);
        cacheValid = true;
        cacheVersion = contentVersion;
        return true;
    }

    /** Creates texture + framebuffer (+ stencil) at the planned size, shrinking on out-of-memory. */
    private boolean createCacheTarget() {
        GLES20.glGenTextures(1, tex, 0);
        GLES20.glGenFramebuffers(1, fbo, 0);
        GLES20.glGenRenderbuffers(1, rb, 0);
        while (texW >= 512 && texH >= 64) {
            while (GLES20.glGetError() != GLES20.GL_NO_ERROR) { /* clear */ }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGB, texW, texH, 0,
                    GLES20.GL_RGB, GLES20.GL_UNSIGNED_SHORT_5_6_5, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            boolean oom = GLES20.glGetError() == GLES20.GL_OUT_OF_MEMORY;
            if (!oom && attachTarget(GLES20.GL_STENCIL_INDEX8, false)) return true;
            if (!oom && attachTarget(GL_DEPTH24_STENCIL8_OES, true)) return true;
            // shrink and retry, keeping texel size square
            float cxm = (cx0 + cx1) / 2, cym = (cy0 + cy1) / 2, hw = (cx1 - cx0), hh = (cy1 - cy0);
            texW /= 2; texH /= 2;
            cx0 = cxm - hw / 2; cx1 = cxm + hw / 2; cy0 = cym - hh / 2; cy1 = cym + hh / 2;
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        return false;
    }

    private boolean attachTarget(int stencilFormat, boolean packed) {
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, rb[0]);
        GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, stencilFormat, texW, texH);
        if (GLES20.glGetError() != GLES20.GL_NO_ERROR) return false;
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo[0]);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex[0], 0);
        GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_STENCIL_ATTACHMENT, GLES20.GL_RENDERBUFFER, rb[0]);
        if (packed)
            GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT, GLES20.GL_RENDERBUFFER, rb[0]);
        boolean ok = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE;
        if (!ok) {
            GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_STENCIL_ATTACHMENT, GLES20.GL_RENDERBUFFER, 0);
            GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT, GLES20.GL_RENDERBUFFER, 0);
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        return ok;
    }

    private void drawCacheQuad(float sc, float tx, float ty) {
        if (quad == null) quad = direct(16);
        quad.clear();
        quad.put(cx0).put(cy0).put(0).put(0)
            .put(cx1).put(cy0).put(1).put(0)
            .put(cx1).put(cy1).put(1).put(1)
            .put(cx0).put(cy1).put(0).put(1);
        GLES20.glUseProgram(tprog);
        GLES20.glUniform4f(tuXf, 2 * sc / width, 2 * sc / height, 2 * tx / width - 1, 1 - 2 * ty / height);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex[0]);
        GLES20.glUniform1i(tuTex, 0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0);
        GLES20.glEnableVertexAttribArray(taPos);
        GLES20.glEnableVertexAttribArray(taUv);
        quad.position(0);
        GLES20.glVertexAttribPointer(taPos, 2, GLES20.GL_FLOAT, false, 16, quad);
        quad.position(2);
        GLES20.glVertexAttribPointer(taUv, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_FAN, 0, 4);
        GLES20.glDisableVertexAttribArray(taPos);
        GLES20.glDisableVertexAttribArray(taUv);
    }

    private static boolean out(Range r, float x0, float y0, float x1, float y1) {
        return r.maxX < x0 || r.minX > x1 || r.maxY < y0 || r.minY > y1;
    }

    private void bind(int buf) {
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buf);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, 0);
    }

    private void color(int argb) {
        if (forceColor != 0) argb = forceColor;
        GLES20.glUniform4f(colorLoc, ((argb >> 16) & 255) / 255f, ((argb >> 8) & 255) / 255f, (argb & 255) / 255f, 1f);
    }

    // ------------------------------------------------------------------ upload
    /** Uploads erased (zero-length) segments and rebuilds the fills after objects left the main drawing. */
    private void refresh() {
        List<Drawing.Batch> bs = main.d.batches;
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, main.vbo[0]);
        for (int i = 0; i < bs.size() && i < main.lines.size(); i++) {
            Drawing.Batch b = bs.get(i);
            if (!b.dirty) continue;
            b.dirty = false;
            FloatBuffer fb = direct(b.count);
            fb.put(b.pts, b.off, b.count);
            fb.position(0);
            GLES20.glBufferSubData(GLES20.GL_ARRAY_BUFFER, main.lines.get(i).first * 8, b.count * 4, fb);
        }
        main.tris.clear(); main.sfills.clear();
        uploadFills(main);
    }

    private void planMain(Drawing d) {
        cacheValid = false;
        if (!cacheTried || cacheOk) {
            // (re)plan the cache for this drawing; the texture is recreated at the new size
            if (cacheOk) {
                GLES20.glDeleteTextures(1, tex, 0);
                GLES20.glDeleteFramebuffers(1, fbo, 0);
                GLES20.glDeleteRenderbuffers(1, rb, 0);
            }
            cacheTried = cacheOk = false;
            planCache(d);
        }
    }

    private void upload(Scene q) {
        q.clear();
        Drawing d = q.d;
        // Lines: Drawing batches are already chunked by (layer, color) with bounding boxes.
        int total = 0;
        for (Drawing.Batch b : d.batches) total += b.count;
        FloatBuffer fb = direct(total);
        for (Drawing.Batch b : d.batches) {
            Range r = new Range();
            r.layer = b.layer; r.color = b.color;
            r.first = fb.position() / 2; r.count = b.count / 2;
            r.minX = b.minX; r.minY = b.minY; r.maxX = b.maxX; r.maxY = b.maxY;
            fb.put(b.pts, b.off, b.count);
            r.inCache = inside(r.minX, r.minY, r.maxX, r.maxY);
            q.lines.add(r);
            b.dirty = false;
        }
        put(q.vbo[0], fb);
        uploadFills(q);
    }

    private void uploadFills(Scene q) {
        Drawing d = q.d;
        FloatBuffer fb;
        // Fills: convex single loops become triangles batched per color; the rest use the stencil.
        Map<Long, List<float[]>> convex = new HashMap<>();
        List<Geo.Fill> other = new ArrayList<>();
        for (Geo.Fill f : d.fills) {
            if (f.loops.length == 1 && f.loops[0].length >= 6 && isConvex(f.loops[0])) {
                long k = ((long) f.layer << 32) | (f.color & 0xFFFFFFFFL);
                List<float[]> l = convex.get(k);
                if (l == null) { l = new ArrayList<>(); convex.put(k, l); }
                l.add(f.loops[0]);
            } else {
                other.add(f);
            }
        }
        int triFloats = 0;
        for (List<float[]> l : convex.values()) for (float[] p : l) triFloats += (p.length / 2 - 2) * 6;
        fb = direct(triFloats);
        for (Map.Entry<Long, List<float[]>> e : convex.entrySet()) {
            int layer = (int) (e.getKey() >>> 32), color = (int) (long) e.getKey();
            Range r = null;
            for (float[] p : e.getValue()) {
                if (r == null || (fb.position() / 2 - r.first) * 2 > CHUNK_TRI_FLOATS) {
                    r = newRange(layer, color, fb.position() / 2);
                    q.tris.add(r);
                }
                int n = p.length / 2;
                for (int i = 1; i + 1 < n; i++) {
                    fb.put(p[0]).put(p[1]).put(p[i * 2]).put(p[i * 2 + 1]).put(p[i * 2 + 2]).put(p[i * 2 + 3]);
                }
                grow(r, p);
                r.count = fb.position() / 2 - r.first;
                r.inCache = inside(r.minX, r.minY, r.maxX, r.maxY);
            }
        }
        put(q.vbo[1], fb);

        int sf = 0;
        for (Geo.Fill f : other) { for (float[] lp : f.loops) sf += lp.length; sf += 8; }
        fb = direct(sf);
        for (Geo.Fill f : other) {
            StencilFill s = new StencilFill();
            s.layer = f.layer; s.color = f.color;
            s.loopFirst = new int[f.loops.length];
            s.loopCount = new int[f.loops.length];
            s.minX = s.minY = Float.MAX_VALUE; s.maxX = s.maxY = -Float.MAX_VALUE;
            for (int i = 0; i < f.loops.length; i++) {
                float[] lp = f.loops[i];
                s.loopFirst[i] = fb.position() / 2;
                s.loopCount[i] = lp.length / 2;
                fb.put(lp);
                for (int k = 0; k + 1 < lp.length; k += 2) {
                    s.minX = Math.min(s.minX, lp[k]); s.maxX = Math.max(s.maxX, lp[k]);
                    s.minY = Math.min(s.minY, lp[k + 1]); s.maxY = Math.max(s.maxY, lp[k + 1]);
                }
            }
            if (s.maxX < s.minX) continue;
            s.quadFirst = fb.position() / 2;
            fb.put(s.minX).put(s.minY).put(s.maxX).put(s.minY).put(s.maxX).put(s.maxY).put(s.minX).put(s.maxY);
            s.inCache = inside(s.minX, s.minY, s.maxX, s.maxY);
            q.sfills.add(s);
        }
        put(q.vbo[2], fb);
    }

    private static Range newRange(int layer, int color, int first) {
        Range r = new Range();
        r.layer = layer; r.color = color; r.first = first;
        r.minX = r.minY = Float.MAX_VALUE; r.maxX = r.maxY = -Float.MAX_VALUE;
        return r;
    }

    private static void grow(Range r, float[] p) {
        for (int k = 0; k + 1 < p.length; k += 2) {
            if (p[k] < r.minX) r.minX = p[k]; if (p[k] > r.maxX) r.maxX = p[k];
            if (p[k + 1] < r.minY) r.minY = p[k + 1]; if (p[k + 1] > r.maxY) r.maxY = p[k + 1];
        }
    }

    static boolean isConvex(float[] p) {
        int n = p.length / 2;
        int sign = 0;
        for (int i = 0; i < n; i++) {
            float ax = p[i * 2], ay = p[i * 2 + 1];
            float bx = p[((i + 1) % n) * 2], by = p[((i + 1) % n) * 2 + 1];
            float cx = p[((i + 2) % n) * 2], cy = p[((i + 2) % n) * 2 + 1];
            float cr = (bx - ax) * (cy - by) - (by - ay) * (cx - bx);
            if (Math.abs(cr) < 1e-12f) continue;
            int sg = cr > 0 ? 1 : -1;
            if (sign == 0) sign = sg;
            else if (sg != sign) return false;
        }
        return true;
    }

    private static FloatBuffer direct(int floats) {
        return ByteBuffer.allocateDirect(Math.max(1, floats) * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    }

    private static void put(int buf, FloatBuffer fb) {
        int n = fb.position();
        fb.position(0);
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, buf);
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, Math.max(4, n * 4), n > 0 ? fb : null, GLES20.GL_STATIC_DRAW);
    }

    // ------------------------------------------------------------------ shaders
    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Shader: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private static int link(int vs, int fs) {
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glBindAttribLocation(p, 0, "aPos");
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new RuntimeException("Link: " + GLES20.glGetProgramInfoLog(p));
        return p;
    }
}
