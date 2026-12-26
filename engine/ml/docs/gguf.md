# Reading GGUF model files

This document describes how the framework reads model files of the GGML family into
`StateDictionary`, so that the language model replications can run from published quantised
files without a conversion step outside the framework. It records what the first stage supports,
where each detail of the format was taken from, what the sources leave unsettled, and the stages
that follow.

The code is in `org.almostrealism.persist.assets` (`GgufFile`, `GgufMetadata`, `GgufArray`,
`GgufValueType`, `GgufTensorInfo`, `GgmlType`, `GgufPlaneReference`, `BlockQuantizedTensor`) and
in `org.almostrealism.ml.StateDictionary`. The tests are in
`engine/ml/src/test/java/org/almostrealism/persist/assets/test` (`GgufFileTest`,
`GgufQuantizationTest`, `GgufLoadBenchmarkTest`, and the fixture writer `GgufTestFile`).

## Sources

Every detail below is cited to one of these files of the `ggml-org/ggml` repository, read for this
work rather than recalled:

| Short name | File | What it settles |
|---|---|---|
| spec | `docs/gguf.md` | The container: header, metadata, tensor descriptors, alignment, data section, standard keys, history of the format |
| common | `src/ggml-common.h` | The byte layout of every quantised block (`block_q4_0` ... `block_q6_K`) and `QK_K` |
| quants | `src/ggml-quants.c` | The arithmetic of each type (`dequantize_row_*`, `get_scale_min_k4`) |
| ggml.h | `include/ggml.h` | The `ggml_type` codes, `GGML_MAX_DIMS`, `GGML_MAX_NAME` |
| ggml.c | `src/ggml.c` | `type_traits` (block size and bytes per block of each type), `ggml_n_dims` |
| reader | `src/gguf.cpp` | The reference reader and writer: what it rejects, and how it writes descriptors |

The specification is the authority. Where the reference reader is stricter than the
specification, this reader follows the specification unless the stricter rule protects against
malformed input; each such case is listed under "Unsettled points".

## Older variants (GGML, GGMF, GGJT)

The spec ("Historical State of Affairs") describes GGUF as the successor of three earlier formats:
GGML (unversioned), GGMF (GGML with a version) and GGJT (aligned for `mmap`, in three versions whose
later quantisation is incompatible with the earlier). They are **not read**, and a file in any of
them is rejected by its magic with a message naming the bytes found. The reasons:

- They carry no model architecture or key-value metadata, only an untyped list of
  hyperparameters whose meaning depended on the program that wrote them (spec, "Historical State
  of Affairs"), so a reader cannot tell which architecture a file holds or how to name its tensors.
- The spec does not give their magic numbers, header layouts or per-version quantisation layouts;
  supporting them would mean reverse-engineering old program versions rather than following a
  specification.
- The ecosystem converted to GGUF when it was introduced; files in the old formats are converted
  with the tools that produced them, outside this framework.

## Stage 1: what is supported

### Container

- Magic `GGUF`, versions 2 and 3 (spec, "File Structure"; version 1 stored counts as `uint32`
  and is rejected with a message saying so, as the reference reader does).
- Little-endian files. The spec says there is no way to detect a big-endian file; the reference
  reader treats a version whose low 16 bits are zero as a byte-swapped version number, and this
  reader does the same to report "the file is big-endian" instead of an unknown version.
- The typed metadata section, every value type including nested arrays (spec, "File Structure",
  `gguf_metadata_value_type`). Values are held in Java types: integers as `long` (unsigned 64-bit
  values outside the `long` range are refused when read as a number, with the value in the
  message), floats as `float`/`double`, strings as UTF-8 decoded strictly, arrays as typed Java
  arrays in `GgufArray`.
- Tensor descriptors: name, up to 4 dimensions (`GGML_MAX_DIMS`, ggml.h), type, offset.
- Alignment from `general.alignment` (`uint32`, default 32; spec, "Standardized key-value pairs").
- The data section begins at the first aligned position after the descriptors; each tensor's
  offset is relative to it and must be a multiple of the alignment (spec, `gguf_tensor_info_t`).
- A shape in the framework's order: GGUF lists dimensions fastest-varying first (`ne[0]` is the
  row length), so the framework shape is the reverse. Trailing dimensions of length 1 are dropped,
  as `ggml_n_dims` (ggml.c) counts them, because the reference writer always writes four
  dimensions (reader, `write_tensor_meta`).
- A model split across several files (`*-00001-of-0000N.gguf`) is rejected with a message; it is
  deferred.

### Tensor types

| Type | Code | Block | Bytes | Values (quants, `dequantize_row_*`) | Supported |
|---|---|---|---|---|---|
| F32 | 0 | 1 | 4 | IEEE single | yes |
| F16 | 1 | 1 | 2 | IEEE half | yes |
| BF16 | 30 | 1 | 2 | upper half of IEEE single | yes |
| F64, I8, I16, I32, I64 | 28, 24, 25, 26, 27 | 1 | 8, 1, 2, 4, 8 | plain numbers | yes |
| Q8_0 | 8 | 32 | 34 | `x = d q`, `d` half, `q` int8 | yes |
| Q4_0 | 2 | 32 | 18 | `x = d (q - 8)`, low nibbles are elements 0-15, high 16-31 | yes |
| Q4_1 | 3 | 32 | 20 | `x = d q + m` | yes |
| Q4_K | 12 | 256 | 144 | 8 groups of 32, 6-bit scale and minimum per group (`get_scale_min_k4`), `x = d sc q - dmin m` | yes |
| Q6_K | 14 | 256 | 210 | 16 groups of 16, int8 scale per group, `x = d sc (q - 32)`, code = 4 low bits from `ql`, 2 high from `qh` | yes |
| MXFP4 | 39 | 32 | 17 | `x = fp4(q) 2^(e - 127)`, `e` one byte, `q` a 4-bit E2M1 code, low nibbles are elements 0-15, high 16-31 | yes |
| Q5_0, Q5_1, Q2_K, Q3_K, Q5_K, Q8_K, Q8_1, NVFP4 | 6, 7, 10, 11, 13, 15, 9, 40 | see `GgmlType` | | layout known (ggml.c `type_traits`), values not decoded | no |

Block sizes and byte counts are from ggml.c `type_traits` and the `static_assert`s in common;
codes from ggml.h. Q4_K and Q6_K are the types of the widely used `Q4_K_M` conversions (Q4_K for
most weights, Q6_K for the output and some feed-forward weights), Q8_0 is the common 8-bit
conversion and the fall-back for rows that are not a multiple of 256, and Q4_0/Q4_1 are the
older 4-bit types still published. Every type whose layout is known is recognised, so a file
holding one this stage cannot decode is located and its tensors validated, and the tensor is
rejected by name when the file is loaded: "The tensor X is stored as Q5_K, which this reader
cannot decode; the supported types are ...". A type code that is not in ggml.h fails earlier with
the code and the list of known codes. Neither ever yields zeros or unread memory.

### Metadata for the language models

`StateDictionary.getMetadata()` returns `GgufMetadata`, with typed accessors (`getString`,
`getLong`, `getInt`, `getDouble`, `getBoolean`, `getArray`) that fail with the key and the type
actually held, and the accessors a model loader needs:

- `getArchitecture()` (`general.architecture`) and `architectureKey(name)`, which forms
  `<architecture>.<name>` for the hyperparameters the spec standardises per architecture:
  `block_count`, `embedding_length`, `feed_forward_length`, `attention.head_count`,
  `attention.head_count_kv`, `attention.layer_norm_rms_epsilon`, `rope.freq_base`,
  `context_length` (spec, "LLM").
- The tokenizer (spec, "Tokenizer"): `getTokens()` (`tokenizer.ggml.tokens`),
  `getTokenScores()`, `getTokenTypes()` (each checked to have one entry per token), `getMerges()`
  (`tokenizer.ggml.merges`), and `tokenizer.ggml.model` through `getString`.

What the language models will need from a later stage:

1. **Tensor names.** GGUF names tensors `token_embd.weight`, `blk.N.attn_q.weight`,
   `blk.N.attn_k.weight`, `blk.N.attn_v.weight`, `blk.N.attn_output.weight`,
   `blk.N.attn_norm.weight`, `blk.N.ffn_gate.weight`, `blk.N.ffn_up.weight`,
   `blk.N.ffn_down.weight`, `blk.N.ffn_norm.weight`, `output_norm.weight`, `output.weight`
   (spec, "Standardized tensor names"), where the replications look up the Hugging Face names
   (`model.layers.N.self_attn.q_proj.weight`, ...). A name mapping per architecture is needed,
   placed with the model, not in the reader.
2. **Configuration from metadata** rather than inferred from weight shapes, using the keys above.
3. **Tokenizer from metadata.** The replications' tokenizers read vocabulary files; they need a
   constructor from `getTokens()`/`getMerges()`/`getTokenTypes()` and the special-token ids
   (`tokenizer.ggml.bos_token_id`, `eos_token_id`, ...).
4. **Query/key layout.** The spec's `[llm].tensor_data_layout` key says conversions may rearrange
   tensors; the llama conversion is known to permute the query and key rows for its rotary
   embedding implementation. The spec does not define the permutation. A later stage must settle
   it by comparing against the reference implementation's outputs on a real file, not by guessing.

## How quantised tensors are represented

**Choice: kept quantised in the file, dequantised on the device when read.** A quantised tensor is
not a `PackedCollection`. `StateDictionary.producer(name)` returns a `CollectionProducer` that
computes the tensor's values; `get(name)` on a quantised tensor fails with a message pointing to
`producer(name)`. Unquantised tensors are collections, as for the other formats.

Each quantised type is described by its **planes**: the scalar fields of a block (`d`, `dmin`, the
per-group scales `sc` and minimums `m`, and the codes `q`), each with a count per block. A plane is
a `PackedCollection` over the memory-mapped file (`GgufPlaneReference`, decoded through the same
`CollectionEncoder.decode` path as safetensors), and `BlockQuantizedTensor.dequantize()` builds the
graph: each per-group plane is expanded to one value per element with `repeat`, and the type's
formula (`GgmlType.dequantize`) combines them with `multiply`, `subtract` and `add`. The graph is
evaluated by the caller at its boundary (a model build or a test), never inside the reader.

**Where the host/device line is.** The host does bit decoding only: it turns a block's bytes into
numbers — a half or brain float's bit pattern into its value, a nibble or a 6-bit field into a
small integer, a signed byte into an integer. That is the file boundary, and it happens while the
mapped plane is copied to the device in bounded chunks. Every arithmetic operation — scaling,
offsetting, combining scales with codes — is in the Producer graph and runs on the device.

**Memory consequence.** The framework's device memory holds numbers at its precision (FP32 by
default), so a plane of codes occupies 4 bytes per element on the device when a dequantisation
runs, plus the scales (one value per group, 1/16 to 1/32 of that), plus the result at 4 bytes per
element. So, on the device:

| Model | Weights | File (Q4_K_M, about 4.8 bits per weight) | FP32 values | During one tensor's dequantisation |
|---|---|---|---|---|
| synthetic small model (below) | 163 M | 152 MB (Q8_0/Q4_K mix) | 0.65 GB | codes + result of the largest tensor: 327 MB peak measured |
| 7 B | 7 B | about 4.1 GB | about 28 GB | about 2 x the largest tensor |
| 70 B | 70 B | about 40 GB | about 280 GB | about 2 x the largest tensor |

On the host nothing is copied: the file is mapped, and the reader's heap use is independent of
the file size (measured below). Stage 1 therefore saves host memory and keeps the published file
as the only copy of the weights, but **does not save device memory** compared with FP32 weights:
a model that dequantises its weights once at build time holds them at 4 bytes per weight, and one
that leaves the graph to be evaluated per use re-stages the codes on every use. Holding the packed
bytes on the device and decoding the bits there (or fusing the decoding into the matrix
multiplication) is what brings device memory to the file's size; it needs integer and bit
operations on raw bytes in the Producer graph and is the subject of a later stage.

The alternative of dequantising on load was rejected because it is the same device cost paid at
load for every tensor at once, and because the reader would have to evaluate graphs itself, which
moves an evaluation boundary into model-loading code.

## Untrusted input

A model file is untrusted. The reader validates every length, count, offset and dimension before
it allocates, seeks or indexes with it, and each rule below has a test in `GgufFileTest` that
builds a file broken in exactly that way:

- The magic, and the version (1, future versions and big-endian files each named).
- Tensor and metadata counts: negative values (read as unsigned, so absurdly large), and counts
  whose minimum encoding (24 bytes per descriptor, 14 per pair) exceeds the bytes that remain.
- Strings: declared length against the bytes that remain and against a per-kind limit (keys
  65535 bytes, tensor names 64), strict UTF-8, ASCII keys.
- Arrays: element count against the bytes that remain at the element type's minimum size, a cap
  on the total metadata elements, and a nesting depth of 8.
- Value types and tensor types not in the specification, booleans other than 0 or 1.
- `general.alignment` of a type other than `uint32`, not a power of two, or not a multiple of 8.
- Dimensions: count above 4, a length of zero or below, products that overflow 64 bits, element
  counts above what a collection can index, and rows that are not a whole number of blocks.
- Duplicate keys and duplicate tensor names.
- Tensor data: offsets that are not aligned, tensors that extend past the end of the file, and
  tensors that overlap another.
- A file truncated anywhere: in the header, the metadata, the descriptors or the data.

Reading is bounded. The header is read through a 64 KB buffer with positional reads, every read
checked against the file size and a 1 GiB limit on the header as a whole; nothing is sized from an
unvalidated number. Tensor data is never read into the heap: it is memory-mapped, and copied to
the device in bounded chunks when a collection or graph is evaluated.

## Measurements

`GgufLoadBenchmarkTest` writes a synthetic file with the tensor sizes of a 30-layer decoder with
hidden size 576, key/value size 192, feed-forward size 1536 and a 49152-token vocabulary with an
untied output (273 tensors, 163 million weights), Q4_K where rows are a multiple of 256, Q8_0
otherwise and F32 norms. On an Apple silicon development machine (Metal and OpenCL backends,
default memory scale):

| Stage | Time | Peak heap | Peak device memory |
|---|---|---|---|
| Locate every tensor (`new StateDictionary(dir)`) | 0.036 s | 20.7 MB (no growth over the 20.7 MB before) | 0 MB |
| Dequantise every tensor once, one at a time | 1.63 s | 86.2 MB | 327 MB |
| of which the 28 M-element token embedding | 0.12 s | | |

Peak heap is the sum of the heap pools' peaks, an upper bound; device memory is what the
framework's memory providers account for, sampled every 200 ms and after each tensor, so it is a
lower bound on a momentary peak.

## Unsettled points

Where the sources do not settle something, this reader takes the stated position rather than
guessing at an undocumented convention:

- **Big-endian detection.** The spec says it is impossible; the byte-swapped-version heuristic is
  the reference reader's, used only to word the rejection.
- **Alignment rule.** The spec requires a multiple of 8, the reference reader a power of two; both
  are required.
- **Tensor name length.** The spec says at most 64 bytes; the reference reader rejects names of
  64 bytes or more (`GGML_MAX_NAME` is 64 including the terminator). This reader allows 64, the
  spec's limit.
- **Packing of tensor data.** The spec requires aligned offsets and padding between tensors; the
  reference reader additionally requires tensors to be laid out in descriptor order with no gaps.
  This reader accepts gaps and any order, and rejects overlap.
- **Zero-length dimensions.** The reference reader accepts them (a zero-element tensor); the spec
  is silent. This reader rejects them, since no model weight has zero elements.
- **Key syntax.** The spec says keys are `lower_snake_case` segments separated by dots; this is
  not enforced (keys must be non-empty ASCII), since nothing depends on it.
- **Tensor size limit.** A tensor must have at most `Integer.MAX_VALUE` elements to be a
  collection, and in a file above 2 GB a single mapped range is limited to the framework's 1 GiB
  mapping window (`FileMapping.WINDOW_STRIDE`). Neither is reached by a tensor of a 4-bit
  (`Q4_K_M`) model of up to 70 B weights, whose largest tensor, a Q6_K output matrix, is under
  900 MB, but an unquantised F16 output matrix of that size is not mappable. The reader refuses
  the element count with a message, and `FileMapping` refuses the range with one.

## Stages

1. **Container, metadata and the common types** (this stage): the reader and validation above,
   F32/F16/BF16 and the plain integer types, Q8_0, Q4_0, Q4_1, Q4_K and Q6_K dequantised on the
   device, metadata exposed and tested, a fixture writer in the test tree, measurements.
2. **Remaining quantised types**: Q5_0, Q5_1, Q2_K, Q3_K, Q5_K, then the others published files
   use (the importance-matrix `IQ*` types; MXFP4 is already decoded), each tested against hand-worked values.
3. **Language models from GGUF**: tensor name mapping, configuration and tokenizer from metadata,
   the query/key layout settled against the reference implementation, and a replication (Qwen3
   or a Llama-family model) generating from a published file, compared token by token.
4. **Device-resident packed weights**: the packed bytes held on the device and decoded there, or
   decoding fused into the matrix multiplication, so device memory matches the file size.
5. **Split files**: models published as several `-0000N-of-0000M.gguf` files.
