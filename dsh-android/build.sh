#!/usr/bin/env bash
# Build the DeepSeek Harness Android APK on an arm64 Linux host.
#
# 2026-11-29 起工具路径全部可用环境变量覆盖（默认值不变，本地 arm64 流程零改动）：
# GitHub Actions 的 ubuntu-latest 是 x86_64，官方 build-tools r34 zip（linux = x86_64
# 原生二进制）自带 aapt2/zipalign/apksigner/d8，不需要 setup-toolchain.sh 的
# arm64 deb 路径。云端用法见 .github/workflows/build-apk.yml。
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${DSH_SDK:-/tmp/opencode/sdk}"

JDK="${DSH_JDK:-$SDK/jdk}"
BT="${DSH_BT:-$SDK/bt/android-14}"
# Debian arm64 布局里 aapt2/zipalign 在 x/usr/lib/... 下；官方 build-tools zip 里
# 两者就在 BT 根目录。云端用 DSH_AAPT2/DSH_ZIPALIGN 指到 $BT 下即可。
AAPT2="${DSH_AAPT2:-$SDK/x/usr/lib/android-sdk/build-tools/debian/aapt2}"
ZIPALIGN="${DSH_ZIPALIGN:-$SDK/x/usr/lib/android-sdk/build-tools/debian/zipalign}"
ANDROID_JAR="${DSH_ANDROID_JAR:-$SDK/platform34/android-34/android.jar}"
D8_JAR="${DSH_D8_JAR:-$BT/lib/d8.jar}"
APKSIGNER_JAR="${DSH_APKSIGNER_JAR:-$BT/lib/apksigner.jar}"

# LD_LIBRARY_PATH 只为 Debian arm64 aapt2 的私有依赖（libpng16 等）服务；
# 官方 build-tools 自带 lib64/ 不需要它。用 `${VAR-default}`（不带冒号）区分
# 「显式置空」与「未设置」：云端 export DSH_LD_LIBRARY_PATH= 即走官方布局。
export LD_LIBRARY_PATH="${DSH_LD_LIBRARY_PATH-$SDK/x/usr/lib/aarch64-linux-gnu/android:$SDK/x/usr/lib:$SDK/x/usr/lib/aarch64-linux-gnu}${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
export PATH="$JDK/bin:$PATH"

OUT="$ROOT/out"
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$OUT/gen" "$OUT/dex"

echo "==> [1/7] generating icons"
if [ -f "$ROOT/icon-source.png" ]; then
  python3 "$ROOT/make-icon.py"
else
  echo "    icon-source.png 缺失，复用 res/ 里已有的图标"
fi

echo "==> [2/7] compiling resources"
"$AAPT2" compile --dir "$ROOT/res" -o "$OUT/res.zip"

echo "==> [3/7] linking resources"
"$AAPT2" link \
  -o "$OUT/base.apk" \
  -I "$ANDROID_JAR" \
  --manifest "$ROOT/AndroidManifest.xml" \
  --java "$OUT/gen" \
  "$OUT/res.zip"

echo "==> [4/7] compiling java"
# Shizuku SDK（api + provider）以普通 jar 提供：AIDL 已编译在 classes.jar 里，
# 因此不需要 AIDL 编译器，javac + d8 的链路可以直接吃下（2026-10-15 接入）。
SHIZUKU_LIBS="$(find "$ROOT/shizuku-libs" -name '*.jar' 2>/dev/null | tr '\n' ':')"
# Shizuku AIDL 生成的类（shizuku-aidl-gen/）必须一起编译：
# 它们是 moe.shizuku.server.* 的 Stub/Proxy，Shizuku.class 与 ShizukuProvider.class
# 在**方法体验证阶段**就会引用它们——缺了会导致装了 Shizuku 的设备启动即崩
# （用户实测「图标闪一下就没了」）。见 shizuku-aidl-src/ 的说明。
find "$ROOT/java" "$OUT/gen" "$ROOT/shizuku-aidl-gen" -name '*.java' > "$OUT/sources.txt"
"$JDK/bin/javac" -encoding UTF-8 -source 8 -target 8 -nowarn \
  -bootclasspath "$ANDROID_JAR" -classpath "$ANDROID_JAR:$SHIZUKU_LIBS" \
  -d "$OUT/classes" @"$OUT/sources.txt" 2> >(grep -v 'bootstrap class path' >&2 || true)

echo "==> [5/7] dexing"
# ⚠️ 必须把 Shizuku 的 class 一并交给 d8：ShizukuProvider 要作为真实类打进 dex，
# 否则 manifest 里声明的 provider 在运行时找不到实现（授权列表里也不会出现）。
SHIZUKU_CLASSES="$(find "$ROOT/shizuku-libs" -name '*.jar' 2>/dev/null | tr '\n' ' ')"
"$JDK/bin/java" -cp "$D8_JAR" com.android.tools.r8.D8 \
  --lib "$ANDROID_JAR" --min-api 24 --output "$OUT/dex" \
  $SHIZUKU_CLASSES \
  $(find "$OUT/classes" -name '*.class')

echo "==> [6/7] assembling apk"
python3 "$ROOT/assemble.py" "$OUT/base.apk" "$OUT/dex/classes.dex" "$ROOT/libs" "$ROOT/assets" "$OUT/unaligned.apk"
"$ZIPALIGN" -f -p 4 "$OUT/unaligned.apk" "$OUT/aligned.apk"

echo "==> [7/7] signing"
KS="$ROOT/dsh.keystore"
if [ ! -f "$KS" ]; then
  "$JDK/bin/keytool" -genkeypair -keystore "$KS" -alias dsh \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass dshdsh -keypass dshdsh \
    -dname "CN=DeepSeek Harness, OU=dsh, O=dsh, C=CN"
fi
"$JDK/bin/java" -jar "$APKSIGNER_JAR" sign \
  --ks "$KS" --ks-key-alias dsh \
  --ks-pass pass:dshdsh --key-pass pass:dshdsh \
  --out "$OUT/dsh.apk" "$OUT/aligned.apk"

"$JDK/bin/java" -jar "$APKSIGNER_JAR" verify --print-certs "$OUT/dsh.apk" | head -5
ls -la "$OUT/dsh.apk"
echo "DONE: $OUT/dsh.apk"
