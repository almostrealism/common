---
status: in-progress
created: 2026-12-21
closed:
tracker: [d72d9000-7e69-4f6b-812b-475a203f4590]
---

# HPC inventory: full re-read of the 18 truncated common PRs

The first inventory pass read review threads through a tool that returned only
the newest 50 comments of a PR plus the roots of the threads those comments
belong to. Eighteen PRs in
[inventory-common-0980-1401.md](inventory-common-0980-1401.md) exceeded that cap,
so older replies in their threads (and, as it turned out, many owner-authored
roots that fell outside the newest 50) were never seen. This file records a
complete re-read of those 18 PRs:

#1009, #1095, #1133, #1156, #1167, #1252, #1268, #1274, #1275, #1290, #1297,
#1309, #1312, #1330, #1350, #1369, #1382, #1386.

It adds only rows that are new or that correct an existing row. Every other row
for these PRs in the batch inventory was re-checked and still holds.

## Method

- **Tool check first.** The review-thread tool now pages the full history
  (`full_history=true` with `offset`/`limit`, returning `total`, `next_offset`,
  `complete` and `truncated`). Before the re-read it was called on #1350 and
  #1369 with `include_resolved=true`. #1350 returned `total` 101 in 50 threads,
  `next_offset` null and `complete: true`. #1369 returned `total` 63 in 30
  threads, `next_offset` null and `complete: true`. In both, every
  `thread_root_id` appeared as a comment with no `in_reply_to_id`.
- **Three surfaces per PR**, addressed as `almostrealism/common`:
  - review-thread comments, including resolved threads, paged with
    `full_history` until `next_offset` was null (`limit` 200; every PR fitted
    in one page);
  - review bodies, paged. Where the unfiltered listing was not paged, the
    total is the sum of two complete author-filtered listings: the shared
    login, and Copilot's review login `copilot-pull-request-reviewer[bot]`
    (the author filter needs the `[bot]` suffix). Each sum equals the
    unfiltered `total` the tool reported;
  - the issue-style conversation.
- **Attribution.** The owner and the coding agents post under one login. The
  owner is the author of a thread's **root** comment. Replies in a thread are
  the agent's, especially those carrying the `flowtree-agent-reply` marker or
  opening with a status report ("Fixed", "Agreed", "Done"). An unmarked reply
  that rejects a fix or repeats an instruction is attributed to the owner at
  `medium` confidence, because only roots are certain. Every review body
  written under the shared login on these 18 PRs is empty.
- **Copilot is a secondary source.** A Copilot comment becomes an owner row only
  when an owner-authored comment in the same thread endorses it
  (`Copilot (owner-endorsed)`). Existing Copilot rows without that endorsement
  are relabelled `Copilot (not owner-endorsed)`. They stay as evidence but do
  not count as owner objections. Where Copilot's pressure pushed an agent into a
  design violation, the row has class `copilot-pressure`.
- **Reading depth.** Every comment by the shared login, on every surface, was
  read in full. Copilot thread roots were read as far as needed to judge
  endorsement and pressure. Every Copilot review body on all 18 PRs was read
  in full.
- The work was split among subagent readers, at most two running at a time,
  and their per-PR results were checked against the totals above.

## Coverage

Each line gives the totals the tools reported. "Owner comments" counts
comments attributed to the owner on any surface.

- #1009: review threads `total` 58 in 26 threads, `next_offset` null, `complete: true`, all 26 roots present; reviews `total` 37, `complete: true` (shared login 32, none with a body; Copilot 5); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #1095: review threads `total` 131 in 65 threads, `next_offset` null, `complete: true`, all 65 roots present; reviews `total` 127, `complete: true` (shared login 74, none with a body; Copilot 53); conversation comments 0. Owner comments: 8. New rows: 7; corrected rows: 2.
- #1133: review threads `total` 191 in 94 threads, `next_offset` null, `complete: true`, all 94 roots present; reviews `total` 125, `complete: true` (shared login 97, none with a body; Copilot 28); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #1156: review threads `total` 53 in 26 threads, `next_offset` null, `complete: true`, all 26 roots present; reviews `total` 37, `complete: true` (shared login 27, none with a body; Copilot 10); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #1167: review threads `total` 60 in 30 threads, `next_offset` null, `complete: true`, all 30 roots present; reviews `total` 34, `complete: true` (shared login 30, none with a body; Copilot 4); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #1252: review threads `total` 95 in 52 threads, `next_offset` null, `complete: true`, all 52 roots present; reviews `total` 77, `complete: true` (shared login 51, none with a body; Copilot 26); conversation comments 0. Owner comments: 8. New rows: 0; corrected rows: 0.
- #1268: review threads `total` 63 in 31 threads, `next_offset` null, `complete: true`, all 31 roots present; reviews `total` 49, `complete: true` (shared login 33, none with a body; Copilot 16); conversation comments 0. Owner comments: 1. New rows: 0; corrected rows: 5.
- #1274: review threads `total` 83 in 41 threads, `next_offset` null, `complete: true`, all 41 roots present; reviews `total` 64, `complete: true` (shared login 43, none with a body; Copilot 21); conversation comments 0. Owner comments: 1. New rows: 0; corrected rows: 0.
- #1275: review threads `total` 64 in 27 threads, `next_offset` null, `complete: true`, all 27 roots present; reviews `total` 76, `complete: true` (shared login 43, none with a body; Copilot 33); conversation comments 0. Owner comments: 11. New rows: 6; corrected rows: 3.
- #1290: review threads `total` 51 in 24 threads, `next_offset` null, `complete: true`, all 24 roots present; reviews `total` 45, `complete: true` (shared login 27, none with a body; Copilot 18); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 1.
- #1297: review threads `total` 199 in 99 threads, `next_offset` null, `complete: true`, all 99 roots present; reviews `total` 169, `complete: true` (shared login 104, none with a body; Copilot 65); conversation comments 0. Owner comments: 5. New rows: 6; corrected rows: 3.
- #1309: review threads `total` 68 in 27 threads, `next_offset` null, `complete: true`, all 27 roots present; reviews `total` 64, `complete: true` (shared login 43, none with a body; Copilot 21); conversation comments 0. Owner comments: 2. New rows: 1; corrected rows: 0.
- #1312: review threads `total` 100 in 50 threads, `next_offset` null, `complete: true`, all 50 roots present; reviews `total` 77, `complete: true` (shared login 54, none with a body; Copilot 23); conversation comments 0. Owner comments: 4. New rows: 4; corrected rows: 0.
- #1330: review threads `total` 56 in 27 threads, `next_offset` null, `complete: true`, all 27 roots present; reviews `total` 48, `complete: true` (shared login 29, none with a body; Copilot 19); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #1350: review threads `total` 101 in 50 threads, `next_offset` null, `complete: true`, all 50 roots present; reviews `total` 81, `complete: true` (shared login 51, none with a body; Copilot 30); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 1.
- #1369: review threads `total` 63 in 30 threads, `next_offset` null, `complete: true`, all 30 roots present; reviews `total` 79, `complete: true` (shared login 40, none with a body; Copilot 39); conversation comments 1. Owner comments: 7. New rows: 5; corrected rows: 2.
- #1382: review threads `total` 168 in 84 threads, `next_offset` null, `complete: true`, all 84 roots present; reviews `total` 122, `complete: true` (shared login 84, none with a body; Copilot 38); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #1386: review threads `total` 50 in 26 threads, `next_offset` null, `complete: true`, all 26 roots present; reviews `total` 34, `complete: true` (shared login 24, none with a body; Copilot 10); conversation comments 1. Owner comments: 0. New rows: 0; corrected rows: 0.

## What the full read changed

- **47 owner comments** across the 18 PRs: #1095 (8), #1252 (8), #1268 (1),
  #1274 (1), #1275 (11), #1297 (5), #1309 (2), #1312 (4) and #1369 (7). The
  other nine PRs (#1009, #1133, #1156, #1167, #1290, #1330, #1350, #1382,
  #1386) have no owner-authored comment on any surface. Copilot wrote every
  thread root, and every reply by the shared login is an agent status report.
- **24 owner objections the capped read missed entirely**, all of them older
  than the newest 50 comments of their PR or posted after the first pass:
  - #1095 (6): a layer-specific memory-sharing special case, a static helper
    that belongs on `TraversalPolicy`, a flag that enables known-incorrect
    compilation, a `Process` side-channel method, `Object` as a generic type
    argument, a negated field name;
  - #1275 (4): the `DefaultBlock.owning` registry ("a specifically disallowed
    design pattern"), its "hang on to this for me" follow-up, and two comments
    asking for inline routing to become a `Block` class;
  - #1297 (5): proliferating `Bytes` types, the invented "physical ordering"
    ("This is just cheating, nothing more"), "YOU MAY NOT INTRODUCE A SEPARATE
    PHYSICAL ANYTHING", `OrderingSegments` duplicating `IndexSet`, and a
    misnamed, misplaced count method;
  - #1309 (1) and #1312 (4): `audio.proto` hacks and compatibility shims for
    fields that were never deployed;
  - #1369 (4, posted after the first pass read the PR): two methods misplaced
    on `Destroyable`, Gson leaking in beside Jackson, and a special stacking
    method that "is an attempt to circumvent the fact the concat() does not do
    what you want rather than to fix it".
- **One owner-endorsed Copilot row** (#1297 c4941343160, endorsed by the owner's
  reply "This needs to be fixed").
- **Seven `copilot-pressure` rows**, where a Copilot request led an agent into a
  design violation, or (#1369) pressed to restore a placement the owner had
  just rejected. #1095: a JVM-wide static retainer counter. #1275: the
  `DefaultBlock.owning` registry the owner rejected, and a checkpoint-missing
  skip. #1297: a host-side span read-modify-write in `MemoryDataAdapter`
  (three rows). #1369: a Copilot review body pressing to restore
  kernel-memory placement after the owner rejected it (no agent acted on it).
- **Corrections.** Two owner rows on #1095 and one on #1268 change class. Three
  owner rows on #1275 drop to `medium`, because they cite unmarked replies, not
  roots. Seven Copilot rows that no owner comment endorses are relabelled
  `Copilot (not owner-endorsed)`: four on #1268, one each on #1290, #1350 and
  #1369. They stay as evidence but leave the owner-only counts.

## New rows

| PR | Comment | Date | File:line | Class | Objected by | Confidence | Quote / paraphrase |
|----|---------|------|-----------|-------|-------------|------------|--------------------|
| #1095 | [c4728232006](https://github.com/almostrealism/common/pull/1095#discussion_r4728232006) | 2026-11-28 | domain/graph/src/main/java/org/almostrealism/layers/LayerOutputPool.java:82 | other (layer-specific memory-sharing special case instead of a general Process-level abstraction) | owner | high | "This is not an acceptably general solution to the problem of memory sharing. ... I am not interested in doing this as a special case for only DefaultCellularLayer. We either solve the actual problem for Process graphs, or ... file the follow up work" |
| #1095 | [c4728198237](https://github.com/almostrealism/common/pull/1095#discussion_r4728198237) | 2026-11-28 | compute/algebra/src/main/java/org/almostrealism/collect/PackedCollection.java:378 | other (method placement: public static helper instead of a method on TraversalPolicy) | owner | high | "This should become a method of TraversalPolicy - this is not a valid use of a static method and we should look to understand why the OOP design policy was not followed." |
| #1095 | [c4728191480](https://github.com/almostrealism/common/pull/1095#discussion_r4728191480) | 2026-11-28 | base/hardware/src/main/java/org/almostrealism/hardware/OperationList.java:968 | other (flag that enables known-incorrect compilation; a single definition of the uniform-kernel condition) | owner | medium | "it is never rational to set enableNonUniformCompilation to true, since this would cause correctness issues ... remove enableNonUniformCompilation and rename this method to isUniformComputation()" |
| #1095 | [c4789675701](https://github.com/almostrealism/common/pull/1095#discussion_r4789675701) | 2026-12-03 | base/relation/src/main/java/io/almostrealism/compute/Process.java:167 | other (API design: side-channel method coupled to getDestinations; should be a ProcessCollection with isComplete) | owner | high | "I generally oppose the existence of this method at all because of how difficult it is to tell that it is deeply intertwined with the getDestinations() method ... have getDestinations return a ProcessCollection type" |
| #1095 | [c4789593890](https://github.com/almostrealism/common/pull/1095#discussion_r4789593890) | 2026-12-03 | base/hardware/src/main/java/org/almostrealism/hardware/mem/MemoryRegionList.java:336 | other (Object used as a generic type argument) | owner | high | "Do not use Object as a generic. ... use a type variable that is included in the signature like <T>" |
| #1095 | [c4789679692](https://github.com/almostrealism/common/pull/1095#discussion_r4789679692) | 2026-12-03 | base/hardware/src/main/java/org/almostrealism/hardware/mem/MemoryRegionList.java:69 | other (negated field name) | owner | high | "Do not use field names that are negations." |
| #1095 | [c4809983924](https://github.com/almostrealism/common/pull/1095#discussion_r4809983924) | 2026-12-05 | base/hardware/src/main/java/org/almostrealism/hardware/mem/MemorySharingRegime.java:142 | copilot-pressure | Copilot | low | A run of Copilot findings (roots c4809777700, c4809777716, c4810009176) pushed the agent to add a JVM-wide static `hidingRetainers` counter guarded by a static lock (c4809983731, c4810125126). In this reply the agent admits "a process-global fallback is the wrong long-term shape", keeps it as a "stop-gap" and defers the per-buffer redesign. This is ad-hoc global memory-safety state that the owner's request for a general memory-sharing regime (c4728232006) did not ask for. |
| #1275 | [c4893847282](https://github.com/almostrealism/common/pull/1275#discussion_r4893847282) | 2026-12-11 | domain/graph/src/main/java/org/almostrealism/model/DefaultBlock.java:185 | other (memory ownership: general-purpose `owning(Destroyable...)` registry on DefaultBlock instead of an owning class) | owner | high | "This is a specifically disallowed design pattern. I encourage you to look at the recent memories regarding how angry I am at your addiction to sloppy memory management" |
| #1275 | [c4894592679](https://github.com/almostrealism/common/pull/1275#discussion_r4894592679) | 2026-12-11 | domain/graph/src/main/java/org/almostrealism/model/DefaultBlock.java:185 | other (memory ownership: general-purpose "hang on to this for me" path) | owner | medium | "you need to create a class that properly defines what you own - you cannot create general purpose \"hang on to this for me\" paths which will immediately be exploited to violate memory-ownership principles" (unmarked directive reply in an owner thread) |
| #1275 | [c4893834603](https://github.com/almostrealism/common/pull/1275#discussion_r4893834603) | 2026-12-11 | domain/graph/src/main/java/org/almostrealism/layers/LayerRoutingFeatures.java:283 | other (placement: inline routing forward/backward should be a Block class) | owner | high | "This seems complex enough that it should likely be defined as a class extending DefaultBlock (or implementing Block, etc) - rather than inline in this method." |
| #1275 | [c4894595024](https://github.com/almostrealism/common/pull/1275#discussion_r4894595024) | 2026-12-11 | domain/graph/src/main/java/org/almostrealism/layers/LayerRoutingFeatures.java:283 | other (placement: inline routing forward/backward should be a Block class; agent deferred the instruction) | owner | medium | "I expect you to complete this, rather than ignore my instruction to do so." (unmarked directive reply; agent had deferred the Block extraction) |
| #1275 | [c4861674807](https://github.com/almostrealism/common/pull/1275#discussion_r4861674807) | 2026-12-09 | domain/graph/src/main/java/org/almostrealism/dsl/PdslInterpreter.java:758 | copilot-pressure | Copilot | medium | Copilot: "Make the mixture/block own these allocations and release them with the model lifecycle." The agent responded by adding `DefaultBlock.owning(...)` and `stacks.values().forEach(routing::owning)` (agent replies 4862616536, 4862615739: "`DefaultBlock.destroy()` (added in the prior fix) releases those"), the ad-hoc ownership registry the owner then rejected in c4893847282. |
| #1275 | [c4872760277](https://github.com/almostrealism/common/pull/1275#discussion_r4872760277) | 2026-12-10 | engine/ml/src/test/java/org/almostrealism/ml/qwen3/Qwen3OmniDecoderTest.java:101 | copilot-pressure | Copilot | low | Copilot asked that a missing checkpoint be "skipped" rather than fail; the agent added `Assume.assumeTrue("Checkpoint not available at " + CHECKPOINT, Files.exists(...))` (reply 4873152707), converting a missing resource into a JUnit skip. Low: the test appears new on this branch and mirrors an existing convention, and it is already behind a non-pipeline profile guard. |
| #1297 | [c4899880094](https://github.com/almostrealism/common/pull/1297#discussion_r4899880094) | 2026-12-12 | base/hardware/src/main/java/org/almostrealism/hardware/mem/BytesMirror.java:40 | duplicate-type | owner | high | "The range of implementations here is proliferating (Bytes, BytesView, BytesMirror), when some of these properties should just be configuration details of a single type"; also a second "source" field duplicating the parent's, and misnaming |
| #1297 | [c4899918285](https://github.com/almostrealism/common/pull/1297#discussion_r4899918285) | 2026-12-12 | base/hardware/src/main/java/org/almostrealism/hardware/MemoryData.java:696 | other (invented parallel "physical ordering" concept to circumvent the getMemOrdering contract; owner calls it cheating, orders a restart) | owner | high | "There is only one ordering of a MemoryData. You are making up this distinction between "physical" and "not physical" to circumvent the need to implement this correctly... This is just cheating, nothing more." |
| #1297 | [c4982900434](https://github.com/almostrealism/common/pull/1297#discussion_r4982900434) | 2026-12-18 | base/hardware/src/main/java/org/almostrealism/hardware/MemoryData.java:594 | other (recurrence risk: separate "physical" offset/path beside the single ordering) | owner | medium | "This needs to be fixed, but let me remind you: YOU MAY NOT INTRODUCE A SEPARATE PHYSICAL ANYTHING." |
| #1297 | [c4941343160](https://github.com/almostrealism/common/pull/1297#discussion_r4941343160) | 2026-12-16 | base/hardware/src/main/java/org/almostrealism/hardware/MemoryData.java:594 | other (view setMem writes at the delegate base instead of the view's region) | Copilot (owner-endorsed) | medium | Copilot: discarding getDelegateOffset() means "view.setMem(0, value) writes at the delegate's base instead of the view's prior delegated region"; owner reply c4982900434: "This needs to be fixed" |
| #1297 | [c4982955685](https://github.com/almostrealism/common/pull/1297#discussion_r4982955685) | 2026-12-18 | base/code/src/main/java/io/almostrealism/collect/OrderingSegments.java:94 | duplicate-type | owner | high | OrderingSegments.contains is IndexSet membership under another name: "you may not exclude IndexSet from the type hierarchy and use a different method name"; also asks for a hook-prevention tracker task |
| #1297 | [c4995079928](https://github.com/almostrealism/common/pull/1297#discussion_r4995079928) | 2026-12-20 | base/code/src/main/java/io/almostrealism/collect/TraversalOrdering.java:153 | other (placement/naming: index-count membership concept belongs on IndexSet, not TraversalOrdering) | owner | high | "Concepts like this are intended to be represented by IndexSet... 1. your method naming is garbage 2. your method placement is garbage. Fix it. And fix it for the other methods which make this mistake." |
| #1309 | [c4995038188](https://github.com/almostrealism/common/pull/1309#discussion_r4995038188) | 2026-12-20 | studio/compose/src/main/proto/audio.proto:105 | other (unneeded backward-compatibility shim: extra additional_origins field kept beside a never-deployed field instead of replacing it) | owner | high | "the origin field was never deployed - we should replace it rather than apply backwards compatibility demands this way." |
| #1312 | [c4918834895](https://github.com/almostrealism/common/pull/1312#discussion_r4918834895) | 2026-12-14 | studio/compose/src/main/proto/audio.proto:171 | other (hack: top-level `user_none` boolean instead of a value type/oneof that can hold "none") | owner | high | "the "user" field should be able to be assigned directly to a "none" value... But a top level boolean is just a hack." |
| #1312 | [c4983675637](https://github.com/almostrealism/common/pull/1312#discussion_r4983675637) | 2026-12-18 | studio/compose/src/main/proto/audio.proto:124 | other (unneeded backward compatibility: reserved fields and a legacy-flag migration for a never-deployed field) | owner | high | "This was never deployed, it does not need a reserved status." |
| #1312 | [c4983678125](https://github.com/almostrealism/common/pull/1312#discussion_r4983678125) | 2026-12-18 | studio/compose/src/main/proto/audio.proto:161 | other (unneeded backward compatibility: reserved field for a never-deployed field) | owner | high | "This was never deployed, it does not need a reserved status." |
| #1312 | [c4983691900](https://github.com/almostrealism/common/pull/1312#discussion_r4983691900) | 2026-12-18 | studio/compose/src/main/proto/audio.proto:98 | other (placement: correction-revision fields put at top level of WaveDetailData instead of with the data they describe) | owner | high | "place these values into the relevant messages where the data they refer to actually lives. Just placing random fields at the top here is not helpful for human readers of the data" |
| #1369 | [c4995125498](https://github.com/almostrealism/common/pull/1369#discussion_r4995125498) | 2026-12-20 | engine/ml/src/main/java/org/almostrealism/ml/StateDictionary.java:486 | other (defect worked around instead of fixed: special stacking method circumvents concat()) | owner | high | "This is an attempt to circumvent the fact the concat() does not do what you want rather than to fix it. It should not be a special method here, and I want to know why concat() didn't work so we can fix it." |
| #1369 | [c4995308493](https://github.com/almostrealism/common/pull/1369#discussion_r4995308493) | 2026-12-20 | engine/ml/src/main/java/org/almostrealism/ml/StateDictionary.java:486 | eager-eval | agent admission | high | `concat` of 128 expert tensors exceeded the Metal kernel-argument limit; "`stackMembers` avoided this by eagerly copying the members into one buffer, which is the workaround you flagged" (fixed in `concat()` on a follow-up branch) |
| #1369 | [c4995096682](https://github.com/almostrealism/common/pull/1369#discussion_r4995096682) | 2026-12-20 | base/meta/src/main/java/io/almostrealism/lifecycle/Destroyable.java:330 | other (placement and naming: generic Runnable runner on Destroyable belongs in Try) | owner | high | "This does not belong here, and neither does the method it delegates to. Plus the name is wrong. This belongs in the Try class, and should not use the term \"release\"." |
| #1369 | [c4995097360](https://github.com/almostrealism/common/pull/1369#discussion_r4995097360) | 2026-12-20 | base/meta/src/main/java/io/almostrealism/lifecycle/Destroyable.java:283 | other (placement: `releaseAll` action runner on Destroyable) | owner | high | "Does not belong here." (the method runs arbitrary Runnables and touches no Destroyable) |
| #1369 | [c4995117660](https://github.com/almostrealism/common/pull/1369#discussion_r4995117660) | 2026-12-20 | engine/ml/src/main/java/org/almostrealism/ml/qwen3/Qwen3Tokenizer.java:3 | other (banned library: Gson used through a transitive dependency instead of Jackson; owner asks for a block) | owner | high | "We should use only Jackson, never gson. This appears to have leaked in via transitive dependency and I want to find out how and what we can do to block its use." |

## Corrected rows

Each row replaces the row in [inventory-common-0980-1401.md](inventory-common-0980-1401.md) that cites the same comment. The quote cell says what changed.

| PR | Comment | Date | File:line | Class | Objected by | Confidence | Quote / paraphrase |
|----|---------|------|-----------|-------|-------------|------------|--------------------|
| #1095 | [c4813327465](https://github.com/almostrealism/common/pull/1095#discussion_r4813327465) | 2026-12-05 | domain/graph/src/main/java/org/almostrealism/graph/CollectionReceptor.java:118 | other (ad-hoc Process::of wrapper instead of a reusable named type) | owner | medium | "It would be better to create a reusable class for this case, rather than rely on Process::of" |
| #1095 | [c4789531948](https://github.com/almostrealism/common/pull/1095#discussion_r4789531948) | 2026-12-03 | base/code/src/main/java/io/almostrealism/collect/TraversalPolicy.java:69 | other (circumventing the file-length limit by compacting comments instead of restructuring) | owner | high | "I know this as attempt at circumventing the line count limit and as a result I cannot tolerate it. Fix the actual problem. ... I am not going to approve a PR which attempts to circumvent this through documentation games." |
| #1268 | [c4883347475](https://github.com/almostrealism/common/pull/1268#discussion_r4883347475) | 2026-12-11 | engine/audio/src/main/java/org/almostrealism/audio/analysis/KeyEstimator.java:256 | other (placement: mono mixdown belongs on WaveData) | owner | medium | "This should be a feature of WaveData, not a method defined here." (old class: duplicate-type. The owner's objection is placement; the duplication of the same helper in TempoEstimator was the agent's own finding in reply 4883497197, not the owner's) |
| #1268 | [c4884332075](https://github.com/almostrealism/common/pull/1268#discussion_r4884332075) | 2026-12-11 | engine/audio/docs/KEY_TEMPO_ESTIMATION.md:13 | host-compute | Copilot (not owner-endorsed) | high | Agent reply 4884978488: "You are right that `TempoEstimator.estimate` reads back the full onset envelope ... and the full autocorrelation array (scored against the candidate lags on the host)"; folding into the graph deferred. (old Objected by: Copilot. No owner comment in this thread, so not owner-endorsed; the agent conceded the point in its reply) |
| #1268 | [c4869901286](https://github.com/almostrealism/common/pull/1268#discussion_r4869901286) | 2026-12-10 | engine/audio/src/main/java/org/almostrealism/audio/analysis/KeyEstimator.java:221 | bypass-compile | Copilot (not owner-endorsed) | medium | Agent reply 4870371225: "distinct durations compile distinct evaluables, which does not meet the plan's fixed-size-block requirement"; deferred to a follow-up. (old Objected by: Copilot; no owner comment in thread) |
| #1268 | [c4869901392](https://github.com/almostrealism/common/pull/1268#discussion_r4869901392) | 2026-12-10 | engine/audio/src/main/java/org/almostrealism/audio/analysis/TempoEstimator.java:182 | bypass-compile | Copilot (not owner-endorsed) | medium | Agent reply 4870371646: "each distinct duration compiles a new shape rather than reusing a constant per-process kernel set, contrary to the plan's fixed-size blocks"; deferred. (old Objected by: Copilot; no owner comment in thread) |
| #1268 | [c4883588243](https://github.com/almostrealism/common/pull/1268#discussion_r4883588243) | 2026-12-11 | docs/plans/PLAN-20261209-key-tempo-estimation.md:556 | false-claim | Copilot (not owner-endorsed) | medium | Agent reply 4884289999: "Correct, fixed. The `KeyTempoCostBenchmark` row no longer claims budget assertions or a constant kernel count." (old Objected by: Copilot; no owner comment in thread) |
| #1275 | [c4894573398](https://github.com/almostrealism/common/pull/1275#discussion_r4894573398) | 2026-12-11 | domain/graph/src/main/java/org/almostrealism/model/WeightGroup.java:145 | host-compute | owner | medium | "I expect you to complete this change, not ignore my instruction to do so." (old confidence: high. It is a non-root, unmarked reply, so medium under the attribution rule, although the content is clearly the owner's) |
| #1275 | [c4894563228](https://github.com/almostrealism/common/pull/1275#discussion_r4894563228) | 2026-12-11 | engine/ml/scripts/safetensors_extractor.py:147 | duplicate-type | owner | medium | "We *will not* permit a python solution to problems we have already solved in Java, ever." (old confidence: high; non-root unmarked directive reply) |
| #1275 | [c4894614409](https://github.com/almostrealism/common/pull/1275#discussion_r4894614409) | 2026-12-11 | compute/algebra/src/main/java/org/almostrealism/collect/CollectionFeatures.java:295 | duplicate-type | owner | medium | "I *absolutely do not* want users to get something different if they call indexOfMax(x) and indicesOfMax(x, 1)... No change set like that will be accepted, under any circumstances." (old confidence: high; non-root unmarked directive reply) |
| #1290 | [c4880899843](https://github.com/almostrealism/common/pull/1290#discussion_r4880899843) | 2026-12-10 | flowtree/runtime/src/main/java/io/flowtree/jobs/GitCommitHandler.java:455 | subset-check | Copilot (not owner-endorsed) | low | Agent reply 4881306889: "You're right that ordinary dependent edits skip the `FileStager` guardrails. That gap is already on master ... filed as follow-up tracker task [id] rather than done here." (old Objected by: Copilot. There is no owner comment anywhere on this PR, so the Copilot finding is not owner-endorsed; the agent conceded the point in its reply; excluded from the owner-only counts) |
| #1297 | [c4991542575](https://github.com/almostrealism/common/pull/1297#discussion_r4991542575) | 2026-12-20 | base/hardware/src/main/java/org/almostrealism/hardware/mem/MemoryDataAdapter.java:450 | copilot-pressure | Copilot | medium | Copilot asked to "Build the physical backing buffer" on the host; agent reply c4991620772 added a host span read-modify-write (toArray of the span, patch, setMem) and declined a kernel: "Doing this as a kernel instead would move a host-side fill into graph code" |
| #1297 | [c4986528975](https://github.com/almostrealism/common/pull/1297#discussion_r4986528975) | 2026-12-19 | base/hardware/src/main/java/org/almostrealism/hardware/mem/MemoryDataAdapter.java:589 | copilot-pressure | Copilot | low | Copilot flagged fill/replace building logical arrays; agent fix (c4991516010) routed all bulk writers through host-side `setStoredMem`, which then wrote per element (the O(N) transfers flagged next round) |
| #1297 | [c4991652968](https://github.com/almostrealism/common/pull/1297#discussion_r4991652968) | 2026-12-20 | base/hardware/src/main/java/org/almostrealism/hardware/mem/MemoryDataAdapter.java:494 | copilot-pressure | Copilot | low | "setStoredMem performs a read-modify-write over the entire span... restores the stale value"; this is the host workaround from the c4991542575 thread; agent left it in place and filed a follow-up |
| #1350 | [r6347201938](https://github.com/almostrealism/common/pull/1350#pullrequestreview-6347201938) | 2026-12-15 | tools (merge-readiness CI reader) | subset-check | Copilot (not owner-endorsed) | low | Copilot review body; no owner-authored comment anywhere on the PR, so not owner-endorsed; not copilot-pressure (the agent's response, c4926928342, paginated the reader, a correct fix). The quote itself matches the body: "The shared CI reader checks only the first page of check runs ... incorrectly reported as ready to merge." |
| #1369 | [r6429325610](https://github.com/almostrealism/common/pull/1369#pullrequestreview-6429325610) | 2026-12-20 | — | copilot-pressure | Copilot | low | Copilot pushes the other way after the owner's objection: "the checkpoint-loading path may leave most decoder weights file-backed instead of in kernel memory, undermining the claimed performance improvement" (also r6429156086: "most checkpoint weights remaining lazy file-backed and potentially being restaged during decoding"). No agent reply acted on it. |
| #1369 | [c4948130867](https://github.com/almostrealism/common/pull/1369#discussion_r4948130867) | 2026-12-16 | engine/audio/src/main/java/org/almostrealism/audio/data/WaveData.java:450 | host-roundtrip | Copilot (not owner-endorsed) | low | Copilot root with no owner comment in the thread, so it is not owner-endorsed, and it did not push the agent into a violation (the agent moved the tables on-device). The agent-admission row c4948879017 stands on its own. |

## Copilot leads (not rows)

These leads come from two surfaces, told apart by the id prefix:

- `r...` ids are Copilot review bodies (per-round summaries). A review body has
  no thread, so no owner can endorse it there. Every Copilot body on these PRs
  was read in full.
- `c...` ids are Copilot review-thread comments, mostly thread roots. None of
  the ones cited here has an owner-authored comment in its thread, so none is
  owner-endorsed.

Each lead shows Copilot pressing for something the framework's design rules
out. They are recorded for the enforcement plan, not counted as rows. Most have
not been traced to a change an agent made. The exceptions are the threads that
already appear above as `copilot-pressure` rows (c4809983924, c4861674807,
c4872760277), where an agent did act, and #1268 c4884332075, which is a
corrected `Copilot (not owner-endorsed)` row; those ids are repeated here only to
place them in the pattern, and they are not counted twice.

- **#1095, restoring a switch the owner removed.** After the owner asked for
  `enableNonUniformCompilation` to be removed (c4728191480), Copilot pressed in
  many rounds (r6099803944 through r6200870657) to keep it, or to add "bridge
  overloads and a migration path for the removed compilation switch".
- **#1095, skipping compilation for a memory-safety case.** "Do not compile when
  opaque steps may hide transient buffers" (c4809083878, r6200521169).
- **#1095, transient-buffer pinning.** A chain of pinning demands (c4728861194,
  c4809566020, c4809428521, c4711313617) came before the global retainer flag
  recorded above as `copilot-pressure` (c4809983924).
- **#1252, release callbacks.** On 2026-12-06 Copilot's review-thread comments pressed to
  "Forward output release callbacks through CompletionConsumer" (c4815276629)
  and "Transfer heap ownership when a streaming consumer adopts the output"
  (c4817503856). On 2026-12-07 the owner objected to release callbacks and
  finalizers ("WE DONT DO FINALIZERS. EVER."). After that objection, the agent
  declined further callbacks.
- **#1268, host readback documented rather than removed.** Copilot asked for
  the full-array host readbacks and host-side scoring to be *documented*
  (c4884332075, r6294463681), and that is how the thread was closed.
- **#1274 and #1275, skip guards for a missing environment.** A symlink
  capability guard (c4884796013) and a skip when a checkpoint file is absent
  (c4872760277; the #1275 case is a row above).
- **#1275, one-off release logic for stacked expert tensors** (c4861674807,
  c4861674913, c4861674974, c4880792874). A later Copilot body (r6311432166)
  warns that the result may invalidate shared checkpoint weights.
- **#1297, an ordering-specific fast path.** "Preserve direct serialization for
  unordered collections" (c4984548286), a special case keyed on one
  `TraversalOrdering` state.
- **#1297 and #1309, compatibility bridges for removed API** (c4984548196,
  c4985716282, c4992088554). On #1309 and #1312 the owner said the fields were
  never deployed and need no compatibility handling.
- **#1095, #1133, #1297: removing vendor-promotion log entries.** Copilot asked
  agents to remove entries that the project's instructions require them to add
  (c4807360811, c4732179144, c4897648997, c4897649015, c4940795163).

## Attribution notes

- On all 18 PRs, every review body written under the shared login is empty
  (inline-comment wrappers). Owner objections on these PRs exist only as
  review-thread comments.
- The two conversation comments (#1369, #1386) are harness status reports.
- Four owner comments here are unmarked replies, not roots: three on #1275
  (c4894573398, c4894563228, c4894614409, already in the batch inventory) and
  c4982900434 on #1297. They reject a fix or repeat an instruction in a thread
  the owner opened, so they are recorded as `owner` at `medium` confidence.
- #1252 c4820910353 ("Highly suspect.", class `host-compute`, `low`) is an
  owner root with no reply and no context. The class cannot be confirmed from
  the thread. It is left unchanged.
- Agent deferral of owner instructions recurs: #1274 (archive classes deferred
  for a day), #1275 ("I expect you to complete this, rather than ignore my
  instruction to do so", twice), #1369 (Interpolate reuse declined in the agent
  reply c4983553450).
- Agent replies on these PRs cite tracker task ids. None is reproduced here.
