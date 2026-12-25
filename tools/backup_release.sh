#!/usr/bin/env bash
#
# 【Docker 版发布备份脚本】v1  (2026-12-15 起强制规范)
#
# 用途：每次开发完成（编译通过 + 部署 + 发布闭环后）执行一次，
#       把「开源源码包 + 编译产物 jar + 完整 Git bundle」备份到手机下载目录，
#       并自动只保留最近 3 个版本，多的自动清理。
#
# 用法：
#   bash tools/backup_release.sh              # 用当前 HEAD 的版本号
#   bash tools/backup_release.sh 1.318.9      # 显式指定版本号
#   ALLBRANCHES=1 bash tools/backup_release.sh  # bundle 打包全部分支（约 99MB，默认只打 master+tag 约 35MB）
#
# 产出目录：/storage/emulated/0/Download/Docker-QiTongGateway/
#   DockerQiTongGateway-v<VER>-src.zip     开源源码（零敏感：无 jks/token/密码）
#   DockerQiTongGateway-v<VER>-jar.zip     编译产物（fatJar，可直接部署）
#   DockerQiTongGateway-v<VER>-bundle.zip  完整 Git 历史（bundle，可 git clone 还原）
#   DockerQiTongGateway-v<VER>.sha256      三者校验值
#
# 保留策略：按版本号归组，只保留最新 3 个版本的全部产物，其余自动删除。
#
set -uo pipefail

WS="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
DEST="/storage/emulated/0/Download/Docker-QiTongGateway"
KEEP=3

cd "$WS" || { echo "❌ 工作区不存在：$WS"; exit 1; }

# ---------- 1. 版本号 ----------
VER="${1:-}"
if [ -z "$VER" ]; then
  VER="$(awk -F'"' '/const val version/ {print $2; exit}' src/main/kotlin/com/qitong/gateway/model/Models.kt 2>/dev/null)"
fi
[ -z "$VER" ] && { echo "❌ 取不到版本号（Models.kt 的 version）"; exit 1; }
echo "📦 版本：v$VER"

# ---------- 2. 工作区必须干净（防止把半成品备份出去） ----------
if [ -n "$(git status --porcelain 2>/dev/null)" ]; then
  echo "⚠️  工作区不干净，先提交或确认："
  git status --short | head -10
  if [ -t 0 ]; then
    read -r -p "仍然继续备份？(y/N) " ans
    [ "$ans" = "y" ] || { echo "已取消"; exit 1; }
  else
    echo "❌ 非交互环境且工作区不干净 → 已中止（请先提交）"
    exit 1
  fi
fi

# ---------- 3. jar 必须存在且比源码新 ----------
JAR=$(ls -t build/libs/qitong-gateway-*-all.jar 2>/dev/null | head -1)
[ -z "$JAR" ] && { echo "❌ 找不到 fatJar，先编译：/root/gradle/gradle-9.1.0/bin/gradle fatJar --rerun-tasks --offline --no-daemon"; exit 1; }
if [ -n "$(find src -newer "$JAR" -name '*.kt' -print -quit 2>/dev/null)" ]; then
  echo "❌ jar 比源码旧（存在未编译的改动）→ 请先重新编译"
  exit 1
fi
echo "✅ jar：$(basename "$JAR")  $(stat -c%s "$JAR") B"

mkdir -p "$DEST"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
STAMP="$(date +%Y%m%d_%H%M%S)"

# ---------- 4. 源码包（git archive → 零敏感） ----------
mkdir -p "$TMP/src"
git archive HEAD | tar -x -C "$TMP/src" || { echo "❌ git archive 失败"; exit 1; }
rm -f "$TMP/src/qitong.jks" "$TMP/src"/*.jks 2>/dev/null
rm -rf "$TMP/src"/.git* 2>/dev/null
# 敏感扫描：只看「真实密钥赋值形态」，不误伤文档说明文字
#   · 排除文档类（.md）与 tools/（脚本自身含扫描正则）
#   · 只匹配 storePassword/keyPassword 后面紧跟引号赋值的真实写法
#   · 以及 GitHub token 的真实前缀形态
SENS=""
SENS="$SENS$(grep -rIln -E '(storePassword|keyPassword)[[:space:]]*=[[:space:]]*["'"'"][^"'"'"]+'   --include='*.kts' --include='*.gradle' --include='*.properties' --include='*.kt'   "$TMP/src" 2>/dev/null | grep -v '/tools/' || true)"
SENS="$SENS$(grep -rIln -E 'ghp_[A-Za-z0-9]{30,}|github_pat_[A-Za-z0-9_]{30,}|sk-[A-Za-z0-9]{32,}'   --include='*.kt' --include='*.kts' --include='*.properties' --include='*.json' --include='*.yaml' --include='*.yml'   "$TMP/src" 2>/dev/null | grep -v '/tools/' || true)"
SENS=$(printf '%s
' "$SENS" | sort -u | grep -v '^$' || true)
if [ -n "$SENS" ]; then
  echo "❌ 源码包检出敏感信息，已中止（不会上传）"
  printf '%s
' "$SENS" | head -5
  exit 1
fi
# 物理上再清一遭：jks / keystore 绝不进包
find "$TMP/src" \( -name '*.jks' -o -name '*.keystore' -o -name '.env' \) -delete 2>/dev/null || true
( cd "$TMP/src" && zip -qr "$TMP/src.zip" . )
echo "✅ 源码包：$(stat -c%s "$TMP/src.zip") B（$(unzip -l "$TMP/src.zip" | tail -1 | awk '{print $2}') 文件）"

# ---------- 5. 编译产物 jar ----------
cp -f "$JAR" "$TMP/build.jar"
( cd "$TMP" && zip -q build.jar.zip build.jar )
rm -f "$TMP/build.jar"
echo "✅ 产物包：$(stat -c%s "$TMP/build.jar.zip") B"

# ---------- 6. Git bundle（主干 + 本版 tag；体积只有 --all 的 1/3） ----------
# 旧写法 --all 会把所有远端分支（含 gitea/gitcode 镜像）一并打包 → 99MB。
# 实际还原只需 master + tag，35MB 足矣。需要全部分支时用 ALLBRANCHES=1。
if [ "${ALLBRANCHES:-0}" = "1" ]; then
  git bundle create "$TMP/hist.bundle" --all >/dev/null 2>&1
else
  git bundle create "$TMP/hist.bundle" master "v$VER" >/dev/null 2>&1     || git bundle create "$TMP/hist.bundle" master >/dev/null 2>&1
fi
[ -s "$TMP/hist.bundle" ] || { echo "❌ git bundle 失败"; exit 1; }
( cd "$TMP" && zip -q hist.bundle.zip hist.bundle )
rm -f "$TMP/hist.bundle"
echo "✅ 历史包：$(stat -c%s "$TMP/hist.bundle.zip") B"

# ---------- 7. 落盘（带版本号命名，便于按版本保留 3 个） ----------
mv -f "$TMP/src.zip"        "$DEST/DockerQiTongGateway-v$VER-src.zip"
mv -f "$TMP/build.jar.zip"  "$DEST/DockerQiTongGateway-v$VER-jar.zip"
mv -f "$TMP/hist.bundle.zip" "$DEST/DockerQiTongGateway-v$VER-bundle.zip"

( cd "$DEST" && sha256sum "DockerQiTongGateway-v$VER-src.zip" "DockerQiTongGateway-v$VER-jar.zip" "DockerQiTongGateway-v$VER-bundle.zip" > "DockerQiTongGateway-v$VER.sha256" )
echo "---- sha256 ----"
cat "$DEST/DockerQiTongGateway-v$VER.sha256"

# ---------- 8. 只保留最新 3 个版本 ----------
mapfile -t VERS < <(ls -1 "$DEST"/DockerQiTongGateway-v*-src.zip 2>/dev/null \
  | sed -E 's|.*/DockerQiTongGateway-v(.+)-src\.zip|\1|' \
  | sort -V -r)
echo "---- 现有版本：${VERS[*]:-无} ----"
if [ "${#VERS[@]}" -gt "$KEEP" ]; then
  for old in "${VERS[@]:$KEEP}"; do
    echo "🧹 清理旧版本 v$old"
    rm -f "$DEST/DockerQiTongGateway-v$old-src.zip" \
          "$DEST/DockerQiTongGateway-v$old-jar.zip" \
          "$DEST/DockerQiTongGateway-v$old-bundle.zip" \
          "$DEST/DockerQiTongGateway-v$old.sha256"
  done
else
  echo "无需清理（≤ $KEEP 个版本）"
fi

echo
echo "✅ 备份完成 $STAMP"
echo "目录：$DEST"
ls -lh "$DEST" | tail -n +2
