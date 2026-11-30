---
status: proposed
created: 2026-11-30
closed:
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
  whose per-tag text embedding is the normalized mean of its captions' embeddings,
  computed once per vocabulary version.
- `Clap2.score(waveform, TagVocabulary | List<String>)` — the zero-shot tagging
  entry point: one score per tag, against a vocabulary the application defines and
  can change **without retraining**.

The port reproduces the reference CLAP2-S model to a cosine of **0.999998** on real
weights. This is a flagship capability — zero-shot, retraining-free multimodal
scoring that runs natively across every backend — and it is a crisp exemplar of THE
FUNDAMENTAL RULE: the whole scoring path (log-mel front end, patch layout, caption
averaging, cosine similarity) is one `CollectionProducer` graph compiled to native
code, with no element-wise Java math.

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
     patch and rotary-angle layout matching the reference, the PDSL transformer in
     `/pdsl/clap2.pdsl`, and `encodeClip`'s fixed-window segmentation — compile one
     window, reflect-pad a short clip at its own end so a padded short clip embeds
     exactly as the clip alone, and average normalized window embeddings for a long
     clip (accumulated on the device into encoder-owned buffers).
   - The **text tower** (`Clap2TextEncoder`) and the **native tokenizer**
     (`Clap2Tokenizer` over `TiktokenBPETokenizer`), with a cross-link to
     `text-tokenization.md` rather than repeating the tokenizer family tree.
   - **Zero-shot tagging**: `TagVocabulary` (multi-caption, normalized-mean-then-
     renormalize averaging per the reference zero-shot classifier), `Clap2.embed`
     computing and caching per-tag embeddings once per vocabulary version, and
     `Clap2.score` returning per-tag raw cosine (with `logits` available; per-tag
     centering/thresholds named as a consumer responsibility).
   - A **FUNDAMENTAL RULE** call-out: the scoring path is a single compiled graph,
     not Java arithmetic; `score`/`embed` are the host-boundary evaluations.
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

2. **A drift-guard test** that pins every code snippet and numeric claim the page
   makes, on the **synthetic** path so it runs in CI on any backend with no
   download and no Metal. The existing `Clap2SyntheticTest` (extends
   `TestSuiteBase`, builds both towers over `Clap2WeightFixture` random weights,
   asserts finite content-dependent embeddings, masked text padding, cosine
   scoring, and reference patch/rotary layout) already proves most of this. Add a
   small companion — `ClapAudioTextTaggingExamplesTest` in
   `org.almostrealism.ml.clap` — that exercises the *tagging* worked example the
   page teaches (build a `TagVocabulary` from a `List<String>`, `embed` once,
   `score` a synthetic clip, and assert the properties the page states: padding a
   short clip never changes its score; a single-window clip's windowed embedding
   equals its single-window embedding; two distinct clips give distinct per-tag
   scores; scores are finite and deterministic). Reuse `Clap2SyntheticTest`'s clip
   and weight-fixture helpers rather than duplicating them. The real-weight parity
   figures (cosine 0.999998, drum-clip top-3, 16/27 overall) are reported in the
   page as measured results and attributed to the gated `Clap2NativeTaggingTest`;
   the page does not assert them itself.

3. **Cross-links and index updates:**
   - Add the `clap-audio-text-tagging.md` entry to `llms.txt`'s internals index,
     in the engine/ML block beside `ml-inference-pipeline`, `latent-audio-
     composition` and `text-tokenization`.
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
     also" fits.

**Out of scope** (do not widen the task):
- Any change to CLAP2 production code. If a documentation pass surfaces a genuine
  defect, file a tracker follow-up rather than fixing it here.
- Documenting a shipped default tag vocabulary, per-tag calibration thresholds, or
  consumer-side plumbing — all explicitly consumer responsibilities.
- The gated real-weight ranking test — it exists (`Clap2NativeTaggingTest`); this
  task neither modifies it nor depends on it for the drift-guard.

## Approach

1. Read the subsystem end to end before writing a line of prose: the five main
   classes in `org.almostrealism.ml.clap`, the tokenizer trio in
   `org.almostrealism.ml.tokenization`, `/pdsl/clap2.pdsl`, `Clap2SyntheticTest` and
   `Clap2WeightFixture`, and `engine/ml/docs/audio-tagging-feasibility.md` for the
   measured figures. Follow Rule 1: `consult` first, with CLAP2-specific keywords.
2. Draft `docs/internals/clap-audio-text-tagging.md` as a worked example, every code
   snippet copied from (and kept in sync with) the companion drift-guard test.
3. Write `ClapAudioTextTaggingExamplesTest` on the synthetic path, reusing
   `Clap2SyntheticTest`'s helpers; run it narrowly
   (`test_classes:["ClapAudioTextTaggingExamplesTest"]`) and confirm green.
4. Add the new page's `llms.txt` entry, extend the `text-tokenization.md` `llms.txt`
   index line with the tiktoken/`Clap2Tokenizer` lineage (its body already documents
   it), and add the README/`latent-audio-composition.md` cross-links.
5. Run the build validator (`checkstyle`, `code_policy`, `test_timeouts`,
   `duplicate_code`); the test must carry an explicit `timeout`, extend
   `TestSuiteBase`, and keep the Producer pattern (no `.evaluate()`/`.toDouble()` in
   any non-boundary position). Run the inline-comment and temporary-identifier
   checks over the diff before finishing.

## Success Criteria

1. `docs/internals/clap-audio-text-tagging.md` exists and explains the audio tower,
   the text tower and native tokenizer, `TagVocabulary` with caption averaging, and
   the `Clap2.score` zero-shot flow, with the FUNDAMENTAL-RULE call-out and a
   Known-limits section — citing no source line numbers and no `docs/plans/` file.
2. `ClapAudioTextTaggingExamplesTest` passes in CI on a synthetic backend (no
   download, no Metal) and pins every snippet and property the page states,
   including: padding a short clip does not change its score; a single-window clip's
   windowed embedding equals its single-window embedding; two distinct clips give
   distinct per-tag scores.
3. `llms.txt` lists the new page in its internals index; the `text-tokenization.md`
   `llms.txt` index line includes the `TiktokenBPETokenizer` / `Clap2Tokenizer`
   lineage (the page body already documents it); `engine/ml/README.md` section 7
   links the new page.
4. The build validator is green and the new test follows every test convention.
5. The page reports the real-weight parity figures as measured results attributed to
   the gated `Clap2NativeTaggingTest`, without asserting them in the CI drift-guard.

## Dependencies

None blocking. The CLAP2 port and its synthetic test are already on `master`. The
work runs on **any** backend — the drift-guard is the synthetic path — so **no
workstream settings file accompanies this plan** (no Metal/macOS requirement). The
gated real-weight test is referenced, not run.

## Estimated Complexity

**Medium.** One internals page, one synthetic drift-guard test reusing existing
fixtures, and index/cross-link updates. No production code change, no new module, no
training, no download. The effort is in reading the subsystem accurately and keeping
every documented snippet pinned by the test.
