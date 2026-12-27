---
status: proposed
created: 2026-12-27
closed:
tracker: []
---

# The audio library as a set of AudioLayerGroups

Nothing in this document is implemented. It is written for the owner to approve, change or
reject before any code or protobuf definition is touched.

## 0. Summary

**The problem.** `AudioLayer` is the general type for a piece of media and how it was made. The
audio library, however, is a set of `WaveDetailData` records, so everything the library needs
to remember about a sound has been added to that message: tags, instrument, key, tempo,
origins. Those are facts about the layer, not about the wave binary. A saved group therefore
describes its members in one form (`AudioLayer`) and the library describes the same members in
another (`WaveDetailData`), and neither is complete.

**The target.** The library becomes a set of `AudioLayerGroup`s. A plain imported file is a
group with one layer that refers to its audio by content identifier. `WaveDetailData` goes back
to being what its name says, the measurements and tensors of one wave binary, and becomes a
cache the library can recompute. Tempo, key, instrument, tags, origins and duration are all
properties of `AudioLayer`, in one consistent form.

**What it costs.** It is a large change: `WaveDetails` is used in 49 main and 63 test files of
this repository, and applications use it as well. It is split here into seven stages, each of
which can be merged alone.

**What is recommended for the imminent release.** Stage 1 only: add the duration type, make
tempo and duration properties of `AudioLayer`, and remove the three redundant fields from
`RenderSettings`. `RenderSettings` has never been in a release, so this needs no migration now
and would need one afterwards. Everything else follows the release (section E).

**What the owner is asked to decide.** Section F lists twelve questions. The ones that shape the
work are F1 (what ships in this release), F2 (where a sample's properties live when it is in
several groups), F3 (where library-only state such as sort rank goes) and F4 (whether duration
takes the same estimate form as tempo, which must be settled before Stage 1).

Terms: *content identifier* is the MD5 of an audio file's bytes. *Wave record* is a stored
`WaveDetailData`. Line numbers refer to the tree this plan was written against. `audio.proto`
means `studio/compose/src/main/proto/audio.proto`; `persistence/` means
`studio/compose/src/main/java/org/almostrealism/studio/persistence/`; `audio/` means
`engine/audio/src/main/java/org/almostrealism/audio/`. Statements marked **[not verified]** were
not checked. No test suite was run for this plan.

---

## A. Current state

### A.1 Fields of `WaveDetailData` (`audio.proto:30-108`)

Class (i) is a detail of the wave binary, (ii) a property of the layer, (iii) unclear: the owner
decides, and the options are in A.3. "Released" says whether the last release already wrote the
field to users' disks, which decides whether a migration is unavoidable.

| Field (number) | Line | Class | Released | Reason |
|---|---|---|---|---|
| `identifier` (18) | 31 | (i) | yes | MD5 of the bytes; the key everything else is found by |
| `sample_rate`, `channel_count`, `frame_count`, `data` (2-5) | 33-36 | (i) | yes | Read from the file |
| `silent` (17) | 37 | (i) | yes | Computed from the samples; set by the recorder (`persistence/WaveDetailsOutputLine.java:198`) to split recordings |
| `persistent` (19) | 38 | **(iii)** | yes | "Keep this entry although no file backs it": a retention rule of one library |
| `freq_*` (6-10) | 40-44 | (i) | yes | Computed from the samples |
| `freq_layout_version` (23) | 70 | (i) | yes | Describes how `freq_data` is laid out |
| `feature_*` (12-16), `feature_sets` (21) | 46-50, 60 | (i) | yes | Tensors computed from the samples, keyed by feature model |
| `similarities` (11) | 52 | **(iii)** | yes | A relation between two library entries, and a derived cache |
| `similarity_version` (31) | 105 | **(iii)** | no | Goes wherever `similarities` goes |
| `rank` (20) | 57 | **(iii)** | yes | A person's sort position in one library's tree |
| `tag_sets` (22) | 64 | (ii) | yes | A description of the sound; named by the owner as a layer property |
| `instrument` (24) | 74 | (ii) | no | Same |
| `key` (25) | 77 | (ii) | no | Same |
| `tempo` (26) | 80 | (ii) | no | Named by the owner as a layer property |
| `origins` (27) | 84 | (ii) | no | Where this item came from; must travel with the asset |
| `key_estimator_version` (28), `tempo_estimator_version` (29) | 90, 93 | (ii) | no | Provenance of the computed key and tempo; belongs inside the estimate it describes |
| `history` (30) | 99 | **(iii)** | no | Bookkeeping that stops a late analysis job overwriting a replaced record |

### A.2 The messages around it

| Message | Lines | Finding |
|---|---|---|
| `AudioLibraryData` | 9-17 | The split itself: `info` maps identifier to `WaveDetailData`, and `layer_groups` is a separate peer list. |
| `WaveRecording` | 19-28 | A recording as an ordered list of `WaveDetailData`. A predecessor of `AudioLayerGroup`; `AudioLayerGroupPersistence.fromLegacy` (`persistence/AudioLayerGroupPersistence.java:215`) already converts it. |
| `InstrumentEstimate` | 112-123 | `computed`, plus a correction that is `user` or `none`. No correction revision; the classifier is named inside `computed`. |
| `KeyEstimate` | 143-161 | `computed`, correction `user` or `none`, `correction_revision`. The estimator version is outside, on the wave record. |
| `TempoEstimate`, `TempoValue` | 198-222 | `computed`, `user`, `correction_revision`. "None" is inside the value rather than the slot. The estimator version is again outside. |
| `SampleOrigin` | 226-233 | Correct in itself. It is attached to the wrong message. |
| `TagSet` | 236-240 | Same. |
| `FeatureSet` | 243-254 | Class (i), except `similarities` (7) and `similarity_version` (8), which are class (iii). |
| `PendingOrigins`, `PendingOrigin` | 258-266 | Exists only because an origin can be known before a wave record exists. Unnecessary once the entry is created on import (B.6). |
| `PrototypeIndex` | 268-283 | Derived from the whole library; keyed by content identifier. Unaffected. |
| `SynthesizerModelData` | 291 | Not a wave; out of scope. |
| `AudioLayerGroup` | 309-319 | `key` is both the identity and the name people see (A.3). |
| `AudioLayer` | 325-387 | Has `captured_pitch` (10), `device_type` (6), `au_state` (7) and `created_at_millis` (8) as properties, but no tempo, key, instrument, tags, origins or duration. Field number 12 is the next free one. |
| `LayerRef` | 416-422 | Refers to a layer of the same group only. |
| `TransformInfo` | 436-474 | How a layer was made. Correct. |
| `RenderSettings` | 480-497 | `bpm` (3), `measures` (4) and `duration_seconds` (5) are properties of the rendered layer and are redundant once it has tempo and duration. `channels` (1) and `channel_name` (2): see A.3. |

A generated pattern's audio, for example, has a tempo in `RenderSettings.bpm`. If the same file
is in the library it has a second, estimated tempo in `WaveDetailData.tempo`. No rule relates
the two.

### A.3 The unclear fields, with options

Each of these has a matching question in section F.

| Item | Evidence | Options |
|---|---|---|
| `persistent` | Read by `audio/AudioLibrary.java:1284-1294` and `audio/LibraryRecords.java:375-404` to decide what cleanup keeps | (a) library-only state beside the group **(recommended)**; (b) a layer property; (c) derive it: an entry whose audio has no file and whose layer was generated is kept |
| `rank` | A person's value, preserved over analysis (`audio/data/WaveDetails.java:1402`); means nothing in another library | (a) library-only state beside the group **(recommended)**; (b) a field of `AudioLayerGroup`, which would travel with the asset |
| `similarities`, `similarity_version` | Written pairwise for the entries that have been compared, so the total can grow with the square of the library; discarded on load when the rule version differs (`persistence/AudioLibraryPersistence.java:1218`) | (a) leave with the wave record, as a cache **(recommended)**; (b) a store of their own; (c) stop persisting them and recompute from the embeddings |
| `history`, `correction_revision` | Used only to compare a job's copy with the stored record (`audio/data/WaveDetails.java:1395-1420`) | (a) `history` in library-only state, revisions stay in the estimates **(recommended)**; (b) both held in memory only, which is safe only if they outlive eviction from the cache |
| `RenderSettings.channels`, `channel_name` | Indices and names of channels in one arrangement; they have no meaning without that arrangement | (a) keep as a historical note of how the render was made **(recommended)**; (b) remove; (c) refer to the arrangement as well |
| `AudioLayerGroup.key` as a name | A group made for a loose file uses the file name as its key and as its layer id (`persistence/AudioLayerGroupLibrary.java:319-326`), so renaming the file changes its identity | (a) add an optional `name` **(recommended)**; (b) keep one field |

### A.4 Java types in this repository that read or write these messages

**Conversion and storage** (`persistence/`)

| Type | Role |
|---|---|
| `AudioLibraryPersistence` | Holds the only `WaveDetails` codec although the class is deprecated: encode 797-843, decode 913-973, and helpers for each estimate, tags, features and origins (870-1230). Also the old batch-file library (236-465) and recordings (474-673). |
| `ProtobufWaveDetailsStore` | The live library store: one `WaveDetailData` per identifier, with the nearest-neighbour index over embeddings. |
| `ProtobufLayerGroupStore` | A second store, of `AudioLayerGroup`, keyed by group key. |
| `AudioLayerGroupLibrary`, `AudioLayerGroupPersistence` | Saving, finding, placing and filtering groups; find-by-identifier over a list of groups. |
| `PatternLayers`, `NoteAudioGroupBuilder`, `AudioLayerPitch` | Pattern and rendering layers; groups as note sources; captured pitch. |
| `LegacyLibraryMigrator`, `AudioLibraryMigration`, `LibraryDestination` | Migration from the old batch files into the store. |
| `AudioLibraryDataWriter`, `WaveDetailsOutputLine`, `GeneratedSourceLibrary` | Recording output; synthesizer models. |

**Everything that takes or returns `WaveDetails`**

| Where | Types |
|---|---|
| `audio/` | `AudioLibrary`, `LibraryRecords`, `RecordWrites`, `LibraryRecordChanges`, `LibraryOrigins`, `RecordOwnership`, `CompleteIdentifierSet`, `DetailsCache`, `WaveFeatureCleanup`, `SamplePackArchive`, `AnalysisKind`, `LibraryFiles` |
| `audio/data/` | `WaveDetails`, `WaveDetailsStore`, `WaveDetailsFactory`, `WaveDetailsNode`, `WaveDetailsJob`, `WaveTagProvider`; the value types `Tempo`, `EstimatedValue`, `OverridableValue`, `ValueOption`, `SampleOrigins` are independent of the record and can be reused as they are |
| `audio/similarity/` | `SimilaritySearch`, `AudioSimilarityGraph`, `IncrementalSimilarityComputation`, `SimilarityLayout`, `PrototypeIndexData`, `ApproximateSimilarityIndex` |
| `studio/compose` | `PrototypeDiscovery`, `AudioScene`, `AudioSceneLoader`, `AudioSceneOptimizer`, `HealthComputationAdapter`, `StableDurationHealthComputation`, `AudioSharedMemory` |
| `studio/spatial` | `SpatialWaveDetails`, `EditableSpatialWaveDetails`, `SampleBrush`, `SoundDataTimeseries`, `GenomicTimeseries`, `ArrangementGenerationProcess` |

Most of the last three rows use `WaveDetails` for its tensors and would not change.

### A.5 Where "the library is a set of WaveDetails" is assumed

| Area | Place | Assumption |
|---|---|---|
| Listing | `audio/AudioLibrary.java:407` `allDetails()` | The entries are the wave records |
| Lookup | `AudioLibrary.java:474` `get`, `505` `find` | Identifier to wave record |
| Writes | `AudioLibrary.java:333, 346` `update`/`updateIf`; `627` `include` | Any change, even a sort rank, rewrites the whole record, tensors included |
| Saving | `persistence/ProtobufWaveDetailsStore.java:196-215` | The same, and every write also clears the "validated as complete" marker |
| Completeness | `audio/data/WaveDetailsFactory.java:617-633` | One record says whether tags, key, tempo and features are all done |
| Analysis | `WaveDetailsFactory.java:479-491` | Estimators write into the wave record |
| Merging a late job | `audio/data/WaveDetails.java:1395-1408` | A person's fields are copied by hand from the stored record; each new property must be added here or is lost |
| Similarity | `AudioLibrary.java:442, 459, 1022, 1091, 1243`; `audio/similarity/SimilaritySearch.java:79-159` | Graph nodes are wave records. Correct for sound similarity, but not for identity |
| Clean-up | `AudioLibrary.java:1336`; `LibraryRecords.java:375-390` | An entry exists because a file or `persistent` keeps it |
| Origins | `audio/LibraryOrigins.java`; `AudioLibrary.java:956`; `ProtobufWaveDetailsStore.java:643-793` | An origin needs a wave record, so early ones wait in a side file |
| Groups | `persistence/AudioLayerGroupLibrary.java:182, 419, 498-522, 947-953` | Groups are few and special: each call reads every stored group, and `groupsIn` does so for each directory |
| Loose files | `AudioLayerGroupLibrary.java:319-342` | A group made for a file is recognised by *not* being stored |
| Prototypes | `studio/discovery/PrototypeDiscovery.java:165-181, 302-310, 407-456` | Scans wave records |

The group rows matter most for scale: they are correct for tens of groups and unusable when
every sample is one.

### A.6 A module boundary the design must respect

`AudioLibrary` is in `engine/audio`, which depends only on the utilities module. The protobuf
definitions are in `studio/compose`, which depends on `engine/audio`. `AudioLibrary` therefore
cannot use the generated `Audio.AudioLayerGroup`. Today `WaveDetails` and the `WaveDetailsStore`
interface bridge this, and layers need an equivalent (B.7).

---

## B. Target state

### B.1 Shape

```
AudioLibrary  =  set of LibraryEntry
                   ├── AudioLayerGroup      the portable asset
                   │     └── AudioLayer(s)   content + how it was made + properties
                   └── state of this library only: rank, retention, history

WaveDetailData store  =  cache keyed by content identifier
                         (sample facts, spectra, features, embeddings, similarity)
```

An entry refers to audio only by content identifier. The wave cache is looked up by that
identifier. Losing the wave cache costs computing time; losing an entry loses a person's work.
The two therefore have separate stores and separate durability rules.

Embedding `WaveDetailData` tensors in the group was considered and rejected: each correction
would keep rewriting the tensors, and a group passed between machines would carry a cache.

### B.2 Proposed definitions

These are text for review. Numbers marked *(S1)* are the only ones proposed for the release.

```proto
// How long something lasts. Seconds and measures are independent statements: either may be
// absent, when it is unknown or does not apply, and one is never filled in from the other
// when stored. Converting between them needs a tempo and a number of beats per measure.
message Duration {                         // (S1)
  optional double seconds = 1;
  optional double measures = 2;
}

// Duration in the same form as the other estimated properties. Seconds and measures are
// resolved separately, so a person can state the measures and keep the measured seconds.
message DurationEstimate {                 // (S1)
  optional Duration computed = 1;          // measured from the audio, or estimated
  optional Duration user = 2;              // a person's correction
  int32 correction_revision = 3;
  string estimator_version = 4;
  optional Duration stated = 5;            // known to the process that made the layer
}

message TempoEstimate {
  // 1-3 unchanged
  string estimator_version = 4;            // from WaveDetailData.tempo_estimator_version
  optional TempoValue stated = 5;          // (S1)
}

message KeyEstimate {
  // 1-4 unchanged
  string estimator_version = 5;            // from WaveDetailData.key_estimator_version
  optional MusicalKey stated = 6;
}

message InstrumentEstimate {
  // 1-3 unchanged; computed.classifier_identifier remains the version
  int32 correction_revision = 4;
  optional InstrumentClassification stated = 5;
}

message AudioLayer {
  // 1-11 unchanged
  optional TempoEstimate tempo = 12;       // (S1)
  optional DurationEstimate duration = 13; // (S1)
  optional KeyEstimate key = 14;
  optional InstrumentEstimate instrument = 15;
  repeated TagSet tag_sets = 16;
  repeated SampleOrigin origins = 17;
}

message AudioLayerGroup {
  // 1-4 unchanged
  optional string name = 5;                // for display; `key` is identity only
}

message RenderSettings {
  repeated int32 channels = 1;
  optional string channel_name = 2;
  reserved 3, 4, 5;                        // (S1) bpm, measures, duration_seconds
}

// One entry of one library: a portable group, and what only this library knows about it.
// Only `group` is ever exported.
message LibraryEntry {
  AudioLayerGroup group = 1;
  optional double rank = 2;
  bool retained = 3;                       // kept although no file backs it
  int64 history = 4;
}
```

### B.3 What remains on `WaveDetailData`

`identifier`, sample rate, channel count, frame count, `data`, `silent`, `freq_*`,
`freq_layout_version`, `feature_*`, `feature_sets`, and, if F6 is accepted, `similarities` and
`similarity_version`. Fields 19, 20, 22 and 24-30 stay declared, marked as read by migration only,
until the legacy reader is retired; then their numbers are reserved.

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
(`WaveDetailsFactory.java:516-519`). Alternatives are in F5.

In Java, `EstimatedValue<T>` is already the generic form of this and gains the `stated` slot.

### B.5 Duration

**Absence.** Both fields are `optional`. Unset means unknown or not applicable. The type does not
separate those two cases: a one-shot has no measures and its tempo is `none`, which already says
why. Zero is a real value.

**The two values may disagree, and that is not an error.** A 4-measure pattern at 120 BPM is
8 seconds long, but its rendered audio may last 8.6 seconds because of a reverb tail. Both are
true. Hence neither is ever normalised or stored as a conversion of the other. A process that
knows only the measures writes only the measures; the seconds are read from the rendered audio.

**Conversion.** `AudioScene.getMeasureDuration()` is the tempo applied to a number of beats
(`studio/compose/.../studio/AudioScene.java:843`), so tempo alone is not enough:

```
seconds = measures * beatsPerMeasure * 60 / bpm
```

Proposed Java type, beside `Tempo` in `audio/data/`:

```java
public record Duration(Double seconds, Double measures) {
    OptionalDouble toSeconds(Tempo tempo, double beatsPerMeasure);   // stated seconds, else converted
    OptionalDouble toMeasures(Tempo tempo, double beatsPerMeasure);  // stated measures, else converted
}
```

Either method returns empty when the value is absent and no tempo is known. Nothing on a layer
records beats per measure today; only MIDI has it, as `TimeSignatureEvent` (`audio.proto:580`).
The caller passes it (F12). The name collides with `java.time.Duration` for importers; the
alternative is `MediaDuration`.

**Places that would use it**

| Place | Change |
|---|---|
| `AudioLayer.duration` | New: the one stored location for a layer |
| `RenderSettings.bpm`, `measures`, `duration_seconds` | Removed. The rendering layer has `tempo.stated.bpm`, `duration.stated.measures` and `duration.stated.seconds` |
| `PatternLayers.rendering` (`persistence/PatternLayers.java:178-189`) | Takes a tempo and a duration as arguments beside the settings |
| Library entries | `computed.seconds` from frame count and sample rate, so lists and sorting need no wave record |
| Applications' pattern lists, length sorting and tool output | Read the layer's duration instead of separate `bpm`, `measures` and `seconds` values |
| `PatternLayerManager.getDuration` (measures), `AudioSceneContext.timeForDuration` | May adopt the Java type later; not required |
| `WaveData.getDuration` (seconds of a buffer), MIDI ticks, pattern note positions | Not changed: these are positions and sample facts, not a layer's length |

### B.6 A plain imported sample

```
LibraryEntry {
  group {
    key: "<content identifier>"
    layers { layer_id: "audio"  audio_ref: "<content identifier>"
             tempo {...} key {...} tag_sets {...} origins {...} duration {...} }
  }
  rank: 3.5
}
```

- The key is the content identifier, so renaming or moving the file changes nothing.
- No file name and no path is stored. The name shown is the name of the file found.
- `layer_id` is fixed. It must not be the file name, because `AudioLayerPitch` still falls back
  to reading a pitch from that text (`persistence/AudioLayerPitch.java:95-108`).
- It is a real stored entry, not a stand-in, so `isSynthetic` and `syntheticGroup` disappear. An
  entry is *plain* when its key equals the content identifier of its only layer; listings of saved
  groups leave plain entries out, and they do not claim files.
- It is created on import, when the identifier is known and before any analysis. An origin is
  written straight to it, so `PendingOrigins` is no longer needed.

### B.7 Identity and find-by-identifier

There are two identifiers: the *group key* names an entry, and the *content identifier* names
audio. Every reference to audio uses the second, and every reader finds audio by it.

The entry store keeps an in-memory index from content identifier to the layers that refer to it,
built when the store opens. Both `find(contentIdentifier)` and the group's placement in a tree
use that index instead of scanning all groups.

**A sample in several groups.** This is allowed, so its properties need one rule. The proposal:

1. A sample that some saved group holds has its properties on those groups' layers. A plain entry
   exists only for audio that no saved group holds.
2. A computed value is written to every layer that refers to the content identifier.
3. A correction made on the sample updates every layer that refers to it, as one operation under
   the lock for that identifier.
4. Deleting a saved group creates plain entries, with their properties, for members that would
   otherwise have none. No correction is lost.

The alternative is a plain entry for every sample, always authoritative, with group layers holding
only what they override. It has one place to write, but a group moved to another machine would
leave its properties behind unless export copied them. See F2.

**Java types.** `engine/audio` gains plain types with no protobuf dependency: `LayerProperties`
(the B.4 family), `LibraryLayer`, `LibraryEntry` and a `LibraryEntryStore` interface.
`studio/compose` implements the interface with a protobuf store. This follows the present
`WaveDetailsStore` arrangement. Moving `audio.proto` down instead is F9.

### B.8 What the entry store must do that the group store does not

| Need | Today |
|---|---|
| A correction is durable promptly | `ProtobufDiskStore` buffers writes until a batch is full or `flush` is called (`engine/ml/.../persist/index/ProtobufDiskStore.java:365-392, 711`). Small records would wait a long time. |
| An unreadable index must not look like an empty library | `loadIndexFromDisk` logs "starting fresh" and returns nothing (1133-1145); the next save then replaces the index. For a cache that costs time. For entries it hides a person's data. The entry store must refuse to write, and rebuild the index from the batch files, whose records hold their own keys. |
| Many small updates must not grow the files without limit | Batches are append-only, and compaction is documented as not yet implemented (`engine/ml/.../persist/index/DiskStore.java:61`). |
| Reads by content identifier | None; `allGroups()` scans (`persistence/ProtobufLayerGroupStore.java:125-129`). |

---

## C. Compatibility and migration

### C.1 What exists on users' disks

| Data | Written by | Contains |
|---|---|---|
| Wave store | Last release | Fields 1-23: includes `persistent`, `rank` and `tag_sets` |
| Wave store | The coming release | The same plus 24-31: instrument, key, tempo, origins, their versions |
| Group store | Last release | Saved `AudioLayerGroup`s with `audio_ref` members |
| Old batch files | Earlier releases | `AudioLibraryData` |
| `pending.origins` | The coming release | Origins with no wave record yet |

A migration for rank, retention and tags is needed whatever the coming release contains. Fields
24-30 add rows to that migration; they do not create it.

### C.2 Which changes are additive

| Change | On the wire | Data to move |
|---|---|---|
| New fields on `AudioLayer`, `AudioLayerGroup`, the estimate messages; the new messages | Additive | None |
| Removing `RenderSettings` 3-5 | Compatible: old values become unknown fields | None for released data. Files written by development builds lose the *display* of these values unless re-rendered (E.3) |
| Reading properties from layers instead of wave records | No wire change | **Yes**: rank, retention, tags, instrument, key, tempo, origins |
| Library listed from entries | No wire change | **Yes**: every wave record needs an entry |
| No longer writing `WaveDetailData` 19, 20, 22, 24-30 | Compatible | Only after the move |

### C.3 How migration works

1. **Copy, never convert in place.** Entries go into a new directory. The wave store and the old
   group store are not modified. The new directory also protects a downgrade: an older release
   that found thousands of one-layer groups in the old group store would list every one.
2. **Saved groups first.** Each becomes an entry. Everything already on its layers is kept, and
   the properties of each member are added from its wave record.
3. **Then every other wave record** becomes a plain entry (B.6). A record with `persistent` set
   becomes `retained`.
4. **Then `pending.origins`** is folded in, creating plain entries where needed.
5. **On first use as well as in the background.** Asking for a sample that has no entry migrates
   that one immediately, so the library is usable from the start.
6. **An entry that exists is never overwritten.** An edit made during migration wins, and running
   it twice changes nothing.
7. **A wave record is not rewritten before its entry is durable.** Otherwise a re-analysis with
   the new code would drop the only copy of the old fields.
8. **Completion** is a marker written atomically, last, after a flush, and only when no record
   failed. Unreadable records are counted and reported, and block the marker, as
   `LegacyLibraryMigrator` does today with its failure count.

`LegacyLibraryMigrator` already has the needed behaviour (background, back-pressure, skipping
existing identifiers at 181) and should be the base rather than a third migrator.

### C.4 Interruption and failure

| Event | State left | Next start |
|---|---|---|
| Quit or crash mid-way | Old stores intact, some entries present, no marker | Continues; existing entries are skipped |
| Crash during a write | A batch file without an index entry | The entry is missing and is made again |
| Disk full or directory not writable | Old stores intact, no marker | The library runs from the old records, read-only for properties, and says so; tries again |
| One unreadable wave record | Everything else migrated, no marker, count reported | Tried again; the file is kept |
| Entry index unreadable | Writes refused | Rebuilt from batch files (B.8) |
| Downgrade | The old stores as they were | The older release works; corrections made since migration are not visible to it |

The old property fields are never deleted by migration. They cost little next to the tensors in
the same record.

### C.5 Similarity scores and indexes

Content identifiers do not change, so nothing derived from sound becomes invalid: the
nearest-neighbour index, its model marker, the stored pairwise scores and their rule version, and
the prototype index all remain with the wave store. What does change is completeness. Tags, key
and tempo are checked on the entry, and spectra and features on the wave record. The
"validated" marker then covers the wave record only, and a sort rank no longer clears it.

### C.6 Where legacy reading lives, and for how long

In one read-only class in `persistence/`, which turns a `WaveDetailData` into layer properties.
No other class reads fields 19, 20, 22 or 24-30 once Stage 6 is merged. It should be kept until
the owner retires it: people skip releases, and removal would lose their corrections (F8).

### C.7 Testing

All assets are built in the test, in temporary directories. No library from a real user is needed.
`support/PreviousReleaseStore` in the persistence tests is the precedent for producing data in an
earlier form.

| Case | Checked |
|---|---|
| A store with only fields 1-23, and one with 24-31 | Every value arrives on the layer; tensors are byte-identical |
| Corrections: a value, "none", and one removed | Precedence and revision unchanged; a removed one is estimated again |
| A sample in two saved groups, and one in none | The rule of B.7 |
| Stop after each step of C.3, then continue | The same result as an uninterrupted run |
| Edit during migration | The edit survives |
| Unreadable record, unreadable index, unwritable directory | C.4 |
| Second run | No writes |
| Old stores compared before and after | Unchanged |
| Field coverage by descriptor | Every `WaveDetailData` field is either declared a wave detail or handled by the legacy reader; a field in neither list fails |
| Many thousands of small entries | Opening, listing and a single correction stay within a stated bound |

---

## D. Stages

Each stage is one or more pull requests that leave both this repository and an application built
on it green. "App" is what a dependent application does afterwards. Sizes are relative; the counts
are the files that name the types today.

| Stage | Framework | App | Tests | Size and risk |
|---|---|---|---|---|
| **1. Duration and redundant fields** | `Duration`, `DurationEstimate`; `stated` on tempo; `AudioLayer` 12 and 13; `RenderSettings` 3-5 removed; `PatternLayers.rendering`; Java `Duration` | Generated patterns read and write tempo and duration on the rendering layer. The two merges must be close together: removing the generated accessors breaks a caller at compile time | Round trip, absence, conversion with and without a tempo and for 3 and 4 beats, tail longer than the measures | **Small.** One main and one test file here use `RenderSettings`. Low risk |
| **2. Properties on layers** | Remaining `AudioLayer` fields, estimator versions inside estimates, `name`; `LayerProperties` and one codec for it; the legacy reader (C.6). The codec leaves the deprecated `AudioLibraryPersistence` | Nothing | Codec round trips; legacy reader field coverage | **Medium.** Not used by the library yet, so low risk |
| **3. Entry store** | `LibraryEntry`, `LibraryEntryStore` and its protobuf store: content index, prompt durability, refusal and rebuild on a bad index, compaction. Group placement and claims use the index | Nothing, or a faster group list | Durability, crash points, scale | **Medium.** Moderate risk: this holds user data |
| **4. Library on entries** | Migrator; `AudioLibrary` lists, finds and updates entries; analysis writes computed values to layers; clean-up, origins and completeness use both stores. `WaveDetails` property accessors stay and delegate, so callers compile. Enabled only when an entry store is supplied | Nothing required; off by default | C.7 in full; the present library tests against both arrangements | **Large.** The highest risk: concurrency of corrections and analysis. Several pull requests |
| **5. Applications switch** | Fixes found by use | Supply an entry store, migrate on opening, read properties from entries | Application tests; a trial on copies of real libraries | **Large**, in the application |
| **6. Remove the old form** | `WaveDetails` loses its properties; the encoder stops writing 19, 20, 22, 24-30; `PendingOrigins` and synthetic groups removed; `allDetails` replaced | Remove remaining uses | Fixed field list for `WaveDetailData` (G) | **Medium**, wide and mechanical |
| **7. Later** | `WaveRecording` replaced by groups; legacy reader retired when decided | As needed | Conversion | **Medium**, optional |

The order is fixed by dependency: 2 and 3 can run in parallel, 4 needs both, 5 needs 4, and
6 must wait until a release with 5 has been used in practice. Until 6, the split still exists in
code though no longer in stored data. That is the cost of doing it in safe steps, and the plan is
not finished before Stage 6.

---

## E. Fit with the release

The release candidate is due in days.

### E.1 Recommendation

**Put Stage 1 in the release and nothing else.**

- `RenderSettings` as a whole has never been released. Removing three fields today is an edit.
  After the release they are in users' files and need a reader for as long as C.6 says.
- The change is small, and the only users of the fields are pattern renderings.
- Stage 1 fixes the released shape of tempo and duration on a layer. F4 and F5 must therefore be
  answered first. If they cannot be answered in time, do not guess: ship `RenderSettings`
  as it is and accept a small reader for its three fields later.

### E.2 Why the rest should follow

- Stages 3 to 5 change where a person's corrections, ranks and tags are stored. That needs use on
  copies of real, large libraries before release. Days are not enough, whoever writes the code.
- A migration is needed for released data in any case (C.1), so waiting does not add one.
- Waiting does have a cost: fields 24-31 of `WaveDetailData` become part of a released format.
  They must be readable by the migration permanently, or until F8 decides otherwise.

Moving the unreleased properties (instrument, key, tempo, origins) to layers before the release was
considered. It needs Stages 2, 3 and most of 4 and 5, so it is the whole project, not a shortcut.

An optional addition is moving `key_estimator_version` and `tempo_estimator_version` into the
estimates, since both are unreleased. It gives the released estimates their final form. The cost
is that libraries of development builds estimate key and tempo once more. It is worth doing only
if Stage 1 is merged with time to spare; the migration can handle either form.

### E.3 Stored format at the release if only Stage 1 is done

| Data | State |
|---|---|
| Library | A set of `WaveDetailData`, including fields 24-31 |
| Saved groups | As in the last release |
| Pattern renderings | `AudioLayer` with tempo and duration as properties; `RenderSettings` holds only channels |
| Pattern files of development builds | Still open; tempo and length of patterns generated in those builds are not shown, because the removed fields are now unknown ones |

No user of a released version is affected by the last row.

---

## F. Open questions

| # | Question | Options | Recommendation |
|---|---|---|---|
| **F1** | What goes in this release? | (a) Stage 1; (b) nothing; (c) hold the release until Stage 5 | **(a)** |
| **F2** | Where do a sample's properties live when it is in several groups? | (a) On each group's layer, kept equal; plain entry only when no group holds it; (b) one plain entry per sample, group layers only override | **(a)**: a group is then complete when it moves to another machine |
| **F3** | Where do `rank`, `persistent` and `history` go? | (a) `LibraryEntry`, beside the group; (b) on `AudioLayerGroup` or `AudioLayer`; (c) derive retention | **(a)**: they mean nothing outside one library |
| **F4** | Does a layer's duration take the estimate form? *(before Stage 1)* | (a) `DurationEstimate`, like tempo; (b) a plain `Duration` | **(a)**: a person may state that a loop is 4 measures, and (b) cannot become (a) later without a new field |
| **F5** | How is a value known by the process that made the layer stored? *(before Stage 1)* | (a) A `stated` slot; (b) `computed` with a reserved version such as "render"; (c) `user` | **(a)**. (b) works but hides a rule in a string; (c) claims a person said it |
| **F6** | Where do pairwise similarity scores go? | (a) Stay with the wave record; (b) own store; (c) not stored | **(a)** now. (c) is worth measuring later |
| **F7** | Do groups get a `name` separate from `key`? | (a) Yes; (b) no | **(a)**; without a name, the key is shown as today |
| **F8** | How long is the old form readable? | (a) Until the owner retires it; (b) a fixed number of releases | **(a)** |
| **F9** | Where do the Java types live? | (a) Plain types in `engine/audio`, protobuf in `studio/compose`; (b) move `audio.proto` to a lower module | **(a)**: it keeps `engine/audio` free of protobuf |
| **F10** | Do `RenderSettings.channels` and `channel_name` stay? | (a) Yes, as a note of how the render was made; (b) remove | **(a)**, but (b) is also free only before this release |
| **F11** | May a downgrade ignore changes made after migration? | (a) Yes, the old stores stay as they were; (b) write both forms for one release | **(a)**: (b) keeps the split alive |
| **F12** | Who supplies beats per measure? | (a) The caller; (b) a field on `Duration`; (c) a meter property on the layer | **(a)** now, (c) later if needed: it is a separate musical fact |

---

## G. What would have caught the earlier mistakes

Two mistakes were found only by a person reading: a file path in a message meant to move between
machines, and a layer's property added to the wave record. Proposed, not implemented:

**1. A list of text fields allowed in a portable asset.** A test walks the protobuf descriptor from
`AudioLayerGroup` through every reachable message. Every `string` and `bytes` field, including map
keys and values, must be in a list in the test with one line on why it is meaningful on another
machine. A new field fails until it is added. Names containing words such as `path`, `file`,
`dir`, `folder` or `host` fail even if listed. The failure message says to use a content
identifier.

**2. A round trip that looks for paths.** A test saves groups and renderings from files in a
temporary directory and fails if the encoded bytes contain that directory or the user's home
directory. This catches a path placed in a harmless-looking field, which the first check cannot.
One existing field needs attention: `AudioUnitParameterState.preset_data` (`audio.proto:513`) is
an opaque plugin state, and a plugin may put a path in it **[not verified]**. A synthetic test
cannot rule that out, so it should be listed as a known exception.

**3. A fixed field list for `WaveDetailData`.** A test compares the descriptor with a recorded list
of names and numbers. Any new field fails with: *is this computed from the samples alone? If not,
it belongs on `AudioLayer`.* It can be added with Stage 1, using the present fields as the list, so
that the message stops growing at once. `FeatureSet` gets the same.

**4. An edit hook.** The first and third questions are shown when `audio.proto` is edited, so an
agent meets them before the pull request does. The tests decide; the hook only informs.

All three tests need only the generated descriptors and run in the ordinary test job. A person
adding an entry to a list is visible in the diff, which is the point: the decision is reviewed
rather than overlooked.

---

## H. Defects seen while reading

Not fixed here. Each is dealt with by a stage above or can be done alone.

- An unreadable `ProtobufDiskStore` index opens as an empty store and is then overwritten
  (`ProtobufDiskStore.java:1133-1145`). This already applies to saved groups. Stage 3, or earlier.
- Every write to the wave store, including a sort rank, clears the validated marker
  (`ProtobufWaveDetailsStore.java:196-215`) and re-encodes the tensors. Ended by Stage 4.
- Clean-up removes an entry from memory but not from the store
  (`LibraryRecords.java:375-390`). To be considered when Stage 4 defines what removal means.
- `InstrumentEstimate` has no correction revision, unlike key and tempo (`audio.proto:112-123`).
  Stage 2.

## I. Not verified

- The size of real libraries and how long migration takes on them.
- The memory needed for the content index at large sizes.
- Whether plugin state contains paths in practice.
