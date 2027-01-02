# Master Agent Dispatch and Master Failure Dispatch

The scheduled QA rounds, backlog triage and the other agent jobs dispatched from
master, and the fix round sent after a master failure. Part of the CI reference
indexed by [`.github/CLAUDE.md`](../../.github/CLAUDE.md).

## What the `Master Agent Dispatch` workflow does

Lives in `.github/workflows/master-agent-dispatch.yaml` and holds the agent jobs
that start work nobody asked for by hand. It runs on every merge to master and
once an hour (`schedule`), so a round that is due, or a tracker task marked
ready, does not wait for the next merge. The jobs are `plan-next-task` (Project Manager),
`plan-release-task` (Task Planning), `doc-qa`
(Quality Assurance), `defect-hunt`, `flaky-qa`, `coverage-qa`, `consolidation-qa`,
`concept-qa`, `generalization-qa`, `performance-qa`, `pdsl-qa`, `qa-retrospective`, `backlog-triage`, `security-qa`, `autonomy-qa`, `post-merge-sweep` and `stalled-pr`. The `plan-next-task`, `doc-qa` and `defect-hunt`
jobs were separate workflows with byte-identical triggers; merging them keeps the
Actions sidebar navigable without changing what any of them does, and each job
added since — `plan-release-task` among them — lands here for the same reason.

Every job first asks the controller whether it accepts automated jobs
(`tools/ci/automated-intake.sh`, `GET /api/config/accept-automated-jobs`), and
runs its cadence gate only when the answer is yes. A round creates its branch
and workstream before it submits its agent job, so with intake closed — by
hand, or by the deploy workflow while it drains — the refused submission used
to leave an orphaned branch and workstream behind, and the orphaned branch
then held off the next round for the 24-hour grace window. The check fails
closed, and `force` does not lift it: reopen intake instead. No step before
the gate may push a branch, register or archive a workstream, or submit a job;
`tools/tests/test_automated_intake.py` checks that, and that every job's
summary reports the intake answer so a closed intake does not read as a round
in progress. The check is a snapshot, not a reservation: intake closed in the
seconds between it and the round's submission still orphans that round. Closing
the window needs a controller-side reservation that the round takes before it
creates its branch; until one exists, this check removes the common case (a
round that starts while intake is already closed).

The fifteen QA-style jobs (`doc-qa`, `defect-hunt`, `flaky-qa`, `coverage-qa`,
`consolidation-qa`, `concept-qa`, `generalization-qa`, `performance-qa`, `pdsl-qa`, `qa-retrospective`, `backlog-triage`, `security-qa`, `autonomy-qa`, `post-merge-sweep`, `stalled-pr`) share a shape:
`tools/ci/qa-cadence.sh` decides whether to run from the job's own
`BRANCH_PREFIX` (`qa/docs-`, `qa/defect-`, `qa/flaky-`, `qa/coverage-`, `qa/consolidate-`,
`qa/concept-`, `qa/generalize-`, `qa/performance-`, `qa/pdsl-`, `qa/retro-`, `qa/backlog-triage-`, `qa/security-`, `qa/autonomy-`, `qa/post-merge-sweep-`, `qa/stalled-pr-`), `tools/ci/archive-stale-workstreams.sh` retires
the previous rounds, then a branch is created, a prompt built from
`tools/ci/prompts/`, a workstream registered, and a coding-agent job submitted with
`AUTO_CREATE_PR`. A new QA job follows that sequence; it does not need new
cadence logic.

**A round branch that never carried a commit does not outlive the next round.**
A round that finds nothing commits nothing and opens no PR, and a tracker-only
round (`backlog-triage`) never commits, so each such run would leave its pushed
branch behind for good. Once a gated (not forced) round has pushed its own
branch, the `Delete previous rounds' empty branches` step runs
`tools/ci/retire-empty-round-branches.sh`, which deletes every earlier branch of
the round's prefix whose tip the default branch already contains — a branch with
no commit of its own, so nothing is lost. A branch with a commit the default
branch lacks (an unmerged fix, a PR closed without merging) is kept. It runs
after the new branch is pushed, so the newest branch, the record
`qa-cadence.sh` reads the interval from, always survives.
`tools/tests/test_retire_empty_round_branches.py` runs the script against a real
remote and pins the step's place and guard.

**A workstream exists only for a round that got its job.** Every round, the QA rounds and `plan-next-task` alike,
registers its workstream only after the gate has said the round runs, and
directly before the submission, once everything else in the round has
succeeded. If the submission then fails (intake closed since the check, the
controller refused the job, a transient error), the step
`Retire the workstream of a round that did not start` archives exactly that
round's workstream. It runs `archive-stale-workstreams.sh` with the round's
full timestamped branch name as `BRANCH_PREFIX`. A skipped round therefore
registers nothing, and a failed one leaves no jobless workstream for the next
round's archiver or the retrospective to filter. The pushed branch is kept:
the retire step does not know whether a submission that reported failure was
in fact accepted, and archiving is reversible where deleting a branch is not.
`test_a_round_registers_its_workstream_only_as_it_submits` in
`tools/tests/test_master_agent_dispatch.py` pins the order and the retire
step. `plan-release-task` is the exception: it must register before it claims
its task, so its prompt follows the claim.

That shared shape now lives once, in the reusable `qa-round.yaml`
(`workflow_call`, see "The other reusable workflows" in
[planning-workflows.md](planning-workflows.md)). Every QA job here
except `coverage-qa` is a thin caller of it — `uses:
./.github/workflows/qa-round.yaml` — passing its branch prefix, interval,
prompt and submission settings as inputs, so the intake / cadence / archive /
branch / register / build / submit / summary steps exist in one place and a
consuming repository can adopt a QA round with just a caller job. The per-round
differences travel as inputs: `branch-prefix`, `min-interval-days`,
`ignore-interval` (passed as `${{ github.event.inputs.ignore_interval_<job> ||
'false' }}`), `max-open-prs` (the same literal `MAX_OPEN_PRS` holds, since a
called workflow cannot read the caller's `env`), the `prompt` (a built-in
selector — `defect-hunt`, `doc-qa`, `consolidation`, `flaky-hunt`,
`retrospective` — or a path to the caller's own template), `template-vars`, and
the submission settings (`protect-test-files`, `phase-configs`,
`required-labels`, `enforce-changes`).
`coverage-qa` stays inline: its target selection runs before branch creation and
gates the whole round, it interleaves an exclusion commit with branch creation,
and it needs `actions: read` to reuse master's coverage artifact — none of which
fit the single-job generic shape. The templates of `performance-qa` and
`pdsl-qa` are about this framework's own concerns (Metal, PDSL), so those rounds
call `qa-round.yaml` but pass their own local template by path rather than a
built-in selector; they are not offered to consumers. `concept-qa` and
`generalization-qa` do the same with `concept-alignment.txt` and
`generalization.txt`, whose candidates and examples are this framework's own
types and development machinery. Of the built-in templates
the defect hunt is generalised (its tooling guidance is a selectable
`TEST_RUNNER_FRAGMENT`) and so is the retrospective (its report location,
visibility and finding-landing travel as template variables and `@include`
fragments, so a consumer runs its own retrospective scoped to its own
`REPO_URL`; see the `qa-retrospective` section below); `doc-qa` and
`consolidation` remain this repository's own until a concrete non-Maven consumer
appears.

A new QA job for this repository adds a caller of `qa-round.yaml` (or, for a
coverage-shaped round, a new inline job); either way it still gets its own
`concurrency` group, its `agent` selector, and its `ignore_interval_*` dispatch
input.

Each QA job's `MIN_INTERVAL_DAYS` is 1 (`backlog-triage`, `stalled-pr`), 2 (`defect-hunt`,
`coverage-qa`, `consolidation-qa`, `performance-qa`), 3 (`post-merge-sweep`), 5 (`doc-qa`, `concept-qa`,
`generalization-qa`, `pdsl-qa`), 7 (`flaky-qa`, `qa-retrospective`, `security-qa`) or 8 (`autonomy-qa`). Every one of
them also has its own boolean `workflow_dispatch` input,
`ignore_interval_<job>` (`docs`, `defect_hunt`, `flaky`, `coverage`, `consolidation`,
`concept`, `generalization`, `performance`, `pdsl`, `retrospective`, `backlog_triage`, `security`, `autonomy`, `defect_sweep`, `stalled_pr`), passed to `qa-cadence.sh` as `IGNORE_INTERVAL`. It lifts
only the interval: a round still in progress holds it off either way — a PR from
the job's previous round is still open, or (via `PR_GRACE_HOURS`, set to 24 on
every QA gate) its branch is younger than that window and has not opened one yet.
Those two checks run before the interval, so they also stop the `Archive previous
rounds` step from retiring a round whose agent is still working. `force` lifts
all three — so, as on the planning jobs, each QA `Archive previous rounds` step
also carries `reason != 'forced'`: a forced dispatch skips the in-progress
checks, so it archives nothing rather than retiring a live round beside the one
it starts. A new QA job gets its own `ignore_interval_*` input, sets
`PR_GRACE_HOURS`, and guards its archive step against the forced reason;
`tools/tests/test_master_agent_dispatch.py` checks all three.

**Two admission policies, one per kind of round.** They are deliberately
different, and both limits are defined once, as the workflow-level `env` of
`master-agent-dispatch.yaml`.

- **A QA round is scheduled, and bounded by the open pull requests.** It starts
  when the time since the last round of its kind says another is due
  (`MIN_INTERVAL_DAYS`), unless more than `MAX_OPEN_PRS` pull requests of any
  kind are open against master (14: a round may start with fourteen open). A
  QA round is work nobody asked for, so it yields to the reviewer's queue. The
  limit is an admission check, not a hard ceiling. Each QA job has its own
  concurrency group, so the rounds one run evaluates all read the same count,
  and a round's pull request opens only when its agent finishes, so several
  rounds can pass it together and the open count can go past fifteen. They
  cannot share one group to serialize the count: GitHub keeps only one pending
  job per concurrency group and would drop every other round of that run. The QA gates turn on
  `qa-cadence.sh`'s backlog condition with `CHECK_BACKLOG: "true"`, which runs
  `tools/ci/open-pr-backlog.sh` after the round and interval checks and reports
  `backlog-full` (or `backlog-query-failed`, read as full). A caller of
  `qa-round.yaml` passes the same number as `max-open-prs`, since a called
  workflow cannot read the caller's `env`. The count covers open pull requests
  only: a round whose agent has not opened its own yet is not in it.
- **A planning round is always on, and bounded by the `project/` branches in
  progress.** It starts whenever there is something to plan, and one run starts
  as many rounds as the limit leaves room for. The limit is
  `MAX_PROJECT_BRANCHES` (5) branches under `project/` in progress, counted by
  `qa-cadence.sh` on the family prefix `project/`: a branch counts while it is
  younger than `PR_GRACE_HOURS` (24), and after that only while its pull
  request is open, so an older branch with no open pull request is abandoned
  and frees its place. That one count covers the task rounds (`project/task-`)
  and the planning round (`project/plan-`), since both are work picked up
  automatically. The open pull requests of other kinds do not hold a planning
  round off: a task someone marked ready should not wait behind QA rounds and
  hand-opened work. `plan-release-task` passes the limit as `max-rounds`.

No job sets a limit of its own; `tools/tests/test_master_agent_dispatch.py`
checks that, and that neither planning job runs `open-pr-backlog.sh`.

`MAX_OPEN_PRS` is the reviewer's capacity, set by the owner. It is **not** a
count of QA rounds, so adding a round does not raise it. `flaky-qa`,
`concept-qa`, `generalization-qa`, `backlog-triage`, `security-qa`, `autonomy-qa`,
`post-merge-sweep` and `stalled-pr` are **pilots**: each is gated by the shared value like every QA round.
`test_the_flaky_pilot_does_not_raise_the_open_pr_limit`,
`test_the_concept_pilot_does_not_raise_the_open_pr_limit`,
`test_the_generalization_pilot_does_not_raise_the_open_pr_limit`,
`test_the_backlog_triage_pilot_does_not_raise_the_open_pr_limit`,
`test_the_security_pilot_does_not_raise_the_open_pr_limit` (which read the
pilots from the test file's `_PILOTS` list) and
`test_the_autonomy_pilot_does_not_raise_the_open_pr_limit` (in
`tools/tests/test_autonomy_qa_dispatch.py`, with the autonomy round's other
checks) pin the value, so it changes on purpose.

`plan-next-task` keeps **exactly one** planning round open, because every round
rewrites the single `docs/plans/MANAGER_LOG.md` and two open at once cannot both
merge. It runs `qa-cadence.sh` from a step-level env (so the QA-job checks do
not claim it) with `BRANCH_PREFIX=project/plan-`, `MIN_INTERVAL_DAYS=0` and
`PR_GRACE_HOURS=24`: an open `project/plan-*` PR, or a `project/plan-*` branch
younger than 24 hours that has never had a PR, means a round is in progress.
The grace window is load-bearing: the agent opens its PR only when it finishes,
so without it a merge landing mid-round started a second round beside the first
(two planning rounds once ran side by side this way, minutes apart). Only when no round is in progress does the job run the gate a
second time, on the family prefix `project/` with `MAX_PROJECT_BRANCHES`, so a
planning round takes one of the same places the task rounds do. `force`
bypasses both checks.

Like the QA rounds, both planning jobs retire earlier rounds with
`tools/ci/archive-stale-workstreams.sh` (their own prefix only) once the gate
has decided a round may start. For `plan-next-task` that is exactly when every
earlier round has been merged, closed or abandoned. `plan-release-task` allows
several rounds at once, so its gate lists the rounds it counted as in progress
(`live`) and the archive step keeps them (`KEEP_BRANCHES`). A forced run
archives nothing, since it skipped the gate's checks and an approved plan may
still be being implemented on its workstream.

`plan-release-task` plans the next ready tracker task of the release master is
building (`Common <root pom.xml version>`), beside the free-form round rather
than instead of it. It has no steps of its own: it calls the reusable
`task-planning.yaml` (see below), the same workflow other repositories call for
their own tracker projects, so what is described here is that workflow's job. It is gated two ways, in order: fewer
than `max-rounds` `project/` branches in progress (`qa-cadence.sh` on the family
prefix, same settings as above plus `MAX_ROUNDS`; a round lasts from its plan
until its PR is merged or closed, so an approved plan being implemented holds a
place), and a claimable task (`tools/ci/tracker-claimable.sh`, which asks the
controller's `GET /api/tracker/claimable` and fails closed). With nothing
claimable no branch, workstream or agent job is created. `force` skips the first
gate, for one round, never the second.

The workflow has two jobs. `gate` creates nothing: it counts the free places
and the claimable tasks and publishes the smaller as the number of rounds to
start. `plan` then runs once per round, as a matrix with `max-parallel: 1`, and
each round repeats the checks for itself, so it sees the branch the round
before it created and the limit holds however many rounds a run starts. `plan`
carries no concurrency group of its own, because a group on a matrix job would
cancel its own waiting rounds; the **caller's** job carries it
(`plan-release-task` uses `project-branches`), and that is what keeps two runs from
counting the same places. `plan-next-task` counts the same `project/` branches,
so it carries the same group: with a group each, both jobs of one run could see
the same free place and both take it. Sharing it costs only ordering — while one
job runs the other waits, and GitHub drops a waiting job when a later run's job
queues behind it, which is harmless because that later run evaluates its gates
afresh. A consuming repository's caller must do the same. The
round's workstream is registered with no tracker role;
CI then claims the task for it (`tools/ci/tracker-claim.sh`, the controller's
`POST /api/tracker/claim`, which links the task to the workstream and fails
closed). That link is what lets the agent update its own task; anything else
it finds it files with `tracker_create_task`, which lands in the backlog. The
claimed task's text is written to a file under `$RUNNER_TEMP` (never to
`$GITHUB_OUTPUT`) and rendered into the prompt, so the agent is told its task
rather than claiming one. When another round took the last task between the
claimable check and the claim, nothing is submitted and the new branch is
deleted again, since an unused `project/task-*` branch would read as a round in
progress for `PR_GRACE_HOURS`. The agent plans only its task and never writes
`docs/plans/MANAGER_LOG.md`.

Every job runs on `ubuntu-latest`. None of them builds the Java reactor or runs
its tests. The one job that runs any tests is `coverage-qa`: it runs the Python
suites under coverage.py (seconds; the consult evals are not among them, see
"What the `python-evals` job covers" in [analysis-jobs.md](analysis-jobs.md)) and reuses master's `merged-coverage-report`
artifact for Java. Its Maven recompute path (`fetch-latest-coverage.sh`) is
switched off with `ALLOW_RECOMPUTE=false`, so a missing artifact fails the step
and names the fix (a fresh master "Build and Test" run) instead of running the
full suite on a hosted runner. Otherwise the jobs
read git and the GitHub API, push a branch, and call the controller through its
Cloudflare Access tunnel (`vars.FLOWTREE_CONTROLLER_URL` plus the
`FLOWTREE_CF_ACCESS_CLIENT_ID` / `FLOWTREE_CF_ACCESS_CLIENT_SECRET` service
token), the same way `auto-resolve-submit.yaml` does. They formerly ran on the
self-hosted macOS `ar-ci` fleet and addressed the controller by LAN hostname,
which bought nothing and competed with the test lanes for runners. Do not add a
`CONTROLLER_HOST` fallback or a self-hosted label back;
`tools/tests/test_master_agent_dispatch.py` pins both.

`performance-qa` is the one round whose result depends on the machine the
*agent* runs on, not just the runner that submits it. Its measurements are only
meaningful with Metal available, so its workstream is registered with
`REQUIRED_LABELS_JSON='{"platform": "macos"}'` and its submission carries the
same `REQUIRED_LABELS` (both matched against the Node's auto-detected `platform`
label). The workstream's labels are the ones that matter for every job after the
first — a PR follow-up or a fix for a failing check is submitted with no labels
of its own, and without them it once landed on a Node with no Metal. The
submission also pins the primary phase to `claude/opus` at `effort: max`. The
`runs-on` label of the workflow job says nothing about where the agent executes;
the labels do. Keep all three in place when copying this job.

`pdsl-qa` is the round that moves compute-pipeline structure out of Java and
into `.pdsl` assets (`tools/ci/prompts/pdsl-migration.txt`). It carries the same
`claude/opus` at `effort: max` pin as `performance-qa`, because its central
judgment — whether a candidate is a basic building block that Java should keep
defining or a composition that belongs in the asset — is exactly the one a
model under-thinks, and the under-thought answer (register a primitive that
wraps the Java class, write a one-line asset that calls it) passes every
mechanical check while migrating nothing. Removing a thin PDSL-loading wrapper
— a class that only names `.pdsl` files, creates weights and maps parameters onto
the asset's string keys — is a valid migration for the round too; its prompt says
how to recognise one and which are worth keeping, and strongly encourages adding
the general PDSL-layer helper (load and build in one call, bind a weights source
to declared parameters by name, take config and shapes from the declarations)
whose absence is likely why earlier rounds left the wrappers in place. It carries
no `REQUIRED_LABELS`:
parity between the Java assembly and the asset is a correctness property, not a
measurement, and the merged tests run on every backend the pipeline covers.

`qa-retrospective` is the round that looks back at the others: it surveys the
repository's recent automated work and proposes, with evidence, how the agent
harness and the QA jobs should improve — it only proposes. It is a **built-in
`qa-round.yaml` template** (`prompt: retrospective`), generalised with template
variables so each consuming repository runs its own, scoped to its own
`REPO_URL` and written into its own tree, rather than passing a Common-specific
template by path. This caller sets `template-vars` `REVIEW_SINCE` and
`QA_PREFIXES` and leaves the rest at the built-in defaults, which describe this
public, framework-owned repository: `REPORT_DIR` is `docs/qa/retrospectives`,
`VISIBILITY_FRAGMENT` is the public rule (name no private product), and
`FINDINGS_FRAGMENT` lands findings on `ci/qa-…`/ordinary/person-only branches. A
private consumer overrides those through its own `template-vars` (the private
visibility fragment, the consumer finding-landing fragment, and
`FRAMEWORK_TRACKER_PROJECT` so harness findings are filed as tracker tasks it
can land rather than edits it cannot); the adoption example is in the header of
`.github/workflows/qa-round.yaml`. The privacy rule is unchanged for every
caller: a retrospective never reads, quotes or counts another repository, so
each repository's history stays private to it. ar-manager enforces the
workspace half of that for every job: a job's token is scoped to its
workstream's workspace, and a read tool given a `repo_url` (`workstream_context`,
`memory_recall`, `memory_namespaces`, `consult`, and `memory_store` for writes)
refuses a repository, or a branch of one, that no workstream in that workspace
owns (`_require_repo_in_scope` in `tools/mcp/manager/workspace_map.py`); a
scoped `memory_recall` or `memory_namespaces` call that names neither a
repository nor a workstream and asks for `scope="all"` is refused for the same
reason, since memories carry no workspace to filter on. Within the workspace
the repository rule is still the prompt's. Static and interactive tokens are
unscoped and unaffected. Its output is
docs-only (a report under `docs/qa/retrospectives/` and a row in that
directory's ledger), so `PROTECT_TEST_FILES` costs nothing. That scope is the
prompt's contract, not a harness restriction — no submission setting confines a
job to a path; the CI-file lock and the test lock bound the worst edits, and
the rest is caught in review of the PR `AUTO_CREATE_PR` opens. What *is* a
harness setting is `ENFORCE_CHANGES: "true"` with `MAX_ENFORCE_CHANGES_RETRIES: "0"`.
The round's contract is to leave a report on disk. `enforceChanges` re-runs a job
that left no change, up to its re-run cap, and once the cap is spent with
nothing committed `CodingAgentJobEvent.statusFor` reports `DEGRADED` rather than
SUCCESS. A run that surveyed, recorded memories and committed nothing is
therefore visible instead of reading as a green run. The cap is 0 because a
re-run is a fresh `opus`/`max` session that re-surveys from scratch, and with
the report written first an empty tree means something a re-run of the same
prompt would not fix. The prompt's other half of the same fix has the agent write
the skeleton report and ledger row *first*, before the expensive survey, so a
run that stalls still leaves a reviewable artifact. It pins the primary
phase to `claude/opus` at `effort: max` for the same reason as `performance-qa`
and `pdsl-qa` — the judgment is synthesis across many workstreams, jobs and
PRs, the kind a model under-thinks — and carries no `REQUIRED_LABELS`, since it
reads tools and writes markdown and needs no Metal. Its survey window
(`REVIEW_SINCE`, 14 days) is wider than its 7-day cadence so most activity is
looked at twice across runs, which is how it tells whether an earlier proposal
was acted on. `ci/qa-…` is the branch convention for a pipeline-subject QA
follow-up a person opens from an accepted proposal; it is one of the prefixes
the survey covers (`QA_PREFIXES`), and a person — never a job — creates it.

`flaky-qa` is the pilot nondeterministic-test hunt
(`tools/ci/prompts/flaky-hunt.txt`). It starts from the flakes CI has already
observed — a test that failed in one attempt of a "Build and Test" run and
passed in a later attempt of the same commit (which `rerun-flaky-tests.sh`
surfaces) is a confirmed flake, on a known lane, with its failure output
recorded. `tools/ci/collect-observed-flakes.py` collects those into the prompt's
leads section (through `qa-round.yaml`'s `leads-script` input, run before the
prompt is built), and the round reproduces a flake on a lane this host can run or
diagnoses one it cannot (CUDA, OpenCL) from the recorded failure output; on a
finding it fixes the source of the nondeterminism in
production or test-helper code, or — when the cause is out of scope — files a
follow-up with `tracker_create_task` carrying the evidence, the same routing the
general review uses. It never ends with a bare "could not reproduce". Several
things set it apart. Its `MIN_INTERVAL_DAYS` is 7, tied with `qa-retrospective`
for the longest of any round, because it is a pilot rather than a full cadence job. It is gated by the shared
`MAX_OPEN_PRS` like every QA round (see "Two admission policies" above). Its
prompt keeps it inside the repository's test-execution limits: named, bounded
selections through the MCP test runner only, each with an explicit timeout,
repeating a small selection rather than widening it, never a module or full
suite or `AR_TEST_GROUP`/`AR_TEST_GROUPS`, and never oversubscribing the host to
force a failure (a round was once killed with exit 137 doing that). And
`PROTECT_TEST_FILES` stays
`"true"`: the test that reveals a flake is the specification, so the round fixes
the production/helper cause or files a follow-up rather than weakening the test
— it carries no `ENFORCE_CHANGES`, since an honestly empty-handed round is a
valid outcome, and pins the primary phase to `claude/opus` like the defect hunt,
telling a real flake from a deterministic failure being judgment, not mechanism.
Like `performance-qa` it carries `REQUIRED_LABELS`/`REQUIRED_LABELS_JSON`
pinning the submission and every later job on the workstream to a macOS Node, so
the Metal and native lanes its observed flakes come from are reproducible; its
caller grants the `actions: read` the collection step needs (a reusable
workflow's token is the caller's), which `qa-round.yaml` passes through because
it declares no narrowing permissions block of its own.

`concept-qa` is the pilot concept-alignment round
(`tools/ci/prompts/concept-alignment.txt`). It looks for a type that represents
an existing abstraction's concept without extending it — an orphaned interface
that extends only `*Features` mixins while an existing contract declares the
same members under other names, a parallel host-valued/producer-valued
hierarchy, a missing specialization or generalization, a marker interface with
no members — and closes one gap per round: it maps the candidate family's whole
hierarchy, states the alignment as an "is-a" claim checked member by member and
against the poms in both directions (no new dependency, no new module), makes
the type extend the existing contract with every caller updated and behavior
unchanged, adds one test that uses the type through its new supertype, and
records the relationship in the javadoc of both types and in
`docs/internals/concept-map.md` (creating that map, and its `llms.txt` entry, on
the first run that finds it absent). Every further alignment it notices is
filed with `tracker_create_task` rather than made. It only aligns new or
orphaned types onto existing contracts: renaming a member of a long-established
interface is filed as a task for a person to approve. `instanceof` bridges
between the hierarchies and adapter/converter classes are prohibited, as are
new modules, `pom.xml` edits and weakened tests. Like `flaky-qa` it is a
**pilot**, gated by the shared `MAX_OPEN_PRS` (see "Two admission policies"
above). Its `MIN_INTERVAL_DAYS` is 5, because an alignment is slower to review
than a defect fix. `PROTECT_TEST_FILES` is `"true"`, since a realignment must not
change what existing tests assert; it pins the primary phase to `claude/opus`
like `consolidation-qa`, deciding whether one type really is another being
judgment; and it carries no `ENFORCE_CHANGES` (a round that rejects every
candidate with reasons is a valid result) and no `REQUIRED_LABELS` (it needs no
Metal). Its template is this repository's own, passed by path.

`generalization-qa` is the pilot generalization round
(`tools/ci/prompts/generalization.txt`). It takes one development capability
that works today only for `common` — a FlowTree feature, an agent hook, a CI
gate or labeler, an ar-manager/consult/memory tool, a prompt template, a build
validator — and makes it usable by another repository that adopts the pipeline
(the private products that build on the platform, or any registered consumer),
by lifting what couples it to `common` (a hard-coded path, module name, Maven
assumption, repository name or branch prefix) to a consumer-supplied input whose
default is `common`'s current value, with `common`'s behavior preserved exactly.
The generalizations already done are its model: `goal-decomposition.yaml`,
`task-planning.yaml` and `qa-round.yaml` as reusable `workflow_call` workflows,
and the retrospective round parameterised by template variables and `@include`
fragments. One decisive constraint shapes the round: its branch is a
`qa/generalize-…` branch, not a `ci/…` one, so the CI-file lock and the harness
file stager drop any edit it makes under `.github/workflows/`, `.github/actions/`,
`.claude/hooks/` or `tools/ci/` (the latter including `tools/ci/prompts/` and
`tools/ci/agent-protection/`). A capability living under a locked path is
therefore captured as a `docs/plans/` plan plus a `tracker_create_task` follow-up
for a person to land on a `ci/…` branch, never edited in place; a capability
outside the locked paths (under `flowtree/`, `tools/mcp/`, `docs/`) is freed
directly with a test through the new general path and docs for the seam. Like
`flaky-qa` and `concept-qa` it is a **pilot**, gated by the shared `MAX_OPEN_PRS`
(see "Two admission policies" above), so it does not raise the open-PR limit. Its
`MIN_INTERVAL_DAYS` is 5, as a generalization is slower to review than a defect
fix. `PROTECT_TEST_FILES` is `"true"`, since a behavior-preserving generalization
must not change what an existing test asserts; it pins the primary phase to
`claude/opus` at `effort: max` like the retrospective, because spotting the
coupling and choosing the smallest freeing change is synthesis a model
under-thinks; and it carries no `ENFORCE_CHANGES` (an honest account of rejected
candidates is a valid result) and no `REQUIRED_LABELS` (it needs no Metal).

`backlog-triage` is the pilot backlog-triage round
(`tools/ci/prompts/backlog-triage.txt`). The backlog is where every round files
its out-of-scope work and nothing processes it, so it grows without bound:
duplicates pile up, already-fixed tasks stay open, and the failures that block
master are lost among the rest. The round is **tracker-only and reversible**: it
folds duplicate tasks into their oldest with `tracker_add_artifact` (never
closing), closes an already-fixed task only behind an evidence gate (below),
lists every other already-fixed candidate against `origin/master` with its
fixing commit for a person to close, raises the priority of master-blocking and
recurring tasks — giving a master blocker the active release and the `ready`
stage through the shared `raise-master-blocking.txt` fragment the master-fix
round also uses — turns review comments left unresolved on recently merged pull
requests into backlog tasks, and posts a ranked shortlist with `send_message`.
That review-comment step covers every pull request merged into the base branch in
a look-back window derived from the round's interval rather than hard-coded:
`qa-round.yaml` passes `min-interval-days` to `build-qa-round-prompt.sh` as
`MIN_INTERVAL_DAYS`, and the builder, when the round runs, substitutes
`${LOOKBACK_DAYS}` (1.5× the interval rounded up, always at least a day longer
than it — two days for this daily round, so a late run still overlaps the last
one) and `${LOOKBACK_SINCE}` (the window's UTC start). Neither can be set through
`template-vars`, and a template naming them without an interval fails the build.
The round lists the merged pull requests from the base branch's first-parent
history, reads every review thread (resolved ones included), review body and
conversation comment, files a task for each concern that no reply and no merged
code addressed — after checking for an existing open task on the same concern, so
overlapping windows do not file duplicates — and reports the pull requests it
looked at, the tasks it filed and the comments it dismissed, with the reason.

The round's close authority is evidence-gated (the prompt's "Closing an
already-fixed task" section). It may close a task only when it can cite all of:
the specific fixing commit, by full SHA, confirmed on master with
`git merge-base --is-ancestor` and verified by reading the code at that commit
(a matching commit title is not evidence, and the change must still stand on
master: the round diffs the fixed paths between that commit and master and reads
every later commit that touched them, failing the gate on any revert or rewrite
of the fixed code); for a task that names a test (a Java class or
`Class#method`, or a Python test file, pytest node id, unittest id or `test_*`
function, named in its title, description or any of its artifacts), a completed master "Build and Test" run whose head is that commit or
descends from it and whose job logs show that test ran and passed — every test
in it, when the task names a whole class or file, read across every job and
matrix shard that runs it (a green run that skipped or never selected the test
does not count, and one shard does not vouch for another); and a closing note
naming both — one test sentence per named test — written in the same
`tracker_update_task` call that sets `status` to `closed`, as a first line
`Closed by backlog triage: <UTC date>. ...` prefixed to the unchanged
description, and repeated as a `comment` artifact so the record survives an edit
to the description. The round re-reads the task and its artifacts just before
closing, so a person's change since its first read wins: a reopen stops the
close, and a changed scope (a new requirement, a newly named test) sends the
round back through the commit and run gates for that scope. The note makes each
closure reviewable on the task itself, and reopening the task reverses it. A task
that was closed before and is open again was reopened by someone and is never
closed again by the round. The round tells from the task's `first_closed_at`
field, which the tracker sets on a task's first closure and which no tracker call
can clear or change (unlike the description, which can be edited, and artifacts,
which can be deleted); a closing note in the description or artifacts also counts.
Against a tracker whose task records lack that field, the round closes nothing.
The close itself is conditional: `tracker_update_task` holds an agent's close to
the task's `status` and `revision` (every update of a task increments it), and
the tracker checks them and writes in one atomic step, so a reopen that lands
after the record was read refuses the close instead of being overwritten. The
round can pass the `revision` of its own re-read as `expected_revision`; without
it the tool uses the record it reads at the start of the call. Nothing else is closed: not a
stale-looking task, not a duplicate. The round never declines a task, never
promotes a non-blocking one to `ready`, and leaves any candidate it is unsure of
open and on the shortlist. Its `send_message` summary opens with every closure
and its evidence (commit, what it changed, and the run and jobs for a named
test), or "no tasks closed". Its workstream holds the `planner` role (it edits
tasks it does not own), scoped to this repository's own tracker project. It
changes no files, so a run that commits nothing settles like a defect hunt with
no finding — no pull request, no loop, no `ci: needs attention` — which is why
it carries no `ENFORCE_CHANGES` and no `REQUIRED_LABELS`. Its empty branch is deleted by the
next round (see "A round branch that never carried a commit" above), so the
daily runs do not accumulate branches. Like `flaky-qa`, `concept-qa` and
`generalization-qa` it is a **pilot**, gated by the shared `MAX_OPEN_PRS`. Its
`MIN_INTERVAL_DAYS` is 1, because the backlog grows every day. Its template is
this repository's own, passed by path.

`security-qa` is the pilot security-review round
(`tools/ci/prompts/security-review.txt`). None of the other rounds looks for
*security* problems on purpose, so this one does: it takes ONE bounded security
area per run (shell/process execution, path traversal, deserialization,
authorization, secrets handling, GitHub Actions posture, dependency audit, or the
agent-harness guardrails themselves) and goes deep, rotating across runs so the
whole surface is covered over weeks. Its deliverable is a fix and a regression
test that asserts the safe behaviour, never an exploit; a graceful decline of an
item outside what the agent may help with is a first-class outcome, and an honest
"this area is sound" is a real result. Like `flaky-qa`, `concept-qa`,
`generalization-qa` and `backlog-triage` it is a **pilot**, gated by the shared
`MAX_OPEN_PRS`. Its `MIN_INTERVAL_DAYS` is 7, tied with `flaky-qa` and the
retrospective for the longest, because a security finding needs careful human
triage and findings must not pile up faster than the owner can review and (for
sensitive ones) handle them privately. It pins `claude/opus` at `effort: max`, as
`generalization-qa`/`performance-qa`/`pdsl-qa` do — security reasoning (is this
reachable? what is the real impact? is this input trusted?) is the synthesis a
model under-thinks at lower effort — and keeps the test lock on, since a fix adds
a regression test and must not weaken what existing tests assert. It files
findings as ordinary backlog tracker tasks with `tracker_create_task`, which needs
no tracker role (the same way `concept-qa` and `generalization-qa` file their
out-of-scope follow-ups), so unlike `backlog-triage` it grants **no**
`tracker-capabilities`. Where a finding's detail may be described is data, not a
prompt rewrite: the caller selects the public findings fragment
(`security-findings-public.txt`) through a `SECURITY_FINDINGS_FRAGMENT`
template-var, the way the retrospective selects its visibility fragment, so a
private consumer would select `security-findings-private.txt` instead. It carries
no `ENFORCE_CHANGES` (an honestly empty-handed round is valid) and no
`REQUIRED_LABELS` (it reads and fixes code, needing no Metal). Its template is this
repository's own, passed by path and read as data, not offered as a built-in
selector.

`autonomy-qa` is the pilot agent-autonomy round
(`tools/ci/prompts/agent-autonomy.txt`). FlowTree exists so that agents can
allocate compute for themselves — choosing the kind of Node their work needs,
waking after review or CI, handing off to another workstream when a task
closes — yet a person still makes most of those decisions by hand. Each round
reads the vision document, `docs/internals/flowtree-agent-autonomy.md` (the
owner's sketch of the best case and a ladder of examples from simple to
ambitious), and the earlier rounds' reports; demonstrates the previous round's
improvement against the live controller once it has merged and been deployed;
reviews the recent activity for allocation work people still do; checks the open
plans and pull requests so it does not duplicate them; and picks exactly **one**
improvement, implements and tests it, writes down how to demonstrate it, files
follow-ups for the runners-up and extends the vision document. Its dated report
(`AUTONOMY-<YYYYMMDD-HHMMSS>.md`, named by its branch's timestamp so two
rounds started on one day do not collide) and ledger row go under
`docs/qa/retrospectives/autonomy/`, inside a plan directory, so a report may cite
the job ids it rests on while the vision document stays free of them. Its
`MIN_INTERVAL_DAYS` is 8, the longest of any round: an improvement is
demonstrated only after it merges and deploys, so the rounds must not out-run
review and deployment. GitHub cron cannot say "every 8 days", and no round uses
cron for its interval: the workflow is evaluated hourly and on every merge, and
`qa-cadence.sh` starts a round only when the newest `qa/autonomy-` branch is at
least 8 days old. A late round therefore moves the next one later, rather than
firing on a fixed calendar. It never changes which Nodes a Server hosts, never
moves a permission (a tool grant, a token scope, a tracker role, a ceiling), and
never weakens a guard. It pins `claude/opus` at `effort: max`, keeps the test
lock on, and sets `ENFORCE_CHANGES` with a cap of 0 retries, like the
retrospective: every round must at least leave its report and ledger row, so an
empty result is reported DEGRADED without paying for a re-run. It files
follow-ups with `tracker_create_task`, which needs no tracker role, and carries no
`REQUIRED_LABELS`.

`post-merge-sweep` is the pilot post-merge defect sweep (the built-in
`tools/ci/prompts/post-merge-sweep.txt`, selector
`post-merge-sweep`). No other round looks for defects in recently merged
code: the defect hunt is unscoped in time, `doc-qa` reads recent merges only for
documentation drift, and a master-fix round starts from a test that already
fails. Every 3 days it takes the merges since the previous sweep (the head the
previous sweep's memory recorded, or the interval-derived
`${LOOKBACK_DAYS}`/`${LOOKBACK_SINCE}` window when there is none), splits them
into areas, verifies each candidate by a failing reproduction or an exact code
reading, checks the open backlog for an existing task, and files each verified
defect as a backlog task carrying its evidence and the merge that introduced it.
Because the backlog already grows faster than it is triaged, its filing is
bounded: only verified defects, each with a `priority` set from its impact (the
reason it holds the `planner` role), at most ten a sweep with the rest listed in
its summary, and a summary that counts the candidates it rejected and why.
Unverified candidates stay in its memory, never the tracker. It changes no files
(an interest-conflict incident goes to the `incident_report` tool, which writes
none, or into its summary when the tool is unavailable),
so a run commits nothing and opens no pull request; it carries no
`ENFORCE_CHANGES`. It pins `claude/opus` like the defect hunt, and names its
tracker project through the `TRACKER_PROJECT` template-var, which the built-in
requires. `tools/tests/test_post_merge_defect_sweep.py` pins it.

`stalled-pr` is the pilot stalled-pull-request round (the built-in
`tools/ci/prompts/stalled-pr.txt`, selector `stalled-pr`). For every open pull
request labelled `ci: stalled` for a day, or open for a week, it writes one
comment: what blocks the merge (a conflict, failing or unreadable checks,
unanswered review threads, a companion pull request, a pending rescue branch, an
owner-only remediation verdict), what the last passes changed, and the one
decision the pull request needs from a person. Everything but that last sentence
is gathered without an agent by its leads-script, `tools/ci/stalled-pr-digest.py`,
which also leaves out a pull request whose facts have not changed since its last
comment (a fingerprint carried in the comment as a hidden marker, and in the
round's memory). With `require-leads: "true"`, a run whose digest is empty creates
no workstream and submits no job. The caller grants `checks: read` and
`statuses: read` for the digest. It changes no files and pushes nothing. Posting
waits on a tool: ar-manager cannot yet post a top-level pull request comment, so
until it can, the round delivers each comment's text in its summary message and
memory, and its prompt forbids every other route (a review-thread reply, the
description, `gh`). Daily, gated by the shared `MAX_OPEN_PRS` like every round,
which also means it does not run while the backlog is over the limit, when stalls
matter most; a consuming repository may pass a higher `max-open-prs` for it.
`tools/tests/test_stalled_pr_round.py` pins the digest, the `require-leads`
gating and the caller.

Each job carries its **own** `concurrency` group — except the two planning
jobs, which share `project-branches` because they share one limit (see above) —
(`project-branches`, `quality-assurance`, `defect-hunt`, `flaky-qa`, `coverage-qa`, `consolidation-qa`,
`concept-qa`, `generalization-qa`, `performance-qa`, `pdsl-qa`, `qa-retrospective`, `backlog-triage`, `security-qa`, `autonomy-qa`, `post-merge-sweep`, `stalled-pr`, none cancelling in progress), so they serialize
independently rather than queueing behind one another. Workflow-level
concurrency would couple them — do not add one.

A `workflow_dispatch` selects a single job via the `agent` input
(`all` | `project-manager` | `quality-assurance` | `defect-hunt` | `flaky` | `coverage` |
`consolidation` | `concept` | `generalization` | `performance` | `pdsl` | `retrospective` |
`backlog-triage` | `security` | `autonomy` | `defect-sweep` | `stalled-pr`); `force` is passed through to
whichever job runs, and each `ignore_interval_*` input reaches only its own job. Each job's
`if` is written as `github.event_name != 'workflow_dispatch' || ...` so a push
to master runs all of them. Adding a job means adding its selector to that
`options` list as well — a job whose selector is missing can never be dispatched
alone.

`tools/mcp/manager/project_tools.py` dispatches this workflow by filename with
`agent: project-manager` (the `project_create_branch` MCP tool). Renaming the
file or the input breaks that tool — update it in the same change.
`project_create_branch`'s `plan_title`/`plan_content` inputs only ever reach
this job's `plan-next-task` steps (`Create planning branch` /
`Seed plan document`); an operator starting deliberate work on purpose should
prefer `workstream_register`'s `plan_instructions`/`plan_content` parameters
instead (see `tools/mcp/manager/README.md`, "Starting deliberate work") —
`project_create_branch` dispatches the same merge-triggered automation that
maintains the fixed pool of active project branches, which is not the same
thing as starting a specific piece of work.

The policy this reflects: **one workflow per lifecycle event**, with two
deliberate exemptions. (A reusable workflow, such as `goal-decomposition.yaml` or
`task-planning.yaml`, has no lifecycle event of its own — it runs when another workflow calls it — so the
policy does not apply to it.) `workflow_dispatch`-only workflows stay separate because
dispatch inputs are per-workflow and merging them produces one form of mostly
inert fields (`Deploy Controller Stack` is triggered by hand often enough to
earn its own entry on those grounds alone). Privileged triggers stay separate
too — see `Cancel Merged PR Runs` below.

## What the `Master Failure Dispatch` workflow does

Lives in `.github/workflows/master-failure-dispatch.yaml`. A master run is never
retried and `auto-resolve` does not run on master, so this is what sends an
agent after a test failing on master. It fires when a master "Build and Test"
run completes. Its `gate` job runs `tools/ci/collect-master-failures.py
--gate`, which starts a round only when the most recent completed master push
run failed with at least one failing test in a test lane, and that run's commit
contains the merge of the most recent `qa/master-fix-*` pull request. A
cancelled or skipped run is passed over when choosing that run: a later merge
cancels a master run before its tests finish, so such a run says nothing about
master, and counting it would hide the failure of the run still going. The
second condition matters because master runs take hours: after a fix merges,
the newest completed run is often still one that started before it.

The round is a `qa-round` on the `qa/master-fix-` prefix. Its cadence gate
allows one round in progress at a time: an open pull request, or a branch
younger than `grace-hours` without one, holds every further master failure
off. That is the hard cap: never more than one master-fix branch, however many
master runs fail meanwhile. It sets no interval and ignores the open-PR backlog,
because a red master holds up every pull request. The same script is the
round's leads-script, so the prompt (`tools/ci/prompts/master-fix.txt`) starts
from the failing tests and their lanes. The round runs with the test lock on.
Its workstream is granted the `planner` tracker role (`tracker-capabilities:
planner`): the prompt's escalation step raises a master-blocking `backlog` task
linked to no workstream — lifting its priority, moving it to `ready` and
assigning the active release — and editing a task it does not own needs that
role, so the grant is what makes the escalation operative rather than refused.
The grant is scoped to this round; the other QA callers of `qa-round.yaml` pass
no tracker role (`backlog-triage` is one exception, for the same escalation
and its evidence-gated closing of already-fixed tasks; `post-merge-sweep`
is the other, because setting a priority on a task it files needs the role).

Where it runs is decided by the gate too: it prints `required_labels`, which is
`{"platform":"macos"}` when any failing test failed on a Metal lane
(`test-mac`, `test-media-mac`) and empty otherwise. The workflow passes that
value as both `required-labels` (the submission) and `required-labels-json`
(every later job on the round's workstream), so a pinned round stays on macOS
throughout and an unpinned one can be taken by any Node, Linux included. A
failure on a CPU, OpenCL or CUDA lane is no more reproducible on the macOS host,
and pinning it there only queues the round behind the other macOS-pinned
rounds. `METAL_LANES` in the script is kept equal to analysis.yaml's macOS jobs
by `test_collect_master_failures.py`.
