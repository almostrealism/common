#!/usr/bin/env python3
"""
Reference audio features and audio-encoder output of a Qwen3-Omni checkpoint, computed with numpy
alone.

This is the check for the framework's Qwen3-Omni audio path. It transcribes, independently of the
framework, the two stages the reference implementation runs before the text decoder:

- ``whisper_log_mel``: Whisper's log-mel features (``WhisperFeatureExtractor``): a centered,
  reflect-padded STFT with a 400-sample periodic Hann window every 160 samples, the power of its
  201 bins projected onto a 128-band Slaney mel filterbank from 0 to 8 kHz, the last frame dropped,
  ``log10`` of the energies floored at 1e-10, clamped to within 8 of their maximum, and mapped by
  ``(x + 4) / 4``.
- ``AudioEncoder``: the checkpoint's ``audio_tower``. The features are cut into chunks of
  ``2 * n_window`` frames (the last one shorter, zero-padded), each chunk is downsampled by three
  stride-2 3x3 convolutions with exact GELU, flattened and projected (``conv_out``), and given
  sinusoidal positions that restart in every chunk. The valid rows of all chunks form one
  sequence, which passes through pre-norm transformer layers whose attention is confined to
  windows of ``n_window_infer // (2 * n_window)`` chunks, then ``ln_post``, ``proj1``, GELU and
  ``proj2`` into the decoder's width.

``--synthetic-mel FRAMES`` encodes features made by ``synthetic_mel``, a formula the framework's
test reproduces exactly, so the encoder is checked apart from the feature extraction. The report
lists, for chosen rows of the encoder output, the first values and the row's Euclidean norm.

Usage::

    python3 qwen3_omni_audio_reference.py /path/to/Qwen3-Omni-30B-A3B-Captioner \\
        --synthetic-mel 950 --rows 0 12 13 103 104 123
"""

import argparse
import json
import math
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from safetensors_extractor import ShardedCheckpoint  # noqa: E402


def slaney_hz_to_mel(hz):
    """Slaney's mel scale: linear below 1 kHz, logarithmic above."""
    hz = np.asarray(hz, dtype=np.float64)
    mel = 3.0 * hz / 200.0
    log_region = hz >= 1000.0
    mel = np.where(log_region, 15.0 + np.log(np.maximum(hz, 1e-10) / 1000.0) * 27.0 / np.log(6.4), mel)
    return mel


def slaney_mel_to_hz(mel):
    """The inverse of ``slaney_hz_to_mel``."""
    mel = np.asarray(mel, dtype=np.float64)
    hz = 200.0 * mel / 3.0
    log_region = mel >= 15.0
    return np.where(log_region, 1000.0 * np.exp(np.log(6.4) / 27.0 * (mel - 15.0)), hz)


def slaney_filterbank(n_fft, bands, sample_rate, f_min=0.0, f_max=8000.0):
    """Triangular Slaney-normalized mel filters, [n_fft // 2 + 1, bands]."""
    fft_freqs = np.linspace(0, sample_rate // 2, n_fft // 2 + 1)
    mel_points = np.linspace(slaney_hz_to_mel(f_min), slaney_hz_to_mel(f_max), bands + 2)
    filter_freqs = slaney_mel_to_hz(mel_points)
    diff = np.diff(filter_freqs)
    slopes = filter_freqs[None, :] - fft_freqs[:, None]
    down = -slopes[:, :-2] / diff[:-1]
    up = slopes[:, 2:] / diff[1:]
    filters = np.maximum(0.0, np.minimum(down, up))
    return filters * (2.0 / (filter_freqs[2:bands + 2] - filter_freqs[:bands]))


def whisper_log_mel(waveform, n_fft=400, hop=160, bands=128, sample_rate=16000):
    """Whisper's log-mel features of a mono waveform, [bands, len(waveform) // hop]."""
    padded = np.pad(np.asarray(waveform, dtype=np.float64), n_fft // 2, mode="reflect")
    frames = 1 + (len(padded) - n_fft) // hop
    window = 0.5 - 0.5 * np.cos(2 * np.pi * np.arange(n_fft) / n_fft)
    index = np.arange(n_fft)[None, :] + hop * np.arange(frames)[:, None]
    power = np.abs(np.fft.rfft(padded[index] * window, axis=-1)) ** 2
    mel = power[:-1] @ slaney_filterbank(n_fft, bands, sample_rate)
    log_mel = np.log10(np.maximum(mel, 1e-10))
    log_mel = np.maximum(log_mel, log_mel.max() - 8.0)
    return ((log_mel + 4.0) / 4.0).T.astype(np.float32)


def synthetic_mel(bands, frames):
    """Deterministic features for checking the encoder apart from the feature extraction."""
    m = np.arange(bands, dtype=np.float64)[:, None]
    t = np.arange(frames, dtype=np.float64)[None, :]
    tick = ((7 * t + 13 * m) % 11) / 11.0
    return (0.6 * np.sin(0.05 * t + 0.17 * m) + 0.1 * tick - 0.2).astype(np.float32)


def synthetic_wave(samples):
    """A deterministic broadband waveform, quieter after 120000 samples, for checking the whole audio path.

    Every phase is taken modulo a short period first, so single precision reproduces it closely.
    """
    i = np.arange(samples, dtype=np.float64)
    wave = (0.3 * np.sin(0.0503 * (i % 1249)) + 0.2 * np.sin(0.9 * (i % 331))
            + 0.1 * np.sin(2.1 * (i % 97)))
    return wave * np.where(i < 120000, 1.0, 0.05)


def gelu(x):
    """The exact GELU, 0.5 x (1 + erf(x / sqrt(2)))."""
    erf = np.vectorize(math.erf)
    return (0.5 * x * (1.0 + erf(x / math.sqrt(2.0)))).astype(np.float32)


def layer_norm(x, weight, bias, epsilon=1e-5):
    """LayerNorm over the last axis."""
    mean = x.mean(axis=-1, keepdims=True)
    variance = ((x - mean) ** 2).mean(axis=-1, keepdims=True)
    return (x - mean) / np.sqrt(variance + epsilon) * weight + bias


def conv2d(x, weight, bias, stride=2, padding=1):
    """A 2-D convolution of [batch, in, h, w] by [out, in, k, k] weights."""
    batch, channels, height, width = x.shape
    out, _, k, _ = weight.shape
    x = np.pad(x, ((0, 0), (0, 0), (padding, padding), (padding, padding)))
    oh = (height + 2 * padding - k) // stride + 1
    ow = (width + 2 * padding - k) // stride + 1
    cols = np.empty((batch, channels, k, k, oh, ow), dtype=np.float32)
    for ky in range(k):
        for kx in range(k):
            cols[:, :, ky, kx] = x[:, :, ky:ky + stride * oh:stride, kx:kx + stride * ow:stride]
    result = np.einsum("bckloh,dckl->bdoh", cols, weight, optimize=True)
    return result + bias[None, :, None, None]


def output_length(frames, n_window):
    """The number of encoder rows ``frames`` mel frames give (``_get_feat_extract_output_lengths``)."""
    chunk = n_window * 2
    leave = frames % chunk
    lengths = (leave - 1) // 2 + 1
    return ((lengths - 1) // 2 + 1 - 1) // 2 + 1 + (frames // chunk) * 13


class AudioEncoder:
    """The ``audio_tower`` of one checkpoint."""

    def __init__(self, directory, prefix):
        with open(os.path.join(directory, "config.json")) as handle:
            config = json.load(handle)
        audio = config.get("thinker_config", config).get("audio_config", config)
        self.layers = audio["encoder_layers"]
        self.heads = audio["encoder_attention_heads"]
        self.n_window = audio["n_window"]
        self.n_window_infer = audio["n_window_infer"]
        self.width = audio["d_model"]
        self.checkpoint = ShardedCheckpoint(directory)
        self.prefix = prefix

    def weight(self, name):
        """Read one weight of the encoder by its name under the prefix."""
        return self.checkpoint.tensor(self.prefix + name)

    def positions(self, length):
        """Sinusoidal positions [length, width]: sines in the first half, cosines in the second."""
        half = self.width // 2
        increment = np.log(10000.0) / (half - 1)
        inverse = np.exp(-increment * np.arange(half, dtype=np.float32))
        scaled = np.arange(length, dtype=np.float32)[:, None] * inverse[None, :]
        return np.concatenate([np.sin(scaled), np.cos(scaled)], axis=1).astype(np.float32)

    def attention(self, layer, h, windows):
        """Bidirectional attention of [rows, width] inputs within each window of rows."""
        base = f"layers.{layer}.self_attn."
        size = self.width // self.heads
        q = h @ self.weight(base + "q_proj.weight").T + self.weight(base + "q_proj.bias")
        k = h @ self.weight(base + "k_proj.weight").T + self.weight(base + "k_proj.bias")
        v = h @ self.weight(base + "v_proj.weight").T + self.weight(base + "v_proj.bias")
        context = np.empty_like(q)
        for begin, end in windows:
            qw = q[begin:end].reshape(end - begin, self.heads, size)
            kw = k[begin:end].reshape(end - begin, self.heads, size)
            vw = v[begin:end].reshape(end - begin, self.heads, size)
            scores = np.einsum("qhd,khd->hqk", qw, kw) / np.sqrt(size)
            scores = np.exp(scores - scores.max(axis=-1, keepdims=True))
            scores = scores / scores.sum(axis=-1, keepdims=True)
            context[begin:end] = np.einsum("hqk,khd->qhd", scores, vw).reshape(end - begin, self.width)
        return context @ self.weight(base + "out_proj.weight").T + self.weight(base + "out_proj.bias")

    def encode(self, mel):
        """The encoder output [rows, output_dim] of [bands, frames] features."""
        bands, frames = mel.shape
        chunk = self.n_window * 2
        count = -(-frames // chunk)
        padded = np.zeros((count, 1, bands, chunk), dtype=np.float32)
        lengths = []
        for c in range(count):
            piece = mel[:, c * chunk:(c + 1) * chunk]
            padded[c, 0, :, :piece.shape[1]] = piece
            lengths.append(output_length(piece.shape[1], self.n_window))

        x = gelu(conv2d(padded, self.weight("conv2d1.weight"), self.weight("conv2d1.bias")))
        x = gelu(conv2d(x, self.weight("conv2d2.weight"), self.weight("conv2d2.bias")))
        x = gelu(conv2d(x, self.weight("conv2d3.weight"), self.weight("conv2d3.bias")))
        b, c, f, t = x.shape
        x = x.transpose(0, 3, 1, 2).reshape(b, t, c * f) @ self.weight("conv_out.weight").T
        x = x + self.positions(t)[None]
        h = np.concatenate([x[i, :lengths[i]] for i in range(count)], axis=0)

        window = (self.n_window_infer // chunk) * t
        windows = [(s, min(s + window, len(h))) for s in range(0, len(h), window)]
        for layer in range(self.layers):
            base = f"layers.{layer}."
            n = layer_norm(h, self.weight(base + "self_attn_layer_norm.weight"),
                           self.weight(base + "self_attn_layer_norm.bias"))
            h = h + self.attention(layer, n, windows)
            n = layer_norm(h, self.weight(base + "final_layer_norm.weight"),
                           self.weight(base + "final_layer_norm.bias"))
            n = gelu(n @ self.weight(base + "fc1.weight").T + self.weight(base + "fc1.bias"))
            h = h + n @ self.weight(base + "fc2.weight").T + self.weight(base + "fc2.bias")

        h = layer_norm(h, self.weight("ln_post.weight"), self.weight("ln_post.bias"))
        h = gelu(h @ self.weight("proj1.weight").T + self.weight("proj1.bias"))
        return h @ self.weight("proj2.weight").T + self.weight("proj2.bias")


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[1])
    parser.add_argument("checkpoint", help="checkpoint directory (safetensors and config.json)")
    parser.add_argument("--prefix", default="thinker.audio_tower.", help="name prefix of the encoder's weights")
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--synthetic-mel", type=int, help="frames of synthetic features to encode")
    source.add_argument("--synthetic-wave", type=int,
                        help="samples of the synthetic waveform whose Whisper features are encoded")
    parser.add_argument("--rows", nargs="*", type=int, default=[0], help="output rows to report")
    parser.add_argument("--values", type=int, default=4, help="leading values reported per row")
    parser.add_argument("--out", help="JSON file the report is written to")
    args = parser.parse_args()

    if args.synthetic_wave is not None:
        features = whisper_log_mel(synthetic_wave(args.synthetic_wave))
    else:
        features = synthetic_mel(128, args.synthetic_mel)

    encoder = AudioEncoder(args.checkpoint, args.prefix)
    output = encoder.encode(features)
    report = {"frames": features.shape[1], "shape": list(output.shape), "rows": {}}
    for row in args.rows:
        values = [float(v) for v in output[row, :args.values]]
        norm = float(np.linalg.norm(output[row].astype(np.float64)))
        report["rows"][row] = {"values": values, "norm": norm}
        print(row, " ".join(f"{v:.6f}" for v in values), f"norm={norm:.6f}")
    print("shape", output.shape)

    if args.out:
        with open(args.out, "w") as handle:
            json.dump(report, handle, indent=1)


if __name__ == "__main__":
    main()
