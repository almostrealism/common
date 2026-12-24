#!/usr/bin/env python3
"""
Write the fixture of the RAVE parity test (``RaveParityTest``): the weights of a published RAVE
``v1`` model under their published names, and the reference activations of one seeded run of the
reference implementation. See ``engine/ml/docs/rave.md`` for the procedure.

The weights are the checkpoint's ``state_dict`` exactly as the reference names them (the Java side
holds the key mapping, ``RaveConfig.checkpointShapes``). Buffers that hold no parameter are written
too and ignored on the Java side.

The references, written with ``safetensors_extractor.dump_reference_activations``:

    rave_input        [1, 1, samples]       seeded uniform audio in [-0.5, 0.5)
    rave_bands        [1, 16, samples/16]   pqmf(rave_input)
    rave_resynthesis  [1, 1, samples]       pqmf.inverse(rave_bands)
    rave_encoded      [1, 256, frames]      encoder(rave_bands), the raw posterior parameters
    rave_noise        [1, nf, 16, 64]       the uniform noise the noise branch used
    rave_decoded      [1, 1, samples]       pqmf.inverse(decoder(mean of rave_encoded))
    rave_use_noise    [1]                   1 if the decoder added its noise branch, else 0

The model runs without cached (streaming) convolutions, so every stage is the offline computation
the Java implementation reproduces. The decoder's noise branch draws its noise with
``torch.rand_like``; this script replaces that call during the decode so the noise is the seeded
tensor it records as ``rave_noise``.

Prerequisites (a host with the published weights and network access)::

    pip install acids-rave numpy protobuf
    ./generate_protobuf_python.sh          # collections_pb2.py, if not already present

Usage, with a training run (a directory holding ``config.gin`` and a checkpoint)::

    python dump_rave_references.py --run /path/to/run --out /path/to/fixture

A published model is distributed as an exported TorchScript file. Turn it back into a run first
with the reference implementation's own command, then dump from the run::

    rave uncompile --model model.ts --out /path/to/run
    python dump_rave_references.py --run /path/to/run --out /path/to/fixture

``--out`` defaults to ``engine/ml/target/test-classes/rave-v1-references``, which the parity test
searches and which is never committed. Point the test elsewhere with ``-DAR_RAVE_FIXTURE=...`` or
the ``AR_RAVE_FIXTURE`` environment variable. Do not write the fixture into a tracked path.
"""

import argparse
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

DEFAULT_OUT = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)),
    "..", "target", "test-classes", "rave-v1-references"))


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--run", required=True,
                        help="training run or checkpoint loadable by rave.load_rave_checkpoint")
    parser.add_argument("--out", default=DEFAULT_OUT, help="fixture directory")
    parser.add_argument("--seed", type=int, default=1234, help="seed of the input and the noise")
    parser.add_argument("--frames", type=int, default=8,
                        help="latent frames of the input (2048 samples each for v1)")
    return parser.parse_args()


def load_model(run):
    """Loads the run without cached convolutions and checks that it is the v1 architecture."""
    import cached_conv as cc
    import rave

    cc.use_cached_conv(False)
    loaded = rave.load_rave_checkpoint(run)
    model = loaded[0] if isinstance(loaded, tuple) else loaded
    model.eval()

    encoder = type(model.encoder.encoder).__name__
    decoder = type(model.decoder).__name__
    if encoder != "Encoder" or decoder != "Generator":
        raise SystemExit("the run is not the v1 architecture (encoder %s, decoder %s); "
                         "RaveConfig.v1 describes Encoder and Generator" % (encoder, decoder))
    if model.pqmf is None or model.pqmf.n_band != 16:
        raise SystemExit("the run does not use a 16-band multiband decomposition")
    return model


def main():
    args = parse_args()

    import torch
    import safetensors_extractor as core

    torch.manual_seed(args.seed)
    model = load_model(args.run)

    hop = 2048
    samples = args.frames * hop
    generator = torch.Generator().manual_seed(args.seed)
    audio = torch.rand(1, 1, samples, generator=generator) - 0.5

    decoder = model.decoder
    use_noise = bool(decoder.use_noise) and bool(int(decoder.warmed_up))
    recorded = {}

    def seeded_rand_like(tensor, *rest, **kwargs):
        noise = torch.rand(tensor.shape, generator=generator, dtype=tensor.dtype) * 2 - 1
        recorded["rave_noise"] = noise
        return (noise + 1) / 2

    with torch.no_grad():
        bands = model.pqmf(audio)
        resynthesis = model.pqmf.inverse(bands)
        encoded = model.encoder(bands)
        mean = encoded[:, :encoded.shape[1] // 2]

        original = torch.rand_like
        torch.rand_like = seeded_rand_like
        try:
            decoded_bands = decoder(mean)
        finally:
            torch.rand_like = original
        decoded = model.pqmf.inverse(decoded_bands)

    stages = {
        "rave_input": audio.numpy(),
        "rave_bands": bands.numpy(),
        "rave_resynthesis": resynthesis.numpy(),
        "rave_encoded": encoded.numpy(),
        "rave_decoded": decoded.numpy(),
        "rave_use_noise": np.array([1.0 if use_noise else 0.0], dtype=np.float32),
    }
    if use_noise:
        if "rave_noise" not in recorded:
            raise SystemExit("the decoder did not draw noise through torch.rand_like")
        stages["rave_noise"] = recorded["rave_noise"].numpy()

    os.makedirs(args.out, exist_ok=True)
    weights = {key: value.detach().cpu().numpy().astype(np.float32)
               for key, value in model.state_dict().items()
               if value.dtype.is_floating_point}
    core.write_state_dictionary(weights, args.out, shard_prefix="weights")
    core.dump_reference_activations(stages, args.out)

    for name, value in stages.items():
        print("%-18s %s" % (name, tuple(value.shape)))
    print("fixture written to", args.out)


if __name__ == "__main__":
    main()
