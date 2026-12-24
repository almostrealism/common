#!/usr/bin/env python3
"""
Dump reference outputs of the released MDLM checkpoint (``kuleshov-group/mdlm-owt``)
for the Java parity test ``org.almostrealism.ml.mdlm.MaskedDiffusionParityTest``.

The script runs the published model code (``modeling_mdlm.py``, loaded from the
checkpoint snapshot with ``trust_remote_code``) on a fixed, partly masked token
sequence, and the published sampler arithmetic (``diffusion.py`` of the MDLM
repository: ``_subs_parameterization``, ``_ddpm_caching_update`` with
``_sample_categorical``, and the final noise removal) on its output. It writes:

``mdlm_input_ids``       ``(1, L)``     the token ids the denoiser reads (mask id 50257)
``mdlm_logits``          ``(1, L, V)``  the raw backbone logits
``mdlm_log_probs``       ``(1, L, V)``  the SUBS log-probabilities
``mdlm_step_times``      ``(2,)``       the noise levels ``t`` and ``s`` of one step
``mdlm_step_uniform``    ``(1, L, V)``  the uniform values that step's draw consumes
``mdlm_step_output``     ``(1, L)``     the token ids after that step
``mdlm_denoised``        ``(1, L)``     the token ids after the noise-removal step
``mdlm_half_precision``  ``(1,)``       1 when the logits came from the bfloat16 path

as protobuf collection data
(:func:`safetensors_extractor.dump_reference_activations`), the format the Java
``StateDictionary`` reads.

Attention backend. ``modeling_mdlm.py`` imports ``flash_attn`` and uses two of
its functions: ``apply_rotary_emb_qkv_`` (non-interleaved rotary embedding of
the query and key) and ``flash_attn_varlen_qkvpacked_func`` (attention without
a mask, scale ``1/sqrt(head_dim)``). ``flash_attn`` needs a CUDA device and runs
only in half precision, and the published backbone wraps its blocks in a
bfloat16 autocast. Two modes are therefore offered:

``--attention torch`` (default)
    Installs a stand-in ``flash_attn`` module whose two functions compute exactly
    those operations in float32 with PyTorch, and runs on the CPU, where the
    ``torch.cuda.amp`` autocast is inactive. Everything else is the published
    code. This gives a single-precision reference, compared at a tight tolerance.

``--attention flash``
    Uses the real ``flash_attn`` on a CUDA device, the bit-for-bit published path,
    in bfloat16. The fixture records this, and the test compares at a tolerance
    suited to bfloat16.

Prerequisites::

    pip install torch transformers einops safetensors numpy protobuf
    huggingface-cli download kuleshov-group/mdlm-owt --local-dir /path/to/mdlm-owt
    huggingface-cli download gpt2 --local-dir /path/to/gpt2   # tokenizer only
    ./generate_protobuf_python.sh                            # collections_pb2.py

Usage::

    python dump_mdlm_reference.py --model-dir /path/to/mdlm-owt \\
        --tokenizer /path/to/gpt2 --length 128

``--out`` defaults to the git-ignored ``engine/ml/target/test-classes/mdlm-references``.
These dumps are regenerable artifacts (about 80 MB at ``--length 128``): never
write them into a tracked source path.
"""

import argparse
import math
import os
import sys
import types

import numpy as np
import torch
import torch.nn.functional as F

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import safetensors_extractor as core

DEFAULT_OUT = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)),
    "..", "target", "test-classes", "mdlm-references"))

DEFAULT_TEXT = ("The quick brown fox jumps over the lazy dog. Diffusion language models "
                "generate text by unmasking tokens over several steps rather than one "
                "token at a time from left to right.")

# diffusion.py: self.neg_infinity = -1000000.0
NEG_INFINITY = -1000000.0


def apply_rotary_emb_qkv_(qkv, cos, sin):
    """float32 equivalent of ``flash_attn.layers.rotary.apply_rotary_emb_qkv_`` with
    ``interleaved=False``: rotates the query and key of ``qkv`` ``(b, s, 3, h, d)`` in
    place, pairing feature ``i`` with ``i + d/2``, by the ``(s, d/2)`` angles."""
    half = cos.shape[-1]
    cos = cos[None, :, None, :]
    sin = sin[None, :, None, :]
    for index in (0, 1):
        x = qkv[:, :, index]
        x1 = x[..., :half].clone()
        x2 = x[..., half:2 * half].clone()
        x[..., :half] = x1 * cos - x2 * sin
        x[..., half:2 * half] = x2 * cos + x1 * sin
    return qkv


def flash_attn_varlen_qkvpacked_func(qkv, cu_seqlens, max_seqlen, dropout_p, causal=False):
    """float32 equivalent of ``flash_attn_varlen_qkvpacked_func`` for sequences of
    equal length ``max_seqlen``: ``qkv`` is ``((b s), 3, h, d)``, the result
    ``((b s), h, d)``, with the default scale ``1/sqrt(d)``."""
    if dropout_p != 0.0:
        raise ValueError("the reference dump runs without dropout")
    total, _, heads, dim = qkv.shape
    batch = total // max_seqlen
    qkv = qkv.reshape(batch, max_seqlen, 3, heads, dim).permute(2, 0, 3, 1, 4)
    out = F.scaled_dot_product_attention(qkv[0], qkv[1], qkv[2], is_causal=causal)
    return out.permute(0, 2, 1, 3).reshape(total, heads, dim)


def install_torch_flash_attn():
    """Registers a stand-in ``flash_attn`` package exposing the two functions above."""
    package = types.ModuleType("flash_attn")
    layers = types.ModuleType("flash_attn.layers")
    rotary = types.ModuleType("flash_attn.layers.rotary")
    interface = types.ModuleType("flash_attn.flash_attn_interface")
    rotary.apply_rotary_emb_qkv_ = apply_rotary_emb_qkv_
    interface.flash_attn_varlen_qkvpacked_func = flash_attn_varlen_qkvpacked_func
    package.layers = layers
    package.flash_attn_interface = interface
    layers.rotary = rotary
    sys.modules.update({
        "flash_attn": package,
        "flash_attn.layers": layers,
        "flash_attn.layers.rotary": rotary,
        "flash_attn.flash_attn_interface": interface,
    })


def subs_parameterization(logits, xt, mask_index):
    """``Diffusion._subs_parameterization`` of the MDLM repository."""
    logits = logits.clone()
    logits[:, :, mask_index] += NEG_INFINITY
    logits = logits - torch.logsumexp(logits, dim=-1, keepdim=True)
    unmasked_indices = (xt != mask_index)
    logits[unmasked_indices] = NEG_INFINITY
    logits[unmasked_indices, xt[unmasked_indices]] = 0
    return logits


def ddpm_step(log_probs, x, t, s, uniform, mask_index):
    """``Diffusion._ddpm_caching_update`` with ``_sample_categorical`` drawing from the
    given uniform values instead of ``torch.rand_like``."""
    p_x0 = log_probs.exp()
    q_xs = p_x0 * (t - s)
    q_xs[:, :, mask_index] = s
    gumbel_norm = 1e-10 - (uniform + 1e-10).log()
    _x = (q_xs / gumbel_norm).argmax(dim=-1)
    copy_flag = (x != mask_index).to(x.dtype)
    return copy_flag * x + (1 - copy_flag) * _x


def main():
    parser = argparse.ArgumentParser(description="Dump MDLM reference outputs for the Java parity test")
    parser.add_argument("--model-dir", required=True,
                        help="Local snapshot of kuleshov-group/mdlm-owt (config.json, "
                             "modeling_mdlm.py, configuration_mdlm.py, model.safetensors)")
    parser.add_argument("--tokenizer", default="gpt2", help="GPT-2 tokenizer name or local path")
    parser.add_argument("--text", default=DEFAULT_TEXT, help="Text whose tokens are partly masked")
    parser.add_argument("--length", type=int, default=128, help="Sequence length L")
    parser.add_argument("--mask-share", type=float, default=0.5, help="Probability a position is masked")
    parser.add_argument("--t", type=float, default=0.5, help="Noise level of the dumped step")
    parser.add_argument("--s", type=float, default=0.45, help="Noise level after the dumped step")
    parser.add_argument("--seed", type=int, default=0, help="Seed of the mask and the uniform values")
    parser.add_argument("--attention", choices=["torch", "flash"], default="torch")
    parser.add_argument("--out", default=DEFAULT_OUT,
                        help="Output directory (default %(default)s). Never a tracked source path.")
    args = parser.parse_args()

    from transformers import AutoModelForMaskedLM, AutoTokenizer

    if args.attention == "torch":
        install_torch_flash_attn()
        device = torch.device("cpu")
    else:
        device = torch.device("cuda")

    model = AutoModelForMaskedLM.from_pretrained(args.model_dir, trust_remote_code=True)
    model = model.float().to(device).eval()
    mask_index = model.config.vocab_size - 1

    tokenizer = AutoTokenizer.from_pretrained(args.tokenizer)
    ids = tokenizer(args.text)["input_ids"]
    ids = (ids * math.ceil(args.length / len(ids)))[:args.length]
    generator = torch.Generator().manual_seed(args.seed)
    tokens = torch.tensor([ids], dtype=torch.long)
    masked = torch.rand(tokens.shape, generator=generator) < args.mask_share
    tokens = torch.where(masked, torch.full_like(tokens, mask_index), tokens).to(device)

    with torch.no_grad():
        sigma = torch.zeros(1, device=device)
        logits = model(input_ids=tokens, timesteps=sigma, return_dict=False).float()
        log_probs = subs_parameterization(logits, tokens, mask_index)
        uniform = torch.rand(logits.shape, generator=generator).to(device)
        stepped = ddpm_step(log_probs, tokens, args.t, args.s, uniform, mask_index)
        denoised = log_probs.argmax(dim=-1)

    stages = {
        "mdlm_input_ids": tokens.float(),
        "mdlm_logits": logits,
        "mdlm_log_probs": log_probs,
        "mdlm_step_times": torch.tensor([args.t, args.s]),
        "mdlm_step_uniform": uniform,
        "mdlm_step_output": stepped.float(),
        "mdlm_denoised": denoised.float(),
        "mdlm_half_precision": torch.tensor([1.0 if args.attention == "flash" else 0.0]),
    }
    stages = {name: tensor.detach().cpu().float().numpy() for name, tensor in stages.items()}

    os.makedirs(args.out, exist_ok=True)
    written = core.dump_reference_activations(stages, args.out)
    print("Wrote %d reference tensors (%d shard(s)) to %s; %d of %d positions masked"
          % (len(stages), len(written), args.out, int(masked.sum()), args.length))
    for name in sorted(stages):
        print("  %-22s %s" % (name, list(np.shape(stages[name]))))


if __name__ == "__main__":
    main()
