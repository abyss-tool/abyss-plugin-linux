#!/usr/bin/env bash
# 构建运行时载荷并暂存到 build/engine/assets（APK 资产源，gitignored）。
#
# 用法：bash tools/build_engine.sh
# 产物（app/build.gradle.kts 把该目录并入 assets 源集）：
#   engine/proot                       PRoot v5.5.0 静态 aarch64 可执行文件
#   engine/VERSION                     引擎来源与构建方式说明（诊断页直出）
#   rootfs/alpine-minirootfs-<ver>-aarch64.tar.gz   Alpine 最小根文件系统
#   licenses/                          GPL-2.0 全文 + 第三方组件 NOTICE
#
# 纪律：
#  - 引擎一律从上游固定 tag 源码构建（proot-me/proot），不下载任何预编译
#    二进制 —— 构建配方即源码对应关系的凭证（GPL-2.0 §3）；
#  - 根文件系统只取 Alpine 官方 CDN，并按钉死的 sha256 校验；
#  - 任何一步失败立即退出（set -euo pipefail），绝不产出缺载荷的 APK。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/build/engine/assets"
WORK="$ROOT/build/engine/work"

PROOT_REPO="https://github.com/proot-me/proot"
PROOT_TAG="v5.5.0"
ROOTFS_VERSION="3.22.8"
ROOTFS_NAME="alpine-minirootfs-${ROOTFS_VERSION}-aarch64.tar.gz"
ROOTFS_URL="https://dl-cdn.alpinelinux.org/alpine/v${ROOTFS_VERSION%.*}/releases/aarch64/${ROOTFS_NAME}"
ROOTFS_SHA256="36091efacd083c1cf5a8c837272530bff4fc72db1fbfdef559f52de0d890bca4"

log() { printf '[build-engine] %s\n' "$*"; }

# ── 1. PRoot 源码 ────────────────────────────────────────────────────────
rm -rf "$WORK"
mkdir -p "$WORK" "$OUT/engine" "$OUT/rootfs" "$OUT/licenses"
if [[ ! -d "$WORK/proot/.git" ]]; then
  log "克隆 $PROOT_REPO @ $PROOT_TAG"
  git clone --quiet --depth 1 --branch "$PROOT_TAG" "$PROOT_REPO" "$WORK/proot"
fi

# ── 2. 交叉编译工具链（amd64 runner）；aarch64 主机直接本机构建 ─────────
ARCH="$(uname -m)"
CROSS=()
if [[ "$ARCH" == "aarch64" || "$ARCH" == "arm64" ]]; then
  log "本机即 aarch64，走本机构建"
  SUDO=""
  if [[ "$(id -u)" != "0" ]]; then SUDO="sudo"; fi
  $SUDO apt-get update -qq
  $SUDO apt-get install -y -qq --no-install-recommends build-essential pkg-config libtalloc-dev uthash-dev >/dev/null
else
  log "安装 arm64 交叉工具链（上游 CI 同款配方）"
  # arm64 软件源钉 noble（上游 CI 同款）：交叉工具链本体取自 runner 自带的
  # amd64 源，arm64 目标库取自 LTS 源 —— 不随 runner 系统版本漂移。
  CODENAME="noble"
  sudo dpkg --add-architecture arm64
  tee /tmp/abyss-arm64-ports.list >/dev/null <<EOF
deb [arch=arm64] http://ports.ubuntu.com/ubuntu-ports ${CODENAME} main universe
deb [arch=arm64] http://ports.ubuntu.com/ubuntu-ports ${CODENAME}-updates main universe
EOF
  sudo mv /tmp/abyss-arm64-ports.list /etc/apt/sources.list.d/arm64-ports.list
  # amd64 源只解析 amd64 包（否则 apt 会向 archive.ubuntu.com 索要 arm64 索引）
  if sudo test -f /etc/apt/sources.list.d/ubuntu.sources; then
    sudo sed -i '/^Architectures:/d; /^Types:/a Architectures: amd64' /etc/apt/sources.list.d/ubuntu.sources
  fi
  sudo apt-get update -qq
  # qemu-user：CI 上用 qemu-aarch64 实跑一次 --version，证明产物可执行
  pkgs=(crossbuild-essential-arm64 pkg-config uthash-dev libarchive-dev:arm64 libtalloc-dev:arm64)
  if [[ "${CI:-}" == "true" ]]; then pkgs+=(qemu-user); fi
  # runner 镜像预装的包可能比发行版源更新：arm64 外来架构依赖会要求个别
  # 包降级。先把安装计划（Inst/Remv，含降级方向）写进日志，再显式放行。
  sudo apt-get install -s --allow-downgrades --no-install-recommends "${pkgs[@]}" 2>/dev/null \
    | grep -E '^(Inst|Remv) (libtalloc|libarchive|crossbuild|qemu|pkg)' || true
  sudo apt-get install -y -qq --allow-downgrades --no-install-recommends "${pkgs[@]}" >/dev/null
  # 诊断留痕：talloc 静态库的实际位置与 pkg-config 输出（链接期缺 -ltalloc 时据此定位）
  TALLOC_A="$(ls /usr/lib/aarch64-linux-gnu/libtalloc.a /usr/aarch64-linux-gnu/lib/libtalloc.a 2>/dev/null | head -n 1 || true)"
  log "libtalloc.a → ${TALLOC_A:-未找到}；pkg-config --libs talloc → $(aarch64-linux-gnu-pkg-config --libs talloc 2>&1 || true)"
  dpkg-query -W -f='\${Package} \${Version} \${Architecture}\n' 'libtalloc*' 2>/dev/null | sed 's/^/[build-engine] /' || true
  if [[ -z "$TALLOC_A" ]]; then
    echo "::error::libtalloc-dev:arm64 未提供 libtalloc.a（静态链接必需）" >&2
    exit 1
  fi
  CROSS=(CROSS_COMPILE=aarch64-linux-gnu-)
  # 上游 Makefile 以 $(CROSS_COMPILE)pkg-config 查 .pc —— 发行版的
  # <triplet>-pkg-config 包装器（pkgconf-wrapper）并非 runner 镜像必装
  #（CI 第三跑：`aarch64-linux-gnu-pkg-config: not found`）。自带一份，
  # 固定只搜 arm64 的 .pc 目录，杜绝误链到 amd64 的同名库。
  mkdir -p "$WORK/bin"
  cat >"$WORK/bin/aarch64-linux-gnu-pkg-config" <<'EOF'
#!/bin/sh
PKG_CONFIG_LIBDIR="/usr/lib/aarch64-linux-gnu/pkgconfig:/usr/share/pkgconfig" \
PKG_CONFIG_PATH="" exec pkg-config "$@"
EOF
  chmod 755 "$WORK/bin/aarch64-linux-gnu-pkg-config"
  export PATH="$WORK/bin:$PATH"
fi

# ── 3. 构建 PRoot（loader.elf → build.h → proot，静态链接）────────────
# LDFLAGS 必须经环境变量传入：命令行变量会压过 Makefile 里的
# `LDFLAGS += $(pkg-config --libs talloc)`，导致链接时缺 talloc。
# -L 显式指向 arm64 多架构库目录：libtalloc-dev:arm64 的 libtalloc.a 在
# /usr/lib/aarch64-linux-gnu（交叉 gcc 默认只搜 /usr/aarch64-linux-gnu/lib）。
# 上游 CI 不写 -L 也能过，是因为发行版的 <triplet>-pkg-config 包装器会补这一段。
log "构建 PRoot $PROOT_TAG"
LDFLAGS="-static -L/usr/lib/aarch64-linux-gnu" make -C "$WORK/proot/src" clean loader.elf build.h proot \
  "${CROSS[@]}" WITHOUT_PYTHON=1 >"$WORK/proot-build.log" 2>&1 || {
    tail -n 60 "$WORK/proot-build.log" >&2
    exit 1
  }

PROOT_BIN="$WORK/proot/src/proot"
PROOT_INFO="$(file "$PROOT_BIN")"
log "$PROOT_INFO"
grep -q "ARM aarch64" <<<"$PROOT_INFO" || { echo "::error::proot 不是 aarch64 产物" >&2; exit 1; }
grep -q "statically linked" <<<"$PROOT_INFO" || { echo "::error::proot 不是静态链接产物" >&2; exit 1; }
if command -v aarch64-linux-gnu-strip >/dev/null 2>&1; then
  aarch64-linux-gnu-strip "$PROOT_BIN"
elif command -v strip >/dev/null 2>&1 && [[ "$ARCH" == "aarch64" ]]; then
  strip "$PROOT_BIN"
fi
if command -v qemu-aarch64 >/dev/null 2>&1; then
  PROOT_VERSION_OUT="$(qemu-aarch64 -L /usr/aarch64-linux-gnu "$PROOT_BIN" --version 2>&1 | head -n 1 || true)"
  log "qemu 实跑：$PROOT_VERSION_OUT"
  grep -q "proot" <<<"$PROOT_VERSION_OUT" || { echo "::error::proot --version 在 qemu 下无输出" >&2; exit 1; }
elif [[ "${CI:-}" == "true" ]]; then
  echo "::error::CI 上缺少 qemu-aarch64，无法验证引擎可执行" >&2
  exit 1
fi
cp "$PROOT_BIN" "$OUT/engine/proot"
chmod 755 "$OUT/engine/proot"
cp "$WORK/proot/COPYING" "$OUT/licenses/proot-COPYING.txt"

cat >"$OUT/engine/VERSION" <<EOF
proot ${PROOT_TAG#v}
source=${PROOT_REPO}
tag=${PROOT_TAG}
license=GPL-2.0-or-later
build=static-aarch64 (${ARCH} host)
rootfs=alpine-minirootfs-${ROOTFS_VERSION}-aarch64
rootfsSha256=${ROOTFS_SHA256}
EOF

# ── 4. Alpine 最小根文件系统（官方 CDN + 钉死 sha256）────────────────────
log "下载 $ROOTFS_URL"
curl -fsSL --retry 3 -o "$OUT/rootfs/$ROOTFS_NAME" "$ROOTFS_URL"
echo "$ROOTFS_SHA256  $OUT/rootfs/$ROOTFS_NAME" | sha256sum --check --strict - >/dev/null
log "rootfs sha256 校验通过（$(stat -c %s "$OUT/rootfs/$ROOTFS_NAME") 字节）"

log "完成：$(du -sh "$OUT" | cut -f1) → $OUT"
ls -l "$OUT/engine" "$OUT/rootfs"
