#!/usr/bin/env python3
"""
Offline checks of the medium (DiT + SAME-L) checkpoint manifest in
``extract_sa3_weights.py``.

The manifest lists every tensor the Java model consumes under its published
name and shape. These tests need no checkpoint: they build a synthetic state
dictionary with exactly those names and shapes (zero-stride broadcast arrays,
so the 1.4B-parameter manifest costs no memory) and check that

* the manifest's parameter counts agree with the published figures,
* ``--variant medium`` accepts the published layout and rejects a drifted one,
* the remap turns the published names into the names the Java model reads.

``test_sa3_real_keys.py`` checks the same manifest against the released
checkpoint header when a Hugging Face token is available.
"""

import os
import sys

import numpy as np
import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import safetensors_extractor as core
import extract_sa3_weights as sa3


def _synthetic(shapes):
    """A state dictionary holding a zero-filled, zero-stride array per key."""
    return {key: np.broadcast_to(np.float32(0.0), shape) for key, shape in shapes.items()}


def _count(shapes, exclude=()):
    return sum(int(np.prod(shape)) for key, shape in shapes.items()
               if not any(part in key for part in exclude))


def test_medium_dit_parameter_count_matches_the_model_card():
    """The published model table gives the medium DiT 1.4B parameters.

    The manifest holds 1,453,170,176, so the table's figure is truncated rather
    than rounded; the bound admits either reading of it.
    """
    count = _count(sa3.medium_dit_shapes(), exclude=("inv_freq",))
    assert 1.35e9 <= count < 1.5e9, count


def test_same_l_decoder_parameter_count_matches_the_reference_port():
    """same_l_decoder.py states 426M parameters for the SAME-L decoder.

    That port counts the leading Linear, the learned token, the twelve blocks
    and the output mapping; the rotary frequencies are a buffer and the
    bottleneck's running std is applied outside it.
    """
    shapes = {k: v for k, v in sa3.same_l_shapes().items() if ".decoder." in k}
    shapes = {k: v for k, v in shapes.items() if not k.endswith(".weight_g")}
    count = _count(shapes, exclude=("inv_freq",))
    assert 425.5e6 <= count < 426.5e6, count


def test_medium_attention_widths_follow_the_published_port():
    """Differential attention widens to_qkv to 5E and the cross projections to 2E / 3E."""
    shapes = sa3.medium_dit_shapes()
    layer = "model.model.transformer.layers.23."
    assert shapes[layer + "self_attn.to_qkv.weight"] == (7680, 1536)
    assert shapes[layer + "cross_attn.to_q.weight"] == (3072, 1536)
    assert shapes[layer + "cross_attn.to_kv.weight"] == (4608, 1536)
    assert "model.model.transformer.layers.24.pre_norm.gamma" not in shapes


def test_medium_variant_accepts_the_published_layout():
    state = _synthetic(sa3.medium_dit_shapes())
    state["conditioner.conditioners.prompt.padding_embedding"] = np.zeros((768,), np.float32)
    mapped = core.remap(state, sa3.rules_for("dit", variant="medium"))
    assert set(mapped) == set(sa3.medium_dit_shapes())


def test_medium_variant_rejects_a_drifted_layout():
    state = _synthetic(sa3.medium_dit_shapes())
    state["model.model.transformer.layers.0.self_attn.to_qkv.weight"] = \
        np.broadcast_to(np.float32(0.0), (3 * 1536, 1536))
    with pytest.raises(ValueError, match="to_qkv"):
        core.remap(state, sa3.rules_for("dit", variant="medium"))


def test_medium_variant_rejects_a_missing_tensor():
    shapes = sa3.medium_dit_shapes()
    del shapes["model.model.transformer.layers.5.cross_attn.k_norm.gamma"]
    with pytest.raises(ValueError, match="k_norm"):
        core.remap(_synthetic(shapes), sa3.rules_for("dit", variant="medium"))


def test_same_l_remaps_to_the_names_the_autoencoder_reads():
    """The embedded SAME-L names lose their prefix and the mapping convs are folded."""
    mapped = core.remap(_synthetic(sa3.same_l_shapes()), sa3.rules_for("ae", variant="medium"))
    assert mapped["encoder.layers.0.mapping.weight"].shape == (1536, 512, 1)
    assert mapped["decoder.layers.3.mapping.weight"].shape == (512, 1536, 1)
    assert mapped["decoder.layers.3.transformers.11.self_attn.to_qkv.weight"].shape == (7680, 1536)
    assert mapped["decoder.layers.3.transformers.0.ff.ff.2.weight"].shape == (1536, 4608)
    assert mapped["decoder.layers.1.weight"].shape == (1536, 256)
    assert not any(k.startswith(sa3.AE_EMBEDDED_PREFIX) for k in mapped)
    assert not any(k.endswith((".weight_g", ".weight_v")) for k in mapped)


def test_standalone_same_l_uses_bare_names():
    mapped = core.remap(_synthetic(sa3.same_l_shapes(prefix="")),
                        sa3.rules_for("ae", ae_mode="standalone", variant="medium"))
    assert "encoder.layers.0.new_tokens" in mapped


def test_unknown_variant_is_rejected():
    with pytest.raises(ValueError, match="variant"):
        sa3.rules_for("dit", variant="large")


if __name__ == "__main__":
    sys.exit(pytest.main([__file__, "-v"]))
