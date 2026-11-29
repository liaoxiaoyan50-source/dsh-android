#!/usr/bin/env bash
# Build the DeepSeek Harness Android APK on an arm64 Linux host.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${DSH_SDK:-/tmp/opencode/sdk}"

JDK="$SDK/jdk"
BT="$SDK/bt/android-14"
AAPT2="$SDK/x/usr/lib/android-sdk/build-tools/debian/aapt2"
ZIPALIGN="$SDK/x/usr/lib/android-sdk/build-tools/debian/zipalign"
ANDROID_JAR="$SDK/platform34/android-34/android.jar"

export LD_LIBRARY_PATH="$SDK/x/usr/lib/aarch64-linux-gnu/android:$SDK/x/usr/lib:$SDK/x/usr/lib/aarch64-linux-gnu${LD_LIBRARY_PATH:+:$LD_LIBRARY_PATH}"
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
"$JDK/bin/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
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
"$JDK/bin/java" -jar "$BT/lib/apksigner.jar" sign \
  --ks "$KS" --ks-key-alias dsh \
  --ks-pass pass:dshdsh --key-pass pass:dshdsh \
  --out "$OUT/dsh.apk" "$OUT/aligned.apk"

"$JDK/bin/java" -jar "$BT/lib/apksigner.jar" verify --print-certs "$OUT/dsh.apk" | head -5
ls -la "$OUT/dsh.apk"
echo "DONE: $OUT/dsh.apk"
