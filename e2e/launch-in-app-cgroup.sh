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

ME=$$
MOVED=0
# /proc/<pid>/cgroup 每行格式：层级:控制器:路径
for line in $(cat /proc/$APP_PID/cgroup); do
  hier=${line%%:*}
  rest=${line#*:}
  ctrls=${rest%%:*}
  path=${rest#*:}
  [ -n "$path" ] || continue
  first_ctrl=${ctrls%%,*}
  for procs in "/sys/fs/cgroup$path/cgroup.procs" "/sys/fs/cgroup/$first_ctrl$path/cgroup.procs" "/dev/cgroup$path/cgroup.procs" "/dev/cgroup/$first_ctrl$path/cgroup.procs"; do
    if [ -w "$procs" ]; then
      if echo "$ME" > "$procs" 2>/dev/null; then
        echo "moved $$ into $procs"
        MOVED=1
      fi
    fi
  done
done
if [ "$MOVED" -eq 0 ]; then
  echo "FAILED to move into app cgroup (no writable cgroup.procs found)"
  exit 1
fi
exec sh /data/adb/modules/smsforwarder-daemon/service.sh
