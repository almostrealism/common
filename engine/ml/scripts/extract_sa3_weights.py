#!/usr/bin/env python3
"""
Extract Stable Audio 3 weights from a ``.safetensors`` checkpoint.

This is a *thin config* over the generalized core in ``safetensors_extractor.py``
(per the ``extract_<model>_weights.py`` convention in ``engine/ml/CLAUDE.md``):
it only declares the SA3 key-remapping rule sets and delegates loading,
remapping, and protobuf serialization to the core. It is not a fork of the
extraction logic.

The released SA3 small checkpoint (``stabilityai/stable-audio-3-small-music``)
is a single ``model.safetensors`` holding three top-level groups:

* ``model.model.*``           -- the diffusion transformer (DiT)
* ``pretransform.model.*``    -- the embedded SAME-S autoencoder
* ``conditioner.conditioners.*`` -- the prompt / duration conditioner exports

The standalone SAME-S / SAME-L repositories store the autoencoder with *bare*
keys (no ``pretransform.model.`` prefix).

Usage::

    # DiT weights (what DiffusionTransformer loads):
    python extract_sa3_weights.py model.safetensors out_dir --target dit

    # Embedded autoencoder (strip the pretransform.model. prefix):
    python extract_sa3_weights.py model.safetensors out_dir --target ae

    # Standalone SAME-S/SAME-L repo (bare keys):
    python extract_sa3_weights.py same.safetensors out_dir --target ae --ae-mode standalone

    # Conditioner tensors (the learned prompt padding and the duration projection):
    python extract_sa3_weights.py model.safetensors out_dir --target conditioner

    # The medium checkpoint (stabilityai/stable-audio-3-medium, embedding SAME-L)
    # uses the same names; --variant medium also checks every published shape:
    python extract_sa3_weights.py model.safetensors out_dir --target dit --variant medium
    python extract_sa3_weights.py model.safetensors out_dir --target ae --variant medium
"""

import argparse

import safetensors_extractor as core


# ---------------------------------------------------------------------------
# DiT remap
# ---------------------------------------------------------------------------

# The released DiT keys already match what DiffusionTransformer.java reads
# verbatim (model.model.to_cond_embed/to_global_embed/to_timestep_embed,
# preprocess_conv, postprocess_conv, transformer.*). So the DiT remap is simply:
# keep the model.model.* namespace and pass it through, dropping the embedded
# autoencoder (pretransform.*) and the conditioner exports.
DIT_PREFIX = "model.model."


def sa3_dit_rules():
    """Rule list mapping a released SA3 checkpoint to the DiT StateDictionary.

    The adaLN, memory-token and local-add conditioning keys are read by
    ``DiffusionTransformer`` under exactly their released names, so they ride
    through ``select_prefix`` untouched:

    * ``model.model.transformer.global_cond_embedder.{0,2}.{weight,bias}``
    * ``model.model.transformer.layers.N.to_scale_shift_gate``  (bare 6*dim parameter)
    * ``model.model.transformer.memory_tokens``
    * ``model.model.transformer.layers.N.to_local_embed.{0,2}.{weight,bias}``

    The released DiTs use deterministic (``expo``) timestep features, so no
    ``timestep_features.weight`` key exists or is expected.
    """
    return [
        core.select_prefix(DIT_PREFIX),
    ]


# Representative released input keys the DiT config consumes. The real-key
# validation test asserts every one of these is present in the released
# checkpoint header, catching drift between this config and Stability's layout.
# Per-layer keys are sampled at layer 0 (all 20 layers share the structure).
SA3_DIT_EXPECTED_KEYS = frozenset([
    "model.model.to_cond_embed.0.weight",
    "model.model.to_cond_embed.2.weight",
    "model.model.to_global_embed.0.weight",
    "model.model.to_global_embed.2.weight",
    "model.model.to_timestep_embed.0.weight",
    "model.model.to_timestep_embed.0.bias",
    "model.model.to_timestep_embed.2.weight",
    "model.model.to_timestep_embed.2.bias",
    "model.model.preprocess_conv.weight",
    "model.model.postprocess_conv.weight",
    "model.model.transformer.project_in.weight",
    "model.model.transformer.project_out.weight",
    "model.model.transformer.rotary_pos_emb.inv_freq",
    "model.model.transformer.memory_tokens",
    "model.model.transformer.global_cond_embedder.0.weight",
    "model.model.transformer.global_cond_embedder.0.bias",
    "model.model.transformer.global_cond_embedder.2.weight",
    "model.model.transformer.global_cond_embedder.2.bias",
    "model.model.transformer.layers.0.pre_norm.gamma",
    "model.model.transformer.layers.0.self_attn.to_qkv.weight",
    "model.model.transformer.layers.0.self_attn.to_out.weight",
    "model.model.transformer.layers.0.cross_attn.to_q.weight",
    "model.model.transformer.layers.0.cross_attn.to_kv.weight",
    "model.model.transformer.layers.0.ff.ff.0.proj.weight",
    "model.model.transformer.layers.0.ff.ff.2.weight",
    "model.model.transformer.layers.0.to_scale_shift_gate",
    "model.model.transformer.layers.0.to_local_embed.0.weight",
    "model.model.transformer.layers.0.to_local_embed.0.bias",
    "model.model.transformer.layers.0.to_local_embed.2.weight",
    "model.model.transformer.layers.0.to_local_embed.2.bias",
])


# ---------------------------------------------------------------------------
# Autoencoder (SAME) remap
# ---------------------------------------------------------------------------

AE_EMBEDDED_PREFIX = "pretransform.model."


def sa3_ae_rules(mode="embedded", with_weight_norm=True):
    """Rule list mapping a SAME autoencoder to bare StateDictionary keys.

    ``mode="embedded"`` strips the ``pretransform.model.`` prefix used when the
    autoencoder is bundled inside a DiT checkpoint. ``mode="standalone"`` is for
    the dedicated SAME-S / SAME-L repos whose keys are already bare.

    The SAME resampling blocks carry a handful of weight-norm ``mapping`` convs
    (``...mapping.weight_g`` / ``...mapping.weight_v``); when ``with_weight_norm``
    is set the rule list folds them into a single ``...mapping.weight`` (via
    :func:`core.fold_weight_norm`) so the consumer loads a plain convolution
    weight (the pre-folding the C2 plan calls for). The parameter is named
    ``with_weight_norm`` rather than ``fold_weight_norm`` so it does not shadow
    the ``core.fold_weight_norm`` function it invokes.
    """
    rules = []
    if mode == "embedded":
        rules.append(core.select_prefix(AE_EMBEDDED_PREFIX))
        rules.append(core.strip_prefix(AE_EMBEDDED_PREFIX))
    elif mode == "standalone":
        # Bare keys; nothing to strip. (No select: the standalone repo is
        # autoencoder-only, so every key belongs to the AE.)
        pass
    else:
        raise ValueError("Unknown ae mode: %r (expected 'embedded' or 'standalone')" % mode)

    if with_weight_norm:
        rules.append(core.fold_weight_norm())
    return rules


# Representative released input keys (as they appear in the embedded checkpoint,
# i.e. before the pretransform.model. prefix is stripped) the AE config consumes.
SA3_AE_EXPECTED_KEYS = frozenset([
    "pretransform.model.bottleneck.scaling_factor",
    "pretransform.model.bottleneck.bias",
    "pretransform.model.bottleneck.running_std",
    # Encoder resampling stage 0: learned new_tokens + weight-norm mapping conv
    # + the differential-attention transformer sub-blocks.
    "pretransform.model.encoder.layers.0.new_tokens",
    "pretransform.model.encoder.layers.0.mapping.weight_g",
    "pretransform.model.encoder.layers.0.mapping.weight_v",
    "pretransform.model.encoder.layers.0.transformers.0.self_attn.to_qkv.weight",
    # Decoder: the leading Linear (layers.1) and a resampling stage (layers.3).
    "pretransform.model.decoder.layers.1.weight",
    "pretransform.model.decoder.layers.3.new_tokens",
    "pretransform.model.decoder.layers.3.mapping.weight_g",
])


# ---------------------------------------------------------------------------
# Conditioner remap
# ---------------------------------------------------------------------------

CONDITIONER_PREFIX = "conditioner.conditioners."


def sa3_conditioner_rules():
    """Rule list keeping the conditioner tensors of a released SA3 checkpoint.

    The T5Gemma prompt encoder itself is not part of the checkpoint (see
    ``extract_t5gemma_weights.py``); what the checkpoint holds is the learned
    embedding substituted at padded prompt positions and the linear projection
    of the duration's Fourier features. ``StableAudio3`` reads them under their
    released names, so they ride through ``select_prefix`` untouched.
    """
    return [
        core.select_prefix(CONDITIONER_PREFIX),
    ]


# Every conditioner key the released small checkpoint carries; the real-key
# validation test asserts each is present.
SA3_CONDITIONER_EXPECTED_KEYS = frozenset([
    "conditioner.conditioners.prompt.padding_embedding",
    "conditioner.conditioners.seconds_total.embedder.embedding.1.weight",
    "conditioner.conditioners.seconds_total.embedder.embedding.1.bias",
])


# ---------------------------------------------------------------------------
# Medium checkpoint (stabilityai/stable-audio-3-medium): DiT + embedded SAME-L
# ---------------------------------------------------------------------------
#
# The medium checkpoint uses the same three top-level groups and the same key
# names as the small one, so the rule lists above extract it unchanged. What
# differs is the shapes, and with --variant medium every published tensor is
# checked against the shapes below before anything is written, so a layout that
# drifts from the published one fails the extraction instead of the Java load.
#
# Every size comes from the published reference ports of the medium model:
# dit_mlx_medium.py (EMBED_DIM 1536, DEPTH 24, 24 heads of 64, IO_CHANNELS 256,
# COND_TOKEN_DIM 768, GLOBAL_COND_DIM 768, LOCAL_ADD_COND_DIM 257, 64 memory
# tokens, FF_INNER 6144, TIMESTEP_FEAT_DIM 256, ROPE_DIMS 32, 5*E self-attention
# and 2*E / 3*E cross-attention projections) and same_l_encoder.py /
# same_l_decoder.py (DIM 1536, 24 heads of 64, 12 blocks, FF_INNER 4608, 512
# patch channels, 256 latent channels).

MEDIUM_DIT = {
    "io": 256, "dim": 1536, "depth": 24, "dim_head": 64, "cond": 768,
    "global": 768, "local": 257, "memory": 64, "timestep": 256, "ff_inner": 6144,
}

SAME_L = {
    "dim": 1536, "depth": 12, "dim_head": 64, "ff_inner": 4608,
    "patch_channels": 512, "latent": 256,
}


def medium_dit_shapes():
    """Every tensor the medium DiT consumes, under its published name, with its shape."""
    c = MEDIUM_DIT
    e, rope = c["dim"], c["dim_head"] // 4
    root, t = "model.model.", "model.model.transformer."
    shapes = {
        root + "to_timestep_embed.0.weight": (e, c["timestep"]),
        root + "to_timestep_embed.0.bias": (e,),
        root + "to_timestep_embed.2.weight": (e, e),
        root + "to_timestep_embed.2.bias": (e,),
        root + "to_cond_embed.0.weight": (e, c["cond"]),
        root + "to_cond_embed.2.weight": (e, e),
        root + "to_global_embed.0.weight": (e, c["global"]),
        root + "to_global_embed.2.weight": (e, e),
        root + "preprocess_conv.weight": (c["io"], c["io"], 1),
        root + "postprocess_conv.weight": (c["io"], c["io"], 1),
        t + "project_in.weight": (e, c["io"]),
        t + "project_out.weight": (c["io"], e),
        t + "memory_tokens": (c["memory"], e),
        t + "rotary_pos_emb.inv_freq": (rope,),
        t + "global_cond_embedder.0.weight": (e, e),
        t + "global_cond_embedder.0.bias": (e,),
        t + "global_cond_embedder.2.weight": (6 * e, e),
        t + "global_cond_embedder.2.bias": (6 * e,),
    }
    for i in range(c["depth"]):
        layer = "%slayers.%d." % (t, i)
        shapes.update({
            layer + "pre_norm.gamma": (e,),
            layer + "self_attn.to_qkv.weight": (5 * e, e),
            layer + "self_attn.to_out.weight": (e, e),
            layer + "cross_attend_norm.gamma": (e,),
            layer + "cross_attn.to_q.weight": (2 * e, e),
            layer + "cross_attn.to_kv.weight": (3 * e, e),
            layer + "cross_attn.to_out.weight": (e, e),
            layer + "ff_norm.gamma": (e,),
            layer + "ff.ff.0.proj.weight": (2 * c["ff_inner"], e),
            layer + "ff.ff.0.proj.bias": (2 * c["ff_inner"],),
            layer + "ff.ff.2.weight": (e, c["ff_inner"]),
            layer + "ff.ff.2.bias": (e,),
            layer + "to_scale_shift_gate": (6 * e,),
            layer + "to_local_embed.0.weight": (e, c["local"]),
            layer + "to_local_embed.0.bias": (e,),
            layer + "to_local_embed.2.weight": (e, e),
            layer + "to_local_embed.2.bias": (e,),
        })
        for attn in ("self_attn.", "cross_attn."):
            for norm in ("q_norm", "k_norm"):
                shapes[layer + attn + norm + ".gamma"] = (c["dim_head"],)
    return shapes


def same_l_shapes(prefix=AE_EMBEDDED_PREFIX):
    """Every tensor SAME-L consumes, under its published name, with its shape.

    The resampling ``mapping`` convolutions are weight-normalized in the
    checkpoint (``weight_g`` / ``weight_v``), as in SAME-S.
    """
    c = SAME_L
    d, h = c["dim"], c["dim_head"]
    shapes = {
        prefix + "bottleneck.scaling_factor": (1, c["latent"], 1),
        prefix + "bottleneck.bias": (1, c["latent"], 1),
        prefix + "bottleneck.running_std": (1,),
        prefix + "encoder.layers.2.weight": (c["latent"], d),
        prefix + "encoder.layers.2.bias": (c["latent"],),
        prefix + "decoder.layers.1.weight": (d, c["latent"]),
        prefix + "decoder.layers.1.bias": (d,),
    }
    stages = (("encoder.layers.0", d, c["patch_channels"]),
              ("decoder.layers.3", c["patch_channels"], d))
    for stage, out_channels, in_channels in stages:
        block = prefix + stage
        shapes[block + ".mapping.weight_v"] = (out_channels, in_channels, 1)
        shapes[block + ".mapping.weight_g"] = (out_channels, 1, 1)
        shapes[block + ".mapping.bias"] = (out_channels,)
        shapes[block + ".new_tokens"] = (1, 1, d)
        for i in range(c["depth"]):
            layer = "%s.transformers.%d." % (block, i)
            for norm, size in (("pre_norm", d), ("ff_norm", d),
                               ("self_attn.q_norm", h), ("self_attn.k_norm", h)):
                shapes[layer + norm + ".alpha"] = (1,)
                shapes[layer + norm + ".gamma"] = (size,)
                shapes[layer + norm + ".beta"] = (size,)
            shapes.update({
                layer + "self_attn.to_qkv.weight": (5 * d, d),
                layer + "self_attn.to_out.weight": (d, d),
                layer + "rope.inv_freq": (h // 4,),
                layer + "ff.ff.0.proj.weight": (2 * c["ff_inner"], d),
                layer + "ff.ff.0.proj.bias": (2 * c["ff_inner"],),
                layer + "ff.ff.2.weight": (d, c["ff_inner"]),
                layer + "ff.ff.2.bias": (d,),
            })
    return shapes


def medium_shapes(target, ae_mode="embedded"):
    """The published shapes a medium extraction of ``target`` checks, or ``None``."""
    if target == "dit":
        return medium_dit_shapes()
    if target == "ae":
        return same_l_shapes(AE_EMBEDDED_PREFIX if ae_mode == "embedded" else "")
    return None


def rules_for(target, ae_mode="embedded", variant="small"):
    """Return the remap rule list for a CLI target ('dit', 'ae' or 'conditioner').

    ``variant="medium"`` prepends a check of every published medium tensor shape
    (:func:`medium_shapes`); the medium conditioner is the small one, so it has
    no extra check.
    """
    if target == "dit":
        rules = sa3_dit_rules()
    elif target == "ae":
        rules = sa3_ae_rules(mode=ae_mode)
    elif target == "conditioner":
        rules = sa3_conditioner_rules()
    else:
        raise ValueError("Unknown target: %r (expected 'dit', 'ae' or 'conditioner')" % target)

    if variant == "medium":
        expected = medium_shapes(target, ae_mode)
        if expected is not None:
            rules = [core.check_shapes(expected)] + rules
    elif variant != "small":
        raise ValueError("Unknown variant: %r (expected 'small' or 'medium')" % variant)
    return rules


def main():
    parser = argparse.ArgumentParser(
        description="Extract Stable Audio 3 weights from .safetensors to StateDictionary protobuf")
    parser.add_argument("safetensors_path", help="Path to the .safetensors checkpoint")
    parser.add_argument("output_dir", help="Output directory for StateDictionary shards")
    parser.add_argument("--target", choices=["dit", "ae", "conditioner"], default="dit",
                        help="Which sub-model to extract (default: dit)")
    parser.add_argument("--ae-mode", choices=["embedded", "standalone"], default="embedded",
                        help="Autoencoder key layout (default: embedded)")
    parser.add_argument("--variant", choices=["small", "medium"], default="small",
                        help="Released model the checkpoint holds; medium checks every "
                             "published DiT / SAME-L shape before writing (default: small)")
    parser.add_argument("--shard-prefix", default=None,
                        help="Override the protobuf shard file prefix")
    args = parser.parse_args()

    shard_prefix = args.shard_prefix or args.target
    rules = rules_for(args.target, ae_mode=args.ae_mode, variant=args.variant)
    core.extract(args.safetensors_path, args.output_dir, rules, shard_prefix=shard_prefix)
    print("\nDone!")


if __name__ == "__main__":
    main()
