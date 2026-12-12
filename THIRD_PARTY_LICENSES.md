# Third-Party Components & Acknowledgments

## 1. libprojectM v4 (Optional Native MilkDrop Engine)
- **Upstream:** https://github.com/projectM-visualizer/projectm (commit `9e26f5b`, v4.2.x)
- **License:** GNU Lesser General Public License v2.1 (`LGPL-2.1`)
- **Integration:** Headers are included under `android-tv/app/src/main/cpp/third_party/projectm/include/` to keep the repository lightweight. Running `./scripts/build-projectm-android.sh` builds `libprojectM-4.so` dynamically from source and places it into `android-tv/app/src/main/jniLibs/<abi>/`. Under LGPL-2.1, end users may rebuild and replace `libprojectM-4.so` independently.

## 2. MilkDrop `.milk` Presets (`android-tv/app/src/main/assets/milkdrop/`)
- **Upstream:** https://github.com/projectM-visualizer/presets-cream-of-the-crop (curated subset)
- **License Notice:** Per the upstream `LICENSE.md`, classic MilkDrop presets were released freely into the community/public domain over two decades while individual preset authors retain original copyright claims. Contact upstream or open an issue if any preset should be removed.

## 3. Bluetooth & Embedded Linux Stack (Raspberry Pi Bridge)
- **BlueZ + BlueALSA (`bluez-alsa-utils`):** Receives wireless A2DP stereo audio on Raspberry Pi OS and exposes an ALSA capture PCM without requiring PulseAudio or PipeWire.
- **Linux USB FunctionFS (`g_ffs` / `libcomposite`):** Exposes custom Bulk IN/OUT USB endpoints directly to Android's `UsbManager` without requiring USB Audio Class kernel modules on the TV.

## 4. Bundled Demo Audio (`android-tv/app/src/main/assets/demo/vinyl_demo.ogg`)
- **Author & License:** 100%-original procedural audio synthesized from scratch by `tools/generate_demo_track.py` and released into the public domain / CC0-1.0 (as well as MIT under this repository).
