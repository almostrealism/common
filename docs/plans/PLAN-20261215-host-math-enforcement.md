---
status: completed
created: 2026-12-15
closed: 2026-12-15
tracker: [3567f0b0-6cab-4a2b-a4a3-d748df59ee94, 0727f5b5-c38b-4f64-8ae7-66b7d5f6aa24]
---

# Host-side math enforcement: edit hook, review rule, CI detector

The owner's rule from PR #1286: **Java is orchestration only.** Numeric work is
expressed as `CollectionProducer` graphs, never as host-side Java math. The owner asked
for "a hook to block it" and "CI jobs to block it". Tracker task `3567f0b0` holds the
work; `0727f5b5` holds the detector scope; `e33c87d7` holds the migration of the
existing call sites.

The work has three parts, and each can land through a different route:

| Part | Where | Status |
|---|---|---|
| Review-prompt rule | `tools/ci/prompts/general-review.txt` | **Landed** on `ci/qa-retro-20261214-proposals`, pinned by `test_general_review_puts_branch_written_host_math_in_scope` |
| Retrospective prefix (`qa/master-fix-`) | `.github/workflows/master-agent-dispatch.yaml` | **Landed** on the same branch, pinned by `test_the_retrospective_survey_covers_the_master_fix_round` |
| Denying PreToolUse edit hook | `.claude/hooks/` and `.claude/settings.json` | **Landed** on the same branch, registered and run by the `python-tests` job |
| CI detector rule and widened detector scope | `engine/utils` detectors, `analysis.yaml` | **Landed** under the owner's authorization: `HostMathDetector`, the widened `ProducerPatternDetector` (no new allow-list: the host-building methods of `Mesh` and `MeshData` are ledgered), and the shared `ViolationBaseline` ledger |
| Burn-down baseline in `BURN_DOWN_FILES` | `analysis.yaml` | **Landed** with option (b) below: the `BURN_DOWN_FILES` loop skips a ledger absent on `origin/master`, so the change that introduces it passes |

## How the hook landed

An earlier session on `ci/qa-retro-20261214-proposals` had every `Write` and `Edit` under
`.claude/` refused by the agent harness as an edit to a "sensitive file", so the hook was
first built and tested inside this document. A later session on the same branch could write
`.claude/` and landed it from there. The landed state is:

1. `.claude/hooks/lib/host_math_check.py`, `.claude/hooks/block-host-math.sh` (mode 755)
   and `.claude/hooks/lib/test_host_math_check.py` exist.
2. The wrapper is registered in `.claude/settings.json`, in the `PreToolUse` entry whose
   matcher is `Edit|MultiEdit|Write`, after `block-computed-ingest.py`.
3. The `python-tests` job of `.github/workflows/analysis.yaml` runs the hook's tests in
   the step "Run host math hook tests".
4. `docs/internals/agent-hooks.md` has a "Host-math hook" section describing what it
   judges, its known blind spots and the CI detector backstop.

Nothing in this section remains to be done. An opencode adapter
(`.opencode/plugins/block-host-math.ts`) was never written; the other Java-edit hooks
(`block-manual-isolation.py`, `block-interface-bypass.py`) have none either.

### What the hook judges

The landed hook has changed since this plan built it, so the plan no longer carries its
source. `docs/internals/agent-hooks.md`, section "Host-math hook", describes what it judges
and what it misses. Its regular expressions are the detectors' own, read from
`engine/utils/src/main/resources/org/almostrealism/util/host-math-patterns.tsv`.

## The detector step (landed under the owner's authorization)

The policy detectors under `engine/utils` are locked on every branch, `ci/...`
included. The enforcement-tampering check in `analysis.yaml` lists them in
`PROTECTED_FILES` and exempts only `.github/workflows/`, `tools/ci/` and
`.claude/hooks/` paths on a `ci/` branch. Landing this step needs a controller-signed
`Sensitive-File-Bypass` commit or an `override_integrity_checks` dispatch. A job
`BLOCKED` on `project/setmem-policy-endgame` hit exactly this. The step changes the
following, and nothing else.

1. **`ProducerPatternDetector.COMPUTATION_SOURCE_TREES`** (task `0727f5b5`). Widen the
   list from `"/ml/src/main/java/"` and `"/studio/"` to every main tree that builds
   computations: `/src/main/java/` in all of `compute/`, `domain/`, `engine/` and
   `studio/` (in practice, every `src/main/java`, with the existing
   `EVALUATE_ALLOWED_FILES`/`TODOUBLE_ALLOWED_FILES` boundaries kept). The `.evaluate()`
   and `.toDouble()` sites this newly exposes go into the baseline in step 3 rather
   than failing the build.
2. **A host-math rule.** Add it to `ProducerPatternDetector` (it is a Producer-pattern
   rule), or add a new `HostMathDetector extends PolicyViolationDetector` delegated to
   from `CodePolicyViolationDetector.scan()`/`scanFile()` like the others. It covers
   every `src/main/java` tree and reports:
   - `VECTOR_HOST_ARITHMETIC`: a call to a `Vector` method annotated
     `@Deprecated(forRemoval = true)` (`minus`, `add(Vector)`, `addTo`, `subtract`,
     `subtractFrom`, `multiply(double)`, `multiplyBy`, `divide(double)`, `divideBy`,
     `dotProduct(Vector)`, `crossProduct(Vector)`, `normalize()`). Use the same receiver
     heuristics as the hook. The authoritative list is the compiler's
     `-Dmaven.compiler.showDeprecation=true` `[removal]` warnings, which is also how
     `e33c87d7` sizes the migration (205 call sites in 32 files).
   - `COMPONENT_HOST_ARITHMETIC`: arithmetic on `getX()`/`getY()`/`getZ()` results,
     with the hook's string-concatenation and input-event exclusions.
   - `EVALUATE_IN_FUNC_LAMBDA`: `.evaluate(` inside the arguments of a `func(` call, in
     every tree (no allowed files: a `func` lambda is never a pipeline boundary).

   As landed, no main source is exempt from `VECTOR_HOST_ARITHMETIC` or
   `COMPONENT_HOST_ARITHMETIC`, in either `HostMathDetector` or the edit hook. `Vector.java`,
   which defines the deprecated methods, and the other host-value types (`Pair`, `Ray`,
   `TransformMatrix`, `RGB`) carry their existing host math as baseline entries, and a new
   host-math line in any of them is rejected.
3. **A grandfathered baseline beside `setmem-violation-baseline.tsv`**:
   `engine/utils/src/main/resources/org/almostrealism/util/host-math-violation-baseline.tsv`,
   in the same `rule\tpath\tcount\tsource` format, with the same exact-source matching
   (editing a grandfathered line re-triggers enforcement), and generated the same way
   (`--generate <file>`). Copy `SetMemLiteralsDetector`'s `loadBaseline`/`consumeBaseline`
   pattern, or move it to `PolicyViolationDetector` so both detectors share it.
4. **`analysis.yaml`** (needs a `ci/` branch or the same bypass):
   - add the new detector file, if one is created, to `PROTECTED_FILES`;
   - add the baseline to `BURN_DOWN_FILES`, observing "The baseline" below;
   - nothing else: the `code-policy-check` job already runs `CodePolicyViolationDetector`
     through `CodePolicyEnforcementTest`.
5. **Tests** in `engine/utils` (or `tools`, beside `CodePolicyEnforcementTest`): one per
   rule for a violation that is reported, a Producer form with the same method name that
   is not, a baselined line that is tolerated, and an edited baselined line that is
   reported again.
6. **`.claude/hooks/scan-producer-violations.sh`**: its path list (`engine/ml`,
   `engine/audio`, `studio/`, `domain/graph`, `compute/algebra`, `compute/geometry`)
   omits `domain/space`, `domain/physics`, `domain/color` and `engine/render`. Widen it to
   match step 1.

Done when a new host-side `Vector` arithmetic call in any main source tree fails both the
edit hook and CI.

As landed, step 1 widened the scope to the main sources of every `compute/` and `domain/`
module, `engine/ml` and `studio/` (the `engine/` modules other than `ml` were left out).
An earlier revision also included `base/`, which implements evaluation itself, so its sites
could never burn down; it was dropped. The `func(...)` rule of step 2 is
`ProducerPatternDetector.FUNC_RULE`, so a line is reported under one rule code, and
`HostMathDetector` judges the other two rules across line breaks. Step 6 therefore
covers the same trees plus `engine/audio`, which the warning covered before this work;
`engine/render` is not in the warning because the CI rule does not scan it.

## The baseline

`BURN_DOWN_FILES` cannot be wired ahead of the detector, for two reasons.

- **There is nothing to register yet.** The baseline's content is the detector's
  inventory, in the format the detector reads. Writing it before the detector exists
  would mean inventing both.
- **Registering a path before the file exists would block the detector step.** The
  `BURN_DOWN_FILES` loop counts every added line in the branch's diff of each listed file
  as tampering. Unlike the `PROTECTED_FILES` loop above it, it does not skip a file that
  is absent on `origin/master`. If the path were listed now, the change that first creates
  the baseline would add every one of its lines and fail as "entries added or altered".

So the detector step must do one of the following:

- (a) land the baseline, then register it in `BURN_DOWN_FILES` in a later change, once
  it exists on master; or
- (b) in the same `ci/` change, give the `BURN_DOWN_FILES` loop the same first-introduction
  rule the `PROTECTED_FILES` loop has (`git cat-file -e "origin/master:${f}"` fails, so
  skip), with a comment saying why. Under that rule the whole new file is visible as new
  content in the pull request, exactly as for a new protected file.

(a) needs no change to an enforcement script. The branch took (b), so the ledger is
registered in the change that creates it. The skip applies only while the ledger is
absent on `origin/master`; this branch changes no source the detectors scan, so every
row it introduces describes a site that already exists on master, and from the merge on
every row is held to the shrink-only rule.
