---
status: completed
created: 2026-12-10
closed: 2026-12-10
tracker: [4675cf1c-28e9-43e2-851a-694483355241]
---

# Vector-index documentation: bring the shipped page back in line with the code

**Tracker task:** `4675cf1c` — *Document the vector-index subsystem (HNSW + disk store +
model-keyed rebuild).*
**Release:** the Common release under development (the version in the root `pom.xml`).

---

## 1. Outcome

**The task's deliverables already exist on `master`, so this cycle corrects drift instead of
writing a new page.** The page, its drift-guard test, the `llms.txt` entries and the README
cross-links all merged in early November. The disk store has changed since then: it gained crash
safety, a closed-store check on its vector operations, a record-free search and single-record
reads. The page and the README now say some things that are no longer true. When this cycle is
done:

- `docs/internals/vector-index.md` matches the current code in every claim. The known
  misstatements (section 3 below) are corrected, and the two new capabilities are described:
  `ProtobufDiskStore.searchIdentifiers`, and the closed-store contract.
- `VectorIndexExamplesTest` gains two examples, one for each new claim. Like the existing
  examples, they run on any backend, need no curated data, and assert properties that do not
  depend on the backend.
- `engine/ml/README.md` gets three fixes: its HNSW snippet compiles against the current
  `PackedCollection` (which is not generic), it names the right package, and it mentions
  `searchIdentifiers`. Its two existing links to the page stay as they are.
- The page's `llms.txt` entry lists crash safety, the record-free search and the closed-store
  contract (section 6). The module-level `ml` entry, which already names
  `org.almostrealism.persist.index`, is unchanged.
- The tracker matches the code. One follow-up that the code already fixes is closed, and this
  task is marked done once the drift pass merges (section 9).

No production code changes. This is a documentation and test cycle.

---

## 2. What changed since the earlier plan

The earlier plan, `PLAN-20261103-vector-index-docs.md`, was on a branch that no longer exists.
It was merged with the work, marked `completed`, and later removed from `docs/plans/` in a
documentation QA sweep. Its text can still be read from history (`git log --all --
docs/plans/PLAN-20261103-vector-index-docs.md`). This plan starts from it.

| Earlier plan said | Now |
|---|---|
| Write a new page `docs/internals/vector-index.md` | **Done.** The page exists, with six sections plus Related Files. It was later extended with a crash-safety table and a concurrency bullet, and with the reconciliation pass that runs the first time a model is declared after open (`indexMissingEmbeddings`). |
| Add a drift-guard test modeled on `HnswSearchTest` | **Done.** `VectorIndexExamplesTest` in `engine/ml` (`org.almostrealism.persist.index.test`) has six tests: planted-neighbor top-1 across a capacity growth, batch cosine scoring, store search identity across a reload, standalone save/load, model-change exclusion until re-embedding, and a marker without an index reporting a rebuild. |
| Index the page and the `persist.index` package in `llms.txt` | **Done.** There is a "Vector Index" entry under *ML and Training*. The `ml` module line names `org.almostrealism.persist.index`, `HnswIndex`, `ProtobufDiskStore` and `SimilarityMetric`. |
| Cross-link from `engine/ml/README.md` | **Done**, in two places: the end of the Protobuf Disk Store intro (crash safety), and the end of "HnswIndex — Vector Search". |
| Open question: `insertEmbedding` after `close()` silently rebuilds an empty index | **Fixed in code.** `insertEmbedding` and `setIndexModel` now throw `IllegalStateException` on a closed store. The page still describes the old behavior, and the follow-up task is still open. |
| Open question: model identity is kept beside the index, not inside it | Still true, and the page states it correctly (section 5(b) and section 6). |
| Open question: a reopened index is not rebuilt after a width change during backfill | Still true. The backfill in `PrototypeDiscovery` still short-circuits on `indexedEmbeddingCount()`. The page states this correctly. |

Changes to the subsystem after the page's last edit, from `git log` over
`org.almostrealism.persist.index` and `ProtobufWaveDetailsStore`:

1. **Closed-store contract** (the same change that last edited the page).
   `insertEmbedding` and `setIndexModel` reject a closed store. The page's "Use after close"
   bullet was not updated.
2. **Lock order.** Record operations hold the store's monitor; the vector index has a separate
   lock, and the rule is monitor-then-vector-lock. Every operation that changes a record takes
   the monitor and, when it also touches the index, the vector lock after it: `put(id, record)`,
   `put(id, record, vector)`, `delete(id)` and `close()` all do, never the reverse.
   Vector-only operations (`setIndexModel`, `insertEmbedding`, and the vector save in `flush()`)
   take the vector lock alone. Searching does not: `searchIdentifiers` queries the index under
   the vector lock, releases it, and then drops ids that are no longer stored by calling
   `containsKey` for each candidate, which takes the monitor (an id-map lookup that loads no
   record). `search` builds on it and then loads each result record under the monitor via
   `get`. Both hold only one lock at a time, but neither is monitor-free. The class Javadoc's
   "Thread safety" paragraph lists "search" among the operations that take the vector lock
   alone, which is not accurate either (see open question 8).
   The page's concurrency bullet says "vector insertion and the index save run outside the
   store's monitor". That is true for `insertEmbedding` and for `flush()`, but not for `put`
   (with or without a vector), `delete` or `close()`.
3. **`searchIdentifiers(query, topK)`**. It returns `HnswIndex.IdScore` (id and score) without
   loading any record, and `search` is now implemented on top of it.
   `ProtobufWaveDetailsStore.searchNeighbors` uses it. Neither the page nor the README mentions
   it.
4. **Single-record reads and batch admission** when the batch cache is full: `get` reads one
   record at its offset instead of parsing the whole batch, and admits a batch after repeated
   misses. The page's one-sentence cache description ("Batches are read on demand and kept in a
   `FrequencyCache`") is incomplete, not wrong.
5. **`ProtobufWaveDetailsStore.writeLock`.** A model declaration and the backfill it triggers
   now run as one operation under the layer above's own lock, as does `insertEmbedding` there.
   The page's concurrency bullet describes only the disk-store locks.
6. **Other sidecar files.** `ProtobufWaveDetailsStore` keeps its own sidecar files in the same
   directory: a validated-model marker and a persisted prototype index. Neither belongs to the
   vector index, but a reader who lists the directory sees them.

---

## 3. Survey: claim-by-claim status of the current page

Each statement on the page was checked against `HnswIndex`, `ProtobufDiskStore`,
`SimilarityMetric`, `SearchResult`, `DiskStore`, `diskstore.proto`, `ProtobufWaveDetailsStore`
and the two tests.

| Page section | Status | Action |
|---|---|---|
| Intro: worked examples come from `VectorIndexExamplesTest` | Accurate | Add the two new behaviors to the list of asserted claims |
| 1. Where each part lives | Accurate | Add one sentence: a consumer can keep its own sidecar files in the store directory (`ProtobufWaveDetailsStore` does), and they are not part of the index |
| 2. Layout tree, durability table, batch-number reuse | Accurate (matches the class Javadoc "Crash safety") | None |
| 2. Cache sentence | Incomplete | Add one sentence on single-record reads when the cache is full, and link the README for the admission rule |
| 2. Vector operations list | Missing `searchIdentifiers` | Add a fourth bullet, plus a new example (section 5) |
| 3. `SimilarityMetric.COSINE` fragment, `MIN_NORM` | Accurate (`divide(vector, max(sqrt(sum(sq(vector))), c(MIN_NORM)))`, `matmul(candidates, query)`) | None |
| 3. Dispatch counts, `grow()`, soft/hard removal, `INITIAL_CAPACITY` 256 | Accurate | None |
| 4. Save/load, `NaN` edge scores, `load` returns `null` | Accurate | None |
| 5(a)-(c). Model marker, width-keyed creation, re-embedding and first-declaration reconciliation | Accurate (`setIndexModel` branch order: closed check, `null` no-op, same model returns `hnswIndex == null`, otherwise discard and `true`) | Add that `setIndexModel` throws on a closed store |
| 6. Exact scoring; model identity in the marker; width changes | Accurate | None |
| 6. **Use after close** | **Wrong** | Rewrite: `put`, `insertEmbedding` and `setIndexModel` throw `IllegalStateException`, `flush()` is a no-op, and a search returns no results. Record reads and `delete` do not throw: `close()` clears the id map, so `get` returns `null`, `containsKey` is `false`, `size()` is 0 and `delete` does nothing (open question 10). Back this with the new example |
| 6. **Concurrency** | **Partly wrong and incomplete** | Rewrite to state the lock order as the class Javadoc does, and add the layer above's lock (section 4.6) |
| Related Files | Accurate | Mention `searchIdentifiers` in the `ProtobufDiskStore` row |

---

## 4. Page outline after the pass

The structure stays the same. Only the marked sections change.

1. **Where each part lives.** The table is unchanged. *Add:* one sentence on sidecar files that
   belong to a consumer.
2. **Storage and persistence.** Layout, durability table and vector operations.
   *Add:* the single-record read sentence; `searchIdentifiers` as a fourth operation, with its
   reason (loading a record parses its whole batch, so a caller that needs only which records
   are nearest should not pay for that); and the new example.
3. **The index as a computation graph.** Unchanged.
4. **Save and load.** Unchanged.
5. **Model-keyed rebuild.** *Add* to (a): a closed store rejects a declaration.
6. **Known limits and future direction.** *Rewrite* "Use after close" and "Concurrency":
   - *Use after close:* state the contract positively, now that it is enforced, and point to the
     example. Writes and vector operations throw; reads and `delete` see an empty store rather
     than failing, so a read after `close()` is still a silent misuse worth naming.
   - *Concurrency:* state the lock order as a rule, as the class Javadoc does, not as a
     per-method list (section 8). Record operations hold the store's monitor; the vector index has a
     separate lock; the rule is monitor-then-vector-lock, and an operation that needs both
     (a record stored or removed together with its vector, and `close`) takes the monitor first,
     never the reverse. Vector-only operations (`setIndexModel`, `insertEmbedding`, and the
     vector save in `flush`) take the vector lock alone, so they do not block record access.
     A search queries the index under the vector lock, releases it, and then takes the monitor:
     `searchIdentifiers` only to check that each candidate id is still stored, `search` also to
     load each result. It never holds both locks at once. Above the store,
     `ProtobufWaveDetailsStore` runs every record write, a model declaration together with its
     backfill, and `insertEmbedding` under its own lock, so a backfill cannot interleave with a
     concurrent switch to another model.
   - Consider moving this bullet out of "Known limits", since it describes a guarantee and not a
     limit. See open question 4.
7. **Related Files.** Mention `searchIdentifiers` in the `ProtobufDiskStore` row.

Writing rules, from `docs/CLAUDE.md` and the root `CLAUDE.md`:

- Refer to code by stable identifiers only: class, method and field names. Snippet headers use
  the `// VectorIndexExamplesTest.methodName` form that the page already uses. Never use source
  line numbers.
- No tracker ids, plan names, commit hashes or PR numbers on the page. The known limits are
  described in prose, as they are today.
- No downstream application is named. The consumer above the disk store is described as
  `ProtobufWaveDetailsStore` and "the audio library", which are both platform classes.
- The page stays a pipeline walkthrough. API reference material goes in the README, and the page
  links to it rather than repeating it.

---

## 5. Examples and the drift-guard test

### 5.1 Examples the page shows (after this cycle)

| Page section | Example | Test method | Asserted property |
|---|---|---|---|
| 2 | Store search, then close and reopen | `searchResultsSurviveReload` (existing) | Same ids, records and order, and similarities within `1e-5`; `index.bin`, `batch_0000.bin` and `hnsw.bin` exist; 41 records, 40 indexed |
| 2 | **Search identifiers without loading records** | `searchIdentifiersLoadsNoRecords` (new) | After a reopen with a load listener attached, `searchIdentifiers(query, 5)` returns the same ids and scores, in the same order, as `search(query, 5)` on an identical store. The listener sees **zero** batch loads during `searchIdentifiers`, and `getCachedBatchCount()` is still 0 afterwards; the following `search` loads at least one batch. The store's batch cache must stay below capacity (see section 5.2) so that `search` takes the batch-loading path |
| 3 | Batch cosine scoring (`SimilarityMetric.similarities`) | `wholeBatchScoringMatchesCosineSimilarities` (existing) | Scores `[0.6, 0.0, -1.0]` within `1e-5` |
| 3 | Planted neighbor across capacity growth | `plantedNeighborIsRecalledAtTopOne` (existing) | 64 dimensions and 600 distractors (more than `INITIAL_CAPACITY`). The planted vector is top-1 with a score above 0.95, and the best distractor scores below 0.7 |
| 4 | Standalone save/load | `standaloneIndexRoundTrips` (existing) | 49 live, 50 total, deleted id absent, same ids and scores |
| 5 | Model change excludes until re-embedded | `modelChangeExcludesUntilReembedded` (existing) | No-op on the same model; discard on a new model; only the re-embedded record is searchable; the marker holds the new model after a reopen |
| 5 | Marker without index | `markerWithoutIndexReportsRebuild` (existing; mentioned by name, no block) | The same model with no `hnsw.bin` reports a rebuild |
| 6 | **Closed store rejects vector operations** | `closedStoreRejectsVectorOperations` (new) | After `close()`: `insertEmbedding` throws `IllegalStateException`; `setIndexModel` throws `IllegalStateException`; `put` (with or without a vector) throws `IllegalStateException`; `search` and `searchIdentifiers` return empty lists; `get` of a stored id returns `null` and `size()` is 0; `flush()` returns normally and leaves `index.bin` loadable by a fresh store with all records |

The page shows the two new examples as code blocks taken from the test methods. Its
`SimilarityMetric.COSINE` block stays marked as a fragment.

### 5.2 Properties of the drift-guard test

These are unchanged from the existing class, and the two new methods follow them:

- It extends `TestSuiteBase`. Every `@Test` has an explicit `timeout`. The new methods use
  30–60 s, in line with their neighbors.
- No `@TestDepth`. Each method finishes in seconds, which matches the existing six and
  `HnswSearchTest`, so the whole class runs at every depth CI uses. Adding a depth would hide
  the guard from shallow runs for no gain.
- **It runs on any backend, with no data.** Every vector is synthesized with a fixed seed
  (`DiskStoreTestSupport.gaussianVector` and `gaussianValues`, and `vec`). Records are the
  in-module `TestRecordProto.TestRecord`. Stores live in a temporary directory created in
  `@Before` and deleted in `@After`. Nothing reads a curated library, a model file or an
  environment variable. Nothing is driver-specific: there is no Metal or OpenCL gate and no
  `Assume`.
- The assertions do not depend on the backend. They check ranks, set membership, file existence,
  exception types and counts, and they compare scores only within `1e-5`, which FP32 meets on
  every backend. Nothing asserts a dispatch count or a timing.
- No existing test is changed. The two methods are additions, so `test-integrity-check` sees no
  weakening, and the class Javadoc gains one sentence for each new claim.
- The load-listener counting in `searchIdentifiersLoadsNoRecords` relies on
  `ProtobufDiskStore.setLoadListener`, which is the same hook `ProtobufWaveDetailsStore` exposes
  for instrumentation. The listener fires only when a whole batch is loaded (`loadBatch`), not
  on a single-record read (`readRecord`), which `get` takes only when the batch cache is full
  and the record's batch is neither cached nor admitted. The test store must therefore keep its
  cache below capacity (few enough records that every batch fits), so that the `search` after
  `searchIdentifiers` loads a batch through `loadBatch` and the listener sees it; otherwise
  `search` would read each record on its own and fire no load, and the "at least one load"
  assertion would fail for the wrong reason. Because `searchIdentifiers` loads no record by any
  path, the test also asserts `getCachedBatchCount() == 0` after it, which does not depend on
  the listener at all.

`ProtobufWaveDetailsStoreTest` (`studio/compose`) and `HnswSearchTest` stay the guards for the
re-embedding layer and the detailed index behavior. The page continues to name them in "Where
each half is tested".

---

## 6. `llms.txt` and README cross-links

- **`llms.txt`, *ML and Training*, the "Vector Index" entry:** extend the description with "crash
  safety (what survives an interruption), the record-free `searchIdentifiers`, and the
  closed-store contract". Keep it a single line, matching its neighbors.
- **`llms.txt`, the `ml` module line:** no change. It already names
  `org.almostrealism.persist.index` and its main classes.
- **`engine/ml/README.md`, Protobuf Disk Store:**
  - The intro says `org.almostrealism.persist` provides the store, but the class is in
    `org.almostrealism.persist.index`. Correct the package name.
  - The HNSW snippet declares `PackedCollection<?> vector = new PackedCollection<>(shape(768))`,
    but `PackedCollection` is not generic, so the snippet does not compile. Rewrite it with the
    raw type, and label it as a fragment. It stays an API sketch, and the page holds the
    complete, tested examples.
  - Add a sentence after the `search` snippet: `searchIdentifiers(query, topK)` returns ids and
    scores without loading records.
  - Keep both existing links to `../../docs/internals/vector-index.md`.
- **The page** keeps its links to the README's "HnswIndex — Vector Search" and "Protobuf Disk
  Store" sections. Check the anchor `#hnswindex--vector-search` after editing the README
  headings. The headings are not expected to change.

---

## 7. Commit breakdown

The harness commits each session as a single commit. These are the logical phases, in the order
to do them:

1. **Examples first.** Add `searchIdentifiersLoadsNoRecords` and
   `closedStoreRejectsVectorOperations` to `VectorIndexExamplesTest`, and extend the class
   Javadoc. Run the class with `mcp__ar-test-runner__start_test_run` (`module: engine/ml`,
   `test_classes: ["VectorIndexExamplesTest"]`). All eight tests must pass before any prose is
   written from them.
2. **Page corrections.** Make the section 2, 5(a) and 6 edits and the Related Files edit, with
   code blocks copied from the passing test methods.
3. **Cross-links.** The README package name, the non-generic snippet, the `searchIdentifiers`
   sentence, and the `llms.txt` description.
4. **Verification.** Run the build validator (`checkstyle`, `code_policy`, `test_timeouts`,
   `duplicate_code`). Then run `scripts/check-temporary-identifiers.py` and
   `.claude/hooks/lib/inline_comment_check.py` over the branch diff (commands in the root
   `CLAUDE.md`), then `mvn clean install -DskipTests`.
5. **Tracker hygiene.** This is not a code commit. See section 9.

---

## 8. Risks

| Risk | Mitigation (recommended) |
|---|---|
| The concurrency prose drifts again, because the lock order changed twice in November | Describe the lock order as a rule ("monitor, then vector lock, never the reverse; an operation that needs only the index takes the vector lock alone"), not as a list of every method, and link the class. A rule survives a new method, while a list does not. Do not copy the class Javadoc's list of vector-only operations verbatim: it includes search, which also takes the monitor (open question 8). |
| `searchIdentifiersLoadsNoRecords` becomes order-sensitive if two results have equal scores | Use seeded Gaussian vectors in 16 dimensions (as `searchResultsSurviveReload` does). Ties have negligible probability there and are deterministic for a fixed seed. Compare scores within `1e-5`. |
| The load-listener assertion breaks if a future change makes `containsKey` load a batch | That would be a real regression of the "no record is loaded" contract, which is what the guard is for. Keep the assertion. |
| The "a search returns no results after close" claim depends on `close()` nulling the index and clearing the id map. A future change might make search throw instead | Assert the current behavior and describe it on the page. If the contract changes, the test fails and the page is updated with it. That is the purpose of the guard. |
| A writer copies a commit hash or tracker id onto the page while citing "what changed" | Section 2 of this plan is for the plan only. The page describes behavior, and the temporary-identifier check in section 7 step 4 catches any slip. |
| The README snippet is still unguarded after the fix | It is labeled as a fragment, and the page links to the guarded examples. See open question 3. |

---

## 9. Open questions (with a recommended answer each)

1. **Should this task stay open for a drift pass, or be closed as already done?**
   *Recommendation:* keep it open for this cycle and close it when the drift pass merges. Every
   original deliverable exists, but the page currently makes one false claim (use after close)
   and one misleading one (concurrency). A task whose "done when" is "walks the end-to-end
   pipeline" is not done while the walkthrough is wrong.
2. **Should the "insertEmbedding after close" follow-up be closed?**
   *Recommendation:* yes. Close it as fixed in code (the closed check in `insertEmbedding` and
   `setIndexModel`), and point to `closedStoreRejectsVectorOperations` as its regression guard
   once that test lands. No `TODO(review)` marker remains in `ProtobufDiskStore`.
3. **Should the README snippet be drift-guarded too?**
   *Recommendation:* no. Keep the README an API sketch, labeled as a fragment, and make it
   compile by eye. Two guarded copies of the same example would duplicate the page, and the
   earlier plan explicitly divided the work this way.
4. **Should the concurrency bullet move out of "Known limits"?**
   *Recommendation:* yes. Move it to a short "Thread safety" paragraph at the end of section 2,
   which is where the class Javadoc places it. Section 6 keeps only real limits: exact scoring,
   model identity kept in the marker, width changes, and use after close (now a contract, but
   still a misuse worth naming).
5. **Should the consumer's sidecar files (validated-model marker, prototype index) be documented
   on this page?**
   *Recommendation:* one sentence only, saying they belong to the consumer and not the index.
   They are audio-library concerns. The audio library documentation is their home, and this
   page should not grow an audio section.
6. **Should `searchIdentifiers` be added to the `DiskStore` interface?**
   *Recommendation:* not in this cycle. This is a documentation cycle with no API change. If the
   writing shows that a second `DiskStore` implementation would need it, file a follow-up task.
7. **What about the follow-up that asks the disk store to track model identity, not just
   dimension?** The persisted `hnsw.model` marker and `setIndexModel` now cover its first half.
   Its second half, the ID-only `hasEmbedding` presence check in `PrototypeDiscovery`, still
   stands.
   *Recommendation:* the owner re-triages it, narrowing it to the remaining discovery-side
   half. The page already describes that limit in prose and needs no change for it.
8. **Should the `ProtobufDiskStore` class Javadoc be corrected in this cycle?** Its "Thread
   safety" paragraph says search takes the vector-index lock alone, without the store's
   monitor. The code does not: `searchIdentifiers` calls `containsKey` (a `synchronized`
   method) for each candidate after releasing the vector lock, and `search` also calls `get`.
   The rule itself (monitor first, never the reverse) holds. Only the list of monitor-free
   operations is wrong.
   *Recommendation:* yes, a one-phrase Javadoc fix: list search as taking the two locks one
   after the other. This is a source change, which the "No production code changes" scope in
   section 1 excludes, so the approver must either allow this Javadoc edit or file it as its
   own task. The page must not repeat the inaccurate list either way.
   *Decision (this pass):* deferred, resolving the ambiguity. This drift pass stays
   documentation-only, so the Javadoc edit was filed as its own follow-up task rather than made
   here, and the page describes search's locking correctly without repeating the inaccurate list.
9. **How far should the README `PackedCollection` genericity fix reach?** Section 6 corrects
   the HNSW snippet, where `new PackedCollection<>(shape(768))` does not compile because
   `PackedCollection` is not generic. But the `PackedCollection<?>` form it uses appears in
   about a dozen other places in `engine/ml/README.md` (the `StateDictionary` examples and the
   generation walkthrough), so the file already mixes the raw type and the wildcard form, and
   fixing only the HNSW snippet leaves that inconsistency in place.
   *Recommendation:* fix only the HNSW snippet in this cycle — it is the one in the vector-index
   scope. The `PackedCollection<?>` wildcard the README uses elsewhere does not compile either:
   `PackedCollection` is not generic, so parameterizing it is an error wherever it appears, not a
   mere stylistic oddity (the HNSW line in fact does both, declaring `PackedCollection<?>` and
   assigning `new PackedCollection<>(...)`). The README-wide convention is therefore a real but
   separate, larger cleanup spanning the `StateDictionary` examples and the generation
   walkthrough; file it as its own follow-up rather than widening this pass.
   *Decision (this pass):* only the HNSW snippet was fixed here (and labeled a fragment); the
   README-wide cleanup was filed as its own follow-up task.
10. **Should reads after `close()` be documented as they behave, or changed to throw?**
   `close()` clears the id map and the batch cache, and only `put` checks `closed` on the record
   side. So `get` returns `null`, `containsKey` returns `false`, `size()` and `allIds()` are
   empty, `scan` visits nothing and `delete` returns quietly, all as if the store were empty.
   Writes and vector operations, by contrast, throw `IllegalStateException`. A caller that reads
   a closed store gets a wrong answer with no error.
   *Recommendation:* in this cycle, document the current behavior on the page and assert `get`
   and `size()` in `closedStoreRejectsVectorOperations`, so the guard catches a change either
   way. Whether reads should throw too is an API change outside this documentation cycle; if
   the approver wants it, file it as its own task, and the page and test change with it.
   *Decision (this pass):* the current behavior was documented and asserted; whether reads
   should throw was filed as its own follow-up task.
