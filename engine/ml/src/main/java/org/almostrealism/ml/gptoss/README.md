# gpt-oss on the framework

This package replicates the open-weight gpt-oss language models: a decoder-only transformer whose
feed-forward stages are sparse mixtures of experts. The computation is the PDSL model
`/pdsl/gpt_oss.pdsl`; this package supplies its configuration (`GptOssConfig`), the reading of a
published checkpoint (`GptOssCheckpoint`) and the compiled decoder (`GptOss`).

Everything here is implemented from the published descriptions of the architecture: the model
card, the published `config.json` files, and the names, shapes and data types of the released
safetensors. No reference source code is copied into this repository.

## Licence

The reference implementation and the released weights are both published under the
**Apache License 2.0** (the model card declares `license: apache-2.0`; the reference repository
carries the Apache 2.0 licence text). Apache 2.0 permits use, modification and redistribution,
commercial or not, of the code and the weights, provided the licence and its notices are kept with
any redistribution and modified files are marked as changed; it grants a patent licence from the
contributors and gives no trademark rights. The weights repository also ships a short usage
policy; anyone distributing the weights or a derivative should read it alongside the licence.

This repository contains neither the weights nor any reference code. The committed parity fixture
(below) holds random weights; one made from the released weights is produced by the owner of a host
that has downloaded them and is never committed.

## The architecture as published

Two models share one architecture; they differ only in depth and in the number of experts.

| | gpt-oss-20b | gpt-oss-120b |
|---|---|---|
| layers (`num_hidden_layers`) | 24 | 36 |
| experts per layer (`num_local_experts`) | 32 | 128 |
| parameters (model card) | 21B, 3.6B active | 117B, 5.1B active |

Everything else is common to both `config.json` files:

- **Residual stream** `hidden_size` 2880; **vocabulary** 201088 (`o200k_harmony`); untied
  embeddings and output projection (`tie_word_embeddings` false, `lm_head.weight`).
- **Normalization**: RMSNorm before attention (`input_layernorm`), before the experts
  (`post_attention_layernorm`) and before the output projection (`model.norm`), epsilon 1e-5.
- **Attention**: 64 query heads and 8 key/value heads (grouped-query attention, 8 query heads per
  key/value head) of size 64, so the attention width (4096) is wider than the stream (2880). Every
  projection has a bias (`attention_bias` true). Each head has a learned **sink** logit
  (`self_attn.sinks`, one per head) that joins the softmax over the keys and carries no value, so a
  head can attend to "nothing".
- **Alternating attention**: `layer_types` alternates `sliding_attention` (even layers) and
  `full_attention` (odd layers). A sliding layer sees the last `sliding_window` = 128 tokens, the
  current one included; a full layer sees the whole sequence.
- **Position encoding**: rotary embedding (split-half pairing) with base `rope_theta` 150000,
  extended with **YaRN** (`rope_scaling`: factor 32, original context 4096, `beta_fast` 32,
  `beta_slow` 1, `truncate` false, so the ramp bounds are not rounded). YaRN's attention scaling,
  `0.1 ln(factor) + 1`, multiplies the rotary cosines and sines. `max_position_embeddings` is
  131072.
- **Mixture of experts**: a router (`mlp.router`, a linear layer with a bias) scores the experts;
  the 4 highest scores (`num_experts_per_tok`) are chosen and their gates are the softmax over the
  chosen scores alone. Each expert is a gated linear unit with biases whose gate and up
  projections are fused into one `gate_up_proj` whose output **interleaves** them (gate at even
  indices, up at odd). The gate is clamped above and the up projection on both sides at
  `swiglu_limit` = 7, the unit is `gate * sigmoid(1.702 * gate) * (up + 1)`, and `down_proj` (with
  a bias) returns to the stream.
- **Tokenizer and chat format**: the `o200k_harmony` byte-pair encoding, and the harmony response
  format, which the model card says the models must be used with. `bos` 199998, `eos` 200002
  (generation also stops at 199999 and 200012), `pad` 199999.
- **Released weights**: three safetensors shards. Attention, router, embeddings, norms and
  `lm_head` are bfloat16. The experts' projections are **MXFP4** (`quantization_config` mxfp4, the
  attention, router, embeddings and `lm_head` excluded): `*_blocks` `[experts, rows, cols / 32, 16]`
  unsigned bytes and `*_scales` `[experts, rows, cols / 32]` unsigned bytes, with bfloat16
  `*_bias` `[experts, rows]`.

### Details the published sources do not settle

- **The gate's sigmoid slope, 1.702**, is not a field of `config.json`. The published
  implementations fix it in code; `GptOssConfig.SWIGLU_ALPHA` records it as such.
- **The MXFP4 nibble order and E2M1 table** are not in the configuration. They are the Open
  Compute Project Microscaling (MX) definition — values 0, 0.5, 1, 1.5, 2, 3, 4, 6 and their
  negatives, the low four bits of each byte first, scale `2^(e - 127)` — which is how the published
  loaders read the blocks. A parity fixture made from the released weights is what confirms this
  reading; until one has been run, it is an assumption stated here.
- **`hidden_act` is `silu`** in `config.json`, yet the published experts compute the clamped
  `gate * sigmoid(1.702 * gate) * (up + 1)` described above; this replication follows the latter,
  and the parity test on the released weights is what decides it.
- **`initial_context_length` 4096** in `config.json` matches YaRN's original context; whether any
  other behaviour depends on it is not stated.

## Target: gpt-oss-20b

The smaller model is the target. Its architecture is the larger one's exactly (the two
configurations differ only in layer and expert counts), so everything proven on it carries over;
the model card says it runs in 16 GB of memory with its MXFP4 experts, which makes it the one that
can be run, profiled and compared on a single workstation; and its 32 experts keep the router and
mixture tests fast. gpt-oss-120b follows by configuration once memory permits.

## What the framework has, and what was added

| Part | Status |
|---|---|
| RMSNorm, residual stages, dense projections | Existing (`rmsnorm`, `accum`, `dense`). |
| Projection biases on q, k, v | Existing (`dense(w, b)` in attention). |
| Output projection bias | **Added**: the two-argument `dense(w, b)` now accepts producer operands (the form a member of a mixture or a weight group yields), and `attention_sink` passes `bo`. |
| Grouped-query attention | Existing in the attention layers; **added** to the llama2.c checkpoint loader and `llama2.pdsl` (see below). |
| Attention sinks | **Added**: `attend_with_sinks` and `attention_sink` in `attention.pdsl`, built from existing primitives: the sink column is appended to the scores (`concat_input`), the softmax runs over it, and the column is sliced away before the values are weighted. |
| Sliding-window attention | **Added** without a new primitive: a sliding layer gets key/value caches of `sliding_window` rows, which `cache_write` already addresses as a ring (`position mod rows`), and `causal_mask` already masks unwritten rows; the layer therefore attends to exactly its window. |
| Alternating layer types | **Added**: a PDSL weight group can be subscripted (`weights.model.layers[i]`), so `gpt_oss` iterates over the layers in pairs; `GptOssConfig` rejects a `layer_types` that does not alternate strictly. |
| YaRN rotary embedding | **Added**: `RotationFeatures.computeYarnInvFreq`, `yarnConcentration`, `computeYarnRopeFreqs` and the seven-argument YaRN form of the PDSL primitive `rope_freqs`. |
| Top-k routing with a router bias | **Added**: `top_k_router(weights, bias, k, renormalize)`; the routing blocks (`TopKRoutingBlock`, `SequenceTopKRoutingBlock`) take an optional bias. The gate normalization over the chosen experts already existed. |
| Clamped SwiGLU expert over interleaved gate/up | **Added**: `clamped_swiglu` in `feed_forward.pdsl` and the PDSL primitive `clamp(min, max)`; the de-interleave is a reshape to `[hidden, 2]` and two column slices. |
| Mixture of experts | Existing (`mixture ... by top_k_router`, `PdslRoutedMember`, `WeightGroup.stacked`). |
| MXFP4 decoding | **Added**: `GgmlType.MXFP4` (its planes and `dequantize`), so GGUF MXFP4 tensors are read as `BlockQuantizedTensor`s; the safetensors arrangement (separate `_blocks` and `_scales`) is `BlockQuantizedTensor.mxfp4`, whose code plane is stored as `PlaneStorage.NIBBLES` and split into codes on the device, and dequantises with the same `GgmlType.MXFP4` arithmetic. |
| Checkpoint key mapping | **Added**: `GptOssCheckpoint`, a `StateDictionary` that owns the decoded experts, presents the published names, with each layer's stacked experts as numbered members that are views of one decoded tensor (so a mixture reads them in place), via `StateDictionary.restructured`. |
| Tokenizer (`o200k_harmony`) and harmony format | **Not yet**: a later stage. |
| Reading the released safetensors directly | The reader accepts every type the shards use: unsigned bytes (`U8`) for the MXFP4 blocks and scales, and bfloat16 (`BF16`) for the rest. **Gap**: in a shard too large for one mapping, a tensor longer than `FileMapping.WINDOW_STRIDE` (2<sup>30</sup> bytes) is read only if it happens to lie within one window, and the 20B embedding table and `lm_head` are each about 1.16 GB. No released shard has been read yet. |
| Holding the full model | **Gap**: decoded to 32-bit floats, gpt-oss-20b's experts alone are about 76 GB (the whole model about 84 GB), against 16 GB in MXFP4. Running the full model needs expert weights kept in a compact form and decoded inside the kernels that read them. |

### Grouped-query attention for the existing decoders

The llama2.c checkpoint format stores the key and value projections of a grouped-query model as
`[layers, kv_heads * head_size, dim]`. `Llama2Weights` now reads them with that shape, and
`llama2.pdsl` takes `settings.kv_heads` and slices each layer's projection with the key/value
width, so Llama-family checkpoints with fewer key/value heads than query heads load and run.
`TransformerConfig` rejects a head count that does not group evenly over the key/value heads.
With `kv_heads == heads` nothing changes, and the existing Llama tests pass unchanged.
`Llama2GroupedQueryAttentionTest` checks that a grouped checkpoint gives the same logits as the
equivalent multi-head checkpoint with each key/value head repeated.

## What the released weight format requires of the loader

1. **Unsigned bytes.** `*_blocks` and `*_scales` are `U8`, which the safetensors reader reads as
   the values 0 to 255.
2. **MXFP4 decoding.** 32 E2M1 values per 16-byte block and one E8M0 scale per block, decoded on
   the device. `BlockQuantizedTensor.mxfp4(...).dequantize()` does this; `GptOssCheckpoint.setup()` decodes each layer once into
   32-bit tensors it owns. That setup is part of the setup of a model built over the checkpoint
   (`WeightGroup` is a `Setup`, and `Model.addSetup` runs it), so it runs, optimized, when the
   decoder is compiled. Each decoded member weight carries its decoding into the
   `StateDictionary` view (`restructured`), so a group of the checkpoint (one layer, say) has the
   setup that decodes the experts it holds, and a block built over the group alone decodes them
   when it is compiled.
3. **bfloat16.** Everything else is bfloat16, which the reader already widens.
4. **Memory.** Decoding every expert to 32 bits does not fit a 16 GB device. Until expert weights
   can stay in a compact form, the full model needs a host with roughly 90 GB for the decoded
   weights, and the parity fixture uses a truncated decoder.
5. **Interleaved gate/up rows** are kept as published; the PDSL expert separates them.

## Tests

| Test | What it proves |
|---|---|
| `Llama2GroupedQueryAttentionTest` | Grouped-query llama2.c checkpoints load and equal the expanded multi-head model. |
| `GptOssCheckpointTest` | The published names map to the layout the model reads, on a synthetic checkpoint with the published names and shapes; every decoded expert weight equals the MXFP4 definition computed by hand, also when its blocks and scales are read from a safetensors file as unsigned bytes, and the setup of one layer's group decodes that layer's experts; misshapen tensors are reported; the published `config.json` is read and a non-alternating one rejected. |
| `GptOssBlockTest` | One layer: with zero query/key projections the attention output has a closed form, `n / (n + exp(sink)) * b`, which checks the sinks, a three-row window (`n = min(t + 1, 3)`) and a full layer (`n = t + 1`); a router bias that selects experts 1 and 3 with hand-computed gates; the clamped SwiGLU of two experts computed by hand from the decoded weights, with both clamps taking effect. |
| `GptOssModelTest` | A two-layer stack (sliding then full) through `GptOss`: finite logits of the vocabulary's size; replaying a sequence after a longer one has filled every cache row gives identical logits, so no position reads a later position's (or an expired) row; a token outside the window still reaches later positions through the full layer. |
| `GptOssParityTest` | The decoder's five highest logits at every position agree in token, order and value (within 5e-3) with the independent reference script's: on the committed fixture of random weights in every profile, or on the fixture `AR_GPT_OSS_FIXTURE` names. |
| `GptOssBlockProfileTest` | Cost of one layer at gpt-oss-20b's sizes (a long, high-memory measurement). |

## Parity fixture

`engine/ml/scripts/gpt_oss_reference.py` is a numpy transcription of the published description,
sharing no code with the framework.

The committed fixture, `engine/ml/src/test/resources/gptoss/parity`, is a two-layer decoder of
random weights at small sizes, written in the published names and types and then read back by the
script like any checkpoint. It shows that the framework and the transcription compute the same
decoder; it shows nothing about the released weights, which neither has read. To write it again:

```bash
pip install numpy safetensors ml_dtypes protobuf
cd engine/ml/scripts && ./generate_protobuf_python.sh     # collections_pb2.py
python3 gpt_oss_reference.py /path/to/synthetic --synthetic 7 \
    --ids 3 17 5 11 2 19 7 13 --fixture ../src/test/resources/gptoss/parity
```

On a host with the released weights, make a fixture from them the same way:

```bash
huggingface-cli download openai/gpt-oss-20b --include "*.safetensors" "config.json" \
    --local-dir /path/to/gpt-oss-20b
python3 gpt_oss_reference.py /path/to/gpt-oss-20b --layers 2 \
    --ids 12194 11 1495 553 290 --fixture /path/to/gpt-oss-20b-parity
```

The fixture holds the first `--layers` layers (an even number, so both attention types appear),
the embeddings, the final norm and `lm_head` under their published names, as StateDictionary
protobuf shards. That format has no field for bytes, so the MXFP4 bytes are written as 32-bit
floats, like every other tensor. A two-layer fixture is
about 8 GB on disk and needs a few times that in memory to write. Then run the test where the
fixture is:

```bash
AR_GPT_OSS_FIXTURE=/path/to/gpt-oss-20b-parity AR_HARDWARE_MEMORY_SCALE=7 \
    mvn test -pl engine/ml -Dtest=GptOssParityTest
```

Do not commit a fixture made from the released weights. If the directory `AR_GPT_OSS_FIXTURE` names
is missing any of `config.json`, `weights/` and `reference.json`, the test fails with a message
saying which. The script has not been run on the released weights yet; that is part of the next
stage.

## Cost of one layer at the target sizes

`GptOssBlockProfileTest` builds one full-attention layer at gpt-oss-20b's sizes (2880-wide
stream, 64/8 heads of 64, 32 experts of 2880, 4096 cache rows) on synthetic weights and records:

| Measure | Value |
|---|---|
| Decoding both layers' MXFP4 experts (`GptOssCheckpoint.setup()`, measured apart) | 246 ms |
| Compiling the layer (`Model.compile`, measured without the decoding) | 289 ms |
| First token (includes building each kernel on first use) | 858 ms |
| Each later token | 14 ms |
| Forward steps in the compiled operation list (`MemorySharingRegime`) | 73 |
| Operation nodes in the saved profile (`results/gpt_oss_block.xml`) | 1891 (740 leaves) |
| Peak growth of tracked device memory from decoding to the last token | 6.2 GiB |

Measured on an Apple M5 Ultra with the Metal backend, `AR_HARDWARE_MEMORY_SCALE=7`, when the test
decoded both layers by hand before compiling. The test now compiles the layer over its group of the
checkpoint, whose setup decodes that layer's experts only, so its logged compile time includes that
decoding. It also gives the layer the rotary table as the producer the full decoder uses, not as a
table evaluated beforehand, and logs the number of compiled kernels rather than of profile leaves,
so a new run is not directly comparable with these figures. The memory
figure starts after the published tensors were allocated, so it is the decoded experts of the whole
two-layer checkpoint (a checkpoint needs an even number of layers; 32-bit experts are about
3.2 GB per layer), the layer's 4096-row caches and the compiled layer's buffers. The published
tensors themselves add, per layer, about 1.6 GB of MXFP4 bytes held as 32-bit floats. The most
expensive operations of the
first token, by the profile analyzer, are the routing gates (259 ms), the softmax over the 4097
columns of scores and sink (171 ms) and the attention scores (101 ms); every one of them is a
first-use cost, since a later token takes 14 ms in total. No compile-time or kernel-size problem
appeared at these sizes.

## Stages

1. **Architecture on synthetic weights** (this stage): grouped-query attention for the existing
   decoders; the gpt-oss layer and stack in PDSL; the checkpoint key mapping and MXFP4 decoding;
   the parity test, reference script and fixture instructions; the cost of one layer.
2. **Released weights**: load the released shards, including the tensors longer than one mapping
   window; run the parity fixture on a truncated decoder and
   then on all 24 layers; correct whatever it shows.
3. **Memory**: keep expert weights in a compact form (MXFP4 or 16-bit) and decode them inside the
   kernels that read them, so gpt-oss-20b fits the 16 GB its model card states; then gpt-oss-120b.
4. **Tokenizer and chat format**: the `o200k_harmony` encoding and the harmony response format,
   then autoregressive generation through `AutoregressiveModel` with the published stop tokens.
5. **Performance**: kernel counts and step time per token at the published sizes, sequence-mode
   prefill (the sequence-mode routing layer exists for the dense mixture decoder), and long
   contexts within the YaRN-extended 131072 positions.
