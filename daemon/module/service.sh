#!/system/bin/sh
# SmsForwarder Root 守护进程：KSU 模块 service.sh，开机时拉起守护进程。
# 幂等：守护进程已在跑就直接退出，不会拉起第二个。
MODDIR=${0%/*}
STATE_DIR=/data/adb/smsforwarder-ksu
LOG_FILE="$STATE_DIR/daemon.log"
PID_FILE="$STATE_DIR/daemon.pid"
DEX=/data/adb/modules/smsforwarder-daemon/daemon.dex

if [ -f "$PID_FILE" ]; then
  OLD_PID=$(cat "$PID_FILE" 2>/dev/null)
  if [ -n "$OLD_PID" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    exit 0
  fi
fi

[ -f "$DEX" ] || exit 1
mkdir -p "$STATE_DIR"

# 后台拉起守护进程（独立进程，不依赖 App；输出进 daemon.log）。
# 必须用 setsid 新开会话：App 经 su 拉起时守护进程会留在 App 的进程组/会话里，
# 强行停止按 UID 杀组会连带杀掉它；setsid 让它脱离 App 的会话（cgroup 逃逸
# 由守护进程自己在启动时做，见 SmsDaemon.escapeAppCgroup）。
if command -v setsid >/dev/null 2>&1; then
  setsid sh -c "CLASSPATH=$DEX app_process /system/bin ksu.daemon.SmsDaemon >> '$LOG_FILE' 2>&1" >/dev/null 2>&1 &
else
  nohup sh -c "CLASSPATH=$DEX app_process /system/bin ksu.daemon.SmsDaemon >> '$LOG_FILE' 2>&1" >/dev/null 2>&1 &
fi
exit 0
