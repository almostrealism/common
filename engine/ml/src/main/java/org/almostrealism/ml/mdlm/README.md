# Masked diffusion language model (MDLM)

A diffusion language model generates text by repeatedly denoising a whole sequence rather than
emitting one token after another: it starts from a sequence of mask tokens and, over several steps,
replaces masked positions with tokens predicted by a **bidirectional** transformer that sees every
position at once. This package replicates one published model of that kind. This document records
the choice of model, the design, where every structural detail came from, what has been proven, and
what comes next.

Classes:

| Class | Role |
|---|---|
| `MaskedDiffusionConfig` | Architecture, released configuration, and the checkpoint key mapping (published name → shape). |
| `MaskedDiffusionLanguageModel` | The denoiser, a `Model` built from `/pdsl/masked_diffusion_lm.pdsl`; also a `DiffusionModel`. |
| `MaskedDiffusionSamplingStrategy` | The reverse process (SUBS parameterization, ancestral unmasking, noise removal), a `SamplingStrategy` for `DiffusionSampler`. |

## 1. Choice of model

Criteria (from the task): weights and reference code published under a licence that permits this
work; the architecture documented well enough to replicate without guessing; a small variant exists.

Sources were read directly (model cards, `config.json`, reference code, the safetensors header of the
checkpoint); nothing below is from memory. Pinned revisions:

| Source | Revision |
|---|---|
| Hugging Face `kuleshov-group/mdlm-owt` | `d0958fa851335ece6c15260ce0025f030673c0fb` <!-- temporary-identifier-ok: pinned upstream revision --> |
| GitHub `kuleshov-group/mdlm` | `22cd7e54c2f27c21971297ca6186c26896de8bb8` <!-- temporary-identifier-ok: pinned upstream revision --> |
| Hugging Face `GSAI-ML/LLaDA-8B-Base` | `0f2787f2d87eac5eed8a087d5ecd24277e6255b2` <!-- temporary-identifier-ok: pinned upstream revision --> |
| GitHub `ML-GSAI/LLaDA` | `9182493720ed723ef8031210d85959364e51cbe0` <!-- temporary-identifier-ok: pinned upstream revision --> |

| Candidate | Weights / code licence | Sizes released | Documentation | Verdict |
|---|---|---|---|---|
| **MDLM** (Sahoo et al. 2024, arXiv 2406.07524), `kuleshov-group/mdlm-owt` | Model card `license: apache-2.0`; code repository Apache-2.0 | One checkpoint, 169,627,250 F32 weights (about 130M without the embedding tables) | `config.json`, `modeling_mdlm.py` and `configuration_mdlm.py` ship with the checkpoint; the training/sampling code (`diffusion.py`, `noise_schedule.py`, `configs/config.yaml`) is in the repository | **Chosen**: meets all three criteria |
| LLaDA-8B (Nie et al. 2025), `GSAI-ML/LLaDA-8B-Base` | Hub tag MIT; the repository README states the 8B models are MIT; the GitHub repository has no LICENSE file | 8B only (the organisation also publishes LLaDA-1.5 and iLLaDA 8B, and MoE models) | Full `config.json` (d_model 4096, 32 layers/heads, SwiGLU, RMSNorm, RoPE θ 500000, mask id 126336), `modeling_llada.py`, `generate.py` with low-confidence remasking | No small variant; recorded as the follow-up target (section 7) |
| LLaDA-MoE-7B-A1B, LLaDA2.0-mini-preview | Model cards `license: apache-2.0` | 7B total / 1.4B active; 16B total MoE | Model cards; MoE routing would need its own stage | No small dense variant |
| SMDM (Nie et al. 2024), `nieshen/SMDM` | Code (`ML-GSAI/SMDM`) Apache-2.0; the Hub repository states **no licence** for its checkpoints | 19M … 1B | `lit_gpt` configs (e.g. `Diff_LLaMA_19M`: 8 layers, width 384, 6 heads, vocab 32000 + mask) | Weights licence not stated: fails the first criterion |
| Dream-v0-Base-7B | Model card `license: apache-2.0` | 7B only (28 layers, width 3584, mask id 151666) | Full config | No small variant |
| SEDD small (Lou et al. 2023) | Code MIT; model card states no licence | Small | Score-entropy parameterization, not mask-and-unmask | Different family; weights licence not stated |

MDLM is the only candidate that meets every criterion: Apache-2.0 weights and code, a ~130M model,
and reference code that is complete enough that every structural detail below is read from it.
LLaDA has the better-known sampler (low-confidence remasking) but only 8B checkpoints; it is the
natural second model once this one has parity (section 7).

## 2. The forward (noising) process and schedule

* Absorbing-state (masking) process: each token of the clean sequence is independently replaced by
  the mask token with probability `move_chance(t)`, and a masked token stays masked
  (`diffusion.py` `q_xt`, lines 575–586).
* The mask token is an extra vocabulary entry: GPT-2 has no mask token, so the reference sets
  `mask_index = vocab_size` and enlarges the vocabulary by one (`diffusion.py` lines 85–90). The
  checkpoint's `config.json` has `vocab_size: 50258`, so the mask id is **50257**, the last row of
  `vocab_embed.embedding` and the last column of `output_layer.linear`.
* Schedule: `LogLinearNoise(eps=1e-3)`, total noise `σ(t) = -log1p(-(1 - eps) t)`, so
  `move_chance = 1 - exp(-σ) = (1 - eps) t` (`noise_schedule.py` lines 129–144; training path
  `diffusion.py` line 864).
* In the sampler the noise level is used directly as the masking probability: the reference's
  `_ddpm_caching_update` uses `move_chance_t = t`, `move_chance_s = t - dt` (`diffusion.py`
  lines 592–610). `MaskedDiffusionSamplingStrategy` therefore treats `t` as the probability that a
  position is masked; `addNoise` is `q_xt` with that probability.

## 3. The denoiser

Every detail is from `modeling_mdlm.py` in the checkpoint snapshot (line numbers of that file) and
the checkpoint's `config.json`; the names and shapes are those of the checkpoint's safetensors
header, recorded in `src/test/resources/mdlm/mdlm-owt-tensors.txt`.

| Detail | Value | Source |
|---|---|---|
| Width, depth, heads, conditioning width | 768, 12, 12, 128 | `config.json` (`hidden_dim`, `n_blocks`, `n_heads`, `cond_dim`) |
| Context | 1024 | `config.json` `model_length` |
| Time conditioning | **false** — σ is replaced by zero | `config.json` `time_conditioning`; `DITBackbone.forward` lines 385–388 |
| Embedding | `vocab_embed.embedding [50258, 768]`, plain lookup | `EmbeddingLayer`, lines 315–325 |
| Conditioning vector | `c = silu(sigma_map(σ))`; `sigma_map` = 256 sinusoid features `[cos(σ f), sin(σ f)]`, `f_i = exp(-ln(10000) i / 128)`, then `Linear(256,128)`, SiLU, `Linear(128,128)` | `TimestepEmbedder`, lines 165–211; line 393 |
| LayerNorm | weight only, no bias, `F.layer_norm` default eps 1e-5 | `LayerNorm`, lines 140–150 |
| Block modulation | `adaLN_modulation = Linear(128, 6·768)` chunked as shift, scale, gate (attention) then shift, scale, gate (MLP); `modulate(x) = x (1 + scale) + shift` | lines 256–258, 272–274; `modulate` lines 53–58, `modulate_fused` line 82 |
| Attention projections | `attn_qkv = Linear(768, 3·768, bias=False)`, rearranged `b s (three h d)`; `attn_out = Linear(768, 768, bias=False)` | lines 244–245, 279–282 |
| Rotary | per head, dim 64, base 10000, stored buffer `rotary_emb.inv_freq [32]`; non-interleaved (feature `i` pairs with `i + 32`); queries and keys only | `Rotary`, lines 88–137; flash-attention `apply_rotary_emb_qkv_` |
| Attention | **no causal mask** (`causal=False`), scale `1/sqrt(64)` | lines 296–297 |
| Residuals | `x + gate ⊙ branch` (no sigmoid) | `bias_dropout_add_scale`, line 26; used at lines 300–311 |
| MLP | `Linear(768, 3072, bias)`, GELU (tanh approximation), `Linear(3072, 768, bias)` | lines 249–252 |
| Output layer | LayerNorm, `adaLN_modulation = Linear(128, 2·768)` chunked shift, scale; `linear = Linear(768, 50258, bias)` | `DDitFinalLayer`, lines 327–346 |
| Output | raw logits; SUBS is applied outside the backbone | `MDLM.forward`, lines 417–460 |

The structure is defined once, in `/pdsl/masked_diffusion_lm.pdsl`, reusing the framework's existing
layers rather than new versions of them: the bidirectional `sequence_attention` of
`/pdsl/sequence_attention.pdsl` (the same layer the causal model uses as `sequence_attention_causal`
with its mask), and the `self_attention_sublayer_layernorm_modulated` /
`feed_forward_sublayer_layernorm_modulated` sublayers the audio diffusion transformer uses. Because
the checkpoint is not time-conditioned, `c` is the constant `silu(sigma_map(0))`, built once as a
producer from the `sigma_map` weights.

**Bidirectionality** is tested directly (`MaskedDiffusionLanguageModelTest.laterTokenChangesEarlierPosition`):
changing the last token changes the logits at position 0 — the opposite of the causal model's
`outputsDoNotDependOnContextLength`.

**Mask token**: handled as published — an ordinary embedding row on input, an ordinary logit on
output; its logit is removed and unmasked positions are carried over by SUBS in the sampler, as the
reference does.

## 4. Training objective (described, not implemented in this stage)

SUBS parameterization in continuous time (`config.yaml`: `parameterization: subs`, `T: 0`): draw
`t ~ U[eps, 1]` (`sampling_eps: 1e-3`), mask the clean sequence with `move_chance = 1 - exp(-σ(t))`,
run the denoiser, apply SUBS, and minimise `-log p_θ(x₀ | x_t) · σ'(t) / expm1(σ(t))` summed over
positions (`diffusion.py` lines 852–893). Only masked positions contribute, because SUBS gives an
unmasked position log-probability zero for its own token. With the log-linear schedule the weight is
`1/t` up to the `eps` correction, i.e. a reweighted masked-language-model cross-entropy.

## 5. Reverse sampling

Reference (`diffusion.py` `_sample`, lines 658–697; `config.yaml` lines 30–32: `predictor: ddpm_cache`,
`steps: 128`, `noise_removal: True`):

1. Start from all-mask (`_sample_prior`).
2. Timesteps `linspace(1, eps=1e-5, steps + 1)`; for each `t` with `s = t - (1 - eps)/steps`:
   * SUBS (`_subs_parameterization`, lines 261–277): add `-1e6` to the mask logit, log-softmax; at an
     unmasked position set every entry to `-1e6` except `0` at its own token.
   * `q_xs = p_x0 · (t - s)` for every token and `q_xs[mask] = s` (lines 605–606).
   * Draw `argmax(q_xs / (1e-10 - log(u + 1e-10)))` with one uniform `u` per position and token
     (`_sample_categorical`, lines 24–27) — a Gumbel-max draw: a masked position stays masked with
     probability `s/t` or takes a token from `p_x0`.
   * Unmasked positions are copied (`copy_flag`, lines 609–610).
3. Noise removal: one more denoiser evaluation and `argmax` of the SUBS output.

**Which positions unmask** is therefore random per position (not top-k by confidence as in LLaDA):
each masked position independently unmasks with probability `1 - s/t`.

Mapping onto the framework: `DiffusionSampler` owns the loop and `MaskedDiffusionSamplingStrategy`
supplies `getTimesteps` (`N` evaluations = reference `steps + 1`; the last step goes to `t = 0`, for
which `DiffusionSampler` passes no noise, which is the noise-removal step), `sampleInitialNoise`
(all-mask), `sampleNoise` (the uniform `u`, shape `(batch, seqLen, vocab)`), and `step` (SUBS +
draw + copy as one producer graph ending in `indexOfMax`). Two small, general extensions were made to
the sampler: `SamplingStrategy.sampleNoise` (default unchanged: Gaussian noise of the latent's shape)
so a strategy can draw the form of noise it consumes, and `DiffusionSampler.sample(start, seed, …)`
to run the whole schedule from a given start.

The reference's cache (reuse `p_x0` when a step changed nothing) is not replicated: without time
conditioning the recomputed distribution is identical, so the tokens are the same; it is an
optimization only.

**Prompt conditioning**: a prompt is given as unmasked tokens of the start sequence
(`DiffusionSampler.sample(start, seed, null, null)`); since unmasked positions are copied at every
step, the prompt is kept and the rest is filled in (`samplerIsReproducibleAndKeepsPrompt`). The
reference's semi-autoregressive generation of longer text (`sample_subs_guidance`) is a later stage.

### Where the host/device line is

* **Device** (one producer graph per call): the denoiser forward; SUBS; the transition scores; the
  Gumbel division; the per-position `argmax` that chooses which positions unmask and to what; the
  copy of unmasked positions; forward masking (`addNoise`).
* **Host** (orchestration only): `DiffusionSampler`'s loop over steps, computing the scalar schedule,
  filling the uniform noise tensor from a seeded `Random` (as every other strategy samples its noise),
  and the sampler's pre-existing NaN check. No host code reads token values or does arithmetic over
  positions or the vocabulary.

### Proven by tests (`src/test/java/org/almostrealism/ml/mdlm`)

| Test | What it shows |
|---|---|
| `MaskedDiffusionSamplingStrategyTest.stepUnmasksHandConstructedSelection` | With hand-constructed logits and noise, a step unmasks exactly the positions the rule selects, to the expected tokens, and keeps the masked and unmasked ones it should. |
| `…stepMatchesReferenceRule` | Every step of a schedule agrees exactly, position by position, with a host transcription of `_ddpm_caching_update` + `_sample_categorical`. |
| `…substitutionMatchesReference` | SUBS agrees with a host transcription of `_subs_parameterization`. |
| `…unmaskedSequenceIsFixedPoint` | A fully unmasked sequence is a fixed point of a step and of noise removal. |
| `…noiseRemovalTakesMostProbableToken` | Noise removal never chooses the mask, even when its logit is largest. |
| `…samplerIsReproducibleAndKeepsPrompt` | Through `DiffusionSampler`: same seed → same sequence, other seed → other sequence, no mask left, prompt kept. |
| `MaskedDiffusionLanguageModelTest.logitsMatchReferenceForward` | On synthetic weights under the published names, the denoiser's logits equal `MdlmReference`, a line-by-line host transcription of `DITBackbone.forward` (tolerance 1e-4 of the largest logit). |
| `…laterTokenChangesEarlierPosition` | Bidirectionality; the noise level is not read. |
| `MaskedDiffusionConfigTest.keyMappingMatchesPublishedCheckpoint` | The released configuration declares exactly the 131 published tensors with their shapes (169,627,250 weights). |
| `…syntheticSafetensorsCheckpointLoads` | A synthetic checkpoint in the published safetensors format and names loads through `StateDictionary` and builds the model. |
| `MaskedDiffusionParityTest` | Parity with real reference outputs (skipped with a message until the fixture exists; section 6). |

## 6. Checkpoint mapping and parity fixture

The published tensor names are used as they are; `MaskedDiffusionConfig.getWeightShapes()` is the
mapping, and `StateDictionary` reads the snapshot directory (`model.safetensors`) directly — no
conversion step.

To produce the parity fixture, on a host that can download the weights:

```bash
cd engine/ml/scripts
./generate_protobuf_python.sh               # collections_pb2.py, once
pip install torch transformers einops safetensors numpy protobuf
huggingface-cli download kuleshov-group/mdlm-owt --local-dir /data/mdlm-owt
huggingface-cli download gpt2 --local-dir /data/gpt2
python dump_mdlm_reference.py --model-dir /data/mdlm-owt --tokenizer /data/gpt2 --length 128
```

The default `--attention torch` mode runs the published model code on the CPU in single precision,
standing in for the two `flash_attn` functions it imports (non-interleaved rotary on q and k, and
unmasked scaled-dot-product attention) with exact PyTorch equivalents; `--attention flash` runs the
real `flash_attn` on CUDA in bfloat16, and the test then uses a bfloat16 tolerance. The dump goes
to the git-ignored `engine/ml/target/test-classes/mdlm-references` (about 80 MB); never commit it.
Then run the test with the weights and references declared:

```
mcp__ar-test-runner__start_test_run module:"engine/ml" test_classes:["MaskedDiffusionParityTest"]
    jvm_args:["-DAR_MDLM_WEIGHTS=/data/mdlm-owt", "-DAR_MDLM_REFERENCES=/path/to/mdlm-references",
              "-DAR_HARDWARE_MEMORY_SCALE=6"]
```

The test compares the logits, and — on the reference's own logits, so independent of the
denoiser's rounding — the SUBS log-probabilities, one ancestral step with the recorded uniform
values (exact token agreement) and the noise removal.

## 7. Measurements: one denoising step at the target configuration

`MaskedDiffusionStepProfileTest` (long-running, outside the CI pipeline; run with
`-DAR_LONG_TESTS=enabled -DAR_HARDWARE_MEMORY_SCALE=6`) builds the released configuration
(context 1024, batch 1) on synthetic weights and runs two denoiser evaluations (one ancestral step and
the noise removal) through `DiffusionSampler`, twice. Measured on an Apple-silicon agent host with
the default backend selection:

| Quantity | Value |
|---|---|
| Building synthetic weights and layers | 5.1 s |
| First sample (compilation + 2 evaluations + 2 steps) | 8.2 s |
| Second sample (2 evaluations + 2 steps) | 2.5 s (denoiser 1.53 s, steps 0.22 s) |
| Compilation and first-run overhead (difference) | ≈ 5.7 s |
| Denoiser forward, steady state | ≈ 0.77 s |
| Sampler step over `(1, 1024, 50258)` | ≈ 0.11 s |
| Distinct kernels compiled (operation sources in the profile) | 58 |
| Peak tracked device memory | 8.97 GB |
| Peak physical footprint | 12.2 GB |

Notes: the tracked memory was already 4.25 GB after the synthetic weights were created, against
0.68 GB for 170M single-precision weights; where that difference goes (the precision the backend
stores in, temporaries of the random initialization) was not investigated in this stage, and the
peak should be re-measured with the real checkpoint. Each step also materializes several
`(1, 1024, 50258)` tensors (logits, uniform noise), about 200 MB each in single precision.

## 8. Uncertainties

* The paper body was not read in detail (its HTML abstract page was); every structural detail above
  is taken from the released code and configuration instead, which are authoritative for this
  checkpoint.
* Numerical parity against the real checkpoint is not yet demonstrated: the fixture has to be
  produced on a host with the weights (section 6). Agreement with the host transcription of the
  reference forward pass on synthetic weights is demonstrated.
* `--attention torch` replaces `flash_attn` with equivalents written from its documented semantics;
  `--attention flash` exists to cross-check them on CUDA.

## 9. Stages that follow

1. **Parity on the real checkpoint** — produce the fixture, run `MaskedDiffusionParityTest`, and
   fix any discrepancy.
2. **Tokenizer and end-to-end generation** — reuse the framework's `ByteLevelBPETokenizer` with the GPT-2 vocabulary to encode a
   prompt and decode samples; a text-in/text-out generator built on `DiffusionSampler`.
3. **Sampling efficiency** — the `ddpm_cache` reuse, fewer materialized vocabulary-sized tensors per
   step, and measurements against the reference's 128 steps.
4. **Semi-autoregressive generation** (`sample_subs_guidance`) for sequences longer than the context.
5. **Training** — the SUBS objective of section 4 through `ModelOptimizer`.
6. **LLaDA** — a LLaMA-style bidirectional denoiser and a low-confidence remasking strategy as a
   second `SamplingStrategy` (top-k by confidence per block, semi-autoregressive blocks).
7. **Time conditioning** — `MaskedDiffusionConfig.timeConditioning` is carried but rejected by the
   model; supporting it means computing `c` from the step's noise level instead of a constant.
