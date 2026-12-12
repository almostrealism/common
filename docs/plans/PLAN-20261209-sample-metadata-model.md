---
status: completed
created: 2026-12-09
closed: 2026-12-09
tracker: [402150fe-7dde-4787-90a0-fe1dd33e5142]
---

# Sample metadata model: instrument/type, key, tempo, user override, origin

**Tracker task:** `402150fe` — *Extend the audio sample record with instrument/type,
key, tempo, a user override and an optional origin.*
**Release:** the Common release under development (the version in the root `pom.xml`).

This plan covers **only** the record migration (task `402150fe`). Two sibling tasks
are blocked on it and planned in parallel; this plan designs the fields so they
serve both, but neither is implemented here:

- `c0cda806` — per-sample **key and tempo estimation** in the library's background
  analysis, writing `key`/`tempo` with confidences, and never overwriting a
  user-corrected value.
- `a51e22b8` — **ZIP-aware pack import**, writing the **origin** (pack name plus a
  caller-supplied source), recorded as provided.

---

## 1. Outcome and decisions

When this task is done, `WaveDetails` and its protobuf form `WaveDetailData` carry
five new optional pieces of metadata, all additive and all round-tripping through the
store, with existing records loading unchanged:

1. **Instrument/type** — a single classification label with its confidence and the
   classifier that produced it.
2. **Musical key** — tonic (pitch class), mode, and a confidence.
3. **Tempo** — BPM and a confidence.
4. **A user override** — for each of the three above, an optional user-set value that
   takes precedence over the computed one and that re-analysis never touches.
5. **An origin** — source/store name, pack name and source URL, recorded verbatim with
   no licence assertion.

The decisions that shape everything below, each expanded later:

- **D1 — Computed and user values are separate slots, not one slot with a flag.**
  Each of instrument, key and tempo is stored as *two* optional values: a **computed**
  slot the background analysis writes, and a **user** (override) slot only a person
  writes. The resolved accessor returns the user value when present, else the computed
  one. This makes "re-analysis never overwrites a user value" a **structural**
  guarantee — the estimator writes only the computed slot and cannot reach the override
  — rather than a read-before-write convention the estimator must remember. It also
  matches the task's wording that the override "takes precedence over the computed one"
  (which presupposes the computed one still exists), and it preserves the machine
  estimate for later disagreement inspection and re-estimation. See §3.
- **D2 — Key tonic and mode are proto enums, not strings or a key signature.** A tonic
  is one of twelve pitch classes; a mode is major/minor (extensible). Enums with an
  explicit `*_UNSPECIFIED = 0` zero value are the established style in `audio.proto`
  (`AdsrEnvelopeData.Mode`, `PitchSystem`, `TransformKind`). A chroma-based estimate
  yields a pitch class directly, so we store a pitch class — not a `sharps_flats` key
  signature (as in the existing MIDI `KeySignatureEvent`, whose `mode` is an `int32`
  flag), which conflates relative keys and assumes diatonic spelling. "No key" is the
  **absence** of the key value, not a sentinel. See §4.
- **D3 — BPM is a `double`.** Tempo estimates are fractional (e.g. 120.5), matching the
  other `double` rates on the record (`freq_sample_rate`). The MIDI `SetTempoEvent.bpm`
  `int32` is a different concept (an authored tempo event) and is not reused.
- **D4 — Confidences are `double` in the closed interval [0, 1], and are left unset on a
  user slot.** Documented range; not enforced by the record (the estimator owns
  calibration). A confidence describes an *estimate*, so only the computed slot carries
  one; a user override leaves `confidence` unset, because the override slot already marks
  the value as user-set and a `1.0` would be indistinguishable from a fully confident
  machine estimate. The per-message comments in §4.2–§4.4 follow this one convention.
- **D5 — Instrument/type is a distinct singular field, not a reuse of `WaveTags`.**
  Tags are a *multi-label, scored, model-and-vocabulary-keyed* collection; instrument/type
  is the *one canonical label a user can correct*. They are different concepts and both
  exist on the record. See §4.4.
- **D6 — Origin is recorded, never asserted.** All three origin fields are optional
  strings stored verbatim. No licence field, no validation, no normalisation.
- **D7 — Only `AudioLibraryPersistence.encode`/`decode` changes in the serialization
  layer.** It is the single serialization point: `ProtobufWaveDetailsStore` delegates to
  it, `AudioLibraryMigration` round-trips through it, and `AudioLayerGroupPersistence`
  copies the proto with `toBuilder()` so additive fields are preserved automatically.
  See §6.

---

## 2. Context: how the record is shaped and persisted today

- **`WaveDetails`** (`engine/audio/.../audio/data/WaveDetails.java`) is the in-memory
  record. It holds plain metadata fields (sample rate, counts, silent/persistent),
  frequency and feature tensors, model-keyed `WaveFeatures` and `WaveTags` provenance
  maps, and a nullable `Double rank`. Nullability signals "absent" (`rank == null`,
  `hasRank()`), exactly the shape the new optional values need.
- **`WaveDetailData`** (`studio/compose/src/main/proto/audio.proto`) is the protobuf
  message. Fields run to number 23; `reserved 1`. The last additions —
  `rank = 20`, `feature_sets = 21`, `tag_sets = 22`, `freq_layout_version = 23` — are all
  documented as additive and ignored by earlier releases. **Next free numbers: 24+.**
- **`AudioLibraryPersistence.encode(WaveDetails, …)` / `decode(WaveDetailData, …)`** is
  the single conversion point between the two. `rank` is the precedent to copy exactly:
  - proto: `optional double rank = 20;`
  - encode: `if (details.getRank() != null) data.setRank(details.getRank());`
  - decode: `if (data.hasRank()) details.setRank(data.getRank());`
- **`ProtobufWaveDetailsStore`** (`studio/compose/.../persistence/`, package
  `org.almostrealism.studio.persistence`) is the production store; `put`/`get` call the
  static `AudioLibraryPersistence.encode`/`decode`. Note the **whole**
  `AudioLibraryPersistence` class carries `@Deprecated` — its Javadoc directs new code to
  `ProtobufWaveDetailsStore` and retains the class for reading legacy batch files and for
  `AudioLibraryMigration`. The deprecation is of the class's *batch-file API*, not of the
  static `encode`/`decode` converters: the non-deprecated store delegates straight to them,
  so they remain the single `WaveDetails`↔`WaveDetailData` conversion point and are the
  correct place to add the new fields (see the open question in §11 about their eventual
  home).
- **`WaveDetailsFactory.forExisting(WaveDetails)`** is the background analysis pass. It
  already guards re-analysis by presence (`getFeatures(modelId) == null`,
  `getTags(version) == null`) and mutates the record in place. The key/tempo estimator
  (`c0cda806`) and any classifier plug into this method and write the **computed** slots.
- **`SpatialWaveDetails` / `EditableSpatialWaveDetails`** (`studio/spatial/`) wrap a
  `WaveDetails` and read only its frequency data. **They need no change** — they carry
  the reference, so the new fields travel with it for free.
- **`WaveTags` / `TagModelVersion` / `WaveFeatures`** are the provenance idiom to echo:
  small immutable value types in `org.almostrealism.audio.data`, keyed collections on
  `WaveDetails`, encoded/decoded field-by-field in `AudioLibraryPersistence`.

---

## 3. The computed-vs-user model (the crux)

**Problem.** Re-analysis must never overwrite a value a person set, and the task lists
"a user override" as a first-class item that "takes precedence over the computed one".

**Recommended model (D1): two optional slots per attribute.** For each of instrument,
key and tempo, `WaveDetails` holds:

- a **computed** value — written by the background analysis pass, freely overwritten on
  re-analysis;
- an optional **user override** value — written only by an explicit user correction,
  and never read or written by analysis.

A resolved accessor returns `override != null ? override : computed`, and a companion
predicate reports which slot won (that *is* the "source: computed or user" the task asks
for on instrument/type).

Why this over a single slot carrying a `source ∈ {COMPUTED, USER}` enum:

- **Structural safety.** The estimator writes `setComputedKey(...)` unconditionally and
  idempotently; that write path (`withComputed`) replaces only the computed slot and
  structurally cannot reach the override, so re-analysis can never destroy a user value.
  The guarantee does not depend on every future writer remembering to check a flag before
  writing. Setting the override is a separate, explicit operation (`setKeyOverride`), the
  deliberate user-write boundary — not something re-analysis invokes. The single-slot
  alternative instead makes "never overwrite" a convention (read `source`, skip if `USER`)
  that a careless re-analysis pass can break, which is exactly the risk the task calls out.
- **The machine estimate is retained** after a human corrects, so a later, better model
  can re-estimate the computed slot without destroying the correction, and a UI can show
  where estimator and human disagree.
- **It matches the wording** "takes precedence over the computed one" — both coexist.

The cost is two slots per attribute instead of one. §11 keeps the single-slot variant as
an open question with a recommended answer, in case the owner prefers the smaller shape.

---

## 4. Exact proto additions

All additions to `studio/compose/src/main/proto/audio.proto`. All new `WaveDetailData`
fields are `optional` message fields (absent ⇒ unset ⇒ decodes to `null`), so earlier
readers ignore them and older records read back unchanged.

### 4.1 New fields on `WaveDetailData` (numbers 24–27)

```proto
message WaveDetailData {
  // ... existing fields 2–23, reserved 1 ...

  // Instrument/type classification with provenance. Additive; ignored by
  // earlier releases.
  optional InstrumentEstimate instrument = 24;

  // Estimated and/or user-corrected musical key. Additive.
  optional KeyEstimate key = 25;

  // Estimated and/or user-corrected tempo. Additive.
  optional TempoEstimate tempo = 26;

  // Where this sample came from, recorded as provided. Additive.
  optional SampleOrigin origin = 27;
}
```

Grouping computed+user inside a wrapper message (rather than eight flat fields on
`WaveDetailData`) keeps the top-level additions to four and keeps the two slots of one
attribute together. The wrapper's `computed`/`user` sub-fields are themselves `optional`,
so an attribute with only a computed value, only an override, or neither all serialise
cleanly.

### 4.2 Instrument/type

```proto
// Instrument/type classification. Holds the machine estimate and, independently,
// any user correction; re-analysis writes only `computed` and never `user`.
// Named `InstrumentEstimate` (not `InstrumentType`) so the wrapper/value split
// mirrors key and tempo: KeyEstimate wraps MusicalKey, TempoEstimate wraps
// TempoValue, InstrumentEstimate wraps InstrumentClassification.
message InstrumentEstimate {
  optional InstrumentClassification computed = 1;
  optional InstrumentClassification user = 2;
}

// One instrument/type label. For the computed slot, `confidence` and
// `classifier_identifier` describe the estimate; for a user slot they are left
// unset (a human correction is certain and has no model).
message InstrumentClassification {
  // Free-form label drawn from the classifier's vocabulary (e.g. "kick", "pad").
  optional string label = 1;
  // Classifier confidence in [0, 1]. Unset for a user correction.
  optional double confidence = 2;
  // Identifier of the model that produced the label, for provenance. Unset for
  // a user correction.
  optional string classifier_identifier = 3;
}
```

The label is a free-form string because the classifier's vocabulary is open and
application-defined — the same reason `WaveTags` scores an open label set.

### 4.3 Musical key

```proto
message KeyEstimate {
  optional MusicalKey computed = 1;
  optional MusicalKey user = 2;
}

// An estimated or user-set musical key. Absence of the enclosing value means
// "no key known"; atonal or percussive material is left unset (or recorded at
// low confidence), never guessed — see sibling task c0cda806.
message MusicalKey {
  // Tonic as a pitch class; TONIC_UNSPECIFIED when unknown.
  Tonic tonic = 1;
  // Major/minor (extensible); MODE_UNSPECIFIED when unknown.
  Mode mode = 2;
  // Estimator confidence in [0, 1]. Unset for a user correction.
  optional double confidence = 3;

  // Twelve pitch classes. Enharmonic spelling (C# vs Db) is not distinguished:
  // a chroma estimate yields a pitch class, and spelling can be derived from
  // mode when a display needs it.
  enum Tonic {
    TONIC_UNSPECIFIED = 0;
    C = 1; C_SHARP = 2; D = 3; D_SHARP = 4; E = 5; F = 6;
    F_SHARP = 7; G = 8; G_SHARP = 9; A = 10; A_SHARP = 11; B = 12;
  }

  // Mode. Only major/minor today; further modes slot in as new values without
  // disturbing existing data.
  enum Mode {
    MODE_UNSPECIFIED = 0;
    MAJOR = 1;
    MINOR = 2;
  }
}
```

The enums are **nested** in `MusicalKey` so `MusicalKey.Tonic` / `MusicalKey.Mode` read
unambiguously and do not crowd the namespace. The project already carries scale/mode
concepts in `org.almostrealism.audio.tone` (the `Scale` type and `WesternScales.major()`/
`minor()` factories), so a bare top-level `Mode` or `Tonic` would invite confusion.

### 4.4 Tempo

```proto
message TempoEstimate {
  optional TempoValue computed = 1;
  optional TempoValue user = 2;
}

// Tempo in beats per minute. BPM is a double because estimates are fractional.
// Octave-error handling (half/double-tempo) is the estimator's concern
// (task c0cda806); the record stores the final figure and its confidence.
message TempoValue {
  double bpm = 1;
  optional double confidence = 2; // [0, 1]; unset for a user correction.
}
```

### 4.5 Origin

```proto
// Where a sample came from, recorded as provided by the importer and NOT
// asserted: no licence terms, no validation, no normalisation. Written by the
// ZIP-aware pack import (task a51e22b8), which supplies the pack name and any
// caller-supplied source.
message SampleOrigin {
  optional string source_name = 1; // e.g. a store or distributor name.
  optional string pack_name = 2;   // the sample pack / archive name.
  optional string source_url = 3;  // a URL the sample came from.
}
```

### 4.6 Field-number ledger

| message | new field(s) | numbers |
|---|---|---|
| `WaveDetailData` | `instrument`, `key`, `tempo`, `origin` | 24, 25, 26, 27 |
| new messages | `InstrumentEstimate`, `InstrumentClassification`, `KeyEstimate`, `MusicalKey` (+ nested `Tonic`, `Mode`), `TempoEstimate`, `TempoValue`, `SampleOrigin` | own numbering from 1 |

No existing field numbers change; `reserved 1` stays.

---

## 5. Java model and accessors

New immutable value types in `org.almostrealism.audio.data`, mirroring `WaveTags` /
`TagModelVersion` (records with validating canonical constructors where a range matters):

The Java value type for the single instrument/type label is `InstrumentClassification`
(the same name as the proto single-label message), so the wrapper/value split is 1:1 with
key and tempo: proto `KeyEstimate`→Java `MusicalKey`, proto `TempoEstimate`→Java `Tempo`,
proto `InstrumentEstimate`→Java `InstrumentClassification`. The proto two-slot wrapper is
never surfaced as a Java type; `encode`/`decode` map each slot to the value type.

- `record InstrumentClassification(String label, Double confidence, String classifierIdentifier)`
  — `confidence`/`classifierIdentifier` nullable (unset for a user correction).
- `record MusicalKey(Tonic tonic, Mode mode, Double confidence)` with nested
  `enum Tonic { UNKNOWN, C, C_SHARP, … B }` and `enum Mode { UNKNOWN, MAJOR, MINOR }`.
  (The Java `UNKNOWN` maps to the proto `*_UNSPECIFIED = 0`.)
- `record Tempo(double bpm, Double confidence)`.
- `record SampleOrigin(String sourceName, String packName, String sourceUrl)`.

On `WaveDetails`, store six nullable fields plus origin, following the `rank` pattern
(nullable reference = "absent"):

```java
private InstrumentClassification computedInstrument, instrumentOverride;
private MusicalKey               computedKey,        keyOverride;
private Tempo                    computedTempo,      tempoOverride;
private SampleOrigin             origin;
```

Accessors, following the existing get/set/`has`/resolve conventions on `WaveDetails`
(e.g. `getRank()`/`setRank()`/`hasRank()`, and the way the public feature getters resolve
through the private `view()` method):

- **Computed slot** (written by analysis):
  `getComputedInstrument()/setComputedInstrument(...)`,
  `getComputedKey()/setComputedKey(...)`, `getComputedTempo()/setComputedTempo(...)`.
- **Override slot** (written by a user correction only):
  `getInstrumentOverride()/setInstrumentOverride(...)`, and the key/tempo equivalents.
- **Resolved accessor** (what consumers read): `getInstrument()`, `getKey()`,
  `getTempo()` returning `override != null ? override : computed` (possibly `null`).
- **Source predicate** (the "computed or user" source the task asks for):
  `isInstrumentUserSet()` / `isKeyUserSet()` / `isTempoUserSet()` (true iff the override
  slot is populated).
- **Origin:** `getOrigin()/setOrigin(SampleOrigin)` and `hasOrigin()`.

Each new public type and accessor carries Javadoc (project rule); the per-attribute
accessors are structurally identical, so the Javadoc explains the computed/override
contract once on the type and references it — no copy-paste prose that would trip the
duplicate-code check.

**Note on placement/OO rules.** These are new *concepts* (a key, a tempo, an origin), so
new value types are appropriate — this is not a helper/utility/exporter class. The
resolution logic lives on `WaveDetails` because it reads that record's own slots.

---

## 6. Serialization, copy and merge paths

### 6.1 The one path that must change: `AudioLibraryPersistence.encode`/`decode`

Add, alongside the `rank` lines, symmetric guarded encode/decode for each new field,
plus private `encodeInstrumentEstimate`/`decodeInstrumentEstimate` (and key/tempo/origin
equivalents) that map between the Java value types and the proto messages — the same
shape as the existing `encodeFeatureSet`/`decodeFeatureSet`, `encodeTagSet`/`decodeTagSet`
helpers. Sketch:

```java
// encode
if (details.getComputedInstrument() != null || details.getInstrumentOverride() != null)
    data.setInstrument(encodeInstrumentEstimate(details));      // writes present slots only
if (details.getComputedKey() != null || details.getKeyOverride() != null)
    data.setKey(encodeKeyEstimate(details));
// ... tempo ...
if (details.getOrigin() != null) data.setOrigin(encodeOrigin(details.getOrigin()));

// decode
if (data.hasInstrument()) decodeInstrumentEstimate(data.getInstrument(), details);
if (data.hasKey())        decodeKeyEstimate(data.getKey(), details);
// ... tempo ...
if (data.hasOrigin())     details.setOrigin(decodeOrigin(data.getOrigin()));
```

Because the proto enums carry an explicit `*_UNSPECIFIED = 0`, an unset tonic/mode
decodes to `Tonic.UNKNOWN`/`Mode.UNKNOWN` rather than being mistaken for `C`/`MAJOR`.

`ProtobufWaveDetailsStore.put`/`get` need **no change** — they already route through these
two methods.

### 6.2 Copy/merge paths that carry the fields for free

Verified against the tree; each is covered without new code but is listed so the tests
can assert it:

- **`AudioLibraryMigration`** decodes with `AudioLibraryPersistence.decode(..., false)`
  and re-stores through the same encode path — so a migrated record carries the new
  fields once encode/decode know them. No change.
- **`AudioLayerGroupPersistence.extractChannels`** builds its output with
  `source.toBuilder()`, which preserves every field of the source `WaveDetailData`
  (including the new ones) except the channel data it rewrites. A channel-subset copy
  therefore keeps instrument/key/tempo/origin automatically. No change; covered by a test
  (§7) so the preservation is pinned.
- **`WaveDetailsFactory.forProvider`/`forExisting`** mutate an existing record in place
  and only construct a fresh `WaveDetails` for a brand-new sample (no prior override to
  lose). When the estimator/classifier is added (sibling tasks), it writes the
  **computed** slots here; the override slots are untouched by construction.
- **`WaveDetailsOutputLine`** creates a fresh `WaveDetails` for newly recorded audio and
  copies nothing from another record — nothing to carry.

### 6.3 No second serializer

The only non-generated builders of `WaveDetailData` in `src/main` are
`AudioLibraryPersistence` and `AudioLayerGroupPersistence` (the latter via `toBuilder()`).
There is no parallel hand-rolled encoder to keep in sync.

---

## 7. Tests

Model on `WaveDetailsRankTest` (proto round-trip + `AudioLibrary` include/get) and the
provenance tests (`TagProvenanceTest`, `FeatureProvenanceTest`,
`FeatureModelUpgradeTest` with `support/PreviousReleaseStore`). All tests extend
`TestSuiteBase` and carry an explicit `timeout`.

1. **Round-trip (proto):** set computed + override instrument/key/tempo and an origin on
   a `WaveDetails`; `encode` then `decode`; assert every field and the resolved accessors
   survive, including enum values and confidences.
2. **Absent round-trip:** a record with none of the new fields encodes without them
   (`!encoded.hasInstrument()` etc.) and decodes with the resolved accessors returning
   `null` / `hasOrigin()` false — the `rank` "absent" test, repeated per field.
3. **Old-record load (backward compatibility):** build a `WaveDetailData` with only the
   pre-existing fields (as an older release wrote it) — or reuse `PreviousReleaseStore` —
   `decode` it, and assert the new accessors are all empty and nothing throws. Also assert
   a record *with* the new fields still decodes on the pre-existing accessors (rank,
   features, tags) unchanged.
4. **Override precedence:** with both slots set, `getKey()`/`getInstrument()`/`getTempo()`
   return the override and `isKeyUserSet()` etc. are true; with only the computed slot,
   they return the computed value and the predicate is false.
5. **Re-analysis never overwrites the override (the core guarantee):** set an override,
   then simulate re-analysis by writing the **computed** slot via `setComputedKey(...)`;
   assert the override is unchanged and `getKey()` still returns it. (A deeper test once
   `c0cda806` lands: run `WaveDetailsFactory.forExisting` and assert the same.)
6. **Persistence through the store:** `ProtobufWaveDetailsStore.put` then `get`
   (and `AudioLibrary.include`/`get`) preserves all new fields — the `rank`
   library-persistence test, extended.
7. **Channel-subset copy preserves metadata:** `AudioLayerGroupPersistence.extractChannels`
   on a `WaveDetailData` carrying the new fields returns a copy that still has them.
8. **Origin recorded verbatim:** a `SampleOrigin` with awkward values (empty strings, a
   URL, unicode) round-trips byte-for-byte; absent sub-fields stay absent.

The existing tests named above live in
`studio/compose/src/test/java/org/almostrealism/studio/persistence/test/` (with
`PreviousReleaseStore` under its `support/` subpackage). Tests 1–8 go in a **new** class
there, `SampleMetadataPersistenceTest`; test 4 and the in-memory half of test 5 need no
store and can instead sit in an `engine/audio` test beside the value types.

Run narrowly, e.g.
`mcp__ar-test-runner__start_test_run module:"studio/compose"
test_classes:["WaveDetailsRankTest","SampleMetadataPersistenceTest"]`, plus any new
`engine/audio` value-type test.

---

## 8. Commit breakdown

The harness commits the whole working tree as one commit, so these are logical phases to
complete in order, not separate commits:

1. **Proto + generated model.** Add the messages, enums and `WaveDetailData` fields 24–27
   to `audio.proto`; rebuild so the generated `Audio` class is available
   (`mvn -q -pl studio/compose -am generate-sources` / `install -DskipTests`).
2. **Java value types + `WaveDetails` accessors.** Add `InstrumentClassification`, `MusicalKey`
   (+ `Tonic`/`Mode`), `Tempo`, `SampleOrigin`, and the computed/override/resolved
   accessors with Javadoc.
3. **Serialization.** Extend `AudioLibraryPersistence.encode`/`decode` with the guarded
   lines and the per-type encode/decode helpers.
4. **Tests.** Add the round-trip, absent, old-record, override-precedence,
   store-persistence, channel-copy and origin tests (§7).
5. **Docs.** Update `engine/audio/docs/AUDIO_LIBRARY.md` (the schema and provenance
   sections) to describe the new fields, the computed/override contract, and the
   downgrade caveat of R6 (an older release re-saving a record drops overrides and
   origin); mark this plan `completed`.

Validate before finishing: targeted tests (§7), `mvn clean install -DskipTests`, and the
build validator (`checkstyle`, `code_policy`, `test_timeouts`, `duplicate_code`).

---

## 9. Interaction with open PR #1256

PR #1256 edits `engine/audio/.../audio/WavFile.java` and
`engine/audio/.../audio/data/WaveData.java`. This plan touches **neither**:

- The proto and serialization changes are in `studio/compose`.
- `WaveDetails.java` is edited for the new accessors, but not `WaveData.java`; the only
  coupling is `WaveDetails.getWaveData()` *constructing* a `WaveData`, which this plan
  does not alter.

So there is no file-level overlap with #1256. If #1256 has merged by implementation time,
rebase normally; nothing in this plan depends on, or contends with, its changes. Plan
around those two files — do not edit them for this task.

---

## 10. Risks

- **R1 — Enum default swallowing a real value.** A proto3 scalar enum defaults to 0, so
  `TONIC_UNSPECIFIED = 0` / `MODE_UNSPECIFIED = 0` must be the zero value and decode to
  `UNKNOWN`. *Mitigation:* zero is reserved for "unspecified" in both enums (done above),
  and the absent-round-trip test asserts an unset key decodes to `UNKNOWN`, not `C/MAJOR`.
- **R2 — Field-number drift.** If another in-flight branch also adds `WaveDetailData`
  fields, 24–27 could collide. *Mitigation:* confirm the highest used number against
  `audio.proto` at implementation time; the proto is the source of truth.
- **R3 — Override silently lost by a future writer.** The whole point of D1 is to prevent
  this structurally; a regression would be a new code path that writes the override slot
  from analysis. *Mitigation:* the estimator writes only `setComputed*`; test 5 pins the
  guarantee.
- **R4 — Concept overlap with tags.** Reviewers may ask why instrument/type is not a tag.
  *Mitigation:* D5 states the distinction (singular correctable label vs multi-label
  scored collection) in the Javadoc and the `AUDIO_LIBRARY.md` update.
- **R5 — Scope creep from the siblings.** Estimation (`c0cda806`) and import (`a51e22b8`)
  must not leak into this task. *Mitigation:* this task ends at the record + store; it
  adds no estimator, no classifier and no import boundary, only the fields they write.
- **R6 — An older release re-saving a record silently drops the overrides and origin.**
  `encode` builds a fresh `WaveDetailData` from the in-memory `WaveDetails`, so a release
  that predates these fields parses and ignores them on read, and then *omits* them when
  it re-saves that record (for example after its own background analysis touches it).
  The same loss was accepted when `feature_sets = 21` was added (see the "Feature
  provenance and backward compatibility" section of `AUDIO_LIBRARY.md`), because keyed
  features are derived, recomputable data. That reasoning does **not**
  carry over here: the computed slots are recomputable, but a **user override** and an
  **origin** are not — they are lost for good. "Additive and ignored by earlier releases"
  (§4.1) is therefore true for reading but not for round-tripping. *Mitigation:* none in
  this plan's scope; the owner should decide whether a downgrade window matters (see §11,
  question 8). Within a single release the risk is absent, because every write path goes
  through the new `encode` (§6).
- **R7 — `WaveDetails` size and structural duplication.** `WaveDetails.java` is already
  about 1150 lines; §5 adds three structurally identical families of
  computed/override/resolved/predicate accessors plus origin, each with Javadoc — roughly
  15 public methods — which brings the file close to the ~1500-line recommendation and
  produces exactly the kind of repeated blocks the `duplicate_code` check flags.
  `AudioLibraryPersistence` (about 990 lines) gains three near-identical encode/decode
  helper pairs. *Mitigation:* see §11, question 9.

---

## 11. Open questions (with a recommended answer each)

1. **Two slots vs one slot + `source` flag?** *Recommended: two slots (D1).* It makes the
   never-overwrite guarantee structural and matches "takes precedence over the computed
   one". The one-slot variant (`value` + `source ∈ {COMPUTED, USER}`, analysis skips when
   `source == USER`) is smaller (4 messages become simpler, no `*Estimate` wrappers) but
   loses the machine estimate on correction and relies on a read-before-write convention.
   Pick the one-slot form only if the owner wants the minimal schema and accepts losing
   the estimate when a user corrects.
2. **Does instrument/type need a confidence and classifier id, or just a label + source?**
   *Recommended: include both on the computed slot, optional.* A classifier naturally
   produces a confidence, and recording the producing model mirrors `WaveTags` provenance;
   both are optional and unset for a user correction, so the minimal "label + source"
   usage still works. Drop them only if the owner wants instrument/type to be label-only.
3. **BPM `double` vs `float`?** *Recommended: `double`,* consistent with the record's other
   rate fields and avoiding a precision cliff; the storage cost is negligible per sample.
4. **Should "no key" be absence or an explicit `ATONAL` mode value?** *Recommended:
   absence* (the key value unset, or a low confidence) — the sibling estimator task states
   atonal/percussive material should report "no key", and absence already expresses that
   without a sentinel that readers must special-case. An explicit `ATONAL` can be added
   later as a new `Mode` value if a UI needs to distinguish "analysed, found atonal" from
   "not analysed".
5. **Enharmonic spelling (C# vs Db) and richer modes (dorian, etc.)?** *Recommended: out
   of scope.* A chroma estimate yields a pitch class; spelling and extended modes are
   additive enum work for later and are not needed by `c0cda806`'s initial major/minor
   estimation.
6. **One origin per sample, or a list (a sample re-imported from two packs)?**
   *Recommended: one optional origin.* The import task records the pack a sample came from;
   the idempotent re-import contract means a second import of the same content should not
   create a conflicting second origin. A repeated `SampleOrigin` can be added additively if
   a real multi-origin need appears.
7. **The `encode`/`decode` converter lives on a `@Deprecated` class — move it or leave it?**
   *Recommended: leave it here for this task.* The static `encode`/`decode` methods are not
   themselves superseded (the non-deprecated `ProtobufWaveDetailsStore` delegates to them),
   so adding the new fields there is correct and low-risk. Relocating the converter into
   `ProtobufWaveDetailsStore` (or a non-deprecated home) and updating the delegation is a
   separate refactor that touches unrelated paths (`AudioLibraryMigration`, the batch
   reader) and should be its own task rather than riding on this additive migration.
8. **Does losing overrides/origin on a downgrade-and-resave matter (R6)?**
   *Recommended: accept it, and say so in `AUDIO_LIBRARY.md`.* Downgrades are rare, and
   preventing the loss would need either old releases to preserve unknown fields
   (impossible retroactively) or a store-level guard against an older writer, which is
   new infrastructure well beyond this task. If the owner considers user corrections too
   valuable to risk, that guard should be its own task, decided before this one lands.
9. **Three hand-written accessor families, or one generic two-slot holder (R7)?**
   *Not decided by this plan; flagged for the owner.* The §5 shape is explicit and mirrors
   `rank`, but repeats the same computed/override/resolve/predicate logic three times on
   `WaveDetails` and three times in the converter. A small generic immutable value type
   (holding a computed and an override `T`, with `resolved()` and `isUserSet()`) would put
   the precedence rule in one place, test it once, and shrink `WaveDetails` to one
   accessor per attribute — at the cost of a slightly less direct call site
   (`getKey().resolved()` rather than `getKey()`) and a generic type that must still keep
   analysis from writing the override (e.g. by exposing only `withComputed(...)` to the
   estimator). The implementer should settle this before writing §5, since it changes
   every accessor name the sibling tasks will call.

   *Settled at implementation: both.* The generic holder exists as the immutable record
   `OverridableValue<T>` (`resolved()`, `isUserSet()`, `isEmpty()`, `withComputed()`,
   `withOverride()`), so the precedence rule lives and is tested in one place, and
   `WaveDetails` stores one holder per attribute. `WaveDetails` still exposes every §5
   accessor name (`setComputedKey`, `getKeyOverride`, `getKey`, `isKeyUserSet`, ...) as a
   one-line delegate, plus `getKeyValue()`/`getTempoValue()`/`getInstrumentValue()`
   returning the holder, so the sibling tasks call the names this plan promised and the
   estimator still has no path to the override slot.
