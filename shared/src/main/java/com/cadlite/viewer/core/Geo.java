package com.cadlite.viewer.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tessellated geometry bucket: line segments grouped by (layer, color spec),
 * texts and solid fills. Used both for block definitions (local coords) and the
 * final model-space drawing.
 */
public final class Geo {

    public static final class FloatList {
        public float[] a = new float[64];
        public int n;
        Geo owner;
        /** Object id per segment (only when the Geo tracks objects, i.e. for editing). */
        int[] own;
        void add4(float x1, float y1, float x2, float y2) {
            if (owner != null && owner.track) owner.box(x1, y1, x2, y2);
            if (own != null) {
                int k = n >> 2;
                if (k == own.length) own = java.util.Arrays.copyOf(own, k + (k >> 1) + 8);
                own[k] = owner.curOwner;
            }
            if (n + 4 > a.length) {
                float[] b = new float[Math.max(a.length + (a.length >> 1), n + 4)];
                System.arraycopy(a, 0, b, 0, n);
                a = b;
            }
            a[n++] = x1; a[n++] = y1; a[n++] = x2; a[n++] = y2;
        }
    }

    public static final class Text {
        public double x, y, h, rot, widthFactor = 1;
        public String[] lines;
        /** 0 left, 1 center, 2 right */
        public int hAlign;
        /** 0 baseline, 1 bottom, 2 middle, 3 top */
        public int vAlign;
        public boolean multi; // MTEXT: vAlign refers to whole text block
        public int maxLen;    // longest line length (set when the drawing is finalized)
        public boolean rtl;   // right-to-left SHX font (hAlign is already resolved to the right end)
        public int layer, color;
        public int owner;     // object id (editing)

        Text copy() {
            Text t = new Text();
            t.x = x; t.y = y; t.h = h; t.rot = rot; t.widthFactor = widthFactor; t.lines = lines;
            t.hAlign = hAlign; t.vAlign = vAlign; t.multi = multi; t.layer = layer; t.color = color; t.rtl = rtl;
            return t;
        }

        /**
         * Moves the text by m. Under a mirrored transform the text occupies the mirrored place but
         * stays readable (never drawn backwards), by flipping its alignment instead.
         */
        void transform(Mat m) {
            double nx = m.x(x, y), ny = m.y(x, y);
            double dx = Math.cos(rot), dy = Math.sin(rot);
            double ex = m.a * dx + m.c * dy, ey = m.b * dx + m.d * dy;
            double r = Math.atan2(ey, ex);
            if (m.det() < 0) {
                if (readable(r + Math.PI)) { r += Math.PI; hAlign = 2 - hAlign; }
                else vAlign = vAlign == 3 ? 1 : vAlign == 2 ? 2 : 3;
            }
            x = nx; y = ny; rot = r; h *= m.uniformScale();
        }

        /** True if text at this angle reads left-to-right or bottom-to-top. */
        static boolean readable(double r) {
            double c = Math.cos(r), s = Math.sin(r);
            return c > 1e-6 || (Math.abs(c) <= 1e-6 && s > 0);
        }

        /** Estimated width of the widest line, in drawing units. */
        double maxWidth() {
            int m = 1;
            for (String l : lines) m = Math.max(m, l.length());
            return m * h * 0.72 * widthFactor;
        }

        /** Rough box corners (x0,y0,...x3,y3) in drawing units. */
        public double[] corners() {
            double w = maxWidth(), th = multi ? h * (1 + 1.656 * (lines.length - 1)) : h;
            double l = hAlign == 1 ? -w / 2 : hAlign == 2 ? -w : 0;
            double b = vAlign == 3 ? -th : vAlign == 2 ? -th / 2 : 0;
            double cs = Math.cos(rot), sn = Math.sin(rot);
            double[] q = {l, b, l + w, b, l + w, b + th, l, b + th}, o = new double[8];
            for (int i = 0; i < 8; i += 2) { o[i] = x + q[i] * cs - q[i + 1] * sn; o[i + 1] = y + q[i] * sn + q[i + 1] * cs; }
            return o;
        }
    }

    public static final class Fill {
        public float[][] loops; // each loop: x0,y0,x1,y1,...
        public int layer, color;
        public int owner;     // object id (editing)
    }

    /** When set, segments remember which object they came from. */
    boolean owners;
    int curOwner = -1;

    public final Map<Long, FloatList> segs = new HashMap<>();
    public final List<Text> texts = new ArrayList<>();
    public final List<Fill> fills = new ArrayList<>();

    static long key(int layer, int color) {
        return ((long) layer << 32) | (color & 0xFFFFFFFFL);
    }

    FloatList list(int layer, int color) {
        long k = key(layer, color);
        FloatList l = segs.get(k);
        if (l == null) { l = new FloatList(); l.owner = this; if (owners) l.own = new int[16]; segs.put(k, l); }
        return l;
    }

    /** Copies src into this, transformed by m, resolving layer "0" and BYBLOCK inheritance. */
    void instance(Geo src, Mat m, int insLayer, int insColor) {
        for (Map.Entry<Long, FloatList> en : src.segs.entrySet()) {
            long k = en.getKey();
            int layer = (int) (k >>> 32), color = (int) k;
            if (layer == 0) layer = insLayer;
            if (color == Aci.BYBLOCK) color = insColor;
            FloatList s = en.getValue(), d = list(layer, color);
            float[] a = s.a;
            for (int i = 0; i < s.n; i += 4) {
                double x1 = a[i], y1 = a[i + 1], x2 = a[i + 2], y2 = a[i + 3];
                d.add4((float) m.x(x1, y1), (float) m.y(x1, y1), (float) m.x(x2, y2), (float) m.y(x2, y2));
            }
        }
        for (Text t : src.texts) {
            Text c = t.copy();
            c.transform(m);
            if (c.layer == 0) c.layer = insLayer;
            if (c.color == Aci.BYBLOCK) c.color = insColor;
            texts.add(c);
        }
        for (Fill f : src.fills) {
            Fill c = new Fill();
            c.layer = f.layer == 0 ? insLayer : f.layer;
            c.color = f.color == Aci.BYBLOCK ? insColor : f.color;
            c.loops = new float[f.loops.length][];
            for (int i = 0; i < f.loops.length; i++) {
                float[] s = f.loops[i], d = new float[s.length];
                for (int j = 0; j < s.length; j += 2) {
                    d[j] = (float) m.x(s[j], s[j + 1]);
                    d[j + 1] = (float) m.y(s[j], s[j + 1]);
                }
                c.loops[i] = d;
            }
            fills.add(c);
        }
    }

    // bounding box tracking of what is being added (used for per-object extents)
    boolean track;
    float bx0, by0, bx1, by1;

    void resetBox() { bx0 = by0 = Float.MAX_VALUE; bx1 = by1 = -Float.MAX_VALUE; }

    void box(float x1, float y1, float x2, float y2) {
        if (x1 < bx0) bx0 = x1; if (x1 > bx1) bx1 = x1;
        if (y1 < by0) by0 = y1; if (y1 > by1) by1 = y1;
        if (x2 < bx0) bx0 = x2; if (x2 > bx1) bx1 = x2;
        if (y2 < by0) by0 = y2; if (y2 > by1) by1 = y2;
    }

    public boolean isEmpty() {
        return segs.isEmpty() && texts.isEmpty() && fills.isEmpty();
    }
}
