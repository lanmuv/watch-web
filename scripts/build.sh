#!/bin/sh
# 开发机上执行：把源码同步到构建服务器并构建。服务器内存小，不能和别的 Gradle 或模拟器同时跑。
# 用法：scripts/build.sh [Arm64|Arm32|X86 ...]   默认两种手表架构；X86 只给模拟器用
#       scripts/build.sh test                    单元测试
# 签名密钥只在服务器 /root/legado-watch-signing（与腕上阅读共用），不进仓库。
set -e
cd "$(dirname "$0")/.."
R=/root/watch-web-build
[ $# -gt 0 ] || set -- Arm64 Arm32
if [ "$*" = test ]; then
  TASKS=testArm64ReleaseUnitTest
else
  TASKS=""
  for abi in "$@"; do TASKS="$TASKS assemble${abi}Release"; done
  [ "$*" != X86 ] || TASKS="$TASKS -PwatchFast" # 模拟器用的不混淆，快一些
fi
git ls-files -co --exclude-standard | while read -r f; do [ ! -f "$f" ] || printf '%s\n' "$f"; done | tar czf - -T - \
  | ~/bsh "mkdir -p $R && rm -rf $R/src && cd $R && tar xzf - && printf 'sdk.dir=/opt/android-sdk\n' > local.properties"
~/bsh "if pgrep -f '[G]radleWrapperMain|[g]radle-wrapper.jar' >/dev/null || pgrep -f '[q]emu-system' >/dev/null; then echo '服务器上有别的构建或模拟器在跑，先等它结束'; exit 1; fi
  cd $R && export ANDROID_HOME=/opt/android-sdk && . /root/legado-watch-signing/env && \
  sh ./gradlew --console=plain --max-workers=2 '-Dorg.gradle.jvmargs=-Xmx2200m -XX:MaxMetaspaceSize=500m' $TASKS > /tmp/watch-web.log 2>&1; rc=\$?
  sh ./gradlew --stop >/dev/null 2>&1
  grep -E '^e: |^w: file|error:|FAILED|What went wrong|BUILD|^> [^T]|Caused by' /tmp/watch-web.log | head -60
  ls -l build/outputs/apk/*/release/*.apk; exit \$rc"
