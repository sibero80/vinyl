#!/usr/bin/env bash
# Cross-compile libprojectM v4 for Android (armeabi-v7a and arm64-v8a) and bundle
# libprojectM-4.so into android-tv/app/src/main/jniLibs/<abi>/ for Preset #16 (.milk).
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="$ROOT_DIR/.projectm-build"
SRC_DIR="$WORK_DIR/projectm"
PROJECTM_COMMIT="${PROJECTM_COMMIT:-9e26f5b}"

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
    SDK_DIR="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
    if [ -d "$SDK_DIR/ndk" ]; then
        ANDROID_NDK_HOME="$(ls -1d "$SDK_DIR"/ndk/* 2>/dev/null | sort -V | tail -n1 || true)"
    fi
fi

if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -f "$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" ]; then
    echo "Error: ANDROID_NDK_HOME not found. Set ANDROID_NDK_HOME or install NDK via Android SDK Manager."
    exit 1
fi

TOOLCHAIN="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake"
STRIP_BIN="$(find "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt" -name llvm-strip 2>/dev/null | head -n1 || true)"
GENERATOR_ARGS=()
if command -v ninja >/dev/null 2>&1; then
    GENERATOR_ARGS=(-G Ninja)
fi

mkdir -p "$WORK_DIR"
if [ ! -d "$SRC_DIR/.git" ]; then
    echo "[projectM] Cloning upstream projectM..."
    git clone --recursive https://github.com/projectM-visualizer/projectm.git "$SRC_DIR"
    git -C "$SRC_DIR" checkout "$PROJECTM_COMMIT"
    git -C "$SRC_DIR" submodule update --init --recursive
fi

ABIS="${1:-armeabi-v7a arm64-v8a}"
for ABI in $ABIS; do
    BUILD_DIR="$WORK_DIR/build-$ABI"
    INSTALL_DIR="$WORK_DIR/install-$ABI"
    JNI_DIR="$ROOT_DIR/android-tv/app/src/main/jniLibs/$ABI"

    echo "[projectM] Configuring & building $ABI (API 26, GLES3)..."
    cmake "${GENERATOR_ARGS[@]}" \
        -S "$SRC_DIR" \
        -B "$BUILD_DIR" \
        -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" \
        -DANDROID_ABI="$ABI" \
        -DANDROID_PLATFORM=android-26 \
        -DANDROID_STL=c++_shared \
        -DCMAKE_BUILD_TYPE=Release \
        -DCMAKE_INSTALL_PREFIX="$INSTALL_DIR" \
        -DENABLE_GLES=ON \
        -DBUILD_SHARED_LIBS=ON \
        -DENABLE_SYSTEM_PROJECTM_EVAL=OFF \
        -DENABLE_SDL_UI=OFF \
        -DENABLE_PLAYLIST=OFF

    cmake --build "$BUILD_DIR" -j"$(nproc)"
    cmake --install "$BUILD_DIR"

    mkdir -p "$JNI_DIR"
    cp "$INSTALL_DIR/lib/libprojectM-4.so" "$JNI_DIR/libprojectM-4.so"
    if [ -n "$STRIP_BIN" ]; then
        "$STRIP_BIN" --strip-unneeded "$JNI_DIR/libprojectM-4.so"
    fi
    echo "[projectM] Installed $(ls -lh "$JNI_DIR/libprojectM-4.so" | awk '{print $5, $9}')"
done

# Refresh headers in case commit changed
FIRST_ABI="$(echo "$ABIS" | awk '{print $1}')"
if [ -d "$WORK_DIR/install-$FIRST_ABI/include/projectM-4" ]; then
    mkdir -p "$ROOT_DIR/android-tv/app/src/main/cpp/third_party/projectm/include/projectM-4"
    cp -r "$WORK_DIR/install-$FIRST_ABI/include/projectM-4/." \
        "$ROOT_DIR/android-tv/app/src/main/cpp/third_party/projectm/include/projectM-4/"
fi

echo ""
echo "[projectM] Complete! Rebuild Android TV APK now with:"
echo "  cd $ROOT_DIR/android-tv && ./gradlew assembleDebug"
