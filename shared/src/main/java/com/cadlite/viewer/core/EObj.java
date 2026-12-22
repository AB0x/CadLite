package com.cadlite.viewer.core;

/** One editable model-space object: the raw DXF entity plus its followers (VERTEX/ATTRIB/SEQEND). */
public final class EObj {
    public int id;
    /** Draw order; a modified copy keeps the order of the object it replaces. */
    long order;
    DxfParser.Ent head;
    DxfParser.Ent[] kids;
    public int layer;
    public boolean alive, paper;
    /** Bounding box relative to the drawing origin (x1 < x0 when nothing is drawn). */
    public float x0, y0, x1, y1;

    public String type() { return head.type; }
}
