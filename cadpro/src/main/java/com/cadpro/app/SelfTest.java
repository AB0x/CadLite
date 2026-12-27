package com.cadpro.app;

import android.app.AlertDialog;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;

import com.cadlite.viewer.core.EditDoc;

import java.io.File;
import java.io.FileWriter;
import java.util.ArrayList;
import java.util.List;

/** Debug builds only: drives the editor with real touch events and dialog buttons, and logs results to files/bench.txt. */
final class SelfTest {
    private final MainActivity a;
    private final Handler h = new Handler(Looper.getMainLooper());
    private final List<Runnable> steps = new ArrayList<>();
    private final List<Integer> waits = new ArrayList<>();
    private int phase, fails, expected;
    private long at;
    private double cx, cy; // a clear area to draw in
    private int n0;

    SelfTest(MainActivity a) { this.a = a; new File(a.getFilesDir(), "bench.txt").delete(); }

    void log(String s) {
        android.util.Log.i("CADPRO", s);
        try (FileWriter w = new FileWriter(new File(a.getFilesDir(), "bench.txt"), true)) { w.write(s + "\n"); } catch (Exception ignored) {}
    }

    private void check(String what, boolean ok) { if (!ok) fails++; log((ok ? "ok   " : "FAIL ") + what); }
    private void step(int wait, Runnable r) { steps.add(r); waits.add(wait); }
    private void shot(String n) { step(300, () -> log("SHOT_" + n)); step(3500, () -> {}); }

    private void next() {
        if (steps.isEmpty()) return;
        Runnable r = steps.remove(0);
        int w = waits.remove(0);
        try { r.run(); } catch (Throwable t) {
            java.io.StringWriter sw = new java.io.StringWriter();
            t.printStackTrace(new java.io.PrintWriter(sw));
            check("exception " + sw.toString().replace('\n', ' '), false);
        }
        h.postDelayed(this::next, w);
    }

    // ------------------------------------------------------------------ input
    private void ev(int act, long down, float x, float y) {
        MotionEvent e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), act, x, y, 0);
        a.view.dispatchTouchEvent(e);
        e.recycle();
    }

    private void tapAt(float x, float y) { long d = SystemClock.uptimeMillis(); ev(MotionEvent.ACTION_DOWN, d, x, y); ev(MotionEvent.ACTION_UP, d, x, y); }
    private void tap(double x, double y) { step(450, () -> { float[] s = a.view.screen(x, y); tapAt(s[0], s[1]); }); }

    /** Long press at 1, then drag to 2 and release. */
    private void hold(float[] p, float[] q, String shot) {
        long[] d = new long[1];
        step(900, () -> { d[0] = SystemClock.uptimeMillis(); ev(MotionEvent.ACTION_DOWN, d[0], p[0], p[1]); });
        for (int i = 1; i <= 6; i++) { float t = i / 6f; step(30, () -> ev(MotionEvent.ACTION_MOVE, d[0], p[0] + (q[0] - p[0]) * t, p[1] + (q[1] - p[1]) * t)); }
        if (shot != null) shot(shot);
        step(300, () -> ev(MotionEvent.ACTION_UP, d[0], q[0], q[1]));
    }

    private static void fields(View v, List<EditText> out) {
        if (v instanceof EditText) out.add((EditText) v);
        if (v instanceof ViewGroup) for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) fields(((ViewGroup) v).getChildAt(i), out);
    }

    private void dialog(int button, String... values) {
        AlertDialog d = a.lastDialog;
        if (d == null || !d.isShowing()) { check("dialog is open", false); return; }
        List<EditText> f = new ArrayList<>();
        fields(d.getWindow().getDecorView(), f);
        for (int i = 0; i < values.length && i < f.size(); i++) if (values[i] != null) f.get(i).setText(values[i]);
        d.getButton(button).performClick();
    }

    private void type(String s) { step(100, () -> { String e = a.view.type(s); check("type " + s, e == null); }); }
    private void mode(EditView.Mode m) { step(150, () -> a.startMode(m)); }
    private void count(String what, int delta) { step(50, () -> { expected += delta; int c = a.view.doc().count(); check(what + " count " + c + " expected " + expected, c == expected); }); }
    private void sel(String what, int n) { step(50, () -> check(what + " selected " + a.view.selection.size(), a.view.selection.size() == n)); }
    private double[] box() { return a.view.doc().bounds(a.view.selection); }
    private static boolean near(double p, double q) { return Math.abs(p - q) < 1e-6; }

    // ------------------------------------------------------------------ script
    void start() {
        EditDoc d = a.view.doc();
        if (phase == 1) { reopened(d, false); return; }
        if (phase == 2) { reopened(d, true); return; }
        expected = n0 = d.count();
        log("LOADED objects=" + n0);
        cx = d.base.maxX + 2; cy = d.base.minY;
        a.view.ortho = false; a.view.snapOn = true;
        if (n0 > 2000) heavy(d); else script(d);
        h.postDelayed(this::next, 1500);
    }

    private void heavy(EditDoc d) {
        shot("open");
        step(1500, () -> { at = SystemClock.uptimeMillis(); a.view.select(d.all()); log("select all " + a.view.selection.size() + " objects ms=" + (SystemClock.uptimeMillis() - at)); });
        shot("all");
        step(1500, () -> { at = SystemClock.uptimeMillis(); a.erase(); log("erase all ms=" + (SystemClock.uptimeMillis() - at)); check("all erased", d.count() == 0); });
        step(1500, () -> { at = SystemClock.uptimeMillis(); a.undo(); log("undo ms=" + (SystemClock.uptimeMillis() - at)); check("undo restores", d.count() == n0); });
        step(500, () -> { a.view.select(d.all().subList(0, 1)); at = SystemClock.uptimeMillis(); a.similar(); log("similar ms=" + (SystemClock.uptimeMillis() - at)); });
        step(1500, () -> { a.view.selection.clear(); a.view.selection.add(d.all().get(0)); a.view.setMode(EditView.Mode.MOVE); a.view.point(new double[]{0, 0}); at = SystemClock.uptimeMillis(); a.view.point(new double[]{1, 0}); log("move one ms=" + (SystemClock.uptimeMillis() - at)); });
        shot("final");
        step(0, () -> { log("fails=" + fails); log("DONE"); });
    }

    private void script(EditDoc d) {
        shot("open");
        // show the drawing plus an empty area to its right
        step(600, () -> { d.base.maxX += 14; a.view.fit(); });
        // select by tapping, tap again to deselect
        tap(5 + 1.2, 1); sel("tap circle", 1);
        step(50, () -> check("it is a circle: " + d.describe(a.view.selection.iterator().next()), d.describe(a.view.selection.iterator().next()).equals("Circle")));
        tap(5 + 1.2, 1); sel("tap again", 0);
        // draw; snap is off so that each point lands where it is tapped
        step(50, () -> a.view.snapOn = false);
        mode(EditView.Mode.LINE);
        tap2(1, 1); tap2(4, 1); tap2(4, 3); type("-3,0"); type("2<90"); type("#" + (500000 + 30) + "," + (2700000 + 3));
        count("line chain", 5);
        step(100, () -> a.view.finish(false));
        // with snap on, a second tap near the start point must not make a zero-length line
        step(50, () -> a.view.snapOn = true);
        mode(EditView.Mode.LINE); tap2(1, 1); tap2(1.2, 0.8);
        step(50, () -> check("snap to start point", a.view.pts.size() == 1));
        step(50, () -> { a.view.finish(false); a.view.snapOn = false; }); count("no zero-length line", 0);
        mode(EditView.Mode.POLYLINE);
        tap2(6, 1); tap2(9, 1); tap2(9, 3); tap2(7, 4);
        step(100, () -> a.undo());
        shot("polyline");
        step(100, () -> { check("polyline undo point", a.view.pts.size() == 3); a.view.finish(true); });
        count("polyline", 1);
        mode(EditView.Mode.RECT); tap2(1, 6); type("3,2"); count("rectangle", 1);
        mode(EditView.Mode.CIRCLE);
        step(50, () -> a.setColor(1));
        tap2(7, 7); type("1.5"); count("circle", 1);
        step(50, () -> { a.view.setMode(EditView.Mode.SELECT); a.view.select(java.util.Collections.singletonList(last())); check("circle r", near(box()[2] - box()[0], 3)); a.view.select(new ArrayList<>()); a.setColor(256); });
        // Arabic text through the dialog
        mode(EditView.Mode.TEXT); tap2(1, 10); step(700, () -> {}); shot("textdialog");
        step(300, () -> dialog(AlertDialog.BUTTON_POSITIVE, "لوحة توزيع DB-1", "0.6", "0")); count("arabic text", 1);
        // edit it
        step(300, () -> { a.view.select(java.util.Collections.singletonList(last())); a.askEditText(last()); });
        step(600, () -> {}); shot("editdialog");
        step(300, () -> { dialog(AlertDialog.BUTTON_POSITIVE, "غرفة الكهرباء رقم 2", "0.8"); });
        step(100, () -> { int id = a.view.selection.iterator().next(); check("edited text: " + d.texts(id).get(0).value, d.texts(id).get(0).value.equals("غرفة الكهرباء رقم 2")); check("height", near(d.heightOf(id), 0.8)); });
        count("edit text", 0);
        // window selection by long press and drag, over the rectangle only
        step(100, () -> a.view.select(new ArrayList<>()));
        step(0, () -> {
            float[] p = a.view.screen(cx + 0.5, cy + 8.6), q = a.view.screen(cx + 4.6, cy + 5.5);
            List<Runnable> s = new ArrayList<>(steps); List<Integer> w = new ArrayList<>(waits);
            steps.clear(); waits.clear();
            hold(p, q, "window");
            steps.addAll(s); waits.addAll(w);
        });
        sel("window", 1);
        // move with typed offset, copy twice, rotate, mirror
        double[][] b = new double[1][];
        step(50, () -> b[0] = box());
        mode(EditView.Mode.MOVE); tap2(1, 6); type("0.5,0.25");
        step(50, () -> check("move", near(box()[0] - b[0][0], 0.5) && near(box()[1] - b[0][1], 0.25)));
        mode(EditView.Mode.COPY); type("0,0"); type("0,3"); type("0,6");
        shot("copy");
        step(100, () -> a.view.finish(false)); count("copies", 2);
        step(50, () -> b[0] = box());
        mode(EditView.Mode.ROTATE); step(50, () -> a.view.point(new double[]{b[0][0], b[0][1]})); shot("rotate"); step(100, () -> a.view.rotateBy(90));
        step(50, () -> check("rotate 90", near(box()[2], b[0][0]) && near(box()[3] - box()[1], b[0][2] - b[0][0]))); count("rotate", 0);
        mode(EditView.Mode.MIRROR);
        step(50, () -> { a.view.point(new double[]{b[0][0], 0}); a.view.point(new double[]{b[0][0], 1}); });
        step(600, () -> {}); shot("mirrordialog");
        step(200, () -> dialog(AlertDialog.BUTTON_POSITIVE)); count("mirror keep", 1);
        step(50, () -> check("mirrored box", near(box()[0], b[0][0])));
        // crosshair move with live preview
        step(100, () -> a.startMode(EditView.Mode.MOVE));
        step(50, () -> { a.view.point(new double[]{b[0][0], b[0][1]}); float[] c = a.view.screen(cx + 7, cy + 13); c[1] += 64 * a.getResources().getDisplayMetrics().density;
            List<Runnable> s = new ArrayList<>(steps); List<Integer> w = new ArrayList<>(waits); steps.clear(); waits.clear();
            hold(new float[]{c[0] - 150, c[1] + 60}, c, "crosshair"); steps.addAll(s); waits.addAll(w); });
        step(100, () -> check("crosshair move ends tool", a.view.mode() == EditView.Mode.SELECT));
        // colour, block, explode, similar
        step(100, () -> { a.setColor(3); int id = a.view.selection.iterator().next(); check("colour", d.colorOf(id) == 3); });
        step(100, () -> { List<Integer> all = d.all(); a.view.select(all.subList(all.size() - 3, all.size())); });
        mode(EditView.Mode.BLOCK); step(50, () -> a.view.point(new double[]{cx, cy})); step(600, () -> {}); shot("blockdialog");
        step(200, () -> dialog(AlertDialog.BUTTON_POSITIVE, "رمز-1")); count("block", -2);
        step(50, () -> check("block name " + d.describe(last()), d.describe(last()).contains("رمز-1")));
        step(100, () -> a.explode()); count("explode", 2); sel("explode", 3);
        step(100, () -> { a.undo(); expected -= 2; check("undo explode", d.count() == expected); });
        step(100, () -> { int id = -1; for (int i : d.all()) if (d.describe(i).equals("Block \"SYM\"")) { id = i; break; } a.view.select(java.util.Collections.singletonList(id)); a.similar(); });
        step(50, () -> check("similar " + a.view.selection.size(), a.view.selection.size() > 3)); shot("similar");
        step(300, () -> a.erase()); step(100, () -> expected = d.count());
        // Exit: out of a command and nothing selected, from the real button
        step(100, () -> { a.view.select(d.all().subList(0, 2)); a.startMode(EditView.Mode.MOVE); a.view.point(new double[]{0, 0}); });
        shot("beforeexit");
        step(200, () -> { a.exitTool.performClick(); check("exit leaves the command", a.view.mode() == EditView.Mode.SELECT && a.view.pts.isEmpty()); check("exit deselects", a.view.selection.isEmpty()); });
        count("exit changes nothing", 0);
        step(100, () -> { a.startMode(EditView.Mode.POLYLINE); a.view.point(new double[]{cx, cy}); a.view.point(new double[]{cx + 1, cy}); a.exitTool.performClick(); check("exit ends polyline", a.view.mode() == EditView.Mode.SELECT); });
        count("exit keeps polyline", 1);
        step(100, () -> { a.undo(); expected--; });
        // Purge from the real button
        step(50, () -> { a.view.snapOn = true; d.addLine(cx, cy, cx, cy); a.view.edited(null); });
        count("zero-length line", 1);
        step(3000, () -> a.purgeTool.performClick());
        shot("purgedialog");
        step(300, () -> dialog(AlertDialog.BUTTON_POSITIVE));
        step(100, () -> { int k = 0; for (int i = 0; i < d.layers().size(); i++) if (d.layerPurged(i)) k++; log("purged layers " + k); check("purge hides unused layers", k > 0); check("purge removes only the empty line", d.count() == --expected); });
        step(3000, () -> { a.lastDialog = null; a.purgeTool.performClick(); });
        step(100, () -> check("second purge finds nothing", a.lastDialog == null));
        shot("edited");
        // undo everything, redo everything
        step(300, () -> { int k = 0; while (d.canUndo()) { a.undo(); k++; } check("undo all (" + k + ") count " + d.count(), d.count() == n0 && !d.dirty()); while (d.canRedo()) a.redo(); check("redo all", d.count() == expected && d.dirty()); });
        step(300, () -> { log("fails=" + fails); phase = 1; a.write(Uri.fromFile(new File(a.getFilesDir(), "saved.dxf")), false); });
    }

    private void tap2(double dx, double dy) { step(0, () -> {}); step(450, () -> { float[] s = a.view.screen(cx + dx, cy + dy); tapAt(s[0], s[1]); }); }
    private int last() { List<Integer> l = a.view.doc().all(); return java.util.Collections.max(l); }

    void saved(boolean dwg, long size) {
        log("SAVED " + (dwg ? "DWG" : "DXF") + " bytes=" + size);
        h.postDelayed(() -> { check("clean after save", !a.view.doc().dirty()); a.load(Uri.fromFile(new File(a.getFilesDir(), dwg ? "saved.dwg" : "saved.dxf"))); }, 500);
    }

    private void reopened(EditDoc d, boolean dwg) {
        String t = "";
        for (int i : d.all()) for (EditDoc.TextRef r : d.texts(i)) if (r.value.contains("غرفة الكهرباء رقم 2")) t = r.value;
        check("reopened " + (dwg ? "DWG" : "DXF") + " count " + d.count() + " expected " + expected, dwg || d.count() == expected);
        check("Arabic text survived", !t.isEmpty());
        log("layers " + d.layers());
        check("purged layers are not in the file", !d.layers().contains("UNUSED1") && !d.layers().contains("UNUSED2") && d.layers().contains("L1"));
        steps.clear(); waits.clear();
        shot(dwg ? "dwg" : "dxf");
        if (!dwg) step(300, () -> { phase = 2; a.write(Uri.fromFile(new File(a.getFilesDir(), "saved.dwg")), true); });
        else step(0, () -> { log("fails=" + fails); log("DONE"); });
        h.postDelayed(this::next, 1500);
    }
}
