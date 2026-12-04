#!/bin/bash
# E2E: 模拟器收到短信 -> KSU Root 守护进程 POST 到抓包服务器。
#
# 在 GitHub Runner 宿主机上跑（android-emulator-runner 的 script），不是在模拟器里跑。
# 守护进程按生产方式拉起：service.sh 里那条 app_process 命令原样照抄，
# 但必须从 App 的 cgroup 里启动（见第 3 步的 launch-in-app-cgroup.sh），
# 否则 force-stop 的测试没有意义——直接从 adb shell 拉起的守护进程本来
# 就不在 App 的组里，强停根本杀不到它。
# 抓包服务器只记 POST，不碰真实服务端；daemon.conf 里的 Webhook 是
# http://10.0.2.2:<端口>/sms（模拟器访问宿主机的固定地址）。
set -u
exec > >(tee /tmp/e2e-script.log) 2>&1

PORT=18080
CAPTURE_LOG=/tmp/e2e-capture.log
DAEMON_LOG=/tmp/e2e-daemon.log
SERVER_PID=""
FAIL=0

fail() { echo "E2E FAIL: $*"; FAIL=1;}

finish() {
echo "=== pulling daemon.log ==="
adb pull /data/adb/smsforwarder-ksu/daemon.log "$DAEMON_LOG" 2>/dev/null || echo "(daemon.log not found)"
if [ -f "$DAEMON_LOG" ]; then
echo "--- daemon trigger mode (WatchService vs polling fallback) ---"
grep -E "WatchService|watching" "$DAEMON_LOG" || echo "(no WatchService line in log)"
echo "--- daemon.log tail ---"
tail -n 30 "$DAEMON_LOG"
fi
[ -n "$SERVER_PID" ] && kill "$SERVER_PID" 2>/dev/null || true
if [ "$FAIL" -ne 0 ]; then
  echo "--- diagnostics: is the SMS actually in the inbox? (direct content query, same args as the daemon) ---"
  adb shell "cat /data/adb/smsforwarder-ksu/last_id 2>/dev/null; echo '(last_id above)'"
  adb shell "content query --uri content://sms/inbox --projection _id:address:body:date:type:subscription_id --sort 'date ASC'; echo CONTENT_EXIT=\$?" || true
fi
if [ "$FAIL" -eq 0 ]; then echo "E2E RESULT: PASS"; else echo "E2E RESULT: FAIL"; fi
exit "$FAIL"
}
trap finish EXIT

daemon_alive() {
local pid
pid=$(adb shell cat /data/adb/smsforwarder-ksu/daemon.pid 2>/dev/null | tr -d '\r' | tr -d ' ')
[ -n "$pid" ] && adb shell "[ -d /proc/$pid ]" 2>/dev/null
}

wait_for_log() { # $1=pattern $2=timeout_sec
local pattern="$1" timeout="$2" waited=0
while [ "$waited" -lt "$timeout" ]; do
if adb shell cat /data/adb/smsforwarder-ksu/daemon.log 2>/dev/null | grep -q "$pattern"; then
return 0
fi
sleep 2
waited=$((waited + 2))
done
return 1
}

echo "=== 1. start capture server on:$PORT ==="
rm -f "$CAPTURE_LOG"
# 输出重定向到文件，不继承脚本的 tee 管道：否则后台的抓包服务器一直占着
# 管道，脚本退出后 Runner 还要等管道关闭，job 会空转到超时（第 8 轮的教训）。
python3 e2e/capture_server.py "$PORT" "$CAPTURE_LOG" > /tmp/e2e-server.log 2>&1 &
SERVER_PID=$!
disown "$SERVER_PID" 2>/dev/null || true
for i in $(seq 1 15); do
curl -fsS "http://127.0.0.1:$PORT/__ping" >/dev/null 2>&1 && break
sleep 1
done
curl -fsS "http://127.0.0.1:$PORT/__ping" >/dev/null || { fail "capture server did not start"; exit 1;}
echo "capture server up (pid $SERVER_PID)"

echo "=== 2. emulator root + push daemon files ==="
adb root
adb wait-for-device
adb shell "mkdir -p /data/adb/modules/smsforwarder-daemon /data/adb/smsforwarder-ksu"
adb push /tmp/e2e/daemon.dex /data/adb/modules/smsforwarder-daemon/daemon.dex || { fail "push daemon.dex"; exit 1;}
# service.sh / module.prop 也要推过去：第 8 轮只推了 dex 和 conf，service.sh
# 不存在，守护进程根本没拉起来。模块文件直接用仓库里的（与 APK assets 里的
# 是同一份，build-daemon.sh 就是从 daemon/module/ 拷进 assets 的）。
adb push daemon/module/service.sh /data/adb/modules/smsforwarder-daemon/service.sh || { fail "push service.sh"; exit 1;}
adb push daemon/module/module.prop /data/adb/modules/smsforwarder-daemon/module.prop || { fail "push module.prop"; exit 1;}
cat > /tmp/e2e-daemon.conf <<EOF
webhook_url=http://10.0.2.2:$PORT/sms
method=POST
device_mark=e2e-test
poll_sec=10
EOF
adb push /tmp/e2e-daemon.conf /data/adb/smsforwarder-ksu/daemon.conf || { fail "push daemon.conf"; exit 1;}
adb shell "chmod 755 /data/adb/modules/smsforwarder-daemon/daemon.dex /data/adb/modules/smsforwarder-daemon/service.sh; chmod 600 /data/adb/smsforwarder-ksu/daemon.conf"

echo "=== 3. install App, launch it, start daemon INSIDE the App's cgroup ==="
# 守护进程必须从 App 的 cgroup 里启动，才算复现真机安装路径（App 经 su 拉起
# service.sh，子进程继承 App 的 cgroup）。模拟器上没有 KSU 的 su，run-as 调
# su 也会被 AOSP 的 su 拒绝，所以用 e2e/launch-in-app-cgroup.sh：root 把自己
# 写进 App 的 cgroup.procs 再 exec service.sh，初始条件完全相同。
adb install -r /tmp/e2e/app.apk || { fail "adb install app.apk"; exit 1;}
adb shell monkey -p cn.ppps.forwarder.ksu -c android.intent.category.LAUNCHER 1 || { fail "launch App"; exit 1;}
sleep 5
adb shell "ls -l /system/bin/app_process*" || { fail "app_process missing"; exit 1; }
echo "--- pre-flight: can app_process even run on this emulator? ---"
adb shell "cat /proc/meminfo | head -4"
# 注意：不要用不存在的类测 runtime——ART 在 JNI 注册阶段找不到类会直接
# abort（SIGABRT，第 13 轮已证实），那是 ART 的固有行为，不是 bug。
# runtime 能不能起来，由下面 service.sh + daemon_alive 直接证明。
adb push e2e/launch-in-app-cgroup.sh /data/local/tmp/launch-in-app-cgroup.sh || { fail "push launcher wrapper"; exit 1;}
adb shell "sh /data/local/tmp/launch-in-app-cgroup.sh" || { fail "launch-in-app-cgroup.sh failed"; exit 1;}
# TCG 下 app_process 启动很慢（第 9 轮 30 秒就判死刑，daemon.log 还是空的，
# 说明 JVM 还没跑到 main），等 180 秒，每 5 秒查一次 pid。
echo "waiting for daemon to come up (TCG is slow, up to 180s)..."
START=$(date +%s)
ALIVE=0
while [ $(( $(date +%s) - START )) -lt 180 ]; do
  if daemon_alive; then ALIVE=1; break; fi
  sleep 5
done
if [ "$ALIVE" -eq 0 ]; then
  echo "--- diagnostics: daemon never came up ---"
  adb shell "ls -la /data/adb/smsforwarder-ksu/ /data/adb/modules/smsforwarder-daemon/"
  adb shell "ps -A | grep -E 'app_process|ksu' || echo '(no app_process in ps)'"
  adb shell "cat /data/adb/smsforwarder-ksu/daemon.log; echo '(end of daemon.log)'"
  echo "--- diagnostics: who killed it? (LMK/OOM leaves traces in dmesg) ---"
  adb shell "cat /proc/meminfo | head -4"
  adb shell "dmesg 2>/dev/null | grep -iE 'lowmemory|killed process|oom|app_process' | tail -20 || echo '(no LMK/OOM lines in dmesg)'"
  adb shell "logcat -d -b events 2>/dev/null | grep -i kill | tail -10 || echo '(no kill lines in logcat events)'"
  echo "--- diagnostics: frozen daemon? cgroup + status + wchan + freezer states ---"
  DPID=$(adb shell "ps -A | grep app_process | awk '{print \$2}'" 2>/dev/null | tr -d '\r' | head -1)
  if [ -n "$DPID" ]; then
    adb shell "echo '== /proc/$DPID/cgroup =='; cat /proc/$DPID/cgroup; echo '== status =='; grep -E '^(State|SigBlk|SigIgn|SigCgt):' /proc/$DPID/status; echo '== wchan =='; cat /proc/$DPID/wchan 2>/dev/null; echo; echo '== kernel stack =='; cat /proc/$DPID/stack 2>/dev/null | head -15" || true
    adb shell "echo '== freezer states =='; for f in \$(find /dev/freezer /sys/fs/cgroup /dev/cgroup -name freezer.state 2>/dev/null); do echo \"\$f: \$(cat \$f)\"; done; echo '== cgroup2 freeze =='; for f in \$(find /dev/cg2_bpf /sys/fs/cgroup -name cgroup.freeze 2>/dev/null); do echo \"\$f: \$(cat \$f)\"; done" || true
  else
    echo "(no app_process pid found for freeze diagnostics)"
  fi
  echo "--- foreground smoke run (60s) to see the startup error ---"
  # 绝不能挂住 job：第 20 轮里 app_process 在启动阶段就被冻住，timeout 60 发
  # SIGTERM 递不到被冻住的进程上，adb shell 挂了 45 分钟直到 job 超时被取消。
  # 所以模拟器内 timeout 加 -k（60 秒后 SIGKILL），Runner 侧再包一层 timeout 180 兜底。
  timeout 180 adb shell "CLASSPATH=/data/adb/modules/smsforwarder-daemon/daemon.dex timeout -k 10 60 app_process /system/bin ksu.daemon.SmsDaemon; echo SMOKE_EXIT_CODE=\$?" || echo "smoke run aborted (adb shell killed after 180s)"
  echo "--- full kernel + system logs for post-mortem (uploaded as artifacts) ---"
  adb shell "dmesg" > /tmp/e2e-dmesg.log 2>/dev/null || true
  adb shell "logcat -d" > /tmp/e2e-logcat.log 2>/dev/null || true
  adb shell "logcat -d -b crash" > /tmp/e2e-logcat-crash.log 2>/dev/null || true
  fail "daemon did not stay alive"
  exit 1
fi
echo "daemon alive: pid=$(adb shell cat /data/adb/smsforwarder-ksu/daemon.pid | tr -d '\r')"
wait_for_log "daemon started" 60 || { fail "daemon.log has no 'daemon started'"; exit 1;}
echo "--- assert cgroup escape: daemon must have moved out of the App's cgroup ---"
wait_for_log "moved out of app cgroup" 60 || { fail "daemon did not escape app cgroup (no 'moved out of app cgroup' in daemon.log)"; exit 1;}
APP_UID=$(adb shell "stat -c %u /data/data/cn.ppps.forwarder.ksu" 2>/dev/null | tr -d '\r')
DAEMON_PID=$(adb shell cat /data/adb/smsforwarder-ksu/daemon.pid | tr -d '\r' | tr -d ' ')
[ -n "$APP_UID" ] && [ -n "$DAEMON_PID" ] || { fail "cannot determine app uid / daemon pid for cgroup check"; exit 1;}
if adb shell "cat /proc/$DAEMON_PID/cgroup" 2>/dev/null | grep -q "uid_$APP_UID"; then
  echo "--- daemon cgroup (still in App cgroup!) ---"
  adb shell "cat /proc/$DAEMON_PID/cgroup"
  fail "daemon still in App cgroup after escape (uid_$APP_UID in /proc/$DAEMON_PID/cgroup)"
  exit 1
fi
echo "daemon escaped App cgroup (uid_$APP_UID not in its cgroup)"
echo "--- daemon.log so far ---"
adb shell cat /data/adb/smsforwarder-ksu/daemon.log

echo "=== 4. send SMS 1 ==="
adb emu sms send 10086 "您的验证码是 123456" || { fail "adb emu sms send failed"; exit 1;}
echo "waiting for POST #1..."
python3 e2e/check_posts.py --log "$CAPTURE_LOG" --expect "10086:123456" --wait 150 || { fail "POST #1 missing/wrong"; exit 1;}

echo "=== 5. duplicate check: 60s quiet window ==="
sleep 60
python3 e2e/check_posts.py --log "$CAPTURE_LOG" --expect "10086:123456" --wait 5 || { fail "duplicate POST detected"; exit 1;}
daemon_alive || { fail "daemon died after SMS 1"; exit 1;}
echo "no duplicates, daemon still alive"

echo "=== 6. force-stop App, send SMS 2 (daemon must survive — required, not bonus) ==="
adb shell am force-stop cn.ppps.forwarder.ksu
adb emu sms send 10086 "您的验证码是 654321" || { fail "adb emu sms send #2 failed"; exit 1;}
echo "waiting for POST #2 (daemon must forward with App force-stopped)..."
python3 e2e/check_posts.py --log "$CAPTURE_LOG" --expect "10086:123456,10086:654321" --wait 150 || { fail "POST #2 missing/wrong (daemon did not survive force-stop)"; exit 1;}
daemon_alive || { fail "daemon died after SMS 2"; exit 1;}

echo "=== 7. daemon.log tail ==="
adb shell cat /data/adb/smsforwarder-ksu/daemon.log
echo "ALL E2E CHECKS PASSED"
exit 0
