---
name: Bug Report
about: Report a crash, audio stutter, Bluetooth pairing issue, or GPU FPS regression
title: "[Bug]: "
labels: bug
---

## Environment
- **TV / Streaming Device:** *(e.g. Chromecast with Google TV 4K `sabrina`, Nvidia Shield, Fire TV)*
- **Android Version:**
- **Bridge Hardware:** *(e.g. Pi Zero W, Pi Zero 2 W, LAN UDP test script, or Demo Synth)*
- **Turntable / Audio Source:**
- **Render Quality & Preset:** *(e.g. `720p HWC`, Preset #16)*

## Describe the Issue
A clear summary of what happened and what you expected.

## Telemetry / Logs (if available)
For Android TV telemetry without root:
```bash
adb shell "dumpsys activity top | grep -E 'VinylVizStats|VinylVizPi|VinylVizBench'"
```
For Raspberry Pi logs:
```bash
journalctl -u vinyl-bridge -u vinyl-bt-agent -u bluealsa -n 40 --no-pager
```
