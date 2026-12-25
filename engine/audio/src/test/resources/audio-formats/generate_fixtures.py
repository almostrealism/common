"""Regenerates the audio-format decode fixtures in this directory.

Every fixture is a synthesised tone written by this script, so the whole set is
released as CC0. Requires the `numpy` and `soundfile` packages (libsndfile with
FLAC and MP3 support). Run from this directory: `python3 generate_fixtures.py`.
"""

import numpy as np
import soundfile as sf


def stereo_master(rate, frames):
    """A stereo tone: 440 Hz on the left, a different mix on the right, low noise and a silent tail."""
    t = np.arange(frames) / rate
    rng = np.random.default_rng(7)
    left = 0.5 * np.sin(2 * np.pi * 440 * t) + 0.002 * rng.standard_normal(frames)
    right = 0.25 * left + 0.4 * np.sin(2 * np.pi * 660 * t)
    tail = frames // 8
    left[-tail:] = 0
    right[-tail:] = 0
    return np.stack([left, right], axis=1)


def mono_master(rate, frames):
    """A mono 1 kHz tone with low noise."""
    t = np.arange(frames) / rate
    rng = np.random.default_rng(11)
    return 0.6 * np.sin(2 * np.pi * 1000 * t) + 0.001 * rng.standard_normal(frames)


def quantize(x, bits):
    """Quantises to integers of the given depth, left-justified in int32.

    The lossless fixtures are written from integers rather than floats because
    libsndfile's float-to-integer conversion rounds differently per container;
    writing the same integers makes the WAV, FLAC and AIFF of a master hold
    bit-identical samples.
    """
    scale = 2 ** (bits - 1)
    q = np.clip(np.round(x * scale), -scale, scale - 1).astype(np.int32)
    return q << (32 - bits)


stereo = stereo_master(44100, 4410)
mono = mono_master(48000, 2400)
stereo16 = quantize(stereo, 16)
mono24 = quantize(mono, 24)

sf.write('stereo-44k-16.wav', stereo16, 44100, subtype='PCM_16')
sf.write('stereo-44k-16.flac', stereo16, 44100, subtype='PCM_16')
sf.write('stereo-44k-16.aiff', stereo16, 44100, subtype='PCM_16')
sf.write('stereo-44k.mp3', stereo, 44100, format='MP3', subtype='MPEG_LAYER_III')

sf.write('mono-48k-24.wav', mono24, 48000, subtype='PCM_24')
sf.write('mono-48k-24.flac', mono24, 48000, subtype='PCM_24')
sf.write('mono-48k-24.aiff', mono24, 48000, subtype='PCM_24')
sf.write('mono-48k.mp3', mono, 48000, format='MP3', subtype='MPEG_LAYER_III')

# Lower sample rates are carried by the MPEG-2 (22.05, 24, 16 kHz) and
# MPEG-2.5 (11.025, 12, 8 kHz) extensions, whose layer III frames hold 576
# samples rather than 1152.
sf.write('stereo-22k.mp3', stereo_master(22050, 2205), 22050, format='MP3', subtype='MPEG_LAYER_III')
sf.write('mono-11k.mp3', mono_master(11025, 1200), 11025, format='MP3', subtype='MPEG_LAYER_III')
