---
status: in-progress
created: 2026-12-08
closed:
tracker: [8bf5cd11-dbcf-437a-973a-240c8e5dd7d3]
---

# Replicating the Qwen3-Omni audio captioner in PDSL

## Why this model

The goal is a model large enough to exercise a host with 512 GB of unified memory, that
pushes the PDSL language somewhere it has not been, and that is useful to the media side of
the platform. The candidates considered:

| Model | Licence | Size (fp32) | What it would add to PDSL | Media fit |
|-------|---------|-------------|---------------------------|-----------|
| Qwen3-Omni-30B-A3B-Captioner | Apache-2.0 | ~124 GB | sparse mixture-of-experts routing; a Whisper-style audio encoder; multimodal rotary positions | audio in, detailed caption out |
| MusicGen large | weights CC-BY-NC | ~13 GB | codebook-interleaved decoding, EnCodec (conv + LSTM + RVQ) | music generation |
| Whisper large-v3 | MIT | ~6 GB | encoder-decoder cross attention | speech transcription |
| ACE-Step | Apache-2.0 | ~14 GB | another diffusion transformer, much like the existing Stable Audio code | music generation |

The captioner is chosen. It is the only candidate that actually uses the memory: 48 decoder
layers × 128 experts, each with three 768 × 2048 projections, are about 29B parameters, and the
audio encoder adds about 0.6B. Mixture-of-experts routing is a genuine gap in the language
(nothing in `PdslBuiltins` selects among weights at run time; `stack` only repeats). And a
captioner fits the sample library work: it can describe each sample in prose, next to the CLAP
tags the platform already computes.

## The checkpoint (published `config.json`)

- No talker: `enable_audio_output` is false, so only the "thinker" is needed.
- Audio encoder: 128 mel bins, convolutional downsampling (hidden 480), 32 layers, width 1280,
  20 heads, FFN 5120, GELU, windowed attention (`n_window` 50, `n_window_infer` 800), projected
  to 2048.
- Text decoder: hidden 2048, 48 layers, 32 query heads and 4 key/value heads of width 128,
  QK-norm, RMSNorm eps 1e-6, rope theta 1e6 with interleaved multimodal sections [24, 20, 20],
  vocabulary 152064, untied output head. Every layer is a sparse MoE block: a router
  `[128, 2048]`, softmax, top-8, renormalized (`norm_topk_prob`), experts of width 768 with SiLU
  gating, and no shared expert.
- 16 safetensors shards, bf16.

## Phases

1. **Mixture-of-experts routing in PDSL** (this branch). A `mixture` statement that routes each
   token to the top-k members of a weight group and sums their outputs weighted by the router.
   The body is an ordinary layer body written against one expert (`e.gate_proj.weight`, ...),
   so the same construct serves any expert shape. It is lowered by gathering: each expert
   weight the body reads becomes a row of a stacked `[experts, ...]` tensor, selected by the
   top-k index, so a token touches only its k experts' weights. Pieces:
   - `WeightGroup.stacked(key)`: the named weight of every member, stacked on a new leading axis.
   - A top-k selection composed from `indexOfMax` and masking, as a graph.
   - `dense` accepting a weight producer, so a gathered weight can be projected through.
   - The `mixture` statement, the `top_k_router` built-in, and tests against a reference
     computed per expert.
2. **The text decoder** as `qwen3_moe.pdsl`: Qwen3's attention with the `mixture` feed-forward,
   loaded from the sharded checkpoint, checked against reference logits for a short prompt.
   Multimodal rotary positions reduce to ordinary positions for text-only input, so text
   generation can be validated before audio is wired in.
   Done so far:
   - The attention layers no longer assume the stream is heads × head_size wide.
   - `transformer_qk_norm_mixture` and `swiglu` added.
   - `Qwen3MoeConfig` with an explicit head size; `Qwen3` picks the model file through
     `Qwen3Config.pdslModel`.
   - Synthetic check: identical experts must reproduce `qwen3.pdsl`.
   - `engine/ml/scripts/qwen3_moe_reference.py`, a numpy transcription of the decoder over the
     memory-mapped shards. It continues "The capital of France is" with " Paris. True".
     `Qwen3OmniDecoderTest` compares the framework's top logits with it at every position.
3. **The audio encoder and mel front end**: 128-bin log-mel (the FFT is in `compute/time`),
   the convolutional downsampler, windowed attention layers, and the projection into the
   decoder's embedding space; then the multimodal rotary positions for audio tokens.
   - Encoder core done: `qwen3_omni_audio.pdsl` (mel frames to 2048-wide embeddings).
     - New built-ins: `conv2d` (with stride), `gelu_erf`, `sinusoids`, `add`.
     - Windows are the batch axis of the attention, with a key mask for the padding.
     - It matches `qwen3_omni_audio_reference.py` to about 1e-6.
   - Multimodal positions are not needed: for audio-only prompts the reference falls back to
     plain 1-D positions.
   - Whisper log-mel front end done: `SpectrogramFeatures.whisperLogMelSpectrogram`.
     - It needed a direct DFT for 400-sample windows (`dft`, used by `stft` for any size that is
       not a power of two) and the Slaney filterbank.
     - The spectrogram family moved out of `TemporalFeatures` into `SpectrogramFeatures`, which
       `TemporalFeatures` extends.
     - `Qwen3OmniAudioConfig.features` turns a 16 kHz waveform into the encoder's input.
     - The whole path from a waveform matches the reference to a few parts in a million.
4. **End-to-end captioning** of samples from the sample library, compared with the reference
   implementation's captions and logits, and timed on the large host.
   - `Qwen3OmniCaptioner` extends `Qwen3`. It feeds the encoder's rows in place of the prompt's
     `<|audio_pad|>` embeddings and decodes greedily until `<|im_end|>`. The prompt is the
     checkpoint's chat template.
   - `Qwen3Tokenizer.fromCheckpoint` reads the checkpoint's own tokenizer files.
   - `AutoregressiveModel.generate` runs a prompt and its continuation.
   - The features and the encoder compile together per clip length; the decoder compiles once.
   - `qwen3_omni_caption_reference.py` captions with numpy alone. The decoder reference now has
     a key/value cache, so generation costs minutes rather than hours.
   - `WaveData.mono(int)` low-passes before lowering the sample rate. Plain linear resampling
     folded content above 8 kHz into the mel bands.
   - `SampleCaptions` (studio/compose) captions a library into a JSON file and resumes where it
     stopped.

## Open questions

- Prefill: the PDSL decoders process one token per step, which is what the `mixture` lowering
  assumes (one routing decision per step). A batched prefill would gather per token.
- Argument limits, now answered: the experts did not fit. With every expert tensor a separate
  argument, a layer's `weightedSum` declared 131 arguments, and Metal accepts 29. Since the lazy
  `concat` stacking landed, the decoder test had failed this way, and CI does not run it.
  `StateDictionary.stackMembers` now lays out each layer's experts as rows of one collection
  (`Qwen3MoeConfig.stackExperts`), and `WeightGroup.stacked` reads that collection as one
  argument. Decoding runs at about 0.56 s per token on the large host.
