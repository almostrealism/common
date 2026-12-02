---
status: completed
created: 2026-11-30
closed: 2026-11-30
tracker: [38fb7137-92ed-4691-84b3-34595db2a24b]
---

# Encoder-only `CompiledModelAutoEncoder` for the encode-only audio paths

Plans tracker task **38fb7137-92ed-4691-84b3-34595db2a24b** — *"Stop compiling
unused SA3 autoencoder decoders and build the blend encoder only when a blend
starts"* — in the release currently under development (the one whose name
matches the version in the root `pom.xml`).

## Motivation

`CompiledModelAutoEncoder.of(SAMEAutoEncoder, ...)` always compiles a decoder
beside the encoder: both factory overloads build an encoder `Model` **and** a
decoder `Model`, and `compile(false)` each of them, allocating the layer
buffers for both.

The encode-only callers never use that decoder. A feature provider that
encodes a library of clips, and a Stable Audio 3 generator that encodes a seed
clip, both read the composed latent through `AudioComposer.getInterpolatedLatent`
and never call `AudioComposer.getResultant` (the only path that decodes). As the
task records, with the library encoder loaded the decoders that nobody uses
account for about **5.5 GB of tracked layer buffers** (3.3 GB blend decoder +
2.2 GB library decoder), and the blend encoder/decoder pair (about 6.6 GB) is
built eagerly when the generator is created even though no blend has run yet.

The platform has no way for a caller to say "compile the encoder only." This
task adds that capability so the encode-only paths stop paying for a decoder
they never touch. (The waste is *tracked* memory — the cap count — not physical
memory, because those buffers are never written; physical reuse is a separate
concern.)

## Scope

This repository (`common`) owns the reusable capability. The change is confined
to `studio/compose`:

1. **`CompiledModelAutoEncoder` (`studio/compose/.../studio/ml/CompiledModelAutoEncoder.java`)**
   - Add an encoder-only factory so a caller can compile a `SAMEAutoEncoder`
     into an `AutoEncoder` whose decoder `Model` is never constructed or
     compiled, and whose decoder layer buffers are therefore never allocated.
   - Make `decode(...)` fail cleanly with `UnsupportedOperationException` when
     there is no decoder, mirroring the existing guard in `encode(...)`.
   - Document that `getDecoder()` returns `null` for an encoder-only instance,
     and refresh the class javadoc to describe the encoder-only path.

2. **Test coverage (`studio/compose/.../studio/ml/test/SAMEAutoEncoderCompilationTest.java`)**
   - Add a test proving an encoder-only build has no decoder, encodes to the
     expected latent shape, and that `decode(...)` is rejected.

### Explicitly out of scope (cross-repo dependencies)

The task's "Work" and "Done when" lists also name
`ConformingAutoEncoderFeatureProvider`, `StableAudio3Generator`, and
`StableAudio3GeneratorAssetTest`, and ask for a tracked-memory probe (built /
after first text clip / after first blend). **None of those classes or that
test exist in this repository** (verified by a tree-wide search): they are part
of the downstream product that builds on this platform. The following therefore
happen in the downstream repository once this capability merges, and are named
here as dependencies rather than planned as code in this PR:

- Switching the library feature provider and the Stable Audio 3 generator to
  the encoder-only autoencoder.
- Building the blend encoder lazily on the first blend (deferring construction
  of the blend autoencoder/composer until a non-null blend position is first
  requested).
- Running the before/after tracked-memory probe and confirming
  `StableAudio3GeneratorAssetTest` still passes.

The common analogues in this repo — `AutoEncoderFeatureProvider` (receives an
`AutoEncoder`, only calls `encode`) and `AudioGenerator` (needs the decoder for
its final audio output, so it is *not* an encode-only path) — do not themselves
construct autoencoders through `of(...)`, so they need no change. This keeps the
PR to the capability and its unit test.

## Approach

### Current shape

`CompiledModelAutoEncoder.of` has two overloads. The lower-level one builds both
models:

```java
Model encoder = new Model(new TraversalPolicy(batchSize, autoencoder.getChannels(), samples));
encoder.add(autoencoder.encoder(batchSize, samples));

Model decoder = new Model(new TraversalPolicy(batchSize, autoencoder.getLatentDim(), latentLen));
decoder.add(autoencoder.decoder(batchSize, latentLen));

return new CompiledModelAutoEncoder(encoder.compile(false), decoder.compile(false), ...);
```

The class already has a `(CompiledModel encoder, CompiledModel decoder, ...)`
constructor that accepts a `null` decoder, a decoder-only convenience
constructor, an `encode(...)` that throws `UnsupportedOperationException` when
`encoder == null`, and a `destroy()` that null-checks both models. The one gap
on the data side is `decode(...)`, which dereferences `decoder` directly and
would `NullPointerException` on an encoder-only instance.

### Changes

1. **Encoder-only factory.** Add `CompiledModelAutoEncoder.encoderOnly(...)`
   with the same two signatures as `of(...)` (the explicit-samples form and the
   duration form). A named factory reads clearly at the call site and lets the
   caller declare its intent explicitly, rather than a positional boolean flag.
   To avoid duplicating the `of(...)` body, extract the shared build into a
   single private method parameterized by whether the decoder is included; both
   `of(...)` and `encoderOnly(...)` delegate to it. The encoder-only path skips
   constructing and compiling the decoder `Model` entirely and passes `null` as
   the decoder to the existing constructor. The latent sample rate is still
   derived from the autoencoder's downsampling ratio, exactly as `of(...)` does
   today, so an encoder-only instance reports the same rates and audio shape.

2. **Null-safe `decode(...)`.** Guard `decode(...)` so it throws
   `UnsupportedOperationException("This AutoEncoder does not have a decoder")`
   when `decoder == null`, matching the wording and behaviour of `encode(...)`'s
   encoder guard. This makes the encoder-only (and the existing null-decoder)
   contract explicit instead of surfacing as an NPE deep in a Producer.

3. **Documentation.** Update the class javadoc to describe encoder-only
   construction, and note on `getDecoder()` that it returns `null` when no
   decoder was compiled.

All of this lives on `CompiledModelAutoEncoder` itself — these are factory
methods and accessors of the type they build, so the change respects the
"a class that builds another type either *is* it or is a `...Factory`" and
"method belongs on the type it operates on" rules.

### Test

Add a method to `SAMEAutoEncoderCompilationTest` (which already exercises
`of(...)` with a synthetic-weight `SAMEAutoEncoder` and so runs on any backend —
no model assets, no Metal). It will:

- Build an encoder-only autoencoder with `encoderOnly(...)`.
- Assert `getDecoder() == null` and that the reported rates, maximum duration,
  and audio shape match an equivalent `of(...)` build.
- Encode a synthetic clip and assert the latent has the expected size.
- Assert `decode(...)` throws `UnsupportedOperationException`.

The GB-scale tracked-memory drop is a downstream measurement against real model
assets (the same probe the originating blocker used) and is not something a
synthetic-weight unit test in this repo can assert; the unit test proves the
structural guarantee (no decoder is compiled; the decode path is unsupported)
that produces the drop.

## Success criteria

A reviewer can confirm the task's platform portion is done when:

- `CompiledModelAutoEncoder.encoderOnly(...)` exists, builds no decoder `Model`
  and compiles no decoder, and produces an instance whose `getDecoder()` is
  `null`.
- `decode(...)` on an encoder-only (or otherwise decoder-less) instance throws
  `UnsupportedOperationException` rather than an NPE.
- `of(...)` still builds both encoder and decoder and is unchanged in behaviour
  (shared private builder, same rates/shapes), so the existing
  `SAMEAutoEncoderCompilationTest` methods still pass.
- The new encoder-only test passes:
  `mcp__ar-test-runner__start_test_run module:"studio/compose"
  test_classes:["SAMEAutoEncoderCompilationTest"]`.
- Build validator is clean (`checkstyle`, `code_policy`, `test_timeouts`,
  `duplicate_code`) — in particular the shared private builder keeps the two
  factory paths from duplicating code.

The downstream "Done when" items (no decoder compiled for the encode-only
paths; text generation never builds the blend encoder; tracked memory after a
text clip drops by about the measured amount; `StableAudio3GeneratorAssetTest`
still passes) are verified in the downstream repository after this capability
merges.

## Dependencies and open questions

- **Cross-repo split.** The task reads as one unit but spans two repositories.
  This plan delivers the enabling capability in `common`; the consumer wiring,
  the lazy blend encoder, and the memory-probe / asset-test verification are
  downstream. The approving reviewer should confirm this split is the intended
  reading, and that the downstream follow-up is tracked wherever downstream work
  is tracked (it is not a Common tracker task). If the reviewer instead expects
  the consumer wiring to land in this repo, that would require identifying
  in-repo consumers that build autoencoders through `of(...)` — none exist in
  the main source today (only tests do).
- **Factory shape.** The plan proposes a named `encoderOnly(...)` factory pair
  over a positional boolean on `of(...)`. If the reviewer prefers the boolean
  (or a single `of(..., boolean includeDecoder)`), the shared private builder
  makes either trivial; the recommendation is the named factory for call-site
  readability.
- **Decoder-only symmetry.** The existing decoder-only convenience constructor
  means a single-`CompiledModel` constructor already means "decoder-only," so an
  encoder-only *constructor* of the same signature is not possible; the
  encoder-only entry point is the static factory. The generic `(encoder,
  decoder, ...)` constructor already accepts a `null` decoder for callers
  outside the SAME `of(...)` path.

## Estimated complexity

**Small.** One production class (two new factory methods sharing a private
builder, one guarded method, javadoc) and one new test method, confined to
`studio/compose`, with no API removals and no change to the existing `of(...)`
behaviour.
