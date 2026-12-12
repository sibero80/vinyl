# Changelog

All notable changes to **VinylViz** are documented in this file.

## [3.1.0] - 2026-12-12
### Added
- **2 New Y2K Visualizers (#16–#17):** *Locomotion: White Dot Tunnel* (curved dot-matrix vertex tunnel) and *Locomotion: Amber Radial Blocks* (stepped amber ring blocks) running at **59.9 fps** on `720p HWC` (`18` total presets).
- **In-App A/V Sync Offset (`-200ms` to `+200ms`):** Stereo PCM16 delay ring in `AudioEngine` configurable from Settings in `10ms` steps to align visuals with soundbars/AVRs or TV processing delay.
- **In-App Pi LED Strip Controls (`LED_CFG`):** Live TV-remote adjustment for LED Mode (`Reactive`, `Warm Ambient`, `Off`), LED Brightness (`0–255`), and LED Count (`10–300`), synced with `/etc/vinyl-bridge.conf`.
- **Bluetooth Wizard `BT_FORGET`:** Press `◀` on any paired/connected emitter in the Setup Wizard to remove stale bonds directly from the TV remote.
- **First-Run Bridge Banner:** Dismissible bottom hint in Demo Synth mode that auto-hides whenever USB or LAN UDP audio starts.
- **Raster Android TV Assets:** Pre-rendered `320×180` `drawable-xhdpi/tv_banner.png` and multi-density `mipmap/ic_launcher.png` icons for compatibility across stock Google TV and third-party launchers (e.g. FLauncher).
- **Showcase & Community Files:** Added `docs/images/` preset showcase, Hardware Compatibility Matrix, `CONTRIBUTING.md`, `CHANGELOG.md`, and GitHub issue templates.

### Changed
- **100% Offline & Local Architecture:** Removed all external track recognition (Shazam / ACRCloud / Gemini), album-art fetching, and LRCLIB lyric services so VinylViz operates completely offline with zero API keys or external dependencies.
- **Default Render Quality → `720p HWC`:** Defaults fresh installs to `1280×720` (`3×` integer scaling to 4K on `MesonHwc2` `DEVICE` scanout) so all 18 presets lock at **59.8–60.0 fps** out of the box (`900p` and `1080p` remain selectable).
- **Reliable Pi Bluetooth Reconnection:** `bt_auto_agent.py` now keeps `discoverable on` & `pairable on` whenever no device is actively connected (listening to BlueZ D-Bus `PropertiesChanged` events), and `vinyl_bridge.c` automatically resets stale `br-connection-key-missing` bonds during pairing retries.

## [3.0.0] - 2026-12-11
### Added
- Initial public release of VinylViz: custom FunctionFS USB Bulk audio/LED/control bridge (`VID 0x1209 / PID 0x5649`) for Raspberry Pi Zero W / Zero 2 W and Mali-G31-optimized OpenGL ES 3.2 visualizer app (`libprojectM` v4 `.milk` engine, shader binary disk caching, `32×18` vertex warp mesh, dihedral kaleidoscope folding, and off-thread radix-2 FFT).
