package com.cadlite.viewer.core;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.CharsetEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * An editable drawing. Objects keep their raw DXF data, so saving writes everything that was not
 * edited exactly as it was read; only edited objects, new blocks and new text styles change.
 *
 * Points passed in and out are "view" coordinates: drawing coordinates minus the origin, in double
 * precision. Objects are never modified in place: an edit replaces them, which makes undo exact.
 */
public final class EditDoc {

    private final DxfParser p;
    private final File source;
    /** Opened geometry. Objects that were edited are erased from it and drawn by {@link #overlay}. */
    public final Drawing base;
    private final int baseCount;
    private final BitSet touched = new BitSet();
    private final boolean r12;
    private long nextHandle;
    private int anon;

    private static final class Op {
        int[] killed, born;
        /** Set for a purge: the layers it removed (upper case). The purge itself is done when saving. */
        Set<String> purged;
        Op(int[] k, int[] b) { killed = k; born = b; }
    }
    private final List<Op> undo = new ArrayList<>(), redo = new ArrayList<>();
    private Op saved;

    /** Text style added for Arabic (or null), with its handle. */
    private String arabicStyle, arabicHandle;
    private static final String ARABIC_STYLE = "CADPRO_ARABIC";

    // current properties for new objects
    public String curLayer = "0";
    public int curColor = 256; // ACI, 256 = ByLayer
    public double textHeight;
    /** Drawing units to write in the header ($INSUNITS), or -1 to keep the file's. */
    public int units = -1;

    /** Message from the last command about objects it had to skip, or null. */
    public String note;

    private EditDoc(DxfParser p, Drawing base, File source) {
        this.p = p;
        this.base = base;
        this.source = source;
        this.baseCount = p.objs.size();
        this.r12 = p.version().compareTo("AC1012") < 0;
        this.nextHandle = p.maxHandle + 1;
        for (String n : p.blocks.keySet()) if (n.startsWith("*D")) anon++;
        double h = 0;
        int k = 0;
        for (Geo.Text t : base.texts) if (k < 4000) { h += t.h; k++; }
        double size = Math.max(base.maxX - base.minX, base.maxY - base.minY);
        textHeight = k > 0 ? round2(h / k) : round2(size / 60);
        if (!(textHeight > 0)) textHeight = 1;
    }

    private static double round2(double v) {
        if (!(v > 0)) return 0;
        double e = Math.pow(10, Math.floor(Math.log10(v)) - 1);
        return Double.parseDouble(String.format(Locale.ROOT, "%.3g", Math.rint(v / e) * e));
    }

    public static EditDoc open(File dxf, DxfParser.Progress pr) throws IOException {
        Drawing[] b = new Drawing[1];
        DxfParser p;
        try (InputStream in = new FileInputStream(dxf)) { p = DxfParser.openForEdit(in, pr, b); }
        return new EditDoc(p, b[0], dxf);
    }

    // ------------------------------------------------------------------ access
    public EObj get(int id) { return p.objs.get(id); }
    public boolean isAlive(int id) { return id >= 0 && id < p.objs.size() && p.objs.get(id).alive; }
    public boolean dirty() { return (undo.isEmpty() ? null : undo.get(undo.size() - 1)) != saved; }
    public void markSaved() { saved = undo.isEmpty() ? null : undo.get(undo.size() - 1); }
    /** The drawing came from a safety copy: ask to save it even without further edits. */
    public void markUnsaved() { saved = new Op(null, null); }
    public boolean canUndo() { return !undo.isEmpty(); }
    public boolean canRedo() { return !redo.isEmpty(); }
    public double ox() { return p.ox(); }
    public double oy() { return p.oy(); }
    public List<String> layers() { return base.layerNames; }
    public boolean layerLocked(int i) { return i < p.layerLocked.size() && p.layerLocked.get(i); }

    private boolean usable(EObj o) {
        return o.alive && !o.paper && o.x1 >= o.x0 && base.layerVisible[o.layer] && !p.layerLocked.get(o.layer);
    }

    /** Ids of all selectable objects. */
    public List<Integer> all() {
        List<Integer> l = new ArrayList<>();
        for (EObj o : p.objs) if (usable(o)) l.add(o.id);
        return l;
    }

    /** Number of live model-space objects. */
    public int count() { int n = 0; for (EObj o : p.objs) if (o.alive && !o.paper) n++; return n; }

    private Geo tess(EObj o) {
        Geo g = new Geo();
        p.emitObj(o, g);
        return g;
    }

    private Drawing drawing(Collection<EObj> list) {
        Geo g = new Geo();
        for (EObj o : list) p.emitObj(o, g);
        Drawing d = new Drawing(g, base.layerNames, base.layerColor, base.layerVisible);
        d.originX = base.originX; d.originY = base.originY; d.units = base.units;
        return d;
    }

    /** Geometry of every object that is new or was edited since opening (null when there is none). */
    public Drawing overlay() {
        List<EObj> l = new ArrayList<>();
        for (int i = touched.nextSetBit(0); i >= 0; i = touched.nextSetBit(i + 1)) if (p.objs.get(i).alive) l.add(p.objs.get(i));
        for (int i = baseCount; i < p.objs.size(); i++) if (p.objs.get(i).alive) l.add(p.objs.get(i));
        if (l.isEmpty()) return null;
        Collections.sort(l, (a, b) -> Long.compare(a.order, b.order));
        return drawing(l);
    }

    /** Geometry of the given objects, for highlighting. */
    public Drawing geometry(Collection<Integer> ids) {
        List<EObj> l = new ArrayList<>();
        for (int i : ids) if (isAlive(i)) l.add(p.objs.get(i));
        return l.isEmpty() ? null : drawing(l);
    }

    /** ACI colour of an object, 256 = ByLayer. */
    public int colorOf(int id) { return p.objs.get(id).head.i(62, 256); }

    /** Extents (x0,y0,x1,y1) of the given objects, or null. */
    public double[] bounds(Collection<Integer> ids) {
        double[] b = null;
        for (int i : ids) {
            EObj o = p.objs.get(i);
            if (o.x1 < o.x0) continue;
            if (b == null) b = new double[]{o.x0, o.y0, o.x1, o.y1};
            else { b[0] = Math.min(b[0], o.x0); b[1] = Math.min(b[1], o.y0); b[2] = Math.max(b[2], o.x1); b[3] = Math.max(b[3], o.y1); }
        }
        return b;
    }

    public String describe(int id) {
        EObj o = p.objs.get(id);
        String t = o.type();
        if ("INSERT".equals(t)) return "Block \"" + o.head.s(2, "") + "\"";
        if ("LWPOLYLINE".equals(t) || "POLYLINE".equals(t)) return "Polyline";
        if ("MULTILEADER".equals(t)) return "Multileader";
        if ("TEXT".equals(t) || "MTEXT".equals(t)) return "Text";
        return t.charAt(0) + t.substring(1).toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ picking
    /** Object nearest to a point, or -1. */
    public int pick(double x, double y, double tol) {
        List<EObj> c = new ArrayList<>();
        for (EObj o : p.objs) if (usable(o) && x >= o.x0 - tol && x <= o.x1 + tol && y >= o.y0 - tol && y <= o.y1 + tol) c.add(o);
        // small objects first, so that a budget on very dense views drops only the huge ones
        Collections.sort(c, (a, b) -> Float.compare((a.x1 - a.x0) + (a.y1 - a.y0), (b.x1 - b.x0) + (b.y1 - b.y0)));
        int best = -1, n = 0;
        double bd = tol;
        for (EObj o : c) {
            if (++n > 1500) break;
            double d = distance(tess(o), x, y, tol);
            if (d < bd || (best < 0 && d <= bd)) { bd = d; best = o.id; }
        }
        return best;
    }

    private static double distance(Geo g, double x, double y, double tol) {
        double best = Double.MAX_VALUE;
        for (Geo.FloatList l : g.segs.values()) for (int i = 0; i < l.n; i += 4)
            best = Math.min(best, segDist(l.a[i], l.a[i + 1], l.a[i + 2], l.a[i + 3], x, y));
        for (Geo.Text t : g.texts) {
            double[] q = t.corners();
            double[][] poly = {q};
            double d = inside(poly, x, y) ? tol * 0.35 : edge(q, x, y);
            best = Math.min(best, d);
        }
        for (Geo.Fill f : g.fills) {
            boolean in = false;
            for (float[] lp : f.loops) {
                double[] q = new double[lp.length];
                for (int i = 0; i < q.length; i++) q[i] = lp[i];
                best = Math.min(best, edge(q, x, y));
                in ^= inside(new double[][]{q}, x, y);
            }
            if (in) best = Math.min(best, tol * 0.6); // lines and texts over a fill win
        }
        return best;
    }

    private static double edge(double[] q, double x, double y) {
        double b = Double.MAX_VALUE;
        for (int i = 0, n = q.length / 2; i < n; i++) {
            int j = (i + 1) % n;
            b = Math.min(b, segDist(q[i * 2], q[i * 2 + 1], q[j * 2], q[j * 2 + 1], x, y));
        }
        return b;
    }

    private static boolean inside(double[][] loops, double x, double y) {
        boolean in = false;
        for (double[] q : loops) for (int i = 0, n = q.length / 2, j = n - 1; i < n; j = i++) {
            double yi = q[i * 2 + 1], yj = q[j * 2 + 1];
            if ((yi > y) != (yj > y) && x < (q[j * 2] - q[i * 2]) * (y - yi) / (yj - yi) + q[i * 2]) in = !in;
        }
        return in;
    }

    private static double segDist(double x1, double y1, double x2, double y2, double x, double y) {
        double dx = x2 - x1, dy = y2 - y1, l = dx * dx + dy * dy;
        double t = l == 0 ? 0 : Math.max(0, Math.min(1, ((x - x1) * dx + (y - y1) * dy) / l));
        return Math.hypot(x - x1 - t * dx, y - y1 - t * dy);
    }

    /** Objects inside a rectangle; with crossing, also those that only touch it. */
    public List<Integer> window(double ax, double ay, double bx, double by, boolean crossing) {
        double x0 = Math.min(ax, bx), x1 = Math.max(ax, bx), y0 = Math.min(ay, by), y1 = Math.max(ay, by);
        List<Integer> out = new ArrayList<>();
        for (EObj o : p.objs) {
            if (!usable(o) || o.x1 < x0 || o.x0 > x1 || o.y1 < y0 || o.y0 > y1) continue;
            boolean in = o.x0 >= x0 && o.x1 <= x1 && o.y0 >= y0 && o.y1 <= y1;
            if (in || (crossing && crosses(tess(o), x0, y0, x1, y1))) out.add(o.id);
        }
        return out;
    }

    private static boolean crosses(Geo g, double x0, double y0, double x1, double y1) {
        for (Geo.FloatList l : g.segs.values()) for (int i = 0; i < l.n; i += 4)
            if (segRect(l.a[i], l.a[i + 1], l.a[i + 2], l.a[i + 3], x0, y0, x1, y1)) return true;
        List<double[]> polys = new ArrayList<>();
        for (Geo.Text t : g.texts) polys.add(t.corners());
        for (Geo.Fill f : g.fills) for (float[] lp : f.loops) {
            double[] q = new double[lp.length];
            for (int i = 0; i < q.length; i++) q[i] = lp[i];
            polys.add(q);
        }
        for (double[] q : polys) {
            for (int i = 0, n = q.length / 2; i < n; i++) {
                int j = (i + 1) % n;
                if (segRect(q[i * 2], q[i * 2 + 1], q[j * 2], q[j * 2 + 1], x0, y0, x1, y1)) return true;
            }
            if (inside(new double[][]{q}, (x0 + x1) / 2, (y0 + y1) / 2)) return true;
        }
        return false;
    }

    /** Liang-Barsky segment/rectangle test. */
    private static boolean segRect(double ax, double ay, double bx, double by, double x0, double y0, double x1, double y1) {
        double t0 = 0, t1 = 1, dx = bx - ax, dy = by - ay;
        double[] pp = {-dx, dx, -dy, dy}, q = {ax - x0, x1 - ax, ay - y0, y1 - ay};
        for (int i = 0; i < 4; i++) {
            if (pp[i] == 0) { if (q[i] < 0) return false; }
            else {
                double r = q[i] / pp[i];
                if (pp[i] < 0) { if (r > t1) return false; if (r > t0) t0 = r; }
                else { if (r < t0) return false; if (r < t1) t1 = r; }
            }
        }
        return true;
    }

    /** All selectable objects like the given ones: same type and layer, and for blocks the same block. */
    public Set<Integer> similar(Collection<Integer> ids) {
        Set<String> keys = new HashSet<>();
        for (int i : ids) keys.add(simKey(p.objs.get(i)));
        Set<Integer> out = new LinkedHashSet<>();
        for (EObj o : p.objs) if (usable(o) && keys.contains(simKey(o))) out.add(o.id);
        return out;
    }

    private static String simKey(EObj o) {
        String k = o.type() + "|" + o.layer;
        return "INSERT".equals(o.type()) ? k + "|" + o.head.s(2, "").toUpperCase(Locale.ROOT) : k;
    }

    // ------------------------------------------------------------------ snapping
    public static final class Snap { public double x, y; public String kind; }

    /** Nearest end, middle, centre, insertion or intersection point within tol, or null. */
    public Snap snap(double x, double y, double tol) {
        double best = tol;
        Snap r = null;
        List<float[]> near = new ArrayList<>();
        int n = 0;
        for (EObj o : p.objs) {
            if (!o.alive || o.paper || o.x1 < o.x0 || !base.layerVisible[o.layer]) continue;
            if (x < o.x0 - tol || x > o.x1 + tol || y < o.y0 - tol || y > o.y1 + tol) continue;
            if (++n > 1500) break;
            List<double[]> pts = new ArrayList<>(); // x, y, kind
            boolean exact = points(o, pts);
            for (double[] q : pts) {
                double d = Math.hypot(q[0] - x, q[1] - y) * (q[2] == 1 ? 1.15 : 1); // prefer ends over middles
                if (d < best) { best = d; r = snapOf(q[0], q[1], KINDS[(int) q[2]]); }
            }
            for (Geo.FloatList l : tess(o).segs.values()) for (int i = 0; i < l.n; i += 4) {
                float[] a = l.a;
                if (near.size() < 400 && segDist(a[i], a[i + 1], a[i + 2], a[i + 3], x, y) < tol)
                    near.add(new float[]{a[i], a[i + 1], a[i + 2], a[i + 3]});
                if (!exact) for (int e = 0; e < 4; e += 2) {
                    double d = Math.hypot(a[i + e] - x, a[i + e + 1] - y) * 1.3;
                    if (d < best) { best = d; r = snapOf(a[i + e], a[i + e + 1], "End"); }
                }
            }
        }
        for (int i = 0; i < near.size(); i++) for (int j = i + 1; j < near.size(); j++) {
            float[] a = near.get(i), b = near.get(j);
            double dx = (double) a[2] - a[0], dy = (double) a[3] - a[1], ex = (double) b[2] - b[0], ey = (double) b[3] - b[1];
            double det = dx * ey - dy * ex;
            if (Math.abs(det) < 1e-9 * (Math.hypot(dx, dy) * Math.hypot(ex, ey) + 1e-30)) continue;
            double t = ((b[0] - (double) a[0]) * ey - (b[1] - (double) a[1]) * ex) / det;
            double u = ((b[0] - (double) a[0]) * dy - (b[1] - (double) a[1]) * dx) / det;
            if (t < 0 || t > 1 || u < 0 || u > 1) continue;
            double px = a[0] + t * dx, py = a[1] + t * dy, d = Math.hypot(px - x, py - y) * 1.1;
            if (d < best) { best = d; r = snapOf(px, py, "Intersection"); }
        }
        return r;
    }

    private static final String[] KINDS = {"End", "Middle", "Centre", "Insertion", "Quadrant"};
    private static Snap snapOf(double x, double y, String k) { Snap s = new Snap(); s.x = x; s.y = y; s.kind = k; return s; }

    /** Exact snap points of an object. Returns false if its drawn vertices should be offered as well. */
    private boolean points(EObj o, List<double[]> out) {
        DxfParser.Ent e = o.head;
        double k = e.d(230, 1) < 0 ? -1 : 1, ox = p.ox(), oy = p.oy();
        switch (e.type) {
            case "LINE": {
                double x1 = e.d(10, 0) - ox, y1 = e.d(20, 0) - oy, x2 = e.d(11, 0) - ox, y2 = e.d(21, 0) - oy;
                out.add(new double[]{x1, y1, 0}); out.add(new double[]{x2, y2, 0});
                out.add(new double[]{(x1 + x2) / 2, (y1 + y2) / 2, 1});
                return true;
            }
            case "CIRCLE": case "ARC": {
                double cx = e.d(10, 0), cy = e.d(20, 0), r = e.d(40, 0);
                out.add(new double[]{cx * k - ox, cy - oy, 2});
                if ("CIRCLE".equals(e.type)) {
                    for (int i = 0; i < 4; i++) out.add(new double[]{cx * k + r * Math.cos(i * Math.PI / 2) - ox, cy + r * Math.sin(i * Math.PI / 2) - oy, 4});
                } else {
                    double a = Math.toRadians(e.d(50, 0)), b = Math.toRadians(e.d(51, 360));
                    while (b <= a) b += 2 * Math.PI;
                    double[] q = {a, b, (a + b) / 2};
                    for (int i = 0; i < 3; i++) out.add(new double[]{(cx + r * Math.cos(q[i])) * k - ox, cy + r * Math.sin(q[i]) - oy, i == 2 ? 1 : 0});
                }
                return true;
            }
            case "ELLIPSE": out.add(new double[]{e.d(10, 0) - ox, e.d(20, 0) - oy, 2}); return true;
            case "LWPOLYLINE": {
                List<double[]> v = verts(o);
                boolean closed = (e.i(70, 0) & 1) != 0;
                for (int i = 0; i < v.size(); i++) {
                    double[] a = v.get(i);
                    out.add(new double[]{a[0] * k - ox, a[1] - oy, 0});
                    if (i + 1 < v.size() || closed) {
                        double[] b = v.get((i + 1) % v.size());
                        double mx = (a[0] + b[0]) / 2, my = (a[1] + b[1]) / 2;
                        mx += (b[1] - a[1]) / 2 * a[2]; my -= (b[0] - a[0]) / 2 * a[2]; // middle of a bulged segment
                        out.add(new double[]{mx * k - ox, my - oy, 1});
                    }
                }
                return true;
            }
            case "TEXT": case "MTEXT": out.add(new double[]{e.d(10, 0) * ("TEXT".equals(e.type) ? k : 1) - ox, e.d(20, 0) - oy, 3}); return true;
            case "INSERT": out.add(new double[]{e.d(10, 0) * k - ox, e.d(20, 0) - oy, 3}); return false;
            default: return false;
        }
    }

    /** Polyline vertices: x, y, bulge (in the object's own coordinate system). */
    private static List<double[]> verts(EObj o) {
        List<double[]> v = new ArrayList<>();
        if (o.kids != null) {
            for (DxfParser.Ent k : o.kids)
                if ("VERTEX".equals(k.type) && (k.i(70, 0) & 16) == 0) v.add(new double[]{k.d(10, 0), k.d(20, 0), k.d(42, 0)});
            return v;
        }
        DxfParser.Ent e = o.head;
        for (int i = 0; i < e.n; i++) {
            if (e.c[i] == 10) v.add(new double[]{e.num(i), 0, 0});
            else if (e.c[i] == 20 && !v.isEmpty()) v.get(v.size() - 1)[1] = e.num(i);
            else if (e.c[i] == 42 && !v.isEmpty()) v.get(v.size() - 1)[2] = e.num(i);
        }
        return v;
    }

    // ------------------------------------------------------------------ edit plumbing
    private String handle() { return Long.toHexString(nextHandle++).toUpperCase(Locale.ROOT); }
    private boolean handles() { return p.maxHandle > 0; }

    /** Creates an object from tags. order < 0 = on top of everything. */
    private EObj make(Tags head, List<Tags> kids, long order) {
        EObj o = new EObj();
        o.id = p.objs.size();
        o.order = order >= 0 ? order : o.id;
        o.head = head.ent();
        if (kids != null && !kids.isEmpty()) {
            o.kids = new DxfParser.Ent[kids.size()];
            for (int i = 0; i < o.kids.length; i++) o.kids[i] = kids.get(i).ent();
        }
        p.objs.add(o);
        p.emitObj(o, new Geo()); // bounding box and layer
        return o;
    }

    /** Gives an object copy its own handles and removes links to the original's companions. */
    private void rehandle(Tags t, List<Tags> kids, String owner) {
        if (!handles()) return;
        String h = handle();
        t.stripLinks();
        t.set(5, h);
        if (!r12) {
            if (owner != null) { int i = ownerIdx(t); if (i >= 0) t.v.set(i, owner); else t.insert(t.idx(5) + 1, 330, owner); }
        }
        for (Tags k : kids) {
            k.stripLinks();
            k.set(5, handle());
            int i = ownerIdx(k);
            if (i >= 0) k.v.set(i, h);
        }
    }

    /** Index of the owner group (the 330 before the first subclass marker), or -1. */
    private static int ownerIdx(Tags t) {
        for (int i = 0; i < t.size(); i++) {
            if (t.code(i) == 100) return -1;
            if (t.code(i) == 330) return i;
        }
        return -1;
    }

    private void commit(List<EObj> dead, List<EObj> born) {
        if (dead.isEmpty() && born.isEmpty()) return;
        int[] k = new int[dead.size()], b = new int[born.size()];
        for (int i = 0; i < k.length; i++) k[i] = dead.get(i).id;
        for (int i = 0; i < b.length; i++) b[i] = born.get(i).id;
        Op op = new Op(k, b);
        undo.add(op);
        redo.clear();
        flip(k, false);
        flip(b, true);
    }

    private void flip(int[] ids, boolean alive) {
        BitSet out = new BitSet();
        for (int i : ids) {
            p.objs.get(i).alive = alive;
            if (i < baseCount && !touched.get(i)) { touched.set(i); out.set(i); }
        }
        if (!out.isEmpty()) base.removeOwners(out);
    }

    public boolean undo() {
        if (undo.isEmpty()) return false;
        Op o = undo.remove(undo.size() - 1);
        flip(o.born, false); flip(o.killed, true);
        redo.add(o);
        return true;
    }

    public boolean redo() {
        if (redo.isEmpty()) return false;
        Op o = redo.remove(redo.size() - 1);
        flip(o.killed, false); flip(o.born, true);
        undo.add(o);
        return true;
    }

    // ------------------------------------------------------------------ purge
    /** What a purge would remove. Sizes are those of the drawing saved as DXF. */
    public static final class Purge {
        public int blocks, layers, lineTypes, textStyles, dimStyles, appNames, empty;
        public long before, after;
        private Set<String> layerNames;
        private final List<EObj> dead = new ArrayList<>();
        public boolean none() { return blocks + layers + lineTypes + textStyles + dimStyles + appNames + empty == 0; }
    }

    /** Finds unused definitions, zero-length lines and empty texts. Changes nothing; tmp is a scratch file. */
    public Purge findUnused(File tmp) throws IOException {
        Purge r = new Purge();
        for (EObj o : p.objs) if (o.alive && !p.layerLocked.get(o.layer) && isEmpty(o)) r.dead.add(o);
        r.empty = r.dead.size();
        File all = new File(tmp.getPath() + ".all"), cut = new File(tmp.getPath() + ".cut");
        try {
            write(all, false, Collections.emptySet());
            r.before = all.length();
            int[] done = new int[6]; // already removed by an earlier purge of this drawing
            if (purging()) { done = DxfPurge.run(all, cut, p.charset).removed; r.before = cut.length(); }
            if (r.empty > 0) write(all, false, new HashSet<>(r.dead));
            DxfPurge u = DxfPurge.run(all, cut, p.charset);
            r.after = cut.length();
            int[] n = u.removed;
            r.blocks = n[DxfPurge.BLOCK] - done[DxfPurge.BLOCK]; r.layers = n[DxfPurge.LAYER] - done[DxfPurge.LAYER];
            r.lineTypes = n[DxfPurge.LTYPE] - done[DxfPurge.LTYPE]; r.textStyles = n[DxfPurge.STYLE] - done[DxfPurge.STYLE];
            r.dimStyles = n[DxfPurge.DIMSTYLE] - done[DxfPurge.DIMSTYLE]; r.appNames = n[DxfPurge.APPID] - done[DxfPurge.APPID];
            r.layerNames = u.layers;
        } finally { all.delete(); cut.delete(); }
        return r;
    }

    private boolean isEmpty(EObj o) {
        DxfParser.Ent e = o.head;
        switch (o.type()) {
            case "LINE": return e.d(39, 0) == 0 && e.d(10, 0) == e.d(11, 0) && e.d(20, 0) == e.d(21, 0) && e.d(30, 0) == e.d(31, 0);
            case "TEXT": case "MTEXT": { List<TextRef> t = texts(o.id); // the stored text must be blank too, apart from formatting codes
                return !t.isEmpty() && t.get(0).value.trim().isEmpty() && rawText(e).trim().isEmpty(); }
            default: return false;
        }
    }

    private static String rawText(DxfParser.Ent e) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < e.n; i++) if (e.c[i] == 1 || (e.c[i] == 3 && "MTEXT".equals(e.type))) b.append(e.str(i));
        String s = b.toString();
        return "MTEXT".equals(e.type) ? s.replaceAll("\\\\[ACFHQTWfp][^;\\\\{}]*;|\\\\[PLlOoKkNX~]|[{}]", "") : s;
    }

    /** Applies a purge as one undoable step. */
    public void purge(Purge u) {
        int[] k = new int[u.dead.size()];
        for (int i = 0; i < k.length; i++) k[i] = u.dead.get(i).id;
        Op op = new Op(k, new int[0]);
        op.purged = u.layerNames;
        undo.add(op);
        redo.clear();
        flip(k, false);
        if (u.layerNames.contains(curLayer.toUpperCase(Locale.ROOT))) curLayer = "0";
        note = null;
    }

    private boolean purging() { for (Op o : undo) if (o.purged != null) return true; return false; }

    /** The layer was purged: it is empty and will not be saved. */
    public boolean layerPurged(int i) {
        String n = base.layerNames.get(i).toUpperCase(Locale.ROOT);
        for (Op o : undo) if (o.purged != null && o.purged.contains(n)) return true;
        return false;
    }

    private void skipped(Map<String, Integer> m, String verb) {
        if (m.isEmpty()) { note = null; return; }
        StringBuilder sb = new StringBuilder("Not ").append(verb).append(": ");
        boolean first = true;
        for (Map.Entry<String, Integer> e : m.entrySet()) {
            if (!first) sb.append(", ");
            sb.append(e.getValue()).append(" ").append(e.getKey().toLowerCase(Locale.ROOT));
            first = false;
        }
        note = sb.toString();
    }

    private static List<Integer> ids(List<EObj> l) { List<Integer> r = new ArrayList<>(); for (EObj o : l) r.add(o.id); return r; }

    // ------------------------------------------------------------------ commands on a selection
    public void erase(Collection<Integer> sel) {
        List<EObj> dead = new ArrayList<>();
        for (int i : sel) if (isAlive(i)) dead.add(p.objs.get(i));
        commit(dead, new ArrayList<>());
    }

    /** View-coordinate transform to drawing coordinates. */
    private Mat world(Mat m) { return Mat.translate(p.ox(), p.oy()).mul(m).mul(Mat.translate(-p.ox(), -p.oy())); }

    /**
     * Moves/rotates/mirrors the objects by m (view coordinates). With copy, the originals stay.
     * Returns the ids of the resulting objects; objects that can't be transformed are kept and reported in {@link #note}.
     */
    public List<Integer> transform(Collection<Integer> sel, Mat m, boolean copy) {
        List<EObj> dead = new ArrayList<>(), born = new ArrayList<>();
        Map<String, Integer> bad = new LinkedHashMap<>();
        Mat w = world(m);
        for (int i : sel) {
            if (!isAlive(i)) continue;
            EObj o = p.objs.get(i);
            try {
                Tags t = Tags.of(o.head);
                List<Tags> k = Xform.kidTags(o);
                if (w.det() < 0) { centre(t, o); for (Tags q : k) if ("ATTRIB".equals(q.type)) centre(q, null); }
                Xform.apply(t, k, w);
                if ("DIMENSION".equals(t.type)) dimBlock(t, w);
                if (copy) rehandle(t, k, null);
                born.add(make(t, k, copy ? -1 : o.order));
                if (!copy) dead.add(o);
            } catch (Xform.Unsupported | RuntimeException e) {
                bad.merge(o.type(), 1, Integer::sum);
            }
        }
        commit(dead, born);
        skipped(bad, copy ? "copied" : "changed");
        return ids(born);
    }

    /**
     * Text in a right-to-left SHX font starts at its right end, so left/right alignment can't simply
     * be swapped when mirroring. It is centred on the place it occupies first (width estimated).
     */
    private void centre(Tags t, EObj o) {
        if (!"TEXT".equals(t.type) && !"ATTRIB".equals(t.type)) return;
        if (t.i(72, 0) != 0 || !p.arabicStyle(t.s(7, "STANDARD"))) return;
        EObj x = o;
        if (x == null) { x = new EObj(); x.head = t.ent(); }
        Geo g = tess(x);
        if (g.texts.isEmpty()) return;
        Geo.Text s = g.texts.get(0);
        double w = s.maxWidth() / 2, k = t.d(230, 1) < 0 ? -1 : 1;
        double cx = (s.x + p.ox() - Math.cos(s.rot) * w) * k, cy = s.y + p.oy() - Math.sin(s.rot) * w;
        t.set(72, "1", 51, 41, 40);
        if (t.has(11)) { t.set(11, cx); t.set(21, cy); }
        else { int i = t.has(30) ? t.idx(30) + 1 : t.idx(20) + 1; t.insert(i, 11, Tags.fmt(cx)); t.insert(i + 1, 21, Tags.fmt(cy)); t.insert(i + 2, 31, "0.0"); }
    }

    /** A dimension is drawn from its own hidden block, so the changed dimension gets a changed block. */
    private void dimBlock(Tags t, Mat w) {
        DxfParser.Block b = p.blocks.get(t.s(2, "").toUpperCase(Locale.ROOT));
        if (b == null) return;
        String name;
        do name = "*D" + (++anon); while (p.blocks.containsKey(name.toUpperCase(Locale.ROOT)));
        DxfParser.Block n = newBlock(name, 0, 0);
        Mat bw = w.mul(Mat.translate(-b.bx, -b.by));
        for (EObj x : DxfParser.group(b.ents)) {
            Tags xt = Tags.of(x.head);
            List<Tags> k = Xform.kidTags(x);
            try { Xform.apply(xt, k, bw); } catch (Xform.Unsupported | RuntimeException e) { continue; }
            addTo(n, xt, k);
        }
        t.set(2, name);
    }

    private DxfParser.Block newBlock(String name, double bx, double by) {
        DxfParser.Block n = new DxfParser.Block();
        n.name = name;
        n.added = true;
        n.bx = bx; n.by = by;
        if (handles()) { n.handle = handle(); n.begin = handle(); n.end = handle(); }
        p.blocks.put(name.toUpperCase(Locale.ROOT), n);
        if (n.handle != null) p.blockByHandle.put(n.handle, name);
        return n;
    }

    private void addTo(DxfParser.Block b, Tags t, List<Tags> kids) {
        rehandle(t, kids, b.handle);
        b.ents.add(t.ent());
        for (Tags k : kids) b.ents.add(k.ent());
    }

    public List<Integer> setColor(Collection<Integer> sel, int aci) {
        return change(sel, (t, k) -> {
            t.remove(420); t.remove(430);
            t.set(62, Integer.toString(aci), 6, 8);
            if ("MULTILEADER".equals(t.type)) { // make line and text follow the object's colour
                int sec = 0;
                for (int i = 0; i < t.size(); i++) {
                    int c = t.code(i);
                    if (c == 300) sec = 1; else if (c == 301) sec = 0; else if (c == 302) sec = 2; else if (c == 303) sec = 1;
                    if ((sec == 1 && c == 90) || (sec == 0 && (c == 91 || c == 92))) t.v.set(i, "-1056964608"); // ByBlock
                }
            }
            return true;
        });
    }

    public List<Integer> setLayer(Collection<Integer> sel, String layer) {
        return change(sel, (t, k) -> {
            t.set(8, layer);
            for (Tags x : k) x.set(8, layer);
            return true;
        });
    }

    private interface Change { boolean apply(Tags t, List<Tags> kids); }

    private List<Integer> change(Collection<Integer> sel, Change ch) {
        List<EObj> dead = new ArrayList<>(), born = new ArrayList<>();
        for (int i : sel) {
            if (!isAlive(i)) continue;
            EObj o = p.objs.get(i);
            Tags t = Tags.of(o.head);
            List<Tags> k = Xform.kidTags(o);
            if (!ch.apply(t, k)) continue;
            born.add(make(t, k, o.order));
            dead.add(o);
        }
        commit(dead, born);
        note = null;
        return ids(born);
    }

    // ------------------------------------------------------------------ new objects (view coordinates)
    private Tags fresh(String type, String sub) {
        Tags t = new Tags(type);
        if (handles()) t.add(5, handle());
        if (!r12) {
            if (p.modelSpace != null) t.add(330, p.modelSpace);
            t.add(100, "AcDbEntity");
        }
        t.add(8, curLayer);
        if (curColor != 256) t.add(62, Integer.toString(curColor));
        if (!r12) t.add(100, sub);
        return t;
    }

    private int addOne(Tags t, List<Tags> kids) {
        List<EObj> b = new ArrayList<>();
        b.add(make(t, kids, -1));
        commit(new ArrayList<>(), b);
        note = null;
        return b.get(0).id;
    }

    public int addLine(double x1, double y1, double x2, double y2) {
        return addOne(fresh("LINE", "AcDbLine").pt(10, x1 + p.ox(), y1 + p.oy()).pt(11, x2 + p.ox(), y2 + p.oy()), null);
    }

    public int addCircle(double x, double y, double r) {
        return addOne(fresh("CIRCLE", "AcDbCircle").pt(10, x + p.ox(), y + p.oy()).add(40, r), null);
    }

    public int addPolyline(List<double[]> pts, boolean closed) {
        if (r12) {
            Tags t = fresh("POLYLINE", "").add(66, "1").pt(10, 0, 0).add(70, closed ? "1" : "0");
            return addOne(t, r12Verts(pts));
        }
        Tags t = fresh("LWPOLYLINE", "AcDbPolyline").add(90, pts.size()).add(70, closed ? "1" : "0").add(43, "0.0");
        for (double[] q : pts) t.add(10, q[0] + p.ox()).add(20, q[1] + p.oy());
        return addOne(t, null);
    }

    private List<Tags> r12Verts(List<double[]> pts) {
        List<Tags> k = new ArrayList<>();
        for (double[] q : pts) {
            Tags v = new Tags("VERTEX");
            if (handles()) v.add(5, handle());
            k.add(v.add(8, curLayer).pt(10, q[0] + p.ox(), q[1] + p.oy()));
        }
        Tags s = new Tags("SEQEND");
        if (handles()) s.add(5, handle());
        k.add(s.add(8, curLayer));
        return k;
    }

    /** Adds text (several lines become MTEXT). Arabic is stored as real Arabic in an Arial style. */
    public int addText(double x, double y, String text, double height, double rotDeg) {
        String style = styleFor("Standard", text);
        boolean multi = text.indexOf('\n') >= 0 && !r12;
        double wx = x + p.ox(), wy = y + p.oy();
        textHeight = height;
        if (multi) {
            Tags t = fresh("MTEXT", "AcDbMText").pt(10, wx, wy).add(40, height).add(41, "0.0").add(71, "1").add(72, "5");
            mtextContent(t, escapeM(text));
            return addOne(t.add(7, style).add(50, rotDeg), null);
        }
        Tags t = fresh("TEXT", "AcDbText").pt(10, wx, wy).add(40, height).add(1, text.replace('\n', ' ')).add(50, rotDeg).add(7, style);
        if (!r12) t.add(100, "AcDbText");
        return addOne(t, null);
    }

    private static void mtextContent(Tags t, String s) {
        int i = 0;
        while (s.length() - i > 250) {
            int e = i + 250;
            if (Character.isHighSurrogate(s.charAt(e - 1))) e--;
            t.add(3, s.substring(i, e));
            i = e;
        }
        t.add(1, s.substring(i));
    }

    private static String escapeM(String s) {
        return s.replace("\\", "\\\\").replace("{", "\\{").replace("}", "\\}").replace("\r", "").replace("\n", "\\P");
    }

    static boolean hasArabic(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 0x0600 && c <= 0x06FF) || (c >= 0x0750 && c <= 0x077F) || (c >= 0xFB50 && c <= 0xFDFF) || (c >= 0xFE70 && c <= 0xFEFF)) return true;
        }
        return false;
    }

    /** Keeps the style if its font can show the text; otherwise returns an Arial style. */
    private String styleFor(String style, String text) {
        String f = p.styleFont.get(style.toUpperCase(Locale.ROOT));
        boolean mapped = ArabicShx.isMappedFont(f);
        boolean ttf = f != null && f.toLowerCase(Locale.ROOT).matches(".*\\.(ttf|ttc|otf)$");
        if (!mapped && (ttf || !hasArabic(text))) return style;
        if (arabicStyle == null) {
            for (Map.Entry<String, String> e : p.styleFont.entrySet())
                if (e.getValue() != null && e.getValue().toLowerCase(Locale.ROOT).matches("(.*[/\\\\])?(arial|tahoma|times)\\.ttf")) {
                    arabicStyle = e.getKey();
                    for (Map.Entry<String, String> h : p.styleByHandle.entrySet())
                        if (h.getValue().equalsIgnoreCase(arabicStyle)) { arabicStyle = h.getValue(); arabicHandle = h.getKey(); }
                }
            if (arabicStyle == null && p.tableHandle.containsKey("STYLE")) {
                arabicStyle = ARABIC_STYLE;
                arabicHandle = handles() ? handle() : null;
                p.styleFont.put(ARABIC_STYLE, "arial.ttf");
                if (arabicHandle != null) p.styleByHandle.put(arabicHandle, ARABIC_STYLE);
                styleAdded = true;
            }
            if (arabicStyle == null) return style;
        }
        return arabicStyle;
    }
    private boolean styleAdded;

    // ------------------------------------------------------------------ editing text
    public static final class TextRef {
        public String label, value;
        int kid = -1; // attribute index, or -1 for the object itself
    }

    /** Editable texts of an object: its content, or the attributes of a block. Empty if it has none. */
    public List<TextRef> texts(int id) {
        EObj o = p.objs.get(id);
        List<TextRef> l = new ArrayList<>();
        DxfParser.Ent e = o.head;
        switch (e.type) {
            case "TEXT": l.add(ref("Text", DxfParser.cleanText(e.s(1, ""), false, p.arabicStyle(e.s(7, "STANDARD"))), -1)); break;
            case "MTEXT": {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < e.n; i++) { if (e.c[i] == 101) break; if (e.c[i] == 3) sb.append(e.str(i)); }
                sb.append(e.s(1, ""));
                l.add(ref("Text", DxfParser.cleanText(sb.toString(), true, p.arabicStyle(e.s(7, "STANDARD"))), -1));
                break;
            }
            case "MULTILEADER": case "MLEADER": {
                MLeader m = MLeader.parse(e);
                if (m.hasText && m.text != null) l.add(ref("Text", DxfParser.cleanText(m.text, true, p.arabicStyle(leaderStyle(m))), -1));
                break;
            }
            case "INSERT":
                if (o.kids != null) for (int i = 0; i < o.kids.length; i++) {
                    DxfParser.Ent k = o.kids[i];
                    if ("ATTRIB".equals(k.type)) l.add(ref(k.s(2, "Attribute"), DxfParser.cleanText(k.s(1, ""), false, p.arabicStyle(k.s(7, "STANDARD"))), i));
                }
                break;
            default:
        }
        return l;
    }

    private static TextRef ref(String label, String v, int kid) { TextRef r = new TextRef(); r.label = label; r.value = v; r.kid = kid; return r; }

    private String leaderStyle(MLeader m) {
        String s = m.styleHandle != null ? p.styleByHandle.get(m.styleHandle.toUpperCase(Locale.ROOT)) : null;
        return s == null && m.ctxStyle != null ? p.styleByHandle.get(m.ctxStyle.toUpperCase(Locale.ROOT)) : s;
    }

    /** Height of a TEXT or MTEXT object, or 0. */
    public double heightOf(int id) {
        DxfParser.Ent e = p.objs.get(id).head;
        return "TEXT".equals(e.type) || "MTEXT".equals(e.type) ? e.d(40, 0) : 0;
    }

    /** Writes back edited texts (refs from {@link #texts}); height > 0 also changes the text height. */
    public int setTexts(int id, List<TextRef> refs, double height) {
        List<TextRef> old = texts(id);
        List<Integer> r = change(Collections.singletonList(id), (t, kids) -> {
            boolean ch = false;
            for (int n = 0; n < refs.size(); n++) {
                TextRef a = refs.get(n);
                if (a.value.equals(old.get(n).value)) continue;
                ch = true;
                Tags x = a.kid < 0 ? t : kids.get(a.kid);
                if ("MULTILEADER".equals(x.type) || "MLEADER".equals(x.type)) leaderText(x, a.value);
                else if ("MTEXT".equals(x.type)) {
                    int emb = x.idx(101);
                    if (emb >= 0) while (emb < x.size() && x.code(emb) < 1000) x.removeAt(emb);
                    int at = x.has(3) ? x.idx(3) : x.idx(1);
                    x.remove(3); x.remove(1);
                    Tags c = new Tags("");
                    mtextContent(c, escapeM(a.value));
                    at = at < 0 ? x.size() : Math.min(at, x.size());
                    for (int i = c.size() - 1; i >= 0; i--) x.insert(at, c.code(i), c.v.get(i));
                    x.set(7, styleFor(x.s(7, "Standard"), a.value), 1);
                } else {
                    String st = x.s(7, "Standard"), ns = styleFor(st, a.value);
                    if (!ns.equals(st) && p.arabicStyle(st) && x.i(72, 0) == 0) {
                        // the old right-to-left font started at the right end: keep the text in place
                        int vc = "TEXT".equals(x.type) ? 73 : 74;
                        if (x.i(vc, 0) == 0 || !x.has(11)) {
                            double px = x.d(10, 0), py = x.d(20, 0);
                            int k = x.has(30) ? x.idx(30) + 1 : x.idx(20) + 1;
                            if (x.has(11)) { x.set(11, px); x.set(21, py); }
                            else { x.insert(k, 11, Tags.fmt(px)); x.insert(k + 1, 21, Tags.fmt(py)); x.insert(k + 2, 31, "0.0"); }
                        }
                        x.set(72, "2", 51, 41, 40);
                    }
                    x.set(1, a.value.replace('\n', ' '), 40);
                    x.set(7, ns, 1);
                }
            }
            if (height > 0 && Math.abs(height - t.d(40, 0)) > 1e-9 && ("TEXT".equals(t.type) || "MTEXT".equals(t.type))) { t.set(40, height); ch = true; }
            return ch;
        });
        return r.isEmpty() ? id : r.get(0);
    }

    private void leaderText(Tags t, String v) {
        int sec = 0;
        MLeader m = MLeader.parse(t.ent());
        String st = leaderStyle(m), ns = styleFor(st == null ? "Standard" : st, v);
        String nh = ns.equals(st) ? null : arabicHandle;
        for (int i = 0; i < t.size(); i++) {
            int c = t.code(i);
            if (c == 300) sec = 1; else if (c == 301) sec = 0; else if (c == 302) sec = 2; else if (c == 303) sec = 1;
            else if (sec == 1 && c == 304 && !t.v.get(i).trim().startsWith("LEADER")) t.v.set(i, escapeM(v));
            else if (nh != null && ((sec == 1 && c == 340) || (sec == 0 && c == 343))) t.v.set(i, nh);
        }
    }

    // ------------------------------------------------------------------ block / explode
    /** Null if the name can be used for a new block, otherwise why not. */
    public String blockNameError(String name) {
        if (name == null || name.trim().isEmpty()) return "Enter a name";
        if (name.matches(".*[<>/\\\\\":;?*|,=`].*")) return "These characters can't be used: < > / \\ \" : ; ? * | , = `";
        if (p.blocks.containsKey(name.trim().toUpperCase(Locale.ROOT))) return "A block named \"" + name.trim() + "\" already exists";
        return null;
    }

    public String suggestBlockName() {
        int i = 1;
        while (p.blocks.containsKey("BLOCK" + i)) i++;
        return "Block" + i;
    }

    /** Turns the objects into one block with the given base point. Returns the new block reference. */
    public int makeBlock(Collection<Integer> sel, String name, double x, double y) {
        double wx = x + p.ox(), wy = y + p.oy();
        DxfParser.Block b = newBlock(name.trim(), wx, wy);
        List<EObj> dead = new ArrayList<>(), born = new ArrayList<>(), src = new ArrayList<>();
        for (int i : sel) if (isAlive(i)) src.add(p.objs.get(i));
        Collections.sort(src, (q, r) -> Long.compare(q.order, r.order));
        for (EObj o : src) {
            addTo(b, Tags.of(o.head), Xform.kidTags(o));
            dead.add(o);
        }
        int keep = curColor;
        curColor = 256;
        Tags t = fresh("INSERT", "AcDbBlockReference").add(2, b.name).pt(10, wx, wy);
        curColor = keep;
        born.add(make(t, null, -1));
        commit(dead, born);
        note = null;
        return born.get(0).id;
    }

    /** Breaks objects into their parts. Objects that have none are left and reported in {@link #note}. */
    public List<Integer> explode(Collection<Integer> sel) {
        List<EObj> dead = new ArrayList<>(), born = new ArrayList<>();
        Map<String, Integer> bad = new LinkedHashMap<>();
        for (int i : sel) {
            if (!isAlive(i)) continue;
            EObj o = p.objs.get(i);
            List<EObj> parts = null;
            int mark = p.objs.size();
            try { parts = parts(o); } catch (RuntimeException e) { /* malformed object */ }
            if (parts == null || parts.isEmpty()) {
                while (p.objs.size() > mark) p.objs.remove(p.objs.size() - 1);
                bad.merge(o.type(), 1, Integer::sum);
                continue;
            }
            dead.add(o);
            born.addAll(parts);
        }
        commit(dead, born);
        skipped(bad, "exploded");
        return ids(born);
    }

    private List<EObj> parts(EObj o) {
        DxfParser.Ent e = o.head;
        List<EObj> out = new ArrayList<>();
        switch (e.type) {
            case "INSERT": {
                DxfParser.Block b = p.blocks.get(e.s(2, "").toUpperCase(Locale.ROOT));
                if (b == null) return null;
                Mat f = e.d(230, 1) < 0 ? Mat.MIRROR_X : Mat.IDENTITY;
                double sx = e.d(41, 1), sy = e.d(42, 1);
                if (sx == 0) sx = 1;
                if (sy == 0) sy = 1;
                Mat m0 = f.mul(Mat.translate(e.d(10, 0), e.d(20, 0))).mul(Mat.rotate(Math.toRadians(e.d(50, 0))));
                int cols = Math.max(1, Math.min(e.i(70, 1), 1000)), rows = Math.max(1, Math.min(e.i(71, 1), 1000));
                List<EObj> ents = DxfParser.group(b.ents);
                for (int r = 0; r < rows; r++) for (int c = 0; c < cols; c++) {
                    Mat m = m0.mul(Mat.translate(c * e.d(44, 0), r * e.d(45, 0))).mul(Mat.scale(sx, sy)).mul(Mat.translate(-b.bx, -b.by));
                    for (EObj x : ents) if (!"ATTDEF".equals(x.type())) part(out, x, m, o);
                }
                if (o.kids != null) for (DxfParser.Ent k : o.kids)
                    if ("ATTRIB".equals(k.type) && (k.i(70, 0) & 1) == 0 && !k.s(1, "").trim().isEmpty()) out.add(attribText(k, o));
                return out;
            }
            case "DIMENSION": {
                DxfParser.Block b = p.blocks.get(e.s(2, "").toUpperCase(Locale.ROOT));
                if (b == null) return null;
                for (EObj x : DxfParser.group(b.ents)) part(out, x, Mat.translate(-b.bx, -b.by), o);
                return out;
            }
            case "MULTILEADER": case "MLEADER": {
                Tags cur = null;
                for (String[] g : DxfDowngrade.plain(e, p.styleByHandle, p.blockByHandle)) {
                    int code = Integer.parseInt(g[0].trim());
                    if (code == 0) { if (cur != null) out.add(own(cur, null, o)); cur = new Tags(g[1]); }
                    else if (cur != null) cur.add(code, g[1]);
                }
                if (cur != null) out.add(own(cur, null, o));
                return out;
            }
            case "LWPOLYLINE": case "POLYLINE": {
                if ((e.i(70, 0) & (16 | 64)) != 0) return flatten(o);
                List<double[]> v = verts(o);
                Mat f = (e.i(70, 0) & 8) == 0 && e.d(230, 1) < 0 ? Mat.MIRROR_X : Mat.IDENTITY;
                int n = (e.i(70, 0) & 1) != 0 ? v.size() : v.size() - 1;
                for (int i = 0; i < n; i++) {
                    double[] a = v.get(i), b = v.get((i + 1) % v.size());
                    double ax = f.x(a[0], a[1]), bx = f.x(b[0], b[1]), bu = f.det() < 0 ? -a[2] : a[2];
                    if (ax == bx && a[1] == b[1]) continue;
                    if (Math.abs(bu) < 1e-9) out.add(own(like(o, "LINE", "AcDbLine").pt(10, ax, a[1]).pt(11, bx, b[1]), null, o));
                    else {
                        double dx = bx - ax, dy = b[1] - a[1], k = (1 - bu * bu) / (4 * bu); // centre offset / chord
                        double cx = (ax + bx) / 2 - dy * k, cy = (a[1] + b[1]) / 2 + dx * k;
                        double s = Math.atan2(a[1] - cy, ax - cx), t = Math.atan2(b[1] - cy, bx - cx);
                        if (bu < 0) { double z = s; s = t; t = z; }
                        Tags arc = like(o, "ARC", "AcDbCircle").pt(10, cx, cy).add(40, Math.hypot(ax - cx, a[1] - cy));
                        if (!r12) arc.add(100, "AcDbArc");
                        out.add(own(arc.add(50, (Math.toDegrees(s) + 360) % 360).add(51, (Math.toDegrees(t) + 360) % 360), null, o));
                    }
                }
                return out;
            }
            case "LEADER": case "3DFACE": return flatten(o);
            case "MTEXT": {
                textLines(out, tess(o).texts.get(0), styleOf(e), o, o);
                return out;
            }
            default: return null;
        }
    }

    private static String styleOf(DxfParser.Ent e) { return e.s(7, "Standard"); }

    /** One TEXT per line of a drawn text; look gives layer and colour. */
    private void textLines(List<EObj> out, Geo.Text t, String font, EObj look, EObj from) {
        double up = 1.656 * t.h, cs = Math.cos(t.rot), sn = Math.sin(t.rot);
        double th = t.multi ? t.h + up * (t.lines.length - 1) : t.h;
        double top = t.vAlign == 3 ? 0 : t.vAlign == 2 ? th / 2 : th; // from the anchor to the top edge
        String style = styleFor(font, String.join("", t.lines));
        for (int i = 0; i < t.lines.length; i++) {
            if (t.lines[i].trim().isEmpty()) continue;
            double d = top - t.h - i * up, x = t.x + p.ox() - sn * d, y = t.y + p.oy() + cs * d;
            Tags k = like(look, "TEXT", "AcDbText").pt(10, x, y).add(40, t.h).add(1, t.lines[i]).add(50, Math.toDegrees(t.rot)).add(41, t.widthFactor).add(7, style);
            if (t.hAlign != 0) k.add(72, Integer.toString(t.hAlign)).pt(11, x, y);
            if (!r12) k.add(100, "AcDbText");
            out.add(own(k, null, from));
        }
    }

    /** One entity of a block, placed in model space with the block reference's layer and colour where it inherits them. */
    private void part(List<EObj> out, EObj x, Mat m, EObj ins) {
        if (x.head.i(60, 0) == 1) return;
        Tags t = Tags.of(x.head);
        List<Tags> k = Xform.kidTags(x);
        inherit(t, ins.head);
        for (Tags q : k) inherit(q, ins.head);
        try {
            Xform.apply(t, k, m);
            if ("DIMENSION".equals(t.type)) dimBlock(t, m);
            out.add(own(t, k, ins));
        } catch (Xform.Unsupported | RuntimeException e) {
            // No exact equivalent (e.g. arcs in an unevenly scaled polyline): keep its drawn shape.
            EObj tmp = new EObj();
            tmp.head = x.head; tmp.kids = x.kids;
            Geo g = new Geo();
            p.emitAt(tmp, g, Mat.translate(-p.ox(), -p.oy()).mul(m));
            out.addAll(shapes(g, t, ins));
        }
    }

    private static void inherit(Tags t, DxfParser.Ent ins) {
        if ("0".equals(t.s(8, "0"))) t.set(8, ins.s(8, "0"));
        if (t.i(62, 256) == 0 && !t.has(420)) {
            t.remove(62);
            if (ins.has(62)) t.set(62, ins.s(62, "256"), 8);
            if (ins.has(420)) t.set(420, ins.s(420, "0"), 62);
        }
    }

    private EObj own(Tags t, List<Tags> kids, EObj from) {
        List<Tags> k = kids == null ? new ArrayList<>() : kids;
        t.remove(67); t.remove(410);
        rehandle2(t, k);
        return make(t, k, from.order);
    }

    private void rehandle2(Tags t, List<Tags> k) {
        if (!handles()) return;
        if (!t.has(5)) t.insert(0, 5, "0");
        rehandle(t, k, p.modelSpace);
    }

    /** Empty entity with the layer and colour of o. */
    private Tags like(EObj o, String type, String sub) {
        Tags t = new Tags(type);
        if (!r12) t.add(100, "AcDbEntity");
        t.add(8, o.head.s(8, "0"));
        for (int c : new int[]{6, 62, 420}) if (o.head.has(c)) t.add(c, o.head.s(c, ""));
        if (!r12) t.add(100, sub);
        return t;
    }

    private EObj attribText(DxfParser.Ent k, EObj ins) {
        Tags a = Tags.of(k), t = new Tags("TEXT");
        inherit(a, ins.head);
        if (!r12) t.add(100, "AcDbEntity");
        t.add(8, a.s(8, "0"));
        for (int c : new int[]{62, 420}) if (a.has(c)) t.add(c, a.s(c, ""));
        if (!r12) t.add(100, "AcDbText");
        for (int c : new int[]{10, 20, 30, 40, 1, 50, 41, 51, 7, 71, 72, 11, 21, 31, 210, 220, 230}) if (a.has(c)) t.add(c, a.s(c, ""));
        if (!r12) t.add(100, "AcDbText");
        if (a.has(74)) t.add(73, a.s(74, "0"));
        return own(t, null, ins);
    }

    private List<EObj> flatten(EObj o) { return shapes(tess(o), Tags.of(o.head), o); }

    /** Drawn geometry as polylines, solid hatches and texts. */
    private List<EObj> shapes(Geo g, Tags style, EObj from) {
        List<EObj> out = new ArrayList<>();
        EObj st = new EObj();
        Tags sh = new Tags("X").add(8, style.s(8, "0"));
        for (int c : new int[]{62, 420}) if (style.has(c)) sh.add(c, style.s(c, ""));
        st.head = sh.ent();
        for (Geo.FloatList l : g.segs.values()) {
            int i = 0;
            while (i < l.n) {
                List<double[]> pts = new ArrayList<>();
                pts.add(new double[]{l.a[i], l.a[i + 1]});
                pts.add(new double[]{l.a[i + 2], l.a[i + 3]});
                i += 4;
                while (i < l.n && l.a[i] == l.a[i - 2] && l.a[i + 1] == l.a[i - 1]) { pts.add(new double[]{l.a[i + 2], l.a[i + 3]}); i += 4; }
                Tags t;
                if (pts.size() == 2) t = like(st, "LINE", "AcDbLine").pt(10, pts.get(0)[0] + p.ox(), pts.get(0)[1] + p.oy()).pt(11, pts.get(1)[0] + p.ox(), pts.get(1)[1] + p.oy());
                else if (r12) { out.add(own(like(st, "POLYLINE", "").add(66, "1").pt(10, 0, 0).add(70, "0"), r12Verts(pts), from)); continue; }
                else {
                    t = like(st, "LWPOLYLINE", "AcDbPolyline").add(90, pts.size()).add(70, "0").add(43, "0.0");
                    for (double[] q : pts) t.add(10, q[0] + p.ox()).add(20, q[1] + p.oy());
                }
                out.add(own(t, null, from));
            }
        }
        for (Geo.Text t : g.texts) textLines(out, t, "Standard", st, from);
        if (!r12) for (Geo.Fill f : g.fills) {
            Tags t = like(st, "HATCH", "AcDbHatch").pt(10, 0, 0).add(210, "0.0").add(220, "0.0").add(230, "1.0")
                    .add(2, "SOLID").add(70, "1").add(71, "0").add(91, f.loops.length);
            for (float[] lp : f.loops) {
                t.add(92, "2").add(72, "0").add(73, "1").add(93, lp.length / 2);
                for (int i = 0; i + 1 < lp.length; i += 2) t.add(10, lp[i] + p.ox()).add(20, lp[i + 1] + p.oy());
                t.add(97, "0");
            }
            t.add(75, "0").add(76, "1").add(98, "0");
            out.add(own(t, null, from));
        }
        return out;
    }

    // ------------------------------------------------------------------ save
    /**
     * Writes the drawing as DXF. Sections other than the edited parts are copied from the original.
     * With ascii, every non-ASCII character is written as a \\U+XXXX escape (for the DWG converter).
     */
    public void save(File out, boolean ascii) throws IOException {
        if (!purging()) { write(out, ascii, Collections.emptySet()); return; }
        File full = new File(out.getPath() + ".full"), part = new File(out.getPath() + ".part");
        try {
            write(full, ascii, Collections.emptySet());
            DxfPurge.run(full, part, p.charset);
        } finally { full.delete(); }
        if (out.exists() && !out.delete()) throw new IOException("cannot replace " + out.getName());
        if (!part.renameTo(out)) throw new IOException("cannot write " + out.getName());
    }

    private void write(File out, boolean ascii, Set<EObj> without) throws IOException {
        List<EObj> live = new ArrayList<>();
        Set<String> gone = new HashSet<>(), kept = new HashSet<>();
        for (EObj o : p.objs) if (o.alive && !without.contains(o)) { live.add(o); kept.add(o.head.s(5, "").toUpperCase(Locale.ROOT)); }
        for (int i = 0; i < baseCount; i++) {
            EObj o = p.objs.get(i);
            String h = o.head.s(5, "").toUpperCase(Locale.ROOT);
            if (!o.alive && !kept.contains(h)) gone.add(h);
        }
        Collections.sort(live, (a, b) -> Long.compare(a.order, b.order));
        List<DxfParser.Block> nb = usedNewBlocks(live);
        File tmp = new File(out.getPath() + ".part");
        CharsetEncoder enc = p.charset.newEncoder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(new FileInputStream(source), p.charset), 1 << 16);
             BufferedWriter bw = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(tmp), p.charset), 1 << 16)) {
            Out w = new Out(bw, ascii ? null : enc);
            String section = null, table = null, var = null, obj = null;
            boolean wroteEntities = false, skip = false;
            String cl, vl;
            while ((cl = r.readLine()) != null) {
                if (cl.trim().isEmpty()) continue;
                if ((vl = r.readLine()) == null) break;
                int code;
                try { code = Integer.parseInt(cl.trim()); } catch (NumberFormatException e) { code = -9999; }
                String v = vl.trim();
                if (code == 0) {
                    obj = v;
                    if ("SECTION".equals(v)) { section = ""; table = null; w.raw(cl, vl); continue; }
                    if ("ENDSEC".equals(v)) {
                        if ("BLOCKS".equals(section)) for (DxfParser.Block b : nb) block(w, b);
                        section = null; skip = false;
                    }
                    if ("TABLE".equals(v)) table = "";
                    if ("ENDTAB".equals(v)) {
                        if ("STYLE".equals(table) && styleAdded) style(w);
                        if ("BLOCK_RECORD".equals(table)) for (DxfParser.Block b : nb) record(w, b);
                        table = null;
                    }
                }
                if (skip) continue;
                if (section != null && section.isEmpty() && code == 2) {
                    section = v;
                    w.raw(cl, vl);
                    if ("ENTITIES".equals(v)) {
                        for (EObj o : live) { w.ent(o.head); if (o.kids != null) for (DxfParser.Ent k : o.kids) w.ent(k); }
                        wroteEntities = true;
                        skip = true;
                    }
                    continue;
                }
                if (table != null && table.isEmpty() && code == 2) table = v.toUpperCase(Locale.ROOT);
                if ("HEADER".equals(section)) {
                    if (code == 9) var = v;
                    if (code == 70 && units >= 0 && "$INSUNITS".equals(var)) vl = Integer.toString(units);
                    if (code == 5 && "$HANDSEED".equals(var)) vl = Long.toHexString(nextHandle).toUpperCase(Locale.ROOT);
                }
                if ("OBJECTS".equals(section) && !gone.isEmpty()) {
                    // forget erased objects in groups and draw-order tables
                    if ("GROUP".equals(obj) && code == 340 && gone.contains(v.toUpperCase(Locale.ROOT))) continue;
                    if ("SORTENTSTABLE".equals(obj) && code == 331 && gone.contains(v.toUpperCase(Locale.ROOT))) { r.readLine(); r.readLine(); continue; }
                }
                w.raw(cl, vl);
            }
            if (!wroteEntities) throw new IOException("the file has no ENTITIES section");
        }
        if (out.exists() && !out.delete()) throw new IOException("cannot replace " + out.getName());
        if (!tmp.renameTo(out)) throw new IOException("cannot write " + out.getName());
    }

    /** New blocks referenced from live objects (directly or through other new blocks). */
    private List<DxfParser.Block> usedNewBlocks(List<EObj> live) {
        Set<DxfParser.Block> used = new LinkedHashSet<>();
        List<DxfParser.Ent> todo = new ArrayList<>();
        for (EObj o : live) todo.add(o.head);
        while (!todo.isEmpty()) {
            List<DxfParser.Ent> next = new ArrayList<>();
            for (DxfParser.Ent e : todo) {
                if (!"INSERT".equals(e.type) && !"DIMENSION".equals(e.type)) continue;
                DxfParser.Block b = p.blocks.get(e.s(2, "").toUpperCase(Locale.ROOT));
                if (b != null && b.added && used.add(b)) next.addAll(b.ents);
            }
            todo = next;
        }
        return new ArrayList<>(used);
    }

    private void style(Out w) throws IOException {
        w.g(0, "STYLE");
        if (arabicHandle != null) w.g(5, arabicHandle);
        if (!r12) {
            String h = p.tableHandle.get("STYLE");
            if (h != null && !h.isEmpty()) w.g(330, h);
            w.g(100, "AcDbSymbolTableRecord"); w.g(100, "AcDbTextStyleTableRecord");
        }
        w.g(2, ARABIC_STYLE); w.g(70, "0"); w.g(40, "0.0"); w.g(41, "1.0"); w.g(50, "0.0"); w.g(71, "0"); w.g(42, "2.5");
        w.g(3, "arial.ttf"); w.g(4, "");
    }

    private void record(Out w, DxfParser.Block b) throws IOException {
        w.g(0, "BLOCK_RECORD"); w.g(5, b.handle);
        String h = p.tableHandle.get("BLOCK_RECORD");
        if (h != null && !h.isEmpty()) w.g(330, h);
        w.g(100, "AcDbSymbolTableRecord"); w.g(100, "AcDbBlockTableRecord"); w.g(2, b.name); w.g(340, "0");
    }

    private void block(Out w, DxfParser.Block b) throws IOException {
        boolean a = b.name.startsWith("*"), att = false;
        for (DxfParser.Ent e : b.ents) att |= "ATTDEF".equals(e.type);
        w.g(0, "BLOCK");
        if (b.handle != null) w.g(5, b.begin);
        if (!r12) { if (b.handle != null) w.g(330, b.handle); w.g(100, "AcDbEntity"); }
        w.g(8, "0");
        if (!r12) w.g(100, "AcDbBlockBegin");
        w.g(2, b.name); w.g(70, Integer.toString((a ? 1 : 0) | (att ? 2 : 0)));
        w.g(10, Tags.fmt(b.bx)); w.g(20, Tags.fmt(b.by)); w.g(30, "0.0"); w.g(3, b.name); w.g(1, "");
        for (DxfParser.Ent e : b.ents) w.ent(e);
        w.g(0, "ENDBLK");
        if (b.handle != null) w.g(5, b.end);
        if (!r12) { if (b.handle != null) w.g(330, b.handle); w.g(100, "AcDbEntity"); }
        w.g(8, "0");
        if (!r12) w.g(100, "AcDbBlockEnd");
    }

    /** Group writer; characters the file's encoding lacks become \\U+XXXX escapes. */
    private static final class Out {
        final BufferedWriter w;
        final CharsetEncoder enc; // null = ASCII only
        Out(BufferedWriter w, CharsetEncoder enc) { this.w = w; this.enc = enc; }

        void raw(String c, String v) throws IOException { w.write(c); w.write("\r\n"); w.write(esc(v)); w.write("\r\n"); }
        void g(int c, String v) throws IOException { raw(c < 10 ? "  " + c : c < 100 ? " " + c : Integer.toString(c), v); }
        void ent(DxfParser.Ent e) throws IOException { g(0, e.type); for (int i = 0; i < e.n; i++) g(e.c[i], e.str(i)); }

        private String esc(String s) {
            StringBuilder b = null;
            for (int i = 0; i < s.length(); i++) {
                char ch = s.charAt(i);
                boolean ok = ch < 128 || (enc != null && (Character.isSurrogate(ch) ? enc.maxBytesPerChar() >= 3 : enc.canEncode(ch)));
                if (ok) { if (b != null) b.append(ch); continue; }
                if (b == null) b = new StringBuilder(s.substring(0, i));
                b.append(String.format(Locale.ROOT, "\\U+%04X", (int) ch));
            }
            return b == null ? s : b.toString();
        }
    }
}
