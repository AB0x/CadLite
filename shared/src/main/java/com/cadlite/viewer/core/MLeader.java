package com.cadlite.viewer.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Parsed MULTILEADER: leader lines, landings, arrowhead and text/block content.
 * Used both for drawing ({@link DxfParser}) and for writing plain-entity equivalents
 * before DWG export ({@link DxfDowngrade}).
 */
final class MLeader {
    // context data
    double scale = 1, textH, ctxArrow, tx, ty, dirX = 1, dirY, bx, by, bsx = 1, bsy = 1, brot;
    String text, ctxStyle, ctxBlock;
    int attach = 1;
    Integer ctxTextColor;
    boolean hasText, hasBlock;
    /** Per leader: last point, dogleg (dx, dy, length), and leader lines (vertex lists). */
    final List<double[]> lastPts = new ArrayList<>(), doglegs = new ArrayList<>();
    final List<List<List<double[]>>> lines = new ArrayList<>();
    // entity level
    int lineType = 1;
    Integer lineColor, textColor;
    String arrowHandle, styleHandle;
    double arrowSize = -1;
    boolean landing = true, dogleg = true;

    static MLeader parse(DxfParser.Ent e) {
        MLeader r = new MLeader();
        int sec = 0; // 0 entity, 1 context, 2 leader, 3 leader line
        double[] lp = null, dv = null;
        double dl = 0;
        List<List<double[]>> curLines = null;
        List<double[]> curLine = null;
        for (int i = 0; i < e.n; i++) {
            int c = e.c[i];
            if (c == 300) { sec = 1; continue; }
            if (c == 301) { sec = 0; continue; }
            if (c == 302) { sec = 2; lp = new double[2]; dv = new double[]{1, 0}; dl = 0; curLines = new ArrayList<>(); continue; }
            if (c == 303) {
                if (lp != null) { r.lastPts.add(lp); r.doglegs.add(new double[]{dv[0], dv[1], dl}); r.lines.add(curLines); }
                sec = 1; continue;
            }
            if (c == 304 && sec >= 2 && e.str(i).trim().startsWith("LEADER_LINE")) { sec = 3; curLine = new ArrayList<>(); continue; }
            if (c == 304 && sec == 1 && e.str(i).trim().startsWith("LEADER")) continue;
            if (c == 305) { if (curLines != null && curLine != null) curLines.add(curLine); sec = 2; continue; }
            switch (sec) {
                case 1:
                    switch (c) {
                        case 40: r.scale = e.num(i); break;
                        case 41: r.textH = e.num(i); break;
                        case 140: r.ctxArrow = e.num(i); break;
                        case 290: r.hasText = e.num(i) != 0; break;
                        case 304: r.text = e.str(i); break;
                        case 12: r.tx = e.num(i); break;
                        case 22: r.ty = e.num(i); break;
                        case 13: r.dirX = e.num(i); break;
                        case 23: r.dirY = e.num(i); break;
                        case 340: r.ctxStyle = e.str(i).trim(); break;
                        case 171: r.attach = (int) e.num(i); break;
                        case 90: r.ctxTextColor = (int) (long) e.num(i); break;
                        case 296: r.hasBlock = e.num(i) != 0; break;
                        case 341: r.ctxBlock = e.str(i).trim(); break;
                        case 15: r.bx = e.num(i); break;
                        case 25: r.by = e.num(i); break;
                        case 16: r.bsx = e.num(i); break;
                        case 26: r.bsy = e.num(i); break;
                        case 46: r.brot = e.num(i); break;
                    }
                    break;
                case 2:
                    switch (c) {
                        case 10: lp[0] = e.num(i); break;
                        case 20: lp[1] = e.num(i); break;
                        case 11: dv[0] = e.num(i); break;
                        case 21: dv[1] = e.num(i); break;
                        case 40: dl = e.num(i); break;
                    }
                    break;
                case 3:
                    if (c == 10) curLine.add(new double[]{e.num(i), 0});
                    else if (c == 20 && !curLine.isEmpty()) curLine.get(curLine.size() - 1)[1] = e.num(i);
                    break;
                default:
                    switch (c) {
                        case 170: r.lineType = (int) e.num(i); break;
                        case 91: r.lineColor = (int) (long) e.num(i); break;
                        case 342: r.arrowHandle = e.str(i).trim(); break;
                        case 42: r.arrowSize = e.num(i); break;
                        case 290: r.landing = e.num(i) != 0; break;
                        case 291: r.dogleg = e.num(i) != 0; break;
                        case 343: r.styleHandle = e.str(i).trim(); break;
                        case 92: r.textColor = (int) (long) e.num(i); break;
                    }
            }
        }
        if (r.scale <= 0) r.scale = 1;
        return r;
    }

    /** Effective arrowhead size in drawing units. */
    double arrowSizeScaled() {
        return (arrowSize > 0 ? arrowSize : ctxArrow) * scale;
    }

    /** Text height, with a fallback when the context has none. */
    double textHeight() {
        return textH > 0 ? textH : 0.18 * scale;
    }

    /** Text colour (raw AcCmColor) or null for the entity colour. */
    Integer textColorRaw() {
        return textColor != null ? textColor : ctxTextColor;
    }

    /** True if text content should be emitted/drawn. */
    boolean drawsText() {
        return hasText && text != null && !text.isEmpty();
    }
}
