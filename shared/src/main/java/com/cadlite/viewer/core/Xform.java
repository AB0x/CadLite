package com.cadlite.viewer.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Applies a 2D transform to raw DXF entities, editing only the groups that hold geometry.
 * Moves, rotations and mirrors are exact for every supported type. Mirrored text stays readable
 * (like AutoCAD with MIRRTEXT = 0).
 */
final class Xform {
    private Xform() {}

    /** Thrown when an entity cannot represent the requested transform. */
    static final class Unsupported extends Exception {
        private static final long serialVersionUID = 1;
        Unsupported(String m) { super(m, null, false, false); }
    }

    private static final double EPS = 1e-9;

    static boolean similar(Mat m) {
        double s = Math.max(Math.hypot(m.a, m.b), 1e-300);
        double sg = m.det() < 0 ? -1 : 1;
        return Math.abs(m.a - sg * m.d) < 1e-7 * s && Math.abs(m.b + sg * m.c) < 1e-7 * s;
    }

    private static void pt(Tags t, int i, Mat m) {
        if (i < 0 || i + 1 >= t.size() || t.code(i + 1) != t.code(i) + 10) return;
        double x = t.num(i), y = t.num(i + 1);
        t.num(i, m.x(x, y));
        t.num(i + 1, m.y(x, y));
    }
    private static void vec(Tags t, int i, Mat m) {
        if (i < 0 || i + 1 >= t.size() || t.code(i + 1) != t.code(i) + 10) return;
        double x = t.num(i), y = t.num(i + 1);
        t.num(i, m.a * x + m.c * y);
        t.num(i + 1, m.b * x + m.d * y);
    }
    private static void pts(Tags t, Mat m, int... codes) {
        for (int i = 0; i < t.size(); i++) for (int c : codes) if (t.code(i) == c) { pt(t, i, m); break; }
    }
    /** Angle (radians) of a direction after the transform. */
    private static double ang(Mat m, double r) {
        double x = Math.cos(r), y = Math.sin(r);
        return Math.atan2(m.b * x + m.d * y, m.a * x + m.c * y);
    }
    private static double deg(double r) {
        double d = Math.toDegrees(r) % 360;
        if (d < 0) d += 360;
        d = Math.rint(d * 1e9) / 1e9;
        return d >= 360 ? 0 : d;
    }
    private static Mat ocs(Tags t, Mat m) {
        return t.d(230, 1) < 0 ? Mat.MIRROR_X.mul(m).mul(Mat.MIRROR_X) : m;
    }

    /** Returns the transformed tags (t is modified in place). Extra kids are transformed too. */
    static void apply(Tags t, List<Tags> kids, Mat m) throws Unsupported {
        double s = m.uniformScale();
        boolean mir = m.det() < 0, sim = similar(m);
        if (!(s > 0)) throw new Unsupported("zero scale");
        switch (t.type) {
            case "LINE": case "3DFACE": case "POINT": pts(t, m, 10, 11, 12, 13); break;
            case "SOLID": case "TRACE": pts(t, ocs(t, m), 10, 11, 12, 13); break;
            case "RAY": case "XLINE": pt(t, t.idx(10), m); vec(t, t.idx(11), m); break;
            case "CIRCLE": case "ARC": case "ELLIPSE": conic(t, m, s, mir, sim); break;
            case "LWPOLYLINE": {
                Mat o = ocs(t, m);
                for (int i = 0; i < t.size(); i++) {
                    int c = t.code(i);
                    if (c == 10) pt(t, i, o);
                    else if (c == 42 && Math.abs(t.num(i)) > EPS) {
                        if (!sim) throw new Unsupported("arc segments");
                        if (mir) t.num(i, -t.num(i));
                    } else if ((c == 40 || c == 41 || c == 43) && s != 1) t.num(i, t.num(i) * s);
                }
                break;
            }
            case "POLYLINE": {
                boolean wcs = (t.i(70, 0) & (8 | 16 | 64)) != 0;
                Mat o = wcs ? m : ocs(t, m);
                for (Tags k : kids) {
                    if (!"VERTEX".equals(k.type)) continue;
                    if ((k.i(70, 0) & 128) != 0 && (k.i(70, 0) & 64) == 0) continue; // face record: no position
                    pt(k, k.idx(10), o);
                    int b = k.idx(42);
                    if (b >= 0 && Math.abs(k.num(b)) > EPS) {
                        if (!sim) throw new Unsupported("arc segments");
                        if (mir) k.num(b, -k.num(b));
                    }
                    int a = k.idx(50);
                    if (a >= 0) k.num(a, deg(ang(o, Math.toRadians(k.num(a)))));
                    for (int w : new int[]{40, 41}) if (s != 1 && k.has(w)) k.num(k.idx(w), k.d(w, 0) * s);
                }
                break;
            }
            case "SPLINE":
                for (int i = 0; i < t.size(); i++) {
                    int c = t.code(i);
                    if (c == 10 || c == 11) pt(t, i, m);
                    else if (c == 12 || c == 13) vec(t, i, m);
                }
                break;
            case "TEXT": case "ATTRIB": case "ATTDEF": text(t, ocs(t, m)); break;
            case "MTEXT": mtext(t, m); break;
            case "INSERT": insert(t, m, s, mir, sim); for (Tags k : kids) if ("ATTRIB".equals(k.type)) text(k, ocs(k, m)); break;
            case "LEADER":
                for (int i = 0; i < t.size(); i++) {
                    int c = t.code(i);
                    if (c == 10) pt(t, i, m);
                    else if (c == 211 || c == 212 || c == 213) vec(t, i, m);
                }
                break;
            case "MULTILEADER": case "MLEADER": mleader(t, m, s, mir); break;
            case "HATCH": hatch(t, ocs(t, m), s, mir, sim); break;
            case "DIMENSION":
                if (!sim) throw new Unsupported("dimension");
                pts(t, m, 10, 11, 12, 13, 14, 15, 16);
                for (int c : new int[]{50, 53}) if (t.has(c)) t.num(t.idx(c), deg(ang(m, Math.toRadians(t.d(c, 0)))));
                break;
            default: throw new Unsupported(t.type);
        }
    }

    /** Circles, arcs and ellipses. A non-uniform transform turns them into ellipses. */
    private static void conic(Tags t, Mat m, double s, boolean mir, boolean sim) {
        boolean ell = "ELLIPSE".equals(t.type), arc = "ARC".equals(t.type);
        if (sim && !ell) {
            Mat o = ocs(t, m);
            pt(t, t.idx(10), o);
            if (s != 1) t.num(t.idx(40), t.d(40, 0) * s);
            if (arc) {
                double a = ang(o, Math.toRadians(t.d(50, 0))), b = ang(o, Math.toRadians(t.d(51, 360)));
                t.set(50, deg(o.det() < 0 ? b : a), 40);
                t.set(51, deg(o.det() < 0 ? a : b), 50);
            }
            return;
        }
        // General case: conjugate half-diameters u, v of the transformed curve p(q) = c + u cos q + v sin q
        double cx, cy, ux, uy, vx, vy, q0, q1;
        boolean neg = t.d(230, 1) < 0;
        if (ell) {
            cx = t.d(10, 0); cy = t.d(20, 0); ux = t.d(11, 1); uy = t.d(21, 0);
            double r = t.d(40, 1) * (neg ? -1 : 1);
            vx = -uy * r; vy = ux * r;
            q0 = t.d(41, 0); q1 = t.d(42, 2 * Math.PI);
        } else {
            double r = t.d(40, 0), k = neg ? -1 : 1;
            cx = t.d(10, 0) * k; cy = t.d(20, 0);
            ux = r * k; uy = 0; vx = 0; vy = r;
            q0 = arc ? Math.toRadians(t.d(50, 0)) : 0;
            q1 = arc ? Math.toRadians(t.d(51, 360)) : 2 * Math.PI;
        }
        while (q1 <= q0 + 1e-12) q1 += 2 * Math.PI;
        double nx = m.x(cx, cy), ny = m.y(cx, cy);
        double Ux = m.a * ux + m.c * uy, Uy = m.b * ux + m.d * uy, Vx = m.a * vx + m.c * vy, Vy = m.b * vx + m.d * vy;
        double t0 = 0.5 * Math.atan2(2 * (Ux * Vx + Uy * Vy), Ux * Ux + Uy * Uy - Vx * Vx - Vy * Vy);
        if (sim) t0 = 0; // already principal axes: keep the original start
        double c0 = Math.cos(t0), s0 = Math.sin(t0);
        double px = Ux * c0 + Vx * s0, py = Uy * c0 + Vy * s0, qx = -Ux * s0 + Vx * c0, qy = -Uy * s0 + Vy * c0;
        double lp = Math.hypot(px, py), lq = Math.hypot(qx, qy), a0 = q0 - t0, a1 = q1 - t0;
        boolean full = q1 - q0 > 2 * Math.PI - 1e-9;
        if (px * qy - py * qx < 0) { double x = -a0; a0 = -a1; a1 = x; } // reverse direction
        if (full) { a0 = 0; a1 = 2 * Math.PI; }
        else { double base = Math.floor(a0 / (2 * Math.PI)) * 2 * Math.PI; a0 -= base; a1 -= base; }
        Tags n = new Tags("ELLIPSE");
        boolean done = false;
        for (int i = 0; i < t.size() && !done; i++) {
            if (t.code(i) == 100 && !"AcDbEntity".equals(t.v.get(i).trim())) done = true;
            else if (t.code(i) == 10) done = true;
            else n.add(t.code(i), t.v.get(i));
        }
        n.add(100, "AcDbEllipse").pt(10, nx, ny).pt(11, px, py);
        n.add(210, "0.0").add(220, "0.0").add(230, "1.0");
        n.add(40, Math.max(lp > 0 ? Math.min(lq / lp, 1) : 1, 1e-6)).add(41, a0).add(42, a1);
        t.type = "ELLIPSE";
        t.c.clear(); t.v.clear();
        t.c.addAll(n.c); t.v.addAll(n.v);
    }

    private static void insert(Tags t, Mat m, double s, boolean mir, boolean sim) throws Unsupported {
        Mat o = ocs(t, m);
        double sx = t.d(41, 1), sy = t.d(42, 1), rot = Math.toRadians(t.d(50, 0));
        if (sx == 0) sx = 1;
        if (sy == 0) sy = 1;
        double xx = o.a * Math.cos(rot) + o.c * Math.sin(rot), xy = o.b * Math.cos(rot) + o.d * Math.sin(rot);
        double yx = -o.a * Math.sin(rot) + o.c * Math.cos(rot), yy = -o.b * Math.sin(rot) + o.d * Math.cos(rot);
        double lx = Math.hypot(xx, xy), ly = Math.hypot(yx, yy);
        if (!sim && Math.abs(xx * yx + xy * yy) > 1e-6 * lx * ly) throw new Unsupported("skewed block");
        double sg = xx * yy - xy * yx < 0 ? -1 : 1;
        pt(t, t.idx(10), o);
        boolean unit = Math.abs(lx - 1) < 1e-12 && Math.abs(ly - 1) < 1e-12 && sg > 0;
        if (!unit) {
            int at = t.has(30) ? 30 : 20;
            t.set(41, sx * lx, at);
            t.set(42, sy * ly * sg, 41);
            t.set(43, t.d(43, 1) * s, 42);
            if (t.has(44)) t.num(t.idx(44), t.d(44, 0) * lx);
            if (t.has(45)) t.num(t.idx(45), t.d(45, 0) * ly * sg);
        }
        t.set(50, deg(Math.atan2(xy, xx)), 43, 42, 41, 30, 20);
    }

    /** TEXT, ATTRIB, ATTDEF (m is in the entity's own coordinate system). */
    private static void text(Tags t, Mat m) {
        int vc = "TEXT".equals(t.type) ? 73 : 74;
        int h = t.i(72, 0), va = t.i(vc, 0);
        double rot = Math.toRadians(t.d(50, 0)), s = m.uniformScale(), ht = t.d(40, 1);
        double r = ang(m, rot);
        boolean two = h == 3 || h == 5; // aligned / fit between two points
        if (m.det() >= 0) {
            pt(t, t.idx(10), m);
            pt(t, t.idx(11), m);
        } else {
            boolean flipH = Geo.Text.readable(r + Math.PI);
            if (flipH) r += Math.PI;
            double ux = -Math.sin(r), uy = Math.cos(r); // new "up"
            if (two) {
                double[] a = {t.d(10, 0), t.d(20, 0)}, b = {t.d(11, 0), t.d(21, 0)};
                double[] p = {m.x(a[0], a[1]), m.y(a[0], a[1])}, q = {m.x(b[0], b[1]), m.y(b[0], b[1])};
                if (flipH) { double[] x = p; p = q; q = x; }
                else { p[0] -= ux * ht * s; p[1] -= uy * ht * s; q[0] -= ux * ht * s; q[1] -= uy * ht * s; }
                put(t, 10, p); put(t, 11, q);
            } else {
                boolean al = (h != 0 || va != 0) && t.has(11);
                double x = t.d(al ? 11 : 10, 0), y = t.d(al ? 21 : 20, 0);
                double[] p = {m.x(x, y), m.y(x, y)};
                if (h != 4) {
                    if (flipH) h = h == 0 ? 2 : h == 2 ? 0 : h;
                    else va = va == 3 ? 1 : va == 2 ? 2 : 3;
                }
                put(t, 10, p);
                if (h != 0 || va != 0) {
                    if (!t.has(11)) {
                        // alignment point goes after the first text block (before the second subclass marker)
                        int at = t.has(30) ? t.idx(30) + 1 : t.idx(20) + 1;
                        t.insert(at, 11, "0.0"); t.insert(at + 1, 21, "0.0"); t.insert(at + 2, 31, "0.0");
                    }
                    put(t, 11, p);
                }
                t.set(72, Integer.toString(h), 51, 41, 40);
                if (t.has(vc)) t.set(vc, Integer.toString(va));
                else if (va != 0) t.add(vc, Integer.toString(va));
            }
        }
        if (s != 1) t.set(40, ht * s);
        t.set(50, deg(r), 40);
        // width factor under non-uniform scaling
        double lx = Math.hypot(m.a * Math.cos(rot) + m.c * Math.sin(rot), m.b * Math.cos(rot) + m.d * Math.sin(rot));
        if (Math.abs(lx / s - 1) > 1e-6) t.set(41, t.d(41, 1) * lx / s, 50);
    }

    private static void put(Tags t, int code, double[] p) {
        t.set(code, p[0]);
        t.set(code + 10, p[1], code);
    }

    private static void mtext(Tags t, Mat m) {
        // Drop the "Embedded Object" column data (R2018); it repeats the geometry groups.
        int emb = -1;
        for (int i = 0; i < t.size(); i++) if (t.code(i) == 101) { emb = i; break; }
        if (emb >= 0) while (emb < t.size() && t.code(emb) < 1000) t.removeAt(emb);
        double rot = t.has(11) ? Math.atan2(t.d(21, 0), t.d(11, 1)) : Math.toRadians(t.d(50, 0));
        double r = ang(m, rot), s = m.uniformScale();
        int ap = Math.max(1, t.i(71, 1)), col = (ap - 1) % 3, row = (ap - 1) / 3;
        if (m.det() < 0) {
            if (Geo.Text.readable(r + Math.PI)) { r += Math.PI; col = 2 - col; } else row = 2 - row;
            t.set(71, Integer.toString(row * 3 + col + 1), 41, 40);
        }
        pt(t, t.idx(10), m);
        t.remove(11); t.remove(21); t.remove(31);
        if (s != 1) { t.set(40, t.d(40, 1) * s); if (t.has(41)) t.num(t.idx(41), t.d(41, 0) * s); }
        // 50 belongs with the AcDbMText groups, before any extended data
        t.remove(50);
        int at = t.idx(7) >= 0 ? t.idx(7) + 1 : t.idx(1) + 1;
        t.insert(Math.max(at, 0), 50, Tags.fmt(deg(r)));
    }

    /** MULTILEADER: same section tracking as {@link MLeader#parse}. */
    private static void mleader(Tags t, Mat m, double s, boolean mir) {
        int sec = 0, m47 = 0;
        int[] mi = new int[16];
        int dir = -1, loc = -1, attach = -1, rot42 = -1;
        double th = 0;
        String text = "";
        for (int i = 0; i < t.size(); i++) {
            int c = t.code(i);
            String v = t.v.get(i).trim();
            if (c == 300) { sec = 1; continue; }
            if (c == 301) { sec = 0; continue; }
            if (c == 302) { sec = 2; continue; }
            if (c == 303) { sec = 1; continue; }
            if (c == 304 && v.startsWith("LEADER_LINE") && sec >= 2) { sec = 3; continue; }
            if (c == 305) { sec = 2; continue; }
            if (sec == 1) {
                if (c == 10 || c == 12 || c == 15 || c == 110) pt(t, i, m);
                if (c == 111 || c == 112) vec(t, i, m);
                if (c == 12) loc = i;
                if (c == 13) dir = i;
                if (c == 42) rot42 = i;
                if (c == 171) attach = i;
                if (c == 41) th = t.num(i);
                if (c == 304) text = t.v.get(i);
                if (c == 46) t.num(i, ang(m, t.num(i)));
                if (c == 47 && m47 < 16) mi[m47++] = i;
                if (s != 1 && (c == 40 || c == 41 || c == 140 || c == 145)) t.num(i, t.num(i) * s);
            } else if (sec == 2) {
                if (c == 10 || c == 12 || c == 13) pt(t, i, m);
                else if (c == 11) vec(t, i, m);
                else if (c == 40 && s != 1) t.num(i, t.num(i) * s);
            } else if (sec == 3) {
                if (c >= 10 && c <= 12) pt(t, i, m);
            } else if (c == 43) t.num(i, ang(m, t.num(i)));
        }
        if (m47 == 16) {
            double[] o = new double[16];
            for (int i = 0; i < 16; i++) o[i] = t.num(mi[i]);
            for (int k = 0; k < 4; k++) {
                double x = o[k], y = o[4 + k];
                t.num(mi[k], m.a * x + m.c * y + (k == 3 ? m.e : 0));
                t.num(mi[4 + k], m.b * x + m.d * y + (k == 3 ? m.f : 0));
            }
        }
        if (dir >= 0) {
            double r = ang(m, Math.atan2(t.num(dir + 1), t.num(dir)));
            if (mir) {
                if (Geo.Text.readable(r + Math.PI)) {
                    r += Math.PI;
                    if (attach >= 0) { int a = (int) t.num(attach); if (a == 1 || a == 3) t.v.set(attach, Integer.toString(4 - a)); }
                } else if (loc >= 0) { // flipped vertically: the anchor stays the top of the text
                    double hh = th * s * (1 + 1.656 * (text.split("\\\\P", -1).length - 1));
                    t.num(loc, t.num(loc) - Math.sin(r) * hh);
                    t.num(loc + 1, t.num(loc + 1) + Math.cos(r) * hh);
                }
            }
            t.num(dir, Math.cos(r)); t.num(dir + 1, Math.sin(r));
            if (rot42 >= 0) t.num(rot42, 0); // the direction vector carries the angle
        }
    }

    private static void hatch(Tags t, Mat m, double s, boolean mir, boolean sim) throws Unsupported {
        t.set(71, "0"); // no longer associative
        int i = t.idx(91);
        if (i < 0) throw new Unsupported("hatch");
        int loops = (int) t.num(i++);
        double rotM = Math.toDegrees(m.rotation());
        for (int lp = 0; lp < loops; lp++) {
            i = seek(t, i, 92);
            if (i < 0) return;
            boolean poly = ((int) t.num(i) & 2) != 0;
            i = seek(t, i, 93);
            if (i < 0) return;
            int n = (int) t.num(i++);
            if (poly) {
                int seen = 0;
                for (; i < t.size(); i++) {
                    int c = t.code(i);
                    if (c == 10) { if (seen == n) break; pt(t, i, m); seen++; i++; }
                    else if (c == 42) {
                        if (Math.abs(t.num(i)) > EPS && !sim) throw new Unsupported("curved hatch");
                        if (mir) t.num(i, -t.num(i));
                    } else if (c != 20) break;
                }
            } else {
                for (int k = 0; k < n; k++) {
                    i = seek(t, i, 72);
                    if (i < 0) return;
                    int type = (int) t.num(i++);
                    if (type == 1) {
                        for (int c : new int[]{10, 11}) { i = seek(t, i, c); if (i < 0) return; pt(t, i, m); i += 2; }
                    } else if (type == 2 || type == 3) {
                        if (!sim) throw new Unsupported("curved hatch");
                        int p = seek(t, i, 10); pt(t, p, m); i = p + 2;
                        if (type == 3) { p = seek(t, i, 11); vec(t, p, m); i = p + 2; }
                        int r = seek(t, i, 40);
                        if (type == 2 && s != 1) t.num(r, t.num(r) * s);
                        int a = seek(t, r, 50), b = seek(t, a, 51), w = seek(t, b, 73);
                        boolean ccw = t.num(w) != 0;
                        if (type == 2) {
                            double a0 = t.num(a), sweep = t.num(b) - a0;
                            double act = Math.toDegrees(ang(m, Math.toRadians(ccw ? a0 : -a0)));
                            boolean nc = ccw != mir;
                            double st = nc ? act : -act;
                            st = ((st % 360) + 360) % 360;
                            t.num(a, st); t.num(b, st + sweep);
                        }
                        if (mir) t.v.set(w, ccw ? "0" : "1");
                        i = w + 1;
                    } else if (type == 4) {
                        for (; i < t.size(); i++) {
                            int c = t.code(i);
                            if (c == 10 || c == 11) { pt(t, i, m); i++; }
                            else if (c == 12 || c == 13) { vec(t, i, m); i++; }
                            else if (c == 97) { // number of fit points (R2010+), or the source object count
                                int nx = i + 1 < t.size() ? t.code(i + 1) : -1;
                                if (nx == 11) continue;
                                if (nx == 97 || nx == 72) i++;
                                break;
                            }
                            else if (c == 72 || c == 92 || c == 75) break;
                        }
                    } else throw new Unsupported("hatch edge");
                }
            }
            // source boundary references
            int z = i;
            while (z < t.size() && t.code(z) != 97 && t.code(z) != 92 && t.code(z) != 75) z++;
            if (z < t.size() && t.code(z) == 97) {
                t.v.set(z, "0");
                z++;
                while (z < t.size() && t.code(z) == 330) t.removeAt(z);
                i = z;
            }
        }
        // pattern definition and seed points
        boolean seeds = false;
        for (; i >= 0 && i < t.size(); i++) {
            int c = t.code(i);
            if (c >= 1000) break;
            if (c == 98) seeds = true;
            else if (c == 10 && seeds) pt(t, i, m);
            else if (c == 52 && !seeds) t.num(i, deg(ang(m, Math.toRadians(t.num(i)))));
            else if (c == 53) t.num(i, deg(ang(m, Math.toRadians(t.num(i)))));
            else if (c == 43 && i + 1 < t.size() && t.code(i + 1) == 44) {
                double x = t.num(i), y = t.num(i + 1); t.num(i, m.x(x, y)); t.num(i + 1, m.y(x, y));
            } else if (c == 45 && i + 1 < t.size() && t.code(i + 1) == 46) {
                double x = t.num(i), y = t.num(i + 1); t.num(i, m.a * x + m.c * y); t.num(i + 1, m.b * x + m.d * y);
            } else if (c == 49 && s != 1) t.num(i, t.num(i) * s);
            else if (c == 460) t.num(i, t.num(i) + Math.toRadians(mir ? 0 : rotM));
        }
    }

    private static int seek(Tags t, int i, int code) {
        for (int j = Math.max(i, 0); j < t.size(); j++) if (t.code(j) == code) return j;
        return -1;
    }

    static List<Tags> kidTags(EObj o) {
        List<Tags> l = new ArrayList<>();
        if (o.kids != null) for (DxfParser.Ent k : o.kids) l.add(Tags.of(k));
        return l;
    }
}
