#!/bin/bash
# Stands in for gpu-collector.ps1 under powershell.exe in the soak
# (src/test/kotlin/com/nubaid/gpumonitor/soak): one line in the PowerShell
# collector's format after each pause, with the process table, until it is
# ended. Generic values. Bash builtins only, so it starts no process of its own.
pace=@PACE@
k=0
while :; do
  k=$((k + 1))
  iu=$(( (k * 7) % 40 ))
  nu=$(( (k * 3) % 60 ))
  c=$(( k % 12 + 1 ))
  p=''
  for ((j = 0; j < c; j++)); do
    p+="${p:+,}{\"pid\":$((6000 + j)),\"name\":\"app-$j\",\"util\":$((j % 5)),\"memMB\":$((j * 16))}"
  done
  printf '{"ts":%d,"platform":"windows","adapters":[{"id":0,"name":"Generic Integrated GPU","vendor":"intel","integrated":true,"util":%d,"engines":{"3d":%d},"memUsedMB":0,"memSharedMB":%d,"memTotalMB":null,"memUtil":null,"tempC":null,"powerW":null,"powerLimitW":null,"coreClockMHz":null,"memClockMHz":null,"fanPct":null,"driver":"1.0","source":"dxgi+perf-counters"},{"id":1,"name":"Generic NVIDIA GPU","vendor":"nvidia","integrated":false,"util":%d,"engines":{},"memUsedMB":%d,"memSharedMB":2,"memTotalMB":8192,"memUtil":0,"tempC":%d,"powerW":7.6,"powerLimitW":null,"coreClockMHz":180,"memClockMHz":405,"fanPct":null,"driver":"1.0","source":"dxgi+nvml+perf-counters"}],"processes":[%s],"sampleMs":3}\n' \
    $((1700000000000 + k * 2000)) "$iu" "$iu" $((900 + iu)) "$nu" $((300 + nu)) $((45 + nu / 4)) "$p"
  if read -r -t "$pace" _; then
    :
  elif [ $? -le 128 ]; then
    exit 0
  fi
done
