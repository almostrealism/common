#!/usr/bin/env python3
"""
Export the published Tango U-Net weights and dump one reference forward pass for
``TangoUNetParityTest``.

Tango is a text-to-audio latent diffusion model. Its denoiser is the widely used
``UNet2DConditionModel`` of the ``diffusers`` library, and its published checkpoints
(``pytorch_model_main.bin`` in each Tango model repository) hold that U-Net's
weights under the ``unet.`` prefix beside the frozen text encoder's. This script:

1. builds ``diffusers.UNet2DConditionModel`` with the published Tango U-Net
   architecture (``TANGO_UNET`` below, or ``--unet-config`` to read it from a
   ``diffusion_model_config.json``);
2. loads the U-Net's tensors from the checkpoint, strictly, so a missing or
   unexpected tensor stops the script instead of producing a silently different
   model;
3. writes the U-Net's own ``state_dict`` (names without the prefix, as
   ``LatentDiffusionUNet`` reads them) as ``StateDictionary`` protobuf shards
   (``--weights-out``);
4. runs the U-Net once on a seeded latent at the middle of the training schedule,
   conditioned on a seeded context whose last tokens are masked out as padding, and
   writes the inputs and the prediction as reference activations
   (``--references-out``).

The context is synthetic: the parity test checks the U-Net alone, so it does not
need the text encoder. The timestep is written as a fraction of the training
schedule, the convention of the Java sampler, which the Java model multiplies back
by the number of training steps.

Prerequisites::

    pip install torch diffusers safetensors numpy protobuf
    ./generate_protobuf_python.sh          # the collections_pb2 bindings
    # one published checkpoint, e.g. from the declare-lab/tango-full-ft-audiocaps
    # model repository: pytorch_model_main.bin

Usage::

    python dump_tango_unet_reference.py --checkpoint /path/to/pytorch_model_main.bin

Then run ``TangoUNetParityTest``; with the default output directories it finds the
dumps without further configuration, otherwise point ``AR_TANGO_UNET_WEIGHTS`` and
``AR_TANGO_UNET_REFERENCES`` at them.

Both outputs default to git-ignored build-output directories under
``engine/ml/target/test-classes``. They are regenerable artifacts derived from
weights published under a non-commercial licence, and about 3.5 GB: never write
them into a tracked source path.
"""

import argparse
import json
import os
import sys

import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import safetensors_extractor as core  # noqa: E402

TARGET = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "target", "test-classes"))
DEFAULT_WEIGHTS_OUT = os.path.join(TARGET, "tango-unet-weights")
DEFAULT_REFERENCES_OUT = os.path.join(TARGET, "tango-unet-references")

# The published architecture of the Tango U-Net (every Tango and Tango 2 checkpoint
# shares it). attention_head_dim holds the number of heads per level, as this
# module's legacy argument does; each head is 64 wide.
TANGO_UNET = {
    "sample_size": [32, 2],
    "in_channels": 8,
    "out_channels": 8,
    "down_block_types": ["CrossAttnDownBlock2D", "CrossAttnDownBlock2D",
                         "CrossAttnDownBlock2D", "DownBlock2D"],
    "up_block_types": ["UpBlock2D", "CrossAttnUpBlock2D",
                       "CrossAttnUpBlock2D", "CrossAttnUpBlock2D"],
    "block_out_channels": [320, 640, 1280, 1280],
    "layers_per_block": 2,
    "attention_head_dim": [5, 10, 20, 20],
    "cross_attention_dim": 1024,
    "norm_num_groups": 32,
    "norm_eps": 1e-5,
    "flip_sin_to_cos": True,
    "freq_shift": 0,
    "use_linear_projection": True,
    "upcast_attention": True,
    "downsample_padding": 1,
    "act_fn": "silu",
    "mid_block_scale_factor": 1,
    "center_input_sample": False,
}

LATENT_SHAPE = (1, 8, 256, 16)
CONTEXT_LENGTH = 16
VALID_TOKENS = 11
CONTEXT_DIM = 1024
TRAIN_TIMESTEPS = 1000
TIMESTEP = 500


def load_unet_config(path):
    """Return the U-Net architecture: ``TANGO_UNET``, or the JSON file at ``path``
    with its bookkeeping keys (those starting with an underscore) removed."""
    if path is None:
        return dict(TANGO_UNET)
    with open(path) as f:
        config = json.load(f)
    return {key: value for key, value in config.items() if not key.startswith("_")}


def load_unet(checkpoint, config, prefix, keys=()):
    """Build a ``UNet2DConditionModel`` and load its tensors from ``checkpoint``, strictly.

    The checkpoint is read by ``safetensors_extractor.load_checkpoint``, whose loader for
    pickled files executes nothing they contain; ``keys`` names the nested mapping holding
    the weights, outermost key first."""
    from diffusers import UNet2DConditionModel

    state = core.load_checkpoint(checkpoint, keys)
    unet_state = {key[len(prefix):]: torch.tensor(value)
                  for key, value in state.items() if key.startswith(prefix)}
    if not unet_state:
        raise SystemExit("No tensor of %s starts with %r; pass the right --prefix" % (checkpoint, prefix))

    unet = UNet2DConditionModel(**config)
    unet.load_state_dict(unet_state, strict=True)
    return unet.float().eval()


def write_unet(unet, out_dir):
    """Write the U-Net's own ``state_dict`` as ``StateDictionary`` shards."""
    weights = {key: value.detach().float().numpy() for key, value in unet.state_dict().items()}
    written = core.write_state_dictionary(weights, out_dir)
    print("Wrote %d U-Net tensors (%d parameters, %d shard(s)) to %s"
          % (len(weights), sum(v.size for v in weights.values()), len(written), out_dir))


def write_references(stages, out_dir):
    """Write the reference activations and list their shapes."""
    written = core.dump_reference_activations(stages, out_dir)
    print("Wrote %d reference activations (%d shard(s)) to %s" % (len(stages), len(written), out_dir))
    for name in sorted(stages):
        print("  %-32s %s" % (name, list(stages[name].shape)))


def reference_stages(unet, seed):
    """Run the U-Net once on seeded inputs and return the inputs and the prediction."""
    generator = torch.Generator().manual_seed(seed)
    x = torch.randn(LATENT_SHAPE, generator=generator)
    context = 0.5 * torch.randn((1, CONTEXT_LENGTH, CONTEXT_DIM), generator=generator)
    mask = torch.zeros((1, CONTEXT_LENGTH))
    mask[:, :VALID_TOKENS] = 1.0
    timestep = torch.tensor([TIMESTEP])

    with torch.no_grad():
        output = unet(x, timestep, encoder_hidden_states=context,
                      encoder_attention_mask=mask.bool()).sample

    return {
        "tango_unet_x": x.numpy(),
        "tango_unet_t": np.array([[TIMESTEP / TRAIN_TIMESTEPS]], dtype=np.float32),
        "tango_unet_context": context.numpy(),
        "tango_unet_mask": mask.numpy(),
        "tango_unet_output": output.numpy(),
    }


def main():
    parser = argparse.ArgumentParser(description="Export the Tango U-Net and dump a parity reference")
    parser.add_argument("--checkpoint", required=True,
                        help="Path to a published Tango pytorch_model_main.bin")
    parser.add_argument("--prefix", default="unet.",
                        help="Prefix of the U-Net's tensors in the checkpoint (default %(default)s)")
    parser.add_argument("--key", action="append", default=[],
                        help="Key the checkpoint nests its weights under, such as state_dict; repeat it "
                             "for deeper nesting (default: not nested)")
    parser.add_argument("--unet-config", default=None,
                        help="Optional diffusion_model_config.json to use instead of the built-in "
                             "published architecture")
    parser.add_argument("--weights-out", default=DEFAULT_WEIGHTS_OUT,
                        help="Output directory of the exported weights (default %(default)s)")
    parser.add_argument("--references-out", default=DEFAULT_REFERENCES_OUT,
                        help="Output directory of the reference activations (default %(default)s)")
    parser.add_argument("--seed", type=int, default=1234, help="Seed of the latent and the context")
    args = parser.parse_args()

    unet = load_unet(args.checkpoint, load_unet_config(args.unet_config), args.prefix, args.key)
    write_unet(unet, args.weights_out)
    write_references(reference_stages(unet, args.seed), args.references_out)


if __name__ == "__main__":
    main()
