#!/usr/bin/env python3
"""
Reference caption of a clip by a Qwen3-Omni captioner checkpoint, computed with numpy alone.

This is the check for the framework's end-to-end captioning. It joins the two transcriptions the
other reference scripts make, ``qwen3_omni_audio_reference.py`` (Whisper's features and the audio
encoder) and ``qwen3_moe_reference.py`` (the text decoder), the way the reference processor and
thinker join them for a prompt holding one clip and no text:

- the prompt is the checkpoint's chat template applied to a user message holding the clip:
  ``<|im_start|>user\\n<|audio_start|>`` then one ``<|audio_pad|>`` for every row the encoder
  produces, then ``<|audio_end|><|im_end|>\\n<|im_start|>assistant\\n``;
- the decoder's input is the prompt's token embeddings with the encoder's rows put in place of the
  ``<|audio_pad|>`` embeddings, in order;
- positions are plain token indices: for a prompt with audio and no image or video the
  multimodal rotary positions of every section equal the index;
- the caption is continued greedily until ``<|im_end|>``.

The report gives the prompt and generated ids, the decoded caption, and the highest logits at
every position fed.

Usage::

    python3 qwen3_omni_caption_reference.py /path/to/Qwen3-Omni-30B-A3B-Captioner \\
        --synthetic-wave 48000 --generate 24 --out caption.json
"""

import argparse
import json
import os
import sys
import wave

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from qwen3_moe_reference import Qwen3MoeReference  # noqa: E402
from qwen3_omni_audio_reference import AudioEncoder, synthetic_wave, whisper_log_mel  # noqa: E402


def byte_decoder():
    """The inverse of GPT-2's byte-to-character map, which byte-level vocabularies are written in."""
    printable = (list(range(ord("!"), ord("~") + 1)) + list(range(ord("¡"), ord("¬") + 1))
                 + list(range(ord("®"), ord("ÿ") + 1)))
    characters = printable[:]
    extra = 0
    for b in range(256):
        if b not in printable:
            printable.append(b)
            characters.append(256 + extra)
            extra += 1
    return {chr(c): b for b, c in zip(printable, characters)}


class Vocabulary:
    """The checkpoint's vocabulary: ``vocab.json`` and the added tokens of ``tokenizer_config.json``."""

    def __init__(self, directory):
        with open(os.path.join(directory, "vocab.json")) as handle:
            self.ids = json.load(handle)
        with open(os.path.join(directory, "tokenizer_config.json")) as handle:
            added = json.load(handle)["added_tokens_decoder"]
        self.added = {entry["content"]: int(index) for index, entry in added.items()}
        self.special = {int(index) for index, entry in added.items() if entry.get("special", False)}
        self.ids.update(self.added)
        self.names = {index: name for name, index in self.ids.items()}
        self.bytes = byte_decoder()

    def decode(self, ids):
        """The text of ids: added tokens flagged ``special`` are left out, the rest kept as text."""
        text = "".join(self.names[i] for i in ids if i not in self.special)
        return bytes(self.bytes[c] for c in text).decode("utf-8", errors="replace")

    def prompt(self, rows):
        """The ids of the chat template's prompt for one clip of ``rows`` encoder rows."""
        s = self.added
        return ([s["<|im_start|>"], self.ids["user"], self.ids["Ċ"], s["<|audio_start|>"]]
                + [s["<|audio_pad|>"]] * rows
                + [s["<|audio_end|>"], s["<|im_end|>"], self.ids["Ċ"],
                   s["<|im_start|>"], self.ids["assistant"], self.ids["Ċ"]])


def read_wav(path):
    """A 16-bit PCM WAV file at 16 kHz, averaged to mono, as floats in [-1, 1)."""
    with wave.open(path) as handle:
        if handle.getframerate() != 16000 or handle.getsampwidth() != 2:
            raise ValueError(path + " is not 16-bit PCM at 16 kHz")
        data = np.frombuffer(handle.readframes(handle.getnframes()), dtype="<i2")
        return data.reshape(-1, handle.getnchannels()).mean(axis=1) / 32768.0


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[1])
    parser.add_argument("checkpoint", help="checkpoint directory (safetensors, config.json, vocab.json)")
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument("--synthetic-wave", type=int,
                        help="samples of the synthetic waveform of qwen3_omni_audio_reference.py")
    source.add_argument("--wav", help="a 16-bit PCM WAV file at 16 kHz")
    parser.add_argument("--generate", type=int, default=64, help="most tokens to generate")
    parser.add_argument("--top", type=int, default=5, help="highest logits reported per position")
    parser.add_argument("--out", help="JSON file the report is written to")
    args = parser.parse_args()

    waveform = synthetic_wave(args.synthetic_wave) if args.wav is None else read_wav(args.wav)
    audio = AudioEncoder(args.checkpoint, "thinker.audio_tower.").encode(whisper_log_mel(waveform))

    vocabulary = Vocabulary(args.checkpoint)
    ids = vocabulary.prompt(audio.shape[0])
    decoder = Qwen3MoeReference(args.checkpoint, "thinker.")
    x = decoder.embed(np.array(ids))
    x[np.array(ids) == vocabulary.added["<|audio_pad|>"]] = audio

    generated, logits = decoder.greedy(x, args.generate, stop=(vocabulary.added["<|im_end|>"],))
    caption = vocabulary.decode(generated)
    report = {"samples": len(waveform), "rows": audio.shape[0], "prompt": ids, "generated": generated,
              "caption": caption, "positions": []}
    for row in logits:
        top = np.argsort(-row, kind="stable")[:args.top]
        report["positions"].append({"top_ids": [int(i) for i in top],
                                    "top_logits": [float(row[i]) for i in top]})
    print("prompt", len(ids), "rows", audio.shape[0])
    print("generated", generated)
    print("caption", caption)

    if args.out:
        with open(args.out, "w") as handle:
            json.dump(report, handle, indent=1)


if __name__ == "__main__":
    main()
