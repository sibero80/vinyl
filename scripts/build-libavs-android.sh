#!/usr/bin/env bash
# Cross-compile grandchild/vis_avs (libavs.so) for Android (armeabi-v7a and arm64-v8a)
# using portable WDL-EEL2 bytecode + SIMDe x86->NEON intrinsics translation,
# plus build a host verification CLI to validate .avs presets offline.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
WORK_DIR="$ROOT_DIR/.libavs-build"
SRC_DIR="$WORK_DIR/vis_avs"
SIMDE_DIR="$WORK_DIR/simde"
SHIM_DIR="$WORK_DIR/android_shims"
WRAP_DIR="$WORK_DIR/simde_wrappers"
VIS_AVS_COMMIT="${VIS_AVS_COMMIT:-main}"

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

mkdir -p "$WORK_DIR" "$SHIM_DIR" "$WRAP_DIR"

if [ ! -d "$SRC_DIR/.git" ]; then
    echo "[libavs] Cloning grandchild/vis_avs..."
    git clone --depth 1 https://github.com/grandchild/vis_avs.git "$SRC_DIR"
fi

if [ ! -d "$SIMDE_DIR/.git" ]; then
    echo "[libavs] Cloning SIMDe (x86 intrinsics -> ARM NEON)..."
    git clone --depth 1 https://github.com/simd-everywhere/simde.git "$SIMDE_DIR"
fi

# 1. Create header-only SIMDe wrappers so <immintrin.h>, <mmintrin.h>, <emmintrin.h>, <tmmintrin.h> work on ARMv7/ARM64
cat > "$WRAP_DIR/mmintrin.h" <<'EOF'
#pragma once
#define SIMDE_ENABLE_NATIVE_ALIASES
#include <simde/x86/mmx.h>
EOF
cat > "$WRAP_DIR/xmmintrin.h" <<'EOF'
#pragma once
#define SIMDE_ENABLE_NATIVE_ALIASES
#include <simde/x86/sse.h>
EOF
cat > "$WRAP_DIR/emmintrin.h" <<'EOF'
#pragma once
#define SIMDE_ENABLE_NATIVE_ALIASES
#include <simde/x86/sse2.h>
EOF
cat > "$WRAP_DIR/pmmintrin.h" <<'EOF'
#pragma once
#define SIMDE_ENABLE_NATIVE_ALIASES
#include <simde/x86/sse3.h>
EOF
cat > "$WRAP_DIR/tmmintrin.h" <<'EOF'
#pragma once
#define SIMDE_ENABLE_NATIVE_ALIASES
#include <simde/x86/ssse3.h>
EOF
cat > "$WRAP_DIR/smmintrin.h" <<'EOF'
#pragma once
#define SIMDE_ENABLE_NATIVE_ALIASES
#include <simde/x86/sse4.1.h>
EOF
cat > "$WRAP_DIR/immintrin.h" <<'EOF'
#pragma once
#define SIMDE_ENABLE_NATIVE_ALIASES
#include <simde/x86/mmx.h>
#include <simde/x86/sse.h>
#include <simde/x86/sse2.h>
#include <simde/x86/sse3.h>
#include <simde/x86/ssse3.h>
#include <simde/x86/sse4.1.h>
#include <simde/x86/avx2.h>
EOF
cat > "$WRAP_DIR/intrin.h" <<'EOF'
#pragma once
#include <immintrin.h>
EOF

# 2. Android /dev/urandom UUIDv4 shim + AVS_AUDIO_EXTERNAL stub + render_context GL/X11 check
cat > "$SHIM_DIR/android_uuid.cpp" <<'EOF'
#include "uuid.h"
#include <cstdint>
#include <cstdio>
#include <fcntl.h>
#include <unistd.h>

std::string uuid4() {
    uint8_t b[16] = {0};
    int fd = open("/dev/urandom", O_RDONLY);
    if (fd >= 0) {
        ssize_t got = read(fd, b, sizeof(b));
        (void)got;
        close(fd);
    }
    b[6] = (b[6] & 0x0f) | 0x40;
    b[8] = (b[8] & 0x3f) | 0x80;
    char buf[37];
    snprintf(buf, sizeof(buf),
             "%02x%02x%02x%02x-%02x%02x-%02x%02x-%02x%02x-%02x%02x%02x%02x%02x%02x",
             b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
             b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]);
    return std::string(buf);
}
EOF

cat > "$SHIM_DIR/android_audio_stub.cpp" <<'EOF'
#include "audio_in.h"

AVS_Audio_Input* audio_in_start(avs_audio_input_handler, void*) { return nullptr; }
void audio_in_stop(AVS_Audio_Input*) {}
std::vector<std::string> audio_in_devices() { return {}; }
bool audio_in_select_device(uint32_t) { return false; }
EOF

cat > "$SHIM_DIR/host_avs_test.cpp" <<'EOF'
#include "avs.h"
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <vector>

int main(int argc, char** argv) {
    if (argc < 2) {
        fprintf(stderr, "Usage: %s <preset.avs>...\n", argv[0]);
        return 1;
    }
    AVS_Handle avs = avs_init(nullptr, AVS_AUDIO_EXTERNAL, AVS_BEAT_EXTERNAL);
    if (!avs) {
        fprintf(stderr, "avs_init failed: %s\n", avs_error_str(0));
        return 2;
    }
    const size_t W = 320, H = 180;
    std::vector<uint32_t> fb(W * H, 0);
    float left[576], right[576];
    for (int i = 0; i < 576; i++) {
        float t = i / 48000.0f;
        left[i] = 0.65f * sinf(2.0f * 3.1415926f * 110.0f * t) + 0.30f * sinf(2.0f * 3.1415926f * 440.0f * t);
        right[i] = 0.65f * sinf(2.0f * 3.1415926f * 110.0f * t) + 0.30f * cosf(2.0f * 3.1415926f * 660.0f * t);
    }

    int failures = 0;
    for (int p = 1; p < argc; p++) {
        const char* path = argv[p];
        if (!avs_preset_load(avs, path)) {
            fprintf(stderr, "FAIL load %-50s err=%s\n", path, avs_error_str(avs));
            failures++;
            continue;
        }
        memset(fb.data(), 0, fb.size() * sizeof(uint32_t));
        int64_t t_ms = 0;
        for (int f = 0; f < 6; f++) {
            avs_audio_set(avs, left, right, 576, 48000, (f + 1) * 576);
            avs_render_frame(avs, fb.data(), W, H, t_ms, (f % 3 == 0), AVS_PIXEL_RGB0_8);
            t_ms += 17;
        }
        size_t nonzero = 0;
        for (uint32_t px : fb) {
            if ((px & 0x00FFFFFFu) != 0) nonzero++;
        }
        printf("OK   load %-50s nonblack_px=%zu/%zu\n", path, nonzero, fb.size());
    }
    avs_free(avs);
    return failures > 0 ? 3 : 0;
}
EOF

# 3. Apply safe portable fixes in vis_avs working tree (platform_linux.c + stb_image.h cpuid)
python3 - "$SRC_DIR" <<'PY'
import sys, pathlib
root = pathlib.Path(sys.argv[1])

plat = root / "avs" / "platform_linux.c"
ptxt = plat.read_text()
if "__ANDROID__" not in ptxt:
    ptxt = ptxt.replace(
        "bool thread_decrease_priority(thread_t* thread) {\n    return pthread_setschedprio(*(pthread_t*)thread, 0) == 0;\n}",
        "bool thread_decrease_priority(thread_t* thread) {\n#ifdef __ANDROID__\n    (void)thread;\n    return true;\n#else\n    return pthread_setschedprio(*(pthread_t*)thread, 0) == 0;\n#endif\n}"
    )
    ptxt = ptxt.replace(
        "void* block_aligned = (void*)(((unsigned int)block) & ~(pagesize - 1));",
        "#ifdef EEL_TARGET_PORTABLE\n    (void)block; (void)length; return;\n#else\n    void* block_aligned = (void*)(((uintptr_t)block) & ~(uintptr_t)(pagesize - 1));"
    )
    ptxt = ptxt.replace(
        "        (((unsigned int)block + length + pagesize - 1) & ~(pagesize - 1))\n        - (unsigned int)block_aligned;",
        "        (((uintptr_t)block + length + pagesize - 1) & ~(uintptr_t)(pagesize - 1))\n        - (uintptr_t)block_aligned;"
    )
    ptxt = ptxt.replace(
        "    mprotect((void*)block_aligned, length_aligned, PROT_WRITE | PROT_READ | PROT_EXEC);\n}",
        "    mprotect((void*)block_aligned, length_aligned, PROT_WRITE | PROT_READ | PROT_EXEC);\n#endif\n}"
    )
    plat.write_text(ptxt)

bf = root / "avs" / "vis_avs" / "e_blitterfeedback.cpp"
bftxt = bf.read_text()
if "BLEND4(" in bftxt:
    bf.write_text(bftxt.replace("BLEND4(", "blend_bilinear_2x2("))

t2 = root / "avs" / "vis_avs" / "e_texer2.cpp"
t2txt = t2.read_text()
marker = "    // Adjust width/height\n    --w;\n    --h;"
end_marker = "\n    EMMS\n}\n"
if "!defined(__i386__)" not in t2txt and marker in t2txt and end_marker in t2txt:
    c_body = """#if !defined(__i386__) && !defined(_M_IX86)
    if (!texture || this->iw <= 0 || this->ih <= 0) return;
    double sx = this->config.resize ? sizex : 1.0;
    double sy = this->config.resize ? sizey : 1.0;
    double half_w = 0.5 * this->iw * sx;
    double half_h = 0.5 * this->ih * sy;
    double cx = (x * 0.5 + 0.5) * w;
    double cy = (y * 0.5 + 0.5) * h;
    int x0 = (int)floor(cx - half_w);
    int y0 = (int)floor(cy - half_h);
    int x1 = (int)ceil(cx + half_w);
    int y1 = (int)ceil(cy + half_h);
    int pw = (x1 - x0);
    int ph = (y1 - y0);
    if (pw <= 0 || ph <= 0) return;
    uint32_t cr = (color >> 16) & 0xff, cg = (color >> 8) & 0xff, cb = color & 0xff;
    bool use_col = this->config.colorize;
    for (int py = (y0 < 0 ? 0 : y0); py < (y1 > h ? h : y1); ++py) {
        int ty = ((py - y0) * this->ih) / ph;
        if (ty < 0) ty = 0;
        if (ty >= this->ih) ty = this->ih - 1;
        uint32_t* dst_row = (uint32_t*)&framebuffer[py * w];
        const uint32_t* tex_row = (const uint32_t*)&texture[ty * this->iw];
        for (int px = (x0 < 0 ? 0 : x0); px < (x1 > w ? w : x1); ++px) {
            int tx = ((px - x0) * this->iw) / pw;
            if (tx < 0) tx = 0;
            if (tx >= this->iw) tx = this->iw - 1;
            uint32_t spx = tex_row[tx];
            if (use_col) {
                uint32_t r = (((spx >> 16) & 0xff) * cr) >> 8;
                uint32_t g = (((spx >> 8) & 0xff) * cg) >> 8;
                uint32_t b = ((spx & 0xff) * cb) >> 8;
                spx = (r << 16) | (g << 8) | b;
            }
            blend_default_1px(&spx, &dst_row[px], &dst_row[px]);
        }
    }
    return;
#else
"""
    t2txt = t2txt.replace(marker, c_body + marker, 1).replace(end_marker, "\n    EMMS\n#endif\n}\n", 1)
    t2.write_text(t2txt)

t2m = root / "avs" / "vis_avs" / "e_texer2_macros.h"
t2m_txt = t2m.read_text()
if "!defined(__i386__)" not in t2m_txt:
    t2m_txt = t2m_txt.replace(
        "INLINE int RoundToInt(double x) {\n    int t;\n#ifdef _MSC_VER",
        "INLINE int RoundToInt(double x) {\n#if !defined(__i386__) && !defined(_M_IX86)\n    return (int)(x >= 0.0 ? x + 0.5 : x - 0.5);\n#else\n    int t;\n#ifdef _MSC_VER"
    )
    t2m_txt = t2m_txt.replace(
        "        return t;\n}\n\nINLINE int FloorToInt",
        "        return t;\n#endif\n}\n\nINLINE int FloorToInt"
    )
    t2m.write_text(t2m_txt)

el = root / "avs" / "vis_avs" / "e_effectlist.cpp"
eltxt = el.read_text()
if "int which = (int)parm;" in eltxt:
    el.write_text(eltxt.replace("int which = (int)parm;", "int which = (int)(intptr_t)parm;"))

md = root / "avs" / "vis_avs" / "e_multidelay.cpp"
mdtxt = md.read_text()
if "(uint32_t)b." in mdtxt:
    mdtxt = (
        mdtxt.replace("(uint32_t)b.", "(uintptr_t)b.")
             .replace("uint32_t size = ", "uintptr_t size = ")
             .replace("uint32_t l = ", "uintptr_t l = ")
             .replace("uint32_t d = ", "uintptr_t d = ")
             .replace("uint32_t pre_seg_size =", "uintptr_t pre_seg_size =")
    )
    md.write_text(mdtxt)

vd = root / "avs" / "vis_avs" / "e_videodelay.cpp"
vdtxt = vd.read_text()
if "(uint32_t)this->" in vdtxt:
    vdtxt = (
        vdtxt.replace("(uint32_t)this->", "(uintptr_t)this->")
             .replace("uint32_t size =", "uintptr_t size =")
             .replace("uint32_t l = ", "uintptr_t l = ")
             .replace("uint32_t d = ", "uintptr_t d = ")
             .replace("uint32_t presegsize = ", "uintptr_t presegsize = ")
    )
    vd.write_text(vdtxt)

aud = root / "avs" / "vis_avs" / "audio.cpp"
audtxt = aud.read_text()
if '    printf("set: %ld\\n", end_time_samples);' in audtxt:
    aud.write_text(audtxt.replace('    printf("set: %ld\\n", end_time_samples);', '    // printf("set: %ld\\n", end_time_samples);'))

inst = root / "avs" / "vis_avs" / "instance.h"
itxt = inst.read_text()
if "global_ram = nullptr;" not in itxt:
    itxt = (
        itxt.replace("        void* global_ram;", "        void* global_ram = nullptr;")
            .replace("        char visdata[2][2][AUDIO_BUFFER_LEN];", "        char visdata[2][2][AUDIO_BUFFER_LEN] = {};")
            .replace("        bool log_errors;", "        bool log_errors = false;")
            .replace(
                "        const char* (*pre_compile_hook)(void* ctx, char* code, void* avs_instance);",
                "        const char* (*pre_compile_hook)(void* ctx, char* code, void* avs_instance) = nullptr;"
            )
            .replace(
                "        void (*post_compile_hook)(void* avs_instance);",
                "        void (*post_compile_hook)(void* avs_instance) = nullptr;"
            )
            .replace("    bool key_states[256];", "    bool key_states[256] = {};")
            .replace("    bool mouse_button_states[8];", "    bool mouse_button_states[8] = {};")
    )
    inst.write_text(itxt)

mov = root / "avs" / "vis_avs" / "e_movement.cpp"
mtxt = mov.read_text()
if "src = (uint32_t*)framebuffer + skip_pix;" not in mtxt:
    mtxt = mtxt.replace(
        "        if (this->config.blend_mode == BLEND_SIMPLE_5050) {\n            src += skip_pix;\n            dest += skip_pix;",
        "        if (this->config.blend_mode == BLEND_SIMPLE_5050) {\n            src = (uint32_t*)framebuffer + skip_pix;\n            dest = (uint32_t*)fbout + skip_pix;",
    ).replace(
        "blend_bilinear_2x2(&src[offs],",
        "blend_bilinear_2x2((uint32_t*)framebuffer + offs,",
    )
    mov.write_text(mtxt)

ss = root / "avs" / "vis_avs" / "e_superscope.cpp"
stxt = ss.read_text()
if "int idx0 = (int)audio_index;" not in stxt:
    stxt = stxt.replace(
        "            double audio_lerp = audio_index - (int)audio_index;\n"
        "            double audio_value =\n"
        "                (audio_data[(int)audio_index] ^ sign_invert) * (1.0f - audio_lerp)\n"
        "                + (audio_data[(int)audio_index + 1] ^ sign_invert) * (audio_lerp);\n"
        "            *this->vars.v = audio_value / 128.0 - 1.0;\n"
        "            *this->vars.i = (double)i / (double)(num_lines - 1);",
        "            int idx0 = (int)audio_index;\n"
        "            if (idx0 < 0) idx0 = 0;\n"
        "            if (idx0 > 575) idx0 = 575;\n"
        "            int idx1 = (idx0 < 575) ? (idx0 + 1) : 575;\n"
        "            double audio_lerp = audio_index - idx0;\n"
        "            double audio_value =\n"
        "                (audio_data[idx0] ^ sign_invert) * (1.0f - audio_lerp)\n"
        "                + (audio_data[idx1] ^ sign_invert) * (audio_lerp);\n"
        "            *this->vars.v = audio_value / 128.0 - 1.0;\n"
        "            *this->vars.i = num_lines > 1 ? (double)i / (double)(num_lines - 1) : 0.0;",
    )
    ss.write_text(stxt)
PY

# 4. Generate standalone CMakeLists.txt for building libavs (Android ARM/x86) + host test
cat > "$SHIM_DIR/CMakeLists.txt" <<EOF
cmake_minimum_required(VERSION 3.18)
project(vis_avs_android VERSION 2.82 LANGUAGES C CXX)

set(VIS_AVS_DIR "$SRC_DIR")
set(SHIM_DIR "$SHIM_DIR")
set(WRAP_DIR "$WRAP_DIR")
set(SIMDE_DIR "$SIMDE_DIR")

file(GLOB SRC_FILES_EEL2
    "\${VIS_AVS_DIR}/avs/3rdparty/WDL-EEL2/eel2/nseel-caltab.c"
    "\${VIS_AVS_DIR}/avs/3rdparty/WDL-EEL2/eel2/nseel-cfunc.c"
    "\${VIS_AVS_DIR}/avs/3rdparty/WDL-EEL2/eel2/nseel-compiler.c"
    "\${VIS_AVS_DIR}/avs/3rdparty/WDL-EEL2/eel2/nseel-eval.c"
    "\${VIS_AVS_DIR}/avs/3rdparty/WDL-EEL2/eel2/nseel-lextab.c"
    "\${VIS_AVS_DIR}/avs/3rdparty/WDL-EEL2/eel2/nseel-ram.c"
    "\${VIS_AVS_DIR}/avs/3rdparty/WDL-EEL2/eel2/nseel-yylex.c"
)

file(GLOB SRC_FILES_AVS_COMMON
    "\${VIS_AVS_DIR}/avs/vis_avs/audio.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/avs*.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/blend.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/e_*.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/effect*.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/*.c"
    "\${VIS_AVS_DIR}/avs/vis_avs/files.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/handles.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/image.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/instance.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/linedraw.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/matrix.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/preset_json_schema.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/render_context.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/r_transition.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/video.cpp"
    "\${VIS_AVS_DIR}/avs/vis_avs/video_libav.cpp"
    "\${VIS_AVS_DIR}/avs/platform.c"
    "\${VIS_AVS_DIR}/avs/platform_linux.c"
    "\${VIS_AVS_DIR}/avs/3rdparty/md_fft.cpp"
    "\${VIS_AVS_DIR}/avs/3rdparty/pevents.cpp"
    "\${SHIM_DIR}/android_uuid.cpp"
    "\${SHIM_DIR}/android_audio_stub.cpp"
)
# Exclude GUI/test/example files that shouldn't be in libavs
list(FILTER SRC_FILES_AVS_COMMON EXCLUDE REGEX ".*/e_example_effect\\\\.cpp$")

add_library(avs SHARED
    \${SRC_FILES_EEL2}
    \${SRC_FILES_AVS_COMMON}
)

set_target_properties(avs PROPERTIES
    CXX_STANDARD 17
    CXX_STANDARD_REQUIRED ON
    OUTPUT_NAME "avs"
)

if(NOT ANDROID)
    set(LIBAVS_SIMD_INC "\${SIMDE_DIR}")
else()
    set(LIBAVS_SIMD_INC "\${WRAP_DIR}" "\${SIMDE_DIR}")
endif()

target_include_directories(avs PRIVATE
    "\${VIS_AVS_DIR}/avs/vis_avs"
    "\${VIS_AVS_DIR}/avs"
    "\${VIS_AVS_DIR}/avs/3rdparty"
    "\${VIS_AVS_DIR}/avs/3rdparty/WDL-EEL2/eel2"
    \${LIBAVS_SIMD_INC}
)

target_compile_definitions(avs PRIVATE
    EEL_TARGET_PORTABLE
    FORCE_CPP_FILESYSTEM_API
    MAX_PATH=4096
    NO_MMX
    NO_FFMPEG
    NO_PIPEWIRE
    WFMO
    _USE_MATH_DEFINES
)

if(ANDROID)
    target_compile_options(avs PRIVATE
        -O2
        -fsigned-char
        -Wno-everything
        -fPIC
    )
    target_link_libraries(avs PRIVATE log dl)
else()
    target_compile_definitions(avs PRIVATE
        SIMD_MODE_X86_SSE
        SIMDE_ENABLE_NATIVE_ALIASES
    )
    target_compile_options(avs PRIVATE
        -O2
        -fsigned-char
        -w
        -msse4.1
        -fPIC
    )
    target_link_libraries(avs PRIVATE pthread dl m)
    add_executable(host_avs_test "\${SHIM_DIR}/host_avs_test.cpp")
    set_target_properties(host_avs_test PROPERTIES CXX_STANDARD 17)
    target_include_directories(host_avs_test PRIVATE "\${VIS_AVS_DIR}/avs/vis_avs")
    target_link_libraries(host_avs_test PRIVATE avs m)
endif()
EOF

# 5. Build Android ABIs
ABIS="${1:-armeabi-v7a arm64-v8a}"
for ABI in $ABIS; do
    BUILD_DIR="$WORK_DIR/build-$ABI"
    JNI_DIR="$ROOT_DIR/android-tv/app/src/main/jniLibs/$ABI"
    echo "[libavs] Configuring & building $ABI (API 26, portable EEL2 + SIMDe NEON)..."
    cmake "${GENERATOR_ARGS[@]}" \
        -S "$SHIM_DIR" \
        -B "$BUILD_DIR" \
        -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" \
        -DANDROID_ABI="$ABI" \
        -DANDROID_PLATFORM=android-26 \
        -DANDROID_STL=c++_shared \
        -DCMAKE_BUILD_TYPE=Release

    cmake --build "$BUILD_DIR" -j"$(nproc)"
    mkdir -p "$JNI_DIR"
    cp "$BUILD_DIR/libavs.so" "$JNI_DIR/libavs.so"
    if [ -n "$STRIP_BIN" ]; then
        "$STRIP_BIN" --strip-unneeded "$JNI_DIR/libavs.so"
    fi
    echo "[libavs] Installed $(ls -lh "$JNI_DIR/libavs.so" | awk '{print $5, $9}')"
done

# 6. Build host test binary for Linux offline preset validation
HOST_BUILD="$WORK_DIR/build-host"
echo "[libavs] Building host verification tool..."
cmake "${GENERATOR_ARGS[@]}" \
    -S "$SHIM_DIR" \
    -B "$HOST_BUILD" \
    -DCMAKE_BUILD_TYPE=Release
cmake --build "$HOST_BUILD" -j"$(nproc)"

# 7. Install headers for NDK JNI wrapper
INC_OUT="$ROOT_DIR/android-tv/app/src/main/cpp/third_party/libavs/include"
mkdir -p "$INC_OUT"
cp "$SRC_DIR/avs/vis_avs/avs.h" "$INC_OUT/avs.h"

echo ""
echo "[libavs] Success! Host test binary: $HOST_BUILD/host_avs_test"
