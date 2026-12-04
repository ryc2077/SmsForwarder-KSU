#!/system/bin/sh
# E2E 专用启动器：把自己移进 App 的 cgroup，再拉起 service.sh。
#
# 目的：复现真机上“App 经 su 拉起守护进程”的初始条件——守护进程启动时
# 处在 App 的 cgroup 里（子进程继承父进程的 cgroup），之后它的
# escapeAppCgroup() 必须自己移出去；否则 am force-stop 按 UID 杀组时会
# 把它连带杀掉。
#
# 模拟器上没有 KSU 的 su，run-as 调 su 也会被 AOSP 的 su 拒绝（只允许
# shell/root 用户），所以不用 run-as + su：改用 root 直接把本进程写进
# App 的 cgroup.procs，初始条件完全相同。
#
# 模拟器上 cgroup 的挂载点/路径格式因版本而异（v2 统一层级、v1 各控制器
# 分层），所以不硬编码路径：先从 /proc/mounts 找出所有 cgroup/cgroup2
# 挂载点，再按 /proc/<app-pid>/cgroup 里的路径逐个直接试写（不先判 -w，
# -w 在某些挂载上会误判），写进哪个就说明进了 App 的组。失败时先打印
# 诊断信息（id、App 的 cgroup、挂载点）再退出，方便在日志里定位。
#
# 用法：先装好 App 并启动它，再执行：
#   adb shell "sh /data/local/tmp/launch-in-app-cgroup.sh"
# 本脚本最后 exec service.sh（同一 pid，仍在 App 的组里）。

APP_PKG=cn.ppps.forwarder.ksu

# App 主进程 pid（cmdline 第一项就是完整包名；comm 只留 15 字符，pidof 不可靠）
APP_PID=""
for c in /proc/[0-9]*/cmdline; do
  if grep -qa "$APP_PKG" "$c" 2>/dev/null; then
    APP_PID=$(echo "$c" | awk -F/ '{print $3}')
    break
  fi
done
if [ -z "$APP_PID" ]; then
  echo "no app process for $APP_PKG (is the App installed and running?)"
  exit 1
fi
echo "app pid=$APP_PID"

echo "--- cgroup diagnostics (id / app cgroup / mounts) ---"
id
cat /proc/$APP_PID/cgroup
awk '$3 ~ /^cgroup/ {print "mount:", $2, $3}' /proc/mounts
ls /sys/fs/cgroup 2>/dev/null | head -20
ls /dev/cgroup 2>/dev/null | head -20

ME=$$
MOVED=0

try_one() {
  # $1 = cgroup.procs 候选路径；存在才直接试写（不先判 -w，-w 在某些挂载上会误判），
  # 写成功返回 0
  if [ -e "$1" ]; then
    if echo "$ME" > "$1" 2>/dev/null; then
      echo "moved $$ into $1"
      return 0
    fi
    echo "write failed (exists but not writable?): $1"
  fi
  return 1
}

# 候选挂载点：先读 /proc/mounts 找真实挂载（v2 统一层级、v1 各控制器分层、
# 挂载点可能是 /sys/fs/cgroup 也可能是 /dev/cgroup，甚至别的路径），
# 再补两个常见硬编码路径兜底。
MNTS="$(awk '$3 ~ /^cgroup/ {print $2}' /proc/mounts)"

move_into_app_cgroup() {
  # $1 = 优先级：0 只试含 uid_ 的按组路径（如 cpuacct 的 /uid_10130/pid_2700，
  # 强行停止按 UID 杀组用的就是这一条）；1 试其它非根路径；2 才试根路径。
  # 必须分轮：上一版按挂载点顺序试，/dev/blkio 的根路径 / 一写就成功停下，
  # 但那根本不是 App 的组，复现就失真了。
  for mnt in $MNTS /sys/fs/cgroup /dev/cgroup; do
    [ "$MOVED" -eq 1 ] && return 0
    # /proc/<pid>/cgroup 每行格式：层级:控制器:路径
    for line in $(cat /proc/$APP_PID/cgroup); do
      [ "$MOVED" -eq 1 ] && return 0
      rest=${line#*:}
      ctrls=${rest%%:*}
      path=${rest#*:}
      [ -n "$path" ] || continue
      case "$1" in
        0) case "$path" in *uid_*) ;; *) continue;; esac;;
        1) [ "$path" = "/" ] && continue
           case "$path" in *uid_*) continue;; esac;;
        *) ;;
      esac
      first_ctrl=${ctrls%%,*}
      if try_one "$mnt$path/cgroup.procs"; then MOVED=1; return 0; fi
      if [ -n "$first_ctrl" ]; then
        if try_one "$mnt/$first_ctrl$path/cgroup.procs"; then MOVED=1; return 0; fi
      fi
    done
  done
  return 1
}

move_into_app_cgroup 0
[ "$MOVED" -eq 0 ] && move_into_app_cgroup 1
[ "$MOVED" -eq 0 ] && move_into_app_cgroup 2
if [ "$MOVED" -eq 0 ]; then
  echo "FAILED to move into app cgroup (no writable cgroup.procs found)"
  exit 1
fi
exec sh /data/adb/modules/smsforwarder-daemon/service.sh
