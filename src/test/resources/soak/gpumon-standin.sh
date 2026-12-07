#!/bin/bash
# Stands in for gpumon.exe in the soak (src/test/kotlin/com/nubaid/gpumonitor/soak).
# Generic generated readings in gpumon's line format: the counter-free first
# line, then one reading per pause, and one diag line after the first
# reading. Each reading is one step of the load and power-state pattern the
# soak writes into PATTERN (load:power:battery, power n = none, battery
# t/f/n), from a random step on. Handles `processes 0|1` on stdin and exits
# at end of stdin, as gpumon does. Bash builtins only (printf, read, RANDOM,
# arithmetic), so it starts no process of its own.
#
# MODE: ok; crash (exits 1 after CRASH_AFTER readings); exit_early (exits
# after the first line); stall (prints nothing); no_dxgi (DXGI lists no
# adapter). START: the first step, or random: the start of a random
# segment of the pattern (STARTS).
mode=@MODE@
start=@START@
starts=(@STARTS@)
crash_after=@CRASH_AFTER@
pace=@PACE@
pat=(@PATTERN@)
n=${#pat[@]}
procs=0
for a in "$@"; do [ "$a" = --processes ] && procs=1; done

if [ "$mode" = stall ]; then
  while read -r _; do :; done
  exit 0
fi

ig='{"id":0,"name":"Generic Integrated GPU","vendor":"intel","integrated":true,"luid":"0x1001"'
dg='{"id":1,"name":"Generic NVIDIA GPU","vendor":"nvidia","integrated":false,"luid":"0x2002"'
if [ "$start" = random ]; then
  i=${starts[RANDOM % ${#starts[@]}]}
else
  i=$((start % n))
fi
k=0

# Sets nu (load), pw (power state as JSON) and bat (power source as JSON) for step i.
step() {
  local t=${pat[i]}
  nu=${t%%:*}; t=${t#*:}
  pw=${t%%:*}; bat=${t#*:}
  if [ "$pw" = n ]; then pw=null; else pw="\"$pw\""; fi
  case $bat in t) bat=true ;; f) bat=false ;; *) bat=null ;; esac
}

step
if [ "$mode" = no_dxgi ]; then
  printf '{"v":2,"ts":1700000000000,"platform":"windows","source":"dxgi","sampleMs":0,"procDetail":false,"onBattery":null,"adapters":[],"processes":[]}\n'
else
  printf '{"v":2,"ts":1700000000000,"platform":"windows","source":"dxgi","sampleMs":0,"procDetail":false,"onBattery":%s,"adapters":[%s,"util":null,"engines":{},"memUsedMB":null,"memSharedMB":null,"memTotalMB":null,"memSharedTotalMB":8192,"power":null,"top":null},%s,"util":null,"engines":{},"memUsedMB":null,"memSharedMB":null,"memTotalMB":8192,"memSharedTotalMB":8192,"power":%s,"top":null}],"processes":[]}\n' \
    "$bat" "$ig" "$dg" "$pw"
fi
if [ "$mode" = exit_early ]; then
  exit 3
fi

while :; do
  step
  k=$((k + 1))
  ts=$((1700000000000 + k * 1000))
  if [ "$mode" = no_dxgi ]; then
    printf '{"v":2,"ts":%d,"platform":"windows","source":"pdh","sampleMs":1,"procDetail":false,"onBattery":null,"adapters":[],"processes":[]}\n' "$ts"
    if [ $k = 1 ]; then
      printf '{"diag":{"dxgi":[],"counterLuids":[],"notes":[]}}\n'
    fi
  else
    iu=$(( (k * 7) % 40 ))
    p=''
    if [ $procs = 1 ]; then
      c=$(( k % 12 + 1 ))
      for ((j = 0; j < c; j++)); do
        p+="${p:+,}{\"pid\":$((4000 + j)),\"name\":\"app-$j\",\"util\":$((j % 5)),\"memMB\":$((j * 16))}"
      done
    fi
    detail=false
    [ $procs = 1 ] && detail=true
    printf '{"v":2,"ts":%d,"platform":"windows","source":"pdh","sampleMs":1,"procDetail":%s,"onBattery":%s,"adapters":[%s,"util":%d,"engines":{"3D":%d,"Copy":0,"VideoDecode":%d},"memUsedMB":null,"memSharedMB":%d,"memTotalMB":null,"memSharedTotalMB":8192,"power":null,"top":null},%s,"util":%d,"engines":{"3D":%d},"memUsedMB":%d,"memSharedMB":2,"memTotalMB":8192,"memSharedTotalMB":8192,"power":%s,"top":null}],"processes":[%s]}\n' \
      "$ts" "$detail" "$bat" "$ig" "$iu" "$iu" $((k % 3)) $((900 + iu)) "$dg" "$nu" "$nu" $((300 + nu)) "$pw" "$p"
    if [ $k = 1 ]; then
      printf '{"diag":{"dxgi":[{"id":0,"name":"Generic Integrated GPU","luid":"0x1001","vramMB":128,"hidden":false,"inCounters":true},{"id":1,"name":"Generic NVIDIA GPU","luid":"0x2002","vramMB":8192,"hidden":false,"inCounters":true},{"id":2,"name":"Microsoft Basic Render Driver","luid":"0x3003","vramMB":0,"hidden":true,"inCounters":true}],"counterLuids":["0x1001","0x2002","0x3003"],"notes":[]}}\n'
    fi
  fi
  if [ "$mode" = crash ] && [ $k -ge "$crash_after" ]; then
    exit 1
  fi
  i=$(( (i + 1) % n ))
  if read -r -t "$pace" cmd; then
    case $cmd in
      "processes 1") procs=1 ;;
      "processes 0") procs=0 ;;
    esac
  elif [ $? -le 128 ]; then
    # End of stdin: the plugin stopped the helper.
    exit 0
  fi
done
