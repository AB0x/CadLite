package com.cadlite.viewer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.ViewConfiguration;
import android.opengl.GLSurfaceView;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.widget.FrameLayout;

import com.cadlite.viewer.core.Drawing;

import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLDisplay;

/** GPU-accelerated viewer: OpenGL ES layer for geometry + a light text layer on top. */
final class CadSurface extends FrameLayout implements CadDisplay {

    /** While panning, texts are hidden if more than this many are readable on screen. */
    private static final int TEXT_BUDGET_MOVING = 1500;

    private final Viewport vp = new Viewport();
    private final GLSurfaceView gl;
    private final GlRenderer renderer;
    private final TextLayer textLayer;
    private Drawing drawing;
    private boolean dark = true, needFit = true, interacting;
    private volatile long frames;

    private final ScaleGestureDetector scaleDet;
    private final GestureDetector gestDet;
    private final float density, touchSlop;

    // two-finger tap (zoom out)
    private long twoDownTime;
    private final float[] twoStart = new float[4];
    private final int[] twoIds = new int[2];
    private boolean twoMoved;

    // ruler / measure mode (points in drawing coordinates)
    interface MeasureListener { void onMeasure(float[] a, float[] b, boolean aSnapped, boolean bSnapped); }
    private boolean measuring;
    private float[] measA, measB;
    private boolean snapA, snapB;
    private MeasureListener measureListener;

    CadSurface(Context c) { this(c, true); }

    CadSurface(Context c, boolean msaa) {
        super(c);
        renderer = new GlRenderer(vp);
        gl = new GLSurfaceView(c);
        gl.setEGLContextClientVersion(2);
        gl.setEGLConfigChooser(new ConfigChooser(msaa));
        gl.setPreserveEGLContextOnPause(true);
        gl.setRenderer(renderer);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        addView(gl);
        textLayer = new TextLayer(c);
        addView(textLayer);

        density = c.getResources().getDisplayMetrics().density;
        touchSlop = ViewConfiguration.get(c).getScaledTouchSlop();
        scaleDet = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                zoomAt(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        gestDet = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onScroll(MotionEvent e1, MotionEvent e2, float dx, float dy) {
                pan(-dx, -dy);
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                zoomAt(2.5f, e.getX(), e.getY()); // double tap: zoom in
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (measuring) addMeasurePoint(e.getX(), e.getY());
                return true;
            }
        });
    }

    // ------------------------------------------------------------------ CadDisplay
    @Override public View view() { return this; }

    @Override public void setDrawing(final Drawing d) {
        drawing = d;
        measA = measB = null;
        textLayer.invalidate();
        renderer.setDrawing(d);
        needFit = true;
        if (getWidth() > 0) zoomExtents();
        redraw();
    }

    @Override public Drawing getDrawing() { return drawing; }

    @Override public void zoomExtents() {
        Drawing d = drawing;
        if (d == null || getWidth() == 0) { needFit = true; return; }
        float w = getWidth(), h = getHeight();
        float bw = Math.max(d.maxX - d.minX, 1e-9f), bh = Math.max(d.maxY - d.minY, 1e-9f);
        float s = Math.min(w / bw, h / bh) * 0.94f;
        float cx = (d.minX + d.maxX) / 2, cy = (d.minY + d.maxY) / 2;
        vp.set(s, w / 2 - cx * s, h / 2 + cy * s);
        needFit = false;
        redraw();
    }

    @Override public void setDark(boolean d) { dark = d; renderer.setDark(d); textLayer.invalidate(); redraw(); }
    @Override public boolean isDark() { return dark; }
    @Override public void refresh() { renderer.invalidateCache(); textLayer.invalidate(); redraw(); }

    @Override public void zoomAt(float f, float fx, float fy) { if (vp.zoomAt(f, fx, fy)) redraw(); }
    @Override public void pan(float dx, float dy) { vp.pan(dx, dy); redraw(); }

    /** GPU frames rendered. */
    @Override public long framesRendered() { return renderer.frames; }

    /** Text-layer (UI thread) frames drawn. */
    long uiFrames() { return frames; }

    /** Diagnostics: text-layer redraws this view asked for. */
    long textRequests() { return textLayer.ourInvalidates; }

    @Override public void setInteracting(boolean on) {
        interacting = on;
        renderer.interacting = on;
        if (!on) redraw(); // final crisp frame from real geometry
    }

    void setFrameListener(GlRenderer.FrameListener l) { renderer.frameListener = l; }
    void setCacheDisabled(boolean off) { renderer.cacheDisabled = off; }
    boolean lastFrameCached() { return renderer.lastFrameCached; }
    boolean slowGpu() { return renderer.slowGpu; }

    private final float[] tmp = new float[3];

    private void redraw() {
        gl.requestRender();
        // The text layer is a separate window layer: only redraw it when it has (or had) something to show.
        vp.get(tmp);
        if (measA != null || textLayer.painter.lastDrawn > 0 || TextPainter.anyReadable(drawing, tmp[0])) textLayer.request();
    }

    // ------------------------------------------------------------------ touch
    @Override public boolean onInterceptTouchEvent(MotionEvent e) { return true; }

    @Override public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) setInteracting(true);
        trackTwoFingerTap(e, a);
        scaleDet.onTouchEvent(e);
        gestDet.onTouchEvent(e);
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) setInteracting(false);
        return true;
    }

    /** Two fingers touching and lifting quickly without moving = zoom out. */
    private void trackTwoFingerTap(MotionEvent e, int a) {
        switch (a) {
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() == 2) {
                    twoDownTime = e.getEventTime();
                    twoMoved = false;
                    for (int i = 0; i < 2; i++) {
                        twoIds[i] = e.getPointerId(i);
                        twoStart[i * 2] = e.getX(i);
                        twoStart[i * 2 + 1] = e.getY(i);
                    }
                } else {
                    twoDownTime = 0; // three or more fingers: not a two-finger tap
                }
                break;
            case MotionEvent.ACTION_MOVE:
                if (twoDownTime != 0) {
                    for (int i = 0; i < 2; i++) {
                        int idx = e.findPointerIndex(twoIds[i]);
                        if (idx < 0) continue;
                        if (Math.hypot(e.getX(idx) - twoStart[i * 2], e.getY(idx) - twoStart[i * 2 + 1]) > touchSlop * 1.5)
                            twoMoved = true;
                    }
                }
                break;
            case MotionEvent.ACTION_POINTER_UP:
                if (twoDownTime != 0 && e.getPointerCount() == 2 && !twoMoved
                        && e.getEventTime() - twoDownTime < ViewConfiguration.getTapTimeout() + 200) {
                    zoomAt(1 / 2.5f, (twoStart[0] + twoStart[2]) / 2, (twoStart[1] + twoStart[3]) / 2);
                }
                twoDownTime = 0;
                break;
            case MotionEvent.ACTION_CANCEL:
                twoDownTime = 0;
                break;
        }
    }

    // ------------------------------------------------------------------ measure
    void setMeasureListener(MeasureListener l) { measureListener = l; }

    boolean isMeasuring() { return measuring; }

    /** Current zoom (pixels per drawing unit), for self-tests. */
    float currentScale() { float[] t = new float[3]; vp.get(t); return t[0]; }

    void setMeasuring(boolean on) {
        measuring = on;
        measA = measB = null;
        textLayer.invalidate();
    }

    private void addMeasurePoint(float sx, float sy) {
        Drawing d = drawing;
        if (d == null) return;
        float[] p = new float[2];
        boolean snapped = snap(d, sx, sy, p);
        if (measA == null || measB != null) { measA = p; snapA = snapped; measB = null; }
        else { measB = p; snapB = snapped; }
        if (measureListener != null) measureListener.onMeasure(measA, measB, snapA, snapB);
        textLayer.invalidate();
    }

    /**
     * Converts a screen point to drawing coordinates, snapping to the nearest line end point
     * within ~24 dp (end points of visible lines, arcs are polylines so their ends count too).
     */
    private boolean snap(Drawing d, float sx, float sy, float[] out) {
        float[] st = new float[3];
        vp.get(st);
        float s = st[0], tx = st[1], ty = st[2];
        float wx = (sx - tx) / s, wy = (ty - sy) / s;
        float r = 24 * density / s, best = r * r;
        boolean found = false;
        for (Drawing.Batch b : d.batches) {
            if (!d.layerVisible[b.layer]) continue;
            if (b.maxX < wx - r || b.minX > wx + r || b.maxY < wy - r || b.minY > wy + r) continue;
            float[] a = b.pts;
            for (int i = b.off, end = b.off + b.count; i < end; i += 2) {
                float dx = a[i] - wx, dy = a[i + 1] - wy, dd = dx * dx + dy * dy;
                if (dd < best) { best = dd; out[0] = a[i]; out[1] = a[i + 1]; found = true; }
            }
        }
        if (!found) { out[0] = wx; out[1] = wy; }
        return found;
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (needFit || ow == 0) zoomExtents();
        else { vp.pan((w - ow) / 2f, (h - oh) / 2f); redraw(); }
    }

    void onPause() { gl.onPause(); }
    void onResume() { gl.onResume(); redraw(); }

    // ------------------------------------------------------------------ text layer
    private final class TextLayer extends View {
        final TextPainter painter = new TextPainter();
        private final float[] st = new float[3];

        volatile long ourInvalidates;
        volatile String lastForeign;

        TextLayer(Context c) { super(c); }

        void request() { ourInvalidates++; invalidate(); }

        private final Paint mp = new Paint(Paint.ANTI_ALIAS_FLAG);

        @Override protected void onDraw(Canvas c) {
            frames++;
            Drawing d = drawing;
            vp.get(st);
            if (d == null || d.texts.isEmpty()) painter.lastDrawn = 0;
            else painter.draw(c, d, st[0], st[1], st[2], dark, interacting ? TEXT_BUDGET_MOVING : Integer.MAX_VALUE);
            if (measuring && measA != null) drawMeasure(c);
        }

        private void drawMeasure(Canvas c) {
            float s = st[0], tx = st[1], ty = st[2];
            float ax = measA[0] * s + tx, ay = -measA[1] * s + ty;
            int col = 0xFFFF9800; // orange: visible on dark and light backgrounds
            mp.setColor(col);
            mp.setStrokeWidth(2 * density);
            if (measB != null) {
                float bx = measB[0] * s + tx, by = -measB[1] * s + ty;
                c.drawLine(ax, ay, bx, by, mp);
                marker(c, bx, by, snapB);
            }
            marker(c, ax, ay, snapA);
        }

        /** Square marker = snapped to an end point; circle = free point. */
        private void marker(Canvas c, float x, float y, boolean snapped) {
            float r = 6 * density;
            mp.setStyle(Paint.Style.STROKE);
            if (snapped) c.drawRect(x - r, y - r, x + r, y + r, mp);
            else c.drawCircle(x, y, r, mp);
            mp.setStyle(Paint.Style.FILL);
            c.drawCircle(x, y, 2 * density, mp);
        }
    }

    // ------------------------------------------------------------------ EGL config
    /** Prefers 4x MSAA (smooth lines) with a stencil buffer; falls back gracefully. */
    private static final class ConfigChooser implements GLSurfaceView.EGLConfigChooser {
        private static final int EGL_OPENGL_ES2_BIT = 4;
        private final boolean msaa;

        ConfigChooser(boolean msaa) { this.msaa = msaa; }

        @Override public EGLConfig chooseConfig(EGL10 egl, EGLDisplay display) {
            int[][] attempts = {
                    {EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                            EGL10.EGL_STENCIL_SIZE, 8, EGL10.EGL_SAMPLE_BUFFERS, 1, EGL10.EGL_SAMPLES, 4,
                            EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE},
                    {EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8,
                            EGL10.EGL_STENCIL_SIZE, 8, EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE},
                    {EGL10.EGL_STENCIL_SIZE, 1, EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE},
                    {EGL10.EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT, EGL10.EGL_NONE},
            };
            for (int i = msaa ? 0 : 1; i < attempts.length; i++) {
                int[] attr = attempts[i];
                int[] num = new int[1];
                EGLConfig[] cfgs = new EGLConfig[1];
                if (egl.eglChooseConfig(display, attr, cfgs, 1, num) && num[0] > 0) return cfgs[0];
            }
            throw new IllegalStateException("No OpenGL ES 2 configuration available");
        }
    }
}
