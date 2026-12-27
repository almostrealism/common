# ML Inference Pipeline Internals

## Overview

This document explains how the Almost Realism ML inference pipeline works — from
loaded weights to generated tokens. It covers the KV cache lifecycle, autoregressive
generation loop, attention computation flow, and cross-attention for diffusion models.

For compilation pipeline details (how `Producer` graphs become native kernels), see
[computation-graph-to-process-tree.md](computation-graph-to-process-tree.md),
[process-optimization-pipeline.md](process-optimization-pipeline.md), and
[backend-compilation-and-dispatch.md](backend-compilation-and-dispatch.md).

### High-Level Pipeline

```
StateDictionary           Model Build              Compile              Generate
 (protobuf files)    ─>   (Producer graph)    ─>   (native kernels)  ─>  (tokens)

 ┌──────────────┐     ┌───────────────────┐    ┌────────────────┐    ┌──────────────┐
 │ .pb weight   │     │ Model()           │    │ CompiledModel  │    │ Autoregressive│
 │ files on     │────>│  .add(transformer)│───>│  .forward(in)  │───>│  Model       │
 │ disk         │     │  .add(rmsnorm)    │    │  returns logits│    │  .next()     │
 │              │     │  .add(dense)      │    │                │    │  returns tok │
 └──────────────┘     └───────────────────┘    └────────────────┘    └──────────────┘
       │                      │                       │                     │
  StateDictionary       AttentionFeatures       Process.optimize()   AutoregressiveModel
  loads weights         builds attention        compiles to GPU      manages generation
  from protobuf         blocks with caches      or CPU kernels       loop and sampling
```

**Key classes in the pipeline:**

| Stage | Class | Location |
|-------|-------|----------|
| Weight loading | `StateDictionary` | `engine/ml/src/.../ml/StateDictionary.java` |
| Model building | `AttentionFeatures` | `engine/ml/src/.../ml/AttentionFeatures.java` |
| Position encoding | `RotationFeatures` | `engine/ml/src/.../ml/RotationFeatures.java` |
| Compilation | `Model.compile()` | `domain/graph/src/.../model/Model.java` |
| Generation | `AutoregressiveModel` | `engine/ml/src/.../ml/AutoregressiveModel.java` |
| Model implementation | `Qwen3` | `engine/ml/src/.../ml/qwen3/Qwen3.java` |

---

## KV Cache Architecture

The KV cache is the most performance-critical component of autoregressive inference.
It stores previously computed key and value projections so that each generation step
only needs to compute projections for the new token, not the entire sequence.

### Where the Structure Lives

The attention structure itself is not assembled in Java. It is described by the PDSL
asset `engine/ml/src/main/resources/pdsl/attention.pdsl`, whose `attention`,
`attention_qk_norm` and `attention_mra` layers spell out every stage of one forward
pass — normalization, projections, rotary embedding, the cache writes, scores, mask,
softmax, weighted values and the output projection. (The language these assets are written
in, including what each built-in they call computes, is described in the
[PDSL Language Reference](pdsl-language.md).) The Java side,
`AttentionFeatures.attention(...)`, is a thin loader: `attentionArguments` binds the
arguments (allocating and clearing the caches unless the caller supplies its own),
`attentionLayer` parses the asset and builds the requested layer through
`PdslLoader.buildLayer`. The caches are state that every attention layer of the asset takes
as its last two parameters, so a model gives each of its layers a pair of its own:

```
layer attention(..., epsilon: float,
                key_cache: weight, value_cache: weight) -> [1, heads * head_size] {
```

### Cache Allocation

Each attention layer reads and writes two caches — one for keys, one for values. They are
`(seqLen, dim)` where `dim = heads * headSize` and `heads` is the number of *query*
heads, not KV heads: row `s` holds token `s`'s key (or value) as one `headSize` slice
per query head.

```java
// AttentionFeatures.attentionArguments — the self-allocating overload
PackedCollection keyCache = new PackedCollection(shape(seqLen, dim));
PackedCollection valueCache = new PackedCollection(shape(seqLen, dim));
keyCache.clear();
valueCache.clear();
return attentionArguments(heads, kvHeads, rmsAttWeight, wk, wv, wq, wo,
        seqLen, position, epsilon, keyCache, valueCache);
```

The self-allocating overloads are the only place the cached attention family allocates
caches, and the caches they allocate are sealed inside the compiled block. A caller that
needs to own the decode state — to clear the caches when a new sequence starts and release
them when the compiled block is destroyed — passes its own pair to the caller-supplied
overloads instead: `attention(..., epsilon, keyCache, valueCache, requirements)` and the
`attentionArguments` overloads ending in `keyCache, valueCache`. Those overloads allocate
nothing; they reject a null cache or one whose shape is not `(seqLen, dim)` (with `seqLen`
the rotary table's row count) with an `IllegalArgumentException` before compilation.
`CausalLanguageModel.decodeModel` owns its decode state the same way: it binds the caches it allocates
as the `key_cache` and `value_cache` of each block's `causal_lm_decode_block` layer of
`causal_lm.pdsl`, which passes them to the `attention` layer (see
[Single-Position KV-Cache Decode](#single-position-kv-cache-decode-for-the-self-hosted-lm)).

For a Qwen3-4B model (32 query heads, 8 KV heads, headSize=112, seqLen=131072):
- Key cache: `(131072, 3584)` = ~1.8 GB per layer
- Value cache: same shape = ~1.8 GB per layer
- Total per layer: ~3.6 GB
- Total for 36 layers: ~130 GB (in practice, shorter seqLen is used)

### Unwritten Positions

A cache starts cleared to zeros, so the rows of positions that have not been
generated yet contribute zero to the dot product with the query. That alone is not
enough — a zero score is not a negligible one after softmax — so the causal mask adds
`-10000` to every column after the current position, and softmax assigns those
positions ~0 probability. Both mechanisms are visible as stages of the asset
(`causal_mask(position)` followed by `softmax()`).

The caches are cleared explicitly rather than relying on allocation: zero-initialization of a
freshly allocated `PackedCollection` is a property of the active `MemoryProvider`, not of
`PackedCollection` itself (`JVMMemoryProvider` backs each allocation with a `new double[len]`,
which the JVM zero-fills, but the mechanism is provider-specific). The self-allocating
`attentionArguments` overload calls `clear()` on both caches it allocates, and a caller that
supplies its own caches is responsible for clearing them — `CausalLanguageModel.decodeModel`
clears the caches it allocates, and `KeyValueCacheAutoregressiveModel.reset()` clears them
again at every sequence boundary.

### GQA Expansion Strategy: Expand at Write Time

The caches use **expanded** shape `(seqLen, heads, headSize)` rather than compact
shape `(seqLen, kvHeads, headSize)`. This is a deliberate design choice:

```
Compact caches (NOT used):                Expanded caches (USED):
┌─────────────────────────┐               ┌─────────────────────────────────────┐
│ (seqLen, kvHeads=8,     │               │ (seqLen, heads=32, headSize=112)    │
│  headSize=112)          │               │                                     │
│                         │               │ KV head 0 data replicated to        │
│ Requires GQA expansion  │               │ query heads 0,1,2,3                 │
│ at EVERY read during    │               │ KV head 1 data replicated to        │
│ attention computation   │               │ query heads 4,5,6,7                 │
└─────────────────────────┘               │ ... etc                             │
                                          └─────────────────────────────────────┘
                                          GQA expansion done ONCE at write time
```

**Why expand at write time:**
- Each cache slot is written once (at position `p`) but read at every subsequent step
- Expanding during write (`O(1)` operations per step) avoids repeated expansion during
  read (`O(n)` operations per step where `n` grows with context length)
- Expanded caches let the score and weighted-value stages treat every query head
  alike (no GQA logic during the hot path)

The expansion is the `repeat_each(heads / kv_heads)` stage of the asset, backed by
`LayerFeatures.repeatEach`: a single `gather` whose indices duplicate each `(kvHeads,
headSize)` row `heads / kvHeads` consecutive times. With `kv_heads == heads` the stage
is a pass-through and adds no kernel.

```java
// For output index i in [0, dim):
//   outputHead = i / headSize
//   kvHead = outputHead / headsPerKvGroup
//   inputIdx = kvHead * headSize + (i % headSize)
```

### Cache Write

After the key/value projections (with optional QK-Norm, RoPE, and GQA expansion), the
`keys` and `values` branches of the asset end in a cache write at the current
position:

```
branch keys {
    dense(wk, bk)
    rotate_heads(kv_heads, head_size, freq_cis, position)
    repeat_each(heads / kv_heads)
    cache_write(key_cache, position)
}
branch values {
    dense(wv, bv)
    reshape([kv_heads, head_size])
    repeat_each(heads / kv_heads)
    cache_write(value_cache, position)
}
```

`cache_write(cache, position)` is backed by `LayerFeatures.cacheWrite`: a
`CollectionSlotUpdateComputation` assigned into the cache through `into(...)`, so the
row replacement is part of the compiled operation order rather than a host-side copy.
The stage passes its input through unchanged. A branch runs before the path that
follows it, so both caches already hold the current token when the scores are
computed. The row written is `position mod rows` (the cache's own row count, so no
caller passes it): below `seqLen` that is row `position`, and past it the caches are
rings that keep the most recent `seqLen` keys and values, which is what lets a decode
continue past `seqLen` (see
[Single-Position KV-Cache Decode](#single-position-kv-cache-decode-for-the-self-hosted-lm)).
`cache_read` addresses its row the same way.

```
Cache state at position=3:

Position:  0       1       2       3       4    ...  seqLen-1
         ┌───────┬───────┬───────┬───────┬───────┬───┬────────┐
Keys:    │ k[0]  │ k[1]  │ k[2]  │ k[3]  │  0    │...│   0    │
         │(1,dim)│(1,dim)│(1,dim)│(1,dim)│(zeros)│   │(zeros) │
         └───────┴───────┴───────┴───────┴───────┴───┴────────┘
                                    ▲
                                 Written this step
```

### Cache Read

The `attend` layer of the asset reads the whole of each cache: the key cache when the
scores are computed against the current query, the value cache when the attention
weights are applied.

```
layer attend(heads: int, head_size: int, position: scalar,
             key_cache: weight, value_cache: weight) -> [heads, head_size] {
    attention_scores(key_cache)
    scale(1 / sqrt(head_size))
    causal_mask(position)
    softmax()
    weighted_values(value_cache)
}
```

`attention_scores` (`AttentionFeatures.attentionScores`) and `weighted_values`
(`AttentionFeatures.weightedValues`) take the cache as a `Producer`, giving the
computation access to all cached rows across all positions. The causal mask then
prevents attending to future (unwritten) positions.

### Causal Masking

A dynamic causal mask prevents the model from attending to future positions. The
`causal_mask(position)` stage is backed by `AttentionFeatures.causalMask`:

```java
CollectionProducer indices = integers(0, seqLength);
CollectionProducer maskRow = greaterThan(indices, position, c(-10000.0), c(0.0), false);
CollectionProducer mask = maskRow.reshape(1, 1, seqLength).repeat(heads);
```

This creates a mask vector where `mask[i] = 0` if `i <= position` (attend) and
`mask[i] = -10000` if `i > position` (block). Adding `-10000` to attention scores
before softmax makes those positions effectively zero probability:

```
At position=3, seqLen=8:
mask = [0, 0, 0, 0, -10000, -10000, -10000, -10000]
         ▲  ▲  ▲  ▲     ▲
       can attend    blocked (future positions)
```

### Memory Layout

Caches are stored as `PackedCollection` objects, which are handles to contiguous
memory blocks that may reside on GPU or CPU. The `TraversalPolicy` defines how
multi-dimensional indexing maps to flat memory offsets.

A cache with shape `(seqLen, heads, headSize)`:
- `cache[pos][head][i]` → flat offset: `pos * heads * headSize + head * headSize + i`
- When reshaped to `(seqLen, dim)`: `cache[pos][j]` → flat offset: `pos * dim + j`

Both views share the same underlying memory — reshape is zero-copy.

---

## Autoregressive Generation Loop

`AutoregressiveModel<T>` (`engine/ml/src/.../ml/AutoregressiveModel.java`) orchestrates
token-by-token generation. It is generic in the token type — `Integer` for text models
and structured token types (e.g. `MidiCompoundToken`) for MIDI — and wraps a compiled
transformer model with the position bookkeeping, prompt handling, and sampling
infrastructure that generation needs. The class is bound to the device: the sequence
position is maintained on the device by compiled operations, and only the data that
the host actually needs to make the next sampling decision is read back. Greedy
decoding pulls a single `argmax` index off the device (`indexOfMax.evaluate(logits)
.toDouble(0)`), while temperature sampling reads the full vocabulary array via
`sampleToken`'s `toArray(0, vocabSize)` so it can renormalize and pick from the
distribution.

### Components

```java
// AutoregressiveModel
public class AutoregressiveModel<T> {
    private final PackedCollection position;       // Shared device-resident step counter
    private final Runnable resetPosition;         // Compiled once: position = 0
    private final Runnable advancePosition;       // Compiled once: position += 1
    private final Consumer<T> token;              // Loads the current token into the input buffer
    private final Supplier<PackedCollection> forward;  // Runs the compiled model
    private final Function<PackedCollection, T> sample; // Maps logits to the next token
    private PackedCollection temperature;            // Single-element, host-writable

    private int currentStep;                      // Host-side mirror of `position`
    private T currentToken;
    private T[] prompt;
    private int promptLength;
    private PackedCollection cachedOutput;        // Logits from the previous forward pass
}
```

The position is a single-element `PackedCollection` shared with the model's computation
graph — attention reads it as `p(position)` to index the KV cache and apply RoPE. It is
never written from the host: `resetPosition` and `advancePosition` are compiled once
over constants and reused for every token of every sequence. Writing the position per
step from the host (e.g. by assigning a constant built from the step index) would
compile a distinct operation for every position in the sequence.

### Factory Method

The `of()` factory wraps a compiled text model in an anonymous `AutoregressiveModel`
subclass that implements the generation steps by overriding `load`, `forward` and
`sample` (the same pattern `SlidingWindowAutoregressiveModel` uses):

```java
// AutoregressiveModel.of()
public static AutoregressiveModel<Integer> of(CompiledModel model,
                                             PackedCollection position,
                                             IntFunction<PackedCollection> tokenEmbed) {
    return of(model, position, tokenEmbed, new Random());
}

public static AutoregressiveModel<Integer> of(CompiledModel model,
                                             PackedCollection position,
                                             IntFunction<PackedCollection> tokenEmbed,
                                             Random random) {
    PackedCollection in = new PackedCollection(model.getInputShape());
    int vocabSize = model.getOutputShape().getTotalSize();

    PackedCollection temperature = new PackedCollection(1);

    Evaluable<PackedCollection> indexOfMax = Ops.o().indexOfMax(Ops.o().x(vocabSize)).get();

    // Greedy selection reads the argmax back from the device; kept a factory-local lambda
    // so that device read stays at the `of` pipeline boundary, not in the sample override.
    ToIntFunction<PackedCollection> greedy =
            logits -> (int) indexOfMax.evaluate(logits).toDouble(0);

    return new AutoregressiveModel<>(position, temperature) {
        @Override
        protected void load(Integer t) {
            in.setFrom(0, tokenEmbed.apply(t), 0, model.getInputShape().getTotalSize());
        }

        @Override
        protected PackedCollection forward() {
            return model.forward(in);
        }

        @Override
        protected Integer sample(PackedCollection logits) {
            if (getTemperature() == 0.0) {
                return greedy.applyAsInt(logits);
            }

            return sampleToken(logits, vocabSize, getTemperature(), getTopP(), random);
        }

        @Override
        public void destroy() { /* releases indexOfMax, in and temperature */ }
    };
}
```

The factory samples through the same `sampleToken` path as
`SlidingWindowAutoregressiveModel`: at a positive temperature the raw logits are
tempered, softmaxed and (when `topP < 1.0`) nucleus-filtered exactly once, with the
generator's configured temperature and top-p, so both generators sample identically
from the same logits under the same temperature, top-p and seed. The three-argument
factory delegates to a four-argument overload that accepts a caller-supplied
`Random`, so sampling can be made reproducible. Because the anonymous subclass
overrides `sample`, it reads `getTemperature()` and `getTopP()` through `this` — no
self-reference holder is needed; the top-p threshold is host-only state and never
enters the computation graph. Earlier the factory tempered and softmaxed on the device and
then called `sampleToken(logits, vocabSize, 1.0, 1.0, random)`, which re-softmaxed
the already-softmaxed distribution — a double transform that made the two generators
sample differently for the same logits and temperature. Greedy decoding
(temperature `0`) is unchanged: it still reduces on the device via `indexOfMax`.

Note the use of `setFrom` for the token-embedding copy — the recent
`setmem-policy-phases` work retired the `setMem(int, double[], int, int)` bulk-host-array
overload from `MemoryData`, and the consumer created here is the sanctioned way to
move one device buffer into another.

In Qwen3, this is wired as:

```java
// Qwen3
return AutoregressiveModel.of(compiledModel, position, this::embedding);

// Qwen3.embedding(int): the token's row of model.embed_tokens.weight
protected PackedCollection embedding(int token) {
    return stateDict.get("model.embed_tokens.weight").range(shape(1, config.dim), token * config.dim);
}
```

`embedding` is protected so that a model whose prompt carries other inputs in place of some
tokens can override it: `Qwen3OmniCaptioner` feeds encoded audio rows in place of the
`<|audio_pad|>` placeholders' embeddings.

`position` is created earlier in the same method of `Qwen3` as a single-element
`PackedCollection` and passed to attention as `p(position)` so the model reads the
current step from the device.

### Single-Position KV-Cache Decode for the Self-Hosted LM

`KeyValueCacheAutoregressiveModel` is the cache-decode counterpart of
`SlidingWindowAutoregressiveModel` for the self-hosted `CausalLanguageModel`. Where the
sliding-window generator re-runs a full `(seqLen, vocabSize)` forward pass per byte, this
generator decodes one position at a time, scoring the new position against each layer's
cached keys and values. It is a dedicated `AutoregressiveModel<Integer>` subclass rather
than an `of()` wrapper because it holds the per-layer caches the compiled decode model reads
and writes, and `reset()` must clear them so a new sequence does not read a previous one's
cached entries — a handle the `of()` factory, which owns only its input buffer, position,
temperature and sampling, does not have. The caches are not allocated inside the attention
layers: `CausalLanguageModel.decodeModel(position, keyCaches, valueCaches)` allocates one
cleared `(seqLen, dim)` key cache and value cache per block, binds them as the `key_cache` and
`value_cache` of that block's `causal_lm_decode_block` layer of `causal_lm.pdsl`, and appends them
in block order to the two lists it is given (which must be empty). The generator passes its own
lists, so it can clear the caches in `reset()` and release them in `destroy()`. `load()` refuses a step at or beyond
`seqLen` with an `IllegalStateException` rather than overwrite the oldest cached position.

The decode model is built by `CausalLanguageModel.decodeModel`, which the generator compiles
and owns, from the `causal_lm_decode_block` layer of `causal_lm.pdsl` (once per block) and its
`causal_lm_head` layer. The decode block bridges the trained weight layout to the cached
`attention` layer of `attention.pdsl` without copying a weight: it reads the fused QKV
`(3·dim, dim)` weight of its block as three contiguous `(dim, dim)` query, key and value views
(sections 0, 1 and 2, as the full-sequence `sequence_attention` slices them), and the cached
attention rotates queries and keys from the stored `rope_inv_freq` directly, computing the angle
`position · invFreq[i]` at whatever the position is. That rotation equals the one the
full-sequence `sequence_rope` applies at the same row (both use the split-half convention with
that angle), so greedy decoding agrees with the full forward.
The feed-forward is the asset layer the full window uses, and the head shares the full window's
final normalization and output projection (`causal_lm_logits`) and its log-softmax.
No weights are copied: the decode variant is built over the model's own `StateDictionary`,
which stays the caller's, exactly as a second training compilation would be.

The same decode model runs past `seqLen`, and `SlidingKeyValueCacheAutoregressiveModel` — a
subclass of the bounded generator whose `load()` does not refuse — decodes through it for
sequences longer than `seqLen`, up to the precision bound on the device-resident position that
its Javadoc states. Three properties make that correct: each cache is a ring (`cache_write`
writes row `position mod seqLen`, so it holds the most recent `seqLen` positions); the rotation
has no table to run off the end of; and `causal_mask(position)` masks the columns after
`position`, which past `seqLen` is none of them, so every slot of a full ring is attended. A key
keeps the rotation of the absolute position it was written at and is never re-rotated: rotary
attention scores depend only on the difference between the query and key positions, so the
scores are those of the same keys re-placed at `0..seqLen-1`, and since a key and its value share
a slot and softmax does not depend on slot order, the ring's order does not matter. For a
single-block model this decodes exactly what the sliding window decodes. In a deeper model the
two differ by design: the sliding window re-encodes its window on every step, so the deeper
blocks' keys and values of its oldest tokens are recomputed without the tokens that have left
it, while the ring keeps the keys and values each token was decoded with. Each block attends to
`seqLen` positions of the block below it (the sliding-window attention of Mistral-style models),
so the receptive field of a `depth`-block model is `depth · (seqLen − 1) + 1` positions.
`SlidingKeyValueCacheAutoregressiveModelTest` pins both: a single-block model decodes the sliding
window's tokens for three context lengths, greedily and sampling from the same seed, and a
two-block model's output stops depending on a token exactly when both blocks' windows have moved
past it.

### Two-Phase Operation

The `next()` method of `AutoregressiveModel` implements two distinct phases:

```
Phase 1: PROMPT (currentStep < promptLength)
─────────────────────────────────────────────
Step 0: Feed prompt[0] at position 0 → get logits → cache logits
Step 1: Feed prompt[1] at position 1 → get logits → cache logits
Step 2: Feed prompt[2] at position 2 → get logits → cache logits
  ...
Step N-1: Feed prompt[N-1] at position N-1 → get logits → cache logits

Returns: prompt token at each step (NOT sampled from logits)
Purpose: Build KV cache for prompt context

Phase 2: GENERATION (currentStep >= promptLength)
─────────────────────────────────────────────────
Step N:   Sample from cached logits → feed sampled token at position N → cache new logits
Step N+1: Sample from cached logits → feed sampled token at position N+1 → cache new logits
  ...

Returns: sampled token at each step
Purpose: Generate new tokens autoregressively
```

**Key detail:** In the generation phase, the token is sampled from the *previous*
step's cached output before the current forward pass. This is because the model's
output at step `t` predicts the token at position `t+1`:

```java
// AutoregressiveModel.next()
public T next() {
    if (currentStep < promptLength) {
        token.accept(prompt[currentStep]);
        cachedOutput = forward.get();
        currentToken = prompt[currentStep];
    } else {
        currentToken = sample.apply(cachedOutput);
        token.accept(currentToken);
        cachedOutput = forward.get();
    }

    advance();
    return currentToken;
}
```

`advance()` runs the compiled `advancePosition`
operation and increments the host-side `currentStep`, keeping the two in lock-step.
`reset()` zeros the device position, the host
step index, and discards the cached output before a new sequence.

### Position Tracking

The shared `position` collection is read by the model's computation graph at three sites:

1. **RoPE computation** — to look up the correct rotation frequencies for this position
2. **Cache indexing** — to write K/V projections to the correct cache slot
3. **Causal mask** — to block attention to positions beyond the current one

Because `position` is a `PackedCollection` passed to attention as `p(position)`, the
attention operation reads its current value from the device at dispatch time. The host
never assigns it; `resetPosition` and `advancePosition` are the only writers.

### Token Embedding

The `token` consumer loads the current token's representation into the model's input
buffer. For Qwen3 the representation is a `(1, dim)` slice of the embedding matrix
extracted at the token ID:

```java
// Qwen3
t -> tokenEmbeddings.range(shape(1, config.dim), t * config.dim)
```

The factory's consumer wraps this in a `setFrom` so the slice is copied into the
fixed input buffer that the compiled model reads.

For a model whose tokens carry several attribute values rather than a single ID —
such as the compound MIDI tokens produced by the Moonbeam model implemented in this
repository (`org.almostrealism.ml.midi`) — `AutoregressiveModel.tokenLoader`
builds the loader instead. It compiles the
embedding once, with the token's values as a kernel argument, and assigns the result
directly into the input on the device; each step only writes the packed values and
runs that one operation, so no intermediate embedding is copied back through the host.
Building the embedding from a token's values as literals would instead compile a
different program for every distinct token — the cost every step would otherwise pay.

### Temperature Sampling

The `sample` override inside `of()`
handles both greedy and sampling modes. `temperature` is a host-writable single-element
collection updated by `setTemperature`, read back through `getTemperature()`:

```java
// Greedy path
if (getTemperature() == 0.0) {
    return greedy.applyAsInt(logits);   // (int) indexOfMax.evaluate(logits).toDouble(0)
}

// Sampling path — temper, softmax and (when topP < 1.0) nucleus-filter once
return sampleToken(logits, vocabSize, getTemperature(), getTopP(), random);
```

`sampleToken` is the static, host-side sampling
helper. It reads the logits once with `toArray(0, vocabSize)` — a single
sanctioned device-to-host transfer at the step boundary — and operates on the
resulting host array, applying temperature scaling, a stable softmax, optional
nucleus (top-p) filtering, and categorical sampling. The recent
`setmem-policy-phases` work changed sampling from per-element `toDouble(i)` calls to
this single bulk read after the same per-element pattern produced ~17 million native
readbacks during `MoonbeamValueDistributionTest.testSoftmaxAndSampling`
(10.3s → 0.14s).

- **Temperature = 0:** Greedy decoding — always picks the highest-probability token
- **Temperature > 0:** Divides logits by temperature before softmax, then samples
  from the resulting probability distribution. Higher temperature = more random.
- **Top-p < 1.0 (nucleus sampling):** Applied on top of temperature sampling, it
  restricts each draw to the smallest set of most probable tokens whose cumulative
  probability reaches `p`, renormalizes over that set, and samples within it, cutting
  off the unreliable low-probability tail. `getTopP()`/`setTopP(double)` on
  `AutoregressiveModel` carry the threshold (default `1.0`, meaning no filtering;
  valid range `(0, 1]`); both `SlidingWindowAutoregressiveModel` and the `of(...)`
  factory route it through `sampleToken`.

---

## Attention Computation Flow

This section traces data flow through a single attention layer during autoregressive
inference. The structure is the `attention` layer of
`engine/ml/src/main/resources/pdsl/attention.pdsl` (with `attention_qk_norm` and
`attention_mra` as the QK-Norm and per-head-group variants); the primitives it is
composed from are implemented in `AttentionFeatures`, `RotationFeatures` and
`LayerFeatures`, and `AttentionFeatures.attention()` only binds the arguments and
builds the layer.

### Step-by-Step Flow

```
Input: x (1, dim)  —  single token embedding after transformer layers
                │
                ▼
        ┌───────────────┐
        │   RMSNorm     │  Pre-attention normalization
        │  (1, dim)     │
        └───────┬───────┘
                │
       ┌────────┼────────┐
       ▼        ▼        ▼
   ┌───────┐ ┌───────┐ ┌───────┐
   │ Wq    │ │ Wk    │ │ Wv    │   Linear projections
   │(dim,  │ │(kvDim,│ │(kvDim,│   Q: (dim) → (dim)
   │ dim)  │ │ dim)  │ │ dim)  │   K: (dim) → (kvDim)
   └───┬───┘ └───┬───┘ └───┬───┘   V: (dim) → (kvDim)
       │         │         │
       ▼         ▼         │
   ┌───────┐ ┌───────┐    │
   │QK-Norm│ │QK-Norm│    │      Optional per-head RMSNorm
   │(Q)    │ │(K)    │    │
   └───┬───┘ └───┬───┘    │
       │         │         │
       ▼         ▼         │
   ┌───────┐ ┌───────┐    │
   │ RoPE  │ │ RoPE  │    │      Rotary position embeddings
   │ (Q)   │ │ (K)   │    │      at current position
   └───┬───┘ └───┬───┘    │
       │         │         │
       │    ┌────┴────┐    │
       │    │GQA      │    │
       │    │Expand   │    │      kvDim → dim (duplicate KV heads)
       │    │(K)      │    │
       │    └────┬────┘    │
       │         │    ┌────┴────┐
       │         │    │GQA      │
       │         │    │Expand   │  kvDim → dim (duplicate KV heads)
       │         │    │(V)      │
       │         │    └────┬────┘
       │         │         │
       │         ▼         ▼
       │    ┌─────────────────┐
       │    │  Write to cache │  keyCache[position] = expanded_k
       │    │  at position    │  valueCache[position] = expanded_v
       │    └─────────────────┘
       │
       ▼
   ┌──────────────────┐
   │ Q @ K_cache^T    │  Scaled dot-product: (heads, headSize) @ (seqLen, heads, headSize)^T
   │ / sqrt(headSize) │  Output: (heads, seqLen) attention scores
   └────────┬─────────┘
            │
            ▼
   ┌──────────────────┐
   │  + Causal Mask   │  Add -10000 to positions > current
   └────────┬─────────┘
            │
            ▼
   ┌──────────────────┐
   │    Softmax       │  Normalize scores to probabilities
   │  (per head)      │
   └────────┬─────────┘
            │
            ▼
   ┌──────────────────┐
   │ Attn @ V_cache   │  Weighted sum of cached values
   │                  │  Output: (1, dim)
   └────────┬─────────┘
            │
            ▼
   ┌──────────────────┐
   │    Wo            │  Output projection: (dim) → (dim)
   └────────┬─────────┘
            │
            ▼
        Output: (1, dim)  —  added to input via residual connection
```

### 1. QKV Projection

The input `x` (after RMSNorm) is projected into queries, keys, and values using
separate weight matrices. The biases are optional weights: a model without them
(Llama 2, SkyTNT) binds `null`, and `dense()` adds nothing.

```
branch keys   { dense(wk, bk) ... }     // K: (dim) → (kvDim)
branch values { dense(wv, bv) ... }     // V: (dim) → (kvDim)
dense(wq, bq)                            // Q: (dim) → (dim)
```

For Qwen3: `dim=3584`, `kvDim=896` (8 KV heads * 112 headSize).

### 2. QK-Norm (Optional)

The `attention_qk_norm` layer (Qwen3, Gemma2) normalizes each projected query and key
head by head before RoPE:

```
branch keys {
    dense(wk, bk)
    rmsnorm(qk_norm_k, epsilon)
    ...
}
dense(wq, bq)
rmsnorm(qk_norm_q, epsilon)
```

QK-Norm stabilizes attention logits by normalizing Q and K independently. Both norms
use the layer's `epsilon` parameter, the same value as its residual RMSNorm, so a
checkpoint's configured `rms_norm_eps` applies to every RMS normalization in the layer. The weights
have shape `(heads, headSize)` or `(kvHeads, headSize)`; `rmsnorm` takes its
statistic over the last axis of its weights, so every head is normalized by its own
root mean square and scaled by its own row of weights — the `RMSNorm(head_dim)` of the
reference implementation.

### 3. RoPE Application

Rotary position embeddings encode positional information by rotating Q and K vectors
in the complex plane. The `rotate_heads` layer of the asset uses the split-half format
matching PyTorch's Qwen/Llama RoPE:

```
layer rotate_heads(heads: int, head_size: int, freq_cis: weight, position: scalar)
        -> [1, heads * head_size] {
    rope_rotation(heads, head_size, freq_cis, position)
}
```

The per-head form of `rope_rotation` (backed by `splitHalfRopeRotation`) reads the flat
`(kvDim)` input and writes `(kvHeads, headSize)`, pairing element `i` of each head
with element `i + headSize/2`. For each pair `(x1, x2)` and frequency `(cos, sin)` at
the current position:
- `out1 = x1 * cos - x2 * sin`
- `out2 = x2 * cos + x1 * sin`

This is the rotation the three calls `split_half_rope` (`reshapeToSplitHalfRope`),
the shape form of `rope_rotation` (`ropeRotation`) and `merge_half_rope` (`reshapeFromSplitHalfRope`)
apply in turn, expressed as one layer so that each rotation of a query or key
compiles to a single kernel rather than three.

The frequency tensor `freq_cis` has shape `(seqLen, headSize/2, 2)` where position
`p` and frequency index `i` store `[cos(p * theta_i), sin(p * theta_i)]`.
The rotation indexes into this tensor using the current position, so it can rotate
only positions below `seqLen`. `freq_cis` may instead be bound to the
`(headSize/2)` inverse frequencies `theta_i`, in which case `ropeRotation` computes
the angle `p * theta_i` in its kernel and rotates any position; the self-hosted
model's decode does this so that it can run past `seqLen`. The
`attention_mra` layer uses `rotate_head_groups` instead, which rotates each head
group by its own table at its own position (`mra_rope_rotation`).

### 4. GQA Expansion

For models with fewer KV heads than query heads (e.g., Qwen3: 8 KV heads, 32 query
heads), the key and value rows are expanded by duplicating each KV head's data before
the cache write:

```
repeat_each(heads / kv_heads)
```

`LayerFeatures.repeatEach` is a single gather with graph-computed indices:

```
Input:  (8, 112)   = 8 KV heads * 112
Output: (32, 112)  = 32 query heads * 112

KV head 0 → duplicated to query heads 0, 1, 2, 3
KV head 1 → duplicated to query heads 4, 5, 6, 7
...
KV head 7 → duplicated to query heads 28, 29, 30, 31
```

### 5. Scaled Dot-Product Attention with Causal Mask

After the cache writes, the `attend` layer computes the scores between the current
query and all cached keys, scales, masks, normalizes and applies the weights:

```
attention_scores(key_cache)      // scores[h][s] = sum_i(Q[h][i] * K[s][h][i])
scale(1 / sqrt(head_size))       // / sqrt(headSize)
causal_mask(position)            // -10000 on every column after position
softmax()                        // one distribution per head over the sequence
weighted_values(value_cache)     // sum_s(weights[h][s] * V[s][h][i]) → (1, dim)
```

`attention_scores` (`AttentionFeatures.attentionScores`) tiles the query across the
cache rows explicitly (`repeat(seqLength, ...)`) rather than leaving the tiling implicit
in `multiply(cache, query)`, so the intent is stated in the source. Element-wise
operations broadcast by trailing axis: the `(heads, headSize)` query aligns with the
trailing two axes of the `(seqLength, heads, headSize)` cache and would broadcast across
its leading `(seqLength)` axis, which is the tiling the explicit `repeat` makes visible
and independent of how the head count and sequence length relate.
`AttentionAssetTest` pins the four-head, four-row case against a host reference.

### 6. Output Projection

The attended output `(1, dim)` is projected through `Wo`:

```
dense(wo)
reshape([1, heads * head_size])
```

### Complete Transformer Layer

The layer is the asset `engine/ml/src/main/resources/pdsl/transformer.pdsl`. Its
`transformer`, `transformer_qk_norm` and `transformer_mra` layers wrap an attention
layer of `attention.pdsl` and the `swiglu_ffn` layer of `feed_forward.pdsl` in residual
connections:

```
accum {
    attention(heads, kv_heads, head_size, rms_att_weight, wq, wk, wv, wo,
              bq, bk, bv, freq_cis, position, epsilon)      // x = x + attention(x)
}
accum {
    swiglu_ffn(rms_ffn_weight, w1, w2, w3, epsilon)         // x = x + ffn(x)
}
```

Each `accum` adds its stage's output to the residual stream, implementing the standard
pre-norm transformer pattern `x = x + sublayer(norm(x))`. `transformer.pdsl` declares its
dependency on `attention.pdsl` and `feed_forward.pdsl` with `import` statements, so the
`transformer()` methods of `AttentionFeatures` only bind the arguments (`attentionArguments`
allocates the key and value caches) and build one of those layers from the single asset
(`PdslLoader.parseResource`), whose imports pull the other two into the same program; the
model classes loop over their layers in Java.

---

## Cross-Attention for DiffusionTransformer

`DiffusionTransformer` (`engine/ml/src/.../ml/audio/DiffusionTransformer.java`) uses
a different attention pattern than autoregressive models. Instead of token-by-token
generation with KV caches, it processes full sequences with optional cross-attention
for conditioning.

### Architecture Overview

```
Audio Input                  Timestep        Cross-Attn Cond    Global Cond
(batch, channels, seqLen)    (batch, 1)      (condSeqLen, dim)  (globalDim)
        │                       │                   │                │
        ▼                       ▼                   ▼                ▼
   Conv1D Residual        Fourier Features     Cond Projection   Global Proj
        │                  + MLP Embed              │                │
        ▼                       │                   │                │
   Patchify + Reshape           │                   │                │
        │                       └───────────────────┼────────────────┘
        ▼                                           │         │
   Project In (dense)                               │    ┌────┴────┐
        │                                           │    │Prepend  │
        ├──── (prepend global+timestep tokens) ◄────┘────┤Cond     │
        │                                                └─────────┘
        ▼
   ┌─────────────────────── × depth ──────────────────────┐
   │ Transformer Block:                                    │
   │   x = x + self_attn(norm(x))         ← sequence attn │
   │   x = x + cross_attn(norm(x), cond)  ← optional      │
   │   x = x + ffn(norm(x))               ← gated linear  │
   └───────────────────────────────────────────────────────┘
        │
   Remove prepended tokens
        │
   Project Out → Unpatchify → Conv1D Residual
        │
        ▼
   Output (batch, channels, seqLen)
```

### How Cross-Attention Differs from Self-Attention

In self-attention, Q, K, and V all come from the same input. In cross-attention:
- **Queries (Q)** come from the main input (audio sequence)
- **Keys (K) and Values (V)** come from the external context (e.g., text embeddings)

```java
// AttentionFeatures.sequenceCrossAttention
// 1. Project main input to queries
crossAttention.add(projectionFactory.create(queryShape, toQWeight, ...));

// 2. Apply Q normalization
crossAttention.add(norm(normType, qNormWeight, qNormBias, 1e-6));

// 3. Process context input through separate branch for K and V
SequentialBlock contextBranch = contextInput.branch();
contextBranch.add(projectionFactory.create(contextInput.getOutputShape(), toKvWeight, ...));
// Split into K and V
List<Block> kv = contextBranch.split(shape(batch, contextSeqLen, 1, dim), 0);
```

Key differences from self-attention:
- **No RoPE on context:** Cross-attention keys/values do not receive rotary
  position embeddings because the context positions are independent of the
  audio sequence positions (in `AttentionFeatures.sequenceCrossAttention`)
- **Separate sequence lengths:** The query sequence length may differ from the
  context sequence length
- **No causal mask:** Cross-attention allows attending to all context positions

### Context KV Projection and Caching

In `DiffusionTransformer`, cross-attention uses fused KV projection for the context:

```java
// DiffusionTransformer
crossKv = createWeight("...cross_attn.to_kv.weight");
```

`createWeight` reads the expected shape of each key, here `(2 * dim, dim)`, from the
configuration's weight manifest (`DiffusionTransformerConfig.weightShapes()`).

The fused KV weight projects the context to `2 * dim`, which is then split into
separate K and V tensors:

```java
// AttentionFeatures.sequenceCrossAttention
contextBranch.reshape(batchSize, contextSeqLen, 2, dim);
List<Block> kv = contextBranch.split(shape(batchSize, contextSeqLen, 1, dim), 0);
SequentialBlock k = (SequentialBlock) kv.get(0).reshape(batchSize, contextSeqLen, heads, dimHead);
SequentialBlock v = (SequentialBlock) kv.get(1).reshape(batchSize, contextSeqLen, heads, dimHead);
```

K and V are stored in intermediate `PackedCollection` tensors for the attention
computation:

```java
// AttentionFeatures.sequenceCrossAttention
PackedCollection kTensor = new PackedCollection(shape(batchSize, heads, contextSeqLen, dimHead));
PackedCollection vTensor = new PackedCollection(shape(batchSize, heads, contextSeqLen, dimHead));
k.andThen(into(kTensor));
v.andThen(into(vTensor));
```

### Prepended Conditioning Strategy

Under the default `ConditioningMode.PREPEND`, `DiffusionTransformer` uses
**prepended conditioning**: the timestep embedding, plus the global embedding when the
model has global conditioning, is placed in front of the audio tokens as one extra
token. (`ConditioningMode.ADALN` instead modulates each block with that vector and adds
no token.) The stages around the transformer blocks are written in
`/pdsl/audio/diffusion_transformer.pdsl`:

```pdsl
// diffusion_transformer.pdsl, layer dit_input_conditioned
dit_embed(batch, channels, length, patch_size, preprocess_conv, project_in)
prepend(conditioning, 1)
branch { capture(pre_transformer) }
```

This adds one token at the start of the sequence, so the blocks see
`audioSeqLen / patchSize + 1` tokens; learned memory tokens go in front of it
(`dit_input_conditioned_memory`). After the transformer blocks, the output stage drops
the prefix:

```pdsl
// diffusion_transformer.pdsl, layer dit_output_prefixed
dense(project_out)
branch { capture(post_transformer) }
slice([batch, length / patch_size, channels * patch_size], 0, prefix, 0)
dit_unembed(batch, channels, length, patch_size, postprocess_conv)
```

### Sequence-Based Self-Attention (DiffusionTransformer)

Unlike autoregressive attention which processes one token at a time with KV caches,
`DiffusionTransformer` (and the T5Gemma text encoder) uses full-sequence attention via
`sequenceAttention` (in `SequenceAttentionFeatures`, with further overloads adding a customizable
`ProjectionFactory`, a selectable query/key `NormalizationType` and causal masking):

- Processes all positions simultaneously with fused QKV projection
- Scores every query against every key with the scaled dot-product attention of
  `engine/ml/src/main/resources/pdsl/sdpa.pdsl` (with a causal mask when requested); the
  tensor-valued `scaledDotProductAttention` is a thin loader that binds the key and value tensors
  and chains that asset's score and `sdpa_context` layers
- Accepts, in `scaledDotProductAttention`, an additive logit mask that says which key each query may
  read, next to the key mask. `windowedScaledDotProductAttention` is the banded form for long
  sequences: `sdpa_windowed` cuts the sequence into blocks and scores each against the keys within
  reach, so memory grows with length times window
- Applies full-sequence RoPE via `applyRotaryPositionEmbedding` instead of
  single-position `ropeRotation`
- No KV cache — the full K and V tensors are computed for each forward pass

Like the autoregressive block, its structure lives in a PDSL asset,
`engine/ml/src/main/resources/pdsl/sequence_attention.pdsl` (fused projection separated into one
row per head by `slice`, `reshape` and `permute`, `sequence_rope`, and the `sdpa.pdsl` score and
context layers), and `sequenceAttention` is a thin loader that builds the two projections, binds
the arguments and builds the layer for the requested query/key normalization, soft-cap and causal
masking. The keys and values are branches of that layer which the score and context layers read
as the operands of their products, so the backward pass carries gradients into the key and value
projections as well as the query projection.

The differential variant (`DifferentialAttentionFeatures.differentialSequenceAttention`, selected
with `AttentionVariant.DIFFERENTIAL`) is a layer of `engine/ml/src/main/resources/pdsl/differential_attention.pdsl`:
its fused projection holds five sections, `Q1 K1 K2 V Q2`; an `attention_map` layer forms each of
the two attention maps from its query, key and value sections with the same `sdpa.pdsl` halves; and
the `differential_maps` layer, which every form of differential attention shares, sums the two maps
with `accum_blocks`, the second weighted by each head's lambda (and negated) so the sum subtracts it,
then merges the heads and projects them. `differentialSequenceAttention` binds the
same arguments as `sequenceAttention` (`sequenceAttentionArguments`) plus the lambda.

The T5Gemma text encoder calls these layers from an asset of its own,
`engine/ml/src/main/resources/pdsl/t5gemma_encoder.pdsl`: each encoder layer is an `accum` around
the soft-capped `sequence_attention_softcapped` layer, then an `accum` around the `glu_feed_forward`
layer of `feed_forward.pdsl` with a GELU gate, each sub-layer sandwiched between two RMS norms that
share the checkpoint's one epsilon. `T5GemmaEncoder` binds each layer's weights, the prompt mask (as
the key mask) and an all-ones value mask, and builds that layer once per layer.

The learned-resampling transformer of the SAME autoencoder
(`TransformerResamplingFeatures.resamplingLayerBlock`) is a layer of
`engine/ml/src/main/resources/pdsl/resampling_transformer.pdsl`: a `dynamic_tanh` pre-norm and the
fused projection of five sections laid out `Q1 K1 V Q2 K2`, then the `differential_maps` layer of
`differential_attention.pdsl` over two of its `attention_map_qk_dyt` maps with a lambda of one, which
includes the head merge and the output projection, all inside an `accum`; then an `accum` around a
`dynamic_tanh` norm and the `glu_feed_forward` layer of `feed_forward.pdsl` with the gate the caller
binds (SiLU, or `sine_gate` for the sinusoidal layers of SAME-L). Every attention chunk is a batch
entry of the attention, and each map restricts a position to a window of keys: a chunked block binds
a window spanning its chunk, which masks nothing, and a sliding-window block makes the whole sequence
one chunk with the reference's window. The maps attend through the `windowed_attention` stage
(`SequenceAttentionFeatures.windowedScaledDotProductAttention`), which scores a sequence much longer
than its window in blocks as long as the window, each query against the keys of its own block and of
the two next to it, so the memory of the scores grows with the sequence rather than with its square. `resamplingLayerBlock` binds the chunk geometry, the window,
the gate, the layer's group of the checkpoint (each stage reads its tensors by path), the groups of
the two feed-forward projections and an all-ones mask; `addResamplingTransformerStack` builds one
layer per layer, for a chunked block with midpoint shift the second half of them over chunks shifted
by half a chunk.

---

## Related Files

### Core Source Files

| File | Description |
|------|-------------|
| `engine/ml/src/.../ml/AttentionFeatures.java` | Unified attention mechanisms (MHA, GQA, cross-attention, transformer blocks) |
| `engine/ml/src/.../ml/SequenceAttentionFeatures.java` | Full-sequence attention (`sequenceAttention`, `scaledDotProductAttention`); `AttentionFeatures` extends it |
| `engine/ml/src/.../ml/AutoregressiveModel.java` | Autoregressive generation loop with prompt/generation phases |
| `engine/ml/src/.../ml/KeyValueCacheAutoregressiveModel.java` | Single-position KV-cache decode generator for `CausalLanguageModel`; owns and clears the per-layer caches |
| `engine/ml/src/.../ml/CausalLanguageModel.java` | Self-hosted language model; `decodeModel` builds its cached single-position decode variant |
| `engine/ml/src/.../ml/RotationFeatures.java` | RoPE implementations (single-position and full-sequence) |
| `engine/ml/src/.../ml/StateDictionary.java` | Model weight loading from protobuf format |
| `engine/ml/src/.../ml/qwen3/Qwen3.java` | Qwen3 model implementation (reference for LLM inference) |
| `engine/ml/src/.../ml/qwen3/Qwen3Config.java` | Model configuration and parameter inference |
| `engine/ml/src/.../ml/audio/DiffusionTransformer.java` | Diffusion model with cross-attention |
| `engine/ml/src/.../ml/audio/DiffusionTransformerFeatures.java` | Fourier features and timestep embedding |
| `engine/ml/src/.../ml/audio/DiffusionSampler.java` | Diffusion sampling loop |

### Test Files

| File | Description |
|------|-------------|
| `engine/ml/src/.../ml/qwen3/BranchCacheTest.java` | KV cache branching and correctness tests |
| `engine/ml/src/.../ml/qwen3/GQAExpandTest.java` | GQA expansion verification |
| `engine/ml/src/.../ml/qwen3/FullAttentionMethodTest.java` | Full attention method integration tests |
| `engine/ml/src/.../ml/qwen3/RopePositionTest.java` | RoPE position encoding tests |
| `engine/ml/src/.../ml/qwen3/MultiTokenGenerationTest.java` | Multi-token autoregressive generation tests |
| `engine/ml/src/.../ml/AttentionTests.java` | Core attention computation tests |

### Related Internals Documentation

| Document | Description |
|----------|-------------|
| [computation-graph-to-process-tree.md](computation-graph-to-process-tree.md) | How `Producer` graphs become process trees |
| [process-optimization-pipeline.md](process-optimization-pipeline.md) | How process trees are optimized |
| [backend-compilation-and-dispatch.md](backend-compilation-and-dispatch.md) | How optimized processes compile to native kernels |

### Module Documentation

| Document | Description |
|----------|-------------|
| [ML README](../../engine/ml/README.md) | ML module API-level documentation |
| [Graph README](../../domain/graph/README.md) | Neural network layers and computation graph |
| [Collect README](../../base/collect/README.md) | PackedCollection and tensor storage |
| [Hardware README](../../base/hardware/README.md) | GPU/CPU acceleration and memory management |
