#!/usr/bin/env bash
# 云盘影院构建：纯 Java + 安卓框架 API，手动 aapt2/javac/d8 打包。
# 需要 JDK 17 与 Android SDK 34。可用环境变量：
#   JAVA_HOME / ANDROID_HOME       工具链位置（默认尝试 ./toolchain/ 下的布局）
#   VERSION_CODE / VERSION_NAME    版本（默认 104 / 0.104.0）
#   SIGNING_STORE_PASS             keystore 密码
#   SIGNING_KEY_ALIAS / SIGNING_KEY_PASS  密钥别名/密码（默认 yidongyunpan-cinema / 同 store 密码）
set -euo pipefail
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-$PWD/toolchain/jdk}"
export ANDROID_HOME="${ANDROID_HOME:-$PWD/toolchain/android-sdk}"
export PATH="$JAVA_HOME/bin:$PATH"
BT="$ANDROID_HOME/build-tools/34.0.0"
PLATFORM="$ANDROID_HOME/platforms/android-34/android.jar"
APP="$PWD/app"
OUT="$PWD/build"
VERSION_CODE="${VERSION_CODE:-104}"
VERSION_NAME="${VERSION_NAME:-0.104.0}"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/gen" dist

if [ ! -f thirdparty/commons-compress.jar ] \
   || [ ! -f thirdparty/jniLibs/arm64-v8a/libsherpa-onnx-jni.so ]; then
  ./fetch-deps.sh
fi

echo "== compile resources =="
"$BT/aapt2" compile --dir "$APP/res" -o "$OUT/res.zip"
"$BT/aapt2" link -o "$OUT/app-unsigned.apk" \
  -I "$PLATFORM" \
  --manifest "$APP/AndroidManifest.xml" \
  --min-sdk-version 26 \
  --target-sdk-version 34 \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --java "$OUT/gen" \
  "$OUT/res.zip"

echo "== compile java =="
find "$APP/src" "$OUT/gen" -name '*.java' > "$OUT/sources.txt"
"$JAVA_HOME/bin/javac" --release 11 -encoding UTF-8 \
  -classpath "$PLATFORM:$PWD/thirdparty/commons-compress.jar" \
  -d "$OUT/classes" @"$OUT/sources.txt"

echo "== dex =="
"$BT/d8" --lib "$PLATFORM" --min-api 26 --output "$OUT/dex" \
  $(find "$OUT/classes" -name '*.class') "$PWD/thirdparty/commons-compress.jar"

echo "== package =="
cd "$OUT/dex" && zip -q "$OUT/app-unsigned.apk" classes.dex && cd "$OLDPWD"
# sherpa-onnx 原生库（arm64）：识别引擎 + onnxruntime
mkdir -p "$OUT/lib/arm64-v8a"
cp thirdparty/jniLibs/arm64-v8a/libsherpa-onnx-jni.so \
   thirdparty/jniLibs/arm64-v8a/libonnxruntime.so "$OUT/lib/arm64-v8a/"
cd "$OUT" && zip -q -r app-unsigned.apk lib && cd "$OLDPWD"
"$BT/zipalign" -p -f 4 "$OUT/app-unsigned.apk" "$OUT/app-aligned.apk"

STORE_PASS="${SIGNING_STORE_PASS:-}"
KEY_ALIAS="${SIGNING_KEY_ALIAS:-yidongyunpan-cinema}"
if [ ! -f "$PWD/signing.keystore" ]; then
  if [ -z "$STORE_PASS" ]; then
    STORE_PASS="yidongyunpan-cinema-local"
    echo "提醒：未设 SIGNING_STORE_PASS，已用本地默认密码生成新签名密钥。"
    echo "正式分发请设自己的密码，并妥善保管 signing.keystore（勿提交到仓库）。"
  fi
  "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$PWD/signing.keystore" \
    -alias "$KEY_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -storepass "$STORE_PASS" -keypass "${SIGNING_KEY_PASS:-$STORE_PASS}" \
    -dname "CN=Yidongyunpan Cinema, O=Personal, C=CN" >/dev/null
fi
if [ -z "$STORE_PASS" ]; then
  echo "已有 signing.keystore，但未设 SIGNING_STORE_PASS，无法签名。" >&2
  exit 1
fi

APK="dist/yidongyunpan-cinema-v${VERSION_CODE}.apk"
"$BT/apksigner" sign --ks "$PWD/signing.keystore" \
  --ks-key-alias "$KEY_ALIAS" \
  --ks-pass "pass:$STORE_PASS" --key-pass "pass:${SIGNING_KEY_PASS:-$STORE_PASS}" \
  --out "$APK" "$OUT/app-aligned.apk"
"$BT/apksigner" verify --print-certs "$APK" | head -3
ls -lh "$APK"
echo BUILD_OK
