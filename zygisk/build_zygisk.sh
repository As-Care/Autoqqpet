#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
ZYGISK_DIR="$ROOT_DIR/zygisk"

# 从 app/build.gradle 读取版本号与包名
VERSION_NAME="$(grep -E 'versionName\s+"[^"]+"' "$ROOT_DIR/app/build.gradle" | head -n1 | sed -E 's/.*"([^"]+)".*/\1/')"
VERSION_CODE="$(grep -E 'versionCode\s+[0-9]+' "$ROOT_DIR/app/build.gradle" | head -n1 | sed -E 's/.*versionCode[[:space:]]+([0-9]+).*/\1/')"
APP_ID="$(grep -E 'applicationId\s+"[^"]+"' "$ROOT_DIR/app/build.gradle" | head -n1 | sed -E 's/.*"([^"]+)".*/\1/')"

if [ -z "$VERSION_NAME" ] || [ -z "$VERSION_CODE" ] || [ -z "$APP_ID" ]; then
    echo "ERROR: 无法从 app/build.gradle 解析版本信息" >&2
    exit 1
fi

# 自动查找 NDK
NDK_DIR="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK_DIR" ] && [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk" ]; then
    NDK_DIR="$(ls -d "$ANDROID_HOME/ndk"/* 2>/dev/null | sort -V | tail -n1 || true)"
fi
if [ -z "$NDK_DIR" ] && [ -d "/Users/ashang/code/githubFile/CarPToCarO/.tools/android-sdk/ndk" ]; then
    NDK_DIR="$(ls -d /Users/ashang/code/githubFile/CarPToCarO/.tools/android-sdk/ndk/* 2>/dev/null | sort -V | tail -n1 || true)"
fi
if [ -z "$NDK_DIR" ] || [ ! -d "$NDK_DIR/toolchains/llvm/prebuilt" ]; then
    echo "ERROR: 未找到 Android NDK，请设置 ANDROID_NDK_HOME 或 ANDROID_HOME" >&2
    exit 1
fi

HOST_TAG="$(ls "$NDK_DIR/toolchains/llvm/prebuilt" | head -n1)"
TOOLCHAIN="$NDK_DIR/toolchains/llvm/prebuilt/$HOST_TAG/bin"

BUILD_DIR="$ZYGISK_DIR/build"
STAGE_DIR="$BUILD_DIR/stage"
rm -rf "$BUILD_DIR"
mkdir -p "$STAGE_DIR/zygisk"

COMMON_FLAGS=(
    -std=c++20
    -O2
    -fPIC
    -shared
    -fvisibility=hidden
    -fvisibility-inlines-hidden
    -fno-exceptions
    -fno-rtti
    -ffunction-sections
    -fdata-sections
    -Wall
    -Wextra
    -DMODULE_PKG="\"$APP_ID\""
    -I"$ZYGISK_DIR/jni"
    -static-libstdc++
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,--exclude-libs,ALL
    -s
)

echo "Building arm64-v8a.so (v${VERSION_NAME}, pkg=${APP_ID})..."
"$TOOLCHAIN/aarch64-linux-android26-clang++" \
    "${COMMON_FLAGS[@]}" \
    "$ZYGISK_DIR/jni/main.cpp" \
    -lz \
    -o "$STAGE_DIR/zygisk/arm64-v8a.so"

echo "Building armeabi-v7a.so..."
"$TOOLCHAIN/armv7a-linux-androideabi26-clang++" \
    "${COMMON_FLAGS[@]}" \
    "$ZYGISK_DIR/jni/main.cpp" \
    -lz \
    -o "$STAGE_DIR/zygisk/armeabi-v7a.so"

# 复制模板文件并生成 module.prop
cp -R "$ZYGISK_DIR/template/." "$STAGE_DIR/"

cat > "$STAGE_DIR/module.prop" <<EOF
id=autoqqpet_zygisk
name=Autoqqpet Zygisk
version=v${VERSION_NAME}
versionCode=${VERSION_CODE}
author=Autoqqpet
description=Autoqqpet 零 Hook 纯内存 Zygisk 注入模块（仅注入 QQ 主进程，加载后自动卸载 .so，无需 LSPosed）
EOF

# 规范 ZIP 内文件权限（避免构建环境 umask 导致 0600/0700）
find "$STAGE_DIR" -type d -exec chmod 0755 {} +
find "$STAGE_DIR" -type f -exec chmod 0644 {} +
chmod 0755 "$STAGE_DIR/META-INF/com/google/android/update-binary" "$STAGE_DIR/customize.sh"

OUT_ZIP="$ROOT_DIR/releases/Autoqqpet-Zygisk-v${VERSION_NAME}.zip"
mkdir -p "$ROOT_DIR/releases"
rm -f "$OUT_ZIP"
(cd "$STAGE_DIR" && zip -r9q "$OUT_ZIP" .)
chmod 0644 "$OUT_ZIP"

echo "Built Zygisk module: $OUT_ZIP"
ls -lh "$OUT_ZIP" "$STAGE_DIR/zygisk/"*.so
