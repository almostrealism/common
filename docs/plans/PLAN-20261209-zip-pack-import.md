---
status: in-progress
created: 2026-12-09
closed:
tracker: [a51e22b8-dac4-4318-8d38-de51c2a04637]
---

> **Implementation status.** Phases 1–3 (shared predicates, the archive catalogue
> and safety rules, and import without origins) and phase 5 (documentation) are
> implemented and tested in `engine/audio`. Phase 4 (recording the origin) remains
> outstanding because it depends on the `SampleOrigin` metadata model, which is not
> yet on this branch; it adds a `SampleOrigin` overload and changes no existing
> signature, so it can land once that migration merges.
>
> **Update — phase 4 implemented (2026-12-12).** The companion-store plan added
> `importInto(library, destination, SampleOrigin source, ArchiveLimits)`. Each extracted
> and already-present entry has its origin (the given source, with the archive's base
> name as pack name when the source names none) recorded through
> `AudioLibrary.getOrigins().record` before analysis is queued; an entry whose origin cannot be
> recorded is reported in `PackImportReport.unrecorded()` and not analysed, so the caller
> treats it as failed and retries. One change from §11: a record
> keeps **every** origin rather than the first one only (`WaveDetails.getOrigins()`), so
> the same sound in two packs is found under either; tested by
> `SamplePackArchiveOriginTest`.
>
> **Update — general-purpose archive layer.** Following review, the content-neutral
> ZIP reading and safe-extraction engine was extracted out of `engine/audio` into a
> general layer, `org.almostrealism.io.archive` in `ar-io`: `Archive` (catalogue read
> plus the `Archive.Extraction` engine), `ArchiveEntry`, `ArchiveLimits` and
> `ArchiveReport`. `SamplePackArchive` is now a specialization of `Archive` whose
> `PackImport extends Archive.Extraction` supplies the audio hooks (accept `.wav`,
> validate the WAV header, deduplicate against the library). The general report names
> its content-rejection reason `INVALID_CONTENT` (the audio meaning is "not a readable
> WAV"), and the staging-directory prefix is `.archive-extract-`; the `D1`/§3 text
> below predates this move.

# ZIP-aware import of sample-pack archives into the audio library

**Tracker task:** `a51e22b8`, *ZIP-aware import of sample-pack archives into the audio library*.
**Blocked by:** `402150fe`, *Extend the audio sample record with … an optional origin*. That task
is planned in `docs/plans/PLAN-20261209-sample-metadata-model.md` on branch
`project/sample-metadata-model`, and this plan uses its origin design (§5).
**Release:** the Common release under development (the version in the root `pom.xml`).

This plan covers the import boundary only. The expansion, the safety work and the import plumbing
(phases 1 to 3 in §11) do not depend on `402150fe` and can land first. Writing the origin (phase 4)
waits for that migration to merge.

---

## 1. Outcome and decisions

When this task is done, a caller can hand the audio library a ZIP archive, normally a sample pack,
together with a destination directory inside the library and an optional source description. The
call then:

- expands the archive into that destination **one entry at a time, streaming**, and keeps the
  archive's own folder structure;
- places every supported audio file in the library tree, indexes it by content, and queues it for
  analysis through the path the library already uses;
- records each sample's **origin** once analysis has produced its record. The origin is the pack
  name (by default the archive's file name) plus any source name and URL the caller supplied;
- returns a **report** that lists what was **imported**, **skipped** (unsupported formats, OS
  metadata, content already in the library) and **rejected** (unsafe paths, symlinks, path
  conflicts, unreadable audio);
- never stores the archive itself as a library item;
- is **idempotent**. Importing the same archive again places no new files and adds no records,
  because every entry is matched by content identity first.

The decisions, each expanded later:

- **D1: the archive is the subject.** A new `SamplePackArchive` type in `org.almostrealism.audio`
  owns `importInto(AudioLibrary, Path destination, …)`. `AudioLibrary.java` is exactly at the
  checkstyle hard limit (1600 lines) and cannot take any more code. The importer also needs nothing
  from the library beyond its existing public API (§3). The archive is the new concept here: its
  entries, their paths and their limits are the archive's state. That makes it a type and not a
  helper class.
- **D2: `java.util.zip.ZipFile`, plus a small central-directory read of our own.** `ZipFile`
  reads the central directory and streams each entry through an inflater, so the archive is never
  loaded into memory. The JDK exposes no unix mode bits, and `ar-audio` has no commons-compress
  (the pom must not change). So the archive reads the external attributes from the central
  directory itself to recognise symlink entries (§6.2).
- **D3: two phases, expand then commit.** Phase A streams every entry into a staging area, decides
  what happens to each one, and moves accepted files into place. Phase B indexes those files and
  submits them for analysis. Any archive-level abort (a limit or a destination I/O failure) happens
  in phase A, before the library has recorded anything. Rollback therefore only has to delete the
  files and directories this import created (§7.6).
- **D4: entry-level problems reject the entry, archive-level problems abort the import.** An unsafe
  path, a symlink, a path conflict or an unreadable WAV is reported against that entry, and the
  import carries on with the next one. Exceeding a limit, running out of disk space or being
  interrupted rolls back the whole import and reports it as aborted. Nothing half-imported remains.
- **D5: content identity decides "already present".** Every entry is hashed (MD5, the library's
  identifier) while it streams to staging. If the library or this archive already holds that
  content, the entry is skipped as `ALREADY_PRESENT` and no file is written. This follows the
  precedent of `AudioLayerGroupLibrary.stripAndStoreLayer`.
- **D6 (superseded; see the phase 4 update at the top): the origin is attached after analysis, and
  the first origin wins.** As implemented, origins are recorded before analysis and a record keeps
  every origin. The original reasoning follows. Writing a skeleton
  record before analysis looks simpler, but it is unsafe (§5.3). The origin is set when the
  analysed record exists. A record that already has an origin keeps it, which matches the "one
  optional origin" answer in the metadata plan.
- **D7: supported means what the library tree reads.** The test for "is this an audio file the
  library reads" moves out of `FileWaveDataProviderNode.get()` into a static predicate on that same
  type, so the tree and the importer cannot disagree. Unsupported entries are counted and named in
  the report. They are not failures, and they are not expanded.

---

## 2. Survey: how files enter the library today

- **`AudioLibrary`** (`engine/audio/.../audio/AudioLibrary.java`) does not copy anything. It
  analyses whatever its `FileWaveDataProviderTree` exposes. `refresh()` walks the tree, records
  every provider's identifier in the `ContentIndex` (`fileIndex`), and queues analysis for anything
  that is not in `completeIdentifiers`. `getDetailsForFile(path, priority)`,
  `getDetailsForFileAwait(path, persistent)` and their variants analyse a single file on demand.
  `indexFile(File)` puts one file into the content index straight away, so a content lookup finds
  it before the next refresh. `include` and `persist` write a `WaveDetails` to the store or cache,
  and `remove` undoes them.
- **Identity.** `WaveDataProvider.getIdentifier()` for a file is the MD5 hex of its bytes
  (`FileWaveDataProvider.getIdentifier`, which uses commons-codec `DigestUtils.md5Hex`). It is
  cached in a static path-to-identifier map that nothing invalidates (§10, risk R3). `getKey()` is
  the path. Records are keyed by identifier, so the same audio under two paths is one record.
- **`ContentIndex`** (`engine/audio/.../audio/data/ContentIndex.java`) maps identifiers to files.
  `put` keeps an existing mapping while its file still exists and replaces a stale one. `fileFor`
  answers only from the index and never searches.
- **`AudioLibrary.fileFor(identifier)`** asks the index and falls back to a full walk of the tree
  (`find`). A walk per entry would be quadratic for a pack. The importer therefore calls
  `indexFiles()` once and then uses `indexedFileFor` (§8).
- **The tree.** `FileWaveDataProviderNode` lists a directory and returns a `FileWaveDataProvider`
  for a leaf only when the last four characters of the name contain `wav` or `WAV`. It skips
  `.DS_Store`, and it throws on a name shorter than four characters (the `substring` call). Hidden
  directories are not skipped. `FileWaveDataProviderFilter` and other trees implement the same
  `FileWaveDataProviderTree` interface, and `getRoot().getResourcePath()` gives the root directory.
- **The one existing import path** is `AudioLayerGroupLibrary.stripAndStoreLayer` in
  `studio/compose`. It hashes the source, reuses the library's file when `library.fileFor(md5)`
  already has that content, refuses to overwrite a target that holds different content, copies with
  `Files.copy`, analyses through `getDetailsForFileAwait(…, true)`, and on failure rolls back the
  files and store ids it added. This plan keeps its dedup and no-overwrite rules, and avoids the
  blocking per-file analysis (§5).
- **No ZIP handling exists** in `engine/audio` or `studio`. `ar-audio` depends on `ar-utils`,
  commons-codec and junit, so the JDK is the only ZIP reader available.
- **The `smpl`-chunk sampler-metadata work is already on master**, and this branch already carries
  it: the MIDI unity-note write in `engine/audio/.../audio/WavFile.java` and
  `engine/audio/.../audio/data/WaveData.java`. It added `SamplerInfo` overloads —
  `WavFile.newWavFile(…, SamplerInfo)`, `WaveData.save(File, int rootNote)` and
  `WaveData.save(File, WavFile.SamplerInfo)` — alongside the plain signatures. **This plan edits
  neither file.** Tests call the plain `WavFile.newWavFile(file, numChannels, numFrames, validBits,
  sampleRate)` / `WaveData.save(File)` API, which is unchanged, to write fixture WAVs. They only
  call it, so there is no conflict with that work.

---

## 3. The API

All new types live in `engine/audio`, package `org.almostrealism.audio`, next to `AudioLibrary`
and `LibraryCleanup`.

```java
/** A ZIP archive of samples (a sample pack) that can be imported into an AudioLibrary. */
public class SamplePackArchive {
	public SamplePackArchive(Path archive);

	/** The pack name: the archive's file name without its ".zip" extension. */
	public String getPackName();

	/** The archive's entries as its central directory lists them (§6.2). */
	public List<ArchiveEntry> entries() throws IOException;

	/** Imports with the default limits and no source. */
	public PackImportReport importInto(AudioLibrary library, Path destination) throws IOException;

	/** Imports with caller-set limits (phase 3). */
	public PackImportReport importInto(AudioLibrary library, Path destination,
									   ArchiveLimits limits) throws IOException;

	/** Imports and records an origin; source may be null (phase 4, after 402150fe). */
	public PackImportReport importInto(AudioLibrary library, Path destination,
									   SampleOrigin source, ArchiveLimits limits) throws IOException;
}
```

- **Archive in.** A `Path` to a ZIP file on disk. A caller that only has a stream (for example a
  download) writes it to a temporary file first. `ZipFile` needs random access, and a stream cannot
  be checked against the central directory (§6.2).
- **Destination inside the library.** A relative destination is resolved against the library root
  (`library.getRoot().getResourcePath()`). An absolute one is used as given. In both cases the real
  path of the destination, or of its nearest existing ancestor, must lie inside the real path of
  the library root, otherwise the call throws `IllegalArgumentException` before reading anything.
  The destination is created if it is missing, and this import records that it did so, for
  rollback.
- **Optional caller-supplied source.** A `SampleOrigin` (the record from `402150fe`) carrying a
  `sourceName` and a `sourceUrl`. Its `packName`, when set, overrides the pack name derived from the
  archive. When it is unset, the archive's `getPackName()` is used. A `null` source records just the
  pack name.
- **The report.** `PackImportReport` is the result:

```java
public record PackImportReport(String packName, Path destination, Outcome outcome,
							   List<Entry> imported, List<Entry> skipped, List<Entry> rejected,
							   CompletableFuture<Void> analysis) {
	public enum Outcome { COMPLETED, ABORTED }

	public enum Reason {
		// skipped
		UNSUPPORTED_FORMAT, METADATA, ALREADY_PRESENT,
		// rejected
		UNSAFE_PATH, ABSOLUTE_PATH, SYMLINK, DUPLICATE_ENTRY, PATH_CONFLICT,
		INVALID_CONTENT, CORRUPT_ENTRY,   // INVALID_CONTENT: a .wav whose header cannot be read
		// the entry at which an abort happened
		ENTRY_LIMIT, SIZE_LIMIT, RATIO_LIMIT, IO_FAILURE
	}

	/** One archive entry's fate. file and identifier are null when not applicable. */
	public record Entry(String name, Reason reason, Path file, String identifier) { }
}
```

  - `imported` holds entries placed as new files (`reason == null`, with `file` and `identifier`
    set). `skipped` holds unsupported, metadata and already-present entries. An already-present
    entry's `file` is the existing library file that holds the same content. `rejected` holds unsafe
    or unusable entries, and on `ABORTED` also the entry that triggered the abort.
  - On `ABORTED`, `imported` is empty, because the files were rolled back (§7.6). `skipped` and
    `rejected` still describe what was examined before the abort, so a caller can show why it
    stopped.
  - `analysis` completes once every imported or already-present sample has been analysed, and (from
    phase 4) its origin recorded. It completes exceptionally only if attaching an origin fails.
    That promise constrains where the recovery goes: `getDetailsForFile` returns a future that
    **completes exceptionally** when no details could be computed (an unreadable file gives
    `IllegalStateException("No details could be computed for …")`), and `CompletableFuture.allOf`
    fails if any input fails. So each per-entry chain recovers the **analysis** step with an
    `.exceptionally(…)` (or `handle`) placed **before** the origin is recorded: it logs the analysis
    failure with `warn`, recovers to an empty result, and the origin step then does nothing for that
    entry. The origin step itself is left unguarded, so an origin-attach failure does propagate
    through `allOf` — which is the only way `analysis` completes exceptionally. `computeDetails` has
    already logged an analysis failure by then, and passes it to the library's error listener unless
    it was an `IOException` reading a file. Callers that do not care can ignore the future. Tests
    join it.
  - Directory entries are not reported. They are created as needed (§4).

- **Limits.** `ArchiveLimits` is a record with defaults and `with…` copies (§7.3):

```java
public record ArchiveLimits(int maxEntries, long maxExpandedBytes, long maxEntryBytes,
							int maxCompressionRatio) {
	public static final ArchiveLimits DEFAULT = new ArchiveLimits(10_000, 8L << 30, 2L << 30, 100);
	public ArchiveLimits withMaxEntries(int n) { … }
	// … one with-method per component
}
```

**Exceptions.** `IOException` is thrown only when the archive itself cannot be opened or is not a
ZIP, or when the destination cannot be created. Every outcome that depends on the archive's content
is returned in the report.

---

## 4. Keeping the folder structure

- Each accepted entry lands at `destination.resolve(normalisedEntryPath)`. The archive's structure
  is reproduced exactly: no level is added and none is stripped. A pack whose ZIP has a top-level
  `My Pack/` folder lands at `<destination>/My Pack/…`. A pack whose ZIP is flat lands directly in
  `<destination>/`. Paths are deterministic, and idempotent re-import relies on that (§8).
- Parent directories are created on demand with `Files.createDirectories`. Each directory this
  import creates is recorded in creation order, so rollback can remove it if it is still empty.
- Directory entries (`name.endsWith("/")`) are not materialised on their own. An empty directory in
  an archive therefore produces nothing, because the library has no use for an empty folder.
- Backslash separators, which some Windows tools write against the ZIP specification, are treated
  as `/` before normalisation (§6.1).
- File names are kept as the archive spells them. If two names differ only in case, for example on
  a case-insensitive volume, they collide at placement. The second one is either `ALREADY_PRESENT`
  (same content) or `PATH_CONFLICT` (different content).

---

## 5. Threading the pack name and source into the origin

> **Historical (superseded by the phase 4 update at the top).** §5.1 to §5.5 record the design as
> first planned, against a single-origin model. The implemented contract is different: the record
> keeps every origin in `WaveDetails.getOrigins()` (a `SampleOrigins` set), persisted as
> `repeated SampleOrigin origins = 27` in `WaveDetailData`; there is no `getOrigin()`,
> `setOrigin()` or `hasOrigin()`. Origins are recorded through `AudioLibrary.getOrigins().record`
> before analysis is queued (an origin for content with no record yet is held as a pending origin
> and applied when the record exists), so §5.3 and §5.4 no longer describe the code. Read
> `SamplePackArchive`, `LibraryOrigins` and `LibraryRecordChanges` for the current behaviour.

### 5.1 The origin design used (from `402150fe`)

The metadata plan adds `record SampleOrigin(String sourceName, String packName, String sourceUrl)`
in `org.almostrealism.audio.data`, with `WaveDetails.getOrigin()`, `setOrigin(SampleOrigin)` and
`hasOrigin()`, stored as `WaveDetailData.origin = 27`. Its open question 6 answers "one optional
origin per sample". The origin is recorded verbatim, with no validation and no licence assertion.
This plan only writes it.

**Where "durable" happens.** `SampleOrigin` and the `WaveDetails` accessors live in `engine/audio`,
but `WaveDetailData` is declared in `studio/compose/src/main/proto/audio.proto`. It is encoded by
`AudioLibraryPersistence` and stored through `ProtobufWaveDetailsStore`, both in `studio/compose`.
`ar-audio` depends on neither. `AudioLibrary.persist(details)` hands the record to whatever
`WaveDetailsStore` the library was built with. With no store, which is the case for the
`new AudioLibrary(root, sampleRate)` that `engine/audio` tests use, it only refreshes the
in-memory cache. So an origin survives a reload only through the compose-side store, and pinning
that round-trip is the job of the metadata plan's persistence tests, not of this plan's tests.
This plan's tests check the in-memory record (§9).

### 5.2 How it is written

1. At the start of `importInto`, the effective origin is built once: `new SampleOrigin(
   source == null ? null : source.sourceName(), packNameOrDefault, source == null ? null :
   source.sourceUrl())`.
2. In phase B (§7.6), for each imported or already-present entry, the archive calls
   `library.getDetailsForFile(path, false)`, which is the existing asynchronous analysis path at
   `DEFAULT_PRIORITY`. It first recovers an analysis failure with an `.exceptionally`/`handle` that
   logs it and yields no details (§3), then chains `.thenAccept(details -> record(details, origin))`
   on the recovered future, skipping `record` when there are no details. Because the recovery sits
   before `record`, an origin-attach failure is not swallowed and reaches `report.analysis()`.
3. `record` sets the origin only when `!details.hasOrigin()`, and then calls
   `library.persist(details)`, which writes it to the library's store when it has one, so the
   change survives a reload (§5.1). This is the same call
   `WaveFeatureCleanup` uses after changing a record in place.
4. `report.analysis()` is `CompletableFuture.allOf(...)` over those chains.

An already-present entry still has its origin recorded when its record has none. This is how a
library that held a sample before it was known to come from a pack gains the origin. It is also how
a re-import repairs an origin that was lost (§5.4).

### 5.3 Why not write the origin before analysis

The tempting alternative is to `include` an origin-only `WaveDetails` before analysis, so the
origin is durable at once. **This is unsafe on the current code.** `AudioLibrary.computeDetails`
re-analyses an existing record only when the feature model's features are missing, when
`!isFrequencyLayoutCurrent()`, or when the tags are missing. A skeleton record has
`freqChannelCount == 0`, so `isFrequencyLayoutCurrent()` is `true`. A library with no feature model
and no tag provider would therefore never compute the skeleton's FFT, and the sample would stay
incomplete for good. Fixing that trigger means editing `AudioLibrary`, which has no room for more
code (D1). So origin-after-analysis is the design, and §5.4 covers its one weakness.

### 5.4 The weakness, and how it heals

If the library stops (the application quits) after phase A and before analysis finishes, the files
are in the library but some records have no origin yet. The next `refresh()` analyses those files
without an origin. **Importing the same archive again repairs this**: every entry is
`ALREADY_PRESENT`, and §5.2 step 3 records the missing origins. The plan accepts this weakness for
now and lists a durable alternative as open question Q2.

### 5.5 Before `402150fe` merges

Phases 1 to 3 ship `importInto(library, destination)` and `importInto(library, destination,
limits)`. Without origins, `analysis` completes when the queued analyses do. Phase 4 adds the
`SampleOrigin` overload and the `record` step, and the two earlier overloads then delegate with a
`null` source, so they record the pack name. Phase 4 adds an overload and changes no existing
signature, so landing early costs no API churn.

---

## 6. Safety: paths, absolute names and symlinks

### 6.1 Entry-path normalisation and zip-slip

`ArchiveEntry.resolveWithin(Path destinationReal)` returns either the target path or the reason it
is refused. The rules are applied in this order:

1. **Reject a NUL character** (`\0`) anywhere in the name: `UNSAFE_PATH`.
2. **Treat `\` as `/`.**
3. **Reject absolute names: `ABSOLUTE_PATH`.** This covers a leading `/`, a Windows drive prefix
   (`^[A-Za-z]:`) and a UNC prefix (`//`).
4. **Normalise lexically.** Split on `/`, drop empty and `.` segments, and let `..` pop the
   previous segment. A `..` with nothing left to pop escapes the destination: `UNSAFE_PATH`.
   `a/../b.wav` becomes `b.wav` and is allowed, because it stays inside. `../b.wav` and
   `a/../../b.wav` are rejected.
5. **Check containment on the resolved path.** `destinationReal.resolve(rel).normalize()` must
   `startsWith(destinationReal)`. Step 4 already guarantees this. The check is repeated so a future
   change to step 4 cannot quietly open a hole.
6. **Check containment on the real path after `createDirectories`.** The parent directory's
   `toRealPath()` must `startsWith(destinationReal)`. This defeats a symlink that **already
   exists** inside the destination (for example `destination/Drums -> /etc`), which the lexical
   checks cannot see. A failure is `UNSAFE_PATH`.
7. **Never follow a link when writing.** The final move uses `Files.move(staged, target)` with
   **no copy options**: neither `REPLACE_EXISTING` nor `ATOMIC_MOVE`. Without options, the JDK
   checks the target without following links and throws `FileAlreadyExistsException` when
   anything exists there, including a dangling symlink, so the link is never followed (§7.6).
   `ATOMIC_MOVE` must **not** be added. The `Files.move` javadoc says that with `ATOMIC_MOVE` it is
   implementation specific whether an existing target is replaced, and on Linux and macOS the
   JDK's atomic move is a plain `rename(2)`, which silently replaces the target. That would break
   the no-overwrite rule. Staging files are opened with `CREATE_NEW`.

`destinationReal` is `destination.toRealPath()`, taken once after the destination is created. The
library root is compared with real paths too (§3).

### 6.2 Symlink entries, and why the central directory is read directly

A ZIP stores a unix symlink as an ordinary entry whose data is the link target. The link status
lives in the central directory record: "version made by" host byte `3` (UNIX), and external
attributes whose top 16 bits hold the `st_mode`, where `(mode & 0170000) == 0120000` means a link.
`java.util.zip` never creates links, so extracting such an entry naively writes a small text file
and opens no hole. The task still asks for symlinks to be **rejected**, and a text file with a
`.wav` name would otherwise reach analysis as a corrupt sample. So:

- `SamplePackArchive.entries()` reads the End of Central Directory record (signature `0x06054b50`,
  searched backwards from the end of the file over at most 64 KiB + 22 bytes for the comment). If
  the archive has a ZIP64 locator (`0x07064b50`) it follows it to the ZIP64 record. It then walks
  the central file headers (`0x02014b50`) and builds one `ArchiveEntry(String name, long
  compressedSize, long size, int unixMode, boolean encrypted)` per header. This reads only the
  central directory, never entry data, and stops with `IOException` on a malformed structure.
- `ArchiveEntry.isSymlink()` applies the mode test above. Symlink entries are rejected with
  `SYMLINK`. Directory symlinks are rejected the same way. Nothing ever follows a link, so
  "rejected" means reported and not written.
- The count from the End of Central Directory record is checked against `maxEntries` **before**
  `java.util.zip.ZipFile` is opened (§7.3), so an archive claiming millions of entries does not make
  `ZipFile` build a huge table.
- Names are decoded as UTF-8 when general-purpose flag bit 11 is set, and as IBM437 otherwise. This
  is the ZIP specification's rule, and it is also how `ZipFile` must then be opened so that names
  match. Most ZIPs made on Windows use IBM437. If a name does not decode, the archive's
  `importInto` throws `IOException("unreadable entry names")`, because without names the archive
  cannot be imported.
- **Duplicate names.** If two central-directory records carry the same name, `ZipFile.getEntry`
  cannot tell which one it will return, so every record with that name is rejected as
  `DUPLICATE_ENTRY`.
- **Encrypted entries** (flag bit 0) are rejected as `CORRUPT_ENTRY`, because they cannot be read
  without a password, and `ZipFile` would throw on read anyway.

This is about 120 lines on `SamplePackArchive` and `ArchiveEntry`. The archive's catalogue is the
archive's own state, so this is not a utility class (CLAUDE.md placement rules).

---

## 7. Safety: limits, streaming, metadata and partial failure

### 7.1 Streaming expansion

- `ZipFile` (opened with the charset from §6.2) reads only the central directory into memory, and
  `getInputStream(entry)` inflates on demand.
- Each accepted entry is copied with a 64 KiB buffer from the entry stream into a staging file.
  The bytes also go through a `MessageDigest("MD5")`, which produces the same lower-case hex as
  `DigestUtils.md5Hex`. A test pins this equality (§9). The digest is the entry's content identity,
  and computing it costs no second read.
- The bytes are counted **as they are written**. The declared `size` in the central directory is a
  claim and is never trusted (§7.3).
- Memory use is a buffer and the digest per entry, plus the catalogue (bounded by `maxEntries`).
  It does not depend on archive or entry size.

### 7.2 Staging

- The staging directory is `<destinationReal>/.pack-import-<random>/`. Staging inside the
  destination puts it on the same file system, so the final `Files.move` (with no options, §6.1
  step 7) is a rename rather than a copy. A file that is half written is never visible under its
  final name.
- Staged files are named `<n>.part`. The tree's supported-format predicate (D7) never accepts
  `.part`, so a `refresh()` that runs during an import never analyses a staged file.
- The staging directory is deleted in a `finally` block on every outcome. If the JVM dies, a
  leftover directory can be recognised by its `.pack-import-` prefix. The next `importInto` into the
  same destination deletes any such directory whose modification time is more than 24 hours old.
  Only the `.pack-import-*` directories directly inside the destination are touched.

### 7.3 Limits on expanded size and entry count

| Limit | Default | Enforced |
|---|---|---|
| `maxEntries` | 10 000 | Before `ZipFile` is opened, from the End of Central Directory count, and again from the actual record count. Over the limit: abort with `ENTRY_LIMIT`, before anything is written. |
| `maxExpandedBytes` | 8 GiB | Up front against the sum of declared sizes of the entries that will be streamed (see below). Then **authoritatively** against the running count of bytes actually written. Crossing it stops the copy at the limit: abort with `SIZE_LIMIT`. |
| `maxEntryBytes` | 2 GiB | Per entry, while writing. A RIFF WAV cannot exceed 4 GiB, and a single 2 GiB sample is already far beyond any real pack. Crossing it: abort with `SIZE_LIMIT`. |
| `maxCompressionRatio` | 100 | Per entry, as written bytes over compressed size, checked only once the entry has passed 1 MiB written, because tiny or silent files can legitimately compress very well. PCM audio compresses about 1.1 to 2×. Crossing it: abort with `RATIO_LIMIT`. |

- **What the up-front sums cover.** Both up-front checks (`maxExpandedBytes` and free space) add up
  the declared sizes of only the entries that will be streamed: supported, not metadata (§7.4),
  not unsupported (§7.5), and not rejected by the catalogue rules (symlink, encrypted, duplicate
  name, or a path refused by §6.1). Entries that are never written cannot cause a `SIZE_LIMIT`
  abort, so a pack that ships a large MP3 or PDF next to small WAVs still imports. Declared sizes
  can be wrong in either direction, so the running count of bytes actually written stays the
  authoritative check. It counts the same entries.
- **Free space.** Up front, if that declared total exceeds the destination file store's
  `getUsableSpace()`, the import aborts with `SIZE_LIMIT` before writing. An actual
  `IOException` from a full disk while writing aborts with `IO_FAILURE`.
- **How a caller sets limits.** `ArchiveLimits.DEFAULT.withMaxExpandedBytes(32L << 30)` and so on,
  passed to `importInto`. There is no system property and no global. The limit is part of the call,
  so two callers cannot change each other's limits. A limit `<= 0` is rejected by the record's
  canonical constructor. Callers needing "unlimited" pass `Long.MAX_VALUE`.
- **Why abort rather than reject the entry.** A limit breach means the archive as a whole is
  hostile or wrong, and importing the entries before the breach would leave half a pack (D4).

### 7.4 Ignored metadata entries

An entry is `METADATA` (skipped, not written, not counted toward `maxExpandedBytes`) when any path
segment is `__MACOSX`, or its file name is `.DS_Store`, starts with `._` (AppleDouble), or is
`Thumbs.db` or `desktop.ini` (case-insensitive). `ArchiveEntry.isMetadata()` holds this rule.
Metadata entries still count toward `maxEntries`, because the count is a guard on the archive and
not on what gets imported.

### 7.5 Unsupported formats, counted and not failed

- `FileWaveDataProviderNode` gains `public static boolean isSupported(String fileName)`. Its body is
  the extension test `get()` does today, rewritten as a case-insensitive `endsWith(".wav")`, which
  also fixes the throw on names shorter than four characters. `get()` calls it. The tree and the
  importer now share one definition. **This changes what the tree accepts**, so phase 1 must say
  so: today's test is "the last four characters contain `wav` or `WAV`". It accepts `a.wave` and
  a dotless `kickwav`, and it rejects mixed case such as `a.Wav`. The new predicate does the
  opposite in each of those cases. A library holding such names will see them appear in or drop
  out of the tree after the change (open question Q9). Adding a format later (AIFF, FLAC) means
  changing one method, and the import picks it up.
- An entry that is not metadata and not supported is `UNSUPPORTED_FORMAT`. It is skipped, named in
  the report, and **not expanded**. That covers non-WAV audio, documents, presets, MIDI and nested
  ZIPs. Nested archives are not expanded recursively (Q4).
- `.zip` is never supported, so the archive itself can never become a library item, even when it
  sits inside the library root. The normal-pack test asserts that no `.zip` exists under the
  destination.
- A `.wav` entry whose staged bytes fail `new FileWaveDataProvider(staged).isReadable()` (the
  header read) is rejected as `INVALID_CONTENT` and not placed. The corrupt-file record that
  `FileWaveDataProvider` keeps is keyed by the staging path, which is never reused.

### 7.6 Partial-failure behaviour and cleanup

**Phase A, expand** (for each catalogue entry, in central-directory order):

1. Classify: directory (create lazily), metadata, unsupported, symlink, encrypted, duplicate name,
   or a path refused by §6.1. Skipped and rejected entries are recorded, and the loop continues.
2. Stream the entry to `<n>.part` with the digest and the limit counters. A `ZipException` or a CRC
   failure on read rejects the entry as `CORRUPT_ENTRY` and deletes its `.part`. A limit breach
   deletes the `.part` and **aborts**.
3. Check the WAV header (`INVALID_CONTENT`, §7.5).
4. Dedup by identity (§8): if the identity is already known, record `ALREADY_PRESENT`, delete the
   `.part`, and continue.
5. Place: `createDirectories(parent)` and the real-path check (§6.1 step 6), then
   `Files.move(part, target)` with **no** copy options (§6.1 step 7). If the target exists
   (`FileAlreadyExistsException`):
   when it holds the same identity, record `ALREADY_PRESENT` (re-import); otherwise record
   `PATH_CONFLICT`, leave the existing file untouched, and delete the `.part`.
6. Record the placed file and its identity in this import's local `identity -> Path` map, and in
   the list of files created.

**Abort** (a limit, an `IOException` writing to the destination, or `Thread.interrupted()` checked
between entries and between buffers): delete every file this import placed, in reverse order. Then
delete every directory this import created if it is empty, deepest first, and the destination too
if this import created it. Delete the staging directory. Return `outcome = ABORTED` with
`imported` empty. **Nothing was indexed or submitted for analysis, and no record was written,
because all of that happens in phase B.** Rollback is therefore only file-system work, and files
that existed before the import are never touched. A failure to delete during rollback is logged
with `warn` and listed, and it does not hide the original abort reason.

**Phase B, commit** (only on `COMPLETED`):

1. `library.indexFile(file)` for each placed file, so content lookups find it before the next
   refresh. Its returned identifier must equal the streamed digest. If it does not (see R3), the
   entry is logged and the library's identifier is used.
2. Submit analysis and origin recording (§5.2) for each imported and already-present entry.
3. Build the report.

Per-entry rejections never roll back other entries (D4). A caller who wants all-or-nothing on any
rejection can check `rejected().isEmpty()` and remove the imported files itself. Q3 asks whether to
offer a strict mode for this.

---

## 8. Idempotent re-import through content identity

- At the start of phase A, `library.indexFiles()` runs once. It is one walk of the tree, and it
  reuses identifiers already cached by path. From then on each lookup is
  `library.indexedFileFor(identity)`, which is an index read with no walk per entry. The walk is
  **never skipped**. `getIndexedFileCount()` returns `-1` only when there is no index, so a value
  `>= 0` says an index exists, not that it is current: `indexFiles()` documents "Build it again
  after the tree changes", and `ContentIndex.put` (reached through `indexFile`) creates a one-entry
  index when none existed. Skipping the walk on a non-negative count would miss content added to
  the tree since the last build and place a duplicate copy of it. A stale entry costs nothing,
  because `ContentIndex.fileFor` checks that the file exists. The cost of the walk is reading every
  file once for its MD5 the first time a path is seen in this JVM; later walks reuse the cached
  identifiers (§2).
- An identity is "known" when **either** the library index resolves it to an existing file, **or**
  an earlier entry in this archive already placed it (the local map). The second case handles a
  pack that ships the same sample twice: the first copy is imported and the second is
  `ALREADY_PRESENT`.
- An identity that has a stored record but no file (the user deleted the file) is **not** known.
  The file is placed again, and the existing record is reused when analysis runs.
  `computeDetails` reads it from the store by identifier. The origin is recorded only if the record
  has none.
- Re-importing the same archive into the same destination: every audio entry resolves to its own
  earlier file, so `imported` is empty, every audio entry is `ALREADY_PRESENT`, no file is written,
  no record is added, and origins are filled in only where missing (§5.4). Re-importing into a
  **different** destination behaves the same way, because the content already exists elsewhere in
  the library, so no duplicate files are made. The report points each entry at the existing file.
- Identity is the library's own (MD5 of the bytes). Two packs that ship byte-identical samples
  share one record. Under the first-origin-wins rule that record names the first pack (Q5).

---

## 9. Tests

Each archive is built inside the test with `java.util.zip.ZipOutputStream` in a `Files.createTempDirectory`
root. No binary fixtures are checked in. WAV entries are short (about 0.1 s), and each is distinct
(a different tone frequency or noise seed, so its identity differs), written with the existing
`WavFile`/`WaveData` write API (only called, see §2). All tests extend `TestSuiteBase`, carry
`@Test(timeout = …)`, and stop the library in `finally`, as `AudioLibraryIndexFileTest` does.
Classes go in `engine/audio/src/test/java/org/almostrealism/audio/`.

**`SamplePackArchiveTest`** (one method per task "done when" item, plus the safety detail):

1. **Normal pack.** `Pack/Kicks/k1.wav`, `Pack/Kicks/k2.wav`, `Pack/Snares/s1.wav`. Assert: all
   three are imported, the files sit at `<dest>/Pack/Kicks/k1.wav` and so on, each `Entry.identifier`
   equals `new FileWaveDataProvider(file).getIdentifier()` (which pins the digest equivalence in
   §7.1), `library.indexedFileFor(id)` resolves each one, there is no `.zip` and no
   `.pack-import-*` under `dest`, and after `analysis().join()` each record exists. The
   origin-recorded assertions are added in phase 4: the pack name equals the archive's base name,
   and the caller's source name and URL are recorded verbatim.
2. **Malicious paths.** Entries `../evil.wav`, `a/../../evil.wav`, `/abs.wav`, `C:/win.wav`,
   `..\\evil.wav`, a symlink entry (built by writing a normal entry and then patching its
   central-directory "version made by" to host 3 and its external attributes to mode `0120777`),
   and one good entry. Assert: each bad entry is rejected with its specific reason, nothing exists
   outside `dest` (the parent of `dest` is listed before and after), and the good entry is
   imported.
3. **Pre-existing symlink in the destination.** `dest/Drums` is a symlink to a sibling temp
   directory (skipped on platforms where `Files.createSymbolicLink` throws
   `UnsupportedOperationException`, a capability check and not an environment gate). An entry
   `Drums/x.wav` is rejected as `UNSAFE_PATH`, and the sibling directory stays empty.
4. **Oversized at the limit.** Every entry in these cases is named `….wav`, because only supported
   entries are streamed and counted (§7.3). With
   `ArchiveLimits.DEFAULT.withMaxExpandedBytes(64 * 1024)`, an archive whose WAV entries total
   about 200 KiB: assert `ABORTED`, `SIZE_LIMIT` on the crossing entry,
   no files left under `dest`, the destination removed if this import created it, and no new
   identifier in the library. Variants: `withMaxEntries(3)` with 5 entries aborts with
   `ENTRY_LIMIT` before any write. An 8 MiB all-zeros `.wav` entry aborts with `RATIO_LIMIT`.
   A large `.mp3` entry declared above the limit next to small WAVs does **not** abort, because
   it is never streamed (§7.3). A patched
   central directory that **understates** an entry's size still aborts at the real limit, which
   shows that written bytes are counted rather than declared ones.
5. **Metadata.** `__MACOSX/Pack/._k1.wav`, `Pack/.DS_Store`, `Pack/Thumbs.db` next to a real WAV.
   Assert: they are skipped as `METADATA`, nothing for them is on disk, and the WAV is imported.
6. **Unsupported.** `Pack/readme.txt`, `Pack/loop.mp3`, `Pack/inner.zip`, `Pack/x.mid` next to a
   real WAV. Assert: `outcome == COMPLETED`, the four are skipped as `UNSUPPORTED_FORMAT` and are
   not on disk, and the WAV is imported. Also: a `.wav` entry holding non-WAV bytes is rejected as
   `INVALID_CONTENT`.
7. **Re-import.** Import the normal pack, join, then import it again into the same destination and
   then into another one. Assert: the second and third reports have empty `imported`, every audio
   entry is `ALREADY_PRESENT` with `file` pointing at the first import's file, the file count under
   the library root is unchanged, and `library.allDetails().count()` is unchanged. A pack shipping
   one sample twice imports it once. A path conflict (a different file already at
   `dest/Pack/Kicks/k1.wav`) is rejected as `PATH_CONFLICT`, and the existing file's bytes are
   unchanged.

**`ArchiveEntryTest`** (no library, fast): the normalisation table from §6.1 (accepted and
rejected names with their reasons), `isMetadata`, `isSymlink` from mode bits, and the IBM437 versus
UTF-8 name decoding.

**`FileWaveDataProviderNode` support predicate** (added to the existing tree test if there is one,
otherwise `FileWaveDataProviderNodeTest`): `isSupported("a.wav")`, `("A.WAV")`, `("x")` (no throw),
`("a.wav.part")`, and `("pack.zip")`.

*(Historical: as implemented, phase 4's origin tests are in `SamplePackArchiveOriginTest` and assert
that every origin is kept, not first-wins.)* Phase 4 adds, to `SamplePackArchiveTest`: **origin first-wins** (a record that already has an origin
keeps it after a second pack ships the same sample), **origin repaired on re-import** (clear the
origin, re-import, and it is recorded), and **caller pack-name override**. These run against a
store-less `AudioLibrary` in `engine/audio`, so they check the in-memory record (§5.1). A test that
the origin survives a reload through `ProtobufWaveDetailsStore` belongs in `studio/compose`. Add it
there only if the metadata plan's own round-trip tests do not already cover `origin`.

Run narrowly, for example `mcp__ar-test-runner__start_test_run module:"engine/audio"
test_classes:["SamplePackArchiveTest","ArchiveEntryTest"]`.

---

## 10. Risks

- **R1: `AudioLibrary` is at the 1600-line hard limit.** Any change there fails checkstyle.
  *Recommended:* the design needs no change to it (D1, §5.3). If one becomes unavoidable, first
  extract a cohesive piece (for example the identifier index methods, `fileFor` to
  `getIndexedFileCount`, into collaborators) in a separate refactor, and never compress lines.
- **R2: the origin is lost if the library stops before analysis.** *Recommended:* accept for now.
  Re-import heals it (§5.4), and Q2 proposes the durable option.
- **R3: stale identifiers cached by path in `FileWaveDataProvider`.** If a path is deleted and
  re-created with different bytes in the same JVM, `getIdentifier()` returns the old MD5. The
  importer never overwrites, but it can write to a path that previously held other content.
  The same holds for the static corrupt-file list: a valid file written where a malformed one once
  failed to read would be reported unreadable. *Recommended:* phase 1 adds
  `FileWaveDataProvider.forget(String path)`, which removes the path from both static caches and is
  placed on the type that owns them. The importer calls it
  for each target before the move, and phase B's identifier check (§7.6) catches any remaining
  mismatch. Making the cache validate by size and modification time is a broader fix and is left
  out of scope.
- **R4: a refresh running at the same time.** A `refresh()` during phase A walks the destination.
  It ignores `.part` files, and it may analyse a placed file before phase B. That is harmless:
  `getDetailsForFile` then finds the record complete, and §5.2 attaches the origin.
- **R5: two imports into the same destination at the same time.** `CREATE_NEW`, the move without
  `REPLACE_EXISTING` and identity dedup keep the files consistent. Two imports may both place the
  same new content at different paths, because each one's local map is private. *Recommended:*
  document `importInto` as safe but not deduplicated across concurrent calls into one library. A
  caller that imports in parallel serialises the calls. One narrow window remains: `Files.move`
  without options checks the target and then renames, so two processes that place different content
  at the same path at the same moment could both pass the check, and the later rename would replace
  the earlier file. Within one JVM, serialised calls close this. A move that cannot replace even
  under that race would need a hard link (`Files.createLink(target, staged)` then delete the staged
  file), which some file systems that hold sample libraries (FAT32, exFAT) do not support. The plan
  does not use it.
- **R6: Unicode normalisation.** macOS may store NFD names, so a re-import of an archive with NFC
  names could look for a path spelled differently. Identity dedup still prevents a duplicate (the
  content is found under its existing path). Only `PATH_CONFLICT` reporting could differ.
  *Recommended:* no special handling.
- **R7: the hand-written central-directory read.** A parsing bug could misclassify entries.
  *Recommended:* keep it minimal (EOCD, ZIP64 locator, central headers). On any structural
  inconsistency throw rather than guess, and cross-check each catalogue name against
  `ZipFile.getEntry(name) != null`. A name present in only one of them is `CORRUPT_ENTRY`.
- **R8: the merged `smpl`-chunk sampler-metadata work.** No shared files (§2). It is already on
  master and on this branch; it only added `SamplerInfo` overloads, so the plain
  `newWavFile`/`save` signatures the fixtures use are unchanged. No action needed.

---

## 11. Commit breakdown

The harness commits each session as a single commit. These are the logical units, in order. Phases
1 to 3 do not depend on `402150fe`.

1. **Shared rules on existing types.** `FileWaveDataProviderNode.isSupported(String)`, with `get()`
   delegating to it and the short-name throw fixed, and `FileWaveDataProvider.forget(String)`
   (R3). Tests: the support predicate, and a forgotten path being re-hashed and re-read.
2. **The archive's catalogue and its safety rules.** `ArchiveEntry` (normalisation and
   `resolveWithin`, `isSymlink`, `isMetadata`, `isDirectory`), `ArchiveLimits`, and
   `SamplePackArchive.entries()` with the central-directory read. Tests: `ArchiveEntryTest`, and the
   catalogue of a built archive including a patched symlink entry.
3. **Import without origins.** `PackImportReport` and `SamplePackArchive.importInto(library,
   destination[, limits])`: staging, streaming with digest and limit counters, dedup, placement,
   rollback on abort, phase B indexing and analysis submission. Tests: `SamplePackArchiveTest` items
   1 to 7 without the origin assertions.
4. **Origins (after `402150fe` merges; implemented with every origin kept, see the update at the
   top).** As first planned: the `SampleOrigin` overload, the pack-name default and
   override, `record` with first-origin-wins and `persist`, and the origin assertions plus the three
   phase-4 tests (§9).
5. **Documentation.** A "Importing sample packs" section in `engine/audio/docs/AUDIO_LIBRARY.md`
   (API, limits and defaults, report semantics, the re-import contract), Javadoc cross-references
   from `AudioLibrary`'s class comment **only if** that adds no lines (otherwise from
   `SamplePackArchive` only), and this plan set to `completed`.

Before each phase is declared done: targeted tests (§9), `mvn clean install -DskipTests`, and the
build validator (`checkstyle`, `code_policy`, `test_timeouts`, `duplicate_code`).

---

## 12. Open questions, each with a recommended answer

- **Q1: Should the API take a `Path` or an `InputStream`?** *Recommended: `Path` only.* Random
  access is what makes the central-directory checks (symlinks, counts, duplicate names) possible
  before anything is written. A stream caller spools to a temporary file, which the caller owns and
  deletes.
- **Q2: Should the origin be made durable before analysis?** *Recommended: not in this task.* The
  clean fix is for `AudioLibrary.computeDetails` to also re-analyse a record that `!isComplete` and
  has no frequency data, which would make an origin-only record safe to `include` up front. That is
  a behaviour change in the library's analysis trigger, and it needs room in a file at the line
  limit (R1). Track it as a follow-up if the re-import healing in §5.4 proves insufficient.
- **Q3: Should there be a strict mode in which any rejection aborts the import?** *Recommended: no,
  not now.* The report gives the caller everything it needs to undo the import. Add an
  `ArchiveLimits`-style option only if a caller asks for it.
- **Q4: Should nested ZIPs be expanded recursively?** *Recommended: no.* A nested ZIP is counted as
  `UNSUPPORTED_FORMAT`. Recursion multiplies the bomb surface, and real sample packs rarely nest.
- **Q5: Which origin should a sample shipped in two packs keep?** *Answered: all of them.* The
  implementation keeps every origin (`WaveDetails.getOrigins()`), so the sample is found under
  either pack. The original recommendation was *the first one*,
  following the metadata plan's single-origin answer. A list of origins can be added to the record
  later if needed.
- **Q6: Should unsupported files (licence PDFs, readmes) be expanded next to the audio?**
  *Recommended: no.* The library holds audio, and its tree ignores everything else. The report
  names each skipped entry, so a caller that wants to keep licence texts can extract them itself.
  Revisit if packs' licence files need to sit with the samples.
- **Q7: Should a single top-level folder that matches the pack name be stripped, to avoid
  `Pack/Pack/…` when the caller's destination is already named after the pack?** *Recommended: no.*
  Keep the structure exactly (§4). The caller chooses the destination, usually the library root or a
  `Packs/` folder, and a structure that does not depend on any heuristic is what makes re-import
  paths stable.
- **Q8: Are the default limits right?** *Recommended: 10 000 entries, 8 GiB total, 2 GiB per entry,
  100:1 ratio.* They sit well above large commercial packs and well below a disk-filling bomb. The
  values are named on `ArchiveLimits.DEFAULT`, so changing one is a single edit.
- **Q9: Is the tree's narrower support test acceptable?** `isSupported` as a case-insensitive
  `endsWith(".wav")` stops the tree from listing `*.wave` and dotless names ending in `wav`, and
  starts listing mixed-case `*.Wav` (§7.5). *Recommended: accept it.* It is the intended meaning of
  the old test, and samples outside it are rare. The alternative keeps the old substring rule
  unchanged inside `isSupported` (and only adds a length guard), so the tree's behaviour does not
  move at all. The importer then shares whichever rule is chosen. Decide before phase 1.
- **Q10: What if the metadata plan changes before it lands?** This plan depends on
  `PLAN-20261209-sample-metadata-model.md`, which is itself still `proposed` on its own branch.
  Phase 4 assumes its `SampleOrigin(sourceName, packName, sourceUrl)` record in
  `org.almostrealism.audio.data` and `WaveDetails.getOrigin()/setOrigin()/hasOrigin()`, plus its
  "one optional origin" answer. *Recommended:* re-read that plan, or the merged code, before
  starting phase 4. Phases 1 to 3 do not depend on it. Phase 4 also relies on the metadata work
  keeping the origin when an existing record is re-analysed. Its §6.2 ("copy/merge paths") says
  `WaveDetailsFactory.forExisting` mutates the existing record in place, so the origin survives.
  If that stops being true, a later re-analysis for a new feature model would drop the origin this
  import recorded. Phase 4's tests should pin it: record an origin, force a re-analysis, and
  assert the origin is still there. *Answered:* the metadata model did change before phase 4
  landed. The singular `getOrigin()/setOrigin()/hasOrigin()` API and the "one optional origin"
  answer were replaced by the repeated-origin contract (`WaveDetails.getOrigins()`,
  `repeated SampleOrigin origins = 27`) described in the phase 4 update at the top.
