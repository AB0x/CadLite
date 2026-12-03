#!/bin/bash
# Feature self-tests on the emulator: DWG conversion, WebView crash survival, gestures, ruler, dialogs.
set -u
PKG=com.cadlite.viewer
OUT=bench-out
mkdir -p $OUT
adb install -r app/build/outputs/apk/debug/app-debug.apk
adb shell svc power stayon true
for f in bench/example_2018.dwg bench/sample_2018.dwg bench/heavy.dxf; do
  b=$(basename $f)
  adb push $f /data/local/tmp/$b
  adb shell "cat /data/local/tmp/$b | run-as $PKG sh -c 'mkdir -p files && cat > files/$b'"
done

run() { # name, wait-for-regex, extra am args...
  local name=$1 until=$2; shift 2
  adb shell run-as $PKG rm -f files/bench.txt
  adb shell am force-stop $PKG
  adb logcat -c
  adb shell am start -W -n $PKG/.MainActivity "$@"
  local shots=""
  for i in $(seq 1 240); do
    sleep 0.5
    T=$(adb shell run-as $PKG cat files/bench.txt 2>/dev/null)
    for m in $(echo "$T" | grep -o 'SHOT_[a-z]*' | sort -u); do
      case " $shots " in *" $m "*) ;; *) sleep 0.8; adb exec-out screencap -p > $OUT/${name}_${m#SHOT_}.png; shots="$shots $m";; esac
    done
    if echo "$T" | grep -Eq "$until"; then break; fi
  done
  sleep 2
  adb exec-out screencap -p > $OUT/${name}_final.png
  echo "$T" > $OUT/$name.txt
  if adb shell pidof $PKG > /dev/null; then echo "APP_ALIVE" >> $OUT/$name.txt; else echo "APP_DEAD" >> $OUT/$name.txt; fi
  adb logcat -d -s CADBENCH CadLite AndroidRuntime:E chromium:E cr_AwContents:* > $OUT/${name}_logcat.txt
}

run dwg_open   "LOADED|FAILED" --es bench example_2018.dwg
run dwg_crash  "FAILED|LOADED" --es bench sample_2018.dwg --ez crash true
run features   "DONE|FAILED"   --es bench heavy.dxf --ez gestures true
for n in dwg_open dwg_crash features; do echo "== $n"; cat $OUT/$n.txt; done
