#!/usr/bin/env python3
"""Stream synthetic music or a local WAV/ALSA capture to VinylViz over LAN UDP (port 5000)
and optionally monitor incoming LED1 sync frames on port 5001."""

import argparse
import math
import socket
import struct
import threading
import time
import wave

FRAME_COUNT = 256


def led_listener(stop_evt):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.bind(("0.0.0.0", 5001))
    s.settimeout(0.5)
    last_print = 0.0
    while not stop_evt.is_set():
        try:
            data, addr = s.recvfrom(2048)
        except socket.timeout:
            continue
        if len(data) >= 8 and data[:4] == b"LED1":
            now = time.monotonic()
            if now - last_print > 1.0:
                bright = data[5]
                cnt = struct.unpack_from("<H", data, 6)[0]
                r, g, b = data[8], data[9], data[10] if len(data) >= 11 else (0, 0, 0)
                print(f"[LED1 from {addr[0]}] count={cnt} bright={bright} LED[0]=({r},{g},{b})")
                last_print = now
    s.close()


def main():
    ap = argparse.ArgumentParser(description="Send VIN1 stereo PCM test stream to VinylViz over LAN UDP")
    ap.add_argument("--host", required=True, help="Chromecast / Android TV IP address (e.g. 192.168.1.100)")
    ap.add_argument("--port", type=int, default=5000, help="UDP port (default: 5000)")
    ap.add_argument("--wav", help="Optional 16-bit stereo WAV file to stream in a loop")
    ap.add_argument("--listen-leds", action="store_true", help="Listen for LED1 sync packets on UDP 5001")
    args = ap.parse_args()

    stop_evt = threading.Event()
    if args.listen_leds:
        threading.Thread(target=led_listener, args=(stop_evt,), daemon=True).start()

    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    seq = 0
    rate = 48000
    t = 0.0
    dt = 1.0 / rate

    print(f"Streaming VIN1 audio to {args.host}:{args.port} (Ctrl+C to stop)...")
    try:
        if args.wav:
            while True:
                with wave.open(args.wav, "rb") as wf:
                    assert wf.getsampwidth() == 2 and wf.getnchannels() == 2, "Need 16-bit stereo WAV"
                    rate = wf.getframerate()
                    interval = FRAME_COUNT / float(rate)
                    next_t = time.monotonic()
                    while True:
                        pcm = wf.readframes(FRAME_COUNT)
                        if len(pcm) < FRAME_COUNT * 4:
                            break
                        hdr = struct.pack("<4sHHBBH", b"VIN1", seq & 0xFFFF, rate, 2, 0x03, FRAME_COUNT)
                        sock.sendto(hdr + pcm, (args.host, args.port))
                        seq += 1
                        next_t += interval
                        delay = next_t - time.monotonic()
                        if delay > 0:
                            time.sleep(delay)
        else:
            interval = FRAME_COUNT / float(rate)
            next_t = time.monotonic()
            notes = [110.0, 130.81, 164.81, 196.0, 220.0, 196.0, 164.81, 146.83]
            while True:
                buf = bytearray()
                beat_pos = (t * 2.0) % 1.0  # 120 BPM
                kick_env = math.exp(-beat_pos * 10.0)
                kick_freq = 48.0 + 90.0 * math.exp(-beat_pos * 24.0)
                lead_freq = notes[int(t * 2.0) % len(notes)] * 2.0
                for _ in range(FRAME_COUNT):
                    kick = 0.55 * kick_env * math.sin(2.0 * math.pi * kick_freq * t)
                    pad_l = 0.25 * math.sin(2.0 * math.pi * lead_freq * t) + 0.12 * math.sin(2.0 * math.pi * (lead_freq * 1.5) * t)
                    pad_r = 0.25 * math.sin(2.0 * math.pi * lead_freq * t + 0.7) + 0.12 * math.sin(2.0 * math.pi * (lead_freq * 1.503) * t)
                    l = max(-32767, min(32767, int((kick + pad_l) * 28000)))
                    r = max(-32767, min(32767, int((kick + pad_r) * 28000)))
                    buf.extend(struct.pack("<hh", l, r))
                    t += dt
                hdr = struct.pack("<4sHHBBH", b"VIN1", seq & 0xFFFF, rate, 2, 0x03, FRAME_COUNT)
                sock.sendto(hdr + buf, (args.host, args.port))
                seq += 1
                next_t += interval
                delay = next_t - time.monotonic()
                if delay > 0:
                    time.sleep(delay)
    except KeyboardInterrupt:
        pass
    finally:
        stop_evt.set()
        sock.close()


if __name__ == "__main__":
    main()
