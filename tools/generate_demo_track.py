#!/usr/bin/env python3
"""
Generates an original, 100%-synthetic CC0/MIT royalty-free 32-second stereo
demo track (`assets/demo/vinyl_demo.ogg`) for VinylViz Demo mode.

16 bars @ 120 BPM (48 kHz stereo): punchy kick, crisp snare + handclap, swung
16th hi-hats, warm Rhodes chord progression (Dm9 -> G13 -> Cmaj9 -> A7#9),
funky synth bassline, stereo ping-pong lead, and subtle vinyl crackle bed.
"""

import array
import math
import os
import random
import subprocess
import tempfile
import wave

SR = 48000
BPM = 120.0
BEAT_SEC = 60.0 / BPM          # 0.50s
BAR_SEC = BEAT_SEC * 4.0       # 2.00s
BARS = 16
DUR_SEC = BARS * BAR_SEC       # 32.00s
TOTAL_FRAMES = int(SR * DUR_SEC)

OUT_OGG = os.path.join(
    os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
    "android-tv", "app", "src", "main", "assets", "demo", "vinyl_demo.ogg",
)


def midi_to_hz(m: float) -> float:
    return 440.0 * (2.0 ** ((m - 69.0) / 12.0))


def add_stereo(buf_l, buf_r, start_idx: int, sample_l: float, sample_r: float):
    if 0 <= start_idx < len(buf_l):
        buf_l[start_idx] += sample_l
        buf_r[start_idx] += sample_r


def synth_kick(buf_l, buf_r, t_sec: float, amp: float = 0.88):
    i0 = int(t_sec * SR)
    n = int(0.32 * SR)
    phase = 0.0
    for k in range(n):
        idx = i0 + k
        if idx >= TOTAL_FRAMES:
            break
        t = k / SR
        freq = 47.0 + 135.0 * math.exp(-t * 36.0)
        phase += 2.0 * math.pi * freq / SR
        env = math.exp(-t * 10.5)
        click = 0.25 * math.exp(-t * 180.0) * math.sin(2.0 * math.pi * 1200.0 * t)
        s = amp * (env * math.sin(phase) + click)
        buf_l[idx] += s
        buf_r[idx] += s


def synth_snare(buf_l, buf_r, t_sec: float, rng: random.Random, amp: float = 0.52):
    i0 = int(t_sec * SR)
    n = int(0.24 * SR)
    lp_l = 0.0
    lp_r = 0.0
    for k in range(n):
        idx = i0 + k
        if idx >= TOTAL_FRAMES:
            break
        t = k / SR
        body = math.sin(2.0 * math.pi * (185.0 + 90.0 * math.exp(-t * 45.0)) * t) * math.exp(-t * 22.0)
        # Wide stereo noise snap
        nl = rng.uniform(-1.0, 1.0)
        nr = rng.uniform(-1.0, 1.0)
        lp_l = lp_l * 0.35 + nl * 0.65
        lp_r = lp_r * 0.35 + nr * 0.65
        env_n = math.exp(-t * 16.0) * (1.0 - 0.3 * math.exp(-t * 120.0))
        sl = amp * (0.45 * body + 0.72 * lp_l * env_n)
        sr_s = amp * (0.45 * body + 0.72 * lp_r * env_n)
        buf_l[idx] += sl
        buf_r[idx] += sr_s


def synth_hat(buf_l, buf_r, t_sec: float, rng: random.Random, is_open: bool, pan: float, amp: float):
    i0 = int(t_sec * SR)
    dur = 0.26 if is_open else 0.055
    decay = 11.0 if is_open else 70.0
    n = int(dur * SR)
    gain_l = amp * math.cos((pan * 0.5 + 0.5) * math.pi * 0.5)
    gain_r = amp * math.sin((pan * 0.5 + 0.5) * math.pi * 0.5)
    prev = 0.0
    for k in range(n):
        idx = i0 + k
        if idx >= TOTAL_FRAMES:
            break
        t = k / SR
        noise = rng.uniform(-1.0, 1.0)
        # Bright high-pass metallic shimmer + FM ring
        hp = noise - 0.85 * prev
        prev = noise
        ring = math.sin(2.0 * math.pi * 6200.0 * t + 1.8 * math.sin(2.0 * math.pi * 1740.0 * t))
        v = (0.75 * hp + 0.25 * ring) * math.exp(-t * decay)
        buf_l[idx] += v * gain_l
        buf_r[idx] += v * gain_r


def synth_epiano_chord(buf_l, buf_r, t_sec: float, dur_sec: float, notes, amp: float = 0.16):
    i0 = int(t_sec * SR)
    n = int(dur_sec * SR)
    for ni, midi in enumerate(notes):
        f = midi_to_hz(midi)
        # Spread notes smoothly across stereo field
        pan = -0.55 + (1.10 * ni / max(1, len(notes) - 1))
        gl = amp * math.cos((pan * 0.5 + 0.5) * math.pi * 0.5)
        gr = amp * math.sin((pan * 0.5 + 0.5) * math.pi * 0.5)
        detune = 1.0018 if (ni % 2 == 0) else 0.9982
        for k in range(n):
            idx = i0 + k
            if idx >= TOTAL_FRAMES:
                break
            t = k / SR
            att = min(1.0, t / 0.015)
            rel = min(1.0, max(0.0, (dur_sec - t) / 0.12))
            env = att * rel * (0.45 + 0.55 * math.exp(-t * 1.4))
            # FM Rhodes tine + warm fundamental
            tine = math.sin(2.0 * math.pi * f * 7.0 * t) * math.exp(-t * 16.0) * 0.55
            vl = math.sin(2.0 * math.pi * f * t + tine) + 0.25 * math.sin(2.0 * math.pi * f * 2.0 * t)
            vr = math.sin(2.0 * math.pi * f * detune * t + tine) + 0.25 * math.sin(2.0 * math.pi * f * 2.0 * detune * t)
            buf_l[idx] += vl * env * gl
            buf_r[idx] += vr * env * gr


def synth_bass(buf_l, buf_r, t_sec: float, dur_sec: float, midi: float, amp: float = 0.34):
    i0 = int(t_sec * SR)
    n = int(dur_sec * SR)
    f = midi_to_hz(midi)
    for k in range(n):
        idx = i0 + k
        if idx >= TOTAL_FRAMES:
            break
        t = k / SR
        att = min(1.0, t / 0.008)
        rel = min(1.0, max(0.0, (dur_sec - t) / 0.04))
        env = att * rel * math.exp(-t * 3.2)
        bite = 1.0 + 1.8 * math.exp(-t * 28.0)
        v = (
            0.78 * math.sin(2.0 * math.pi * f * t)
            + 0.32 * bite * math.sin(2.0 * math.pi * f * 2.0 * t)
            + 0.14 * bite * math.sin(2.0 * math.pi * f * 3.0 * t)
        ) * env * amp
        buf_l[idx] += v
        buf_r[idx] += v


def synth_lead(buf_l, buf_r, t_sec: float, dur_sec: float, midi: float, pan: float, amp: float = 0.15):
    i0 = int(t_sec * SR)
    n = int(dur_sec * SR)
    f = midi_to_hz(midi)
    gl = amp * math.cos((pan * 0.5 + 0.5) * math.pi * 0.5)
    gr = amp * math.sin((pan * 0.5 + 0.5) * math.pi * 0.5)
    for k in range(n):
        idx = i0 + k
        if idx >= TOTAL_FRAMES:
            break
        t = k / SR
        att = min(1.0, t / 0.018)
        rel = min(1.0, max(0.0, (dur_sec - t) / 0.09))
        vib = 1.0 + 0.004 * math.sin(2.0 * math.pi * 5.2 * t)
        env = att * rel * (0.65 + 0.35 * math.exp(-t * 2.5))
        v = (
            math.sin(2.0 * math.pi * f * vib * t)
            + 0.35 * math.sin(2.0 * math.pi * f * 2.0 * vib * t + 0.4)
            + 0.12 * math.sin(2.0 * math.pi * f * 3.0 * vib * t)
        ) * env
        buf_l[idx] += v * gl
        buf_r[idx] += v * gr


def main():
    rng = random.Random(20261212)
    buf_l = array.array("d", [0.0] * TOTAL_FRAMES)
    buf_r = array.array("d", [0.0] * TOTAL_FRAMES)

    # 4-bar chord progression repeated 4 times: Dm9 -> G13 -> Cmaj9 -> A7#9
    prog = [
        ([62, 65, 69, 72, 76], 38),  # Dm9, bass D2
        ([59, 65, 69, 71, 76], 43),  # G13, bass G2
        ([60, 64, 67, 71, 74], 36),  # Cmaj9, bass C2
        ([57, 61, 67, 72, 76], 45),  # A7#9, bass A2
    ]

    melody_bars = [
        [(0.0, 0.45, 76), (0.75, 0.35, 74), (1.25, 0.65, 72)],
        [(0.0, 0.45, 71), (0.50, 0.45, 74), (1.0, 0.85, 72)],
        [(0.0, 0.35, 72), (0.50, 0.35, 74), (1.0, 0.45, 76), (1.5, 0.45, 79)],
        [(0.0, 0.55, 76), (0.75, 0.55, 74), (1.50, 0.40, 72)],
    ]

    sixteenth = BEAT_SEC * 0.25
    for bar in range(BARS):
        bt = bar * BAR_SEC
        chord, bass_root = prog[bar % 4]

        # Rhodes chord hits (main hit + soft syncopated push)
        synth_epiano_chord(buf_l, buf_r, bt, BAR_SEC * 0.62, chord, amp=0.145)
        synth_epiano_chord(buf_l, buf_r, bt + BEAT_SEC * 2.5, BEAT_SEC * 1.35, chord, amp=0.115)

        # Funky bassline
        bass_pat = [
            (0.0, 0.42, bass_root),
            (0.75, 0.22, bass_root + 12),
            (1.0, 0.40, bass_root + 7),
            (1.5, 0.22, bass_root + 10),
            (2.0, 0.42, bass_root),
            (2.75, 0.22, bass_root + 12),
            (3.0, 0.35, bass_root + 7),
            (3.5, 0.35, bass_root + 5),
        ]
        for b_off, b_dur, b_note in bass_pat:
            synth_bass(buf_l, buf_r, bt + b_off * BEAT_SEC, b_dur * BEAT_SEC, b_note)

        # Drums (kick on 1, 2.5, 3, optional 4.5 pickup; snare on 2, 4)
        for k_beat in (0.0, 1.5, 2.0):
            synth_kick(buf_l, buf_r, bt + k_beat * BEAT_SEC, amp=0.82)
        if bar % 2 == 1:
            synth_kick(buf_l, buf_r, bt + 3.5 * BEAT_SEC, amp=0.68)
        for s_beat in (1.0, 3.0):
            synth_snare(buf_l, buf_r, bt + s_beat * BEAT_SEC, rng, amp=0.50)

        # Swung 16th hi-hats with L/R motion
        for s16 in range(16):
            swing = (0.014 if (s16 % 2 == 1) else 0.0)
            ht = bt + s16 * sixteenth + swing
            is_open = (s16 in (10, 14)) and (bar % 2 == 1)
            pan = -0.45 + 0.90 * ((s16 % 4) / 3.0)
            amp = 0.20 if (s16 % 4 == 0) else (0.14 if s16 % 2 == 0 else 0.09)
            if is_open:
                amp = 0.22
            synth_hat(buf_l, buf_r, ht, rng, is_open=is_open, pan=pan, amp=amp)

        # Melodic stereo ping-pong synth lead in bars 4..15
        if bar >= 4:
            for idx_n, (m_off, m_dur, m_note) in enumerate(melody_bars[bar % 4]):
                pan = -0.65 if ((idx_n + bar) % 2 == 0) else 0.65
                synth_lead(buf_l, buf_r, bt + m_off, m_dur, m_note + (12 if bar >= 12 else 0), pan=pan, amp=0.145)

    # Subtle -44 dB warm vinyl crackle/air bed + zero-click loop fade at ends
    fade_len = int(0.015 * SR)
    peak = 1e-6
    for i in range(TOTAL_FRAMES):
        if rng.random() < 0.0007:
            pop = rng.uniform(-0.018, 0.018)
            buf_l[i] += pop
            buf_r[i] += pop * rng.uniform(0.4, 0.9)
        w = 1.0
        if i < fade_len:
            w = i / fade_len
        elif i >= TOTAL_FRAMES - fade_len:
            w = (TOTAL_FRAMES - 1 - i) / fade_len
        buf_l[i] *= w
        buf_r[i] *= w
        ap = max(abs(buf_l[i]), abs(buf_r[i]))
        if ap > peak:
            peak = ap

    # Soft limiter & normalize to -1.2 dBFS (0.87)
    scale = 0.87 / peak
    pcm = array.array("h")
    for i in range(TOTAL_FRAMES):
        sl = max(-1.0, min(1.0, math.tanh(buf_l[i] * scale * 1.15)))
        sr_s = max(-1.0, min(1.0, math.tanh(buf_r[i] * scale * 1.15)))
        pcm.append(int(sl * 32767.0))
        pcm.append(int(sr_s * 32767.0))

    os.makedirs(os.path.dirname(OUT_OGG), exist_ok=True)
    with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tf:
        wav_path = tf.name
    try:
        with wave.open(wav_path, "wb") as wf:
            wf.setnchannels(2)
            wf.setsampwidth(2)
            wf.setframerate(SR)
            wf.writeframes(pcm.tobytes())
        subprocess.run(
            ["ffmpeg", "-y", "-v", "error", "-i", wav_path, "-c:a", "libvorbis", "-q:a", "5", OUT_OGG],
            check=True,
        )
    finally:
        if os.path.exists(wav_path):
            os.remove(wav_path)

    print(f"Generated {OUT_OGG} ({os.path.getsize(OUT_OGG) // 1024} KB, {DUR_SEC:.1f}s stereo 48kHz)")


if __name__ == "__main__":
    main()
