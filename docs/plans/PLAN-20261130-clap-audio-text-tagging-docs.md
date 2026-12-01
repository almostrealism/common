---
status: completed
created: 2026-11-30
closed: 2026-12-01
tracker: []
---

# Document the native CLAP2 audio–text model and zero-shot tagging pipeline

## Category

**Documentation** — the highest-priority category, and the one with reachable,
meaningful work this cycle.

## Motivation

The platform's first native multimodal model has landed, and it is undocumented in
the internals corpus. Across two completed cycles — the feasibility spike
(`PLAN-20261123-audio-tagging-model-spike`) and the full port
(`PLAN-20261125-native-audio-text-tagging`) — `engine/ml` gained a complete,
numerically-exact, native (no-ONNX) implementation of the LAION **CLAP2**
contrastive audio–text family in `org.almostrealism.ml.clap`:

- `Clap2AudioEncoder` — a native audio tower: a 32 kHz log-mel spectrogram cut into
  patches, fed through a PDSL transformer (`/pdsl/clap2.pdsl`), with
  `encodeClip` compiling one fixed window and averaging window embeddings for a clip
  of any length.
- `Clap2TextEncoder` — a native text tower over captions.
- `Clap2Tokenizer` / `TiktokenBPETokenizer` / `ByteLevelBPETokenizer` — a native
  GPT-2 `r50k_base` tiktoken byte-level BPE tokenizer, so a caller's tag string is
  tokenized in-framework (no Python reference ids).
- `TagVocabulary` — a versioned set of tags, each one or more caption sentences,
  whose per-tag text embedding is the normalized mean of its captions' embeddings.
  `Clap2.embed` computes it on first use and keeps it in a least-recently-used cache
  of `Clap2.TAG_EMBEDDING_CACHE_SIZE` vocabularies, keyed by vocabulary equality
  (version and tags), releasing the eldest when the cache overflows.
- `Clap2.score(waveform, TagVocabulary | List<String>)` — the zero-shot tagging
  entry point: one score per tag, against a vocabulary the application defines and
  can change **without retraining**. It runs the audio tower and returns an
  unevaluated `CollectionProducer` of raw cosines; the caller evaluates it, and must
  do so before the next `score`, because the producer reads the audio encoder's clip
  buffer, which the next call overwrites.

The port reproduces the reference CLAP2-S model to a cosine of **0.999998** on real
weights. This is a flagship capability — zero-shot, retraining-free multimodal
scoring that runs natively across every backend — and it is a crisp exemplar of THE
FUNDAMENTAL RULE: every numeric step of the scoring path runs as compiled native
code with no element-wise Java math. That code is not one graph but a few: the
compiled tower models (log-mel front end, patch layout, transformer), compiled
device-side accumulations (window and caption averaging via `MeanDirection`), and the
`similarity` producer that `score` returns. Java only sequences them and tokenizes
captions.

Yet this subsystem lives in **no internals page**, is **absent from `llms.txt`**'s
internals index, and its only prose is section 7 of `engine/ml/README.md`, the
feasibility study `engine/ml/docs/audio-tagging-feasibility.md` (a temporary spike
doc), and class Javadoc. This is exactly the gap the documentation arc has been
closing one actively-developed subsystem at a time — tokenizer → vector index →
latent-audio composition. A model that is meant to eventually study the platform
needs this subsystem explained as a tested, drift-guarded worked example, not
reconstructed from code.

It connects to the larger vision twice over. First, multimodal grounding —
associating audio with natural-language descriptions in a shared embedding space —
is a foundational capability for a platform that generates and reasons about audio.
Second, the zero-shot, vocabulary-defined-by-the-caller design is precisely the kind
of flexible, grow-without-retraining capability the "software that grows alongside
its own understanding" aim depends on.

## Scope

Concrete, actionable deliverables:

1. **A new internals page: `docs/internals/clap-audio-text-tagging.md`.** A worked
   example that walks the full path end to end:
   - What CLAP2 is: two towers embedding a clip and a caption into one space; the
     score of a caption is the cosine similarity (`Clap2.similarity`) or the
     temperature-scaled `Clap2.logits`.
   - The **audio tower** (`Clap2AudioEncoder`): native 32 kHz log-mel front end,
     patch and axial rotary-angle layout matching the reference, the PDSL transformer in
     `/pdsl/clap2.pdsl`, and `encodeClip`'s fixed-window segmentation — compile one
     window, reflect-pad a short clip at its own end so a padded short clip embeds
     exactly as the clip alone, and average normalized window embeddings for a long
     clip (accumulated on the device into encoder-owned buffers).
   - The **text tower** (`Clap2TextEncoder`) and the **native tokenizer**
     (`Clap2Tokenizer` over `TiktokenBPETokenizer`), with a cross-link to
     `text-tokenization.md` rather than repeating the tokenizer family tree.
   - **Zero-shot tagging**: `TagVocabulary` (multi-caption, normalized-mean-then-
     renormalize averaging per the reference zero-shot classifier), `Clap2.embed`
     computing per-tag embeddings on first use and keeping them in its
     least-recently-used cache of `TAG_EMBEDDING_CACHE_SIZE` vocabularies (so a
     returned embedding is owned by the model and is released once enough other
     vocabularies have been embedded), and
     `Clap2.score` returning an unevaluated producer of per-tag raw cosines (with
     `logits` available; per-tag centering/thresholds named as a consumer
     responsibility). The page must state that this producer has to be evaluated
     before the next `score` call, because it reads the clip buffer that call
     overwrites.
   - A **FUNDAMENTAL RULE** call-out: every numeric step is compiled native code, not
     Java arithmetic. The towers run as compiled models inside `score`/`embed`,
     averaging is a device-side accumulation, and the host-boundary evaluation of the
     scores belongs to the **caller**, who evaluates the producer `score` returns.
     `score` does not evaluate it.
   - **Config and weights**: `Clap2Config.of(...)` reads the architecture of any
     released family size from the weights; the real-weight path is gated, the
     synthetic path is not.
   - A **Known limits / not-in-scope** section: no shipped default tag vocabulary
     (the mechanism, not a fixed tag list); per-length compiled-tower cache; the
     SAME-S supervised-head shape the spike declined — stated as the subsystem's
     real boundaries, following the precedent set by the other internals pages.
   - Follow the `docs/CLAUDE.md` rules: no source line numbers (reference by
     class/method/PDSL-layer name), and this page is durable documentation, so it
     must not reference any `docs/plans/` file.

2. **A drift-guard** that pins every code snippet and behavioural claim the page
   makes, on the **synthetic** path so it runs in CI on any backend with no
   download and no Metal. Most of it **already exists** in two synthetic tests,
   both extending `TestSuiteBase` and building over `Clap2WeightFixture` random
   weights:
   - `Clap2SyntheticTest` — finite content-dependent audio embeddings, a text
     embedding independent of the compiled length, masked text padding, cosine
     scoring (`similarityIsTheCosineOfTheEmbeddings`), the reference patch and
     axial-angle layout, and caption-length and configuration validation.
   - `Clap2TaggingTest` — exactly the tagging properties the page will teach:
     native tokenizer ids equal the reference ids
     (`tokenizerReproducesReferenceIds`, over the committed
     `/clap2/r50k_probe.tiktoken` subset); a padded short clip embeds exactly as the
     clip alone (`paddedShortClipEmbedsAsTheClipAlone`); a long clip embeds as the
     normalized mean of its windows (`longClipAveragesItsWindows`); a tag embeds as
     the normalized mean of its captions (`tagEmbeddingAveragesItsCaptions`); scores
     are finite, equal the cosine of the two embeddings, repeat for the same clip,
     differ between clips, and agree between a `List<String>` and its single-caption
     vocabulary (`scoresAreDeterministicAndContentDependent`); and the tag-embedding
     cache releases its least-recently-used vocabulary
     (`tagEmbeddingCacheReleasesLeastRecentlyUsed`).

   The page should cite these tests by name as its drift-guard and copy its
   snippets from them. Only a snippet the page shows that **no** existing test
   executes justifies new test code — and then it belongs as a new method in
   `Clap2TaggingTest` (which already owns the `clip(...)` and tokenizer helpers;
   `Clap2SyntheticTest`'s `clip` helper is `private` and is a different signature),
   not a new `ClapAudioTextTaggingExamplesTest` class repeating the same assertions,
   which the `duplicate_code` check would likely reject. The real-weight parity
   figures (audio cosine 0.999998; every synthesized drum clip with a describing tag
   in its top 3; 16 of 27 probe clips with a describing tag in their top 3 on raw
   cosine scores) are reported in the page as measured results and attributed to
   the gated `Clap2NativeTaggingTest`. The page does not assert them itself. Note
   that the gated test's own thresholds are looser than the measured figures: audio
   parity of at least `0.99999` and at least 14 top-3 hits. The page should give
   both the measured figures and the asserted thresholds, so neither is mistaken for
   the other.

3. **Cross-links and index updates:**
   - Add the `clap-audio-text-tagging.md` entry to `llms.txt`'s internals index,
     in the engine/ML block beside `ml-inference-pipeline`,
     `latent-audio-composition` and `text-tokenization`.
   - Add the `TiktokenBPETokenizer` / `Clap2Tokenizer` byte-level lineage to the
     `text-tokenization.md` `llms.txt` index line, which still names only
     `ByteLevelBPETokenizer`/`Qwen3Tokenizer`/`SentencePieceBPETokenizer`/the
     `BPE`/Llama2 path/DJL. The body of `text-tokenization.md` already documents
     this lineage — its family-tree row for `Clap2Tokenizer` over
     `TiktokenBPETokenizer` and the paragraph pairing `TiktokenBPETokenizer` with
     `ByteLevelBPETokenizer` (merged via the tiktoken tokenizer port) — so no body
     refresh is needed; the `llms.txt` index line is the only place that omits it.
   - Cross-link from `engine/ml/README.md` section 7 to the new internals page, and
     from `latent-audio-composition.md` (the sibling audio-ML page) where a "see
     also" fits. While editing section 7, correct its claim that
     `Clap2.embed(vocabulary)` "embeds once per vocabulary": the tag embeddings are
     kept in a least-recently-used cache of `TAG_EMBEDDING_CACHE_SIZE` vocabularies,
     so a vocabulary evicted from that cache is embedded again on its next use.

**Out of scope** (do not widen the task):
- Any change to CLAP2 production code. If a documentation pass surfaces a genuine
  defect, file a tracker follow-up rather than fixing it here.
- Documenting a shipped default tag vocabulary, per-tag calibration thresholds, or
  consumer-side plumbing — all explicitly consumer responsibilities.
- The gated real-weight ranking test — it exists (`Clap2NativeTaggingTest`); this
  task neither modifies it nor depends on it for the drift-guard.

## Approach

1. Read the subsystem end to end before writing a line of prose: the six classes
   in `org.almostrealism.ml.clap` (`Clap2`, `Clap2AudioEncoder`, `Clap2TextEncoder`,
   `Clap2Config`, `Clap2Tokenizer`, `TagVocabulary`), `TiktokenBPETokenizer` and
   `ByteLevelBPETokenizer` in `org.almostrealism.ml.tokenization`,
   `/pdsl/clap2.pdsl`, `Clap2SyntheticTest`, `Clap2TaggingTest` and
   `Clap2WeightFixture`, and `engine/ml/docs/audio-tagging-feasibility.md` for the
   measured figures. Follow Rule 1: `consult` first, with CLAP2-specific keywords.
2. Draft `docs/internals/clap-audio-text-tagging.md` as a worked example, every code
   snippet copied from (and kept in sync with) a method of `Clap2TaggingTest` or
   `Clap2SyntheticTest`, named in the page next to the snippet.
3. Only for a snippet no existing method executes, add a method to
   `Clap2TaggingTest`; run the affected classes narrowly
   (`test_classes:["Clap2TaggingTest", "Clap2SyntheticTest"]`) and confirm green.
4. Add the new page's `llms.txt` entry, extend the `text-tokenization.md` `llms.txt`
   index line with the tiktoken/`Clap2Tokenizer` lineage (its body already documents
   it), and add the README/`latent-audio-composition.md` cross-links.
5. Run the build validator (`checkstyle`, `code_policy`, `test_timeouts`,
   `duplicate_code`); any added test method must carry an explicit `timeout`, extend
   `TestSuiteBase`, and keep the Producer pattern (no `.evaluate()`/`.toDouble()` in
   any non-boundary position). Run the inline-comment and temporary-identifier
   checks over the diff before finishing.

## Success Criteria

1. `docs/internals/clap-audio-text-tagging.md` exists and explains the audio tower,
   the text tower and native tokenizer, `TagVocabulary` with caption averaging, and
   the `Clap2.score` zero-shot flow, with the FUNDAMENTAL-RULE call-out and a
   Known-limits section — citing no source line numbers and no `docs/plans/` file.
2. Every snippet and property the page states is executed by a named method of
   `Clap2TaggingTest` or `Clap2SyntheticTest` (synthetic weights, no download, no
   Metal), and both classes pass — including: a padded short clip embeds exactly as
   the clip alone; a long clip embeds as the normalized mean of its windows; two
   distinct clips give distinct per-tag scores. No test class duplicating those
   assertions is added.
3. `llms.txt` lists the new page in its internals index; the `text-tokenization.md`
   `llms.txt` index line includes the `TiktokenBPETokenizer` / `Clap2Tokenizer`
   lineage (the page body already documents it); `engine/ml/README.md` section 7
   links the new page and no longer says `Clap2.embed` embeds "once per vocabulary";
   `latent-audio-composition.md` carries a "see also" link to the new page, or the
   change says why none fits.
4. The build validator is green and any added test method follows every test convention.
5. The page reports the real-weight parity figures as measured results attributed to
   the gated `Clap2NativeTaggingTest`, without asserting them in the CI drift-guard.

## Dependencies

None blocking. The CLAP2 port and its synthetic test are already on `master`. The
work runs on **any** backend — the drift-guard is the synthetic path — so **no
workstream settings file accompanies this plan** (no Metal/macOS requirement). The
gated real-weight test is referenced, not run.

## Estimated Complexity

**Low to medium.** One internals page and index/cross-link updates; the synthetic
drift-guard already exists (`Clap2TaggingTest`, `Clap2SyntheticTest`), so new test
code is at most a method or two. No production code change, no new module, no
training, no download. The effort is in reading the subsystem accurately and keeping
every documented snippet pinned by an existing test method.

## Open Questions

1. **Is a new page warranted beyond the README?** `engine/ml/README.md` section 7
   already gives the model, the towers, `Clap2Config.of`, the tokenizer and
   `TagVocabulary`/`Clap2.embed` in prose. The new page's added value is the
   end-to-end worked example, the `encodeClip` windowing/padding semantics and the
   known limits; the approver may prefer extending section 7 instead.
2. **The feasibility doc.** `engine/ml/docs/audio-tagging-feasibility.md` is
   described above as a temporary spike document, but it sits in a module `docs/`
   directory, not `docs/plans/`. Once the internals page carries the measured
   figures, should that document be retired, moved, or kept as the durable record
   of the licence and memory findings? This plan does not decide it.
3. **Cache lifetime is a caller-visible contract.** `Clap2.embed` returns a
   collection the model may destroy after `TAG_EMBEDDING_CACHE_SIZE` other
   vocabularies are embedded. The page must state this plainly so callers do not
   hold the returned collection across many vocabularies. `Clap2.score` has a
   similar contract: its producer must be evaluated before the next `score`. Both
   contracts live only in Javadoc, and nothing in the API enforces them. Should the
   page only document them, or should a follow-up tracker task ask whether the API
   should enforce them? Either way it is outside this plan's documentation-only
   scope.
