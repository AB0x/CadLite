# CAD Lite — DXF / DWG viewer for Android

A small, fast viewer. Plain Java with the Android framework only (no libraries,
no AndroidX). It needs no permissions and makes no network access.

## Two apps in this repository

| App | What it does | Download |
|---|---|---|
| **CAD Lite** | Fast viewer, ruler, DXF ↔ DWG conversion | [CadLite.apk](https://github.com/AB0x/CadLite/releases/download/latest/CadLite.apk) |
| **CadPro** | Viewer plus editing (see below) | [CadPro.apk](https://github.com/AB0x/CadLite/releases/download/cadpro/CadPro.apk) |

They install side by side and share the drawing reader, renderer and DWG converter (`shared/`).

### CadPro

- Select and deselect by tapping, window selection (left to right = inside, right to left = touching), select all, select similar
- Move, copy, rotate, mirror, erase, explode, make block, change colour and layer, undo and redo
- Line, polyline, rectangle, circle, text; typed values (`dx,dy`, `length<angle`, `#x,y`, radius, angle)
- Hold and drag for a precise crosshair with snap to end, middle, centre, quadrant and insertion points; ortho mode
- Exit button that leaves any command and clears the selection
- Purge: removes unused blocks, layers, line types, text and dimension styles, application names, empty texts and zero-length lines (can be undone)
- Edit text, multiline text, leaders and block attributes, in Arabic and English
- Saves DXF or DWG (AutoCAD 2000 format); the opened file is never overwritten without asking

## CAD Lite features
- Opens **DXF** (ASCII, R12 → 2018+) and **DWG/DWT** (R13 → 2018+, via LibreDWG/WebAssembly, fully on-device).
  Large DWGs are streamed to the parser; if the phone runs out of memory converting one, the app shows a
  message instead of closing. DWG needs an up-to-date "Android System WebView" (version 85 or newer).
- Pan, pinch-zoom, **double-tap to zoom in, two-finger tap to zoom out**, **Fit** (zoom extents, stray far-away objects ignored)
- **Save as DWG / Save as DXF** (menu): converts the open drawing to the other format. DWG is written in
  AutoCAD 2000 format (opens in every AutoCAD since 2000); multileaders, which that format can't hold,
  become plain lines, arrows and text, the same way AutoCAD converts them when saving to older versions.
- **Ruler**: tap two points (snaps to line end points) for distance, ΔX, ΔY and angle, in the drawing's units
- **File info** (format/version, units, layers, object counts, extents, load time) and **About**
- **Layers** on/off (frozen/off layers start hidden), dark/light background
- Shows in Android's **"Open with"** list for .dxf/.dwg (WhatsApp, Files, Gmail, Drive…)
- Supported entities: LINE, LWPOLYLINE/POLYLINE (bulges, widths, meshes, polyface), CIRCLE, ARC, ELLIPSE,
  SPLINE (NURBS), TEXT, MTEXT, ATTRIB, INSERT (nested blocks, arrays, mirrored), DIMENSION,
  LEADER (with arrowhead), MULTILEADER (leader lines, landing, arrowhead blocks such as _DotSmall,
  text or block content), SOLID, 3DFACE, HATCH (solid = filled, pattern = outline), POINT
- Colors: ACI, true color, BYLAYER, BYBLOCK. Text decoding: UTF-8 (R2007+) or the file's code page
  (e.g. ANSI_1256). `%%c %%d %%p` and `\U+XXXX` are decoded.
- **Arabic SHX fonts** (xarab.shx, xarb.shx, sosa.shx and other "*arab*" fonts) that store Arabic as
  keyboard-mapped Latin letters (e.g. `plhL` → حمام) are converted to real Arabic and drawn right-to-left,
  including MTEXT inline font switches.

Not included, to keep it basic: linetypes/line weights, hatch patterns, paper-space layouts,
xrefs, images, binary DXF, editing and measuring.

## Performance design
- **GPU rendering (OpenGL ES 2):** all geometry is uploaded to GPU memory once. Panning and zooming
  only send a new 4-number transform, so the cost per frame no longer grows with the size of the drawing.
- Segments are sorted along a space-filling curve into compact chunks, so off-screen chunks are skipped.
- Solid fills: convex shapes are batched as triangles; others use the stencil even-odd technique.
- Texts are drawn on a light layer above the GPU view, which redraws only when some text is readable.
- Slow GPUs: if full-geometry frames take more than ~28 ms while you move, a cached overview texture
  is used **only during the gesture**. Still views are always drawn from the real geometry, so lines stay crisp.
- DXF is streamed, each block is tessellated once and reused for every insert, and coordinates are
  stored relative to the drawing center, so large-coordinate drawings stay precise.
- The DWG engine (WebAssembly, ~7.8 MB raw, ~2 MB compressed in the APK) only loads when you open a DWG.

### Benchmark (emulator, 495k segments / 2,040 fills / 3,360 texts from a 1.1 MB DXF)
| Zoomed out | Old Canvas renderer | GPU renderer |
|---|---|---|
| App CPU time per frame | 112 ms | 0.2–1 ms |

Run it yourself: push to the `perf` branch; `.github/workflows/bench.yml` generates the test drawing
(`bench/make_test_dxf.py`), runs the app on an Android emulator and publishes results to the
`bench-results` branch. (The emulator has no real GPU, so frame rates there are not representative.)

## Build the APK

### Option A — GitHub (no setup)
1. Create a GitHub repo and push this folder.
2. Open **Actions → Build APK**. It runs on every push.
3. Download the **apks** artifact and install `app-release.apk` (CAD Lite) or `cadpro-release.apk` (CadPro) on your phone
   (allow "Install unknown apps").

### Option B — Android Studio
Open the folder in Android Studio, then **Build → Build APK(s)**.
Command line: `./gradlew assembleRelease` → `app/build/outputs/apk/release/app-release.apk`.

The release build is minified and signed with the debug key, so it installs directly.
For Play Store use, add your own signing key.

## Licence note
DWG support uses LibreDWG 0.15 (compiled to WebAssembly from `engine/`), which is GPL‑3.0. That is fine for
personal or internal use. If you distribute the app, it must be GPL‑3.0 compatible. To ship
without GPL, remove `shared/src/main/assets/dwg/` and the app becomes DXF-only.

## Project layout
```
app/src/main/java/com/cadlite/viewer/
  MainActivity.java     UI: open, fit, layers, background, info
  CadSurface.java       GPU view + text layer + touch gestures
  GlRenderer.java       OpenGL ES renderer (vertex buffers, stencil fills, overview cache)
  TextPainter.java      screen-space text drawing
  CadView.java          old Canvas renderer, kept only for benchmarks
  Bench.java            automated pan/zoom benchmark (debug builds)
  DwgConverter.java     DWG → DXF through LibreDWG WASM in a hidden WebView
  core/DxfParser.java   streaming DXF parser + tessellation
  core/Drawing.java     render-ready batches, extents, color resolve
  core/Geo.java, Mat.java, Aci.java
shared/src/main/assets/dwg/  index.html + engine.js/.wasm (built by .github/workflows/engine.yml)
engine/                   cadlite_engine.c (DWG<->DXF wrapper), build.sh, test.mjs
```
