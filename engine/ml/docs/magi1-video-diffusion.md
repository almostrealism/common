# MAGI-1: replicating an autoregressive video diffusion model

This is the design of the framework's first video model: a native replication of MAGI-1, the
autoregressive video diffusion model published by Sand AI. It records what the model is (from
its published sources, cited per detail), what the framework already has for each part, what it
lacks, what the first stage delivered and measured, and the stages that follow.

> **The fundamental rule applies throughout.** Java builds the computation graph; every
> numerical operation on frames, patches and tokens is a `CollectionProducer` composition
> evaluated on the device. Nothing in this replication loops over frames or tokens on the host.

## 1. Sources and the target variant

Every structural detail below is cited to one of these published sources. Where they do not
settle a detail the text says so.

| Tag | Source |
|-----|--------|
| [README] | Reference repository README, `https://github.com/SandAI-org/MAGI-1` (README.md) |
| [CFG] | Reference configuration `example/4.5B/4.5B_base_config.json` in that repository (and `4.5B_distill_config.json`, `24B/24B_base_config.json` for comparison) |
| [DIT] | Reference denoiser source `inference/model/dit/dit_module.py` and `dit_model.py`, read for structure and published parameter names only; nothing is copied into this repository |
| [GEN] | Reference sampling loop `inference/pipeline/video_generate.py`, read for the schedule |
| [VAE] | Reference autoencoder `inference/model/vae/vae_module.py` and `ckpt/vae/config.json` on the model hub |
| [T5] | Reference text encoder wrapper `inference/model/t5/t5_model.py`, `inference/pipeline/prompt_process.py` |
| [CKPT] | Model hub repository `https://huggingface.co/sand-ai/MAGI-1`: the file listing and the safetensors index and headers of `ckpt/magi/4.5B_base/inference_weight` (898 tensors, 8,961,059,904 bytes), read by HTTP range requests without downloading the weights |
| [PAPER] | Technical report, arXiv:2505.13211, "MAGI-1: Autoregressive Video Generation at Scale" (HTML version) |
| [CARD] | Model hub card and metadata of `sand-ai/MAGI-1` |

**Target: MAGI-1 4.5B base** ([README] model zoo; [CKPT] `ckpt/magi/4.5B_base`). It is the
smallest published variant: 4,459,898,128 parameters ([CKPT], summed over the published tensor
shapes), against 24B for the large model. Its distilled and fp8-quantized variants share its
architecture ([CFG] `4.5B_distill_config.json` differs only in `cfg_number`, `load` and
`distill`), so the base model is the one whose behaviour the others approximate; the distilled
model adds a step-size embedding (§3.6) that is a later stage. The README recommends one RTX
4090 (24 GB) for the 4.5B models.

## 2. Licence

* **Reference code:** Apache License 2.0 ([README] §7 "License", and the repository's `LICENSE`
  file, whose text is the Apache License 2.0).
* **Weights:** the model hub card declares `license: apache-2.0` ([CARD] metadata, and its
  "License" section).
* **T5 text encoder:** the reference redistributes `t5-v1_1-xxl` under `ckpt/t5` of the same
  hub repository ([CKPT] listing), which carries the same `apache-2.0` declaration. The original
  release of T5 v1.1 by its authors is also distributed under Apache 2.0, but that page was not
  read for this document; confirm it before shipping the encoder's weights.

Apache 2.0 permits use, modification and redistribution, including commercially and in binary
form inside an application, provided the licence text and any NOTICE file are included, changes
to licensed files are marked, and trademarks are not used. It grants a patent licence from
contributors and terminates it for anyone who brings patent litigation over the work. This
replication **implements from the published descriptions**: the reference code was read to
establish structure, parameter names and layouts, and none of it is copied here; the parity
script imports the reference implementation from a separate clone at run time.

## 3. The model as published

MAGI-1 generates video **autoregressively by chunks**: fixed-length segments of consecutive
frames, each denoised as a whole, with "per-chunk noise that increases monotonically over time"
([README] §1). It has four parts.

### 3.1 Video autoencoder (later stage)

* A **transformer** VAE (ViT encoder and decoder), "8x spatial and 4x temporal compression"
  ([README] §2). [VAE] config: `patch_size` 8, `patch_length` 4, `embed_dim` 1024, `depth` 24,
  `num_heads` 16, `mlp_ratio` 4, `z_chans` 16, `double_z` true (mean and log-variance),
  `qkv_bias` true, trained `video_size` 256 and `video_length` 16; weights 2,455,072,868 bytes
  ([CKPT] `ckpt/vae/diffusion_pytorch_model.safetensors`).
* Encoder ([VAE] `ViTEncoder`): a `Conv3d` patch embedding with kernel and stride
  (4, 8, 8), a learned positional table (resized when the input is not the trained size), 24
  transformer blocks, a final norm and a projection to the latent channels.
* Decoder ([VAE] `ViTDecoder`): a projection in, positional table, 24 blocks, a projection to
  `pT * pH * pW * C` values per token rearranged back into a volume, and a final `Conv3d` with
  kernel 3 and **symmetric** padding 1.
* Inference tiles the frame spatially, 256×256 windows with a 192-pixel stride (25% overlap),
  and does not overlap in time ([PAPER] §2.1).
* Latents are scaled by `scale_factor` 0.18215 ([CFG] `runtime_config`).

### 3.2 Text conditioning path (later stage)

* T5 v1.1 XXL **encoder** ([T5] `T5Embedder`, `available_models = ["t5-v1_1-xxl"]`),
  4096-channel embeddings (`caption_channels` 4096 in [CFG]); the published copy is ~19 GB of
  `pytorch_model-*.bin` ([CKPT]). The reference runs it on the CPU for the 4.5B model
  (`t5_device: cpu` in [CFG]).
* Prompts are padded to `caption_max_length` 800 tokens ([CFG]; [T5]/`prompt_process.py` passes
  it as `model_max_length`) and may carry "special tokens" from `example/assets/special_tokens.npz`
  ([T5]) — their exact contents were not examined for this document.
* In the denoiser ([DIT] `CaptionEmbedder`): `y_proj_xattn` (Linear 4096→3072, SiLU) gives the
  tokens cross-attention reads; `y_proj_adaln` (Linear 4096→768) gives the caption part of the
  condition — but in the published inference path it is applied to a **learned row of
  `null_caption_embedding`** (the second to last row for a conditional pass, the last for an
  unconditional one), not to the prompt (`caption_drop_single_token`, called whenever a
  `caption_dropout_mask` is passed, which inference always does).
* Chunk-wise prompting: each chunk carries its own caption, and cross-attention of a chunk reads
  only its own caption's tokens ([DIT] `cross_attention` with per-chunk `cu_seqlens`; [GEN]
  `y_chunk`).

### 3.3 Denoiser

From [CFG] `model_config` and [CKPT] shapes, for 4.5B:

| Quantity | Value | Source |
|---|---|---|
| layers | 34 | `num_layers` |
| width | 3072 | `hidden_size` |
| feed-forward width | 12288, **GELU, not gated** | `ffn_hidden_size`, `gated_linear_unit: false`, `linear_fc1.weight` is [12288, 3072] |
| query heads / key-value groups / head width | 24 / 8 / 128 | `num_attention_heads`, `num_query_groups`, `kv_channels` |
| latent channels in and out | 16 | `in_channels`, `out_channels` |
| patch (time, height, width) | 1, 2, 2 | `t_patch_size`, `patch_size` |
| condition width | 768 = 3072 × 0.25 | `cond_hidden_ratio` |
| LayerNorm epsilon | 1e-6 | `layernorm_epsilon` |

The paper's Table 2 lists the 4.5B FFN activation as "GLU" ([PAPER] Table 2); the published
configuration and weights (`gated_linear_unit: false`, fc1 of 12288 rows rather than 24576)
show a plain GELU, which this replication follows. The 24B model is gated (SwiGLU) ([CFG] 24B).

**Embeddings** ([DIT] `VideoDiTModel`):
* `x_embedder`: `Conv3d(16, 3072, kernel = stride = (1, 2, 2), bias = False)`; tokens are ordered
  time-major `(T H W)`.
* `t_embedder`: sinusoidal features of `1000 · t` (cosines then sines, 128 frequencies
  `10000^(-i/128)`, 256 features), then Linear 256→768, SiLU, Linear 768→768. `t` is the
  flow-matching time, **one per chunk** (`t` has shape `(N, denoising_range_num)`).
* The condition of each chunk is `t_embedder(t) + y_proj_adaln(...)`.
* Rotary embedding `rope` ([DIT] `LearnableRotaryEmbeddingCat(dim = 128, in_pixels = False)`):
  **learnable** bands, `rope.bands` [16] initialised as `10000^(-i/16)`; coordinates are the time
  index, and the height and width indices **centred** on the frame and rescaled to a reference
  area of 16×16 tokens (`rescale = sqrt(H·W/256)`, an axis of `f` tokens stretched to
  `f/rescale - 1`); the table is `(tokens, 3 × 16)` sines and cosines, axis-major. It rotates
  the first 96 of the 128 features of each head, pairing feature `i` with `i + 48`
  (flash-attn's non-interleaved `apply_rotary_emb`). The table is computed over all frames
  including earlier clean ones and only its last rows used, so the time coordinate of a window
  continues from the frames before it. The paper calls it "a learnable 3D RoPE, in which the
  base frequency is learnable" ([PAPER] §2.2.2).

**One transformer layer** ([DIT] `TransformerLayer`, `FullyParallelAttention`, `CustomMLP`):
1. `linear_qkv.layer_norm` (a standard LayerNorm), then four bias-free projections: `q` (3072),
   `qx` (the cross-attention query, 3072), `k` and `v` (1024 = 8 groups × 128).
2. Self-attention: QK-norm (`q_layernorm`, `k_layernorm`: LayerNorm over the 128 features of a
   head), rotary embedding, grouped-query attention over the tokens, with **block-causal**
   masking between chunks (§3.4).
3. Cross-attention **in parallel** from the same normalized input ("Parallel Attention Block",
   [README] §2, [PAPER] §2.2.2): `qx` with `q_layernorm_xattn`; keys and values from
   `linear_kv_xattn` (3072→2048) applied to the projected caption tokens, whose rows are, for
   each of the 8 groups, 128 key rows then 128 value rows; `k_layernorm_xattn`; no rotary.
4. The two outputs are concatenated and projected by `linear_proj` (6144→3072). The reference
   rearranges the concatenation as `(n hn hd) -> (hn n hd)` with `n = 2`, `hn = 8`
   ("hardcoded to align with TP8 training"), so the projection's input columns run, for each of
   8 groups of three heads, self-attention then cross-attention.
5. **Gating only** ("Softcap Modulation", [PAPER] §2.2.2: "since we adopt QK-Norm … we remove
   the input modulation of adaLN"): `ada_modulate_layer` = SiLU then Linear 768→6144 on the
   chunk's condition, `tanh` (soft cap 1.0), split into `gate_msa` and `gate_mlp`. Each token
   uses its own chunk's gates.
6. `x = self_attn_post_norm(attn · gate_msa) + x`.
7. MLP: `mlp.layer_norm`, `linear_fc1` (3072→12288, no bias), exact GELU, `linear_fc2`
   (12288→3072, no bias); `x = mlp_post_norm(mlp · gate_mlp) + x` — the "Sandwich
   Normalization in FFN" of [PAPER].

The QK-norms, post-norms and the final norm are `FusedLayerNorm` with `apply_layernorm_1p:
true` ([CFG]): **their stored weight is an offset from one** (`weight + 1` is applied).

**Output**: `videodit_blocks.final_layernorm` (also 1p), `final_linear` (3072→64, no bias),
and the inverse patch rearrangement `(T H W)(pT pH pW C) -> C (T pT)(H pH)(W pW)`. The output is
the flow-matching **velocity** `dx/dt = x1 - x0` (clean minus noise), with
`x_t = (1 - t) x0 + t x1` ([PAPER] eq. 1–2): `t = 0` is noise and `t = 1` is clean.

Precision: most weights are stored in bfloat16, the embedders, norms of attention, post-norms
and the final layers in float32 ([CKPT] dtypes; [DIT] `_high_precision_promoter`).

### 3.4 Block-causal attention and the key range

"Magi-1 employs full attention within each chunk and causal attention across chunks"
([PAPER] §2.2.2). In the reference each chunk's queries attend to a contiguous range of key
chunks ending with its own ([GEN] `generate_noise2clean_kvrange`): with
`noise2clean_kvrange = [5, 4, 3, 2]` and `clean_chunk_kvrange = 1` ([CFG]), a chunk in the first
quarter of its denoising steps attends to the 5 most recent chunks (itself included), then 4,
3 and 2, and a clean chunk (written into the key/value cache) to itself only. The paper notes a
fixed key range keeps the cost linear in video length ([PAPER] §4).

### 3.5 Chunk-wise autoregressive schedule

From [GEN] (`generate_sequences`, `get_timestep`, `integrate`) and [CFG] `runtime_config`:

* A chunk is `chunk_width` = 6 latent frames (24 video frames at the 4× temporal compression,
  matching "chunks of 24 frames", [PAPER] Fig. 1).
* Every chunk passes through `num_steps` = 64 steps over the time grid
  `t_k = u / (3 - 2u)`, `u = (k/64)^2` (a squared uniform grid through the SD3-style shift with
  `shift = 3`, written for the "0 noise, 1 clean" convention).
* At most `window_size` = 4 chunks are denoised together; each chunk starts
  `64 / 4 = 16` steps after the previous one, so at global step `g` chunk `c` is at its own
  step `g - 16c`. The earliest chunk of the window is always the cleanest; when it reaches step
  64 it leaves the window (is decoded and emitted), and the next chunk enters. `C` chunks take
  `16 · (C + 3)` forward passes.
* Integration is Euler: `x += v · (t_{s+1} - t_s)` per chunk.
* The first step of each stage also runs the just-finished chunk at `clean_t = 0.9999` to write
  its keys and values to the cache ([GEN] `fwd_extra_1st_chunk`).
* Classifier-free guidance for the base model runs three passes and mixes them per chunk with
  time-dependent scales `prev_chunk_scales` and `text_scales` over `cfg_t_range` ([DIT]
  `forward_3cfg`, `forward_dispatcher`, [CFG]).

The paper writes the per-chunk constraint as `t_i < t_j` for `i < j` ([PAPER] §2.2.1) in the
same formula that defines `t = 1` as clean, which would make earlier chunks noisier; the
reference schedule ([GEN]) makes earlier chunks cleaner, as the paper's prose says, and this
replication follows the code.

### 3.6 Distillation (later stage)

Shortcut distillation trains one model for step budgets of 64, 32, 16 and 8 ([README] §2); the
distilled model adds `t_embedder(step size)` to the timestep embedding ([DIT]
`get_embedding_and_meta`, `distill_dt`). Not part of the target base model.

## 4. What the framework has, and what this stage added

| Part | Framework before this stage | This stage |
|---|---|---|
| 3-D convolution, causal in time | 1-D and 2-D layers, each with its own copy of the weighted-sum operator | `ConvolutionLayerFeatures.convolution3d`, `causalConvolution3d`; the 1-D, 2-D and 3-D layers now share one N-axis `convolutionOperator` |
| 3-D transposed convolution | 1-D only, with its own copy of the looped weighted sum | `convTranspose3d`, `causalConvTranspose3d`; the 1-D and 3-D layers now share one N-axis `convTransposeOperator` |
| Spatio-temporal patch embedding and its inverse | 1-D patchify in a PDSL asset | `patchEmbedding3d` (exactly a 3-D convolution of kernel = stride), `patchUnembedding3d` |
| 3-axis rotary embedding | 1-D RoPE with explicit angle tables; a CLAP2-specific 2-D table | `RotationFeatures.axialRotaryAngles` (any number of axes, offset and rescaled coordinates, learnable bands) |
| Block-causal (chunk) attention mask | token-causal and per-key masks only | `SequenceAttentionFeatures.chunkCausalLogitMask` with per-chunk lookback |
| Attention with an arbitrary additive mask; GQA at sequence level | PDSL SDPA (key mask + causal flag), no GQA in sequence attention | `scaledDotProductAttention(q, k, v, mask)`, `groupedQueryHeads` |
| LayerNorm as a computation; zero-centred LayerNorm | layer form only | `NormalizationLayerFeatures.norm(input, size, groups, weight, bias, eps)`, the computation the norm layer applies; LayerNorm is one group over the last axis (the 1p form is `cp(w).add(1.0)`) |
| SiLU / exact GELU as computations | layer form only | `ActivationFeatures.silu(CollectionProducer)`, `geluErf(CollectionProducer)` |
| Chunk-wise staggered noise schedule | samplers take one scalar `t` per step | `ChunkDenoisingSchedule`, whose time grid is `DistributionShift.schedule` of the Flux shift with a squared spacing |
| Denoiser layer, conditioning, embeddings | — | `org.almostrealism.ml.magi.Magi1Denoiser`, `Magi1Config` |
| Checkpoint key mapping | `StateDictionary` reads safetensors (sharded) by name | `Magi1Config.checkpointShapes()` names all 898 published tensors with their shapes; layout conversions (1p norms, grouped `linear_proj` columns, interleaved `linear_kv_xattn` rows) happen inside the graph |
| Sampler with per-chunk times, KV cache across windows | `DiffusionSampler` (scalar `t`), KV caches for language models | later stage |
| Flow-matching Euler step, three-pass CFG mixing | DDIM / ping-pong strategies | later stage |
| ViT VAE, T5-XXL encoder | transformer blocks, T5Gemma encoder (different architecture) | later stages |

## 5. Stage 1 results

### 5.1 General layers (engine/utils `layers.test`)

`Convolution3dTest`, `ConvTranspose3dTest` and `PatchEmbedding3dTest` check each layer's shape,
a hand-worked case, agreement with a host-side reference of the PyTorch semantics (strided,
padded, multi-channel, with bias), causality in time (changing input frame `d` leaves every
earlier output frame bit-identical), determinism, and the patch round trip
(`patchUnembedding3d(patchEmbedding3d(x)) == x` with copying filters).

Measured at realistic sizes on the development host (Apple M1 Ultra, 128 GB unified memory,
default backend), cold compile:

| Layer | Size | Wall | Compile | Kernels | Largest kernel source | Peak tracked device memory |
|---|---|---|---|---|---|---|
| `causalConvolution3d` | 64→64 ch, 3×3×3, 8×32×32 | 0.59 s | 78 ms | 2 | 244 k chars | 67 MB |
| `causalConvTranspose3d` | 64→64 ch, 3×4×4, stride 2, 4×16×16 → 8×32×32 | 1.30 s | 375 ms | 2 | 1.14 M chars | 7 MB |
| `patchEmbedding3d` | 16 ch 6×32×32 → 1536 tokens × 3072 | 1.03 s | 76 ms | 2 | 23 k chars | 74 MB |
| `patchUnembedding3d` | 1536 × 64 → 16×6×32×32 | 29 ms | 6 ms | 1 | 1.3 k chars | 58 MB |

The first form of the transposed convolution unrolled the whole 48-element filter window in the
loop body of its weighted sum, giving a 7.5 M-character kernel that took 2.4 s to compile; it now
loops natively over input channel, filter depth and filter height and unrolls only the filter
width (§6 records the remaining size).

### 5.2 Schedule (engine/ml `ChunkDenoisingScheduleTest`)

A hand-worked case (3 chunks, 4 steps, window 2), the published time grid (`t_32 = 0.1` exactly
for 64 steps and shift 3), the published window example (8 chunks, window 4: windows start at
chunks 0,0,0,0,1,…,7 and end at 1,…,8,8,8,8), and over several configurations: an earlier chunk is
never noisier, the window never exceeds its size, each chunk is released exactly once at the step
that makes it clean, and its step sizes sum to the whole grid.

### 5.3 Denoiser

`Magi1Denoiser.layer(...)` builds one transformer layer as the framework's usual block
composition: a `SequentialBlock` with two residual branches (`accum`), each of two
`CellularLayer` stages — the parallel self- and cross-attention (from one LayerNorm), the gated
and post-normalized attention projection; the feed-forward input (LayerNorm, projection, exact
GELU), the gated and post-normalized feed-forward output. `Magi1Denoiser.velocity(...)` is the
whole denoiser for a window: `patchEmbedding3d` (the published `x_embedder` is exactly a 3-D
convolution of kernel = stride), the layers, the final zero-centred LayerNorm and projection,
and `patchUnembedding3d`.

`Magi1DenoiserTest`, on small synthetic weights with every structural feature of the published
model (grouped key/value heads, a partial 3-axis rotary embedding, QK-norm, parallel
cross-attention, soft-capped gating, sandwich norms; width 128, 2 heads of 64 in 1 group, two
chunks of 6 frames of 4×4 tokens):

* one block maps 192 tokens to 192 tokens of the model width; a stack of two blocks maps the
  latent to a velocity of the latent's shape; outputs are finite and repeat exactly;
* changing the latent of the second chunk leaves the first chunk's velocity bit-identical and
  changes the second chunk's (block-causal attention through two layers);
* with a lookback of one chunk, changing the first chunk leaves the second unchanged, while
  without a lookback it changes it (the key range of §3.4);
* changing one chunk's noise level changes that chunk's velocity; changing an attended caption
  token changes the velocity, changing a caption token the mask excludes does not.

`SpatioTemporalAttentionTest` checks the general pieces on their own: a hand-worked axial angle
table (offset, centred and rescaled axes), that axial rotation preserves norms and depends only
on coordinate differences, a hand-worked block-causal mask with per-chunk lookback, that chunks of
one token are exactly the token-causal mask (the same computation), and masked grouped-query
attention (a later chunk does not change an earlier chunk's output).

One block at the published width (3072 wide, 24 heads in 8 groups, feed-forward 12288) on
synthetic weights, one chunk of 6 latent frames of 32×32 (1536 tokens, a 256×256 video) and 64
caption tokens, cold (`Magi1BlockMeasurementTest`, same host): **8.1 s wall, 0.85 s compile,
55 kernels, largest kernel 1.68 M source characters, peak tracked device memory 4.0 GB, peak
process footprint 7.0 GB**.

### 5.4 Checkpoint key mapping and parity

`Magi1DenoiserTest.publishedKeyMapping` checks that the mapping names exactly the 898 published
tensors totalling 4,459,898,128 parameters, with the published shapes of every kind of weight.
`Magi1BlockParityTest` compares layer 0, the condition, the caption projection and the rotary
table against reference activations from a fixture produced on a host with the weights
(`engine/ml/scripts/dump_magi1_block_reference.py`, instructions in `engine/ml/scripts/README.md`);
without the fixture it is skipped with a message naming the script. **No fixture has been
produced yet; parity is unverified.**

## 6. Gaps found, and honest status

**Proven by tests in this stage:** the general layers of §5.1 against host references; the
schedule of §5.2 against the published examples; the denoiser's structure, masking and
conditioning on synthetic weights (§5.3); the key mapping's names, shapes and parameter count
against the published checkpoint headers (§5.4).

**Not proven:** numerical parity with the published model. The parity test and its fixture
script exist, but no fixture has been produced (agent hosts cannot download the weights, and
the reference implementation needs a CUDA GPU). Until it passes, details read from the
reference code — the 1p offsets, the grouped `linear_proj` columns, the interleaved
`linear_kv_xattn` rows, the rotary coordinate rescaling and pairing — are implemented as read but
unconfirmed numerically. The dump script itself has not been run.

**Not implemented in this stage:** the key/value cache of clean chunks (the whole window,
including context chunks, is attended in one pass, which the cache only accelerates);
per-chunk captions (one caption is shared by all chunks of a window); classifier-free guidance;
the distilled model's step-size embedding; batches of more than one video; the VAE and the text
encoder.

**Framework gaps found, with evidence:**

1. *Producer graphs with shared subgraphs.* The first form of the denoiser composed a whole
   layer as one `CollectionProducer` graph. A probe of stacked "LayerNorm → four projections
   summed → LayerNorm + residual" at 192×128 took 0.97 s at depth 1, 1.6 s at depth 2, 220 s at
   depth 3 (with only 0.2 s compiling) and over 12 minutes at depth 4. Three traversals treat the
   graph as a tree: `ProcessArgumentMap` walked every path, including beneath nodes that are
   already kernel arguments (**fixed in this stage**: depth 3 fell to 64 s; covered by
   `ProcessArgumentMapSharingTest`); evaluation re-runs an isolated result for every kernel that
   reads it, recursively, which also overflowed the thread stack; and `isConstant` is not
   memoized. The denoiser is therefore composed as blocks, one kernel group per stage, which
   works. Tracked as a follow-up together with the existing task on isolated sub-computations
   evaluated once per parent.
2. *Expansion width overflow.* `ParallelProcessContext` multiplied nested expansion widths with
   `Math.multiplyExact`, and optimizing two stacked layers threw `ArithmeticException`.
   **Fixed in this stage** (the product saturates; `ExpansionWidthTests`).
3. *Attention memory* (§7): scores are materialized; the published resolution needs tiled,
   online-softmax attention. Tracked as a follow-up.
4. *Sampling* with a per-chunk time vector (§8, stage 2). Tracked as a follow-up.
5. *Kernel size*: the transposed convolution's largest kernel is 1.14 M characters (each
   unrolled term carries the spread-and-pad conditional of its input read), and one stage of the
   published-width block is 1.68 M characters. Tracked as a follow-up for the transposed
   convolution; the block's attention stage should be examined with the profile analyzer when
   the parity fixture exists.
6. The CLAP2 audio encoder builds its own two-axis rotary table; it should route through the new
   general `axialRotaryAngles`. Tracked as a follow-up.

## 7. Device memory at the smallest size

Weights of the 4.5B denoiser: 4.46 G parameters — **17.8 GB in float32**, 8.9 GB in 16-bit.
The VAE adds about 0.6 G parameters (2.5 GB float32) and the T5-XXL encoder about 4.8 G
(19 GB as published; it can run on the CPU once per prompt, as the reference does).

Activations, per forward pass, at the published default 720×720 ([CFG]): a 90×90 latent gives
45×45 = 2025 tokens per latent frame and 12,150 per chunk. A full window is 4 chunks of queries
(48,600 tokens) over up to 5 chunks of keys (60,750). A token tensor is 48,600 × 3072 × 4 B =
0.6 GB and the FFN hidden state 2.4 GB; but **materialized attention scores** would be
24 heads × 48,600 × 60,750 × 4 B ≈ **283 GB per layer**. Even one chunk against itself is
24 × 12,150² × 4 B = 14 GB. The framework's sequence attention materializes scores, so the
published resolution needs memory-efficient (tiled, online-softmax) attention before it is
feasible on any host. At 256×256 (1536 tokens per chunk), a full window's scores are
24 × 6,144 × 7,680 × 4 B = 4.5 GB per layer — feasible on the 128 GB development host with the
float32 weights (17.8 GB), and on 24–32 GB devices only with 16-bit weights and one chunk at a
time.

Framework hosts: the development host for this stage is an Apple M1 Ultra with 128 GB of unified
memory (GPU through Metal or OpenCL); the reference's recommended single device is a 24 GB GPU
([README]).

## 8. Stages that follow

1. **Denoiser completion and parity** — produce the fixture on a GPU host and pass
   `Magi1BlockParityTest`; then whole-model parity of one forward pass (all 34 layers).
2. **Sampling** — `DiffusionSampler`, which owns every sampling loop, generalized so that
   `SamplingStrategy` and `DiffusionModel` carry a time per chunk (they carry one scalar `t`
   today) and driven by `ChunkDenoisingSchedule`, not a separate MAGI-specific loop; Euler flow-matching
   steps, the key range of §3.4 as the lookback, a key/value cache of clean chunks, and the
   three-pass classifier-free guidance of §3.5.
3. **Video autoencoder** — the ViT VAE of §3.1: patch embedding (`patchEmbedding3d` with
   (4, 8, 8)), learned positional tables with resizing, 24 transformer blocks each side, the
   final symmetric-padded `convolution3d` of the decoder, spatial tiling with overlap blending,
   and the 0.18215 latent scale; parity against the published VAE.
4. **Text encoder** — T5 v1.1 XXL encoder (relative position buckets, gated-GELU FFN, RMSNorm,
   SentencePiece tokenizer) with the special tokens and per-chunk captions; parity of
   embeddings.
5. **Memory and speed** — memory-efficient attention for the published resolution, 16-bit
   weight storage, and window-at-a-time scheduling.
6. **Distilled and quantized variants**, and the 24B model (SwiGLU, `half_channel_vae`,
   `x_rescale_factor` 0.1).
