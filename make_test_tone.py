# -*- coding: utf-8 -*-
"""生成内置测试音 app/assets/test_tone.wav：48kHz / 16bit / 立体声，约 10 秒。

一段下行琶音（C6 → G5 → E5 → C5）重复两遍，结尾一个和弦，首尾淡入淡出防止爆音。
用法:  python make_test_tone.py
"""
import math
import os
import struct
import wave

SR = 48000
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "app", "assets", "test_tone.wav")


def tone(freq, sec, amp=0.45):
    n = int(SR * sec)
    out = []
    fade = int(SR * 0.02)          # 20ms 淡入淡出
    for i in range(n):
        env = amp
        if i < fade:
            env *= i / fade
        elif i > n - fade:
            env *= (n - i) / fade
        out.append(env * math.sin(2 * math.pi * freq * i / SR))
    return out


def chord(freqs, sec, amp=0.30):
    n = int(SR * sec)
    out = []
    fade = int(SR * 0.05)
    for i in range(n):
        env = amp
        if i < fade:
            env *= i / fade
        elif i > n - fade:
            env *= (n - i) / fade
        v = sum(math.sin(2 * math.pi * f * i / SR) for f in freqs) / len(freqs)
        out.append(env * v)
    return out


samples = []
for _ in range(3):
    samples += tone(1046.5, 0.55)   # C6
    samples += tone(784.0, 0.55)    # G5
    samples += tone(659.3, 0.55)    # E5
    samples += tone(523.3, 0.80)    # C5
samples += chord((523.3, 659.3, 784.0), 2.2)   # C 大三和弦
samples += [0.0] * int(SR * 0.4)

os.makedirs(os.path.dirname(OUT), exist_ok=True)
with wave.open(OUT, "wb") as w:
    w.setnchannels(2)
    w.setsampwidth(2)
    w.setframerate(SR)
    frames = bytearray()
    for s in samples:
        v = max(-32767, min(32767, int(round(s * 32767))))
        frames += struct.pack("<hh", v, v)
    w.writeframes(bytes(frames))

print("wrote", OUT, "seconds=%.2f" % (len(samples) / SR), "bytes=%d" % os.path.getsize(OUT))
