#!/usr/bin/env bash
# 重新生成 assets/rootfs.tar.gz（Ubuntu arm64 + Node 24 + dsh）。
# 需要联网，且需要 root：其中一步要 chroot 进新建的 rootfs 用 apt 装
# curl/unzip/python3/7zip（见下文「装构建期工具」）。非 root 会直接中止。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
WORK="${WORK:-/tmp/opencode/rootfs-build}"
NODE_VER="${NODE_VER:-v24.9.0}"
DSH_VER="${DSH_VER:-0.2.2-rc.5}"

UBUNTU_URL="https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/ubuntu-base-24.04.3-base-arm64.tar.gz"
NODE_URL="https://nodejs.org/dist/${NODE_VER}/node-${NODE_VER}-linux-arm64.tar.xz"

mkdir -p "$WORK"
cd "$WORK"

echo "==> 下载 Ubuntu base 与 Node.js"
# 构建主机自身的依赖：GNU tar 解 Node 的 .tar.xz 时要 exec 外部 xz 程序，
# 缺了会在第 2 步直接 "tar (child): xz: Cannot exec: No such file or directory"
# （2026-10-14 实测）。注意这是【构建主机】的依赖，不是 rootfs 里的。
command -v xz >/dev/null 2>&1 || {
  echo "缺少 xz：请先在构建主机上 apt-get install -y xz-utils（不是装进 rootfs）"
  exit 1
}
# 这三个下载源在本机实测会间歇性超时/ECONNRESET（cdimage/nodejs/github 都出现过），
# 没有重试的话一次抖动就整个构建失败，所以统一加重试。
# 如需走镜像，可先 export CURL_OPTS 覆盖。
CURL_OPTS="${CURL_OPTS:---retry 8 --retry-all-errors --retry-delay 5 --max-time 900}"
[ -f ubuntu-base.tar.gz ] || curl -L $CURL_OPTS -o ubuntu-base.tar.gz "$UBUNTU_URL"
[ -f node.tar.xz ] || curl -L $CURL_OPTS -o node.tar.xz "$NODE_URL"

echo "==> 解压 rootfs"
rm -rf rootfs
mkdir rootfs
tar -xzf ubuntu-base.tar.gz -C rootfs
rm -rf nodedist && mkdir nodedist
tar -xJf node.tar.xz -C nodedist
ND="nodedist/node-${NODE_VER}-linux-arm64"
mkdir -p rootfs/usr/local
cp -a "$ND/bin" rootfs/usr/local/
cp -a "$ND/lib" rootfs/usr/local/
rm -rf rootfs/usr/local/share rootfs/usr/local/lib/node_modules/corepack rootfs/usr/local/bin/corepack
strip rootfs/usr/local/bin/node || true

# 装 pnpm：repair-profile.mjs 的插件安装链路和 plugin_manager 全部依赖它。
# 本脚本第 31 行删掉了 corepack，此后一直没有任何地方把它装回来 ——
# 结果是设备上 repair-profile 的每次 pnpm 调用都 ENOENT，插件永远装不上。
# 用 rootfs 自带的 npm 装（构建主机与 rootfs 同为 arm64 Linux 时可执行），
# 避免依赖 github.com（本机实测会 ETIMEDOUT）。
if [ ! -x rootfs/usr/local/bin/pnpm ]; then
  echo "==> 补 pnpm 到 rootfs"
  PATH="$WORK/rootfs/usr/local/bin:$PATH" \
  npm_config_prefix="$WORK/rootfs/usr/local" \
  npm_config_registry="${npm_config_registry:-https://registry.npmjs.org/}" \
    rootfs/usr/local/bin/npm i -g pnpm --prefer-offline --no-audit --no-fund
fi
[ -x rootfs/usr/local/bin/pnpm ] || { echo "!! pnpm 未装成功，插件安装会继续 ENOENT"; exit 1; }

# ⚠️ 实测坑（2026-10-14，设备上真实复现）：设备端 TarGzExtractor 对 tar 的【硬链接】
# 条目不还原权限位。pnpm 包根目录的 pnpm / pnpx 是「硬链接到 @pnpm/exe 的原生二进制」
# （tar 里记的是 0755），提取到设备上却变成 0600（-rw-------）→ /usr/local/bin/pnpm
# 这个软链一执行就 "Permission denied"。而 repair-profile.mjs、plugin_manager 以及
# build.sh 全都要一个可用的全局 pnpm。
# 所以这里不再用 npm 生成的软链，改成自己写【普通文件】包装脚本指向 JS 入口 ——
# 普通文件的权限位能正常过提取（对比：同为本脚本写入的 usr/local/bin/dsh 在设备上是好的）。
rm -f rootfs/usr/local/bin/pnpm rootfs/usr/local/bin/pn rootfs/usr/local/bin/pnpx rootfs/usr/local/bin/pnx
for pair in pnpm:pnpm pn:pnpm pnpx:pnpx pnx:pnpx; do
  pname="${pair%%:*}"; pentry="${pair##*:}"
  cat > "rootfs/usr/local/bin/$pname" <<PEOF
#!/bin/sh
exec /usr/local/bin/node /usr/local/lib/node_modules/pnpm/bin/${pentry}.mjs "\$@"
PEOF
  chmod 755 "rootfs/usr/local/bin/$pname"
done
# 原生二进制也补一下权限位（防御性；上面的包装脚本已经绕开它）
chmod 755 rootfs/usr/local/lib/node_modules/pnpm/pnpm rootfs/usr/local/lib/node_modules/pnpm/pnpx 2>/dev/null || true

# ── 2026-11-06 体积治理：删掉 pnpm 包根那 4 份冗余原生二进制 ──────────────
# 实测：pnpm / pn / pnpx / pnx 与 node_modules/@pnpm/exe.linux-arm64/pnpm
# 是【同一个 inode 的硬链接】（links=5，磁盘上只占 42MB）。但 GNU tar 在这个
# rootfs 上没把它们记成硬链接条目（实测 `tar -tzvf | grep 'link to'` = 0），
# 于是 5 份各存一遍 → 42.2MB × 5 = 211MB，其中 4 份是纯冗余。
# 用 gzip -6 实测：单份 42.2MB → 20.4MB，即【4 份冗余 ≈ 81.6MB 的 APK】。
#
# 为什么可以删：pnpm 的 bin/pnpm.mjs 走 native-binary.mjs 的 resolveInstalledBinary()，
# 只解析 @pnpm/exe.<platform>/pnpm（arm64 glibc → @pnpm/exe.linux-arm64/pnpm）；
# 包根那 4 个是 install.js 的占位符，本机（build scripts 被拦）从未被替换成真二进制。
# 上面的包装脚本又只调 bin/*.mjs，因此这 4 份谁也引用不到。
# 已在临时 rootfs 实测：删除后 pnpm/pn/pnpx/pnx --version 四个入口全部正常返回 12.14.0。
rm -f rootfs/usr/local/lib/node_modules/pnpm/pnpm \
      rootfs/usr/local/lib/node_modules/pnpm/pn \
      rootfs/usr/local/lib/node_modules/pnpm/pnpx \
      rootfs/usr/local/lib/node_modules/pnpm/pnx

echo "    pnpm 入口已换成包装脚本（规避硬链接权限位丢失）"
echo "    已删除 pnpm 包根 4 份冗余原生二进制（tar 不计硬链接，省约 81.6MB APK）"
rootfs/usr/local/bin/pnpm --version

echo "==> 安装 dsh 到 rootfs/opt/dsh"
mkdir -p rootfs/opt/dsh
# ⚠️ 缓存必须绑定版本：改了 DSH_VER 而缓存还在，会静默打出旧版本（文档 6.3 的陷阱）
if [ -f dsh-node_modules/.dsh-ver ] && [ "$(cat dsh-node_modules/.dsh-ver)" != "$DSH_VER" ]; then
  echo "    dsh-node_modules cached for $(cat dsh-node_modules/.dsh-ver) != $DSH_VER -> refetch"
  rm -rf dsh-node_modules
fi
if [ ! -d dsh-node_modules ]; then
  mkdir -p dsh-install && cd dsh-install
  npm init -y >/dev/null
  npm i "@deepseek-ai/dsh@${DSH_VER}" --no-audit --no-fund
  cd "$WORK"
  mv dsh-install/node_modules dsh-node_modules
  printf '%s' "$DSH_VER" > dsh-node_modules/.dsh-ver
fi
rm -rf rootfs/opt/dsh/node_modules
cp -a dsh-node_modules rootfs/opt/dsh/node_modules
printf '{"name":"dsh-app","private":true,"type":"module","version":"1.0.0"}\n' > rootfs/opt/dsh/package.json

echo "==> 裁剪体积"
find rootfs/opt/dsh/node_modules -name '*.map' -delete
find rootfs/opt/dsh/node_modules -name '*.md' -delete
# ── 2026-11-06 体积治理：删掉纯非运行时代码 ────────────────────────────────
# 实测（按 tar 内原始字节统计）：.d.ts 44.7MB/13815 个、tests 66.8MB/10202 个、
# test 7.2MB、docs 7.3MB、examples 0.1MB。合计约 126MB 原始体积，
# 运行时一律不需要（node 只执行 lib/ 下的 .js，类型声明与测试不参与执行）。
# ⚠️ 刻意【不删 src/】：部分包 main 直接指向 src/*.js 或运行时读源码，
#    整目录删除会打断 require 解析 —— 134.7MB 的诱人数字不值得冒这个险。
find rootfs/opt/dsh/node_modules -type f -name '*.d.ts' -delete
# 用 -depth 保证先访问子项再删父目录；此处不需要 -prune（-depth 下它本来就无效）
find rootfs/opt/dsh/node_modules -depth -type d \
     \( -name tests -o -name test -o -name __tests__ -o -name __mocks__ \) \
     -exec rm -rf {} + 2>/dev/null || true
find rootfs/opt/dsh/node_modules -depth -type d \
     \( -name docs -o -name examples -o -name example \) \
     -exec rm -rf {} + 2>/dev/null || true
# node-pty 自带 6 套平台预编译（darwin/win32/linux-x64/linux-arm64），我们只用
# linux-arm64；win32-* 各 12M，合计约 24M，删掉不影响锁文件与运行。
if [ -d rootfs/opt/dsh/node_modules/node-pty/prebuilds ]; then
  rm -rf rootfs/opt/dsh/node_modules/node-pty/prebuilds/win32-arm64 \
         rootfs/opt/dsh/node_modules/node-pty/prebuilds/win32-x64 \
         rootfs/opt/dsh/node_modules/node-pty/prebuilds/darwin-arm64 \
         rootfs/opt/dsh/node_modules/node-pty/prebuilds/darwin-x64 \
         rootfs/opt/dsh/node_modules/node-pty/prebuilds/linux-x64
fi

echo "==> 写入配置与启动脚本"
# ⚠️ 不要把 1.1.1.1 放在首位：本机实测它会把 copilot.tencent.com 解析到
# 43.159.104.94（TLS 握手 7~20 秒，3 次里 2 次失败），并且约 1/5 概率不应答，
# 导致解析停滞 5.1s / 10.3s（两个 nameserver 都超时）。该域名是插件 buddy
# provider 的控制面端点，解析到坏节点后模型请求会反复 TRANSPORT 失败，
# DSH 随之退避重试（0.5s/1s/2s），用户看到的正是输出「一卡一卡」。
# 223.5.5.5 / 119.29.29.29 稳定返回本地区节点（TLS ~0.06s，3/3 成功）。
# 8.8.8.8 保留作兜底：它同样返回好节点，只是慢一些（100~580ms）。
cat > rootfs/etc/resolv.conf <<'EOF'
nameserver 223.5.5.5
nameserver 119.29.29.29
nameserver 8.8.8.8
EOF
cat > rootfs/etc/hosts <<'EOF'
127.0.0.1 localhost
::1 localhost ip6-localhost ip6-loopback
127.0.1.1 dsh
EOF

echo "==> 装构建期工具到 rootfs（curl / unzip / python3 / 7zip / git / libatomic1）"
# 为什么这些必须进 rootfs：
#   · 设备上的 setup-toolchain.sh 自己依赖 curl 与 unzip —— 而这个 rootfs 原本
#     两个都没有，所以它在自己的「目标环境」里一步都跑不动
#     （实测：setup-toolchain.sh: line 19: curl: command not found）。
#   · build.sh 还要 python3 跑 make-icon.py / assemble.py（第 1/7、6/7 步）。
#   · libatomic1：2026-11-06 真机实测 —— 插件广场装插件时 pnpm 会 fork 子进程做
#     prepare（git 依赖的 build 脚本），那个子进程报
#       @pnpm/exe/pnpm: error while loading shared libraries: libatomic.so.1
#     → exit 127 → "Failed to prepare package"，用户看到的就是「装不上」。
#     基础 rootfs 里没有这个库，必须显式装。
#   · aapt2 需要 7z.so：Debian 的 aapt 包 Depends 里【没有】声明提供 7z.so 的包，
#     照它声明的依赖装完，aapt2 照样报 "7z.so: cannot open shared object"。
#     Ubuntu 下 7z.so 由 7zip 包提供（/usr/lib/7zip/7z.so）。
#   · git：plugins.txt 里的插件是【git 依赖】
#     （dsh-codearts-auth=https://gitee.com/iJetLi/deepseek-harness-codearts.git），
#     而 pnpm 解析 git 依赖要调 `git ls-remote`。缺 git 时 pnpm 报
#     ERR_PNPM_GIT_RESOLVE_FAILED（设备上实测完整报错：
#     "git executable not found on PATH. Install git to resolve git-hosted packages."）
#     → repair-profile 第 2 步判定不可解析 → 剔除 → 插件永远装不上。
# 路径 A（优先，离线）：这几个包在开发机上通常已经装过，宿主 apt 缓存
# （/var/cache/apt/archives）里就有现成的 .deb，直接 dpkg-deb -x 解包进新 rootfs。
# 不需要网络、不需要 chroot、也不需要 root。只解包不跑 postinst —— 这四个包
# 不靠 postinst 才能用。缓存里没有的包会跳过，缺口交给路径 B。
installed_tools() {
  for b in curl unzip python3 7z git; do [ -x "rootfs/usr/bin/$b" ] || return 1; done
  [ -f rootfs/usr/lib/7zip/7z.so ] || return 1
}
if ! installed_tools; then
  closure=$(apt-cache depends --recurse --no-recommends --no-suggests \
      --no-conflicts --no-breaks --no-replaces --no-enhances \
      curl unzip python3 7zip git 2>/dev/null \
    | grep -oP '^\w[\w.+-]*(?=($|\s))' | sort -u || true)
  seeded=0
  for p in $closure; do
    for d in /var/cache/apt/archives/"${p}"_*.deb; do
      [ -f "$d" ] || continue
      if dpkg-deb -x "$d" rootfs; then seeded=$((seeded+1)); else echo "    解包失败: $d"; fi
    done
  done
  echo "    路径 A：从宿主 apt 缓存离线解包 $seeded 个 .deb"
fi

# 路径 B（回退，联网）：chroot + apt，让 apt 自己解析依赖闭包。需要 root。
if ! installed_tools; then
  if [ "$(id -u)" != "0" ]; then
    echo "!! 路径 A 未凑齐，且非 root 无法走 chroot apt。rootfs 将会缺"
    echo "   curl/unzip/python3/7zip/git，设备上 setup-toolchain.sh 会失败、"
    echo "   plugins.txt 里的 git 插件也装不上。中止。"
    exit 1
  fi
  # ⚠️ 2026-10-18 修复：原实现是
  #     umount rootfs/proc 2>/dev/null || true   （sys/dev 同）
  # chroot 的 apt 刚退出时挂载点往往还"忙"，umount 会失败，而 `|| true` 把失败
  # 吞掉；此后 150 行都没人重试，直到 `tar -C rootfs ...` 把宿主整个 /proc 收进去。
  # 实测后果：产物 338MB 膨胀到 441MB、tar 退出码 2、tarball 完全不可用。
  # 05:39 那次之所以没事，是因为当时宿主 apt 缓存里有 deb、走了【不挂载】的路径 A，
  # 所以这个坑一直潜伏着，直到缓存变空、回退到路径 B 才引爆。
  # 现在：绝对路径 + 重试 + 惰性卸载（-l）兜底。
  cleanup_mounts() {
    local m i
    for m in proc sys dev; do
      for i in 1 2 3; do
        grep -q " $WORK/rootfs/$m " /proc/mounts || break
        umount "$WORK/rootfs/$m" 2>/dev/null && break
        umount -l "$WORK/rootfs/$m" 2>/dev/null && break
        sleep 1
      done
    done
  }
  trap cleanup_mounts EXIT
  mkdir -p rootfs/proc rootfs/sys rootfs/dev
  mount -t proc  proc rootfs/proc 2>/dev/null || true
  mount -t sysfs sys  rootfs/sys  2>/dev/null || true
  mount -o bind  /dev rootfs/dev  2>/dev/null || true
  apt_ok=0
  for i in 1 2 3 4 5; do
    if chroot rootfs /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin \
         DEBIAN_FRONTEND=noninteractive apt-get update >/dev/null 2>&1 \
       && chroot rootfs /usr/bin/env -i PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin \
         DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
           -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold \
           curl unzip python3 7zip git libatomic1 >/dev/null 2>&1; then
      apt_ok=1; break
    fi
    echo "   apt 第 $i 次失败（多为网络抖动），10s 后重试…"
    sleep 10
  done
  cleanup_mounts; trap - EXIT
  # 清掉 apt 的包缓存与索引，否则几十 MB 的 .deb / 索引会白白进 tarball
  # ⚠️ 2026-11-06 补漏：原清单只清 archives/*.deb 和 /var/lib/apt/lists/*，
  # 漏了 apt 自己的二进制索引缓存 var/cache/apt/{pkgcache,srcpkgcache}.bin
  # —— 实测各 58.1MB（合计 121.8MB 原始 / 43.4MB 压缩后），且 100% 是垃圾。
  rm -rf rootfs/var/cache/apt/archives/*.deb rootfs/var/lib/apt/lists/* \
         rootfs/var/cache/apt/*.bin || true
  if [ "$apt_ok" != "1" ]; then
    echo "!! curl/unzip/python3/7zip/git 装入失败。继续打包只会得到一个「装不上工具链」"
    echo "   的 rootfs，故中止。可在有网/有缓存的机器上重跑本脚本 ——"
    echo "   ubuntu-base / node / dsh / 插件都已有缓存，不会重下。"
    exit 1
  fi
fi
for b in curl unzip python3 7z git; do
  printf '    %-8s ' "$b"
  [ -x "rootfs/usr/bin/$b" ] && echo ok || { echo "缺"; exit 1; }
done
printf '    %-8s ' 7z.so; [ -f rootfs/usr/lib/7zip/7z.so ] && echo ok || { echo "缺"; exit 1; }

# run.sh 已是死代码（DshService 的 chroot/proot 两条分支都不引用它），不再生成，
# 避免后人误以为它是启动入口。真正的入口在 DshService.writeRootScript / startDsh。
cat > rootfs/usr/local/bin/dsh <<'EOF'
#!/bin/sh
exec /usr/local/bin/node /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js "$@"
EOF
chmod 755 rootfs/usr/local/bin/dsh

echo "==> 补齐 TLS / 时区数据（Ubuntu base 不自带）"
mkdir -p rootfs/etc/ssl/certs
cp /etc/ssl/openssl.cnf rootfs/etc/ssl/openssl.cnf
cp /etc/ssl/certs/ca-certificates.crt rootfs/etc/ssl/certs/ca-certificates.crt
# ⚠️ 2026-10-19 修复（zoneinfo 代际棘轮）：
# 原实现是 `cp -a /usr/share/zoneinfo rootfs/usr/share/zoneinfo`。
# 当目标目录已存在时，cp 会把【源目录本身】塞进目标之下 → 多套一层
# zoneinfo/zoneinfo/…。而这个构建宿主本身就是一个由同一脚本产出的 rootfs
# （其 /usr/share/zoneinfo 已嵌套 5 层，mtime 与上次 rootfs 重提取时刻相同），
# 于是每构建一代就 +1 层：v27 打出 5 层 → 宿主变 5 层 → v28 打出 6 层 → …
# 实测 v28 的 tar 里有 6 层自我嵌套、3,132 条目 / 3.70MB（扁平层仅 522 条目），
# 条目总数增长的 +511 几乎全部来自这里。
# 修法：只复制【扁平层】，显式排除名为 zoneinfo 的子目录，一次性截断棘轮。
# 用 tar 管道而不是 cp：既能排除，又能保留符号链接/权限/时间戳。
rm -rf rootfs/usr/share/zoneinfo
mkdir -p rootfs/usr/share/zoneinfo
tar -C /usr/share/zoneinfo --exclude=./zoneinfo -cf - . \
  | tar -C rootfs/usr/share/zoneinfo -xf -
echo "    已复制 zoneinfo 扁平层（$(ls rootfs/usr/share/zoneinfo | wc -l) 个顶层条目，已排除嵌套的 zoneinfo/）"

echo "==> 预置移动端 UI 插件（窄屏抽屉侧栏 + 顶栏 ☰ + 安全区）"
UI_URL="https://github.com/kelai141/dsh-mobile-apk/releases/download/v0.14.11/dsh-android-dsh-client-ui-responsive-0.3.3.tgz"
# 2026-11-13 升到 v0.14.11：包版本号仍是 0.3.3（文件名没变），但 peerDependencies
#   已原生跟到 0.2.2-rc.1（旧版是 0.2.1-rc.2，需要 patch-plugin-peerdeps.py 改写）。
#   2026-11-19 核对：上游最新仍为 v0.14.11，暂无更新，故本条保持不变。
#   注意：本插件在 cordis.patch.yml 里仍是 disabled（移动布局已改用 dsh-mobile），
#   升级它只为保留一个「随时可回退且与新运行时兼容」的备选。
# ⚠️ 缓存必须绑定 URL 里的 tag，不能只看文件名（2026-10-14 实测）：
#   官方在 v0.14.x 期间【把 0.3.3 这个版本号的包内容换成了适配 dsh 0.2.0-rc.2 的版本】，
#   文件名一个字节都没变。只判 [ -f ui-responsive.tgz ] 会静默复用旧的 0.1 版插件，
#   结果是 dsh 升到 0.2.x、移动端插件还停在 0.1.x，peer 全对不上。
#   与 DSH_VER 的 .dsh-ver 缓存同理（见上文第 77 行）。
UI_TAG="$(printf '%s' "$UI_URL" | sed -n 's#.*/download/\([^/]*\)/.*#\1#p')"
mkdir -p "$WORK/plugin" && cd "$WORK/plugin"
if [ -f ui-responsive.tgz ] && [ "$(cat .ui-tag 2>/dev/null)" != "$UI_TAG" ]; then
  echo "    ui-responsive.tgz cached for $(cat .ui-tag 2>/dev/null) != $UI_TAG -> refetch"
  rm -f ui-responsive.tgz
fi
# ⚠️ 直连 releases/download 在本机是【间歇性】失败：同一 URL 有时 200，有时 20 秒都
#   握不上手（2026-10-18 实测两次结果相反）；curl 的 --retry 对「连不上」也救不回来，
#   因为每次重试都卡在同一个 SYN。兜底走 assets API：先按 tag 列资产取 asset id，
#   再带 Accept: application/octet-stream 下载（api.github.com 实测稳定可达）。
download_ui() {
  local tag="$1" file="$2" name id
  name="$(basename "${UI_URL%%\?*}")"
  if curl -L $CURL_OPTS -o "$file" "$UI_URL"; then return 0; fi
  echo "    直连失败，改走 assets API（tag=$tag, asset=$name）"
  rm -f "$file"
  id="$(curl -sS $CURL_OPTS "https://api.github.com/repos/kelai141/dsh-mobile-apk/releases/tags/$tag" \
        | python3 -c 'import json,sys;d=json.load(sys.stdin);print(next((a["id"] for a in d.get("assets",[]) if a["name"]==sys.argv[1]),""))' "$name")"
  [ -n "$id" ] || { echo "!! 找不到资产 $name in $tag"; return 1; }
  curl -L $CURL_OPTS -H 'Accept: application/octet-stream' -o "$file" \
    "https://api.github.com/repos/kelai141/dsh-mobile-apk/releases/assets/$id"
}
[ -f ui-responsive.tgz ] || download_ui "$UI_TAG" ui-responsive.tgz
# 下载结果必须非空：直连失败时 curl 可能留下 0 字节文件，后面 tar 报的是无关错误。
[ -s ui-responsive.tgz ] || { echo "!! ui-responsive.tgz 下载失败/为空"; exit 1; }
printf '%s' "$UI_TAG" > .ui-tag
rm -rf ui && mkdir ui && tar -xzf ui-responsive.tgz -C ui
cd "$WORK"
mkdir -p rootfs/root/.dsh/profiles/web/node_modules/@dsh-android
rm -rf rootfs/root/.dsh/profiles/web/node_modules/@dsh-android/dsh-client-ui-responsive
cp -a "$WORK/plugin/ui/package" rootfs/root/.dsh/profiles/web/node_modules/@dsh-android/dsh-client-ui-responsive

# ── 运行时缓存路由插件（2026-10-15）─────────────────────────────────────────
# 移动插件开发者选项里的「清除运行时缓存」面板会 fetch
# /api/android/runtime-cache/{scan,execute}。这两个端点在 dsh 引擎里【默认不存在】，
# 面板因此永远显示「读不到」。上游的做法是带一个引擎侧插件
# （plugins/dsh-android-linux-env/src/index.ts）用 ctx.webServer.register() 注册，
# 本壳照做：插件源码在工程根目录 rootfs-plugin/，只依赖 node 内置模块。
#
# ⚠️ 不要把它加进 package.json 的 dsh.profile.bundles：它不是 bundle
#（没有 dsh.bundle 声明），加进去引擎会报「declares no dsh.bundle」并跳过。
# 它由 cordis.patch.yml 的 insert 挂载（见下）。
if [ -d "$ROOT/rootfs-plugin" ]; then
  RC_DIR="rootfs/root/.dsh/profiles/web/node_modules/@dsh-android/dsh-runtime-cache-route"
  rm -rf "$RC_DIR"
  mkdir -p "$RC_DIR"
  cp -a "$ROOT/rootfs-plugin/." "$RC_DIR/"
  chmod 755 "$RC_DIR"; chmod 644 "$RC_DIR"/*.mjs "$RC_DIR"/package.json 2>/dev/null
  echo "    已内置 runtime-cache 路由插件（$(ls "$RC_DIR" | tr '\n' ' ')）"
  # ⚠️ 2026-10-18：同一个包必须再放一份到 /opt/dsh（安装目录）。
  # 依据 dsh-log.txt 的失败链：
  #   16:53 [runtime-cache] 两个路由已注册          ← 正常
  #   17:06 rootfs v27 解压 + repair-profile 连跑两次 pnpm install
  #   17:07 runtime-cache-route ... failed to import
  # 这个包【只】落在 profiles/web/node_modules 里、又不在 package.json 的
  # dependencies 中，pnpm 把它当 extraneous 依赖清掉，而 /opt/dsh 那份又不存在
  # 可供 repair-profile 补链 → 每轮重提取后必然丢一次，且只留一条
  # "1 entry did not activate" 告警，能力无声消失。
  # 两份并存后 repair-profile.mjs 第 1a 节的 BUILTIN_LINKS 才能在解压后自愈。
  RC_INSTALL="rootfs/opt/dsh/node_modules/@dsh-android/dsh-runtime-cache-route"
  rm -rf "$RC_INSTALL"
  mkdir -p "$RC_INSTALL"
  cp -a "$ROOT/rootfs-plugin/." "$RC_INSTALL/"
  chmod 755 "$RC_INSTALL"; chmod 644 "$RC_INSTALL"/*.mjs "$RC_INSTALL"/package.json 2>/dev/null
  echo "    已写入安装目录副本（供 repair-profile 解压后自愈软链）"
else
  echo "    !! 缺 rootfs-plugin/，运行时缓存端点不会注册"
fi

# ⚠️ 绝不能写 rootfs/root/.dsh/profiles/web/cordis.patch.yml —— 那是【用户数据】
# 插件管理器把用户装的每个插件配置都写在这个文件里（实测设备上 17904 字节 / 333 行、
# 22 个顶层 - id:）。tar 里带这个条目 = 每次 ROOTFS_VERSION 变更后解压都会把它覆盖
# 回模板：TarGzExtractor.writeStreamToFile 遇到不可写的文件会先 f.delete() 再重建，
# 文件本身 root:600 也挡不住（父目录 0777 允许 unlink），用户的插件配置全部消失，
# 且日志里只留一行 "[extract] cannot delete read-only file" 甚至什么也没有。
# 正确做法：模板放 /opt/dsh 下（purgeInstallDir 每次解压前整体清空，不会残留旧版），
# 由 assets/repair-profile.mjs 在启动时「不存在则 seed、存在则只增量补缺失条目」。
mkdir -p rootfs/opt/dsh
cat > rootfs/opt/dsh/cordis.patch.seed.yml <<'EOF'
# 安卓移动端适配：窄屏抽屉侧栏 + 顶栏 ☰ 切换 + 安全区
- insert:
    - id: ui-responsive
      name: '@dsh-android/dsh-client-ui-responsive'
      # 2026-11-06：移动布局已改用社区 dsh-mobile（见上方 DMM_VER 段）。
      # 旧适配只到 dsh 0.2.1，在 0.2.2-rc.1 上侧栏排版错乱；两套移动布局同时
      # 生效会互相打架，故这里停用。要回退就把 disabled 去掉并停用 dsh-mobile。
      disabled: true

# 运行时缓存路由（照上游 dsh-android-linux-env 的做法）：
# 注册 /api/android/runtime-cache/{scan,execute}，供开发者选项的清理面板读取。
- insert:
    - id: runtime-cache-route
      name: '@dsh-android/dsh-runtime-cache-route'
- id: open-in-app
  disabled: true
- id: ui-open-in-app
  disabled: true

# ── 历史行（0.2.1-rc.2 起已从上游移除）───────────────────────────────
# playwright-browser / computer-use 两行在 0.2.0-rc.2 时代用来关掉有缺陷的
# 浏览器 MCP 挂载（详见旧注释）。0.2.1-rc.2 里这两个包与 cordis 行都已从
# 上游删除（dsh-base/cordis.patch.yml 无对应行、node_modules 无对应包），
# 继续写 disabled 只会触发 dsh-app-boot 的 "patch: entry not found" 告警，
# 故整段移除。相关修复逻辑在 repair-profile.mjs 的 BROWSER_FIXES 里对标
# 的文件已不存在，那段现在是 existsSync 兜底的空转。
EOF

echo "==> 插件同时放入 dsh 安装目录 + 启动前 profile 修复脚本"
mkdir -p rootfs/opt/dsh/node_modules/@dsh-android
rm -rf rootfs/opt/dsh/node_modules/@dsh-android/dsh-client-ui-responsive
cp -a "$WORK/plugin/ui/package" rootfs/opt/dsh/node_modules/@dsh-android/dsh-client-ui-responsive
cp "$ROOT/assets/repair-profile.mjs" rootfs/opt/dsh/repair-profile.mjs

# ── 移动端布局：改用社区 dsh-mobile（2026-11-06）───────────────────────────
# 旧的 @dsh-android/dsh-client-ui-responsive（kelai141/dsh-mobile-apk）只适配到
# dsh 0.2.1；rootfs 升到 0.2.2-rc.1 后它的侧栏排版错乱 —— 真机实证：
#   截图实测导航项文字在 47–102px、图标被固定到 143–156px（第二列），
#   而行 DOM 实测 panelGlyph 在 12–28px、panelTitle 在 34–83px（完全正常），
#   两者对不上说明它的移动适配与新 DOM 脱节；上游最后一次发版 10-28，未跟进 0.2.2。
# 社区 dsh-mobile（2026-11-19 起用 0.8.13）以 dsh 0.2.2-rc.5 为验证目标，
# 提供整套触屏布局（会话抽屉 / 设置 / 输入栏 / 提问卡片），故切换过去。
# ui-responsive 仍随包保留但在 cordis.patch.yml 里 disabled，便于回退对比。
DMM_VER="${DMM_VER:-0.9.3}"
DMM_STAGE="$WORK/dsh-mobile-stage"
# ⚠️ 缓存必须绑定版本（与上面 dsh-node_modules 的 .dsh-ver 同理）：
#   原实现只判断目录存在，改了 DMM_VER 而旧缓存还在时会【静默打出旧版本】。
#   2026-11-13 从 0.8.3 升 0.8.8 时补上这道校验。
DMM_CACHED_VER="$(node -e "try{console.log(require('$DMM_STAGE/node_modules/dsh-mobile/package.json').version)}catch(e){}" 2>/dev/null || true)"
if [ "$DMM_CACHED_VER" != "$DMM_VER" ]; then
  if [ -n "$DMM_CACHED_VER" ]; then
    echo "    dsh-mobile cached $DMM_CACHED_VER != $DMM_VER -> refetch"
  fi
  rm -rf "$DMM_STAGE"; mkdir -p "$DMM_STAGE"
  ( cd "$DMM_STAGE" && npm install "dsh-mobile@$DMM_VER" --omit=dev --no-audit --no-fund --loglevel=error ) \
    || echo "    !! dsh-mobile 安装失败（可离线重试；缓存后不再需要网络）"
fi
if [ -d "$DMM_STAGE/node_modules/dsh-mobile" ]; then
  DMM_DST="rootfs/opt/dsh/node_modules/dsh-mobile"
  rm -rf "$DMM_DST"; mkdir -p "$DMM_DST"
  cp -a "$DMM_STAGE/node_modules/dsh-mobile/." "$DMM_DST/"
  # 依赖树内嵌到包内：避免把 50 多个包平铺进 /opt/dsh/node_modules（与 dsh 自身
  # 依赖混在一起会有版本覆盖风险）。Node 解析优先走包内 node_modules，天然隔离。
  mkdir -p "$DMM_DST/node_modules"
  for d in "$DMM_STAGE"/node_modules/*; do
    b="$(basename "$d")"
    [ "$b" = "dsh-mobile" ] && continue
    # 0.9.x 起 Funnel 二进制从 bin/ 改为 optional 包（dsh-mobile-funnel-<platform>，
    # npm 按 os/cpu 只装本平台一份）。本壳只在本机 WebView 里用它的布局，不启用
    # 远程通道（与 bin/ 裁剪同一政策），不拷贝，省约 20MB。
    [ "${b#dsh-mobile-funnel-}" != "$b" ] && continue
    cp -a "$d" "$DMM_DST/node_modules/" 2>/dev/null || true
  done
  # bin/ 是 Tailscale Funnel 的三平台隧道二进制（win32-x64 / linux-x64 / linux-arm64，
  # 合计 64MB）。本壳只在本机 WebView 里用它的布局，不启用远程通道，删掉省 64MB。
  rm -rf "$DMM_DST/bin"
  rm -rf "$DMM_DST/node_modules/dsh-mobile-funnel-"*
  echo "    已内置 dsh-mobile $DMM_VER（$(du -sh "$DMM_DST" | cut -f1)，已裁 tunnel bin/ 与 funnel 包）"
else
  echo "    !! dsh-mobile 未准备成功；移动布局会退回旧插件（ui-responsive）"
fi

# ── 停用第三方「AI 浏览器」页签，让官方 Browser 重新取得 kind "browser" ──────
# @dsh-android/dsh-client-ui-responsive 用 priority:"extension" 注册 kind "browser"，
# 官方 @deepseek-ai/dsh-client-ui-sidebar-browser 用 priority:"builtin" 注册同一 kind。
# 上游注册表 RANKS={extension:3,builtin:2,fallback:1}，且明确写着
#   "An extension may register a kind a builtin already holds and takes it over"
# → 官方页签被顶掉；两侧 zh 文案又完全一样（浏览器 / 浏览网页 / browser.new），
# 侧栏只出现一张卡片，点开走的却是壳的原生第二 WebView（真机表现为「关不掉」）。
# 用户决定用官方，故在构建期移除该插件的两处注册（幂等脚本）。
if [ -f "$ROOT/tools/patch-ui-responsive.py" ]; then
  for p in \
    "$WORK/rootfs/root/.dsh/profiles/web/node_modules/@dsh-android/dsh-client-ui-responsive" \
    "$WORK/rootfs/opt/dsh/node_modules/@dsh-android/dsh-client-ui-responsive"
  do
    [ -d "$p" ] || continue
    python3 "$ROOT/tools/patch-ui-responsive.py" "$p" \
      || echo "    !! patch-ui-responsive 失败：$p"
  done
else
  echo "    !! 缺 tools/patch-ui-responsive.py，第三方浏览器仍会抢占官方 kind"
fi

# ── 放宽 peerDependencies 的精确版本，否则引擎升级后插件被主动禁用 ──────────────
# 插件把 5 个 @deepseek-ai/dsh-* 的 peer 钉死在精确版本（v0.14.8 是 rc.2，
# v0.14.10 是 rc.3），而引擎判定用 semver.satisfies(runtimeVersion, range)
# 且只检查名字为 @deepseek-ai/dsh 或 @deepseek-ai/dsh-* 的 peer。
# 引擎升到 rc.5 后这些精确值全部不满足 →
#   dsh: disabling profile plugin row "ui-responsive": ... incompatible with dsh 0.2.1-rc.5
# 表现为「安卓适配插件消失」（实际文件都在，只是被引擎拒绝加载）。
# 上游尚未发布适配 rc.5 的插件，故构建期把精确版本放宽为
#   >=0.2.1-rc.2 <0.3.0
# 实测：rc.5 满足该范围；且这 5 个包在 rc.2→rc.5 间无实质代码变更，仅版本号。
if [ -f "$ROOT/tools/patch-plugin-peerdeps.py" ]; then
  for p in \
    "$WORK/rootfs/root/.dsh/profiles/web/node_modules/@dsh-android/dsh-client-ui-responsive" \
    "$WORK/rootfs/opt/dsh/node_modules/@dsh-android/dsh-client-ui-responsive"
  do
    [ -d "$p" ] || continue
    python3 "$ROOT/tools/patch-plugin-peerdeps.py" "$p" \
      || echo "    !! patch-plugin-peerdeps 失败：$p"
  done
else
  echo "    !! 缺 tools/patch-plugin-peerdeps.py，引擎升级后适配插件会被禁用"
fi

echo "==> 打补丁：dsh-app-boot 的 process.cwd() 兜底（getcwd 不可用时不崩溃）"
APPBOOT="rootfs/opt/dsh/node_modules/@deepseek-ai/dsh-app-boot/lib/index.js"
if [ -f "$APPBOOT" ]; then
  python3 - "$APPBOOT" <<'PY'
import sys
p = sys.argv[1]
s = open(p).read()
old = 'function loadLayeredEnv(binName, cwd = process.cwd(), warn = (line) => void process.stderr.write(line)) {'
new = ('function loadLayeredEnv(binName, cwd, warn = (line) => void process.stderr.write(line)) {\n'
       '\tif (cwd === void 0) {\n'
       '\t\ttry { cwd = process.cwd(); } catch { cwd = resolveDshHome(); }\n'
       '\t}')
if old in s:
    open(p, 'w').write(s.replace(old, new, 1))
    print('  patched loadLayeredEnv')
else:
    print('  anchor not found (already patched?)')
PY
fi

echo "==> 打包 assets/rootfs.tar.gz"
# ⚠️ 2026-10-18：打包前必须确认 rootfs 下没有任何残留挂载。只要 /proc 还挂着，
# tar 就会把宿主的上千个 PID 条目收进 tarball，产出一个"看起来打完了、
# 实际不可用"的 441MB 垃圾（退出码还是 2，容易被后续步骤忽略）。
# 这里做两道保险：
#   1) 主动卸载 rootfs 下的一切残留挂载；若卸载后仍有残留 → 直接 exit 1，
#      宁可这次构建失败，也不产出一个损坏的 tarball 把旧文件覆盖掉；
#   2) tar 加 --one-file-system：即便真有残留挂载，也只记录该目录本身、
#      不跨文件系统递归，结构仍然正常。
for m in $(awk -v p="$WORK/rootfs/" '$2 ~ "^"p {print $2}' /proc/mounts); do
  echo "    !! 打包前发现残留挂载，正在卸载: $m"
  umount "$m" 2>/dev/null || umount -l "$m" 2>/dev/null || true
done
if awk -v p="$WORK/rootfs/" '$2 ~ "^"p {found=1} END {exit !found}' /proc/mounts; then
  echo "!! rootfs 下仍有残留挂载，拒绝打包（否则会覆盖成损坏的 tarball）："
  awk -v p="$WORK/rootfs/" '$2 ~ "^"p {print "     "$1" -> "$2}' /proc/mounts
  exit 1
fi
mkdir -p "$ROOT/assets"
# 兜底再清一次 apt 二进制索引（路径 A 不挂载、不会创建它们，但路径 B 会；
# 2026-11-06 实测漏清导致包里多出 121.8MB 原始 / 43.4MB 压缩的纯垃圾）
rm -f rootfs/var/cache/apt/*.bin 2>/dev/null || true
rm -rf rootfs/var/cache/apt/archives/*.deb rootfs/var/lib/apt/lists/* 2>/dev/null || true

tar -C rootfs --numeric-owner --one-file-system -czf "$ROOT/assets/rootfs.tar.gz" .
ls -la "$ROOT/assets/rootfs.tar.gz"

# ── 2026-11-06 体积护栏 ────────────────────────────────────────────────────
# 体积曾经在无人察觉的情况下从 186MB 涨到 410MB（pnpm 重复打包 + apt 缓存 +
# 非运行时代码）。这里在打包后立刻断言，把"无声膨胀"变成"构建失败"，逼人看见。
MAX_TAR_MB="${MAX_TAR_MB:-360000000}"   # 默认 360MB 上限（字节）
TAR_BYTES=$(stat -c%s "$ROOT/assets/rootfs.tar.gz")
if [ "$TAR_BYTES" -gt "$MAX_TAR_MB" ]; then
  echo "!! rootfs.tar.gz 体积异常：$((TAR_BYTES/1048576)) MB > 上限 $((MAX_TAR_MB/1048576)) MB"
  echo "   常见原因：pnpm 副本重复打包 / apt *.bin 未清 / 新增了重量级依赖（如 wasm）。"
  echo "   排查：tar -tzvf assets/rootfs.tar.gz | sort -k3 -n | tail -20"
  echo "   确认无误可显式放宽：MAX_TAR_MB=400000000 bash build-rootfs.sh"
  exit 1
fi
echo "    rootfs.tar.gz = $((TAR_BYTES/1048576)) MB（护栏上限 $((MAX_TAR_MB/1048576)) MB）"
