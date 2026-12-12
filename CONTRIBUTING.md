# Contributing to VinylViz

Thank you for helping improve **VinylViz**! Contributions ranging from new GLSL visualizer presets and hardware compatibility reports to Pi bridge improvements are welcome.

## Project Layout
- `android-tv/` — Kotlin + OpenGL ES 3.2 + JNI (`libprojectM-4`) Android TV / Chromecast application.
- `pi-vinyl-bridge/` — C FunctionFS USB Bulk + ALSA/BlueALSA + SPI0 WS2812B daemon and Python BlueZ pairing agent for Raspberry Pi Zero W / Zero 2 W.
- `scripts/` — Build & deploy helpers (`build-projectm-android.sh`, `deploy-tv.sh`).
- `tools/` — LAN UDP test generator and LED frame monitor (`send_test_audio.py`).

## Coding & Contribution Guidelines
1. **Keep the Runtime Offline-First:** Core audio streaming, visualizers, and LED sync must work without internet access or external API keys.
2. **Test GPU Shaders on Embedded GPUs:**
   - Avoid `mediump` large hash constants (e.g. `43758.5453`) that overflow IEEE-754 FP16 on ARM Mali GPUs; prefer zero-trig bounded hashes or explicit `highp`.
   - Keep `View` overlays `View.GONE` when idle so `MesonHwc2` stays in pure `DEVICE` scanout (`60.0 fps`).
   - Run the in-app **18-Preset GPU FPS Benchmark** before submitting preset changes.
3. **Compile Checks Before Opening a PR:**
   - Android TV: `cd android-tv && ./gradlew assembleDebug`
   - Raspberry Pi C daemon: `gcc -O2 -Wall -Wextra -Werror vinyl_bridge.c -lasound -lpthread -lm -o vinyl_bridge`
   - Python / Shell: `python3 -m py_compile` and `bash -n`
4. **Never Commit Personal Secrets or LAN Captures:** Do not commit local `local.properties`, keystore files, personal MAC addresses/IPs, or ADB captures.

## Submitting Hardware Reports
Tested VinylViz on another Android TV box, USB-C hub, Bluetooth turntable, or LED controller? Please use the **Hardware Compatibility Report** issue template so we can add your setup to the compatibility matrix!
