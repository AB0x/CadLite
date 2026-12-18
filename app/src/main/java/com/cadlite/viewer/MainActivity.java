package com.cadlite.viewer;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.cadlite.viewer.core.Drawing;
import com.cadlite.viewer.core.DxfParser;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

public class MainActivity extends Activity {

    private static final int REQ_OPEN = 1, REQ_EXPORT = 2;
    private static final int M_OPEN = 1, M_FIT = 2, M_LAYERS = 3, M_BG = 4, M_INFO = 5, M_MEASURE = 6, M_ABOUT = 7, M_EXPORT = 8;
    static final String GITHUB_URL = "https://github.com/AB0x/CadLite";

    private FrameLayout root;
    private CadDisplay view;
    private String benchRenderer;
    private TextView status;
    private String fileName;
    private String fileFormat = "";
    private long fileSize = -1, loadStart, loadMs;
    private TextView measureBar;
    private MenuItem measureItem;
    private DwgConverter converter;
    private boolean benchMode;
    /** Cached copies of the open drawing: the original DWG (if any) and its DXF text. */
    private File srcDwg() { return new File(getCacheDir(), "source.dwg"); }
    private File srcDxf() { return new File(getCacheDir(), "source.dxf"); }
    private boolean openedDwg;
    private MenuItem exportItem;
    private boolean busy;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        root = new FrameLayout(this);
        Intent start = getIntent();
        boolean debuggable = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        String bench = debuggable && start != null ? start.getStringExtra("bench") : null; // benchmarks: debug builds only
        benchRenderer = bench != null ? start.getStringExtra("renderer") : null;
        String r = benchRenderer == null ? "" : benchRenderer;
        view = r.equals("canvas") ? new CadView(this) : new CadSurface(this, !r.contains("nomsaa"));
        if (r.contains("nocache")) ((CadSurface) view).setCacheDisabled(true);
        root.addView(view.view());
        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setBackgroundColor(0xCC000000);
        status.setPadding(40, 24, 40, 24);
        status.setTextSize(15);
        status.setText("Open a DXF or DWG file");
        root.addView(status, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
        measureBar = new TextView(this);
        measureBar.setTextColor(Color.WHITE);
        measureBar.setBackgroundColor(0xE0202020);
        measureBar.setTextSize(15);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        measureBar.setPadding(pad, pad, pad, pad);
        measureBar.setVisibility(TextView.GONE);
        root.addView(measureBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM));
        if (view instanceof CadSurface) ((CadSurface) view).setMeasureListener(this::showMeasurement);
        setContentView(root);
        setTitle("CAD Lite");
        benchMode = bench != null;
        if (bench != null && (bench.toLowerCase(java.util.Locale.ROOT).endsWith(".dwg")
                || start.getBooleanExtra("gestures", false) || start.getBooleanExtra("export", false))) {
            // Exercise the real DWG path (WebView + LibreDWG) like a user-opened file.
            load(Uri.fromFile(new File(getFilesDir(), bench)));
            if (start.getBooleanExtra("crash", false)) {
                root.postDelayed(() -> { if (converter != null) { benchLog("CRASHING_RENDERER"); converter.crashRendererForTest(); } }, 400);
            }
        } else if (bench != null) loadBench(new File(getFilesDir(), bench));
        else handleIntent(start);
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (view instanceof CadSurface) ((CadSurface) view).onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (view instanceof CadSurface) ((CadSurface) view).onResume();
    }

    /** Benchmark mode (debug builds, started via adb). */
    private void loadBench(final File f) {
        busy = true;
        fileName = f.getName();
        setTitle(fileName + " (bench " + (benchRenderer == null ? "gl" : benchRenderer) + ")");
        showStatus("Opening " + fileName + "…");
        new Thread(() -> {
            try {
                long t0 = System.currentTimeMillis();
                final Drawing d = DxfParser.parse(new FileInputStream(f), null);
                final long ms = System.currentTimeMillis() - t0;
                runOnUiThread(() -> {
                    busy = false;
                    showStatus(null);
                    view.setDrawing(d);
                    new Bench(this, view, new File(getFilesDir(), "bench.txt"),
                            benchRenderer == null ? "gl" : benchRenderer).start(ms);
                });
            } catch (Throwable t) {
                fail("Bench load failed: " + t);
            }
        }, "bench-loader").start();
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        handleIntent(i);
    }

    private void handleIntent(Intent i) {
        if (i != null && Intent.ACTION_VIEW.equals(i.getAction()) && i.getData() != null) load(i.getData());
    }

    // ------------------------------------------------------------------ menu
    @Override
    public boolean onCreateOptionsMenu(Menu m) {
        m.add(0, M_OPEN, 0, "Open").setIcon(android.R.drawable.ic_menu_upload)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS | MenuItem.SHOW_AS_ACTION_WITH_TEXT);
        m.add(0, M_FIT, 1, "Fit").setIcon(android.R.drawable.ic_menu_zoom)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        m.add(0, M_LAYERS, 2, "Layers").setIcon(android.R.drawable.ic_menu_sort_by_size)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        measureItem = m.add(0, M_MEASURE, 3, "Measure (ruler)").setIcon(R.drawable.ic_ruler).setCheckable(true);
        measureItem.setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS);
        exportItem = m.add(0, M_EXPORT, 4, "Save as DWG");
        m.add(0, M_INFO, 4, "File info");
        m.add(0, M_BG, 5, "Light / dark background");
        m.add(0, M_ABOUT, 6, "About");
        return true;
    }

    @Override
    public boolean onPrepareOptionsMenu(Menu m) {
        if (exportItem != null) {
            exportItem.setVisible(view.getDrawing() != null && !busy);
            exportItem.setTitle(openedDwg ? "Save as DXF" : "Save as DWG");
        }
        return super.onPrepareOptionsMenu(m);
    }

    @Override
    public boolean onOptionsItemSelected(MenuItem item) {
        switch (item.getItemId()) {
            case M_OPEN: pick(); return true;
            case M_FIT: view.zoomExtents(); return true;
            case M_LAYERS: showLayers(); return true;
            case M_BG: view.setDark(!view.isDark()); return true;
            case M_INFO: showInfo(); return true;
            case M_MEASURE: toggleMeasure(); return true;
            case M_ABOUT: showAbout(); return true;
            case M_EXPORT: startExport(); return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void pick() {
        if (busy) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_OPEN);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_OPEN && res == RESULT_OK && data != null && data.getData() != null) load(data.getData());
        if (req == REQ_EXPORT && res == RESULT_OK && data != null && data.getData() != null) export(data.getData(), null);
    }

    // ------------------------------------------------------------------ loading
    private void showStatus(final String s) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (s == null) status.setVisibility(TextView.GONE);
                else { status.setText(s); status.setVisibility(TextView.VISIBLE); }
            }
        });
    }

    private void load(final Uri uri) {
        if (busy) return;
        busy = true;
        fileName = displayName(uri);
        fileSize = querySize(uri);
        loadStart = System.currentTimeMillis();
        setTitle(fileName);
        // Free the previous drawing first so two large drawings never sit in memory together.
        view.setDrawing(null);
        if (view instanceof CadSurface && ((CadSurface) view).isMeasuring()) toggleMeasure();
        showStatus("Opening " + fileName + "…");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    InputStream in = new BufferedInputStream(getContentResolver().openInputStream(uri), 1 << 16);
                    in.mark(64);
                    byte[] head = new byte[22];
                    int n = in.read(head);
                    in.reset();
                    String sig = n > 0 ? new String(head, 0, n, "ISO-8859-1") : "";
                    srcDwg().delete();
                    srcDxf().delete();
                    if (sig.startsWith("AC10") || sig.startsWith("AC2")) {
                        fileFormat = "DWG " + sig.substring(0, Math.min(6, sig.length()));
                        openedDwg = true;
                        File dwg = srcDwg();
                        copy(in, dwg);
                        convertDwg(dwg);
                    } else if (sig.startsWith("AutoCAD Binary DXF")) {
                        in.close();
                        fail("Binary DXF is not supported. Save as ASCII DXF.");
                    } else {
                        fileFormat = "DXF";
                        openedDwg = false;
                        // Keep a copy so "Save as DWG" works without re-reading the original.
                        copy(in, srcDxf());
                        parseDxf(new FileInputStream(srcDxf()));
                    }
                } catch (Throwable t) {
                    fail(t instanceof OutOfMemoryError ? "File too large for this device" : "Cannot open file: " + t.getMessage());
                }
            }
        }, "loader").start();
    }

    private void parseDxf(InputStream in) throws IOException {
        try {
            final Drawing d = DxfParser.parse(in, new DxfParser.Progress() {
                @Override public void onProgress(String msg) { showStatus(msg); }
            });
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    busy = false;
                    loadMs = System.currentTimeMillis() - loadStart;
                    benchLog("LOADED format=" + fileFormat + " ms=" + loadMs + " segments=" + d.segmentCount
                            + " texts=" + d.texts.size() + " fills=" + d.fills.size());
                    invalidateOptionsMenu();
                    if (benchMode && getIntent().getBooleanExtra("gestures", false))
                        root.postDelayed(MainActivity.this::runGestureTest, 2500);
                    if (benchMode && getIntent().getBooleanExtra("export", false) && !exportTested) {
                        exportTested = true;
                        final File target = new File(getFilesDir(), "exported." + (openedDwg ? "dxf" : "dwg"));
                        root.postDelayed(() -> export(null, target), 1500);
                    }
                    if (d.batches.isEmpty() && d.texts.isEmpty() && d.fills.isEmpty()) {
                        showStatus("No model-space geometry found");
                    } else {
                        showStatus(null);
                    }
                    view.setDrawing(d);
                }
            });
        } finally {
            in.close();
        }
    }

    private void convertDwg(final File dwg) {
        showStatus("Converting DWG…");
        runOnUiThread(new Runnable() {
            @Override public void run() {
                converter = new DwgConverter();
                converter.convert(MainActivity.this, root, dwg, srcDxf(),
                        new DwgConverter.Callback() {
                            @Override public void progress(String msg) {
                                showStatus(msg);
                                benchLog("PROGRESS " + msg);
                            }

                            @Override public void done(final File dxf, String error) {
                                converter = null;
                                if (dxf == null) { fail(error); return; }
                                showStatus("Reading drawing…");
                                new Thread(new Runnable() {
                                    @Override public void run() {
                                        try {
                                            parseDxf(new FileInputStream(dxf));
                                        } catch (Throwable t) {
                                            fail(t instanceof OutOfMemoryError ? "File too large for this device" : "Cannot read: " + t.getMessage());
                                        }
                                        // source.dwg and source.dxf are kept for "Save as DXF".
                                    }
                                }, "parser").start();
                            }
                        });
            }
        });
    }

    private void fail(final String msg) {
        benchLog("FAILED " + msg);
        runOnUiThread(new Runnable() {
            @Override public void run() {
                busy = false;
                showStatus(view.getDrawing() == null ? "Open a DXF or DWG file" : null);
                Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show();
            }
        });
    }

    private static void copy(InputStream in, File f) throws IOException {
        try (InputStream i = in; OutputStream o = new FileOutputStream(f)) {
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = i.read(buf)) > 0) o.write(buf, 0, r);
        }
    }

    private String displayName(Uri uri) {
        String name = null;
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) name = c.getString(0);
        } catch (Exception ignored) {}
        if (name == null) name = uri.getLastPathSegment();
        return name == null ? "Drawing" : name;
    }

    // ------------------------------------------------------------------ dialogs
    private void showLayers() {
        final Drawing d = view.getDrawing();
        if (d == null) return;
        final int n = d.layerNames.size();
        final Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> d.layerNames.get(a).compareToIgnoreCase(d.layerNames.get(b)));
        String[] names = new String[n];
        boolean[] checked = new boolean[n];
        for (int i = 0; i < n; i++) { names[i] = d.layerNames.get(order[i]); checked[i] = d.layerVisible[order[i]]; }
        new AlertDialog.Builder(this)
                .setTitle("Layers (" + n + ")")
                .setMultiChoiceItems(names, checked, (dlg, which, on) -> {
                    d.layerVisible[order[which]] = on;
                    view.refresh();
                })
                .setPositiveButton("Done", null)
                .setNeutralButton("All on", (dlg, w) -> { Arrays.fill(d.layerVisible, true); view.refresh(); })
                .setNegativeButton("All off", (dlg, w) -> { Arrays.fill(d.layerVisible, false); view.refresh(); })
                .show();
    }

    // ------------------------------------------------------------------ export (DXF <-> DWG)
    private boolean exportTested;

    private void startExport() {
        if (busy || view.getDrawing() == null) return;
        String base = fileName == null ? "drawing" : fileName.replaceAll("(?i)\\.(dxf|dwg|dwt)$", "");
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/octet-stream");
        i.putExtra(Intent.EXTRA_TITLE, base + (openedDwg ? ".dxf" : ".dwg"));
        startActivityForResult(i, REQ_EXPORT);
    }

    /**
     * Writes the open drawing in the other format to {@code uri} (or {@code file} in self-tests).
     * DWG -> DXF uses the DXF already produced when the DWG was opened.
     * DXF -> DWG replaces multileaders with plain objects, then LibreDWG writes an AutoCAD 2000 DWG.
     */
    private void export(final Uri uri, final File file) {
        if (busy) return;
        busy = true;
        invalidateOptionsMenu();
        final long t0 = System.currentTimeMillis();
        if (openedDwg) {
            showStatus("Saving DXF…");
            new Thread(() -> {
                try {
                    deliver(srcDxf(), uri, file);
                    exported("DXF", file, t0, 0);
                } catch (Throwable t) {
                    exportFailed("Could not save DXF: " + t.getMessage());
                }
            }, "export").start();
            return;
        }
        showStatus("Preparing DWG…");
        new Thread(() -> {
            final File clean = new File(getCacheDir(), "export_clean.dxf");
            final File dwg = new File(getCacheDir(), "export.dwg");
            try {
                final int leaders = com.cadlite.viewer.core.DxfDowngrade.explodeMultileaders(srcDxf(), clean);
                runOnUiThread(() -> {
                    converter = new DwgConverter();
                    converter.toDwg(MainActivity.this, root, clean, dwg, new DwgConverter.Callback() {
                        @Override public void progress(String msg) { showStatus(msg); benchLog("PROGRESS " + msg); }

                        @Override public void done(File out, String error) {
                            converter = null;
                            clean.delete();
                            if (out == null) { exportFailed(error); return; }
                            new Thread(() -> {
                                try {
                                    deliver(out, uri, file);
                                    exported("DWG", file, t0, leaders);
                                } catch (Throwable t) {
                                    exportFailed("Could not save DWG: " + t.getMessage());
                                } finally {
                                    out.delete();
                                }
                            }, "export-save").start();
                        }
                    });
                });
            } catch (Throwable t) {
                clean.delete();
                exportFailed(t instanceof OutOfMemoryError ? "File too large to convert on this device" : "Could not prepare DWG: " + t.getMessage());
            }
        }, "export").start();
    }

    /** Copies the converted file to the chosen document (or test file). */
    private void deliver(File src, Uri uri, File file) throws IOException {
        try (InputStream in = new FileInputStream(src);
             OutputStream out = uri != null ? getContentResolver().openOutputStream(uri, "wt") : new FileOutputStream(file)) {
            if (out == null) throw new IOException("cannot write to the chosen location");
            byte[] buf = new byte[1 << 16];
            int r;
            while ((r = in.read(buf)) > 0) out.write(buf, 0, r);
        }
    }

    private void exported(final String fmt, final File file, final long t0, final int leaders) {
        if (file != null) {
            String sig = "";
            try (InputStream in = new FileInputStream(file)) {
                byte[] h = new byte[6];
                int n = in.read(h);
                sig = n > 0 ? new String(h, 0, n, "ISO-8859-1") : "";
            } catch (IOException ignored) {}
            benchLog("EXPORTED format=" + fmt + " bytes=" + file.length() + " sig=" + sig.trim()
                    + " multileaders_replaced=" + leaders + " ms=" + (System.currentTimeMillis() - t0));
        }
        runOnUiThread(() -> {
            busy = false;
            invalidateOptionsMenu();
            showStatus(null);
            String msg = "DWG".equals(fmt)
                    ? "Saved as DWG (AutoCAD 2000 format)" + (leaders > 0 ? " — " + leaders + " multileaders converted to lines and text" : "")
                    : "Saved as DXF";
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
            if (benchMode && file != null) root.postDelayed(() -> load(Uri.fromFile(file)), 1500);
        });
    }

    private void exportFailed(final String msg) {
        benchLog("EXPORT_FAILED " + msg);
        runOnUiThread(() -> {
            busy = false;
            invalidateOptionsMenu();
            showStatus(null);
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        });
    }

    private void showInfo() {
        Drawing d = view.getDrawing();
        if (d == null) { Toast.makeText(this, "Open a drawing first", Toast.LENGTH_SHORT).show(); return; }
        String u = d.unitLabel();
        int visible = 0;
        for (boolean v : d.layerVisible) if (v) visible++;
        StringBuilder sb = new StringBuilder();
        sb.append("File: ").append(fileName);
        if (fileSize >= 0) sb.append("\nSize: ").append(size(fileSize));
        sb.append("\nFormat: ").append(fileFormat).append(" (").append(d.versionName()).append(")");
        sb.append("\nUnits: ").append(u.isEmpty() ? "unitless" : u);
        sb.append("\nLayers: ").append(d.layerNames.size()).append(" (").append(visible).append(" visible)");
        sb.append("\nObjects in model space: ").append(String.format(java.util.Locale.US, "%,d", d.entityCount));
        sb.append("\nLine segments drawn: ").append(String.format(java.util.Locale.US, "%,d", d.segmentCount));
        sb.append("\nTexts: ").append(d.texts.size()).append("   Filled areas: ").append(d.fills.size());
        sb.append("\nExtents: (").append(fmt(d.minX + d.originX)).append(", ").append(fmt(d.minY + d.originY))
                .append(") – (").append(fmt(d.maxX + d.originX)).append(", ").append(fmt(d.maxY + d.originY)).append(")");
        sb.append("\nWidth × height: ").append(fmt(d.maxX - d.minX)).append(" × ").append(fmt(d.maxY - d.minY))
                .append(u.isEmpty() ? "" : " " + u);
        if (loadMs > 0) sb.append("\nOpened in: ").append(String.format(java.util.Locale.US, "%.1f s", loadMs / 1000.0));
        new AlertDialog.Builder(this).setTitle("File info").setMessage(sb.toString()).setPositiveButton("OK", null).show();
    }

    private void showAbout() {
        String version = "";
        try { version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName; } catch (Exception ignored) {}
        TextView t = new TextView(this);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        t.setPadding(pad, pad / 2, pad, 0);
        t.setTextSize(15);
        t.setText("CAD Lite " + version + "\n\n"
                + "A small, fast viewer for DWG and DXF drawings.\n\n"
                + "• Pinch or double-tap to zoom in, two-finger tap to zoom out\n"
                + "• Ruler: tap two points (snaps to line ends)\n"
                + "• Layers, file info, light/dark background\n"
                + "• Arabic SHX fonts (xarab, xarb, sosa) shown as Arabic\n\n"
                + "Source code, updates and issues:\n" + GITHUB_URL + "\n\n"
                + "DWG reading uses LibreDWG (GPL-3.0).");
        android.text.util.Linkify.addLinks(t, android.text.util.Linkify.WEB_URLS);
        t.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        new AlertDialog.Builder(this)
                .setTitle("About")
                .setView(t)
                .setPositiveButton("OK", null)
                .setNeutralButton("Open GitHub", (dlg, w) -> {
                    try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL))); }
                    catch (Exception e) { Toast.makeText(this, GITHUB_URL, Toast.LENGTH_LONG).show(); }
                })
                .show();
    }

    // ------------------------------------------------------------------ ruler
    private void toggleMeasure() {
        if (!(view instanceof CadSurface)) return;
        CadSurface cs = (CadSurface) view;
        boolean on = !cs.isMeasuring();
        if (on && view.getDrawing() == null) { Toast.makeText(this, "Open a drawing first", Toast.LENGTH_SHORT).show(); return; }
        cs.setMeasuring(on);
        if (measureItem != null) measureItem.setChecked(on);
        measureBar.setText("Ruler: tap the first point (snaps to line ends). Tap the ruler icon again to exit.");
        measureBar.setVisibility(on ? TextView.VISIBLE : TextView.GONE);
    }

    private void showMeasurement(float[] a, float[] b, boolean snapA, boolean snapB) {
        Drawing d = view.getDrawing();
        if (d == null) return;
        String u = d.unitLabel();
        String us = u.isEmpty() ? "" : " " + u;
        double ax = a[0] + d.originX, ay = a[1] + d.originY;
        if (b == null) {
            measureBar.setText("Point 1: " + fmt(ax) + ", " + fmt(ay) + (snapA ? "  (end point)" : "") + "\nTap the second point.");
            return;
        }
        double dx = (double) b[0] - a[0], dy = (double) b[1] - a[1];
        double dist = Math.hypot(dx, dy);
        double ang = Math.toDegrees(Math.atan2(dy, dx));
        if (ang < 0) ang += 360;
        measureBar.setText(String.format(java.util.Locale.US,
                "Distance: %s%s\nΔX %s   ΔY %s   Angle %.2f°\nTap again to start a new measurement.",
                fmt(dist), us, fmt(dx), fmt(dy), ang));
    }

    @Override
    public void onBackPressed() {
        if (view instanceof CadSurface && ((CadSurface) view).isMeasuring()) { toggleMeasure(); return; }
        super.onBackPressed();
    }

    private long querySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {}
        return -1;
    }

    private static String size(long b) {
        if (b < 1024) return b + " B";
        if (b < 1024 * 1024) return String.format(java.util.Locale.US, "%.1f KB", b / 1024.0);
        return String.format(java.util.Locale.US, "%.1f MB", b / 1048576.0);
    }

    // ------------------------------------------------------------------ self-test (debug builds)
    /** Injects touch sequences into the viewer and checks zoom/ruler behaviour; logs to bench.txt. */
    private void runGestureTest() {
        if (!(view instanceof CadSurface)) return;
        final CadSurface cs = (CadSurface) view;
        final float cx = cs.getWidth() / 2f, cy = cs.getHeight() / 2f;
        // 1. double tap -> zoom in
        float s0 = cs.currentScale();
        long t = android.os.SystemClock.uptimeMillis();
        touch(cs, t, t, MotionEvent.ACTION_DOWN, cx, cy);
        touch(cs, t, t + 40, MotionEvent.ACTION_UP, cx, cy);
        touch(cs, t + 120, t + 120, MotionEvent.ACTION_DOWN, cx, cy);
        touch(cs, t + 120, t + 160, MotionEvent.ACTION_UP, cx, cy);
        float s1 = cs.currentScale();
        benchLog(String.format(java.util.Locale.US, "GESTURE double_tap zoom_ratio=%.3f (expect 2.500)", s1 / s0));
        root.postDelayed(() -> {
            // 2. two-finger tap -> zoom out
            float a = cs.currentScale();
            long u = android.os.SystemClock.uptimeMillis();
            twoFingerTap(cs, u, cx - 150, cy, cx + 150, cy);
            float b = cs.currentScale();
            benchLog(String.format(java.util.Locale.US, "GESTURE two_finger_tap zoom_ratio=%.3f (expect 0.400)", b / a));
            // 3. ruler: two single taps
            view.zoomExtents();
            toggleMeasure();
            root.postDelayed(() -> {
                long v = android.os.SystemClock.uptimeMillis();
                touch(cs, v, v, MotionEvent.ACTION_DOWN, cx - 200, cy - 100);
                touch(cs, v, v + 40, MotionEvent.ACTION_UP, cx - 200, cy - 100);
                root.postDelayed(() -> {
                    long w = android.os.SystemClock.uptimeMillis();
                    touch(cs, w, w, MotionEvent.ACTION_DOWN, cx + 200, cy + 150);
                    touch(cs, w, w + 40, MotionEvent.ACTION_UP, cx + 200, cy + 150);
                    root.postDelayed(() -> {
                        benchLog("RULER " + measureBar.getText().toString().replace('\n', '|'));
                        benchLog("SHOT_measure");
                        root.postDelayed(() -> {
                            toggleMeasure();
                            showInfo();
                            benchLog("SHOT_info");
                            root.postDelayed(() -> {
                                showAbout();
                                benchLog("SHOT_about");
                                root.postDelayed(() -> benchLog("DONE"), 3000);
                            }, 3000);
                        }, 3000);
                    }, 900);
                }, 900);
            }, 500);
        }, 800);
    }

    private static void touch(View v, long down, long time, int action, float x, float y) {
        MotionEvent e = MotionEvent.obtain(down, time, action, x, y, 0);
        e.setSource(android.view.InputDevice.SOURCE_TOUCHSCREEN);
        v.dispatchTouchEvent(e);
        e.recycle();
    }

    private static void twoFingerTap(View v, long t, float x0, float y0, float x1, float y1) {
        MotionEvent.PointerProperties[] pp = new MotionEvent.PointerProperties[2];
        MotionEvent.PointerCoords[] pc = new MotionEvent.PointerCoords[2];
        for (int i = 0; i < 2; i++) {
            pp[i] = new MotionEvent.PointerProperties();
            pp[i].id = i;
            pp[i].toolType = MotionEvent.TOOL_TYPE_FINGER;
            pc[i] = new MotionEvent.PointerCoords();
            pc[i].x = i == 0 ? x0 : x1;
            pc[i].y = i == 0 ? y0 : y1;
            pc[i].pressure = 1;
            pc[i].size = 1;
        }
        int src = android.view.InputDevice.SOURCE_TOUCHSCREEN;
        MotionEvent[] seq = {
                MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, 1, pp, pc, 0, 0, 1, 1, 0, 0, src, 0),
                MotionEvent.obtain(t, t + 20, MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, pp, pc, 0, 0, 1, 1, 0, 0, src, 0),
                MotionEvent.obtain(t, t + 90, MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, pp, pc, 0, 0, 1, 1, 0, 0, src, 0),
                MotionEvent.obtain(t, t + 110, MotionEvent.ACTION_UP, 1, pp, pc, 0, 0, 1, 1, 0, 0, src, 0),
        };
        for (MotionEvent e : seq) { v.dispatchTouchEvent(e); e.recycle(); }
    }

    /** In benchmark mode, appends a line to files/bench.txt (read by the CI script). */
    private void benchLog(String line) {
        if (!benchMode) return;
        android.util.Log.i("CADBENCH", line);
        try (java.io.FileWriter w = new java.io.FileWriter(new File(getFilesDir(), "bench.txt"), true)) {
            w.write(line + "\n");
        } catch (IOException ignored) {}
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.US, "%,.3f", v);
    }
}
