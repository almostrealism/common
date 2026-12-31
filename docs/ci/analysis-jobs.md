# Build and Test Jobs

What each non-remediation job of `analysis.yaml` covers: the build, the branch
checks, the Python suites and the CPU test jobs, and how they depend on each
other. Part of the CI reference indexed by
[`.github/CLAUDE.md`](../../.github/CLAUDE.md).

## What the `python-evals` job covers

Runs the consult evaluation set, `python3 -m unittest discover -s
tools/mcp/manager/eval`. The evals run the real consult pipeline over the
documentation corpus and snapshot index staged from the checkout (the corpus as
the ar-manager Dockerfile's `docs` stage copies it), so their inputs are the
repository's docs and sources, not only Python. They used to run inside
`python-tests`, which is gated on Python sources: a docs-only change broke them,
nothing ran them on that pull request, and the breakage first appeared after
merge, in `coverage-qa` (which runs the same discovery as `python-tests`).

`eval/` is deliberately **not a package** (no `__init__.py`), so the
`tools/mcp/manager` discovery in `python-tests`, and in
`fetch-latest-coverage.sh`, does not reach it. Gated on `evals_changed`, which
fires on a change to any file under the trees the Dockerfile's `docs` stage
stages: the corpus and the snapshot index are built from those trees, and the
index records *every* file under them in its `paths` set — not only the doc and
source suffixes it reads for content — which the consult pipeline checks
path-shaped mentions against, so a file of any type being added, renamed or
deleted can change the eval's grading. That root set is exactly what
`run_consult_eval._docs_stage_copies()` parses from the Dockerfile;
`tools/mcp/manager/Dockerfile` (whose COPY directives define it) and the eval
data both live under `tools/` and are covered with it. It is **not** gated on
`code_changed` (see the sanctioned exception under "Changing layer flags" in
[`.github/CLAUDE.md`](../../.github/CLAUDE.md)).
Depends only on `changes`. Uploads `python-evals-output`
on failure, which `auto-resolve-python` quotes alongside `python-tests-output`.
Part of `all-checks` (skipped → treated as passing).
`tools/tests/test_python_evals_job.py` pins all of this.

A scripted eval answer cites evidence by content, `[D:<path>@"<phrase>"]`,
never by line: the corpus is the live checkout, so a line anchor moved to
another chunk whenever anything above it was edited. A line anchor is rejected.

## What the `agent-volume-isolation` job covers

Runs the Python validator (`tools/ci/validate_agent_volume_isolation.py`) and its
unit tests, enforcing that FlowTree agent jobs cannot share a writable volume.
Agents run as one host Server per machine whose container Nodes start one
container per job, so the isolation lives in that launch: each job gets a
distinct `/agent-transcripts` subdirectory and no other writable mount, and SSH
keys are mounted read-only (`DockerNodeTest.eachJobGetsAnIsolatedTranscriptDirectory`
and `sshKeysAreMountedReadOnly`, which run in `test-flowtree`). The validator
holds the agent compose file to building the worker image: an agent service
that declares `volumes`, `volumes_from`, `restart`, `command` or `entrypoint`
(directly or through `extends`) fails as a Server-in-a-container service, a file
with no agent service fails, and the cross-agent sharing and guard-drift checks
still apply to any compose file it is given. The sharing check fails closed: a
source whose position it cannot know (relative against absolute, a home
directory, an unset variable) counts as overlapping, mounts taken through
`volumes_from` or `extends` count as the service's own, and an agent that may run
more than one replica shares its writable mounts with itself. Path-gated on `agent_isolation_changed`, which also watches
`DockerNode.java`, `DockerCliContainerLauncher.java` and
`PodmanCliContainerLauncher.java`; depends only on
`changes` (no Maven build). Does not upload coverage. Part of the `all-checks`
gate (skipped → treated as passing).

## Branch checks: test integrity, the CI file lock, the pom.xml structure lock, and agent-commit-validation

Four separate checks hold a branch's change set, each in the job where it
belongs:

- **`test-integrity-check` is the test rule.** An existing test may be edited
  but not weakened: `detect-test-hiding.sh` (Java patterns) and
  `detect-python-test-hiding.sh` (every base-branch `def test_*` survives, and
  a test file's assertion count does not fall), plus the
  enforcement-tampering check and the exfiltration guard. Instructions to
  agents cite this rule, not a stricter one.
- **The CI file lock runs in `changes`.** `check-ci-file-lock.sh` fails the
  first job when a branch not named `ci/...` changes `.github/workflows/`,
  `.github/actions/`, `tools/ci/` or `.claude/hooks/` (a controller-signed `Sensitive-File-Bypass` trailer lifts it).
  It needs only git, so a violating branch never gets as far as `build`.
  Nothing is dispatched for it: every other job needs `changes`. The harness
  applies the same lock before a commit exists (`protectCiFiles` in
  `FileStager`, on for every job but a signed-bypass or `ci/...` one), so an
  agent's workflow edit is dropped at staging rather than failing a pipeline.
  A signed bypass covers only the commits that carry it: every commit that
  changes a CI file must carry its own valid trailer.
- **The pom.xml structure lock also runs in `changes`.**
  `check-pom-structure.sh` fails the first job when a branch not named
  `structure/...` adds, removes or rewrites a `<dependency>`,
  `<dependencies>`, `<dependencyManagement>`, `<module>`, `<modules>` or
  `<parent>` entry in any `pom.xml`, compared with the merge base. Versions,
  properties and coordinates of existing entries pass on every branch. The
  definition is `.claude/hooks/lib/pom_structure_check.py`, shared with the
  agent edit hook `block-pom-write.sh`. Both the script and the classifier are
  read from the merge base (else `origin/master`, else — only on the branch
  that introduces them — the head), never from a head that already has a
  trusted copy, so editing either on the branch exempts nothing. A
  `structure/` branch does not unlock CI files, and a `ci/` branch does not
  unlock pom structure. There is no signed bypass. The harness applies the
  same exemption to `MavenDependencyProtectionRule`.
  `tools/tests/test_pom_structure_lock.py` runs the step itself.
- **`agent-commit-validation` rejects a change set that only edits master's
  tests** — every changed file a test file that exists at the merge-base, none
  of them gaining a new test. Those tests pass on master, so such a change set
  can only change what the suite reports. The job fails when it blocks, and
  the `override_integrity_checks` dispatch input lets a run through for a known
  false positive, as it does for the integrity checks. A head from before these
  checks were split carries the old validator; its retired exits (2, 4) are
  passed with a notice, and `check-quality-gates.sh` does not report their
  reasons to an agent.

All three scripts are on `test-integrity-check`'s protected list, and
`tools/ci/agent-protection/test-branch-checks.sh` covers them (run by
`python-tests` when `agent_protection_changed`).

## What the `build` job covers

The `build` job always runs when `code_changed=true`. It is the critical path
blocker for every job that compiles, tests or analyses the project, so it MUST
stay as short as possible; jobs that need only git do not wait for it (see
"Branch checks that need no build" below). It runs `mvn install -DskipTests`
and nothing else: it does not run tests and does not upload coverage.

**Its runner is chosen by the `select-build-runner` job**, which asks the
FlowTree controller for an idle self-hosted fleet carrying `ar-build` and falls
back to GitHub-hosted `ubuntu-latest` (see "Controller-driven build-runner
selection" below). Because it can run on either a hosted or a self-hosted
runner, its JDK and Maven-repository steps are keyed on `runner.environment`:

- **JDK.** `github-hosted` keeps `actions/setup-java`; `self-hosted` uses the
  shared `./.github/actions/select-jdk` action (no download), exactly as the
  self-hosted test lanes do.
- **Maven repository.** `github-hosted` restores the deliberately-built cache
  the `maven-cache` job produces, through `restore-maven-cache`; `self-hosted`
  uses `./.github/actions/select-maven-repo` (its host's persistent shared cache,
  else a per-runner subdirectory) and exports `MAVEN_REPO`.
- **Clear and upload.** The "Clear previously installed project artifacts" step
  and the artifact upload both use the repository Maven actually reads —
  `$MAVEN_REPO` when the self-hosted step set it, otherwise `~/.m2/repository`.
  On a self-hosted runner `MAVEN_REPO` is a per-runner subdirectory of the shared
  cache, never the shared root, so clearing `org/almostrealism` never touches a
  repository another runner shares. The clear step resolves the path once, in
  the shell, and publishes it as its `path` output; the upload's `path` input is
  `${{ steps.project-artifacts.outputs.path }}`. It never reads `env.MAVEN_REPO`
  in an action input, for the same reason the restore steps copy in the shell
  (see "Sharing the build").

`build` is **not** given `-T` (parallel reactor). `studio/compose` unpacks
`engine/ml`'s `proto`-classified artifact, which is attached at `ml`'s package
phase (the MDEP-98 ordering the `maven-cache` warm works around); a parallel
reactor is error-prone around that cross-module package-phase attachment, and a
clean `-T` build could not be verified here, so the conservative single-threaded
`mvn install -DskipTests` stands. The serial build is already short enough that
the runner choice, not `-T`, is where the time is won.

## Controller-driven build-runner selection

The `build` job's runner is chosen at run time by a small `select-build-runner`
job, so `build` lands on whichever self-hosted fleet is idle rather than on a
machine dedicated to it. The two jobs are wired like this:

```yaml
  select-build-runner:
    runs-on: ubuntu-latest
    outputs:
      runs_on: ${{ steps.select.outputs.runs_on }}
    # one inline-shell step: curl GET /api/runners/select?required=ar-build

  build:
    needs: [changes, select-build-runner]
    runs-on: ${{ fromJSON(needs.select-build-runner.outputs.runs_on) }}
```

**What the selector asks.** It calls the FlowTree controller's
`GET /api/runners/select?required=ar-build` through the Cloudflare Access tunnel
(`FLOWTREE_CONTROLLER_URL` plus the `FLOWTREE_CF_ACCESS_CLIENT_ID` /
`FLOWTREE_CF_ACCESS_CLIENT_SECRET` service token, the same credential the QA and
remediation submitters hold). The controller monitors the organization's
self-hosted runners through its existing GitHub token (`RunnerMonitor` /
`GitHubProxyHandler.listOrganizationRunners`, cached a few seconds) and returns
the `runs-on` label list of the first fleet, in a configured preference order,
that has an online, idle runner carrying `ar-build` — or `["ubuntu-latest"]`
when none does. The default preference is the CUDA fleet (`ar-ci-cuda`), then the
OpenCL/ROCm fleet (`ar-ci-cl`), then the Linux CPU fleet (`ar-ci`), then macOS
last (its runners are the scarcest). The owner reorders it with no commit by
setting `AR_CI_RUNNER_FLEET_PREFERENCE` on the controller.

**It never blocks or fails `build`.** The selector runs only inline shell over
that one API call, checks out no pull-request code (it holds the controller
credential, so the trust rule "No job that runs pull request code holds
controller credentials" applies — it is written like `register-workstream` and
`cancel-superseded-test-runs`), and **falls open to `["ubuntu-latest"]` on any
problem** (controller unreachable, timeout, bad JSON), with a notice in the step
summary. A fork pull request always builds hosted (it gets no secrets anyway,
and must never reach a self-hosted runner holding a PAT and a persistent Maven
volume). The repository variable `BUILD_FORCE_HOSTED`, set to any value, is the
emergency override that forces `ubuntu-latest` with no commit.

**The race is accepted, not engineered away.** A runner the controller reported
idle can become busy between selection and assignment; GitHub then queues
`build` until a runner matching the chosen labels is free. This is a brief wait,
not a failure, and trying to prevent it (reservations, retries) would add far
more complexity than it saves.

**Why a self-hosted fleet carries `ar-build` is a correctness point, not a
convenience.** The selection only ever lands `build` on a runner that is online,
idle and carrying `ar-build`; `build` produces only jars, so it needs no GPU and
no particular architecture, and it is bounded, so sharing a fleet with its test
lane costs at most a short queue, never correctness. If the controller's token
loses the organization "Self-hosted runners" read permission, the `/api/runners`
endpoint says so in its response and the selector falls open to hosted — it is
never silently stuck hosted with no explanation. The `select-build-runner` job is
scoped to `build` today, but the endpoint takes the required label and fleet
preference as inputs, so another job could reuse it.

## What the `maven-cache` job does

Produces the Maven dependency repository every GitHub-hosted job restores, so
the hosted jobs no longer rely on `actions/setup-java`'s `cache: maven` — which
saved the local repository only on a miss, from whichever hosted job finished
first (one that did not run jacoco), and so left `jacoco-maven-plugin` out of the
cache and re-downloaded it from Maven Central on every run. The job resolves the
full plugin and dependency set on purpose (`mvn package -DskipTests`, then
`dependency:go-offline`/`resolve-plugins`, the checkstyle plugin, and the
jacoco-cli distribution the `analysis` job unzips) and saves it with an explicit
`actions/cache` under a key of the pom hashes plus the manual
`HOSTED_MAVEN_CACHE_VERSION` prefix, with a `restore-keys` fallback. It warms
through `package`, not `test-compile`, because `studio/compose` unpacks
`engine/ml`'s `proto`-classified artifact in `generate-sources` and that artifact
is attached at `ml`'s package phase — so `test-compile` leaves the reactor
dependency unpackaged and the unpack fails deterministically (MDEP-98), which is
why the warm failed on every run until this was fixed. `package` does not
`install` (`build` remains the only job that installs), so the separation from
`build` holds. It saves
only when the warm step succeeded: cache keys are immutable, so a partial
repository saved under the exact key would stop every later run from re-warming;
a failed warm leaves the key unclaimed for the next run to fill. Gated on
`code_changed` like `build`; depends only on `changes`. **Nothing depends on it**
— it maintains the cache for subsequent runs (master's cache is readable by every
PR) rather than sitting on the critical path, so a warm-cache failure never
blocks a build or test lane. Every hosted Maven job restores it read-only through
the shared `restore-maven-cache` composite action (so no consumer re-saves a
partial repository), and a miss falls back to the network with the retry/backoff
in `.mvn/maven.config`. See "Hosted (`ubuntu-latest`) jobs" under "Maven
dependency caching" in `tools/ci/README.md`;
`tools/tests/test_hosted_maven_cache.py` pins the wiring, including that the save
and restore keys cannot drift.

## Re-run jobs and artifacts

A retry ("Auto-Resolve Submit" re-running failed jobs) runs jobs again inside
the same workflow run, so two rules hold for every artifact:

- **Every upload sets `overwrite: true`.** `upload-artifact@v4` refuses a name
  already used in the run otherwise, so a re-run job's `if: always()` upload
  would fail even when its tests passed, and `auto-resolve` on a retry would
  read the earlier attempt's report.
- **A download that can span attempts uses the REST route** (`github-token`,
  `repository`, `run-id`, with `actions: read`): the default lookup 404s on an
  artifact uploaded in an earlier attempt.

`tools/tests/test_build_artifact_sharing.py` pins both. One gap remains: a
re-run job that uploads nothing (it crashed before writing any report) leaves
the earlier attempt's report in place. The job still fails, so a remediation is
still warranted, but its prompt can name the earlier failures.

## Sharing the build

`build` is the only job that runs `mvn install`. It clears the
`org.almostrealism` tree the Maven cache restored, installs, and uploads that
tree as the `maven-installed-artifacts` artifact. Every job that used to run its
own `mvn install -DskipTests` — the three `tools` policy checks,
`test-flowtree`, every test lane, and `analysis` — downloads it instead:

- Jobs run `mvn test -pl <module>` with no `-am`, so Maven takes every other
  module from the local repository. "Download build artifacts" fetches
  `build`'s jars into `runner.temp`, and "Restore build artifacts" copies them
  into the repository Maven reads: `$MAVEN_REPO`, which the self-hosted lanes'
  "Select Maven repository" step exports (the shared `select-maven-repo` action —
  it prefers a host's persistent shared Maven cache and otherwise isolates per
  runner; see "Maven dependency caching" in `tools/ci/README.md`), otherwise
  `$HOME/.m2/repository`. The copy is done by the shell on purpose: those are
  environment variables, and an action input cannot rely on seeing a value an
  earlier step wrote to `GITHUB_ENV`.
- `analysis` downloads the jars to a temporary directory and hands the main
  ones to JaCoCo as `--classfiles`, rather than rebuilding for `target/classes`.

The restore is a download step and three lines of shell, not a script, on
purpose: a pull request runs the workflow from its merge with the base but
checks out its own head, which may predate any script added for this. A new
job that needs the project's artifacts restores them the same way and lists
`build` in `needs`; do not add another `mvn install`.

`checkstyle` does **not** depend on `build` and does not install anything: the
Checkstyle rules are Checkstyle's own modules and `checkstyle:check` resolves
no project dependencies, so it runs straight from the sources, in parallel
with `build`. Do not add an `mvn install` back to it.

## Branch checks that need no build

`test-integrity-check`, `checkstyle-integrity-check`, `deception-audit`,
`agent-commit-validation` and `assertion-density-report` read git history and
sources with bash (and python3, for the exfiltration guard verifier); none sets
up a JDK or restores `maven-installed-artifacts`. They need `changes`, not
`build`, and run in parallel with it, each gated on `code_changed` — the
condition they used to inherit from `build`. A broken build therefore no longer
hides their verdicts, and the test lanes, which require both `build` and
`test-integrity-check` to succeed, start as soon as `build` and the policy
checks finish rather than after a further serial step.
`tools/tests/test_build_artifact_sharing.py` pins this. A check added to this
group must stay free of Java; one that needs the project's classes restores the
artifacts and lists `build` in `needs`, as above.

## What the `private-reference-check` job covers

A public repository's pull request is public text, so its title, description
and commit messages must not name or link a private repository or product. In
particular a dependent repository's pull request never points back at the
private main repository's; only the main repository's pull request may mention
the dependent ones. The controller already refuses such a write when it makes it
(see "Private repositories and products" in
`flowtree/runtime/docs/git-operations.md`); this job catches the text however it
got there. It runs `tools/ci/check_private_references.py PR_NUMBER`, which reads
the pull request live through the API and:

- passes at once when the repository is itself private;
- finds a configured private product name (`AR_PRIVATE_PRODUCT_NAMES`) or a
  configured private repository (`AR_PRIVATE_REPOSITORIES`, as a slug or in any
  GitHub URL), read from the repository or organization variables of those
  names, which are never written into this repository;
- asks GitHub about every other repository the text links or cross-references
  (`owner/repo#N`), and finds each one GitHub does not show to be public;
- fails, rather than passes, text it could not fully check: more than 20
  repositories to look up, or a lookup that GitHub did not answer.

It prints the place (title, description line, commit and line) and kind of a
finding, never the matched text or the configuration, since the job log is as
public as the pull request. It runs on every pull request with no path gate,
needs only `changes`, and is in `all-checks`. The script comes from the default
branch when it is there, so a branch cannot change the check that judges it.
`tools/tests/test_check_private_references.py` pins it.

## Every module with tests must be named by some job

A Maven module whose tests no job runs is worse than one with no tests: new
tests get added there and silently never execute, so the module reads as
covered. **Whenever you add a module to the root `pom.xml`, add it to a test job
in the same change**, even if it has no tests yet — that way the first test
committed to it runs immediately.

To audit the current state:

```bash
CI_RUN="base/hardware base/io engine/utils engine/utils-http engine/ml engine/render \
engine/audio extern/ml-onnx studio/music studio/compose studio/spatial studio/experiments studio/bioscience \
tools $(python3 tools/ci/flowtree-modules.py 2>/dev/null | tr ',' ' ')"
for f in $(find . -maxdepth 3 -name pom.xml | grep -v target | sort); do
  m=$(dirname $f | sed 's|^\./||'); [ "$m" = "." ] && continue
  n=$(find "$m/src/test" -name '*Test*.java' 2>/dev/null | wc -l); [ "$n" -eq 0 ] && continue
  case " $CI_RUN " in *" $m "*) ;; *) echo "UNCOVERED: $m ($n test files)";; esac
done
```

Keep `CI_RUN` above in sync with the `-pl` arguments in the job steps. The
flowtree modules need no entry: `test-flowtree` reads them from the reactor (below),
and the audit does the same.

## What the `test-flowtree` job covers

Runs one Maven invocation over **every** flowtree module and uploads JaCoCo
coverage as `coverage-flowtree`. The module list is not written in the workflow:
the "Resolve the flowtree modules" step runs `tools/ci/flowtree-modules.py`, which
reads the root `pom.xml`'s `<modules>` and passes every entry under `flowtree/` to
`-pl`. A module added to the family, such as the controller module the FlowTree
controller separation creates or a separate module for the coding-agent jobs, is
tested from the commit that adds it to the reactor, with no CI change. The step
fails, with an `::error::` per problem, when one of today's six modules
(`flowtree/api`, `base`, `python`, `agents`, `graphpersist`, `runtime`, its
`--require` floor) is no longer in the reactor, when a `flowtree/<name>/pom.xml`
exists that the reactor does not list, or when a reactor module has no `pom.xml`.
It prints a notice for each `--planned` module (`flowtree/controller`,
`flowtree/jobs`) saying whether it exists yet; that list only reports. Removing a
module from the family therefore takes a `ci/` change to the floor, as removing
it from the old explicit list did. `api` and `python` carry no tests today and are
tested anyway, per the rule above.

After the tests, "Require the platform barrier tests to have run" runs
`tools/ci/require-tests-ran.py` for each test class that is a FlowTree platform
barrier (today `PlatformIndependenceTest`, the reference ban the controller
separation plan adds to the runtime). While a class has no source the step prints
a notice and passes. Once it exists, its module must hold a surefire report for it
with at least one case and none skipped, failed or in error, so a `@TestProperties`
flag the `pipeline` profile skips, an assumption, or a move out of the reactor's
test path cannot switch the barrier off while the job stays green. A barrier test
class with another name is added to that step on a `ci/` branch. Gated on the same
validation prerequisites as the `test` job (`code-policy-check`,
`test-timeout-check`, `duplicate-code-check`, `test-integrity-check`) and runs in
parallel with `test`. Extracted from `build` because flowtree tests are slow and
would otherwise block every other job.

Also uploads Surefire reports as `surefire-flowtree` with `if: always()`, so a
`test-flowtree` failure is auto-resolved with the specific failing tests named,
not just a generic crash prompt. See "Auto-resolve's required-test-job
coverage" above and `tools/ci/README.md`.

## What the `test` job covers

Runs the main test suite for engine/domain/compute/base layers as a single
(non-matrix) job: `base/hardware`, `engine/utils`, `engine/ml`, `engine/render`
and `base/io,engine/utils-http`. It is driven by native RAM rather than the GPU
memory ceiling the accelerator lanes split around, so it no longer shards
`engine/utils`/`engine/ml` across groups. Skipped when none of those layers
change. Uploads `coverage-cpu`.

## What the `test-media` job covers

Runs `engine/audio`, `studio/music`, `studio/compose`, `studio/spatial`,
`extern/ml-onnx,studio/experiments` and `studio/bioscience` on a GitHub-hosted
`ubuntu-latest` runner as a single (non-matrix) job, like `test`. Runs after `test` (CPU lane, below). Skipped when
none of studio/extern/engine/domain/compute/base change. Uploads `coverage-media`.

## Tests excluded from the pipeline profile

`@TestProperties(excludeProfiles = TestUtils.PIPELINE)` makes `TestDepthRule`
skip a method via `Assume.assumeTrue()` when `AR_TEST_PROFILE=pipeline`, while
leaving it runnable locally. This is the sanctioned mechanism for a test CI
cannot host — prefer it over an early `return`, which reports the test as
**passed**. Note that `@TestDepth` and `longRunning()` will not do this: the
pipeline profile deliberately ignores both.

The table below lists the original three uses, each there because the test
needs an asset or port the runners do not have. It is **not** the full set:
about forty methods now carry the annotation (mostly heavy studio/compose
benchmarks), with no central registry, and nothing in `test-integrity-check`
flags the annotation being added to an existing test.
`knownIssue = true`, `highMemory = true`, and `audioDeviceRequired = true` also
always skip under the pipeline profile. (`audioDeviceRequired` additionally skips
under any profile on a host with no audio output, so CI runners with a working
device never play a test aloud.) Run `grep -rn "excludeProfiles *=" --include='*.java' .` for
the current list, and see
[`docs/internals/test-skip-gating-prevention.md`](../../docs/internals/test-skip-gating-prevention.md)
for why adding any of these to an existing test must be treated as a skip, and
for the proposed ledger that would make each one a reviewed declaration. Drop
an annotation once the test's reason no longer applies:

| Test | Reason |
|------|--------|
| `OnnxPrototypeDiscoveryTest.discoverWithOnnxFeatures` (studio/experiments) | `Assert.fail()`s without the ONNX encoder/decoder models and a real sample library |
| `OnnxAutoEncoderTests.encode` (extern/ml-onnx) | loads a model from `assets/stable-audio`; NPEs from the ONNX runtime when absent |
| `EventDeliveryTest.deliver` (engine/utils-http) | binds fixed port 8080 (`BindException` if occupied) and sleeps 57s while asserting nothing |

In all three cases the **module** stays in the test matrix, so a test added
there later runs with no further wiring. That is the point: exclude a method,
never a module.

## A `needs` chain requires `!cancelled()` to tolerate a skipped stage

GitHub applies an implicit `success()` when a job-level `if:` contains no status
check function (`always()`, `!cancelled()`, `failure()`, `success()`), and that
`success()` covers **every job upstream**, not only the ones in `needs`. A
`needs.<job>.result == 'skipped'` clause is therefore **dead code** on its own —
the dependent job is skipped before the `if` is evaluated — and a job whose
direct `needs` all succeeded is still skipped when any job further up was
skipped or failed. That is how run 35998737943 skipped `auto-review-submit`:
`auto-review` succeeded and staged a request, but `python-tests`, upstream of
it, had been skipped. `auto-review` and `auto-resolve-python` run exactly when
`python-tests` was skipped or failed, so both submit jobs start their `if:` with
`!cancelled()` and check the producer's `result` explicitly.

Every lane-chained job (`test-media`, `test-media-mac`, `test-media-cl`,
`test-media-cuda`) starts its `if:` with
`!cancelled() &&` for this reason. Their explicit `result == 'success'` checks
on `build` and the four validation jobs already exclude every failure path, so
`!cancelled()` does not weaken the gate — it is what makes the gate run at all.
Never add a lane stage that depends on a layer-gated stage without it.

## What the `analysis` job does

Waits for `build`, `test`, `test-flowtree`, `test-media`, `test-mac`,
`test-media-mac`, `test-cl`, `test-media-cl`, `test-cuda` and `test-media-cuda`
(any may be skipped). The mac, CL and CUDA jobs upload no coverage; they are
in `needs` so that the input to `analysis` is not narrower than the input to
`all-checks` — `auto-resolve` depends on `analysis`, so on its attempt it does
not proceed until the same set of jobs that decide `all-checks` has reported. Downloads all
`coverage-*` artifacts, merges them with JaCoCo CLI, generates an XML report for
Qodana. The `mkdir -p all-coverage` guard ensures it tolerates missing artifacts
when test jobs are skipped.
