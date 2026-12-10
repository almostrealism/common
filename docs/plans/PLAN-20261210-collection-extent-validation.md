---
status: proposed
created: 2026-12-10
closed:
tracker: [f73541bb-b92c-4a3c-9998-acb0b3465fa5]
---

# Validate the first dimension in the CollectionExtent constructor

**Tracker task:** f73541bb-b92c-4a3c-9998-acb0b3465fa5 — "Validate the first dimension
in the CollectionExtent constructor" (targeted at the release under development; see the
root `pom.xml` version).

## Outcome

Today the `CollectionExtent` constructor validates only dimensions 1..n-1: its loop starts
at index 1, so a **one-dimensional** shape skips every check. `new TraversalPolicy(-1)`,
`new TraversalPolicy(0)` (with `tolerateZero=false`) and a 1-D size above `MAX_SIZE` are all
silently accepted. The running product can also wrap `long` before the `total < 0` guard sees
it. The fix validates `dims[0]` the same way as the accumulated total and replaces `total *=
dims[i]` with `Math.multiplyExact`, so negative, forbidden-zero, oversized and overflowing
shapes are rejected uniformly and with descriptive messages, whatever the number of dimensions.

**The audit is the decisive part, and its result is reassuring: no production path relies on a
1-D zero or negative shape.** Every production call site that builds a 1-D shape from a computed
value either derives it from an already-positive length/count or validates positivity upstream.
The behaviour change lands only on (a) genuinely invalid input and (b) a small set of
deserialisation / external-input paths that today accept a malformed 1-D shape and will instead
fail fast. Of those, exactly one — `PatternText.parseAutomation` — could in principle round-trip
a *legitimate* empty (`[0]`) automation, and it is the only caller that must be touched before or
with the tightening. Everything else is either already safe or strictly improved (a clear
exception instead of a degenerate shape). No overflow-prone 1-D product exists anywhere; the
large multi-dimensional ML weight products are already covered by the existing loop and are only
made stricter by `multiplyExact`.

## The constructor as it stands

`base/code/src/main/java/io/almostrealism/collect/CollectionExtent.java`:

```java
protected CollectionExtent(boolean tolerateZero, boolean tolerateLarge, boolean fixed, long... dims) {
    this.dims = dims;
    this.fixed = fixed;

    if (dims.length > 0) {
        long total = dims[0];                       // dims[0] never checked
        for (int i = 1; i < dims.length; i++) {     // loop starts at 1
            total *= dims[i];                        // can overflow before the guard
            if (total < 0 ||
                    (!tolerateLarge && total > MAX_SIZE) ||
                    (!tolerateZero && total == 0)) {
                throw new IllegalArgumentException();  // no message
            }
        }
    } else if (!tolerateZero) {
        throw new IllegalArgumentException();          // no message
    }
}
```

`MAX_SIZE = Long.MAX_VALUE / Precision.FP64.bytes()` (≈ 1.15e18). The public
`TraversalPolicy(int...)` / `TraversalPolicy(long...)` constructors default
`tolerateZero=false`, `tolerateLarge=false`, so the common path is the strict one.

PR #1095 moved this code verbatim from the old `TraversalPolicy` constructor into the new
`CollectionExtent` superclass; `master` behaves identically. The defect is pre-existing.

## Audit of callers that build a 1-D shape

Scope: every `new TraversalPolicy(<expr>)` with a single argument and every `shape(<numeric
expr>)` with a single computed argument across `base/`, `compute/`, `domain/`, `engine/`,
`studio/`, `tools/`, `extern/`, `flowtree/` (main and test). Plain positive-literal shapes
(`new TraversalPolicy(3)`, `shape(1024)`) are omitted — they are unconditionally safe. The
`shape(Producer)` / `shape(Shape)` / `shape(TensorInfo)` overloads return an existing object's
shape and construct nothing, so they are out of scope.

Reminder on the `-1` sentinel: `ShapeFeatures.shape(int...)` / `shape(long...)` intercept
`dims[0] == -1` and never pass it to the constructor. A direct `new TraversalPolicy(-1)` does
reach the constructor.

| Site | Call | Dimension | Class | Notes |
|---|---|---|---|---|
| `studio/music/.../pattern/PatternText.java` `parseAutomation()` | `new TraversalPolicy(dims)` | parsed `int[]` from serialized text | **NEEDS_TOLERATE_ZERO** | A serialized automation of shape `[0]` with zero values passes the `getTotalSize()==values.length` check (0==0) and builds a zero 1-D shape today. The **only** path that may legitimately round-trip a 1-D zero. Must be addressed with the tightening. A parsed negative builds a negative total today → will throw. |
| `engine/ml/.../NextTokenDataset.java` `regionTokens()` | `shape(end - start)` | `end - start` | **REAL_BUG (latent)** | Region constructor rejects `start > end` but allows `start == end`, so an empty region yields `shape(0)`. Silently accepted today; after the fix, reading the region throws at use. Fix the constructor to reject an empty region up front. |
| `base/code/.../collect/TraversalPolicy.java` `load(DataInputStream)` | `new TraversalPolicy(null, dims)` | `dims[i]` from the stream | **REAL_BUG (deserialization)** | Guards only `d > Integer.MAX_VALUE`; a negative or zero 1-D value is accepted today and will throw a (now descriptive) `IllegalArgumentException`. This is a strict improvement — fail fast on corrupt bytes. No evidence valid serialized shapes are ever 1-D zero/negative. |
| `engine/ml/.../persist/assets/CollectionEncoder.java` `decode(...)` | `new TraversalPolicy(true, dims…)` | protobuf `getDimsList()` | SAFE (zero), improvable (negative) | Uses `tolerateZero=true`, so an intended empty tensor stays accepted, and `decode()` already maps `getTotalSizeLong()==0` to `null`. A *negative* dim would newly throw; the decoder has no negativity check. Mirroring `SafetensorsReference`'s explicit negative-axis rejection is a follow-up, not a blocker. |
| `extern/ml-onnx/.../OnnxFeatures.java` `shape(TensorInfo)` | `new TraversalPolicy(info.getShape())` | ONNX shape `long[]` | SAFE in practice | Bypasses the `shape()` `-1` sentinel, so a dynamic/`-1` or `0` axis on a 1-D tensor would newly throw. Actual callers (`pack(...)`) use resolved, positive output-tensor shapes. Recommended: route through `shape(long...)` so the sentinel and validation are consistent. |
| `tools/.../ui/PdslTraceCommand.java` `parseShape(String)` / `parseShape(JsonNode)` | `new TraversalPolicy(dims)` | CLI / JSON-supplied dims | SAFE (improved) | `Integer.parseInt` / `asInt()` accept `0` and negatives for a 1-D shape; after the fix the CLI rejects them with a clear exception instead of building a degenerate shape. A friendlier CLI-level message is optional polish. |
| `compute/algebra/.../collect/ShapeFeatures.java` `shape(int/long...)` | `new TraversalPolicy(dims)` | caller's `dims[0]` (non-`-1`) | SAFE (gateway) | A computed `0` from any caller (`shape(0)`) is accepted today, throws after the fix. No in-tree caller passes a non-positive literal; this is the funnel the audit traced through. |
| `compute/algebra/.../collect/PackedCollection.java` `set(int,double...)` | `new TraversalPolicy(values.length)` | varargs length | SAFE (edge) | Empty varargs → length 0 → zero 1-D shape, accepted today. No caller performs a zero-length `set`. |
| `compute/algebra/.../PackedCollection.java` `delegate`, `factory` | `new TraversalPolicy(length/len)` | external length | SAFE | No in-tree caller supplies a non-positive length. |
| `engine/ml/.../ml/CausalLanguageModelConfig.java`, `SlidingWindowAutoregressiveModel.java` | `new TraversalPolicy(dim/seqLen/vocabSize)`, `(headSize/2)` | config dims | SAFE | `TransformerConfig.validate()` enforces `dim/seqLen/vocabSize > 0` and even head dims; `headSize/2 ≥ 1`. |
| `engine/ml/.../persist/assets/SafetensorsReference.java` | `new TraversalPolicy(shape)` | safetensors shape | SAFE | Sets `shape[0]=1`, rejects negatives/overflow, routes zero-size tensors to `null` before constructing. The model the other decoders should match. |
| `domain/graph` layer/neuron builders (`LayerFeatures`, `ConvolutionLayerFeatures`, `ConcatenationBlock`, `LeakyIntegrateAndFirePopulation`, `RatePopulation`), `domain/biology` neurons, `domain/heredity` `ProjectedChromosome`/`Gene` | `shape(size/count/len/...)` | layer sizes / counts | SAFE | Either guarded by explicit `count > 0` / `count >= 1` checks, derived from validated matrix dimensions, or an unvalidated builder parameter whose `0` is caller misuse — made to fail earlier and more clearly by the fix. |
| `compute/time/.../TemporalFeatures`, `WindowComputation`, `SpectralFeatures` | `shape(outputLength/fftSize/size/...)` | signal-derived lengths | SAFE | Derived from `signalLength + kernelLength - 1`, `nextPowerOfTwo(...)`, etc., all ≥ 1. |
| `studio/compose/.../ml/AudioTrainingDataCollector.java` | `new TraversalPolicy(remaining)` | `totalSamples - offset` | SAFE (boundary) | Guarded by `remaining >= minDuration*sampleRate`; zero only with a `minDuration==0` config, not a real path. |
| All other production 1-D sites (`AudioModelOutput`, `CellTypeConnectome`, `ConnectomeNetwork`, `MidiDataset`, `PatternFeatures`, `PatternRenderBuffers`, `AudioSceneRealtimeRunner`, `MixdownManagerPdslAdapter`, `GRUDecoder`, `CompoundMidiEmbedding`, `FundamentalMusicEmbedding`, `MeanDirection`) | `shape(count/size/...)` / `new TraversalPolicy(...)` | counts / buffer sizes | SAFE | Positive-by-domain buffer/count/config values. |
| All 1-D test sites (`TraversalPolicyTests`, `PdslLoaderTest`, `Qwen3*Test`, `Oobleck*Test`, `SkyTnt*Test`, `WorkloadGenerator`, MIDI tests, …) | various | positive literals / small products | SAFE | No test constructs a 1-D zero or negative shape; `new TraversalPolicy(Integer.MAX_VALUE)` (`TraversalPolicyTests`) stays valid (< `MAX_SIZE`). Small non-literal products (`3*decoderHidden`, `inChannels*taps`) fit `long`. |

### Does any production path rely on a 1-D zero shape today?

No path *depends on* a 1-D zero shape succeeding. Two paths can actually *reach* the constructor
with a zero/negative 1-D value in normal operation:

1. `PatternText.parseAutomation` — the one case that could carry a *legitimate* zero (an empty
   serialized automation). Treated as the "fix first" caller below.
2. `NextTokenDataset` empty region (`start == end`) — a latent bug, fixed by rejecting the empty
   region in the constructor.

The remaining reachable sites (`TraversalPolicy.load`, `PdslTraceCommand`, `OnnxFeatures`) only
reach the constructor with a zero/negative on *invalid or unresolved* input, where failing fast
is the desired behaviour.

### Overflow

No 1-D construction multiplies values that can overflow `long`. The large products are
multi-dimensional ML weight shapes (`new TraversalPolicy(vocabSize, dim)`, `(3*dim, dim)`,
`(2*hiddenDim, dim)` in `CausalLanguageModelConfig`); these already pass through the existing
`i >= 1` loop and are only made stricter by `multiplyExact`. Any `3*dim` / `2*hiddenDim`
arithmetic that overflows does so in Java `int`/`long` math at the call site, before a value
reaches the constructor, independent of this change.

## The validation change

`base/code/.../collect/CollectionExtent.java`, constructor body. Check `dims[0]` with the same
three predicates used for the running total, then accumulate with `Math.multiplyExact` so a wrap
is caught instead of being masked:

```java
if (dims.length > 0) {
    long total = requireValidTotal(tolerateZero, tolerateLarge, dims[0]);

    for (int i = 1; i < dims.length; i++) {
        try {
            total = Math.multiplyExact(total, dims[i]);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(
                "Total size of " + describe(dims) + " overflows a 64-bit element count", e);
        }

        requireValidTotal(tolerateZero, tolerateLarge, total);
    }
} else if (!tolerateZero) {
    throw new IllegalArgumentException("A shape must have at least one dimension");
}
```

`requireValidTotal` is a `private static` helper on `CollectionExtent` (metadata/flags first per
the signature conventions) holding the three predicates in one place so dimension 0 and the
running total are validated identically:

```java
private static long requireValidTotal(boolean tolerateZero, boolean tolerateLarge, long total) {
    if (total < 0) {
        throw new IllegalArgumentException("Dimension size is negative: " + total);
    } else if (!tolerateZero && total == 0) {
        throw new IllegalArgumentException("Dimension size is zero and zero is not permitted");
    } else if (!tolerateLarge && total > MAX_SIZE) {
        throw new IllegalArgumentException(
            "Total size " + total + " exceeds the maximum of " + MAX_SIZE);
    }
    return total;
}
```

Notes:

- **Dimension 0 is now checked.** A 1-D shape is validated exactly like any other, closing the
  gap; `new TraversalPolicy(-1)`, `new TraversalPolicy(0)`, and an oversized 1-D shape all throw.
- **`multiplyExact` always rejects a true `long` overflow, even when `tolerateLarge` is true.**
  `tolerateLarge` relaxes the `MAX_SIZE` ceiling; it never makes an unrepresentable size valid.
  This is a deliberate, documented refinement of the previous `total < 0` heuristic, which caught
  only overflows that happened to land negative.
- **Negative individual dimensions** are still caught: a negative `dims[i]` keeps `multiplyExact`
  from overflowing (positive×negative does not overflow for in-range values) and produces a
  negative total that `requireValidTotal` rejects. A negative `dims[0]` is caught before the loop.
- `describe(dims)` is a small private renderer (or reuse of the existing `toString` form) so the
  overflow message names the offending shape. Keep inline comments within the project limits; the
  rationale lives in the constructor Javadoc.
- The constructor Javadoc is updated to state that *every* dimension, including the first, is
  validated, and that overflow is always rejected.

## Error messages

Current behaviour throws a message-less `IllegalArgumentException`. The fix adds messages (a
strict improvement; existing `catch (IllegalArgumentException expected)` tests keep passing):

- Negative: `Dimension size is negative: <value>`
- Forbidden zero: `Dimension size is zero and zero is not permitted`
- Too large: `Total size <total> exceeds the maximum of <MAX_SIZE>`
- Overflow: `Total size of <shape> overflows a 64-bit element count`
- Empty shape when zero not tolerated: `A shape must have at least one dimension`

## Callers to fix, and in which commit

- **Commit 1 (pre-tighten the one caller that may hold a legitimate zero):**
  `PatternText.parseAutomation` deserialises an automation shape from text. If an empty
  automation (`[0]` with no values) is a form the writer can validly emit, the deserialiser must
  keep accepting it — the correct expression of that is for the *caller to declare* it, by
  threading `tolerateZero=true` into the `TraversalPolicy` it builds, not by weakening the shared
  constructor. (The companion `PatternTextProtobufEquivalenceTest` round-trip must still pass.) If
  verification shows the writer never emits an empty automation, no change is needed here and the
  new exception is the desired failure on malformed input; resolve this in Open question 1 before
  implementing.

- **Commit 2 (the tightening + the latent bug it exposes), landed together:**
  - The `CollectionExtent` constructor change above.
  - `NextTokenDataset`: reject an empty region (`start == end`) in the public constructor with a
    clear message, so the degenerate `shape(0)` can no longer be constructed. This is the honest
    place for the check — the dataset declares that a region must be non-empty — rather than
    letting `regionTokens()` throw later.

- **Not blocking (follow-up tasks, out of scope for this branch):**
  - `CollectionEncoder.decode`: add an explicit negative-dimension rejection mirroring
    `SafetensorsReference`, so corrupt protobuf fails with a decoder-level message.
  - `OnnxFeatures.shape(TensorInfo)`: route through `shape(long...)` so the `-1` sentinel and
    validation are applied consistently to ONNX tensor shapes.
  - `PdslTraceCommand.parseShape`: optional friendlier CLI message for a non-positive shape.

  File these with `tracker_create_task` (include this PR's number and the task id in the
  description) rather than widening this branch.

Because the harness commits the working tree as a single commit, "Commit 1 / Commit 2" describe
logical phases; the delivered tree contains all of them together.

## Regression tests

Home: `engine/utils/src/test/java/org/almostrealism/collect/test/TraversalPolicyTests.java`
(the constructor's primary test, already full of validation cases using the
`try { … } catch (IllegalArgumentException expected)` idiom and message assertions). All tests
`@Test(timeout = …)` per the test-timeout rule and extend the existing `TestSuiteBase` chain.

1. **1-D negative** — `new TraversalPolicy(-1)` throws `IllegalArgumentException`; assert the
   message reports a negative size. (Also guards against the old silent acceptance.)
2. **1-D zero without `tolerateZero`** — `new TraversalPolicy(0)` throws; assert the
   zero-not-permitted message.
3. **1-D zero with `tolerateZero`** — `new TraversalPolicy(true, 0)` (and the long overload)
   succeeds and yields `getTotalSizeLong() == 0`, matching the existing `new TraversalPolicy(true)`
   zero-dimension behaviour.
4. **Overflow (masked-positive)** — a product that wraps `long` to a *positive* value that is
   itself within the accepted range, which is the case the old `total < 0` heuristic silently
   misses. Use `new TraversalPolicy(1L << 59, 33)`: the true total `33 * 2^59 = 2^64 + 2^59`
   wraps to exactly `2^59`, a positive value below `MAX_SIZE` (`2^60 - 1`), so the pre-fix code
   accepts it and builds a shape whose reported total is off by `2^64`. After the fix,
   `Math.multiplyExact` rejects it; assert the overflow message. Note that `dims[0] = 1L << 59`
   is itself valid (below `MAX_SIZE`), so the overflow is produced by the multiplication, not the
   first-dimension check. (Picking a product that wraps to `0` or to a negative value — e.g.
   `1L << 62, 1L << 2`, which wraps to exactly `0` — would *not* exercise the masking: pre-fix,
   the existing zero and `total < 0` guards already reject those, so only a wrap into
   `(0, MAX_SIZE]` distinguishes the new behaviour.) Keep a companion case just under the limit
   (`new TraversalPolicy(Integer.MAX_VALUE)`, already present) to pin the boundary from below.

5. **Regression guards for the touched callers**, in their own modules:
   - `NextTokenDatasetTest` (engine/ml): an empty region (`start == end`) is rejected by the
     constructor.
   - `PatternTextTest` (studio/music): round-trips the automation shapes the writer actually emits;
     if Commit 1 threads `tolerateZero`, a case covering an empty automation.

## Confirming no regression across modules

Run these bounded classes (each ≤ 5 classes, explicit timeout ≤ 2400s) via the MCP test runner;
they exercise the heaviest concentrations of shape construction and the touched callers:

- `engine/utils`: `TraversalPolicyTests`, `CollectionOrderingTests`,
  `TraversalPolicyPositionBoundsTest`, `PackedCollectionTests` (core constructor + ordering +
  position-bounds + collection construction).
- `engine/ml`: `NextTokenDatasetTest`, `CausalLanguageModelConfigTest` (if present; otherwise a
  synthetic config test such as `Qwen3SyntheticTest`) — exercises config-derived 1-D shapes and
  the empty-region guard.
- `studio/music`: `PatternTextTest`; `studio/compose`: `PatternTextProtobufEquivalenceTest`
  (automation round-trip).

Broad, full-matrix verification across every module is CI's job, not this session's; the classes
above are the targeted confirmation that the constructor change and the two caller fixes hold.
Finish with the build validator (`checkstyle`, `code_policy`, `test_timeouts`, `duplicate_code`)
and the inline-comment / temporary-identifier diff checks.

## Commit breakdown

1. **Pre-tighten `PatternText` (conditional on Open question 1).** Thread `tolerateZero=true`
   into the automation-shape construction iff empty automations are a legal serialized form.
2. **Tighten `CollectionExtent` + fix `NextTokenDataset`.** The `requireValidTotal` helper,
   dimension-0 validation, `Math.multiplyExact`, the descriptive messages and updated Javadoc;
   plus the empty-region rejection in `NextTokenDataset`.
3. **Regression tests.** The five groups above.

(All phases land in the single commit the harness produces.)

## Risks and open questions

1. **Does the pattern writer ever emit an empty automation (`[0]`)?** — *Recommended answer:*
   thread `tolerateZero=true` at `PatternText.parseAutomation` so deserialisation accepts whatever
   was validly serialised, and add a `PatternTextTest` round-trip case for it. A deserialiser must
   accept the full range its serialiser can produce; if inspection of the writer proves an empty
   automation is never emitted, drop this phase and let the new exception reject the malformed
   input. Verify against the writer and `PatternTextProtobufEquivalenceTest` before deciding.
2. **Behaviour change on corrupt serialized shapes** (`TraversalPolicy.load`, `CollectionEncoder`,
   `OnnxFeatures`, `PdslTraceCommand`). — *Recommended answer:* accept it. These accept a
   malformed 1-D shape today and will now fail fast with a clear message, which is the desired
   outcome; the decoder-level negativity checks are filed as follow-ups, not folded into this
   branch.
3. **`multiplyExact` rejecting overflow even when `tolerateLarge` is set.** — *Recommended
   answer:* keep it. `tolerateLarge` relaxes only the `MAX_SIZE` ceiling; an unrepresentable size
   is never valid. Document it in the constructor Javadoc.
4. **A caller depends on the previously-masked positive overflow total.** — *Recommended answer:*
   none found in the audit; treat any such reliance as a bug surfaced by the fix. The targeted
   test classes above, plus CI, confirm.
5. **New messages breaking a test that asserts on an empty message.** — *Recommended answer:* none
   found; existing validation tests catch `IllegalArgumentException` without asserting an empty
   message, so added messages are compatible. The new tests assert on message content.

## Estimated complexity

Small. One constructor plus a private helper in `CollectionExtent`, one guard in
`NextTokenDataset`, one conditional one-line change in `PatternText`, and a handful of regression
tests. No new Maven module, no `pom.xml` change, no public API addition beyond richer exception
messages.
