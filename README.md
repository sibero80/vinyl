# VinylViz — Bluetooth Turntable to Android TV Visualizer + WS2812B LED Bridge

Turn any **Bluetooth-enabled vinyl turntable** (or USB microphone) into a **60 FPS hardware-accelerated Winamp / Windows Media Player / MilkDrop TV visualizer** over HDMI on **Chromecast with Google TV / Android TV**, complete with **live Song ID**, **synced lyrics**, **album-art color palettes**, and **synchronized WS2812B ambient LED strips** driven by a **Raspberry Pi Zero W / Zero 2 W**.

---

## Why USB Bulk Instead of a Standard USB Microphone?

Chromecast with Google TV (`sabrina`, Android 14 kernel `5.15`) and many Android TV kernels ship **without kernel USB Audio Class drivers** (`# CONFIG_SND_USB_AUDIO is not set`). However, `usbfs` and `android.hardware.usb.UsbManager` **are** enabled.

**VinylViz** solves this with a custom Linux **FunctionFS USB Bulk IN/OUT gadget (`VID 0x1209 / PID 0x5649`)** on the Pi Zero W:
- Works on **Chromecast with Google TV (4K / HD)** and standard Android TV devices with zero kernel modifications or root required on the TV.
- Streams **uncompressed 44.1 / 48 kHz PCM16 stereo audio** (`VIN1`) to the TV with drift-compensated resampling.
- Sends **real-time RGB frames** (`LED1`) and **bidirectional control JSON** (`CMD1` / `RSP1`) back over the same USB cable to pair Bluetooth turntables and toggle Pi Wi-Fi directly from your TV remote.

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

## Hardware Bill of Materials (BOM)

| Component | Purpose | Notes |
|---|---|---|
| **Chromecast with Google TV** (or Android TV w/ USB-OTG) | Renders visuals + plays HDMI audio | Tested on Chromecast 4K (`sabrina`, Mali-G31 MP2) |
| **Raspberry Pi Zero W** or **Pi Zero 2 W** | Bluetooth A2DP sink + USB gadget + LED SPI driver | Use Pi's **inner Micro-USB `USB` port** (not `PWR IN`) |
| **USB-C PD Hub** + **≥30W PD PSU** | Connects Pi Zero W to Chromecast + powers both | **Keep Pi 15–30 cm away from USB 3.0 hub** via shielded USB cable to prevent 2.4 GHz EMI on Bluetooth! |
| **WS2812B / SK6812 5V LED Strip** *(optional)* | Room ambient lighting synced to music & palettes | Default 60 LEDs (configurable up to 300 in `/etc/vinyl-bridge.conf`) |
| **74AHCT125** + **330 Ω resistor** + **470–1000 µF cap** *(optional)* | 3.3V→5V fast level shifter + data protection | Avoid slow I²C BSS138 shifters or TXS0108E for 800 kHz WS2812B signals |
| **External 5V PSU (5A–10A)** *(optional)* | Powers LED strip directly | **Never** power a full LED strip from Pi pins or Chromecast hub |

### Optional WS2812B Wiring (`GPIO 10 / SPI0 MOSI`)
- **Pi Pin 19 (`GPIO 10 / SPI0 MOSI`)** → `74AHCT125` `1A` input (`1OE` tied to `GND`, `VCC` = `5V`)
- **`74AHCT125` `1Y` output** → **330 Ω resistor** → LED strip **`DIN`**
- **External 5V PSU `+5V`** → LED strip **`+5V`** (with **470–1000 µF** capacitor across `+5V`/`GND`)
- **External 5V PSU `GND`** ↔ LED strip **`GND`** ↔ **Pi Pin 6 (`GND`)** *(common ground required)*

---

## Features & Visualizers

### 16 Hardware-Accelerated OpenGL ES 3.2 Presets
Optimized specifically for embedded TV GPUs (**ARM Mali-G31 MP2**): off-thread radix-2 FFT + log-bin LUT DSP, `256×1` L1-cached palette LUT textures, `32×18` vertex warp mesh, branchless dihedral kaleidoscope folding, `GL_OES_get_program_binary` shader disk cache, and pure `MesonHwc2` `DEVICE` hardware scanout.

| # | Preset | Verified Chromecast FPS (`900p Crisp` / `1080p Native`) |
|---:|---|---:|
| 1 | MilkDrop: Plasma Warp | **59.9 fps** / 58.7 fps |
| 2 | WMP: Alchemy Nebula | **59.9 fps** / 52.4 fps |
| 3 | WMP: Bars & Waves | **59.9 fps** / **59.9 fps** |
| 4 | WMP: Fire Storm | **59.9 fps** / **59.9 fps** |
| 5 | WMP: Ocean Mist | **60.0 fps** / **59.9 fps** |
| 6 | WMP: Phosphor Scope *(1080p XY line beam)* | **60.0 fps** / **59.1 fps** |
| 7 | WMP: Battery Kaleidoscope | **60.0 fps** / 53.2 fps |
| 8 | WMP: Ambience Liquid | **59.9 fps** / 55.2 fps |
| 9 | Winamp: Geiss Classic | **59.9 fps** / **60.0 fps** |
| 10 | Winamp: AVS 3D Knot *(3D wire Lissajous)* | **59.9 fps** / **60.0 fps** |
| 11 | Winamp: MilkDrop Mandala | **59.9 fps** / 43.9 fps |
| 12 | Winamp: AVS Matrix Spectrum | **59.9 fps** / **59.9 fps** |
| 13 | MilkDrop: Hyperspace Tunnel | **59.9 fps** / 48.3 fps |
| 14 | Vinyl Groove Radial | **59.8 fps** / 49.3 fps |
| 15 | GLES 3.2: Compute Galaxy *(4,096 SSBO particles)* | **59.9 fps** / **60.0 fps** |
| 16 | MilkDrop Native (`libprojectM` v4, 20 `.milk` presets)* | **60.0 fps** / 57.3–59.9 fps |

*\*Preset #16 activates automatically when `libprojectM-4.so` is compiled via `./scripts/build-projectm-android.sh`.*

### Smart Playback & TV UI
- **First-Time Turntable Setup Wizard:** Scans nearby Bluetooth emitters from the Pi Zero W and pairs/trusts from the TV remote (no SSH required after install).
- **Automatic & On-Demand Audio ID:** Identifies vinyl tracks (artist, title, album art, primary genre) and suggests matching visualizers + extracts 3-color **Album Art (Auto)** palettes driving both shaders and WS2812B LEDs.
- **Synced Lyrics Overlay:** Fetches timestamped `.lrc` lyrics via LRCLIB and scrolls line-by-line during playback.
- **Pi Wi-Fi Smart Radio Toggle (`ON` / `AUTO` / `OFF`):** On single-radio Pi Zero W boards, `AUTO` pauses Wi-Fi while Bluetooth A2DP is actively streaming over USB to eliminate 2.4 GHz stutter, and resumes Wi-Fi 20 seconds after playback stops.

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

---

### 2. Build & Install the Android TV App (`VinylViz`)

Requires JDK 17–21 and Android SDK (API 35 platform + CMake 3.22+ + NDK):

```bash
cd vinyl/android-tv
./gradlew assembleDebug
```

> **Optional — Enable Preset #16 (`libprojectM` Native `.milk` Support):**
> The APK builds cleanly out-of-the-box with Presets #1–#15. To compile and bundle `libprojectM-4.so` (`armeabi-v7a` + `arm64-v8a`) for Preset #16, run:
> ```bash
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
- **◀ / ▶:** Cycle visualizer presets (1–16)
- **▲ / ▼:** Adjust visualizer sensitivity gain (`0.4x – 4.0x`)
- **OK / Center / Menu:** Open 12-row Settings Drawer (MilkDrop sub-presets, Color Palettes, Render Quality `540p`/`720p`/`900p`/`1080p`, Lyrics toggle, Audio ID, Pi Wi-Fi toggle, BT Wizard, GPU Benchmark)
- **Play / Pause:** Toggle 20-second preset auto-cycle
- **Back:** Show HUD / close menus

---

## Testing Without Hardware (LAN UDP Mode)
Even before building the Pi bridge, you can stream stereo audio + monitor `LED1` sync frames over LAN UDP from any computer:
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
- **`CMD1` / `RSP1` (TV ↔ Pi JSON):** `STATUS`, `WIFI:ON|AUTO|OFF`, `BT_SCAN`, `BT_PAIR:<MAC>`, `BT_FORGET:<MAC>`

---

## Known Limitations & Roadmap (Contributions Welcome!)

Before shipping this publicly for broad non-developer audiences, note these gaps/opportunities identified during review:

1. **Prebuilt APK & GitHub Actions CI:** Currently users must install Android Studio/SDK + NDK to compile the APK. Adding a GitHub Actions workflow that builds signed/unsigned APKs (with prebuilt `libprojectM-4.so`) and publishes GitHub Releases would make installation one click (`adb install`).
2. **Pre-Built Raspberry Pi OS `.img` Releases:** Running `install.sh` requires SSH/Wi-Fi knowledge; publishing a ready-to-flash `.img.xz` for **Raspberry Pi Imager** would make Pi setup zero-CLI.
3. **Standalone App-Side Turn-On / First-Run Onboarding:** When VinylViz launches without a Pi connected yet, it plays the Demo Synth and shows `OK: Menu`. A dedicated "Connect Hardware Bridge / Test over LAN" onboarding banner with Pi setup instructions and an in-app **Audio Setup / Sync Delay Calibration** slider would help new users.
4. **In-App Controls for Pi Settings:** Right now `LED_COUNT`, `LED_BRIGHTNESS`, `WIFI_PAUSE_ON_USB_AUDIO`, and forgetting old paired BT devices live partly in `/etc/vinyl-bridge.conf` (though `LED_COUNT` already syncs in `STATUS`). Adding LED brightness/count sliders and `BT_FORGET:<MAC>` directly in the TV UI drawer would remove all SSH edits.
5. **Android `UsbManager` Background Persistence & Boot Receiver:** Android TV shows a USB permission dialog when the Pi reconnects unless the user checks "Always open VinylViz". Ensuring a `UsbAccessory`/manifest workflow handles cold-boot hub enumeration cleanly without requiring relaunching improves appliance-mode UX.
6. **Direct Turntable Pairing on Chromecast vs Pi + Micro-USB Pico 2 W Firmware:** Adding a TinyUSB firmware target in `pico-vinyl-bridge/` for the Raspberry Pi **Pico 2 W** would let users build a $7 instant-boot microcontroller bridge with no Linux SD card at all.
7. **Audio ID Sustainability:** The current Audio ID client uses an unauthenticated discovery endpoint (`SongRec` style) and LRCLIB; adding user-configurable AcoustID / MusicBrainz or local microphone fallback makes Audio ID resilient if upstream endpoints rate-limit or change.

---

## License
- Project source code: [MIT License](LICENSE)
- Third-party libraries & presets: see [THIRD_PARTY_LICENSES.md](THIRD_PARTY_LICENSES.md)
