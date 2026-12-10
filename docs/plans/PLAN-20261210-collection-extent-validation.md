---
status: completed
created: 2026-12-10
closed: 2026-12-10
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
dims[i]` with `Math.multiplyExact`, so a negative, forbidden-zero, oversized or overflowing
running total is rejected with a descriptive message, whatever the number of dimensions. The
check is on the running total, not on each dimension individually: under `tolerateZero` a
leading zero still masks a later negative or oversized axis (`new TraversalPolicy(true, 0, -5)`
stays accepted), as noted below and in Open question 9.

**The audit is the decisive part, and its result is reassuring: no production path relies on a
1-D zero or negative shape.** Every production call site that builds a 1-D shape from a computed
value either derives it from an already-positive length/count or validates positivity upstream.
The behaviour change lands only on (a) genuinely invalid input and (b) a small set of
deserialisation / external-input paths that today accept a malformed 1-D shape and will instead
fail fast. The impact of the zero case is narrower than it first appears: the
`PackedCollection(TraversalPolicy, ...)` constructor already throws `Collection must have a
non-zero size` for any shape whose total is zero. A 1-D zero shape that goes on to back a
collection is therefore rejected today, one call later. The tightening moves that failure into
the shape constructor; it does not newly reject an operation that works now. That covers
`PatternText.parseAutomation`, which looked like the one caller that could round-trip an empty
(`[0]`) automation, and `NextTokenDataset`'s empty region. Neither caller has to change for the
tightening to be safe (see the audit and Open question 1). Everything else is either already safe
or strictly improved (a clear exception instead of a degenerate shape). No overflow-prone 1-D
product exists anywhere; the large multi-dimensional ML weight products are already covered by
the existing loop and are only made stricter by `multiplyExact`.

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
| `studio/music/.../pattern/PatternText.java` `parseAutomation()` | `new TraversalPolicy(dims)` | parsed `int[]` from serialized text | SAFE (already rejected) | A serialized `[0]` with no values passes the `getTotalSize()==values.length` check (0==0) and builds a zero shape today. The next line, `new PackedCollection(values.length)`, then throws `Collection must have a non-zero size`, so an empty automation does **not** round-trip today. The writer emits `automation ...` only for a non-null `PackedCollection`, which can never have size zero. After the fix the same input fails one line earlier. A parsed negative (e.g. `[-2]` with no values) is accepted by the constructor today (a 1-D `dims[0]` is never checked), and the parser's value-count `error(...)` is never reached because `getTotalSize()` resolves it first: `CollectionExtent.sizeLong` throws `UnsupportedOperationException` for a non-positive dimension. After the fix the shape constructor throws a descriptive `IllegalArgumentException` instead, so the net change is a clearer exception type and message, not a loss of parser-position diagnostics (Open question 6). |
| `engine/ml/.../NextTokenDataset.java` `regionTokens()` | `new PackedCollection(shape(end - start))` | `end - start` | SAFE (never reached) | The constructor rejects `start > end` but allows `start == end`. An empty region has `getAvailableWindowCount() == 0`, and `regionTokens()` is called only while a window is being written, so `shape(0)` is never built: an empty region is a valid, window-less dataset today. The tightening does not change this path. See the resolution of Open question 7. |
| `base/code/.../collect/TraversalPolicy.java` `load(DataInputStream)` | `new TraversalPolicy(null, dims)` | `dims[i]` from the stream | **REAL_BUG (deserialization)** | Guards only `d > Integer.MAX_VALUE` (with an `UnsupportedOperationException`). A negative or zero 1-D value is accepted by the shape constructor today. The only in-tree caller, `PackedCollection.loadCollections(InputStream)`, immediately wraps the shape in `new PackedCollection(shape)`, so a zero payload is already rejected there (`Collection must have a non-zero size`). The new rejection is therefore the negative case, which now fails in the shape constructor with a descriptive `IllegalArgumentException` instead of reaching the collection constructor. This is a strict improvement: corrupt bytes fail fast. There is no evidence that a valid serialized shape is ever 1-D zero or negative. |
| `engine/ml/.../persist/assets/CollectionEncoder.java` `decode(...)` | `new TraversalPolicy(true, dims…)` | protobuf `getDimsList()` | SAFE (zero), improvable (negative) | Uses `tolerateZero=true`, so an intended empty tensor stays accepted, and `decode()` already maps `getTotalSizeLong()==0` to `null`. A *negative* dim would newly throw; the decoder has no negativity check. Mirroring `SafetensorsReference`'s explicit negative-axis rejection is a follow-up, not a blocker. |
| `extern/ml-onnx/.../OnnxFeatures.java` `shape(TensorInfo)` | `new TraversalPolicy(info.getShape())` | ONNX shape `long[]` | SAFE in practice | Bypasses the `shape()` `-1` sentinel, so a dynamic (`-1`) or `0` axis on a 1-D tensor would newly throw. A multi-dimensional shape with a leading `-1` and positive remaining axes already throws today, because the running total goes negative at index 1. With an even number of `-1` axes (e.g. `[-1, -1, 768]`) the product is positive and is accepted today; the dimension-0 check rejects it. The only in-tree caller, `pack(OnnxTensor)`, reads the info of a concrete tensor, whose shape is resolved and positive. Whether to route this through `shape(long...)` is Open question 8. |
| `tools/.../ui/PdslTraceCommand.java` `parseShape(String)` / `parseShape(JsonNode)` | `new TraversalPolicy(dims)` | CLI / JSON-supplied dims | SAFE (improved) | `Integer.parseInt` / `asInt()` accept `0` and negatives for a 1-D shape. A JSON binding shape is wrapped at once in `new PackedCollection(...)`, so a zero there is already rejected today. After the fix the shape constructor rejects both cases. `run(String...)` already catches `RuntimeException` and logs `"PdslTraceCommand failed: " + e.getMessage()` before returning exit code 1, so the new descriptive constructor message reaches the CLI user without any change to the command. |
| `compute/algebra/.../collect/ShapeFeatures.java` `shape(int/long...)` | `new TraversalPolicy(dims)` | caller's `dims[0]` (non-`-1`) | SAFE (gateway) | A computed `0` from any caller (`shape(0)`) is accepted today, throws after the fix. No in-tree caller passes a non-positive literal; this is the funnel the audit traced through. |
| `compute/algebra/.../collect/PackedCollection.java` `set(int,double...)` | `new TraversalPolicy(values.length)` | varargs length | SAFE (edge) | Empty varargs → length 0 → zero 1-D shape, accepted today. No caller performs a zero-length `set`. |
| `compute/algebra/.../PackedCollection.java` `delegate`, `factory` | `new TraversalPolicy(length/len)` | external length | SAFE | No in-tree caller supplies a non-positive length. Both pass the shape straight to a `PackedCollection` constructor, which already rejects a zero total, so the only new rejection is a negative length. |
| `engine/ml/.../ml/CausalLanguageModelConfig.java`, `SlidingWindowAutoregressiveModel.java` | `new TraversalPolicy(dim/seqLen/vocabSize)`, `(headSize/2)` | config dims | SAFE | `TransformerConfig.validate()` enforces `dim/seqLen/vocabSize > 0` and even head dims; `headSize/2 ≥ 1`. |
| `engine/ml/.../persist/assets/SafetensorsReference.java` | `new TraversalPolicy(shape)` | safetensors shape | SAFE | Sets `shape[0]=1`, rejects negatives/overflow, routes zero-size tensors to `null` before constructing. The model the other decoders should match. |
| `domain/graph` layer/neuron builders (`LayerFeatures`, `ConvolutionLayerFeatures`, `ConcatenationBlock`, `LeakyIntegrateAndFirePopulation`, `RatePopulation`), `domain/biology` neurons, `domain/heredity` `ProjectedChromosome`/`Gene` | `shape(size/count/len/...)` | layer sizes / counts | SAFE | Either guarded by explicit `count > 0` / `count >= 1` checks, derived from validated matrix dimensions, or an unvalidated builder parameter whose `0` is caller misuse — made to fail earlier and more clearly by the fix. |
| `compute/time/.../TemporalFeatures`, `WindowComputation`, `SpectralFeatures` | `shape(outputLength/fftSize/size/...)` | signal-derived lengths | SAFE | Derived from `signalLength + kernelLength - 1`, `nextPowerOfTwo(...)`, etc., all ≥ 1. |
| `studio/compose/.../ml/AudioTrainingDataCollector.java` | `new TraversalPolicy(remaining)` | `totalSamples - offset` | SAFE (boundary) | Guarded by `remaining >= minDuration*sampleRate`; zero only with a `minDuration==0` config, not a real path. |
| All other production 1-D sites (`AudioModelOutput`, `CellTypeConnectome`, `ConnectomeNetwork`, `MidiDataset`, `PatternFeatures`, `PatternRenderBuffers`, `AudioSceneRealtimeRunner`, `MixdownManagerPdslAdapter`, `GRUDecoder`, `CompoundMidiEmbedding`, `FundamentalMusicEmbedding`, `MeanDirection`) | `shape(count/size/...)` / `new TraversalPolicy(...)` | counts / buffer sizes | SAFE | Positive-by-domain buffer/count/config values. |
| All 1-D test sites (`TraversalPolicyTests`, `PdslLoaderTest`, `Qwen3*Test`, `Oobleck*Test`, `SkyTnt*Test`, `WorkloadGenerator`, MIDI tests, …) | various | positive literals / small products | SAFE | No test constructs a 1-D zero or negative shape; `new TraversalPolicy(Integer.MAX_VALUE)` (`TraversalPolicyTests`) stays valid (< `MAX_SIZE`). Small non-literal products (`3*decoderHidden`, `inChannels*taps`) fit `long`. |

### Does any production path rely on a 1-D zero shape today?

No path *depends on* a 1-D zero shape succeeding. Two paths can *reach* the constructor with a
zero 1-D value from ordinary input, and in both the zero shape is wrapped in a `PackedCollection`
that already rejects it today:

1. `PatternText.parseAutomation`: an empty serialized automation. It cannot be produced by the
   writer and already fails to parse, so no change is needed (Open question 1).
2. `NextTokenDataset` empty region (`start == end`): it is never read, so no `shape(0)` is ever
   built — an empty region is a valid, window-less dataset today (see the resolution of Open
   question 7). Rejecting it in the constructor was considered and not adopted.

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

### Shapes `TraversalPolicy` derives from an existing shape

The table above covers external callers. `TraversalPolicy` itself also rebuilds shapes from an
existing policy's dimensions, and not always with that policy's flags. `traverse(...)`,
`withOrder`, `withRate`, `permute`, `inputShape()`, `append(TraversalPolicy)`,
`replaceDimension`, `insertDimension` (and the `prependDimension` / `appendDimension` built on
it), `stride(int)` and `subset(int)` pass `tolerateZero=true`, so they keep accepting whatever
the source accepted. The following go through a **strict**
(`tolerateZero=false`) constructor even when the source was built with `tolerateZero=true`:

- `item()` (unless the traversal axis equals the dimension count, where it returns an empty
  tolerate-zero shape), `extentShape()`, `replace(TraversalPolicy)`
- `flatten(boolean)` (`new TraversalPolicy(order, getTotalSize())` without `preserveCount`, a
  `(count, size)` pair with it), and `flatten()` / `flatten(boolean, int...)` called with no
  required dimensions, which delegate to `flatten(false)`. With required dimensions,
  `flatten(boolean, int...)` builds its result with `tolerateZero=true`.
- `inputIndex(int)` and `stream()` on an irregular policy (`new TraversalPolicy(dims)`)
- the static `uniform(int, int)`

For a source with a positive total nothing changes. For a zero-total tolerate-zero source (an
empty tensor from `CollectionEncoder.decode`, a stride or position vector containing `0`), a
*multi-dimensional* result is already rejected today, because the running product reaches zero
at index 1. A *one-dimensional* result is accepted today and rejected after the fix:
`flatten(false)` of any zero-total policy, and `item()` / `extentShape()` of a 1-D `[0]` policy.
The previous description of these methods as "derived from an already-valid policy, so
positive" holds only for strict sources.

No in-tree caller is known to reach one of these methods with a zero-total source.
`CollectionEncoder.decode` returns `null` for a zero total before anything derives from the
shape. `PackedCollectionEnumerate` reads its stride with `length(j)` only. The
`extentShape()` calls in `AlgebraFeatures.weightedSum` and
`SubsetTraversalWeightedSumExpression` apply to the positions *iteration space*, whose
dimensions are counts. However, this conclusion rests on a search for coordinate-named
variables, not on a sweep of every `item()` / `flatten()` call site. The implementation should
add a regression case (`new TraversalPolicy(true, 0).flatten(false)` and `.item()` now throw)
so the behaviour change is pinned and visible rather than incidental. The alternative is to make
these methods pass the source's zero tolerance through. That would change a public method's
contract, so it is left as Open question 10 rather than folded in.

## The validation change

`base/code/.../collect/CollectionExtent.java`, constructor body. Check `dims[0]` with the same
three predicates used for the running total, then accumulate with `Math.multiplyExact` so a wrap
is caught instead of being masked:

```java
if (dims.length > 0) {
    long total = requireValidTotal(tolerateZero, tolerateLarge, dims, dims[0]);

    for (int i = 1; i < dims.length; i++) {
        try {
            total = Math.multiplyExact(total, dims[i]);
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException(
                "Total size of " + Arrays.toString(dims) + " overflows a 64-bit element count", e);
        }

        requireValidTotal(tolerateZero, tolerateLarge, dims, total);
    }
} else if (!tolerateZero) {
    throw new IllegalArgumentException("A shape must have at least one dimension");
}
```

`requireValidTotal` is a `private static` helper on `CollectionExtent` (flags first per the
signature conventions) holding the three predicates in one place so dimension 0 and the running
total are validated identically. It receives `dims` only to name the shape in its messages. The
value it checks is a running product, not necessarily a single dimension, so the messages speak
of the shape's size rather than of "a dimension": for `[2, -3]` the negative value reported is
`-6`, which no dimension has.

```java
private static long requireValidTotal(boolean tolerateZero, boolean tolerateLarge,
                                      long[] dims, long total) {
    if (total < 0) {
        throw new IllegalArgumentException(
            "Shape " + Arrays.toString(dims) + " has a negative size: " + total);
    } else if (!tolerateZero && total == 0) {
        throw new IllegalArgumentException(
            "Shape " + Arrays.toString(dims) + " has size zero and zero is not permitted");
    } else if (!tolerateLarge && total > MAX_SIZE) {
        throw new IllegalArgumentException("Shape " + Arrays.toString(dims)
            + " has a size of at least " + total + ", above the maximum of " + MAX_SIZE);
    }
    return total;
}
```

The messages render the shape with `Arrays.toString(dims)`, not with a `TraversalPolicy` method.
`TraversalPolicy` extends `CollectionExtent`, so its `describe()`, `toString()` and
`toStringDetail()` are overridable instance methods that would run from the superclass
constructor before the `TraversalPolicy` fields (its ordering, for one) are assigned. Do not add
a `describe(long[])` helper either: the name would sit beside the unrelated instance method
`TraversalPolicy.describe()`.

Notes:

- **Dimension 0 is now checked.** A 1-D shape is validated exactly like any other, closing the
  gap; `new TraversalPolicy(-1)`, `new TraversalPolicy(0)`, and an oversized 1-D shape all throw.
- **`multiplyExact` always rejects a true `long` overflow, even when `tolerateLarge` is true.**
  `tolerateLarge` relaxes the `MAX_SIZE` ceiling; it never makes an unrepresentable size valid.
  This is a deliberate, documented refinement of the previous `total < 0` heuristic, which caught
  only overflows that happened to land negative.
- **Negative individual dimensions** are rejected whenever zero is not tolerated, though not
  always with the "negative" message. A negative `dims[0]` is caught before the loop. A negative
  `dims[i]` usually produces a negative product that `requireValidTotal` rejects. When the product
  of a large running total and a negative dimension exceeds the `long` range (for example
  `[1L << 59, -32]`, whose true product is `-2^64`), `multiplyExact` throws first and the
  overflow message is reported instead. The tests should therefore assert the negative message
  only on small shapes.
- **With `tolerateZero`, a zero axis still masks a later negative axis.** The check runs on the
  running product, and once that product is `0` every later product is `0`. So
  `new TraversalPolicy(true, 0, -5)` is accepted today and stays accepted after this change. The
  validation as proposed guarantees a valid *total*, not valid individual dimensions. See Open
  question 9.
- Keep inline comments within the project limits; the rationale lives in the constructor Javadoc.
- The constructor Javadoc is updated to state that *every* dimension, including the first, is
  validated, and that overflow is always rejected.

## Error messages

Current behaviour throws a message-less `IllegalArgumentException`. The fix adds messages and
keeps the exception type, so any caller that catches `IllegalArgumentException` is unaffected (no
existing test exercises this path; see "Regression tests"):

- Negative: `Shape <shape> has a negative size: <value>`
- Forbidden zero: `Shape <shape> has size zero and zero is not permitted`
- Too large: `Shape <shape> has a size of at least <total>, above the maximum of <MAX_SIZE>`
  ("at least" because the check fires on the first running product that passes the limit).
  With `tolerateZero` the wording can be inexact: a later `0` axis would have brought the true
  total to zero, e.g. `new TraversalPolicy(true, MAX_SIZE + 1, 0)`. That shape is accepted today,
  because the oversized `dims[0]` is never checked, and is rejected after the fix. See Open
  question 9.
- Overflow: `Total size of <shape> overflows a 64-bit element count`
- Empty shape when zero not tolerated: `A shape must have at least one dimension`

## Callers to fix, and in which commit

- **Commit 1 (pre-tighten `PatternText`): not needed.** The first draft of this plan proposed
  threading `tolerateZero=true` into `PatternText.parseAutomation` in case the writer emits an
  empty `[0]` automation. Review found it cannot. The writer emits an automation only for a
  non-null `PackedCollection`, a `PackedCollection` cannot have size zero, and the parser's own
  `new PackedCollection(values.length)` already rejects an empty automation today. Threading
  `tolerateZero` into the shape would not make an empty automation parse either, because that
  `PackedCollection` constructor would still throw. See Open question 1.

- **Commit 2 (the tightening), with an optional companion guard:**
  - The `CollectionExtent` constructor change above.
  - Optional: `NextTokenDataset` rejects an empty region (`start == end`) in its public
    constructor with a clear message, alongside its existing `start > end` check. An empty region
    fails today the first time it is read, and after the tightening it still fails at the same
    point. The guard only moves the failure to construction, where the dataset can say which
    argument was wrong. It is not required for the tightening to be safe (Open question 7).

- **Not blocking (follow-up tasks, out of scope for this branch):**
  - `CollectionEncoder.decode`: add an explicit negative-dimension rejection mirroring
    `SafetensorsReference`, so corrupt protobuf fails with a decoder-level message.
  - `OnnxFeatures.shape(TensorInfo)`: decide how a dynamic (`-1`) ONNX axis should be handled
    (Open question 8) before changing it.

  `PdslTraceCommand.parseShape` needs no follow-up. Its `run(String...)` already reports the
  exception message, so the descriptive constructor messages reach the CLI user unchanged.

  File these with `tracker_create_task` (include this PR's number and the task id in the
  description) rather than widening this branch.

Because the harness commits the working tree as a single commit, "Commit 1 / Commit 2" describe
logical phases; the delivered tree contains all of them together.

## Regression tests

Home: `engine/utils/src/test/java/org/almostrealism/collect/test/TraversalPolicyTests.java`
(`TraversalPolicyTests extends TestSuiteBase`). It already uses the
`try { … Assert.fail(…); } catch (IllegalArgumentException expected)` idiom with message
assertions, but only for other methods (`requireDimensions`, `requireIntegerAddressable` and an
axis-broadcast check). **No test anywhere exercises the constructor's rejection path today:** no
test file constructs `new TraversalPolicy(0…)` or `new TraversalPolicy(-…)` or refers to
`MAX_SIZE`. The cases below are therefore the constructor's first validation tests, not additions
to an existing set. Every new test carries `@Test(timeout = …)` per the test-timeout rule.

1. **1-D negative** — `new TraversalPolicy(-1)` throws `IllegalArgumentException`; assert the
   message reports a negative size. (Also guards against the old silent acceptance.)
2. **1-D zero without `tolerateZero`** — `new TraversalPolicy(0)` throws; assert the
   zero-not-permitted message.
3. **1-D zero with `tolerateZero`** — `new TraversalPolicy(true, 0)` (and the long overload)
   succeeds and yields `getTotalSizeLong() == 0`, matching the existing `new TraversalPolicy(true)`
   zero-dimension behaviour. In the same group, pin the derived-shape change (Open question 10):
   `new TraversalPolicy(true, 0).flatten(false)` and `new TraversalPolicy(true, 0).item()` now
   throw the zero-not-permitted message.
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
   Because the plan changes overflow behaviour even when `tolerateLarge` is set, run the same
   `[2^59, 33]` product through the full `tolerateLarge=true` constructor
   (`new TraversalPolicy(null, false, true, false, 1L << 59, 33)`) and assert it is still
   rejected, so that explicitly changed branch cannot regress to wraparound while the strict
   case passes.

5. **Regression guards for the touched callers**, in their own modules:
   - `NextTokenDatasetTest` (engine/ml): if the optional empty-region guard is adopted, an empty
     region (`start == end`) is rejected by the constructor.
   - `PatternTextTest` (studio/music): no new case is required. The existing automation round
     trips must keep passing. If Open question 6 is taken up, add a case asserting that a
     negative automation dimension is reported as a parse error with its position.

## Confirming no regression across modules

Run these bounded classes (each ≤ 5 classes, explicit timeout ≤ 2400s) via the MCP test runner;
they exercise the heaviest concentrations of shape construction and the touched callers:

- `engine/utils`: `TraversalPolicyTests`, `CollectionOrderingTests`,
  `TraversalPolicyPositionBoundsTest`, `PackedCollectionTests` (core constructor + ordering +
  position-bounds + collection construction).
- `engine/ml`: `NextTokenDatasetTest`, `Qwen3SyntheticTest`. The second covers config-derived
  1-D shapes; there is no `CausalLanguageModelConfigTest` class.
- `studio/music`: `PatternTextTest`; `studio/compose`: `PatternTextProtobufEquivalenceTest`
  (automation round-trip).

Broad, full-matrix verification across every module is CI's job, not this session's; the classes
above are the targeted confirmation that the constructor change holds and that the callers
reviewed in the audit are unaffected.
Finish with the build validator (`checkstyle`, `code_policy`, `test_timeouts`, `duplicate_code`)
and the inline-comment / temporary-identifier diff checks.

## Commit breakdown

1. ~~Pre-tighten `PatternText`.~~ Dropped: Open question 1 resolved that no change is needed.
2. **Tighten `CollectionExtent`.** The `requireValidTotal` helper, dimension-0 validation,
   `Math.multiplyExact`, the descriptive messages and updated Javadoc. If Open question 7 is
   accepted, also add the empty-region rejection in `NextTokenDataset`.
3. **Regression tests.** Groups 1–4 above, plus any caller guards from group 5 that are adopted.

(All phases land in the single commit the harness produces.)

## Risks and open questions

1. **Does the pattern writer ever emit an empty automation (`[0]`)?** — *Resolved by review: no.*
   The writer emits `automation <dims> <values>` only when `getAutomationParameters()` is
   non-null, and a `PackedCollection` cannot exist with total size zero: its constructor throws
   `Collection must have a non-zero size`. On the read side, `parseAutomation` builds
   `new PackedCollection(values.length)`, so an empty automation already fails today regardless
   of the shape. Threading `tolerateZero=true` would therefore change nothing, and the
   `PatternText` phase is dropped.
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
   found. No existing test exercises the constructor's rejection path at all (see "Regression
   tests"), so no test can depend on the empty message. The new tests assert on message content.
6. **`PatternText` loses position information for a negative automation dimension.** Today a
   malformed `automation [-2]` with no values produces a parser `error(...)` that names the
   source position, because the negative total does not match the value count. After the
   tightening, `new TraversalPolicy(dims)` throws first, with a constructor message and no
   position. *Recommended answer:* acceptable for this branch, since malformed input is still
   rejected. If parse diagnostics matter, a follow-up can reject non-positive dims inside
   `parseAutomation` before the shape is built. That task should be filed alongside the
   "Not blocking" follow-ups listed under "Callers to fix".
7. **Is the `NextTokenDataset` empty-region guard in scope?** An empty region already fails the
   first time it is read, and the tightening does not change that. *Recommended answer:* include
   it, since it is a one-line check next to the existing region validation and gives a clearer
   message. It can also be filed as a follow-up without affecting the tightening.
   *Resolved during implementation: not adopted.* An empty region is never read: it has
   `getAvailableWindowCount() == 0`, and `regionTokens()` is called only while a window is being
   written, so the `shape(0)` is never built. An empty region is therefore a valid, window-less
   dataset today. `split(0)` and `split(1)` deliberately produce an empty part through the private
   constructor. Rejecting `start == end` in the public constructor would forbid in the public API
   what `split` itself produces, for no behaviour the tightening changes.
8. **Should `OnnxFeatures.shape(TensorInfo)` go through the `shape(long...)` sentinel?** An
   earlier draft recommended it for consistency, but the sentinel does not *validate* a `-1`.
   It rewrites it: a 1-D `[-1]` becomes `[1]` and a leading `-1` axis is dropped. Applied to
   an ONNX tensor shape, that would quietly build a shape of a different total size or rank
   instead of failing. *Recommended answer:* leave `shape(TensorInfo)` on the constructor,
   which after the tightening rejects any non-positive axis with a clear message. If dynamic
   axes ever need support, resolve them explicitly from the bound input rather than through
   the sentinel. The only current caller passes a concrete tensor, so neither choice changes
   behaviour today.
9. **Should each dimension be validated, not only the running total?** The proposed change
   validates `dims[0]` and then each running product, which is what the tracker task asks for.
   Under `tolerateZero` a zero axis absorbs everything after it, so a negative or oversized
   later axis (`[0, -5]`, `[0, MAX_SIZE + 1]`) is still accepted. Checking every `dims[i]` for
   negativity (and, without `tolerateLarge`, against `MAX_SIZE`) would close that too.
   *Recommended answer:* keep this branch to the running-total check the task describes. A
   tolerate-zero shape with a negative axis is invalid, but no audited caller builds one; the
   only in-tree tolerate-zero construction with a leading zero, `new TraversalPolicy(true, 0, 1)`
   in `RepeatedDeltaComputationTests`, stays valid either way. The per-axis check can be a
   follow-up if the person approving the plan wants it, and would then need its own audit of
   tolerate-zero callers. Most of them use the shape as a coordinate or offset vector rather
   than a size, where a zero on any axis is normal: `ShapeFeatures.position(...)`, the `pad`
   depths and positions in `SlicingFeatures`, `CollectionFeatures` and
   `PackedCollectionEnumerate`. `CollectionEncoder.decode` is the deserialisation case.

   One point is in scope for *this* branch, not only the per-axis follow-up: the audit table
   covers single-argument `new TraversalPolicy(<expr>)` (default `tolerateZero=false`) and
   `shape(<expr>)` sites, but not the tolerate-zero coordinate/offset constructors. When such a
   shape is **one-dimensional**, its single axis *is* `dims[0]`, so this branch's new
   dimension-0 check applies to it directly (the masking in the paragraph above only concerns
   axes *after* a leading zero). A 1-D negative coordinate — `position(-1)`, a 1-D `pad` depth
   or offset of `-1` — is accepted today, because `dims[0]` is never checked, and is rejected
   after the fix; a 1-D zero stays accepted under `tolerateZero`. These values are offsets,
   coordinates and padding depths, non-negative by API contract (`pad`'s "how much padding to
   add" / "how many zeros to add before", `position`'s coordinates). The concatenation positions
   in `CollectionFeatures` are running totals, and the `pad` depths derive a non-negative output
   size, so a negative 1-D value is not produced by any in-tree caller: the new rejection lands
   only on invalid input, exactly as the rest of the audit. A complete per-caller sweep of every
   `pad` / `position` / `PackedCollectionEnumerate` site is the same follow-up audit this open
   question defers; it is not needed for the branch to be safe.
10. **Should derived shapes inherit the source's zero tolerance?** `item()`, `extentShape()`,
    `replace(...)`, `flatten(...)`, `inputIndex(int)` and `stream()` rebuild through a strict
    constructor (see "Shapes `TraversalPolicy` derives from an existing shape"). After the fix,
    a 1-D result derived from a zero-total tolerate-zero policy throws, where today it is
    accepted. `TraversalPolicy` does not record the `tolerateZero` it was built with, so passing
    it through would mean adding a field and changing what these public methods accept.
    *Recommended answer:* keep the stricter behaviour, which is consistent with the rest of the
    tightening, and pin it with the regression case named in that section. No known caller
    derives from a zero-total source. If CI shows otherwise, the person approving the plan
    should decide between fixing that caller and carrying the flag through.

## Estimated complexity

Small. One constructor plus a private helper in `CollectionExtent`, an optional guard in
`NextTokenDataset`, and a handful of regression tests. No new Maven module, no `pom.xml`
change, no public API addition beyond richer exception messages.
