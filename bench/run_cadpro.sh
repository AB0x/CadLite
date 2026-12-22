#!/bin/bash
# CadPro self-tests on the emulator: real touch editing, dialogs, undo, saving and reopening DXF and DWG.
# Every adb call has a timeout so the job always finishes and publishes its results.
set -u
PKG=com.cadpro.app
OUT=bench-out
mkdir -p $OUT
P=$OUT/progress_cadpro.txt
log() { echo "$(date +%T) $*" | tee -a $P; }
A() { timeout ${T_ADB:-60} adb "$@"; local r=$?; [ $r -ne 0 ] && log "adb $1 exit $r"; return $r; }

log "start"
A install -r cadpro/build/outputs/apk/debug/cadpro-debug.apk
A shell svc power stayon true
A shell input keyevent 82
for f in bench/edit.dxf bench/example_2018.dwg bench/heavy.dxf; do
  b=$(basename $f)
  A push $f /data/local/tmp/$b > /dev/null
  A shell "cat /data/local/tmp/$b | run-as $PKG sh -c 'mkdir -p files && cat > files/$b'"
done
log "files pushed"

run() { # name, wait-for-regex, extra am args...
  local name=$1 until=$2 tries=300; shift 2
  [ "$until" = NEVER_WAIT ] && tries=8
  log "run $name"
  A shell run-as $PKG rm -f files/bench.txt
  A shell am force-stop $PKG
  A logcat -c; A shell rm -f /sdcard/x
  A shell am start -n $PKG/.MainActivity "$@" > /dev/null
  local shots="" T=""
  for i in $(seq 1 $tries); do
    sleep 0.5
    T=$(T_ADB=10 A shell run-as $PKG cat files/bench.txt 2>/dev/null)
    for m in $(echo "$T" | grep -o 'SHOT_[a-z]*' | sort -u); do
      case " $shots " in *" $m "*) ;; *) sleep 0.8; T_ADB=20 A exec-out screencap -p > $OUT/${name}_${m#SHOT_}.png; shots="$shots $m"; log "shot $name $m";; esac
    done
    if echo "$T" | grep -Eq "$until"; then break; fi
  done
  sleep 2
  T_ADB=20 A exec-out screencap -p > $OUT/${name}_final.png
  echo "$T" > $OUT/$name.txt
  if T_ADB=10 A shell pidof $PKG > /dev/null; then echo "APP_ALIVE" >> $OUT/$name.txt; else echo "APP_DEAD" >> $OUT/$name.txt; fi
  T_ADB=20 A logcat -d -s CADPRO:* CadPro:* CadLite:* AndroidRuntime:* ActivityManager:* chromium:E DEBUG:* > $OUT/${name}_logcat.txt
  log "done $name: $(tr '\n' ' ' < $OUT/$name.txt | cut -c1-200)"
}

run pro_edit  "DONE|LOADED.*FAILED" --es selftest edit.dxf
run pro_heavy "DONE|FAILED" --es selftest heavy.dxf
run pro_start "NEVER_WAIT"

# Safety copy: edit, leave the app, kill it, start again, continue, then save through the system file picker.
taptext() { # first screen element whose text or description matches
  A shell uiautomator dump /sdcard/ui.xml > /dev/null; A shell cat /sdcard/ui.xml > ui.xml
  local xy=$(python3 -c "
import re,sys
s=open('ui.xml').read()
for m in re.finditer(r'<node[^>]*>',s):
    n=m.group(0)
    t=re.findall(r'(?:text|content-desc)=\"([^\"]*)\"',n)
    if any(x.lower()==sys.argv[1].lower() for x in t):
        a=list(map(int,re.findall(r'\d+',re.search(r'bounds=\"([^\"]*)\"',n).group(1)))); print((a[0]+a[2])//2,(a[1]+a[3])//2); break
" "$1")
  if [ -n "$xy" ]; then A shell input tap $xy; log "tapped $1 at $xy"; else log "NOT FOUND $1"; fi
}
snap() { sleep ${2:-2}; T_ADB=20 A exec-out screencap -p > $OUT/$1.png; }
A shell am force-stop $PKG
A logcat -c
A shell am start -n $PKG/.MainActivity --es edit edit.dxf > /dev/null; sleep 5
A shell input keyevent HOME; sleep 4
A shell run-as $PKG ls -l files | tee -a $P
A shell am force-stop $PKG
A shell am start -n $PKG/.MainActivity > /dev/null; snap pro_recover_ask 3
taptext Continue; snap pro_recover_open 4
taptext Save; snap pro_save_picker 4
taptext Save; snap pro_save_done 5
A shell "ls -l /sdcard/Download /sdcard/Documents" | tee -a $P
A shell run-as $PKG ls -l files | tee -a $P
A pull /sdcard/Download $OUT/dl > /dev/null
T_ADB=20 A logcat -d -s CadPro:* AndroidRuntime:* > $OUT/pro_recover_logcat.txt
log "all done"
