#!/system/bin/sh
# SPDX-License-Identifier: AGPL-3.0-only
C="app_process / VdPoc client"
export CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex
i=0
while [ $i -lt 20 ]; do
  i=$((i+1))
  P=$(pidof com.autonavi.minimap)
  U=$(stat -c %u /proc/$P); FZ=$(cat /sys/fs/cgroup/apps/uid_$U/pid_$P/cgroup.freeze 2>/dev/null)
  ST=$(grep State /proc/$P/status 2>/dev/null | tr -s '\t ' ' ')
  D=$(pidof app_process | tr ' ' ',')
  W=$(dumpsys power | grep -m1 -E '^  mWakefulness=')
  $C "swipe 640 250 800 450 300" >/dev/null 2>&1
  sleep 1
  S=$($C stat 2>&1)
  echo "$(date +%T) i=$i amap=$P freeze=$FZ $ST | $S | $W | app_process=$D"
  sleep 14
done
echo DONE
