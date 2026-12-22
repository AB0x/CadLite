package com.cadlite.viewer.core;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Prepares a DXF for writing as an AutoCAD 2000 DWG: MULTILEADER objects (AutoCAD 2008+) cannot be
 * stored in that format, and LibreDWG's writer also drops other objects after them. Each
 * MULTILEADER is replaced by plain LINEs, an arrowhead (block INSERT or filled SOLID), MTEXT and
 * block content, the same way AutoCAD converts multileaders when saving to an older version.
 * Everything else is copied unchanged.
 */
public final class DxfDowngrade {
    private DxfDowngrade() {}

    /** Result: how many multileaders were replaced. */
    public static int explodeMultileaders(File in, File out) throws IOException {
        Pass1 p1 = scan(in);
        Charset cs = p1.charset;
        int replaced = 0;
        long next = p1.maxHandle + 1;
        try (BufferedReader r = reader(in, cs);
             BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(out), cs), 1 << 16)) {
            // Generate replacement entities now that free handles are known.
            List<List<String[]>> repl = new ArrayList<>();
            for (Found f : p1.found) {
                Gen g = new Gen(next, f, p1);
                g.build();
                next = g.next;
                repl.add(g.groups);
            }
            String section = null, var = null;
            int mlIndex = 0;
            String[] pair;
            String[] pending = null;
            while ((pair = pending != null ? pending : readPair(r)) != null) {
                pending = null;
                int code = code(pair[0]);
                String v = pair[1].trim();
                if (code == 0 && "SECTION".equals(v)) {
                    write(w, pair);
                    String[] nm = readPair(r);
                    if (nm == null) break;
                    section = nm[1].trim();
                    write(w, nm);
                    continue;
                }
                if ("HEADER".equals(section)) {
                    if (code == 9) var = v;
                    if (code == 5 && "$HANDSEED".equals(var) && p1.maxHandle > 0) {
                        write(w, new String[]{pair[0], Long.toHexString(next).toUpperCase(Locale.ROOT)});
                        continue;
                    }
                }
                if (code == 0 && ("MULTILEADER".equals(v) || "MLEADER".equals(v))
                        && ("ENTITIES".equals(section) || "BLOCKS".equals(section))) {
                    // skip the original entity's groups, emit the replacement
                    String[] g;
                    while ((g = readPair(r)) != null && code(g[0]) != 0) { /* skip */ }
                    if (mlIndex < repl.size()) for (String[] x : repl.get(mlIndex)) write(w, x);
                    mlIndex++;
                    replaced++;
                    pending = g;
                    continue;
                }
                write(w, pair);
            }
        }
        return replaced;
    }

    // ------------------------------------------------------------------ pass 1
    private static final class Found {
        MLeader ml;
        String layer = "0", owner;
        Integer aci, rgb; // entity colour
    }

    private static final class Pass1 {
        Charset charset;
        long maxHandle;
        final Map<String, String> styleByHandle = new HashMap<>();
        final Map<String, String> blockByHandle = new HashMap<>();
        final List<Found> found = new ArrayList<>();
    }

    private static Pass1 scan(File in) throws IOException {
        Pass1 p = new Pass1();
        try (BufferedInputStream bis = new BufferedInputStream(new FileInputStream(in), 1 << 16)) {
            p.charset = DxfParser.sniffCharset(bis);
        }
        try (BufferedReader r = reader(in, p.charset)) {
            String section = null, table = null;
            String[] pair;
            DxfParser.Ent cur = null;
            String curType = null;
            while ((pair = readPair(r)) != null) {
                int code = code(pair[0]);
                String v = pair[1];
                if (code == 0) {
                    if (cur != null) finish(p, cur, curType, table);
                    cur = null;
                    String t = v.trim();
                    if ("SECTION".equals(t)) {
                        String[] nm = readPair(r);
                        if (nm == null) break;
                        section = nm[1].trim();
                        continue;
                    }
                    if ("TABLE".equals(t)) { table = null; cur = new DxfParser.Ent(); curType = "TABLE"; continue; }
                    cur = new DxfParser.Ent();
                    curType = t;
                    cur.type = t;
                    if (!"ENTITIES".equals(section) && !"BLOCKS".equals(section) && !"TABLES".equals(section)) {
                        // OBJECTS etc.: only handles matter
                        cur = null;
                    }
                    continue;
                }
                if (code == 5 || code == 105) {
                    try { p.maxHandle = Math.max(p.maxHandle, Long.parseUnsignedLong(v.trim(), 16)); } catch (Exception ignored) {}
                }
                if (cur != null) {
                    if ("TABLE".equals(curType) && code == 2) table = v.trim();
                    cur.add(code, (code == 1 || code == 3 || code == 304) ? v : v.trim());
                }
            }
            if (cur != null) finish(p, cur, curType, table);
        }
        return p;
    }

    private static void finish(Pass1 p, DxfParser.Ent e, String type, String table) {
        if ("STYLE".equals(type)) {
            String name = e.s(2, null), h = e.s(5, null);
            if (name != null && h != null) p.styleByHandle.put(h.toUpperCase(Locale.ROOT), name);
        } else if ("BLOCK_RECORD".equals(type)) {
            String name = e.s(2, null), h = e.s(5, null);
            if (name != null && h != null) p.blockByHandle.put(h.toUpperCase(Locale.ROOT), name);
        } else if ("MULTILEADER".equals(type) || "MLEADER".equals(type)) {
            Found f = new Found();
            f.ml = MLeader.parse(e);
            f.layer = e.s(8, "0");
            f.owner = e.s(330, null);
            if (e.has(62)) f.aci = e.i(62, 256);
            if (e.has(420)) f.rgb = e.i(420, 0);
            p.found.add(f);
        }
    }

    /** Plain-entity equivalent of one MULTILEADER (used by Explode): flat groups, each entity starting with code 0. */
    static List<String[]> plain(DxfParser.Ent e, Map<String, String> styleByHandle, Map<String, String> blockByHandle) {
        Pass1 p = new Pass1();
        p.styleByHandle.putAll(styleByHandle);
        p.blockByHandle.putAll(blockByHandle);
        finish(p, e, "MULTILEADER", null);
        Found f = p.found.get(0);
        f.owner = null;
        Gen g = new Gen(1, f, p); // maxHandle stays 0: no handles are written
        g.build();
        return g.groups;
    }

    // ------------------------------------------------------------------ generator
    private static final class Gen {
        long next;
        final Found f;
        final Pass1 p;
        final List<String[]> groups = new ArrayList<>();

        Gen(long next, Found f, Pass1 p) { this.next = next; this.f = f; this.p = p; }

        void build() {
            MLeader ml = f.ml;
            Integer lc = ml.lineColor;
            String arrowBlock = ml.arrowHandle == null ? null : p.blockByHandle.get(ml.arrowHandle.toUpperCase(Locale.ROOT));
            double asz = ml.arrowSizeScaled();
            for (int k = 0; k < ml.lastPts.size(); k++) {
                double[] last = ml.lastPts.get(k), dg = ml.doglegs.get(k);
                if (ml.lineType != 0) {
                    for (List<double[]> ln : ml.lines.get(k)) {
                        if (ln.isEmpty()) continue;
                        for (int j = 1; j < ln.size(); j++) line(ln.get(j - 1), ln.get(j), lc);
                        line(ln.get(ln.size() - 1), last, lc);
                        double[] nextPt = ln.size() > 1 ? ln.get(1) : last;
                        arrow(ln.get(0), nextPt, asz, arrowBlock, lc);
                    }
                }
                if (ml.landing && ml.dogleg && dg[2] > 0)
                    line(last, new double[]{last[0] + dg[0] * dg[2], last[1] + dg[1] * dg[2]}, lc);
            }
            if (ml.drawsText()) mtext(ml);
            if (ml.hasBlock && ml.ctxBlock != null) {
                String bn = p.blockByHandle.get(ml.ctxBlock.toUpperCase(Locale.ROOT));
                if (bn != null) insert(bn, ml.bx, ml.by, ml.bsx, ml.bsy, Math.toDegrees(ml.brot), null);
            }
        }

        private void head(String type, String subclass, Integer cmColor) {
            g(0, type);
            if (p.maxHandle > 0) g(5, Long.toHexString(next++).toUpperCase(Locale.ROOT));
            if (f.owner != null) g(330, f.owner);
            g(100, "AcDbEntity");
            g(8, f.layer);
            color(cmColor);
            g(100, subclass);
        }

        /** Raw AcCmColor (or null = the multileader's own colour) to DXF 62/420 groups. */
        private void color(Integer raw) {
            if (raw != null) {
                int method = (raw >>> 24) & 0xFF;
                switch (method) {
                    case 0xC0: return; // ByLayer
                    case 0xC1: g(62, "0"); return;
                    case 0xC2: g(62, Integer.toString(Aci.nearest(raw & 0xFFFFFF))); g(420, Integer.toString(raw & 0xFFFFFF)); return;
                    case 0xC3: g(62, Integer.toString(raw & 0xFF)); return;
                    default: break;
                }
            }
            if (f.aci != null) g(62, Integer.toString(f.aci));
            if (f.rgb != null) g(420, Integer.toString(f.rgb));
        }

        private void line(double[] a, double[] b, Integer c) {
            head("LINE", "AcDbLine", c);
            g(10, num(a[0])); g(20, num(a[1])); g(30, "0.0");
            g(11, num(b[0])); g(21, num(b[1])); g(31, "0.0");
        }

        private void arrow(double[] tip, double[] from, double size, String block, Integer c) {
            if (size <= 0) return;
            double ang = Math.atan2(tip[1] - from[1], tip[0] - from[0]);
            if (block != null && !block.isEmpty()) {
                if (block.equalsIgnoreCase("_NONE")) return;
                insert(block, tip[0], tip[1], size, size, Math.toDegrees(ang), c);
                return;
            }
            // closed filled arrow: tip at (0,0), base at x=-1, half width 1/6
            double cs = Math.cos(ang), sn = Math.sin(ang);
            double[][] pts = {{0, 0}, {-1, 1 / 6.0}, {-1, -1 / 6.0}};
            head("SOLID", "AcDbTrace", c);
            int[] codes = {10, 11, 12, 13};
            for (int i = 0; i < 4; i++) {
                double[] q = pts[Math.min(i, 2)];
                double x = tip[0] + (q[0] * cs - q[1] * sn) * size, y = tip[1] + (q[0] * sn + q[1] * cs) * size;
                g(codes[i], num(x)); g(codes[i] + 10, num(y)); g(codes[i] + 20, "0.0");
            }
        }

        private void insert(String block, double x, double y, double sx, double sy, double rotDeg, Integer c) {
            head("INSERT", "AcDbBlockReference", c);
            g(2, block);
            g(10, num(x)); g(20, num(y)); g(30, "0.0");
            g(41, num(sx)); g(42, num(sy)); g(43, num(sx));
            g(50, num(rotDeg));
        }

        private void mtext(MLeader ml) {
            head("MTEXT", "AcDbMText", ml.textColorRaw());
            g(10, num(ml.tx)); g(20, num(ml.ty)); g(30, "0.0");
            g(40, num(ml.textHeight()));
            g(41, "0.0");
            g(71, Integer.toString(Math.max(1, Math.min(9, ml.attach))));
            g(72, "1");
            String t = ml.text;
            int i = 0;
            while (t.length() - i > 250) { g(3, t.substring(i, i + 250)); i += 250; }
            g(1, t.substring(i));
            String st = ml.styleHandle != null ? p.styleByHandle.get(ml.styleHandle.toUpperCase(Locale.ROOT)) : null;
            if (st == null && ml.ctxStyle != null) st = p.styleByHandle.get(ml.ctxStyle.toUpperCase(Locale.ROOT));
            g(7, st != null ? st : "Standard");
            g(50, num(Math.toDegrees(Math.atan2(ml.dirY, ml.dirX))));
        }

        private void g(int code, String v) {
            groups.add(new String[]{String.format(Locale.ROOT, "%3d", code), v});
        }
    }

    private static String num(double v) {
        if (v == Math.rint(v) && Math.abs(v) < 1e15) return String.format(Locale.ROOT, "%.1f", v);
        return Double.toString(v);
    }

    // ------------------------------------------------------------------ io
    private static BufferedReader reader(File f, Charset cs) throws IOException {
        return new BufferedReader(new InputStreamReader(new FileInputStream(f), cs), 1 << 16);
    }

    private static String[] readPair(BufferedReader r) throws IOException {
        String c = r.readLine();
        if (c == null) return null;
        String v = r.readLine();
        if (v == null) return null;
        return new String[]{c, v};
    }

    private static int code(String s) {
        try { return Integer.parseInt(s.trim()); } catch (NumberFormatException e) { return -9999; }
    }

    private static void write(BufferedWriter w, String[] pair) throws IOException {
        w.write(pair[0]);
        w.write('\n');
        w.write(pair[1]);
        w.write('\n');
    }
}
