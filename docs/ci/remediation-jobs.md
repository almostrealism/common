# Remediation Jobs

How `auto-review`, `auto-resolve-python` and `auto-resolve` decide which coding
agent a pipeline run sends. Part of the CI reference indexed by
[`.github/CLAUDE.md`](../../.github/CLAUDE.md).

## Remediation jobs: `auto-review`, `auto-resolve-python`, `auto-resolve`

Three jobs decide what a coding agent is sent to do about a pipeline, and each
**attempt of a run submits at most one of them** — two agents on one branch make
conflicting edits and at least one of them fails.

| Job | When | Prompts | Submission |
|-----|------|---------|------------|
| `auto-resolve-python` | `python-tests` or `python-evals` failed | Python test failure, followed by every other gate that failed on the commit (a failed build or `code-policy-check`, and `check-quality-gates.sh`'s findings) | Once the gates report, from this run |
| `auto-review` | validate runs (`pull_request`) only, any attempt but at most one handoff across them, `python-tests` and `python-evals` not failed | build failure → code policy → quality gates → docs-only review → general review (first match; always submits — a gate that failed without a recorded cause gets the general review with a note not to chase it) | As soon as the gates report, from this run |
| `auto-resolve` | test runs only (`run_tests`), any attempt with a failed job and the final attempt, `python-tests` and `python-evals` not failed | long-running test failures (a regression confirmed on two or more backends at once, anything else on the final attempt), test-job crash and incomplete execution (final attempt) | Staged; `auto-resolve-submit.yaml` submits it after the run instead of retrying |

The docs-only review (`docs-review.txt`) reviews and improves documents and
**never implements a plan**, and it keeps its edits under `docs/` so the branch
stays on that route. A plan branch's first commit is always docs-only, so this
route reaches every plan as soon as it is proposed; it once sent the
implementation prompt (`verify-completion.txt`) and so carried out every plan
before anyone had read it. Implementation starts only when the owner approves
the plan — by marking its draft pull request ready for review, which the
`Plan Ready` workflow turns into a `verify-completion.yaml` dispatch (see below),
or by dispatching that workflow by hand. The docs-only review runs on a draft
plan PR exactly as on any other PR (GitHub fires `pull_request` for drafts), and
that is wanted: it is what improves the plan before approval.
`tools/tests/test_remediation_job_exclusivity.py` pins that `auto-review`
cannot reach the implementation prompt.

The early two exist so that an agent reaches a stopping point — gates green, no
simple fixes or review comments outstanding — before anyone pays for the
long-running suites. The quality gates are deterministic, so there is nothing to
retry before acting on them. `auto-review` runs in validate runs, where the
long-running lanes do not run at all (see [test-runs.md](test-runs.md)), and its
prompts say that test results are not yet known. The
long-running jobs (`test`, `test-flowtree`, `test-media`, the mac and CL lanes)
are flaky, so a failure of theirs is handed to an agent at once only when it is
a regression confirmed on two or more backends (`classify-failures.py`'s
`confirmed_count`: not a timeout, failing on two of the native, Metal, OpenCL,
CUDA and JVM lanes in the same attempt). Every other failure waits until
`rerun-flaky-tests.sh` has spent its retries. `auto-resolve` runs on every
attempt of a test run, stages a confirmed regression on the attempt it appears
and anything else on the final attempt, and the retry gate submits an attempt
that staged a request instead of retrying it.

A failed job outside the long-running lanes is deterministic unless its log
shows an infrastructure failure: a dependency or plugin that could not be
downloaded, a dropped or timed-out connection, a 5xx or a 429 rate limit from a
package host, a runner that shut down or lost contact, or a full disk
(`INFRA_SIGNATURES` in `tools/ci/infra-failure.sh`). That covers the `analysis`
job too: its coverage merge downloads jacoco-cli, and a rate-limited download
there fails `analysis` and then `Test Checks`. Logs are matched with their ANSI
colour codes stripped, and fetched with `gh api --allow-escape-sequences`: a
current `gh` refuses to print a response containing escape sequences, and every
GitHub job log has them, so without the flag no log could be read and nothing
was retried. The retry gate retries such a run up to the same
attempt limit. It never reaches an agent, because `auto-resolve` stages nothing
when no test job failed, so a test run still failing on infrastructure at its
last attempt is left for a person. One failed download in
`test-timeout-check` would otherwise skip every test lane and leave the run
with neither a retry nor a remediation. A log that cannot be read is neither
infrastructure nor deterministic but unknown: the fetch retries before giving
up and reports a persistent failure as a `::warning::`, and an unreadable log
on a `*-check` validator, the `build` job or the `analysis` job is retried while attempts remain
rather than silently called deterministic (bounded by `MAX_ATTEMPTS`; the final
attempt proceeds exactly as a deterministic failure would, so nothing is
masked).

The same classification is what keeps a validate run's infrastructure failure
away from an agent. `auto-review` runs before the retry gate sees the run, so a
`test-timeout-check` that failed on a plugin download once routed there as a
quality-gate finding and dispatched an agent with nothing to fix. `auto-review`
now classifies its failing gates with the same `tools/ci/infra-failure.sh` (so
the two paths cannot drift) and, when **every** gate it would report failed on
infrastructure, suppresses the submission and lets the retry gate re-run the
pipeline. It is conservative: a readable gate failure that is not
infrastructure, an unreadable log, or an unreachable jobs API all leave the
dispatch in place, so a genuine finding is never suppressed.

Because the retry gate re-runs those gates on a later attempt, `auto-review`
runs again there rather than only on attempt 1: a validate run whose attempt 1
suppressed its dispatch as infrastructure would otherwise be stranded — no
review agent sent and no test run started — when a later attempt passes. It
stages at most once across the run's attempts: a "Detect an earlier attempt's
review handoff" step checks the artifacts API for an earlier attempt's
`auto-review-request` (the same artifact the retry gate's auto-resolve-request
check keys on) and stages nothing when one exists, so a retry never starts a
second review round. A failed query favours the handoff, since the controller's
`STARTED_AFTER` guard still refuses a genuine duplicate.

Exclusivity is structural, not a handoff between jobs:

- `auto-review` and `auto-resolve` never run in the same run: `auto-review`
  runs only for a `pull_request` event (a validate run) and `auto-resolve` only
  when `changes.outputs.run_tests` is true, which it never is for a
  `pull_request` event. Within a test run `auto-resolve` stages at most once,
  and an attempt that staged is submitted, not retried. `MAX_ATTEMPTS` on the
  `auto-resolve` job and in `auto-resolve-submit.yaml` must be equal: the
  final attempt is the one whose unconfirmed failures reach an agent. Change
  one number and you must change the other. `auto-review` runs on every attempt
  but hands off at most once: a retry re-runs it whenever one of its inputs
  failed, and the agent it submitted on an earlier attempt — submitted minutes
  into that attempt — is very likely still working when a later attempt comes
  around, so it stages nothing once an earlier attempt of the run staged a
  request. That single-handoff rule is also what lets a validate run re-run for
  an infrastructure failure hand off from its passing attempt instead of
  stranding the pull request.
- A `python-tests` or `python-evals` failure skips both `auto-review` and
  `auto-resolve`, a `python-tests` failure also skips `test-flowtree` (which
  gates on python-tests success-or-skipped), and either is never
  retried by `rerun-flaky-tests.sh`, so `auto-resolve-python` is its only
  submission. Because of that, it waits for the validation gates too and
  reads them with `auto-review`'s script (`check-quality-gates.sh`), here even
  when the build or `code-policy-check` failed, and its prompt names every other gate that failed on the commit with its
  findings — otherwise a commit failing both a Python suite and, say,
  `test-integrity-check` would have the second finding reported to nobody.
  This holds on a companion pull request as on any other: the controller
  dispatches the job on the owning workstream, in this repository's checkout.
- Retries happen when a long-running test job (`test`, `test (N)`,
  `test-*`) failed, i.e. the pipeline got past the gates to the slow stage, or
  when any other failed job's log matches `INFRA_SIGNATURES` in
  `tools/ci/infra-failure.sh` (an infrastructure failure, not a defect in the
  commit). A gate that fails on the code itself is never retried.

`tools/tests/test_remediation_job_exclusivity.py` pins all of this.

**No job that runs pull request code holds controller credentials.**
`auto-review` and `auto-resolve-python` run the branch's prompt builders, so they
only stage a request (`auto-review-request`, `auto-resolve-python-request`); a
separate `auto-review-submit` / `auto-resolve-python-submit` job checks out the
default branch and sends it with `tools/ci/submit-staged-request.sh`, which reads
`submit.env` through a key allowlist instead of appending it to `$GITHUB_ENV`.
`auto-resolve-submit.yaml` uses the same script. Keep any new submission path on
that pattern.

This guards against pull request *scripts*, not against a pull request's edit to
the *workflow*: a `pull_request` run uses the workflow from the PR's merge with
the base, and any job in it can read a repository secret, so a branch that edits
`analysis.yaml` can reach `FLOWTREE_CF_ACCESS_CLIENT_SECRET` (as it can through
`register-workstream`). `verify-completion.yaml` has the same exposure by a
different route: `workflow_dispatch` runs the workflow file from the dispatched
branch, so the framework checkouts in the `implement-plan.yaml` it calls protect
the secret from the branch's scripts but not from the branch's edit to that YAML. Moving the submission into
a reusable workflow on the default branch would not close this, because the
branch's caller YAML still decides which jobs receive the secret; closing it
needs the secret scoped so that a branch's workflow cannot read it at all.
This is accepted for now, since pipelines do not run for
pull requests from outside the organization and agent commits cannot change CI
files outside `ci/...` branches. The fix is tracked in the ar-manager tracker
("Keep FlowTree controller credentials out of pull_request workflow runs").

`auto-review-submit` sets `DELAY_SECONDS: "300"`. `auto-review` reports as soon
as the gates do, which can be before GitHub Copilot has finished reviewing the
same push (about eight minutes), and a review agent that starts before those
comments exist cannot act on them. The controller holds the job for the delay
before dispatching it. The delay comes from the submit job's own environment,
never from the staged request.

`STARTED_AFTER` is the controller's stale-submission guard: it skips a job when
anything was submitted on the workstream after that time. The early submitters
send the pipeline's start (`needs.changes.outputs.started_at`). `auto-resolve`
stages none; `auto-resolve-submit.yaml` sends the start of the attempt that
staged the request (`workflow_run.run_started_at`, which moves forward with each
re-run). The slow path is attempt-scoped: measured from the pipeline's start,
auto-review's own attempt-1 submission counted as newer work and the controller
skipped every auto-resolve that followed one (run 36380449113). A skip is a
successful response, so `submit-agent-job.sh` reports it as a warning and in the
step summary rather than failing the step.

When a GPU lane failed in the attempt being resolved, `auto-resolve-submit.yaml`
pins the agent to a Node that can reproduce the failure: a Metal lane
(`test-mac`, `test-media-mac`, or any matrix entry of them) submits with
`REQUIRED_LABELS={"platform":"macos"}`, and a CUDA lane (`test-cuda`,
`test-media-cuda`, or any matrix entry of them) with `{"gpu":"cuda"}`, the
label a host Server gives its host Nodes on a machine with the NVIDIA driver
loaded. One agent runs on one Node, so when lanes of both kinds failed the
Metal pin wins and the step warns that the CUDA failure cannot be reproduced
there. `tools/ci/remediation-required-labels.sh` decides this
from the run's job list in the GitHub API, never from the staged request, and
fails the step if it cannot list the jobs rather than submitting unpinned.

No remediation job declares `environment:` — in a `pull_request` run that
attaches a deployment status to the PR head, and an abandoned one shows as a
spurious "had a problem deploying" red X. `auto-resolve-submit.yaml` keeps its
`worker` environment as an emergency bulkhead; approval is not a design
assumption, and the early jobs do not go through it. None of the remediation
jobs is part of `all-checks`.

Every prompt a route builds against a branch carries the same shared
branch-feedback block — the pull-request review-comment policy *and* the rule
that every TODO the branch adds is a finding to fix or file — patched in from
`tools/ci/prompts/pr-feedback.txt` by `append_branch_feedback`, which also
appends CI's computed list of the branch's new TODOs (from
`extract_branch_todos.py`). So whatever a remediation session was dispatched
for, it leaves every review comment and every new TODO accounted for before it
finishes, even when its own task needs no code change (see `tools/ci/README.md`).

**`PROTECT_TEST_FILES` is on only for the jobs sent to make failing tests
pass.** It turns on the harness's per-job test lock (`TestMethodProtection`;
see `flowtree/runtime/docs/file-staging.md`): every test method that exists
on master stays exactly as it is for that job. An agent sent to fix a failing
test has repeatedly loosened it instead, which fails `test-integrity-check`,
which dispatches an agent to restore it, which fails the test again — the lock
breaks that loop. So the "test failures", "test job crash" and "python test
failures" requests set it to `"true"`, and every other request (build failure,
code policy, quality gates, docs-only review, general review, incomplete test
execution) sets it to `"false"` and is held to `test-integrity-check` alone,
the rule every branch meets. `tools/tests/test_analysis_yaml_protect_test_files.py`
pins that mapping. The early submit jobs set the flag themselves;
`submit-staged-request.sh` lets a staged request turn it on but never off, and
`submit-agent-job.sh` defaults it to off. The lock's protected paths are
`src/test/`, `src/it/` and the CI directories, so for the Python-failure job it
adds nothing over `test-integrity-check`'s Python step; the Python suites under
`tools/` are not in them. In `master-agent-dispatch.yaml` the
performance, consolidation, PDSL-migration and flaky-test-hunt rounds keep it
on, because their premise is that existing tests stay the reference.
A consumer repository that calls `qa-round.yaml` with `protect-test-files:
"true"` gets the same lock and the same pre-commit `detect-test-hiding.sh`
audit even though it carries no `tools/ci/agent-protection/`: the harness
reads those scripts from the framework checkout the round clones beside the
consumer's (the workstream's dependent repository), at that checkout's
merge-base (`AgentProtectionTooling`; see
`flowtree/runtime/docs/file-staging.md`, "Consumer repositories").

**The quality-gates route names its failing gates.** The "Stage submit
request (quality gates)" step reads the gate names off
`quality-gate-failures.txt` (each `- <gate>: ...` line) into `FAILING_GATES`,
which `stage-submit-request.sh` stages and `submit-staged-request.sh` accepts
only as a comma-separated list of plain names. `submit-agent-job.sh` sends it as
`failingGates`, and the controller's owner-action hold uses it: a held gate that
no longer fails is released, and a pass that also has another failing gate is
dispatched. When the controller holds a pass on an owner-action verdict it
answers `skipped` with `ownerAction` and the gate, and `submit-agent-job.sh`
marks the head with a failing `owner-action` status, which the labeller reads
as `ci: owner action` (see `flowtree/runtime/docs/ci-integration.md`).

**A required test job's `failure` result must never go unresolved on
`auto-resolve`'s attempt.** The `Check for incomplete test execution` step
reads every required job's raw `needs.<job>.result`, and when any is `failure`
it decides the route by *where in the job* the failure happened rather than
treating every `failure` as a crash. It lists the failing jobs' steps from the
run's jobs API and runs `tools/ci/classify-job-failures.py`: a job whose failed
steps all precede its first Maven/test step failed in setup — `setup-java`
timing out on the JDK host (the incident this split addresses), checkout, cache
restore or build-artifact download — which is **environmental**, reported in the
summary and assigned to no agent, because the pipeline already retried three
times before auto-resolve. A failure at or inside the Maven/test step is a real
crash and still routes to the crash prompt (`build_failed_in_tests=true`). A
mixed run routes only the genuine crashes and lists the environmental ones. When
the jobs cannot be classified (an older checkout without the script, or the jobs
API is unreachable) the step falls back to the crash route — the conservative
default that never drops a real failure. For the same reason the step passes the
ids of the failing required jobs to the classifier, which counts any of them with
no failed run in the payload as a crash: an empty or partial jobs response can
never turn a real failure into a zero crash count. A payload holding fewer jobs
than its declared `total_count` counts one crash too, because an omitted matrix
run (a crashed `test-media-cl (5)`) is invisible to id-level accounting while
another run of the same job is present. The test step is identified
by "test(s)" in its name alone; "Maven" is not a marker, because the accelerator
lanes' "Select Maven repository" setup step runs before their
artifact download and restore.
`test-flowtree` originally had no `needs.test-flowtree.result` check here at
all — back when one job owned every prompt, a `test-flowtree` failure fell
straight through to a prompt claiming everything had passed. (The quality-gate
and general-review prompts now go out before test results exist, and say so.)

**Every required test job must upload a Surefire artifact the allowlist
keeps.** The "required" set is `analysis.needs` minus `build` — the same set
`all-checks` waits on (see "What the `analysis` job does" in
[analysis-jobs.md](analysis-jobs.md)), which
includes every test lane: CPU, flowtree, Metal and OpenCL.
`Filter to resolvable surefire reports` keeps only artifact names the
allowlist recognises and deletes the rest before
`parse-surefire-failures.sh` ever runs, so a job whose artifact name the
allowlist does not match has its real failures silently discarded — it still
routes correctly (via the `needs.<job>.result` check above), but through the
generic crash prompt instead of one naming the actual failing tests.
`test-flowtree` uploaded no Surefire artifact at all until this was fixed;
`test-media`'s (then `surefire-media-${{ matrix.group }}`) was uploaded under a
name the allowlist's `surefire-media` entry (no wildcard) could never match.
`tools/tests/test_auto_resolve_test_job_coverage.py` (see `tools/ci/README.md`)
pins both wirings for the full required set, so adding a job to
`analysis.needs` without wiring it into the failure-detection step and the
allowlist fails that test.

**A gate is reported to an agent only when its cause is known.** The message
`auto-review` builds becomes an instruction, and an agent handed "this branch
weakened its tests" will act on it. `test-integrity-check` therefore publishes
`failure_reason` — `enforcement-tampering`, `exfil-guard`, `test-hiding`,
`python-test-hiding` (a detector ran and found something), `infrastructure`
(a detector could not run), or empty — written by the step that reached the
verdict, since only that step knows whether a non-zero exit was a finding or a
crash. `check-quality-gates.sh` lists the four findings and reports nothing for
anything else, so a missing script, a skipped job, or a detector that died
blocks the pipeline for a human instead of being reported to an agent as a
finding against an innocent branch. `auto-review` still submits the general
review for such a run, with a note that the failed gate is not the agent's to
fix. When adding a detector to that job: emit a reason for the
finding, emit `infrastructure` for every other non-zero exit, and add the arm
to `check-quality-gates.sh` — `tools/tests/test_integrity_check_wiring.py`
holds the two ends together.

**A step must not assume its own scripts are in the checkout.** On a
`pull_request` the workflow file comes from the merge with the base, while the
checkout is `github.event.pull_request.head.sha` — the PR head alone. A step
added today therefore runs against every open PR's older tree, including PRs
whose head predates the script that step invokes; an unguarded
`chmod +x ./tools/ci/...` on such a run fails with "No such file or directory"
and, before this was fixed, reported that failure as an integrity violation.
Check the file is there first, and date its absence against the merge base:
absent there too means the branch predates it (benign), present there means it
was removed (a real finding) — and only once a merge base has actually been
established, since without one nothing about the branch is known.

An enforcement check is the exception: there, "the branch predates it" is not
benign, because skipping would let any branch based before the check existed
pass unchecked. The CI file lock and the Python test-hiding detector therefore
run a trusted copy of `tools/ci/agent-protection/` extracted from
`origin/master` (with `git archive`, into a temporary directory) when the head
lacks the script, and fail if even `origin/master` does not have it.
`tools/tests/test_enforcement_script_fallback.py` pins this. A new enforcement
step follows the same pattern.

**Plan-document identifiers never leave the plan directories.** Everything
under `docs/plans/` and `docs/qa/retrospectives/` is disposable, so the handles
those documents define — a document's dated name (`PLAN-<date>-<slug>`,
`RETRO-<date>`), a numbered item inside it, a retrospective ledger's proposal
slugs — must not appear in any other tracked file: code, workflows, prompts,
tests or formal documentation. `scripts/check-temporary-identifiers.py` reads
those identifiers from the plan documents themselves (so a new plan is covered
the moment it lands) and scans every other tracked file; it runs as a step of
the `checkstyle` job, publishes its own `identifiers_passed` output, and
`check-quality-gates.sh` reports a finding to `auto-review` as
`temporary-identifiers`, separately from Checkstyle's verdict. It is a content
check rather than an enforcement script, so a head that predates it skips it
with a notice. Because `checkstyle` is gated on `code_changed`, a docs-only
pull request is not checked until the next code change (or the master run)
scans the tree. `tools/tests/test_check_temporary_identifiers.py` covers the
script and its wiring. Which directories count as plan directories defaults to
these two; a repository adopting the pipeline whose plans live elsewhere names
its own in `AR_PLAN_DIRECTORIES` (comma-separated) or with `--plan-dir`, so the
check enforces and exempts its layout, and the commit tool does the same.

A repository that adopts the check can make two more choices. A caller that
makes neither, like the `checkstyle` step here, is judged exactly as described
above. `--added-only` (it needs `--diff`) judges the plan-document identifiers
only on the lines the change adds, with the exemptions of the diff-scoped rule
below (the plan directories, generated and vendored files). A repository whose
base branch already cites plan handles is then held to the rule from its next
change on, instead of failing every change until the old citations are gone.
`--plan-family <FAMILY>` (repeatable) names a document family, an upper-case
word such as `PLAN`. That family's dated handles
(`<FAMILY>-<YYYYMMDD>[-<slug>]`) and numbered items are flagged whether or not
the document is in the checkout, which covers a plan kept in another
repository or one not yet written. A repository that loads the script as a
module instead of running it may rely on the names the script's docstring
declares as supported. `ModuleContractTests` calls each of them the way such a
caller does, so a rename or a reordered parameter fails here before it fails
that repository's build. The commit tool judges the staged lines through the
same `plan_identifiers` function that the `--added-only` path uses.

The same step also passes `--diff` with the change's diff against its merge
base with `origin/<base branch>` (`git diff --merge-base`), which adds a
second, diff-scoped rule for the generic shapes of ephemeral handles that no
plan document defines: tracker task, job, run, workstream and memory ids (bare
hexadecimal prefixes or full UUIDs), commit SHAs, and timestamped round branch
or workstream names (`<prefix>/<name>-YYYYMMDD-HHMMSS`). Only lines added
relative to the merge base are judged, so pre-existing code never blocks an
unrelated pull request, and on the base branch itself nothing is judged.
Hexadecimal strings are legitimate data (hashes, test vectors, colours), so a
hex token is flagged only near an identifying word — task, job, run,
workstream, memory, commit, SHA, tracker, id — while a timestamped branch name
is flagged anywhere. Hex is matched in either case (not mixed). Plainly
made-up fixture values — `0000`, `1234`, `abcd` or `cafe` among a value's first
eight digits, or a branch time of `000000` or `123456` — are not flagged,
generated and vendored files are skipped, and a genuine case is suppressed on
its own line with `temporary-identifier-ok: <reason>` (the reason, a word or
more, is required). The script runs no commands itself — the step computes the
file list and the diff and hands both to it — so agents can run it locally
under the exfiltration guard. The `checkstyle` gating above matters more for
this rule: a docs-only pull request's added lines are never part of a later
change's diff, so they are not judged at all.

**The vendor-promotion log is checked on every change, docs-only included.**
`scripts/vendor-promotion-log.py check` validates each entry file under
`docs/internals/vendor-promotion-log/` and refuses a recreated single-file log.
An entry is Markdown under `docs/`, which never sets `code_changed`, so the
check runs in its own `vendor-promotion-log` job that needs only `changes` and
is not gated on `code_changed`; `all-checks` evaluates its result. A head
without the script is judged by its merge base with `origin/master`: a branch
forked before the script existed skips the check with a notice, a branch whose
merge base has the script removed or renamed it and fails, so the validator
cannot be disabled by deleting it. A failed fetch or a missing merge base fails
the job rather than skipping it. `tools/tests/test_vendor_promotion_log.py`
pins the script and this wiring.

**A `.ftignore`-marked directory does not require review or re-testing.** A
directory holding a file named `.ftignore` is marked, recursively, as ignored
(presence-only; the file's contents are not interpreted). A change whose paths
all fall under ignored directories — a recorded vendor-promotion log entry, the
case this was built for — counts as "no change that requires review" everywhere
the pipeline asks whether something changed, so a review pass that only logs such
an entry settles the loop and starts the test run instead of dispatching another
review that logs another entry. The matching rule is defined once per language —
`tools/ci/ftignore.py` (CI) and `io.flowtree.git.FtignoreMatcher` (the FlowTree
controller) — driven by one shared fixture table so the two cannot drift.
Markers are resolved from the **trusted base/parent tree** the change is
measured against — the PR base in `changes`, the previous validate run's head in
`auto-review`, the commit's parent in the controller — never from the changed
tree, so a change cannot add its own `.ftignore` beside new code and exempt that
code from review and testing; and a `.ftignore` file is itself a reviewable
change, which is what makes base-tree resolution safe. The
`changes` job drops ignored paths before setting *every* path-based flag
(`code_changed`, the layer flags, `evals_changed`, `images_changed` and the
rest), so an ignored-only commit launches neither the test pipeline nor
`python-evals`/`docker-build`; `auto-review` skips the dispatch when the diff
since the previous validate run (its own workflow's run, not another's) is
ignored-only and uploads a `review-settled` marker the labeller reads; and the
controller settles such a non-dry-run job from
`JobCompletionEvent.isSettledWithoutReview`.
`.ftignore` means "not a change that needs review or re-testing", **not** "not
checked": the `vendor-promotion-log` job and every other gate still run. See
"The `.ftignore` marker" in `tools/ci/README.md`.

**A long inline comment is refused whatever wrote it.** Design and rationale
belong in javadoc; an inline comment is a line or two of nuance. One module,
`.claude/hooks/lib/inline_comment_check.py`, decides this, and every gate asks
it the same question about the same thing — the file as it will exist, and
which of its lines the change wrote:

| Gate | Where | What it can do |
|------|-------|----------------|
| Edit hook (`block-excessive-comments.sh`) | Claude Code `Write`/`Edit`/`MultiEdit` | refuses the edit |
| opencode plugin (`block-excessive-comments.ts`) | opencode `write`/`edit`/`apply_patch` | refuses the edit |
| Shell-write check (`check-source-writes.sh`) | after a Claude Code `Bash` call | reports; the file is already written |
| Commit tool (`ar-commit`) | the staged snapshot | refuses the commit |
| `Check for long inline comments` | a step of the `checkstyle` job | fails the job |

Only the last one holds for every route — a shell command, another agent
runtime, a merge, a person — so it is the gate; the others exist to say so
earlier. The step diffs the head against its merge base (`--unified=0`) and
runs `--diff`, publishes `inline_comments_passed`, and `check-quality-gates.sh`
reports a finding to `auto-review` as `inline-comments`. Every extension the
module governs is in the `changes` job's `CODE_FILES` pathspec, so a change to
only (say) TypeScript sources still runs `checkstyle`;
`test_inline_comment_check.py` pins that. Because a pull
request's checkout is its head, a head that predates the module's diff mode is
judged with `origin/<base>`'s copy rather than skipped: this is an enforcement
check, so "the branch predates it" is not a pass.

The module lexes the file rather than matching line starts, so `//` comments,
`/* */` blocks and a `/** */` block that documents nothing (inside a method
body, after code, before a closing brace) are all inline commentary, while
strings and text blocks are not. Four limits apply: comment-only lines in one
group (3), characters in one comment (180), characters in one group (300), and
comment lines and characters in any 15 lines of code (7 and 450), which is what
catches commentary alternated with one-line statements. A finding is charged to
a change when the change wrote any line of the group, so adding to or rewording
an old comment answers for the whole of it; a pre-existing comment the change
left alone is not judged. Javadoc on a declaration and the header before a
file's first line of code are exempt. PDSL and Protocol Buffers have no
documentation comment, so there the comment directly above a declaration (a
top-level PDSL item; any Protocol Buffers line that is not a closing brace) is
its documentation and may be any length, and every other comment is held to the
limits. There is no suppression marker. `test_inline_comment_check.py` is the
list of ways round the policy, each one refused; add the next one found there.

**The `ci/...` carve-out covers `.claude/hooks/` too, and covers comparisons
only.** Both the enforcement-tampering check and the exfiltration guard's
integrity comparison treat a `ci/` branch as out of scope, for the reason the
carve-out has always rested on: a change permitted to rewrite the workflow
could delete the step that runs the check, so comparing its edits obstructs
pipeline work without policing anything.

The guard's presence and registration checks (CHECK 1 and CHECK 2 in
`verify-exfiltration-guard.sh`) are **not** exempt on any branch, and the
distinction is the whole safety of the carve-out. An edit compared against the
base is a question about this branch's diff; whether the guard exists and is
registered in `.claude/settings.json` is a question about the tree an agent
session will run with. Lifting the first unblocks pipeline work. Lifting the
second would let a branch name disable the runtime guard for every session on
the branch — so a `ci/` branch may rewrite the guard, and may not remove or
unregister it. The policy detectors under `engine/utils` stay locked on every
branch.
