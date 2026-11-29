#!/usr/bin/env bash
# 下载构建 APK 所需的工具链到 $DSH_SDK（默认 /tmp/opencode/sdk），无需 root。
# 面向 arm64 Linux（如手机上的 Ubuntu 容器 / Termux 之外的发行版）。
set -euo pipefail

SDK="${DSH_SDK:-/tmp/opencode/sdk}"
mkdir -p "$SDK"
cd "$SDK"

PORTS="http://ports.ubuntu.com/ubuntu-ports"

echo "==> JDK 17 (Ubuntu openjdk-17-jdk-headless, arm64)"
if [ ! -x jdk/bin/java ]; then
  # 镜像上实际存在的版本（apt 里的 17.0.19 已被移除）
  fn="pool/universe/o/openjdk-17/openjdk-17-jdk-headless_17.0.18+8-1_arm64.deb"
  if [ -n "$fn" ]; then
    for i in 1 2 3; do
      rm -f jdk.deb
      curl -L --retry 3 --retry-all-errors --max-time 300 -o jdk.deb "$PORTS/$fn" \
        && dpkg-deb -I jdk.deb >/dev/null 2>&1 && break
      echo "  重试 JDK ($i)"
    done
    rm -rf jdk-x && mkdir -p jdk-x && dpkg-deb -x jdk.deb jdk-x
    # java 运行时在 jre-headless 包里（jdk-headless 只含编译/签名工具）
    fnjre="pool/universe/o/openjdk-17/openjdk-17-jre-headless_17.0.18+8-1_arm64.deb"
    for i in 1 2 3; do
      rm -f jre.deb
      curl -L --retry 3 --retry-all-errors --max-time 300 -o jre.deb "$PORTS/$fnjre" \
        && dpkg-deb -I jre.deb >/dev/null 2>&1 && break
      echo "  重试 JRE ($i)"
    done
    dpkg-deb -x jre.deb jdk-x
    jdir=$(find jdk-x -maxdepth 6 -type d -name 'java-17-openjdk-*' | head -1)
    [ -n "$jdir" ] && ln -sfn "$PWD/$jdir" jdk
    # conf/ 下的绝对软链指向 /etc/java-17-openjdk/*，重定位到解压目录，否则 javac 报
    # "Error loading java.security file"
    for l in $(find jdk/conf -type l 2>/dev/null); do
      tgt=$(readlink "$l")
      case "$tgt" in
        /etc/java-17-openjdk/*)
          rel="${tgt#/etc/java-17-openjdk/}"
          if [ -e "jdk-x/etc/java-17-openjdk/$rel" ]; then
            rm -f "$l"; ln -s "$PWD/jdk-x/etc/java-17-openjdk/$rel" "$l"
          fi
          ;;
      esac
    done
  fi
fi
[ -x jdk/bin/javac ] || { echo "JDK 安装失败"; exit 1; }
jdk/bin/java -version 2>&1 | head -1

echo "==> Android build-tools r34 (d8.jar / apksigner.jar)"
if [ ! -f bt/android-14/lib/d8.jar ]; then
  curl -L -o build-tools.zip "https://dl.google.com/android/repository/build-tools_r34-linux.zip"
  mkdir -p bt && unzip -oq build-tools.zip -d bt
fi

echo "==> android.jar (API 34)"
if [ ! -f platform34/android-34/android.jar ]; then
  curl -L -o platform-34.zip "https://dl.google.com/android/repository/platform-34-ext7_r03.zip"
  mkdir -p platform34 && unzip -oq platform-34.zip -d platform34
fi

echo "==> Debian 版 aapt2 / aapt / zipalign（arm64 原生）"
mkdir -p debs x
fetch() {
  local fn="$1"
  [ -f "debs/$(basename "$fn")" ] || curl -L -o "debs/$(basename "$fn")" "$PORTS/$fn"
  dpkg-deb -x "debs/$(basename "$fn")" x
}
fetch "pool/universe/a/android-platform-frameworks-base/aapt_14~beta1-5_arm64.deb"
fetch "pool/universe/a/android-platform-build/zipalign_10.0.0+r36-1.1build1_arm64.deb"
fetch "pool/universe/a/android-platform-frameworks-base/android-libaapt_14~beta1-5_arm64.deb"
fetch "pool/universe/a/android-platform-frameworks-base/android-libandroidfw_14~beta1-5_arm64.deb"
fetch "pool/universe/a/android-platform-tools/android-libbase_34.0.5-12build1_arm64.deb"
fetch "pool/universe/a/android-platform-tools/android-libcutils_34.0.5-12build1_arm64.deb"
fetch "pool/universe/a/android-platform-tools/android-libutils_34.0.5-12build1_arm64.deb"
fetch "pool/universe/a/android-platform-tools/android-liblog_34.0.5-12build1_arm64.deb"
fetch "pool/universe/a/android-platform-tools/android-libziparchive_34.0.5-12build1_arm64.deb"
fetch "pool/universe/a/android-platform-tools/android-libbacktrace_34.0.5-12build1_arm64.deb"
fetch "pool/universe/z/zopfli/libzopfli1_1.0.3-3build1_arm64.deb"
fetch "pool/main/p/protobuf/libprotobuf32t64_3.21.12-15ubuntu1_arm64.deb"

# aapt2 的运行时依赖：Debian 版 aapt2 链接 libpng16，缺它就在第 2 步直接报
#   "aapt2: error while loading shared libraries: libpng16.so.16"
# （2026-10-14 实测：全新容器里 setup-toolchain.sh 跑完后 build.sh 卡在这里）。
# 只解到 x/ 进 LD_LIBRARY_PATH，不动系统目录。
fetch "pool/main/libp/libpng1.6/libpng16-16t64_1.6.43-5build1_arm64.deb"

echo "==> 完成。工具链位于 $SDK"
