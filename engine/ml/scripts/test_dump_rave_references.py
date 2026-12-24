#!/usr/bin/env python3
"""Unit tests for ``dump_rave_references.py`` (synthetic; no torch, no weights)."""

import os
import sys

import numpy as np
import pytest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import dump_rave_references as rave


def test_the_weights_of_the_stages_are_selected():
    used = {"pqmf.hk": (16, 512), "encoder.net.1.running_mean": (64,), "encoder.net.14.weight": (256, 512, 5),
            "decoder.net.0.weight_g": (1024, 1, 1), "decoder.synth.branches.2.net.4.bias": (80,)}
    unused = {"latent_pca": (128, 128), "pqmf.h": (512,), "encoder.net.1.num_batches_tracked": (),
              "discriminator.encoder.net.0.weight": (16, 1, 15)}
    state = {key: np.zeros(shape, dtype=np.float32) for key, shape in {**used, **unused}.items()}
    selected = rave.core.remap(state, rave.RULES)
    assert {key: value.shape for key, value in selected.items()} == used


def test_parametrized_and_combined_normalization_are_accepted():
    state = {
        "decoder.net.0.parametrizations.weight.original0": np.full((1024, 1, 1), 2.0, dtype=np.float32),
        "decoder.net.0.parametrizations.weight.original1": np.full((1024, 128, 7), 3.0, dtype=np.float32),
        "decoder.synth.branches.0.weight": np.full((16, 64, 7), 4.0, dtype=np.float32),
    }
    selected = rave.core.remap(state, rave.RULES)
    assert set(selected) == {"decoder.net.0.weight_g", "decoder.net.0.weight_v",
                             "decoder.synth.branches.0.weight"}
    assert selected["decoder.net.0.weight_g"].shape == (1024, 1, 1)
    assert np.all(selected["decoder.net.0.weight_v"] == 3.0)
    assert selected["decoder.synth.branches.0.weight"].shape == (16, 64, 7)


def test_excitation_joins_the_frames_of_each_band():
    drawn = np.zeros((1, 16, 16, 64), dtype=np.float32)
    drawn[0, 1, 3, 5] = 1.0
    excitation = rave.excitation_from_uniform(drawn, (1, 16, 1024))
    assert excitation.shape == (1, 16, 1024)
    assert excitation[0, 3, 64 + 5] == 1.0
    assert np.count_nonzero(excitation == -1.0) == excitation.size - 1
    with pytest.raises(ValueError):
        rave.excitation_from_uniform(drawn[:, :8], (1, 16, 1024))
