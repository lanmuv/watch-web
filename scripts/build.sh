#!/bin/sh
# 开发机上执行：把源码同步到构建服务器并构建。服务器内存小，不能和别的 Gradle 或模拟器同时跑。
# 用法：scripts/build.sh [Arm64|Arm32|X86 ...]   默认两种手表架构；X86 只给模拟器用
#       加上 test 同时跑单元测试，例如 scripts/build.sh test X86
# 签名密钥只在服务器 /root/legado-watch-signing（与腕上阅读共用），不进仓库。
set -e
cd "$(dirname "$0")/.."
R=/root/watch-web-build
[ $# -gt 0 ] || set -- Arm64 Arm32
TASKS=""
FAST=-PwatchFast # 只给模拟器用的不混淆，快一些
for want in "$@"; do
  case $want in
  test) TASKS="$TASKS testX86DebugUnitTest" ;;
  X86) TASKS="$TASKS assembleX86Release" ;;
  *) TASKS="$TASKS assemble${want}Release"; FAST="" ;;
  esac
done
TASKS="$TASKS $FAST"
git ls-files -co --exclude-standard | while read -r f; do [ ! -f "$f" ] || printf '%s\n' "$f"; done | tar czf - -T - \
  | ~/bsh "mkdir -p $R && rm -rf $R/src && cd $R && tar xzf - && printf 'sdk.dir=/opt/android-sdk\n' > local.properties"
# 服务器由几个项目共用，靠这个目录排队；拿不到就等
~/bsh "until mkdir /root/build-lock 2>/dev/null; do echo \"等待：\$(cat /root/build-lock/owner 2>/dev/null)\"; sleep 20; done
  echo 'watch-web 构建' > /root/build-lock/owner; trap 'rm -rf /root/build-lock' EXIT
  cd $R && export ANDROID_HOME=/opt/android-sdk && . /root/legado-watch-signing/env && \
  sh ./gradlew --console=plain --max-workers=2 '-Dorg.gradle.jvmargs=-Xmx2200m -XX:MaxMetaspaceSize=500m' $TASKS > /tmp/watch-web.log 2>&1; rc=\$?
  sh ./gradlew --stop >/dev/null 2>&1
  grep -E '^e: |^w: file|error:|FAILED|What went wrong|BUILD|^> [^T]|Caused by' /tmp/watch-web.log | head -60
  ls -l build/outputs/apk/*/release/*.apk; exit \$rc"
