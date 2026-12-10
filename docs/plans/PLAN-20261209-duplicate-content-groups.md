---
status: completed
created: 2026-12-09
closed: 2026-12-09
tracker: [39c6f6dc-c0ed-400f-8d9f-f49c5d4b26f6]
---

# Query duplicate audio files by content identity

## Outcome

A client of `AudioLibrary` can ask which on-disk files share content, and gets back
one group per content identifier that more than one existing file holds, listing every
path in the group. The answer comes from the content index the library already builds
during `refresh()` and `indexFiles()` and updates in `indexFile(File)`. Nothing is
re-hashed to answer the query. The query only reads: it never deletes, moves or renames
anything.

"Duplicate" here means **byte-identical files**. The identifier is the MD5 of the whole
file, so these all count as different content and are out of scope:

- re-encoded copies (another bit depth, sample rate or format)
- trimmed, normalised or faded copies
- files whose audio is identical but whose metadata chunks differ

## As implemented

Review of this plan changed three points, and the implementation follows the review:

- **Extraction.** Moving the similarity methods off `AudioLibrary` would have changed
  where existing callers find them. Instead, the background worker (queue, executor,
  job counts, progress and shutdown) moved to a new `WaveDetailsJobQueue` beside
  `WaveDetailsJob`, and `AudioLibrary` keeps one-line delegates for its public methods.
  Together with `ContentIndex.Builder` this brought `AudioLibrary` well under the limit
  with no public API change.
- **Contract.** A group is the files recorded under one identifier, that is, files that
  were byte-identical when each path was hashed. A file overwritten in place keeps its
  cached identifier until the process restarts. This is stated in the `ContentGroups`
  javadoc and the README. The cache fix is the existing backlog task about the
  never-invalidated path-to-MD5 cache in `FileWaveDataProvider`.
- **Symbolic links.** The tree records canonical paths, so a link and its target are one
  path, not a group. This is documented as part of the contract. `put` and `forget`
  match a file by its given and its canonical form, so `indexFile` with a non-canonical
  spelling of a walked file does not create a bogus duplicate.

## Decisions

1. **The groups live in `ContentIndex`, not in a new index.** `ContentIndex` already maps
   each identifier to a file, and `refresh()` and `indexFiles()` already visit every
   provider and ask for its identifier. The collapse into one entry happens there:
   `ContentIndex.record` uses `putIfAbsent`, so every path after the first is thrown
   away. The fix is to keep those paths. A second index would walk and hash the same
   tree a second time and could disagree with the first.
2. **The query is a method of `ContentIndex`**, because that is the state it reads.
   `AudioLibrary` exposes the index through a single accessor that returns a read-only
   view (decision 3). It does not get a family of delegating query methods.
3. **The read-only view is a new interface, `ContentGroups`**, in
   `org.almostrealism.audio.data`. `ContentIndex` implements it, and the accessor is
   `AudioLibrary.getContentGroups()`. Returning `ContentIndex` itself would hand every
   caller `replace`, `put` and `clear`, which only the library should call.
4. **Removal is handled by checking that files exist when the index is read, plus the
   rebuild in `refresh()`.** The library has no file-removal event today: nothing in
   `engine/audio` watches the filesystem, and `AudioLibrary.remove(String)` removes
   analysis records, not files. `ContentIndex.fileFor` already answers "gone" by
   checking `isFile()` at read time. The group query follows the same contract. It
   drops members that no longer exist, and drops a group once fewer than two members
   remain. An explicit `ContentIndex.forget(File)` is added as well, so a future removal
   surface (open question 3) can update the index before the next `refresh()` rather than
   wait for the stale entry to be filtered out at read time. No caller reaches it through
   `AudioLibrary` in this change; it is exercised directly in `ContentIndexTest`.
5. **The generation counter keeps its current meaning.** `getGeneration()` tells derived
   data (for example `AudioLayerGroupLibrary`'s claimed and pitch caches) that the
   identifier→file resolution moved on. Adding a second path for an identifier that is
   already indexed does not change what `fileFor` returns, so it does not advance the
   generation. That is the behaviour `ContentIndexTest.putDoesNotReplaceOrAdvanceForAnIndexedIdentifier`
   already asserts, and the test stays as it is. Group membership is read on demand, so
   it does not need a generation of its own.

## How content identity works today

| Concern | Where | Behaviour |
|---|---|---|
| Identifier | `FileWaveDataProvider.getIdentifier()` | `DigestUtils.md5Hex` over the whole file, computed lazily on first request. |
| Identifier cache | `FileWaveDataProvider.identifiers` (static `ConcurrentHashMap<String, String>`, path → MD5) | Process-wide and keyed by path. A read failure caches nothing, so the hash is computed again later. A cached entry is never invalidated when a file is overwritten in place. |
| Tree walk | `FileWaveDataProviderTree` / `FileWaveDataProviderNode` | `children()` yields every node. `Node.get()` returns a provider only for existing `.wav`/`.WAV` leaves, keyed by **canonical path**, so symlinks resolve to their target. The tree has no notion of identity. It only supplies paths. |
| Per-path state | `AudioLibrary.identifiers` (path → MD5) | Filled only in `submitJob`, so it covers the paths that have been queued for analysis, not the whole tree. |
| Per-identity state | `ContentIndex.entries` (`Map<String, File>`), `detailsCache` / `WaveDetailsStore`, `CompleteIdentifierSet`, `persistentIdentifiers` | One file per identifier. Analysis, persistence and similarity are all per identity. |
| Where duplicates collapse | `ContentIndex.record` (`putIfAbsent`) during `refresh()` / `indexFiles()`. In `refresh()`, the `queued` set also queues content found under several paths only once. | The first path seen wins, and the other paths are dropped. |
| Add | `AudioLibrary.indexFile(File)` → `ContentIndex.put` | Adds an identifier, or replaces its file when the indexed file is gone. Drops any other identifier that named the same file. Publishes a fresh map and advances the generation. |
| Remove | none | Stale entries are hidden by `fileFor`'s `isFile()` check and cleared by the next full rebuild. |

`ContentIndex` publishes immutable snapshots through one volatile assignment, and its
writers are `synchronized`. The new structure keeps that model.

## Design

### Index shape

`ContentIndex` keeps one immutable snapshot with two maps, published in one assignment:

- `Map<String, File> primary`: the existing identifier → file map. `fileFor`, `size()`
  and the generation rules are unchanged.
- `Map<String, List<File>> paths`: every path recorded for each identifier, in the
  order they were recorded, with `primary` first. It holds only identifiers with at
  least one path. Lists are unmodifiable.

Both maps can live in a small private record (`Snapshot`), so a reader never sees one
map updated and the other not.

### Writers

- **Builder for the full walk.** `record(Map<String, File>, String, FileWaveDataProvider)`
  is replaced by a `ContentIndex.Builder` with `record(String identifier, FileWaveDataProvider provider)`
  and an `install()` that replaces the snapshot and advances the generation. The
  builder appends every path, while the primary stays the first one, as `putIfAbsent`
  does today. `indexFiles()` and `refresh()` both use it, which also removes the walk
  loop the two currently duplicate. `replace(Map<String, File>)` remains for existing
  callers and tests, and treats each entry as a single-member group.
- **`put(identifier, file)`.** Existing rules are unchanged. In addition, the file is
  appended to the identifier's path list when it is not already there. When a file
  moves to a new identifier, it is removed from every other identifier's path list as
  well as from `primary`. The generation advances only when `primary` changes, as
  today.
- **`forget(File file)`** (new). Removes the file from every path list. When it was the
  primary, the next member that still exists is promoted, or the identifier is removed
  if none is left. Advances the generation only when `primary` changed.
- `clear()` discards both maps.

### Read-only API: `ContentGroups`

```java
public interface ContentGroups {
	/** Every identifier held by two or more existing files, with all of their paths. */
	List<ContentGroup> duplicateGroups();

	/** Every existing file recorded for the identifier, primary first; empty if none. */
	List<File> filesFor(String identifier);
}

public record ContentGroup(String identifier, List<File> files) { }
```

- `duplicateGroups()` reads the current snapshot once. It looks only at identifiers with
  two or more recorded paths, keeps the members for which `isFile()` holds, and returns
  the groups that still have at least two members. Groups are sorted by identifier and
  members by path, so the result is deterministic for tests and UIs. It never computes
  an identifier.
- `ContentGroup` is a top-level record in `org.almostrealism.audio.data`, with a compact
  constructor that copies `files` into an unmodifiable list. It is a genuinely new
  concept (a set of files with one content), not a wrapper around an operation.
- Before any index exists (`isPresent()` is false), `duplicateGroups()` returns an empty
  list. The javadoc says the answer is complete only after `refresh()` or `indexFiles()`.
  The query does not trigger a walk itself, because a walk is the expensive part.

### `AudioLibrary` surface

`AudioLibrary.java` is at the 1600-line checkstyle hard limit, and adding the accessor
(about eight lines with javadoc) would fail the build. The first commit therefore makes
room with a behaviour-preserving extraction, not by compressing code. The recommended
candidate is the duplicated "walk the tree and record each provider" logic in
`indexFiles()` and `refresh()`, which moves to `ContentIndex.Builder`. That does not
recover enough lines on its own. It is paired with moving the similarity read methods
(`getSimilarities` overloads, `getNearestSimilarities`, `computeSimilarities`,
`computeAllSimilaritiesIncremental`) behind a collaborator. That last step is an open
question below, because it changes where existing callers find those methods.

After that, `AudioLibrary` gains only:

```java
/** Read-only groups of files that share content, from the library's content index. */
public ContentGroups getContentGroups() { return fileIndex; }
```

### Cost on large libraries

- **No re-hashing:** the query runs no MD5. The identifiers it groups were computed by
  the walk the library already makes in `refresh()`/`indexFiles()`, which reuses the
  per-path cache in `FileWaveDataProvider`.
- **Memory:** the new data is one `File` reference per path, which is the same order as
  the existing `primary` map. Unique files can share a singleton list.
- **Time:** `duplicateGroups()` scans the `paths` map to find the identifiers with two
  or more members, which is O(identifiers), then does one `stat` per member of those
  multi-member groups for the existence check. Unique files are never stat'ed. If that
  O(identifiers) scan ever proves too costly, the `Snapshot` can carry a precomputed set
  of the multi-member identifiers, maintained by the builder, `put` and `forget`, which
  brings the query to O(paths in multi-member groups); that set is not proposed now,
  because the scan reads only references and hashes nothing. `put` and `forget` copy the
  snapshot, as `put` does today. That is O(n) per single-file add, the same cost the
  index already accepts.
- **Rebuild:** the builder adds one list append per provider to the existing walk.

## Tests

All tests extend `TestSuiteBase`, have a `timeout`, and write small temporary files (the
identifier is a hash of the bytes, so these need not be valid WAVs, as
`AudioLibraryIndexFileTest` already relies on). Existing tests in `ContentIndexTest` and
`AudioLibraryIndexFileTest` are not modified.

`ContentIndexTest` (new methods):

- `identicalFilesUnderDifferentNamesFormOneGroup`: two paths recorded under one
  identifier through the builder give one group with both paths.
- `uniqueFileAppearsInNoGroup`: an identifier with a single path is absent from
  `duplicateGroups()`, while `filesFor` still returns it.
- `putAddsACopyToAnExistingGroup`: `put` of a second file for an indexed identifier
  creates the group. `fileFor` and the generation are unchanged.
- `deletedMemberLeavesTheGroup`: deleting one of two members on disk removes the group
  without any index call. Deleting one of three keeps a group of two.
- `forgetPromotesTheNextPrimary`: `forget` of the primary makes `fileFor` return the
  next member and advances the generation. `forget` of a non-primary member does not
  advance the generation.
- `movedContentLeavesItsOldGroup`: a file re-`put` under a new identifier disappears
  from its old group.

`AudioLibraryDuplicateGroupsTest` (new, `engine/audio`, beside `AudioLibraryIndexFileTest`):

- Byte-identical `kick.wav` and `kick copy.wav` in a temp library root, plus a unique
  `snare.wav`. After `indexFiles()`, there is exactly one group, with both kick paths,
  and the snare is in no group.
- **Add:** `indexFile` of a third identical file adds it to the group. `indexFile` of a
  new identical pair under a new name creates a second group.
- **Remove:** deleting a copy on disk hides it from the group at read time, and
  `indexFiles()` agrees after a rebuild. The library exposes no removal surface in this
  change (open question 3), so this test does not call `forget`; `forget` is exercised
  directly in `ContentIndexTest.forgetPromotesTheNextPrimary` instead.

- **Read-only:** after the query, every file is still present, byte for byte.

Run with `mcp__ar-test-runner__start_test_run module:"engine/audio" test_classes:["ContentIndexTest","AudioLibraryDuplicateGroupsTest","AudioLibraryIndexFileTest"]`,
plus `AudioLayerGroupLibraryTest` and `AudioLayerGroupPlacementTest` in `studio/compose`,
because those depend on the generation semantics.

## Documentation

`engine/audio/README.md`, under "AudioLibrary System":

- New subsection "Finding Duplicate Files": a short example of
  `library.getContentGroups().duplicateGroups()`, a statement that it only reads and
  never hashes, and that it is complete after `refresh()`/`indexFiles()`.
- The scope statement, verbatim in substance: *groups contain byte-identical files only.
  Re-encoded, trimmed, normalised or metadata-edited copies hash differently and are not
  reported; near-duplicate detection is out of scope.*
- Update the `fileIndex` bullet in "Internal Data Structures" to describe the
  identifier → all-paths map.

`engine/audio/docs/AUDIO_LIBRARY.md` gets the same scope sentence next to its
`WaveDataProvider` identifier description, and links to the README section. The
`AudioLibrary` class javadoc "Key-Identifier Architecture" list gains no lines, because
the file has no room. The accessor's javadoc carries the contract.

## Files avoided

Open PR #1256 edits `WavFile.java` and `WaveData.java`. This plan touches neither. The
identifier is computed from raw file bytes in `FileWaveDataProvider`, independent of
WAV parsing.

## Commit breakdown

1. **Make room in `AudioLibrary`.** Move the provider-recording walk into
   `ContentIndex.Builder`, used by `indexFiles()` and `refresh()`, and do the extraction
   chosen in open question 1. No behaviour change. The existing `ContentIndexTest`,
   `AudioLibraryIndexFileTest` and `studio/compose` index tests pass unchanged.
2. **Record every path per identity.** Add the `Snapshot` record and the `paths` map to
   `ContentIndex`, update `put`, and add `forget`. Add the `ContentIndexTest` cases for
   the builder, put and forget.
3. **Read-only query.** Add the `ContentGroups` interface, the `ContentGroup` record, the
   `duplicateGroups()`/`filesFor()` implementations and `AudioLibrary.getContentGroups()`,
   with `AudioLibraryDuplicateGroupsTest`.
4. **Documentation.** The README subsection and scope statement, the "Internal Data
   Structures" update, and the `AUDIO_LIBRARY.md` note.

The harness lands these as one commit. The order above is the order of work.

## Risks

- **`AudioLibrary` is at the line limit.** Adding anything first requires an extraction.
  *Recommended:* do the extraction as its own phase (commit 1) and verify it alone
  before adding the feature. Never compress code to fit.
- **The identifier cache can go stale when a file is overwritten in place.**
  `FileWaveDataProvider.identifiers` is keyed by path and never invalidated, so an edited
  file stays in its old group until the JVM restarts. *Recommended:* out of scope here.
  Document it in the `ContentGroups` javadoc and file a follow-up task to key the cache
  on (path, size, mtime), which also bounds the existing hashing cost.
- **The existence check races with concurrent deletion.** A file can vanish between
  the query and the caller's use of it. *Recommended:* acceptable. The javadoc states
  that a group is a snapshot, and the API only reads.
- **Hard links.** Two hard-linked paths are reported as a group. *Recommended:* correct
  under the "byte-identical files" definition. Mention it in the README.
- **Generation consumers.** `AudioLayerGroupLibrary` caches against `getIndexGeneration()`.
  *Recommended:* keep the generation tied to `primary` changes only (decision 5), and run
  its tests in commit 2.

## Open questions

1. **Which extraction makes room in `AudioLibrary`?** *Recommended:* the similarity read
   surface (`getSimilarities` overloads, `getNearestSimilarities`, `computeSimilarities`,
   `computeAllSimilaritiesIncremental`) moves to a collaborator that the library
   exposes, with callers updated in the same commit. It is the largest cohesive block
   whose state is mostly the store and the details, not the queue. The alternative is a
   smaller extraction now, with a follow-up task for the full split.
2. **Should `duplicateGroups()` trigger `indexFiles()` when no index exists?**
   *Recommended:* no. A full walk that can hash every file must be an explicit decision
   by the caller, not a side effect of a read. Return an empty list, and document it.
3. **Should a removal API live on `AudioLibrary` (`unindexFile(File)`) as well as on
   `ContentIndex.forget`?** *Recommended:* not in this change. Read-time filtering keeps
   groups correct without it, and the library has no room. Add it once a caller deletes
   files through the library.
4. **Should groups include files whose identifier is not yet computed?** *Recommended:*
   no. A path enters the index only through the walk or `indexFile`, both of which
   compute the identifier. An unreadable file has no identifier and belongs to no group.
5. **Should the result also report wasted bytes per group?** *Recommended:* no. A caller
   can compute it from `File.length()`, and leaving it out keeps the API minimal.
