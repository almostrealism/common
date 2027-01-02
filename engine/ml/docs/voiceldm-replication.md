# VoiceLDM Text-to-Speech Replication

VoiceLDM generates speech that follows two natural-language prompts: a **content prompt**, the
words to be spoken, and a **description prompt**, the acoustic environment and style ("talking in
a park", "whispering", "clean speech"). It extends a text-to-audio latent diffusion model with a
second condition: a U-Net denoises a latent mel-spectrogram under both conditions, a variational
autoencoder decodes the latent into a mel-spectrogram, and a neural vocoder turns that into a
waveform. This document describes the model as published, what the framework has for each part,
what each later stage needs, and what the first stage delivered.

The implementation follows the paper and the published architecture description (the model
configuration in the reference package and the documented behaviour of the `diffusers` and
`transformers` layers it names). No reference source code is copied into this repository.

## Sources

* The paper: *VoiceLDM: Text-to-Speech with Environmental Context* (ICASSP 2024), arXiv 2309.13664,
  read from its LaTeX source.
* The reference package `glory20h/VoiceLDM` on GitHub: the U-Net configuration and the inference
  pipeline (`voiceldm/pipeline.py`), the content encoder and duration model (`voiceldm/modules.py`),
  the training configurations (`configs/VoiceLDM-{S,M}.yaml`) and its pinned dependencies.
* The configuration files of the published weights it loads: the AudioLDM `audioldm-m-full`
  scheduler, VAE and vocoder; `laion/clap-htsat-unfused`; `microsoft/speecht5_tts`; and the
  `diffusers` U-Net module at the version the package pins, for the defaults the configuration
  leaves implicit.

## The model as published

| Part | Published form |
|---|---|
| Content path | The content prompt is tokenized by the SpeechT5 text processor (characters, 81-symbol vocabulary) and encoded by the **SpeechT5 TTS text encoder** (12 layers, width 768, 12 heads, feed-forward 3072, GELU, relative position bias up to distance 160; the package replaces its sinusoidal position table with a 1000-position one). A **differentiable duration model** (the "durator" of NaturalSpeech: a convolutional duration predictor and a learnable upsampler with SiLU MLP attention over token boundaries) upsamples the `L x 768` encoding to `N x 768` content tokens, `L <= N <= 1000`. The encoder and duration model are trained with the U-Net. The U-Net attends to all `N` tokens: no attention mask reaches it. |
| Description path | The description prompt is encoded by the frozen **CLAP** model `laion/clap-htsat-unfused`: a RoBERTa-shaped text encoder (12 layers, width 768, 50265-token vocabulary) whose pooled output passes a two-layer ReLU projection to a **512-feature** embedding. During training the embedding is computed from the training audio itself by CLAP's HTSAT audio encoder, which shares the space; at inference either a text prompt or a reference recording can supply it. |
| Latent diffusion U-Net | `diffusers` `UNet2DConditionModel` on an 8-channel latent. Four levels of `c, 2c, 3c, 5c` channels, `c = 128` (VoiceLDM-S) or `c = 192` (VoiceLDM-M); a plain residual level first, then three levels of residual blocks each followed by a spatial transformer (self-attention, cross-attention to the 768-feature content tokens, GEGLU feed-forward), and a cross-attention middle block; two residual blocks per encoder level and three per decoder level; **8 heads on every level** (the configuration leaves `attention_head_dim` at its default of 8, which this module reads as the head count); 32-group GroupNorm (eps 1e-5, 1e-6 in the transformers); transformer projections as 1x1 convolutions; sinusoidal timestep features (cos first, no shift) through a two-layer SiLU MLP to `4c`. The **description embedding** enters through a `simple_projection` class embedding — one linear layer from 512 to `4c` — **concatenated** with the timestep embedding, so every residual block's timestep projection reads `8c` features. |
| Guidance | **Dual classifier-free guidance** (paper equation 2): `e(d, c) + w_desc (e(d, null_c) - e(null_d, null_c)) + w_cont (e(null_d, c) - e(null_d, null_c))` — four network evaluations per step, the base term being the fully conditioned prediction. The null description is the CLAP embedding of the empty prompt; the null content is the encoding of the placeholder prompt `"_"`, padded together with the content prompt. Conditions were dropped independently with probability 0.1 in training. The package suggests 7 for both weights as a starting point; text-to-speech uses `w_desc = 1, w_cont = 9`. |
| Noise schedule | DDIM, 100 steps in the paper and the package. The scheduler configuration is AudioLDM's: 1000 training steps, `scaled_linear` betas 0.0015 to 0.0195, epsilon prediction, steps offset 1, no clipping. |
| Mel VAE | AudioLDM `audioldm-m-full` `AutoencoderKL`, frozen: 1-channel 64-bin log-mel input, widths 128, 256, 512, two residual blocks per level, 8 latent channels, fourfold down-sampling, scaling factor 0.9138. Ten seconds of audio is 1024 mel frames, a `[1, 8, 256, 16]` latent. |
| Vocoder | AudioLDM's HiFi-GAN (as `SpeechT5HifiGan`), frozen: 64-bin mel at 16 kHz to waveform, up-sampling rates 5, 4, 2, 2, 2 (hop 160), initial width 1024, resblock kernels 3, 7, 11 with dilations 1, 3, 5, leaky ReLU slope 0.1. |

### Variants and the target

Two models are published, **VoiceLDM-S** and **VoiceLDM-M**; they differ only in the U-Net width.
The paper reports 280M and 508M trainable parameters including the content encoder and duration
model. The checkpoint layout enumerated by the tests gives **188.8M** (S) and **416.3M** (M) for
the U-Net alone, leaving about 92M for the encoder and duration model in both, which is
consistent. The configuration `LatentDiffusionUNetConfig.voiceLdm(baseChannels, contextLength)`
covers both. **The target is VoiceLDM-M**: it is the paper's main model and the package's default,
and its results are the ones the paper's evaluation rests on. VoiceLDM-S loads through the same
mapping and is the cheaper check.

### Where the sources disagree or are silent

* The paper says the self-attention of the AudioLDM U-Net is *replaced* with cross-attention. The
  released configuration (`only_cross_attention = False`) keeps self-attention and adds
  cross-attention in every transformer, and the released weights hold both. The replication
  follows the released configuration, which is what the weights require.
* The paper's guidance equation and the package's pipeline agree (four predictions). A
  three-prediction form, with the unconditional prediction as the base, is a different
  combination and is not what was published.
* The length of the content tokens `N` is not fixed: it is the duration model's prediction for the
  prompt (at most 1000). The network is built for one `N`; the measurement below uses `N = 256`,
  a representative sentence, which is a choice, not a published figure.
* The package samples latents of `int(seconds * 102.4) // 4` rows. For the default 10 seconds this
  is 256, which halves cleanly through the U-Net; for other lengths the reference U-Net up-samples
  to the size of each skip connection, and `LatentDiffusionUNet` does the same.
  `LatentDiffusionUNetConfig.voiceLdm` describes the 256-row network only.

## Licences

| Artefact | Licence | What it permits here |
|---|---|---|
| VoiceLDM reference code | Apache 2.0 | Permissive; nothing is copied regardless. The implementation follows the paper and the configuration. |
| VoiceLDM-S / VoiceLDM-M weights (`glory20h/voiceldm-{s,m}`) | Apache 2.0 (model card) | Use, modification and redistribution with notice. The weights are not committed; the owner converts them locally. |
| CLAP `laion/clap-htsat-unfused` weights | Apache 2.0 | As above. |
| SpeechT5 `microsoft/speecht5_tts` weights | MIT | Unrestricted use with notice. The VoiceLDM checkpoint holds its own fine-tuned copy of the encoder. |
| AudioLDM `audioldm-m-full` VAE, vocoder and scheduler configuration | CC BY-NC-SA 4.0 (model card) | **Non-commercial** use with attribution; derived weights carry the same licence. A complete VoiceLDM pipeline inherits this restriction through the VAE and vocoder, although the U-Net, encoders and the framework code do not. Only the published schedule numbers are used from the scheduler. |
| `diffusers`, `transformers` | Apache 2.0 | Their layer naming is what the checkpoint mapping reads; the parity script uses them on the owner's host. |

## What the framework has, and what each part needs

Another replication of the same model family — Tango, see [tango-replication.md](tango-replication.md),
developed in parallel — has built the latent diffusion U-Net and its general layers. The VoiceLDM
work started from that work and builds VoiceLDM's network on it, but the two have since changed
the same types separately, so merging the second of them means reconciling the two versions, not
only adding files:

* the checkpoint lifecycle of a diffusion network is `CheckpointDiffusionModel` here and
  `CompiledDiffusionModel` in the Tango work;
* the sum of the gradients at a branch point is a `GradientAccumulationCell` released by a
  `BackwardPass` here and a flag of `BranchBlock` in the Tango work. The general gradient
  accumulation work has a wider version of the same two types, which also covers captured values;
* `LatentDiffusionUNet`, `LatentDiffusionUNetConfig` and `UNetFeatures` exist in both.

The framework needs one of each, not both. The VoiceLDM additions are general: class conditioning
and the projection layout are options of the shared U-Net, and dual guidance is a sampler feature.

| Component | Status | Where |
|---|---|---|
| GroupNorm, residual block with timestep injection, spatial transformer with cross-attention, strided down-sampling, up-sampling, skip connections, timestep features | **Reused** from the Tango replication | `UNetFeatures`, `unet_blocks.pdsl`, `unet_resampling.pdsl`, `NormalizationLayerFeatures.norm`, `ConvolutionLayerFeatures.convolution2d`, `DiffusionFeatures` |
| U-Net assembly and `diffusers` checkpoint mapping | **Reused** from the Tango replication | `LatentDiffusionUNet`, `LatentDiffusionUNetConfig` |
| Global (class) conditioning: linear projection, concatenated with or added to the timestep embedding | **New** in stage 1, a general option of the U-Net | `LatentDiffusionUNetConfig.withClassEmbedding`, `LatentDiffusionUNet` |
| Transformer projections stored as 1x1 convolutions | **Reused** loading: the weights load as matrices, and the shape check, which ignores trailing unit dimensions, accepts both layouts, so the configuration does not record the layout | `LatentDiffusionUNet` (weight loading) |
| VoiceLDM U-Net configuration | **New** | `LatentDiffusionUNetConfig.voiceLdm` |
| Dual classifier-free guidance | **New** in stage 1, general to any model with cross-attention and global conditions | `DualClassifierFreeGuidance` (a `DiffusionGuidance`), `DiffusionSampler.setGuidance(DiffusionGuidance, ...)` |
| DDIM sampling loop | Existing | `DiffusionSampler`, `DDIMSamplingStrategy` |
| `scaled_linear` betas with epsilon prediction and steps offset | **Gap** — shared with Tango, already filed as "Diffusion scheduler: scaled_linear betas and v-prediction for DDIM" | `DiffusionNoiseScheduler` |
| Latent heights not divisible by `2^(levels-1)` (4 s of audio is 102 rows) | **Reused**: each decoder level up-samples to the size of the skip connection it joins | `LatentDiffusionUNet`, `DiffusionFeatures.upsample` |
| SpeechT5 text encoder | Needs work (stage 2) | — |
| Duration model (durator) | Needs work (stage 2) | — |
| CLAP text encoder and projection | Needs work (stage 3); `org.almostrealism.ml.clap` is a different CLAP (CLAP2, rotary attention), not reusable as is | — |
| Mel VAE decoder | Shared with Tango's stage 3 (same AudioLDM VAE family, different checkpoint and scale factor) | — |
| HiFi-GAN vocoder | Shared with Tango's stage 3 | — |
| Weights | `StateDictionary` protobuf shards from a conversion script | `engine/ml/scripts` |

## Stage 1 (this stage): the latent diffusion network

Delivered:

* **Class conditioning** in the shared U-Net: `class_embedding` (a linear layer from the global
  conditioning vector to the timestep width), concatenated with the timestep embedding or added
  to it, and every residual block's timestep projection widened accordingly. The global vector is
  the `globalCond` of `DiffusionModel.forward`, a third input of the compiled network, joined to
  the timestep input so that a backward pass reaches both projections. Nothing changes for a
  configuration without it (Tango's).
* **`LatentDiffusionUNetConfig.voiceLdm(c, N)`**, the published network for either variant.
* **Dual classifier-free guidance** as published, in `DiffusionSampler`: every step runs the model
  with both conditions, with each null condition in turn and with both, and combines the four
  predictions as one computation graph.
* **Checkpoint key mapping** from the published `diffusers` names, including `class_embedding.*`,
  the widened `time_emb_proj` and the convolution-shaped `proj_in`/`proj_out`. A VoiceLDM
  checkpoint stores the U-Net under `unet.` beside the content encoder (`text_encoder.`) and the
  duration model (`durator.`); pass `stateDictionary.group("unet")`, or convert with the parity
  script, which strips the prefix.
* **Tests** (`VoiceLDMUNetTest`) on small synthetic weights with the published topology at a
  small width: the published S and M layouts hold the tensors the configuration implies, every
  published tensor is read and mismatched checkpoints are rejected; the shape after every level
  and every skip connection; determinism, and each condition (content, description) changing the
  output while changing neither changes nothing; dual guidance on a tiny hand-computed case and
  against a hand-computed combination of the network's four predictions; one DDIM step through
  `DiffusionSampler` in which zero guidance weights reproduce the unguided sample and non-zero
  weights change it.
* **Parity test** (`VoiceLDMUNetParityTest`) against a reference dual-guided step of the published
  weights — the four predictions and the guided prediction — which fails with a message naming
  the missing fixture on a host without it, and the script `engine/ml/scripts/dump_voiceldm_unet_reference.py` with
  instructions in `engine/ml/scripts/README.md`. The reference conditions come from the package's
  own encoders for neutral prompts, so the parity covers the network alone while using realistic
  inputs, including the padded null content.
* **What CI covers.** As for Tango, CI runs the parity test, which fails there until a lane
  provisions the fixture, and the measurement below on synthetic weights; the names and shapes the unit
  tests check are enumerated from the module's description. Agreement with a published
  checkpoint is established only by the parity test, and **no run of it against a published
  checkpoint has been recorded yet**, so that agreement is not established.

### Producing the parity fixture

On a host that can download the published weights (agent hosts usually cannot):

```bash
# The package pins older numpy and torch releases; create the venv with a Python they support.
python3 -m venv /tmp/voiceldm-venv && source /tmp/voiceldm-venv/bin/activate
pip install git+https://github.com/glory20h/VoiceLDM.git
pip install safetensors protobuf
(cd engine/ml/scripts && ./generate_protobuf_python.sh)
python engine/ml/scripts/dump_voiceldm_unet_reference.py --variant m
```

Then run `VoiceLDMUNetParityTest`. The outputs go to git-ignored directories under
`engine/ml/target/test-classes`; never commit them.

### Measurements

One dual-guided denoising step (four network evaluations, the guidance combination and the DDIM
update, through `DiffusionSampler`) at VoiceLDM-M (416M parameters, `[1, 8, 256, 16]` latent,
256 content tokens), on the network's own zero-initialized weight buffers, measured by
`VoiceLDMUNetTest.voiceLdmGuidedStepMeasurement`:

Measured on an Apple silicon host (unified memory, the backend selected automatically) with
`AR_HARDWARE_MEMORY_SCALE=6` and long-running tests enabled. The figures were taken when the
timestep and class embeddings were copied into buffers the residual blocks read, and have not been
taken again on that host since they became edges of the graph, so the kernel and dispatch counts in
particular may differ now. The full-size measurement of the present graph was run on a CPU-only
host, on synthetic weights, where the figures are not comparable: it completes with a finite latent
and a prediction that is not zero, compiling the network in 27 s, with 443 distinct kernels, 6349
dispatches, 86 s for the first guided step and 69 s for the second, and a sampled peak of 5024 MiB.
The Apple silicon figures:

| Quantity | Value |
|---|---|
| Build and compile of the network | 4.0 s |
| Distinct kernels compiled (network, guidance and DDIM step) | 337 |
| Kernel dispatches per guided step | 6037 (about 1500 per network evaluation) |
| First guided step (includes loading the compiled kernels) | 16.0 s |
| Second guided step | 2.6 s |
| Device memory held after compilation | 1836 MiB (1588 MiB of it the float32 weights) |
| Largest device memory sampled during the step | 1998 MiB |

No expression-depth or kernel-size problem appeared at the full size. At 2.6 s per guided step,
the published 100-step sampling takes about four and a half minutes per clip; where the time
goes has not been analysed yet. The test saves the step's profile to
`results/voiceldm_unet_guided_step.xml` for `ar-profile-analyzer`.

The framework does not track a device-memory high-water mark; the peak figure is the largest
value of `DataContext.getAllocatedMemory` sampled every 2 ms during the step, so a shorter
transient can be missed. A true high-water mark is filed as a framework gap.

### Limits of this stage

* **Batch 1, inference only** (inherited from the shared U-Net): the four guidance branches run
  as four calls rather than one batch of four.
* **The published schedule cannot be expressed yet** (`scaled_linear` betas): the sampler test
  uses the framework's DDIM step on its cosine schedule.
* **Numerical parity with the published weights is unproven** until the owner produces the
  fixture.

## Later stages

### Stage 2: content path (SpeechT5 encoder and duration model)

* SpeechT5 text pre-net (character embedding, scaled sinusoidal positions with the 1000-position
  table) and a 12-layer post-norm transformer encoder with SpeechT5's relative position bias
  (maximum distance 160). The bias is a learned table indexed by clipped relative distance and
  added to the attention logits — the same need as T5's bucketed bias in Tango's stage 2, so the
  two should share one general position-bias input to the existing attention.
* The durator: a duration predictor (two 1-D convolutions with ReLU and channel LayerNorm, masked)
  and the learnable upsampler (1-D convolution, batch norm and SiLU blocks; SiLU MLPs over token
  start/end distances; a softmax over tokens per frame; two attention-weighted sums; LayerNorm and
  projection). The output length is data-dependent (the rounded sum of predicted durations); the
  framework builds graphs of fixed shape, so stage 2 must decide how to represent a variable `N`
  (a fixed maximum with a mask the U-Net ignores, as the reference effectively does through
  padding, is the likely route).
* Tokenizer: SpeechT5's SentencePiece character model through `extern/ml-djl`.
* Parity: the content tokens of a prompt against the reference.

### Stage 3: description path, VAE decoder and vocoder

* CLAP text tower: RoBERTa (byte-level BPE tokenizer, learned positions with RoBERTa's offset,
  post-norm layers, eps 1e-12), pooled first token, two-layer ReLU projection to 512. The audio
  tower (HTSAT) is needed only for audio prompts and is deferred.
* VAE decoder and HiFi-GAN: the same components as Tango's stage 3, built once for both.

### Stage 4: the pipeline

* `scaled_linear` betas, epsilon prediction and the steps offset in the DDIM step.
* Text and description to waveform end to end with dual guidance, compared against a reference
  generation with a fixed seed; then compile-time, kernel-count and memory budgets for the full
  pipeline, and batching the four guidance branches.
