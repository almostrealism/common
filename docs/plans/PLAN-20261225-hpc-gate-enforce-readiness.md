---
status: in-progress
created: 2026-12-25
closed:
tracker: [9261de84-543a-4a09-bf46-7cf0c53c74f5, 4bc5f606-a242-48fb-ac48-89ff0fe10b42]
---

# HPC review gate: readiness to enforce

This note is for the owner's decision on when to set `HPC_REVIEW_GATE_ENFORCE` to `true` in
`.github/workflows/pr-target-hpc-review-gate.yaml`. Step S8 of
`PLAN-20261221-hpc-design-enforcement.md` merged the gate in reporting-only mode. The parity
fix it was waiting for is on this branch. The switch stays off here.

## What the parity fix changed

The gate can only be satisfied by verdicts the in-job review (`HpcDesignReviewRule`) wrote, so
the two must flag the same classes. The Java side differed in three ways. All three are fixed
and tested:

| Difference | Effect before the fix | Fix |
|---|---|---|
| `ChangedClassReviewRule.addedLines` dropped every line starting with `+++` | A source line beginning `++` (`++i; x.evaluate();`) was invisible to the review and visible to the gate | Added lines are read only inside hunks, and headers are skipped by position, as the gate does |
| `ChangedClassReviewRule.diff` ran `git diff origin/<base> -- path` | A class the agent created and never staged is untracked, so its diff was empty. A new test class with an `Assume` was not flagged by the review but was flagged by the gate once committed | An untracked class is diffed from `/dev/null`. The diff also turns off renames, external diff drivers, text conversion and colour, as the gate does |
| `CodingAgentJob.extractChangedFilePaths` and `GitOperations.extractNewFilePaths` listed paths with git's default quoting | A non-ASCII path came back as `"...\303\251.java"`, which does not end in `.java`, so the review skipped the class | Both list with `core.quotepath=off` |

Both sides now read the same cases, in
`flowtree/runtime/src/test/resources/io/flowtree/jobs/hpc-gate-parity`:

- `HpcReviewGateParityTest` (Java) runs them through `HpcDesignReviewRule.inspect`.
- `JavaRuleParityTest` in `tools/ci/test_hpc_review_gate.py` runs them through the gate's `judge`.

The cases cover:

- a `+++` line in production code and in test code;
- a class split across hunks;
- a new file;
- an untracked new test class;
- a rename header;
- a binary file;
- a non-ASCII path;
- a hunk that only removes lines.

Binary files, deleted files and classes split across hunks were already read the same way on
both sides. The remaining known differences are listed in `docs/ci/pr-workflows.md` under
"Parity with the review":

- The review measures against the target's tip, the gate against the merge base.
- A path holding a tab, newline, quote or backslash is still quoted by the review's listing.

A third difference, Java's `\b` treating non-ASCII letters as word characters on a JDK before 19
(the agent hosts run 17), was closed in review: the rules in `HpcRiskGate` now write word edges
as `(?<!\w)`/`(?!\w)` where they can, the gate compiles the `\b` that the `RETURN` pattern keeps
as a Unicode word edge, and the shared cases include a call and a `return` next to a non-ASCII
letter.

## What the gate says today

Checked on 2026-12-25 against every open pull request into `master` (57 of them) and against
`master` itself.

The workflow passes **no ledger**: nothing publishes the review's ledger where CI can read it.
So every flagged class is `unreviewed`, and a pull request passes only if the risk gate flags
nothing in it. None of the failures below is caused by an unresolved verdict or by a ledger
line that does not match the head; there is no ledger to hold either. Every failure has the
same cause: a flagged class with no review on record.

How each result was obtained:

- **CI run.** The gate's own run on the pull request's current head. This is exact.
- **New type.** The pull request adds a production class. `PARALLEL_TYPE` always flags a new
  production class, so the result is certain.
- **Line signal.** An added code line matches one of the single-line rules: `EVALUATION`,
  `DEVICE_CHOICE`, `MANUAL_ISOLATION`, `FEATURES_INSTANCE` or `TEST_SKIP`. The matched lines
  were read by hand and are code, not comments or strings, so the result is certain.

This session could not run `tools/ci/hpc_review_gate.py` itself. The exfiltration guard
refuses Python programs that import `subprocess`, and the gate does. Where neither a CI run
nor a certain signal exists, the result is left open below.

### `master`

Passes. Judged against itself, it has no diff. The gate runs only on pull requests, so
flagged code already on `master` blocks nothing.

### Would fail (38)

| PR | Basis | Flagged |
|---|---|---|
| 1351 | new type | 8 new production classes |
| 1368 | new type | 2 new production classes |
| 1406 | CI run | `WaveDetailsFactory` (EVALUATION, PARALLEL_METHOD) |
| 1437 | CI run | `FlowTreeApiEndpoint` (PARALLEL_METHOD), `InFlightSubmissionGuard` (PARALLEL_TYPE) |
| 1453 | new type | 7 new production classes |
| 1454 | new type | 1 new production class |
| 1457 | CI run | 8 classes: 3 PARALLEL_TYPE, 5 PARALLEL_METHOD |
| 1458 | new type | 3 new production classes |
| 1465 | new type | 3 new production classes |
| 1466 | new type | 7 new production classes |
| 1470 | CI run | 18 classes: EVALUATION in `DestinationEvaluable` and `DiffusionFeatures`, HOST_ELEMENT_LOOP in `SkyTntMidi`, PARALLEL_METHOD in the rest |
| 1478 | new type | 4 new production classes |
| 1483 | line signal | `LarvalConnectomeDatasetTest` (TEST_SKIP: `excludeProfiles =`) |
| 1492 | CI run | `WavFormat` (PARALLEL_TYPE) |
| 1499 | new type | 4 new production classes |
| 1500 | new type | 4 new production classes |
| 1501 | new type | 1 new production class |
| 1505 | new type | 6 new production classes |
| 1506 | new type | 1 new production class |
| 1507 | new type | 13 new production classes |
| 1510 | new type | 3 new production classes |
| 1511 | line signal | `WaveDetailsFactory` (EVALUATION) |
| 1512 | CI run | `OptimizeFactorFeatures` (PARALLEL_METHOD) |
| 1513 | new type | 7 new production classes |
| 1514 | new type | 3 new production classes |
| 1522 | CI run | `PopulationOptimizer`, `ArrangementGenerationProcess` (PARALLEL_METHOD) |
| 1523 | line signal | `RealizableImage`, `SphericalLight`, `SurfaceGroup` (EVALUATION) |
| 1524 | new type | 1 new production class |
| 1526 | new type | 3 new production classes |
| 1527 | new type | 4 new production classes |
| 1529 | new type | 2 new production classes |
| 1530 | line signal | `AudioTestFeatures` (EVALUATION) |
| 1531 | line signal | `PackedCollection`, `CompilationMeasurementFeatures` (EVALUATION) |
| 1533 | new type | 15 new production classes |
| 1537 | CI run | 6 classes: 3 PARALLEL_TYPE, 2 PARALLEL_METHOD, HOST_ELEMENT_LOOP in `MemoryProvider` |
| 1539 | line signal | `ConnectomeShuffleDatasetTest` (TEST_SKIP: `excludeProfiles =`) |
| 1542 | new type | 1 new production class |
| 1543 | new type | 1 new production class |

For the "new type" rows, the count is the number of production classes the pull request
adds. Each is flagged `PARALLEL_TYPE`, and other signals may add more classes.

### Would pass (1)

| PR | Why |
|---|---|
| 1388 | Changes no Java source, so nothing is flagged |

### Not determined without running the gate (18)

1334, 1386, 1446, 1464, 1490, 1508, 1516, 1519, 1520, 1521, 1525, 1528, 1532, 1535, 1536,
1540, 1541, 1544.

None of these adds a production class or a line matching a single-line rule. Each still
changes Java under a source root. Whether it fails depends on `PARALLEL_METHOD`,
`HOST_ELEMENT_LOOP`, `JAVA_TENSOR_ARITHMETIC` or an environment-guarded `return` in a test.
Those rules depend on context and need the gate to run. In the eight CI runs above,
`PARALLEL_METHOD` fired in seven pull requests, so most of these are likely to fail.

To settle them, run from a checkout of `master` that has fetched
`refs/pull/<n>/head`:

```
python3 tools/ci/hpc_review_gate.py --repo . --head <head sha> --base origin/master \
    --rules flowtree/runtime/src/main/java/io/flowtree/jobs/HpcRiskGate.java
```

### Count

Of 57 open pull requests: 38 certain failures, 1 certain pass and 18 not determined.

## Is the gate wrong about any of them?

Not in what it computes. Every flagged class above follows from the risk gate's rules, and
the Java review now flags the same classes for the same diffs.

The gate is unable to see what is settled, however. A class the in-job review settled has a
`CLEAN` or `FIXED` line in a ledger on the agent host. The workflow never receives that
ledger, so the gate reports the class as `unreviewed` and fails a pull request that the
review in fact settled. That cannot be fixed inside the gate. It needs the ledger, or a
signed copy of it, published where the workflow can read it. That is controller work, and
under the platform rule it belongs to a job implementation, not to the platform.

## What flipping the switch does

Setting `HPC_REVIEW_GATE_ENFORCE: "true"` on `master` makes `hpc_review_gate.py` run with
`--enforce`. The `HPC review gate` job then exits 1, and turns its warnings into errors, for
any pull request with an unsettled flagged class.

- It takes effect for runs that start after the change merges. A pull request's check
  changes only when it is pushed, reopened or marked ready for review.
- It blocks merging only if `HPC Review Gate / HPC review gate` is a required status in
  branch protection. That is an owner setting. The job is a separate workflow and is not in
  `all-checks`.
- With no ledger passed, the table above applies. At least 38 of the 57 open pull requests,
  and every new one that adds a production class or touches flagged code, would fail on their
  next push. No action an agent can take would clear the failure, because no review verdict
  can reach the gate.

The precondition for enforcing is therefore the ledger reaching CI, not the parity fix alone.
