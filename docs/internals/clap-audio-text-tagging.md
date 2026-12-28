# CLAP2 Audio–Text Tagging: Zero-Shot Scoring in a Shared Embedding Space

The platform's first native multimodal model is **CLAP2**, a contrastive audio–text family that
embeds a sound clip and a natural-language caption into one shared space. The cosine of those two
embeddings is how well the caption describes the clip, so a clip can be scored against an
arbitrary list of text tags that the application defines and can change **without retraining**.
The whole family (XXS to L) is ported natively in `org.almostrealism.ml.clap` — no ONNX, no
Python at inference — and reproduces the reference CLAP2-S model to an audio-embedding cosine of
**0.999998** on real weights.

This page is a worked example of the full path, clip-and-caption to per-tag score. The API
reference is the Javadoc of `Clap2`, `Clap2AudioEncoder`, `Clap2TextEncoder`, `Clap2Config`,
`Clap2Tokenizer` and `TagVocabulary`, and section 7 of the [`engine/ml` README](../../engine/ml/README.md).
This page shows how the pieces fit together and which numerical contract each one keeps.

Every code block below, and the synthetic contracts it illustrates (layout, padding and masking,
windowing, caption averaging, caching, scoring), is pinned by a named method of one of two
synthetic tests in `engine/ml` (`org.almostrealism.ml.clap`): **`Clap2SyntheticTest`** and
**`Clap2TaggingTest`**. Both extend `TestSuiteBase` and build over `Clap2WeightFixture` random
weights, so they run on **any** backend with no model download and no Metal. Each snippet names
the method that executes it; if a snippet drifts from the code, that method fails in CI.

The rest of the page is not executed by those tests: the real-weight figures (§7, measured by the
gated `Clap2NativeTaggingTest`), the native-only inference boundary, the model card's advice, and
the weights-family and configuration details (§6) are documentation backed by the production code
and by the [feasibility report](../../engine/ml/docs/audio-tagging-feasibility.md).

---

## THE FUNDAMENTAL RULE here

Every numeric step of scoring is **compiled native code**, not Java arithmetic. The log-mel front
end, the patch layout, the axial rotary angles, both transformer towers, the window and caption
averaging, and the cosine itself are all `CollectionProducer` graphs compiled to a native kernel.
Java only sequences those graphs and tokenizes captions.

The scoring path is **not one graph, but a few**, because its stages have different kernel
boundaries and the device-side accumulations sit between them:

- the audio tower (log-mel front end, patch layout, masked transformer) is **one compiled model**,
  built once for a fixed window;
- the text tower is **another compiled model**, built once for a fixed caption length;
- window embeddings and a tag's caption embeddings are averaged by **compiled device-side
  accumulations** (`MeanDirection`), not read back to the host between steps;
- `Clap2.score` returns the **`similarity` producer**, an unevaluated graph that compares the two
  embeddings.

The host-boundary `evaluate()` that pulls the scores to the host belongs to the **caller**, at the
top of the call stack. `Clap2.score` does not evaluate anything; it hands back a producer, exactly
as the Producer/Evaluable contract requires of code that participates in computation.

```java
// Clap2TaggingTest.scoresAreDeterministicAndContentDependent
List<String> tags = List.of("A deep kick drum hits.", "A piano plays notes.", "A bell rings.");
PackedCollection first = model.score(low, tags).evaluate();   // caller evaluates, at the boundary
```

---

## 1. The model: two towers, one space

`Clap2` holds the audio tower (`Clap2AudioEncoder`), the text tower (`Clap2TextEncoder`), the
caption tokenizer (`Clap2Tokenizer`, optional) and the learned temperature. The score of a caption
is the **cosine similarity** of the clip embedding with the caption embedding (`Clap2.similarity`);
the model's **logits** are that similarity times the learned temperature `exp(logit_scale)`
(`Clap2.logits`), and the softmax of the logits over a vocabulary is the model's distribution over
the captions.

```java
// Clap2SyntheticTest.similarityIsTheCosineOfTheEmbeddings
PackedCollection similarity = model.similarity(cp(clipEmbedding), cp(captions)).evaluate();
PackedCollection logits = model.logits(cp(clipEmbedding), cp(captions)).evaluate();
// similarity[k] == cosine(clipEmbedding, captions[k]); logits[k] == temperature * similarity[k]
```

`similarity(audioEmbedding, textEmbeddings)` takes one clip embedding and a `[captions, embedDim]`
block of caption embeddings and returns a `[captions]` producer: it is a normalized matmul of the
caption rows against the clip, divided by the product of the row norms and the clip norm, so the
clip need not arrive normalized. `similarityIsTheCosineOfTheEmbeddings` checks that a caption equal
to the clip scores exactly `1.0` and that each score equals the host-computed cosine.

---

## 2. The audio tower

`Clap2AudioEncoder` turns a mono 32 kHz waveform into one embedding. Its front end is native:

- **Log-mel front end.** `patches(...)` computes the clip's log-mel spectrogram
  (`SpectrogramFeatures.logMelSpectrogram`: a centered, reflect-padded STFT with a periodic Hann
  window, a 1024-sample FFT, a 320-sample hop, and 128 mel bands over 50 Hz–16 kHz).
- **Patch layout.** The spectrogram's frames are completed to a whole number of patches with the
  clip's own quietest value (the reference's `floor` padding), and cut into `16 × 16` patches
  ordered frequency row by frequency row, each row in time order. The tower's input is a register
  row (zero but for a one in its last column) followed by one row per patch.
- **Axial rotary angles.** `axialAngles(...)` builds the `[1 + patches, headDim/2]` angle table the
  tower's attention rotates by: the register row is unrotated, and for a patch the first half of
  every head encodes its frequency row and the second half its time column.

```java
// Clap2SyntheticTest.patchesFollowTheReferenceLayout
PackedCollection patches = audio.patches(cp(waveform)).evaluate();
// patches[0] is the register row (zero except its last column);
// patch (f, t) holds mel bands 16f..16f+15 of frames 16t..16t+15, band-major
```

`patchesFollowTheReferenceLayout` compares the laid-out patches value by value against the
spectrogram, and `axialAnglesFollowThePatchGrid` checks the angle table. The transformer itself is
the `clap2_audio_tower` layer of `/pdsl/clap2.pdsl` (a NaFlex ViT with axial RoPE, SwiGLU,
LayerScale and an attention pool); this class supplies its angle table and masks, binds the
checkpoint, and compiles it.

### 2.1 `encodeClip`: one compiled window for a clip of any length

The tower attends over every patch of a clip at once, so its sequence length grows with the clip's
duration. Compiling a separate tower per clip length would be wasteful, so `encodeClip` compiles the
front end and tower **once**, for the configuration's fixed window (`Clap2Config.getWindowSamples()`,
by default ten seconds), and reads the clip's valid length at run time:

- **Input contract.** A clip must be at least `Clap2Config.MIN_CLIP_SAMPLES` (one analysis window);
  a shorter clip is rejected with an `IllegalArgumentException`. The centered STFT reflect-pads a
  clip by half a window on each side, which needs a clip longer than that. A `WaveTagProvider`
  over this model reports `Clap2Config.minimumClipFrames(sampleRate)` from
  `getMinimumAnalysisFrames(int)` (about 1,412 frames at 44.1 kHz). `WaveDetailsFactory` then pads a
  shorter sound with trailing silence before tagging it, so the sound is tagged once instead of
  being left without tags and re-analysed at every launch.
- **A short clip is padded, and the padding is masked.** A clip that fits one window is copied into
  the window buffer and its valid length recorded on the device; the patches beyond the clip are
  masked out of every attention and of the pool, and the buffer is reflect-padded at the *clip's*
  own end (not the window's) and completed with the *clip's* own quietest value. So a padded short
  clip computes the same spectrogram, and embeds **exactly as the clip alone** does at its own
  length — whatever the window.
- **A long clip is split into windows and averaged.** Consecutive windows are embedded, each
  normalized, and summed on the device; the clip's embedding is the normalized sum, the direction of
  the mean of the window directions. The last window holds the remainder, and **a remainder shorter
  than `MIN_CLIP_SAMPLES` is dropped**. A clip that fits one window therefore gets the direction
  `encode` gives it.

```java
// Clap2TaggingTest.paddedShortClipEmbedsAsTheClipAlone
double[] alone = unit(small.getAudioEncoder().encode(waveform));          // exact-length tower
PackedCollection windowed = small.getAudioEncoder().encodeClip(waveform); // fixed-window, padded + masked
assertVector("windowed", alone, windowed, 0);                             // same direction
```

```java
// Clap2TaggingTest.longClipAveragesItsWindows
// a 2*WINDOW + WINDOW/4 clip embeds as the normalized mean of its three windows;
// a remainder shorter than MIN_CLIP_SAMPLES is dropped (two windows, not three);
// a clip shorter than MIN_CLIP_SAMPLES is rejected.
```

`paddedShortClipEmbedsAsTheClipAlone` pins the padding/masking equivalence (at two window sizes),
and `longClipAveragesItsWindows` pins the window averaging, the dropped-remainder rule and the
minimum-length rejection. Two lower-level tests show *why* it holds:
`bufferedClipPatchesMatchTheClipAlone` (the clip's patches land at the same grid coordinates in a
longer buffer) and `maskedTowerIgnoresExcludedPatches` (the masked tower embeds the clip as the
tower of the clip's own grid does).

> **Buffer ownership.** `encodeClip` returns a buffer the encoder owns and **overwrites on the next
> call**, so a caller that keeps several embeddings copies each one.

---

## 3. The text tower and the native tokenizer

`Clap2TextEncoder` turns a tokenized caption into an embedding in the same space. A caption is the
ids `[BOS, ..., EOS]`; the positions beyond it are filled with `PAD` and masked out of every
attention and of the pool, so **the compiled caption length does not change the embedding**. The
tower is the `clap2_text_tower` layer of `/pdsl/clap2.pdsl` (a bidirectional RoPE transformer with
QK-norm and an attention pool).

```java
// Clap2SyntheticTest.textEmbeddingIsIndependentOfTheCompiledLength
Clap2TextEncoder shorter = new Clap2TextEncoder(Clap2Config.of(weights, TEXT_LENGTH), weights);
Clap2TextEncoder longer  = new Clap2TextEncoder(Clap2Config.of(weights, 2 * TEXT_LENGTH), weights);
// the same caption embeds identically at both compiled lengths; padding never reaches the embedding
```

Captions are tokenized in-framework by `Clap2Tokenizer`, the GPT-2 `r50k_base` tiktoken byte-level
BPE encoding, a subclass of `TiktokenBPETokenizer` that reserves the tower's `BOS`/`EOS`/`PAD`
control tokens above the encoding's vocabulary. No Python reference ids are needed. For the
byte-level BPE lineage — `TiktokenBPETokenizer` and `Clap2Tokenizer` alongside
`ByteLevelBPETokenizer` and the rest of the tokenizer family — see
[Text Tokenization](text-tokenization.md).

```java
// Clap2TaggingTest.tokenizerReproducesReferenceIds
int[] actual = tokenizer.encode(text, true);         // [BOS, ..., EOS]
Assert.assertArrayEquals(expected, actual);          // equals the reference tiktoken ids exactly
Assert.assertEquals(text, tokenizer.decode(actual)); // and round-trips
```

A text tower created with a tokenizer, `new Clap2TextEncoder(config, weights, tokenizer)` (as `Clap2`
creates its own, so `Clap2.getTokenizer()` returns the text tower's), also takes captions as text:
`tokenize(caption)` frames the caption with `Clap2Tokenizer.encodeCaption` (which refuses more than
`Clap2Config.CONTEXT_LENGTH` positions) and rejects one longer than the compiled text length, and
`encode(caption)` embeds those ids exactly as `encode(int[])` does. Tokenizing touches no device
memory, so a caller can validate every caption before allocating anything; text given to a tower
created without a tokenizer is refused with an `IllegalStateException`.

```java
// Clap2TaggingTest.textEncoderEncodesCaptionStrings
Clap2TextEncoder text = new Clap2TextEncoder(config, weights, tokenizer);
PackedCollection fromText = text.encode("A deep kick drum hits.");    // same as encode(plainIds)
```

`tokenizerReproducesReferenceIds` checks the native ids against the reference dump over the
committed `/clap2/r50k_probe.tiktoken` subset (contractions, digit runs, accented and four-byte
characters, whitespace and punctuation runs, text that spells a special token), and
`malformedRankFileIsRejected` checks that a bad rank file is refused rather than loaded.

---

## 4. Zero-shot tagging

### 4.1 `TagVocabulary`: tags described by captions

A `TagVocabulary` is a versioned, ordered list of tags, each a label the caller identifies it by
and one or more short caption sentences that describe it. A tag with several captions is embedded as
the **normalized mean of its captions' normalized embeddings** — the reference zero-shot
classifier's convention — which steadies the score against the wording of any one caption. The
model card advises full sentences ("A deep kick drum hits.") over bare labels, and no negations.

```java
// Clap2TaggingTest.tagEmbeddingAveragesItsCaptions
TagVocabulary vocabulary = new TagVocabulary("v1", List.of(
        new TagVocabulary.Tag("kick drum", "A deep kick drum hits.", "kick drum"),
        new TagVocabulary.Tag("piano", "A piano plays notes.")));
PackedCollection embeddings = model.embed(vocabulary);  // [tags, embedDim], in vocabulary order
// row "kick drum" == normalized mean of its two captions' normalized embeddings
```

Two vocabularies are equal when their versions and tags are, so the version is how a caller marks a
vocabulary whose captions changed as a new one. `TagVocabulary.of(labels)` builds the degenerate
vocabulary where each tag is a single caption, its own label, with an empty version — the form
`score(waveform, List<String>)` uses. `tagEmbeddingAveragesItsCaptions` pins the caption averaging
(and that an equal vocabulary reuses the embeddings while a new version is embedded anew), and
`vocabularyValidatesItsTags` pins the validation (empty tag list, repeated label, missing caption).

### 4.2 `Clap2.embed`: per-tag embeddings in an LRU cache

`Clap2.embed(vocabulary)` computes the tag embeddings on first use and keeps them in a
**least-recently-used cache of `Clap2.TAG_EMBEDDING_CACHE_SIZE` vocabularies**, keyed by vocabulary
equality. Embedding one more vocabulary than the cache holds releases the embeddings of the
vocabulary used least recently; a vocabulary used again is kept in preference to older ones. Each
caption is encoded, added to its tag's `MeanDirection` on the device, and the tag's direction copied
into its row — no embedding is read back to the host.

```java
// Clap2TaggingTest.tagEmbeddingCacheReleasesLeastRecentlyUsed
// embedding TAG_EMBEDDING_CACHE_SIZE + 1 vocabularies releases the least recently used one;
// a vocabulary touched again survives; a released vocabulary re-embeds to the same values.
```

> **Cache lifetime is a caller-visible contract.** The collection `embed` returns is **owned by the
> model** and is released once `TAG_EMBEDDING_CACHE_SIZE` other vocabularies have been embedded
> since it was last used (or by `destroy()`). A caller must not hold a returned embedding across
> many other vocabularies. This contract lives only in Javadoc; nothing in the API enforces it.

### 4.3 `Clap2.score`: one raw cosine per tag

`Clap2.score(waveform, vocabulary)` runs the audio tower on the clip, embeds the vocabulary (once,
cached as above), and returns the `similarity` producer: one **raw cosine** per tag, in vocabulary
order. `score(waveform, List<String>)` is the single-caption shorthand. The clip may be of any
length of at least `MIN_CLIP_SAMPLES`.

```java
// Clap2TaggingTest.scoresAreDeterministicAndContentDependent
PackedCollection first    = model.score(low, tags).evaluate();
PackedCollection repeated = model.score(low, TagVocabulary.of(tags)).evaluate();
PackedCollection other    = model.score(high, tags).evaluate();
// scores are finite, equal the cosine of the two embeddings, repeat for the same clip,
// differ between clips, and a List<String> agrees with its single-caption vocabulary
```

> **The returned producer must be evaluated before the next `score`.** It reads the audio encoder's
> clip buffer, which the next `score` (or `encodeClip`) overwrites. Evaluate it — or clone what you
> keep — before calling again.

For scoring many clips against one vocabulary, `Clap2.scores(waveform, vocabulary)` returns the
scores already computed, through a comparison compiled once per vocabulary (for the first clip
only). The returned collection is a buffer the model owns: the next `scores` call for the same
vocabulary overwrites it, the caller must not destroy it, and it is released together with the
vocabulary's cached embeddings (§4.2) or by `destroy()`.

The scores are **raw cosines**, deliberately: the model's distribution over the tags is the softmax
of `logits`, and a consumer that owns a library usually **centers** each tag's score by its mean
over the library before thresholding, as the model card advises. Per-tag centering and thresholds
are a consumer responsibility, not part of the model (see [Known limits](#5-known-limits-and-not-in-scope)).

---

## 5. Known limits and not-in-scope

- **No shipped default tag vocabulary.** The subsystem is the *mechanism* — a vocabulary the
  application defines — not a fixed tag list. There is no built-in list of tags and no shipped
  calibration.
- **Per-tag centering and thresholds are the consumer's job.** `score` returns raw cosines; the
  centering and thresholding the model card recommends live in the application, not here.
- **`Clap2AudioEncoder.encode` caches one compiled tower per clip length.** It is the reference
  form, for clips of a few known lengths; `encodeClip`'s single fixed window is what tags clips of
  arbitrary, varying length. The per-length cache is released only by `destroy()`.
- **The lifetime contracts are Javadoc-only.** The `embed` cache-eviction contract (§4.2) and the
  `score` evaluate-before-next contract (§4.3) are not enforced by the API.
- **The supervised SAME-S head was declined.** The feasibility spike considered a supervised head on
  the SAME-S reconstruction latent (shape B) and rejected it: it needs labelled data and a training
  run and gives up the retraining-free vocabulary. With a licence-clear zero-shot model running
  natively, there is no reason to pursue it.

---

## 6. Config and weights

`Clap2Config.of(weights, maxTextLength[, windowSamples])` reads the architecture of any released
family size from the weights themselves — the tower widths and inner sizes from tensor shapes, the
layer counts from the block groups, the text head count from the query-norm width, and the audio
head count from the `config.audio.heads` entry the extraction script writes. So every size (XXS to
L) loads the same way, and moving between sizes is a weights change, not a code change. The
synthetic drift-guard runs the whole path on `Clap2WeightFixture` random weights with no download;
the gated real-weight path needs the extracted checkpoint.

---

## 7. Measured real-weight results (not asserted in CI)

These figures are measured on **real weights** and are reported here as results; the synthetic
drift-guard above does **not** assert them. They are produced by the gated `Clap2NativeTaggingTest`,
which locates its inputs through system properties and is reported as skipped where they are absent.
Note that the gated test's own thresholds are deliberately **looser** than the measured figures, so
that ordinary run-to-run variation does not fail it:

| Quantity | Measured (CLAP2-S) | Asserted threshold in `Clap2NativeTaggingTest` |
|---|---|---|
| Worst audio-embedding parity vs reference, over 27 probe clips | **0.999998** | at least `0.99999` (`AUDIO_PARITY`) |
| Clips with a describing tag among their top 3, on raw cosine scores | **16 of 27** | at least `14` (`MIN_TOP_HITS`, `TOP = 3`) |
| Every synthesized drum clip has a describing tag in its top 3 | yes | — |
| Native `Clap2Tokenizer` ids vs reference dump | identical | asserted equal for every caption of the full reference dump (`tokenizerMatchesReferenceDump`); the synthetic `Clap2TaggingTest.tokenizerReproducesReferenceIds` covers the committed probe subset on any backend |

The full feasibility, memory, cost and licence study is in
[`engine/ml/docs/audio-tagging-feasibility.md`](../../engine/ml/docs/audio-tagging-feasibility.md).

---

## Related files

| File | Contents |
|---|---|
| `engine/ml/src/main/java/org/almostrealism/ml/clap/Clap2.java` | The model: towers, similarity/logits, `embed`, `score`, `scores`, the LRU cache |
| `engine/ml/src/main/java/org/almostrealism/ml/clap/Clap2AudioEncoder.java` | Audio tower: log-mel front end, patch/angle layout, `encode`, `encodeClip` windowing |
| `engine/ml/src/main/java/org/almostrealism/ml/clap/Clap2TextEncoder.java` | Text tower: tokenized caption to embedding, masked padding |
| `engine/ml/src/main/java/org/almostrealism/ml/clap/Clap2Tokenizer.java` | Native `r50k_base` tiktoken BPE caption tokenizer |
| `engine/ml/src/main/java/org/almostrealism/ml/clap/Clap2Config.java` | Architecture read from the weights; front-end constants |
| `engine/ml/src/main/java/org/almostrealism/ml/clap/TagVocabulary.java` | Versioned tags, each one or more captions |
| `engine/ml/src/main/resources/pdsl/clap2.pdsl` | Both towers (`clap2_audio_tower`, `clap2_text_tower`) |
| `engine/ml/src/test/java/org/almostrealism/ml/clap/Clap2SyntheticTest.java` | Drift-guard: towers, patches, angles, similarity, padding masking |
| `engine/ml/src/test/java/org/almostrealism/ml/clap/Clap2TaggingTest.java` | Drift-guard: tokenizer parity, windowing, tag averaging, scoring, cache |
| `engine/ml/src/test/java/org/almostrealism/ml/clap/Clap2NativeTaggingTest.java` | Gated real-weight tokenizer parity, embedding parity and ranking (not run in CI) |
