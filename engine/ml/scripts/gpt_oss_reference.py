#!/usr/bin/env python3
"""
Reference logits of a gpt-oss decoder, computed with numpy alone, and the parity fixture of
``GptOssParityTest``.

This is the check for ``/pdsl/gpt_oss.pdsl`` against the published weights. It is written from
the published description of the architecture (the model card, ``config.json`` and the tensor
names and shapes of the released safetensors), independently of the framework:

- RMSNorm: ``x / sqrt(mean(x^2) + eps) * w``
- attention: query, key, value and output projections with biases; grouped-query attention with
  ``num_key_value_heads`` key/value heads; the rotary embedding with the split-half pairing over
  YaRN-scaled frequencies (``rope_scaling``, unrounded ramp bounds since ``truncate`` is false),
  whose cosines and sines are multiplied by ``0.1 ln(factor) + 1``; one learned sink logit per
  head that joins the softmax and carries no value; a causal mask, which on a
  ``sliding_attention`` layer also hides every key more than ``sliding_window - 1`` positions back
- mixture of experts: router logits ``h @ router.weight.T + router.bias``, the
  ``num_experts_per_tok`` largest logits, gates that are the softmax of those logits; each
  expert's fused projection ``gate_up = W h + b`` whose even rows are the gate and odd rows the up
  projection, ``gate`` clamped above and ``up`` on both sides at ``swiglu_limit``, and
  ``down(gate * sigmoid(1.702 * gate) * (up + 1)) + bias``
- the expert weights are MXFP4: 32 four-bit E2M1 values per 16-byte block, the low four bits of
  byte ``j`` first, scaled by ``2^(scale - 127)``
- the final RMSNorm and the untied ``lm_head``

Every token of the prompt is run through the decoder at once and the logits of every position are
reported, so the framework's one-token-at-a-time run can be compared at each step.

``--fixture DIR`` writes the parity fixture ``GptOssParityTest`` reads, for a decoder truncated to
its first ``--layers`` layers (an even number, so that sliding and full attention both appear):

- ``DIR/config.json``: the published configuration with ``num_hidden_layers`` and ``layer_types``
  truncated
- ``DIR/weights/``: every tensor those layers, the embeddings, the final norm and ``lm_head``
  read, under its published name, as StateDictionary protobuf shards. The MXFP4 blocks and scales
  are written as their byte values, widened to 32-bit floats, since the protobuf format has no
  field for bytes; ``GptOssCheckpoint`` decodes them.
- ``DIR/reference.json``: the prompt ids and, at every position, the highest logits of this
  truncated decoder

Usage::

    python3 gpt_oss_reference.py /path/to/gpt-oss-20b --ids 12194 11 1495 553 290 --layers 2 \\
        --fixture /path/to/gpt-oss-20b-parity

``--synthetic SEED`` first writes a small random checkpoint in the published layout (the names,
shapes, unsigned-byte MXFP4 blocks and ``config.json`` fields of the release, at the sizes of
``SYNTHETIC_CONFIG``) to the checkpoint directory, which must not exist. The fixture committed under
``engine/ml/src/test/resources/gptoss/parity``, which the test reads unless it is given another, is
the one written by::

    python3 gpt_oss_reference.py /tmp/gpt-oss-synthetic --synthetic 7 \\
        --ids 3 17 5 11 2 19 7 13 --fixture ../src/test/resources/gptoss/parity

The ids are tokens of the published ``o200k_harmony`` vocabulary; any ids below ``vocab_size``
serve for parity. The fixture of a two-layer decoder is about 8 GB, and writing it needs several
times that in memory, mostly for the embeddings and ``lm_head``.
"""

import argparse
import json
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from safetensors_extractor import ShardedCheckpoint, write_state_dictionary  # noqa: E402

FP4_VALUES = np.array([0.0, 0.5, 1.0, 1.5, 2.0, 3.0, 4.0, 6.0,
                       -0.0, -0.5, -1.0, -1.5, -2.0, -3.0, -4.0, -6.0], dtype=np.float32)
SWIGLU_ALPHA = 1.702

# The sizes of the synthetic checkpoint. The prompt outgrows the sliding window, and the SwiGLU limit
# is low enough that both clamps take effect on random experts.
SYNTHETIC_CONFIG = {
    "hidden_size": 32, "intermediate_size": 32, "num_hidden_layers": 2,
    "num_attention_heads": 4, "num_key_value_heads": 2, "head_dim": 8, "vocab_size": 24,
    "sliding_window": 3, "layer_types": ["sliding_attention", "full_attention"],
    "num_local_experts": 4, "num_experts_per_tok": 2, "swiglu_limit": 1.0,
    "rms_norm_eps": 1e-5, "rope_theta": 150000,
    "rope_scaling": {"rope_type": "yarn", "factor": 32.0, "beta_fast": 32.0, "beta_slow": 1.0,
                     "original_max_position_embeddings": 4096, "truncate": False}}


def write_synthetic_checkpoint(directory, seed):
    """Write a random checkpoint of ``SYNTHETIC_CONFIG`` with the published names, shapes and layout."""
    from safetensors.numpy import save_file

    c = SYNTHETIC_CONFIG
    rng = np.random.default_rng(seed)
    dim, experts = c["hidden_size"], c["num_local_experts"]
    query = c["num_attention_heads"] * c["head_dim"]
    kv = c["num_key_value_heads"] * c["head_dim"]

    def normal(mean, scale, *shape):
        return rng.normal(mean, scale, shape).astype(np.float32)

    state = {"model.embed_tokens.weight": normal(0, 0.5, c["vocab_size"], dim),
             "model.norm.weight": normal(1, 0.1, dim),
             "lm_head.weight": normal(0, 0.2, c["vocab_size"], dim)}
    for layer in range(c["num_hidden_layers"]):
        base = f"model.layers.{layer}."
        state[base + "input_layernorm.weight"] = normal(1, 0.1, dim)
        state[base + "post_attention_layernorm.weight"] = normal(1, 0.1, dim)
        for name, rows, cols in (("q_proj", query, dim), ("k_proj", kv, dim),
                                 ("v_proj", kv, dim), ("o_proj", dim, query)):
            state[base + f"self_attn.{name}.weight"] = normal(0, 0.2, rows, cols)
            state[base + f"self_attn.{name}.bias"] = normal(0, 0.1, rows)
        state[base + "self_attn.sinks"] = normal(0, 1, c["num_attention_heads"])
        state[base + "mlp.router.weight"] = normal(0, 0.3, experts, dim)
        state[base + "mlp.router.bias"] = normal(0, 0.3, experts)
        for name, rows, cols in (("gate_up_proj", 2 * c["intermediate_size"], dim),
                                 ("down_proj", dim, c["intermediate_size"])):
            expert = base + "mlp.experts." + name
            state[expert + "_blocks"] = rng.integers(0, 256, (experts, rows, cols // 32, 16), np.uint8)
            state[expert + "_scales"] = rng.integers(122, 126, (experts, rows, cols // 32), np.uint8)
            state[expert + "_bias"] = normal(0, 0.1, experts, rows)

    os.makedirs(directory)
    save_file(state, os.path.join(directory, "model.safetensors"))
    with open(os.path.join(directory, "config.json"), "w") as handle:
        json.dump(c, handle, indent=1)


def decode_mxfp4(blocks, scales):
    """Decode MXFP4 ``[..., groups, 16]`` byte blocks and ``[..., groups]`` scales to ``[..., groups * 32]``."""
    blocks = blocks.astype(np.uint8)
    codes = np.stack([blocks & 0x0F, blocks >> 4], axis=-1).reshape(*blocks.shape[:-1], 32)
    values = FP4_VALUES[codes] * np.exp2(scales.astype(np.float32) - 127.0)[..., None]
    return values.reshape(*blocks.shape[:-2], blocks.shape[-2] * 32).astype(np.float32)


class GptOssReference:
    """The decoder of one checkpoint, holding its configuration and its weights' reader."""

    def __init__(self, directory, layers=None):
        with open(os.path.join(directory, "config.json")) as handle:
            self.config = json.load(handle)
        c = self.config
        self.layers = c["num_hidden_layers"] if layers is None else layers
        self.layer_types = c["layer_types"][:self.layers]
        self.heads = c["num_attention_heads"]
        self.kv_heads = c["num_key_value_heads"]
        self.head_size = c["head_dim"]
        self.window = c["sliding_window"]
        self.top_k = c["num_experts_per_tok"]
        self.limit = c["swiglu_limit"]
        self.epsilon = c["rms_norm_eps"]
        self.theta = c["rope_theta"]
        self.rope = c["rope_scaling"]
        if self.rope.get("rope_type") != "yarn":
            raise ValueError("expected yarn rotary scaling, not " + str(self.rope.get("rope_type")))
        if self.rope.get("truncate", True):
            raise ValueError("expected unrounded yarn ramp bounds, but rope_scaling does not set truncate to false")
        self.checkpoint = ShardedCheckpoint(directory)
        self.read = set()

    def weight(self, name):
        """Read one tensor by its published name, recording that it was read."""
        self.read.add(name)
        return self.checkpoint.tensor(name)

    def rmsnorm(self, x, weight):
        """Normalize the last axis of x by its root mean square and scale it by weight."""
        return x / np.sqrt(np.mean(x * x, axis=-1, keepdims=True) + self.epsilon) * weight

    def inverse_frequencies(self):
        """YaRN's rotary inverse frequencies: each pair moves from extrapolation to interpolation."""
        d = self.head_size
        factor = self.rope["factor"]
        original = self.rope["original_max_position_embeddings"]
        base = 1.0 / (self.theta ** (np.arange(0, d, 2, dtype=np.float64) / d))
        low = max(0.0, d / 2 * np.log(original / (2 * np.pi * self.rope["beta_fast"])) / np.log(self.theta))
        high = min(d - 1.0, d / 2 * np.log(original / (2 * np.pi * self.rope["beta_slow"])) / np.log(self.theta))
        if high == low:
            high += 0.001
        ramp = np.clip((np.arange(d // 2) - low) / (high - low), 0.0, 1.0)
        return base * (1 - ramp) + base / factor * ramp

    def rotate(self, x, positions):
        """Rotate [tokens, heads, head_size] heads by YaRN's rotary embedding, with its scaling."""
        half = self.head_size // 2
        concentration = 0.1 * np.log(self.rope["factor"]) + 1.0
        angles = np.outer(positions, self.inverse_frequencies())
        cos = (np.cos(angles) * concentration)[:, None, :]
        sin = (np.sin(angles) * concentration)[:, None, :]
        x1, x2 = x[..., :half], x[..., half:]
        return np.concatenate([x1 * cos - x2 * sin, x2 * cos + x1 * sin], axis=-1).astype(np.float32)

    def attention(self, layer, h):
        """Causal grouped-query attention with sinks over [tokens, dim] normalized inputs."""
        tokens = h.shape[0]
        positions = np.arange(tokens)
        base = f"model.layers.{layer}.self_attn."

        def project(name, heads):
            out = h @ self.weight(base + name + ".weight").T + self.weight(base + name + ".bias")
            return out.reshape(tokens, heads, self.head_size)

        q = self.rotate(project("q_proj", self.heads), positions)
        k = self.rotate(project("k_proj", self.kv_heads), positions)
        v = project("v_proj", self.kv_heads)
        group = self.heads // self.kv_heads
        k = np.repeat(k, group, axis=1)
        v = np.repeat(v, group, axis=1)

        scores = np.einsum("qhd,khd->hqk", q, k) / np.sqrt(self.head_size)
        visible = positions[None, :] <= positions[:, None]
        if self.layer_types[layer] == "sliding_attention":
            visible &= positions[None, :] > positions[:, None] - self.window
        scores = np.where(visible[None], scores, -np.inf)

        sinks = self.weight(base + "sinks").reshape(self.heads, 1, 1)
        top = np.maximum(scores.max(axis=-1, keepdims=True), sinks)
        weights = np.exp(scores - top)
        weights = weights / (weights.sum(axis=-1, keepdims=True) + np.exp(sinks - top))
        context = np.einsum("hqk,khd->qhd", weights, v).reshape(tokens, self.heads * self.head_size)
        return context @ self.weight(base + "o_proj.weight").T + self.weight(base + "o_proj.bias")

    def mixture(self, layer, h):
        """The gated sum of each token's chosen experts over [tokens, dim] normalized inputs."""
        base = f"model.layers.{layer}.mlp."
        logits = h @ self.weight(base + "router.weight").T + self.weight(base + "router.bias")
        gate_up = decode_mxfp4(self.weight(base + "experts.gate_up_proj_blocks"),
                               self.weight(base + "experts.gate_up_proj_scales"))
        gate_up_bias = self.weight(base + "experts.gate_up_proj_bias")
        down = decode_mxfp4(self.weight(base + "experts.down_proj_blocks"),
                            self.weight(base + "experts.down_proj_scales"))
        down_bias = self.weight(base + "experts.down_proj_bias")

        out = np.zeros_like(h)
        for t in range(h.shape[0]):
            chosen = np.argsort(-logits[t], kind="stable")[:self.top_k]
            gates = np.exp(logits[t, chosen] - logits[t, chosen].max())
            gates = gates / gates.sum()
            for expert, gate in zip(chosen, gates):
                fused = gate_up[expert] @ h[t] + gate_up_bias[expert]
                g = np.minimum(fused[0::2], self.limit)
                u = np.clip(fused[1::2], -self.limit, self.limit)
                glu = g / (1 + np.exp(-SWIGLU_ALPHA * g)) * (u + 1)
                out[t] += gate * (down[expert] @ glu + down_bias[expert])
        return out

    def logits(self, ids):
        """The vocabulary logits [tokens, vocab] at every position of a token sequence."""
        x = self.weight("model.embed_tokens.weight")[np.array(ids)].astype(np.float32)
        for layer in range(self.layers):
            base = f"model.layers.{layer}."
            x = x + self.attention(layer, self.rmsnorm(x, self.weight(base + "input_layernorm.weight")))
            x = x + self.mixture(layer, self.rmsnorm(
                x, self.weight(base + "post_attention_layernorm.weight")))
        x = self.rmsnorm(x, self.weight("model.norm.weight"))
        return x @ self.weight("lm_head.weight").T

    def write_fixture(self, directory, ids, logits, top):
        """Write the truncated configuration, the weights read, and the reference logits."""
        os.makedirs(directory, exist_ok=True)
        config = dict(self.config)
        config["num_hidden_layers"] = self.layers
        config["layer_types"] = self.layer_types
        with open(os.path.join(directory, "config.json"), "w") as handle:
            json.dump(config, handle, indent=1)

        state = {name: np.asarray(self.checkpoint.tensor(name)).astype(np.float32)
                 for name in sorted(self.read)}
        write_state_dictionary(state, os.path.join(directory, "weights"))

        report = {"ids": [int(i) for i in ids], "layers": self.layers, "positions": []}
        for row in logits:
            best = np.argsort(-row, kind="stable")[:top]
            report["positions"].append({"top_ids": [int(i) for i in best],
                                        "top_logits": [float(row[i]) for i in best]})
        with open(os.path.join(directory, "reference.json"), "w") as handle:
            json.dump(report, handle, indent=1)


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[1])
    parser.add_argument("checkpoint", help="checkpoint directory (safetensors shards and config.json)")
    parser.add_argument("--ids", nargs="+", type=int, required=True, help="prompt token ids")
    parser.add_argument("--layers", type=int, help="run only the first layers (even; all by default)")
    parser.add_argument("--top", type=int, default=10, help="highest logits reported per position")
    parser.add_argument("--fixture", help="directory the parity fixture is written to")
    parser.add_argument("--synthetic", type=int, metavar="SEED",
                        help="first write a small random checkpoint to the checkpoint directory")
    args = parser.parse_args()

    if args.layers is not None and (args.layers <= 0 or args.layers % 2 != 0):
        parser.error("--layers must be a positive even number")

    if args.synthetic is not None:
        write_synthetic_checkpoint(args.checkpoint, args.synthetic)

    model = GptOssReference(args.checkpoint, args.layers)
    logits = model.logits(args.ids)
    for position, row in enumerate(logits):
        best = np.argsort(-row, kind="stable")[:5]
        print(position, args.ids[position], "->", ", ".join(f"{i}({row[i]:.4f})" for i in best))

    if args.fixture:
        model.write_fixture(args.fixture, args.ids, logits, args.top)


if __name__ == "__main__":
    main()
