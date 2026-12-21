# Changelog

All notable changes to **VinylViz** are documented in this file.

## [4.6.0] - 2026-12-21
### Added & Fixed
- **Scrollable TV Menus (`MainActivity.kt`):** Wrapped the **Settings Drawer** (18 rows), **Audio Reactivity & DSP** sub-menu (15 rows, live telemetry pinned at bottom), and **Bluetooth Setup Wizard** list inside D-pad-safe `MaxHeightScrollView` containers with automatic scroll-into-view and `[idx/total]` headers so options like `Auto-Cycle Presets` are always reachable on 720p/1080p screens.
- **Native C++ DSP 2.0 Engine (`dsp_core.cpp`, `dsp_core.hpp`, `dsp_jni.cpp`, `AudioAnalyzer.kt`):**
  - Migrated DSP analysis to a zero-alloc native C++ engine with single complex stereo FFT (`L + i·R`), complex coherence vocal mask, causal 15-frame median HPSS, lag-2 SuperFlux, Harte 6D HCDF (`chordChange`), Bar-1 downbeat lock, `sectionDrop`, `electronicScore`, and 5-band musical crossover.
  - Eliminated JNI `GetPrimitiveArrayCritical` mutex blocking by copying PCM chunks via `GetShortArrayRegion` and splitting fine-grained `DspCore::inputMu_` from `computeMu`.
  - Replaced scalar triple-buffer pinning with a ref-counted 4-slot `Snapshot` pool (`acquireSnapshot` / `releaseSnapshot(snap)`) and logged a clear error if `libvinylviz_dsp` fails to load.
- **Rendering, Thread-Safety & Audio Pipeline Hardening (`VisualizerRenderer.kt`, `ProjectMBridge.kt`, `AvsBridge.kt`, `AudioEngine.kt`, `CubicStereoResampler.kt`, `SendspinSatellite.kt`, `SendspinTimeFilter.kt`):**
  - Moved `projectM.onGlContextCreated` to the start of `onSurfaceCreated` so stale EGL handle destruction cannot delete freshly allocated GL resources.
  - Switched `overlayVbo` to a 16 KB per-frame orphaned stream buffer with disjoint byte offsets to avoid Mali-G31 sync stalls.
  - Fixed `CubicStereoResampler` chunk boundary limit (`inFrames - 2.0` + exact single allocation) and `AudioEngine` Catmull-Rom ring guard (`ringFill < 3` / `ringFill > 2`), joined worker threads before `analyzer.destroy()`, and forwarded `agcMult` to `libavs` (`avs_jni.cpp`).
  - Added Sendspin `oldTr.destroy()` locking fix, Kalman `prevP00` fix, 32-bit `playbackHeadPosition` rollover unwrapping, zero-alloc LED/palette scratch buffers, lazy GLSL compilation, and portable OS/compiler detection for `buildHostDspLib`.
- **Raspberry Pi Bridge (`pi-vinyl-bridge/vinyl_bridge.c`):** Added async radio worker thread, atomic config writes, `poll()`-based USB EP2 reads, async-signal-safe `on_sig()`, `atomic_int` busy flags, and synchronized `WIFI:ON`/`AUTO`/`OFF` status replies after `rfkill`.

## [4.5.0] - 2026-12-20
### Fixed & Improved
- **Winamp AVS Native Memory Safety & 32-Bit ARM Stability (`scripts/build-libavs-android.sh`):**
  - Fixed `SIGBUS (BUS_ADRALN)` on 32-bit `armeabi-v7a` Android devices (Chromecast) caused by SIMDe NEON 64-bit aligned pixel loads in `blend_bilinear_2x2` (Android builds now use alignment-safe portable C paths).
  - Zero-initialized `AVS_Instance::EelState` and input arrays in `instance.h` so `pre_compile_hook` never executes uninitialized heap memory during `NSEEL_code_compile_ex`.
  - Fixed upstream `e_movement.cpp` pointer-reset OOB read (`src = (uint32_t*)framebuffer + skip_pix`) and `e_superscope.cpp` `audio_data[576]` 1-byte stack read overflow; verified 0 errors across all 20 bundled `.avs` presets under AddressSanitizer and live on Chromecast.
- **MilkDrop Native (`libprojectM-4`) Reactivity Engine (`projectm_jni.cpp`, `ProjectMBridge.kt`, `VisualizerRenderer.kt`, `MainActivity.kt`):**
  - Added **stem-sculpted visualizer PCM feed** (`projectm_pcm_add_float`) expanding Kick/Snare/Downbeat transients, sub-bass energy, and Mid-Side vocal presence toward MilkDrop without modifying clean speaker output.
  - Added **audio-driven time warping** via `projectm_set_frame_time` (`0.45x` calm verses up to `2.35x` drops/beats), beat-snapped hard preset cuts on strong downbeats, `32×24` mesh upgrade, higher beat sensitivity (`1.85×`), and gated `projectm_touch` blobs behind `Melody Orb Sphere`.
  - Added subtle GPU kick-zoom and vocal luminance/warmth lift in `FS_COMPOSE`.
- **Hi-Hat Detection & Pi Bluetooth Pairing Reliability (`AudioAnalyzer.kt`, `pi-vinyl-bridge/`):**
  - Lowered percussive-residual Hi-Hat flux floor (`0.0012f`) with unit test coverage (`hihatPercussiveRecall`).
  - Kept `VinylBridge` adapter alias (`VinylBridge`), `pairable on`, and `discoverable on` active during `BT_SCAN` / disconnected idle states and widened scan JSON buffer to `3400` bytes so A2DP source turntables can reliably pair and reconnect.

## [4.4.0] - 2026-12-12
### Improved & Fixed
- **Unclipped Pre-Gain Mid-Side DSP (`AudioAnalyzer.kt`):** Moved FFT analysis onto raw unclipped PCM before applying user `Gain` trim (`effGain` now scales display spectrum/waveform only), eliminating square-wave harmonic distortion and false stem triggers at high gain settings.
- **True Stereo Mid-Side Vocal Isolation (`vocalLevel`, `vocalOnset`, 117–1828 Hz pitch):** Added a parallel stereo Side `(L-R)/2` FFT and center-isolated HPSS formant analyzer (`max(0, |Mid| - 0.90*|Side|)` across `F1`/`F2` bands), separating centered vocals (`baritone` through `soprano`) from wide panned guitars, synth pads, and instrumental basslines.
- **Percussive-Residual SuperFlux Beat & Downbeat Tracking:** Runs Kick (`1–6`), Snare (`body + wire`), and Hi-Hat flux on HPSS percussive residuals with 3-bin SuperFlux local-max vibrato suppression plus confidence-gated BPM locking, restoring >85% Kick/Snare recall even on brickwall-mastered dense rock mixes.
- **Native Preset Choreography & Volume-Independent Engines (`VisualizerRenderer.kt`, `AudioEngine.kt`):** Uploaded `uRhythm (beatPhase, downbeat, vocalLevel, vocalOnset)` to all 35 GLSL presets, tightened resting wash floors so beats punch cleanly, routed singing vocals organically into each preset's core geometry/glow (without the orb), and fed pre-volume AGC PCM into `AudioAnalyzer`, `libprojectM`, and `libavs`.
- **Automated Multi-Genre DSP Gate (`AudioAnalyzerReactivityTest.kt`):** Added unit verification for gain invariance, brickwall rock beat recall, Mid-Side vocal separation, and BPM/downbeat stability.

## [4.3.0] - 2026-12-12
### Added & Fixed
- **Auto-Cycle Engine Fix (`VisualizerRenderer.kt`):** Fixed an issue where `Auto-Cycle` (`Beat-Synced All` / `Fixed 20s All`) remained inside `#35 WMP: Classic Suite` instead of advancing to `#36 Winamp Native (AVS)`, `#37 MilkDrop Native (projectM)`, and wrapping back to `#1`. Multi-preset slots (`#35–#37`) now step one sub-preset and then continue cleanly across all 37 slots.
- **TV Remote Hold Shortcuts & Playback Bar (`MainActivity.kt`):**
  - **Hold `OK` (Center):** Switches quick `▲ / ▼` button behavior between **Gain**, **Sub-Preset** (navigates WMP Suite / AVS / MilkDrop sub-presets directly without opening the drawer), **Palette**, and **Auto-Cycle**.
  - **Hold `▼` (Down):** Opens a bottom **Playback Options Bar** (`▶ Play / ❚❚ Pause`, `⏮ Prev`, `⏭ Next`, `Lyrics: ON/OFF`, `Input Mode`).
- **Synced Sing-Along Lyrics for Music Assistant (`LyricsManager.kt`, `SendspinSatellite.kt`):** Queries free, keyless LRCLIB (`lrclib.net`) exclusively during active Music Assistant Sendspin playback and renders a 3-line synchronized karaoke overlay timed against `track_progress` + `playback_speed` (toggleable in Settings Row 15 or the Playback Bar).
- **DSP Toggle for Melody Orb Sphere (`VisualizerRenderer.kt`, `MainActivity.kt`):** Added a persistent **Melody Orb Sphere** toggle (`OFF` by default in `Audio Reactivity & DSP` Row 14) so classic Winamp, WMP, and Locomotion presets stay true to their original visuals unless enabled.
- **Silent Idle by Default (`AudioEngine.kt`):** Idle `AUTO`, `USB`, `UDP`, and `SENDSPIN` modes now stay silent (`IDLE (WAITING FOR AUDIO)`) instead of looping the built-in demo song automatically; demo playback runs strictly when `Audio Input Mode` is switched to `DEMO`.

## [4.2.0] - 2026-12-12
### Added
- **Music Assistant Sendspin v1 Satellite (`com.vinylviz.sendspin.*`, `AudioEngine.kt`, `MainActivity.kt`):**
  - Advertises VinylViz natively via Android `NsdManager` + Wi-Fi `MulticastLock` (`_sendspin._tcp`, port `8928`, path `/sendspin`) so Music Assistant auto-discovers VinylViz as a synchronized satellite speaker — enabling lossless multi-room streaming from Music Assistant, Spotify Connect, AirPlay, local libraries, and radio directly into all **37 visualizers** and **WS2812B Ambilight LEDs**.
  - Implements the full **Sendspin v1 Noise `KKpsk2_25519_ChaChaPoly_SHA256`** transport protocol (`SendspinCrypto.kt`, `SendspinSatellite.kt`) using BouncyCastle low-level primitives, supporting both zero-config **unpaired sentinel access** (`SENTINEL_PSK`) and persistent **`pairing_psk` (`SP:0...`) token pairing** with in-band Noise re-handshake (`LONG_TERM` PSK stored in `SharedPreferences`), binary Type `0`/`1`/`4` framing, and chunk reassembly.
  - Ports Sendspin's 2-state **Kalman clock synchronization filter** (`SendspinTimeFilter.kt`) with 8-sample ping bursts and timed 48 kHz PCM playout scheduling (`InputMode.SENDSPIN` + automatic switching in `InputMode.AUTO`, soft 1-frame drift alignment, `stream/clear` truncation, perceptual volume curve, track metadata HUD `♪ Title — Artist`, and TV remote Play/Pause/Next/Previous forwarding).
  - Adds a **Music Assistant (Sendspin)** toggle and optional **`SP:0...` Pairing Token** viewer to the TV Settings Drawer (now 17 rows).

## [4.1.0] - 2026-12-12
### Added & Improved
- **7th WS2812B LED Pattern — `Screen Ambilight` (`LedColorMapper.kt`, `VisualizerRenderer.kt`):** Samples the async `16×9` GPU framebuffer probe across all 37 presets (including native MilkDrop `.milk` and Winamp AVS `.avs`) with weighted center sampling, chroma lift, and Kick/Snare brightness modulation so LED strips match live screen colors in real time.
- **Async Background Render Worker for `libavs` (`AvsBridge.kt`, `avs_jni.cpp`):** Moves CPU-side `avs_render_frame()` execution onto a dedicated double-buffered `VinylAvsRender` thread so OpenGL keeps locked at 60 FPS, adds HPSS Main Melody (`melodyPan`, `melodyPitch`, `melodyOnset`) → `avs_input_mouse_pos_set` / button steering, silences noisy upstream stdout logging, and scans custom `/sdcard/VinylViz/avs/` + external storage preset folders.
- **Hardened Native `libprojectM-4` Engine (`projectm_jni.cpp`, `ProjectMBridge.kt`):** Wires `projectm_set_preset_switch_failed_event_callback` to auto-skip broken `.milk` shaders, syncs `projectm_set_fps` / `projectm_set_beat_sensitivity` / `projectm_set_hard_cut_enabled` live with DSP & Auto-Cycle state, drives optional `projectm_touch` / `projectm_touch_drag` blobs from Main Melody onsets, and loads custom `.milk` / textures from `/sdcard/VinylViz/milkdrop*/`.
- **Expanded 10-Map Geiss, WMP Feathered Striations & CAVA Soft-Knee Compressor (`VisualizerRenderer.kt`, `AudioAnalyzer.kt`):**
  - Expanded `#32 Winamp: Geiss Vector Plasma` from 3 to **10 classic warp maps** (tunnels, black hole, phonic rings, crystal dice, split-world cosine, petal swirls) + **4 rotating waveform shapes**.
  - Added MIT `now-playing` per-column feathered vertical striations to `#4 WMP: Fire Storm` and `#5 WMP: Ocean Mist`.
  - Added CAVA soft-knee spectrum compressor (`x * 1.62 / (0.62 + x)`, disabled in *Studio Accurate*) to keep compressed hot masters crisp while preserving full dynamics on quiet vinyl.

## [4.0.0] - 2026-12-12
### Added
- **Native Winamp AVS Engine (`libavs.so` / `AvsBridge.kt` / `avs_jni.cpp`, Preset #36):**
  - Cross-compiled [`grandchild/vis_avs`](https://github.com/grandchild/vis_avs) (BSD 3-Clause) for Android `armeabi-v7a` and `arm64-v8a` via `scripts/build-libavs-android.sh` using portable WDL-EEL2 bytecode (W^X safe on Android 14) and SIMDe x86→NEON SIMD acceleration.
  - Bundled **20 authentic classic `.avs` presets** (`assets/avs/`, validated offline with `host_avs_test`) rendered into a `640×360` `GL_RGBA8` FBO with hardware upscaling, FBO crossfades, PBO reactivity probing, and foreground overlays.
- **Expanded Native MilkDrop Catalog (`libprojectM-4.so`, Preset #37):**
  - Expanded from 20 to **80 curated `.milk` presets** (`assets/milkdrop/`) across all categories (`Fractal`, `Geometric`, `Hypnotic`, `Particles`, `Reaction`, `Sparkle`, `Supernova`, `Waveform`, `Drawing`, `Dancer`) and wired `projectm_set_texture_search_paths()` with **64 MilkDrop textures** (`1.7 MB` in `assets/milkdrop_textures/`).
- **WMP Classic Suite & Dedicated Retro Archive Presets (`VisualizerRenderer.kt` `#29–#35`):**
  - **#29 `WMP: Spikes & Amoeba`** & **#30 `WMP: Particle Sheet`**: Ported from MIT [`Manaiakalani/now-playing`](https://github.com/Manaiakalani/now-playing).
  - **#31 `WMP: Energy Bliss`**: Clean-room Windows XP Media Center edition luminous aurora ribbons.
  - **#32 `Winamp: Geiss Vector Plasma`**: Polar/crystal vector warp feedback adapted from BSD 3-Clause [`geissomatik/geiss`](https://github.com/geissomatik/geiss).
  - **#33 `Classic: GOOM Flow`**: Clean-room GOOM 2k4-inspired swirling tentacle zoom flow.
  - **#34 `Winamp 2.x: Classic Analyzer`**: Authentic 19-band green→yellow→red segmented LED bars + mini phosphor oscilloscope.
  - **#35 `WMP: Classic Suite`**: Unified `FS_WMP_FEEDBACK` GPU engine adapted from MIT `now-playing` powering **18 authentic WMP 7–10 sub-presets** (*Plenoptic*, *Musical Colors*, *Battery*, *Alchemy*, *Ambience*), calibrated with Kick/Snare/Melody contrast (`37` top-level visualizers / `150+` playable presets total).
- **Unified Engine Sub-Preset Drawer & CLI Intent Support (`MainActivity.kt`):**
  - Settings Drawer Row 1 dynamically steps sub-presets for the active engine (**WMP Suite `[1..18]`**, **Winamp AVS `[1..20]`**, or **MilkDrop `[1..80]`**), persisted in `SharedPreferences`, shown in the HUD and `dumpsys`, and launchable via `--ei sub_preset N`.

## [3.9.0] - 2026-12-12
### Changed & Added
- **Full-Fleet Stem & Melody Choreography (`VisualizerRenderer.kt`):**
  - Promoted `uMood` and `uMelody` into `COMMON_HEADER` with shared FP16-safe `melodyOrb(p, tint)` helper and calmer off-beat `VS_WARP` / `audioTimeSec` curves so beats punch cleanly across every shader.
  - Upgraded all 26 earlier GLSL presets (`#0–#25`) — including Feedback Warp art, Bars & Waves, Matrix Rain, Vinyl Groove Radial, GLava Radial Spectrum, WhiteCap 3D Ridge, G-Force FlowField, Cymatics Chladni Plate (`melodyPitch` mode shifting), Vinyl 33⅓ RPM Platter, Locomotion Tunnels, Onset Rhythm World, oscilloscopes, and Pulse 3-pane Studio Analyzer (`K/S/H/M` 4-stem meters) — plus the **GLES 3.2 Compute Galaxy (`CS_PARTICLES` / `VS_PARTICLE`)** with Kick supernova impulses, Snare swirl whips, and Main Melody gravity attractors.
- **6th WS2812B LED Pattern (`LedColorMapper.kt`):** Added **Melody + Stems** combining a dark calm ambient floor, warm Kick center blooms, cyan-white Snare edge bursts, Main Melody pitch/pan LED comet, and Hi-Hat sparkles, plus tightened rest floor in **Beat Waterfall**.
- **Multi-Preset Benchmark Sweep (`tools/eval_reactivity.py`):** Added `--presets` list support for unified cross-fleet Chromecast scorecard sweeps.

## [3.8.0] - 2026-12-12
### Changed & Fixed
- **Playback-Head-Synced Audio Pipeline (`AudioEngine.kt`):** Decoupled DSP analysis from blocking `AudioTrack.write` (`85 ms` buffer bursts) using a `32768`-frame PCM mirror ring tapped by a steady 512-frame (`10.67 ms`) feed loop locked to interpolated `AudioTrack.playbackHeadPosition` with `+50 ms` pipeline lookahead (+ `avSyncMs` calibration), eliminating early/late A/V skew and skipped FFT blocks.
- **4-Genre Verified Stem & Melody DSP (`AudioAnalyzer.kt`):** Added temporal HPSS harmonic filtering (`45 ms` EMA) with upper-voice prominence (`305–1828 Hz`) for accurate melody pitch tracking, peak-picked & refractory-gated Kick (`47–117 Hz`) and broadband wire+body Snare detectors, and refined `1x+2x+3x+4x` autocorrelation BPM lock validated across Funk (`120`), House (`128`), Rock (`104`), and Jazz (`82 BPM`).
- **Async Double-Buffered PBO Probe & Crisp Structured Stem Visuals (`VisualizerRenderer.kt`):** Upgraded `sampleVisualProbe()` to asynchronous `GL_PIXEL_PACK_BUFFER` reads (maintaining full ~60 FPS during trace capture) and redesigned Presets #27 (*Stem: Melody Constellation*) & #28 (*Stem: 4-Instrument Stage*) with dark calm resting contrast (`prev * 0.70`), explosive Kick pulses, razor-sharp Snare flashes, and a dominant pitch/pan Hero Melody orb.
- **Harness & Telemetry Fixes (`MainActivity.kt`, `tools/eval_reactivity.py`):** Exposed `bufMs` and `tracing` in `dumpsys`, fixed `shlex.quote` multi-word `--es dsp_profile` quoting, and replaced `logcat` trace-completion polling with reliable `dumpsys` status checks.

## [3.7.0] - 2026-12-12
### Added
- **Audio-Visual Observability & Trace Recorder (`AudioEngine.kt`, `VisualizerRenderer.kt`):**
  - Instrumented `AudioTrack` playback head latency (`audioBufferLatencyMs`), exact sample position (`demoTrackPosSec`, `externalPlayedSec`), and `rawRmsLevel`.
  - Added an on-demand `16×9` RGBA8 GPU Visual Probe FBO (`visLuma`, `visPeak`, `visMotion`, `visFlash`, `visCx`, `visCy`) with zero runtime overhead when idle, plus frame-accurate CSV trace recording triggered via `--ei trace_sec N`.
- **Live `Sync Timeline Debug` Foreground Overlay:** Scrolling 3-second real-time strip comparing Kick (red), Snare (cyan), Melody Pitch (gold), and rendered pixel motion (white) directly on the TV.
- **Multi-Genre Reactivity Benchmark (`tools/eval_reactivity.py`):** Generates 4 ground-truth tracks (`funk_demo` 120 BPM, `house_club` 128 BPM, `rock_dense` 104 BPM, `jazz_vinyl` 82 BPM), streams PCM over `VIN1` UDP, captures Chromecast traces via ADB, and grades FPS, Kick/Snare/Melody F1, Audio→Visual lag, visual beat contrast ratio, melody pitch/pan correlation, and BPM accuracy.

## [3.6.0] - 2026-12-12
### Added
- **HPSS + HPS Main Melody Tracker (`AudioAnalyzer.kt`):** Isolates sharp tonal peaks (`187–1922 Hz`) from broadband noise/chords via spectral salience and Harmonic Product Spectrum, outputting `melodyPitch` (`0..1`), `melodyStrength`, `melodyOnset` note triggers, and `melodyPan` (`-1..+1`) via 1-frequency Goertzel stereo tracking (`uMelody`).
- **High-Contrast Stem Envelopes & Autocorrelation Tempo Lock:** Slowed flux baselines (`1.6s`), added broadband snare weighting, ratio-gated zero-resting hit expansion (`0 → 1` slam), and replaced single-IOI BPM estimation with a 50 Hz autocorrelation comb-filter (`65–176 BPM`) + 4-beat downbeat tracker.
- **2 New Stem-Choreographed Presets (`#27–#28`, 29 Total):** *Stem: Melody Constellation* (pitch/pan melody comet + note rings + Kick floor grid + Snare neon beams + Hi-Hat sky glints) and *Stem: 4-Instrument Stage* (Kick reactor core + Snare prism cage + Melody orbiting comet & scrolling pitch contour ribbon + Hi-Hat crown), plus stronger Kick/Snare recoil in `VS_WARP`.
- **Melody + Stem HUD Overlay:** Added a 4th Foreground Overlay option displaying the scrolling 64-frame Melody Pitch Contour alongside live `K / S / H / M` stem pulse meters and `M` dot in DSP telemetry.

## [3.5.0] - 2026-12-12
### Added
- **4 New Iconic Visualizers (27 Total Presets, `#23–#26`):**
  - *WhiteCap: 3D Ridge Terrain* (16-slice back-to-front occluded perspective ridge over `specHistTex`).
  - *G-Force: FlowField Ribbon* (curl-field fluid persistence trails + dual-pass harmonic waveform ribbon).
  - *Cymatics: Chladni Plate* (acoustic standing-wave nodal sand patterns driven by spectral centroid, chord hue, and kick impacts).
  - *Vinyl: 33⅓ RPM Platter* (spinning micro-groove LP with anisotropic sheen, 48 platter strobe dots, chord-tinted label, pivoting tonearm + pulsing stylus, and outer spectrum halo).
- **28 Hz Turntable Rumble HPF (`AudioAnalyzer.kt`):** Click-free 2nd-order Butterworth high-pass filter on the analyzer DSP path (leaving HDMI playback untouched) so sub-audible warped-LP/motor thumps (`< 28 Hz`) never trigger false bass or kick spikes. Toggleable in the DSP sub-menu.
- **12-Note Chromagram & Verse/Chorus Hype Envelope:** Folds FFT energy (`47 Hz – 6 kHz`) into musical pitch classes (`C–B`), publishing dominant musical key, circular `chromaHue`, and a `1.8s` vs. `16s` energy **Hype %** envelope (`uMood`) in the DSP telemetry footer and shaders.
- **5 WLED/LedFx-Style WS2812B LED Patterns (`LedColorMapper.kt`):** Selectable in Settings: *Center Spectrum*, *Beat Waterfall*, *Bass + Sparkle*, *Dual Stereo VU*, and *Chord Mood Wash*.
- **Favorite Presets (`★`) Auto-Cycle:** Press `OK` on the Visualizer row in Settings to star/unstar presets, and choose *Beat-Synced (★ Favs)* in Auto-Cycle.

## [3.4.0] - 2026-12-12
### Added
- **Rising Zero-Crossing Waveform Trigger (`AudioAnalyzer.kt`):** Hysteresis-armed positive zero-crossing trigger across recent samples stabilizes oscilloscope traces on basslines and vocals while keeping a shared L/R offset so XY stereo Lissajous presets preserve exact phase.
- **Beat-Synced Auto-Cycle & Smooth Crossfade (`VisualizerRenderer.kt`):** Auto-Cycle now offers *OFF*, *Beat-Synced (18–26s)* (switching on kicks/drops or quiet breaks), and *Fixed 20s* modes with a 1.4-second FBO snapshot crossfade compose pass between presets.
- **Vinyl Side-End Ambient Idle Mode:** Automatically detects >8 seconds of silence between LP sides to dim shaders and crossfade WS2812B LEDs into a gentle warm-amber breathing glow, waking immediately when the needle drops on Side B.
- **Spectral Centroid & Flatness Timbre Color:** Computes brightness centroid (`180 Hz – 4.8 kHz`) and percussive flatness (`93 Hz – 9.4 kHz`) off-thread to subtly warm deep bass / cool bright cymbals across both OpenGL output (`tint`) and WS2812B LEDs.
- **Lightweight Foreground Overlays:** Added an optional 60-FPS geometry overlay layer (*Triggered Scope*, *Bottom Spectrum*, *Corner VU+Scope*) selectable from Settings on top of any of the 23 presets.
- **Live BPM & Quarter-Note `beatPhase` PLL:** Tracks median kick inter-onset intervals (`65–185 BPM`), displaying live BPM in the HUD and DSP menu and pulsing WS2812B strips in tempo lockstep.

## [3.3.0] - 2026-12-12
### Added
- **2048-Point Radix-2 FFT & Studio DSP Pipeline (`AudioAnalyzer.kt`):**
  - Expanded FFT resolution from 512 to **2048 points** (`23.4 Hz/bin` @ 48 kHz) mapped onto log-spaced columns (`28 Hz – 18 kHz`) for 4× sharper sub-bass separation off the GL thread.
  - Added **Gated Slow Auto Gain Control (AGC)** with a silence noise-floor gate so quiet LP pressings and hot masters normalize cleanly without boosting vinyl groove crackle.
  - Added **Pink-Noise Tilt Compensation** (default `+3.0 dB/oct` around `250 Hz`) and configurable **True dB Dynamic Range Floor** (`-70` to `-35 dB`).
  - Replaced simple band-energy thresholds with **Half-Wave Rectified Per-Bin Spectral Flux** for Kick (`23–140 Hz`), Snare (`210–2400 Hz`), Hi-Hat (`5–16 kHz`), and global beat transients.
  - Added **Newtonian Gravity Falloff** and **5-Tap Stride-2 Monstercat Spatial Smoothing** across spectrum columns.
- **Audio-Modulated Shader Time (`VisualizerRenderer.kt`):** Integrated frame energy and beat/kick surges into continuous shader time (`audioTimeSec`) and particle compute `dt` so tunnels, warps, and particles physically accelerate on beats.
- **In-App Audio Reactivity & DSP Tuning Sub-Menu (`MainActivity.kt`):** Added a left-anchored translucent sub-menu (`Settings -> Audio Reactivity & DSP`) with 4 curated profiles (*Balanced Vinyl*, *Club Punchy*, *Smooth Ambient*, *Studio Accurate*), live slider tuning persisted to `SharedPreferences`, and a real-time Bass/Mid/High & K/S/H onset telemetry bar.

## [3.2.0] - 2026-12-12
### Added
- **5 New Open-Source Visualizer Styles (#18–#22, 23 Total Presets):**
  - *Pulse: Studio Analyzer* (MiniMeters / Pulse Visualizer inspired 3-pane stereo goniometer + L/R peak-hold VU + phase correlation + K/S/H onsets + 64-band dB spectrum).
  - *GLava: Radial Spectrum* (hollow bass ring with 64 outward radial bars).
  - *GLMViz: Waterfall Spectrogram* (60 FPS scrolling `64×128` `GL_R8` ring-buffer heatmap + live lower trace).
  - *CRT: Vector Oscilloscope* (OscilloscopeMusic-inspired stereo XY beam with inverse-velocity dwell brightness & FBO phosphor persistence decay).
  - *Onset: Rhythm World* (CurioCrafter / vgalizer inspired separate kick, snare, and hi-hat spectral-flux onset shader layers).
- **AudioAnalyzer Studio Metrics:** Added stereo `rmsL`/`rmsR`, peak-hold `peakL`/`peakR`, stereo phase correlation (`corr`), and spectral-flux `kick`, `snare`, and `hihat` onset detectors.
- **Built-In Royalty-Free Demo Track:** Added procedural 32-second 48 kHz stereo Vorbis track (`assets/demo/vinyl_demo.ogg` + `tools/generate_demo_track.py`), decoded natively in `AudioEngine` via `MediaExtractor`/`MediaCodec` for zero-hardware testing.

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
