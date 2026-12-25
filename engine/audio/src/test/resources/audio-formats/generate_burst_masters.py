"""Writes the masters of the MPEG-2 and MPEG-2.5 short-block fixtures.

Each master is a synthesised tone with sharp noise bursts, so the encoder
switches to short blocks around every burst. The masters are not committed:
the fixtures are their constant-bitrate layer III encodings, without an
informational frame, and a reference decode of each written by a second,
independent decoder (the one built into the `lame` command line tool), so a
test can compare the module's decoder with it sample for sample. The whole set
is released as CC0.

Requires only the Python standard library. Run from this directory, then
encode and decode with `lame`:

    python3 generate_burst_masters.py
    lame --quiet -t -m m -b 32 bursts-8k-master.wav bursts-8k.mp3
    lame --quiet -t -m j -b 48 bursts-24k-master.wav bursts-24k.mp3
    lame --quiet --decode bursts-8k.mp3 bursts-8k-reference.wav
    lame --quiet --decode bursts-24k.mp3 bursts-24k-reference.wav
    rm bursts-8k-master.wav bursts-24k-master.wav
"""

import math
import random
import wave


def bursts(frames, rate, period, seed):
    """Decaying noise bursts every `period` seconds, starting a third of a period in."""
    rng = random.Random(seed)
    out = [0.0] * frames
    step = int(period * rate)
    for start in range(step // 3, frames, step):
        for n in range(min(rate // 100, frames - start)):
            out[start + n] = 0.8 * math.exp(-n * 200.0 / rate) * (2 * rng.random() - 1)
    return out


def tone(frames, rate, frequency, level):
    """A sine tone."""
    return [level * math.sin(2 * math.pi * frequency * i / rate) for i in range(frames)]


def write_wav(path, rate, channels):
    """Writes 16-bit PCM from one list of floats per channel."""
    with wave.open(path, 'wb') as w:
        w.setnchannels(len(channels))
        w.setsampwidth(2)
        w.setframerate(rate)
        data = bytearray()
        for frame in zip(*channels):
            for x in frame:
                data += int(max(-32768, min(32767, round(x * 32767)))).to_bytes(2, 'little', signed=True)
        w.writeframes(bytes(data))


mono = [t + b for t, b in zip(tone(4000, 8000, 300, 0.2), bursts(4000, 8000, 0.125, 5))]
write_wav('bursts-8k-master.wav', 8000, [mono])

left = [t + b for t, b in zip(tone(7200, 24000, 440, 0.3), bursts(7200, 24000, 0.1, 9))]
right = [0.8 * x + t for x, t in zip(left, tone(7200, 24000, 660, 0.1))]
write_wav('bursts-24k-master.wav', 24000, [left, right])
