package com.cadlite.viewer.core;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.Charset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Removes definitions nothing uses: blocks, layers, line types, text styles, dimension styles and
 * application names, plus the data objects that belong to them.
 *
 * The first pass records who refers to what. Everything reachable from the drawing's own objects,
 * layouts and current settings stays, so nested unused blocks go in one run. Anything unclear
 * counts as used. The second pass copies the file without the rest.
 */
public final class DxfPurge {

    public static final int BLOCK = 0, LAYER = 1, LTYPE = 2, STYLE = 3, DIMSTYLE = 4, APPID = 5;
    private static final String[] TABLES = {"BLOCK_RECORD", "LAYER", "LTYPE", "STYLE", "DIMSTYLE", "APPID"};

    /** Number of removed definitions by kind. */
    public final int[] removed = new int[6];
    /** Names of removed layers, upper case. */
    public final Set<String> layers = new HashSet<>();

    public int total() { int n = 0; for (int i : removed) n += i; return n; }

    private static final class Node {
        final int kind; final String name;
        boolean defined, live;
        final Set<Node> uses = new HashSet<>();
        List<Long> later;          // handles seen before their owner was defined (tables only)
        long[] own = new long[2]; int n; // handles of the definition and everything inside it
        Node(int k, String s) { kind = k; name = s; }
        void own(long h) { if (h <= 0) return; if (n == own.length) own = Arrays.copyOf(own, n * 2); own[n++] = h; }
    }

    private static final class Obj { long owner; Node in; boolean busy; final Set<Node> uses = new HashSet<>(4); }

    /** One DXF record: a 0 group and everything up to the next one. */
    private static final class Rec {
        String[] cl = new String[64], vl = new String[64];
        int[] c = new int[64];
        int n;
        void add(int code, String a, String b) {
            if (n == c.length) { c = Arrays.copyOf(c, n * 2); cl = Arrays.copyOf(cl, n * 2); vl = Arrays.copyOf(vl, n * 2); }
            c[n] = code; cl[n] = a; vl[n++] = b;
        }
        String v(int i) { return vl[i].trim(); }
        String first(int code) { for (int i = 1; i < n; i++) if (c[i] == code) return v(i); return ""; }
        long handle() {
            int want = "DIMSTYLE".equals(v(0)) ? 105 : 5;
            for (int i = 1; i < n && c[i] < 1000; i++) if (c[i] == want) return hex(v(i));
            return -1;
        }
    }

    private static final class In implements AutoCloseable {
        final BufferedReader r;
        String cl, vl; int code;
        final Rec rec = new Rec();
        In(File f, Charset cs) throws IOException { r = new BufferedReader(new InputStreamReader(new FileInputStream(f), cs), 1 << 16); more(); }
        private boolean more() throws IOException {
            do { cl = r.readLine(); } while (cl != null && cl.trim().isEmpty());
            if (cl == null || (vl = r.readLine()) == null) { cl = null; return false; }
            try { code = Integer.parseInt(cl.trim()); } catch (NumberFormatException e) { code = -9999; }
            return true;
        }
        Rec next() throws IOException {
            if (cl == null) return null;
            rec.n = 0;
            do { rec.add(code, cl, vl); } while (more() && code != 0);
            return rec;
        }
        @Override public void close() throws IOException { r.close(); }
    }

    private static long hex(String s) { try { return Long.parseLong(s, 16); } catch (NumberFormatException e) { return -1; } }

    private static String key(String s) {
        int i = s.indexOf("\\U+");
        if (i >= 0) {
            StringBuilder b = new StringBuilder();
            for (int k = 0; k < s.length(); k++) {
                if (s.startsWith("\\U+", k) && k + 7 <= s.length()) {
                    try { b.append((char) Integer.parseInt(s.substring(k + 3, k + 7), 16)); k += 6; continue; } catch (NumberFormatException ignored) {}
                }
                b.append(s.charAt(k));
            }
            s = b.toString();
        }
        return s.trim().toUpperCase(Locale.ROOT);
    }

    // ------------------------------------------------------------------ state
    private final List<Map<String, Node>> nodes = new ArrayList<>();
    private final Map<Long, Node> byHandle = new HashMap<>();
    /** Owner of extension dictionaries and other data hard-owned by an entity or table entry. */
    private final Map<Long, Node> dataOf = new HashMap<>();
    private final Map<Long, Obj> objs = new HashMap<>();
    private final Node root = new Node(-1, "");
    private long[] dead;

    private DxfPurge() { for (int i = 0; i < 6; i++) nodes.add(new HashMap<>()); }

    private Node node(int kind, String name) { return nodes.get(kind).computeIfAbsent(key(name), k -> new Node(kind, k)); }

    private static int table(String t) { for (int i = 0; i < 6; i++) if (TABLES[i].equals(t)) return i; return -1; }

    /** Purges in into out (another file) and reports what was removed. */
    public static DxfPurge run(File in, File out, Charset cs) throws IOException {
        DxfPurge p = new DxfPurge();
        p.scan(in, cs);
        p.mark();
        p.copy(in, out, cs);
        return p;
    }

    // ------------------------------------------------------------------ pass 1
    /** Definition a table record describes. Entries without a name (shape files) are told apart by handle. */
    private Node entry(int kind, Rec r) {
        String name = r.first(2);
        return node(kind, name.isEmpty() ? "?" + r.handle() : name);
    }

    private void scan(File f, Charset cs) throws IOException {
        String section = "", table = "";
        Node block = null;
        try (In in = new In(f, cs)) {
            for (Rec r; (r = in.next()) != null; ) {
                String t = r.v(0);
                if ("SECTION".equals(t)) { section = r.first(2); if ("HEADER".equals(section)) header(r); continue; }
                if ("ENDSEC".equals(t) || "EOF".equals(t)) { section = ""; continue; }
                switch (section) {
                    case "TABLES": {
                        if ("TABLE".equals(t)) { table = r.first(2).toUpperCase(Locale.ROOT); break; }
                        if ("ENDTAB".equals(t)) { table = ""; break; }
                        int k = table(table);
                        if (k < 0 || !t.equalsIgnoreCase(table)) { refs(r, root, true); break; }
                        Node n = entry(k, r);
                        n.defined = true;
                        long h = r.handle();
                        if (h > 0) { byHandle.put(h, n); n.own(h); }
                        if (keepAlways(n, r, h)) root.uses.add(n);
                        refs(r, n, true);
                        break;
                    }
                    case "BLOCKS":
                        if ("BLOCK".equals(t)) {
                            block = node(BLOCK, r.first(2));
                            block.defined = true;
                            // the converter can write a long name differently here and in the table: go by the handle
                            Node rec = byHandle.get(hex(r.first(330)));
                            if (rec != null && rec != block) { rec.uses.add(block); block.uses.add(rec); }
                            int flags = 0;
                            try { flags = Integer.parseInt(r.first(70)); } catch (NumberFormatException ignored) {}
                            if ((flags & (4 | 8 | 32)) != 0 || keepAlways(block, r, 1)) root.uses.add(block); // attached drawings stay
                        }
                        if (block == null) { refs(r, root, false); break; }
                        block.own(r.handle());
                        refs(r, block, false);
                        if ("ENDBLK".equals(t)) block = null;
                        break;
                    case "ENTITIES": refs(r, root, false); break;
                    case "OBJECTS": object(r); break;
                    default: break;
                }
            }
        }
    }

    private static boolean keepAlways(Node n, Rec r, long h) {
        String s = n.name;
        switch (n.kind) {
            case BLOCK: return s.startsWith("*MODEL_SPACE") || s.startsWith("*PAPER_SPACE") || s.startsWith("$MODEL_SPACE") || s.startsWith("$PAPER_SPACE");
            case LAYER: return s.equals("0") || s.equals("DEFPOINTS") || s.indexOf('|') >= 0;
            case LTYPE: return s.equals("BYLAYER") || s.equals("BYBLOCK") || s.equals("CONTINUOUS") || s.indexOf('|') >= 0;
            case STYLE: return s.equals("STANDARD") || s.indexOf('|') >= 0 || (s.startsWith("?") && h <= 0);
            case DIMSTYLE: return s.equals("STANDARD") || s.indexOf('|') >= 0;
            default: return s.startsWith("AC");
        }
    }

    private void header(Rec r) {
        String var = "";
        for (int i = 1; i < r.n; i++) {
            String v = r.v(i);
            if (r.c[i] == 9) { var = v; continue; }
            if (v.isEmpty()) continue;
            if (var.startsWith("$DIMBLK") || var.equals("$DIMLDRBLK")) { root.uses.add(node(BLOCK, v)); root.uses.add(node(BLOCK, "_" + v)); }
            else if (var.equals("$DIMSTYLE")) root.uses.add(node(DIMSTYLE, v));
            else if (r.c[i] == 8) root.uses.add(node(LAYER, v));
            else if (r.c[i] == 6) root.uses.add(node(LTYPE, v));
            else if (r.c[i] == 7) root.uses.add(node(STYLE, v));
        }
    }

    private static boolean pointer(int c) { return (c >= 320 && c <= 369) || (c >= 390 && c <= 399) || c == 480 || c == 481 || c == 1005; }

    /** Collects what an entity or table entry refers to. */
    private void refs(Rec r, Node from, boolean tab) {
        String t = r.v(0);
        boolean dim = t.contains("DIMENSION"), ds = tab && t.equals("DIMSTYLE"), viewport = t.equals("VIEWPORT");
        boolean named = t.equals("INSERT") || t.equals("ACAD_TABLE") || dim;
        boolean group = false;
        for (int i = 1; i < r.n; i++) {
            int c = r.c[i];
            if (c == 102) { group = r.v(i).startsWith("{"); continue; }
            if (c == 360) { long h = hex(r.v(i)); if (h > 0) dataOf.put(h, from); }
            if (pointer(c)) {
                if (group || c == 330) continue;                       // owners, reactors, lists of references
                if (viewport && (c == 331 || c == 341)) continue;      // layers frozen in a viewport are not in use
                long h = hex(r.v(i));
                if (h <= 0) continue;
                Node n = byHandle.get(h);
                if (n != null) from.uses.add(n);
                else if (tab) { if (from.later == null) from.later = new ArrayList<>(); from.later.add(h); }
                continue;
            }
            switch (c) {
                case 8: if (!tab) from.uses.add(node(LAYER, r.v(i))); break;
                case 1003: from.uses.add(node(LAYER, r.v(i))); break;
                case 1001: from.uses.add(node(APPID, r.v(i))); break;
                case 6: if (!ds) { from.uses.add(node(LTYPE, r.v(i))); break; } // else: R12 arrow block name
                case 5: case 7:
                    if (ds) { if (!r.v(i).isEmpty()) from.uses.add(node(BLOCK, r.v(i))); }
                    else if (c == 7 && !tab) from.uses.add(node(STYLE, r.v(i)));
                    break;
                case 2: if (!tab && named) from.uses.add(node(BLOCK, r.v(i))); break;
                case 3: if (!tab && (dim || t.equals("LEADER") || t.equals("TOLERANCE"))) from.uses.add(node(DIMSTYLE, r.v(i))); break;
                default: break;
            }
        }
    }

    private void object(Rec r) {
        Obj o = new Obj();
        String t = r.v(0);
        boolean group = false, owner = false;
        for (int i = 1; i < r.n; i++) {
            int c = r.c[i];
            if (c == 102) { group = r.v(i).startsWith("{"); continue; }
            if (c == 330 && !group && !owner) { owner = true; o.owner = hex(r.v(i)); continue; }
            if (pointer(c)) {
                if (group || (c == 330 && t.equals("SORTENTSTABLE"))) continue;
                Node n = byHandle.get(hex(r.v(i)));
                if (n != null) o.uses.add(n);
            } else if (c == 7) o.uses.add(node(STYLE, r.v(i)));
            else if (c == 6) o.uses.add(node(LTYPE, r.v(i)));
            else if (c == 1001) o.uses.add(node(APPID, r.v(i)));
            else if (c == 1003) o.uses.add(node(LAYER, r.v(i)));
        }
        long h = r.handle();
        if (h > 0) objs.put(h, o); else root.uses.addAll(o.uses);
    }

    /** The definition (or root) an object's data belongs to, following its owners. */
    private Node holder(long h, Obj o) {
        if (o.in != null) return o.in;
        if (o.busy) return root;
        o.busy = true;
        Node n = dataOf.get(h);
        if (n == null) n = byHandle.get(o.owner);
        if (n == null) { Obj up = objs.get(o.owner); n = up == null ? root : holder(o.owner, up); }
        return o.in = n;
    }

    // ------------------------------------------------------------------ mark
    private void mark() {
        for (Map<String, Node> m : nodes) for (Node n : m.values()) later(n);
        later(root);
        for (Map.Entry<Long, Obj> e : objs.entrySet()) holder(e.getKey(), e.getValue()).uses.addAll(e.getValue().uses);
        ArrayDeque<Node> todo = new ArrayDeque<>();
        root.live = true;
        todo.add(root);
        while (!todo.isEmpty()) for (Node n : todo.poll().uses) if (!n.live) { n.live = true; todo.add(n); }

        int count = 0;
        long[] d = new long[1024];
        for (Map<String, Node> m : nodes) for (Node n : m.values()) {
            if (n.live || !n.defined) continue;
            removed[n.kind]++;
            if (n.kind == LAYER) layers.add(n.name);
            if (count + n.n > d.length) d = Arrays.copyOf(d, Math.max(d.length * 2, count + n.n));
            System.arraycopy(n.own, 0, d, count, n.n);
            count += n.n;
        }
        for (Map.Entry<Long, Obj> e : objs.entrySet()) if (!e.getValue().in.live) {
            if (count == d.length) d = Arrays.copyOf(d, count * 2);
            d[count++] = e.getKey();
        }
        dead = Arrays.copyOf(d, count);
        Arrays.sort(dead);
    }

    private void later(Node n) {
        if (n.later != null) for (long h : n.later) { Node m = byHandle.get(h); if (m != null) n.uses.add(m); }
        n.later = null;
    }

    private boolean gone(String v) { long h = hex(v); return h > 0 && Arrays.binarySearch(dead, h) >= 0; }

    // ------------------------------------------------------------------ pass 2
    private void copy(File f, File out, Charset cs) throws IOException {
        String section = "", table = "";
        boolean skipBlock = false;
        try (In in = new In(f, cs); BufferedWriter w = new BufferedWriter(new OutputStreamWriter(new FileOutputStream(out), cs), 1 << 16)) {
            for (Rec r; (r = in.next()) != null; ) {
                String t = r.v(0);
                if ("SECTION".equals(t)) { section = r.first(2); write(w, r); continue; }
                if ("ENDSEC".equals(t) || "EOF".equals(t)) { section = ""; write(w, r); continue; }
                switch (section) {
                    case "TABLES": {
                        if ("TABLE".equals(t)) {
                            table = r.first(2).toUpperCase(Locale.ROOT);
                            int k = table(table);
                            if (k >= 0) for (int i = 1; i < r.n; i++) if (r.c[i] == 70) {
                                try { r.vl[i] = Integer.toString(Math.max(0, Integer.parseInt(r.v(i)) - removed[k])); } catch (NumberFormatException ignored) {}
                                break;
                            }
                        } else if (!"ENDTAB".equals(t)) {
                            int k = table(table);
                            if (k >= 0 && t.equalsIgnoreCase(table) && !entry(k, r).live) continue;
                        }
                        break;
                    }
                    case "BLOCKS":
                        if ("BLOCK".equals(t)) skipBlock = !node(BLOCK, r.first(2)).live;
                        if (skipBlock) { if ("ENDBLK".equals(t)) skipBlock = false; continue; }
                        break;
                    case "OBJECTS": if (gone(Long.toHexString(Math.max(0, r.handle())))) continue; break;
                    default: break;
                }
                write(w, r);
            }
        }
    }

    /** Writes a record without its pointers to removed items. */
    private void write(BufferedWriter w, Rec r) throws IOException {
        String t = r.v(0);
        boolean dict = t.equals("DICTIONARY") || t.equals("ACDBDICTIONARYWDFLT"), list = t.equals("FIELDLIST"), ids = list || t.equals("IDBUFFER"), viewport = t.equals("VIEWPORT");
        boolean group = false, owner = false;
        int cut = 0;
        if (list) for (int i = 1; i < r.n; i++) if (r.c[i] == 330 && gone(r.v(i))) cut++;
        for (int i = 0; i < r.n; i++) {
            int c = r.c[i];
            if (c == 102) group = r.v(i).startsWith("{");
            else if (group && c >= 330 && c <= 339) { if (gone(r.v(i))) continue; }
            else if (c == 330 && !owner) owner = true;
            else if (ids && c == 330) { if (gone(r.v(i))) continue; }
            else if (viewport && (c == 331 || c == 341)) { if (gone(r.v(i))) continue; }
            else if (list && c == 90 && cut > 0) { try { r.vl[i] = Integer.toString(Math.max(0, Integer.parseInt(r.v(i)) - cut)); } catch (NumberFormatException ignored) {} }
            else if (dict && c == 3 && i + 1 < r.n && (r.c[i + 1] == 350 || r.c[i + 1] == 360) && gone(r.v(i + 1))) { i++; continue; }
            else if (c == 1005 && gone(r.v(i))) r.vl[i] = "0";
            w.write(r.cl[i]); w.write("\r\n"); w.write(r.vl[i]); w.write("\r\n");
        }
    }
}
