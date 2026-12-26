# Pull Request Workflows

The `pr-target-*.yaml` convention and the workflows that act on pull requests:
cancelling merged runs, registering workstreams, conflict resolution and status
labels. Part of the CI reference indexed by
[`.github/CLAUDE.md`](../../.github/CLAUDE.md).

## The `pr-target-*.yaml` naming convention

Every workflow triggered by `pull_request_target` is named `pr-target-*.yaml`.
Today that is exactly four: `pr-target-register-workstream.yaml`,
`pr-target-ready-plan.yaml`, `pr-target-cancel-merged-pr-runs.yaml` and
`pr-target-hpc-review-gate.yaml`.

The convention exists because of how GitHub governs this trigger on a **public**
repository. The default Actions event policy blocks `pull_request_target`, and
the owner re-enables it with a single event-policy entry restricted to trusted
actors. That entry's target field takes **one** path pattern, not a list, so
every `pull_request_target` workflow has to share a prefix for one pattern to
reach all of them — `.github/workflows/pr-target-*.yaml`. The shared prefix lets
that one pattern cover exactly these workflows and nothing else, so every other
workflow stays unrestricted.

Two rules keep the pattern exact as workflows change:

- a workflow that **gains** a `pull_request_target` trigger must be renamed to
  the `pr-target-` prefix (with `git mv`, to keep history);
- a workflow **without** that trigger must not use the prefix.

`tools/tests/test_pr_target_workflow_naming.py` enforces both directions, so a
new or retriggered workflow fails the test rather than silently falling outside
(or inside) the owner's policy pattern. Reusable workflows triggered only by
`workflow_call` — such as `plan-ready.yaml`, which `pr-target-ready-plan.yaml`
calls — are **not** renamed: they carry no `pull_request_target` trigger of
their own, and their file paths are a public interface that downstream
repositories reference with
`uses: almostrealism/common/.github/workflows/<file>@master`.

## What the `Cancel Merged PR Runs` workflow does

Lives in `.github/workflows/pr-target-cancel-merged-pr-runs.yaml`. When a PR is merged it
cancels that PR's still-running "Build and Test" runs, via
`tools/ci/cancel-merged-pr-runs.sh`. Merging is already a decision that the
checks passed, and the merge commit's own master pipeline re-runs them; the
pre-merge pipeline is holding runners for a settled question.

**It must stay in its own file.** It is triggered by `pull_request_target`,
which grants a writable token in the base-repository context. That is safe here
only because the file contains nothing that checks out or executes PR code —
`actions/checkout` with no `ref` takes the base branch, and the job's only
action is an API call driven by event metadata. Putting it in a file alongside
jobs that build PR code is how `pull_request_target` becomes a token-exfiltration
vector. Never add a `ref:` to that checkout, and never move this job into
`analysis.yaml`.

Scope is `event=pull_request` (validate) and `event=deployment` (test) runs of
`analysis.yaml` matching the PR's head branch **and** head repository. The event filter is load-bearing: under a
fast-forward or rebase merge, master's new head can be the same SHA as the PR
head, so a SHA-based filter would cancel the master pipeline. The
head-repository match keeps a fork's branch from matching a same-named branch
here.

A second job, `cancel-branch-jobs`, tells the FlowTree controller that the PR
reached a terminal state. It POSTs to the controller's `/api/pr-events` through
`tools/ci/cancel-pr-branch-jobs.sh`, and the controller cancels the agent jobs
on the head branch that it accepted before the PR closed. Unlike `cancel`,
it is **not** gated on `merged`: a close without a merge settles the branch's
work too. It holds the `FLOWTREE_CF_ACCESS_CLIENT_SECRET` controller credential
and fails soft. An unreachable controller, an `ok:false` answer, or a PR whose
head repository was deleted (no clone URL) is a workflow warning, and the stall watchdog stays the backstop. It is safe under
`pull_request_target` for the same reason as `cancel`: it checks out no PR
code, and `HEAD_BRANCH`, `REPO_URL` and the other event values reach the script
through `env`, never interpolated into `run:`. Because a fork supplies its own
event metadata, the controller cancels only a workstream that names the event's
head repository (`REPO_URL`, the head repo's clone URL). A branch name alone,
or a workstream that names no repository, is never enough.

## What the `Register Workstream` workflow does

Lives in `.github/workflows/pr-target-register-workstream.yaml`. It registers a pull
request's head branch as a FlowTree workstream on `pull_request_target`
(`opened`, `reopened`, `synchronize`, base `master`), by running
`tools/ci/register-workstream.sh`.

It exists because `analysis.yaml`'s `register-workstream` job cannot cover every
pull request. GitHub starts no `pull_request` run for a pull request that
conflicts with its base, since there is no merge commit to build, so a pull
request opened in a conflicted state had no validate run, no `register-workstream`
job and therefore no workstream — and without a workstream nothing can be
dispatched to resolve the conflict. A pull request opened from a harness
`rescue/<jobId>` branch has been one such case. `pull_request_target` runs the
base branch's copy of the workflow and needs no merge commit, so it fires
whatever the merge state.

**It must stay in its own file**, for the reason `Cancel Merged PR Runs` does.
It holds `FLOWTREE_CF_ACCESS_CLIENT_SECRET` under a trigger that runs in the
base repository's context, which is safe only because the file runs nothing
from the pull request:

- its `actions/checkout` has no `ref`, so it takes the base branch and the
  script it runs is master's copy. That is why it has no "Verify registration
  script integrity" step: `analysis.yaml`'s job needs one because a
  `pull_request` checkout is the pull request's own tree. Never add a `ref:`;
- it runs only for a head branch in this repository
  (`github.event.pull_request.head.repo.full_name == github.repository`). A
  fork's branch could not be cloned from this repository's URL, so a workstream
  for it would be unusable;
- the head and base branch names reach the script through `env`, never
  interpolated into `run:`. A branch name is chosen by the pull request's
  author and git refs permit shell metacharacters;
- its only permission is `contents: read`.

Registration is best-effort and does not fail the run: a missing service token
is a notice, and a failed registration is a warning.

**It overlaps the `analysis.yaml` job on purpose, and neither needs to know
about the other.** For a mergeable pull request both fire within seconds of each
other, and for a docs-only one — which `analysis.yaml`'s job skips — this
workflow registers while `auto-review-submit` creates the workstream on
submission. What makes that safe is the controller, not the workflows:
`POST /api/workstreams` returns the workstream that already exists for a branch
and repository, and it looks for one and creates one as a single step
(`NotifierRegistry.registerExclusively`), so requests that arrive together
still produce one workstream. Do not add a workflow-level guard against the
overlap (a shared concurrency group, a "was it registered already" query). A
group keeps one pending job and drops the rest, and it would not cover the
submissions that create a workstream themselves; a query followed by a
registration is the same race moved into the pipeline.
`register-workstream.sh` then applies `SETTLED_CI_TRIGGER` to the existing
workstream with an update, so whichever path loses the race still leaves the
trigger set.

Like every `pull_request_target` workflow it runs the copy on the base branch,
so a change to it takes effect only once merged, and cannot be exercised from
the pull request that makes it. `tools/tests/test_register_workstream_conflict.py`
pins the trigger, the checkout, the fork guard, the permissions and the `env`
rule; `WorkstreamRegistrationHandlerTest` pins the controller half.

## What the `HPC Review Gate` workflow does

Lives in `.github/workflows/pr-target-hpc-review-gate.yaml` and runs
`tools/ci/hpc_review_gate.py` on every push to a pull request against `master`.
It asks one question: is every class that the HPC design review's risk gate
flags on this pull request settled at its head? The review itself runs inside
FlowTree jobs (`HpcDesignReviewRule`, see `flowtree/runtime/docs/coding-agent.md`);
before this gate, a class it left open only produced an unusual job status.

### What it reads

- **The ledger.** The review records a settled class in a per-branch ledger,
  `ObjectOrientedReviewLedger`, with the suffix `-hpc.tsv`. It is a plain
  tab-separated file, one line per verdict: `<git blob id>\t<verdict>\t<path>`.
  Only `CLEAN` and `FIXED` are ever written; an `UNRESOLVED` class or one with
  an open hypothesis gets no line. The file lives on the agent host that ran the
  job, beside the workspace lock (`<workspace parent>/.flowtree-locks/oop-verdicts/<repository directory>/<branch>-hpc.tsv`,
  with every character of the branch outside `[A-Za-z0-9._-]` replaced by `-`),
  outside the git tree and outside the controller.
- **How a verdict is tied to content.** The key is the path plus the git blob id
  of the file's content (`git hash-object`) when the class was selected, and
  again for the content the hunt session left. Any later edit changes the blob
  id, so the verdict no longer applies.
- **How a class is flagged.** `HpcRiskGate` reads the lines the branch added to a
  changed `.java` type under `src/main/java` (every signal) or `src/test/java`
  (skips only), whether the type is new, and its current source. Package and
  module descriptors are skipped, and so is harness scratch
  (`GitOperations.isExcludedPath`). The gate recomputes this itself: it reads the
  regular expressions, limits and signal list out of the target branch's
  `HpcRiskGate.java`, ports the logic around them, and fails when the Java class
  declares a constant or signal the port does not know.
  `tools/ci/test_hpc_review_gate.py` replays `HpcRiskGateTest`'s cases against
  the port, and the `changes` job counts a change to `HpcRiskGate.java` as a
  Python change so that suite runs.
- **Which diff.** The head against its merge base with the target, with renames
  off. The job's review diffs its working tree against the target's tip at the
  time; the two agree whenever the branch contains that tip.
- **Parity with the review.** The gate can only be satisfied by verdicts the
  in-job review wrote, so the two must flag the same classes. Both read added
  lines only inside hunks (a source line beginning `++` shows as `+++` and is
  still added), take the diff with renames, external drivers, text conversion
  and colour off, see a class the agent never staged as diffed from
  `/dev/null`, and list a non-ASCII path as itself (`core.quotepath=off`). The
  cases both must agree on are in
  `flowtree/runtime/src/test/resources/io/flowtree/jobs/hpc-gate-parity`, run by
  `HpcReviewGateParityTest` and by `JavaRuleParityTest` in
  `tools/ci/test_hpc_review_gate.py`. Binary files (no hunk, nothing added),
  deleted files (never judged) and a class whose changes span several hunks
  (the hunks are joined, so a loop in one reaches an access in the next) read
  the same on both sides. Known remaining differences: the review measures
  against the target's tip, not the merge base (above), so a branch behind its
  target can be judged on lines the review saw differently; and a path holding a
  tab, newline, quote or backslash is still quoted by the review's listing and
  so not reviewed. Before JDK 19 Java's `\b` treats a non-ASCII letter as a word
  character although its `\w` does not, so the rules prefer `(?<!\w)` and
  `(?!\w)` for word edges, and the gate compiles any `\b` a rule still uses
  (the `return` pattern keeps one) as a Unicode word edge, as Java reads it.
- **Rebase and merging `master`.** The ledger is keyed by branch name and blob id,
  never by commit, so a rebase or a merge of `master` that leaves a file's content
  alone keeps its verdict. A file whose content changes (a conflict resolution, or
  `master` touching the same file) has a new blob id and must be reviewed again.
  Renaming the branch starts an empty ledger.

### Where it runs, and the switch

`pull_request_target`, so the workflow, the script and the rules all come from
the target branch; the pull request's commits are fetched as git objects and
nothing from them is checked out or executed. The job has a read-only token and
no secret. `HPC_REVIEW_GATE_ENFORCE`, set in the workflow file, is the only
switch: while it is not `true` the gate prints what it found and passes; at
`true` an unsettled flagged class fails the check. Making the check required is a
branch-protection setting of the owner's (the status is
`HPC Review Gate / HPC review gate`). A run that cannot judge (a git failure,
rules it cannot read) fails in both modes.

**It is reporting-only, and should stay so until the ledger reaches CI.**
Nothing publishes the ledger where a CI job can read it, so the workflow passes
none, and every flagged class reports as unreviewed. Enforcing now would block
every pull request with a flagged class, with no action an agent could take to
clear it. When the gate was added, 13 of the 30 open pull requests added a new
production class (always flagged), and all 30 changed production or test Java.

### Bypasses considered

| Bypass | Status |
|---|---|
| Edit or delete the ledger on the branch | Closed: the ledger is not in the tree, and the gate reads only the files it is given. A ledger committed to the branch is ignored |
| A ledger line whose blob does not match the head | Closed: the key is path and head blob |
| Change a file after its verdict | Closed: the head blob differs; the class reports `changed-after-verdict` |
| Switch the review off on a job | Closed: the gate never reads a job's configuration; a disabled review writes no line. A ledger not named `*-hpc.tsv` (the object-oriented review's) is refused |
| Rename or move a class | Closed for moves inside a source root: the moved file is new, so `PARALLEL_TYPE` flags it, and the old path's verdict does not follow it. **Not closed** for a `.java` file moved outside `src/main/java`/`src/test/java`: the risk gate does not read it either; the gate lists such files in its report |
| Change the gate, its configuration or the rules in the same pull request | Closed for that pull request: the target's copy judges it, and the gate reports the change. Once merged the change applies to later pull requests; the tamper step protects the script, its tests and the workflow on non-`ci/` branches, but `HpcRiskGate.java` itself is only protected by review |
| Write a `CLEAN` line by hand without a review | **Not closed.** A ledger line carries no job id, head commit, catalogue version or signature, and it is written by the agent host as the same user that runs agent sessions. Nothing proves who wrote it. Closing it needs the controller to receive verdicts from the harness, record the head commit, job and configuration with each, sign them with a key agent sessions cannot reach, and serve them to this job, which verifies the signature |
| Run the review on one host and the gate on another | Today the ledger is per host: a branch worked on two hosts has two ledgers. Publishing must union them |
| Two branch names that sanitise to the same file (`ci/a-b`, `ci-a/b`) | **Not closed** on the host: they share a ledger, so content judged on one is settled on the other. A controller-side ledger keyed by the exact branch name closes it |

## What the `Conflict Resolution` workflow does

Lives in `.github/workflows/conflict-resolution.yaml`, a thin caller of the
reusable `.github/workflows/conflict-resolution-run.yaml`. It is the automatic
counterpart to launching a resolve-conflicts job by hand. A pull request whose
branch conflicts with master (`mergeable_state` dirty) cannot merge and gets no
`pull_request` run — GitHub builds no trial-merge commit — so the pipeline never
saw it and it sat at `ci: needs attention`. This dispatches a conflict-resolution
agent for every such pull request.

It runs on a **schedule** (GitHub computes `mergeable` lazily, so a conflict that
appears when master moves is noticed on the next tick), on a **push to master**
(the moment a merge can newly conflict open pull requests), and on
**`workflow_dispatch`** with an optional dry run. `tools/ci/dispatch-conflict-resolution.py`
does the work: it lists the repository's open pull requests, polls each
candidate's lazily-computed `mergeable`, and for every dirty one submits a job to
its workstream through `submit-agent-job.sh` with a prompt built from
`tools/ci/prompts/resolve-conflicts.txt` (resolve the in-progress base merge the
harness left, preserving both sides' intent, and run the touched tests as a
bounded selection; the harness commits the merge and pushes).

Every guard is in the dispatcher, so it never starts the wrong job or the same
job twice: it skips a **fork**, a **draft**, a pull request **targeting a base
other than** the configured base-branch (resolving it against the wrong base
would add unrelated changes without fixing the reported conflict), a branch
whose workstream **another repository owns** (the controller's
`matchedAsDependentRepo`, the same stand-down auto-review follows — this
repository is only a dependent there and the owning repository's job resolves
both sides), a workstream with a **job pending or running**
(`workstream-idle.sh`), a head at the **per-PR remediation cap**
(`remediation-cap`), and a head SHA it has **already dispatched for**. A
consuming repository can also set the reusable workflow's
`registered-workstreams-only` input, which skips a branch with **no live
workstream registered** instead of registering one on demand; this repository
leaves it off. The
submission is `automated`, so the controller's accept-automated-jobs switch
(checked up front) governs it. On a successful submission it sets a
`conflict-resolution` pending commit status on the head SHA; that status dedupes
the next round and is what `pr-status-labels.py` reads to show the pull request as
`ci: auto-fix` rather than `ci: needs attention` while the job is in flight. A
push that resolves the conflict moves the head off the commit, so the status and
the label clear by themselves.

**It must run only from the default branch.** Like `PR Status Labels` and
`Register Workstream` it holds the controller credential and runs no pull request
code: its triggers (schedule, master push, manual dispatch) never run a pull
request's copy of the workflow, and the reusable workflow checks out the
dispatcher from this repository (`framework-ref`), never the pull request's tree.
It acts only on same-repository head branches (the fork guard). Never give it a
`pull_request`/`pull_request_target` trigger or a checkout of pull request code.
`tools/tests/test_dispatch_conflict_resolution.py` pins the selection and every
guard.

## What the `PR Status Labels` workflow does

Lives in `.github/workflows/pr-status-labels.yaml`, a thin caller of the
reusable `.github/workflows/pr-status-labels-run.yaml`. A pull request passes
through a validate run, an agent's review loop, the test run with its retries,
possibly an agent fixing what the test run found, and back again, so a running
or green check no longer says whether anything is still to come. This workflow
gives every open pull request from this repository one label for its stage:

| Label | Meaning |
|-------|---------|
| `ci: validating` | The head commit's validate run is running, or none has started yet |
| `ci: auto-review` | The validate run finished and sent a review agent (`auto-review-submit` or `auto-resolve-python-submit` succeeded). The agent either pushes, which starts a new validate run, or finds nothing to change, which starts the test run |
| `ci: full tests` | The head commit's test run is running, including a re-run attempt, or failed within the last 15 minutes on an attempt before `MAX_ATTEMPTS`, so the retry gate may still re-run it |
| `ci: auto-fix` | The test run failed and an agent was sent: `auto-resolve` staged a request in the latest attempt, or `auto-resolve-python-submit` succeeded. Also shown for a dirty pull request while a conflict-resolution job is in flight for its head commit (the `conflict-resolution` commit status) |
| `ci: ready for review` | The pull request is not a draft, the head commit's newest test run succeeded, the newest `Test Checks` and `All Checks` check runs (by id, so a queued one counts) both passed, and the pull request has no merge conflict. Next: resolve review threads, then merge |
| `ci: ready to launch` | A settled draft plan pull request an approver could launch now by marking it ready for review. Replaces `ci: ready for review` on that one settled stage (both would otherwise read "green and done"); sits beside `ci: needs attention`, `ci: owner action` or `ci: review limit` instead. Never both `ci: ready to launch` and an in-progress stage (`ci: validating`/`ci: auto-review`/`ci: full tests`/`ci: auto-fix`). Not ready to merge. Next: approve the plan |
| `ci: awaiting approval` | Any other draft whose runs passed — a draft is a plan awaiting the owner's approval, so it is never `ci: ready for review`: a companion draft whose plan is approved on the owning pull request, a draft in a repository with no plan-approval workflow, or a draft that is not plan-only. Not ready to merge. Next: the owner approves the plan or marks the draft ready for review, after which the normal `ci: ready for review` path applies (on the next labeller run; the half-hourly schedule at the latest when no run follows the transition) |
| `ci: needs attention` | CI stopped with no agent working on it: a run failed or was cancelled without a submission, the submission was refused or never made, the dispatched agent ended BLOCKED, FAILED or DEGRADED without a commit or settled without its test runs starting (see below), the pass repeated a review that changed nothing while a review thread on the pull request or its companion still waited for an answer, both runs passed while a review thread is unanswered, a test run passed while `All Checks` did not, a merge conflict with no conflict-resolution job in flight, or passing runs on a pull request whose detail did not report its draft flag as a boolean (it cannot be confirmed off draft) |
| `ci: review limit` | Shown in place of `ci: auto-review` or `ci: auto-fix` when the controller refused the pass because the pull request reached the per-PR remediation cap (`RemediationBudgetGuard`, 10 passes by default). Auto-dispatch is paused until a commit no pass produced lands or a person runs `/flowtree review`, which the cap never refuses; a person needs to look. Never stalls |
| `ci: owner action` | A remediation agent stopped on a gate only the repository owner can clear (an owner override for a protected-file or test-integrity gate, a path the job harness will not stage, a build file agents may not edit) and the controller holds further passes of that gate until one of the paths the verdict named changes or the owner acts. Read from the controller's outcome comment (its hidden `remediation-outcome` marker) on the head the verdict was given on, and from the `owner-action` status on every later head whose pass the hold kept back, so it survives new heads while the hold stands. Next: the owner overrides or bypasses the gate, edits the named paths, or asks for `/flowtree review`. Never stalls |
| `ci: companion` | Shown in place of `ci: auto-review` on a **companion** pull request: its branch belongs to a workstream another repository owns, so the controller skipped its review (`matchedAsDependentRepo`) and `submit-agent-job.sh` marked the head commit with the `dependent-repo` status. The owning repository's pull request runs the review loop for both and, when it settles, starts this pull request's test run, which is read as usual. Stalls only after 24 h, longer than the owner's stages take together, so `ci: stalled` beside it means the pair is stuck. See "Pull request pairs" in `tools/ci/README.md` |
| `ci: stalled` | Added beside the stage label when the stage has lasted longer than `LABELS` in the script allows (1 h validating, 4 h auto-review or auto-fix, 10 h full tests, 24 h companion) |

`tools/ci/pr-status-labels.py` derives the stage from the API on every run:
the head commit's newest `pull_request` and `deployment` runs of
`analysis.yaml`, their jobs, the `auto-resolve-request` artifact and the
commit's check runs. It never reads the labels already present or relies on
the triggering event, so a missed or out-of-order event is corrected by the
next run. A `Build and Test` run starting or completing updates its branch's
pull request; an `Auto-Resolve Submit` completion (a retry or a submission),
the half-hourly schedule and a manual dispatch update every open pull request.
The schedule is what notices a stalled stage. Labels outside `ci: ` are left
alone.

A cap refusal leaves the submit step green: the controller answers `skipped`,
and `submit-agent-job.sh` exits 0. Each remediation submitter
(`auto-review-submit`, `auto-resolve-python-submit` and Auto-Resolve Submit's
`submit`) passes the pull request's head commit as `CAP_STATUS_SHA` and holds
`statuses: write`. On that refusal the script sets a failing
`remediation-cap` commit status on the head commit, which the labeller reads
as `ci: review limit`. The status is needed because Auto-Resolve Submit runs
belong to the default branch, not the pull request, so nothing else on the
pull request records that the loop stopped. A new commit has no such status,
and a commit no pass produced also resets the controller's count, so the label
clears by itself.

**`ci: auto-review` and `ci: auto-fix` mean a job was submitted and is still
working.** A submit step that succeeded is not proof: `submit-agent-job.sh`
exits 0 when automated jobs are off, and a staged `auto-resolve-request` only
says a request was prepared. Three more commit statuses on the head commit
close that gap, and a failing one reads `ci: needs attention` with its
description (the reason) shown as the stage's reason:

| Status | Written by | Means |
|--------|------------|-------|
| `remediation-submitted` | `submit-agent-job.sh` (with `CAP_STATUS_SHA`) | `success`: the controller created a job. `failure`: it refused the submission because automated jobs are off, or created no job |
| `remediation-outcome` | the controller (`RemediationOutcomeReporter`, at the terminal choke point) | `failure`: the dispatched remediation pass (auto-review, auto-resolve, conflict resolution) ended BLOCKED, FAILED or DEGRADED with no commit, or settled the loop while the controller could not start its test runs; the agent's reason is also posted as a pull request comment, with private repository names and links, session links and bare ids removed |
| `remediation-rejected` | `submit-staged-request.sh`, Auto-Resolve Submit | `failure`: a staged request was not submitted |
| `owner-action` | `submit-agent-job.sh` (with `CAP_STATUS_SHA`) | `failure`: the controller held the pass because an owner-action verdict on that gate still stands; reads `ci: owner action` |

The `remediation-outcome` status is written with the controller's token, which
may not be allowed to set commit statuses; the pull request comment the
controller posts beside it is, so the labeller also reads that comment. Each
outcome comment ends with a hidden
`<!-- remediation-outcome head=<sha> outcome=<owner-action|stopped|rerun> -->`
marker (`RemediationOutcomeReporter.marker`). While the statuses still read an
agent at work, a marker for the current head newer than the run and its newest
remediation record decides: `owner-action` reads `ci: owner action`, `stopped`
reads `ci: needs attention`, and `rerun` (the agent found the work already
done, so the controller re-ran the failed jobs of the head's newest failed run)
changes nothing. Only comments from the owner, members or collaborators count.

Only a status created after the run in question started counts, and the newest
of them decides, so a re-run that sends a new agent supersedes an earlier
outcome. A staged fix request with none of them is given 30 minutes for
Auto-Resolve Submit to run, then reads `ci: needs attention`. A companion pull
request reads `ci: companion` on its test run too. The controller marks a head
only while it is still the commit the pass was sent for (the submission's
`triggerCommit`, kept with the registered pass). The readings ride on
`cap-status`: a caller of the reusable workflow that sets it — any repository
using the FlowTree remediation submitters — gets them with no further input.

**Unknown mergeability is never `ci: ready for review`.** GitHub computes
mergeability lazily and answers `mergeable_state: "unknown"` for a while after
a push, which used to flip a conflicted pull request to ready and back. The
labeller re-reads the pull request a few times, and if it is still unknown it
keeps an existing `ci: needs attention` or shows `ci: validating` until it
settles.

It runs from the default branch with `issues: write` and `pull-requests: write`
and executes no pull request code: it checks out the default branch's
`tools/ci` and only reads the API and writes labels. Keep it that way. The
script's `MAX_ATTEMPTS` must equal `auto-resolve-submit.yaml`'s;
`tools/tests/test_pr_status_labels.py` pins that, the workflow's permissions
and checkout, and each state.

**Adopting it in another repository.** Everything about the script that is
specific to this repository's own pipeline — the CI workflow file name, the
FlowTree remediation job and artifact names, the aggregator check-run names,
whether a separate test-run stage exists at all, and the plan-approval
directory layout — is read through `pr-status-labels.py`'s `Config` class, set
from environment variables the reusable workflow's inputs populate. A
consumer's caller needs only this (see `pr-status-labels-run.yaml`'s header
for the full adoption example and every input):

```yaml
on:
  workflow_run:
    workflows: ["<its CI workflow's name>"]
    types: [requested, completed]
  schedule:
    - cron: "*/30 * * * *"
  workflow_dispatch:
concurrency:
  group: pr-status-labels-${{ github.event.workflow_run.head_branch || 'all' }}
  cancel-in-progress: false
jobs:
  label:
    uses: almostrealism/common/.github/workflows/pr-status-labels-run.yaml@master
    # The reusable workflow declares no permissions of its own, so these are the
    # token the labeller runs with; add `statuses: read` only with `cap-status`.
    permissions:
      actions: read
      checks: read
      contents: read
      issues: write
      pull-requests: write
    with:
      branch: ${{ github.event.workflow_run.head_branch || '' }}
      workflow-file: ci.yml   # its own CI workflow's file name
```

The reusable workflow's own input defaults assume **none** of this
repository's FlowTree machinery (empty submitters, no aggregator checks, no
plan-approval directory, no separate test-run stage), so a repository with no
equivalent gets only the labels that apply to it — `ci: validating`,
`ci: needs attention`, `ci: ready for review`, `ci: stalled` — and never one
that assumes a job, artifact or check it does not have. This repository's own
caller (`pr-status-labels.yaml`) passes every FlowTree-specific input
explicitly, so its behaviour is unchanged by the extraction. It checks out
`tools/ci` from an explicit `framework-repository`/`framework-ref` (this
repository's own checkout, by default), never from the consumer's tree, the
same trust rule the other reusable workflows follow (see "Reusable workflows"
in `tools/ci/README.md`). `tools/tests/test_pr_status_labels.py`'s `ConfigTest`
and `GeneralizationTest` cover the environment-variable parsing and each
generalization switch; `ReusableWorkflowTest` pins the trusted checkout and the
generic defaults.
