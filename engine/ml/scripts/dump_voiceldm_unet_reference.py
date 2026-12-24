#!/usr/bin/env python3
"""
Export the published VoiceLDM U-Net weights and dump one reference dual-guided
denoising step for ``VoiceLDMUNetParityTest``.

VoiceLDM is a text-to-speech latent diffusion model conditioned on a content
prompt (what is said) and a description prompt (the acoustic environment). Its
denoiser is the ``UNet2DConditionModel`` of the ``diffusers`` library, and its
published checkpoints (``voiceldm-m.ckpt`` and ``voiceldm-s.ckpt``) hold that
U-Net's weights under the ``unet.`` prefix beside the content encoder and the
duration model. This script:

1. builds ``diffusers.UNet2DConditionModel`` with the published architecture
   (``voiceldm_unet_config`` below, from the paper and the published
   configuration) and loads the ``unet.`` tensors of the checkpoint strictly,
   so a missing or unexpected tensor stops the script;
2. writes the U-Net's own ``state_dict`` (names without the prefix, as
   ``LatentDiffusionUNet`` reads them) as ``StateDictionary`` protobuf shards
   (``--weights-out``);
3. computes the two conditions and their null values with the reference
   package's own encoders for neutral prompts: the description embedding of the
   description prompt and of the empty prompt, and the content tokens of the
   content prompt and of the placeholder prompt, padded to one length together
   as the reference pipeline pads them;
4. runs the U-Net four times on a seeded latent at the middle of a 100-step DDIM
   schedule (both conditions, content only, description only, neither), combines
   the four predictions with the published dual guidance, and writes the inputs,
   the four predictions and the guided prediction as reference activations
   (``--references-out``).

The timestep is written as a fraction of the training schedule, the convention of
the Java sampler, which the Java model multiplies back by the number of training
steps. The prompts are neutral text; nothing here uses a recording of a person.

Prerequisites (on a host that can download the published weights)::

    pip install git+https://github.com/glory20h/VoiceLDM.git   # its pinned requirements
    pip install safetensors protobuf
    ./generate_protobuf_python.sh                              # the collections_pb2 bindings

Usage::

    python dump_voiceldm_unet_reference.py --variant m

The published checkpoint is downloaded from the model repository of the variant
unless ``--checkpoint`` names a local copy. Then run ``VoiceLDMUNetParityTest``;
with the default output directories it finds the dumps without further
configuration, otherwise point ``AR_VOICELDM_UNET_WEIGHTS`` and
``AR_VOICELDM_UNET_REFERENCES`` at them.

Both outputs default to git-ignored build-output directories under
``engine/ml/target/test-classes``. They are regenerable artifacts of about 1 GB
(VoiceLDM-S) or 2 GB (VoiceLDM-M): never write them into a tracked source path.
"""

import argparse
import os
import sys

import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import safetensors_extractor as core  # noqa: E402

TARGET = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)), "..", "target", "test-classes"))
DEFAULT_WEIGHTS_OUT = os.path.join(TARGET, "voiceldm-unet-weights")
DEFAULT_REFERENCES_OUT = os.path.join(TARGET, "voiceldm-unet-references")

BASE_CHANNELS = {"s": 128, "m": 192}
LATENT_SHAPE = (1, 8, 256, 16)
TRAIN_TIMESTEPS = 1000
INFERENCE_STEPS = 100
CONTENT_PROMPT = "The weather today is calm and clear."
DESCRIPTION_PROMPT = "A clean recording in a quiet room."
NULL_CONTENT_PROMPT = "_"
NULL_DESCRIPTION_PROMPT = ""


def voiceldm_unet_config(base):
    """The published VoiceLDM U-Net: levels of c, 2c, 3c and 5c channels, cross-attention
    on every level but the first, a 768-feature content context, and the 512-feature
    description embedding projected and concatenated with the timestep embedding."""
    return {
        "sample_size": 128,
        "in_channels": 8,
        "out_channels": 8,
        "down_block_types": ("DownBlock2D", "CrossAttnDownBlock2D",
                             "CrossAttnDownBlock2D", "CrossAttnDownBlock2D"),
        "mid_block_type": "UNetMidBlock2DCrossAttn",
        "up_block_types": ("CrossAttnUpBlock2D", "CrossAttnUpBlock2D",
                           "CrossAttnUpBlock2D", "UpBlock2D"),
        "only_cross_attention": False,
        "block_out_channels": [base, 2 * base, 3 * base, 5 * base],
        "layers_per_block": 2,
        "cross_attention_dim": 768,
        "class_embed_type": "simple_projection",
        "projection_class_embeddings_input_dim": 512,
        "class_embeddings_concat": True,
    }


def load_checkpoint(path, variant):
    """Return the tensors of the published checkpoint, downloading it when no path is given."""
    if path is None:
        from huggingface_hub import hf_hub_download
        path = hf_hub_download(repo_id="glory20h/voiceldm-" + variant,
                               filename="voiceldm-" + variant + ".ckpt")
    return path, torch.load(path, map_location="cpu")


def load_unet(state, base, prefix):
    """Build the U-Net and load its tensors from the checkpoint, strictly."""
    from diffusers import UNet2DConditionModel

    unet_state = {key[len(prefix):]: value for key, value in state.items() if key.startswith(prefix)}
    if not unet_state:
        raise SystemExit("No tensor of the checkpoint starts with %r; pass the right --prefix" % prefix)

    unet = UNet2DConditionModel(**voiceldm_unet_config(base))
    unet.load_state_dict(unet_state, strict=True)
    return unet.float().eval()


def conditions(variant, checkpoint):
    """Compute the content tokens and description embeddings with the reference package's
    encoders: the prompt and the null prompt of each, the content padded to one length."""
    from voiceldm import VoiceLDMPipeline

    pipe = VoiceLDMPipeline(model_config=variant, ckpt_path=checkpoint, device="cpu")
    with torch.no_grad():
        clap_inputs = pipe.clap_processor(text=[DESCRIPTION_PROMPT, NULL_DESCRIPTION_PROMPT],
                                          return_tensors="pt", padding=True)
        pooled = pipe.clap_model.text_model(**clap_inputs).pooler_output
        description = pipe.clap_model.text_projection(pooled)

        tokens = pipe.text_processor(text=[CONTENT_PROMPT, NULL_CONTENT_PROMPT], padding=True,
                                     truncation=True, max_length=1000, return_tensors="pt")
        encoded = pipe.text_encoder(tokens)
        content, _ = pipe.model.durator(encoded, tokens.attention_mask.unsqueeze(1))

    return content.float(), description.float()


def reference_step(unet, content, description, weights, seed):
    """Run the four predictions of dual guidance on a seeded latent and combine them."""
    from diffusers import DDIMScheduler

    # The published scheduler configuration of the autoencoder repository VoiceLDM samples with.
    scheduler = DDIMScheduler(num_train_timesteps=TRAIN_TIMESTEPS, beta_start=0.0015, beta_end=0.0195,
                              beta_schedule="scaled_linear", steps_offset=1, set_alpha_to_one=False,
                              clip_sample=False)
    scheduler.set_timesteps(INFERENCE_STEPS)
    timestep = int(scheduler.timesteps[INFERENCE_STEPS // 2])

    generator = torch.Generator().manual_seed(seed)
    x = torch.randn(LATENT_SHAPE, generator=generator)
    t = torch.tensor([timestep])
    c, null_c = content[0:1], content[1:2]
    d, null_d = description[0:1], description[1:2]

    def predict(cont, desc):
        with torch.no_grad():
            return unet(x, t, encoder_hidden_states=cont, class_labels=desc).sample

    both = predict(c, d)
    description_only = predict(null_c, d)
    content_only = predict(c, null_d)
    neither = predict(null_c, null_d)
    description_weight, content_weight = weights
    guided = (both + description_weight * (description_only - neither)
              + content_weight * (content_only - neither))

    return {
        "voiceldm_unet_x": x.numpy(),
        "voiceldm_unet_t": np.array([[timestep / TRAIN_TIMESTEPS]], dtype=np.float32),
        "voiceldm_unet_content": c.numpy(),
        "voiceldm_unet_null_content": null_c.numpy(),
        "voiceldm_unet_description": d.numpy(),
        "voiceldm_unet_null_description": null_d.numpy(),
        "voiceldm_unet_both": both.numpy(),
        "voiceldm_unet_content_only": content_only.numpy(),
        "voiceldm_unet_description_only": description_only.numpy(),
        "voiceldm_unet_neither": neither.numpy(),
        "voiceldm_unet_guided": guided.numpy(),
    }


def main():
    parser = argparse.ArgumentParser(description="Export the VoiceLDM U-Net and dump a parity reference")
    parser.add_argument("--variant", choices=sorted(BASE_CHANNELS), default="m",
                        help="Published model variant (default %(default)s)")
    parser.add_argument("--checkpoint", default=None,
                        help="Path to a local copy of the published checkpoint (downloaded otherwise)")
    parser.add_argument("--prefix", default="unet.",
                        help="Prefix of the U-Net's tensors in the checkpoint (default %(default)s)")
    parser.add_argument("--weights-out", default=DEFAULT_WEIGHTS_OUT,
                        help="Output directory of the exported weights (default %(default)s)")
    parser.add_argument("--references-out", default=DEFAULT_REFERENCES_OUT,
                        help="Output directory of the reference activations (default %(default)s)")
    parser.add_argument("--desc-guidance-scale", type=float, default=7.0,
                        help="Guidance weight of the description (default %(default)s)")
    parser.add_argument("--cont-guidance-scale", type=float, default=7.0,
                        help="Guidance weight of the content (default %(default)s)")
    parser.add_argument("--seed", type=int, default=1234, help="Seed of the latent")
    args = parser.parse_args()

    base = BASE_CHANNELS[args.variant]
    checkpoint, state = load_checkpoint(args.checkpoint, args.variant)
    unet = load_unet(state, base, args.prefix)

    weights = {key: value.detach().float().numpy() for key, value in unet.state_dict().items()}
    written = core.write_state_dictionary(weights, args.weights_out)
    print("Wrote %d U-Net tensors (%d parameters, %d shard(s)) to %s"
          % (len(weights), sum(v.size for v in weights.values()), len(written), args.weights_out))

    content, description = conditions(args.variant, checkpoint)
    stages = reference_step(unet, content, description,
                            (args.desc_guidance_scale, args.cont_guidance_scale), args.seed)
    stages["voiceldm_unet_settings"] = np.array(
        [base, content.shape[1], args.desc_guidance_scale, args.cont_guidance_scale], dtype=np.float32)

    written = core.dump_reference_activations(stages, args.references_out)
    print("Wrote %d reference activations (%d shard(s)) to %s"
          % (len(stages), len(written), args.references_out))
    for name in sorted(stages):
        print("  %-32s %s" % (name, list(stages[name].shape)))


if __name__ == "__main__":
    main()
