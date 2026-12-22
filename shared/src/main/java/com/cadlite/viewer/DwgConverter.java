package com.cadlite.viewer;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * Converts DWG to DXF on-device using LibreDWG compiled to WebAssembly, run in an
 * invisible WebView. No network access: every request is served from app assets.
 * The WebView is only created when a DWG is opened, so DXF viewing stays lightweight.
 */
public final class DwgConverter {

    public interface Callback {
        void done(File dxf, String error);
        /** Progress text from the converter page (called on the main thread). */
        default void progress(String msg) {}
    }

    private static final String HOST = "https://dwg.local/";

    private final Handler main = new Handler(Looper.getMainLooper());
    private WebView web;
    private Callback cb;
    private OutputStream out;
    private boolean finished;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    /** DWG -> DXF (used when opening a DWG and for "Save as DXF"). */
    public void convert(Context ctx, ViewGroup host, final File dwg, final File dxf, Callback callback) {
        run(ctx, host, dwg, dxf, "dwg2dxf", callback);
    }

    /** DXF -> DWG in AutoCAD 2000 format (for "Save as DWG"). */
    public void toDwg(Context ctx, ViewGroup host, final File dxf, final File dwg, Callback callback) {
        run(ctx, host, dxf, dwg, "dxf2dwg", callback);
    }

    private void run(Context ctx, ViewGroup host, final File input, final File output, final String mode, Callback callback) {
        final File dwg = input, dxf = output;
        this.cb = callback;
        try {
            out = new FileOutputStream(dxf);
        } catch (IOException e) {
            callback.done(null, e.getMessage());
            return;
        }
        final Context app = ctx.getApplicationContext();
        web = new WebView(ctx);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        // Note: never call setBlockNetworkLoads(false). CAD Lite has no INTERNET permission, so
        // WebView throws a SecurityException (this crashed every DWG open in 1.0). All requests
        // below are answered from app assets by shouldInterceptRequest; nothing uses the network.
        web.addJavascriptInterface(new Bridge(dxf), "Android");
        web.setWebChromeClient(new android.webkit.WebChromeClient() {
            @Override public boolean onConsoleMessage(android.webkit.ConsoleMessage m) {
                android.util.Log.i("CadLite", "dwg console: " + m.message() + " (" + m.sourceId() + ":" + m.lineNumber() + ")");
                return true;
            }
        });
        web.setWebViewClient(new WebViewClient() {
            /**
             * The converter page runs in the WebView's own process. If Android kills it (usually
             * out of memory on very large drawings), returning true keeps CAD Lite alive.
             */
            @Override
            public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail detail) {
                boolean crashed = detail != null && detail.didCrash();
                if (v.getParent() instanceof ViewGroup) ((ViewGroup) v.getParent()).removeView(v);
                v.destroy();
                if (v == web) web = null;
                finish(null, crashed
                        ? "The DWG converter crashed on this file."
                        : "Not enough memory on this phone to convert this DWG. Save it as DXF on a PC (or close other apps) and try again.");
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest req) {
                String url = req.getUrl().toString();
                if (!url.startsWith(HOST)) return deny();
                String path = url.substring(HOST.length());
                try {
                    int q = path.indexOf('?');
                    if (q >= 0) path = path.substring(0, q);
                    switch (path) {
                        case "index.html": return res("text/html", app.getAssets().open("dwg/index.html"));
                        case "engine.js": return res("text/javascript", app.getAssets().open("dwg/engine.js"));
                        case "engine.wasm": return res("application/wasm", app.getAssets().open("dwg/engine.wasm"));
                        case "input.bin": return res("application/octet-stream", new FileInputStream(input));
                        default: return deny();
                    }
                } catch (IOException e) {
                    return deny();
                }
            }
        });
        // A tiny invisible view keeps JS timers running on all WebView versions.
        host.addView(web, new ViewGroup.LayoutParams(1, 1));
        web.setAlpha(0f);
        web.loadUrl(HOST + "index.html?mode=" + mode);
        main.postDelayed(new Runnable() {
            @Override public void run() { finish(null, "Timed out converting DWG"); }
        }, 180_000);
    }

    /** Debug/benchmark hook: kills the converter's renderer process to test crash handling. */
    public void crashRendererForTest() {
        if (web != null) web.loadUrl("chrome://crash");
    }

    private static WebResourceResponse res(String mime, InputStream in) {
        WebResourceResponse r = new WebResourceResponse(mime, null, in);
        Map<String, String> h = new HashMap<>();
        h.put("Access-Control-Allow-Origin", "*");
        h.put("Cache-Control", "no-store");
        r.setResponseHeaders(h);
        return r;
    }

    private static WebResourceResponse deny() {
        return new WebResourceResponse("text/plain", null, 404, "Not Found", null, null);
    }

    private void finish(final File dxf, final String err) {
        main.post(new Runnable() {
            @Override public void run() {
                if (finished) return;
                finished = true;
                main.removeCallbacksAndMessages(null);
                try { if (out != null) out.close(); } catch (IOException ignored) {}
                if (web != null) {
                    if (web.getParent() instanceof ViewGroup) ((ViewGroup) web.getParent()).removeView(web);
                    web.destroy();
                    web = null;
                }
                cb.done(dxf, err);
            }
        });
    }

    /** Called from JS on the WebView's background bridge thread. */
    final class Bridge {
        private final File dxf;
        Bridge(File dxf) { this.dxf = dxf; }

        /** Receives a chunk of DXF bytes encoded 1:1 as Latin-1 characters. */
        @JavascriptInterface public void chunk(String s) {
            try { out.write(s.getBytes(StandardCharsets.ISO_8859_1)); }
            catch (IOException e) { finish(null, e.getMessage()); }
        }
        @JavascriptInterface public void done() {
            try { out.flush(); } catch (IOException ignored) {}
            finish(dxf, null);
        }
        @JavascriptInterface public void fail(String msg) { finish(null, msg); }
        @JavascriptInterface public void progress(final String msg) {
            android.util.Log.i("CadLite", "dwg: " + msg);
            main.post(new Runnable() {
                @Override public void run() { if (!finished) cb.progress(msg); }
            });
        }
    }
}
