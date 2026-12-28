#!/usr/bin/env python3
"""
Reference caption of a clip by a Qwen3-Omni captioner checkpoint, computed with numpy alone.

This is the check for the framework's end-to-end captioning and question answering. It joins the
two transcriptions the other reference scripts make, ``qwen3_omni_audio_reference.py`` (Whisper's
features and the audio encoder) and ``qwen3_moe_reference.py`` (the text decoder), the way the
reference processor and thinker join them for a user message holding one or more clips and,
optionally, a text question after them:

- the prompt is the checkpoint's chat template applied to that message:
  ``<|im_start|>user\\n``, then for each clip ``<|audio_start|>``, one ``<|audio_pad|>`` for every
  row the encoder produces for it and ``<|audio_end|>``, then the question's text, then
  ``<|im_end|>\\n<|im_start|>assistant\\n``. The template renders a message's audio and text
  items in order and the text as it is, so the question is encoded by the byte-level BPE of
  ``vocab.json`` and ``merges.txt`` with the checkpoint's pre-tokenizer pattern;
- each clip is encoded on its own, and the decoder's input is the prompt's token embeddings with
  the clips' rows, clip after clip, put in place of the ``<|audio_pad|>`` embeddings, in order;
- positions are plain token indices: for a prompt with audio and text and no image or video the
  multimodal rotary positions of every section equal the index;
- the answer is continued greedily until ``<|im_end|>``.

The published captioner's model card says it takes one clip and no text prompt; the template and
the processor nevertheless accept two clips and a question, and this script builds such a prompt
the way they do. Encoding a question needs the ``regex`` package, for the pre-tokenizer's Unicode
classes.

The report gives the prompt and generated ids, the decoded caption, and the highest logits at
every position fed.

Usage::

    python3 qwen3_omni_caption_reference.py /path/to/Qwen3-Omni-30B-A3B-Captioner \\
        --synthetic-wave 48000 --generate 24 --out caption.json

    python3 qwen3_omni_caption_reference.py /path/to/Qwen3-Omni-30B-A3B-Captioner \\
        --synthetic-wave 48000 32000 --question "Which clip is louder?" --generate 32
"""

import argparse
import json
import os
import sys
import unicodedata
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


PRE_TOKENIZER = (r"(?i:'s|'t|'re|'ve|'m|'ll|'d)|[^\r\n\p{L}\p{N}]?\p{L}+|\p{N}"
                 r"| ?[^\s\p{L}\p{N}]+[\r\n]*|\s*[\r\n]+|\s+(?!\S)|\s+")
"""The checkpoint tokenizer's pre-tokenizer pattern, which splits text into the words BPE merges within."""


class Vocabulary:
    """The checkpoint's vocabulary: ``vocab.json``, ``merges.txt`` and the added tokens of ``tokenizer_config.json``."""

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
        self.characters = {b: c for c, b in self.bytes.items()}
        with open(os.path.join(directory, "merges.txt"), encoding="utf-8") as handle:
            pairs = [line.split() for line in handle if line.strip() and not line.startswith("#version")]
        self.ranks = {tuple(pair): rank for rank, pair in enumerate(pairs)}

    def bpe(self, word):
        """The ids of one pre-tokenized word: its bytes as characters, merged by rank until no merge applies."""
        parts = [self.characters[b] for b in word.encode("utf-8")]
        while len(parts) > 1:
            ranked = [(self.ranks.get((a, b), len(self.ranks)), i) for i, (a, b) in enumerate(zip(parts, parts[1:]))]
            rank, i = min(ranked)
            if rank == len(self.ranks):
                break
            parts[i:i + 2] = [parts[i] + parts[i + 1]]
        return [self.ids[p] for p in parts]

    def encode(self, text):
        """The ids of plain text holding no added token: NFC-normalized, pre-tokenized, then merged."""
        import regex
        words = regex.findall(PRE_TOKENIZER, unicodedata.normalize("NFC", text))
        return [i for word in words for i in self.bpe(word)]

    def decode(self, ids):
        """The text of ids: added tokens flagged ``special`` are left out, the rest kept as text."""
        text = "".join(self.names[i] for i in ids if i not in self.special)
        return bytes(self.bytes[c] for c in text).decode("utf-8", errors="replace")

    def prompt(self, rows, question=None):
        """The ids of the chat template's prompt for clips of the given encoder rows, then a question."""
        s = self.added
        ids = [s["<|im_start|>"], self.ids["user"], self.ids["Ċ"]]
        for count in rows:
            ids += [s["<|audio_start|>"]] + [s["<|audio_pad|>"]] * count + [s["<|audio_end|>"]]
        if question:
            ids += self.encode(question)
        return ids + [s["<|im_end|>"], self.ids["Ċ"], s["<|im_start|>"], self.ids["assistant"], self.ids["Ċ"]]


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
    source.add_argument("--synthetic-wave", type=int, nargs="+",
                        help="samples of each clip, a synthetic waveform of qwen3_omni_audio_reference.py")
    source.add_argument("--wav", nargs="+", help="16-bit PCM WAV files at 16 kHz, one per clip")
    parser.add_argument("--question", help="text placed after the clips in the user message")
    parser.add_argument("--generate", type=int, default=64, help="most tokens to generate")
    parser.add_argument("--top", type=int, default=5, help="highest logits reported per position")
    parser.add_argument("--out", help="JSON file the report is written to")
    args = parser.parse_args()

    waveforms = ([synthetic_wave(n) for n in args.synthetic_wave] if args.wav is None
                 else [read_wav(path) for path in args.wav])
    encoder = AudioEncoder(args.checkpoint, "thinker.audio_tower.")
    clips = [encoder.encode(whisper_log_mel(w)) for w in waveforms]

    vocabulary = Vocabulary(args.checkpoint)
    ids = vocabulary.prompt([clip.shape[0] for clip in clips], args.question)
    decoder = Qwen3MoeReference(args.checkpoint, "thinker.")
    x = decoder.embed(np.array(ids))
    x[np.array(ids) == vocabulary.added["<|audio_pad|>"]] = np.concatenate(clips)

    generated, logits = decoder.greedy(x, args.generate, stop=(vocabulary.added["<|im_end|>"],))
    caption = vocabulary.decode(generated)
    report = {"samples": [len(w) for w in waveforms], "rows": [clip.shape[0] for clip in clips],
              "question": args.question, "prompt": ids, "generated": generated,
              "caption": caption, "positions": []}
    for row in logits:
        top = np.argsort(-row, kind="stable")[:args.top]
        report["positions"].append({"top_ids": [int(i) for i in top],
                                    "top_logits": [float(row[i]) for i in top]})
    print("prompt", len(ids), "rows", report["rows"])
    print("generated", generated)
    print("caption", caption)

    if args.out:
        with open(args.out, "w") as handle:
            json.dump(report, handle, indent=1)


if __name__ == "__main__":
    main()
