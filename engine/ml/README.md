# Almost Realism ML Module (`ar-ml`)

The ML Module provides a complete framework for loading, configuring, and running large language models (LLMs) with hardware acceleration. It implements transformer-based architectures including Qwen3, with support for multi-head attention, rotary position embeddings, and efficient autoregressive generation.

## Purpose

This module exists to:

1. **Load Transformer Models** - Support for loading weights from HuggingFace/protobuf formats
2. **Implement Attention Mechanisms** - Multi-head, grouped-query, and cross-attention
3. **Enable Text Generation** - Autoregressive token generation with sampling strategies
4. **Provide Tokenization** - Byte-level and SentencePiece BPE tokenizers for text encoding/decoding
5. **Support Hardware Acceleration** - GPU/CPU execution via ar-hardware backends

## What It Provides

### 1. Model Loading with StateDictionary

StateDictionary loads model weights from either **protobuf format** (`.pb` files) or
**safetensors checkpoints** (`.safetensors` files, including sharded checkpoints). When the
source holds any `.safetensors` file it is read as a published checkpoint — its safetensors
files are the weights and its other files (configuration, tokenizer) are ignored for weight
loading; otherwise every file is read as a protobuf library. PyTorch (`.pt`/`.bin`) and GGUF
checkpoints are not read directly; export those to one of the supported formats first using the
provided Python extraction scripts.

**Supported Formats:** Protobuf (`CollectionLibraryData`), safetensors (`.safetensors`)
**NOT Supported:** PyTorch checkpoints (`.pt`/`.bin`), GGUF

```java
import org.almostrealism.ml.StateDictionary;

// Load model weights from directory containing .pb files
StateDictionary stateDict = new StateDictionary("/path/to/weights");

// Access weights by HuggingFace-style keys
PackedCollection embeddings = stateDict.get("model.embed_tokens.weight");
PackedCollection wq = stateDict.get("model.layers.0.self_attn.q_proj.weight");
PackedCollection wk = stateDict.get("model.layers.0.self_attn.k_proj.weight");
PackedCollection wv = stateDict.get("model.layers.0.self_attn.v_proj.weight");
```

**Loading from different sources:**
```java
// From directory path
StateDictionary stateDict = new StateDictionary("/path/to/weights");

// From AssetGroupInfo (for remote/bundled assets)
StateDictionary stateDict = new StateDictionary(assetGroupInfo);

// From a list of Assets
StateDictionary stateDict = new StateDictionary(assetList);

// For testing: from a pre-built map
Map<String, PackedCollection> weights = new HashMap<>();
weights.put("model.embed_tokens.weight", embeddings);
StateDictionary stateDict = new StateDictionary(weights);
```

**Saving weights:**
```java
// Save to protobuf file
stateDict.save(Path.of("/output/weights.pb"));

// Save with specific precision
stateDict.save(Path.of("/output/weights.pb"), Precision.FP32);
```

**Lazy weight loading (default):** `StateDictionary.enableMaterializeWeights`
controls whether a tensor is decoded into a freshly allocated `PackedCollection`
when the library is opened, or whether it is located on disk and only read through
a `FileMapping` when a kernel first asks for it. The default (`false`) keeps the
file in place: a weight no kernel ever reads costs neither Java heap nor device
memory. Set the flag to `true` for tests that need to inspect a tensor on the
host before any kernel runs.

### 2. Transformer Attention

`attention`, `feedForward`, and `transformer` are default instance methods on
`AttentionFeatures`, so a caller implements the interface (as model classes such
as `Qwen3` do) rather than importing them statically:

```java
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.AttentionFeatures;
import org.almostrealism.model.Block;

class TransformerLayerBuilder implements AttentionFeatures {
    Block buildLayer(int nHeads, int kvHeads,
                      PackedCollection rmsAttWeight,
                      PackedCollection wk, PackedCollection wv,
                      PackedCollection wq, PackedCollection wo,
                      PackedCollection bk, PackedCollection bv, PackedCollection bq,
                      PackedCollection qkNormQ, PackedCollection qkNormK,
                      CollectionProducer freqCis,
                      PackedCollection rmsFfnWeight,
                      PackedCollection w1, PackedCollection w2, PackedCollection w3,
                      Producer<PackedCollection> position,
                      ComputeRequirement... requirements) {
        // Multi-Head Attention with GQA and QK-Norm
        Block attnBlock = attention(
            nHeads, kvHeads,          // Query heads, KV heads (GQA when kvHeads < nHeads)
            rmsAttWeight,             // Pre-attention RMSNorm weights
            wk, wv, wq, wo,           // Key/Value/Query/Output projection weights
            bk, bv, bq,               // Optional bias terms (null if unused)
            qkNormQ, qkNormK,         // Optional QK-Norm weights (null to skip)
            freqCis,                  // RoPE frequencies
            position,                 // Current position in sequence
            requirements              // Computation requirements
        );

        // Feed-Forward Network with SwiGLU activation
        Block ffnBlock = feedForward(
            rmsFfnWeight,  // Pre-FFN RMSNorm weights
            w1,            // Gate projection
            w2,            // Down projection
            w3             // Up projection
        );

        // Complete transformer block (attention + feed-forward in one call)
        return transformer(
            nHeads, kvHeads, rmsAttWeight, wk, wv, wq, wo,
            bk, bv, bq, qkNormQ, qkNormK,
            freqCis, rmsFfnWeight, w1, w2, w3, position,
            requirements
        );
    }
}
```

### 3. Qwen3 Model Implementation

```java
import org.almostrealism.ml.qwen3.Qwen3;

// Load and configure model
Qwen3 model = new Qwen3(
    "/path/to/weights",
    "/path/to/tokenizer.bin"
);

// Set generation parameters
model.setTemperature(0.7);  // 0.0 = greedy, >0 = sampling

// Generate text
model.run(
    256,                    // Max tokens to generate
    "Once upon a time",    // Prompt
    token -> System.out.print(token)  // Token callback
);
```

### 4. Autoregressive Generation

```java
import org.almostrealism.ml.AutoregressiveModel;

// Wrap compiled model for token generation. `position` is a single-element
// collection the compiled model reads to index its KV cache and apply RoPE;
// AutoregressiveModel maintains it on the device via reset()/advance().
AutoregressiveModel<Integer> generator = AutoregressiveModel.of(
    compiledModel,
    position,
    tokenId -> tokenEmbeddings.range(shape(dim), tokenId * dim)
);

// Set sampling temperature
generator.setTemperature(0.0);  // Greedy decoding

// Generate next token
int nextToken = generator.next();
```

### 5. Tokenization

```java
import org.almostrealism.ml.qwen3.Qwen3Tokenizer;

// Load tokenizer from an exported tokenizer.bin (merges.txt beside it)...
Qwen3Tokenizer tokenizer = new Qwen3Tokenizer("/path/to/tokenizer.bin");
// ...or from a Hugging Face checkpoint directory (vocab.json, merges.txt, tokenizer_config.json)
Qwen3Tokenizer fromCheckpoint = Qwen3Tokenizer.fromCheckpoint("/path/to/checkpoint");

// Encode text to token IDs (addBos, addEos)
String text = "Hello, world!";
int[] tokens = tokenizer.encode(text, false, false);

// Decode tokens to text
String decoded = tokenizer.decode(tokens);

// Special tokens (public constants)
int bos = Qwen3Tokenizer.BOS_TOKEN;  // 151643
int eos = Qwen3Tokenizer.EOS_TOKEN;  // 151645
```

`Qwen3Tokenizer` extends `ByteLevelBPETokenizer` and exposes the `encode(String, boolean, boolean)`
/ `decode(int[])` methods shown above. `ByteLevelBPETokenizer` implements the
`org.almostrealism.ml.Tokenizer` interface, so every subclass also offers
`encodeAsLong`/`decodeAsLong`: `Qwen3Tokenizer`, `SentencePieceBPETokenizer` (the Gemma/T5Gemma
scheme used by Stable Audio 3) and `Clap2Tokenizer` (GPT-2's `r50k_base` tiktoken encoding, which
frames a caption for the CLAP2 text tower with `encodeCaption`). `ByteTokenizer` (a fixed
256-symbol byte vocabulary, used by the self-hosted language model) implements the interface
directly. See [Text Tokenization](../../docs/internals/text-tokenization.md) for the full family
tree, the tiktoken rank file and the `ARTK` export format.

### 6. Rotary Position Embeddings (RoPE)

```java
import org.almostrealism.ml.RotationFeatures;

// Autoregressive (one position per step): a [seqLen, headDim/2, 2] table of [cos, sin]
CollectionProducer freqCis = RotationFeatures.computeRopeFreqs(
    theta,        // Base frequency (10000 for LLaMA, 1000000 for Qwen3)
    headDim,      // Per-head dimension
    seqLen        // Maximum sequence length
);
CellularLayer rotateQ = ropeRotation(shape(heads, headDim / 2, 2), freqCis, position);

// Full sequence: rotate [batch, heads, seqLen, headDim] by inverse frequencies,
// or by an explicit [seqLen, pairs] angle table (see rotaryAngles) for positions
// that are not the row index
CollectionProducer invFreq = computeInvFreq(headDim, theta);
CollectionProducer rotated = applyRotaryPositionEmbedding(queries, rotaryAngles(seqLen, invFreq));
```

### 7. CLAP2 Audio-Text Model

`Clap2` (`org.almostrealism.ml.clap`) is a contrastive audio-text model: an audio
tower (`Clap2AudioEncoder`) and a text tower (`Clap2TextEncoder`) embed a clip and a
caption into a shared space, and the score of a caption is the cosine similarity of
the two embeddings (`similarity`), or that similarity times the learned temperature
(`logits`). Both towers are defined in `/pdsl/clap2.pdsl`; the audio front end is
native (a 32 kHz log-mel spectrogram cut into patches), and the architecture of any
size of the released family is read from the weights by `Clap2Config.of(...)`.

The text tower tokenizes captions with `Clap2Tokenizer` (the GPT-2 `r50k` tiktoken
encoding; see [Text Tokenization](../../docs/internals/text-tokenization.md)). For
zero-shot tagging a caller builds a `TagVocabulary` — an ordered list of tags, each
with one or more caption sentences — which `Clap2.embed(vocabulary)` embeds and keeps
in a least-recently-used cache of `Clap2.TAG_EMBEDDING_CACHE_SIZE` vocabularies, so a
vocabulary evicted from that cache is embedded again on its next use.

For the end-to-end worked example — the audio tower's fixed-window segmentation,
`TagVocabulary` caption averaging, the `Clap2.score` zero-shot flow and its evaluation
and cache-lifetime contracts — see
[CLAP2 Audio–Text Tagging](../../docs/internals/clap-audio-text-tagging.md).

### 8. Qwen3-Omni Audio Captioning

`Qwen3OmniCaptioner` (`org.almostrealism.ml.qwen3`) describes a clip of audio in prose with a
Qwen3-Omni captioner checkpoint (such as Qwen3-Omni-30B-A3B-Captioner), read directly from its
directory: `config.json`, the safetensors shards, and the tokenizer files, which
`Qwen3Tokenizer.fromCheckpoint` reads.

```java
try (Qwen3OmniCaptioner captioner = Qwen3OmniCaptioner.load(checkpointDirectory, 30.0, 512)) {
    // mono samples at captioner.getAudioConfig().sampleRate (16 kHz)
    String caption = captioner.caption(waveform, 512);
}
```

The clip's Whisper features (`SpectrogramFeatures.whisperLogMelSpectrogram`) and the audio
encoder (`/pdsl/qwen3_omni_audio.pdsl`) are compiled together for each clip length. The prompt is
the checkpoint's chat template for a user message holding the clip, with one `<|audio_pad|>` per
encoder row, and the captioner extends `Qwen3` by feeding those rows in place of the
placeholders' embeddings. The decoder (`/pdsl/qwen3_moe.pdsl`, 48 layers of 128 experts) is
compiled once and holds about 116 GB of 32-bit weights, so it needs
`AR_HARDWARE_MEMORY_SCALE=10`. On a large Apple silicon host it decodes about three tokens per
second, though decoding sometimes slows to about 1.8 s per token for minutes at a time, for a
reason not yet found.
`engine/ml/scripts/qwen3_omni_caption_reference.py` computes the same caption with numpy alone.
For describing a whole sample library, see `SampleCaptions` in `studio/compose`.

A user message can also hold two clips and a text question after them, which the chat template
renders in that order (`<|audio_start|>` placeholders `<|audio_end|>` for each clip, then the
question's text):

```java
String answer = captioner.describe(waveform, "Is the bass sustained or plucked?");
String compared = captioner.describe(first, second, "Which of the two is brighter?");
int[] tokens = captioner.describeTokens(List.of(first, second), question, 64);
```

The published captioner's model card describes it as taking one clip and no text prompt; the
template and processor accept both forms, and the framework builds them exactly as the reference
does, but how well that fine-tune answers questions is a property of the checkpoint. The
reference script takes `--question` and several `--synthetic-wave`/`--wav` values for the same
prompts. `SampleQuestion` in `studio/compose` asks a question about one or two audio files from
the command line.

## Key Interfaces and Classes

### StateDictionary

```java
// WeightGroup (org.almostrealism.model, ar-graph) is the contract PDSL models read weights through
public class StateDictionary extends AssetGroup implements WeightGroup, Destroyable, ConsoleFeatures {
    public StateDictionary(String weightsDirectory) throws IOException;
    public PackedCollection get(String key);
    public PackedCollection require(String key);   // fails, naming the closest keys
    public StateDictionary group(String name);     // non-owning view of the keys under name
    public List<String> members();                 // first segments of the keys (layers numerically)
    public CollectionProducer stacked(String key); // (WeightGroup) each member's weight key as rows of one producer

    @Override
    public void destroy();  // Cleanup resources
}
```

### AttentionFeatures

The attention, transformer and feed-forward structures are PDSL assets under
`src/main/resources/pdsl/`. The [PDSL Language Reference](../../docs/internals/pdsl-language.md)
describes the language they are written in: its grammar, the blocks each statement builds, and
the built-in catalog with each built-in's shapes and gradient behavior.
[Tutorial 10: Writing Models in PDSL](../../docs/tutorials/10-pdsl-model-definitions.html)
is the guided path: it reads these assets one construct at a time and then builds a small
decoder from a checkpoint.

The signatures below are a reference summary, not compilable Java — each `default` method
body is omitted (shown as `;`) since these are the real implementations' parameter shapes,
not a copy-pasteable interface:

```java
public interface AttentionFeatures extends SequenceAttentionFeatures {  // -> RotationFeatures, FeedForwardFeatures
    // Multi-head attention with optional GQA, bias terms, and QK-Norm
    default Block attention(int heads, int kvHeads,
                           PackedCollection rmsAttWeight,
                           PackedCollection wk, PackedCollection wv,
                           PackedCollection wq, PackedCollection wo,
                           PackedCollection bk, PackedCollection bv, PackedCollection bq,
                           PackedCollection qkNormQ, PackedCollection qkNormK,
                           CollectionProducer freqCis,
                           Producer<PackedCollection> position,
                           ComputeRequirement... requirements);

    // The same attention over caller-owned (seqLen, dim) key/value caches: the caller can
    // clear them at a sequence boundary and release them, instead of the block allocating
    // its own sealed pair
    default Block attention(int heads, int kvHeads,
                           PackedCollection rmsAttWeight,
                           PackedCollection wk, PackedCollection wv,
                           PackedCollection wq, PackedCollection wo,
                           PackedCollection bk, PackedCollection bv, PackedCollection bq,
                           PackedCollection qkNormQ, PackedCollection qkNormK,
                           CollectionProducer freqCis,
                           Producer<PackedCollection> position,
                           double epsilon,
                           PackedCollection keyCache, PackedCollection valueCache,
                           ComputeRequirement... requirements);

    // Feed-forward with SwiGLU activation (from FeedForwardFeatures)
    default Block feedForward(PackedCollection rms,
                             PackedCollection w1, PackedCollection w2, PackedCollection w3,
                             ComputeRequirement... requirements);

    // Complete transformer layer (residual attention + residual feed-forward),
    // built from the transformer.pdsl asset
    default Block transformer(int heads, int kvHeads,
                             PackedCollection rmsAttWeight,
                             PackedCollection wk, PackedCollection wv,
                             PackedCollection wq, PackedCollection wo,
                             PackedCollection bk, PackedCollection bv, PackedCollection bq,
                             PackedCollection qkNormQ, PackedCollection qkNormK,
                             CollectionProducer freqCis,
                             PackedCollection rmsFfnWeight,
                             PackedCollection w1, PackedCollection w2, PackedCollection w3,
                             Producer<PackedCollection> position,
                             ComputeRequirement... requirements);
}
```

`linearAttention(batchSize, dim, heads, dimHead, inputChannels, rows, cols)`, the attention a U-Net
applies to a `[batch, dim, rows, cols]` feature map, is the `linear_attention` layer of
`/pdsl/linear_attention.pdsl`. A 1x1 convolution projects the map to queries, keys and values;
each query is a softmax over its head's features, scaled by `1 / sqrt(dimHead)`, and each key
feature a softmax over the positions; the keys and values meet in a `[dimHead, dimHead]` context
per head, which every position reads through its query; a 1x1 convolution with bias projects the
heads back to `dim` channels, and each sample's whole map is normalized on its own. The method
creates the convolutions' random weights and the normalization's ones and zeros, and rejects an
`inputChannels` other than `dim`. The shorter overloads default to four heads of 32 features.

### TransformerBlockFeatures

`TransformerBlockFeatures` (extends `AttentionFeatures`) assembles complete pre-norm
transformer blocks — self-attention, optional cross-attention, and a gated feed-forward,
each in a residual branch — for the sequence-based (non-KV-cached) models such as
`DiffusionTransformer`. Every overload delegates to one fully
specified `transformerBlock(...)` that accepts an `AttentionVariant`, optional adaLN
modulation, optional per-position additive conditioning, and a `NormalizationType`, so
all callers share one block assembly:

```java
Block block = transformerBlock(
    batchSize, dim, seqLen, heads, crossAttend,
    contextSeqLen, context,
    preNormWeight, preNormBias,
    selfQkv, selfWo,
    selfQNormWeight, selfQNormBias, selfKNormWeight, selfKNormBias,
    invFreq,
    crossAttPreNormWeight, crossAttPreNormBias,
    crossWq, crossKv, crossWo,
    crossQNormWeight, crossQNormBias, crossKNormWeight, crossKNormBias,
    ffnNormWeight, ffnNormBias, w1, w2, w1Bias, w2Bias,
    attentionScores,       // optional Receptor to capture cross-attention scores, or null
    projectionFactory,     // ProjectionFactory.dense() or a LoRA-wrapped factory
    AttentionVariant.STANDARD,
    diffLambda,            // learned lambda for variants that need it, or null
    modulation,            // adaLN scale/shift/gate, shape [batch, 6, dim], or null for prepend-style conditioning
    localAddition,         // per-position additive conditioning, shape [batch, seqLen, dim], or null
    NormalizationType.RMS,
    paddingMask            // per-position validity, or null for no masking
);
```

### DiffusionFeatures

`DiffusionFeatures` (extends `LayerFeatures`) supplies building blocks of diffusion models: the
timestep-embedding MLP and the resampling stages of a U-Net. Their structure lives in PDSL assets,
and the Java methods only create weights and build the asset layers:

- `timestepEmbeddings` / `siluMlp` — the `dense -> silu -> dense` projection head, the `silu_mlp`
  layer of `/pdsl/silu_mlp.pdsl`.
- `upsample(dim, dimOut)` / `downsample(dim, dimOut)` — the U-Net resampling stages, the
  `unet_upsample` and `unet_downsample` layers of `/pdsl/unet_resampling.pdsl`. Upsampling is
  nearest-neighbour 2x (two `repeat_each` stages over reshaped views) followed by a 3x3 convolution
  with padding 1. Downsampling is a pixel unshuffle (`reshape`, `permute`, `reshape`: input channel
  `c` at `(2i + p, 2j + q)` becomes channel `4c + 2p + q` at `(i, j)`) followed by a 1x1
  convolution. The methods create the convolution's randomly initialized `[dimOut, in, k, k]`
  weight and `[dimOut]` bias. The asset's `conv2d` rejects a map whose channel count is not `dim`.
- `upsample(inputShape, height, width, weight, bias)` — the same upsampling with given weights,
  ending at a given height and width (the `unet_upsample_to` layer). A strided downsampling
  convolution rounds an odd size up, so a latent height of 102 passes through 51, 26 and 13; on the
  way up each stage ends at the size of the encoder map it joins, 26, 51 and 102, as the reference
  latent diffusion U-Nets do. Each size is double the input's or one less.

### AutoregressiveModel

```java
public class AutoregressiveModel<T> implements Destroyable {
    public static AutoregressiveModel<Integer> of(CompiledModel model,
                                                  PackedCollection position,
                                                  IntFunction<PackedCollection> tokenEmbed);
    public static AutoregressiveModel<Integer> of(CompiledModel model,
                                                  PackedCollection position,
                                                  IntFunction<PackedCollection> tokenEmbed,
                                                  Random random);  // seeded sampling

    public void setTemperature(double temperature);
    public void setTopP(double topP);  // nucleus sampling threshold in (0, 1]; default 1.0
    public T next();  // Generate next token
    // reset, feed the prompt, then generate until limit tokens or one that stop accepts (included)
    public List<T> generate(T[] prompt, int limit, Predicate<T> stop);
}
```

### ByteLevelBPETokenizer

```java
public abstract class ByteLevelBPETokenizer {
    public ByteLevelBPETokenizer(PreTokenizer preTokenizer);

    public int[] encode(String text, boolean addSpecialTokens);
    public String decode(int[] tokenIds);

    // Customization seams: a subclass overrides how a segment becomes symbols and back,
    // inheriting the shared added-token splitting, merge algorithm and vocabulary lookup.
    protected List<String> toSymbols(String segment);
    protected String fromSymbols(List<String> tokens);

    protected abstract int getBOSToken();
    protected abstract int getEOSToken();
    protected abstract int getPADToken();
    protected abstract int getUNKToken();
}
```

### ByteTokenizer

```java
public class ByteTokenizer implements Tokenizer {
    public static final int VOCAB_SIZE = 256;

    public long[] encodeAsLong(String text);   // one id in 0..255 per UTF-8 byte
    public String decodeAsLong(long[] tokens); // rejects any id outside 0..255
    public boolean isValidUtf8(int[] tokens);
}
```

A fixed 256-symbol byte vocabulary — token id = unsigned UTF-8 byte — used by the self-hosted
language model. No external artifact, nothing to train, every byte reachable.

### SentencePieceBPETokenizer

```java
public class SentencePieceBPETokenizer extends ByteLevelBPETokenizer implements Tokenizer {
    public SentencePieceBPETokenizer(String path) throws IOException;  // reads the ARTK binary

    public long[] encodeAsLong(String text);   // adds no special tokens
    public String decodeAsLong(long[] tokens);
}
```

The Gemma/Llama/Mistral SentencePiece scheme: a word boundary is marked with `U+2581` and a
character outside the vocabulary falls back to one `<0xNN>` token per UTF-8 byte. It reads the
compact `ARTK` binary written by `scripts/export_tokenizer.py`, and is the tokenizer Stable Audio 3
uses for T5Gemma text conditioning. See [Text Tokenization](../../docs/internals/text-tokenization.md).

## Qwen3 Model Architecture

### Configuration

```java
Qwen3Config config = new Qwen3Config(
    3584,        // dim: model dimension
    11008,       // hiddenDim: FFN hidden dimension
    36,          // layerCount: number of transformer layers
    32,          // headCount: query heads
    8,           // kvHeadCount: KV heads (GQA 4:1 ratio)
    151669,      // vocabSize
    128000,      // seqLen: positions the key/value caches hold
    true,        // sharedWeights: output projection is the embedding table
    1000000.0);  // ropeTheta: RoPE base frequency
// config.headSize is derived as dim / headCount (112 here)
```

The fields are final and named as in `TransformerConfig` (`dim`, `hiddenDim`, `layerCount`,
`headCount`, `kvHeadCount`, `vocabSize`, `seqLen`, `headSize`); a checkpoint's binary header is
read with `new Qwen3Config(ByteBuffer)`. `Qwen3Config.pdslModel(WeightGroup)` names the PDSL model
that computes the configuration (`qwen3`, or `qwen2` for a checkpoint without QK-norm weights).
`Qwen3MoeConfig` configures the mixture-of-experts decoder (`qwen3_moe.pdsl`) with a head size
given explicitly rather than derived from `dim`, and `Qwen3OmniAudioConfig` configures the
Qwen3-Omni audio encoder.

### Special Features

- **QK-Normalization** - Stabilizes attention training
- **Grouped-Query Attention** - 4:1 query-to-KV head ratio for efficiency
- **Extended Context** - Up to 128K tokens
- **SwiGLU Activation** - Gated linear unit in FFN
- **Shared Embeddings** - Input/output embeddings share weights

### Layer Structure

```
Qwen3 Model
+-- Token Embeddings (151669 x 3584)
+-- 36 Transformer Layers
|   +-- Self-Attention
|   |   +-- QK-Norm (query/key normalization)
|   |   +-- Multi-Head Attention (32 heads)
|   |   +-- Grouped-Query (8 KV heads)
|   |   +-- RoPE (rotary position embeddings)
|   +-- Feed-Forward
|   |   +-- Gate Projection (W1)
|   |   +-- Up Projection (W3)
|   |   +-- SwiGLU Activation
|   |   +-- Down Projection (W2)
|   +-- RMSNorm (pre-attention, pre-FFN)
+-- Output Projection (shared with embeddings)
```

## Common Patterns

### Pattern 1: Loading and Running Qwen3

```java
// Initialize model
Qwen3 model = new Qwen3(
    "/models/qwen3-4b",
    "/models/tokenizer.bin"
);

// Configure generation
model.setTemperature(0.7);

// Generate text with callback
model.run(
    100,                          // Max 100 tokens
    "Explain quantum computing:", // Prompt
    token -> {
        System.out.print(token);
        System.out.flush();
    }
);
```

### Pattern 2: Custom Model with Attention

`attention` and `feedForward` are default methods available on `AttentionFeatures` (package
`org.almostrealism.ml`; `feedForward` is inherited from `FeedForwardFeatures`), so the builder
implements that interface. Each block applies its own
RMSNorm first; the residual connection around it is added with `residual(...)`.

```java
public class CustomDecoder implements AttentionFeatures {
    public CompiledModel build(StateDictionary stateDict, PackedCollection position,
                               int dim, int nLayers, int nHeads, int kvHeads,
                               int seqLen, double ropeTheta) {
        CollectionProducer freqCis = RotationFeatures.computeRopeFreqs(ropeTheta, dim / nHeads, seqLen);
        Model model = new Model(shape(1, dim));

        for (int layer = 0; layer < nLayers; layer++) {
            String prefix = "model.layers." + layer + ".";

            // Self-attention: pre-attention RMSNorm weights, then wk, wv, wq, wo
            model.add(residual(attention(nHeads, kvHeads,
                    stateDict.get(prefix + "input_layernorm.weight"),
                    stateDict.get(prefix + "self_attn.k_proj.weight"),
                    stateDict.get(prefix + "self_attn.v_proj.weight"),
                    stateDict.get(prefix + "self_attn.q_proj.weight"),
                    stateDict.get(prefix + "self_attn.o_proj.weight"),
                    null, null, null,  // no projection biases (bk, bv, bq)
                    null, null,        // no QK-Norm
                    freqCis, p(position))));

            // SwiGLU feed-forward: RMSNorm weights, then w1 (gate), w2 (down), w3 (up)
            model.add(residual(feedForward(
                    stateDict.get(prefix + "post_attention_layernorm.weight"),
                    stateDict.get(prefix + "mlp.gate_proj.weight"),
                    stateDict.get(prefix + "mlp.down_proj.weight"),
                    stateDict.get(prefix + "mlp.up_proj.weight"))));
        }

        // Final RMSNorm and projection to vocabulary logits
        model.add(norm(NormalizationType.RMS, stateDict.get("model.norm.weight"), null));
        model.add(dense(stateDict.get("lm_head.weight")));

        return model.compile();
    }
}
```

### Pattern 3: Temperature-Based Sampling

```java
// Greedy decoding (deterministic)
generator.setTemperature(0.0);
int token = generator.next();  // Always picks highest probability

// Sampling with temperature
generator.setTemperature(0.7);  // Lower = more focused
int token = generator.next();   // Samples from distribution

generator.setTemperature(1.5);  // Higher = more random
int token = generator.next();
```

### Pattern 4: Custom Tokenization

```java
public class MyTokenizer extends ByteLevelBPETokenizer {
    public MyTokenizer(String tokenizerPath) throws IOException {
        super(PreTokenizer.WHOLE_TEXT);
        // load the vocabulary and merges from tokenizerPath
    }

    @Override
    protected int getBOSToken() { return 1; }

    @Override
    protected int getEOSToken() { return 2; }

    @Override
    protected int getPADToken() { return 0; }

    @Override
    protected int getUNKToken() { return 3; }
}
```

### Pattern 5: Manual Token Loop

`AutoregressiveModel` performs each step: `next()` feeds one token's embedding at the current
position, runs the compiled model and returns the token for that step (a prompt token while the
prompt lasts, a sampled one afterwards). `compiled` and `position` are the model and position
collection from Pattern 2.

```java
// Look up each token's row of the embedding table as the model input
PackedCollection embeddings = stateDict.get("model.embed_tokens.weight");
AutoregressiveModel<Integer> generator = AutoregressiveModel.of(compiled, position,
        token -> embeddings.range(shape(1, dim), token * dim));
generator.setTemperature(0.7);

// Encode prompt (addBos, addEos)
int[] promptIds = tokenizer.encode("Hello, world!", false, false);
Integer[] prompt = Arrays.stream(promptIds).boxed().toArray(Integer[]::new);

// Feed the prompt, one token per position
generator.reset();
generator.setPrompt(prompt, prompt.length);
for (int i = 0; i < prompt.length; i++) {
    generator.next();
}

// Generation loop
for (int step = 0; step < maxTokens; step++) {
    int nextToken = generator.next();
    System.out.print(tokenizer.decode(new int[] { nextToken }));
    if (nextToken == Qwen3Tokenizer.EOS_TOKEN) break;
}
```

`generator.generate(prompt, maxTokens, token -> token == Qwen3Tokenizer.EOS_TOKEN)` performs
the same prompt feeding and loop and returns the generated tokens.

## Audio Diffusion Models

The ar-ml module also includes support for transformer-based diffusion models for audio generation.

### DiffusionTransformer

A conditional diffusion architecture combining self-attention with optional cross-attention:

```java
import org.almostrealism.ml.audio.DiffusionTransformer;

// Create model
DiffusionTransformer model = new DiffusionTransformer(
    64,    // ioChannels - input/output audio channels
    1536,  // embedDim - transformer embedding dimension
    24,    // depth - number of transformer layers
    24,    // numHeads - attention heads
    1,     // patchSize - 1 = no patching
    768,   // condTokenDim - cross-attention conditioning (0 = disabled)
    1536,  // globalCondDim - global conditioning (0 = disabled)
    "predict_noise",  // diffusion objective
    weights
);

// Forward pass
PackedCollection output = model.forward(
    audioInput,      // [batch, ioChannels, seqLen]
    timestep,        // [batch, 1] - diffusion timestep
    crossAttnCond,   // [batch, condSeqLen, condTokenDim] or null
    globalCond       // [batch, globalCondDim] or null
);
```

**Key Features:**
- Rotary Position Embeddings (RoPE)
- Timestep embeddings via Fourier features, either a learned frequency matrix or a deterministic
  geometric ladder (see `TimestepEncoding`)
- Optional cross-attention conditioning
- Configurable conditioning mode: prepended conditioning (default) or adaLN-Zero modulation
- Optional per-position local additive conditioning (e.g. an inpainting mask), summed into the
  hidden state of every block independently of the conditioning mode

### LoRA Fine-Tuning

For parameter-efficient fine-tuning, use `LoRADiffusionTransformer`:

```java
import org.almostrealism.ml.audio.LoRADiffusionTransformer;
import org.almostrealism.layers.AdapterConfig;

// Create LoRA-enabled model
AdapterConfig config = AdapterConfig.forAudioDiffusion();
LoRADiffusionTransformer loraModel = new LoRADiffusionTransformer(
    config, 64, 1536, 24, 24, 1, 768, 1536, "predict_noise", weights
);

// Get trainable parameters (only LoRA weights)
List<PackedCollection> trainable = loraModel.getTrainableParameters();

// After training, merge LoRA into base model
loraModel.mergeAllLoraWeights();
```

**AdapterConfig Options:**
- `forAudioDiffusion()` - rank=8, targets all attention projections
- `full()` - targets all layers including FFN
- `minimal()` - rank=4, only Q/K/V projections

### ProjectionFactory

Abstracts projection layer creation for LoRA vs dense selection. The static factories
return the named `DenseProjectionFactory` and `LoRAProjectionFactory` implementations
(both in `org.almostrealism.layers`):

```java
// Standard dense projections
ProjectionFactory factory = ProjectionFactory.dense();

// LoRA-wrapped projections
ProjectionFactory factory = ProjectionFactory.lora(config, loraLayers);

// Pass to attention methods
Block attention = sequenceAttention(shape, weights, factory);
```

The fully specified `sequenceAttention` overload additionally accepts a `NormalizationType`
for query/key normalization, an optional per-position `paddingMask` (zeroes masked value
vectors), an optional `keyMask` (excludes masked keys from softmax entirely via
`AttentionFeatures.MASKED_LOGIT_PENALTY`), and a `logitSoftcap` (`0` to disable). Every
shorter overload, including the one above, delegates to it with `NormalizationType.LAYER`
and no masking. Query/key normalization takes both weights or neither. The structure itself is
the `sequence_attention.pdsl` asset: `sequenceAttention` builds the two projections from the
factory, binds them with the weights and masks, and builds the asset layer for the requested
query/key normalization, soft-cap and causal masking. A PDSL program can build the same layers
directly with the two projection layers bound as arguments. The keys and values are branches of
the layer that the attention products read as operands, so the backward pass trains the key and
value projections as well as the query projection. Differential attention
(`DifferentialAttentionFeatures.differentialSequenceAttention`) takes the same arguments, bound by
the shared `sequenceAttentionArguments`, plus a per-head lambda, and builds a layer of the
`differential_attention.pdsl` asset.

A model whose queries, keys and values are already computed uses
`SequenceAttentionFeatures.scaledDotProductAttention` directly instead of carrying an attention of
its own. The queries are the block's input; the keys and values are either producers or blocks (as
blocks, their projections are trained too). Two optional masks combine: `keyMask`
`[batch, keys]` removes keys for every query, and `logitMask`, added to the scores, says which key
each query may read. The logit mask has the shape `[batch, heads, queries, keys]` or trailing axes
of it, such as one `[queries, keys]` mask for the whole batch. All of these take a batch
of any size, as `sequenceAttention` and `sequenceCrossAttention` do.

`windowedScaledDotProductAttention(batch, seqLen, heads, dimHead, before, after, k, v, keyMask)`
lets each query read only the keys from `before` positions before its own to `after` positions
after it. The result is that of full attention with the equivalent logit mask, but the scores are
formed in blocks, each against the run of keys its queries can reach. Memory therefore grows with
the sequence length times the window rather than with the square of the length, which is what lets a
decoder with local attention process long clips. A window too wide for the blocks to hold fewer
scores than full attention is built as full attention under the equivalent mask.

### Conditioning Approach: Prepended Conditioning vs AdaLayerNorm

`DiffusionTransformer` selects its conditioning scheme via `ConditioningMode`: `PREPEND` (the
default) or `ADALN`.

**What is AdaLayerNorm (adaLN)?**
AdaLayerNorm is a technique where normalization parameters (scale/shift/gate) are computed from
conditioning signals like timestep. Formula: `y = gamma(cond) * norm(x) + beta(cond)`. Many
diffusion transformers (including adaLN-Zero variants) use this for timestep and global
conditioning.

**`ConditioningMode.PREPEND` (default):**
- **Simpler architecture**: No per-layer conditioning projections needed
- **Standard normalization**: Regular LayerNorm throughout, less complexity
- **Attention-based integration**: Conditioning tokens participate in self-attention naturally
- **Flexibility**: Easy to add/remove conditioning types without architecture changes

How it works:
1. The timestep embedding, plus the global embedding when the model has global conditioning, forms one conditioning token
2. That token is prepended to the input sequence
3. Self-attention integrates conditioning information
4. Conditioning tokens removed before output

The stages that place and drop the token are the `dit_input_conditioned` and
`dit_output_prefixed` layers of `/pdsl/audio/diffusion_transformer.pdsl`.

**`ConditioningMode.ADALN`:**
adaLN-Zero modulation derives per-block scale/shift/gate vectors from the combined timestep and
global conditioning embedding and modulates each sub-layer (self-attention and feed-forward) in
place, without lengthening the sequence. When no global conditioning is configured, the timestep
embedding alone drives the modulation. See `DiffusionTransformer.adaptiveConditioning()` and
`AdaptiveLayerNormFeatures`.

**Local additive conditioning** is orthogonal to the two modes above: when `DiffusionTransformerConfig`
is given a `localAddCondDim > 0`, `DiffusionTransformer.getLocalAddCond()` exposes a
`[batch, localAddCondDim, audioSeqLen]` buffer that the caller writes a per-position control signal
into (an inpainting mask concatenated with the masked latent, for example) before `forward()`. Each
block projects it to the transformer width and adds it to the hidden state between the self-attention
and feed-forward sub-layers; positions occupied by prepended or memory tokens receive no local
conditioning. The buffer starts zero-filled, which is the value plain generation supplies.

`DiffusionTransformerConfig.withNormalization(NormalizationType)` selects LayerNorm (default) or
RMSNorm for every block norm and query/key norm; `withPaddingMask(true)` adds a per-position latent
padding mask (`DiffusionTransformer.getPaddingMask()`), initially all valid; a caller generating less
than the full sequence marks the padded tail with `DiffusionTransformer.setValidLength(int)` before
`forward()`, and self-attention ignores those positions' values.

### Stable Audio 3 Conditioning and Codec

`StableAudio3Conditioner` (package `org.almostrealism.ml.audio`) builds the cross-attention and
global conditioning that `DiffusionTransformer` expects, from pre-tokenized prompt IDs and a
duration:

```java
import org.almostrealism.ml.audio.AudioAttentionConditioner.ConditionerOutput;
import org.almostrealism.ml.audio.StableAudio3Conditioner;
import org.almostrealism.ml.t5gemma.T5GemmaEncoder;

StableAudio3Conditioner conditioner = new StableAudio3Conditioner(
        t5GemmaEncoder,      // T5GemmaEncoder — encodes the prompt
        paddingEmbedding,    // learned embedding substituted at padded prompt positions
        durationConditioner  // NumberConditioner — embeds the requested duration
);

ConditionerOutput conditioning = conditioner.runConditioners(tokenIds, durationSeconds);
```

The conditioner is one compiled model whose structure is the `stable_audio3_conditioner` layer of
`engine/ml/src/main/resources/pdsl/stable_audio3_conditioner.pdsl`: the prompt encoder's block,
then `blend(valid, padding)` to substitute the padding embedding at padded positions, then
`concat_input(duration_token, 1)` to append the duration token as the last context position.
`StableAudio3Conditioner` binds those operands; the duration is normalized inside the graph, and the
global conditioning is a view of that last token, so nothing is evaluated on the host. The returned
tensors are the model's output buffers and are overwritten by the next call.

The prompt itself is encoded by `T5GemmaEncoder` (package `org.almostrealism.ml.t5gemma`), a
T5Gemma text encoder configured by `T5GemmaConfig` and loaded from a `StateDictionary` the same
way as the other model weights in this module. The structure of each of its layers is the
`t5gemma_encoder_layer` of `engine/ml/src/main/resources/pdsl/t5gemma_encoder.pdsl`: the
self-attention and the GELU-gated feed-forward of `sequence_attention.pdsl` and `feed_forward.pdsl`,
each between two RMS norms and added back to the residual stream. `T5GemmaEncoder` binds each
layer's weights and the prompt mask and builds that layer once per layer; the token embedding
before the layers and the final norm after them are built in Java.

`StableAudio3` (package `org.almostrealism.ml.audio`) is the end-to-end text-to-audio generator
that wires these pieces together: the conditioner, a `DiffusionSampler` driving the
`DiffusionTransformer` with the ping-pong schedule of the released models, and a `SAMEAutoEncoder`
decoder. `StableAudio3.small(...)` builds the released small model from the `dit`, `conditioner`
and `ae` weight sets extracted by `engine/ml/scripts/extract_sa3_weights.py` plus the T5Gemma
encoder weights:

```java
StableAudio3 sa3 = StableAudio3.small(transformerWeights, conditionerWeights,
        promptEncoderWeights, autoencoderWeights, maxSeconds);
PackedCollection audio = sa3.generate(seed, tokenIds, seconds).evaluate();  // [channels, samples]
```

The transformer and decoder are compiled once for the longest clip the instance generates; a
shorter request is generated at that length with the padding mask covering the requested duration
plus headroom, then truncated. Classifier-free guidance is off by default and is enabled with
`setGuidance(scale, negativePrompt)`, whose negative prompt is pre-tokenized ids.

`DiffusionSampler` makes the two predictions of guidance with one model call when
`DiffusionModel.supportsBatchSize` accepts twice the latent's batch, and with two calls otherwise.
A compiled model accepts the one batch size it was built for, so a model built for twice the
latent's batch gets batched guidance.

`generate` takes pre-tokenized prompt ids. To generate directly from prompt text, supply a
`Tokenizer` (the released models use a SentencePiece BPE tokenizer from
`org.almostrealism.ml.tokenization`) and call `generateFromText`, which encodes the text and
delegates to `generate`:

```java
sa3.setTokenizer(tokenizer);
sa3.setTextGuidance(scale, "negative prompt");   // text counterpart of setGuidance
PackedCollection audio = sa3.generateFromText(seed, "a prompt", seconds).evaluate();
```

`generateFromText` and `setTextGuidance` require a tokenizer to have been set when given a
non-empty prompt; without one such a call is rejected, asking for `setTokenizer` or pre-tokenized
ids. A `null` or empty prompt needs no tokenizer — it yields no tokens and selects the
unconditional prompt.

`StableAudio3` is an `AudioDiffusionPipeline`: the contract (sample rate, batched latent shape,
conditioner, denoiser, the shared `DiffusionSampler`, `generate` and `generateFrom`) that the
studio-level `AudioGenerator` drives, so the same encode/compose/blend/decode flow runs against
native Stable Audio 3 or against the older model's `AudioDiffusionGenerator`.

**Inpainting and continuation.** The released transformer has a local additive input of
`latentDim + 1` channels: a keep mask (one per latent frame, one to keep and zero to generate)
followed by the source latent multiplied by the mask. `inpaint(seed, prompt, seconds, source,
startSeconds, endSeconds)` regenerates `[startSeconds, endSeconds)` of a source latent (encoded with
the same SAME autoencoder at `getAudioLength()` samples), `continuation(..., keepSeconds)` keeps the
beginning and generates the rest, and `keepMask(...)` builds the mask as the released pipeline does
(zero over the region and past the duration, each frame taking its first sample). The input is
cleared after each inpainting, so plain generation keeps seeing zeros. By default the kept frames of
the sampled latent are replaced by the source's before decoding; `setPreserveSource(false)` leaves
them to the model, as the released pipeline does.

**Adapters.** `AdapterCheckpoint` (package `org.almostrealism.ml`) reads an adapter checkpoint in the
layout the reference training code saves (`<module>.parametrizations.weight.0.<part>`, with the
adapter type and `alpha` in the file's `lora_config` metadata) for the types `lora`, `dora-rows`,
`dora-cols`, `bora` and their `-xs` variants. Each module becomes a `LowRankAdapter`
(`org.almostrealism.layers`), whose delta is added with `MatrixFeatures.lowRankUpdate`, as
`LoRALinear.mergeWeights` adds it. `applyTo(base, prefix)` returns the base `StateDictionary`
overlaid with the adapted weights; use `DiffusionTransformerConfig.KEY_ROOT` for the `dit`
weights and `StableAudio3.CONDITIONER_ADAPTER_PREFIX` for the conditioner weights. The `-xs` types
store only their core, so their `U`/`V` bases must be supplied separately.

```java
AdapterCheckpoint adapters = AdapterCheckpoint.load(adapterDirectory, null);
StateDictionary adapted = adapters.applyTo(transformerWeights, DiffusionTransformerConfig.KEY_ROOT);
// build StableAudio3 from `adapted`; keep `adapters` alive while the model is in use
```

Other Stable Audio 3 building blocks:
- **`ClassifierFreeGuidance`** — combines a conditional and unconditional denoiser prediction
  (with optional adaptive projected guidance); wired into sampling via
  `DiffusionSampler#setGuidance(ClassifierFreeGuidance, PackedCollection, PackedCollection)`.
- **`DistributionShift`** (`LogSNRShift`, `FluxDistributionShift`, `LogitDistributionShift`) —
  warps the rectified-flow sampler's uniform timestep schedule so more steps land at the noise
  levels where structure emerges. Some implementations and configurations shift with the
  generated sequence length (`isLengthDependent()` reports which); `DistributionShift.identity()`
  and a `FluxDistributionShift` constructed with a single constant `alpha` ignore sequence length
  entirely.
- **`OobleckCodec`** (`OobleckEncoder`/`OobleckDecoder`) and **`SAMEAutoEncoder`** — latent audio
  autoencoders that compress waveforms to and from the diffusion model's latent space. The order of
  `SAMEAutoEncoder`'s encoder and decoder stages (patch fold, learned-resampling block, latent
  projection, bottleneck, and the reverse) is the `same_encoder` / `same_decoder` layer of the PDSL
  asset `pdsl/audio/same_autoencoder.pdsl`. The transformer layers of its learned-resampling blocks
  (`TransformerResamplingFeatures`) are the `resampling_transformer_layer` of
  `pdsl/resampling_transformer.pdsl`, and its per-frame channel projection (permute → dense →
  permute, with or without a bias) is the `channel_projection` / `channel_projection_no_bias`
  layer of `pdsl/channel_projection.pdsl`.
- **`PatchedPretransform`** — a parameter-free pretransform, used by `SAMEAutoEncoder`, that folds
  runs of consecutive samples into the channel axis before encoding and unfolds them after decoding.
  The fold and unfold are the `patch_encode` and `patch_decode` layers of the PDSL asset
  `pdsl/audio/patch_transform.pdsl`.

### Stable Audio 3 Medium

`StableAudio3.medium(...)` builds the released medium model from the same classes as the small
one, configured differently. The sizes come from the published reference ports of the release
(`dit_mlx_medium.py`, `same_l_encoder.py`, `same_l_decoder.py`) and its model card:

| Part | Small | Medium |
|---|---|---|
| Transformer (`StableAudio3.smallTransformer` / `mediumTransformer`) | width 1024, 20 blocks, 16 heads | width 1536, 24 blocks, 24 heads of 64 |
| Attention | standard | `AttentionVariant.PAIRED_DIFFERENTIAL`, self and cross |
| Autoencoder (`SAMEAutoEncoder.small` / `large`) | SAME-S: width 768, 6 layers, chunked attention with midpoint shift | SAME-L: width 1536, 12 layers, sliding window of one latent frame, sine-gated decoder layers 5 to 11 |
| Conditioner | `releasedConditioner` | the same |

What the medium model adds is general, not medium-specific:

- `AttentionVariant.PAIRED_DIFFERENTIAL` — the published differential attention: the
  self-attention projection is `[q, k, v, q_diff, k_diff]` and its output is
  `softmax(q kᵀ) v − softmax(q_diff k_diffᵀ) v` with a weight of one; the cross-attention query
  projection is `[q, q_diff]`, its context projection `[k, k_diff, v]`, and its output is the same
  difference. Both differential variants build the `differential_attention*` layers of
  `pdsl/differential_attention.pdsl`, which take the indices of the five sections, so the two
  layouts differ only in the indices bound, which each variant carries
  (`AttentionVariant.getDifferentialSections()`); the cross-attention is `differential_cross_attention`,
  which combines two maps built by `SequenceAttentionFeatures.crossAttentionMap` over a context laid
  out by `crossAttentionOperands`, the same map and context stage standard cross-attention uses. The older `DIFFERENTIAL` variant (learned weight, standard cross-attention)
  is unchanged.
- `ResamplingConfig.sliding(...)` — a resampling block whose attention sees `window · (stride + 1)`
  positions on either side, and whose last `sinusoidalBlocks − 1`
  layers gate their feed-forward with `sin(πx)` (`sine_gate` in `pdsl/feed_forward.pdsl`). Chunked
  and sliding-window blocks build the same `resampling_transformer_layer`: a chunked block binds a
  window spanning its chunk, which masks nothing. Both attend through the `windowed_attention` stage,
  which is `windowedScaledDotProductAttention`: a sequence long enough for its window is scored in
  blocks, so the scores grow with the length of the sequence and not with its square.
- `DiffusionTransformerConfig.weightShapes()` and `SAMEAutoEncoder.weightShapes()` — every tensor
  the model reads, under the checkpoint's own name. `StableAudio3MediumCheckpointTest` checks them
  against the published names and shapes, and the model checks the extracted weights against the
  same manifest as it loads them.

`StableAudio3MediumMeasurementTest` (depth 10, `AR_LONG_TESTS=enabled`,
`AR_HARDWARE_MEMORY_SCALE=8`) builds each stage at the released sizes on synthetic weights for a
five-second clip and logs build-and-compile time, kernel count and peak memory. On an Apple
Silicon Metal host it compiled every stage in under 2.5 seconds with 49 to 78 kernels. The medium
transformer step peaked at 7.1 GB of tracked device memory (2.8 GB for the small one), mostly its
5.8 GB of weights. The SAME-L decode peaked at 21.7 GB (0.9 GB for SAME-S);
that figure was taken when its sliding window was a dense mask over the whole sequence, and has not
been measured again since the window is computed in blocks.

**The memory of a SAME-L decode grows with the length of the clip.** Each query is scored against the
51 keys of its block and the two next to it, so a single score tensor is `24 · 17 · 51 · frames` values
(4096 samples per frame), about 340 MB at `MEDIUM_MAX_SAMPLES`; a dense mask would take about 460 GB.
`ResamplingTransformerAssetTest.windowedLayerRunsOverAMinuteOfAudio` runs a layer of narrow heads at the
length of a minute. A full decode of a clip that long has not been measured.

Unsettled, and stated as such where used: the longest clip (the release's model table says 380
seconds, its model overview about 4.75 minutes; `MEDIUM_MAX_SAMPLES` uses 380 seconds), the
published SAME-L parameter count (1.7B in the model overview; the published decoder port states
426M, which this structure reproduces exactly), and the conditioner (taken to be the small model's;
not checked against the gated medium checkpoint). `StableAudio3MediumParityTest` needs reference
fixtures produced as described in `scripts/README.md`; it has not yet been run against the
released weights.

## Integration with Other Modules

### Graph Module
- Uses **Model** and **Block** for layer composition
- **CompiledModel** for optimized execution
- **LayerFeatures** for building layers

### Collect Module
- **PackedCollection** for weight storage
- **TraversalPolicy** for tensor shapes
- **Producer/Evaluable** for lazy computation

### Hardware Module
- GPU/CPU acceleration via **HardwareOperator**
- **ComputeContext** for kernel compilation
- **MemoryData** for efficient memory management

## Environment Configuration

`AR_HARDWARE_LIBS` is auto-detected — do not set it manually. `AR_HARDWARE_DRIVER` is optional and best left unset to auto-detect the best available backend. To force a specific backend, set it to `native`, `cl`, or `mtl` (see [base/hardware/README.md](../../base/hardware/README.md) for the full list and the named-vs-wildcard contract).

## Performance Features

- **KV Caching** - Attention keys/values cached to avoid recomputation
- **Grouped-Query Attention** - Reduces KV cache size by 4x
- **Hardware Compilation** - JIT compilation to native/GPU code
- **Memory Efficiency** - KV caches rely on zero-fill at allocation to avoid numerical issues;
  see [ml-inference-pipeline.md](../../docs/internals/ml-inference-pipeline.md#zero-initialization)
  for which memory providers this currently holds for
- **Batch Processing** - Support for processing multiple sequences

## Testing

Tests are organized by component:

```bash
# Run all ML tests
mvn test -pl ml

# Specific test
mvn test -pl ml -Dtest=Qwen3SyntheticTest
```

Test output is logged to files for review:
```java
Console.root().addListener(OutputFeatures.fileOutput("test_output.txt"));
```

## Dependencies

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-graph</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>

<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-collect</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>

<dependency>
    <groupId>com.google.protobuf</groupId>
    <artifactId>protobuf-java</artifactId>
    <version>3.25.1</version>
</dependency>
```

## Maven Dependency

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-ml</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## Moonbeam MIDI Foundation Model

The `org.almostrealism.ml.midi` package implements Moonbeam — a ~200M parameter LLaMA-style transformer for symbolic music generation. Two architectural features distinguish it from standard transformer implementations:

### Compound MIDI Tokenization

Each MIDI note is represented as a **6-tuple compound token**, not a single integer:

| Index | Attribute | Vocab Size | Encoding |
|-------|-----------|-----------|---------|
| 0 | Onset (relative delta) | 4099 | `onset[i] - onset[i-1]` in ticks |
| 1 | Duration | 4099 | Note duration in ticks |
| 2 | Octave | 13 | `pitch // 12` |
| 3 | Pitch class | 14 | `pitch % 12` (+ 2 reserved) |
| 4 | Instrument | 131 | MIDI program number (128 = drums) |
| 5 | Velocity | 130 | MIDI velocity (+ 2 reserved) |

Special tokens: SOS = all -1, EOS = all -2, PAD = all -3.

`MidiTokenizer` in `studio/music/` converts standard MIDI files to compound token sequences. `MidiFileReader`/`MidiFileWriter` use `javax.sound.midi` (standard JDK, no external dependency).

### Fundamental Music Embedding (FME)

Sinusoidal embedding for continuous attributes — mathematically identical to positional encoding but with a learnable bias and linear projection:

```
angle_rates = 1 / base^(2*(i//2) / dim)
encoding[2i]   = sin((value + bias) * angle_rates[i])
encoding[2i+1] = cos((value + bias) * angle_rates[i])
output = Linear(encoding)
```

`FundamentalMusicEmbedding` implements `Block` for a single attribute. `CompoundMidiEmbedding` concatenates 5 FME embeddings (onset, duration, octave, pitch, velocity) and one standard instrument embedding lookup into a `hidden_size` vector (6 × 320 = 1920 for Moonbeam).

### Multidimensional Relative Attention (MRA)

The 12 attention heads are partitioned into 6 groups of 2. Each group applies RoPE with a different theta and position IDs derived from the corresponding attribute values, rather than sequential position IDs. This is handled in `AttentionFeatures` — pass attribute-derived position tensors instead of sequential indices.

### GRU Decoder

A stacked GRU (4 layers in the paper configuration, 2 in the 309M checkpoint) that autoregressively decodes 7 tokens per note from the transformer's hidden state. Its structure is the PDSL asset `pdsl/midi/gru_decoder.pdsl`: a start model (the summary projection, written into every layer's row of the hidden state) run once per note, and a step model (per layer: read the layer's hidden-state row, GRU cell, write the row back; then the logits head) run once per token. The GRU hidden state is a `[layers, decoderHiddenSize]` state collection the two models share, like the attention KV cache. `GRUDecoder.java` binds the checkpoint weights (`GRUDecoder.load(stateDict, config)`), compiles the two models, and runs the decode loop — token selection and the embedding lookup of the chosen token happen between forward passes.

### MoonbeamMidi

Top-level entry point that wires together:
- `CompoundMidiEmbedding` → transformer layers → `GRUDecoder` → output
- `StateDictionary` for weight loading from protobuf format
- `AutoregressiveModel` for compound token generation

### Key Classes

| Class | Package | Role |
|-------|---------|------|
| `MoonbeamMidi` | `org.almostrealism.ml.midi` | Top-level model |
| `GRUDecoder` | `org.almostrealism.ml.midi` | GRU decoder built from `gru_decoder.pdsl` |
| `CompoundMidiEmbedding` | `org.almostrealism.ml.midi` | 6-attribute compound embedding |
| `FundamentalMusicEmbedding` | `org.almostrealism.ml.midi` | Sinusoidal embedding, single attribute |
| `MidiTokenizer` | `org.almostrealism.music.midi` | MIDI → compound token conversion |
| `MidiFileReader` | `org.almostrealism.music.midi` | Standard MIDI file parsing |
| `MidiCompoundToken` | `org.almostrealism.music.midi` | 6-tuple note representation |

---

## Protobuf Disk Store

`org.almostrealism.persist.index` provides a general-purpose key-value store for datasets up to ~10 GB with bounded memory usage via `FrequencyCache`.

### ProtobufDiskStore

Generic over `T extends com.google.protobuf.Message`. Records are written in protobuf wire format using `writeDelimitedTo` — no wrapper messages, no double serialization. The store is already available in `ar-ml` (which has the protobuf-maven-plugin and dependency).

```java
// Construct with root directory, protobuf parser, and memory/batch budget
ProtobufDiskStore<MyRecord> store = new ProtobufDiskStore<>(
    new File("/data/store"),
    MyRecord.parser(),
    500 * 1024 * 1024L,  // 500 MB max in memory
    4 * 1024 * 1024      // target batch file size in bytes (4 MB)
);

// Or use the two-argument constructor for the default memory/batch budget
ProtobufDiskStore<MyRecord> defaultStore = new ProtobufDiskStore<>(
    new File("/data/store"), MyRecord.parser());

store.put("id-1", myRecord);
MyRecord r = store.get("id-1");
store.scan(record -> process(record));
store.pairwiseScan((a, b) -> compare(a, b));  // Visits every unordered pair exactly once
store.close();
```

**Data layout:**
```
<store-root>/
├── index.bin          # DiskStoreIndex: record ID → (batch_id, byte_offset)
├── hnsw.bin           # HnswIndex for vector search (if vectors were stored)
├── hnsw.model         # Model whose vectors hnsw.bin holds (if one was declared via setIndexModel)
├── batch_0000.bin     # Length-delimited protobuf records
├── batch_0001.bin
└── ...
```

Batch files default to ~4 MB each. The index is loaded into memory on startup. Records are loaded batch-by-batch into `FrequencyCache`.

The store is safe to use from several threads (for example, one adding records while another flushes periodically). A record is durable once a flush has written its batch file and committed `index.bin`, which is replaced atomically through `index.bin.tmp`; an interrupted write leaves the previous index intact, and batch files the index does not refer to are ignored. See [The Vector Index](../../docs/internals/vector-index.md) for what survives an interruption at each point.

### HnswIndex — Vector Search

`HnswIndex` builds a Hierarchical Navigable Small World graph over `PackedCollection` vectors, all held in one contiguous `[capacity, dimension]` store. Every similarity computation — normalizing a vector on insert, or scoring a query against the whole store — is a single compiled `Evaluable` dispatch; at the scales this index currently serves, that whole-store dispatch is cheap enough that both construction and search use exact scores rather than walking the layered graph. The graph is still built and persisted from those exact neighbors so a batched graph traversal can become the search strategy later without a format change.

Integrated into `ProtobufDiskStore` via the `put(id, record, vector)` overload:

```java
// Store with embedding vector (fragment — PackedCollection is not generic)
PackedCollection vector = new PackedCollection(shape(768));
vector.set(0, embedding);  // load a 768-dim embedding
store.put("id-1", myRecord, vector);

// Search by vector similarity
List<SearchResult<MyRecord>> results = store.search(queryVector, 10);  // top-10
// SearchResult<T> has: id, record, similarity (cosine by default)
```

`searchIdentifiers(query, topK)` returns the nearest ids and scores (`HnswIndex.IdScore`) without loading any record; `search` is built on it and loads each result's record.

Use `insertEmbedding(id, vector)` to add a vector for a record that is already persisted, without rewriting the record itself — useful for backfilling an index onto an existing store.

**Parameters:** `M=16` (connections per node, higher = better recall, more memory), `efConstruction=200` (build quality), `efSearch=50` (query-time candidate list, tunable via `setEfSearch`/`getEfSearch`, currently unused by the exact-scoring search path).

**Memory:** Vectors are held once in the contiguous store (`capacity * dimension * 4` bytes), not duplicated per node; each node's additional cost is its per-layer neighbor lists (ID + score per edge). The index is persisted as `hnsw.bin` and reloaded on startup.

For the end-to-end pipeline — the on-disk layout, the save/load format, and how the index is tied to the embedding model that produced its vectors (the `hnsw.model` marker and the model-keyed rebuild) — see [The Vector Index](../../docs/internals/vector-index.md).

### Collection Data Memory

`org.almostrealism.persist.assets` provides the read-only `Memory` surface that
`StateDictionary` places weight tensors behind. Together they let a tensor stay in
its protobuf file until a kernel first reads it; a model whose weights no kernel
ever asks for costs neither the Java heap nor the device:

- **`CollectionEncoder`** — encode/decode a `PackedCollection` to protobuf `CollectionData`, as floating-point (`Precision`) or, with a `NumberSystem` of `I32`/`I64`, as an exact integer payload that rejects non-whole or out-of-range values. The deferred `decode` forms hand back a collection whose values are read from the encoding on demand, never copied off it.
- **`CollectionDataPayload`** — the value-carrying fields of `CollectionData` (`data` FP64, `data_32` FP32, `data_i32`, `data_i64`), each bound to the `NumberSystem` its values are stored as. A `CollectionData` carries exactly one payload; the integer payloads are fixed-width so a value can be addressed by offset without parsing. See [state-dictionary.md](../../docs/internals/state-dictionary.md).
- **`CollectionDataMemoryProvider`** — the shared `"PROTOBUF"` `MemoryProvider` exposing collection data as read-only memory. Default `allocate(int)` rejects empty allocation (memory is created only from existing messages or file references); the default `setMem(...)` rejects writes — migration to a device is one-way.
- **`CollectionDataMemory`** — the abstract `Memory` implementation the provider returns.
- **`ParsedCollectionDataMemory`** — memory backed by a `CollectionData` already on the heap. Skips the device allocation when no kernel ever reads the values.
- **`MappedCollectionDataMemory`** — memory backed by values still in the file they were written to. The values are read through a `FileMapping` of the file when a kernel first needs them.
- **`CollectionDataReference`** — locates collection data inside a message by descending a path of field numbers, and reports the byte range and precision of its values without parsing them. `MappedCollectionDataMemory` is built on top of one of these.
- **`EncodedMessage`** — bytes of a protobuf message with field positions locatable without decoding. `CollectionDataReference` walks one of these to find what it needs.

The `CollectionDataMemoryProvider` memory is consulted on first kernel use and migrates to the device lazily, so a `StateDictionary` weight that nothing uses costs nothing.

---

## Further Reading

- See **ar-graph** module for Model and Block composition
- See **ar-collect** module for PackedCollection fundamentals
- See **ar-hardware** module for acceleration setup
- See **CLAUDE.md** for development guidelines and patterns
