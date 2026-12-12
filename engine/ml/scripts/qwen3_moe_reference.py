#!/usr/bin/env python3
"""
Reference logits of a Qwen3 mixture-of-experts decoder, computed with numpy alone.

This is the check for ``/pdsl/qwen3_moe.pdsl`` against a real checkpoint (the text decoder of a
Qwen3-Omni model, or a Qwen3 MoE language model). It transcribes the Hugging Face decoder step by
step, independently of the framework:

- RMSNorm: ``x / sqrt(mean(x^2) + eps) * w``
- attention: query, key and value projections without biases; every query and key head
  RMS-normalized by the shared ``q_norm``/``k_norm`` weights; the rotary embedding with the
  ``rotate_half`` (split-half) pairing; grouped-query attention with a causal mask; ``o_proj``
- mixture of experts: router logits ``h @ gate.T``, a softmax over every expert, the
  ``experts_per_token`` largest probabilities (renormalized over themselves when
  ``norm_topk_prob``), and the gated sum of the chosen experts'
  ``down(silu(gate(h)) * up(h))``
- the final RMSNorm and ``lm_head``

The Omni models use a multimodal rotary embedding whose sections take their angles from a time, a
height and a width position. For text all three are the token's index, so the ordinary rotation
computed here is the same.

Every token of the prompt is run through the decoder at once with a causal mask, and the logits
of every position are reported, so the framework's one-token-at-a-time run can be compared at each
step. ``--generate`` continues the prompt greedily.

Weights are read one tensor at a time from the memory-mapped checkpoint, so a step reads only
the attention weights and the chosen experts of each layer.

Usage::

    python3 qwen3_moe_reference.py /path/to/Qwen3-Omni-30B-A3B-Captioner \\
        --prefix thinker. --words The Ġcapital Ġof ĠFrance Ġis --generate 4 --out ref.json

The ``--words`` are entries of the checkpoint's ``vocab.json`` (``Ġ`` marks a leading space);
``--ids`` gives token ids directly.
"""

import argparse
import json
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from safetensors_extractor import _upcast  # noqa: E402


class Qwen3MoeReference:
    """The decoder of one checkpoint, holding its configuration and its weights' reader."""

    def __init__(self, directory, prefix):
        with open(os.path.join(directory, "config.json")) as handle:
            config = json.load(handle)
        text = config.get("thinker_config", {}).get("text_config", config)
        self.layers = text["num_hidden_layers"]
        self.heads = text["num_attention_heads"]
        self.kv_heads = text["num_key_value_heads"]
        self.head_size = text["head_dim"]
        self.top_k = text["num_experts_per_tok"]
        self.renormalize = text["norm_topk_prob"]
        self.epsilon = text["rms_norm_eps"]
        self.theta = text["rope_theta"]
        self.prefix = prefix
        self._shard_of = self._index_shards(directory)

    @staticmethod
    def _index_shards(directory):
        """Map every tensor name to the shard that holds it, reading with the safetensors package.

        The checkpoint's format is parsed by ``safetensors.safe_open`` rather than by hand; this
        only records which ``.safetensors`` shard each name belongs to so a weight can be read from
        the right one. The shards are memory-mapped, so indexing them reads only their headers.
        """
        from safetensors import safe_open
        shard_of = {}
        for name in sorted(os.listdir(directory)):
            if not name.endswith(".safetensors"):
                continue
            path = os.path.join(directory, name)
            with safe_open(path, framework="numpy") as handle:
                for key in handle.keys():
                    if key in shard_of:
                        raise ValueError(f"{key} is defined by more than one shard")
                    shard_of[key] = path
        return shard_of

    def weight(self, name):
        """Read one weight of the decoder by its name under the prefix, upcast to ``float32``."""
        from safetensors import safe_open
        key = self.prefix + name
        path = self._shard_of.get(key)
        if path is None:
            raise KeyError(key)
        with safe_open(path, framework="numpy") as handle:
            return _upcast(handle.get_tensor(key))

    def rmsnorm(self, x, weight):
        """Normalize the last axis of x by its root mean square and scale it by weight."""
        return x / np.sqrt(np.mean(x * x, axis=-1, keepdims=True) + self.epsilon) * weight

    def rotate(self, x, positions):
        """Rotate [tokens, heads, head_size] heads by the rotary embedding of each position."""
        half = self.head_size // 2
        inverse = 1.0 / (self.theta ** (np.arange(0, self.head_size, 2, dtype=np.float64)
                                        / self.head_size))
        angles = np.outer(positions, inverse)
        cos = np.cos(np.concatenate([angles, angles], axis=-1))[:, None, :]
        sin = np.sin(np.concatenate([angles, angles], axis=-1))[:, None, :]
        rotated = np.concatenate([-x[..., half:], x[..., :half]], axis=-1)
        return (x * cos + rotated * sin).astype(np.float32)

    def attention(self, layer, h):
        """Causal grouped-query self-attention of [tokens, dim] normalized inputs."""
        tokens = h.shape[0]
        base = f"model.layers.{layer}.self_attn."
        q = (h @ self.weight(base + "q_proj.weight").T).reshape(tokens, self.heads, self.head_size)
        k = (h @ self.weight(base + "k_proj.weight").T).reshape(tokens, self.kv_heads, self.head_size)
        v = (h @ self.weight(base + "v_proj.weight").T).reshape(tokens, self.kv_heads, self.head_size)
        q = self.rotate(self.rmsnorm(q, self.weight(base + "q_norm.weight")), np.arange(tokens))
        k = self.rotate(self.rmsnorm(k, self.weight(base + "k_norm.weight")), np.arange(tokens))

        group = self.heads // self.kv_heads
        k = np.repeat(k, group, axis=1)
        v = np.repeat(v, group, axis=1)
        scores = np.einsum("qhd,khd->hqk", q, k) / np.sqrt(self.head_size)
        scores = scores + np.triu(np.full((tokens, tokens), -np.inf), 1)
        scores = np.exp(scores - scores.max(axis=-1, keepdims=True))
        scores = scores / scores.sum(axis=-1, keepdims=True)
        context = np.einsum("hqk,khd->qhd", scores, v).reshape(tokens, self.heads * self.head_size)
        return context @ self.weight(base + "o_proj.weight").T

    def mixture(self, layer, h):
        """The gated sum of each token's chosen experts over [tokens, dim] normalized inputs."""
        base = f"model.layers.{layer}.mlp."
        logits = h @ self.weight(base + "gate.weight").T
        probabilities = np.exp(logits - logits.max(axis=-1, keepdims=True))
        probabilities = probabilities / probabilities.sum(axis=-1, keepdims=True)

        out = np.zeros_like(h)
        for t in range(h.shape[0]):
            chosen = np.argsort(-probabilities[t], kind="stable")[:self.top_k]
            gates = probabilities[t, chosen]
            if self.renormalize:
                gates = gates / gates.sum()
            for expert, gate in zip(chosen, gates):
                name = f"{base}experts.{expert}."
                g = self.weight(name + "gate_proj.weight") @ h[t]
                u = self.weight(name + "up_proj.weight") @ h[t]
                out[t] += gate * (self.weight(name + "down_proj.weight") @ (g / (1 + np.exp(-g)) * u))
        return out

    def logits(self, ids):
        """The vocabulary logits [tokens, vocab] at every position of a token sequence."""
        x = self.weight("model.embed_tokens.weight")[ids].astype(np.float32)
        for layer in range(self.layers):
            base = f"model.layers.{layer}."
            x = x + self.attention(layer, self.rmsnorm(x, self.weight(base + "input_layernorm.weight")))
            x = x + self.mixture(layer, self.rmsnorm(
                x, self.weight(base + "post_attention_layernorm.weight")))
        x = self.rmsnorm(x, self.weight("model.norm.weight"))
        return x @ self.weight("lm_head.weight").T


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[1])
    parser.add_argument("checkpoint", help="checkpoint directory (safetensors, config.json, vocab.json)")
    parser.add_argument("--prefix", default="", help="name prefix of the decoder's weights, e.g. thinker.")
    parser.add_argument("--words", nargs="*", default=[], help="prompt tokens as vocab.json entries")
    parser.add_argument("--ids", nargs="*", type=int, default=[], help="prompt token ids")
    parser.add_argument("--generate", type=int, default=0, help="tokens to continue greedily")
    parser.add_argument("--top", type=int, default=10, help="highest logits reported per position")
    parser.add_argument("--out", help="JSON file the report is written to")
    args = parser.parse_args()

    with open(os.path.join(args.checkpoint, "vocab.json")) as handle:
        vocab = json.load(handle)
    names = {index: word for word, index in vocab.items()}
    ids = list(args.ids) + [vocab[word] for word in args.words]
    if not ids:
        parser.error("give the prompt with --words or --ids")

    model = Qwen3MoeReference(args.checkpoint, args.prefix)
    for _ in range(args.generate):
        ids.append(int(np.argmax(model.logits(np.array(ids))[-1])))

    logits = model.logits(np.array(ids))
    report = {"ids": ids, "tokens": [names.get(i, "") for i in ids], "positions": []}
    for position, row in enumerate(logits):
        top = np.argsort(-row, kind="stable")[:args.top]
        report["positions"].append({
            "top_ids": [int(i) for i in top],
            "top_tokens": [names.get(int(i), "") for i in top],
            "top_logits": [float(row[i]) for i in top]})
        print(position, names.get(ids[position], ""), "->",
              ", ".join(f"{names.get(int(i), '')}({row[i]:.4f})" for i in top[:5]))

    if args.out:
        with open(args.out, "w") as handle:
            json.dump(report, handle, indent=1)


if __name__ == "__main__":
    main()
