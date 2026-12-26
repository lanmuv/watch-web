#!/bin/sh
# 开发机上执行：把源码同步到构建服务器并构建。服务器内存小，不能和别的 Gradle 或模拟器同时跑。
# 用法：scripts/build.sh [Arm64|Arm32|X86 ...]   默认两种手表架构；X86 只给模拟器用
#       加上 test 同时跑单元测试，例如 scripts/build.sh test X86；加上 fast 不混淆，快一些
# 签名密钥只在服务器 /root/legado-watch-signing（与腕上阅读共用），不进仓库。
set -e
cd "$(dirname "$0")/.."
R=/root/watch-web-build
[ $# -gt 0 ] || set -- Arm64 Arm32
TASKS=""
for want in "$@"; do
  case $want in
  test) TASKS="$TASKS testX86DebugUnitTest" ;;
  fast) TASKS="$TASKS -PwatchFast" ;;
  *) TASKS="$TASKS assemble${want}Release" ;;
  esac
done
# 先传到自己的临时目录，拿到锁以后才换掉源码：别的构建可能正在用
NEW=$(~/bsh "mktemp -d $R-new.XXXXXX")
git ls-files -co --exclude-standard | while read -r f; do [ ! -f "$f" ] || printf '%s\n' "$f"; done | tar czf - -T - \
  | ~/bsh "tar xzf - -C $NEW" || { ~/bsh "rm -rf $NEW"; exit 1; }
# 服务器由几个项目共用，靠这个目录排队；拿不到就等
~/bsh "trap 'rm -rf $NEW' EXIT
  until mkdir /root/build-lock 2>/dev/null; do echo \"等待：\$(cat /root/build-lock/owner 2>/dev/null)\"; sleep 20; done
  trap 'rm -rf $NEW /root/build-lock' EXIT; echo 'watch-web 构建' > /root/build-lock/owner
  mkdir -p $R && rm -rf $R/src && cp -a $NEW/. $R/ && printf 'sdk.dir=/opt/android-sdk\n' > $R/local.properties || exit 1
  cd $R && export ANDROID_HOME=/opt/android-sdk && . /root/legado-watch-signing/env && \
  sh ./gradlew --console=plain --max-workers=2 '-Dorg.gradle.jvmargs=-Xmx2200m -XX:MaxMetaspaceSize=500m' $TASKS > /tmp/watch-web.log 2>&1; rc=\$?
  sh ./gradlew --stop >/dev/null 2>&1
  grep -E '^e: |^w: file|error:|FAILED|What went wrong|BUILD|^> [^T]|Caused by' /tmp/watch-web.log | head -60
  ls -l build/outputs/apk/*/release/*.apk; exit \$rc"
