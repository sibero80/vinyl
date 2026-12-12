# Third-Party Components & Acknowledgments

## 1. libprojectM v4 (Optional Native MilkDrop Engine)
- **Upstream:** https://github.com/projectM-visualizer/projectm (commit `9e26f5b`, v4.2.x)
- **License:** GNU Lesser General Public License v2.1 (`LGPL-2.1`)
- **Integration:** Headers are included under `android-tv/app/src/main/cpp/third_party/projectm/include/` to keep the repository lightweight. Running `./scripts/build-projectm-android.sh` builds `libprojectM-4.so` dynamically from source and places it into `android-tv/app/src/main/jniLibs/<abi>/`. Under LGPL-2.1, end users may rebuild and replace `libprojectM-4.so` independently.

## 2. MilkDrop `.milk` Presets & Textures (`android-tv/app/src/main/assets/milkdrop*/`)
- **Upstream:** https://github.com/projectM-visualizer/presets-cream-of-the-crop (80 curated `.milk` presets) & https://github.com/projectM-visualizer/presets-milkdrop-texture-pack (64 referenced textures)
- **License Notice:** Per the upstream `LICENSE.md`, classic MilkDrop presets were released freely into the community/public domain over two decades while individual preset authors retain original copyright claims. Contact upstream or open an issue if any preset should be removed.

## 3. Native Winamp AVS Engine (`libavs.so`, Optional Preset #36)
- **Upstream:** https://github.com/grandchild/vis_avs (BSD 3-Clause) + [`simd-everywhere/simde`](https://github.com/simd-everywhere/simde) (MIT)
- **Integration:** Running `./scripts/build-libavs-android.sh` cross-compiles `libavs.so` cleanly with portable WDL-EEL2 bytecode and NEON intrinsics, plus bundles 20 classic `.avs` presets in `android-tv/app/src/main/assets/avs/`.

## 4. Windows Media Player Classic Suite & Geiss Shaders (`VisualizerRenderer.kt`)
- **`Manaiakalani/now-playing`** (https://github.com/Manaiakalani/now-playing, **MIT License**): GLSL shader reference and preset configurations for *WMP: Classic Suite* (18 sub-presets across Plenoptic, Musical Colors, Battery, Alchemy, Ambience), *WMP: Spikes & Amoeba*, and *WMP: Particle Sheet*.
- **`geissomatik/geiss`** (https://github.com/geissomatik/geiss, **BSD 3-Clause License**): Polar/crystal vector warp equations adapted for *Winamp: Geiss Vector Plasma*.

## 5. Bluetooth & Embedded Linux Stack (Raspberry Pi Bridge)
- **BlueZ + BlueALSA (`bluez-alsa-utils`):** Receives wireless A2DP stereo audio on Raspberry Pi OS and exposes an ALSA capture PCM without requiring PulseAudio or PipeWire.
- **Linux USB FunctionFS (`g_ffs` / `libcomposite`):** Exposes custom Bulk IN/OUT USB endpoints directly to Android's `UsbManager` without requiring USB Audio Class kernel modules on the TV.

## 4. Bundled Demo Audio (`android-tv/app/src/main/assets/demo/vinyl_demo.ogg`)
- **Author & License:** 100%-original procedural audio synthesized from scratch by `tools/generate_demo_track.py` and released into the public domain / CC0-1.0 (as well as MIT under this repository).

## 6. Music Assistant Sendspin v1 Satellite (`android-tv/app/src/main/java/com/vinylviz/sendspin/`)
- **Sendspin Protocol Specification (`Sendspin/spec`):** https://github.com/Sendspin/spec — Open Home Foundation (**Community Specification License 1.0**). Wire framing, `Noise_KKpsk2_25519_ChaChaPoly_SHA256` authentication, `pairing_psk` (`SP:0...`), and role schemas (`player@v1`, `metadata@v1`, `controller@v1`).
- **Sendspin Time Filter (`Sendspin/time-filter`):** https://github.com/Sendspin/time-filter — Open Home Foundation (**Apache License 2.0**). Two-state Kalman clock offset/drift estimator ported to Kotlin in `SendspinTimeFilter.kt`.
- **`SendspinDroid` (`chrisuthe/SendspinDroid`):** https://github.com/chrisuthe/SendspinDroid (**MIT License**) — Reference Android TV Sendspin satellite patterns (`AudioTrack` playback-head sync & NSD advertisement).
- **BouncyCastle (`org.bouncycastle:bcprov-jdk18on`):** https://www.bouncycastle.org/ (**MIT / Bouncy Castle License**) — Low-level X25519, SHA-256, HMAC, and ChaCha20-Poly1305 cryptographic primitives.
- **Java-WebSocket (`org.java-websocket:Java-WebSocket`):** https://github.com/TooTallNate/Java-WebSocket (**MIT License**) — Lightweight embedded WebSocket server for incoming Music Assistant Sendspin satellite connections.

## 7. Synchronized Lyrics (`LyricsManager.kt`, Optional in Music Assistant Mode)
- **LRCLIB (`lrclib.net`):** https://lrclib.net (**Public Community API**, keyless, open-source database) — Optional synced LRC lyrics lookup performed exclusively during Music Assistant Sendspin playback when enabled.
