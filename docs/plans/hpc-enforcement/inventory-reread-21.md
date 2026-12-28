---
status: in-progress
created: 2026-12-21
closed:
tracker: [d72d9000-7e69-4f6b-812b-475a203f4590]
---

# HPC inventory: full re-read of the 21 truncated batch-2 PRs

The first inventory pass over common #312 to #979 read review threads through a
tool that returned only the newest 50 comments of a PR plus the roots of the
threads those comments belong to. Twenty-one PRs in
[inventory-common-0300-0979.md](inventory-common-0300-0979.md) exceeded that
cap, so the roots of older threads, and older replies, were never seen. This
file records a complete re-read of those 21 PRs:

#492, #508, #520, #532, #533, #535, #537, #548, #593, #594, #596, #601, #604,
#609, #628, #632, #664, #674, #832, #881, #882.

It is the companion of [inventory-reread-18.md](inventory-reread-18.md), which
did the same for batch 1, and uses its method and row format. It adds only rows
that are new or that correct an existing row. Every other row for these PRs in
the batch inventory was re-checked and still holds.

## Method

- **Three surfaces per PR**, addressed as `almostrealism/common`:
  - review-thread comments, including resolved threads, read with
    `full_history=true` and `limit` 200, paged with `offset` until
    `next_offset` was null. Every page of a PR carried the same
    `listing_version`. Every distinct `thread_root_id` was checked to appear as
    a comment with no `in_reply_to_id`;
  - review bodies, paged until `next_offset` was null. Where the unfiltered
    payload was too large to read, the reviews were listed by author (the shared
    login, and Copilot's review login `copilot-pull-request-reviewer[bot]`),
    and the two totals were checked to sum to the unfiltered `total`;
  - the issue-style conversation.
- **The `complete` flag.** The review-thread tool sets `complete: true` only
  when one page holds the whole history, and a page holds at most 200
  comments. Twenty PRs fitted in one page and returned `complete: true` on
  every listing. **#532 did not**: its 286 review-thread comments need two
  pages, so neither page can report `complete: true`. It was paged to the end
  (see its coverage line), but under this pass's rule it is **not counted as
  covered**.
- **Attribution.** The owner and the coding agents post under one login. The
  owner is the author of a thread's **root** comment. Replies in a thread are
  the agent's, especially those carrying the `flowtree-agent-reply` marker or
  opening with a status report ("Fixed", "Agreed", "Done"). An unmarked reply
  that rejects a fix, repeats an instruction or scolds is attributed to the
  owner at `medium` confidence, because only roots are certain. Every review
  body written under the shared login on these 21 PRs is empty, and none of
  them has a conversation comment.
- **Copilot is a secondary source.** A Copilot comment becomes an owner row only
  when an owner-authored comment in the same thread endorses it. None did on
  these PRs. Where Copilot's request pushed an agent into a design violation,
  the row has class `copilot-pressure` and objector `Copilot`; those rows do
  not count as owner objections.
- **Reading depth.** Every comment by the shared login, on every surface, was
  read in full. Copilot thread roots and review bodies were read as far as
  needed to judge endorsement and pressure.
- The work was split among four subagent readers, at most two running at a
  time. Their totals were spot-checked against the tool (#537: `total` 88 in 41
  threads; #532's shared-login reviews: `total` 151 in one `complete: true`
  page, all bodies empty).

## Coverage

Each line gives the totals the tools reported. "Owner comments" counts
comments attributed to the owner on any surface.

- #492: review threads `total` 64 in 33 threads, `next_offset` null, `complete: true`, all 33 roots present; reviews `total` 54, `complete: true` (shared login 33, none with a body; Copilot 21); conversation comments 0. Owner comments: 2. New rows: 1; corrected rows: 0.
- #508: review threads `total` 52 in 32 threads, `next_offset` null, `complete: true`, all 32 roots present; reviews `total` 32, `complete: true` (shared login 20, none with a body; Copilot 12); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #520: review threads `total` 56 in 29 threads, `next_offset` null, `complete: true`, all 29 roots present; reviews `total` 53, `complete: true` (shared login 32, none with a body; Copilot 21); conversation comments 0. Owner comments: 5. New rows: 2; corrected rows: 1.
- #532: **not covered by the `complete` rule.** Review threads `total` 286 in 135 threads, read in two pages (`offset` 0 returned 200 with `next_offset` 200; `offset` 200 returned 86 with `next_offset` null), both with the same `listing_version`, each page `complete: false` because neither alone is the whole history; together they returned 286 distinct comment ids, and all 135 roots are present. Reviews `total` 176: shared login 151 in one page with `complete: true`, all without a body; Copilot 25, `complete: true`; 151 + 25 equals the unfiltered `total`. Conversation comments 0. Owner comments: 0 (all 135 roots are Copilot's; every shared-login comment is an agent reply). New rows: 0; corrected rows: 0.
- #533: review threads `total` 62 in 34 threads, `next_offset` null, `complete: true`, all 34 roots present; reviews `total` 43, `complete: true` (shared login 28, none with a body; Copilot 15); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #535: review threads `total` 62 in 34 threads, `next_offset` null, `complete: true`, all 34 roots present; reviews `total` 36, `complete: true` (shared login 28, none with a body; Copilot 8); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #537: review threads `total` 88 in 41 threads, `next_offset` null, `complete: true`, all 41 roots present; reviews `total` 68, `complete: true` (shared login 52, none with a body; Copilot 16); conversation comments 0. Owner comments: 5. New rows: 4; corrected rows: 0.
- #548: review threads `total` 62 in 30 threads, `next_offset` null, `complete: true`, all 30 roots present; reviews `total` 60, `complete: true` (shared login 32, none with a body; Copilot 28); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #593: review threads `total` 157 in 81 threads, `next_offset` null, `complete: true`, all 81 roots present; reviews `total` 153, `complete: true` (shared login 81, none with a body; Copilot 72); conversation comments 0. Owner comments: 6. New rows: 9; corrected rows: 0.
- #594: review threads `total` 80 in 40 threads, `next_offset` null, `complete: true`, all 40 roots present; reviews `total` 80, `complete: true` (shared login 41, none with a body; Copilot 39); conversation comments 0. Owner comments: 1. New rows: 1; corrected rows: 1.
- #596: review threads `total` 96 in 48 threads, `next_offset` null, `complete: true`, all 48 roots present; reviews `total` 93, `complete: true` (shared login 48, none with a body; Copilot 45); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #601: review threads `total` 71 in 35 threads, `next_offset` null, `complete: true`, all 35 roots present; reviews `total` 64, `complete: true` (shared login 43, none with a body; Copilot 21); conversation comments 0. Owner comments: 7. New rows: 7; corrected rows: 2.
- #604: review threads `total` 98 in 49 threads, `next_offset` null, `complete: true`, all 49 roots present; reviews `total` 75, `complete: true` (shared login 49, none with a body; Copilot 26); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #609: review threads `total` 133 in 66 threads, `next_offset` null, `complete: true`, all 66 roots present; reviews `total` 111, `complete: true` (shared login 70, none with a body; Copilot 41); conversation comments 0. Owner comments: 4. New rows: 5; corrected rows: 0.
- #628: review threads `total` 59 in 32 threads, `next_offset` null, `complete: true`, all 32 roots present; reviews `total` 66, `complete: true` (shared login 33, none with a body; Copilot 33); conversation comments 0. Owner comments: 6. New rows: 1; corrected rows: 0.
- #632: review threads `total` 134 in 40 threads, `next_offset` null, `complete: true`, all 40 roots present; reviews `total` 104, `complete: true` (shared login 94, none with a body; Copilot 10); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #664: review threads `total` 53 in 26 threads, `next_offset` null, `complete: true`, all 26 roots present; reviews `total` 37, `complete: true` (shared login 27, none with a body; Copilot 10); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #674: review threads `total` 94 in 47 threads, `next_offset` null, `complete: true`, all 47 roots present; reviews `total` 65, `complete: true` (shared login 47, none with a body; Copilot 18); conversation comments 0. Owner comments: 0. New rows: 0; corrected rows: 0.
- #832: review threads `total` 52 in 24 threads, `next_offset` null, `complete: true`, all 24 roots present; reviews `total` 44, `complete: true` (shared login 30, none with a body; Copilot 14); conversation comments 0. Owner comments: 3. New rows: 0; corrected rows: 1.
- #881: review threads `total` 64 in 29 threads, `next_offset` null, `complete: true`, all 29 roots present; reviews `total` 59, `complete: true` (shared login 41, none with a body; Copilot 18); conversation comments 0. Owner comments: 6. New rows: 1; corrected rows: 0.
- #882: review threads `total` 60 in 30 threads, `next_offset` null, `complete: true`, all 30 roots present; reviews `total` 71, `complete: true` (shared login 32, none with a body; Copilot 39); conversation comments 0. Owner comments: 3. New rows: 1; corrected rows: 1.

## What the full read changed

- **48 owner comments** across the 21 PRs: #492 (2), #520 (5), #537 (5), #593
  (6), #594 (1), #601 (7), #609 (4), #628 (6), #832 (3), #881 (6) and #882
  (3). The other ten PRs (#508, #532, #533, #535, #548, #596, #604, #632, #664,
  #674) have no owner-authored comment on any surface: Copilot wrote every
  thread root, and every reply by the shared login is an agent status report.
- **13 owner objections the capped read missed entirely**, all in threads whose
  comments fell outside the newest 50 of their PR:
  - #492 (1): a separate `destroyExecutor` method that cannot validly run on
    its own;
  - #537 (2): two overrides that only call the superclass method;
  - #593 (5): `Object` as a cache key, scene-side lifecycle guards ("protect me
    against something dumb I might do"), a boolean cause-chain predicate where
    an `Optional` belongs, and two committed `.flowtree` scratch files, with a
    demand for protection against committing them;
  - #601 (3): a non-owning view root that should be a standalone `BytesView`,
    that root claiming to own memory it has no relationship to, and a static
    sweep decision that belongs on a standalone `SweepAction` type;
  - #609 (1): a new `DestroyableTemporalCellular` interface instead of the
    existing `Destroyable` static method, "a terrible way to try and comply
    with the interface bypass rule";
  - #628 (1): the `attemptMultiply` objection applied to the sibling method.
- **No owner-endorsed Copilot comment** on these PRs.
- **Nineteen `copilot-pressure` rows**, where a Copilot request led an agent
  into a design the owner then rejected, or reinforced one:
  - memory ownership and lifecycle state: #520 (2, per-step buffer bookkeeping
    in `DiffusionSampler`), #593 (4: three stale-operation guards and locks the
    owner rolled back in one comment, and a warm-up that destroyed memory it did
    not own), #601 (4: an `ownsMemory` default of `true`, a non-owning `Bytes`
    root, a static scheduling lease, and a static sweep helper) and #609 (4: buffer
    hand-off by `claim()`, scene-owned runners, and a static `runOnce` helper;
    the owner wrote "you may have let copilot trick you");
  - device placement: #537 (2), retargeting an operation to a live context,
    which the owner called "completely intolerable";
  - host computation: #594 (1, writing WAV frames through host-side
    `doubleStream`) and #881 (1, hand-tuning a host-side slab test the owner
    then said belonged on the accelerator);
  - manual isolation: #882 (1, hardening a manual `isolated` helper the owner
    then rejected outright).
  The #881 and #882 rows are `low`: the host-side and manual-isolation designs
  were the agent's own, and Copilot only reinforced them.
- **Corrections.** Four owner rows change class: #520 c4106993462 (the owner
  objected to a bespoke binary format, not a duplicate type), #594 c4150678103
  (the objection is to reading device data through `doubleStream`, a host
  round-trip), #601 c4170892165 (memory ownership, not device placement) and
  #601 c4170902443 (placement, not duplication). Two owner rows drop from
  `high` to `medium`, because they are unmarked replies, not roots: #832
  c4471457535 and #882 c4568909141. Both stay owner rows.

## New rows

| PR | Comment | Date | File:line | Class | Objected by | Confidence | Quote / paraphrase |
|----|---------|------|-----------|-------|-------------|------------|--------------------|
| #492 | [c4099484717](https://github.com/almostrealism/common/pull/492#discussion_r4099484717) | 2026-09-24 | base/hardware/src/main/java/org/almostrealism/hardware/metal/MetalComputeContext.java:320 | other (redundant method: executor teardown split out of the standard teardown although it cannot validly run on its own) | owner | high | "We need to understand why there is a separate destroyExecutor method when it seems like this is just part of the standard destroy operation. Can this ever be done independently in a valid way? I suspect very much that it cannot, and so no independent method should exist." (fixed; agent reply 4107274671 folded executor shutdown into `AbstractComputeContext.destroy()` and removed `destroyExecutor()`) |
| #520 | [c4095290936](https://github.com/almostrealism/common/pull/520#discussion_r4095290936) | 2026-09-24 | engine/ml/src/main/java/org/almostrealism/ml/audio/StableAudio3.java:366 | copilot-pressure | Copilot | medium | Copilot: "`DiffusionSampler.runSamplingLoop` allocates native `PackedCollection`s for its timestep tensor and per-step noise without a cleanup path". Agent reply 4095493332 complied: the sampling loop tracks a `guided` flag and destroys the superseded latent, the step's noise and the guided model output after each step, on the assumption that the unguided output is model-owned. That is ad-hoc buffer-ownership bookkeeping in the sampling loop; Copilot's own later review notes that "ownership is not part of `DiffusionModel`'s contract". |
| #520 | [c4095590998](https://github.com/almostrealism/common/pull/520#discussion_r4095590998) | 2026-09-24 | engine/ml/src/main/java/org/almostrealism/ml/audio/DiffusionSampler.java:343 | copilot-pressure | Copilot | medium | Copilot: "This `finally` only releases `tTensor`. If `predict`, the NaN check, `strategy.step`, or the progress callback throws, the current latent, any sampled `noise`, and a guided `modelOutput` remain allocated." Agent reply 4095707100 complied with `currentNoise`/`currentModelOutput` locals and a `completed` flag so the `finally` destroys whatever is still held: more per-step ownership state in `DiffusionSampler`. |
| #537 | [c4099261069](https://github.com/almostrealism/common/pull/537#discussion_r4099261069) | 2026-09-24 | base/hardware/src/main/java/org/almostrealism/hardware/cl/CLNativeComputeContext.java:144 | other (redundant override that only delegates to the superclass) | owner | high | "This method should be removed if all it does is call the superclass method." (fixed; agent reply 4100523006 removed it) |
| #537 | [c4099268693](https://github.com/almostrealism/common/pull/537#discussion_r4099268693) | 2026-09-24 | base/hardware/src/main/java/org/almostrealism/hardware/external/ExternalComputeContext.java:168 | other (redundant override that only delegates to the superclass) | owner | high | "This method should be removed if all it does is call the superclass method." (fixed; agent reply 4100522620 removed it) |
| #537 | [c4088185098](https://github.com/almostrealism/common/pull/537#discussion_r4088185098) | 2026-09-23 | base/hardware/src/main/java/org/almostrealism/hardware/DefaultComputer.java:572 | copilot-pressure | Copilot | high | Copilot: "context destruction must invalidate/reset the managers held by existing operations, or make those operations reacquire a live context." Agent reply 4089171209 complied by adding `AcceleratedOperation.refreshContext()`, which "re-targets itself at the context `DefaultComputer.getContext` chooses". The owner rejected the retargeting as intolerable in c4099302407, and it was removed (agent reply 4100520742). |
| #537 | [c4093588028](https://github.com/almostrealism/common/pull/537#discussion_r4093588028) | 2026-09-24 | base/hardware/src/main/java/org/almostrealism/hardware/DefaultComputer.java:571 | copilot-pressure | Copilot | high | Copilot: "Re-select a live context for the computation and rebuild the cache key before recreating the manager". Agent replies 4097218126 and 4097277596 complied by resolving a live context through `getContext(computation)`. This is the second retargeting path that agent reply 4100520742 says was removed after the owner's c4099302407. |
| #593 | [c4147787607](https://github.com/almostrealism/common/pull/593#discussion_r4147787607) | 2026-09-30 | studio/music/src/main/java/org/almostrealism/music/pattern/RenderedNoteAudio.java:212 | other (Object used as a generic cache-key identity) | owner | high | "Define an interface for what is allowed to be a key, reuse a common type, or use generics." (fixed; agent reply 4178713950 replaced the `Object` identity with a typed `RenderedNoteAudio.Identity` record) |
| #593 | [c4239340328](https://github.com/almostrealism/common/pull/593#discussion_r4239340328) | 2026-10-10 | studio/compose/src/main/java/org/almostrealism/studio/AudioScene.java:718 | other (memory ownership: scene-side render-stream tracking and lifecycle guards added to protect callers from destroying state in use) | owner | high | "I don't think this is necessary - it is basically saying \"protect me against something dumb I might do\" and I think the added complexity of that is not worth the safety. The user should simply not destroy things they are currently using." (fixed; agent reply 4239461344 removed the stream tracking, the generation guard, the unmodifiable view, `renderLock` and the `destroyed` flag) |
| #593 | [c4254400377](https://github.com/almostrealism/common/pull/593#discussion_r4254400377) | 2026-10-13 | base/hardware/src/main/java/org/almostrealism/hardware/OperatorPoolExhaustedException.java:60 | other (API design: boolean cause-chain predicate instead of returning the matching cause as Optional) | owner | high | "It would be much better for this to return Optional<OperatorPoolExhaustedException> and be called causeOf(t) so that you can get a hold of the first instance this in the cause chain" (fixed; agent reply 4254652494) |
| #593 | [c4254404628](https://github.com/almostrealism/common/pull/593#discussion_r4254404628) | 2026-10-13 | domain/heredity/.flowtree/oop-review.md:1 | other (enforcement gap: harness scratch artifact committed; owner demands protection against it) | owner | high | "This should not have been committed, and there should be greater protection against committing it. Remove it, and file a tracker task for the greater protection." (fixed in part; the files were removed and `.gitignore` entries added; the agent could not file the tracker task, and the commit-gate change was left to the harness) |
| #593 | [c4254413152](https://github.com/almostrealism/common/pull/593#discussion_r4254413152) | 2026-10-13 | studio/compose/.flowtree/oop-review.md:1 | other (enforcement gap: harness scratch artifact committed) | owner | medium | "This file should not have been committed." (unmarked reply in Copilot thread c4240825703; fixed, agent reply 4254652915 removed the file) |
| #593 | [c4186636503](https://github.com/almostrealism/common/pull/593#discussion_r4186636503) | 2026-10-05 | studio/music/src/main/java/org/almostrealism/music/pattern/PatternSystemManager.java:437 | copilot-pressure | Copilot | high | Copilot: "Rebuild/invalidate outstanding render operations before destroying these managers, or make the operation resolve the current pattern list at execution time." Agent reply 4188345003 complied with a volatile `patternGeneration` stale-operation guard. The owner rejected this class of guard in c4239340328, and it was removed (agent reply 4239461344). |
| #593 | [c4193706340](https://github.com/almostrealism/common/pull/593#discussion_r4193706340) | 2026-10-06 | studio/music/src/main/java/org/almostrealism/music/pattern/PatternSystemManager.java:460 | copilot-pressure | Copilot | high | Copilot: "Pattern replacement must first stop/join the producer or synchronize the check, manager execution, and clear operation under a shared lifecycle lock." Agent replies 4197477274 and 4197726278 complied with a `renderLock` in `destroy()` and a `destroyed` flag. The owner rejected this in c4239340328, and it was removed. |
| #593 | [c4193994560](https://github.com/almostrealism/common/pull/593#discussion_r4193994560) | 2026-10-06 | studio/compose/src/main/java/org/almostrealism/studio/PatternRenderBuffers.java:206 | copilot-pressure | Copilot | high | Copilot: "Either enforce one active stream per scene or give each runner isolated pattern/cache state." Agent reply 4197476924 complied with a per-manager `renderLock` held by `sum()` and every release path. The owner rejected this in c4239340328, and it was removed. |
| #593 | [c4187896019](https://github.com/almostrealism/common/pull/593#discussion_r4187896019) | 2026-10-05 | studio/music/src/main/java/org/almostrealism/music/pattern/PatternSystemManager.java:640 | copilot-pressure | Copilot | high | Copilot: "Use an owned heap/stage here or explicitly release the non-heap evaluation result". Agent reply 4188344683 complied by destroying the root delegate of the evaluated result when no heap was active, which freed memory the warm-up did not own (a pass-through producer's shared sample buffer). Copilot caught it in c4188434871, and it was reverted. |
| #594 | [r5370046058](https://github.com/almostrealism/common/pull/594#pullrequestreview-5370046058) | 2026-09-30 | engine/audio/src/main/java/org/almostrealism/audio/WavFile.java:1056 | copilot-pressure | Copilot | medium | Review body, "Previously missed": "Use `doubleStream`, which keeps the bulk-copy fast path for regular collections and maps irregular shapes correctly." The agent routed `WavFile.writeFrames(PackedCollection)` through host-side `doubleStream` (thread c4148626344, agent reply 4148825513) and rewrote `doubleStream` as a host-side bulk read plus host gather. The owner's c4150678103 calls this path "very rarely desirable". Medium because the compliance shows in a later thread, not in a reply to the review body. |
| #601 | [c4170848003](https://github.com/almostrealism/common/pull/601#discussion_r4170848003) | 2026-10-03 | base/hardware/src/main/java/org/almostrealism/hardware/mem/Bytes.java:329 | other (placement: non-owning view root nested inside Bytes instead of a standalone type) | owner | high | "Make this a standalone class, and call it BytesView." (fixed; agent reply 4171711086 made `BytesView` standalone and removed `Bytes.ofNonOwning`) |
| #601 | [c4170854126](https://github.com/almostrealism/common/pull/601#discussion_r4170854126) | 2026-10-03 | base/hardware/src/main/java/org/almostrealism/hardware/mem/Bytes.java:346 | other (memory ownership: non-owning root claims to own any memory except the one it views) | owner | high | "How could this make any sense? An instance of this will claim to own memory it has no relationship to, so long as it isn't the memory being viewed?" (fixed; agent reply 4171711022 removed the predicate) |
| #601 | [c4170863518](https://github.com/almostrealism/common/pull/601#discussion_r4170863518) | 2026-10-03 | base/hardware/src/main/java/org/almostrealism/hardware/mem/HardwareMemoryProvider.java:566 | other (placement: sweep decision as a static helper on HardwareMemoryProvider instead of a method of a standalone SweepAction type) | owner | high | "This should be a method of the SweepAction enum itself (Probably SweepAction::forRelease or SweepAction::forMemory or even just SweepAction::for), which itself should be a standalone type defined in its own file." (fixed; agent reply 4171711230) |
| #601 | [c4159816718](https://github.com/almostrealism/common/pull/601#discussion_r4159816718) | 2026-10-01 | base/hardware/src/main/java/org/almostrealism/hardware/mem/Bytes.java:342 | copilot-pressure | Copilot | high | Copilot: the non-owning root can be reallocated by `prepareArguments`, and its no-op destroy then leaks the replacement. Agent reply 4159953959 complied by adding `MemoryDataAdapter.ownsMemory(Memory)` "(default `true`)" and a `Bytes.NonOwning` that owns any memory except the borrowed one: the two constructs the owner rejected in c4170892165 ("cannot claim to own all memory by default") and c4170854126. |
| #601 | [c4159515925](https://github.com/almostrealism/common/pull/601#discussion_r4159515925) | 2026-10-01 | base/hardware/src/main/java/org/almostrealism/hardware/mem/HardwareMemoryProvider.java:499 | copilot-pressure | Copilot | medium | Copilot: the execution-guard timeout is measured from the original release request. Agent reply 4159716432 complied by re-stamping the deferral time on every sweep and pulling the per-entry decision out as a static `decideSweep(...)` helper. The owner rejected that placement in c4170863518. |
| #601 | [c4151628392](https://github.com/almostrealism/common/pull/601#discussion_r4151628392) | 2026-10-01 | base/hardware/src/main/java/org/almostrealism/hardware/cl/CLOperator.java:222 | copilot-pressure | Copilot | medium | Copilot: the scheduling guard expires before the deferred dispatch starts. Agent reply 4151744495 complied with a "non-expiring scheduling lease", a separate category of scheduled references and a static `KernelMemoryGuard.acquireScheduledFor(...)`. The owner rejected the guard's static entry points in c4170868628 ("STOP using static methods..."), and the agent then removed them (agent reply 4171711321). |
| #601 | [c4153532476](https://github.com/almostrealism/common/pull/601#discussion_r4153532476) | 2026-10-01 | base/hardware/src/main/java/org/almostrealism/hardware/MemoryData.java:325 | copilot-pressure | Copilot | medium | Copilot: the detached view's hidden owning `Bytes` root can free shared memory under the finalizer. Agent reply 4153706018 complied with `Bytes.ofNonOwning(Memory, int)`, returning a private root whose `destroy()` is a no-op. The owner then demanded a standalone `BytesView` (c4170848003) and rejected its ownership predicate (c4170854126). |
| #609 | [c4198862957](https://github.com/almostrealism/common/pull/609#discussion_r4198862957) | 2026-10-06 | studio/compose/src/main/java/org/almostrealism/studio/AudioScene.java:1276 | other (redundant interface: a new DestroyableTemporalCellular type instead of the existing static Destroyable method, or making TemporalCellular Destroyable) | owner | medium | "Destroyable provides a static method that you can use to destroy something when you are unsure if it is Destroyable and creating a new interface just to distinguish between a destroyable version of something is a terrible way to try and comply with the interface bypass rule. ... Why you did not find it is of great concern, we need to improve upon that." (unmarked reply in Copilot thread c4193032761 rejecting the agent's reply 4193178131; fixed, agent reply 4199182614 removed the interface) |
| #609 | [c4191679940](https://github.com/almostrealism/common/pull/609#discussion_r4191679940) | 2026-10-06 | studio/compose/src/main/java/org/almostrealism/studio/PatternRenderBuffers.java:82 | copilot-pressure | Copilot | high | Copilot: re-consolidation frees a root still used by a live runner. Agent reply 4191889193 complied: "Ownership now transfers to the runner build ... `PatternRenderBuffers` gains a `claimed` flag and a `claim()` that hands the current root to the build." The owner rejected the hand-off in c4202513817 and c4202602494 ("Stop handing stuff around"), and wrote in c4202602494: "you may have let copilot trick you into thinking that the objective of this PR was something TOTALLY different." |
| #609 | [c4191679982](https://github.com/almostrealism/common/pull/609#discussion_r4191679982) | 2026-10-06 | studio/compose/src/main/java/org/almostrealism/studio/arrange/EfxManager.java:171 | copilot-pressure | Copilot | high | Copilot: re-consolidating filter buffers invalidates live runners. Agent reply 4191889444 complied with a `filterBufferClaimed` flag and `claimConsolidatedFilterBuffer()`. The owner rejected exactly this in c4202513817: "the idea that you would have handed off your memory somewhere else is completely crazy". |
| #609 | [c4183804146](https://github.com/almostrealism/common/pull/609#discussion_r4183804146) | 2026-10-05 | studio/compose/src/test/java/org/almostrealism/studio/pattern/test/AudioSceneTestBase.java:204 | copilot-pressure | Copilot | medium | Copilot: test teardown can race an undestroyed runner, and suggested that the scene own its runners. Agent reply 4184034019 complied ("the scene now owns the runners it creates"); later Copilot rounds added a `closed` flag, a `releasing` set and a `building` list. The owner rejected the cross-object ownership in c4202602494 ("Have consistent ownership from creation ... correct tests that are not properly destroying what they create"), and the branch was reverted to master. |
| #609 | [c4182301826](https://github.com/almostrealism/common/pull/609#discussion_r4182301826) | 2026-10-05 | studio/compose/src/main/java/org/almostrealism/studio/AudioSceneRealtimeRunner.java:450 | copilot-pressure | Copilot | high | Copilot: compiled one-shot operations inside `buildArgsMap()` are discarded and leak. Agent reply 4182550478 complied with a private static `runOnce(Supplier<Runnable>)` helper that compiles, runs and destroys each one. The owner rejected it in c4202543074: "A static method should not be used for this, especially not when it is so similar to the existing static method of Destroyable." |
| #628 | [c4300557046](https://github.com/almostrealism/common/pull/628#discussion_r4300557046) | 2026-10-17 | compute/algebra/src/main/java/org/almostrealism/collect/CollectionProducer.java:1079 | duplicate-type | owner | high | "Same concern as the other comment..." applies the `attemptMultiply` objection of c4300556031 to the sibling method: why a parallel attempt-variant exists instead of making the operation itself do the right thing. (unknown; no reply in thread) |
| #881 | [c4525029138](https://github.com/almostrealism/common/pull/881#discussion_r4525029138) | 2026-11-10 | compute/geometry/src/main/java/org/almostrealism/geometry/BoundingSolid.java:217 | copilot-pressure | Copilot | low | Copilot: "`intersectsRay` is on the hot path for every BVH node and leaf triangle, but each call allocates four new three-element arrays ... Keep the slab state in scalar locals". Agent reply 4525256058 complied by hand-tuning the host-side ray/box test. The owner later objected to this file: "This class is now filled with code which should be done with CollectionProducer. Stop refusing to use the accelerator." (c4571864363). Low because the host-side design was the agent's own; Copilot reinforced it. |
| #882 | [c4519756916](https://github.com/almostrealism/common/pull/882#discussion_r4519756916) | 2026-11-10 | compute/algebra/src/main/java/org/almostrealism/collect/CollectionFeatures.java:448 | copilot-pressure | Copilot | low | Copilot: "Please either restrict this API to collection computations or add a producer-preserving isolation path". Agent reply 4521394751 complied by hardening the manual `CollectionFeatures.isolated` helper (an opt-out from `Process.optimize`) instead of questioning it. The owner later rejected manual isolation outright (c4576895927), and the agent removed the helper and all 13 call sites (agent reply 4576992236). Low because the helper was the agent's own design; Copilot reinforced it. |

## Corrected rows

Each row replaces the row in [inventory-common-0300-0979.md](inventory-common-0300-0979.md)
that cites the same comment, and has been merged into that file's Findings
table. The quote cell says what changed.

| PR | Comment | Date | File:line | Class | Objected by | Confidence | Quote / paraphrase |
|----|---------|------|-----------|-------|-------------|------------|--------------------|
| #520 | [c4106993462](https://github.com/almostrealism/common/pull/520#discussion_r4106993462) | 2026-09-25 | engine/ml/scripts/dump_t5gemma_reference.py:49 | other (cross-language format: bespoke binary reference dumps instead of the sanctioned protobuf format) | owner | high | "The reference scripts are generating binary when they should be generating protobuf in our sanctioned format. We use protobuf across the board for communication across languages, and we need to figure out: (a) why you did not know this (or knew and violated the rule anyway) and (b) the extent of the violations in this branch" (fixed on a follow-up branch, agent reply 4107367383). (old class: duplicate-type. The objection is the bespoke format; the note that a new `MappedMemory` duplicated `CollectionDataMemory` was the agent's own finding in its reply, not the owner's) |
| #594 | [c4150678103](https://github.com/almostrealism/common/pull/594#discussion_r4150678103) | 2026-10-01 | compute/algebra/src/main/java/org/almostrealism/collect/PackedCollection.java:465 | host-roundtrip | owner | high | "use of this method [doubleStream] is very rarely desirable ... evidence that something we actually expect to be used was not working" (e.g. permute) (argued: agent reply 4150871991 added a permute test, reported that it passes, and kept host-side `doubleStream` for the WAV write). (old class: other (host-side doubleStream hides a missing computation path). The objection is to reading device data to the host; the outcome is now taken from the agent's reply instead of "unknown") |
| #601 | [c4170892165](https://github.com/almostrealism/common/pull/601#discussion_r4170892165) | 2026-10-03 | base/hardware/src/main/java/org/almostrealism/hardware/mem/MemoryDataAdapter.java:374 | other (memory ownership: ownsMemory defaults to true, so any adapter claims to own all memory) | owner | high | "The default return value of this method cannot be true. You cannot claim to own all memory by default." (fixed; ownership is now recorded and covered by `MemoryOwnershipTest`). (old class: device-placement. The objection concerns memory ownership, not which device holds the memory) |
| #601 | [c4170902443](https://github.com/almostrealism/common/pull/601#discussion_r4170902443) | 2026-10-03 | base/hardware/src/main/java/org/almostrealism/hardware/metal/MetalCommandRunner.java:560 | other (placement: general confined-executor and drain utilities defined inside MetalCommandRunner) | owner | high | "This is all common utility stuff that should be defined independently of MetalCommandRunner, either in a super class or a general set of utilities for working with drainable executors and destroyable stuff." (fixed; `ConfinedExecutor` extracted). (old class: duplicate-type. The owner objects that general code lives in a Metal-specific class, not that it duplicates an existing type) |
| #832 | [c4471457535](https://github.com/almostrealism/common/pull/832#discussion_r4471457535) | 2026-11-04 | .github/workflows/analysis.yaml:4571 | other (temporary-identifier rule; not an HPC class) | owner | medium | The owner rejects the agent's claim (reply 4458621836) that a retrospective item number was a durable reference: "What the hell is wrong with you? ... WE NEED STRONG PROTECTIONS AGAINST THIS.", asking for a scan of the plan documents and a build failure when their identifiers appear in a long-term document (fixed; the agent added `scripts/check-temporary-identifiers.py` to the `checkstyle` job). (old confidence: high. It is an unmarked reply in the thread of c4458177043, not a root, so `medium`, although the content is clearly the owner's) |
| #882 | [c4568909141](https://github.com/almostrealism/common/pull/882#discussion_r4568909141) | 2026-11-13 | base/code/src/main/java/io/almostrealism/collect/CollectionVariable.java:263 | duplicate-type | owner | medium | "The one thing we are not doing is introducing a parallel implementation of a defective method that we plan to remove in the long run anyway. Fix the method or fix the system so the method isn't required. Those are your options." (old confidence: high. It is an unmarked reply in the owner's own thread c4559781267, not a root) |

## Copilot leads (not rows)

These leads come from two surfaces, told apart by the id prefix: `r...` ids are
Copilot review bodies, and `c...` ids are Copilot review-thread comments with no
owner-authored comment in their thread. They are recorded for the enforcement
plan, not counted as rows.

- **#537, retargeting kept alive in review bodies.** After the owner's
  c4099302407, Copilot's per-round summaries (r5309253467, r5310139084,
  r5310440221) kept asking to "select a live context independently of the
  computation", the retargeting the owner had rejected.
- **#520, a skip under one memory provider.** Copilot suggested skipping a
  `NativeBufferWrapTest` case under the FP16 provider (c4097915229). The thread
  was resolved with no reply, so whether a skip guard was added is not known.
- **#593, skip-shaped early return defended.** Copilot objected to an
  `if (scene == null) { ... return; }` early return in a new lifecycle test
  (c4242143821); the agent kept it, citing a missing sample library.
- **#601, host waits on failure paths.** Copilot pushed for host `waitFor()`
  calls on failure paths (c4159187188, c4161138714), and the agent added them.
  The owner did not comment.
- **#628, a host-computed reference in a gradient test.** A test asserts
  against a host-computed reference instead of the full Jacobian because of a
  suspected index overflow that was deferred (c4239912828). The agent also
  added a `matchableInputs()` hook to the generic `Producer` under Copilot's
  matching findings (c4299343525, c4299606787).
- **#832, fail-open enforcement deferred.** Copilot found that the remediation
  budget guard fails open on a database error (c4458728797, c4458728875,
  c4458728944) and that the failure classifier can label a branch regression
  pre-existing (c4471987902, c4458729000). The agent deferred each one.
- **#882, guards instead of fixes.** An inexact float index decode and a dense
  membership matrix were each given a size guard, with the real fix deferred
  (c4519756931, c4519756880).
- **#532, an exemption the agent added itself.** The agent added a carve-out
  for one tool to a test-selection validator; Copilot objected, and it was
  removed (c4088149306, c4090576112).
- **#533, a validation default flipped inside an unrelated PR.** The agent
  restored a validation default from opt-in to opt-out (c4080941861), undoing
  a change made directly on master.

## Attribution notes

- On all 21 PRs, every review body written under the shared login is empty
  (inline-comment wrappers). Owner objections on these PRs exist only as
  review-thread comments.
- Four owner comments here are unmarked replies, not roots: #593 c4254413152,
  #609 c4198862957, #832 c4471457535 and #882 c4568909141. They reject a fix,
  repeat an instruction or scold, so they are recorded as `owner` at `medium`
  confidence.
- On #593 the agent's replies cite c4181629154 as an owner comment. It is an
  agent reply in a Copilot thread, and it is not counted as the owner's.
- #628 c4300567592 ("Is there any cases where Producer.isDirectlyComputable !=
  producer instance Computation?") is phrased as a question. It is left as an
  owner row, because it sits in the same review pass as the owner's redundancy
  objections on that PR and reads as one of them; step 3 may drop it.
- Agent replies on these PRs cite tracker task ids, commit hashes and the dated
  names of plan documents. None is reproduced here.
