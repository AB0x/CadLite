package com.cadpro.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.opengl.GLSurfaceView;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.FrameLayout;

import com.cadlite.viewer.GlConfig;
import com.cadlite.viewer.GlRenderer;
import com.cadlite.viewer.TextPainter;
import com.cadlite.viewer.Viewport;
import com.cadlite.viewer.core.Drawing;
import com.cadlite.viewer.core.EditDoc;
import com.cadlite.viewer.core.Mat;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Drawing surface with editing tools. The GPU shows the drawing, edited objects and the selection;
 * a light view on top shows texts, points being placed and the selection window.
 *
 * Touch: tap = select or place a point, drag = pan, pinch = zoom, double tap = zoom in,
 * two-finger tap = zoom out, long press then drag = place a point precisely with a crosshair
 * (or drag a selection window when no tool is active).
 */
final class EditView extends FrameLayout {

    enum Mode { SELECT, WINDOW, LINE, POLYLINE, RECT, CIRCLE, TEXT, EDIT_TEXT, MOVE, COPY, ROTATE, MIRROR, BLOCK, MEASURE }

    interface Host {
        void selectionChanged();
        void modeChanged();
        void docChanged();
        void prompt(String text);
        void message(String text);
        void askText(double x, double y);
        void askEditText(int id);
        void askMirrorKeep(Mat m);
        void askBlock(double x, double y);
    }

    static final int HIGHLIGHT = 0xFFFF9800;

    private final Viewport vp = new Viewport();
    private final GLSurfaceView gl;
    private final GlRenderer renderer;
    private final Overlay top;
    private final Host host;
    private final float density, slop;
    private final GestureDetector gest;
    private final ScaleGestureDetector scaler;

    private EditDoc doc;
    private Drawing over, high;
    private boolean dark = true, needFit = true, interacting;
    final Set<Integer> selection = new LinkedHashSet<>();
    private Mode mode = Mode.SELECT;
    /** Points placed so far by the active tool (view coordinates). */
    final List<double[]> pts = new ArrayList<>();
    private double[] cursor;      // live point while dragging the crosshair
    private String cursorKind;    // snap name at the cursor
    private float[] fingerAt;
    private boolean precise, windowing;
    private float winX0, winY0, winX1, winY1;
    boolean ortho, snapOn = true;

    EditView(Context c, Host host) {
        super(c);
        this.host = host;
        density = c.getResources().getDisplayMetrics().density;
        renderer = new GlRenderer(vp);
        gl = new GLSurfaceView(c);
        gl.setEGLContextClientVersion(2);
        gl.setEGLConfigChooser(new GlConfig(true));
        gl.setPreserveEGLContextOnPause(true);
        gl.setRenderer(renderer);
        gl.setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);
        addView(gl);
        top = new Overlay(c);
        addView(top);
        slop = ViewConfiguration.get(c).getScaledTouchSlop();
        scaler = new ScaleGestureDetector(c, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScale(ScaleGestureDetector d) {
                if (!precise && !windowing) zoomAt(d.getScaleFactor(), d.getFocusX(), d.getFocusY());
                return true;
            }
        });
        scaler.setQuickScaleEnabled(false);
        gest = new GestureDetector(c, new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (!precise && !windowing) { vp.pan(-dx, -dy); redraw(); }
                return true;
            }
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (mode == Mode.SELECT) zoomAt(2.5f, e.getX(), e.getY());
                return true;
            }
            @Override public boolean onDoubleTapEvent(MotionEvent e) {
                // with a tool active, two quick taps are two points, not a zoom
                if (mode != Mode.SELECT && e.getActionMasked() == MotionEvent.ACTION_UP && !precise && !windowing) tap(e.getX(), e.getY());
                return true;
            }
            @Override public boolean onSingleTapUp(MotionEvent e) {
                if (mode != Mode.SELECT) tap(e.getX(), e.getY());
                return true;
            }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) {
                if (mode == Mode.SELECT) tap(e.getX(), e.getY());
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                if (doc == null || !isEnabled() || e.getPointerCount() > 1) return;
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                if (mode == Mode.SELECT || mode == Mode.WINDOW) startWindow(e.getX(), e.getY());
                else if (mode != Mode.EDIT_TEXT) { precise = true; moveCursor(e.getX(), e.getY()); }
            }
        });
    }

    // ------------------------------------------------------------------ document
    EditDoc doc() { return doc; }

    void setDoc(EditDoc d) {
        doc = d;
        selection.clear();
        over = high = null;
        pts.clear();
        mode = Mode.SELECT;
        renderer.setDrawing(d == null ? null : d.base);
        needFit = true;
        if (getWidth() > 0) fit();
        host.selectionChanged();
        host.modeChanged();
        redraw();
    }

    void fit() {
        if (doc == null || getWidth() == 0) { needFit = true; return; }
        Drawing d = doc.base;
        float w = getWidth(), h = getHeight();
        float s = Math.min(w / Math.max(d.maxX - d.minX, 1e-9f), h / Math.max(d.maxY - d.minY, 1e-9f)) * 0.92f;
        vp.set(s, w / 2 - (d.minX + d.maxX) / 2 * s, h / 2 + (d.minY + d.maxY) / 2 * s);
        needFit = false;
        redraw();
    }

    void setDark(boolean on) { dark = on; renderer.setDark(on); redraw(); }
    boolean isDark() { return dark; }
    /** Layer visibility changed. */
    void layersChanged() {
        renderer.invalidateCache();
        selection.removeIf(i -> !doc.isAlive(i) || !doc.base.layerVisible[doc.get(i).layer]);
        showSelection();
        host.selectionChanged();
    }
    void onPause() { gl.onPause(); }
    void onResume() { gl.onResume(); redraw(); }

    /** Call after every edit: refreshes the picture and selects the given objects (null keeps what is left). */
    void edited(Collection<Integer> select) {
        over = doc.overlay();
        renderer.setOverlay(over);
        renderer.refreshMain();
        if (select != null) { selection.clear(); selection.addAll(select); }
        else selection.removeIf(i -> !doc.isAlive(i));
        showSelection();
        host.docChanged();
        host.selectionChanged();
        if (doc.note != null) host.message(doc.note);
    }

    void select(Collection<Integer> ids) {
        selection.clear();
        selection.addAll(ids);
        showSelection();
        host.selectionChanged();
    }

    private void showSelection() {
        high = doc == null || selection.isEmpty() ? null : doc.geometry(selection);
        renderer.setHighlight(high, HIGHLIGHT);
        redraw();
    }

    private void redraw() { gl.requestRender(); top.invalidate(); }

    // ------------------------------------------------------------------ view transform
    private float[] st() { float[] s = new float[3]; vp.get(s); return s; }
    float scale() { return st()[0]; }
    private double[] world(float sx, float sy) { float[] s = st(); return new double[]{(sx - s[1]) / (double) s[0], (s[2] - sy) / (double) s[0]}; }
    float[] screen(double x, double y) { float[] s = st(); return new float[]{(float) (x * s[0] + s[1]), (float) (-y * s[0] + s[2])}; }
    void zoomAt(float f, float x, float y) { if (vp.zoomAt(f, x, y)) redraw(); }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        if (needFit || ow == 0) fit();
        else { vp.pan((w - ow) / 2f, 0); redraw(); }
    }

    // ------------------------------------------------------------------ touch
    @Override public boolean onInterceptTouchEvent(MotionEvent e) { return true; }

    private long twoDown;
    private final float[] two = new float[4];

    @Override public boolean onTouchEvent(MotionEvent e) {
        int a = e.getActionMasked();
        if (a == MotionEvent.ACTION_DOWN) {
            interacting = true;
            renderer.interacting = true;
            if (mode == Mode.WINDOW && doc != null && isEnabled()) startWindow(e.getX(), e.getY());
        }
        if (precise || windowing) {
            if (a == MotionEvent.ACTION_MOVE) {
                if (precise) moveCursor(e.getX(), e.getY());
                else { winX1 = e.getX(); winY1 = e.getY(); top.invalidate(); }
            } else if (a == MotionEvent.ACTION_UP) {
                if (precise) commitCursor(); else endWindow();
            } else if (a == MotionEvent.ACTION_CANCEL || a == MotionEvent.ACTION_POINTER_DOWN) {
                precise = windowing = false;
                cursor = null;
                preview();
            }
        }
        twoFingerTap(e, a);
        scaler.onTouchEvent(e);
        if (!(windowing && mode == Mode.WINDOW)) gest.onTouchEvent(e);
        if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
            interacting = false;
            renderer.interacting = false;
            redraw();
        }
        return true;
    }

    private void twoFingerTap(MotionEvent e, int a) {
        if (a == MotionEvent.ACTION_POINTER_DOWN) {
            twoDown = e.getPointerCount() == 2 ? e.getEventTime() : 0;
            if (twoDown != 0) for (int i = 0; i < 2; i++) { two[i * 2] = e.getX(i); two[i * 2 + 1] = e.getY(i); }
        } else if (a == MotionEvent.ACTION_MOVE && twoDown != 0 && e.getPointerCount() == 2) {
            for (int i = 0; i < 2; i++) if (Math.hypot(e.getX(i) - two[i * 2], e.getY(i) - two[i * 2 + 1]) > slop * 1.5) twoDown = 0;
        } else if (a == MotionEvent.ACTION_POINTER_UP) {
            if (twoDown != 0 && e.getEventTime() - twoDown < ViewConfiguration.getTapTimeout() + 200)
                zoomAt(1 / 2.5f, (two[0] + two[2]) / 2, (two[1] + two[3]) / 2);
            twoDown = 0;
        }
    }

    private void startWindow(float x, float y) { windowing = true; winX0 = winX1 = x; winY0 = winY1 = y; top.invalidate(); }

    private void endWindow() {
        windowing = false;
        if (Math.hypot(winX1 - winX0, winY1 - winY0) < slop) { if (mode == Mode.WINDOW) tap(winX0, winY0); top.invalidate(); return; }
        double[] a = world(winX0, winY0), b = world(winX1, winY1);
        List<Integer> ids = doc.window(a[0], a[1], b[0], b[1], winX1 < winX0); // right to left also takes what it touches
        selection.addAll(ids);
        if (mode == Mode.WINDOW) setMode(Mode.SELECT);
        showSelection();
        host.selectionChanged();
        if (ids.isEmpty()) host.message("Nothing in the window");
    }

    /** Crosshair sits above the finger so the point stays visible. */
    private void moveCursor(float x, float y) {
        fingerAt = new float[]{x, y};
        cursor = resolve(x, y - 64 * density, true);
        preview();
    }

    private void commitCursor() {
        precise = false;
        double[] p = cursor;
        cursor = null;
        if (p != null) point(p);
        preview();
    }

    /** Screen position to drawing point, with object snap and ortho. */
    private double[] resolve(float sx, float sy, boolean live) {
        double[] w = world(sx, sy);
        cursorKind = null;
        if (snapOn) {
            EditDoc.Snap s = doc.snap(w[0], w[1], 18 * density / scale());
            if (s != null) {
                cursorKind = s.kind;
                double[] q = {s.x, s.y};
                for (double[] a : pts) if (same(a, q)) return a.clone(); // join exactly
                return q;
            }
        }
        if (ortho && !pts.isEmpty() && mode != Mode.RECT) {
            double[] l = pts.get(pts.size() - 1);
            if (Math.abs(w[0] - l[0]) >= Math.abs(w[1] - l[1])) w[1] = l[1]; else w[0] = l[0];
        }
        return w;
    }

    private void tap(float x, float y) {
        if (doc == null || !isEnabled()) return;
        if (mode == Mode.SELECT || mode == Mode.WINDOW || mode == Mode.EDIT_TEXT) {
            double[] w = world(x, y);
            int id = doc.pick(w[0], w[1], 20 * density / scale());
            if (mode == Mode.EDIT_TEXT) {
                if (id >= 0 && !doc.texts(id).isEmpty()) { setMode(Mode.SELECT); host.askEditText(id); }
                else host.message("Tap a text, a leader or a block with attributes");
                return;
            }
            if (id < 0) return; // tapping empty space keeps the selection
            if (!selection.remove(id)) selection.add(id);
            showSelection();
            host.selectionChanged();
            return;
        }
        point(resolve(x, y, false));
        preview();
    }

    // ------------------------------------------------------------------ tools
    Mode mode() { return mode; }

    void setMode(Mode m) {
        if (doc == null) return;
        mode = m;
        pts.clear();
        cursor = null;
        precise = windowing = false;
        renderer.setHighlightTransform(null);
        host.modeChanged();
        promptNow();
        redraw();
    }

    boolean needsSelection(Mode m) {
        return m == Mode.MOVE || m == Mode.COPY || m == Mode.ROTATE || m == Mode.MIRROR || m == Mode.BLOCK;
    }

    void promptNow() {
        int n = pts.size();
        String s;
        switch (mode) {
            case WINDOW: s = "Drag a window. Left to right: objects inside. Right to left: also those it touches."; break;
            case LINE: s = n == 0 ? "Line: first point" : "Line: next point"; break;
            case POLYLINE: s = n == 0 ? "Polyline: first point" : "Polyline: next point (" + n + ")"; break;
            case RECT: s = n == 0 ? "Rectangle: first corner" : "Rectangle: opposite corner, or type width,height"; break;
            case CIRCLE: s = n == 0 ? "Circle: centre" : "Circle: point on the circle, or type the radius"; break;
            case TEXT: s = "Text: where should it start?"; break;
            case EDIT_TEXT: s = "Tap the text to edit"; break;
            case MOVE: s = n == 0 ? "Move: base point" : "Move: to point, or type dx,dy"; break;
            case COPY: s = n == 0 ? "Copy: base point" : "Copy: place each copy, then Done"; break;
            case ROTATE: s = n == 0 ? "Rotate: centre point" : "Rotate: choose an angle, or tap its direction"; break;
            case MIRROR: s = n == 0 ? "Mirror: first point of the mirror line" : "Mirror: second point"; break;
            case BLOCK: s = "Block: base point"; break;
            case MEASURE: s = n == 0 ? "Measure: first point" : n == 1 ? "Measure: second point" : measureText(); break;
            default: s = null;
        }
        host.prompt(s);
    }

    private String measureText() {
        double[] a = pts.get(0), b = pts.get(1);
        double dx = b[0] - a[0], dy = b[1] - a[1], g = Math.toDegrees(Math.atan2(dy, dx));
        String u = doc.base.unitLabel();
        return String.format(java.util.Locale.US, "%,.3f %s   ΔX %,.3f  ΔY %,.3f  %.2f°", Math.hypot(dx, dy), u, dx, dy, g < 0 ? g + 360 : g);
    }

    /** Transform the active modify tool would apply for the point p, or null. */
    private Mat toolMat(double[] p) {
        if (pts.isEmpty() || p == null) return null;
        double[] a = pts.get(0);
        double dx = p[0] - a[0], dy = p[1] - a[1];
        switch (mode) {
            case MOVE: case COPY: return Mat.translate(dx, dy);
            case ROTATE: return rot(a, Math.atan2(dy, dx));
            case MIRROR: {
                if (dx == 0 && dy == 0) return null;
                double g = Math.atan2(dy, dx);
                return Mat.translate(a[0], a[1]).mul(Mat.rotate(g)).mul(Mat.scale(1, -1)).mul(Mat.rotate(-g)).mul(Mat.translate(-a[0], -a[1]));
            }
            default: return null;
        }
    }

    private static Mat rot(double[] c, double r) { return Mat.translate(c[0], c[1]).mul(Mat.rotate(r)).mul(Mat.translate(-c[0], -c[1])); }

    private void preview() {
        Mat m = toolMat(cursor);
        renderer.setHighlightTransform(m == null ? null : new float[]{(float) m.a, (float) m.b, (float) m.c, (float) m.d, (float) m.e, (float) m.f});
        redraw();
    }

    /** A point was placed (tap, crosshair or typed). */
    void point(double[] p) {
        double[] last = pts.isEmpty() ? null : pts.get(pts.size() - 1);
        switch (mode) {
            case LINE:
                if (last != null) {
                    if (same(last, p)) return;
                    doc.addLine(last[0], last[1], p[0], p[1]);
                    edited(null);
                }
                pts.add(p);
                break;
            case POLYLINE:
                if (last != null && same(last, p)) return;
                pts.add(p);
                host.modeChanged();
                break;
            case RECT:
                pts.add(p);
                if (last != null) {
                    if (last[0] == p[0] || last[1] == p[1]) { pts.remove(1); host.message("The rectangle needs a width and a height"); return; }
                    List<double[]> r = new ArrayList<>();
                    r.add(last); r.add(new double[]{p[0], last[1]}); r.add(p); r.add(new double[]{last[0], p[1]});
                    doc.addPolyline(r, true);
                    pts.clear();
                    edited(null);
                }
                break;
            case CIRCLE:
                if (last == null) pts.add(p);
                else circle(Math.hypot(p[0] - last[0], p[1] - last[1]));
                break;
            case TEXT: host.askText(p[0], p[1]); break;
            case BLOCK: host.askBlock(p[0], p[1]); break;
            case MOVE: case COPY: case ROTATE:
                if (last == null) { pts.add(p); host.modeChanged(); }
                else apply(toolMat(p));
                break;
            case MIRROR:
                if (last == null) pts.add(p);
                else { Mat m = toolMat(p); if (m != null) host.askMirrorKeep(m); }
                break;
            case MEASURE:
                if (pts.size() == 2) pts.clear();
                pts.add(p);
                break;
            default:
        }
        promptNow();
        redraw();
    }

    /** Equal within the precision of snapped points, which come from the displayed geometry. */
    private static boolean same(double[] a, double[] b) {
        double tol = 1e-6 * Math.max(1, Math.max(Math.abs(a[0]), Math.abs(a[1])));
        return Math.abs(a[0] - b[0]) <= tol && Math.abs(a[1] - b[1]) <= tol;
    }

    private void circle(double r) {
        if (!(r > 0)) { host.message("The radius must be more than 0"); return; }
        double[] c = pts.get(0);
        doc.addCircle(c[0], c[1], r);
        pts.clear();
        edited(null);
    }

    /** Applies move, copy or rotate. Copy stays active for more copies. */
    void apply(Mat m) {
        if (m == null || selection.isEmpty()) return;
        boolean copy = mode == Mode.COPY;
        List<Integer> r = doc.transform(new ArrayList<>(selection), m, copy);
        renderer.setHighlightTransform(null);
        edited(copy ? null : keepUnchanged(r));
        if (!copy) setMode(Mode.SELECT);
    }

    void applyMirror(Mat m, boolean keep) {
        List<Integer> r = doc.transform(new ArrayList<>(selection), m, keep);
        edited(keep ? r : keepUnchanged(r));
        setMode(Mode.SELECT);
    }

    /** New objects plus any selected ones that could not be changed. */
    private List<Integer> keepUnchanged(List<Integer> r) {
        List<Integer> l = new ArrayList<>(r);
        for (int i : selection) if (doc.isAlive(i) && !l.contains(i)) l.add(i);
        return l;
    }

    void rotateBy(double deg) { if (mode == Mode.ROTATE && !pts.isEmpty()) apply(rot(pts.get(0), Math.toRadians(deg))); }

    /** Done button. closed applies to polylines. */
    void finish(boolean closed) {
        if (mode == Mode.POLYLINE && pts.size() >= 2) {
            doc.addPolyline(new ArrayList<>(pts), closed && pts.size() > 2);
            edited(null);
        }
        setMode(Mode.SELECT);
    }

    /** Takes back the last polyline point. Returns false if there is none (then undo applies to the drawing). */
    boolean undoPoint() {
        if (mode == Mode.POLYLINE && !pts.isEmpty()) {
            pts.remove(pts.size() - 1);
            promptNow(); host.modeChanged(); redraw();
            return true;
        }
        return false;
    }

    /** After undo/redo in LINE mode, restart the chain: the previous end may be gone. */
    void restartChain() { if (mode == Mode.LINE) { pts.clear(); promptNow(); } }

    String typeHint() {
        if (mode == Mode.ROTATE) return "Angle in degrees, e.g. 45 or -30";
        if (pts.isEmpty()) return "x,y";
        if (mode == Mode.CIRCLE) return "Radius";
        if (mode == Mode.RECT) return "width,height";
        return "dx,dy   or   length<angle   (#x,y = exact position)";
    }

    /** Typed input. Returns an error message, or null if it was used. */
    String type(String in) {
        String s = in.trim().replace('،', ',').replace('٫', '.').replace(" ", "");
        StringBuilder d = new StringBuilder(); // accept Arabic digits
        for (char ch : s.toCharArray()) d.append(ch >= '٠' && ch <= '٩' ? (char) ('0' + ch - '٠') : ch);
        s = d.toString();
        try {
            if (mode == Mode.ROTATE && !pts.isEmpty()) { rotateBy(Double.parseDouble(s)); return null; }
            if (mode == Mode.CIRCLE && !pts.isEmpty() && s.indexOf(',') < 0 && s.indexOf('<') < 0) { circle(Double.parseDouble(s)); promptNow(); return null; }
            boolean abs = pts.isEmpty() || s.startsWith("#");
            if (s.startsWith("#") || s.startsWith("@")) s = s.substring(1);
            double x, y;
            if (s.indexOf('<') > 0) {
                double l = Double.parseDouble(s.substring(0, s.indexOf('<'))), g = Math.toRadians(Double.parseDouble(s.substring(s.indexOf('<') + 1)));
                x = l * Math.cos(g); y = l * Math.sin(g);
            } else {
                int c = s.indexOf(',');
                if (c < 0) return "Use " + typeHint();
                x = Double.parseDouble(s.substring(0, c)); y = Double.parseDouble(s.substring(c + 1));
            }
            if (abs) { x -= doc.ox(); y -= doc.oy(); }
            else { double[] l = pts.get(mode == Mode.LINE || mode == Mode.POLYLINE ? pts.size() - 1 : 0); x += l[0]; y += l[1]; }
            point(new double[]{x, y});
            preview();
            return null;
        } catch (NumberFormatException e) {
            return "Use " + typeHint();
        }
    }

    // ------------------------------------------------------------------ overlay
    private final class Overlay extends View {
        private final TextPainter base = new TextPainter(), edits = new TextPainter(), sel = new TextPainter();
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG), label = new Paint(Paint.ANTI_ALIAS_FLAG);

        Overlay(Context c) {
            super(c);
            sel.overrideColor = HIGHLIGHT;
            line.setStyle(Paint.Style.STROKE);
            label.setTextSize(13 * density);
        }

        private void seg(Canvas c, double[] a, double[] b) {
            float[] p = screen(a[0], a[1]), q = screen(b[0], b[1]);
            c.drawLine(p[0], p[1], q[0], q[1], line);
        }

        @Override protected void onDraw(Canvas c) {
            if (doc == null) return;
            float[] s = st();
            int budget = interacting ? 1500 : Integer.MAX_VALUE;
            if (TextPainter.anyReadable(doc.base, s[0])) base.draw(c, doc.base, s[0], s[1], s[2], dark, budget);
            if (TextPainter.anyReadable(over, s[0])) edits.draw(c, over, s[0], s[1], s[2], dark, budget);
            Mat m = toolMat(cursor);
            if (TextPainter.anyReadable(high, s[0])) {
                if (m == null) sel.draw(c, high, s[0], s[1], s[2], dark, budget);
                else if (mode == Mode.MOVE || mode == Mode.COPY) sel.draw(c, high, s[0], s[1] + (float) m.e * s[0], s[2] - (float) m.f * s[0], dark, budget);
            }
            line.setColor(HIGHLIGHT);
            line.setStrokeWidth(1.6f * density);
            line.setPathEffect(null);
            if (mode == Mode.POLYLINE || mode == Mode.MEASURE) for (int i = 1; i < pts.size(); i++) seg(c, pts.get(i - 1), pts.get(i));
            for (double[] p : pts) {
                float[] q = screen(p[0], p[1]);
                float r = 4 * density;
                c.drawRect(q[0] - r, q[1] - r, q[0] + r, q[1] + r, line);
            }
            if (cursor != null) drawCursor(c);
            if (windowing) {
                boolean cross = winX1 < winX0;
                line.setColor(cross ? 0xFF66BB6A : 0xFF42A5F5);
                if (cross) line.setPathEffect(new DashPathEffect(new float[]{8 * density, 5 * density}, 0));
                c.drawRect(Math.min(winX0, winX1), Math.min(winY0, winY1), Math.max(winX0, winX1), Math.max(winY0, winY1), line);
                line.setPathEffect(null);
            }
        }

        private void drawCursor(Canvas c) {
            float[] q = screen(cursor[0], cursor[1]);
            if (!pts.isEmpty()) {
                double[] l = pts.get(pts.size() - 1);
                line.setPathEffect(new DashPathEffect(new float[]{7 * density, 4 * density}, 0));
                if (mode == Mode.RECT) {
                    float[] p = screen(l[0], l[1]);
                    c.drawRect(Math.min(p[0], q[0]), Math.min(p[1], q[1]), Math.max(p[0], q[0]), Math.max(p[1], q[1]), line);
                } else if (mode == Mode.CIRCLE) {
                    float[] p = screen(l[0], l[1]);
                    c.drawCircle(p[0], p[1], (float) Math.hypot(q[0] - p[0], q[1] - p[1]), line);
                } else if (pts.size() == 1 || mode != Mode.MEASURE) seg(c, l, cursor);
                line.setPathEffect(null);
                double dx = cursor[0] - l[0], dy = cursor[1] - l[1];
                String t = mode == Mode.RECT ? String.format(java.util.Locale.US, "%.3f × %.3f", Math.abs(dx), Math.abs(dy))
                        : String.format(java.util.Locale.US, "%.3f  <%.1f°", Math.hypot(dx, dy), (Math.toDegrees(Math.atan2(dy, dx)) + 360) % 360);
                tag(c, t, q[0] + 14 * density, q[1] - 14 * density);
            }
            float r = 22 * density;
            c.drawLine(q[0] - r, q[1], q[0] + r, q[1], line);
            c.drawLine(q[0], q[1] - r, q[0], q[1] + r, line);
            if (cursorKind != null) {
                float k = 7 * density;
                line.setColor(0xFF66BB6A);
                line.setStrokeWidth(2.5f * density);
                c.drawRect(q[0] - k, q[1] - k, q[0] + k, q[1] + k, line);
                tag(c, cursorKind, q[0] + 14 * density, q[1] + 24 * density);
            }
        }

        private void tag(Canvas c, String t, float x, float y) {
            float w = label.measureText(t), p = 4 * density;
            x = Math.min(x, getWidth() - w - 2 * p);
            label.setColor(0xD0000000);
            c.drawRect(x - p, y - 13 * density, x + w + p, y + p, label);
            label.setColor(0xFFFFFFFF);
            c.drawText(t, x, y, label);
        }
    }
}
