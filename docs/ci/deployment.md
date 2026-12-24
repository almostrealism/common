# Image Builds and Deployment

The `docker-build` and `deploy-rehearsal` jobs and the `Deploy Controller Stack`
workflow. Part of the CI reference indexed by
[`.github/CLAUDE.md`](../../.github/CLAUDE.md).

## What the `docker-build` job covers

Builds the controller-stack images (`ar-manager`, `ar-memory`, `ar-tracker`) so
a packaging break surfaces on the PR instead of at deploy time. Build only —
nothing is pushed or started. Path-gated on `images_changed` **and nothing
else** (see the flag-contract exception above), depends only on `changes` (no
Maven build). Uploads no coverage, so it does **not** appear in
`analysis`'s `needs`; it **is** part of `all-checks` (skipped → treated as
passing), like `agent-volume-isolation`.

The `images_changed` flag covers everything that goes *into* an image: the
Dockerfiles, `.dockerignore`, the controller compose file, `tools/mcp/`,
`tools/tracker/`, and — because ar-manager bakes the documentation corpus into
its image — `docs/` and `CLAUDE.md`. A docs-only change genuinely produces a
different image, so it is not treated as a docs-only skip here.

The job asserts more than "the build exits 0": it counts the markdown/HTML
files inside the built ar-manager image and fails if the corpus is missing or
truncated, and fails if any `.java` file survived the pruning stage.

**It does not build `flowtree-controller` or the agent image, and it starts
nothing.** `deploy-rehearsal` (below) is what proves the stack deploys; this
job remains as a fast, path-gated check of the corpus and the build context.
Before the rehearsal existed the gap cost several failed deploys, among them: a root `.dockerignore` rule added for ar-manager excluded
`**/target/`, which both of those images COPY from, and nothing caught it until
the deploy ran. `tools/tests/test_dockerignore_consistency.py` now covers that
specific class of break statically — it cross-references every Dockerfile's
COPY sources against the ignore rules with no daemon required. A break that
static analysis cannot see (a bad base image, a missing file) still surfaces
only at deploy. This
matters because `_get_docs()` in `server.py` degrades **silently** when the
corpus is absent — a broken image would start cleanly and simply answer without
documentation grounding, which no startup check would catch.

## What the `deploy-rehearsal` job covers

It performs the deploy on every change, short of replacing the running stack:
`./flowtree/runtime/rebuild.sh --rehearse --agents`, the same script the
deploy runs. That is the deploy's own Maven build, every image the deploy
builds (controller stack and agent worker image, `--no-cache --pull`), and the deploy's
own preflight, which starts `ar-memory`, `ar-tracker`, `flowtree-controller`
and `ar-manager` from the new images in an isolated project and requires every
healthcheck to pass and ar-manager's documentation corpus to be present. It
then exits: nothing is swapped or pruned. The images are built under the
compose project `flowtree-rehearsal`, so a rehearsal run by hand on the deploy
host never retags the live stack's images, and every host path the stack uses
derives from `FLOWTREE_HOST_DIR`, which the job points at a scratch directory.

There is deliberately no second description of the deploy: whatever the deploy
builds or starts, the rehearsal builds or starts, because it is the deploy.
And it carries **no path gate** — a path list is a guess at what the images
depend on, and that guess (plus building without starting) is how
`ModuleNotFoundError: memory_text` and an agent image that did not build both
reached the deploy with a green pipeline. It runs in validate runs (`All
Checks`) and in master's push run (`Test Checks`), on `ubuntu-24.04-arm`
because the deploy host builds `linux/arm64` images. It is skipped only in a
`deployment`-started test run. Uploads no coverage, so it is **not** in
`analysis.needs`; it **is** in `all-checks`.
`tools/tests/test_deploy_rehearsal.py` and `test-rebuild.sh` pin it.

**In master's push run it also publishes what it tested.** After the rehearsal
passes, the `Publish the rehearsed images` step pushes the four controller-stack
images the job just built and preflighted (`ar-memory`, `ar-tracker`,
`flowtree-controller`, `ar-manager`) to GHCR as
`ghcr.io/<owner>/flowtree-<service>:<commit>` (`rebuild.sh --publish=PREFIX`),
and the job uploads their content digests as the `rehearsed-images` artifact:
a manifest whose first line is `commit <sha>` and whose other lines are
`<service> <repository>@sha256:<digest>`, one per service. That is what a deploy
ships. Only master's push run publishes (a pull request run builds and
preflights the same way but pushes nothing); the job asks for
`packages: write` for it. The registry login uses the run's `GITHUB_TOKEN`,
read from stdin into a throwaway `DOCKER_CONFIG` directory that is deleted when
the step ends; the token is never printed and is stored nowhere else. The deploy
host pulls anonymously, so the four GHCR packages must be **public** (a
package's visibility is set once, under the package's settings); a private
package makes the pull fail, which fails the deploy before anything running is
touched. The agent worker image is built and proven by the rehearsal but not
published: each host install builds it into the daemons its Nodes use.

**What it cannot prove.** It runs against an empty workstream list and empty
data, so a failure that needs the deploy host's real configuration, data or
secrets, or the host itself (a full disk, a drain that times out because jobs
are running, the post-deploy canary waiting on the live fleet), is still found
only by the deploy. Those failures never reach a running stack that was
healthy: the deploy's preflight and rollback still apply.

## What the `Deploy Controller Stack` workflow does

Lives in its own file (`.github/workflows/deploy.yaml`) and is triggered
**only by `workflow_dispatch`** — a deploy happens only when someone starts it
by hand. It used to also run automatically, via a `workflow_run` trigger, on
every **successful master** run of "Build and Test"; that trigger was removed
after 2026-10-19, when one such automatic deploy rebuilt and restarted the
controller stack while agent jobs were in flight and dropped their ar-manager
connections. A deploy restarts the platform, so it must be a deliberate,
supervised action, not a side effect of a merge to master.

**It is a separate workflow (never a job in `analysis.yaml`) for the same
reason `auto-resolve-submit.yaml` is:** a job declaring `environment:` inside a
`pull_request` run attaches a deployment status to the PR head, and a pending
deployment later cancelled shows as a spurious "had a problem deploying" red X.
Never move a deploy job into `analysis.yaml`, and never give a
`pull_request`-reachable job an `environment:`.

It runs on `[self-hosted, macos, ar-deploy]` — a **native** macOS runner on the
host that owns the stack, with Docker available to the runner user. The label is
deliberately distinct from `ar-ci` (same reasoning as `ar-ci-cl`): a deploy must
not queue behind the macOS test lane, and the test lane must not pick up
deploys.

Restarting `ar-manager` drops the MCP connection of every in-flight coding-agent
job, so the workflow drains first: it closes job intake via
`POST /api/config/accept-automated-jobs {"accept": false}`, waits with
`tools/ci/drain-agent-jobs.sh` until the controller's `GET /api/jobs/in-flight`
reports a `total` of zero (`STARTED` plus `SUBMITTED` jobs across every
workstream; `tools/tests/test_drain_agent_jobs.py` pins the route). An answer
it cannot read is not zero: the wait keeps polling and, if the count never
becomes readable, fails at its timeout. Only an unreachable controller ends the
wait early, and the guard below refuses that case. The workflow
**fails rather than forcing** when the wait expires (`skip_drain: true` on a
manual run overrides this deliberately). Intake is reopened in an `always()`
step so a failed deploy cannot leave the controller permanently quiesced.

`concurrency` does **not** cancel in progress: interrupting a half-finished
container rebuild is worse than queueing behind it.

**It deploys only a rehearsed commit, and only the images that rehearsal
tested.** Its first step after checkout,
`tools/ci/require_rehearsed_commit.py SHA OUTPUT`, looks up the `Build and Test`
push runs of the master commit it checked out and fails unless the latest
attempt of one of them has a successful `Deploy rehearsal` job. From that same
run it downloads the `rehearsed-images` manifest and refuses it unless it names
exactly the commit being deployed and pins each of the four controller-stack
services to one `sha256` digest; it then writes the manifest to `OUTPUT`. It
runs before intake is closed, has no override, and needs `actions: read`. A
commit that has not passed the rehearsal — still running, failed, or never run
— or whose run recorded no manifest (an artifact past its retention, or a run
from before publishing) is not deployed.

**A deploy builds nothing.** `rebuild.sh --images=<manifest>` runs no Maven
build and no `docker build`: it pulls each image by its digest and refuses one
that does not carry exactly the digest the manifest records. Before the change
that introduced this, the deploy rebuilt every image on the deploy host
(`--no-cache --pull`), re-pulling base images and re-resolving unpinned Python
dependencies, so what it shipped was not what the rehearsal tested. Every
image is transferred and checked before any is renamed to the name the compose
project runs it under, so a failed or partial transfer stops the deploy with
the running stack untouched (a running container references its image by id).
After the swap `rebuild.sh` requires every service to run the image the
manifest names and rolls back if one does not; the workflow's
`Verify the running images are the rehearsed digests` step then checks it again
on its own, against each running container's image digests.

**Rolling back to the previous digests is one step.** A successful `--images`
deploy keeps its manifest on the host as
`${FLOWTREE_HOST_DIR}/deploy/current.manifest` (default
`/Users/Shared/flowtree/deploy/`) and the manifest it replaced as
`previous.manifest`. To return to the images that ran before, run on the
deploy host, after draining as the workflow does:

```bash
flowtree/runtime/rebuild.sh --images=/Users/Shared/flowtree/deploy/previous.manifest
```

It goes through the same transfer check, preflight, swap and automatic
rollback, and the manifests swap places, so running it again returns to the
newer images. The images stay in GHCR, so a rollback does not depend on the
host still holding them.

**What a deploy restarts is unchanged.** The deploy adds no step that stops or
restarts anything: it drains, swaps the controller stack, retires leftover
`flowtree-agent-N` containers and then reinstalls the host Servers in
`deploy-agent`, exactly as before. What changes is when the controller stack
restarts: with no build between the drain and the swap, the swap follows the
drain within minutes instead of after the full build, so job intake is closed
for less time. When the host Servers (the workers) restart does not change; it
is still each `deploy-agent` leg, after `deploy` succeeds.

**A deploy never takes the stack down on a guess.** `rebuild.sh` builds or
transfers every image — controller stack and agent worker image — before it
stops any container, so a failed build or transfer changes nothing. It then
starts the new controller-stack images
(`ar-memory`, `ar-tracker`, `flowtree-controller`, `ar-manager`) in an isolated
compose project, `<project>-preflight`, with no published ports, throwaway
state and an empty workstream list (so no Slack connection, no agent
connections, no live data), and requires every healthcheck to pass; on
failure it exits with the running stack untouched. Only then does it replace
the live containers, with `up --wait`. A replacement that does not become
healthy is rolled back: the images that were running are re-tagged and
started again, and the step fails. `fleet-db` and `fleet-grafana` are never
preflighted — a second Postgres on the live data directory would corrupt it.
The preflight cannot prove the new images work against the live
configuration and data; the rollback covers that. `test-rebuild.sh` (run by
`python-tests` through `tools/tests/test_rebuild_sh.py`) pins the ordering,
the preflight and the rollback.

**The agent deploy is part of the deploy.** Agents run as one FlowTree host
Server per machine, installed on the host, whose container Nodes start one
container per job from the agent worker image; no agent runs as a container
holding a Server. With `redeploy_agents` (the default) the `deploy` job invokes
`rebuild.sh --images=<manifest> --agents`, which retires any
`flowtree-agent-N` Server container an older deploy left behind (it builds no
worker image: the rehearsal proved it builds, and each host install builds it),
and then asserts that none remains (`docker ps -aq --filter
'name=^/?flowtree-agent-'` must print nothing). `rebuild.sh --agents` starts no
agent and reads no agent credentials. A running agent changes only when
`deploy-agent` (below) reinstalls the host Servers, which bundle the
flowtree JARs — so a change under `flowtree/agents` (the tool policy a
coding-agent session runs under, for instance) reaches agents through that job.
Answer `false` to the `redeploy_agents` input when dispatching to deploy the
controller stack alone.

Each drain is followed by `drain-agent-jobs.sh --confirm`, one strict reading
of `/api/jobs/in-flight` that fails on any in-flight job and on an answer it
cannot read, and also on an unreachable
controller, since losing it proves nothing about the host Servers' jobs. In
`deploy` the guard runs whenever the drain ran: a controller that was already
unreachable is one the stack deploy may be there to repair. In
each `deploy-agent` leg the guard is gated on `skip_drain` alone, and closing
intake is itself required: when the `POST` fails, whether because the controller
is unreachable or because it answered an error, the quiesce step fails the job
before `install.sh` unless `skip_drain` is set. Reinstalling the host Server
kills its running jobs, and with intake left open a job could start after a
zero-count confirmation and still be killed by the restart.
`tools/tests/test_drain_agent_jobs.py` pins the guard, both gates and the
fail-closed quiesce.

**Each deploy prunes what it superseded.** A deploy leaves the previous images
untagged, and a hand-run build deploy (`--no-cache --pull`) also writes a
fresh set of BuildKit cache records; on the Docker Desktop host these share one
fixed-size VM disk with the agents' writable layers, and unpruned they filled
it until agents failed with "No space left on device". After the restart
succeeds, `rebuild.sh` removes dangling images and trims the build cache to
`BUILD_CACHE_MAX_USED_SPACE` (default `20gb`). `docker image prune` alone frees
almost nothing — the superseded layers stay referenced by the build cache —
so never drop the `builder prune`. The prune lives in `rebuild.sh`, not in this
workflow, so hand-run rebuilds get it too.

The stack includes `fleet-db` and `fleet-grafana` (runner-fleet monitoring,
`tools/fleet/README.md`). `rebuild.sh` generates their password files beside
the shared secret and binds their ports to the host's tailnet address, which it
detects (`FLEET_BIND_ADDR` overrides) and persists to the compose project's
gitignored `.env` (`flowtree/runtime/controller/.env`); the compose file
refuses to interpolate without an address, so a deploy runner that cannot
determine one fails there rather than publishing a database on every
interface. The `.env` matters beyond the rebuild: compose interpolates the
whole file on every invocation, so the workflow's post-deploy
`docker compose exec` check (and any `docker compose logs` run by hand) only
works because the address is on disk, not merely exported inside
`rebuild.sh`. A full rebuild recreates
`fleet-db` too — the data directory persists, and the collectors on every
host reconnect on their own — so nothing in the deploy needs to drain for it.

**Operator settings survive a deploy only in a file outside the checkout.**
The compose `.env` is gitignored, and a deploy's `actions/checkout` clean step
(`git clean -ffdx`) deletes it, then `rebuild.sh` regenerates it — so any
operator setting (`AR_CONSULTANT_BACKEND` and the rest of the consultant family,
image pins, port overrides) kept only there resets to its compose default on
every deploy. That is the `AR_CONSULTANT_BACKEND` reset this file once caused.
The durable home is the **operator settings file**, located through
`FLOWTREE_CONTROLLER_ENV` (the repository variable; default
`/Users/Shared/flowtree/secrets/controller.env`, beside the deploy secrets).
`rebuild.sh` reads it
and carries every line into the compose `.env`; one file holds every setting
rather than a repository variable per setting. For a value `rebuild.sh` computes
(`FLEET_BIND_ADDR`) an operator value wins: an exported variable, then the file,
then detection. After the stack is up the workflow's `Report effective operator
settings` step prints the running services' non-secret settings (the backend
name, for one) to the job summary — names and non-secret values only,
credential-named settings redacted — so a reset is visible on the deploy that
causes it. To switch the consultant to OpenRouter durably, put
`AR_CONSULTANT_BACKEND=openrouter` in that file, not in the compose `.env`.
`test-rebuild.sh` (through `tools/tests/test_rebuild_sh.py`) covers the carry
and the precedence, and `tools/tests/test_deploy_operator_settings.py` pins the
workflow wiring.

The `deploy` job passes no agent env file: `rebuild.sh --agents` needs no agent
credentials, and `FLOWTREE_AGENT_ENV` is read by `rebuild.sh` only for
`--with-llm`. The host Server's own env file (`agent.env` beside its install,
or `FLOWTREE_MACOS_AGENT_ENV` on a Mac) belongs to `deploy-agent`.

**The host Servers are the second job, once per agent host, each on that
host's own runner.** Every agent host runs one FlowTree host Server — a JVM
under launchd on macOS, under systemd on Linux — with host Nodes (which run
jobs with the host's GPU: Metal, or CUDA) and container Nodes that start one
worker container per job. `deploy-agent` is the whole agent deploy: a matrix
over the agent hosts, one repository variable per host,
`FLOWTREE_AGENT_HOST_<SERVER>` (the server upper-cased, `-` becoming `_`),
holding `{"server", "os", "account"}`, which `deploy` gathers into the matrix.
Its leg for each host runs on the
runner labelled `ar-deploy-agent-<server>` and runs
`flowtree/runtime/agent/<os>/install.sh`, which rebuilds the JARs and the
worker image and restarts the Server. Nobody writes the variables by hand:
the install of a host's deploy-agent runner writes its host's variable once
the runner is online (`runner_role_publish_instance` in
`tools/ci/runner-role.sh`), so adding a machine never edits this workflow.
GitHub has no conditional write of a variable, which is why each host has a
variable of its own: hosts installed at the same time never write the same
one, so none can drop another's entry, as a shared list updated by read and
write back could. The install still reads its variable back after each write
and repeats the write until it holds the entry, which covers two installs of
the same host at once. A Linux machine joins with one command,
`tools/bin/fleet linux host` (see `tools/ci/linux/README.md`); a Mac with
`tools/bin/fleet macos install --instance deploy-agent-<server>` once its
account and Colima are set up (see `tools/ci/macos/README.md`, "Deploying the
native macOS agent").

**Migrating a fleet listed in `FLOWTREE_AGENT_HOSTS`.** Hosts installed before
the per-host variables were introduced are listed only in the old shared
variable `FLOWTREE_AGENT_HOSTS`, a JSON array of the same
`{"server", "os", "account"}` entries. `deploy` does not read its hosts, and
while it exists a deploy with `DEPLOY_AGENTS` true refuses to start, so a
partly migrated fleet is never deployed with the unmigrated hosts left out.
Migrate once, as an administrator of the repository, by copying every entry
into the variable named for its server and then deleting the old variable.
Each entry is first checked against the shape `deploy` accepts (below), and
one that does not match is not copied. A server listed a second time is not
copied either: both entries name the same variable, so the second would
silently replace the first. The old variable is deleted only when it was
read, every entry was well formed, no server was listed twice and every copy
succeeded; otherwise it is kept, so after fixing the list a failed or partial
copy can simply be run again:

```bash
repo=OWNER/REPO
copied=no
seen=" "
if entries="$(set -o pipefail
              gh variable get FLOWTREE_AGENT_HOSTS --repo "${repo}" | jq -c '.[]')" &&
   [ -n "${entries}" ]; then
    copied=yes
    while read -r entry; do
        if ! jq -e 'type == "object" and (keys == ["account", "os", "server"])
                and (.server | type == "string" and test("^[a-z0-9][a-z0-9-]*$"))
                and (.os == "macos" or .os == "linux")
                and (.account | type == "string" and test("^[a-z_][a-z0-9._-]*$"))
                and .account != "root"' <<<"${entry}" >/dev/null; then
            echo "not copied, malformed: ${entry}" >&2
            copied=no
            continue
        fi
        server="$(jq -r .server <<<"${entry}")" || { copied=no; continue; }
        name="FLOWTREE_AGENT_HOST_$(printf '%s' "${server//-/_}" | tr '[:lower:]' '[:upper:]')"
        case "${seen}" in
            *" ${name} "*) echo "not copied, server listed twice: ${entry}" >&2
                           copied=no
                           continue ;;
        esac
        seen="${seen}${name} "
        gh variable set "${name}" --repo "${repo}" --body "${entry}" || copied=no
    done <<<"${entries}"
fi
if [ "${copied}" = yes ]; then
    gh variable delete FLOWTREE_AGENT_HOSTS --repo "${repo}"
else
    echo "FLOWTREE_AGENT_HOSTS kept: it could not be read, an entry is malformed or repeated, or a copy failed" >&2
fi
```

Re-running a host's deploy-agent runner install writes the same variable for
that host, so a host can also be migrated by reinstalling its runner. This
one-time copy is the only time the variables are written by hand.

`deploy-agent` `needs: deploy`, is gated on the same `DEPLOY_AGENTS`
decision, and shares the `production` environment (one approval covers every
job). When `DEPLOY_AGENTS` is true, `deploy` refuses to start while the old
`FLOWTREE_AGENT_HOSTS` variable exists (its migration, above, is unfinished),
and unless at least one `FLOWTREE_AGENT_HOST_<SERVER>` variable exists and every one holds
exactly the shape `runner_role_publish_host` writes — a `server` the fleet
installers' `--instance` would accept (lowercase letters, digits and `-`), so
a `deploy-agent-<server>` runner can exist for it, an `os` of `macos` or `linux`, and an `account` the fleet
installers' `--user` would accept (lowercase, never `root`),
and the variable named for that `server`, so no server is listed twice,
since each leg runs on its server's `ar-deploy-agent-<server>` label and a
repeated server would reinstall one host twice ("Collect the agent hosts to
deploy to", before intake is closed): GitHub
rejects an empty or unparseable matrix, and a malformed entry fails its leg,
only after `deploy` has rebuilt the stack, and an operator with no host
listed yet deploys the stack alone with `redeploy_agents=false`. Each leg brackets its install with its own quiesce, drain, `--confirm`
and reopen, and the legs run one at a time (`max-parallel: 1`): parallel legs
would let one reopen intake while another is still rebuilding, and a fresh job
could then land on a host Server moments before it is restarted. Run one at a
time, intake is closed only while a host is actually being replaced, and a
listed host whose runner is offline holds up only the legs behind it, never
job intake. After the install, the leg checks on the host that the build it
installed is the commit it checked out (`verify-deployed-build.sh`), and that
every MCP server an agent session starts does start there, for the host
Server's account and every account Node (`flowtree/runtime/agent/host/check-mcp.sh`).

**MCP servers on agent hosts.** A session starts every stdio server of
`.mcp.json` with the interpreter of `~/.flowtree/venv` of the account the job
runs as. The python3 on a native host's PATH has none of those servers'
requirements, so a venv that was never provisioned leaves every session on
that host without the test runner, the build validator and the rest. The
installers therefore provision it: before the runtime swap,
`provision_mcp_environments` (`flowtree/runtime/agent/host/install-lib.sh`)
stages `.mcp.json`, `.claude/settings.json`, `tools/mcp` and `docs/mcp` under
the install directory's `mcp/`, installs every MCP requirements file into the
venv of the Server's account and, through `account-worker.sh mcp`, of each
account Node (again whenever a requirements file changes), and starts each
server with it (`tools/mcp/host_environment.py`). A server that does not
answer the MCP handshake stops the install, naming the host, the account and
the server. Container Nodes are not affected: the worker image installs the
requirements into its own python3.

**Checking the whole fleet.** The `Agent Host MCP Check` workflow
(`agent-host-mcp-check.yaml`, dispatched by hand) runs the same check on
every host listed for `deploy-agent` (the hosts are gathered by
`tools/ci/agent_hosts.py`, shared with `deploy`) without installing or
restarting anything, and writes a per-server table to each host's job summary:

```bash
gh workflow run agent-host-mcp-check.yaml --ref master
```

The leg asks for `ar-deploy-agent-<server>` — **not** `ar-deploy` — because
the agent runs as the host's service account (`flowtree` on hosts set up by
`fleet linux host`, `worker` on the first Mac) and the job writes that
account's install directory and restarts that account's process; only the
owner can do either. A runner registered as another account would install into
that account's home, so the leg checks `id -un` against the account the host's
entry records and fails before `install.sh` runs if they do not match. Never
add `ar-deploy-agent` to the `ar-deploy` runner.

Agent hosts are usually not the controller's machine: the agent jobs reach the
controller through the repository variable `FLOWTREE_AGENT_CONTROLLER_URL`,
read before `FLOWTREE_LOCAL_CONTROLLER_URL`, because `localhost` on an agent
host is not the controller (see `tools/ci/macos/README.md`, "An agent host
that is not the controller's machine").

The agent is a **LaunchDaemon in the system domain** (`UserName: worker`),
registered once by an administrator, and the job needs no launchd privilege:
`install.sh` swaps the JARs, signals the running JVM, and `KeepAlive` starts it
again on the new classpath. It is not a LaunchAgent in worker's own domain
because that domain is absent after a reboot (nobody logs in as `worker`) and,
on a host where `worker` is only reached through `su`, refuses every
bootstrap with `Bootstrap failed: 5: Input/output error` — from worker, from
root, and from root via `launchctl asuser`. The first version of the job
bootstrapped a LaunchAgent from inside the CI job and failed on exactly that.
`install.sh` re-renders the daemon plist on every run and fails, printing the
`sudo register-daemon.sh` command (run from a checkout the administrator owns; it
validates that the worker-written plist runs the service as worker and nothing
else, and waits for a replaced service to stop
before loading the new definition), when the daemon is not registered or the registered copy
differs from the rendered one. The job also fails unless the new agent process
— identified by process identity, pid plus start time, so it is a different
process from the one signalled even if it received the same pid number — holds a connection to
the controller port; there is no controller endpoint listing connected agents,
so that check is made from the agent's side with `lsof`.
