# StateDictionary: Model Weight Management

StateDictionary is the standard mechanism for loading, storing, and saving neural network
weights in the AR framework. It maps string keys to `PackedCollection` weight tensors,
using protobuf as the serialization format.

**Source:** `engine/ml/src/main/java/org/almostrealism/ml/StateDictionary.java`

## Overview

StateDictionary extends `AssetGroup` and implements `Destroyable`. It reads binary protobuf
files (`CollectionLibraryData`) from a directory, decodes each entry via `CollectionEncoder`,
and stores the results in an in-memory `Map<String, PackedCollection>`.

Models access weights by calling `stateDict.get(key)` with a dot-separated key that
identifies the specific parameter (e.g., `"model.layers.0.self_attn.q_proj.weight"`).

## Loading Weights

StateDictionary supports four constructors for different loading scenarios:

```java
// From a local directory containing .pb files
StateDictionary stateDict = new StateDictionary("/path/to/weights");

// From an AssetGroupInfo (supports remote/bundled assets with lazy download)
StateDictionary stateDict = new StateDictionary(assetGroupInfo);

// From a list of Asset objects
StateDictionary stateDict = new StateDictionary(assetList);

// From a pre-built map (useful for testing)
Map<String, PackedCollection> weights = new HashMap<>();
weights.put("model.embed_tokens.weight", myEmbeddings);
StateDictionary stateDict = new StateDictionary(weights);
```

When loading from files, `loadWeights()` iterates over all non-hidden files in the
directory. The path each tensor takes depends on `StateDictionary.enableMaterializeWeights`:

- **Default (`false`)** -- each tensor is **located**, not parsed. The library file is
  walked for structure (the tensor's key, its shape, and where its values are), and
  the values stay in the file until a kernel reads them through a
  `CollectionDataReference` over a `FileMapping`. A tensor nothing reads never
  reaches the Java heap or a device.
- **When `true`** -- each tensor is **decoded** into a freshly allocated
  `PackedCollection`, the legacy behavior. Useful when an in-memory representation is
  needed before kernels ever run (e.g., for tests that introspect tensors on the host).

The two paths both consume the same protobuf layout; the difference is only when the
values are read off disk.

A `CollectionData` carries its values in exactly one payload, bound to the `NumberSystem`
its values are stored as by the `CollectionDataPayload` that reads and writes it: `data`
(FP64), `data_32` (FP32), `data_i32` (signed 32-bit integer) or `data_i64` (signed 64-bit
integer). The integer payloads are fixed-width (`sfixed32`, `sfixed64`) so the mapped reader
can address a value as `offset + index * width` without parsing the field. A collection
carrying more than one payload is rejected on read.

The storable and computable number systems are enumerated once by `NumberSystem`
(`io.almostrealism.code`), which is both a `Precision` (how precise a value is) and a
`BinaryLayout` (how its bits are laid out and decoded); the protobuf field mapping is the only
part that lives in the ML module, on `CollectionDataPayload`, keyed off `NumberSystem`.

### Integer exactness

Integer values are read exactly to the framework's host-side memory: every `int32` is exact
in a `double`, and an `int64` is exact up to ±2^53 (`NumberSystem.MAX_EXACT_INTEGER`). An
`int64` value outside ±2^53 cannot be represented exactly, so it is rejected when read rather
than silently rounded. Encoding a collection as an integer payload (`CollectionEncoder.encode`
with `NumberSystem.I32`/`I64`, or `StateDictionary.encode` with a per-key encoding map) rejects
any value that is not a whole number in range for the width rather than truncating it.

Once a collection migrates to an **FP32 compute device** (such as Metal), its values are exact
only up to 2^24 (16,777,216), as every value in an FP32 collection is. Keeping integer values
exact past that on such a device is a separate concern from reading them in; until it lands,
host reads carry the full range and device-side work stays below 2^24.

`StateDictionary` remembers the source encoding of each entry it loads from an integer payload,
so `save(...)` writes that entry back as the same integer payload regardless of the precision
argument (which continues to govern floating-point entries). The connectome conversion
"safetensors with integer arrays → `StateDictionary` → protobuf" therefore keeps its integers
without the caller naming them; a caller that builds an index collection itself names its
encoding through `StateDictionary.encode(weights, precision, encodings)`.

### Safetensors checkpoints

A directory that holds any `.safetensors` file is read as a published checkpoint: its
safetensors files are the weights, and its other files (configuration, tokenizer) are
ignored. Each file's JSON header is read to locate its tensors (`SafetensorsReference.locate`),
and the values stay in the file and are read through the same mapping as the protobuf path.
BF16, F16, F32, F64, U8, I32 and I64 tensors are supported, the integer types with the exactness
limits above. A U8 tensor reads as the values 0 to 255 of its bytes; the protobuf format has no
byte payload, so saving it writes `data_i32`. A file of any size can be read. One mapping addresses at most 2 GB, so a larger
file, such as a 4 GB shard of a published checkpoint, is mapped as overlapping windows: one starts
every 1 GB (`FileMapping.WINDOW_STRIDE`) and runs for up to 2 GB. Each tensor reads its values
through `FileMapping.range`, a view of exactly its own bytes. A tensor in such a file can be at
most 1 GB.

Safetensors is only read, never written: `stateDict.save(...)` writes protobuf, so a
checkpoint read from safetensors can be kept in the project's own format.

## HuggingFace Compatibility

Weights exported from HuggingFace/PyTorch models retain their original key names.
The Python extraction script (`engine/ml/qwen/tools/extract_qwen3_weights.py`) converts
PyTorch state dicts to protobuf format using a direct key mapping -- HuggingFace keys
are preserved as-is. The script:

1. Loads a HuggingFace model via `transformers.AutoModelForCausalLM`
2. Iterates over `model.state_dict()` entries
3. Converts each numpy array to a `CollectionData` protobuf (float32)
4. Splits output into multiple `.pb` files to stay under protobuf size limits

```bash
python extract_qwen3_weights.py Qwen/Qwen3-Instruct-2507-4B ./qwen3_weights
```

This produces a directory of `.pb` files (e.g., `embeddings.pb`, `layer_00.pb`, ...)
that StateDictionary loads directly.

## Key Naming Conventions

Keys follow the HuggingFace naming convention: dot-separated paths reflecting the
model's module hierarchy. Layer indices are zero-based integers.

**LLM keys (Qwen3 example):**

| Key | Description |
|-----|-------------|
| `model.embed_tokens.weight` | Token embedding matrix |
| `model.layers.{i}.self_attn.q_proj.weight` | Query projection weight |
| `model.layers.{i}.self_attn.k_proj.weight` | Key projection weight |
| `model.layers.{i}.self_attn.v_proj.weight` | Value projection weight |
| `model.layers.{i}.self_attn.o_proj.weight` | Output projection weight |
| `model.layers.{i}.self_attn.q_proj.bias` | Query projection bias |
| `model.layers.{i}.self_attn.k_proj.bias` | Key projection bias |
| `model.layers.{i}.self_attn.v_proj.bias` | Value projection bias |
| `model.layers.{i}.self_attn.q_norm.weight` | QK-Norm query weight |
| `model.layers.{i}.self_attn.k_norm.weight` | QK-Norm key weight |
| `model.layers.{i}.input_layernorm.weight` | Pre-attention RMSNorm |
| `model.layers.{i}.post_attention_layernorm.weight` | Pre-FFN RMSNorm |
| `model.layers.{i}.mlp.gate_proj.weight` | FFN gate projection (W1) |
| `model.layers.{i}.mlp.up_proj.weight` | FFN up projection (W3) |
| `model.layers.{i}.mlp.down_proj.weight` | FFN down projection (W2) |
| `model.norm.weight` | Final RMSNorm |
| `lm_head.weight` | Output projection (may be shared with embeddings) |

**Audio model keys (Oobleck encoder example):**

Keys for audio models use a similar dot-separated convention with numeric layer indices:
`encoder.layers.0.weight_g`, `encoder.layers.0.weight_v`, `encoder.layers.0.bias`,
`encoder.layers.6.alpha`, `encoder.layers.6.beta`.

## Using with Models

Model classes hold a `StateDictionary` reference and retrieve weights by key during
model construction. The typical pattern iterates over transformer layers, building
a key prefix from the layer index:

```java
for (int i = 0; i < config.layerCount; i++) {
    String prefix = "model.layers." + i;

    PackedCollection layerWq = stateDict.get(prefix + ".self_attn.q_proj.weight");
    PackedCollection layerWk = stateDict.get(prefix + ".self_attn.k_proj.weight");
    PackedCollection layerWv = stateDict.get(prefix + ".self_attn.v_proj.weight");
    PackedCollection layerWo = stateDict.get(prefix + ".self_attn.o_proj.weight");

    PackedCollection layerW1 = stateDict.get(prefix + ".mlp.gate_proj.weight");
    PackedCollection layerW2 = stateDict.get(prefix + ".mlp.down_proj.weight");
    PackedCollection layerW3 = stateDict.get(prefix + ".mlp.up_proj.weight");

    // Build attention and FFN blocks using these weights
    transformer.add(attention(nHeads, kvHeads, headSize,
                              layerWq, layerWk, layerWv, layerWo,
                              qkNormQ, qkNormK, freqCis, requirements));
    transformer.add(feedForward(layerW1, layerW3, layerW2));
}
```

See `Qwen3.java` for a complete example of this pattern.

## Overlaying Replacement Tensors

`overlay(StateDictionary replacements)` returns the dictionary with the named tensors of
`replacements` in place of its own, for example a base checkpoint's projections with low-rank
adapters merged into them (`W + B A`, computed on the device with a Producer graph such as
`cp(w).add(matmul(cp(b), cp(a))).evaluate()`). Every other name holds the base dictionary's own
tensor instance, so the base is neither copied nor read, and its file-mapped tensors stay lazy:

```java
StateDictionary base = new StateDictionary(checkpointDirectory);
StateDictionary adapters = new StateDictionary(merged);  // the replacement tensors, by base name
Qwen3 adapted = new Qwen3(config, base.overlay(adapters), tokenizer);
```

The overlay is a non-owning view like `group(...)`: destroying it releases nothing, and the base
and the replacements must outlive every model built from it. Each replacement must name a tensor
the base has, in the same shape; all of them are checked before the overlay is built.

An overlay holds the base's tensor instances as they are when it is taken, so a group of the
overlay, and `stacked(...)` of that group (for example the experts of a mixture-of-experts
checkpoint), reads each replacement in its member's place and every other member from the base.

## Saving and Serialization

StateDictionary uses protobuf (`CollectionLibraryData`) for persistence. Each weight
is encoded as a `CollectionLibraryEntry` containing the key string and a `CollectionData`
message (which holds the flattened array and its `TraversalPolicyData` shape).

```java
// Save all weights to a single protobuf file (FP32 precision)
stateDict.save(Path.of("/output/weights.pb"));

// Save with explicit precision
stateDict.save(Path.of("/output/weights.pb"), Precision.FP32);
```

The static `encode` method converts a weight map to protobuf without writing to disk:

```java
Collections.CollectionLibraryData data = StateDictionary.encode(weights, Precision.FP32);
```

This is used internally by `ModelBundle` when bundling weights with metadata.

## ModelBundle

`ModelBundle` wraps a `StateDictionary` with metadata for model management. It adds:

- **Model type** (`base`, `lora_adapter`, `merged`)
- **Base model ID** for adapter bundles
- **Training metrics** and configuration
- **AdapterConfig** for LoRA parameters (rank, alpha, target layers)
- **Training state**, optionally: what the training needs to go on from the weights, such as
  Adam's moments (`getTrainingState()`). A bundle with one is stored at FP64, so training
  resumes from exactly the values it had reached; any other bundle is stored at FP32.
  A bundle built with `trainingState(...)` shares the caller's tensors through
  `StateDictionary.sharing(...)`, so destroying it leaves the optimizer's moments in use; a
  bundle loaded from a file owns the state it decoded.

```java
// Save a LoRA adapter bundle
ModelBundle.forAdapter(weights, adapterConfig, "base-model-v1")
    .withMetrics(trainingMetrics)
    .withDescription("Fine-tuned on bass loops")
    .save(Path.of("my_adapter.pb"));

// Load a bundle and extract weights
ModelBundle loaded = ModelBundle.load(Path.of("my_adapter.pb"));
StateDictionary weights = loaded.getWeights();
AdapterConfig config = loaded.toAdapterConfig();
```

## Memory Management

StateDictionary implements `Destroyable`. Calling `destroy()` invokes
`PackedCollection.destroy()` on every loaded weight tensor and clears the map.
Always destroy a StateDictionary when it is no longer needed to release
GPU/off-heap memory.

```java
StateDictionary stateDict = new StateDictionary("/path/to/weights");
try {
    // Use weights...
} finally {
    stateDict.destroy();
}
```
