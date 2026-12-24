#!/usr/bin/env python3
"""
Write the weights and the reference activations that ``RaveAutoEncoderParityTest`` compares
``org.almostrealism.ml.audio.RaveAutoEncoder`` with.

It runs on a host that has a published RAVE checkpoint and the reference implementation installed;
nothing of either is part of this repository. The reference model encodes a seeded signal of eight
latent frames and decodes the mean of the result. Written are the model's weights, under the names
the checkpoint gives them, and:

``audio``                       the input, ``[1, 1, 16384]``
``encoder.0`` ... ``encoder.6``  the output of every stage of the encoder, the last being the latent
``latent``                      the latent, ``[1, 128, 8]``
``excitation``                  the white noise the noise branch drew, ``[1, 16, 1024]``
``decoder.0`` ... ``decoder.6``  the output of every stage of the decoder, the last being the audio
``output``                      the decoded audio, ``[1, 1, 16384]``

The layout of the checkpoint is not checked here. ``RaveConfig.weightShapes()`` states the name and
shape of every weight, and ``RaveAutoEncoder`` rejects weights that differ from it.

Usage, with the reference implementation importable as ``rave``::

    python dump_rave_references.py --checkpoint /path/to/model.ckpt

``--list-only`` prints the name and shape of every weight and writes nothing. ``--weights-out`` and
``--references-out`` default to git-ignored directories under ``engine/ml/target`` where the test
looks for them. Do not write either to a tracked path: the weights have a licence of their own and
must not be committed.
"""

import argparse
import os
import re
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import safetensors_extractor as core

SAMPLES = 16384

TARGET = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "target", "test-classes"))

# The weights of the encoder, the decoder and the filter bank, with the pair of tensors newer PyTorch
# versions write for a weight normalization under the names of the older ones.
RULES = [
    core.select(re.compile(r"^(encoder\.|decoder\.|pqmf\.hk$)")),
    core.drop(re.compile(r"\.num_batches_tracked$")),
    core.rename_regex(r"\.parametrizations\.weight\.original0$", ".weight_g"),
    core.rename_regex(r"\.parametrizations\.weight\.original1$", ".weight_v"),
]


def excitation_from_uniform(drawn, shape):
    """Turn the noise branch's uniform draw into the excitation, ``shape = (batch, bands, samples)``.

    The reference draws in ``[0, 1)``, one frame at a time, as ``[batch, frames, bands, taps]``, and
    scales the draw to ``[-1, 1)``.
    """
    batch, bands, samples = shape
    if drawn.ndim != 4 or drawn.shape[0] != batch or drawn.shape[2] != bands \
            or drawn.shape[1] * drawn.shape[3] != samples:
        raise ValueError("The noise drawn has shape %s, not [%d, frames, %d, taps] with %d samples "
                         "per band" % (drawn.shape, batch, bands, samples))
    return (2.0 * drawn - 1.0).transpose(0, 2, 1, 3).reshape(shape)


def reference_stages(model, seed):
    """Run the reference model on a seeded signal and return the activations to compare."""
    import torch

    captured = {}

    def capture(module, name):
        def hook(_module, _inputs, output):
            captured[name] = output
        return module.register_forward_hook(hook)

    # The encoder is a convolution, three layers for each stage, an activation and a convolution
    stages = len(model.encoder.net) // 3 - 1
    ends = {("encoder", 0): 0, ("encoder", stages + 1): 3 * stages + 2, ("decoder", 0): 0}
    for i in range(stages):
        ends[("encoder", i + 1)] = 3 * i + 3
        ends[("decoder", i + 1)] = 2 * i + 2
    hooks = [capture(getattr(model, half).net[index], "%s.%d" % (half, stage))
             for (half, stage), index in ends.items()]

    draws = []
    uniform = torch.rand_like

    def recording(*args, **kwargs):
        drawn = uniform(*args, **kwargs)
        draws.append(drawn)
        return drawn

    generator = torch.Generator().manual_seed(seed)
    audio = 0.5 * torch.rand(1, 1, SAMPLES, generator=generator) - 0.25
    torch.manual_seed(seed)

    try:
        with torch.no_grad():
            model.encoder(model.pqmf(audio))
            latent = captured["encoder.%d" % (stages + 1)].chunk(2, dim=1)[0]
            torch.rand_like = recording
            subbands = model.decoder(latent)
            torch.rand_like = uniform
            output = model.pqmf.inverse(subbands)
    finally:
        torch.rand_like = uniform
        for hook in hooks:
            hook.remove()

    if len(draws) != 1:
        raise RuntimeError("Expected the decoder to draw noise once with torch.rand_like, not %d times; "
                           "without its excitation the output cannot be compared" % len(draws))

    result = {name: value.cpu().float().numpy() for name, value in captured.items()}
    result["audio"] = audio.numpy()
    result["latent"] = result["encoder.%d" % (stages + 2)] = latent.cpu().float().numpy()
    result["excitation"] = excitation_from_uniform(draws[0].cpu().float().numpy(), tuple(subbands.shape))
    result["decoder.%d" % (stages + 1)] = subbands.cpu().float().numpy()
    result["output"] = result["decoder.%d" % (stages + 2)] = output.cpu().float().numpy()
    return result


def main():
    """Write the weights of a checkpoint and the reference activations."""
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--checkpoint", required=True, help="training checkpoint of the published model")
    parser.add_argument("--seed", type=int, default=1234)
    parser.add_argument("--list-only", action="store_true", help="only print names and shapes")
    parser.add_argument("--weights-out", default=os.path.join(TARGET, "rave-weights"))
    parser.add_argument("--references-out", default=os.path.join(TARGET, "rave-references"))
    args = parser.parse_args()

    from rave import RAVE
    model = RAVE.load_from_checkpoint(args.checkpoint, map_location="cpu", strict=False).eval()
    weights = core.remap({key: value.cpu().float().numpy()
                          for key, value in model.state_dict().items()}, RULES)
    if args.list_only:
        for name in sorted(weights):
            print("%s %s" % (name, weights[name].shape))
        return

    stages = reference_stages(model, args.seed)
    core.write_state_dictionary(weights, args.weights_out)
    core.dump_reference_activations(stages, args.references_out)
    print("Wrote weights to %s and references to %s" % (args.weights_out, args.references_out))
    for name in sorted(stages):
        print("  %-12s %s" % (name, stages[name].shape))


if __name__ == "__main__":
    main()
