#!/bin/sh
# 开发机上执行：取回 GitHub 给当前提交打好的安装包，送到服务器签名。
# 用法：scripts/sign.sh [Arm64|Arm32|X86 ...]   默认两种手表架构；X86 只给模拟器用
# 签名密钥只在服务器 /root/legado-watch-signing（与腕上阅读共用），不进仓库，也不交给 GitHub。
# 签好的放在服务器 /root/watch-web-out/wristweb-<架构>.apk。
set -e
cd "$(dirname "$0")/.."
[ $# -gt 0 ] || set -- Arm64 Arm32
[ -z "$(git status --porcelain)" ] || { echo "有没提交的改动，GitHub 上的包里没有它们"; exit 1; }
SHA=$(git rev-parse HEAD)
RUN=$(gh run list --workflow build.yml --commit "$SHA" --status success --limit 1 --json databaseId --jq '.[0].databaseId // empty')
[ -n "$RUN" ] || { echo "GitHub 上还没有这个提交的成功构建，用 gh run list 查看"; exit 1; }
DIR=$(mktemp -d)
trap 'rm -rf "$DIR"' EXIT
sign() {
  abi=$1
  low=$(echo "$abi" | tr 'A-Z' 'a-z')
  gh run download "$RUN" -n "apk-$abi" -D "$DIR/$abi"
  APK=$(find "$DIR/$abi" -name '*.apk')
  # 传完再签，签好再换掉旧的
  ~/bsh "set -e; mkdir -p /root/watch-web-out; cd /root/watch-web-out; trap 'rm -f new-$low.apk new-$low.apk.idsig' EXIT
    cat > new-$low.apk; . /root/legado-watch-signing/env
    export P=\"\$ORG_GRADLE_PROJECT_RELEASE_STORE_PASSWORD\" K=\"\$ORG_GRADLE_PROJECT_RELEASE_KEY_PASSWORD\"
    BT=\$(ls -d /opt/android-sdk/build-tools/* | sort -V | tail -1)
    \"\$BT/apksigner\" sign --ks \"\$ORG_GRADLE_PROJECT_RELEASE_STORE_FILE\" --ks-key-alias \"\$ORG_GRADLE_PROJECT_RELEASE_KEY_ALIAS\" --ks-pass env:P --key-pass env:K new-$low.apk
    mv new-$low.apk wristweb-$low.apk; ls -l wristweb-$low.apk" < "$APK"
}
# 时间都花在网络上，几个架构同时传
for abi in "$@"; do (sign "$abi"; touch "$DIR/$abi.ok") & done
wait
for abi in "$@"; do [ -e "$DIR/$abi.ok" ] || { echo "$abi 没有签成"; exit 1; }; done
