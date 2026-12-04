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

# 先把本脚本自己移出 App 的 cgroup，再拉起守护进程——守护进程一出生
# 就不在 App 的组里，不用等它自己跑到 main() 才逃逸。fix2 的教训：第 20
# 轮 E2E 里守护进程在 ART 启动阶段就被冻住，daemon.log 还是 0 字节，自己
# 的逃逸代码根本没机会跑。从 /proc/mounts 找所有 cgroup/cgroup2 挂载点，
# 逐个把自己写进该层级的根；/sys/fs/cgroup 下的子目录就是各控制器的层级
# 根（v1 布局），也都移一遍。开机时本脚本由 init 拉起，本来就在根组里，
# 这步是空操作。写失败不报错、不退出。
for mnt in $(awk '$3 ~ /^cgroup/ {print $2}' /proc/mounts 2>/dev/null) /sys/fs/cgroup /dev/cgroup; do
  echo "$$" > "$mnt/cgroup.procs" 2>/dev/null
done
for sub in /sys/fs/cgroup/*/ /dev/cgroup/*/; do
  [ -d "$sub" ] && echo "$$" > "${sub}cgroup.procs" 2>/dev/null
done
echo "service.sh: shell pid=$$ escaped to root cgroups, launching daemon" >> "$LOG_FILE" 2>/dev/null

# 后台拉起守护进程（独立进程，不依赖 App；输出进 daemon.log）。
# 必须用 setsid 新开会话：App 经 su 拉起时守护进程会留在 App 的进程组/会话里，
# 强行停止按 UID 杀组会连带杀掉它；setsid 让它脱离 App 的会话（cgroup 逃逸
# 由上面本脚本先做一次，守护进程自己在启动时再做一次，见 SmsDaemon.escapeAppCgroup）。
if command -v setsid >/dev/null 2>&1; then
  setsid sh -c "CLASSPATH=$DEX app_process /system/bin ksu.daemon.SmsDaemon >> '$LOG_FILE' 2>&1" >/dev/null 2>&1 &
else
  nohup sh -c "CLASSPATH=$DEX app_process /system/bin ksu.daemon.SmsDaemon >> '$LOG_FILE' 2>&1" >/dev/null 2>&1 &
fi
exit 0
