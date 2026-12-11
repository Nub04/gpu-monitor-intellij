#!/bin/bash
# Stands in for nvidia-smi in the soak (src/test/kotlin/com/nubaid/gpumonitor/soak).
# With -lms: a row per GPU after each pause until it is ended, as the
# long-running reader next to the helper uses it. Without: one answer and
# exit, as the Linux poller calls it; about one call in 97 fails (exit 1),
# so the poller's back-off is used too. Generic values. Bash builtins only,
# so it starts no process of its own.
pace=@PACE@
loop=0
apps=0
for a in "$@"; do
  case $a in
    -lms) loop=1 ;;
    --query-compute-apps=*) apps=1 ;;
  esac
done

rows() {
  printf '0, Generic NVIDIA GPU, %d, 1, %d, 8192, %d, 7.60, 80.00, 180, 405, [N/A]\n' $((RANDOM % 60)) $((300 + RANDOM % 64)) $((45 + RANDOM % 20))
  printf '1, Generic NVIDIA GPU 2, %d, 0, 10, 6144, 60, 5.10, 70.00, 210, 405, 30\n' $((RANDOM % 10))
}

if [ $loop = 1 ]; then
  while :; do
    rows
    if read -r -t "$pace" _; then
      :
    elif [ $? -le 128 ]; then
      exit 0
    fi
  done
fi

if [ $((RANDOM % 97)) = 0 ]; then
  exit 1
fi
if [ $apps = 1 ]; then
  c=$((RANDOM % 8))
  for ((j = 0; j < c; j++)); do
    printf '%d, /opt/app/app-%d, %d\n' $((5000 + j)) "$j" $((j * 32))
  done
else
  rows
fi
exit 0
