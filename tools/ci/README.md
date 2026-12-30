# AR CI Tools

Scripts used by the GitHub Actions CI pipeline (`.github/workflows/analysis.yaml`)
to build prompts, parse test results, and submit agent jobs to the FlowTree controller.

## Directory Structure

| Directory | Purpose |
|---|---|
| `agent-protection/` | Anti-deception enforcement scripts (test write locks, audit) |
| `coverage/` | Test-coverage automation: target selection, report fetching, assertion density |
| `docker/` | Linux CPU runner fleet (`ar-ci`), Docker Compose |
| `macos/` | macOS GPU runners (`ar-ci`): `tools/bin/fleet macos up [N]` installs them as LaunchDaemons |
| `rocm/` | AMD/ROCm OpenCL runner fleet (`ar-ci-cl`), Docker Compose |
| `cuda/` | NVIDIA CUDA runner fleet (`ar-ci-cuda`), Docker Compose on the host's NVIDIA runtime: `tools/bin/fleet cuda up [N]` |
| `linux/` | A runner on the Linux host itself, under systemd, for work that acts on the host (the `ar-deploy-agent` runner): `tools/bin/fleet linux install --instance deploy-agent-<server>` |
| `monitor/` | Host monitoring tools for CI infrastructure |
| `prompts/` | Prompt builders and templates for agent jobs |

## JDK on Self-Hosted Runners

Self-hosted CI jobs do **not** download a JDK with `actions/setup-java`; the JDK
is baked into each runner's image or host, and every self-hosted job runs the
shared [`select-jdk`](../../.github/actions/select-jdk/action.yml) composite
action as its `Select and verify JDK` step. The action selects the installed JDK
whose major matches the workflow-level `EXPECTED_JDK_MAJOR` in
[`.github/workflows/analysis.yaml`](../../.github/workflows/analysis.yaml) (on
macOS via `/usr/libexec/java_home`, otherwise the image's `JAVA_HOME` or the home
of the `java` on `PATH`), verifies that major robustly — reading the JDK's
`release` metadata or `java.specification.version`, never the first line of
`java -version`, which is the `Picked up _JAVA_OPTIONS:` notice on these runners —
and **exports `JAVA_HOME`** (and prepends its `bin` to `PATH`) so every later
step, the Maven launcher in particular, runs on exactly that JDK rather than
whatever `java_home` would otherwise pick. It fails fast and names the runner
when no JDK of the expected major is installed. Keeping this in one composite
action stops the eight self-hosted lanes' JDK handling from drifting apart.
(Hosted `ubuntu-latest` jobs keep `setup-java`, which serves the JDK from the
hosted image's tool cache; its `java-version` is `${{ env.EXPECTED_JDK_MAJOR }}`,
so the hosted and self-hosted lanes track the same major from the one env value.)

The major version is a single value: `EXPECTED_JDK_MAJOR` in the workflow, the
`JDK_MAJOR` build arg in the Linux images, and the `EXPECTED_JDK_MAJOR` check in
`macos/runner.sh`. A JDK upgrade is that one value plus a rebuild/restart of each
runner. If the `Select and verify JDK` step fails, the runner that ran it has no
JDK of the expected major — rebuild/restart it per its fleet's doc:

| Fleet | Label | How to rebuild/restart for a new JDK |
|---|---|---|
| CPU (Linux) | `ar-ci` | [`docker/README.md`](docker/README.md#jdk-version-baked-into-the-image) — `docker compose build --build-arg JDK_MAJOR=<n>` then `up` |
| GPU (macOS) | `ar-ci` | [`macos/README.md`](macos/README.md#jdk-version) — install the JDK on the host, then `fleet macos stop`/`start` |
| OpenCL (ROCm) | `ar-ci-cl` | [`rocm/README.md`](rocm/README.md#jdk-version-baked-into-the-image) — set `JDK_MAJOR` in `.env`, then `install-runner.sh` |
| CUDA (NVIDIA) | `ar-ci-cuda` | [`cuda/README.md`](cuda/README.md#jdk-version-baked-into-the-shared-image) — reuses the CPU image; set `JDK_MAJOR` in `.env`, then `fleet.sh up` |

## Maven dependency caching

The self-hosted Linux runners (`ar-ci`, `ar-ci-cl`, `ar-ci-cuda`) are **ephemeral
containers**: each job starts from the image with an empty local Maven
repository. Without a cache every job re-resolves the whole plugin and
dependency set from Maven Central — about 800 artifacts per job — and a full
pipeline fans out to ~18 such jobs, so the repeated downloads hit Central's HTTP
429 rate limit and fail the pipeline. (The macOS fleet never had this: it keeps a
persistent `$HOME/.m2-ci/<runner>` on the host, so it is warm after the first
job. GitHub-hosted jobs have no host-mounted cache either; they restore a
deliberately-built GitHub Actions cache instead — see "Hosted (`ubuntu-latest`)
jobs" below.)

Three pieces fix it, and **all of them are safe on today's runners** — nothing
changes until a host is rebuilt/recreated to provide the mount:

1. **A shared `select-maven-repo` composite action**
   ([`.github/actions/select-maven-repo`](../../.github/actions/select-maven-repo/action.yml))
   runs on every self-hosted lane as the `Select Maven repository` step. It
   points `maven.repo.local` at a **per-runner subdirectory** of a persistent,
   shared Maven cache the host mounts at `/opt/ar-maven-cache`, so the plugin and
   dependency set resolved once survives the ephemeral container and is reused by
   every later job on that host. Per-runner subdirectories keep concurrent
   runners from clobbering each other's SNAPSHOT installs (the same reason the
   macOS fleet isolates per runner). **When the mount is absent or not writable,
   the action falls back to the previous behaviour** — `$HOME/.m2-ci/<runner>`, or
   `$HOME/.m2/repository` for the `ar-ci` `test` lane whose `actions/cache` step
   warms that path — so a runner that has not been recreated with the volume
   still builds correctly, only slower. `tools/tests/test_maven_cache.py` pins
   the action and its wiring.

2. **A persistent named volume** mounted at `/opt/ar-maven-cache` on each Linux
   fleet (a `docker compose` volume for `ar-ci`/`ar-ci-cuda`, a podman quadlet
   `Volume=` for `ar-ci-cl`). A named volume auto-creates, inherits the image
   mount point's `runner` ownership (the images `mkdir`/`chown` it) so the
   non-root runner can write, and survives container recreation.

3. **Maven transport retry/backoff** baked into the runner images and the macOS
   runner (`MAVEN_ARGS` with `aether.connector.http.retryHandler.*`), so a
   *remaining* transient 429/5xx/dropped connection is retried with backoff
   instead of failing the job. This is a backstop, not the fix — a warm cache
   makes almost no Central requests in the first place.

### Enabling it on a host (person steps)

CI keeps working before any of this is applied; applying it makes a host's lanes
warm. Per fleet:

| Fleet | Label | How to enable / verify / roll back |
|---|---|---|
| CPU (Linux) | `ar-ci`, `ar-build` | [`docker/README.md`](docker/README.md#maven-dependency-cache) |
| GPU (macOS) | `ar-ci`, `ar-build` | already warm via `$HOME/.m2-ci/<runner>`; nothing to mount (see [`macos/README.md`](macos/README.md#maven-dependency-cache)) |
| OpenCL (ROCm) | `ar-ci-cl`, `ar-build` | [`rocm/README.md`](rocm/README.md#maven-dependency-cache) |
| CUDA (NVIDIA) | `ar-ci-cuda`, `ar-build` | [`cuda/README.md`](cuda/README.md#maven-dependency-cache) |

Every self-hosted fleet also carries the **`ar-build`** label (baked into each
fleet's committed configuration). The FlowTree controller sends the bounded
`build` job to whichever fleet has an idle runner carrying it, keeping machines
busy rather than dedicating one to builds; `build` produces only jars, so it
needs no GPU and no particular architecture, and it falls back to a GitHub-hosted
runner when no fleet is free. The runners are ephemeral and re-register on every
job, so a label added through the GitHub UI or API would not persist — the
committed configuration is the only durable place for it. See "Controller-driven
build-runner selection" in [`docs/ci/analysis-jobs.md`](../../docs/ci/analysis-jobs.md)
for how the runner is chosen, and "Runner monitoring and build-runner selection"
in [`../../flowtree/runtime/README.md`](../../flowtree/runtime/README.md) for the
controller endpoint.

**Correctness guarantees.** A **cold** cache (fresh volume, or none) resolves
everything from Central exactly as before — slower, never wrong. A **stale**
cache is a superset of what a build needs, so extra artifacts are harmless and a
new dependency is fetched on demand. A **poisoned or partial** artifact cannot
persist a broken build: Maven validates checksums, each per-runner subdirectory
is independent so one runner's corruption never reaches another, and the whole
cache is disposable — `docker volume rm <project>_ar-maven-cache` (or `podman
volume rm ar-ci-cl-m2`) forces a clean cold rebuild. The cache is never an input
the build cannot reproduce from Central.

**Optional cold-start seed.** The first job on a brand-new volume is still cold.
To warm it in advance, run one throwaway build on the host (for example `mvn
-q -DskipTests dependency:go-offline` against a checkout, writing into the
volume's per-runner subdirectory), or simply let the first pipeline warm it —
steady state is warm either way.

### Hosted (`ubuntu-latest`) jobs

The GitHub-hosted jobs have no host-mounted cache, so they use a GitHub Actions
cache built on purpose instead of `actions/setup-java`'s `cache: maven`. That
`cache: maven` saved the local repository only on a miss, from whichever hosted
job finished first, and never re-saved it on a hit; the job that won that race
did not run jacoco, so `org.jacoco:jacoco-maven-plugin` was never in the saved
cache and every hosted job that runs `mvn test` (so `jacoco:prepare-agent`)
re-fetched it from Maven Central on every run — 429s and transient "not found"s
followed. Three pieces replace it — the `maven-cache` job and the hosted jobs'
restore wiring in `.github/workflows/analysis.yaml`, the shared composite action,
and `.mvn/maven.config`:

1. **A `maven-cache` job** resolves the full plugin and dependency set every
   hosted job uses — `mvn package -DskipTests` (compiler, error-prone processor
   path, surefire and jacoco, and the `tools` test deps including CPD), plus
   `dependency:go-offline`/`dependency:resolve-plugins` across the reactor, the
   `maven-checkstyle-plugin` (whose pinned Checkstyle library only the
   `checkstyle` job exercises), and the standalone jacoco-cli distribution the
   `analysis` job unzips — and saves it with an explicit `actions/cache/save`
   under a key built from the pom hashes and a manual version prefix
   (`HOSTED_MAVEN_CACHE_VERSION`), with a `restore-keys` fallback so a pom change
   starts from the previous cache rather than from empty. It warms best-effort
   and nothing depends on it: it maintains the cache for subsequent runs rather
   than sitting on the critical path. It saves only after a warm that completed:
   a cache key is immutable, so a partial repository saved under the exact key
   would make every later run skip warming while consumers re-download what it
   lacks. A failed warm leaves the key unclaimed, and the next run restores the
   previous cache through `restore-keys` and warms again. It warms through
   `package` rather than `test-compile` because `studio/compose` unpacks
   `engine/ml`'s `proto`-classified artifact in `generate-sources`, and that
   artifact is attached at `ml`'s package phase — so `test-compile` leaves the
   reactor dependency unpackaged and the unpack fails deterministically
   (MDEP-98). `package` does not `install`, so `build` is still the only job
   that installs the shared artifacts.

2. **The shared `restore-maven-cache` composite action**
   ([`.github/actions/restore-maven-cache`](../../.github/actions/restore-maven-cache/action.yml))
   runs on every hosted Maven job as the `Restore Maven dependencies` step. It
   restores **read-only** (`actions/cache/restore`, never the combined action),
   so no consumer job can re-save a partial repository the way `cache: maven`
   did. It excludes `org/almostrealism` — the project's own artifacts come from
   `build`'s `maven-installed-artifacts`, not this cache. The `maven-cache` job
   restores through the same action and then saves under the exact key the
   action reports (`cache-primary-key`), so the save and restore keys cannot
   drift.

3. **Maven transport retry/backoff in [`.mvn/maven.config`](../../.mvn/maven.config)**
   — the same `aether.connector.http.retryHandler.*` settings the self-hosted
   images bake into `MAVEN_ARGS` — so a *remaining* 429/503/dropped connection
   on a cache miss is retried rather than failing the job. These fire only on a
   transient transport error, so a warm build (local or CI) makes no extra
   requests and is unaffected. `maven.config` applies to every `mvn` the repo
   runs; it holds only `-D` flags (Maven parses the file as arguments, so a `#`
   comment line would be read as a bogus goal).

**Correctness.** A cold or missing cache resolves everything from Central as
before — slower, never wrong. A cache missing one artifact fetches that artifact
from the network (with the retry above), it does not fail. GitHub scopes caches
by branch — a PR run reads its own branch's cache and the default branch's, but
not another PR's — so master runs keep a complete cache that every PR restores;
a pom change on a PR falls back to master's cache plus the network for the delta.
The cached repository is a fraction of GitHub's 10 GB per-repo cache budget and
is evicted by GitHub's own LRU (and after 7 days unused), so no manual pruning is
needed; bump `HOSTED_MAVEN_CACHE_VERSION` to invalidate it deliberately.

The runners' Maven is 3.9.x (the `ubuntu-latest` image ships 3.9.x; the
self-hosted images pin 3.9.6), whose Resolver is 1.9.x — the version the
`retryHandler` properties belong to. An official Maven Central mirror was
considered to spread load off `repo.maven.apache.org`, but a warm cache already
makes almost no Central requests, and `repo1.maven.org` is Central's own CDN, so
routing through a third party would add a less-trusted hop for no real benefit;
it was not adopted.

## Root Scripts

| Script | Purpose |
|---|---|
| `archive-stale-workstreams.sh` | Archive the workstreams of a recurring job's previous rounds, keeping the ones still in progress (`KEEP_BRANCHES`) |
| `parse-surefire-failures.sh` | Extract failing tests from Surefire XML reports |
| `qa-cadence.sh` | Decide whether a recurring round (`BRANCH_PREFIX`) is due: fewer than `MAX_ROUNDS` in progress (reported as `live`), the interval passed, and with `CHECK_BACKLOG` room in the open-PR backlog. `BRANCH_PREFIX` may be a family (`project/`), which bounds every branch under it together: the planning jobs' limit |
| `open-pr-backlog.sh` | Decide whether the open-PR backlog leaves room for a round (`MAX_OPEN_PRS`); run by `qa-cadence.sh` for the QA rounds. The planning jobs do not use it |
| `plan_workstream_config.py` | Resolve the `docs/plans/<prefix>-workstream.yaml` settings a `project/` branch declares (longest matching prefix; strict schema) |
| `wait-for-idle-workstream.sh` | Wait, polling `workstream-idle.sh` with `FAIL_CLOSED=true`, until a workstream has no job pending or running; emits `idle` and fails the step when the wait times out. Holds the goal-decomposition run's concurrency slot until the previous round's agent job has finished |
| `tracker-claimable.sh` | Ask the controller whether a tracker release has a claimable task; fails closed |
| `tracker-claim.sh` | Claim the next task of a tracker release for a workstream through the controller (`POST /api/tracker/claim`); writes the task to a file and emits `claimed`, `task_id` and `task_file`; fails closed |
| `automated-intake.sh` | Ask the controller whether it accepts automated jobs, before a dispatch round creates anything; fails closed |
| `register-workstream.sh` | Register a workstream with the FlowTree controller (emits `workstream_id`, also to `$GITHUB_OUTPUT`), optionally granting tracker roles (`TRACKER_CAPABILITIES`) and checking out other repositories beside it (`DEPENDENT_REPOS`). Safe to run more than once for a branch, and from several workflows at the same moment: the controller answers a branch and repository it already has a workstream for with that workstream (`existing: true`) instead of creating another, including when the requests arrive together, and the script then applies its settings to it with an update |
| `resolve-release-scope.sh` | Goal decomposition: read the next version from a repository (`pom.xml` or a plain version file), the framework version it pins, and whether `<plans dir>/<version>/PLAN.md` exists (`in_scope`) |
| `remediation-required-labels.sh` | Pin an auto-resolve submission (`REQUIRED_LABELS`) to a macOS Node when a Metal lane (`test-mac`, `test-media-mac`) failed in the attempt, or to a `gpu=cuda` Node when a CUDA lane (`test-cuda`, `test-media-cuda`) did |
| `classify-job-failures.py` | Classify a failed test job by *where* it failed, from the run's jobs-API payload: a job whose failed steps all precede its first Maven/test step is environmental (a setup-step failure — checkout, `setup-java`, cache restore, artifact download), reported but not assigned; a failure at or after the test step is a genuine crash routed to the VM-crash prompt. Used by the `Check for incomplete test execution` step so a setup-java network timeout is no longer sent to the crash agent |
| `rerun-flaky-tests.sh` | Retry gate in `auto-resolve-submit.yaml`: re-run a failed run's long-running test jobs until attempt `MAX_ATTEMPTS`, and any other failed job whose log shows an infrastructure failure (download, connection, rate limit, lost runner), `analysis` included; never retries a run whose python-tests or python-evals failed. An unreadable log on a `*-check` validator, `build` or `analysis` is retried while attempts remain rather than called deterministic |
| `infra-failure.sh` | Shared infrastructure-vs-deterministic classification (`INFRA_SIGNATURES`, matched with ANSI colour codes stripped, and a retrying, warning-on-failure job-log fetch that passes `gh api --allow-escape-sequences`, without which a current `gh` refuses every coloured log), sourced by both `rerun-flaky-tests.sh` and `analysis.yaml`'s `auto-review` so the retry gate and the validate-run review classify a failure the same way. The Maven dependency-resolution group covers an unresolvable build extension or plugin and a non-resolvable parent/import POM, so a download that fails before the reactor builds is infrastructure; a real compilation error (`CI_COMPILE_ERROR_SIGNATURES`, checked first) always outranks any infra signature, so a compile failure is never retried as infrastructure. Run directly it classifies a log on stdin — `tools/tests/test-infra-classification.sh` drives that against real log samples, and the `python-tests` job runs it (gated on `infra_classifier_changed`) so the `INFRA_SIGNATURES` regex has CI coverage of its own |
| `github-api.sh` | Shared bounded retry for a `gh api` GitHub call a pipeline step depends on (`ci_gh_api`): a 5xx, a 429 rate limit, or a connection error is retried with exponential backoff (`CI_GH_API_ATTEMPTS`, `CI_GH_API_RETRY_DELAY`); any other 4xx is a wrong request and fails at once. Sourced by `remediation-required-labels.sh`, `rerun-flaky-tests.sh`, `submit-staged-request.sh` and `submit-agent-job.sh` so a transient `gh: Server Error (HTTP 502)` on the jobs query or a status write no longer fails the step. `tools/tests/test-github-api-retry.sh` drives it against a fake `gh`; the `python-tests` job runs that (gated on `infra_classifier_changed`). Its Python counterpart is `read_with_retry` in `collect-observed-flakes.py`, which the labeller's client goes through |
| `ftignore.py` | The one definition, for the CI scripts, of whether a path is marked as not requiring review by a `.ftignore` marker file (see "The `.ftignore` marker" below). `filter` drops ignored paths from a changed-file list read on stdin (the `changes` job pipes its diff through it); `all-ignored` exits 0 when every input path is ignored (the `auto-review` job decides an ignored-only push with it). `--base <ref>` resolves markers from that trusted git ref's tree rather than the working tree, and a `.ftignore` path is itself always reviewable. Shares `testdata/ftignore-cases.json` with the Java matcher's test so the two cannot drift |
| `flowtree-modules.py` | `test-flowtree`'s module list, read from the root `pom.xml`'s reactor instead of written in the workflow: prints every `<module>` under `flowtree/` comma-separated for `-pl`, so a module added to the family (the FlowTree controller module, a coding-agent jobs module) is tested with no CI change. `--require` is a floor that fails when one of those modules leaves the reactor; `--planned` only prints a notice saying whether an expected module exists yet. A `flowtree/<name>/pom.xml` the reactor does not list, or a reactor module with no `pom.xml`, is an error. Tested by `test_flowtree_modules.py`; see "What the `test-flowtree` job covers" in docs/ci/analysis-jobs.md |
| `require-tests-ran.py` | `test-flowtree`'s check that each named platform barrier test really ran: a class with no source under any module's `src/test/java` is a notice; one that exists must have a surefire report in its module with at least one case and none skipped, failed or in error, so a skip flag or a move cannot switch it off while the job stays green. Tested by `test_require_tests_ran.py` |
| `pr-status-labels.py` | Give every open pull request one `ci: ...` label for its CI stage (validating, auto-review, full tests, auto-fix, ready for review, ready to launch, awaiting approval, needs attention, owner action, review limit; a draft is never ready for review) plus `ci: stalled` when a stage overruns, derived from the head commit's runs, jobs, staged request, check runs, `remediation-cap` and `conflict-resolution` commit statuses, and the `remediation-submitted`/`remediation-outcome`/`remediation-rejected`/`owner-action` statuses and the controller's outcome-comment marker that say whether a dispatched agent is really working (a refused submission, an unsubmitted staged request, or a job that ended BLOCKED/FAILED without a commit reads `ci: needs attention`; a pass held, or stopped, on a gate only the owner can clear reads `ci: owner action`). An unknown mergeability is never reported ready for review. A dirty pull request reads `ci: auto-fix` while a conflict-resolution job is in flight (the `conflict-resolution` status) and `ci: needs attention` otherwise. A companion pull request (the `dependent-repo` status) reads `ci: companion`, and on an owning pull request every run older than its `companion-sync` status is stale; see "Pull request pairs" below. Every value specific to one repository's pipeline is read through its `Config` class (see the module docstring); run by `pr-status-labels.yaml` through the reusable `pr-status-labels-run.yaml`, see "What the `PR Status Labels` workflow does" in docs/ci/pr-workflows.md |
| `companion-sync.py` | For a repository that owns pull request pairs: restart the pipeline of each open pull request whose same-named companion branch (in a dependent repository) has a commit newer than the one its last run built against — set the `companion-sync` status on the head, cancel its stale in-progress test runs, re-run its newest validate run. Skips forks, a head at the per-PR remediation cap, a pull request with no companion branch, a validate run in progress, a restart already made for the same companion commits and a superseded head; restarts nothing without the controller credential. Run through the reusable `companion-sync-run.yaml`; see "Pull request pairs" below |
| `dispatch-conflict-resolution.py` | Dispatch a conflict-resolution agent for each open same-repository pull request whose branch conflicts with its base (`mergeable_state` dirty), the automatic replacement for launching a resolve-conflicts job by hand. Polls GitHub's lazily-computed `mergeable`, then applies every guard — skip a fork, a draft, a branch without a determinable owner, a workstream with a job in flight (`workstream-idle.sh`, checked on the owning workstream for a branch another repository owns), a head at the per-PR remediation cap, and a head SHA already dispatched for — before submitting through `submit-agent-job.sh` (automated, so the controller's accept-automated-jobs switch governs it). On a successful submission it sets a `conflict-resolution` pending commit status on the head, which dedupes the next round and the labeller reads. Run by `conflict-resolution.yaml` through the reusable `conflict-resolution-run.yaml`; see "Conflict-resolution dispatch" below |
| `collect-observed-flakes.py` | Collect the flakes CI has already observed, for the flaky round's prompt: walk recent "Build and Test" runs (window configurable via `--window-days`/`FLAKE_WINDOW_DAYS`, `--max-runs`/`FLAKE_MAX_RUNS`), and for each retried run read each attempt's test-lane jobs; a `Class#method` that failed in one attempt (parsed from the attempt's job log) and passed in a later attempt of the same commit is a confirmed flake, ranked by frequency then recency, rendered as the prompt's leads section with each flake's lane, commits and failing-attempt job ids. A test that fails in every attempt is a real failure, not a flake, and is left out. Run before the prompt build via `qa-round.yaml`'s `leads-script` input (needs `actions: read`) |
| `stalled-pr-digest.py` | The stalled-pull-request round's leads-script: select every open pull request labelled `ci: stalled` for 24 hours or open for 7 days (oldest first, at most 10 a run, the rest counted), and for each gather without an agent what blocks the merge (conflict, failing or unreadable checks, unanswered review threads via `review_thread_state.py`, the `dependent-repo` companion status, the remediation cap and the last `remediation-outcome` verdict, unmerged `rescue/` branches built on the pull request's own commits) and what its last commits changed, rendered as a draft comment whose last line the agent writes. A fingerprint of those facts (time alone never changes it) rides in the comment as a hidden marker, and a pull request whose conversation already carries it is left out. Prints nothing when no pull request needs a comment, which `require-leads` reads as nothing to do. Reuses `pr-status-labels.py`'s client and status readers; needs pull-requests, checks and statuses read |
| `stage-submit-request.sh` | Write a built prompt and its submission parameters to a request directory for a remediation job to upload |
| `submit-agent-job.sh` | Submit an agent job to the FlowTree controller, creating the workstream for the repository and branch when none is registered; `REQUIRED_LABELS` routes it to a Node with matching capability labels. `PROTECT_TEST_FILES` defaults to `"false"`: it turns on the harness's per-job test lock (see `flowtree/runtime/docs/file-staging.md`), which only the jobs sent to make failing tests pass, and a few QA rounds, request — everything else is held to `test-integrity-check`. `ENFORCE_CHANGES` (default `"false"`) requires the job to produce a change. A run that leaves none is re-run up to `MAX_ENFORCE_CHANGES_RETRIES` times over the whole job (omitted: the controller default; `"0"`: never re-run), and a job that still commits nothing once that cap is spent is reported DEGRADED rather than SUCCESS |
| `submit-staged-request.sh` | Submit a staged request directory from a trusted (default-branch) checkout, exporting only the documented `submit.env` keys. When the controller rejects the submission, posts a short alert to the branch's workstream (`POST /api/workstreams/{id}/messages`) and `$GITHUB_STEP_SUMMARY` naming the remediation kind (`REMEDIATION_KIND`), branch, run, HTTP status and the controller's error, marks the head commit with a failing `remediation-rejected` status, then still fails the job. `auto-resolve-submit.yaml` sets the same `remediation-rejected` status from an `if: failure()` step whenever its submit job fails with a request already staged (a jobs-query 502, a failed download) so a staged-but-unsent request never leaves the pull request reading as a fix in progress |
| `detect-protected-file-changes.sh` | Run by each `*-submit` job before it submits: read the branch's changed files from the trusted compare API and, when they include a protected file, write the operator grant that lets the agent edit it to `$GITHUB_ENV` — `BYPASS_AGENT_PERMISSION_PROMPTS=true` for a `.claude/` change, `SENSITIVE_FILE_PROTECTION_ENABLED=false` for a CI/workflow change on a non-`ci/` branch (a `ci/` branch is already exempt). `submit-agent-job.sh` forwards both from the environment. A branch that changes no protected file keeps today's protections |
| `sync-music-samples.sh` | Seed the curated audio sample library onto a runner (any fleet) |
| `require_rehearsed_commit.py` | The deploy gate (`deploy.yaml`): `SHA OUTPUT` passes only when master's push run of `SHA` has a successful `Deploy rehearsal` job, and writes to `OUTPUT` the `rehearsed-images` manifest that run uploaded — refused unless it names `SHA` and pins each controller-stack service to one `sha256` digest. The deploy ships exactly those digests (`rebuild.sh --images`); see docs/ci/deployment.md |
| `hpc_review_gate.py` | The `HPC Review Gate` workflow's check: recompute which changed classes the HPC design review's risk gate flags (from the head's diff against its merge base with the target, with the rules read from the target branch's `HpcRiskGate.java`) and require, for each, an HPC review ledger line naming its path, the blob id of its content at the head and a `CLEAN` or `FIXED` verdict. Fails closed when the Java rules declare anything it does not port. Reporting-only until the workflow's `HPC_REVIEW_GATE_ENFORCE` is `true`. Tested by `test_hpc_review_gate.py`; see "What the `HPC Review Gate` workflow does" in docs/ci/pr-workflows.md |
| `check_private_references.py` | The `private-reference-check` job: fail a public repository's pull request whose title, description or commit messages name a configured private product, or name or link a configured private repository or one GitHub does not show to be public. Prints the place and kind of a finding, never its text; fails closed when a lookup goes unanswered. See "What the `private-reference-check` job covers" in docs/ci/analysis-jobs.md |

## The `.ftignore` marker

A directory that contains a file named `.ftignore` is marked, recursively, as
**not requiring review**: that directory and everything beneath it is ignored.
Presence of the marker is what matters — the file's contents are not
interpreted (an empty file is the usual form). It exists for purely generated or
bookkeeping directories whose content never needs review, the vendor-promotion
inventory (`docs/internals/vendor-promotion-log/`) above all: a review pass that
logs a vendor-promotion instruction there would otherwise push a commit, which
dispatches another review, which logs another entry, until the pass limit is
spent. The marker breaks that loop.

A commit, or a range of commits, whose changed paths all fall under ignored
directories counts as "no change that requires review or re-testing" everywhere
FlowTree or CI asks whether something changed. `.ftignore` means exactly that —
**not** "not checked at all": the `vendor-promotion-log` job (and every other
gate) still runs and validates the inventory on such a commit.

**Markers are resolved from the trusted base tree, never the changed tree.**
Whether a change needs no review is a trust question, so the marker directories
are always read from the base/parent tree the change is measured against — the
PR base for the `changes` job, the previous validate run's head for
`auto-review`, the commit's parent for the controller — never from the tree the
change produced. Otherwise a single change could add `src/.ftignore` beside
`src/Changed.java` and exempt its own code from review and testing. For the same
reason a `.ftignore` file is itself a reviewable change: adding, editing or
removing a marker is never exempt, which is what makes base-tree resolution safe
— the marker's introduction is always reviewed before any later change relies on
it. The CI scripts resolve markers from a ref with `ftignore.py … --base <ref>`;
the controller resolves them with `FtignoreMatcher.markerDirectories` over the
parent tree.

**One definition per language, shared fixtures.** The matching rule is
implemented once per language and both are driven by the same table of paths and
marker directories in [`testdata/ftignore-cases.json`](testdata/ftignore-cases.json),
so they cannot drift:

- Python — `tools/ci/ftignore.py` (tested by `tools/ci/test_ftignore.py`), which
  the shell steps call.
- Java — `io.flowtree.git.FtignoreMatcher` in `flowtree/base` (tested by
  `FtignoreMatcherTest`), which the FlowTree controller uses.

**Where it is honoured:**

- **`analysis.yaml` `changes`** pipes every path-based flag's changed-file list
  through `ftignore.py filter --base "$BASE"` (markers from the PR base), so an
  ignored-only change never on its own sets `code_changed`, a layer flag,
  `evals_changed`, `images_changed` or any other path flag, and so never
  launches the test pipeline, `python-evals` or `docker-build`.
- **`analysis.yaml` `auto-review`** skips the review dispatch when the diff since
  the previous validate run's head touches only ignored paths
  (`ftignore.py all-ignored --base "$PREV"`), uploading a `review-settled` marker
  artifact instead of staging a review. The previous-run lookup is scoped to this
  workflow's own completed validate runs, so an unrelated workflow's run on an
  older head cannot stand in as the base.
- **`pr-status-labels.py`** reads that marker: a settled validate run that sent
  no agent is the loop ending, not `ci: needs attention`.
- **The FlowTree controller** treats a successful job whose only committed change
  is ignored (markers resolved from the commit's parent tree) as settling the
  review loop (`JobCompletionEvent.isSettledWithoutReview`), starting the settled
  CI (`deployment:test`) from the job that made the commit instead of looping.
  The commit is still pushed, because the log entry must be recorded. A dry-run
  job never settles the loop: it makes no commit, so its pushed state is false
  and it is never reported as an ignored-only change.

Because an ignored-only push never dispatches a review, it never counts toward
the per-PR remediation cap or the review-pass limits.

## Reusable workflows

Some workflows are called by other repositories rather than triggered here, so
a repository that builds on this one can adopt a round without copying its
scripts. A called workflow runs every script from an explicit checkout of this
repository (input `framework-ref`), never from the caller's tree. The one
exception is `plan-ready.yaml`, which runs no framework script at all (inline
shell over event metadata and the GitHub API), so it needs no checkout and
declares no secret.

| Workflow | Purpose |
|---|---|
| `goal-decomposition.yaml` | Decomposition round of goal-driven release automation: on the caller's default branch, resolve its next release and release plan (`resolve-release-scope.sh`), register a standing `orchestration/goal-decomposition` workstream with the tracker `planner` role and this repository as a dependent repository, and submit an agent job that creates or updates the release's tracker tasks. Never two at once per tracker project: a non-cancelling concurrency group keyed on the calling repository (groups are repository-scoped and each project is decomposed from one repository), a wait for the previous job before reconciling the newest default branch, and a submission with `REFUSE_IF_IN_FLIGHT` that the controller enforces atomically (see `docs/ci/planning-workflows.md`) |
| `task-planning.yaml` | Task-planning rounds: on the caller's default branch, a `gate` job counts the places left among the `project/` branches in progress (`qa-cadence.sh`, `max-rounds`) and the claimable tasks (`tracker-claimable.sh`) in `<project> <version>`, and a `plan` job runs once per round, one at a time. Each round gates on intake, the same branch count and a claimable task, then create a `project/task-*` branch, register its workstream, claim the task (`tracker-claim.sh`) and submit an agent that plans it and opens the PR. This repository's `plan-release-task` calls it |
| `implement-plan.yaml` | The manual "implement the plan" trigger, dispatched by the caller on a plan branch: detect the plan, resolve its workstream settings (`plan_workstream_config.py`), register the workstream, and submit the implementation through a token-free prompt build and `submit-staged-request.sh`. This repository's `verify-completion.yaml` calls it |
| `plan-review.yaml` | Docs-only review for a repository without this pipeline: when every change on the branch is under `docs/`, submit the `docs-review.txt` agent, which improves the documents and never implements the plan |
| `qa-round.yaml` | One recurring QA round: ask the controller about intake, gate on the shared cadence (`qa-cadence.sh`), archive the rounds that are over, create a `<branch-prefix><timestamp>` branch, build a prompt (`build-qa-round-prompt.sh`, from a built-in selector — `defect-hunt`, `doc-qa`, `consolidation`, `flaky-hunt`, `backlog-triage`, `post-merge-sweep`, `stalled-pr`, `retrospective` — or the caller's own template path), register its workstream directly before submitting a coding-agent job that opens a PR, and archive that workstream again if the submission fails, so no round leaves a jobless workstream. The branch prefix, interval, prompt, template vars and submission settings are inputs; the interval also reaches the prompt build as `MIN_INTERVAL_DAYS`, from which a round that reviews recent activity gets its `${LOOKBACK_DAYS}`/`${LOOKBACK_SINCE}` window. A consuming repository adopts the `retrospective` selector with a caller job of its own (see the header of `.github/workflows/qa-round.yaml`): the survey stays scoped to the caller's `REPO_URL`, its report and ledger live under its `REPORT_DIR`, and the `VISIBILITY_FRAGMENT`/`FINDINGS_FRAGMENT`/`FRAMEWORK_TRACKER_PROJECT` template-vars make a private repository's report describe its own work while harness findings are filed to the framework's tracker project. A round may set the `leads-script` input to a framework script run before the prompt build whose stdout fills the prompt's `${LEADS}` section (the flaky round passes `collect-observed-flakes.py`, which reads the runs of the workflow the `ci-workflow-name` input names, "Build and Test" by default; its caller grants the `actions: read` the script needs, which flows through because the job declares no narrowing permissions block of its own). With `require-leads: "true"` an empty or failed leads section means there is nothing to act on: no prompt is built and no workstream or job is created (the stalled-pull-request round, whose leads-script is `stalled-pr-digest.py`). This repository's `master-agent-dispatch.yaml` calls it for every QA round except `coverage-qa` (which stays inline) |
| `plan-ready.yaml` | Plan approval → implementation: on a plan PR being marked **ready for review**, dispatch the implementation workflow (`dispatch-workflow`, default `verify-completion.yaml`) on the PR's head branch, but only for a sender in the `approvers` allowlist and while every changed file is under `docs-directory` (default `docs/`). Inline shell over event metadata and the GitHub API — it checks out nothing, runs no framework script, and holds no controller secret (only `GITHUB_TOKEN`), so it has no framework checkout and no `secrets:` block. This repository's `pr-target-ready-plan.yaml` is its `pull_request_target` caller |
| `pr-status-labels-run.yaml` | Give every open pull request of the caller's repository one `ci: ...` stage label, derived fresh from the GitHub API on every run (see `pr-status-labels.py`). Every value specific to one repository's pipeline — CI workflow file name, FlowTree remediation job and artifact names, aggregator check-run names, whether a separate test-run stage exists, the plan-approval directory layout, the conflict-resolution status context — is an input, defaulting to none of this repository's own FlowTree machinery so a repository with no equivalent gets no label that assumes a job or artifact it does not have. This repository's `pr-status-labels.yaml` is its caller, passing its own pipeline's names explicitly |
| `companion-sync-run.yaml` | Opt-in, for a repository whose workstreams list dependent repositories: restart the caller's pull request pipeline when only its companion branch moved (see `companion-sync.py`). Triggered by the caller's schedule or manual dispatch, it runs no pull request code and runs the script from an explicit framework checkout. This repository owns no pairs and does not call it |
| `conflict-resolution-run.yaml` | Dispatch a conflict-resolution agent for every open same-repository pull request of the caller's repository that conflicts with its base (see `dispatch-conflict-resolution.py`). It holds the controller credential and runs no pull request code — triggered by the caller's schedule / push-to-default / manual dispatch, it always runs from the default branch, and it runs the dispatcher from an explicit framework checkout. This repository's `conflict-resolution.yaml` is its caller |

## Workstream registration, and the conflicted-PR gap

A branch's workstream is what a coding-agent job is dispatched to. Two paths
register it with `register-workstream.sh`, and because that script is
duplicate-safe — the controller finds-or-creates the workstream in one atomic
step (`NotifierRegistry.registerExclusively`), so concurrent requests still
produce a single workstream — they are safe to run together:

- **The normal path** is analysis.yaml's `register-workstream` job, on the
  `pull_request` event. Because it runs the PR-head copy of the script with the
  controller credential attached, it first verifies that copy against
  origin/master (the "Verify registration script integrity" step, pinned by
  `tools/tests/test_register_workstream_wiring.py`).
- **The conflicted-PR path** is the standalone `pr-target-register-workstream.yaml`
  workflow, on `pull_request_target`. GitHub does not fire the `pull_request`
  event for a PR that conflicts with its base — there is no trial-merge commit
  to build — so a PR opened in a conflicted state (a harness rescue branch, for
  one) never reached the normal path and sat without a workstream until someone
  registered it by hand. `pull_request_target` runs the base branch's copy of
  the workflow in the base-repository context and needs no mergeable commit, so
  it fires regardless. It checks out the base branch (no `ref`), so the
  register-workstream.sh it runs is origin/master's trusted copy, never the
  PR's — which is why it needs no script-integrity step of its own. It holds the
  controller credential but runs no PR code, acts only on a same-repo head
  branch, and passes every PR-derived value through `env:`, the same trust rules
  `pr-target-cancel-merged-pr-runs.yaml`'s `cancel-branch-jobs` job follows. On a mergeable
  PR that changes code both paths fire (the normal path is gated on
  `code_changed`, so a docs-only PR runs this workflow alone); whichever loses
  the controller's atomic lookup creates no workstream but still refreshes
  `SETTLED_CI_TRIGGER` on the existing one with an update, so it is a
  duplicate-safe refresh rather than a no-op. Pinned by
  `tools/tests/test_register_workstream_conflict.py`.

Like every `pull_request_target` workflow, `pr-target-register-workstream.yaml` takes
effect only once it is merged to master (GitHub runs the base branch's copy).

## Conflict-resolution dispatch

Registering the workstream is only half of the conflicted-PR gap. A pull request
whose branch conflicts with its base (`mergeable_state` dirty) still gets no
`pull_request` run — GitHub builds no trial-merge commit — so the pipeline never
dispatched anything to resolve it, and it sat at `ci: needs attention` until a
person launched a resolve-conflicts job by hand. `dispatch-conflict-resolution.py`
closes that: it finds every open same-repository dirty pull request and submits a
conflict-resolution agent to its workstream, the automatic counterpart to the
remediation the pipeline already runs for a failing test.

`conflict-resolution.yaml` runs it on a schedule (GitHub computes `mergeable`
lazily, so a conflict that appears when master moves is noticed on the next tick)
and on a push to master (the moment a merge can newly conflict open pull
requests), and it is a thin caller of the reusable `conflict-resolution-run.yaml`
so a consuming repository adopts it the same way it adopts `pr-status-labels`.
Like PR Status Labels and Register Workstream it holds the controller credential
and runs no pull request code — it is never triggered by a pull request event, so
it always runs from the default branch, and it runs the dispatcher from a trusted
framework checkout.

The dispatcher applies every guard before it submits, so it never starts the
wrong job or the same job twice:

- a **fork** is skipped — its workstream is not this repository's to resolve;
- a **draft** is skipped — it is not offered for merge;
- a pull request **targeting a base other than** the configured base-branch is
  skipped — resolving it against the wrong base would add unrelated changes
  without fixing the reported conflict;
- with the reusable workflow's `registered-workstreams-only` input set, a
  branch with **no live workstream registered** for the repository is skipped
  (`unregistered`, or `lookup-failed` when the controller cannot be asked)
  instead of having a workstream registered for it on demand. A consuming
  repository that wants only branches the controller already tracks handled
  automatically sets it; this repository leaves it off, so every dirty branch
  is registered as before;
- a branch whose workstream **another repository owns** (the controller's
  `matchedAsDependentRepo`) is resolved through that owning workstream: the
  in-flight check below is made on the owner, and the job runs there in this
  repository's checkout (see "Pull request pairs"); an owner answered without a
  usable id dispatches nothing (`register-failed`);
- a workstream with a **job pending or running** (`workstream-idle.sh`) is
  skipped, so no second agent starts beside the first;
- a head commit at the **per-PR remediation cap** (`remediation-cap`) is skipped;
- a head SHA already carrying the **`conflict-resolution`** status is skipped, so
  the same commit is never dispatched twice; and
- the submission is **automated**, so the controller's accept-automated-jobs
  switch (checked up front) still governs it.

Every controller call the dispatcher makes — the accept-automated-jobs check and
the workstream registration — sends an explicit `User-Agent` and goes through
the shared transient retry. The controller sits behind Cloudflare Access, whose
bot check rejects urllib's default `Python-urllib/<version>` agent where curl
(the agent the shell scripts use) passes; without the explicit agent both calls
failed at the tunnel and a controller that was in fact accepting jobs read as
closed. The intake check now tells its three failing outcomes apart instead of
reporting every one as a closed intake: a genuine `false` is a notice, while an
unreachable or rejecting controller and a malformed answer are warnings naming
the HTTP status or exception (never the service-token credential). Each still
fails closed. The run summary lists every open pull request it considered with
its outcome, so a round that dispatches nothing says why for each one rather than
only `skipped 0`.

On a successful submission the dispatcher sets a `conflict-resolution` pending
commit status on the head SHA. That status is what dedupes the next round and
what `pr-status-labels.py` reads to show the pull request as `ci: auto-fix`
rather than `ci: needs attention` while the job is in flight; a push that
resolves the conflict moves the head off the commit, so the status and the label
clear by themselves. The prompt is built from `prompts/resolve-conflicts.txt`.

## Pull request pairs

A workstream owned by one repository can list others — this one, typically — as
**dependent repositories**. Its agents may commit to the owning repository's
branch, to the same-named branch of a dependent, or to both, and each
repository with a change then has its own pull request; the two merge together.
The owning repository's pull request is the **owner**, the dependent's is its
**companion**, and only the owner's pipeline drives the pair.

The lifecycle:

1. A push to the owning branch starts the owner's validate run. The owner's
   pipeline builds against the companion branch's head and records the
   companion commits it used on its head commit (a commit status such as
   `upstream-commits`, `owner/name@sha ...`).
2. The owner's auto-review registers its workstream with its dependent
   repositories and a settled-CI trigger, and sends the review agent, which
   covers both branches.
3. The companion's own validate run asks the controller for a review; the
   controller answers `skipped: true, matchedAsDependentRepo: true` with the
   owning workstream's id, so no agent is sent from here. `submit-agent-job.sh`
   marks the companion's head commit with the `dependent-repo` status and
   `pr-status-labels.py` (its `dependent_status`) shows **`ci: companion`** —
   waiting on the owning pull request — not `ci: auto-review`, which would
   claim a review agent was sent. `ci: companion` stalls only after 24 hours,
   longer than the owner's validate, review and full-test stages together, so
   `ci: stalled` beside it means the pair as a whole is stuck. This
   repository's own branches never get the status, so their labels are
   unchanged.
4. When the owner's review settles, the controller starts the test run of the
   owning pull request and of every dependent repository's pull request on the
   branch; the companion's test run is labelled as any other.

**One owner, one agent.** A companion branch never gets a workstream of its
own. Registering it (`register-workstream.sh`, from validate, review, conflict
resolution or plan implementation) answers with the owning workstream
(`matchedAsDependentRepo: true`, also when the owner's primary pull request is
merged or not yet opened) and leaves the owner's settings alone. When the
branch's owner cannot be determined — several live workstreams carry it, or
only archived ones do — the controller refuses with a 400 naming them, and
nothing is registered or dispatched; whoever unarchives the owner, or archives
the duplicates, gets the branch back.

Every other submission for a companion branch — a fix for a validation or
test check that failed on the companion pull request, a merge-conflict
resolution, a review the owner's loop does not cover — is dispatched **on the
owning workstream** (controller class `CompanionDispatch`), with this
repository as the job's primary checkout, so the agent works where the
findings are. It obeys the one-job-in-flight rule there, as on every branch:
while the owner, or any other workstream committing to the branch, has a job
pending or running, the submission is skipped with `refusal: collision` and the
`blockingJobs`, and `submit-agent-job.sh` marks the commit as not sent. A submission resolved to a
workstream that shares the branch with another live workstream is refused
with a 400 naming both. When GitHub could not say whether the owner's pull
request is open, nothing is decided: the controller answers a companion's review
with a 503, which fails the submit step like any other controller error, and the
review has to be submitted again. One job per failing head commit holds as for any
remediation pass: the controller keeps a remediation record for each pull
request (`RemediationTarget`), so a companion's passes run on the owning
workstream but are counted and compared by its own trigger commits, and never
count toward the owning pull request's cap.

**A push to the companion branch only.** An agent of the owning workstream can
change only the companion. The owning head commit does not move, so no owning
validate run, review or test run follows, and the companion's review is skipped
as in step 3: both pull requests used to wait for ever, the owner possibly still
`ci: ready for review` from older companion code. The owning repository closes
that gap by calling the reusable **`companion-sync-run.yaml`** on a schedule.
`companion-sync.py` compares each owning pull request's companion branch heads
with the commits its last run recorded (falling back to the companion commit's
date against the newest run's start when there is no record); when a companion
moved it sets the `companion-sync` status on the owning head commit, cancels the
head's test runs still in progress and re-runs its newest validate run, which
continues the loop from step 2. The owner's labeller caller passes the same
context as `companion-status`, so every run that started before the status is
stale and the owning pull request cannot keep `ci: ready for review` — it reads
`ci: validating` until the restarted run moves it on.

The safeguards: a fork's pull request and a run without the controller
credential restart nothing; a head at the per-PR remediation cap is skipped (the
restarted review is a remediation pass and counts against the cap); a validate
run still in progress is left alone; a restart is made once per set of companion
commits; the head is read again just before the re-run so a newer push
supersedes it; and the owner's auto-review keeps its own in-flight and
`STARTED_AFTER` guards.

Why the owning repository watches, rather than this repository reacting to the
companion push: dispatching the owner's workflow from here would need a
cross-repository write token and knowledge of which repository owns the branch,
and handing the skipped review to the owning workstream would review without the
owner's build against the new companion code. A watcher in the owning repository
needs only its own token and read access to the companions, and is opt-in.

**Companion threads restart the owner too.** A review thread on either pull
request that no agent has answered — a new thread, or a new comment on one an
agent already answered — is also something left to change, though neither head
moved. `companion-sync.py` reads the threads of the owning and companion pull
requests (`review_thread_state.py`) and restarts the owning validate run for a
thread whose latest comment is newer than that run, keying the restart on the
companion commits and the threads' latest comments together. The restarted
review lists the companion's threads (`github_pr_review_comments` covers both
pull requests) and fixes them in the dependent checkout.

**Whether a thread is answered** is read from a hidden marker, never from a
login: agents post through the owner's own account, so the owner's comments and
the agents' replies share one login. `github_pr_reply` ends every reply with
`<!-- flowtree-agent-reply -->`, and a thread is answered only when it has a
reply after its root and its latest comment ends with the marker (followed by
ASCII whitespace at most) and was written by an account with write access, whose
`authorAssociation` is `OWNER`, `MEMBER` or `COLLABORATOR`; a comment that
merely quotes the marker, or one an outside commenter ends with it, is not an
answer. A reply-bearing thread read without its
latest comment makes the whole read fail rather than count as waiting. The rule is
shared by the MCP server, `review_thread_state.py` and the controller's
`ReviewThread`, all tested against `testdata/review-thread-cases.json`.

**Temporary switch: `REVIEW_THREADS_ACCEPT_ANY_REPLY`.** Agent replies carry
the marker only once the controller stack that ships it is deployed; until then
every answered thread reads as waiting. The GitHub Actions configuration
variable `REVIEW_THREADS_ACCEPT_ANY_REPLY` relaxes the rule for the CI scripts
only (`pr-status-labels.py` and `companion-sync.py`, through
`review_thread_state.accepts_any_reply`):

- exactly `true`: a thread is answered when it has any reply after its root
  comment, whoever wrote it and whatever it ends with. Resolved threads and
  CodeRabbit-root threads behave as always, and a single-comment thread is
  never answered;
- unset, empty or any other value (`TRUE`, `yes`, ` true`): the marker rule
  above, unchanged.

While it is on, `pr-status-labels.py` appends "(review-thread marker check
disabled by REVIEW_THREADS_ACCEPT_ANY_REPLY)" to every pull request's reason,
writes it at the top of the step summary and logs a warning; `companion-sync.py`
logs a warning. The MCP reply tool and the controller's `ReviewThread` ignore
it. `pr-status-labels-run.yaml` and `companion-sync-run.yaml` read it as
`${{ vars.REVIEW_THREADS_ACCEPT_ANY_REPLY }}`; in a called workflow `vars` is
the calling repository's, so a caller picks it up without any change to its
own workflow. Set it as a repository variable (Settings → Secrets and
variables → Actions → Variables) for one repository, or as an organization
variable to cover every repository of the organization at once. It is
temporary: the owner sets it before the controller deploy and deletes it after
the deploy that ships the marker.

**The repeat check covers the pair.** The controller's dedupe key for a
remediation pass (`ReviewActivity`) holds the owning pull request's unresolved
threads, the latest comment of each thread still waiting for an answer, and,
for every companion pull request, its head commit and the same thread
identifiers. A companion-only push or a new comment on a companion thread is
therefore new activity: the restarted review dispatches rather than being
skipped as a repeat of a pass that never saw that content. An agent's reply
that answers a thread is never new activity.

**A repeat still settles when nothing waits.** When the content really is the
same — a retried submission, or a validate run restarted for nothing new — the
controller skips the repeat. A skipped repeat of a pass that ended without a
change to review is treated as a clean review: when the validate run's gates
passed (`auto-review-submit` sends `SETTLE_WITHOUT_REVIEW`, which
`submit-agent-job.sh` forwards as `settleWithoutReview`), the controller starts
the test runs of the owner and of every companion with an open pull request,
the way a settled review would, and reports `settledCi` in its answer.
`submit-agent-job.sh` marks the owning head commit with a successful
`settled-ci` status and the labeller reads **`ci: full tests`**. The same path
covers automated jobs being off: the controller refuses every automated
submission, but a passing pass's refusal still starts the test runs (while the
owner's pull request is open, a companion's refusal names its owner, so it reads
`ci: companion`; otherwise it starts the companion's own test run). A test run
that then fails has its fix refused like any automated job, so it reads
`ci: needs attention`, never `ci: auto-fix`. A repeat of a pass that is still
running, or that failed, is skipped without starting anything: the review's own
completion (or a new commit) moves the pull request on.

Two conditions hold every such start back. The controller starts the test runs
only while the submission's `triggerCommit` is still the branch head: a delayed
submission for an older commit is answered `settledCi: SUPERSEDED`, and
`submit-agent-job.sh` records nothing on that commit, since the newer head's own
gates and review have not run. And a gate the submit step does not wait for —
`deploy-rehearsal`, named as `SETTLE_AFTER_JOB` — is waited for only when no
review is coming: the first submission carries `gatesPassed` instead of
`settleWithoutReview` (so the controller still knows it for the review of a clean
commit, which on a companion pull request the owner's loop covers), and the
script asks again with `settleWithoutReview` only after that job succeeded. A rehearsal that failed
leaves the failing `remediation-submitted` status instead of `settled-ci`.

**Every pass ends somewhere.** A review pass ends in a fix commit (a new
pipeline run), in the test runs starting (`ci: full tests`), or in
**`ci: needs attention`** with the reason — never in `ci: auto-review` with
nothing running:

- A settled repeat while a review thread on either pull request still waits for
  an answer does not settle: the pass that ended without a change left it
  unanswered. The controller skips it without starting the test runs, naming the
  threads; `submit-agent-job.sh` records the failing `remediation-submitted`
  status.
- A review job that changed nothing while threads in a repository it did not
  commit to wait is held by the completion gate and ends `DEGRADED`; a pass that
  ends `BLOCKED`, `FAILED` or `DEGRADED` without a commit is reported by the
  controller as the failing `remediation-outcome` status with a comment.
- A pass that settled the loop whose test runs the controller could not start is
  reported the same way.
- `pr-status-labels.py` holds `ci: ready for review` back as
  `ci: needs attention` while the pull request has an unanswered thread
  (`review-threads` input, on by default). A thread opened by CodeRabbit is never
  unanswered: agents never reply to it, so `review_thread_state.py` and the
  controller (`ReviewThread.expectsReply()`) both leave it out.

A job whose work was only in a dependent repository leaves the owning checkout
unchanged, so the phases that review the owning checkout's changes and could
commit to it — the second-pass review, deduplication, organizational placement
and the object-oriented design review — are skipped for it.

The owner's test run is keyed on the pair, not on the owner's head alone. A
`deployment:` trigger starts nothing for a commit that already has its
deployment, and after a companion-only move the owner's head is the commit an
earlier settled run already deployed. So the controller records the companion
pull requests' heads as the deployment's task (`deploy:owner/name@sha,...`)
and counts only a deployment of the same owner commit with the same companions
as started: a companion move deploys the unchanged owner head again, against
the new companion code, while a retried submission for the same pair still
starts nothing. A companion's own run is keyed on its head alone. A
`workflow:` trigger has no such record and keys on the head commit only; its
checks gate nothing.

A consumer repository using the shared scripts opts in by setting
`SETTLE_WITHOUT_REVIEW` on its own submit step from its own "gates passed"
signal; the controller does the rest with the credentials it already holds.
The companion heads and threads cost the controller one pull request and one
thread listing per dependent repository on each submission; a companion it
cannot read makes the activity unknown, so the pass dispatches rather than
being skipped on a partial view.

## Coverage (`coverage/`)

| Script | Purpose |
|---|---|
| `fetch-latest-coverage.sh` | Reuse (or, with `FORCE=true`, recompute) the merged JaCoCo report (paging the repo-wide artifact listing, up to `ARTIFACT_PAGE_LIMIT` pages, for the branch's newest one) and a fresh coverage.py report; `ALLOW_RECOMPUTE=false` makes a needed recompute fail fast instead |
| `select-target.py` | Rank Java packages / Python directories by coverage and emit one coverage-qa target |
| `test_select_target.py` | Unit tests for `select-target.py`, driven by the `testdata/` fixtures |
| `assertion-density-report.sh` | Report-only: assertions-per-new-test-method for a coverage-qa PR |

See `tools/coverage-data/coverage-exclusions.txt` / `tools/coverage-data/coverage-history.tsv`
for the selector's data files — kept outside `tools/ci/` because they are mutable data an
agent round appends to, not pipeline logic.

### Remediation jobs: auto-review, auto-resolve-python, auto-resolve

Each attempt of a "Build and Test" run submits at most one coding-agent job, from
one of three jobs (see "Remediation Jobs" in `analysis.yaml` and
`docs/ci/remediation-jobs.md`):

- `auto-resolve-python` — python-tests or python-evals failed; submits as soon
  as the gates report, naming every other gate that failed.
- `auto-review` — validate runs only, and hands off at most once across a run's
  attempts (so an attempt the infra retry gate re-ran still hands off when it
  passes, without a second review round); always submits one of build failure,
  code policy, quality gates, docs-only review, or the general review, as soon
  as the gates report. A gate that failed without recording a cause
  (`check-quality-gates.sh`'s `unattributed`) is never reported as a finding: the
  branch gets the general review, with a note that the gate is not the agent's
  to fix.
- `auto-resolve` — attempt 3 and later; stages a request for long-running test
  failures, which `auto-resolve-submit.yaml` submits once `rerun-flaky-tests.sh`
  has no retry left.

The early two stage their request and a separate `*-submit` job, checked out at
the default branch, sends it with `submit-staged-request.sh`, so no job that runs
pull request code holds the controller credentials.
`tools/tests/test_remediation_job_exclusivity.py` pins the conditions that keep
the three apart, the attempt threshold matching `MAX_ATTEMPTS`, and the
credential isolation.

Each `*-submit` job (and `auto-resolve-submit.yaml`'s own submit job) runs
`detect-protected-file-changes.sh` just before it submits: when the branch's
own diff against its base already changes a protected file, the job is launched
with the operator grant needed to edit that kind of file, so a remediation that
finds a real issue in the branch's protected work can fix it rather than only
report it. A `.claude/` change grants `BYPASS_AGENT_PERMISSION_PROMPTS=true`
(the agent runtime otherwise refuses those writes); a CI/workflow change on a
non-`ci/` branch grants `SENSITIVE_FILE_PROTECTION_ENABLED=false` (a `ci/`
branch is already exempt). Both come from the trusted compare API, never the
staged request, and both forward to `submit-agent-job.sh` through the
environment. A branch that changes no protected file keeps today's protections.

### Auto-resolve's required-test-job coverage

`analysis.yaml`'s `auto-resolve` job only auto-resolves a test-execution job's
failure when two things are true for that job: its raw `needs.<job>.result`
is checked in the `Check for incomplete test execution` step (so a `failure`
result without parseable Surefire XML still routes to the build-failure path
instead of going unresolved once the flaky-test retries are spent), and its Surefire artifact name is kept by the
`Filter to resolvable surefire reports` allowlist (so a genuine test failure
is actually parsed and described, not silently deleted before
`parse-surefire-failures.sh` ever sees it).

A raw `failure` result is not automatically a crash, though. Before taking the
crash route, that step reads each failing job's steps from the jobs API and runs
`classify-job-failures.py`: a job that failed in a setup step — `setup-java`
timing out on the JDK host, checkout, cache restore or artifact download, all
*before* its first Maven/test step — is environmental and dispatches no agent
(the pipeline already retried three times), while a failure inside the test step
still routes to the crash prompt. A mixed run routes only the genuine crashes
and lists the environmental ones. When the jobs cannot be classified (an older
checkout, or the jobs API is unreachable) the step falls back to the crash route,
the conservative default that preserves the earlier behaviour. The step also
passes the ids of the failing required jobs. The jobs payload is for the whole
run, so the classifier restricts the crash/environmental split to runs of those
ids — an unrelated failed job (`docker-build`, a failed `analysis`) never counts
toward the crash count or lands in the reports. It counts any required id with
no failed run in the payload (an empty or partial API response) as a
crash. A payload holding fewer jobs than its declared `total_count` also counts
one crash, since a missing matrix run can hide behind another run of the same
job. So a zero crash count means every failing job was seen and found
environmental. The test step is recognised by the word "test(s)" in its name
only — never "Maven", because the self-hosted lanes' "Select Maven repository"
setup step precedes their artifact download.

`test-flowtree` originally had
neither check — it uploaded no Surefire artifact at all — so a failure there was
never auto-resolved with a specific fix; it fell through to prompts claiming
every test had passed.

The required set is `analysis.needs` minus `build` (kept in lockstep with
`all-checks` by design — see `docs/ci/analysis-jobs.md`, "What the `analysis` job
does"), and it covers every test lane, the CL lanes (`test-cl`,
`test-media-cl`) and the CUDA lanes (`test-cuda`, `test-media-cuda`) included. `tools/tests/test_auto_resolve_test_job_coverage.py` asserts every
job in that set is wired into both the failure-detection step and the
Surefire allowlist — add a new test-execution job to `analysis.needs` and
this test fails until it is wired into both places.

## Agent Protection (`agent-protection/`)

The exfiltration guard's scripts here are the CI half of a hook that runs in
every agent session. Its policy, the bypasses it was designed against, and what
it knowingly does not cover are in
[docs/internals/exfiltration-guard.md](../../docs/internals/exfiltration-guard.md).

| Script | Purpose |
|---|---|
| `check-ci-file-lock.sh` | Fail the `changes` job when `.github/workflows/`, `.github/actions/`, `tools/ci/` or `.claude/hooks/` change outside a `ci/...` branch (a controller-signed `Sensitive-File-Bypass` trailer lifts it) |
| `check-pom-structure.sh` | Fail the `changes` job when the dependency or module structure of a `pom.xml` (`<dependency>`, `<dependencies>`, `<dependencyManagement>`, `<module>`, `<modules>`, `<parent>` entries) changed on a branch not named `structure/...`. Runs `.claude/hooks/lib/pom_structure_check.py`, the classifier the agent edit hook uses, read from the merge base (else `origin/master`); the workflow reads this script the same way, so a branch cannot exempt itself. Tested by `tools/tests/test_pom_structure_lock.py` |
| `check-quality-gates.sh` | Evaluate quality gate pass/fail from job outputs |
| `deception-audit.sh` | Cross-session deception pattern detection |
| `detect-python-test-hiding.sh` | `test-integrity-check`'s Python step: a base-branch `def test_*` must survive, and a test file's assertion count must not fall |
| `detect-test-hiding.sh` | Detect modifications to base-branch Java tests that hide failures. Audits the working tree (uncommitted and staged edits included) against the comparison base, reading the diff, the line numbers and the file contents from that one state; during an in-progress merge whose MERGE_HEAD is an ancestor of the base branch it compares against MERGE_HEAD so the base branch's own changes are not attributed to the agent (an unrelated in-progress merge keeps the merge-base, so its incoming changes cannot escape the audit). Exit 0 is clean, 2 is a finding, and any other code means the audit could not run (3 when a tool it uses failed, reported by an `ERR` trap with the failing command); it never reports a tool failure as clean or as a finding. Portable to the macOS agent hosts: POSIX ERE and options GNU and BSD grep/sed/awk share, bash 3.2, no `grep -P` |
| `exfil_guard_registration.py` | Shared `invokes_adapter()` helper imported by `verify-exfiltration-guard.sh`'s CHECK 2 and CHECK 3 |
| `test-branch-checks.sh` | Regression tests for `check-ci-file-lock.sh`, `detect-python-test-hiding.sh` and `validate-agent-commit.sh`, each against a throwaway repository |
| `test-check-quality-gates.sh` | Regression tests for `check-quality-gates.sh` |
| `test-detect-test-hiding.sh` | Regression tests for `detect-test-hiding.sh`, each against a throwaway repository: the twelve pattern detectors (a positive and a negative case per pattern, checked by name in the report) plus the working-tree / in-progress-merge handling. The suite runs twice — with the host's tools and with a stub `grep` first on `PATH` that rejects `-P` as BSD grep does — and then with an always-failing `grep`, which must end the audit with exit 3. Run by `python-tests` when `agent_protection_changed` |
| `test-method-lines.awk` | Report the test methods of a Java source file, by line or by body. Used by the harness's per-job test lock (`io.flowtree.jobs.TestMethodProtection`, flowtree/runtime), which runs this exact script as a subprocess, and by `validate-agent-commit.sh` to tell a new test method from an edited one |
| `test-verify-exfiltration-guard.sh` | Regression tests for `verify-exfiltration-guard.sh` |
| `test-verify-sensitive-bypass.sh` | Regression tests for `verify-sensitive-bypass.sh` |
| `test_exfil_guard_registration.py` | Regression tests for `exfil_guard_registration.py` |
| `validate-agent-commit.sh` | `agent-commit-validation`: reject a change set whose only content is edits to test files that exist on the base branch (at the merge-base), with no new test in them |
| `verify-exfiltration-guard.sh` | Fail CI if the exfiltration guard hook (`.claude/hooks/block-exfiltration.sh`, its core, tests, allowlist) is missing from HEAD, not registered for `Artifact`/`SendUserFile`/`Bash`, or modified on a PR branch |
| `verify-memory-claim.sh` | Cross-reference "no changes needed" claims against git diff |
| `verify-sensitive-bypass.sh` | Verify a controller-signed `Sensitive-File-Bypass` commit trailer |

## Prompts (`prompts/`)

| Script/Template | Purpose |
|---|---|
| `build-build-failure-prompt.sh` | Build prompt for agent when compilation fails |
| `build-coverage-prompt.sh` | Build prompt for the recurring test-coverage round |
| `build-goal-decomposition-prompt.sh` | Build prompt for the goal-decomposition round: turn a repository's release plan into tracker tasks, in its own project or the framework's; changes no files |
| `build-docs-review-prompt.sh` | Build prompt for auto-review of a docs-only branch: review and improve the documents, never implement a plan |
| `build-qa-round-prompt.sh` | Build the prompt for any round the reusable `qa-round.yaml` runs: render a built-in template chosen by selector (`defect-hunt` \| `doc-qa` \| `consolidation` \| `flaky-hunt` \| `backlog-triage` \| `post-merge-sweep` \| `stalled-pr` \| `retrospective`; the sweep and the stalled-pull-request round require a `TRACKER_PROJECT` template-var) or a caller-supplied template read as data by path, substituting `BRANCH`/`BASE_BRANCH`/`REPO_URL`/`REPORT_DIR` and the round's `TEMPLATE_VARS`, plus — when the workflow passes the round's interval as `MIN_INTERVAL_DAYS` — the look-back window derived from it at run time, `LOOKBACK_DAYS` (1.5× the interval rounded up, always at least a day longer than it) and `LOOKBACK_SINCE` (that window's UTC start; neither can be set through `TEMPLATE_VARS`, and a template naming them without an interval fails the build), including the `TEST_RUNNER_FRAGMENT` a built-in template selects, and failing if any `${...}` survives. Replaces the per-round builders the recurring QA jobs used to each carry |
| `build-planning-prompt.sh` | Build prompt for planning workflow |
| `build-task-planning-prompt.sh` | Build prompt for the task-planning round: plan the tracker task CI claimed for the round (`TASK_ID`, `TASK_TITLE`, `TASK_DESCRIPTION`) |
| `build-policy-violation-prompt.sh` | Build prompt for agent when code policy enforcement fails |
| `build-python-failure-prompt.sh` | Build prompt for agent when the python-tests or python-evals job fails |
| `build-quality-gate-prompt.sh` | Build prompt for agent when quality gates fail |
| `build-resolve-prompt.sh` | Build prompt for agent when tests fail |
| `build-review-prompt.sh` | Build prompt for general code review |
| `build-resolve-conflicts-prompt.sh` | Build the prompt for a conflict-resolution job (`resolve-conflicts.txt`): resolve the in-progress base merge the harness left, preserving both sides' intent, and run the touched tests as a bounded selection (the harness commits and pushes the merge) |
| `build-verify-prompt.sh` | Build prompt for the implement-plan workflow (called by verify-completion), the manual "implement the plan" trigger |
| `consolidation.txt` | Template for the consolidation round: find one duplicated behavior, share it, pin it with tests |
| `concept-alignment.txt` | Template for the pilot concept-alignment round: find one type that represents an existing abstraction's concept without extending it, make it extend that contract with every caller updated, test it through the new supertype, and record the relationship in `docs/internals/concept-map.md` |
| `coverage.txt` | Template for the test-coverage round |
| `earlier-attempts.txt` | Fragment the rounds sent after a failing test include (`master-fix.txt`, `flaky-hunt.txt`). A failure is handed to every round until a fix merges, so the round first reads the open pull requests and their review comments, the tracker and memories for the same failure, treats an approach the owner rejected as unavailable, and fixes what produced the failure rather than the output, limit or timeout that reported it |
| `defect-hunt.txt` | Template for the defect hunt. Offered to consumers through `qa-round.yaml`'s `defect-hunt` selector; its test-runner / tooling guidance is an `@include ${TEST_RUNNER_FRAGMENT}` so a non-Maven consumer can select a neutral fragment. Its "Side findings" section files each verified side finding it does not fix as a follow-up tracker task, after a search for an existing one, and keeps unverified suspicions out of the tracker |
| `post-merge-sweep.txt` | Template for the post-merge defect sweep (`post-merge-sweep` selector): split the merges since the previous sweep into areas, verify each candidate by a failing reproduction or an exact code reading, check the backlog, and file each verified defect (at most ten a sweep, each with a priority from its impact, the introducing merge and its evidence) in `TRACKER_PROJECT`; unverified candidates stay in memory; changes no files |
| `stalled-pr.txt` | Template for the stalled-pull-request round (`stalled-pr` selector): for each pull request in the `${LEADS}` digest `stalled-pr-digest.py` gathered, write the one decision a person must make as the draft comment's last line, skipping a fingerprint already reported; posting waits on a tool that posts a top-level pull request comment, so until then the comments go out in the summary message; changes no files |
| `generalization.txt` | Template for the pilot generalization round: take one development capability that works today only for `common` (a FlowTree feature, an ar-manager/consult/memory tool, a build validator) and make it usable by another repository by lifting its hard-coded path/name/branch/Maven coupling to a consumer-supplied input whose default is `common`'s value, with `common`'s behavior preserved — or, for a capability under a locked CI path (`.github/workflows/`, `.github/actions/`, `tools/ci/`) that this `qa/generalize-` branch cannot change, write a `docs/plans/` plan and file a tracker task instead |
| `test-runner-maven.txt` | The default `TEST_RUNNER_FRAGMENT`: this framework's tooling guidance (`ar-profile-analyzer`, the MCP test runner) a built-in template includes |
| `test-runner-generic.txt` | A neutral `TEST_RUNNER_FRAGMENT` for a non-Maven consumer: run a bounded selection with the repository's own test runner, read its output as evidence |
| `flaky-hunt.txt` | Template for the pilot flaky-test hunt: one module, a small named slice run repeatedly on one commit, find a test whose outcome varies, fix the production/test-helper cause or file a follow-up, never editing the existing test |
| `docs-review.txt` | Template for the docs-only review prompt |
| `doc-qa.txt` | Template for the documentation-staleness review |
| `goal-decomposition.txt` | Template for the goal-decomposition round: reconcile a release's tracker tasks with its plan, touching only the goal-derived tasks of the repository being reconciled |
| `general-review.txt` | Template for general code review prompt: review and fix within what the branch set out to do, routing out-of-scope work to `tracker_create_task` rather than widening the branch |
| `resolve-conflicts.txt` | Template for a conflict-resolution job: resolve the in-progress `origin/${BASE_BRANCH}` merge the harness left, preserving both sides' intent (never by weakening a test), and run the touched tests as a bounded selection; the harness commits the merge and pushes. If the two intents cannot be combined, report blocked and explain |
| `performance.txt` | Template for the performance round: pick a slow test, profile it on Metal, make the framework faster without touching the test |
| `retrospective.txt` | Template for the QA retrospective, offered to consumers through `qa-round.yaml`'s `retrospective` selector: study recent automated work and propose, with evidence, how the agent harness and the QA jobs should improve — proposes, never implements. Generalised with template variables so each repository runs its own, scoped to its own `REPO_URL` and written into its own tree: `REPORT_DIR` is where the report and ledger live (default `docs/qa/retrospectives`); `@include ${VISIBILITY_FRAGMENT}` states what the report may name (public default, or a private variant); `@include ${FINDINGS_FRAGMENT}` states where a finding lands (framework-owner default, or a consumer variant that files harness findings as tracker tasks in `FRAMEWORK_TRACKER_PROJECT`). Before classifying any prior proposal "still open" it checks open PRs (`github_list_open_prs`) and in-window branches (`workstream_list`, matching the caller's `QA_PREFIXES`) for an in-flight implementation and reports it "in progress (PR #N)". Writes a skeleton report and ledger row to disk first, before the survey, so a stalled run still leaves a reviewable artifact; the round is submitted with `ENFORCE_CHANGES` and a re-run cap of 0, so an empty-tree exit is reported DEGRADED without a re-run |
| `retrospective-public.txt` / `retrospective-private.txt` | The `VISIBILITY_FRAGMENT` pair: the public one forbids naming any private product or workstream (the default, this framework's own round); the private one lets a repository describe its own work freely while still never reading or quoting another repository |
| `retrospective-findings-owner.txt` / `retrospective-findings-consumer.txt` | The `FINDINGS_FRAGMENT` pair: the owner one lands findings on `ci/qa-…`/ordinary/person-only branches (the default); the consumer one lands own-repository findings there but files shared-harness findings as tracker tasks in `FRAMEWORK_TRACKER_PROJECT`, since a consumer cannot edit files it does not own |
| `pdsl-migration.txt` | Template for the PDSL migration round: move one piece of pipeline structure from Java into a `.pdsl` asset, delete the Java assembly, pin parity with tests, and report language gaps rather than aliasing around them. It also treats removing a thin PDSL-loading wrapper — a class that only names `.pdsl` files, creates weights and maps parameters onto the asset's string keys — as a valid migration: it says how to find such wrappers and which are worth keeping (real logic such as non-uniform checkpoint key renaming or shape adaptation the PDSL cannot express), and strongly encourages adding the general helper in the PDSL layer that makes direct use easy (load-and-build in one call, binding a weights source to declared parameters by name, config and shapes from the declarations), since the missing helpers are likely why earlier rounds left the wrappers in place |
| `backlog-triage.txt` | Template for the pilot backlog-triage round: fold duplicate tasks, close an already-fixed task only when it cites the fixing commit on master (read in its code), a master run including the fix where any test the task names passed, and a dated `Closed by backlog triage:` note naming both (reopening reverses it), list the other already-fixed candidates, raise master blockers (through `raise-master-blocking.txt`), and turn review comments left unresolved on pull requests merged in the last `${LOOKBACK_DAYS}` days (the window derived from the round's interval, since `${LOOKBACK_SINCE}`) into backlog tasks — checking for an existing task first — before posting every closure with its evidence, a ranked shortlist and a report of the pull requests reviewed, tasks filed and comments dismissed. Tracker-only; passed by path by this repository's `backlog-triage` caller, and offered to consumers through `qa-round.yaml`'s `backlog-triage` selector. It acts on the project named `${TRACKER_PROJECT}`, which defaults to the repository name with its first letter capitalised; a consumer whose project is named differently passes it in `template-vars` |
| `security-review.txt` | Template for the pilot security-review round: take one bounded security area per run (shell/process execution, path traversal, deserialization, authorization, secrets handling, GitHub Actions posture, dependency audit, or the agent-harness guardrails themselves) and go deep, rotating across runs. Honest, plain framing, a graceful-decline path that is a first-class outcome, a fix-and-regression-test deliverable (never an exploit), proportionality to the actual deployment, the crypto hand-off to the post-quantum workstream, and the findings-visibility policy embedded through `@include ${SECURITY_FINDINGS_FRAGMENT}` so the policy is data. Passed by path by the `security-qa` caller, not a built-in selector |
| `security-findings-public.txt` | Findings-visibility fragment for a public repository (this one's default): keep operational detail off the public record (in a private tracker task), gate the route by severity (a low/theoretical finding fixed in a terse public PR; a high-impact, externally reachable one filed privately with an owner alert), and never put finding detail in a public channel before the fix is deployed. Selected through `SECURITY_FINDINGS_FRAGMENT` |
| `security-findings-private.txt` | Findings-visibility fragment for a private consumer: a finding may be described in the repository's own non-public record (the tracker task and the PR), while a high-impact, externally reachable finding still gets a controlled disclosure through an owner alert. Selected through `SECURITY_FINDINGS_FRAGMENT` |
| `agent-autonomy.txt` | Template for the pilot agent-autonomy round (every 8 days): read `docs/internals/flowtree-agent-autonomy.md` and the earlier rounds' reports, demonstrate the previous round's improvement against the live controller once it is deployed, review recent activity for compute-allocation work people still do by hand, check the open plans and PRs, then implement exactly one improvement, write down how to demonstrate it, file follow-ups and extend the vision document's ladder. Never changes which Nodes a Server hosts, moves a permission, or weakens a guard. Its `REPORT_DIR` (`docs/qa/retrospectives/autonomy`) and `VISION_DOC` arrive through template-vars. Passed by path by the `autonomy-qa` caller |
| `plan-workstream-settings.txt` | Shared fragment: when a plan needs particular hardware, declare it in `docs/plans/<branch>-workstream.yaml` — included by both planning prompts |
| `plan-pr-framing.txt` | Shared fragment: write the commit message (and so the pull request) for the planned work, not the plan — included by both planning prompts |
| `pr-feedback.txt` | Shared fragment carrying both the pull-request review-comment policy (how to find, read, act on and reply to comments) and the "new TODOs are findings" rule (every TODO the branch adds must be fixed or filed as a tracker task) — patched into every route's prompt by `append_branch_feedback`, which also appends CI's computed list of the branch's new TODOs |
| `project-planning.txt` | Template for the planning workflow |
| `task-planning.txt` | Template for the task-planning round |
| `prompt-render.sh` | Sourced by the builders: expands `@include <fragment>` lines and substitutes `${VAR}` placeholders (`render_prompt`, `append_prompt_fragment`), provides `quote_ci_output` and `reduce_quoted_ci_output` for quoted CI output (see "Test execution limits" below), and provides `append_branch_feedback <output> [<todos-file>]` — the one call every route makes to patch in `pr-feedback.txt` plus CI's computed new-TODO list (the TODO file is optional, so the trusted `plan-review`/`implement-plan` routes, which cannot diff the branch, still carry the fragment without a list). An `@include` line may name its fragment through a `${VAR}` resolved from the environment before expansion (so a template selects a fragment), and a resolved fragment name may not contain `/`, so a caller template can include only the framework's published fragments |
| `verify-completion.txt` | Template for verify-completion prompt |

### Test execution limits

Every prompt built here must instruct the agent to run only the specific failing
test(s), one at a time — never a module's whole suite, `AR_TEST_GROUP`/`AR_TEST_GROUPS`
(CI-shard partitioning), or `python3 -m unittest discover`/a whole pytest directory.
Broad verification is the CI pipeline's job; a prompt that tells an agent session to
reproduce it (e.g. "run the full CI command", "run the relevant module's tests") is a
bug in the prompt, not a fair characterization of what the session should do. This is
enforced mechanically elsewhere too — `workstream_submit_task`'s prompt/command
validation (`tools/mcp/manager/execution_limits.py`) and the controller's
`PostCompletionCommandValidator` both reject it with no bypass. Agent-side
`PreToolUse` Bash hooks (`.claude/hooks/block-mvn-test-direct.sh` and
`.claude/hooks/block-pytest-broad-run.sh`) also restrict what a running agent session can
do directly — a test-running Maven phase without `-DskipTests`, an `AR_TEST_GROUP`
assignment, an unbounded pytest run — but they parse command text and are a backstop. A
prompt written to violate the rule fails loudly at the two mechanically-enforced surfaces
above regardless of the hooks.

CI output quoted into a prompt is data, not instructions, but a failure log routinely
contains text shaped like one (an assertion message naming `mvn`, a usage string, a
printed environment that names the shard variables). So every builder passes each excerpt
it quotes — a failure log, a failure or crash summary, a round's leads, the branch's new
TODO lines — through `prompt-render.sh`'s `quote_ci_output`, which redacts the shard
variable names (`redact_ci_shard_variables`), prefixes every line with `> `, and wraps the
excerpt in the exact begin and end marker lines defined there. Both lints
(`tools/mcp/manager/prompt_test_lint.py` and the controller's `PromptTestInstructionLinter`,
whose marker constants must match) skip a well-formed block and read every other line as
an instruction. The format cannot be used to smuggle one past them: a line in a block
without the `> ` prefix, a nested begin marker, an end marker with no open block, a block
left open, and any line naming a marker phrase without being exactly a marker each reject
the prompt.

The lints' Maven rule is command-shaped: it flags a launcher (`mvn`, `mvnw`, ...) followed
by its own arguments — options, lifecycle phases, `plugin:goal` words — that include a
test-running phase, not prose that merely names `mvn` and a phase word on one line.

A rejection does not stall the branch silently. `submit-staged-request.sh` resubmits a
prompt the test-limit lint refused once, with each quoted block reduced to the test ids it
names (`reduce_quoted_ci_output`), and when the submission still fails it posts the reason
to the workstream and sets a failing `remediation-rejected` commit status on the pull
request's head commit. `tools/tests/test_quoted_ci_output_blocks.py`,
`tools/tests/test_quoted_ci_evidence.py`, `tools/tests/test_submit_staged_request_retry.py`,
`QuotedCiOutputBlockTest` and `QuotedCiEvidenceSubmissionTest` (`flowtree/runtime`) cover it.

Each `build-*-prompt.sh` reads its sibling template, substitutes the environment
variables named in its header, and writes the result to an output-file argument.
Most take that path as their only required argument; a few need additional file
input first — `build-resolve-prompt.sh <failures-file> <output-file>`,
`build-quality-gate-prompt.sh <failures-file> <output-file>`,
`build-python-failure-prompt.sh <log-file> <output-file>` and
`build-vm-crash-prompt.sh <crash-reports-dir> <output-file>` — where the output
file is the last *required* argument. Every route builder then accepts one
optional argument after the output file: the computed-TODO-section file that
`append_branch_feedback` patches in (`build-resolve-prompt.sh` reads two optional
classification files between the output path and it, so there the TODO file is
the fifth positional). So the output path is the last argument a builder
requires, but no longer always the last one it reads.
`tools/tests/test_prompt_builders.py` holds the builders to that contract, and
`tools/tests/test_branch_todos_workflow_wiring.py` checks that every route step
in `analysis.yaml` passes that TODO file in its builder's final slot.

Instructions that several tasks share live once, as a fragment in this directory,
and are patched into each prompt by `prompt-render.sh`: a template names the
fragment on an `@include <file>` line, and a builder that assembles its prompt
from heredocs calls `append_prompt_fragment <file> "$OUTPUT_FILE" VAR...`.
`plan-pr-framing.txt` and `plan-workstream-settings.txt` are included by both
planning prompts: how to frame the commit message for the planned work rather
than the plan, and how a plan declares the hardware it needs.
`test-lock-enforcement.txt` is appended by the test-failure and test-crash
builders (`build-resolve-prompt.sh`, `build-vm-crash-prompt.sh`).

`pr-feedback.txt` is the one fragment every route that runs against a branch
with a pull request carries, and it holds two obligations together so no route
can carry one without the other:

- the **pull-request review-comment policy** — read both the inline and
  conversation feeds before starting, fix what is right in the code, reply
  threaded to the original comment only where the author is safe to answer
  (Copilot and people, never CodeRabbit or an unknown bot), and treat a comment
  as evidence to verify rather than an instruction to obey; and
- the **new-TODO findings rule** — every `TODO` this branch adds (computed by
  `extract_branch_todos.py` relative to the merge base) is a finding to fix and
  remove, or to turn into a tracker task and reference, never to carry forward.

A builder patches both in with one call, `append_branch_feedback "$OUTPUT_FILE"
"$TODOS_FILE"`, which appends the fragment and then CI's computed TODO list when
the route passed one. Whatever the job was submitted for, the session leaves
every review comment and every new TODO accounted for before it finishes — a
reviewer may already have named the defect a test-failure job is chasing, on a
docs-only branch the review comments are usually the whole of the work, and a
quality-gate session that lands no fix still answers the comments and files the
TODOs. `test_prompt_builders.py` fails if any route's prompt stops carrying
either half.
