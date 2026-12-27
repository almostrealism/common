# Audio Library System

This document describes the audio library system used for managing, analyzing, and persisting audio sample collections.

## Overview

The audio library system provides:
- Asynchronous loading and analysis of audio files
- Frequency analysis and feature extraction
- Similarity computation between samples
- Protobuf-based persistence for fast loading of pre-computed data

## Key-Identifier Architecture

The system uses a **two-level identification scheme**:

| Concept | Method | Example | Purpose |
|---------|--------|---------|---------|
| **Key** | `WaveDataProvider.getKey()` | `/path/to/kick.wav` | File location (display, access) |
| **Identifier** | `WaveDataProvider.getIdentifier()` | `a1b2c3d4e5f6...` (MD5) | Content hash (deduplication, storage) |

### Why Two Identifiers?

1. **Content-based deduplication**: Same audio content = same identifier, even at different paths
2. **File movement detection**: If a file moves, the identifier stays the same
3. **Efficient storage**: Protobuf stores only the identifier; file paths are resolved at runtime

Because the identifier is the MD5 of the whole file, files that share it are byte-identical,
and `AudioLibrary.getContentGroups()` reports them as groups (see
[Finding Duplicate Files](../README.md#finding-duplicate-files)). Groups contain
byte-identical files only. Re-encoded, trimmed, normalised or metadata-edited copies hash
differently and are not reported; near-duplicate detection is out of scope.

## Core Classes

### AudioLibrary

The main class for managing audio collections.

```java
// Create from directory
AudioLibrary library = new AudioLibrary(new File("/path/to/samples"), 44100);

// Analyze all files
library.refresh().thenRun(() -> {
    // Analysis complete
});

// Get details by identifier
WaveDetails details = library.get(identifier);

// Resolve identifier to file path
WaveDataProvider provider = library.find(identifier);
String filePath = provider.getKey();

// Or, equivalently, ask the library for the file backing the identifier
File file = library.fileFor(identifier);
```

**Internal data structures:**
- `identifiers` map: key (file path) → identifier (MD5 hash)
- `records` (`LibraryRecords`): the stored `WaveDetails` (the backing store, or a bounded `DetailsCache` keyed by identifier), the persistence index, and every write to them, each made under its record's lock
- `completeIdentifiers`: a `CompleteIdentifierSet` (an `AbstractSet<String>`) that is the authoritative record of which identifiers have complete data (freqData + featureData) for the current embedding model; it is thread-safe so the analysis worker can add entries while callers scan it. Multi-channel frequency data stored in an older layout (`WaveDetails.isFrequencyLayoutCurrent()` is false, see `WaveDetails.FREQUENCY_LAYOUT_VERSION`) is treated as incomplete and recomputed from the file.
- `files`: a `LibraryFiles`, holding the file tree the library is rooted in and the `ContentIndex` mapping each identifier to every recorded path for that content; `refresh()` rebuilds the index during its tree walk via `LibraryFiles.rescan` (see [Resolving Identifiers to Files](#resolving-identifiers-to-files))
- `jobs`: a `WaveDetailsJobQueue`, the single background worker that runs analysis jobs highest priority first and backs `getProgress()` and `stop(timeout)`

**Stopping:** `library.stop(timeout)` clears the queue, resumes a paused worker, shuts the
analysis executor down and waits up to `timeout` seconds; if the job in flight has not
finished it interrupts the worker and waits that long again. The store is flushed either
way. It returns `false` when the worker may still be running — a job that ignored the
interrupt may still write a record, so the store must be kept open in that case.

### WaveDataProvider

Interface for audio data sources. Key methods:

| Method | Returns | Description |
|--------|---------|-------------|
| `getKey()` | File path | Location of the audio source |
| `getIdentifier()` | MD5 hash | Content-based identifier |
| `get()` | WaveData | The actual audio data |
| `getSampleRate()` | int | Native sample rate |

**Implementations:**
- `FileWaveDataProvider` - Loads from WAV files
- `DelegateWaveDataProvider` - Extracts a slice of another provider
- `SupplierWaveDataProvider` - Wraps a supplier function

### WaveDetails

Stores analyzed metadata for an audio sample:

- Basic metadata (sample rate, channels, frame count)
- Frequency analysis data (FFT results)
- Feature data (for similarity computation)
- Pre-computed similarity scores to other samples
- Tag sets (`WaveTags`) keyed by `TagModelVersion` — the tagging model and the
  vocabulary version — so tags from a new model or vocabulary revision sit beside
  older ones until they are deliberately cleaned up

The raw PCM audio is held by `WaveDetails.getData()` only when the sample
was loaded or computed; for sidecar files written by
`AudioLibraryPersistence.saveWaveDetails` the audio is *not* embedded (the
file sits beside the WAV it describes), and `loadWaveDetails` returns a
`WaveDetails` whose `getData()` is `null`. Call `releaseData()` to drop a
loaded sample's raw audio when only the analysis is needed — the underlying
memory is destroyed rather than left for the collector, since a decoded
collection reads directly out of the parsed message and would otherwise
keep the entire recording on the heap for the lifetime of the details.

#### Feature data model provenance

Feature data carries provenance: the identifier of the model that produced it.
A `WaveDetails` holds a `WaveFeatures` per model, keyed by model identifier, so
features from a new model sit beside features from an old one. The feature
provider names its model through `WaveDataFeatureProvider.getModelIdentifier()`;
`WaveDetailsFactory` stores each computed analysis under that identifier and
marks it the *active* model. The no-argument `getFeatureData()` and
`getSimilarities()` accessors return the active model's data (or, with no active
model, the single keyed set if only one is present), so similarity graphs,
prototype discovery and the mean-pooled embedding transparently use only the
current model's features and a similarity is never computed across models.
`AudioLibrary.isComplete` and the recompute guard test for the *current* model's
features specifically, so switching to a different model recomputes beside the
old data rather than being blocked by it.

A provider whose earlier features were wrong rather than merely different names
them in `WaveDataFeatureProvider.getReplacedModelIdentifiers()`. They are dropped
when the provider's own features are recorded instead of being kept beside them.

A provider is given audio at the library's sample rate, which need not be the
`getAudioSampleRate()` its model expects. `WaveData.atRate(rate, maxFrames)` converts
it, on the device and with the content a lower rate cannot hold filtered out;
`AutoEncoderFeatureProvider` does so itself.

The `featureData`/`feature*`/`similarities` fields remain as the **legacy
unkeyed slot** — the data an older application wrote with no provenance —
reachable through the `getLegacyFeature*`/`getLegacySimilarities` accessors used
by the persistence layer and the cleanup accounting.

#### Similarity versions

A stored similarity map (the legacy map and each feature set's map) is written with
`WaveDetailsFactory.SIMILARITY_VERSION`, the version of the rule that turns two feature
analyses into a score. `ProtobufWaveDetailsStore.decode` loads a map only when its version
is the current one; a map from an earlier rule (or written before the version was
recorded, which reads as `0`) is dropped without asking, whether the record comes from
the store, a legacy library file or a migration. Its scores are recomputed when they are
next needed, so scores from two rules are never ranked side by side. The version is
increased whenever the rule changes the score a pair of analyses gets.

`AudioLibrary.otherModelFeatures()` reports how much feature data belongs to
models other than the current one (an item count and byte total, including the
legacy slot) and offers a `WaveFeatureCleanup.remove()` that deletes exactly
that data and re-persists the kept model. Both `WaveFeatureCleanup` and
`LegacyLibraryMigrator.Result` implement `LibraryCleanup`, so each describes,
sizes (`isPresent()`, `totalBytes()`) and deletes (`remove()`) its own data and
an application can offer any mix of them through one prompt. `WaveFeatures` is `Destroyable`, and the
per-item `WaveDetails.removeOtherModelFeatures` destroys each discarded feature
set and the legacy slot's tensor, so the bytes the report counts are released
from native (potentially GPU) memory immediately rather than merely
unreferenced — the same deterministic release `releaseData()` performs for the
raw samples. Do not run the cleanup while anything still reads the discarded
tensors.

#### Descriptive tags

Tags are computed by a `WaveTagProvider`, the tagging counterpart of
`WaveDataFeatureProvider`: the application implements it over its tagging model and
vocabulary, and registers it with `WaveDetailsFactory.setTagProvider(...)`. The provider
names its `(tagging model, vocabulary version)` key through `getTagVersion()`, and
`WaveDetailsFactory.forExisting` calls its `tag(details)` on the same background pass that
computes features, only for a sample with audio that carries no tags under that version.
So a sample is tagged once per version, and a new model or vocabulary revision is
recomputed just as a new feature model is.

**Short clips.** Both providers declare a minimum analysis length:
`WaveDataFeatureProvider.getMinimumAnalysisFrames()` is the smallest input that yields one
valid feature frame (for an autoencoder, its downsampling ratio, never its maximum duration),
and `WaveTagProvider.getMinimumAnalysisFrames(sampleRate)` is the shortest clip the tagging
model can score. `forExisting` pads a clip below a minimum with trailing silence for that
analysis alone, passes any longer clip through unpadded, and releases the padded copy as soon
as the analysis returns (`WaveData.withMinimumFrames`, handing the padded audio to
`WaveTagProvider.tag(details, audio)` so the sample's own stored audio is never swapped out).
Without the tagger's minimum, a sound shorter than one CLAP analysis window (about
1,411 frames at 44.1 kHz) was never tagged, so it was never complete and was re-analysed at
every launch.

With a tag provider configured, `AudioLibrary.isComplete` also requires current-version
tags, and a library with no feature provider is satisfied by those tags in place of
feature vectors (a tag-only library). The store's validated marker records the feature
model, the tag version and the key/tempo estimator versions together
(`WaveDetailsStore.setValidatedModel(model, tagVersion, keyVersion, tempoVersion, ...)`,
read back as one snapshot by `getValidatedAnalysisVersions()`), so
`AudioLibrary.isReanalysisNeeded()` reports a re-analysis when any configured one has changed,
including when tagging is first enabled over a library that predates it.

#### Instrument/type, key, tempo and origin

Besides tags, a `WaveDetails` carries optional descriptive metadata, each piece absent
(`null`, or for origins an empty list) until something writes it:

| Attribute | Java value type | Written by |
|---|---|---|
| Instrument/type | `InstrumentClassification(label, confidence, classifierIdentifier)` | a classifier, or a user correction |
| Musical key | `MusicalKey(system, tonicClass, scaleShape, confidence)` — a pitch system, a tonic pitch class, and a scale shape | a key estimator, or a user correction |
| Tempo | `Tempo(bpm, confidence)` | a tempo estimator, or a user correction |
| Origins | `SampleOrigins` (`getOrigins()`): every `SampleOrigin(sourceName, packName, sourceUrl)` the content was obtained from, first recorded first | the importer, through `AudioLibrary.getOrigins()` (`LibraryOrigins.record`) |

**Computed versus user values.** Instrument, key and tempo each hold two independent
slots in an `OverridableValue`: a *computed* slot that background analysis writes
(`setComputedKey`, `setComputedTempo`, `setComputedInstrument`) and a *user correction*
slot that only an explicit correction writes (`setKeyCorrection`, `setKeyOverride`,
`setKeyOverrideNone`, ...). The correction is a `ValueOption`: a value, or none when the
person states there is no key, tempo or type (see
[Corrections](KEY_TEMPO_ESTIMATION.md#corrections)). The resolved
accessors (`getKey()`, `getTempo()`, `getInstrument()`) return the correction when present
(`null` for a correction to none), otherwise the computed value, and `isKeyUserSet()` etc.
report which slot won. Analysis
has no way to reach the override slot, so re-analysis can never overwrite a person's
correction, and the machine estimate is kept beside the correction for re-estimation or
comparison.

**Conventions.** Confidences are documented to lie in [0, 1] (not enforced) and describe
an estimate, so a user-set value leaves `confidence` (and an instrument's classifier
identifier) `null`. A key is `(system, tonic pitch class, scale shape, confidence)`:
its tonic is a pitch class within one period of the pitch system — octave-free and
spelling-free — not a key signature, and its mode is a `ScaleShape` (an interval pattern)
rather than a fixed major/minor enum. Display names (and the C♯-versus-D♭ enharmonic
choice) are a separate, display-time `KeyNaming` layer, never stored. "No key" is the
absence of a key, never a sentinel; a key whose pitch system is unspecified or unknown to
this build decodes to no key. The computed key and tempo come from the estimators set with
`WaveDetailsFactory.setKeyEstimator`/`setTempoEstimator`; their method, abstention rules and
versioning are described in [Key and Tempo Estimation](KEY_TEMPO_ESTIMATION.md). Instrument/type is a single, correctable label and is a separate
concept from the multi-label, scored tag sets above. An origin is recorded exactly as the
importer supplied it, with no licence assertion, validation or normalisation. Because records
are keyed by content, the same sound obtained from two packs is one record with two origins;
an equal origin is never held twice. An origin recorded for content that has no record yet is
held pending and written into the record when analysis first creates it (durably, when the
store `persistsPendingOrigins()`).

### AudioLibraryPersistence

Handles saving/loading library data to Protocol Buffer format.

```java
// Save library to protobuf
AudioLibraryPersistence.saveLibrary(library, "/path/to/data/library");
// Creates: library_0.bin, library_1.bin, etc.

// Load library from protobuf + file tree
AudioLibrary library = new AudioLibrary(new File("/path/to/samples"), 44100);
AudioLibraryPersistence.loadLibrary(library, "/path/to/data/library");
```

## Common Operations

### Loading Pre-computed Data with File Paths

When loading from protobuf, you need BOTH the protobuf data AND a file tree to resolve file paths:

```java
// 1. Create library with file tree
AudioLibrary library = new AudioLibrary(new File("/path/to/samples"), 44100);

// 2. Load pre-computed data from protobuf
AudioLibraryPersistence.loadLibrary(library, "/path/to/data/library");

// 3. Now you can resolve identifiers to file paths
library.allDetails().forEach(details -> {
    String identifier = details.getIdentifier();

    // Find the provider in the file tree
    WaveDataProvider provider = library.find(identifier);

    if (provider != null) {
        String filePath = provider.getKey();
        System.out.println(filePath + ": " + details.getFrameCount() + " frames");
    }
});
```

### Resolving Identifiers to Files

When only the backing file is needed, `AudioLibrary.fileFor(identifier)` returns
it directly. The search goes by content identifier, not filename, so a sample
can be renamed for display without anything that references it having to know
the name. The result is `null` when the identifier is blank, unknown, or names
a file that is no longer present.

```java
File file = library.fileFor(identifier);
if (file != null) {
    System.out.println("Backing file: " + file.getAbsolutePath());
}
```

The `fileFor` path consults a `ContentIndex` the library holds; the index is
populated by `indexFiles()` and by the tree-refresh path, so resolving an
identifier that has been seen before does not walk the tree. Call `indexFiles`
to force the index to reflect the entire tree at once — useful before a batch
of lookups that have not yet populated the index:

```java
// Walk the tree once and cache every identifier → file mapping.
int indexed = library.indexFiles();

// Resolve through the index alone; never searches the tree.
File fast = library.indexedFileFor(identifier);

// How many identifiers the index currently holds; -1 means none.
int count = library.getIndexedFileCount();

// Generation counter; compare against the value held when a derivation was
// made to see whether the library has moved on. Increments every time the
// index is replaced — by indexFiles(), by clearFileIndex(), and by the
// tree-refresh path — and when indexFile(File) changes what an identifier
// resolves to (recording a further copy of indexed content does not count).
// A file returned by indexedFileFor and since deleted (or restored) on disk
// also counts, and is noticed when the generation is next read. A change to
// getContentGroups() alone does not count; read those again when needed.
long generation = library.getIndexGeneration();

// Drop the index, returning fileFor() to walking the tree for every call
// it has not already cached.
library.clearFileIndex();
```

`indexedFileFor` exists for callers that cannot afford to search the tree —
a caller being asked which directory a group belongs to cannot search the
tree, because building the group directory depends on which groups belong in
it, and that depends on where each group's members are. The index is rebuilt
whenever the tree is refreshed, so callers that need the shortcut and the
ordinary `fileFor` path see the same answers for any identifier the tree
holds.

### Looking Up Stored Details for a File

`library.getStoredDetailsForFile(path)` returns the details the library already holds
for a file's content, and never starts an analysis: a file that has not been analysed,
or cannot be read, gives an empty result. The `getDetailsForFile` family submits a job
for missing details instead. Identifying a file reads it the first time its path is
seen, so an interactive application calls either off its event thread.

A caller finished with a record it was given calls `library.release(details)`. The library
frees the record's native memory only when no one else can still be using it, so callers
never decide that themselves.

### Computing Similarities

```java
// Get similarities for a specific sample
Map<String, Double> similarities = library.getSimilarities(details);

// Similarities are stored bidirectionally
// If A is similar to B, both A.getSimilarities() and B.getSimilarities()
// will contain the relationship
```

`SimilaritySearch` (`org.almostrealism.audio.similarity`) is where the scoring
itself lives. `library.computeSimilarities(details)` scores one item against every
complete item of the library, which for a store-backed library larger than its
memory budget decodes the whole store on each call. When only the closest matches
are needed, `library.getNearestSimilarities(details, candidates, excluded)` instead
takes the nearest items from the store's nearest-neighbor index
(`WaveDetailsStore.searchNeighbors(details, model, count)`) and computes the exact
similarity for those alone. The index ranks by the two things the exact score is made
of: the mean-pooled embedding of the frames an item sounds for, leaving out the
silence that pads a short item to the clip its features were computed over, and the
ratio of the two lengths. The narrowing is best
effort, not a guaranteed bound: without a store, without an embedding for the
current model, or while the index covers less than `NEIGHBOR_INDEX_COVERAGE` of the
complete items, it falls back to scoring every non-excluded complete item so no item
is left out merely because it has not been indexed yet.

### Building a Similarity Graph

```java
// Create graph from library (nodes are lightweight SimilarityNode instances,
// not full WaveDetails — only identifier + similarity map are retained)
AudioSimilarityGraph graph = library.toSimilarityGraph();

// Or from a collection of WaveDetails (constructor extracts lightweight nodes)
AudioSimilarityGraph graph = new AudioSimilarityGraph(detailsList);

// Use with graph algorithms (graph implements IndexedGraph<SimilarityNode>)
int[] communities = CommunityDetection.louvain(graph, 1.0);
double[] ranks = GraphCentrality.pageRank(graph, 0.85, 50);

// Access node identifiers from the graph
SimilarityNode node = graph.nodeAt(index);
String identifier = node.getIdentifier();
```

### Building a Similarity Map

```java
// Place every complete sample in 3D so that similar samples sit near each other
SimilarityLayout layout = library.toSimilarityLayout(3);
int row = layout.indexOf(identifier);         // -1 when the sample was not placed
double x = layout.coordinate(row, 0);         // every axis lies in [-1, 1]
List<String> unplaced = layout.getUnplaced(); // embeddings of another width
layout.destroy();
```

`SimilarityLayout` (`org.almostrealism.audio.similarity`) scales each sample's mean-pooled
embedding to unit length and projects it onto its leading principal components
(`PrincipalComponents` in `ar-stats`). Samples with no features for the current model are left
out. The projection keeps only the directions of greatest variation, so nearness on the map
suggests similarity without proving it, and the axes have no fixed meaning; see the class
Javadoc for the distortions.

## Protobuf Schema

The library data is stored in `AudioLibraryData` protobuf messages:

```protobuf
message AudioLibraryData {
  map<string, WaveDetailData> info = 1;  // identifier -> details
}

message WaveDetailData {
  optional string identifier = 18;       // MD5 content hash
  int32 sample_rate = 2;
  int32 channel_count = 3;
  int32 frame_count = 4;
  CollectionData freq_data = 10;         // FFT results
  CollectionData feature_data = 16;      // Legacy unkeyed feature vectors
  map<string, double> similarities = 11; // Legacy unkeyed similarities
  repeated FeatureSet feature_sets = 21; // Model-keyed feature analyses
  repeated TagSet tag_sets = 22;         // Tags keyed by (model, vocabulary version)
  int32 freq_layout_version = 23;        // WaveDetails.FREQUENCY_LAYOUT_VERSION; 0 = unrecorded
  optional InstrumentEstimate instrument = 24; // computed + user InstrumentClassification
  optional KeyEstimate key = 25;         // computed + user MusicalKey
  optional TempoEstimate tempo = 26;     // computed + user TempoValue
  repeated SampleOrigin origins = 27;    // source_name, pack_name, source_url; first recorded first
  string key_estimator_version = 28;     // KeyEstimator version the computed key came from
  string tempo_estimator_version = 29;   // TempoEstimator version the computed tempo came from
  int64 history = 30;                    // changes when the record is replaced wholesale; 0 = never
  int32 similarity_version = 31;         // similarity rule of `similarities`; 0 = unrecorded
}

message KeyEstimate {                    // InstrumentEstimate has the same oneof, without a revision
  optional MusicalKey computed = 1;      // written by analysis
  oneof correction {                     // written only by a user correction
    MusicalKey user = 2;                 //   a key
    NoValue none = 3;                    //   the person stated there is no key
  }
  int32 correction_revision = 4;         // advances on every change to the correction
}

message TempoEstimate {
  optional TempoValue computed = 1;
  optional TempoValue user = 2;          // TempoValue holds oneof measure { bpm, none }
  int32 correction_revision = 3;
}

message MusicalKey {
  PitchSystem system = 1;                // top-level enum; shared with KeyPositionData
  int32 tonic = 2;                       // tonic PITCH CLASS in [0, period); 0 = C for WESTERN_CHROMATIC
  optional ScaleReference scale = 3;     // mode as a shape (intervals authoritative, name advisory)
  optional double confidence = 4;        // unset for a user correction
}

message ScaleReference {
  repeated int32 intervals = 1;          // step sizes from the tonic, in system steps
  optional string name = 2;              // advisory label, e.g. "major"/"minor"
}

message TagSet {
  string model_identifier = 1;
  string vocabulary_version = 2;
  map<string, double> tags = 3;          // label -> score
}

message FeatureSet {
  string model_identifier = 1;           // Provenance: the producing model
  CollectionData feature_data = 6;
  map<string, double> similarities = 7;
  int32 similarity_version = 8;          // similarity rule of `similarities`; 0 = unrecorded
  // (plus feature_sample_rate/channel_count/bin_count/frame_count)
}
```

**Note:** The protobuf does NOT store file paths. File paths are resolved at runtime by matching identifiers against the file tree.

### Feature provenance and backward compatibility

`feature_sets` (field 21) is additive. The legacy fields 11 and 12–16 are left
exactly where they are and are preserved verbatim on every round-trip;
`ProtobufWaveDetailsStore.encode`/`decode` is the single serialization point (also
used by the legacy `AudioLibraryPersistence` batch files), encoding each `WaveFeatures` into a
`FeatureSet` while writing the legacy fields from the legacy slot unchanged.

A previous release reads only fields 11 and 12–16; proto3 forward compatibility
means it parses a `WaveDetailData` carrying `feature_sets` without error and
ignores them, and because the new code never overwrites the legacy fields, an
older application keeps reading its own features unchanged. `encode` builds a
*fresh* `WaveDetailData` rather than merging the original message, so when a
previous release re-saves an item it drops the `feature_sets` it never loaded.
This is acceptable: the keyed data is derived, recomputable feature data (the
cost of the loss is recomputation on the next launch of the newer application),
while the legacy unkeyed slot the old release understands survives intact.

### Sample metadata and backward compatibility

The instrument, key, tempo and origin fields (24–27) are additive in the same way: a
record written before they existed decodes with all four absent, and an earlier release
reads a record carrying them without error. The re-save caveat above applies with a
harder consequence, however. The computed slots are recomputable, but a **user
correction** and the **origins** are not: if an earlier release re-saves a record (for
example after its own background analysis touches it), it drops those fields for good.
This loss on a downgrade-and-resave is accepted; within a release that knows the fields,
every write goes through `ProtobufWaveDetailsStore.encode`, so nothing is lost.
`AudioLayerGroupPersistence.extractChannels` copies the message with `toBuilder()` and so
carries the fields into a channel-subset copy unchanged.

## Importing Sample Packs

A ZIP archive of samples — a sample pack — is imported through `SamplePackArchive`,
which expands the archive into a destination directory inside the library, places
every supported audio file, indexes it by content and queues it for analysis
through the library's existing path. The archive is never stored as a library item.

`SamplePackArchive` is a specialization of the general-purpose archive layer in
`org.almostrealism.io.archive` (`ar-io`): `Archive` owns the ZIP central-directory
reading and the safe streaming extraction engine, and `SamplePackArchive` teaches
that engine what a sample pack is — which entries are audio the library reads, how
a streamed file is validated as a WAV, and how content already in the library is
recognised — then runs the audio-side indexing and analysis once the files are
placed.

```java
SamplePackArchive archive = new SamplePackArchive(Paths.get("/downloads/MyPack.zip"));
PackImportReport report = archive.importInto(library, Paths.get("Packs/MyPack"));
report.analysis().join(); // optional: wait for the queued analysis to finish
```

A relative destination is resolved against the library root; an absolute one is
used as given, and in both cases it must lie inside the library root or the call
throws `IllegalArgumentException`. The archive's own folder structure is kept
exactly — no level is added or stripped.

`importInto(library, destination, source, limits)` also records where every imported and
already-present sample came from, through `LibraryOrigins.record`: the given
`SampleOrigin`, with its pack name taken from the archive when the source leaves it `null`
(`originFor`). Origins are recorded before analysis is queued, so a sample with no record yet
receives its origin when analysis creates the record. A sample already present from another
pack keeps its earlier origin first and gains this one. The overloads without a source record
no origin.

### The report

`PackImportReport` records the fate of every entry, split into three lists, plus
an `analysis` future that completes once the imported and already-present samples
have been analysed:

- `imported` — entries placed as new files (`reason == null`, with `file` and
  `identifier` set).
- `skipped` — `UNSUPPORTED_FORMAT` (not a `.wav`), `METADATA` (`__MACOSX`,
  `.DS_Store`, AppleDouble, `Thumbs.db`, `desktop.ini`), and `ALREADY_PRESENT`
  (content already in the library or earlier in this archive — `file` points at
  the existing file).
- `rejected` — `UNSAFE_PATH`, `ABSOLUTE_PATH`, `SYMLINK`, `DUPLICATE_ENTRY`,
  `PATH_CONFLICT`, `INVALID_CONTENT` (for a sample pack, a `.wav` whose bytes are
  not a readable WAV), `CORRUPT_ENTRY`, and on an abort the entry at which it
  stopped.

`unrecorded` lists the imported and already-present entries whose origin could not be
recorded (`originsRecorded()` is `false` when any is). Their files are in the library but they
are not queued for analysis; the import should be reported as failed, and importing the
archive again records the origin.

The `outcome` is `COMPLETED` when every entry was examined on its own merits, or
`ABORTED` when an archive-level problem (a limit, a destination I/O failure, or
interruption) rolled the whole import back. On `ABORTED`, `imported` is empty
because the placed files were removed, while `skipped` and `rejected` still
describe what was examined before the abort.

### Safety and limits

Entry paths are checked for zip-slip, absolute names and pre-existing symlinks in
the destination; symbolic-link, encrypted and duplicate-name entries are rejected
from the archive's central directory before any data is read; and
`org.almostrealism.io.archive.ArchiveLimits` bounds the import. `ArchiveLimits.DEFAULT`
allows 10 000 entries, 8 GiB expanded in total, 2 GiB per entry and a 100:1
compression ratio; derive a variant with the `with…` copies and pass it to
`importInto`. A limit breach aborts and rolls back. These defences live in the
general `Archive` layer, so any archive extraction gets them, not only sample-pack
import.

### Re-import is idempotent

Every entry is identified by the MD5 of its bytes — the library's own content
identifier — as it streams. Content already in the library, or earlier in the same
archive, is skipped as `ALREADY_PRESENT` and no file is written. Re-importing the
same archive, into the same destination or another, therefore places nothing new
and adds no records; the report points each entry at the existing file.

## File Organization

```
audio/
├── src/main/java/org/almostrealism/audio/
│   ├── AudioLibrary.java              # Main library class
│   ├── SamplePackArchive.java         # ZIP sample-pack import (extends ar-io Archive)
│   ├── PackImportReport.java          # Import result (wraps ar-io ArchiveReport)
│   ├── analysis/
│   │   ├── KeyEstimator.java          # Key estimation from chroma
│   │   ├── KeyProfile.java            # Probe-tone key profiles
│   │   └── TempoEstimator.java        # Tempo estimation from onset periodicity
│   ├── data/
│   │   ├── WaveDataProvider.java      # Provider interface
│   │   ├── FileWaveDataProvider.java  # File-based provider
│   │   ├── WaveDetails.java           # Analyzed metadata
│   │   ├── WaveDetailsFactory.java    # Creates WaveDetails
│   │   ├── WaveDetailsJobQueue.java   # Background analysis worker
│   │   ├── WaveDetailsStore.java      # Details store interface
│   │   └── ContentIndex.java          # Identifier → recorded paths (ContentGroups)
│   └── similarity/
│       ├── AudioSimilarityGraph.java  # Graph adapter (IndexedGraph<SimilarityNode>)
│       ├── SimilarityLayout.java      # Low-dimensional similarity map (PCA of embeddings)
│       ├── SimilarityNode.java        # Lightweight node: identifier + similarities only
│       └── SimilaritySearch.java      # Scores an item against all / the nearest items

compose/
├── src/main/proto/
│   └── audio.proto                    # Protobuf schema
└── src/main/java/org/almostrealism/studio/persistence/
    ├── AudioLibraryPersistence.java   # Save/load to protobuf
    └── LibraryDestination.java        # File path management
```

## See Also

- `SimilaritySearch` - Scores one item against all of the library, or against only its nearest items
- `AudioSimilarityGraph` - Graph adapter for similarity algorithms
- `CommunityDetection` - Louvain clustering algorithm
- `GraphCentrality` - PageRank and other centrality measures
