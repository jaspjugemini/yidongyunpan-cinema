#!/usr/bin/env bash
# 下载构建所需的第三方二进制到 thirdparty/（不进仓库，见 THIRD_PARTY.md）
set -euo pipefail
cd "$(dirname "$0")"

SHERPA_VERSION="${SHERPA_VERSION:-v2.0.4}"
mkdir -p thirdparty/jniLibs/arm64-v8a

if [ ! -f thirdparty/commons-compress.jar ]; then
  echo "== commons-compress 1.21 =="
  curl -fL -o thirdparty/commons-compress.jar \
    https://repo1.maven.org/maven2/org/apache/commons/commons-compress/1.21/commons-compress-1.21.jar
fi

if [ ! -f thirdparty/jniLibs/arm64-v8a/libsherpa-onnx-jni.so ] \
   || [ ! -f thirdparty/jniLibs/arm64-v8a/libonnxruntime.so ]; then
  echo "== sherpa-onnx $SHERPA_VERSION (android) =="
  tmp="$(mktemp -d)"
  trap 'rm -rf "$tmp"' EXIT
  curl -fL -o "$tmp/sherpa-android.tar.bz2" \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/$SHERPA_VERSION/sherpa-onnx-$SHERPA_VERSION-android.tar.bz2"
  tar -xjf "$tmp/sherpa-android.tar.bz2" -C "$tmp" \
    ./jniLibs/arm64-v8a/libsherpa-onnx-jni.so \
    ./jniLibs/arm64-v8a/libonnxruntime.so
  cp "$tmp/jniLibs/arm64-v8a/libsherpa-onnx-jni.so" \
     "$tmp/jniLibs/arm64-v8a/libonnxruntime.so" \
     thirdparty/jniLibs/arm64-v8a/
fi

echo "DEPS_OK"
ls -lh thirdparty/commons-compress.jar thirdparty/jniLibs/arm64-v8a/
