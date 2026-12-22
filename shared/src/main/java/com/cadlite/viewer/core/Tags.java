package com.cadlite.viewer.core;

import java.util.ArrayList;
import java.util.List;

/** Mutable DXF group list of one entity (without its leading "0/TYPE" group). */
final class Tags {
    String type;
    final List<Integer> c = new ArrayList<>();
    final List<String> v = new ArrayList<>();

    Tags(String type) { this.type = type; }

    static Tags of(DxfParser.Ent e) {
        Tags t = new Tags(e.type);
        for (int i = 0; i < e.n; i++) { t.c.add(e.c[i]); t.v.add(e.str(i)); }
        return t;
    }

    DxfParser.Ent ent() {
        DxfParser.Ent e = new DxfParser.Ent();
        e.type = type;
        for (int i = 0; i < c.size(); i++) e.add(c.get(i), v.get(i));
        e.compact();
        return e;
    }

    int size() { return c.size(); }
    int code(int i) { return c.get(i); }
    double num(int i) { return DxfParser.num(v.get(i)); }
    void num(int i, double d) { v.set(i, fmt(d)); }

    Tags add(int code, String val) { c.add(code); v.add(val); return this; }
    Tags add(int code, double d) { return add(code, fmt(d)); }
    Tags add(int code, int n) { return add(code, Integer.toString(n)); }
    Tags pt(int code, double x, double y) { return add(code, x).add(code + 10, y).add(code + 20, "0.0"); }
    void insert(int at, int code, String val) { c.add(at, code); v.add(at, val); }
    void removeAt(int i) { c.remove(i); v.remove(i); }

    int idx(int code) { return c.indexOf(code); }
    boolean has(int code) { return idx(code) >= 0; }
    double d(int code, double def) { int i = idx(code); return i < 0 ? def : num(i); }
    int i(int code, int def) { int i = idx(code); return i < 0 ? def : (int) num(i); }
    String s(int code, String def) { int i = idx(code); return i < 0 ? def : v.get(i); }
    void remove(int code) { for (int i = size() - 1; i >= 0; i--) if (c.get(i) == code) removeAt(i); }

    /** Sets the first group with this code, or adds it right after the first of {@code after} that exists. */
    void set(int code, String val, int... after) {
        int i = idx(code);
        if (i >= 0) { v.set(i, val); return; }
        for (int a : after) {
            int k = idx(a);
            if (k >= 0) { insert(k + 1, code, val); return; }
        }
        add(code, val);
    }
    void set(int code, double val, int... after) { set(code, fmt(val), after); }

    /** Removes "102 {...}" application groups (reactors, extension dictionary) and extended data. */
    void stripLinks() {
        for (int i = 0; i < size(); ) {
            if (c.get(i) == 102 && v.get(i).trim().startsWith("{")) {
                while (i < size() && !(c.get(i) == 102 && v.get(i).trim().equals("}"))) removeAt(i);
                if (i < size()) removeAt(i);
            } else i++;
        }
    }

    static String fmt(double d) {
        if (Math.abs(d) < 1e7) d = Math.rint(d * 1e10) / 1e10; // drop floating-point noise
        if (d == 0) return "0.0";
        return Double.toString(d);
    }
}
