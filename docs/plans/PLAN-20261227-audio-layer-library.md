---
status: proposed
created: 2026-12-27
closed:
tracker: []
---

# The audio library as a set of AudioLayerGroups

Nothing in this document is implemented. It is written for the owner to approve, change or
reject before any code or protobuf definition is touched.

**Revision of 27 December.** The first version recommended putting only Stage 1 in the coming
release. The owner rejected that. The plan is now built around his decision: **the stored
format the release writes is the aligned one.** Sections 0, D, E and F are rewritten for it; A,
B and C are corrected where the new scope or the code that has changed since changes them.

## 0. Summary

**The problem.** `AudioLayer` is the general type for a piece of media and how it was made. The
audio library, however, is a set of `WaveDetailData` records, so everything the library needs
to remember about a sound has been added to that message: tags, instrument, key, tempo,
origins. Those are facts about the layer, not about the wave binary. A saved group therefore
describes its members in one form (`AudioLayer`) and the library describes the same members in
another (`WaveDetailData`), and neither is complete.

**The decision.** An audio library is always a set of `AudioLayerGroup`s. A loose wave file is
wrapped automatically into a group of one `AudioLayer` that refers to the audio by content
identifier. `WaveDetailData` (and the Java `WaveDetails`) becomes only a container for a content
identifier and the data derived directly from that audio: sample facts, spectra, features,
embeddings. Tempo, key, instrument, tags, origins and duration are properties of `AudioLayer`,
in one form.

**Why it must be in the coming release.** The coming release already adds data that no released
version has stored: the instrument, key and tempo estimates, origins, their estimator versions,
and the render settings of generated patterns (A.1, A.2 "Released" columns). It also already
rewrites every user's stored library. Shipping those structures in the wrong place would rewrite
every library into a format known to be wrong, to be fixed in the next release. The owner will
not do that. The two clean choices are to move forward (this plan) or to withdraw the new
structures and ship the last release's format (the fallback, E.3). The owner strongly favours
moving forward, and so does this plan.

**What "aligned at release" means** is defined precisely in E.1. In short: everything the
released version *writes* is in the target form, and every library written by the last release
or by a development build opens in it with nothing lost. Java-side clean-up that does not change
stored data (for example `WaveDetails` property accessors that delegate to the layer) may follow.

**What it costs.** Most of Stages 1-4 and the stored-format half of Stage 6 move into the
release (E.2). The work is cut into eight framework pull requests and three in a dependent
application, with at most three running at once and no two editing the same file at the same
time (D). The honest estimate is six to eight working days of implementation before a trial on
copies of real libraries. That is longer than the days left before the planned release date;
the owner is asked to set a checkpoint (F, question Q1).

**What the owner is asked now.** Four questions must be answered before any code starts (Q1-Q4).
The others have defaults that work can proceed on (F).

Terms: *content identifier* is the MD5 of an audio file's bytes. A record that never had a file,
such as a drawing, has a generated identifier in the same field (B.6). *Wave record* is a stored
`WaveDetailData`. *Entry* is a stored `LibraryEntry` (B.2). *Released* means written by the
last release, which built on tag `0.78` of this repository. *Development build* means anything
built from this repository after that tag. `audio.proto` means
`studio/compose/src/main/proto/audio.proto`; `persistence/` means
`studio/compose/src/main/java/org/almostrealism/studio/persistence/`; `audio/` means
`engine/audio/src/main/java/org/almostrealism/audio/`. Line numbers refer to the tree this
revision was written against (they were rechecked where the code has changed since the first
version). Statements marked **[not verified]** were not checked. No test suite was run.

---

## A. Current state

### A.1 Fields of `WaveDetailData` (`audio.proto:30-108`)

Class (i) is derived from the audio alone, (ii) a property of the layer, (iii) state of one
library. "Released" was checked by comparing `audio.proto` at tag `0.78` with the present file
(`git diff 0.78 HEAD -- studio/compose/src/main/proto/audio.proto`).

| Field (number) | Line | Class | Released | Reason |
|---|---|---|---|---|
| `identifier` (18) | 31 | (i) | yes | MD5 of the bytes; the key everything else is found by |
| `sample_rate`, `channel_count`, `frame_count`, `data` (2-5) | 33-36 | (i) | yes | Read from the file |
| `silent` (17) | 37 | (i) | yes | Computed from the samples; set by the recorder (`persistence/WaveDetailsOutputLine.java:198`) to split recordings |
| `persistent` (19) | 38 | (iii) | yes | "Keep this entry although no file backs it": a retention rule of one library |
| `freq_*` (6-10) | 40-44 | (i) | yes | Computed from the samples |
| `freq_layout_version` (23) | 70 | (i) | yes | Describes how `freq_data` is laid out |
| `feature_*` (12-16), `feature_sets` (21) | 46-50, 60 | (i) | yes | Tensors computed from the samples, keyed by feature model |
| `similarities` (11) | 52 | (i), as a cache | yes | Scores derived from the audio of two entries under a rule version; recomputable |
| `similarity_version` (31) | 105 | (i), as a cache | no | Goes with `similarities` |
| `rank` (20) | 57 | (iii) | yes | A person's sort position in one library's tree |
| `tag_sets` (22) | 64 | (ii) | yes | A description of the sound |
| `instrument` (24) | 74 | (ii) | no | Same |
| `key` (25) | 77 | (ii) | no | Same |
| `tempo` (26) | 80 | (ii) | no | Same |
| `origins` (27) | 84 | (ii) | no | Where this item came from; must travel with the asset |
| `key_estimator_version` (28), `tempo_estimator_version` (29) | 90, 93 | (ii) | no | Provenance of the computed key and tempo; belongs inside the estimate it describes |
| `history` (30) | 99 | (iii) | no | Bookkeeping that stops a late analysis job overwriting a replaced record |

The owner's definition ("data derived directly from its contents") settles the first version's
open question on `similarities`: they stay with the wave record as a cache.

### A.2 The messages around it

| Message | Lines | Released | Finding |
|---|---|---|---|
| `AudioLibraryData` | 9-17 | yes | The old batch-file format. `info` maps identifier to `WaveDetailData`; `layer_groups` is a separate peer list. Still written by `AudioLibraryPersistence.saveLibrary` (`persistence/AudioLibraryPersistence.java:259-275`) when a caller has no store (`persistence/LibraryDestination.java:265-271`) |
| `WaveRecording` | 19-28 | yes | A recording as an ordered list of `WaveDetailData`. `AudioLayerGroupPersistence.fromLegacy` (`persistence/AudioLayerGroupPersistence.java:215-228`) converts it in memory |
| `InstrumentEstimate`, `InstrumentClassification` | 112-141 | no | `computed`, plus a correction that is `user` or `none`. No correction revision; the classifier is named inside `computed` |
| `KeyEstimate`, `MusicalKey`, `ScaleReference` | 143-196 | no | `computed`, correction `user` or `none`, `correction_revision`. The estimator version is outside, on the wave record |
| `TempoEstimate`, `TempoValue`, `NoValue` | 198-222 | no | `computed`, `user`, `correction_revision`. "None" is inside the value rather than the slot. The estimator version is again outside |
| `PitchSystem` | 409-414 | moved | Was nested in `KeyPositionData` in the release, now top level; same values, so the wire form is unchanged |
| `SampleOrigin` | 226-233 | no | Correct in itself; attached to the wrong message |
| `TagSet` | 236-240 | yes | Correct in itself; attached to the wrong message |
| `FeatureSet` | 243-254 | yes | Class (i) throughout, `similarities` (7) and `similarity_version` (8) included |
| `PendingOrigins`, `PendingOrigin` | 258-266 | no | Exist only because an origin can be known before a wave record exists. Unnecessary once the entry is created on import (B.6) |
| `PrototypeIndex` | 268-283 | yes | Derived from the whole library; keyed by content identifier. Unaffected |
| `AudioLayerGroup` | 309-319 | yes | `key` is both the identity and the name people see (A.3) |
| `AudioLayer` | 325-387 | 1-10 yes; `pattern` (11) no | Has `captured_pitch` (10), `device_type` (6), `au_state` (7) and `created_at_millis` (8) as properties, but no tempo, key, instrument, tags, origins or duration. Field 12 is the next free number |
| `TransformInfo` | 436-474 | 1-2 yes; 3-5, `GENERATE`, `RENDER` no | How a layer was made. Correct |
| `RenderSettings` | 480-497 | no | `bpm` (3), `measures` (4) and `duration_seconds` (5) are properties of the rendered layer and redundant once it has tempo and duration. `channels` (1) and `channel_name` (2): see A.3 |

A generated pattern's audio has a tempo in `RenderSettings.bpm`. If the same file is in the
library it has a second, estimated tempo in `WaveDetailData.tempo`. No rule relates the two.

**Inline audio in a layer.** `AudioLayer.content` may hold a whole `WaveDetailData` (`audio`, 2).
Two writers exist. The capture path of a dependent application writes one holding only the
identifier and sample facts **[checked in that application, not here]**, and `fromLegacy` copies a
`WaveRecording`'s records, which come from old batch files and may hold fields 19, 20 and 22.

### A.3 The unclear fields, with options

| Item | Evidence | Options |
|---|---|---|
| `persistent` | Read by `audio/AudioLibrary.java:1284-1294` and `audio/LibraryRecords.java:375-404` to decide what clean-up keeps | (a) library-only state beside the group **(default)**; (b) a layer property; (c) derive it |
| `rank` | A person's value, preserved over analysis (`audio/data/WaveDetails.java:1402`); means nothing in another library. Set per file, so a member of a saved group can have one | (a) library-only state beside the group, per content identifier **(default, B.2)**; (b) a field of `AudioLayerGroup` |
| `history`, `correction_revision` | Used only to compare a job's copy with the stored record (`audio/data/WaveDetails.java:1395-1408`) | (a) `history` in library-only state per content identifier, revisions in the estimates **(default)**; (b) memory only |
| `RenderSettings.channels`, `channel_name` | Indices and names of channels in one arrangement | (a) keep as a note of how the render was made **(default)**; (b) remove |
| `AudioLayerGroup.key` as a name | A group made for a loose file uses the file name as its key and as its layer id (`persistence/AudioLayerGroupLibrary.java:319-326`), so renaming the file changes its identity | (a) add an optional `name` **(default)**; (b) keep one field |

### A.4 Java types in this repository that read or write these messages

**Conversion and storage** (`persistence/`)

| Type | Role |
|---|---|
| `ProtobufWaveDetailsStore` | The live library store: one `WaveDetailData` per identifier, the nearest-neighbour index over embeddings, and, since the first version of this plan, the only `WaveDetails` codec: `encode` 899-951, `decode` 1004-1071, helpers for features, tags, each estimate and origins 953-1308. Also the pending origins side file (667-830) |
| `AudioLibraryPersistence` | The old batch-file library (`saveLibrary` 221-285, loading 352-), single-record files (`saveWaveDetails` 145-196) and recordings. Deprecated. Every write goes through the one codec, so P8 covers them all |
| `ProtobufLayerGroupStore` | A second store, of `AudioLayerGroup`, keyed by group key |
| `AudioLayerGroupLibrary`, `AudioLayerGroupPersistence` | Saving, finding, placing and filtering groups; find-by-identifier over a list of groups |
| `PatternLayers`, `NoteAudioGroupBuilder`, `AudioLayerPitch` | Pattern and rendering layers; groups as note sources; captured pitch |
| `LegacyLibraryMigrator`, `AudioLibraryMigration`, `LibraryDestination` | Migration from the old batch files into the wave store. The migrator decodes each record into `WaveDetails` and stores it again (`persistence/LegacyLibraryMigrator.java:166-185`), so it carries every property the codec writes |
| `AudioLibraryDataWriter`, `WaveDetailsOutputLine`, `GeneratedSourceLibrary` | Recording output; synthesizer models |

**Everything that takes or returns `WaveDetails`**

| Where | Types |
|---|---|
| `audio/` | `AudioLibrary`, `LibraryRecords`, `RecordWrites`, `LibraryRecordChanges`, `LibraryOrigins`, `RecordOwnership`, `CompleteIdentifierSet`, `DetailsCache`, `WaveFeatureCleanup`, `SamplePackArchive`, `AnalysisKind`, `LibraryFiles` |
| `audio/data/` | `WaveDetails`, `WaveDetailsStore`, `WaveDetailsFactory`, `WaveDetailsNode`, `WaveDetailsJob`, `WaveTagProvider`; the value types `Tempo`, `EstimatedValue`, `OverridableValue`, `ValueOption`, `SampleOrigins` are independent of the record and can be reused |
| `audio/similarity/` | `SimilaritySearch`, `AudioSimilarityGraph`, `IncrementalSimilarityComputation`, `SimilarityLayout`, `PrototypeIndexData`, `ApproximateSimilarityIndex` |
| `studio/compose` | `PrototypeDiscovery`, `AudioScene`, `AudioSceneLoader`, `AudioSceneOptimizer`, `HealthComputationAdapter`, `StableDurationHealthComputation`, `AudioSharedMemory` |
| `studio/spatial` | `SpatialWaveDetails`, `EditableSpatialWaveDetails`, `SampleBrush`, `SoundDataTimeseries`, `GenomicTimeseries`, `ArrangementGenerationProcess` |

Most of the last three rows use `WaveDetails` for its tensors and would not change. About 17 main
and 33 test files here call a property accessor of `WaveDetails` (rank, retention, tags,
instrument, key, tempo, origins) **[approximate: a name-based search, not a type-checked one]**.

### A.5 Where "the library is a set of WaveDetails" is assumed

| Area | Place | Assumption |
|---|---|---|
| Listing | `audio/AudioLibrary.java:407` `allDetails()` | The entries are the wave records |
| Lookup | `AudioLibrary.java:474` `get`, `505` `find` | Identifier to wave record |
| Writes | `AudioLibrary.java:333, 346` `update`/`updateIf`; `627` `include` | Any change, even a sort rank, rewrites the whole record, tensors included |
| Saving | `persistence/ProtobufWaveDetailsStore.java:219-236` | The same, and every write also clears the "validated as complete" marker |
| Completeness | `audio/data/WaveDetailsFactory.java:617-633` | One record says whether tags, key, tempo and features are all done |
| Analysis | `WaveDetailsFactory.java:479-491` | Estimators write into the wave record |
| Merging a late job | `audio/data/WaveDetails.java:1395-1408` (`copyUserFieldsFrom`) | A person's fields are copied by hand from the stored record; each new property must be added here or is lost |
| Similarity | `AudioLibrary.java:442, 459, 1022, 1091, 1243`; `audio/similarity/SimilaritySearch.java:79-159` | Graph nodes are wave records. Correct for sound similarity |
| Clean-up | `AudioLibrary.java:1336`; `LibraryRecords.java:375-390` | An entry exists because a file or `persistent` keeps it |
| Origins | `audio/LibraryOrigins.java`; `AudioLibrary.java:956`; `ProtobufWaveDetailsStore.java:667-830` | An origin needs a wave record, so early ones wait in a side file |
| Groups | `persistence/AudioLayerGroupLibrary.java:182, 419, 498-522, 947-953` | Groups are few: `groupsIn` (498) reads every stored group for each directory. The claimed paths (182) and captured pitches (419) are cached, but worked out again from every stored group after each save and each change of the file index |
| Loose files | `AudioLayerGroupLibrary.java:319-342` | A group made for a file is recognised by *not* being stored |
| Prototypes | `studio/discovery/PrototypeDiscovery.java:166-182, 303-311, 408-457` | Scans wave records |

### A.6 A module boundary the design must respect

`AudioLibrary` is in `engine/audio`, which depends only on the utilities module. The protobuf
definitions are in `studio/compose`, which depends on `engine/audio`. `AudioLibrary` therefore
cannot use the generated `Audio.AudioLayerGroup`. Today `WaveDetails` and the `WaveDetailsStore`
interface bridge this, and entries need an equivalent (B.7). Moving `audio.proto` to a lower
module is not proposed.

---

## B. Target state

### B.1 Shape

```
AudioLibrary  =  set of LibraryEntry
                   ├── AudioLayerGroup      the portable asset
                   │     └── AudioLayer(s)   content + how it was made + properties
                   └── state of this library only: retention; rank and history per audio

WaveDetailData store  =  cache keyed by content identifier
                         (sample facts, spectra, features, embeddings, similarity)
```

An entry refers to audio only by content identifier. Losing the wave cache costs computing time,
with one exception: a record with no file (a drawing or a generated source) is the only copy of its
data, so the wave store must not be treated as disposable for those. Losing an entry loses a
person's work. The two therefore have separate stores and separate
durability rules. Embedding the tensors in the group was considered and rejected: each correction
would rewrite the tensors, and a group passed between machines would carry a cache.

### B.2 Definitions

Text for review. Everything below is in the release (E.1). Field numbers are proposals.

```proto
// How long something lasts. Seconds and measures are independent statements: either may be
// absent, when it is unknown or does not apply, and one is never filled in from the other
// when stored. Converting between them needs a tempo and a number of beats per measure.
message Duration {
  optional double seconds = 1;
  optional double measures = 2;
}

// Duration in the same form as tempo (decided by the owner). Each slot holds a whole
// Duration; a reader resolves seconds and measures separately (B.4).
message DurationEstimate {
  optional Duration computed = 1;          // measured from the audio
  optional Duration user = 2;              // a person's correction
  int32 correction_revision = 3;
  string estimator_version = 4;
  optional Duration stated = 5;            // known to the process that made the layer
}

message TempoEstimate {
  // 1-3 unchanged
  string estimator_version = 4;            // replaces WaveDetailData.tempo_estimator_version
  optional TempoValue stated = 5;
}

message KeyEstimate {
  // 1-4 unchanged
  string estimator_version = 5;            // replaces WaveDetailData.key_estimator_version
  optional MusicalKey stated = 6;
}

message InstrumentEstimate {
  // 1-3 unchanged; computed.classifier_identifier remains the version
  int32 correction_revision = 4;
  optional InstrumentClassification stated = 5;
}

message AudioLayer {
  // 1-11 unchanged
  optional TempoEstimate tempo = 12;
  optional DurationEstimate duration = 13;
  optional KeyEstimate key = 14;
  optional InstrumentEstimate instrument = 15;
  repeated TagSet tag_sets = 16;
  repeated SampleOrigin origins = 17;
}

message AudioLayerGroup {
  // 1-4 unchanged
  optional string name = 5;                // for display; `key` is identity only (Q6)
}

message RenderSettings {
  repeated int32 channels = 1;
  optional string channel_name = 2;
  reserved 3, 4, 5;                        // bpm, measures, duration_seconds
}

message WaveDetailData {
  // identifier, sample facts, silent, spectra, features, similarities: unchanged
  reserved 19, 20, 22, 24, 25, 26, 27, 28, 29, 30;
}

// One entry of one library: a portable group, and what only this library knows about it.
// Only `group` is ever exported.
message LibraryEntry {
  AudioLayerGroup group = 1;
  bool retained = 2;                       // kept although no file backs it
  repeated LibraryAudioState audio = 3;    // one per content identifier the group refers to
}

// What one library knows about one piece of audio that is not a property of the sound.
message LibraryAudioState {
  string content_identifier = 1;
  optional double rank = 2;
  int64 history = 3;
}
```

`LibraryAudioState` is keyed by content identifier, not by layer, so a sample that a saved group
holds keeps its own rank (answering a review point on the first version), and deleting the group
can give the plain entry it then needs the same rank (B.7 rule 4).

**Legacy definitions.** The removed fields stay readable through a second file,
`studio/compose/src/main/proto/audio_legacy.proto`, read only by the legacy reader (C.6). It
declares messages that parse the same bytes as the stored ones but name only the old fields:

```proto
message LegacyWaveRecord {                 // the bytes of a stored WaveDetailData
  string identifier = 18;
  bool persistent = 19;
  optional double rank = 20;
  repeated TagSet tag_sets = 22;
  optional InstrumentEstimate instrument = 24;
  optional KeyEstimate key = 25;
  optional TempoEstimate tempo = 26;
  repeated SampleOrigin origins = 27;
  string key_estimator_version = 28;
  string tempo_estimator_version = 29;
  int64 history = 30;
}

message PendingOrigins { ... }             // moved here unchanged, with PendingOrigin

// Just enough of a stored group to reach each layer's RenderSettings 3-5 and the old fields of
// its inline audio.
message LegacyRenderedGroup   { repeated LegacyRenderedLayer layers = 4; }
message LegacyRenderedLayer   { string layer_id = 1; LegacyWaveRecord audio = 2;
                                LegacyTransform transform = 4; }
message LegacyTransform       { LegacyRenderSettings render = 5; }
message LegacyRenderSettings  { optional double bpm = 3; optional double measures = 4;
                                optional double duration_seconds = 5; }
```

Protobuf ignores fields a message does not declare, so these parse every stored form. Nothing
writes them. The fixed field list (G.3) keeps them out of `audio.proto`.

### B.3 What remains on `WaveDetailData`

`identifier`, sample rate, channel count, frame count, `data`, `silent`, `freq_*`,
`freq_layout_version`, `feature_*`, `feature_sets`, `similarities` and `similarity_version`.
Numbers 19, 20, 22 and 24-30 are reserved. `persistent` (19), `rank` (20) and `tag_sets` (22)
were released; the others were written only by development builds. Both are read by the legacy
reader and by nothing else.

### B.4 One form for every layer property

| Property | Type on the layer | Slots |
|---|---|---|
| Tempo | `TempoEstimate` | computed, user, stated |
| Key | `KeyEstimate` | computed, user (or none), stated |
| Instrument | `InstrumentEstimate` | computed, user (or none), stated |
| Duration | `DurationEstimate` | computed, user, stated |
| Tags | repeated `TagSet` | per tagging model and vocabulary |
| Origins | repeated `SampleOrigin` | recorded as provided |
| Captured pitch | `KeyPositionData` (exists) | stated only; unchanged |

A reader takes `user`, then `stated`, then `computed`. Analysis writes only `computed`.

`stated` is new. A render at 97.5 BPM *knows* its tempo: that is neither an estimate nor a
person's correction. Storing it in `computed` with no estimator version would not work, because
that is exactly the state left when a correction is removed
(`audio/data/EstimatedValue.java:128-138`) and it means "estimate this again"
(`WaveDetailsFactory.java:516-519`). The alternatives are in Q2.

**Duration is resolved per component.** For duration the rule above is applied to `seconds` and
`measures` separately: a person who states that a loop is 4 measures keeps the measured seconds.
In Java this is one `EstimatedValue<Double>` for each component, sharing a correction revision.
The first version also called `EstimatedValue<T>` the generic form of duration; that was wrong for
a whole `Duration`, since a correction holding only measures would hide the computed seconds. The
stored form is the same whichever rule is chosen, so the rule can change later without moving
data (Q9). A test covers a measures-only correction over computed seconds (C.7).

### B.5 Duration

**Absence.** Both fields are `optional`. Unset means unknown or not applicable. A one-shot has no
measures and its tempo is `none`, which already says why. Zero is a real value.

**The two values may disagree, and that is not an error.** A 4-measure pattern at 120 BPM is
8 seconds long, but its rendered audio may last 8.6 seconds because of a reverb tail. Both are
true, so neither is stored as a conversion of the other. A process that knows only the measures
writes only the measures; the seconds are measured from the rendered audio.

**Conversion.** `AudioScene.getMeasureDuration()` is the tempo applied to a number of beats
(`studio/compose/.../studio/AudioScene.java:843`), so tempo alone is not enough:

```
seconds = measures * beatsPerMeasure * 60 / bpm
```

Java type, beside `Tempo` in `audio/data/` (the name `Duration` collides with
`java.time.Duration` for importers; `MediaDuration` is the alternative):

```java
public record Duration(Double seconds, Double measures) {
    OptionalDouble toSeconds(Tempo tempo, double beatsPerMeasure);   // stated seconds, else converted
    OptionalDouble toMeasures(Tempo tempo, double beatsPerMeasure);  // stated measures, else converted
}
```

Either returns empty when the value is absent and no tempo is known. Nothing on a layer records
beats per measure; the caller passes it (Q10).

| Place | Change |
|---|---|
| `AudioLayer.duration` | New: the one stored location for a layer's length |
| `RenderSettings.bpm`, `measures`, `duration_seconds` | Removed. The rendering layer has `tempo.stated`, `duration.stated.measures` and `duration.computed.seconds` (measured from the rendered file) |
| `PatternLayers.rendering` (`persistence/PatternLayers.java:178-189`) | Takes a tempo and a duration beside the settings |
| Plain library entries | `duration.computed.seconds` from frame count and sample rate, written with the entry, so lists and sorting need no wave record |
| `PatternLayerManager.getDuration`, `AudioSceneContext.timeForDuration` | May adopt the Java type later; not required |
| `WaveData.getDuration`, MIDI ticks, note positions | Not changed: positions and sample facts, not a layer's length |

### B.6 A loose sample, wrapped

```
LibraryEntry {
  group {
    key: "<content identifier>"
    layers { layer_id: "audio"  audio_ref: "<content identifier>"
             tempo {...} key {...} instrument {...} tag_sets {...} origins {...} duration {...} }
  }
  audio { content_identifier: "<content identifier>"  rank: 3.5 }
}
```

- The key is the content identifier, so renaming or moving the file changes nothing.
- No file name and no path is stored. The name shown is the name of the file found.
- `layer_id` is fixed. It must not be the file name, because `AudioLayerPitch` still falls back
  to reading a pitch from that text (`persistence/AudioLayerPitch.java:95-108`).
- It is a stored entry, not a stand-in. An entry is *plain* when its key equals the content
  identifier of its only layer. Listings of saved groups leave plain entries out, and plain
  entries do not claim files. `isSynthetic` and `syntheticGroup` remain as Java names for "plain"
  until the clean-up after the release.
- It is created when the content identifier is first known, before any analysis. An origin is
  written straight to it, so `PendingOrigins` is no longer written.
- A record that *never had a file* and is not kept gets no stored entry. A dependent application
  includes one, under a new random identifier, each time a drawing is used as a source, and with Q7
  each would otherwise leave a hidden entry forever. The rule, used by migration and afterwards, is
  that a record is left without an entry only when all of these hold:
  - its identifier is a generated one: a UUID with dashes (`KeyUtils.generateKey`). A file's
    identifier is always an MD5 of 32 hexadecimal digits
    (`FileWaveDataProvider.computeIdentifier`). Any other form gets an entry;
  - `persistent` is unset;
  - it has no rank, no person's correction and no origin. If one is set later, its entry is
    created then. Computed tags, key and tempo do not count: analysis adds them to drawings too.

  A missing file is never the test. A sample whose file was deleted or is on a disconnected drive
  has an MD5 and always gets an entry. The properties computed for a record without an entry are
  held in memory while the library is open, and completeness (C.5) reads them there; otherwise the
  record would look incomplete each time it is asked for and be analysed again.

**Inline audio.** `AudioLayer.audio` stays permitted: it is a released field, and a
`WaveDetailData` is now exactly "an identifier and data derived from the audio". The legacy
reader reads fields 19, 20, 22 and 24-30 from inline records too (`LegacyRenderedLayer.audio`), and
moves them onto the layer when a group is migrated. A test covers a group with inline audio holding
a rank and tags (C.7).

### B.7 Identity, find-by-identifier, and a sample in several groups

There are two identifiers: the *group key* names an entry, and the *content identifier* names
audio. Every reference to audio uses the second, and every reader finds audio by it.

The entry store keeps an in-memory index from content identifier to the entries and layers that
refer to it, built when the store opens. `find(contentIdentifier)` and a group's placement in a
tree use that index instead of scanning all groups.

**Filters by name.** `AudioLayerGroupLibrary.filterValue` (466-474) matches a name filter against
the group key. That works for a loose file only because `syntheticGroup` uses the file name as key.
For a plain entry it must use the name of the file found, or a name filter would be matched against
an MD5. `AudioLayerGroupFilterTest` gains this case (P7b).

**A sample in several groups** (default for Q3):

1. A sample that some saved group holds has its properties on those groups' layers. A plain entry
   exists only for audio that no saved group holds.
2. A computed value is written to every layer that refers to the content identifier.
3. A correction made on the sample updates every layer that refers to it, as one operation under
   the lock for that identifier.
4. Deleting a saved group creates plain entries, with their properties and `LibraryAudioState`,
   for members that would otherwise have none. No correction or rank is lost.
5. Saving a group from loose samples moves their plain entries' properties and state into it and
   removes the plain entries, in one write.

**Java types.** `engine/audio` gains plain types with no protobuf dependency: `LayerProperties`
(the B.4 family), `LibraryLayer`, `LibraryEntry` and a `LibraryEntryStore` interface.
`studio/compose` implements the interface with a protobuf store, as `WaveDetailsStore` is today.

**`WaveDetails` during the release.** A `WaveDetails` handed out by `AudioLibrary` carries a
reference to the `LayerProperties` of its content identifier, and its property accessors
(`getTempo`, `setRank`, `getTags`, ...) read and write that object. `AudioLibrary.update` writes
the properties to the entry store and the remaining fields to the wave store, each only when
changed. This is what lets the stored format be final while callers change later (E.1).

### B.8 What the entry store must do that the group store does not

| Need | Today |
|---|---|
| A correction is durable promptly | `ProtobufDiskStore` buffers writes until a batch is full or `flush` is called (`engine/ml/.../persist/index/ProtobufDiskStore.java:365-392, 711`) |
| An unreadable index must not look like an empty library | `loadIndexFromDisk` logs "starting fresh" and returns nothing (1133-1145); the next save then replaces the index. The entry store must refuse to write and rebuild the index from the batch files, whose records hold their own keys |
| Many small updates must not grow the files without limit | Batches are append-only, and compaction is documented as not yet implemented (`engine/ml/.../persist/index/DiskStore.java:61`) |
| Reads by content identifier | None; `allGroups()` scans (`persistence/ProtobufLayerGroupStore.java:125-129`) |

The new behaviours are switched on per store, so the wave cache and the other stores built on
`ProtobufDiskStore` keep their present behaviour.

---

## C. Compatibility and migration

### C.1 What exists on users' disks

| Data | Written by | Contains |
|---|---|---|
| Wave store | Last release | Fields 1-23: includes `persistent`, `rank` and `tag_sets` |
| Wave store | Development builds | The same plus 24-31 |
| Group store (`groups/` inside the wave store directory, in the application that uses it) | Last release and development builds | Saved `AudioLayerGroup`s; members by `audio_ref` or inline `audio` |
| Old batch files | Earlier releases | `AudioLibraryData`; read by `LegacyLibraryMigrator` |
| `pending.origins` | Development builds | Origins with no wave record yet |
| Groups holding `RenderSettings` 3-5 | Development builds | Pattern renderings, in a file of the dependent application |
| Single-record files (`AudioLibraryPersistence.saveWaveDetails`) | Last release and development builds | One wave record beside a rendered file, read back only for display (`GenomicTimeseries.updateSeries`). Made by analysis, so they hold nothing a person entered. **Not migrated**; from P8 new ones hold only the B.3 fields |

### C.2 What changes, and what must be moved

| Change | On the wire | Data to move |
|---|---|---|
| New fields on `AudioLayer`, `AudioLayerGroup`, the estimates; the new messages | Additive | None |
| `RenderSettings` 3-5 reserved | Old values become unknown fields | Development-build renderings: to the layer's tempo and duration |
| `WaveDetailData` 19, 20, 22, 24-30 reserved | Old values become unknown fields; the released version never writes them | **Yes**: retention, rank, tags (released) and instrument, key, tempo, origins, versions, history (development builds) |
| Library listed from entries | No wire change | **Yes**: every wave record needs an entry |
| `PendingOrigins` no longer written | Side file left in place | Development builds: into entries |

### C.3 How migration works

1. **Copy, never convert in place.** Entries go into a new directory. The wave store, the old
   group store, the batch files and `pending.origins` are not modified or deleted. The new
   directory also protects a downgrade: an older release that found thousands of one-layer
   groups in the old group store would list every one.
2. **Saved groups first.** Each becomes an entry. Everything on its layers is kept, inline audio
   included; the properties of each member are added from its wave record through the legacy
   reader, and its rank and history go to `LibraryAudioState`. The old fields must be removed from
   the copy explicitly: before P8 they are ordinary fields, and after P8 protobuf keeps them as
   unknown fields and writes them back, so copying a parsed group would store `RenderSettings` 3-5
   and inline 19, 20, 22 and 24-30 again.
3. **Then every other wave record** becomes a plain entry, except one that never had a file and is
   not kept, by the rule in B.6. `persistent` becomes `retained`.
4. **Then old batch files.** `LegacyLibraryMigrator` today puts each batch record into the wave
   store through the codec (`LegacyLibraryMigrator.java:166-185`). Once the codec no longer
   writes properties that would drop them, so the batch migration is folded in: the record's
   class (i) fields go to the wave store and its properties to an entry, through the same
   legacy reader. `LegacyLibraryMigrator.Result` also lets an application offer to delete the
   batch files once no record failed to decode (`isPresent`, `remove`). That offer must wait for
   the completion marker (step 9): until then the files can be the only copy of a property.
   Two checks that skip a record already in the wave store (`LegacyLibraryMigrator.java:181`,
   `AudioLibraryMigration.java`) must not also skip its entry.
5. **Then `pending.origins`** is folded in, creating plain entries where needed.
6. **On first use as well as in the background.** Asking for a sample that has no entry migrates
   that one immediately, by the same rule (B.6), so the library is usable from the start and a
   property accessor never reads empty for a sample whose properties are still in a wave record
   (this answers the review point about reads before migration has run).
7. **An entry that exists is never overwritten.** An edit made during migration wins, and running
   it twice changes nothing.
8. **A wave record is not rewritten before its entry is durable.** A rewrite by the released
   version drops fields 19, 20, 22 and 24-30, so the entry must be flushed first. Until the
   completion marker exists, a record whose entry is not yet durable is not rewritten at all.
   A record that B.6 leaves without an entry is exempt: it has no rank, correction or origin, so
   its old property fields hold only computed values, and analysis may rewrite it and drop them.
   Without this exemption a drawing's analysis could never be saved.
9. **Completion** is a marker written atomically, last, after a flush, and only when no record
   failed. Unreadable records are counted and reported, and block the marker, as
   `LegacyLibraryMigrator` does today with its failure count (`LegacyLibraryMigrator.java:153-192`).

`LegacyLibraryMigrator` already has the needed behaviour (background, back-pressure, skipping
existing identifiers at 181) and is the base rather than a third migrator.

### C.4 Interruption and failure

| Event | State left | Next start |
|---|---|---|
| Quit or crash mid-way | Old stores intact, some entries present, no marker | Continues; existing entries are skipped |
| Crash during a write | A batch file without an index entry | The entry is missing and is made again from the untouched old record |
| Disk full or directory not writable | Old stores intact, no marker | The library runs with properties read from the old records through the legacy reader, refuses corrections, and says so; tries again |
| One unreadable wave record | Everything else migrated, no marker, count reported | Tried again; the file is kept |
| Entry index unreadable | Writes refused | Rebuilt from batch files (B.8) |
| Downgrade | The old stores as they were, except wave records the new version has rewritten since (re-analysis), which lack fields 19, 20 and 22 | The older release works; it does not see corrections or groups made since migration, and loses rank, tags and retention of rewritten records in its own view. Nothing is lost in the new version |

The last row is the cost of the owner's rule that the released version does not write the old
fields. It applies only to a person who goes back to the previous release.

### C.5 Similarity scores and indexes

Content identifiers do not change, so nothing derived from sound becomes invalid: the
nearest-neighbour index, its model marker, the stored pairwise scores and their rule version, and
the prototype index all stay with the wave store. Completeness changes: tags, key and tempo are
checked on the entry, and spectra and features on the wave record. The "validated" marker covers
the wave record only, and a sort rank no longer clears it.

Today the marker also records the tag, key and tempo versions the library was validated under, and
that is what lets a relaunch with nothing changed skip reading every record
(`engine/audio/docs/KEY_TEMPO_ESTIMATION.md`). Once it covers only the wave record, P7a must decide
the other three from the entries, which are small, or from a marker kept with the entry store,
without opening wave records. Otherwise either
every start reads the whole wave store, or a changed estimator version goes unnoticed. A test covers
both: a relaunch with nothing changed, and one with only the key estimator's version changed (C.7).

The same versions also answer `AudioLibrary.staleAnalysisKinds()` and `isReanalysisNeeded()`
(`AudioLibrary.java:917-935`), which read them through `WaveDetailsStore.getValidatedAnalysisVersions()`.
A dependent application asks both when it opens a library, to say whether the next pass analyses
everything again or only finds key and tempo. P7a must keep their answers the same wherever the
versions are kept: a narrowed marker that returned no tag, key or tempo version would make each of
those kinds that is configured look stale at every start.

### C.6 Where legacy reading lives, and for how long

In one read-only class in `persistence/`, which turns the `audio_legacy.proto` messages (B.2) into
layer properties and library state. No other class reads fields 19, 20, 22 or 24-30, or
`RenderSettings` 3-5. It is kept until the owner retires it: people skip releases, and removal
would lose their corrections (Q8).

### C.7 Testing

All assets are built in the test, in temporary directories. No library from a real user is needed.
`support/PreviousReleaseStore` in the persistence tests is the precedent for producing data in an
earlier form.

| Case | Checked |
|---|---|
| A store as the last release wrote it (fields 1-23), one as development builds wrote it (24-31), and old batch files | Every value arrives on the layer or in `LibraryAudioState`; tensors byte-identical |
| Corrections: a value, "none", and one removed | Precedence and revision unchanged; a removed one is estimated again |
| A sample in two saved groups, one in none; a ranked member of a saved group | B.7; the member's rank survives deleting the group |
| A saved group with inline audio holding rank and tags | Moved to the layer and `LibraryAudioState` |
| A development-build rendering with `RenderSettings` 3-5 | Moved to `tempo.stated`, `duration.stated.measures` and `duration.computed.seconds`; the seconds have no estimator version, because development builds converted them from the measures, so a measurement replaces them |
| Duration: a measures-only correction over computed seconds | Seconds remain the computed value |
| Stop after each step of C.3, then continue | The same result as an uninterrupted run |
| Edit during migration | The edit survives |
| Unreadable record, unreadable index, unwritable directory | C.4 |
| Second run | No writes |
| Old stores compared before and after | Unchanged, except records rewritten after their entry was durable and records B.6 leaves without an entry |
| What the released version writes | Encoded wave records contain none of 19, 20, 22, 24-30; renderings none of `RenderSettings` 3-5. Checked on the bytes of a migrated group too, unknown fields included |
| Field coverage by descriptor | Every field of the legacy messages is handled by the legacy reader |
| A record that never had a file (generated identifier): kept, not kept, and not kept but ranked | An entry for the first and third only; the frequency data of all three is untouched. The second is analysed once while the library is open, and its wave record may be rewritten before the completion marker exists (C.3 step 8) |
| A tagged and ranked record whose file is missing | An entry with its tags and rank |
| A name filter over loose files | Selects the same files before and after |
| The offer to delete old batch files | Withheld until the completion marker exists |
| A relaunch with nothing changed, and one where only the key estimator's version changed | The first reads no wave record to decide completeness, and `staleAnalysisKinds()` is empty; the second estimates only the key, and `staleAnalysisKinds()` names only the key (C.5) |
| Many thousands of small entries | Opening, listing and a single correction stay within a stated bound |

---

## D. The work: pieces, order and size

### D.1 Pieces

Each piece is one pull request that leaves this repository, and a dependent application built on
it, green. "Owns" lists the files no other piece edits while it is open. Sizes are working days
for one agent including tests, and are estimates. **Risk** marks pieces that can lose a person's
data if wrong.

| # | Piece | Needs | Owns | Size | Risk |
|---|---|---|---|---|---|
| **P1** | **Stored format, additive.** Everything in B.2 that adds: `Duration`, `DurationEstimate`, `stated`, `estimator_version`, instrument `correction_revision`, `AudioLayer` 12-17, `AudioLayerGroup.name`, `LibraryEntry`, `LibraryAudioState`; `audio_legacy.proto` with the legacy messages (`PendingOrigins` stays in `audio.proto` until P8). Descriptor tests G.1 and G.3 (G.3 lists the target fields plus the ones P8 removes, marked as leaving) | Q2, Q4 answered | `audio.proto`, `audio_legacy.proto`, the new descriptor tests | 0.5-1 | No |
| **P2** | **Java value types.** `Duration`; `stated` in `EstimatedValue`/`OverridableValue`; `LayerProperties`, `LibraryLayer`, `LibraryEntry`, `LibraryAudioState`, `LibraryEntryStore` (interface) in `engine/audio` | Q2, Q4 | `audio/data/EstimatedValue.java`, `OverridableValue.java`, new files in `audio/data/` and a new `audio/library/` package | 1 | No |
| **P3** | **Codec and legacy reader.** `LayerPropertiesCodec` (protobuf to `LayerProperties` and back), with the estimate, tag and origin helpers moved out of `ProtobufWaveDetailsStore` (which then calls them); `LegacyLibraryReader` (C.6) | P1, P2 | `ProtobufWaveDetailsStore.java` (helpers only), new codec and reader classes | 1 | Low |
| **P4** | **Entry store.** `ProtobufLibraryEntryStore`: content index, prompt durability, refusal and rebuild on a bad index, compaction; each switched on per store in `ProtobufDiskStore` | P1, P2 | `engine/ml/.../persist/index/ProtobufDiskStore.java`, `DiskStore.java`, new store class | 1.5-2 | **Yes**: every correction is held here |
| **P5** | **Pattern renderings.** `PatternLayers.rendering` takes a tempo and a duration and writes them to the layer; reading a rendering falls back to `LegacyRenderSettings` when the layer has none. The present signature of `rendering` stays beside the new one until P8, because the dependent application calls it until its own change merges | P1 | `PatternLayers.java` and its test | 0.5 | Low |
| **P6** | **Migration.** `LibraryEntryMigration` built on `LegacyLibraryMigrator`: C.3 steps 1-5, 7 and 9, the marker, failure counting; the batch-file path folded in. Not yet called by `AudioLibrary`. The present constructor, `hasLegacyData`, `migrateAsync` and `Result` of `LegacyLibraryMigrator` keep working until the application's switch, which replaces its use of them | P3, P4 | `LegacyLibraryMigrator.java`, `AudioLibraryMigration.java`, new migration class, C.7 migration tests | 2 | **Yes, the highest** |
| **P7a** | **Records on entries.** `AudioLibrary` with a supplied entry store: plain entries created on include; `WaveDetails` accessors delegate (B.7); `update` writes each store only when changed; analysis writes computed values to layers; origins to entries; completeness split (C.5); clean-up keeps retained entries; records without an entry keep their computed properties in memory (B.6) | P3, P4 | `AudioLibrary`, `LibraryRecords`, `RecordWrites`, `LibraryRecordChanges`, `LibraryOrigins`, `RecordOwnership`, `CompleteIdentifierSet`, `DetailsCache`, `WaveDetails`, `WaveDetailsFactory`, `WaveDetailsJob` | 2-3 | **Yes**: corrections racing analysis |
| **P7b** | **Groups on entries.** `AudioLayerGroupLibrary` over the entry store: saved-groups-only listing, placement and claims through the content index, name filters on plain entries, B.7 rules 4 and 5 | P3, P4 | `AudioLayerGroupLibrary`, `AudioLayerGroupPersistence`, `ProtobufLayerGroupStore` | 1-1.5 | Medium |
| **P8** | **Cut-over.** `WaveDetailData` 19, 20, 22, 24-30 and `RenderSettings` 3-5 reserved; `PendingOrigins` moved to `audio_legacy.proto`; `encode` stops writing them; pending origins no longer written; C.3 steps 6 and 8 wired into `AudioLibrary`; a library given no entry store uses an in-memory one; `AudioLibraryPersistence.saveLibrary` refuses to write a library with properties (batch files would drop them); the old signature of `PatternLayers.rendering` removed; G.3 list tightened | P5, P6, P7a, P7b, and both dependent-application changes in D.3 (its pattern change and its switch) | `audio.proto`, `audio_legacy.proto`, `ProtobufWaveDetailsStore.java`, `AudioLibraryPersistence.java`, `PatternLayers.java` and its test, the G.3 test | 1-1.5 | **Yes**: from here the old fields are no longer written |

**Documents.** Some module documents describe the present stored form. Each is corrected by the
piece that makes it wrong, not afterwards:

| Document | Says today | Corrected by |
|---|---|---|
| `studio/compose/docs/COMPOSE_MODULE.md` (rendering layer) | `RenderSettings` records tempo, measures and length | P5 |
| `engine/audio/docs/KEY_TEMPO_ESTIMATION.md` (estimator versions; "Corrections") | The store's marker holds the validated estimator versions; corrections, revisions and history are merged on the wave record | P7a |
| `engine/audio/docs/AUDIO_LIBRARY.md` ("Descriptive tags") | The store's marker records the feature model, tag version and estimator versions together, and `isReanalysisNeeded()` compares them | P7a |
| `studio/compose/docs/COMPOSE_MODULE.md` ("Where a group belongs, and which files it claims") | The group of a loose file is derived on demand and never persisted; a filter matches a group's own name | P7b |
| `studio/compose/docs/COMPOSE_MODULE.md` ("What Gets Stored"; "Sidecar WaveDetails Files") | Instrument, key, tempo, origin and estimator versions are stored with the wave details; a sidecar holds the metadata | P8 |
| `engine/audio/docs/AUDIO_LIBRARY.md` (origins; "Protobuf Schema"; "Sample metadata and backward compatibility") | Early origins are held pending; `WaveDetailData` has fields 22 and 24-30; every write of them goes through `ProtobufWaveDetailsStore.encode` | P8 |

### D.2 Order and parallel lanes

```
day 1        P1 ─┬─ P2
day 2            ├─ P3 ── P4 ── P5        (three lanes)
day 3-4          ├─ P6 ── P7a ── P7b      (three lanes)
day 5            └─ application switch, then P8
day 6+           trial on copies of real libraries; fixes
```

- P1 and P2 have no dependency on each other: P2 is plain Java.
- P3, P4 and P5 own disjoint files. P5 needs only P1, so it can start on day 1 after P1.
- P6, P7a and P7b own disjoint files. P6 and P7a both call `LegacyLibraryReader` and the entry
  store but edit neither. The one shared seam, "migrate this identifier now" (C.3 step 6), is an
  interface defined in P2 and wired in P8, so neither P6 nor P7a waits for the other. Wiring it
  that late leaves a window after the application's switch in which reads miss unmigrated
  samples (Q11).
- P8 is last because it is the only piece after which a mistake drops data on write.
- `ProtobufWaveDetailsStore.java` is edited by P3 and then by P8, and `PatternLayers.java` by P5 and
  then by P8, never at the same time.

The critical path is P1 → P3/P4 → P6/P7a → P8: about six working days, before the trial. More
agents do not shorten it, because P7a and P6 are each one coherent change to one set of files.

### D.3 What a dependent application must do, and when

Framework first: each application change follows the framework piece it needs.

| After | The application | Size |
|---|---|---|
| P5 | Writes and reads a generated pattern's tempo and duration on the rendering layer; stops calling the generated `RenderSettings` 3-5 accessors and the present signature of `PatternLayers.rendering`. Must merge before P8 | Small |
| P6, P7a, P7b | Supplies an entry store in a new directory, starts migration on opening, shows progress and failure, and opens saved groups from the entry store. Must merge before P8 | Medium; **risk: yes** |
| P8 | Nothing required: it no longer calls any removed accessor | |

### D.4 Not in the release

- Callers reading `LayerProperties` or entries directly instead of `WaveDetails` accessors.
- Removing the property accessors and fields from `WaveDetails`; replacing `allDetails()`.
- `WaveRecording` replaced by groups; the batch-file writer removed.
- Removing the entry points of `LegacyLibraryMigrator` that P6 keeps for the application's switch.
- Retiring the legacy reader (Q8).

None of these changes stored data. They can be done in any later release.

---

## E. Fit with the release

### E.1 What "aligned at release" requires

**Of the stored format.** In the released version:

1. Every library entry written is a `LibraryEntry` whose `group` is an `AudioLayerGroup`. A loose
   sample is a plain entry (B.6), created when its content identifier is first known. The one
   exception is a record that never had a file and is not kept (B.6).
2. Tempo, key, instrument, tags, origins and duration of a sample are written only to
   `AudioLayer` fields 12-17, in the form of B.4, with estimator versions inside the estimates.
3. Rank, retention and history are written only to `LibraryEntry` and `LibraryAudioState`.
4. A `WaveDetailData` written contains only the B.3 fields. Fields 19, 20, 22 and 24-30 are
   reserved in `audio.proto` and never written, also not inside a layer's inline audio.
5. `RenderSettings` 3-5 are reserved and never written. `PendingOrigins` is never written.
6. The old definitions exist only in `audio_legacy.proto`, used only by the legacy reader.

**Of the library's behaviour.**

7. Listing, finding, filtering, correcting and ranking a sample go through the entry store, even
   when the caller uses a `WaveDetails` accessor.
8. Every store from the last release and from development builds opens with nothing lost, also
   after an interrupted migration (C.3, C.4, C.7).
9. Saved groups appear as before; plain entries never appear as groups and never claim files.

**What may follow** (Java only, no stored-data effect): D.4.

### E.2 Which stages are in the release

| Stage of the first version | In the release | Not in the release |
|---|---|---|
| 1. Duration and redundant fields | All | |
| 2. Properties on layers | All | |
| 3. Entry store | All | |
| 4. Library on entries | All, as P6, P7a, P7b | |
| 5. Applications switch | Supplying the entry store, migration, saved groups from entries | Reading entries directly (callers keep `WaveDetails` accessors) |
| 6. Remove the old form | The stored half: P8 | `WaveDetails` losing its properties; `allDetails` replaced |
| 7. Later | | All |

The risk the first version named (corrections, ranks and tags moving store) is accepted as the
work of this release. It is carried by P4, P6, P7a, P8 and the application's switch, and checked
by C.7 and by a trial on copies of real libraries before the release candidate.

### E.3 The fallback: withdrawing the new structures

If moving forward cannot be finished, the alternative that still avoids shipping misplaced data
is to withdraw what is in the wrong place, so the released format equals the last release's
wherever the library is concerned.

**Withdrawn from `audio.proto`:**

| Withdrawn | Messages that go with it |
|---|---|
| `WaveDetailData` 24-30 | `InstrumentEstimate`, `InstrumentClassification`, `KeyEstimate`, `MusicalKey`, `ScaleReference`, `TempoEstimate`, `TempoValue`, `NoValue` |
| `WaveDetailData` 27 | `SampleOrigin` |
| `PendingOrigins` | `PendingOrigin` |
| `RenderSettings` 3-5 | |

`WaveDetailData.similarity_version` (31), `AudioLayer.pattern` (11), `TransformInfo` 3-5 with
`GENERATE` and `RENDER`, and `RenderSettings` 1-2 are correctly placed and can ship. Whether they
should is the owner's choice; withdrawing them too would also withdraw the new form of
generated patterns, which a dependent application already writes.

**Generated patterns need an exception.** The last release of the dependent application stored a
pattern's tempo, measures and seconds in a record of its own. Withdrawing `RenderSettings` 3-5 and
putting nothing in their place would be a step back from that release. Suggested: keep `Duration`,
`DurationEstimate`, `TempoEstimate` (with `TempoValue` and `NoValue`) and `AudioLayer` 12-13, ship
P5, and withdraw only the uses on `WaveDetailData`. Those fields are already in the right place, so
this does not weaken the aim of the fallback. Without the exception the application must go back to
its old pattern file.

**What the release then loses:** every feature that stores a key or tempo of a sample, or a
person's correction of its key, tempo or instrument, and every record of where a sample came from.
No production code writes a computed instrument (`WaveDetails.setComputedInstrument` is called only
when a record is decoded), so types suggested from tags are unaffected. Those features must be
switched off or kept in memory only. Without the exception above, a generated pattern's tempo and
length are not stored beside its rendering. Libraries of development builds lose those values when
a record is next rewritten.

**What it saves:** P2-P8 (except P5, with the exception above) and the application's switch. The
fallback itself is about one day: remove the fields, gate the features, adjust the codec and tests.

**The latest clean point** is before the application's switch (D.3) merges, which is one step
before P8. Until then P1 is additive and P2-P4, P6 and P7 are unused without an entry store. P5 and
the application's use of it do change what is written, to the fields the exception above keeps.
After the switch, development builds keep corrections in entries, so falling back means reverting
the switch, and P8 if it has merged, and losing corrections made in between. After the release
candidate is cut, there is no clean fallback: either format, once released, must be read for as
long as C.6 says. In calendar terms the decision must be taken at least one working day plus a
review before the release candidate is cut (Q1).

### E.4 Recommendation

Move forward. Start P1 and P2 as soon as Q2-Q4 are answered, and set the checkpoint of Q1. If
the checkpoint is missed, take the fallback rather than shipping a part of this plan.

This recommendation depends on the release date moving. P6 and P7a finish on day 4 at the earliest
(D.2), so the default checkpoint of Q1 can only be met if the release candidate is cut on day 6 or
later, and the trial itself starts on day 6. If the planned date is fixed, the default leads to the
fallback, and it is better to choose the fallback at the start than to begin work that will be set
aside.

---

## F. Open questions

The owner has decided: what ships (everything in E.1), that duration takes the estimate form,
that the released version does not write the old fields, and that similarities are a cache of the
wave record. The first version's questions on Java module placement (now B.7) and on downgrade
(now C.4) are settled by those decisions and are not repeated.

**Must be answered before any implementation starts**

| # | Question | Default if no answer comes | Cost to change later |
|---|---|---|---|
| **Q1** | What is the checkpoint date for taking the fallback (E.3), and may the release date move if the plan does not fit? | The checkpoint is two working days before the release candidate is cut; if P6 and P7a are not merged and green by then, the fallback is taken. If the date does not move, this default means the fallback (E.4) | None before the checkpoint |
| **Q2** | How is a value known by the process that made the layer stored? (a) a `stated` slot; (b) `computed` with a reserved version such as "render"; (c) `user` | **(a)** | After the release: a migration of every rendering |
| **Q3** | Where do a sample's properties live when it is in several groups? (a) on each group's layer, kept equal, plain entry only when no group holds it (B.7); (b) one plain entry per sample, always, group layers only overriding | **(a)**: a group is complete when it moves to another machine | After the release: a migration of every saved group |
| **Q4** | Where do rank, retention and history go? (a) `LibraryEntry` and `LibraryAudioState`, per content identifier (B.2); (b) on `AudioLayerGroup` or `AudioLayer`; (c) derive retention | **(a)** | After the release: a migration of every entry |

**Can wait** (work proceeds on the default)

| # | Question | Default | Cost to change later | Needed by |
|---|---|---|---|---|
| **Q5** | Do `RenderSettings.channels` and `channel_name` stay? | Yes, as a note of how the render was made | Removing them later leaves two reserved numbers | P8 |
| **Q6** | Do groups get a `name` separate from `key`? | Yes (field 5); without a name the key is shown as today | None: an unused optional field | P1 (free either way) |
| **Q7** | Do deleted files keep their entry? | Yes, hidden, so properties return with the file. Records that never had a file and are not kept get no entry; a missing file is not the test (B.6) | Removing hidden entries later is a clean-up, not a migration | P7a |
| **Q8** | How long is the old form readable? | Until the owner retires it | None | After the release |
| **Q9** | Is duration resolved per component or as a whole value? | Per component (B.4) | None: the stored form is the same | P2 |
| **Q10** | Who supplies beats per measure? | The caller; a meter property on the layer later if needed | Additive | P2 |
| **Q11** | C.3 step 6 (migrate a sample on first use) is wired in P8, but the application's switch (D.3), which supplies the entry store and so turns P7a's delegating accessors on (E.3), merges before P8. Between the two, a sample the background migration has not reached reads no properties, and an entry created for it on include or on a correction is skipped by migration (C.3 step 7), so its wave record's rank and tags never reach it. How is the window closed? (a) wire step 6 in P7a or P6, through the P2 seam; (b) merge the switch and P8 together; (c) accept it for development builds | **(a)**: every merge stays safe on its own. P8 then wires only step 8 | None before the switch merges | P7a |

---

## G. What would have caught the earlier mistakes

Two mistakes were found only by a person reading: a file path in a message meant to move between
machines, and a layer's property added to the wave record. Proposed, not implemented; G.1 and G.3
are part of P1.

**1. A list of text fields allowed in a portable asset.** A test walks the protobuf descriptor from
`AudioLayerGroup` and `LibraryEntry` through every reachable message. Every `string` and `bytes`
field, including map keys and values, must be in a list in the test with one line on why it is
meaningful on another machine. A new field fails until it is added. Names containing words such
as `path`, `file`, `dir`, `folder` or `host` fail even if listed. The failure message says to use
a content identifier.

**2. A round trip that looks for paths.** A test saves groups and renderings from files in a
temporary directory and fails if the encoded bytes contain that directory or the user's home
directory. `AudioUnitParameterState.preset_data` (`audio.proto:513`) is an opaque plugin state
that a plugin may fill with a path **[not verified]**; it is listed as a known exception.

**3. A fixed field list for `WaveDetailData`.** A test compares the descriptor with a recorded list
of names and numbers. Any new field fails with: *is this computed from the audio alone? If not, it
belongs on `AudioLayer`.* `FeatureSet` gets the same. In P1 the list holds the fields P8 removes,
marked as leaving; P8 removes them from the list.

**4. An edit hook.** The first and third questions are shown when `audio.proto` is edited. The
tests decide; the hook only informs.

---

## H. Defects seen while reading

- An unreadable `ProtobufDiskStore` index opens as an empty store and is then overwritten
  (`ProtobufDiskStore.java:1133-1145`). This already applies to saved groups. P4 fixes it for
  entries; whether to switch it on for the group store as well is decided in P4.
- Every write to the wave store, including a sort rank, clears the validated marker
  (`ProtobufWaveDetailsStore.java:219-236`) and re-encodes the tensors. Ended by P7a.
- Clean-up removes an entry from memory but not from the store (`LibraryRecords.java:375-390`).
  P7a defines what removal means for entries (Q7).
- `InstrumentEstimate` has no correction revision, unlike key and tempo (`audio.proto:112-123`).
  P1.

## I. Not verified

- The size of real libraries and how long migration takes on them.
- The memory needed for the content index at large sizes.
- Whether plugin state contains paths in practice.
- The day estimates in D.1; they assume reviews return within a day.
