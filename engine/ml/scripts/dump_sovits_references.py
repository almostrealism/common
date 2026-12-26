#!/usr/bin/env python3
"""
Write the reference fixture for ``SoVitsParityTest``: the so-vits-svc 4.1
synthesizer at its published default configuration, with *seeded random
weights*, run on *synthetic* inputs, with every random tensor its inference
draws recorded so the Java synthesizer can be fed exactly the same noise.

No pretrained checkpoint, speech encoder, vocoder or voice model is used or
needed: the fixture tests that the Java implementation computes the same
function as the reference code, which random weights establish as well as
trained ones. The inputs are a random content-feature matrix (standing in for
speech-encoder features) and a synthetic pitch contour; no recording of any
person's voice is involved.

The reference code is the published so-vits-svc repository (branch
``4.1-Stable``), licensed AGPL-3.0. This script imports it from a local clone
given on the command line; nothing from it is copied into this repository.

Prerequisites (on the host that produces the fixture)::

    git clone -b 4.1-Stable https://github.com/svc-develop-team/so-vits-svc
    pip install -r so-vits-svc/requirements.txt   # torch, numpy, librosa, ...
    pip install protobuf
    ./generate_protobuf_python.sh                 # collections_pb2 for the writer

Usage::

    python dump_sovits_references.py --sovits-src /path/to/so-vits-svc \\
        [--frames 16] [--seed 1234] [--out DIR]

``--out`` defaults to the git-ignored ``engine/ml/target/test-classes/sovits-references``,
which ``SoVitsParityTest`` searches; otherwise point ``AR_SOVITS_REFERENCES`` at
it. The fixture is regenerable and holds roughly 45 million random parameters
(a few hundred MB): never write it into a tracked path or commit it.

Layout written::

    OUT/weights/      the reference model's state dictionary, published names
    OUT/references/   content, f0, uv, speaker (inputs);
                      prior_noise, initial_phase, excitation_noise (recorded noise);
                      prior_stats, flow_output, source, output (stage outputs)
"""

import argparse
import json
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import safetensors_extractor as core

DEFAULT_OUT = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)),
    "..", "target", "test-classes", "sovits-references"))

# Scale of the seeded normal weights: large enough that every stage contributes
# to the output, small enough that the decoder does not saturate everywhere.
WEIGHT_STD = 0.1


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--sovits-src", required=True,
                        help="local clone of so-vits-svc at branch 4.1-Stable")
    parser.add_argument("--frames", type=int, default=16, help="content frames (hop 512)")
    parser.add_argument("--seed", type=int, default=1234, help="seed of weights and inputs")
    parser.add_argument("--out", default=DEFAULT_OUT, help="fixture directory")
    return parser.parse_args()


def load_model(src, seed):
    """Builds the synthesizer from the published template with seeded random weights."""
    import torch

    sys.path.insert(0, src)
    os.chdir(src)
    import models  # the reference code, from the clone

    with open(os.path.join(src, "configs_template", "config_template.json")) as f:
        config = json.load(f)

    model_args = dict(config["model"])
    model = models.SynthesizerTrn(
        config["data"]["filter_length"] // 2 + 1,
        config["train"]["segment_size"] // config["data"]["hop_length"],
        **model_args)
    model.eval()

    generator = torch.Generator().manual_seed(seed)
    with torch.no_grad():
        for _, parameter in sorted(model.named_parameters()):
            parameter.copy_(torch.randn(parameter.shape, generator=generator) * WEIGHT_STD)
    return model, config


class NoiseRecorder:
    """Wraps torch.randn_like and torch.rand, keeping every tensor they return."""

    def __init__(self, torch):
        self.torch = torch
        self.normal = []
        self.uniform = []
        self.original_randn_like = torch.randn_like
        self.original_rand = torch.rand

    def __enter__(self):
        def randn_like(*args, **kwargs):
            value = self.original_randn_like(*args, **kwargs)
            self.normal.append(value.detach().clone())
            return value

        def rand(*args, **kwargs):
            value = self.original_rand(*args, **kwargs)
            self.uniform.append(value.detach().clone())
            return value

        self.torch.randn_like = randn_like
        self.torch.rand = rand
        return self

    def __exit__(self, *exc):
        self.torch.randn_like = self.original_randn_like
        self.torch.rand = self.original_rand


def synthetic_pitch(frames):
    """A rising contour around 220 Hz with vibrato and two unvoiced frames."""
    t = np.arange(frames, dtype=np.float32)
    f0 = 220.0 * (1.0 + 0.2 * t / frames) * (1.0 + 0.02 * np.sin(2 * np.pi * t / 5.0))
    f0[frames // 4] = 0.0
    f0[3 * frames // 4] = 0.0
    return f0.astype(np.float32)


def main():
    args = parse_args()
    import torch

    model, config = load_model(os.path.abspath(args.sovits_src), args.seed)
    model_args = config["model"]
    hop = config["data"]["hop_length"]
    speakers = model_args["n_speakers"]
    frames = args.frames

    rng = np.random.default_rng(args.seed)
    content = rng.standard_normal((1, model_args["ssl_dim"], frames)).astype(np.float32)
    f0 = synthetic_pitch(frames)[None, :]
    uv = (f0 > 0).astype(np.float32)
    speaker_id = 0
    speaker = np.zeros((1, speakers), dtype=np.float32)
    speaker[0, speaker_id] = 1.0

    captured = {}

    def keep(name, index=None):
        def hook(module, inputs, output):
            captured[name] = output if index is None else output[index]
        return hook

    hooks = [
        model.enc_p.register_forward_hook(
            lambda m, i, o: captured.update(prior_stats=torch.cat([o[1], o[2]], dim=1))),
        model.flow.register_forward_hook(keep("flow_output")),
        model.dec.m_source.register_forward_hook(keep("source", 0)),
    ]

    with torch.no_grad(), NoiseRecorder(torch) as noise:
        output, _ = model.infer(torch.from_numpy(content), torch.from_numpy(f0),
                                torch.from_numpy(uv), g=torch.LongTensor([speaker_id]))

    for hook in hooks:
        hook.remove()

    samples = frames * hop
    harmonics = model.dec.m_source.l_sin_gen.dim
    prior_noise = [n for n in noise.normal if tuple(n.shape) == (1, model_args["inter_channels"], frames)]
    excitation = [n for n in noise.normal if tuple(n.shape) == (1, samples, harmonics)]
    phases = [u for u in noise.uniform if tuple(u.shape) == (1, harmonics)]
    if len(prior_noise) != 1 or len(excitation) != 1 or len(phases) != 1:
        raise RuntimeError("expected one prior noise, one excitation noise and one phase draw; got "
                           f"{len(prior_noise)}, {len(excitation)}, {len(phases)}")

    initial_phase = phases[0].clone()
    initial_phase[:, 0] = 0  # the reference zeroes the fundamental's initial phase after drawing

    stages = {
        "content": content,
        "f0": f0,
        "uv": uv,
        "speaker": speaker,
        "prior_noise": prior_noise[0].numpy(),
        "initial_phase": initial_phase.numpy(),
        "excitation_noise": excitation[0].transpose(1, 2).contiguous().numpy(),
        "prior_stats": captured["prior_stats"].numpy(),
        "flow_output": captured["flow_output"].numpy(),
        "source": captured["source"].transpose(1, 2).contiguous().numpy(),
        "output": output.numpy(),
    }

    weights = {key: value.detach().cpu().numpy().astype(np.float32)
               for key, value in model.state_dict().items()}
    core.write_state_dictionary(weights, os.path.join(args.out, "weights"))
    core.dump_reference_activations(stages, os.path.join(args.out, "references"))
    for name, value in stages.items():
        print(f"{name}: {tuple(value.shape)}")
    print(f"fixture written to {args.out}")


if __name__ == "__main__":
    main()
