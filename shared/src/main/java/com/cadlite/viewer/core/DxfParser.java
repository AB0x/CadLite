package com.cadlite.viewer.core;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Streaming ASCII DXF parser that flattens model space into a {@link Drawing}.
 * Supports: LINE, LWPOLYLINE, POLYLINE, CIRCLE, ARC, ELLIPSE, SPLINE, TEXT, MTEXT,
 * ATTRIB, INSERT (nested, arrays), DIMENSION, LEADER, SOLID, TRACE, 3DFACE, HATCH, POINT.
 */
public final class DxfParser {

    public interface Progress { void onProgress(String msg); }

    // ---------------------------------------------------------------- raw entity
    /**
     * Raw entity: group codes plus values packed into one char buffer (no String per value).
     * Block definitions are kept in this form until the drawing is built, so it must be compact.
     */
    static final class Ent {
        String type;
        int n;
        int[] c = new int[16];
        int[] off = new int[16], len = new int[16];
        char[] buf = new char[256];
        int bl;

        void add(int code, String val) {
            if (n == c.length) {
                c = java.util.Arrays.copyOf(c, n * 2);
                off = java.util.Arrays.copyOf(off, n * 2);
                len = java.util.Arrays.copyOf(len, n * 2);
            }
            int l = val.length();
            if (bl + l > buf.length) buf = java.util.Arrays.copyOf(buf, Math.max(buf.length * 2, bl + l));
            val.getChars(0, l, buf, bl);
            c[n] = code; off[n] = bl; len[n] = l;
            bl += l;
            n++;
        }

        /** Shrinks storage to fit (for entities kept in block definitions). */
        void compact() {
            if (c.length > n) { c = java.util.Arrays.copyOf(c, n); off = java.util.Arrays.copyOf(off, n); len = java.util.Arrays.copyOf(len, n); }
            if (buf.length > bl) buf = java.util.Arrays.copyOf(buf, bl);
        }

        String str(int i) { return new String(buf, off[i], len[i]); }
        double num(int i) { return parseNum(buf, off[i], len[i]); }

        String s(int code, String def) {
            for (int i = 0; i < n; i++) if (c[i] == code) return str(i);
            return def;
        }
        double d(int code, double def) {
            for (int i = 0; i < n; i++) if (c[i] == code) return num(i);
            return def;
        }
        int i(int code, int def) {
            for (int i = 0; i < n; i++) if (c[i] == code) return (int) num(i);
            return def;
        }
        boolean has(int code) {
            for (int i = 0; i < n; i++) if (c[i] == code) return true;
            return false;
        }
    }

    private static final double[] POW10 = new double[23];
    static { POW10[0] = 1; for (int i = 1; i < POW10.length; i++) POW10[i] = POW10[i - 1] * 10; }

    /** Fast decimal parser for DXF numbers ("-12.5", "1.2E+05"); falls back to Double.parseDouble. */
    static double parseNum(char[] b, int o, int l) {
        int i = o, end = o + l;
        while (i < end && b[i] == ' ') i++;
        while (end > i && b[end - 1] == ' ') end--;
        if (i >= end) return 0;
        boolean neg = false;
        if (b[i] == '-' || b[i] == '+') { neg = b[i] == '-'; i++; }
        long mant = 0;
        int digits = 0, exp = 0;
        boolean any = false;
        while (i < end && b[i] >= '0' && b[i] <= '9') {
            any = true;
            if (digits < 18) { mant = mant * 10 + (b[i] - '0'); if (mant != 0) digits++; } else exp++;
            i++;
        }
        if (i < end && b[i] == '.') {
            i++;
            while (i < end && b[i] >= '0' && b[i] <= '9') {
                any = true;
                if (digits < 18) { mant = mant * 10 + (b[i] - '0'); if (mant != 0) digits++; exp--; }
                i++;
            }
        }
        if (i < end && (b[i] == 'e' || b[i] == 'E')) {
            i++;
            boolean en = false;
            if (i < end && (b[i] == '-' || b[i] == '+')) { en = b[i] == '-'; i++; }
            int e = 0;
            boolean ed = false;
            while (i < end && b[i] >= '0' && b[i] <= '9') { e = Math.min(e * 10 + (b[i] - '0'), 9999); i++; ed = true; }
            if (!ed) return slow(b, o, l);
            exp += en ? -e : e;
        }
        if (!any || i != end) return slow(b, o, l);
        double v = mant;
        if (exp != 0) {
            if (exp > 0) v = exp < POW10.length ? v * POW10[exp] : v * Math.pow(10, exp);
            else v = -exp < POW10.length ? v / POW10[-exp] : v / Math.pow(10, -exp);
        }
        return neg ? -v : v;
    }

    private static double slow(char[] b, int o, int l) {
        try { return Double.parseDouble(new String(b, o, l).trim()); } catch (Exception e) { return 0; }
    }

    static double num(String s) {
        try { return Double.parseDouble(s.trim()); } catch (Exception e) { return 0; }
    }

    interface EntSource { Ent next() throws IOException; void pushBack(Ent e); }

    // ---------------------------------------------------------------- group reader
    private BufferedReader in;
    private int code;
    private String value;
    private boolean pushed;

    private boolean nextGroup() throws IOException {
        if (pushed) { pushed = false; return true; }
        String cl = in.readLine();
        if (cl == null) return false;
        while (cl.trim().isEmpty()) { // tolerate blank lines
            cl = in.readLine();
            if (cl == null) return false;
        }
        String vl = in.readLine();
        if (vl == null) return false;
        try { code = Integer.parseInt(cl.trim()); } catch (NumberFormatException e) { code = -9999; }
        value = vl;
        if (keep && (code == 5 || code == 105)) {
            try { maxHandle = Math.max(maxHandle, Long.parseLong(vl.trim(), 16)); } catch (NumberFormatException ignored) {}
        }
        return true;
    }

    // ---------------------------------------------------------------- editing support (EditDoc)
    /** Set when opened for editing: objects, blocks and handles are kept. */
    boolean keep;
    long maxHandle;
    final List<EObj> objs = new ArrayList<>();
    final Map<String, String> tableHandle = new HashMap<>();
    String modelSpace; // handle of the *Model_Space block record
    final List<Boolean> layerLocked = new ArrayList<>();
    Charset charset;

    static final class ListSource implements EntSource {
        final Ent[] list;
        int i;
        ListSource(Ent[] list) { this.list = list; }
        public Ent next() { return list != null && i < list.length ? list[i++] : null; }
        public void pushBack(Ent e) { i--; }
    }

    /** Tessellates one kept object into out (relative to the drawing origin). */
    void emitObj(EObj o, Geo out) {
        int nt = out.texts.size(), nf = out.fills.size();
        out.curOwner = o.id;
        out.track = true;
        out.resetBox();
        try { emit(o.head, new ListSource(o.kids), out, Mat.translate(-ox, -oy), 0); } catch (IOException ignored) {}
        for (int k = nt; k < out.texts.size(); k++) {
            Geo.Text t = out.texts.get(k);
            t.owner = o.id;
            double[] q = t.corners();
            for (int i = 0; i < 8; i += 2) out.box((float) q[i], (float) q[i + 1], (float) q[i], (float) q[i + 1]);
        }
        for (int k = nf; k < out.fills.size(); k++) {
            Geo.Fill f = out.fills.get(k);
            f.owner = o.id;
            for (float[] lp : f.loops) for (int q = 0; q + 1 < lp.length; q += 2) out.box(lp[q], lp[q + 1], lp[q], lp[q + 1]);
        }
        o.x0 = out.bx0; o.y0 = out.by0; o.x1 = out.bx1; o.y1 = out.by1;
        o.layer = layer(o.head.s(8, "0"));
    }

    /** Tessellates an entity with an explicit transform. */
    void emitAt(EObj o, Geo out, Mat m) {
        try { emit(o.head, new ListSource(o.kids), out, m, 0); } catch (IOException ignored) {}
    }

    /** Reads an entity's followers (VERTEX/ATTRIB ... SEQEND). */
    private static Ent[] kids(Ent e, EntSource src) throws IOException {
        boolean pl = "POLYLINE".equals(e.type);
        if (!pl && !("INSERT".equals(e.type) && e.i(66, 0) == 1)) return null;
        List<Ent> l = new ArrayList<>();
        Ent x;
        while ((x = src.next()) != null) {
            boolean end = "SEQEND".equals(x.type);
            if (!end && !(pl ? "VERTEX" : "ATTRIB").equals(x.type)) { src.pushBack(x); break; }
            x.compact();
            l.add(x);
            if (end) break;
        }
        return l.toArray(new Ent[0]);
    }

    /** Groups a flat entity list (block content) into objects. */
    static List<EObj> group(List<Ent> ents) {
        List<EObj> out = new ArrayList<>();
        ListSource src = new ListSource(ents.toArray(new Ent[0]));
        Ent e;
        try {
            while ((e = src.next()) != null) { EObj o = new EObj(); o.head = e; o.kids = kids(e, src); out.add(o); }
        } catch (IOException ignored) {}
        return out;
    }

    static DxfParser openForEdit(InputStream raw, Progress p, Drawing[] base) throws IOException {
        DxfParser dp = new DxfParser();
        dp.keep = true;
        dp.progress = p;
        base[0] = dp.run(raw);
        return dp;
    }

    double ox() { return ox; }
    double oy() { return oy; }
    String version() { return version; }

    /** Reads an entity whose "0/TYPE" group has just been consumed. */
    private Ent readEnt(String type) throws IOException {
        Ent e = new Ent();
        e.type = type;
        while (nextGroup()) {
            if (code == 0) { pushed = true; break; }
            e.add(code, (code == 1 || code == 3 || code == 304) ? value : value.trim());
        }
        return e;
    }

    // ---------------------------------------------------------------- state
    private final Map<String, Integer> layerIdx = new HashMap<>();
    private final List<String> layerNames = new ArrayList<>();
    private final List<Integer> layerColors = new ArrayList<>();
    private final List<Boolean> layerVis = new ArrayList<>();

    static final class Block {
        String name, handle, begin, end; // handles of the record, BLOCK and ENDBLK (new blocks only)
        boolean added;
        double bx, by;
        double gx, gy; // geo is stored relative to this point, so far-away content keeps its precision
        List<Ent> ents = new ArrayList<>();
        Geo geo;
        boolean building;
    }
    final Map<String, Block> blocks = new HashMap<>();
    /** Text style name (upper case) -> font file; style handle -> style name; block record handle -> name. */
    final Map<String, String> styleFont = new HashMap<>();
    final Map<String, String> styleByHandle = new HashMap<>();
    final Map<String, String> blockByHandle = new HashMap<>();
    private double dimAsz = 0.18, dimScale = 1;
    private int units;
    /** Chord tolerance for curves, from the drawing size in the header (0 = unknown). */
    private double arcTol;

    private boolean originSet;
    private double ox, oy;
    private String version = "";
    private Progress progress;
    private long entityCount;
    private final List<float[]> objBoxes = new ArrayList<>();

    private int layer(String name) {
        if (name == null || name.isEmpty()) name = "0";
        String k = name.toUpperCase();
        Integer i = layerIdx.get(k);
        if (i != null) return i;
        int idx = layerNames.size();
        layerIdx.put(k, idx);
        layerNames.add(name);
        layerColors.add(Aci.FG);
        layerVis.add(true);
        layerLocked.add(false);
        return idx;
    }

    // ---------------------------------------------------------------- entry point
    public static Drawing parse(InputStream raw, Progress p) throws IOException {
        DxfParser dp = new DxfParser();
        dp.progress = p;
        return dp.run(raw);
    }

    private Drawing run(InputStream raw) throws IOException {
        BufferedInputStream bis = new BufferedInputStream(raw, 1 << 16);
        Charset cs = sniffCharset(bis);
        in = new BufferedReader(new InputStreamReader(bis, cs), 1 << 16);
        layer("0");
        Geo top = new Geo();
        top.track = true;
        top.owners = keep;
        charset = cs;
        while (nextGroup()) {
            if (code == 0 && "SECTION".equals(value.trim())) {
                if (!nextGroup()) break;
                String sec = value.trim();
                switch (sec) {
                    case "HEADER": readHeader(); break;
                    case "TABLES": readTables(); break;
                    case "BLOCKS": readBlocks(); break;
                    case "ENTITIES": readEntities(top); break;
                    default: skipSection();
                }
            } else if (code == 0 && "EOF".equals(value.trim())) {
                break;
            }
        }
        if (!keep) blocks.clear(); // raw block data and block geometry caches are no longer needed
        int n = layerNames.size();
        int[] colors = new int[n];
        boolean[] vis = new boolean[n];
        for (int i = 0; i < n; i++) { colors[i] = layerColors.get(i); vis[i] = layerVis.get(i); }
        Drawing d = new Drawing(top, layerNames, colors, vis);
        d.version = version;
        d.originX = ox;
        d.originY = oy;
        d.units = units;
        d.entityCount = entityCount;
        d.setExtents(objBoxes);
        return d;
    }

    /** DXF R2007+ is UTF-8; older files use $DWGCODEPAGE (e.g. ANSI_1256 Arabic). */
    static Charset sniffCharset(BufferedInputStream bis) throws IOException {
        int lim = 1 << 18;
        bis.mark(lim + 1);
        byte[] buf = new byte[lim];
        int len = 0, r;
        while (len < lim && (r = bis.read(buf, len, lim - len)) > 0) len += r;
        bis.reset();
        String head = new String(buf, 0, len, StandardCharsets.ISO_8859_1);
        String ver = headerValue(head, "$ACADVER");
        String cp = headerValue(head, "$DWGCODEPAGE");
        if (ver != null && ver.compareToIgnoreCase("AC1021") >= 0) return StandardCharsets.UTF_8;
        if (cp != null) {
            String u = cp.toUpperCase();
            String num = u.replaceAll("[^0-9]", "");
            try {
                if (u.startsWith("ANSI_") && !num.isEmpty()) return Charset.forName("windows-" + num);
                if (u.startsWith("DOS") && !num.isEmpty()) return Charset.forName("IBM" + num);
            } catch (Exception ignored) {}
        }
        if (looksUtf8(buf, len)) return StandardCharsets.UTF_8;
        return Charset.forName("windows-1252");
    }

    private static boolean looksUtf8(byte[] b, int len) {
        int multi = 0;
        for (int i = 0; i < len; i++) {
            int x = b[i] & 0xFF;
            if (x < 0x80) continue;
            int need = x >= 0xF0 ? 3 : x >= 0xE0 ? 2 : x >= 0xC0 ? 1 : -1;
            if (need < 0 || i + need >= len) return multi > 0 && need >= 0;
            for (int k = 1; k <= need; k++) if ((b[i + k] & 0xC0) != 0x80) return false;
            i += need; multi++;
        }
        return true;
    }

    private static String headerValue(String head, String var) {
        int i = head.indexOf(var);
        if (i < 0) return null;
        String[] lines = head.substring(i, Math.min(head.length(), i + 200)).split("\r?\n");
        return lines.length >= 3 ? lines[2].trim() : null;
    }

    private void skipSection() throws IOException {
        while (nextGroup()) if (code == 0 && "ENDSEC".equals(value.trim())) return;
    }

    private void readHeader() throws IOException {
        String var = null;
        double exMinX = Double.NaN, exMinY = Double.NaN, exMaxX = Double.NaN, exMaxY = Double.NaN;
        while (nextGroup()) {
            if (code == 0 && "ENDSEC".equals(value.trim())) break;
            if (code == 9) { var = value.trim(); continue; }
            if ("$ACADVER".equals(var) && code == 1) version = value.trim();
            else if ("$DIMASZ".equals(var) && code == 40) dimAsz = num(value);
            else if ("$INSUNITS".equals(var) && code == 70) units = (int) num(value);
            else if ("$DIMSCALE".equals(var) && code == 40) { double v = num(value); if (v > 0) dimScale = v; }
            else if ("$EXTMIN".equals(var)) { if (code == 10) exMinX = num(value); else if (code == 20) exMinY = num(value); }
            else if ("$EXTMAX".equals(var)) { if (code == 10) exMaxX = num(value); else if (code == 20) exMaxY = num(value); }
        }
        if (exMaxX >= exMinX && exMaxY >= exMinY && Math.abs(exMinX) < 1e15 && Math.abs(exMaxX) < 1e15) {
            ox = (exMinX + exMaxX) / 2; oy = (exMinY + exMaxY) / 2; originSet = true;
            double diag = Math.hypot(exMaxX - exMinX, exMaxY - exMinY);
            if (diag > 0) arcTol = diag * 1e-6;
        }
    }

    private void readTables() throws IOException {
        while (nextGroup()) {
            if (code != 0) continue;
            String t = value.trim();
            if ("ENDSEC".equals(t)) return;
            if ("LAYER".equals(t)) {
                Ent e = readEnt(t);
                String name = e.s(2, null);
                if (name == null) continue; // the table header "0 TABLE / 2 LAYER" is handled elsewhere
                int idx = layer(name);
                int aci = e.i(62, 7);
                int col = e.has(420) ? Aci.fromTrueColor(e.i(420, 0)) : Aci.fromAci(aci == 0 ? 7 : aci);
                if (col == Aci.BYLAYER || col == Aci.BYBLOCK) col = Aci.FG;
                layerColors.set(idx, col);
                boolean frozen = (e.i(70, 0) & 1) != 0;
                layerVis.set(idx, aci >= 0 && !frozen);
                layerLocked.set(idx, (e.i(70, 0) & 4) != 0);
            } else if ("TABLE".equals(t)) {
                Ent e = readEnt(t);
                if (e.s(2, null) != null) tableHandle.put(e.s(2, "").toUpperCase(), e.s(5, ""));
            } else if ("STYLE".equals(t)) {
                Ent e = readEnt(t);
                String name = e.s(2, null);
                if (name == null) continue;
                styleFont.put(name.toUpperCase(), e.s(3, ""));
                String h = e.s(5, null);
                if (h != null) styleByHandle.put(h.toUpperCase(), name);
            } else if ("BLOCK_RECORD".equals(t)) {
                Ent e = readEnt(t);
                String name = e.s(2, null), h = e.s(5, null);
                if (name != null && h != null) blockByHandle.put(h.toUpperCase(), name);
                if (h != null && "*MODEL_SPACE".equalsIgnoreCase(name)) modelSpace = h;
            }
        }
    }

    private void readBlocks() throws IOException {
        Block cur = null;
        while (nextGroup()) {
            if (code != 0) continue;
            String t = value.trim();
            if ("ENDSEC".equals(t)) return;
            if ("BLOCK".equals(t)) {
                Ent b = readEnt(t);
                String name = b.s(2, b.s(3, ""));
                cur = new Block();
                cur.name = name;
                cur.bx = b.d(10, 0); cur.by = b.d(20, 0);
                if ((b.i(70, 0) & 4) == 0) blocks.put(name.toUpperCase(), cur); // skip xrefs
            } else if ("ENDBLK".equals(t)) {
                readEnt(t);
                cur = null;
            } else {
                Ent e = readEnt(t);
                if (cur != null) {
                    e.compact();
                    cur.ents.add(e);
                    if (keep) layer(e.s(8, "0")); // register every layer up front: the layer list is fixed after opening
                }
            }
        }
    }

    private void readEntities(Geo top) throws IOException {
        EntSource src = new EntSource() {
            Ent back;
            public Ent next() throws IOException {
                if (back != null) { Ent b = back; back = null; return b; }
                while (nextGroup()) {
                    if (code != 0) continue;
                    String t = value.trim();
                    if ("ENDSEC".equals(t)) return null;
                    return readEnt(t);
                }
                return null;
            }
            public void pushBack(Ent e) { back = e; }
        };
        Ent e;
        while ((e = src.next()) != null) {
            if (!originSet) {
                double x = e.d(10, Double.NaN), y = e.d(20, Double.NaN);
                if (!Double.isNaN(x) && !Double.isNaN(y)) { ox = x; oy = y; originSet = true; }
            }
            if (keep) {
                EObj o = new EObj();
                o.id = objs.size();
                o.order = o.id;
                o.alive = true;
                o.head = e;
                o.kids = kids(e, src);
                e.compact();
                o.paper = e.i(67, 0) == 1;
                objs.add(o);
                layer(e.s(8, "0"));
                if (o.paper) continue;
                emitObj(o, top);
                if (top.bx1 >= top.bx0) objBoxes.add(new float[]{o.x0, o.y0, o.x1, o.y1});
                if (++entityCount % 20000 == 0 && progress != null) progress.onProgress("Reading… " + entityCount + " objects");
                continue;
            }
            if (e.i(67, 0) == 1) { skipFollowers(e, src); continue; } // paper space
            int nt = top.texts.size(), nf = top.fills.size();
            top.resetBox();
            emit(e, src, top, Mat.translate(-ox, -oy), 0);
            for (int k = nt; k < top.texts.size(); k++) {
                Geo.Text t = top.texts.get(k);
                float x = (float) t.x, y = (float) t.y, hh = (float) t.h;
                top.box(x, y, x + hh, y + hh);
            }
            for (int k = nf; k < top.fills.size(); k++)
                for (float[] lp : top.fills.get(k).loops)
                    for (int q = 0; q + 1 < lp.length; q += 2) top.box(lp[q], lp[q + 1], lp[q], lp[q + 1]);
            if (top.bx1 >= top.bx0) objBoxes.add(new float[]{top.bx0, top.by0, top.bx1, top.by1});
            if (++entityCount % 20000 == 0 && progress != null)
                progress.onProgress("Reading… " + entityCount + " objects");
        }
    }

    private void skipFollowers(Ent e, EntSource src) throws IOException {
        if ("POLYLINE".equals(e.type) || ("INSERT".equals(e.type) && e.i(66, 0) == 1)) {
            Ent x;
            while ((x = src.next()) != null) {
                if ("SEQEND".equals(x.type)) return;
                if (!"VERTEX".equals(x.type) && !"ATTRIB".equals(x.type)) { src.pushBack(x); return; }
            }
        }
    }

    /** Draws a block's content at m. Returns false if there is no such block. */
    private boolean draw(String name, Geo out, Mat m, int lay, int col, int depth) {
        Geo g = blockGeo(name, depth);
        if (g == null) return false;
        Block b = blocks.get(name.toUpperCase());
        out.instance(g, b.gx == 0 && b.gy == 0 ? m : m.mul(Mat.translate(b.gx, b.gy)), lay, col);
        return true;
    }

    private Geo blockGeo(String name, int depth) {
        Block b = blocks.get(name.toUpperCase());
        if (b == null || b.building || depth > 20) return null;
        if (b.geo == null) {
            b.building = true;
            Geo g = new Geo();
            final List<Ent> list = b.ents;
            EntSource src = new EntSource() {
                int i;
                Ent back;
                public Ent next() {
                    if (back != null) { Ent x = back; back = null; return x; }
                    return i < list.size() ? list.get(i++) : null;
                }
                public void pushBack(Ent e) { back = e; }
            };
            for (Ent e : list) {
                double x = e.d(10, Double.NaN), y = e.d(20, Double.NaN);
                if (Double.isNaN(x) || Double.isNaN(y)) continue;
                x = (e.d(230, 1) < 0 ? -x : x) - b.bx; y -= b.by;
                if (Math.abs(x) + Math.abs(y) > 1000) { b.gx = x; b.gy = y; }
                break;
            }
            Mat base = Mat.translate(-b.bx - b.gx, -b.by - b.gy);
            try {
                Ent e;
                while ((e = src.next()) != null) emit(e, src, g, base, depth + 1);
            } catch (IOException ignored) {}
            b.geo = g;
            b.building = false;
        }
        return b.geo;
    }

    // ---------------------------------------------------------------- emit
    private int color(Ent e) {
        if (e.has(420)) return Aci.fromTrueColor(e.i(420, 0));
        return Aci.fromAci(e.i(62, 256));
    }

    private static Mat ocs(Ent e, Mat m) {
        return e.d(230, 1) < 0 ? m.mul(Mat.MIRROR_X) : m;
    }

    private void emit(Ent e, EntSource src, Geo out, Mat m, int depth) throws IOException {
        if (e.i(60, 0) == 1) { skipFollowers(e, src); return; } // invisible
        int lay = layer(e.s(8, "0"));
        int col = color(e);
        switch (e.type) {
            case "LINE": {
                Geo.FloatList l = out.list(lay, col);
                seg(l, m, e.d(10, 0), e.d(20, 0), e.d(11, 0), e.d(21, 0));
                break;
            }
            case "LWPOLYLINE": lwpolyline(e, out, lay, col, ocs(e, m)); break;
            case "POLYLINE": polyline(e, src, out.list(lay, col), m); break;
            case "CIRCLE": {
                Mat mm = ocs(e, m);
                arc(out.list(lay, col), mm, e.d(10, 0), e.d(20, 0), e.d(40, 0), 0, Math.PI * 2);
                break;
            }
            case "ARC": {
                Mat mm = ocs(e, m);
                double a0 = Math.toRadians(e.d(50, 0)), a1 = Math.toRadians(e.d(51, 360));
                while (a1 <= a0) a1 += Math.PI * 2;
                arc(out.list(lay, col), mm, e.d(10, 0), e.d(20, 0), e.d(40, 0), a0, a1);
                break;
            }
            case "ELLIPSE": ellipse(e, out.list(lay, col), m); break;
            case "SPLINE": spline(e, out.list(lay, col), m); break;
            case "TEXT": case "ATTRIB": text(e, out, ocs(e, m), lay, col); break;
            case "MTEXT": mtext(e, out, m, lay, col); break;
            case "INSERT": insert(e, src, out, m, depth, lay, col); break;
            case "DIMENSION": {
                draw(e.s(2, ""), out, m, lay, col, depth);
                break;
            }
            case "LEADER": {
                Geo.FloatList l = out.list(lay, col);
                List<double[]> pts = new ArrayList<>();
                for (int i = 0; i < e.n; i++) {
                    if (e.c[i] == 10) {
                        double x = e.num(i), y = (i + 1 < e.n && e.c[i + 1] == 20) ? e.num(i + 1) : 0;
                        pts.add(new double[]{x, y});
                    }
                }
                for (int i = 1; i < pts.size(); i++)
                    seg(l, m, pts.get(i - 1)[0], pts.get(i - 1)[1], pts.get(i)[0], pts.get(i)[1]);
                if (e.i(71, 1) != 0 && pts.size() >= 2)
                    arrow(out, m, null, pts.get(0), pts.get(1), dimAsz * dimScale, lay, col, depth);
                break;
            }
            case "MULTILEADER": case "MLEADER": mleader(e, out, m, lay, col, depth); break;
            case "SOLID": case "TRACE": {
                Mat mm = ocs(e, m);
                double x1 = e.d(10, 0), y1 = e.d(20, 0), x2 = e.d(11, 0), y2 = e.d(21, 0);
                double x3 = e.d(12, 0), y3 = e.d(22, 0), x4 = e.d(13, x3), y4 = e.d(23, y3);
                Geo.Fill f = new Geo.Fill();
                f.layer = lay; f.color = col;
                f.loops = new float[][]{xf(mm, new double[]{x1, y1, x2, y2, x4, y4, x3, y3})};
                out.fills.add(f);
                break;
            }
            case "3DFACE": {
                Geo.FloatList l = out.list(lay, col);
                double[] p = {e.d(10, 0), e.d(20, 0), e.d(11, 0), e.d(21, 0), e.d(12, 0), e.d(22, 0), e.d(13, 0), e.d(23, 0)};
                int flags = e.i(70, 0);
                for (int k = 0; k < 4; k++) {
                    if ((flags & (1 << k)) != 0) continue;
                    int j = (k + 1) % 4;
                    seg(l, m, p[k * 2], p[k * 2 + 1], p[j * 2], p[j * 2 + 1]);
                }
                break;
            }
            case "HATCH": hatch(e, out, ocs(e, m), lay, col); break;
            case "POINT": {
                double x = e.d(10, 0), y = e.d(20, 0);
                Geo.FloatList l = out.list(lay, col);
                double s = 1e-3;
                seg(l, m, x - s, y, x + s, y);
                break;
            }
            default:
                // ATTDEF, VIEWPORT, IMAGE, 3DSOLID, etc. are ignored.
                break;
        }
    }

    private static float[] xf(Mat m, double[] p) {
        float[] r = new float[p.length];
        for (int i = 0; i < p.length; i += 2) {
            r[i] = (float) m.x(p[i], p[i + 1]);
            r[i + 1] = (float) m.y(p[i], p[i + 1]);
        }
        return r;
    }

    private static void seg(Geo.FloatList l, Mat m, double x1, double y1, double x2, double y2) {
        l.add4((float) m.x(x1, y1), (float) m.y(x1, y1), (float) m.x(x2, y2), (float) m.y(x2, y2));
    }

    /**
     * Segments for an arc: 96 per full circle at most, fewer for small curves so that the chord
     * error stays below ~1e-6 of the drawing size (symbols repeated hundreds of times
     * would otherwise dominate memory). Never fewer than 24 per full circle.
     */
    private int arcSteps(double sweep, double r) {
        double perCircle = 96;
        if (arcTol > 0 && r > 0 && r > arcTol) {
            double step = 2 * Math.acos(Math.max(-1, 1 - arcTol / r));
            perCircle = Math.max(24, Math.min(96, Math.ceil(2 * Math.PI / step)));
        }
        return Math.max(2, Math.min(256, (int) Math.ceil(Math.abs(sweep) / (Math.PI * 2) * perCircle)));
    }

    private void arc(Geo.FloatList l, Mat m, double cx, double cy, double r, double a0, double a1) {
        if (r <= 0) return;
        int n = arcSteps(a1 - a0, r);
        double px = cx + r * Math.cos(a0), py = cy + r * Math.sin(a0);
        for (int i = 1; i <= n; i++) {
            double a = a0 + (a1 - a0) * i / n;
            double x = cx + r * Math.cos(a), y = cy + r * Math.sin(a);
            seg(l, m, px, py, x, y);
            px = x; py = y;
        }
    }

    /** Adds a straight or bulged segment. Collects polygon points in pts if non-null. */
    private void bulgeSeg(Geo.FloatList l, Mat m, double x1, double y1, double x2, double y2, double b, List<Double> pts) {
        if (Math.abs(b) < 1e-9) {
            if (l != null) seg(l, m, x1, y1, x2, y2);
            if (pts != null) { pts.add(x2); pts.add(y2); }
            return;
        }
        double dx = x2 - x1, dy = y2 - y1, chord = Math.hypot(dx, dy);
        if (chord < 1e-12) return;
        double theta = 4 * Math.atan(b);
        double h = (chord / 2) * (1 - b * b) / (2 * b);
        double cx = (x1 + x2) / 2 - dy / chord * h, cy = (y1 + y2) / 2 + dx / chord * h;
        double r = Math.hypot(x1 - cx, y1 - cy), a0 = Math.atan2(y1 - cy, x1 - cx);
        int n = arcSteps(theta, r);
        double px = x1, py = y1;
        for (int i = 1; i <= n; i++) {
            double a = a0 + theta * i / n;
            double x = i == n ? x2 : cx + r * Math.cos(a), y = i == n ? y2 : cy + r * Math.sin(a);
            if (l != null) seg(l, m, px, py, x, y);
            if (pts != null) { pts.add(x); pts.add(y); }
            px = x; py = y;
        }
    }

    private void lwpolyline(Ent e, Geo out, int lay, int col, Mat m) {
        double cw = e.d(43, 0);
        List<double[]> v = new ArrayList<>(); // x, y, bulge, startWidth, endWidth
        boolean widths = cw > 0;
        for (int i = 0; i < e.n; i++) {
            int c = e.c[i];
            if (c == 10) v.add(new double[]{e.num(i), 0, 0, cw, cw});
            else if (c == 20 && !v.isEmpty()) v.get(v.size() - 1)[1] = e.num(i);
            else if (c == 42 && !v.isEmpty()) v.get(v.size() - 1)[2] = e.num(i);
            else if (c == 40 && !v.isEmpty()) { v.get(v.size() - 1)[3] = e.num(i); widths |= e.num(i) > 0; }
            else if (c == 41 && !v.isEmpty()) { v.get(v.size() - 1)[4] = e.num(i); widths |= e.num(i) > 0; }
        }
        boolean closed = (e.i(70, 0) & 1) != 0;
        drawVerts(out.list(lay, col), m, v, closed);
        if (widths) widePolyline(out, m, v, closed, lay, col);
    }

    /** Wide polyline segments become filled quads (a band); a wide tiny circle becomes a dot. */
    private void widePolyline(Geo out, Mat m, List<double[]> v, boolean closed, int lay, int col) {
        int n = v.size();
        if (n < 2) return;
        // A closed two-vertex polyline with bulges of +/-1 is a circle; with constant width it is a
        // ring, or a solid dot when the width covers the centre (e.g. the _DotSmall arrowhead).
        if (closed && n == 2 && Math.abs(Math.abs(v.get(0)[2]) - 1) < 1e-6 && Math.abs(Math.abs(v.get(1)[2]) - 1) < 1e-6
                && v.get(0)[3] == v.get(0)[4] && v.get(0)[3] == v.get(1)[3] && v.get(1)[3] == v.get(1)[4]) {
            double[] a = v.get(0), b = v.get(1);
            double cx = (a[0] + b[0]) / 2, cy = (a[1] + b[1]) / 2, r = Math.hypot(a[0] - b[0], a[1] - b[1]) / 2;
            double w = a[3] / 2, ro = r + w, ri = r - w;
            int k = 48;
            Geo.Fill f = new Geo.Fill();
            f.layer = lay; f.color = col;
            double[] outer = new double[k * 2];
            for (int i = 0; i < k; i++) { double t = 2 * Math.PI * i / k; outer[i * 2] = cx + ro * Math.cos(t); outer[i * 2 + 1] = cy + ro * Math.sin(t); }
            if (ri <= 0) {
                f.loops = new float[][]{xf(m, outer)};
            } else {
                double[] inner = new double[k * 2];
                for (int i = 0; i < k; i++) { double t = 2 * Math.PI * i / k; inner[i * 2] = cx + ri * Math.cos(t); inner[i * 2 + 1] = cy + ri * Math.sin(t); }
                f.loops = new float[][]{xf(m, outer), xf(m, inner)}; // even-odd ring
            }
            out.fills.add(f);
            return;
        }
        int segs = closed ? n : n - 1;
        for (int i = 0; i < segs; i++) {
            double[] a = v.get(i), b = v.get((i + 1) % n);
            double w0 = a[3] / 2, w1 = a[4] / 2;
            if (w0 <= 0 && w1 <= 0) continue;
            List<Double> pts = new ArrayList<>();
            pts.add(a[0]); pts.add(a[1]);
            bulgeSeg(null, m, a[0], a[1], b[0], b[1], a[2], pts);
            int k = pts.size() / 2;
            for (int j = 1; j < k; j++) {
                double x0 = pts.get(j * 2 - 2), y0 = pts.get(j * 2 - 1), x1 = pts.get(j * 2), y1 = pts.get(j * 2 + 1);
                double dx = x1 - x0, dy = y1 - y0, len = Math.hypot(dx, dy);
                if (len < 1e-12) continue;
                double t0 = (double) (j - 1) / (k - 1), t1 = (double) j / (k - 1);
                double h0 = w0 + (w1 - w0) * t0, h1 = w0 + (w1 - w0) * t1;
                double nx = -dy / len, ny = dx / len;
                Geo.Fill f = new Geo.Fill();
                f.layer = lay; f.color = col;
                f.loops = new float[][]{xf(m, new double[]{
                        x0 + nx * h0, y0 + ny * h0, x1 + nx * h1, y1 + ny * h1,
                        x1 - nx * h1, y1 - ny * h1, x0 - nx * h0, y0 - ny * h0})};
                out.fills.add(f);
            }
        }
    }

    /**
     * Draws an arrowhead with its tip at {@code tip}, pointing away from {@code from}.
     * A named block (e.g. _DotSmall) is inserted scaled by size; otherwise a closed filled arrow.
     */
    private void arrow(Geo out, Mat m, String block, double[] tip, double[] from, double size, int lay, int col, int depth) {
        if (size <= 0) return;
        double ang = Math.atan2(tip[1] - from[1], tip[0] - from[0]);
        if (block != null && !block.isEmpty()) {
            String b = block.toUpperCase();
            if (b.equals("_NONE")) return;
            if (draw(block, out, m.mul(Mat.translate(tip[0], tip[1])).mul(Mat.rotate(ang)).mul(Mat.scale(size, size)), lay, col, depth)) return;
        }
        Mat t = m.mul(Mat.translate(tip[0], tip[1])).mul(Mat.rotate(ang)).mul(Mat.scale(size, size));
        Geo.Fill f = new Geo.Fill();
        f.layer = lay; f.color = col;
        f.loops = new float[][]{xf(t, new double[]{0, 0, -1, 1 / 6.0, -1, -1 / 6.0})};
        out.fills.add(f);
    }

    /** AcCmColor as stored in MULTILEADER (raw int): 0xC0 ByLayer, 0xC1 ByBlock, 0xC2 RGB, 0xC3 ACI. */
    static int cmColor(int raw, int def) {
        int method = (raw >>> 24) & 0xFF;
        switch (method) {
            case 0xC0: return Aci.BYLAYER;
            case 0xC1: return Aci.BYBLOCK;
            case 0xC2: return Aci.fromTrueColor(raw & 0xFFFFFF);
            case 0xC3: return Aci.fromAci(raw & 0xFF);
            default: return def;
        }
    }

    /** MULTILEADER: leader lines, landing (dogleg), arrowheads, and MTEXT or block content. */
    private void mleader(Ent e, Geo out, Mat m, int lay, int col, int depth) {
        MLeader ml = MLeader.parse(e);
        int lcol = ml.lineColor == null ? col : cmColor(ml.lineColor, col);
        if (lcol == Aci.BYLAYER) lcol = col;
        double asz = ml.arrowSizeScaled();
        String arrowBlock = ml.arrowHandle == null ? null : blockByHandle.get(ml.arrowHandle.toUpperCase());
        Geo.FloatList l = out.list(lay, lcol);
        for (int k = 0; k < ml.lastPts.size(); k++) {
            double[] last = ml.lastPts.get(k), dg = ml.doglegs.get(k);
            if (ml.lineType != 0) {
                for (List<double[]> ln : ml.lines.get(k)) {
                    if (ln.isEmpty()) continue;
                    for (int j = 1; j < ln.size(); j++) seg(l, m, ln.get(j - 1)[0], ln.get(j - 1)[1], ln.get(j)[0], ln.get(j)[1]);
                    double[] end = ln.get(ln.size() - 1);
                    seg(l, m, end[0], end[1], last[0], last[1]);
                    double[] next = ln.size() > 1 ? ln.get(1) : last;
                    arrow(out, m, arrowBlock, ln.get(0), next, asz, lay, lcol, depth);
                }
            }
            if (ml.landing && ml.dogleg && dg[2] > 0)
                seg(l, m, last[0], last[1], last[0] + dg[0] * dg[2], last[1] + dg[1] * dg[2]);
        }
        if (ml.drawsText()) {
            String st = ml.styleHandle != null ? styleByHandle.get(ml.styleHandle.toUpperCase()) : null;
            if (st == null && ml.ctxStyle != null) st = styleByHandle.get(ml.ctxStyle.toUpperCase());
            String s = cleanText(ml.text, true, arabicStyle(st));
            if (!s.trim().isEmpty()) {
                Geo.Text t = new Geo.Text();
                t.hAlign = (Math.max(1, ml.attach) - 1) % 3;
                int row = (Math.max(1, ml.attach) - 1) / 3;
                t.vAlign = row == 0 ? 3 : row == 1 ? 2 : 1;
                t.multi = true;
                t.h = ml.textHeight();
                t.rot = Math.atan2(ml.dirY, ml.dirX);
                place(t, m, ml.tx, ml.ty);
                t.lines = s.split("\\n", -1);
                t.layer = lay;
                Integer tc = ml.textColorRaw();
                t.color = tc == null ? col : cmColor(tc, col);
                if (t.color == Aci.BYLAYER) t.color = col;
                out.texts.add(t);
            }
        }
        if (ml.hasBlock && ml.ctxBlock != null) {
            String bn = blockByHandle.get(ml.ctxBlock.toUpperCase());
            if (bn != null)
                draw(bn, out, m.mul(Mat.translate(ml.bx, ml.by)).mul(Mat.rotate(ml.brot)).mul(Mat.scale(ml.bsx, ml.bsy)), lay, col, depth);
        }
    }

    private void drawVerts(Geo.FloatList l, Mat m, List<double[]> v, boolean closed) {
        int n = v.size();
        if (n < 2) return;
        int segs = closed ? n : n - 1;
        for (int i = 0; i < segs; i++) {
            double[] a = v.get(i), b = v.get((i + 1) % n);
            bulgeSeg(l, m, a[0], a[1], b[0], b[1], a[2], null);
        }
    }

    private void polyline(Ent e, EntSource src, Geo.FloatList l, Mat m) throws IOException {
        int flags = e.i(70, 0);
        boolean is3d = (flags & 8) != 0, mesh = (flags & 16) != 0, face = (flags & 64) != 0;
        Mat mm = (is3d || mesh || face) ? m : ocs(e, m);
        List<double[]> v = new ArrayList<>();
        List<double[]> facePts = new ArrayList<>();
        Ent x;
        while ((x = src.next()) != null) {
            if ("SEQEND".equals(x.type)) break;
            if (!"VERTEX".equals(x.type)) { src.pushBack(x); break; }
            int vf = x.i(70, 0);
            if (face) {
                if ((vf & 128) != 0 && (vf & 64) == 0) { // face record
                    int[] idx = {x.i(71, 0), x.i(72, 0), x.i(73, 0), x.i(74, 0)};
                    List<double[]> poly = new ArrayList<>();
                    for (int k : idx) if (k != 0 && Math.abs(k) <= facePts.size()) poly.add(facePts.get(Math.abs(k) - 1));
                    for (int k = 0; k < poly.size(); k++) {
                        double[] a = poly.get(k), b = poly.get((k + 1) % poly.size());
                        seg(l, mm, a[0], a[1], b[0], b[1]);
                    }
                } else {
                    facePts.add(new double[]{x.d(10, 0), x.d(20, 0)});
                }
                continue;
            }
            if ((vf & 16) != 0) continue; // spline frame control point
            v.add(new double[]{x.d(10, 0), x.d(20, 0), is3d ? 0 : x.d(42, 0)});
        }
        if (face) return;
        if (mesh) {
            int mc = e.i(71, 0), nc = e.i(72, 0);
            if (mc * nc == v.size() && mc > 0 && nc > 0) {
                for (int i = 0; i < mc; i++) for (int j = 0; j < nc; j++) {
                    double[] p = v.get(i * nc + j);
                    if (j + 1 < nc) { double[] q = v.get(i * nc + j + 1); seg(l, mm, p[0], p[1], q[0], q[1]); }
                    if (i + 1 < mc) { double[] q = v.get((i + 1) * nc + j); seg(l, mm, p[0], p[1], q[0], q[1]); }
                }
                return;
            }
        }
        drawVerts(l, mm, v, (flags & 1) != 0);
    }

    private void ellipse(Ent e, Geo.FloatList l, Mat m) {
        double cx = e.d(10, 0), cy = e.d(20, 0), mx = e.d(11, 1), my = e.d(21, 0);
        double ratio = e.d(40, 1), t0 = e.d(41, 0), t1 = e.d(42, Math.PI * 2);
        if (e.d(230, 1) < 0) { double tmp = -t0; t0 = -t1; t1 = tmp; } // reversed direction in mirrored OCS
        while (t1 <= t0) t1 += Math.PI * 2;
        double ux = mx, uy = my, vx = -my * ratio, vy = mx * ratio;
        int n = arcSteps(t1 - t0, Math.hypot(mx, my));
        double px = cx + ux * Math.cos(t0) + vx * Math.sin(t0), py = cy + uy * Math.cos(t0) + vy * Math.sin(t0);
        for (int i = 1; i <= n; i++) {
            double t = t0 + (t1 - t0) * i / n;
            double x = cx + ux * Math.cos(t) + vx * Math.sin(t), y = cy + uy * Math.cos(t) + vy * Math.sin(t);
            seg(l, m, px, py, x, y);
            px = x; py = y;
        }
    }

    private void spline(Ent e, Geo.FloatList l, Mat m) {
        int deg = e.i(71, 3);
        List<Double> knots = new ArrayList<>(), w = new ArrayList<>();
        List<double[]> ctrl = new ArrayList<>(), fit = new ArrayList<>();
        for (int i = 0; i < e.n; i++) {
            int c = e.c[i];
            double val = e.num(i);
            if (c == 40) knots.add(val);
            else if (c == 41) w.add(val);
            else if (c == 10) ctrl.add(new double[]{val, 0});
            else if (c == 20 && !ctrl.isEmpty()) ctrl.get(ctrl.size() - 1)[1] = val;
            else if (c == 11) fit.add(new double[]{val, 0});
            else if (c == 21 && !fit.isEmpty()) fit.get(fit.size() - 1)[1] = val;
        }
        double[][] pts = sampleSpline(deg, knots, w, ctrl);
        if (pts == null) pts = smoothThrough(fit, (e.i(70, 0) & 1) != 0);
        pts = simplify(pts);
        for (int i = 1; i < pts.length; i++) seg(l, m, pts[i - 1][0], pts[i - 1][1], pts[i][0], pts[i][1]);
    }

    /**
     * Smooth curve through fit points (centripetal Catmull-Rom), used for splines stored only as
     * fit points; drawing straight lines between them looks visibly faceted.
     */
    static double[][] smoothThrough(List<double[]> f, boolean closed) {
        int n = f.size();
        if (n < 3) return f.toArray(new double[0][]);
        int spans = closed ? n : n - 1, steps = 12;
        double[][] out = new double[spans * steps + 1][];
        int k = 0;
        for (int i = 0; i < spans; i++) {
            double[] p1 = f.get(i), p2 = f.get((i + 1) % n);
            double[] p0 = i > 0 || closed ? f.get((i - 1 + n) % n) : new double[]{2 * p1[0] - p2[0], 2 * p1[1] - p2[1]};
            double[] p3 = i + 2 < n || closed ? f.get((i + 2) % n) : new double[]{2 * p2[0] - p1[0], 2 * p2[1] - p1[1]};
            double t1 = Math.sqrt(Math.max(Math.hypot(p1[0] - p0[0], p1[1] - p0[1]), 1e-12));
            double t2 = t1 + Math.sqrt(Math.max(Math.hypot(p2[0] - p1[0], p2[1] - p1[1]), 1e-12));
            double t3 = t2 + Math.sqrt(Math.max(Math.hypot(p3[0] - p2[0], p3[1] - p2[1]), 1e-12));
            for (int s = (i == 0 ? 0 : 1); s <= steps; s++) {
                double t = t1 + (t2 - t1) * s / steps;
                double[] a1 = lerp(p0, p1, 0, t1, t), a2 = lerp(p1, p2, t1, t2, t), a3 = lerp(p2, p3, t2, t3, t);
                double[] b1 = lerp(a1, a2, 0, t2, t), b2 = lerp(a2, a3, t1, t3, t);
                out[k++] = lerp(b1, b2, t1, t2, t);
            }
        }
        return java.util.Arrays.copyOf(out, k);
    }

    private static double[] lerp(double[] a, double[] b, double ta, double tb, double t) {
        double d = tb - ta, u = d == 0 ? 0 : (t - ta) / d;
        return new double[]{a[0] + (b[0] - a[0]) * u, a[1] + (b[1] - a[1]) * u};
    }

    /**
     * Douglas-Peucker simplification of a densely sampled curve: keeps points that deviate more
     * than 0.05% of the curve's own size from a straight chord, so small curves need few segments
     * while staying smooth at any zoom where the whole curve fits on screen.
     */
    static double[][] simplify(double[][] p) {
        int n = p.length;
        if (n <= 4) return p;
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
        for (double[] q : p) { x0 = Math.min(x0, q[0]); x1 = Math.max(x1, q[0]); y0 = Math.min(y0, q[1]); y1 = Math.max(y1, q[1]); }
        double tol = Math.hypot(x1 - x0, y1 - y0) * 5e-4;
        if (!(tol > 0)) return p;
        boolean[] keep = new boolean[n];
        keep[0] = keep[n - 1] = true;
        int[] stack = new int[2 * n];
        int sp = 0;
        stack[sp++] = 0; stack[sp++] = n - 1;
        while (sp > 0) {
            int b = stack[--sp], a = stack[--sp];
            double ax = p[a][0], ay = p[a][1], dx = p[b][0] - ax, dy = p[b][1] - ay, len = Math.hypot(dx, dy);
            double best = -1;
            int bi = -1;
            for (int i = a + 1; i < b; i++) {
                double d = len < 1e-12 ? Math.hypot(p[i][0] - ax, p[i][1] - ay)
                        : Math.abs((p[i][0] - ax) * dy - (p[i][1] - ay) * dx) / len;
                if (d > best) { best = d; bi = i; }
            }
            if (bi >= 0 && best > tol) {
                keep[bi] = true;
                stack[sp++] = a; stack[sp++] = bi;
                stack[sp++] = bi; stack[sp++] = b;
            }
        }
        int k = 0;
        for (boolean v : keep) if (v) k++;
        double[][] out = new double[k][];
        k = 0;
        for (int i = 0; i < n; i++) if (keep[i]) out[k++] = p[i];
        return out;
    }

    /** Rational B-spline evaluation (de Boor). Returns null if data is inconsistent. */
    static double[][] sampleSpline(int p, List<Double> kn, List<Double> wl, List<double[]> cp) {
        int n = cp.size();
        if (n < 2 || p < 1 || kn.size() != n + p + 1) return null;
        double[] U = new double[kn.size()];
        for (int i = 0; i < U.length; i++) U[i] = kn.get(i);
        double[] W = new double[n];
        for (int i = 0; i < n; i++) W[i] = (wl.size() == n && wl.get(i) > 0) ? wl.get(i) : 1;
        double t0 = U[p], t1 = U[n];
        if (!(t1 > t0)) return null;
        int samples = Math.max(8, Math.min(1000, n * 12));
        double[][] out = new double[samples + 1][];
        double[] dx = new double[p + 1], dy = new double[p + 1], dw = new double[p + 1];
        for (int s = 0; s <= samples; s++) {
            double t = t0 + (t1 - t0) * s / samples;
            int k = p;
            while (k < n - 1 && t >= U[k + 1]) k++;
            for (int j = 0; j <= p; j++) {
                int idx = k - p + j;
                double ww = W[idx];
                dx[j] = cp.get(idx)[0] * ww; dy[j] = cp.get(idx)[1] * ww; dw[j] = ww;
            }
            for (int r = 1; r <= p; r++) {
                for (int j = p; j >= r; j--) {
                    int i = k - p + j;
                    double den = U[i + p - r + 1] - U[i];
                    double a = den == 0 ? 0 : (t - U[i]) / den;
                    dx[j] = (1 - a) * dx[j - 1] + a * dx[j];
                    dy[j] = (1 - a) * dy[j - 1] + a * dy[j];
                    dw[j] = (1 - a) * dw[j - 1] + a * dw[j];
                }
            }
            double ww = dw[p] == 0 ? 1 : dw[p];
            out[s] = new double[]{dx[p] / ww, dy[p] / ww};
        }
        return out;
    }

    // ---------------------------------------------------------------- text
    private void text(Ent e, Geo out, Mat m, int lay, int col) {
        if ("ATTRIB".equals(e.type) && (e.i(70, 0) & 1) != 0) return;
        boolean arabic = arabicStyle(e.s(7, "STANDARD"));
        String s = cleanText(e.s(1, ""), false, arabic);
        if (s.trim().isEmpty()) return;
        int h = e.i(72, 0);
        int vcode = "ATTRIB".equals(e.type) ? 74 : 73;
        int va = e.i(vcode, 0);
        double x = e.d(10, 0), y = e.d(20, 0);
        Geo.Text t = new Geo.Text();
        if ((h != 0 || va != 0) && e.has(11) && h != 3 && h != 5) { x = e.d(11, x); y = e.d(21, y); }
        if (h == 4) { t.hAlign = 1; t.vAlign = 2; }
        else if (h == 1 || h == 2) { t.hAlign = h; t.vAlign = va; }
        else { t.hAlign = 0; t.vAlign = va; }
        t.h = e.d(40, 1);
        t.rot = Math.toRadians(e.d(50, 0));
        t.widthFactor = e.d(41, 1);
        if (t.widthFactor <= 0) t.widthFactor = 1;
        t.rtl = arabic;
        if (arabic && t.hAlign == 0) t.hAlign = 2; // right-to-left SHX font: the start point is the right end
        place(t, m, x, y);
        t.lines = new String[]{s};
        t.layer = lay; t.color = col;
        out.texts.add(t);
    }

    boolean arabicStyle(String style) {
        String f = styleFont.get(style == null ? "STANDARD" : style.toUpperCase());
        return ArabicShx.isMappedFont(f);
    }

    private void mtext(Ent e, Geo out, Mat m, int lay, int col) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < e.n; i++) if (e.c[i] == 3) sb.append(e.buf, e.off[i], e.len[i]);
        sb.append(e.s(1, ""));
        String s = cleanText(sb.toString(), true, arabicStyle(e.s(7, "STANDARD")));
        if (s.trim().isEmpty()) return;
        Geo.Text t = new Geo.Text();
        int ap = e.i(71, 1);
        t.hAlign = (ap - 1) % 3;
        int row = (ap - 1) / 3; // 0 top, 1 middle, 2 bottom
        t.vAlign = row == 0 ? 3 : row == 1 ? 2 : 1;
        t.multi = true;
        t.h = e.d(40, 1);
        if (e.has(11)) t.rot = Math.atan2(e.d(21, 0), e.d(11, 1));
        else t.rot = Math.toRadians(e.d(50, 0));
        place(t, m, e.d(10, 0), e.d(20, 0));
        t.lines = s.split("\n", -1);
        t.layer = lay; t.color = col;
        out.texts.add(t);
    }

    private static void place(Geo.Text t, Mat m, double x, double y) {
        t.x = x; t.y = y;
        t.transform(m);
    }

    /** Strips MTEXT formatting codes and decodes %% and \U+ escapes (no Arabic SHX mapping). */
    static String cleanText(String s, boolean mtext) {
        return cleanText(s, mtext, false);
    }

    /**
     * Strips MTEXT formatting codes, decodes %% and \U+ escapes, and converts keyboard-mapped
     * Arabic SHX text to real Arabic. {@code mapped} is whether the text style's font is such a
     * font; MTEXT inline font switches (\f, \F) inside {...} groups are followed.
     */
    static String cleanText(String s, boolean mtext, boolean mapped) {
        if (!mapped && s.indexOf('\\') < 0 && s.indexOf('%') < 0 && s.indexOf('{') < 0) return s;
        StringBuilder o = new StringBuilder(s.length());
        boolean[] stack = new boolean[32];
        int sp = 0;
        boolean map = mapped;
        int n = s.length();
        for (int i = 0; i < n; i++) {
            char ch = s.charAt(i);
            if (ch == '%' && i + 2 < n && s.charAt(i + 1) == '%') {
                char k = Character.toLowerCase(s.charAt(i + 2));
                if (k == 'c') { o.append('Ø'); i += 2; continue; }
                if (k == 'd') { o.append('°'); i += 2; continue; }
                if (k == 'p') { o.append('±'); i += 2; continue; }
                if (k == '%') { o.append('%'); i += 2; continue; }
                if (k == 'u' || k == 'o') { i += 2; continue; }
                if (Character.isDigit(k) && i + 4 < n) {
                    try { o.append((char) Integer.parseInt(s.substring(i + 2, i + 5))); i += 4; continue; } catch (Exception ignored) {}
                }
            }
            if (ch == '\\' && i + 1 < n) {
                char k = s.charAt(i + 1);
                if ((k == 'U' || k == 'u') && i + 6 < n && s.charAt(i + 2) == '+') {
                    try { o.append((char) Integer.parseInt(s.substring(i + 3, i + 7), 16)); i += 6; continue; } catch (Exception ignored) {}
                }
                if (!mtext) { put(o, ch, map); continue; }
                switch (k) {
                    case 'P': o.append('\n'); i++; continue;
                    case '~': o.append(' '); i++; continue;
                    case '\\': case '{': case '}': put(o, k, map); i++; continue;
                    case 'L': case 'l': case 'O': case 'o': case 'K': case 'k': i++; continue;
                    case 'S': { // stacked fraction \S1/2;
                        int end = s.indexOf(';', i);
                        if (end < 0) end = n;
                        o.append(s.substring(i + 2, end).replace('^', '/').replace('#', '/'));
                        i = end; continue;
                    }
                    case 'f': case 'F': { // font switch: \fArial|b0|i0; or \Fxarab.shx;
                        int end = s.indexOf(';', i);
                        if (end < 0) end = n;
                        String spec = s.substring(i + 2, end);
                        int bar = spec.indexOf('|');
                        map = ArabicShx.isMappedFont(bar >= 0 ? spec.substring(0, bar) : spec);
                        i = end; continue;
                    }
                    default:
                        if (Character.isLetter(k)) { // \H..; \C..; \A..; \W..; \Q..; \T..; \p..;
                            int end = s.indexOf(';', i);
                            i = end < 0 ? n : end;
                            continue;
                        }
                }
            }
            // Lower-case 'u' is the joining form of ع; at the end of a word drafters use it for ء (e.g. كهرباء).
            if (map && ch == 'u' && (i + 1 >= n || !ArabicShx.isLetterKey(s.charAt(i + 1)))) { o.append('\u0621'); continue; }
            if (mtext && ch == '{') { if (sp < stack.length) stack[sp++] = map; continue; }
            if (mtext && ch == '}') { if (sp > 0) map = stack[--sp]; continue; }
            put(o, ch, map);
        }
        return o.toString();
    }

    private static void put(StringBuilder o, char ch, boolean map) {
        if (map) ArabicShx.appendMapped(o, ch); else o.append(ch);
    }

    // ---------------------------------------------------------------- insert
    private void insert(Ent e, EntSource src, Geo out, Mat m, int depth, int lay, int col) throws IOException {
        Mat mm = ocs(e, m);
        Geo g = blockGeo(e.s(2, ""), depth);
        double ix = e.d(10, 0), iy = e.d(20, 0);
        double sx = e.d(41, 1), sy = e.d(42, 1); // DXF default for a missing Y scale is 1 (not the X scale)
        if (sx == 0) sx = 1;
        if (sy == 0) sy = 1;
        double rot = Math.toRadians(e.d(50, 0));
        int cols = Math.max(1, Math.min(e.i(70, 1), 1000)), rows = Math.max(1, Math.min(e.i(71, 1), 1000));
        double cdx = e.d(44, 0), rdy = e.d(45, 0);
        if (g != null && !g.isEmpty()) {
            Mat base = mm.mul(Mat.translate(ix, iy)).mul(Mat.rotate(rot));
            for (int r = 0; r < rows; r++) for (int c = 0; c < cols; c++) {
                Mat t = base.mul(Mat.translate(c * cdx, r * rdy)).mul(Mat.scale(sx, sy));
                draw(e.s(2, ""), out, t, lay, col, depth);
            }
        }
        if (e.i(66, 0) == 1) { // following ATTRIBs (already in parent coordinates)
            Ent x;
            while ((x = src.next()) != null) {
                if ("SEQEND".equals(x.type)) break;
                if (!"ATTRIB".equals(x.type)) { src.pushBack(x); break; }
                if (x.i(60, 0) == 1) continue;
                text(x, out, ocs(x, m), layer(x.s(8, "0")), color(x));
            }
        }
    }

    // ---------------------------------------------------------------- hatch
    private void hatch(Ent e, Geo out, Mat m, int lay, int col) {
        boolean solid = false;
        int i = 0;
        // find pattern name/solid flag and number of loops
        int loops = 0;
        for (; i < e.n; i++) {
            if (e.c[i] == 2 && "SOLID".equalsIgnoreCase(e.str(i).trim())) solid = true;
            if (e.c[i] == 70 && i > 0) { if ((int) e.num(i) == 1) solid = true; }
            if (e.c[i] == 91) { loops = (int) e.num(i); i++; break; }
        }
        // gradient fills are also drawn solid
        if (e.i(450, 0) == 1) solid = true;
        List<float[]> polys = new ArrayList<>();
        Cursor cur = new Cursor(e, i);
        for (int lp = 0; lp < loops && cur.i < e.n; lp++) {
            if (!cur.seek(92)) break;
            int flags = (int) cur.val();
            List<Double> pts = new ArrayList<>();
            if ((flags & 2) != 0) {
                boolean bulge = cur.seek(72) && cur.val() != 0;
                boolean closed = cur.seek(73) && cur.val() != 0;
                int nv = cur.seek(93) ? (int) cur.val() : 0;
                List<double[]> v = new ArrayList<>();
                for (int k = 0; k < nv; k++) {
                    double x = cur.seek(10) ? cur.val() : 0, y = cur.seek(20) ? cur.val() : 0, b = 0;
                    if (bulge && cur.peek() == 42) { cur.i++; b = cur.prev(); }
                    v.add(new double[]{x, y, b});
                }
                if (!v.isEmpty()) {
                    pts.add(v.get(0)[0]); pts.add(v.get(0)[1]);
                    int segs = v.size();
                    for (int k = 0; k < segs; k++) {
                        if (k == segs - 1 && !closed && !solid) break;
                        double[] a = v.get(k), b2 = v.get((k + 1) % segs);
                        bulgeSeg(null, m, a[0], a[1], b2[0], b2[1], a[2], pts);
                    }
                }
            } else {
                int ne = cur.seek(93) ? (int) cur.val() : 0;
                for (int k = 0; k < ne; k++) {
                    if (!cur.seek(72)) break;
                    int type = (int) cur.val();
                    if (type == 1) {
                        double x1 = cur.get(10), y1 = cur.get(20), x2 = cur.get(11), y2 = cur.get(21);
                        if (pts.isEmpty()) { pts.add(x1); pts.add(y1); }
                        pts.add(x2); pts.add(y2);
                    } else if (type == 2 || type == 3) {
                        double cx = cur.get(10), cy = cur.get(20);
                        double r = 0, ex = 0, ey = 0, ratio = 1;
                        if (type == 2) r = cur.get(40);
                        else { ex = cur.get(11); ey = cur.get(21); ratio = cur.get(40); }
                        double a0 = Math.toRadians(cur.get(50)), a1 = Math.toRadians(cur.get(51));
                        boolean ccw = cur.seek(73) && cur.val() != 0;
                        if (!ccw) { a0 = -a0; a1 = -a1; }
                        while (ccw ? a1 < a0 : a1 > a0) a1 += ccw ? Math.PI * 2 : -Math.PI * 2;
                        if (Math.abs(a1 - a0) < 1e-9) a1 = a0 + (ccw ? 2 * Math.PI : -2 * Math.PI);
                        int n = arcSteps(a1 - a0, type == 2 ? r : Math.hypot(ex, ey));
                        for (int s = 0; s <= n; s++) {
                            double a = a0 + (a1 - a0) * s / n, x, y;
                            if (type == 2) { x = cx + r * Math.cos(a); y = cy + r * Math.sin(a); }
                            else {
                                double vx = -ey * ratio, vy = ex * ratio;
                                x = cx + ex * Math.cos(a) + vx * Math.sin(a);
                                y = cy + ey * Math.cos(a) + vy * Math.sin(a);
                            }
                            if (s == 0 && !pts.isEmpty()) continue;
                            pts.add(x); pts.add(y);
                        }
                    } else if (type == 4) {
                        int deg = (int) cur.get(94);
                        cur.seek(73); cur.seek(74);
                        int nk = (int) cur.get(95), nc = (int) cur.get(96);
                        List<Double> kn = new ArrayList<>(), w = new ArrayList<>();
                        List<double[]> cp = new ArrayList<>();
                        for (int q = 0; q < nk; q++) kn.add(cur.get(40));
                        for (int q = 0; q < nc; q++) {
                            double x = cur.get(10), y = cur.get(20);
                            cp.add(new double[]{x, y});
                            if (cur.peek() == 42) { cur.i++; w.add(cur.prev()); }
                        }
                        if (cur.peek() == 97) {
                            cur.i++;
                            int nf = (int) cur.prev();
                            for (int q = 0; q < nf; q++) { cur.get(11); cur.get(21); }
                        }
                        if (cur.peek() == 12) { cur.get(12); cur.get(22); cur.get(13); cur.get(23); }
                        double[][] sp = sampleSpline(deg, kn, w, cp);
                        if (sp == null) sp = cp.toArray(new double[0][]);
                        else sp = simplify(sp);
                        for (double[] p : sp) { pts.add(p[0]); pts.add(p[1]); }
                    }
                }
            }
            // skip source boundary handles
            if (cur.peek() == 97) {
                cur.i++;
                int ns = (int) cur.prev();
                for (int q = 0; q < ns && cur.peek() == 330; q++) cur.i++;
            }
            if (pts.size() >= 4) {
                double[] arr = new double[pts.size()];
                for (int q = 0; q < arr.length; q++) arr[q] = pts.get(q);
                polys.add(xf(m, arr));
            }
        }
        if (polys.isEmpty()) return;
        if (solid) {
            Geo.Fill f = new Geo.Fill();
            f.layer = lay; f.color = col;
            f.loops = polys.toArray(new float[0][]);
            out.fills.add(f);
        } else {
            Geo.FloatList l = out.list(lay, col);
            for (float[] p : polys)
                for (int q = 2; q + 1 < p.length; q += 2) l.add4(p[q - 2], p[q - 1], p[q], p[q + 1]);
        }
    }

    /** Sequential reader over an entity's groups (for HATCH). */
    private static final class Cursor {
        final Ent e; int i;
        Cursor(Ent e, int i) { this.e = e; this.i = i; }
        /** Advances to the next group with the given code; true if found (cursor after it). */
        boolean seek(int code) {
            for (int j = i; j < e.n && j < i + 12; j++) {
                if (e.c[j] == code) { i = j + 1; return true; }
            }
            return false;
        }
        double val() { return e.num(i - 1); }
        double prev() { return e.num(i - 1); }
        int peek() { return i < e.n ? e.c[i] : -1; }
        double get(int code) { return seek(code) ? val() : 0; }
    }
}
