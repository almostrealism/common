#!/usr/bin/env python3
"""
Dump MAGI-1 reference activations for the first transformer layer of the 4.5B
base denoiser, for ``Magi1BlockParityTest`` (engine/ml, package
``org.almostrealism.ml.magi``).

The script does not re-implement the model. It imports the published reference
implementation from a local clone of its repository, builds the 4.5B base
denoiser with the published weights, registers forward hooks on the first
transformer layer, runs one forward pass of one chunk on a seeded random latent
and a seeded random caption embedding, and writes one safetensors file holding

* every weight outside the transformer layers and every weight of layer 0,
  under their published names, converted to float32 -- the Java test builds a
  one-layer denoiser from these; and
* under ``reference.*``: the layer's input tokens, the per-chunk condition, the
  projected caption tokens, the rotary table, the layer's output, the chunk
  times, the raw caption embedding and the token grid
  ``[frames, height, width, chunks, preceding_frames]``.

Prerequisites (the reference implementation's own: a CUDA GPU with at least
24 GB, its Python dependencies including flash-attn, and the published weights)::

    git clone https://github.com/SandAI-org/MAGI-1
    pip install -r MAGI-1/requirements.txt safetensors
    huggingface_hub.snapshot_download("sand-ai/MAGI-1",
        allow_patterns=["ckpt/magi/4.5B_base/*"])

Usage::

    python dump_magi1_block_reference.py \\
        --magi-repo /path/to/MAGI-1 \\
        --weights /path/to/ckpt/magi/4.5B_base

``--out`` defaults to the git-ignored build-output directory
``engine/ml/target/test-classes/magi1-references``; the Java test also reads the
directory named by ``AR_MAGI1_REFERENCES``. The fixture is a regenerable
artifact of several hundred megabytes: never write it into a tracked source
path.
"""

import argparse
import os
import sys

DEFAULT_OUT = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)),
    "..", "target", "test-classes", "magi1-references"))

FIXTURE = "magi1_block_reference.safetensors"


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--magi-repo", required=True,
                        help="local clone of the reference repository")
    parser.add_argument("--weights", required=True,
                        help="the published 4.5B_base checkpoint directory (the config's 'load')")
    parser.add_argument("--config", default=None,
                        help="reference config json (default: example/4.5B/4.5B_base_config.json "
                             "in the reference repository)")
    parser.add_argument("--out", default=DEFAULT_OUT, help="output directory")
    parser.add_argument("--latent-size", type=int, default=16,
                        help="latent height and width (tokens per frame are (size / 2)^2)")
    parser.add_argument("--caption-tokens", type=int, default=24,
                        help="number of valid caption tokens")
    parser.add_argument("--time", type=float, default=0.3,
                        help="flow-matching time of the chunk (0 noise, 1 clean)")
    parser.add_argument("--seed", type=int, default=1234)
    return parser.parse_args()


def main():
    args = parse_args()
    sys.path.insert(0, os.path.abspath(args.magi_repo))

    import torch
    import torch.distributed as dist
    from safetensors.torch import save_file

    from inference.common import MagiConfig
    from inference.infra.distributed import parallel_state
    from inference.model.dit.dit_model import get_dit

    config_path = args.config or os.path.join(args.magi_repo, "example", "4.5B", "4.5B_base_config.json")
    config = MagiConfig.from_json(config_path)
    config.runtime_config.load = args.weights
    config.engine_config.cp_size = 1
    config.engine_config.pp_size = 1
    config.engine_config.cp_strategy = "none"
    config.engine_config.fp8_quant = False

    os.environ.setdefault("MASTER_ADDR", "127.0.0.1")
    os.environ.setdefault("MASTER_PORT", "29517")
    os.environ.setdefault("RANK", "0")
    os.environ.setdefault("WORLD_SIZE", "1")
    os.environ.setdefault("LOCAL_RANK", "0")
    torch.cuda.set_device(0)
    dist.init_process_group(backend="nccl", rank=0, world_size=1)
    parallel_state.initialize_model_parallel(tp_size=1, pp_size=1, cp_size=1)

    model = get_dit(config)
    model.eval()

    captured = {}

    def capture(module, inputs, kwargs, output):
        captured["layer_input"] = kwargs["hidden_states"].detach().float().clone()
        captured["condition"] = kwargs["condition"].detach().float().clone()
        captured["caption_tokens"] = kwargs["y_xattn_flat"].detach().float().clone()
        captured["rope"] = kwargs["rotary_pos_emb"].detach().float().clone()
        captured["layer_output"] = output.detach().float().clone()

    handle = model.videodit_blocks.layers[0].register_forward_hook(capture, with_kwargs=True)

    generator = torch.Generator(device="cpu").manual_seed(args.seed)
    model_config = model.model_config
    chunk_width = config.runtime_config.chunk_width
    size = args.latent_size
    latent = torch.randn(1, model_config.in_channels, chunk_width, size, size, generator=generator).cuda()
    caption = torch.zeros(1, 1, model_config.caption_max_length, model_config.caption_channels)
    caption[:, :, :args.caption_tokens] = torch.randn(1, 1, args.caption_tokens,
                                                      model_config.caption_channels, generator=generator)
    caption = caption.cuda()
    caption_mask = torch.zeros(1, 1, model_config.caption_max_length, dtype=torch.int64)
    caption_mask[:, :, :args.caption_tokens] = 1
    caption_mask = caption_mask.cuda()

    tokens = chunk_width * (size // model_config.patch_size) ** 2
    times = torch.tensor([[args.time]]).cuda()
    kv_range = torch.tensor([[0, tokens]], dtype=torch.int32).cuda()

    with torch.no_grad():
        model.forward(latent, times, caption,
                      caption_dropout_mask=torch.tensor([False]).cuda(),
                      xattn_mask=caption_mask, kv_range=kv_range, inference_params=None,
                      range_num=1, denoising_range_num=1, slice_point=0,
                      fwd_extra_1st_chunk=False, num_steps=config.runtime_config.num_steps,
                      chunk_width=chunk_width)
    handle.remove()

    tensors = {}
    for name, value in model.state_dict().items():
        if name.startswith("videodit_blocks.layers.") and not name.startswith("videodit_blocks.layers.0."):
            continue
        tensors[name] = value.detach().float().cpu().contiguous()

    grid_height = size // model_config.patch_size
    tensors["reference.layer_input"] = captured["layer_input"].reshape(tokens, -1).cpu()
    tensors["reference.condition"] = captured["condition"].reshape(1, -1).cpu()
    tensors["reference.caption_tokens"] = captured["caption_tokens"].cpu()
    tensors["reference.rope"] = captured["rope"].cpu()
    tensors["reference.layer_output"] = captured["layer_output"].reshape(tokens, -1).cpu()
    tensors["reference.timesteps"] = times.reshape(1).float().cpu()
    tensors["reference.caption"] = caption[0, 0, :args.caption_tokens].float().cpu()
    tensors["reference.grid"] = torch.tensor(
        [chunk_width // model_config.t_patch_size, grid_height, grid_height, 1, 0], dtype=torch.float32)

    os.makedirs(args.out, exist_ok=True)
    target = os.path.join(args.out, FIXTURE)
    save_file({k: v.contiguous() for k, v in tensors.items()}, target)
    print("wrote", target, "with", len(tensors), "tensors")


if __name__ == "__main__":
    main()
