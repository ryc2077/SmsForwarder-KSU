#!/bin/bash
# 编译 Root 守护进程 dex，并把 KSU 模块文件打包进 APK assets。
# 在 build-ksu.yml 里、gradle assembleDebug 之前执行。
# 产物：app/src/main/assets/ksu-daemon/{daemon.dex, module.prop, service.sh}
set -e
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ASSETS="$ROOT/app/src/main/assets/ksu-daemon"
mkdir -p "$ASSETS" /tmp/daemon-classes

echo "=== compile SmsDaemon.java ==="
javac -encoding UTF-8 -d /tmp/daemon-classes "$ROOT/daemon/src/ksu/daemon/SmsDaemon.java"
find /tmp/daemon-classes -name "*.class"

echo "=== locate d8 ==="
ANDROID_HOME="${ANDROID_HOME:-/usr/local/lib/android/sdk}"
D8=$(find "$ANDROID_HOME/build-tools" -name d8 -type f 2>/dev/null | sort -V | tail -1 || true)
if [ -z "$D8" ]; then
  echo "d8 not found, try installing build-tools via sdkmanager..."
  CMDLINE_TOOLS=$(find "$ANDROID_HOME/cmdline-tools" -name sdkmanager -type f 2>/dev/null | head -1 || true)
  if [ -n "$CMDLINE_TOOLS" ]; then
    yes | "$CMDLINE_TOOLS" --licenses >/dev/null 2>&1 || true
    yes | "$CMDLINE_TOOLS" "build-tools;33.0.1" "platforms;android-33" >/dev/null
    D8=$(find "$ANDROID_HOME/build-tools" -name d8 -type f 2>/dev/null | sort -V | tail -1 || true)
  fi
fi
[ -n "$D8" ] || { echo "ERROR: d8 not found"; exit 1; }
echo "d8=$D8"

echo "=== package classes into jar (d8 does not accept a raw classes dir) ==="
rm -f /tmp/daemon-classes.jar
(cd /tmp/daemon-classes && jar cf /tmp/daemon-classes.jar .)

echo "=== build daemon.dex (d8 --output must be a directory, not a .dex file) ==="
rm -rf /tmp/daemon-dex-out && mkdir -p /tmp/daemon-dex-out
"$D8" --min-api 26 --output /tmp/daemon-dex-out /tmp/daemon-classes.jar
cp /tmp/daemon-dex-out/classes.dex "$ASSETS/daemon.dex"

echo "=== stage module files ==="
cp "$ROOT/daemon/module/module.prop" "$ROOT/daemon/module/service.sh" "$ASSETS/"
ls -l "$ASSETS/"
[ -s "$ASSETS/daemon.dex" ] || { echo "ERROR: daemon.dex empty"; exit 1; }
[ -s "$ASSETS/module.prop" ] || { echo "ERROR: module.prop missing"; exit 1; }
[ -s "$ASSETS/service.sh" ] || { echo "ERROR: service.sh missing"; exit 1; }
echo "daemon.dex built OK"
