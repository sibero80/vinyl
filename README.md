# VinylViz — 100% Offline Bluetooth Turntable → Android TV Visualizer + WS2812B LED Bridge

Turn any **Bluetooth-enabled vinyl turntable** (or USB microphone) into a **60 FPS hardware-accelerated Winamp / Windows Media Player / MilkDrop / Locomotion Y2K TV visualizer** over HDMI on **Chromecast with Google TV / Android TV**, with **synchronized WS2812B room lighting** driven by a **Raspberry Pi Zero W / Zero 2 W**.

**100% Local & Privacy-First:** Zero cloud APIs, zero API keys, zero accounts, zero tracking. *(Android's `INTERNET` permission is declared solely for optional local-network UDP sockets to stream/test audio over LAN).*

---

## Visual Showcase

| Locomotion: White Dot Tunnel (2001) | Locomotion: Amber Radial Blocks (2001) |
|---|---|
| ![Locomotion White Dot Tunnel](docs/images/locomotion-white-tunnel.jpg) | ![Locomotion Amber Radial Blocks](docs/images/locomotion-amber-blocks.jpg) |

---

## Why USB Bulk Instead of a Standard USB Microphone?

Chromecast with Google TV (`sabrina`, Android 14 kernel `5.15`) and many Android TV kernels ship **without kernel USB Audio Class drivers** (`# CONFIG_SND_USB_AUDIO is not set`). However, `usbfs` and `android.hardware.usb.UsbManager` **are** enabled.

**VinylViz** solves this with a custom Linux **FunctionFS USB Bulk IN/OUT gadget (`VID 0x1209 / PID 0x5649`)** on the Pi Zero W:
- Works on **Chromecast with Google TV (4K / HD)** and standard Android TV devices with zero kernel modifications or root required on the TV.
- Streams **uncompressed 44.1 / 48 kHz PCM16 stereo audio** (`VIN1`) to the TV with drift-compensated resampling and **`±200 ms` A/V sync calibration**.
- Sends **real-time RGB frames** (`LED1`) and **bidirectional control JSON** (`CMD1` / `RSP1`) back over the same USB cable to pair/forget Bluetooth turntables, tune LED count/brightness/mode, and toggle Pi Wi-Fi directly from your TV remote.

---

## Architecture

```
LP Turntable ──(BT A2DP @ 44.1kHz)──► Raspberry Pi Zero W / 2 W (BlueALSA + vinyl_bridge)
                                              │                             ▲
                             USB Bulk IN      │                             │ USB Bulk OUT (LED1 + CMD1)
                             (or LAN UDP:5000)▼                             │ (or LAN UDP:5001)
                                       USB-C PD Hub ◄──────► Chromecast / Android TV (VinylViz APK)
                                              │                             │
                                          5V Power                     HDMI 48kHz Audio +
                                         (30W+ PD)                    OpenGL ES 3.2 @ 60 FPS
                                                                            │
                                       Pi GPIO 10 (SPI0 MOSI) ──────────────┘
                                       └─► 74AHCT125 ─► 330 Ω ─► WS2812B LED Strip
```

---

## Hardware Compatibility Matrix & BOM

| Component | Tested / Supported | Notes |
|---|---|---|
| **TV / Streaming Stick** | **Chromecast with Google TV (4K `sabrina`)**, Android TV 8.0+ (API 26+) w/ USB Host | Defaults to `720p HWC` (`3×` integer scale on 4K `MesonHwc2` for pure `DEVICE` 60 FPS scanout) |
| **Bridge Board** | **Raspberry Pi Zero W (v1.1)**, **Raspberry Pi Zero 2 W** | Plug into the Pi's **inner Micro-USB `USB` OTG port** (not `PWR IN`) |
| **USB-C PD Hub + PSU** | PD hub w/ USB-A ports + **≥30W USB-C PD PSU** | **Keep Pi 15–30 cm away from USB 3.0 hub** via shielded USB cable to prevent 2.4 GHz EMI on Bluetooth! |
| **Bluetooth Turntable** | **MYKESONIC**, Audio-Technica, Sony, Victrola A2DP transmitters (`Just-Works`) | Pi stays discoverable & pairable whenever idle and auto-recovers stale `br-connection-key-missing` bonds |
| **WS2812B / SK6812 Strip** *(optional)* | 5V addressable RGB strips (`1–300` LEDs) | Default 60 LEDs; count, brightness (`0–255`), and mode (`Reactive`/`Warm Ambient`/`Off`) tunable from TV remote |
| **Level Shifter** *(optional)* | **74AHCT125** + **330 Ω resistor** + **470–1000 µF cap** | **Use 74AHCT125** — slow bidirectional shifters (BSS138 / TXS0108E) distort 800 kHz WS2812B waveforms |
| **LED Strip Power** *(optional)* | Dedicated **5V 5A–10A PSU** w/ common `GND` to Pi Pin 6 | **Never** power a full LED strip from Pi pins or Chromecast hub |

### Optional WS2812B Wiring (`GPIO 10 / SPI0 MOSI`)
- **Pi Pin 19 (`GPIO 10 / SPI0 MOSI`)** → `74AHCT125` `1A` input (`1OE` tied to `GND`, `VCC` = `5V`)
- **`74AHCT125` `1Y` output** → **330 Ω resistor** → LED strip **`DIN`**
- **External 5V PSU `+5V`** → LED strip **`+5V`** (with **470–1000 µF** capacitor across `+5V`/`GND`)
- **External 5V PSU `GND`** ↔ LED strip **`GND`** ↔ **Pi Pin 6 (`GND`)** *(common ground required)*

---

## Features & Visualizers

### 37 OpenGL ES 3.2 Visualizers & Native Classic Engines (150+ Playable Presets)
Optimized specifically for embedded TV GPUs (**ARM Mali-G31 MP2**): playback-head-synchronized **2048-point radix-2 FFT** (`23.4 Hz/bin` @ `10.67 ms` hops) DSP pipeline with 28 Hz turntable rumble HPF, gated AGC, pink-noise tilt, temporal-HPSS/HPS **Main Melody tracker** (pitch height, strength, note onset & 1-freq Goertzel stereo pan), peak-picked refractory-gated **Kick / Snare / Hi-Hat** stem detectors, **50 Hz autocorrelation BPM lock**, 12-note chromagram, verse/chorus hype envelope, Newtonian bar gravity, and Monstercat spatial smoothing — paired with `256×1` L1-cached palette LUT textures, `32×18` vertex warp mesh, branchless dihedral kaleidoscope folding, `64×128` spectrogram ring texture, `GL_OES_get_program_binary` shader disk cache, adaptive FBO `libprojectM` + `libavs` upscaling, async double-buffered PBO reactivity tracing (`tools/eval_reactivity.py`), and pure `MesonHwc2` `DEVICE` hardware scanout.

| # | Preset | Engine / Notes |
|---:|---|---|
| 1–17 | Classics & Y2K Suite | Plasma Warp, WMP Alchemy/Bars/Fire/Ocean/Scope/Battery/Ambience, Geiss Classic, AVS Knot/Matrix, MilkDrop Mandala/Tunnel, Vinyl Radial, Compute Galaxy, Locomotion Tunnels (**59.8–60.0 fps**) |
| 18–28 | Studio, Physical & Stem Suite | Pulse Studio Analyzer, GLava Radial, GLMViz Waterfall, CRT Oscilloscope, Onset Rhythm World, WhiteCap 3D Ridge, G-Force FlowField, Chladni Plate, Vinyl 33⅓ RPM Platter, Stem Constellation & 4-Instrument Stage |
| 29 | WMP: Spikes & Amoeba | Ported from MIT `Manaiakalani/now-playing` starburst spikes + organic membrane |
| 30 | WMP: Particle Sheet | Ported from MIT `Manaiakalani/now-playing` tilted XP magenta→cyan 3D dot sheet |
| 31 | WMP: Energy Bliss | Clean-room XP Media Center luminous aurora ribbons |
| 32 | Winamp: Geiss Vector Plasma | 10-map polar/tunnel/black-hole warp + 4 waveforms adapted from BSD 3-Clause `geissomatik/geiss` |
| 33 | Classic: GOOM Flow | Clean-room GOOM 2k4-inspired spiral tentacle zoom flow |
| 34 | Winamp 2.x: Classic Analyzer | Authentic 19-band green→yellow→red segmented LED bars + mini scope |
| 35 | WMP: Classic Suite *(18 sub-presets)* | Unified `now-playing` feedback shader (*Plenoptic*, *Musical Colors*, *Battery*, *Alchemy*, *Ambience*) |
| 36 | Winamp Native (`libavs`, 20 `.avs` presets)* | Async double-buffered WDL-EEL2 + SIMDe NEON engine w/ melody mouse steering & custom `/sdcard/VinylViz/avs/` folder |
| 37 | MilkDrop Native (`libprojectM` v4, 80 `.milk` presets + 64 textures)* | Auto-skip failed shaders, melody touch waves, DSP beat sync & custom `/sdcard/VinylViz/milkdrop*/` folders (**59.9 fps**) |

*\*Presets #36 and #37 activate automatically when native libraries are compiled via `./scripts/build-libavs-android.sh` and `./scripts/build-projectm-android.sh`.*

### Smart Playback & TV-Remote Control
- **Audio Reactivity & DSP Tuning Sub-Menu:** Switch live between 4 curated DSP profiles (**Balanced Vinyl**, **Club Punchy**, **Smooth Ambient**, **Studio Accurate**) or tune Auto Gain (AGC), input gain trim, treble tilt (`0` to `+6 dB/oct`), dB noise floor (`-70` to `-35 dB`), Newtonian gravity falloff, spatial smoothing, onset sensitivity, audio-driven shader motion, rising zero-crossing scope lock, spectral-centroid timbre tinting, vinyl side-end ambient idle, and a **28 Hz turntable rumble HPF** — with real-time AGC, autocorrelation BPM, Key (`C–B`), Hype %, and `K/S/H/M` stem meters.
- **Favorites (`★`), Beat-Synced Crossfading & Foreground Overlays:** Star favorite presets (`OK ★` in Settings) and cycle **All** or **★ Favorites** on strong beats/breaks with 1.4s FBO crossfades, plus optional **Triggered Scope**, **Bottom Spectrum**, **Corner VU + Goniometer**, **Melody + Stem HUD**, or **Sync Timeline Debug** overlays over any of the 37 visualizers (plus `tools/eval_reactivity.py` for automated multi-genre A/V sync & contrast scoring).
- **10 Curated Color Palettes + 7 WLED/LedFx Strip Patterns:** Switch between **Center Spectrum**, **Beat Waterfall**, **Bass + Sparkle**, **Dual Stereo VU**, **Chord Mood Wash**, **Melody + Stems**, and **Screen Ambilight** (sampling the live `16×9` GPU framebuffer probe for real-time screen-matched colors even in native `.milk`/`.avs`) alongside 10 color palettes applied simultaneously to OpenGL shaders and WS2812B LEDs.
- **Turntable Bluetooth Wizard (`BT_SCAN` / `BT_PAIR` / `BT_FORGET`):** Scans nearby Bluetooth emitters from the Pi Zero W, pairs/connects with `OK`, and forgets old devices with `◀` — no SSH required after setup.
- **In-App LED Strip Tuning (`LED_CFG`):** Adjust LED mode (`Reactive` / `Warm Ambient` / `Off`), brightness (`0–255`), and strip length (`10–300`) directly from the TV remote; saved automatically to `/etc/vinyl-bridge.conf`.
- **A/V Sync Offset (`-200ms` to `+200ms`):** Compensate for soundbar/AVR HDMI latency or TV picture processing delay in `10ms` steps.
- **Pi Wi-Fi Smart Radio Toggle (`ON` / `AUTO` / `OFF`):** On single-radio Pi Zero W boards, `AUTO` pauses Wi-Fi while Bluetooth A2DP is actively streaming over USB to eliminate 2.4 GHz stutter, and resumes Wi-Fi 20 seconds after playback stops.
- **Friendly No-Bridge Banner:** Shows a dismissible setup hint on Demo Synth until a USB, Music Assistant Sendspin, or LAN UDP audio source starts.
- **Music Assistant Sendspin v1 Satellite (`_sendspin._tcp` on port `8928`):** Automatically advertises VinylViz on your LAN so **Music Assistant** (including Spotify Connect, AirPlay, and local libraries) discovers VinylViz as a sample-synced TV speaker + visualizer + WS2812B Ambilight satellite. Supports zero-config unpaired streaming (`unpaired_access`) as well as optional `SP:0...` pairing tokens (`OK` on the **Music Assistant (Sendspin)** row in the Settings Drawer).
- **Synced Music Assistant Lyrics (`LRCLIB`):** When streaming via Music Assistant, automatically displays a toggleable 3-line karaoke overlay synchronized to exact `track_progress` using free, keyless [LRCLIB](https://lrclib.net) timestamps (idle/turntable modes remain 100% offline with zero external queries).
- **Silent Idle by Default:** Launches silently (`IDLE (WAITING FOR AUDIO)`) until Music Assistant, USB turntable audio, or LAN UDP starts streaming; built-in demo audio plays only when `Audio Input Mode` is set to `DEMO`.

---

## Quick Start

### 1. Set Up the Raspberry Pi Zero W / Zero 2 W

#### Option A: Direct Install via SSH (Pi already booted on Wi-Fi)
```bash
git clone https://github.com/sibero80/vinyl.git
cd vinyl/pi-vinyl-bridge
sudo ./install.sh
sudo reboot   # required once so dwc2 USB gadget & spi0 overlays load
```

#### Option B: Stage a Freshly Flashed microSD Card (Zero-Touch First Boot)
1. Flash **Raspberry Pi OS Lite** (configure Wi-Fi & SSH in Raspberry Pi Imager).
2. Mount `bootfs` and `rootfs` on your PC, then run:
   ```bash
   sudo ./pi-vinyl-bridge/prepare-sd.sh /mnt/bootfs /mnt/rootfs
   ```
3. Boot the Pi Zero W once on Wi-Fi; `vinyl-firstboot.service` automatically installs BlueALSA, compiles `vinyl_bridge`, and enables the USB gadget (~3–5 min on Pi Zero W v1).

#### Recommended: Enable Read-Only OverlayFS After Setup
Because Chromecast USB hubs may cut power without shutting down Linux:
```bash
sudo raspi-config nonint enable_overlayfs && sudo reboot
```
*(Note: OverlayFS protects the SD card from sudden power cuts; disable temporarily if you want `WIFI:` or `LED_CFG:` edits persisted across reboots in `/etc/vinyl-bridge.conf`.)*

---

### 2. Build & Install the Android TV App (`VinylViz`)

Requires JDK 17–21 and Android SDK (API 35 platform + CMake 3.22+ + NDK):

```bash
cd vinyl/android-tv
./gradlew assembleDebug
```

> **Optional — Enable Native Winamp AVS (#36 `libavs`) & MilkDrop (#37 `libprojectM`) Support:**
> The APK builds cleanly out-of-the-box with Presets #1–#35. To compile and bundle native `libavs.so` (20 classic `.avs` presets) and `libprojectM-4.so` (80 `.milk` presets + 64 textures) for `armeabi-v7a` + `arm64-v8a`, run:
> ```bash
> ./scripts/build-libavs-android.sh
> ./scripts/build-projectm-android.sh
> cd android-tv && ./gradlew assembleDebug
> ```

Deploy to Chromecast / Android TV (enable **Developer options → Wireless debugging** or USB debugging first):
```bash
./scripts/deploy-tv.sh <TV_IP>:<ADB_PORT>
```

---

### 3. Connect & Pair Your Turntable
1. Plug the Pi Zero W's **inner Micro-USB `USB` port** into your USB-C PD hub attached to Chromecast (use a shielded cable to keep the Pi at least 15 cm away from the hub).
2. Accept Android's **USB Device Permission** prompt on the TV (one-time per hub/session).
3. Put your vinyl turntable into Bluetooth pairing mode. The **Turntable Setup Wizard** opens automatically when `paired_count == 0` (or press **OK → Bluetooth Emitter Wizard**).

### Remote Controls
- **◀ / ▶:** Cycle visualizer presets (`1–37`)
- **▲ / ▼:** Adjust active quick setting (**Gain**, **Sub-Preset**, **Palette**, or **Auto-Cycle** — see HUD indicator)
- **Hold OK (Center):** Cycle what **▲ / ▼** controls (**Gain → Sub-Preset → Palette → Auto-Cycle**), letting you browse all WMP Suite / AVS / MilkDrop sub-presets without opening menus
- **Hold ▼ (Down):** Open compact **Playback Bar** (`Play/Pause`, `Prev`, `Next`, `Lyrics ON/OFF`, `Input Mode`)
- **Tap OK / Center / Menu:** Open 18-row Settings Drawer (Visualizers, dynamic Sub-Presets for WMP Suite/AVS/MilkDrop, Color Palettes, Foreground Overlays, Render Quality `540p`/`720p HWC`/`900p`/`1080p`, A/V Sync Offset, DSP Tuning incl. `Melody Orb Sphere` toggle, LED Mode/Pattern/Brightness/Count, Pi Wi-Fi, BT Wizard, Music Assistant Sendspin Toggle & Pairing Token, Music Assistant Lyrics Toggle, Input Mode `AUTO`/`USB`/`UDP`/`SENDSPIN`/`DEMO`, Auto-Cycle, 37-Preset GPU Benchmark)
- **Play / Pause / Next / Previous:** Control Music Assistant playback when streaming via Sendspin (or toggle preset auto-cycle when idle)
- **Back:** Hide bridge banner / close menus / show HUD

---

## Testing Without Hardware (Built-in Demo Track & LAN UDP)
- **Built-In Royalty-Free Demo Track:** On launch without a bridge attached (or when `Audio Input Mode` is `DEMO`), VinylViz automatically loops a bundled 32-second stereo synth-funk track (`assets/demo/vinyl_demo.ogg`, generated from scratch by [tools/generate_demo_track.py](tools/generate_demo_track.py)) so you can test all 37 visualizers (and 150+ engine sub-presets), stereo goniometers, VU correlation meters, and onset detectors with zero hardware connected.
- **LAN UDP Streamer:** You can also stream live test audio and monitor `LED1` sync frames over LAN UDP from any computer:
  ```bash
  python3 tools/send_test_audio.py --host <TV_IP> --listen-leds
  ```

---

## Wire Protocol (`VIN1` / `LED1` / `CMD1` / `RSP1`)
Custom bridges (e.g., Raspberry Pi Pico 2 W or ESP32-S3) work plug-and-play if they expose USB Bulk IN/OUT (`VID 0x1209`, `PID 0x5649`) or UDP ports `5000`/`5001`:

- **`VIN1` (Pi/Bridge → TV):** 12-byte little-endian header + `frameCount × 4` bytes stereo PCM16
  `["VIN1", u16 seq, u16 sampleRate, u8 channels(2), u8 flags, u16 frameCount, int16[] pcm]`
- **`LED1` (TV → Pi/Bridge):** 8-byte header + `ledCount × 3` bytes RGB
  `["LED1", u8 mode, u8 brightness, u16 ledCount, uint8[] rgb]`
- **`CMD1` / `RSP1` (TV ↔ Pi JSON):** `STATUS`, `WIFI:ON|AUTO|OFF`, `LED_CFG:<count>:<bright>:<mode>`, `BT_SCAN`, `BT_PAIR:<MAC>`, `BT_FORGET:<MAC>`

---

## Roadmap (Planned Next Steps)
1. **GitHub Actions CI & Prebuilt Release APKs:** Automated multi-ABI builds bundling `libprojectM-4.so` and publishing sideload-ready APKs to GitHub Releases.
2. **One-Line Pi Installer & Prebuilt `.img.xz`:** Single-command `curl | sudo bash` installer and ready-to-flash Raspberry Pi Imager images.
3. **Raspberry Pi Pico 2 W Firmware (`pico-vinyl-bridge/`):** TinyUSB Bulk IN/OUT (`VID 0x1209 / PID 0x5649`) + BTstack A2DP Sink + PIO WS2812B driver (~$7 BOM, ~1s boot, no SD card).
4. **Audio-Visual Reactivity & Sync Refinement (`VisualizerRenderer.kt` / `AudioAnalyzer.kt`):** Deeper multi-genre tuning across all 37 shaders so kick, snare, bassline groove, and melody phrasing produce tighter, more structured musical structure and less high-frequency visual noise.

---

## Contributing & License
- Contributions welcome — see [CONTRIBUTING.md](CONTRIBUTING.md) and [CHANGELOG.md](CHANGELOG.md).
- Project source code: [MIT License](LICENSE)
- Third-party libraries & presets: see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)
