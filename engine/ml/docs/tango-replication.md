# Tango Text-to-Audio Replication

Tango is a text-to-audio latent diffusion model: a text prompt is encoded by a frozen,
instruction-tuned language model; a U-Net denoises a latent mel-spectrogram under that
conditioning; a variational autoencoder decodes the latent into a mel-spectrogram; and a
neural vocoder turns the spectrogram into a waveform. This document describes how the model
is replicated on this framework, what exists, what each later stage needs, and what the
first stage delivered.

The implementation follows the papers and the published architecture descriptions (the
model configuration files of the released checkpoints and the documented behaviour of the
`diffusers` layers they name). No reference source code is copied into this repository.

## The model as published

| Part | Published form | Size |
|---|---|---|
| Text encoder | Flan-T5-Large encoder, frozen. Its last hidden state (1024 features per token) and its attention mask condition the U-Net. Classifier-free guidance uses the encoding of an empty prompt as the unconditional branch. | ~340M |
| Latent diffusion U-Net | A `UNet2DConditionModel` of `diffusers` on an 8-channel latent: block widths 320, 640, 1280, 1280; cross-attention transformer blocks at the first three levels and in the middle; two residual blocks per encoder level, three per decoder level; 32-group GroupNorm (eps 1e-5); sinusoidal timestep features (cos first, no frequency shift) through a two-layer SiLU MLP to 1280; 5, 10, 20, 20 heads of width 64; linear projections into and out of every transformer; GEGLU feed-forward; cross-attention to 1024-feature context. | 866M |
| Noise schedule | DDIM sampling over 1000 training steps, `scaled_linear` betas from 0.00085 to 0.012, v-prediction, steps offset 1. | — |
| Mel VAE | AudioLDM's `AutoencoderKL` on a 1-channel 64-bin log-mel "image": base width 128, multipliers 1, 2, 4, two residual blocks per level, 8 latent channels, latent scale factor 0.9228. A 10.24 s clip is 1024 mel frames, i.e. a `[1, 8, 256, 16]` latent. | — |
| Vocoder | HiFi-GAN (as used by AudioLDM) from 64-bin mel at 16 kHz, hop 160. | — |
| Mel front end | STFT at 16 kHz, window 1024, hop 160, 64 mel bins up to 8 kHz (training and inversion of a reference only; inference does not need it). | — |

### Variants and the target

The released checkpoints are `tango`, `tango-full`, `tango-full-ft-audiocaps`,
`tango-full-ft-audio-music-caps`, `tango2`, `tango2-full` and the AudioCaps/MusicCaps
fine-tunes. Tango 2 is Tango fine-tuned with direct preference optimisation on a preference
dataset; the architecture does not change.

**Every variant shares the U-Net, the VAE and the vocoder architecture and the text
encoder**, so the replication targets the architecture once and loads any of them. The
reference variant for parity is **`tango-full-ft-audiocaps`** (the strongest general
text-to-audio checkpoint of the first release, evaluated in the paper on AudioCaps), with
**`tango2`** as the second check: identical shapes, different weights, so a mapping that
loads one loads the other. The parity script takes any of them.

## Licences

| Artefact | Licence | What it permits here |
|---|---|---|
| Tango reference code | CC BY-NC-ND 4.0 | Reading it is allowed; copying or adapting it into this Apache-licensed repository is not (no derivatives, non-commercial). Nothing is copied: the implementation follows the papers and the configuration files. |
| Tango weights (all variants) | CC BY-NC-SA 4.0 | Non-commercial use with attribution; derived weights must carry the same licence. The weights are never committed; the owner downloads them and converts them locally. A model run on them inherits the non-commercial restriction. |
| Flan-T5-Large weights | Apache 2.0 | Unrestricted use with notice. |
| AudioLDM code | CC BY-NC-SA 4.0 | As for the Tango code: nothing is copied. |
| AudioLDM checkpoints | BigScience OpenRAIL-M | Use subject to the licence's use restrictions. Relevant only if the vocoder is taken from AudioLDM rather than from the Tango VAE checkpoint (to be checked against the checkpoint's key set in the vocoder stage). |
| Stable Diffusion 2.1 scheduler configuration | OpenRAIL++ | Only the published schedule numbers are used. |
| `diffusers` | Apache 2.0 | The layer naming of its `UNet2DConditionModel` is what the checkpoint key mapping reads. The parity script uses the library on the owner's host; nothing is copied. |

## What the framework has, and what each part needs

| Component | Status | Where |
|---|---|---|
| Convolution 2-D, SiLU, linear | Existing | `ConvolutionLayerFeatures`, `LayerFeatures` |
| GroupNorm (channel-first, affine) | **New** in stage 1: the per-channel (span) affine of the general group `norm` + PDSL `group_norm` | `NormalizationLayerFeatures.norm`, `PdslBuiltins` |
| LayerNorm, GEGLU feed-forward, residual sublayers | Existing; explicit-epsilon overloads **added** | `TransformerBlockFeatures` |
| Self- and cross-attention with linear Q/K/V/O, context mask | Existing sequence attention; the cross-attention **extended** to separate key and value projections and a context mask | `SequenceAttentionFeatures.projectedSelfAttention/projectedCrossAttention` |
| Sinusoidal timestep features (flip, shift, scale) | Existing `timesteps`, **completed** (flip/shift/scale) | `DiffusionFeatures.timesteps` |
| Timestep MLP | Existing | `DiffusionFeatures.timestepEmbedding` |
| Residual block with timestep injection | **New** general layer; the timestep shift is projected from the timestep input, a gradient-carrying graph edge | `unet_blocks.pdsl`, `UNetFeatures.unetResnetBlock` |
| Spatial transformer with cross-attention | **New** general layer | `unet_blocks.pdsl`, `UNetFeatures.unetSpatialTransformer` |
| Strided down-sampling | Existing: a 3x3 convolution with stride 2 | `ConvolutionLayerFeatures.convolution2d` |
| Nearest up-sampling + conv | Existing stage, **extended** to take a checkpoint's weights | `unet_resampling.pdsl`, `DiffusionFeatures.upsample` |
| Skip connections (concatenate along channels) | **Reused**: a `SequentialBlock.branch()` of the encoder joined by `concat(axis, Block)`, a gradient-carrying graph edge | `LatentDiffusionUNet`, `LayerRoutingFeatures.concat` |
| U-Net assembly + checkpoint mapping | **New** | `LatentDiffusionUNet`, `LatentDiffusionUNetConfig` |
| Sampling loop, DDIM step | Existing | `DiffusionSampler`, `DDIMSamplingStrategy` |
| `scaled_linear` betas, v-prediction | **Gap** — `DiffusionNoiseScheduler` has the cosine schedule and epsilon prediction only | tracker task filed |
| Classifier-free guidance with an empty-prompt branch | Existing in the sampler (to be wired in stage 4) | `DiffusionSampler` |
| Flan-T5 encoder | Needs work (stage 2) | — |
| Mel VAE decoder | Mostly reuse (stage 3) | — |
| HiFi-GAN vocoder | Needs work (stage 3) | — |
| Weights | `StateDictionary` protobuf shards from a conversion script | `engine/ml/scripts` |

## Stage 1 (this stage): the latent diffusion U-Net

Delivered:

* **General layers**, each tested against host-computed formulas (`GroupNormPrimitiveTest`,
  `UNetBlocksTest`): GroupNorm with its PDSL primitive and gradient check; the timestep
  features; the residual block with timestep injection, with and without a 1x1 shortcut;
  strided down-sampling and up-sampling; projected cross-attention with a context mask; the
  spatial transformer (GroupNorm, linear in/out projections, self-attention, masked
  cross-attention, GEGLU feed-forward, outer residual).
* **`LatentDiffusionUNet`**, a `DiffusionModel` assembled from those layers for any
  `LatentDiffusionUNetConfig`; `LatentDiffusionUNetConfig.tango(contextLength)` is the
  published configuration. Its inputs are the latent, the timestep as a fraction of the
  training schedule (the convention of `DiffusionSampler`) and the context. For Tango the
  context holds each token's features followed by its validity
  (`LatentDiffusionUNetConfig.withContextMask()`, joined by
  `LatentDiffusionUNet.maskedContext`), so the encoder's mask travels with the prompt it
  belongs to: in a guided step the empty-prompt pass excludes the empty prompt's padding.
* **Checkpoint key mapping** from the published `diffusers` names
  (`conv_in`, `time_embedding.linear_{1,2}`, `down_blocks.i.{resnets,attentions}.j...`,
  `mid_block...`, `up_blocks...`, `conv_norm_out`, `conv_out`). Every tensor is looked up by
  its published name and checked against the expected size; a missing, misshapen or
  unused tensor is rejected by name. A Tango checkpoint stores these under `unet.`; pass
  `stateDictionary.group("unet")` or convert with the parity script, which strips the
  prefix.
* **Tests** (`LatentDiffusionUNetTest`) on small synthetic weights with the published
  topology at a fraction of the width: every published tensor is read; mismatched
  checkpoints are rejected; the published Tango layout totals 866M parameters; the shape
  after every level and every skip connection; determinism, sensitivity of the output to the
  context, the timestep and each valid context token, and insensitivity to a masked token;
  one DDIM step through `DiffusionSampler`; a guided step whose two passes each apply their
  own mask.
* **Parity test** (`TangoUNetParityTest`) against a reference forward pass of the published
  weights, which fails with a message naming the missing fixture on a host without it, and the
  script `engine/ml/scripts/dump_tango_unet_reference.py` with instructions in
  `engine/ml/scripts/README.md`. It builds the full-size network, so it needs
  `AR_HARDWARE_MEMORY_SCALE=7`, which the CI lanes that run this module set.
* **What CI covers.** CI runs the parity test, and it fails there until a lane provisions the
  fixture: CI does not hide that agreement with the published model is unchecked. The
  measurement below also runs there, on synthetic weights, so CI builds, compiles and runs the
  network at the published size; the other unit tests check it at the small width. The key names
  and shapes the unit tests check come from an enumeration of the module's description, not from a
  published file; that a real checkpoint has exactly those names is established only by the parity test. **No run of the
  parity test against a published checkpoint has been recorded yet**, so agreement with the
  published model is not established.

### Measurements

One denoising step at the published configuration (866M parameters, `[1, 8, 256, 16]`
latent, 16 context tokens), on the network's own zero-initialized weight buffers, measured by
`LatentDiffusionUNetTest.tangoDenoisingStepMeasurement` on a CUDA host (NVIDIA GB10, unified
memory) with `AR_HARDWARE_MEMORY_SCALE=7`. The figures were taken when the timestep embedding was
copied into a buffer the residual blocks read, and have not been taken again since it became an edge
of the graph, so the kernel and dispatch counts in particular may differ now. Two runs:

| Quantity | Value |
|---|---|
| Build and compile of the network | 13.3 s and 17.9 s |
| Distinct kernels compiled | 344 |
| Kernel dispatches per step | 1513 |
| First step (includes loading the compiled kernels) | 8.7 s and 12.6 s |
| Second step | 3.2 s |
| Device memory held after compilation | 4764 MiB (3.3 GiB of it the float32 weights) |
| Device memory held after the step | 4938 MiB |

The memory figures are what the memory providers hold when sampled
(`DataContext.getAllocatedMemory`), not a high-water mark; the framework does not track a
peak, so a transient within the step is not seen. The default memory scale (about 4 GB) is
too small for the network, so the measurement needs `AR_HARDWARE_MEMORY_SCALE=7`, and a host whose
memory provider allocates direct buffers also needs a JVM limit that admits them
(`-XX:MaxDirectMemorySize=16g`, as the CI lanes set). It is marked long-running, so a local run
includes it only where long tests are enabled.

The present graph, whose context carries its mask, was measured on synthetic weights on a CPU-only
host, where times and memory are not comparable with the table: it compiled in 34 s with 441
distinct kernels, a step took 71 s and then 56 s with 1576 dispatches, and 9961 MiB were held after
the step. The output was finite and not zero.

The compile fits comfortably: no expression-depth or kernel-size problem appeared at the
full size. The step time has not been optimized: at 3.2 s per step a clip sampled with 100
steps takes over five minutes, twice that with classifier-free guidance. Where the time goes
has not been analysed; the test saves the step's profile to `results/tango_unet_step.xml` for
`ar-profile-analyzer`, which is the starting point of that work.

### Limits of this stage

* **Batch 1.** The network is built for a batch of one, so classifier-free guidance runs the
  conditional and unconditional branches as two calls rather than as one batch of two. Training
  the U-Net is out of scope for the replication, although the graph does not prevent it: the
  context is a model input whose branches the cross-attention keys and values are projected on,
  the timestep embedding is an input the residual blocks' shifts are projected from,
  and the skip connections are branches joined by `concat`, so all of them are graph edges
  (`VoiceLDMUNetTest.backwardPassTrainsTheEmbeddings`).
* **The published sampling schedule cannot be expressed yet** (`scaled_linear` betas,
  v-prediction): the sampler step in the tests uses the framework's DDIM step on its cosine
  schedule. This exercises the network inside the sampler machinery but is not Tango's
  schedule.
* **Numerical parity with the published weights is unproven** until the owner produces the
  fixture.

## Later stages

### Stage 2: Flan-T5-Large encoder

24 encoder layers, width 1024, 16 heads of 64, feed-forward 2816 with gated GELU (tanh
approximation), RMS-style T5 LayerNorm without mean subtraction or bias (eps 1e-6), no
attention scaling, and a learned relative position bias (32 buckets, maximum distance 128,
bidirectional) computed in the first layer and shared by all. Needs:

* the T5 relative-position bucketing as a position-bias input to the existing attention (the
  T5Gemma encoder in `org.almostrealism.ml.t5gemma` is the nearest existing component; its
  attention and RMS norm are reusable, but not its rotary positions);
* the SentencePiece tokenizer (Flan-T5's 32k vocabulary) through the existing DJL
  SentencePiece support in `extern/ml-djl`;
* a weight conversion and a parity test against the encoder's last hidden state.

### Stage 3: mel VAE decoder and vocoder

* **VAE decoder**: conv-in from 8 latent channels, a middle block of two residual blocks
  around single-head spatial self-attention, three up levels of three residual blocks, two of
  which end in nearest up-sampling (a 4x larger map), GroupNorm, SiLU, conv-out to one channel. Everything except the
  attention without cross-attention is the stage-1 layers (residual blocks without a
  timestep, GroupNorm, up-sampling); the latent is divided by the scale factor first.
  The encoder is needed only for audio-to-audio editing and is deferred.
* **HiFi-GAN vocoder**: conv1d in, four transposed-conv up-sampling stages to the hop of 160,
  each followed by a multi-receptive-field fusion of dilated residual conv1d stacks with
  leaky ReLU, conv1d out and tanh. `convTranspose1d` and conv1d exist; dilation support,
  leaky ReLU and the fusion block need checking or adding as general layers. Weight
  normalisation is folded during conversion.

### Stage 4: the pipeline

* `scaled_linear` betas and v-prediction in the scheduler and the DDIM step (framework gap,
  filed);
* classifier-free guidance with the empty-prompt branch (guidance scale 3 in the paper);
* text to waveform end to end, compared against a reference generation with a fixed seed,
  then compile-time, kernel-count and memory budgets for the full pipeline.
