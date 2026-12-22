#!/bin/bash
# Builds the CAD Lite conversion engine (LibreDWG + cadlite_engine.c) to WebAssembly.
# Requires an activated Emscripten SDK (emcc/emcmake on PATH) and ninja.
set -euo pipefail
LIBREDWG_VERSION=${LIBREDWG_VERSION:-0.15}
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${OUT:-$HERE/../shared/src/main/assets/dwg}
WORK=${WORK:-/tmp/cl-engine}
mkdir -p "$WORK" "$OUT"
cd "$WORK"
if [ ! -d libredwg ]; then
  git clone --depth 1 --branch "$LIBREDWG_VERSION" https://github.com/LibreDWG/libredwg.git libredwg
  (cd libredwg && git submodule update --init --depth 1)
fi
mkdir -p build && cd build
emcmake cmake -G Ninja -DCMAKE_BUILD_TYPE=Release -DBUILD_SHARED_LIBS=OFF -DLIBREDWG_LIBONLY=ON \
  -DDISABLE_WERROR=ON -DENABLE_LTO=OFF ../libredwg
ninja redwg
LIB=$(find . -maxdepth 2 -name 'libredwg.a' | head -1)
emcc -O3 -I../libredwg/include -I../libredwg/src -Isrc "$HERE/cadlite_engine.c" "$LIB" -o "$OUT/engine.js" \
  -sMODULARIZE=1 -sEXPORT_ES6=1 -sEXPORT_NAME=createEngine \
  -sALLOW_MEMORY_GROWTH=1 -sMAXIMUM_MEMORY=4GB -sSTACK_SIZE=8MB -sWASM_BIGINT=0 \
  -sEXPORTED_FUNCTIONS=_cl_dwg2dxf,_cl_dxf2dwg -sEXPORTED_RUNTIME_METHODS=FS,ccall \
  -sENVIRONMENT=web,node -sFORCE_FILESYSTEM=1
ls -la "$OUT"/engine.*
