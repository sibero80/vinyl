#!/usr/bin/env python3
"""
VinylViz Multi-Genre Reactivity & Sync Observability Harness.

Streams synthetic ground-truth audio (or uses the built-in 120 BPM demo track),
triggers frame-accurate GPU/DSP CSV trace capture on the target Android TV device
via ADB, pulls the trace, and grades:
  - FPS & AudioTrack buffer latency
  - Kick / Snare / Melody onset F1 (Precision / Recall)
  - Audio -> Visual sync lag (ms) & cross-correlation
  - Visual Beat Contrast Ratio (on-beat vs off-beat motion & flash)
  - Melody pitch correlation & stereo pan tracking (DSP + rendered pixels)
  - BPM accuracy
"""

import argparse
import csv
import math
import os
import random
import shlex
import socket
import struct
import subprocess
import threading
import time
from typing import Dict, List, Optional, Tuple

import numpy as np

SR = 48000
BLOCK_FRAMES = 512


def midi_to_hz(m: float) -> float:
    return 440.0 * (2.0 ** ((m - 69.0) / 12.0))


def _norm_pcm(buf_l: np.ndarray, buf_r: np.ndarray, target_peak: float = 0.85) -> np.ndarray:
    peak = max(1e-6, float(np.max(np.abs(buf_l))), float(np.max(np.abs(buf_r))))
    scale = target_peak / peak
    sl = np.clip(np.tanh(buf_l * scale * 1.1), -1.0, 1.0)
    sr_a = np.clip(np.tanh(buf_r * scale * 1.1), -1.0, 1.0)
    interleaved = np.empty(len(buf_l) * 2, dtype=np.int16)
    interleaved[0::2] = (sl * 32767.0).astype(np.int16)
    interleaved[1::2] = (sr_a * 32767.0).astype(np.int16)
    return interleaved


def _add_kick(buf_l: np.ndarray, buf_r: np.ndarray, t0: float, f0: float = 48.0, punch: float = 135.0, decay: float = 10.5, amp: float = 0.85):
    i0 = int(t0 * SR)
    n = min(int(0.32 * SR), len(buf_l) - i0)
    if i0 < 0 or n <= 0:
        return
    t = np.arange(n, dtype=np.float64) / SR
    inst_f = f0 + punch * np.exp(-t * 36.0)
    phase = np.cumsum(2.0 * np.pi * inst_f / SR)
    env = np.exp(-t * decay)
    click = 0.25 * np.exp(-t * 180.0) * np.sin(2.0 * np.pi * 1200.0 * t)
    s = amp * (env * np.sin(phase) + click)
    buf_l[i0:i0 + n] += s
    buf_r[i0:i0 + n] += s


def _add_snare(buf_l: np.ndarray, buf_r: np.ndarray, t0: float, rng: np.random.Generator, amp: float = 0.55):
    i0 = int(t0 * SR)
    n = min(int(0.22 * SR), len(buf_l) - i0)
    if i0 < 0 or n <= 0:
        return
    t = np.arange(n, dtype=np.float64) / SR
    body = np.sin(2.0 * np.pi * (190.0 + 85.0 * np.exp(-t * 45.0)) * t) * np.exp(-t * 20.0)
    noise_l = rng.uniform(-1.0, 1.0, n)
    noise_r = rng.uniform(-1.0, 1.0, n)
    env_n = np.exp(-t * 15.0)
    buf_l[i0:i0 + n] += amp * (0.45 * body + 0.72 * noise_l * env_n)
    buf_r[i0:i0 + n] += amp * (0.45 * body + 0.72 * noise_r * env_n)


def _add_hat(buf_l: np.ndarray, buf_r: np.ndarray, t0: float, rng: np.random.Generator, is_open: bool, pan: float, amp: float):
    i0 = int(t0 * SR)
    dur = 0.24 if is_open else 0.055
    decay = 12.0 if is_open else 68.0
    n = min(int(dur * SR), len(buf_l) - i0)
    if i0 < 0 or n <= 0:
        return
    t = np.arange(n, dtype=np.float64) / SR
    noise = rng.uniform(-1.0, 1.0, n)
    hp = np.empty_like(noise)
    hp[0] = noise[0]
    hp[1:] = noise[1:] - 0.85 * noise[:-1]
    ring = np.sin(2.0 * np.pi * 6300.0 * t + 1.6 * np.sin(2.0 * np.pi * 1740.0 * t))
    v = (0.75 * hp + 0.25 * ring) * np.exp(-t * decay)
    gl = amp * math.cos((pan * 0.5 + 0.5) * math.pi * 0.5)
    gr = amp * math.sin((pan * 0.5 + 0.5) * math.pi * 0.5)
    buf_l[i0:i0 + n] += v * gl
    buf_r[i0:i0 + n] += v * gr


def _add_note(buf_l: np.ndarray, buf_r: np.ndarray, t0: float, dur: float, midi: float, pan: float, amp: float, harmonics=(1.0, 0.45, 0.22), vib_hz: float = 5.0):
    i0 = int(t0 * SR)
    n = min(int(dur * SR), len(buf_l) - i0)
    if i0 < 0 or n <= 0:
        return
    t = np.arange(n, dtype=np.float64) / SR
    f = midi_to_hz(midi)
    att = np.minimum(1.0, t / 0.014)
    rel = np.minimum(1.0, np.maximum(0.0, (dur - t) / 0.06))
    vib = 1.0 + 0.004 * np.sin(2.0 * np.pi * vib_hz * t)
    env = att * rel * (0.70 + 0.30 * np.exp(-t * 2.5))
    v = np.zeros_like(t)
    for idx_h, h_amp in enumerate(harmonics):
        v += h_amp * np.sin(2.0 * np.pi * f * (idx_h + 1) * vib * t)
    v *= env
    gl = amp * math.cos((pan * 0.5 + 0.5) * math.pi * 0.5)
    gr = amp * math.sin((pan * 0.5 + 0.5) * math.pi * 0.5)
    buf_l[i0:i0 + n] += v * gl
    buf_r[i0:i0 + n] += v * gr


def gen_funk_demo_manifest() -> dict:
    """Exact ground-truth event manifest matching tools/generate_demo_track.py (32s @ 120 BPM)."""
    beat_sec = 0.50
    bar_sec = 2.00
    kicks, snares, hats, melody = [], [], [], []
    melody_bars = [
        [(0.0, 0.45, 76), (0.75, 0.35, 74), (1.25, 0.65, 72)],
        [(0.0, 0.45, 71), (0.50, 0.45, 74), (1.0, 0.85, 72)],
        [(0.0, 0.35, 72), (0.50, 0.35, 74), (1.0, 0.45, 76), (1.5, 0.45, 79)],
        [(0.0, 0.55, 76), (0.75, 0.55, 74), (1.50, 0.40, 72)],
    ]
    for bar in range(16):
        bt = bar * bar_sec
        for k_b in (0.0, 1.5, 2.0):
            kicks.append(bt + k_b * beat_sec)
        if bar % 2 == 1:
            kicks.append(bt + 3.5 * beat_sec)
        for s_b in (1.0, 3.0):
            snares.append(bt + s_b * beat_sec)
        for s16 in range(16):
            hats.append(bt + s16 * (beat_sec * 0.25))
        if bar >= 4:
            for idx_n, (m_off, m_dur, m_note) in enumerate(melody_bars[bar % 4]):
                pan = -0.65 if ((idx_n + bar) % 2 == 0) else 0.65
                melody.append((bt + m_off, bt + m_off + m_dur, m_note + (12 if bar >= 12 else 0), pan))
    return {
        "name": "funk_demo",
        "duration": 32.0,
        "bpm": 120.0,
        "kicks": kicks,
        "snares": snares,
        "hats": hats,
        "melody": melody,
        "pcm": None,
    }


def gen_house_club() -> dict:
    """128 BPM 16s Club House: 4-on-floor kick, crisp claps 2&4, offbeat hats, octave lead + 2-bar break."""
    bpm = 128.0
    beat_s = 60.0 / bpm
    dur = 16.0
    n = int(dur * SR)
    rng = random.Random(128)
    np_rng = np.random.default_rng(128)
    bl = np.zeros(n, dtype=np.float64)
    br = np.zeros(n, dtype=np.float64)
    kicks, snares, hats, melody = [], [], [], []
    phrase = [(0.0, 0.40, 69, -0.7), (0.5, 0.40, 72, -0.3), (1.0, 0.40, 76, 0.3), (1.5, 0.40, 81, 0.7),
              (2.0, 0.45, 79, 0.5), (2.5, 0.40, 76, 0.0), (3.0, 0.85, 74, -0.5)]
    t = 0.0
    bar = 0
    while t + beat_s * 4 <= dur - 0.1:
        is_break = (bar in (4, 5))
        if not is_break:
            for b in range(4):
                _add_kick(bl, br, t + b * beat_s, f0=49.0, punch=155.0, decay=11.0, amp=0.90)
                kicks.append(t + b * beat_s)
                _add_hat(bl, br, t + (b + 0.5) * beat_s, np_rng, is_open=True, pan=0.25 if b % 2 == 0 else -0.25, amp=0.28)
                hats.append(t + (b + 0.5) * beat_s)
            for b in (1, 3):
                _add_snare(bl, br, t + b * beat_s, np_rng, amp=0.58)
                snares.append(t + b * beat_s)
            for root in (45, 52, 57):
                _add_note(bl, br, t, beat_s * 3.8, root, 0.0, 0.14, harmonics=(1.0, 0.3))
        for b_off, b_dur, midi, pan in phrase:
            t0 = t + b_off * beat_s
            dt_m = b_dur * beat_s
            _add_note(bl, br, t0, dt_m, midi, pan, 0.24 if not is_break else 0.30, harmonics=(1.0, 0.5, 0.3, 0.15))
            melody.append((t0, t0 + dt_m, float(midi), pan))
        t += beat_s * 4
        bar += 1
    return {
        "name": "house_club",
        "duration": dur,
        "bpm": bpm,
        "kicks": kicks,
        "snares": snares,
        "hats": hats,
        "melody": melody,
        "pcm": _norm_pcm(bl, br, 0.88),
    }


def gen_rock_dense() -> dict:
    """104 BPM 16s Dense Rock: distorted power-chord wall + punchy kick/snare + soaring melody."""
    bpm = 104.0
    beat_s = 60.0 / bpm
    dur = 16.0
    n = int(dur * SR)
    np_rng = np.random.default_rng(104)
    bl = np.zeros(n, dtype=np.float64)
    br = np.zeros(n, dtype=np.float64)
    kicks, snares, hats, melody = [], [], [], []
    riff = [(0.0, 0.65, 64, -0.4), (0.75, 0.55, 67, 0.0), (1.5, 0.45, 71, 0.35), (2.0, 0.85, 76, 0.6), (3.0, 0.85, 74, -0.2)]
    t = 0.0
    bar = 0
    while t + beat_s * 4 <= dur - 0.1:
        # Dense distorted power chord wall
        chord_root = 40 if bar % 2 == 0 else 45
        for iv, pan in ((0, -0.5), (7, 0.5), (12, 0.0)):
            _add_note(bl, br, t, beat_s * 3.85, chord_root + iv, pan, 0.16, harmonics=(1.0, 0.8, 0.65, 0.45, 0.30), vib_hz=0.5)
        for kb in (0.0, 1.5, 2.0, 2.5):
            _add_kick(bl, br, t + kb * beat_s, f0=54.0, punch=125.0, decay=11.5, amp=0.88)
            kicks.append(t + kb * beat_s)
        for sb in (1.0, 3.0):
            _add_snare(bl, br, t + sb * beat_s, np_rng, amp=0.66)
            snares.append(t + sb * beat_s)
        for h8 in range(8):
            _add_hat(bl, br, t + h8 * 0.5 * beat_s, np_rng, is_open=(h8 == 7), pan=0.35, amp=0.18)
            hats.append(t + h8 * 0.5 * beat_s)
        for b_off, b_dur, midi, pan in riff:
            t0 = t + b_off * beat_s
            dt_m = b_dur * beat_s
            _add_note(bl, br, t0, dt_m, midi + (2 if bar % 2 == 1 else 0), pan, 0.25, harmonics=(1.0, 0.55, 0.35))
            melody.append((t0, t0 + dt_m, float(midi + (2 if bar % 2 == 1 else 0)), pan))
        t += beat_s * 4
        bar += 1
    return {
        "name": "rock_dense",
        "duration": dur,
        "bpm": bpm,
        "kicks": kicks,
        "snares": snares,
        "hats": hats,
        "melody": melody,
        "pcm": _norm_pcm(bl, br, 0.88),
    }


def gen_jazz_vinyl() -> dict:
    """82 BPM 16s Quiet Dynamic Jazz Vinyl: low amplitude (AGC test), soft kick/brush snare, expressive lead."""
    bpm = 82.0
    beat_s = 60.0 / bpm
    dur = 16.0
    n = int(dur * SR)
    np_rng = np.random.default_rng(82)
    bl = np.zeros(n, dtype=np.float64)
    br = np.zeros(n, dtype=np.float64)
    kicks, snares, hats, melody = [], [], [], []
    phrase = [(0.0, 0.7, 67, -0.5), (1.0, 0.8, 72, 0.2), (2.0, 0.6, 74, 0.6), (3.0, 0.75, 71, -0.1)]
    t = 0.0
    while t + beat_s * 4 <= dur - 0.1:
        for b in (0.0, 2.0):
            _add_kick(bl, br, t + b * beat_s, f0=52.0, punch=80.0, decay=12.0, amp=0.58)
            kicks.append(t + b * beat_s)
        for b in (1.0, 3.0):
            _add_snare(bl, br, t + b * beat_s, np_rng, amp=0.35)
            snares.append(t + b * beat_s)
        for b in range(4):
            _add_hat(bl, br, t + b * beat_s, np_rng, is_open=False, pan=0.4, amp=0.14)
            hats.append(t + b * beat_s)
            _add_note(bl, br, t + b * beat_s, beat_s * 0.85, 38 + (b % 4) * 2, -0.2, 0.22, harmonics=(1.0, 0.35))
        for b_off, b_dur, midi, pan in phrase:
            t0 = t + b_off * beat_s
            dt_m = b_dur * beat_s
            _add_note(bl, br, t0, dt_m, midi, pan, 0.28, harmonics=(1.0, 0.22, 0.08), vib_hz=5.8)
            melody.append((t0, t0 + dt_m, float(midi), pan))
        t += beat_s * 4
    # Deliberately master quieter (-11 dBFS) to stress-test AGC recovery
    return {
        "name": "jazz_vinyl",
        "duration": dur,
        "bpm": bpm,
        "kicks": kicks,
        "snares": snares,
        "hats": hats,
        "melody": melody,
        "pcm": _norm_pcm(bl, br, 0.28),
    }


GENERATORS = {
    "funk_demo": gen_funk_demo_manifest,
    "house_club": gen_house_club,
    "rock_dense": gen_rock_dense,
    "jazz_vinyl": gen_jazz_vinyl,
}


def udp_stream_loop(tv_ip: str, port: int, pcm: np.ndarray, stop_ev: threading.Event):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    total_frames = len(pcm) // 2
    seq = 0
    cursor = 0
    pkt_dt = BLOCK_FRAMES / SR
    t_next = time.perf_counter()
    try:
        while not stop_ev.is_set():
            block = np.empty(BLOCK_FRAMES * 2, dtype=np.int16)
            rem = total_frames - cursor
            if rem >= BLOCK_FRAMES:
                block[:] = pcm[cursor * 2:(cursor + BLOCK_FRAMES) * 2]
                cursor = (cursor + BLOCK_FRAMES) % total_frames
            else:
                block[:rem * 2] = pcm[cursor * 2:]
                need = BLOCK_FRAMES - rem
                block[rem * 2:] = pcm[:need * 2]
                cursor = need
            hdr = struct.pack("<4sHHHH", b"VIN1", seq & 0xFFFF, SR, 2, BLOCK_FRAMES)
            sock.sendto(hdr + block.tobytes(), (tv_ip, port))
            seq += 1
            t_next += pkt_dt
            sleep_s = t_next - time.perf_counter()
            if sleep_s > 0.001:
                time.sleep(sleep_s)
            elif sleep_s < -0.1:
                t_next = time.perf_counter()
    finally:
        sock.close()


def adb_cmd(device: Optional[str], *args: str, text: bool = True, check: bool = True) -> subprocess.CompletedProcess:
    cmd = ["adb"]
    if device:
        cmd.extend(["-s", device])
    cmd.extend(args)
    return subprocess.run(cmd, check=check, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=text)


def adb_am_start(device: Optional[str], *extra_args: str) -> subprocess.CompletedProcess:
    # Quote arguments into a single adb shell string so spaces inside values (e.g. "Balanced Vinyl") stay intact
    parts = ["am", "start", "-n", "com.vinylviz/.MainActivity"] + list(extra_args)
    return adb_cmd(device, "shell", " ".join(shlex.quote(p) for p in parts))


def detect_peaks(t_vals: np.ndarray, sig: np.ndarray, thresh: float, min_sep: float) -> List[float]:
    peaks = []
    last_t = -1e9
    for i in range(1, len(sig) - 1):
        v = sig[i]
        if v >= thresh and v >= sig[i - 1] and v >= sig[i + 1]:
            if t_vals[i] - last_t >= min_sep:
                peaks.append(float(t_vals[i]))
                last_t = float(t_vals[i])
    return peaks


def match_events_f1(gt_times: List[float], pred_times: List[float], tol: float = 0.085) -> Tuple[float, float, float]:
    if not gt_times or not pred_times:
        return (0.0, 0.0, 0.0)
    used = [False] * len(gt_times)
    tp = 0
    for p in pred_times:
        best_j = -1
        best_d = tol + 1.0
        for j, g in enumerate(gt_times):
            if used[j]:
                continue
            d = abs(p - g)
            if d <= tol and d < best_d:
                best_d = d
                best_j = j
        if best_j >= 0:
            used[best_j] = True
            tp += 1
    prec = tp / len(pred_times)
    rec = tp / len(gt_times)
    f1 = (2.0 * prec * rec / (prec + rec)) if (prec + rec) > 0 else 0.0
    return (prec, rec, f1)


def pearson_r(a: np.ndarray, b: np.ndarray) -> float:
    if len(a) < 5 or np.std(a) < 1e-6 or np.std(b) < 1e-6:
        return 0.0
    return float(np.corrcoef(a, b)[0, 1])


def grade_trace(csv_path: str, manifest: dict) -> dict:
    rows = []
    with open(csv_path, newline="") as f:
        r = csv.DictReader(f)
        for row in r:
            rows.append(row)
    if len(rows) < 30:
        raise RuntimeError(f"Too few trace rows ({len(rows)}) in {csv_path}")

    is_demo = (manifest["name"] == "funk_demo")
    dur = manifest["duration"]
    t_key = "demoPosSec" if is_demo else "extPosSec"

    # Keep only active target source rows
    valid = [row for row in rows if float(row[t_key]) >= 0.0]
    if len(valid) < 30:
        raise RuntimeError(f"Only {len(valid)} active {t_key} rows found (source might still be DEMO SYNTH or idle)")

    wall_ms = np.array([float(r["wallMs"]) for r in valid])
    dt_ms = np.array([float(r["dtMs"]) for r in valid])
    t_song = np.array([float(r[t_key]) % dur for r in valid])
    audio_buf_ms = np.array([float(r["audioBufMs"]) for r in valid])
    kick = np.array([float(r["kick"]) for r in valid])
    snare = np.array([float(r["snare"]) for r in valid])
    mel_p = np.array([float(r["melPitch"]) for r in valid])
    mel_s = np.array([float(r["melStr"]) for r in valid])
    mel_o = np.array([float(r["melOnset"]) for r in valid])
    mel_pan = np.array([float(r["melPan"]) for r in valid])
    bpm = np.array([float(r["bpm"]) for r in valid])
    vis_luma = np.array([float(r["visLuma"]) for r in valid])
    vis_mot = np.array([float(r["visMotion"]) for r in valid])
    vis_flash = np.array([float(r["visFlash"]) for r in valid])
    vis_cx = np.array([float(r["visCx"]) for r in valid])
    vis_cy = np.array([float(r["visCy"]) for r in valid])

    fps = 1000.0 / float(np.median(dt_ms))
    buf_ms_med = float(np.median(audio_buf_ms))

    # Build unwrapped monotonic timeline across any loop boundary for peak detection
    t_unwrapped = np.copy(t_song)
    offset = 0.0
    for i in range(1, len(t_unwrapped)):
        if t_unwrapped[i] + offset < t_unwrapped[i - 1] - 1.0:
            offset += dur
        t_unwrapped[i] += offset

    t_min, t_max = float(t_unwrapped[0]), float(t_unwrapped[-1])
    loops = int(t_max // dur) + 1
    gt_kicks, gt_snares, gt_mel_onsets = [], [], []
    all_mel_notes = []
    for lp in range(loops):
        off = lp * dur
        for k_t in manifest["kicks"]:
            if t_min + 0.2 <= k_t + off <= t_max - 0.1:
                gt_kicks.append(k_t + off)
        for s_t in manifest["snares"]:
            if t_min + 0.2 <= s_t + off <= t_max - 0.1:
                gt_snares.append(s_t + off)
        for t0, t1, midi, pan in manifest["melody"]:
            all_mel_notes.append((t0 + off, t1 + off, midi, pan))
            if t_min + 0.2 <= t0 + off <= t_max - 0.1:
                gt_mel_onsets.append(t0 + off)

    pred_kicks = detect_peaks(t_unwrapped, kick, 0.22, 0.16)
    pred_snares = detect_peaks(t_unwrapped, snare, 0.22, 0.18)
    pred_mels = detect_peaks(t_unwrapped, mel_o, 0.25, 0.14)

    k_prf = match_events_f1(gt_kicks, pred_kicks)
    s_prf = match_events_f1(gt_snares, pred_snares)
    m_prf = match_events_f1(gt_mel_onsets, pred_mels)

    # Visual Beat Contrast Ratio + Cross-Correlation Lag vs GT Drum Events
    gt_drums = sorted(gt_kicks + gt_snares)
    dist_drum = np.full(len(t_unwrapped), 999.0)
    for d_t in gt_drums:
        dist_drum = np.minimum(dist_drum, np.abs(t_unwrapped - d_t))

    on_beat_mask = dist_drum <= 0.065
    off_beat_mask = dist_drum >= 0.14
    on_mot = float(np.mean(vis_mot[on_beat_mask])) if np.any(on_beat_mask) else 0.0
    off_mot = float(np.mean(vis_mot[off_beat_mask])) if np.any(off_beat_mask) else 1e-5
    mot_contrast = on_mot / max(1e-5, off_mot)

    on_flash = float(np.mean(vis_flash[on_beat_mask])) if np.any(on_beat_mask) else 0.0
    off_flash = float(np.mean(vis_flash[off_beat_mask])) if np.any(off_beat_mask) else 1e-5
    flash_contrast = on_flash / max(1e-5, off_flash)

    # Lag cross-correlation between GT drums (relative to AudioTrack playback time = t_unwrapped - buf_ms) and vis_mot
    best_lag_ms = 0.0
    best_lag_r = -1.0
    t_audio_heard = wall_ms + audio_buf_ms  # when HDMI outputs the PCM block being submitted now
    # Map wall-clock lag of vis_mot vs GT drum curve defined on submitted t_unwrapped:
    gt_curve = (dist_drum <= 0.030).astype(np.float64)
    for lag_steps in range(-15, 16):  # +/- 15 frames (~ +/-250ms)
        if lag_steps >= 0:
            g_slice = gt_curve[:len(gt_curve) - lag_steps] if lag_steps > 0 else gt_curve
            v_slice = vis_mot[lag_steps:]
            r_val = pearson_r(g_slice, v_slice)
        else:
            k = -lag_steps
            g_slice = gt_curve[k:]
            v_slice = vis_mot[:len(vis_mot) - k]
            r_val = pearson_r(g_slice, v_slice)
        if r_val > best_lag_r:
            best_lag_r = r_val
            # Positive lag_steps means visuals change AFTER analyzer playback-head timestamp
            best_lag_ms = lag_steps * float(np.median(dt_ms))

    # Melody pitch & pan correlation on active melody segments
    t_midis, t_pans, p_mels, s_mels, pan_mels, cy_vis, cx_vis = [], [], [], [], [], [], []
    for idx, ts in enumerate(t_unwrapped):
        for t0, t1, midi, pan in all_mel_notes:
            if t0 + 0.025 <= ts <= t1 - 0.025:
                t_midis.append(midi)
                t_pans.append(pan)
                p_mels.append(mel_p[idx])
                s_mels.append(mel_s[idx])
                pan_mels.append(mel_pan[idx])
                cy_vis.append(vis_cy[idx])
                cx_vis.append(vis_cx[idx])
                break
    r_pitch = pearson_r(np.array(t_midis), np.array(p_mels)) if len(t_midis) >= 10 else 0.0
    r_vis_cy = pearson_r(np.array(t_midis), np.array(cy_vis)) if len(t_midis) >= 10 else 0.0
    r_pan = pearson_r(np.array(t_pans), np.array(pan_mels)) if len(t_pans) >= 10 else 0.0
    r_vis_cx = pearson_r(np.array(t_pans), np.array(cx_vis)) if len(t_pans) >= 10 else 0.0

    nz_bpm = bpm[bpm > 1.0]
    bpm_med = float(np.median(nz_bpm[len(nz_bpm) // 3:])) if len(nz_bpm) >= 6 else 0.0

    return {
        "genre": manifest["name"],
        "preset": int(valid[0]["preset"]),
        "profile": valid[0]["profile"],
        "frames": len(valid),
        "fps": fps,
        "buf_ms": buf_ms_med,
        "kick_prec": k_prf[0], "kick_rec": k_prf[1], "kick_f1": k_prf[2],
        "snare_prec": s_prf[0], "snare_rec": s_prf[1], "snare_f1": s_prf[2],
        "mel_prec": m_prf[0], "mel_rec": m_prf[1], "mel_f1": m_prf[2],
        "vis_mot_contrast": mot_contrast,
        "vis_flash_contrast": flash_contrast,
        "vis_luma_mean": float(np.mean(vis_luma)),
        "vis_mot_mean": float(np.mean(vis_mot)),
        "av_lag_ms": best_lag_ms,
        "av_lag_r": best_lag_r,
        "r_pitch": r_pitch,
        "r_vis_cy": r_vis_cy,
        "r_pan": r_pan,
        "r_vis_cx": r_vis_cx,
        "bpm_est": bpm_med,
        "bpm_true": manifest["bpm"],
        "t_unwrapped": t_unwrapped,
        "kick": kick, "snare": snare, "mel_p": mel_p, "vis_mot": vis_mot, "vis_luma": vis_luma,
        "gt_kicks": gt_kicks, "gt_snares": gt_snares,
    }


def maybe_save_plot(res: dict, out_png: str):
    try:
        import matplotlib
        matplotlib.use("Agg")
        import matplotlib.pyplot as plt
    except Exception:
        return
    t = res["t_unwrapped"]
    fig, axes = plt.subplots(3, 1, figsize=(12, 6.5), sharex=True)
    axes[0].plot(t, res["kick"], label="Kick DSP", color="#ff4444")
    axes[0].plot(t, res["snare"], label="Snare DSP", color="#22bbff")
    for gk in res["gt_kicks"]:
        axes[0].axvline(gk, color="#ff4444", alpha=0.22, lw=1.2)
    axes[0].set_ylabel("Drums")
    axes[0].legend(loc="upper right")
    axes[0].set_title(f"{res['genre']} | Preset #{res['preset']} | BPM {res['bpm_est']:.1f}/{res['bpm_true']:.0f} | Contrast {res['vis_mot_contrast']:.2f}x | A/V lag {res['av_lag_ms']:+.0f}ms")

    axes[1].plot(t, res["mel_p"], label="Melody Pitch", color="#ffbb22")
    axes[1].set_ylabel("Melody")
    axes[1].legend(loc="upper right")

    axes[2].plot(t, res["vis_mot"] * 5.0, label="VisMotion x5", color="#222222")
    axes[2].plot(t, res["vis_luma"], label="VisLuma", color="#6666cc", alpha=0.7)
    for gk in res["gt_kicks"]:
        axes[2].axvline(gk, color="#ff4444", alpha=0.22, lw=1.2)
    axes[2].set_ylabel("Visual Output")
    axes[2].set_xlabel("Song Time (s)")
    axes[2].legend(loc="upper right")

    plt.tight_layout()
    plt.savefig(out_png, dpi=120)
    plt.close(fig)


def run_capture(device: Optional[str], tv_ip: Optional[str], genre: str, preset: int, profile: str, duration_sec: int, overlay: int, out_dir: str) -> dict:
    manifest = GENERATORS[genre]()
    os.makedirs(out_dir, exist_ok=True)
    csv_out = os.path.join(out_dir, f"trace_{genre}_p{preset}.csv")
    png_out = os.path.join(out_dir, f"trace_{genre}_p{preset}.png")

    stop_ev = threading.Event()
    tx_thread = None

    if genre == "funk_demo":
        # Ensure DEMO mode and wait until DEMO TRACK is decoded & active
        adb_am_start(
            device,
            "--ei", "preset", str(preset),
            "--es", "dsp_profile", profile,
            "--es", "input_mode", "demo",
            "--ei", "overlay", str(overlay),
        )
        deadline = time.time() + 18.0
        while time.time() < deadline:
            dp = adb_cmd(device, "shell", "dumpsys activity top | grep VinylVizStats", check=False).stdout
            if "DEMO TRACK" in dp:
                break
            time.sleep(1.0)
        time.sleep(1.4)
    else:
        if not tv_ip:
            raise RuntimeError(f"--tv-ip is required for UDP genre '{genre}'")
        adb_am_start(
            device,
            "--ei", "preset", str(preset),
            "--es", "dsp_profile", profile,
            "--es", "input_mode", "udp",
            "--ei", "overlay", str(overlay),
        )
        time.sleep(0.9)
        tx_thread = threading.Thread(
            target=udp_stream_loop, args=(tv_ip, 5000, manifest["pcm"], stop_ev), daemon=True
        )
        tx_thread.start()
        time.sleep(1.5)  # allow UDP prebuffer (18000 frames ~375ms) to prime and start emitting extPosSec

    try:
        adb_am_start(device, "--ei", "trace_sec", str(duration_sec))
        time.sleep(0.8)
        deadline = time.time() + duration_sec + 12.0
        done = False
        saw_active = False
        while time.time() < deadline:
            dp = adb_cmd(device, "shell", "dumpsys activity top | grep VinylVizStats", check=False).stdout
            if "tracing=true" in dp:
                saw_active = True
            elif "tracing=false" in dp and (saw_active or time.time() > deadline - 10.0):
                done = True
                break
            time.sleep(0.5)
        if not done:
            raise RuntimeError("Timed out waiting for tracing=false in dumpsys")
    finally:
        if tx_thread is not None:
            stop_ev.set()
            tx_thread.join(timeout=2.0)

    raw_csv = adb_cmd(device, "exec-out", "run-as", "com.vinylviz", "cat", "files/reactivity_trace.csv", text=False).stdout
    with open(csv_out, "wb") as f:
        f.write(raw_csv)

    res = grade_trace(csv_out, manifest)
    maybe_save_plot(res, png_out)
    return res


def print_scorecard(results: List[dict]):
    print("\n=== VinylViz Reactivity & Sync Scorecard ===")
    hdr = f"{'Genre':<11} {'P#':>2} {'FPS':>5} {'BufMs':>5} {'KickF1':>7} {'SnrF1':>7} {'MelF1':>7} {'MotCtr':>6} {'FlshCt':>6} {'AVLag':>7} {'rPitch':>6} {'rVisCy':>6} {'rPan':>6} {'BPM(Est/GT)':>12}"
    print(hdr)
    print("-" * len(hdr))
    for r in results:
        print(
            f"{r['genre']:<11} {r['preset']:>2} {r['fps']:>5.1f} {r['buf_ms']:>5.0f} "
            f"{r['kick_f1']:>7.2f} {r['snare_f1']:>7.2f} {r['mel_f1']:>7.2f} "
            f"{r['vis_mot_contrast']:>5.2f}x {r['vis_flash_contrast']:>5.2f}x "
            f"{r['av_lag_ms']:>+6.0f}ms {r['r_pitch']:>+6.2f} {r['r_vis_cy']:>+6.2f} {r['r_pan']:>+6.2f} "
            f"{r['bpm_est']:>5.1f}/{r['bpm_true']:<5.0f}"
        )


def main():
    ap = argparse.ArgumentParser(description="VinylViz multi-genre audio-visual reactivity benchmark")
    ap.add_argument("--device", default=None, help="ADB device serial")
    ap.add_argument("--tv-ip", default=None, help="Chromecast / Android TV IP for UDP streaming")
    ap.add_argument("--genres", nargs="+", default=["funk_demo", "house_club", "rock_dense", "jazz_vinyl"], choices=list(GENERATORS.keys()))
    ap.add_argument("--preset", type=int, default=26, help="Visualizer preset index (0-based; 26=Melody Constellation, 27=4-Instrument Stage)")
    ap.add_argument("--presets", nargs="+", type=int, default=None, help="Optional list of preset indices to sweep across all selected genres")
    ap.add_argument("--profile", default="Balanced Vinyl", help="DSP profile name")
    ap.add_argument("--duration", type=int, default=12, help="Trace duration in seconds (2..30)")
    ap.add_argument("--overlay", type=int, default=0, help="Overlay mode during capture (0..5)")
    ap.add_argument("--out-dir", default="/tmp/vinylviz_traces", help="Directory to store CSVs and plots")
    args = ap.parse_args()

    preset_list = args.presets if args.presets else [args.preset]
    results = []
    try:
        for p in preset_list:
            for g in args.genres:
                print(f"[Running] genre={g} preset={p} profile={args.profile} dur={args.duration}s...")
                res = run_capture(args.device, args.tv_ip, g, p, args.profile, args.duration, args.overlay, args.out_dir)
                results.append(res)
    finally:
        # Restore normal AUTO input mode
        try:
            adb_am_start(args.device, "--es", "input_mode", "auto")
        except Exception:
            pass

    print_scorecard(results)


if __name__ == "__main__":
    main()
