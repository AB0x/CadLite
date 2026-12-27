package com.cadpro.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.cadlite.viewer.DwgConverter;
import com.cadlite.viewer.core.Aci;
import com.cadlite.viewer.core.Drawing;
import com.cadlite.viewer.core.DxfDowngrade;
import com.cadlite.viewer.core.EditDoc;
import com.cadlite.viewer.core.Mat;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** CadPro: opens, edits and saves DXF and DWG drawings. */
public class MainActivity extends Activity implements EditView.Host {

    private static final int REQ_OPEN = 1, REQ_SAVE = 2;
    private static final int M_UNDO = 1, M_REDO = 2, M_SAVE = 3, M_SAVE_DXF = 4, M_SAVE_DWG = 5, M_OPEN = 6, M_NEW = 7, M_FIT = 8,
            M_LAYERS = 9, M_ORTHO = 10, M_SNAP = 11, M_BG = 12, M_INFO = 13, M_ABOUT = 14, M_ALL = 15, M_PURGE = 16;
    private static final String GITHUB = "https://github.com/AB0x/CadLite";
    private static final int BAR = 0xFF20262B, ACCENT = 0xFFFFB74D;

    FrameLayout root;
    EditView view;
    /** Short messages, shown at the top of the drawing so they never cover the tools. */
    private TextView toast;
    private final Runnable hideToast = () -> toast.setVisibility(View.GONE);
    private TextView status, promptText, selInfo;
    private LinearLayout promptBar, promptButtons;
    private final List<View> selTools = new ArrayList<>();
    private final Map<EditView.Mode, View> modeButtons = new EnumMap<>(EditView.Mode.class);
    private View colorSwatch;
    View exitTool, purgeTool;
    private float dp;
    private boolean busy;

    private String fileName = "Drawing", fileFormat = "DXF";
    private long fileSize = -1;
    /** Where the last save went; Save writes there again. */
    private Uri savedTo;
    private boolean savedDwg, savingDwg;
    private Runnable afterSave;
    private DwgConverter converter;
    SelfTest test;
    private boolean editOnOpen;
    AlertDialog lastDialog;
    /** Saving the safety copy in the background; whenIdle runs after it. */
    private boolean recovering;
    private Runnable whenIdle;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        dp = getResources().getDisplayMetrics().density;
        getWindow().setNavigationBarColor(BAR);
        root = new FrameLayout(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        FrameLayout canvas = new FrameLayout(this);
        view = new EditView(this, this);
        canvas.addView(view);
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0xCC000000);
        status.setPadding(px(20), px(12), px(20), px(12));
        canvas.addView(status, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        toast = new TextView(this);
        toast.setTextColor(Color.WHITE);
        GradientDrawable tb = new GradientDrawable();
        tb.setColor(0xE637474F);
        tb.setCornerRadius(px(18));
        toast.setBackground(tb);
        toast.setPadding(px(16), px(8), px(16), px(8));
        toast.setVisibility(View.GONE);
        FrameLayout.LayoutParams tl = new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        tl.setMargins(px(12), px(10), px(12), 0);
        canvas.addView(toast, tl);
        col.addView(canvas, new LinearLayout.LayoutParams(-1, 0, 1));
        buildPrompt(col);
        buildTools(col);
        root.addView(col);
        setContentView(root);
        setTitle("CadPro");
        view.setDark(prefs().getBoolean("dark", true));
        view.ortho = prefs().getBoolean("ortho", false);
        view.snapOn = prefs().getBoolean("snap", true);

        Intent i = getIntent();
        boolean debug = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        if (debug && i != null && i.hasExtra("selftest")) {
            test = new SelfTest(this);
            load(Uri.fromFile(new File(getFilesDir(), i.getStringExtra("selftest"))));
        } else if (debug && i != null && i.hasExtra("edit")) {
            editOnOpen = true; // test of the safety copy: open, add a line, then the script leaves the app
            load(Uri.fromFile(new File(getFilesDir(), i.getStringExtra("edit"))));
        } else {
            Uri u = i != null && Intent.ACTION_VIEW.equals(i.getAction()) && b == null ? i.getData() : null;
            if (recovery().exists()) askRecover(u); else if (u != null) load(u); else welcome();
        }
    }

    private SharedPreferences prefs() { return getPreferences(MODE_PRIVATE); }
    private int px(float d) { return (int) (d * dp + 0.5f); }

    // ------------------------------------------------------------------ bars
    private void buildPrompt(LinearLayout col) {
        promptBar = new LinearLayout(this);
        promptBar.setOrientation(LinearLayout.VERTICAL);
        promptBar.setBackgroundColor(0xFF2B3339);
        promptBar.setPadding(px(12), px(6), px(6), px(6));
        promptText = new TextView(this);
        promptText.setTextColor(ACCENT);
        promptText.setTextSize(14);
        promptBar.addView(promptText);
        HorizontalScrollView sc = new HorizontalScrollView(this);
        sc.setHorizontalScrollBarEnabled(false);
        promptButtons = new LinearLayout(this);
        sc.addView(promptButtons);
        promptBar.addView(sc);
        promptBar.setVisibility(View.GONE);
        col.addView(promptBar);
        selInfo = new TextView(this);
        selInfo.setTextColor(0xFFB0BEC5);
        selInfo.setBackgroundColor(BAR);
        selInfo.setTextSize(13);
        selInfo.setPadding(px(12), px(5), px(12), px(2));
        selInfo.setSingleLine();
        col.addView(selInfo, new LinearLayout.LayoutParams(-1, -2));
    }

    private void promptButton(String t, Runnable r) {
        Button b = new Button(this, null, android.R.attr.borderlessButtonStyle);
        b.setText(t);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setMinWidth(px(56)); b.setMinimumWidth(px(56));
        b.setPadding(px(12), 0, px(12), 0);
        b.setOnClickListener(v -> { if (!busy) r.run(); });
        promptButtons.addView(b, new LinearLayout.LayoutParams(-2, px(44)));
    }

    /** A scrolling row of tools; those added to pinned stay in place at its start. */
    private LinearLayout row(LinearLayout col, LinearLayout pinned) {
        HorizontalScrollView s = new HorizontalScrollView(this);
        s.setHorizontalScrollBarEnabled(false);
        s.setBackgroundColor(BAR);
        s.setFillViewport(true);
        LinearLayout l = new LinearLayout(this);
        l.setPadding(px(4), 0, px(4), 0);
        s.addView(l);
        if (pinned == null) col.addView(s, new LinearLayout.LayoutParams(-1, -2));
        else {
            LinearLayout h = new LinearLayout(this);
            h.setBackgroundColor(BAR);
            h.addView(pinned);
            h.addView(s, new LinearLayout.LayoutParams(0, -2, 1));
            col.addView(h, new LinearLayout.LayoutParams(-1, -2));
        }
        return l;
    }

    private View tool(LinearLayout row, int icon, String label, Runnable r) {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setGravity(Gravity.CENTER);
        b.setMinimumWidth(px(60));
        b.setPadding(px(4), px(6), px(4), px(6));
        ImageView i = new ImageView(this);
        i.setImageResource(icon);
        b.addView(i, new LinearLayout.LayoutParams(px(24), px(24)));
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextColor(0xFFECEFF1);
        t.setTextSize(11);
        t.setSingleLine();
        b.addView(t, new LinearLayout.LayoutParams(-2, -2));
        b.setContentDescription(label);
        b.setBackgroundResource(ripple());
        b.setOnClickListener(v -> { if (!busy && view.doc() != null) r.run(); });
        row.addView(b);
        return b;
    }

    private int ripple() {
        android.util.TypedValue v = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, v, true);
        return v.resourceId;
    }

    private void modeTool(LinearLayout row, int icon, String label, EditView.Mode m) {
        View b = tool(row, icon, label, () -> startMode(m));
        modeButtons.put(m, b);
        if (view.needsSelection(m)) selTools.add(b);
    }

    private void selTool(LinearLayout row, int icon, String label, Runnable r) {
        selTools.add(tool(row, icon, label, () -> {
            if (view.selection.isEmpty()) { selectFirst(); return; }
            if (view.mode() != EditView.Mode.SELECT) view.setMode(EditView.Mode.SELECT);
            r.run();
        }));
    }

    private void buildTools(LinearLayout col) {
        LinearLayout first = new LinearLayout(this);
        first.setPadding(px(4), 0, 0, 0);
        exitTool = tool(first, R.drawable.ic_exit, "Exit", this::exit);
        LinearLayout a = row(col, first);
        modeTool(a, R.drawable.ic_move, "Move", EditView.Mode.MOVE);
        modeTool(a, R.drawable.ic_copy, "Copy", EditView.Mode.COPY);
        selTool(a, R.drawable.ic_erase, "Erase", this::erase);
        modeTool(a, R.drawable.ic_rotate, "Rotate", EditView.Mode.ROTATE);
        modeTool(a, R.drawable.ic_mirror, "Mirror", EditView.Mode.MIRROR);
        selTool(a, R.drawable.ic_similar, "Similar", this::similar);
        selTool(a, R.drawable.ic_explode, "Explode", this::explode);
        modeTool(a, R.drawable.ic_block, "Block", EditView.Mode.BLOCK);
        purgeTool = tool(a, R.drawable.ic_purge, "Purge", this::purge);

        LinearLayout d = row(col, null);
        modeTool(d, R.drawable.ic_window, "Window", EditView.Mode.WINDOW);
        modeTool(d, R.drawable.ic_line, "Line", EditView.Mode.LINE);
        modeTool(d, R.drawable.ic_polyline, "Polyline", EditView.Mode.POLYLINE);
        modeTool(d, R.drawable.ic_rect, "Rectangle", EditView.Mode.RECT);
        modeTool(d, R.drawable.ic_circle, "Circle", EditView.Mode.CIRCLE);
        modeTool(d, R.drawable.ic_text, "Text", EditView.Mode.TEXT);
        modeButtons.put(EditView.Mode.EDIT_TEXT, tool(d, R.drawable.ic_edit, "Edit text", this::editText));
        colorSwatch = tool(d, R.drawable.ic_color, "Colour", this::pickColor);
        tool(d, R.drawable.ic_layer, "Layer", this::pickLayer);
        modeTool(d, R.drawable.ic_ruler, "Measure", EditView.Mode.MEASURE);
    }

    private void selectFirst() { message("Tap the objects first, or use Window"); }

    void startMode(EditView.Mode m) {
        if (view.needsSelection(m) && view.selection.isEmpty()) { selectFirst(); return; }
        if (view.mode() == m) { view.finish(false); return; } // tapping the active tool again ends it
        if (view.mode() == EditView.Mode.POLYLINE) view.finish(false); // keep what was drawn
        view.setMode(m);
    }

    // ------------------------------------------------------------------ EditView.Host
    @Override public void selectionChanged() {
        EditDoc d = view.doc();
        int n = view.selection.size();
        for (View v : selTools) v.setAlpha(n > 0 ? 1f : 0.38f);
        if (d == null) selInfo.setText("");
        else if (n == 0) selInfo.setText("Tap to select  ·  hold and drag for a window  ·  layer " + d.curLayer);
        else if (n == 1) { int id = view.selection.iterator().next(); selInfo.setText(d.describe(id) + "  ·  layer " + d.layers().get(d.get(id).layer)); }
        else selInfo.setText(n + " objects selected");
    }

    @Override public void modeChanged() {
        EditView.Mode m = view.mode();
        for (Map.Entry<EditView.Mode, View> e : modeButtons.entrySet()) {
            if (e.getKey() == m) e.getValue().setBackgroundColor(0xFF455A64); else e.getValue().setBackgroundResource(ripple());
        }
        promptButtons.removeAllViews();
        if (m == EditView.Mode.SELECT) return;
        int n = view.pts.size();
        if (m == EditView.Mode.ROTATE && n > 0) {
            promptButton("90°", () -> view.rotateBy(90));
            promptButton("−90°", () -> view.rotateBy(-90));
            promptButton("180°", () -> view.rotateBy(180));
        }
        if (m == EditView.Mode.POLYLINE && n > 2) promptButton("Close", () -> view.finish(true));
        if (m == EditView.Mode.POLYLINE || m == EditView.Mode.LINE || m == EditView.Mode.COPY || m == EditView.Mode.MEASURE) promptButton("Done", () -> view.finish(false));
        if (m != EditView.Mode.WINDOW && m != EditView.Mode.EDIT_TEXT) promptButton("Type…", this::typeValue);
        promptButton("Cancel", () -> view.setMode(EditView.Mode.SELECT));
    }

    @Override public void docChanged() { invalidateOptionsMenu(); }

    @Override public void prompt(String t) {
        promptBar.setVisibility(t == null ? View.GONE : View.VISIBLE);
        selInfo.setVisibility(t == null ? View.VISIBLE : View.GONE);
        promptText.setText(t);
        modeChanged();
    }

    @Override public void message(String t) {
        if (test != null) test.log("MESSAGE " + t);
        toast.setText(t);
        toast.setVisibility(View.VISIBLE);
        toast.removeCallbacks(hideToast);
        toast.postDelayed(hideToast, 2500);
    }

    private void typeValue() {
        EditText e = field(view.typeHint(), "");
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Type a value").setView(wrap(e))
                .setPositiveButton("OK", null).setNegativeButton("Cancel", null).create();
        d.setOnShowListener(x -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String err = view.type(e.getText().toString());
            if (err == null) d.dismiss(); else e.setError(err);
        }));
        keyboard(d);
        lastDialog = d;
        d.show();
    }

    // ------------------------------------------------------------------ dialogs helpers
    private EditText field(String hint, String v) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(v);
        e.setSelection(e.length());
        return e;
    }

    private View wrap(View... vs) {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(px(20), px(8), px(20), 0);
        for (View v : vs) l.addView(v, new LinearLayout.LayoutParams(-1, -2));
        ScrollView s = new ScrollView(this);
        s.addView(l);
        return s;
    }

    private TextView caption(String t) { TextView v = new TextView(this); v.setText(t); v.setTextSize(12); v.setPadding(px(4), px(8), 0, 0); return v; }

    private static void keyboard(AlertDialog d) { if (d.getWindow() != null) d.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE); }

    private static double num(EditText e, double def) {
        try { return Double.parseDouble(e.getText().toString().trim()); } catch (NumberFormatException x) { return def; }
    }

    private static String fmt(double v) {
        String s = String.format(Locale.US, "%.4f", v);
        return s.contains(".") ? s.replaceAll("0+$", "").replaceAll("\\.$", "") : s;
    }

    private EditText number(double v) {
        EditText e = field("", fmt(v));
        e.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_FLAG_DECIMAL | InputType.TYPE_NUMBER_FLAG_SIGNED);
        return e;
    }

    // ------------------------------------------------------------------ text
    private EditText textBox(String v) {
        EditText e = field("Text (Arabic or English)", v);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        e.setMinLines(2);
        e.setGravity(Gravity.TOP | Gravity.START);
        e.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        return e;
    }

    @Override public void askText(double x, double y) {
        EditDoc doc = view.doc();
        EditText t = textBox(""), h = number(doc.textHeight), r = number(0);
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Add text")
                .setView(wrap(t, caption("Height"), h, caption("Rotation (degrees)"), r))
                .setPositiveButton("Add", (q, w) -> {
                    String s = t.getText().toString().replaceAll("\\s+$", "");
                    double hh = num(h, 0);
                    if (s.trim().isEmpty()) return;
                    if (!(hh > 0)) { message("The height must be more than 0"); return; }
                    doc.addText(x, y, s, hh, num(r, 0));
                    view.edited(null);
                    view.setMode(EditView.Mode.SELECT);
                }).setNegativeButton("Cancel", null).create();
        keyboard(d);
        lastDialog = d;
        d.show();
        t.requestFocus();
    }

    private void editText() {
        EditDoc doc = view.doc();
        for (int id : view.selection) if (!doc.texts(id).isEmpty()) {
            if (view.mode() != EditView.Mode.SELECT) view.setMode(EditView.Mode.SELECT);
            askEditText(id);
            return;
        }
        startMode(EditView.Mode.EDIT_TEXT);
    }

    @Override public void askEditText(int id) {
        EditDoc doc = view.doc();
        List<EditDoc.TextRef> refs = doc.texts(id);
        double h0 = doc.heightOf(id);
        List<View> vs = new ArrayList<>();
        List<EditText> es = new ArrayList<>();
        for (EditDoc.TextRef r : refs) {
            if (refs.size() > 1 || !"Text".equals(r.label)) vs.add(caption(r.label));
            EditText e = textBox(r.value);
            if (refs.size() > 1) e.setMinLines(1);
            es.add(e);
            vs.add(e);
        }
        EditText h = number(h0);
        if (h0 > 0) { vs.add(caption("Height")); vs.add(h); }
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Edit text").setView(wrap(vs.toArray(new View[0])))
                .setPositiveButton("OK", (q, w) -> {
                    for (int i = 0; i < es.size(); i++) refs.get(i).value = es.get(i).getText().toString();
                    double nh = num(h, h0);
                    // compare what was shown, so an untouched height keeps its exact value
                    int n = doc.setTexts(id, refs, h0 > 0 && nh > 0 && !fmt(nh).equals(fmt(h0)) ? nh : 0);
                    view.edited(Collections.singletonList(n));
                }).setNegativeButton("Cancel", null).create();
        keyboard(d);
        lastDialog = d;
        d.show();
    }

    // ------------------------------------------------------------------ commands
    /** Leaves any command and clears the selection. A polyline being drawn keeps the points placed so far. */
    void exit() {
        if (view.mode() != EditView.Mode.SELECT) view.finish(false);
        view.select(new ArrayList<>());
    }

    /** Looks for unused definitions, shows them and removes them after confirmation. */
    void purge() {
        exit();
        busy(true);
        status("Looking for unused items…");
        EditDoc doc = view.doc();
        new Thread(() -> {
            try {
                EditDoc.Purge u = doc.findUnused(new File(getCacheDir(), "purge"));
                runOnUiThread(() -> { busy(false); status(null); askPurge(doc, u); });
            } catch (Throwable t) { fail(oom(t, "Purge failed: ")); }
        }, "purge").start();
    }

    private static void line(StringBuilder b, int n, String what) { if (n > 0) b.append(String.format(Locale.US, "%,d", n)).append("  ").append(what).append('\n'); }

    private static String size(long n) { return n < 1048576 ? String.format(Locale.US, "%.0f KB", n / 1024.0) : String.format(Locale.US, "%.1f MB", n / 1048576.0); }

    private void askPurge(EditDoc doc, EditDoc.Purge u) {
        if (isFinishing() || view.doc() != doc) return;
        if (u.none()) { message("Nothing to purge: everything is in use"); return; }
        StringBuilder b = new StringBuilder();
        line(b, u.blocks, "unused blocks");
        line(b, u.layers, "unused layers");
        line(b, u.lineTypes, "unused line types");
        line(b, u.textStyles, "unused text styles");
        line(b, u.dimStyles, "unused dimension styles");
        line(b, u.appNames, "unused application names");
        line(b, u.empty, "empty texts and zero-length lines");
        b.append("\nSize as DXF: ").append(size(u.before)).append(" → ").append(size(u.after));
        lastDialog = new AlertDialog.Builder(this).setTitle("Purge").setMessage(b)
                .setPositiveButton("Purge", (d, w) -> {
                    doc.purge(u);
                    view.edited(new ArrayList<>());
                    message("Purged. Save to get the lighter file.");
                }).setNegativeButton("Cancel", null).show();
    }

    void erase() {
        int n = view.selection.size();
        view.doc().erase(new ArrayList<>(view.selection));
        view.edited(new ArrayList<>());
        message(n + (n == 1 ? " object erased" : " objects erased"));
    }

    void similar() {
        int before = view.selection.size();
        view.select(view.doc().similar(view.selection));
        message(view.selection.size() + " similar objects selected" + (view.selection.size() == before ? " (no others found)" : ""));
    }

    void explode() {
        List<Integer> sel = new ArrayList<>(view.selection), r = view.doc().explode(sel);
        for (int i : sel) if (view.doc().isAlive(i)) r.add(i);
        view.edited(r);
    }

    @Override public void askMirrorKeep(Mat m) {
        lastDialog = new AlertDialog.Builder(this).setTitle("Mirror").setMessage("Keep the original objects?")
                .setPositiveButton("Keep", (d, w) -> view.applyMirror(m, true))
                .setNegativeButton("Erase originals", (d, w) -> view.applyMirror(m, false))
                .setOnCancelListener(d -> view.setMode(EditView.Mode.SELECT)).show();
    }

    @Override public void askBlock(double x, double y) {
        EditDoc doc = view.doc();
        EditText e = field("Block name", doc.suggestBlockName());
        AlertDialog d = new AlertDialog.Builder(this).setTitle("Make block from " + view.selection.size() + " objects").setView(wrap(e))
                .setPositiveButton("Make block", null).setNegativeButton("Cancel", null).create();
        d.setOnShowListener(q -> d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String err = doc.blockNameError(e.getText().toString());
            if (err != null) { e.setError(err); return; }
            int id = doc.makeBlock(new ArrayList<>(view.selection), e.getText().toString(), x, y);
            d.dismiss();
            view.setMode(EditView.Mode.SELECT);
            view.edited(Collections.singletonList(id));
        }));
        lastDialog = d;
        d.show();
    }

    private void pickColor() {
        EditDoc doc = view.doc();
        boolean sel = !view.selection.isEmpty();
        int[] cs = {1, 2, 3, 4, 5, 6, 7, 8, 9, 30, 40, 50, 70, 110, 140, 150, 170, 200, 220, 240, 12, 32, 94, 252};
        GridLayout g = new GridLayout(this);
        g.setColumnCount(6);
        g.setPadding(px(16), px(12), px(16), 0);
        AlertDialog d = new AlertDialog.Builder(this).setTitle(sel ? "Colour of selected objects" : "Colour for new objects").setView(g)
                .setNeutralButton("By layer", (q, w) -> setColor(256)).setNegativeButton("Cancel", null).create();
        for (int c : cs) {
            View v = new View(this);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(doc.base.resolve(Aci.fromAci(c), 0, view.isDark()));
            bg.setCornerRadius(px(6));
            bg.setStroke(px(!sel && doc.curColor == c ? 3 : 1), !sel && doc.curColor == c ? ACCENT : 0xFF78909C);
            v.setBackground(bg);
            v.setContentDescription("Colour " + c);
            v.setOnClickListener(q -> { d.dismiss(); setColor(c); });
            GridLayout.LayoutParams lp = new GridLayout.LayoutParams();
            lp.width = lp.height = px(42);
            lp.setMargins(px(3), px(3), px(3), px(3));
            g.addView(v, lp);
        }
        d.show();
    }

    void setColor(int aci) {
        EditDoc doc = view.doc();
        if (view.selection.isEmpty()) {
            doc.curColor = aci;
            message(aci == 256 ? "New objects use their layer's colour" : "New objects use colour " + aci);
        } else view.edited(doc.setColor(new ArrayList<>(view.selection), aci));
        showColor();
    }

    private void showColor() {
        EditDoc d = view.doc();
        ImageView i = (ImageView) ((ViewGroup) colorSwatch).getChildAt(0);
        if (d == null || d.curColor == 256) i.clearColorFilter(); else i.setColorFilter(d.base.resolve(Aci.fromAci(d.curColor), 0, true));
    }

    private Integer[] layerOrder() {
        List<String> n = view.doc().layers();
        Integer[] o = new Integer[n.size()];
        int k = 0;
        for (int i = 0; i < o.length; i++) if (!view.doc().layerPurged(i)) o[k++] = i;
        o = Arrays.copyOf(o, k);
        Arrays.sort(o, (a, b) -> n.get(a).compareToIgnoreCase(n.get(b)));
        return o;
    }

    private void pickLayer() {
        EditDoc doc = view.doc();
        boolean sel = !view.selection.isEmpty();
        Integer[] o = layerOrder();
        String[] names = new String[o.length];
        int cur = -1;
        for (int i = 0; i < o.length; i++) { names[i] = doc.layers().get(o[i]); if (!sel && names[i].equalsIgnoreCase(doc.curLayer)) cur = i; }
        new AlertDialog.Builder(this).setTitle(sel ? "Move selected objects to layer" : "Layer for new objects")
                .setSingleChoiceItems(names, cur, (d, w) -> {
                    d.dismiss();
                    if (sel) view.edited(doc.setLayer(new ArrayList<>(view.selection), names[w]));
                    else { doc.curLayer = names[w]; selectionChanged(); }
                }).setNegativeButton("Cancel", null).show();
    }

    private void showLayers() {
        Drawing d = view.doc().base;
        Integer[] o = layerOrder();
        String[] names = new String[o.length];
        boolean[] on = new boolean[o.length];
        for (int i = 0; i < o.length; i++) { names[i] = d.layerNames.get(o[i]) + (view.doc().layerLocked(o[i]) ? "  (locked)" : ""); on[i] = d.layerVisible[o[i]]; }
        new AlertDialog.Builder(this).setTitle("Visible layers")
                .setMultiChoiceItems(names, on, (q, w, c) -> { d.layerVisible[o[w]] = c; view.layersChanged(); })
                .setPositiveButton("Done", null)
                .setNeutralButton("All on", (q, w) -> { Arrays.fill(d.layerVisible, true); view.layersChanged(); })
                .setNegativeButton("All off", (q, w) -> { Arrays.fill(d.layerVisible, false); view.layersChanged(); }).show();
    }

    void undo() {
        if (view.undoPoint()) return;
        if (view.doc() != null && view.doc().undo()) { view.edited(null); view.restartChain(); }
    }

    void redo() { if (view.doc() != null && view.doc().redo()) { view.edited(null); view.restartChain(); } }

    // ------------------------------------------------------------------ menu
    @Override public boolean onCreateOptionsMenu(Menu m) {
        m.add(0, M_UNDO, 0, "Undo").setIcon(R.drawable.ic_undo).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        m.add(0, M_REDO, 1, "Redo").setIcon(R.drawable.ic_redo).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        m.add(0, M_SAVE, 2, "Save").setIcon(R.drawable.ic_save).setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        m.add(0, M_OPEN, 3, "Open…");
        m.add(0, M_NEW, 4, "New drawing");
        m.add(0, M_SAVE_DXF, 5, "Save as DXF…");
        m.add(0, M_SAVE_DWG, 6, "Save as DWG…");
        m.add(0, M_FIT, 7, "Zoom to fit");
        m.add(0, M_ALL, 8, "Select all");
        m.add(0, M_LAYERS, 9, "Visible layers");
        m.add(0, M_PURGE, 9, "Purge unused items…");
        m.add(0, M_SNAP, 10, "Object snap").setCheckable(true);
        m.add(0, M_ORTHO, 11, "Ortho (straight lines only)").setCheckable(true);
        m.add(0, M_BG, 12, "Light / dark background");
        m.add(0, M_INFO, 13, "File info");
        m.add(0, M_ABOUT, 14, "About");
        return true;
    }

    private static void enable(MenuItem i, boolean on) { i.setEnabled(on); if (i.getIcon() != null) i.getIcon().mutate().setAlpha(on ? 255 : 90); }

    @Override public boolean onPrepareOptionsMenu(Menu m) {
        EditDoc d = view.doc();
        boolean has = d != null && !busy;
        enable(m.findItem(M_UNDO), has && d.canUndo());
        enable(m.findItem(M_REDO), has && d.canRedo());
        enable(m.findItem(M_SAVE), has && (d.dirty() || savedTo == null));
        for (int i : new int[]{M_SAVE_DXF, M_SAVE_DWG, M_FIT, M_ALL, M_LAYERS, M_PURGE, M_INFO}) m.findItem(i).setEnabled(has);
        m.findItem(M_ORTHO).setChecked(view.ortho);
        m.findItem(M_SNAP).setChecked(view.snapOn);
        return super.onPrepareOptionsMenu(m);
    }

    @Override public boolean onOptionsItemSelected(MenuItem i) {
        if (busy) return true;
        switch (i.getItemId()) {
            case M_UNDO: undo(); return true;
            case M_REDO: redo(); return true;
            case M_SAVE: save(); return true;
            case M_SAVE_DXF: saveAs(false); return true;
            case M_SAVE_DWG: saveAs(true); return true;
            case M_OPEN: ifSaved(this::pick); return true;
            case M_NEW: ifSaved(this::askNew); return true;
            case M_FIT: view.fit(); return true;
            case M_ALL: view.select(view.doc().all()); return true;
            case M_LAYERS: showLayers(); return true;
            case M_PURGE: purge(); return true;
            case M_ORTHO: view.ortho = !view.ortho; prefs().edit().putBoolean("ortho", view.ortho).apply(); invalidateOptionsMenu(); return true;
            case M_SNAP: view.snapOn = !view.snapOn; prefs().edit().putBoolean("snap", view.snapOn).apply(); invalidateOptionsMenu(); return true;
            case M_BG: view.setDark(!view.isDark()); prefs().edit().putBoolean("dark", view.isDark()).apply(); return true;
            case M_INFO: info(); return true;
            case M_ABOUT: about(); return true;
            default: return super.onOptionsItemSelected(i);
        }
    }

    @Override public void onBackPressed() {
        if (busy) return;
        if (view.mode() != EditView.Mode.SELECT) { view.setMode(EditView.Mode.SELECT); return; }
        if (!view.selection.isEmpty()) { view.select(new ArrayList<>()); return; }
        ifSaved(() -> { recovery().delete(); finish(); });
    }

    // ------------------------------------------------------------------ opening
    private void status(String s) {
        runOnUiThread(() -> { status.setText(s); status.setVisibility(s == null ? View.GONE : View.VISIBLE); });
    }

    private void busy(boolean on) { busy = on; view.setEnabled(!on); invalidateOptionsMenu(); }

    private void welcome() {
        status(null);
        new AlertDialog.Builder(this).setTitle("CadPro").setItems(new String[]{"Open a DXF or DWG file", "New drawing"}, (d, w) -> { if (w == 0) pick(); else askNew(); })
                .setOnCancelListener(d -> status("Use the menu to open a drawing")).show();
    }

    private void askNew() {
        new AlertDialog.Builder(this).setTitle("New drawing in").setItems(new String[]{"Metres", "Millimetres"}, (d, w) -> newDrawing(w == 1))
                .setOnCancelListener(d -> { if (view.doc() == null) status("Use the menu to open a drawing"); }).show();
    }

    private void newDrawing(boolean mm) {
        begin("New drawing", -1, "DXF");
        new Thread(() -> {
            try {
                File f = source();
                copy(getAssets().open("blank.dxf"), f);
                EditDoc doc = EditDoc.open(f, null);
                float s = mm ? 1000 : 1;
                doc.base.units = mm ? 4 : 6;
                doc.units = doc.base.units;
                doc.base.minX = doc.base.minY = 0; doc.base.maxX = 10 * s; doc.base.maxY = 14 * s;
                doc.textHeight = 0.25 * s;
                opened(doc);
            } catch (Throwable t) { fail("Could not create the drawing: " + t.getMessage()); }
        }, "new").start();
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        startActivityForResult(i, REQ_OPEN);
    }

    @Override protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        if (i != null && Intent.ACTION_VIEW.equals(i.getAction()) && i.getData() != null && !busy) ifSaved(() -> load(i.getData()));
    }

    @Override protected void onActivityResult(int q, int r, Intent d) {
        super.onActivityResult(q, r, d);
        Uri u = r == RESULT_OK && d != null ? d.getData() : null;
        if (q == REQ_OPEN && u != null) load(u);
        else if (q == REQ_OPEN && view.doc() == null) status("Use the menu to open a drawing");
        if (q == REQ_SAVE) { if (u != null) write(u, savingDwg); else afterSave = null; }
    }

    /** The file the open drawing was read from; it is needed again when saving. */
    private File source() { return new File(getFilesDir(), "source.dxf"); }
    private File recovery() { return new File(getFilesDir(), "recover.dxf"); }

    private void begin(String name, long size, String fmt) {
        busy(true);
        view.setDoc(null);
        prompt(null);
        fileName = name; fileSize = size; fileFormat = fmt;
        savedTo = null;
        setTitle(name);
        status("Opening " + name + "…");
    }

    void load(Uri u) {
        if (recovering) { whenIdle = () -> load(u); return; }
        if (busy) return;
        String name = "Drawing";
        long size = -1;
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) { name = c.getString(0); if (!c.isNull(1)) size = c.getLong(1); }
        } catch (Exception ignored) {}
        if ("Drawing".equals(name) && u.getLastPathSegment() != null) name = u.getLastPathSegment();
        begin(name, size, "DXF");
        new Thread(() -> {
            try {
                String sig;
                try (InputStream in = new BufferedInputStream(getContentResolver().openInputStream(u), 1 << 16)) {
                    in.mark(64);
                    byte[] h = new byte[22];
                    int n = in.read(h);
                    in.reset();
                    sig = n > 0 ? new String(h, 0, n, "ISO-8859-1") : "";
                    if (sig.startsWith("AutoCAD Binary DXF")) { fail("Binary DXF is not supported. Save it as text DXF first."); return; }
                    copy(in, sig.startsWith("AC10") || sig.startsWith("AC2") ? dwg() : source());
                }
                if (sig.startsWith("AC10") || sig.startsWith("AC2")) { fileFormat = "DWG"; runOnUiThread(this::convert); }
                else parse();
            } catch (Throwable t) { fail(oom(t, "Cannot open the file: ")); }
        }, "open").start();
    }

    private File dwg() { return new File(getCacheDir(), "in.dwg"); }

    private void convert() {
        converter = new DwgConverter();
        converter.convert(this, root, dwg(), source(), new DwgConverter.Callback() {
            @Override public void progress(String m) { status(m); }
            @Override public void done(File f, String err) {
                converter = null;
                dwg().delete();
                if (f == null) fail(err); else new Thread(() -> parse(), "parse").start();
            }
        });
    }

    private void parse() {
        try { status("Reading drawing…"); opened(EditDoc.open(source(), this::status)); }
        catch (Throwable t) { fail(oom(t, "Cannot read the drawing: ")); }
    }

    private static String oom(Throwable t, String s) { return t instanceof OutOfMemoryError ? "This drawing is too large for this phone's memory" : s + t.getMessage(); }

    private void opened(EditDoc d) {
        runOnUiThread(() -> {
            busy(false);
            status(null);
            view.setDoc(d);
            showColor();
            if (test != null) test.start();
            if (editOnOpen) { editOnOpen = false; d.addLine(d.base.minX, d.base.minY, d.base.maxX, d.base.maxY); view.edited(null); }
        });
    }

    private void fail(String m) {
        if (test != null) test.log("FAILED " + m);
        runOnUiThread(() -> {
            busy(false);
            status(view.doc() == null ? "Use the menu to open a drawing" : null);
            new AlertDialog.Builder(this).setMessage(m).setPositiveButton("OK", null).show();
        });
    }

    static void copy(InputStream in, File f) throws IOException {
        try (InputStream i = in; OutputStream o = new FileOutputStream(f)) { pump(i, o); }
    }

    private static void pump(InputStream i, OutputStream o) throws IOException {
        byte[] b = new byte[1 << 16];
        int n;
        while ((n = i.read(b)) > 0) o.write(b, 0, n);
    }

    // ------------------------------------------------------------------ saving
    /** Runs r now if there is nothing to lose, otherwise offers to save first. */
    private void ifSaved(Runnable r) {
        if (view.doc() == null || !view.doc().dirty()) { r.run(); return; }
        new AlertDialog.Builder(this).setTitle("Save changes to " + fileName + "?")
                .setPositiveButton("Save", (d, w) -> { afterSave = r; save(); })
                .setNegativeButton("Don't save", (d, w) -> { recovery().delete(); r.run(); })
                .setNeutralButton("Cancel", null).show();
    }

    private void save() { if (savedTo != null) write(savedTo, savedDwg); else saveAs("DWG".equals(fileFormat)); }

    /** Never overwrites the opened file by itself: the first save always asks where. */
    private void saveAs(boolean dwg) {
        savingDwg = dwg;
        String b = fileName.replaceAll("(?i)\\.(dxf|dwg|dwt)$", "");
        if (savedTo == null && !"New drawing".equals(b)) b += "-edited";
        startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, b + (dwg ? ".dwg" : ".dxf")), REQ_SAVE);
    }

    void write(Uri to, boolean dwg) {
        if (recovering) { whenIdle = () -> write(to, dwg); return; }
        if (busy) return;
        if (view.mode() == EditView.Mode.POLYLINE) view.finish(false);
        busy(true);
        status("Saving…");
        EditDoc doc = view.doc();
        File out = new File(getCacheDir(), "out.dxf"), clean = new File(getCacheDir(), "clean.dxf"), res = new File(getCacheDir(), "out.dwg");
        new Thread(() -> {
            try {
                doc.save(out, dwg);
                if (!dwg) { deliver(out, to, false); return; }
                int n = DxfDowngrade.explodeMultileaders(out, clean);
                runOnUiThread(() -> {
                    converter = new DwgConverter();
                    converter.toDwg(this, root, clean, res, new DwgConverter.Callback() {
                        @Override public void progress(String m) { status(m); }
                        @Override public void done(File f, String err) {
                            converter = null;
                            if (f == null) { saveFailed(err); return; }
                            new Thread(() -> { try { deliver(f, to, true); if (n > 0) runOnUiThread(() -> message(n + " multileaders were saved as lines and text")); } catch (Throwable t) { saveFailed(t.getMessage()); } }, "save").start();
                        }
                    });
                });
            } catch (Throwable t) { saveFailed(oom(t, "")); }
        }, "save").start();
    }

    private void deliver(File f, Uri to, boolean dwg) throws IOException {
        try (InputStream i = new FileInputStream(f); OutputStream o = getContentResolver().openOutputStream(to, "wt")) {
            if (o == null) throw new IOException("the chosen location can't be written");
            pump(i, o);
        }
        long size = f.length();
        f.delete();
        runOnUiThread(() -> {
            busy(false);
            status(null);
            view.doc().markSaved();
            recovery().delete();
            savedTo = to; savedDwg = dwg;
            String nm = null;
            try (Cursor c = getContentResolver().query(to, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) { if (c != null && c.moveToFirst()) nm = c.getString(0); } catch (Exception ignored) {}
            if (nm != null) { fileName = nm; setTitle(nm); }
            message("Saved" + (dwg ? " as DWG (AutoCAD 2000 format)" : ""));
            invalidateOptionsMenu();
            if (test != null) test.saved(dwg, size);
            Runnable r = afterSave;
            afterSave = null;
            if (r != null) r.run();
        });
    }

    private void saveFailed(String m) { afterSave = null; fail("Not saved: " + m); }

    /** Keeps unsaved work if Android closes the app in the background. */
    @Override protected void onStop() {
        super.onStop();
        EditDoc d = view.doc();
        if (d == null || busy || isFinishing() || test != null) return;
        if (!d.dirty()) { recovery().delete(); return; }
        prefs().edit().putString("recoverName", fileName).putString("recoverFormat", fileFormat).apply();
        busy(true); // no edits while the copy is written
        recovering = true;
        new Thread(() -> {
            File tmp = new File(getFilesDir(), "recover.tmp");
            try { d.save(tmp, false); if (!tmp.renameTo(recovery())) throw new IOException("rename"); }
            catch (Throwable t) { tmp.delete(); android.util.Log.w("CadPro", "safety copy failed", t); }
            runOnUiThread(() -> {
                recovering = false;
                busy(false);
                Runnable r = whenIdle;
                whenIdle = null;
                if (r != null) r.run();
            });
        }, "recover").start();
    }

    private void askRecover(Uri instead) {
        status(null);
        String n = prefs().getString("recoverName", "Drawing");
        new AlertDialog.Builder(this).setTitle("Unsaved drawing").setMessage("\"" + n + "\" was not saved last time. Continue with it?").setCancelable(false)
                .setPositiveButton("Continue", (d, w) -> {
                    begin(n, -1, prefs().getString("recoverFormat", "DXF"));
                    new Thread(() -> { try { copy(new FileInputStream(recovery()), source()); EditDoc e = EditDoc.open(source(), this::status); e.markUnsaved(); opened(e); } catch (Throwable t) { fail(oom(t, "Cannot read the drawing: ")); } }).start();
                })
                .setNegativeButton("Discard", (d, w) -> { recovery().delete(); if (instead != null) load(instead); else welcome(); }).show();
    }

    @Override protected void onPause() { super.onPause(); view.onPause(); }
    @Override protected void onResume() { super.onResume(); view.onResume(); }

    // ------------------------------------------------------------------ info
    private void info() {
        EditDoc e = view.doc();
        Drawing d = e.base;
        String u = d.unitLabel();
        String s = "File: " + fileName + (fileSize >= 0 ? "\nSize: " + String.format(Locale.US, "%.1f MB", fileSize / 1048576.0) : "")
                + "\nFormat: " + fileFormat + " (" + d.versionName() + ")\nUnits: " + (u.isEmpty() ? "unitless" : u)
                + "\nObjects: " + String.format(Locale.US, "%,d", e.count()) + "\nLayers: " + layerOrder().length
                + "\nUnsaved changes: " + (e.dirty() ? "yes" : "no");
        new AlertDialog.Builder(this).setTitle("File info").setMessage(s).setPositiveButton("OK", null).show();
    }

    private void about() {
        String v = "";
        try { v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) {}
        new AlertDialog.Builder(this).setTitle("CadPro " + v)
                .setMessage("Edit DWG and DXF drawings on your phone.\n\n• Tap selects or deselects; hold and drag selects with a window\n• Exit leaves any command and clears the selection\n• With a tool active, tap places a point; hold and drag places it exactly with a crosshair\n"
                        + "• Pinch or double tap zooms in, a two-finger tap zooms out\n• DWG files are saved in AutoCAD 2000 format\n\nSource code: " + GITHUB + "\nDWG support uses LibreDWG (GPL-3.0).")
                .setPositiveButton("OK", null)
                .setNeutralButton("Open GitHub", (d, w) -> { try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB))); } catch (Exception e) { message(GITHUB); } }).show();
    }
}
