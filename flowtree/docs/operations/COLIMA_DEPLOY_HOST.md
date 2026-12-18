# The Deploy Host on Colima: Controller Stack and Agent Host Server

Status: **the repository side is in place; the host cutover is an operator
step, carried out on the deploy host itself.** This document describes the
target layout of the deploy host and the checklist that moves it there.
Placeholders: `<personal-user>` is the personal macOS account that owned Docker
Desktop and the stack; `<service-user>` is the dedicated service account that
owns the controller stack's Colima daemon; `<agent-user>` is the account the
agent host Server runs as (`worker` by default, the account the
`deploy-macos-agent` job installs for); `<deploy-host>` is the deploy machine.

## The target layout

Two things run on the deploy host, each under its own account and its own
Colima daemon, and neither depends on a GUI login session:

1. **The controller stack** (`flowtree-controller`, `ar-manager`,
   `ar-memory`, `ar-tracker`, `fleet-db`, `fleet-grafana`) — Docker Compose
   services on `<service-user>`'s Colima daemon, built and replaced by
   `flowtree/runtime/rebuild.sh`.
2. **One FlowTree host Server** for the machine's agent capacity — a JVM under
   launchd, running as `<agent-user>`, installed by
   `flowtree/runtime/agent/macos/install.sh`. It is configured with a typed
   node list: a `native` Node, which runs jobs in-process with Metal, and
   `colima` Nodes, each of which starts one container per job from the agent
   worker image on `<agent-user>`'s own Colima daemon.

There are no `flowtree-agent-N` containers and no Server inside any
container. The agent worker image's entrypoint runs one `CodingAgentJobWorker`
per container and exits.

### The agent host Server's node list

`~<agent-user>/flowtree-agent/nodes.properties` (see
`flowtree/runtime/agent/macos/nodes.properties.example`):

```properties
nodes.0.kind=native

nodes.1.kind=colima
nodes.1.labels.platform=linux
nodes.1.image=flowtree/agent:latest
nodes.1.cpus=4
nodes.1.memory=4g

nodes.2.kind=colima
nodes.2.labels.platform=linux
nodes.2.image=flowtree/agent:latest
nodes.2.cpus=4
nodes.2.memory=4g
```

- A `colima` Node with no `nodes.<i>.context` drives Colima's own `colima`
  context, which is `<agent-user>`'s default Colima instance. It always names
  the context, so the ambient context or a Docker Desktop install can never
  receive its containers. A host that runs a second Colima profile for agents
  (`colima start --profile agents`) sets `nodes.<i>.context=colima-agents`.
- The native Node carries the host's own `platform=macos` and `hostname`
  labels; the Colima Nodes carry only what the file gives them. There is no
  default platform label and no platform defaulting at submission: a job with
  no required labels may run on any of the three, and a job that needs Metal
  carries `platform=macos` itself.
- Credentials ride the serialized job as they always have. The values a job
  does not carry — `CLAUDE_CODE_OAUTH_TOKEN`, the controller address, the git
  identity, the `OPENCODE_*` endpoints — come from
  `~<agent-user>/flowtree-agent/agent.env` and are passed to each container
  as environment variables; `SSH_KEY_DIR` is mounted read-only.

`install.sh` checks `docker --context colima info` as `<agent-user>`, builds
the JARs, builds `flowtree/agent:latest` into that Colima daemon (a Colima VM
does not see images built by Docker Desktop or by `<service-user>`'s Colima),
installs `agent.properties` with the node list, restarts the launchd service
and waits for it to connect to the controller.

## Why

The deploy job runs code delivered from GitHub. It must not execute as a
personal account. That rules out the simplest fix (run the runner as the user
who owns Docker Desktop) as anything more than a one-off test.

Docker Desktop for Mac cannot serve this: it is a per-user application whose
daemon lives in a VM tied to a logged-in GUI session. A service account with no
GUI session cannot run it, and sharing another user's socket keeps the stack
hostage to that person staying logged in.

Colima runs a Linux VM per user with no GUI dependency, so a service account
can own a daemon outright — `<service-user>` for the controller stack, and
`<agent-user>` for the containers its host Server's Colima Nodes start.

## What actually moves

**No data moves.** The controller stack declares no named volumes — every
piece of state is a host bind mount:

```
/Users/Shared/flowtree/memory-data     ar-memory database
/Users/Shared/flowtree/controller      workstreams.yaml, notification tokens, logs
/Users/Shared/flowtree/secrets         shared-secret (HMAC signing)
/Users/Shared/flowtree/tracker         tracker database
/Users/Shared/flowtree/manager         manager-tokens.json
/Users/Shared/flowtree/manager-state   OAuth client registrations
```

The agent host Server keeps its state under `~<agent-user>/flowtree-agent`
(JARs, configuration, logs, the native Node's workspace) and writes each job's
transcript under `TRANSCRIPT_DIR_HOST` (default
`~<agent-user>/.flowtree/agent-transcripts`), one fresh subdirectory per job.

**No images move.** `rebuild.sh` builds every controller-stack image from
source on `<service-user>`'s daemon; `install.sh` builds the agent worker image
on `<agent-user>`'s.

So the migration is not a data migration. It is: stop the containers on one
daemon, start them on another pointed at the same paths, and stop the old
Server-in-a-container agent pool in favour of the host Server. That also means
**rollback is cheap** — Docker Desktop can bring the stack back from the same
directories.

## Host ports the stack claims

`7766`, `7780` (controller), `8010` (ar-manager), `8020` (ar-memory),
`8030` (ar-tracker). Two daemons cannot both bind these. This is the mechanism
behind the main risk below. The agent host Server listens on no port; it
connects outbound to `7766`.

---

## Risks

**1. Split-brain — the one that actually bites.** If `<personal-user>`'s Docker
Desktop still has the stack when `<service-user>`'s Colima starts it, you get
either port-bind failures or, worse, two partial stacks sharing the same bind
mounts. Two ar-memory processes writing one SQLite database is corruption. The
cutover must fully stop and disable the old copy before starting the new one,
and `restart: unless-stopped` means a Docker Desktop launch at login will
silently try to bring the old one back. Verify with `docker ps` **as every
account**. The same applies to the old `flowtree-agent-1`/`-2` Server
containers: left running, they keep taking jobs beside the host Server.

**2. Colima mounts only the user's home by default.** `/Users/Shared` is
outside it, so unless mounts are configured explicitly, every controller-stack
bind mount above resolves to an empty directory inside `<service-user>`'s VM.
The failure mode is ugly: the stack starts "successfully" with an empty
database and no secret. Configure the mount and verify a file written on the
host is visible in a container **before** cutting over. For the agent side,
keep `TRANSCRIPT_DIR_HOST` and `SSH_KEY_DIR` inside `<agent-user>`'s home
(the defaults are), or add them to that VM's mounts.

**3. VM sizing.** Colima's defaults are far too small. Size
`<service-user>`'s VM for building four images and running the stack, and
`<agent-user>`'s VM for the agent image build plus the sum of the Colima
Nodes' `nodes.<i>.cpus`/`memory`. Under-sizing appears as OOM-killed builds or
a wedged VM, not a clear error. Size the **disk** generously too — it is a
fixed VM disk, each job's container clones and builds in its writable layer,
and growing the disk later is disruptive.

**4. Permissions on the shared paths.** `<service-user>` needs read/write on
everything under `/Users/Shared/flowtree`. `secrets/shared-secret` is created
`chmod 600` by `rebuild.sh` and is likely owned by `<personal-user>` today; the
controller and ar-manager both read it. Fix ownership or group before cutover,
not during.

**5. Reaching the host from a container.** Docker Desktop provides
`host.docker.internal` automatically; confirm it under Colima rather than
assuming. It matters twice: `FLOWTREE_ROOT_HOST` in `agent.env` must be
reachable from inside a job's container (use the deploy host's tailnet name),
and so must any `OPENCODE_PROVIDER_URL`. The old agent compose file pinned a
short host name with `extra_hosts`; a container Node adds no hosts entries, so
use a name the container can resolve (the fully qualified tailnet name) rather
than a short one. `rebuild.sh` exposes `OLLAMA_HOST_OVERRIDE` for the
`--with-llm` case. `rebuild.sh` runs as `<service-user>` but the
`OPENCODE_*` settings belong in `<agent-user>`'s `agent.env`, so a
`--with-llm` run must name that file in `FLOWTREE_AGENT_ENV` (and
`<service-user>` needs write access to it); without it the script finds no
`agent.env` in `<service-user>`'s home and stops before building anything.

**6. Whatever fronts ar-manager publicly.** The reverse proxy for
`<deploy-host>`'s tailnet name targets host port 8010, which does not change —
but if that proxy is itself a container under `<personal-user>`'s daemon, it has
to move too. Check before cutover.

**7. First deploy is cold.** New daemons, no layer cache, and a cold `~/.m2`
for each account. Expect the first `rebuild.sh` and the first `install.sh` to
be slow and do not mistake either for a hang.

---

## Sequence

Each phase ends in a state you can stop at.

### Phase 0 — prove the job works (as `<personal-user>`, temporary)

Run the deploy workflow end to end with the runner as `<personal-user>`. This
separates "the workflow is wrong" from "the new daemon is wrong", which is
worth knowing before changing the host. Do not leave the runner registered as
`<personal-user>`.

### Phase 1 — prepare both accounts without cutting over

Nothing here touches the running stack.

1. Install for `<service-user>`: Colima, the Docker CLI, and the Compose v2
   plugin. Docker Desktop's compose plugin lives in `<personal-user>`'s
   `~/.docker/cli-plugins` and is **not** shared — `docker compose` will be
   missing for `<service-user>` otherwise. Also JDK 17 and Maven, because
   `rebuild.sh` builds before it composes.
2. Start Colima under `<service-user>` with explicit CPU, memory, disk, and a
   writable mount covering `/Users/Shared`.
3. Grant `<service-user>` read/write on `/Users/Shared/flowtree/**`.
4. Install for `<agent-user>`: Colima and the Docker CLI (no compose plugin is
   needed), JDK 17 and Maven 3.9 or later. Start Colima under `<agent-user>`
   with explicit CPU, memory and disk sized for its Colima Nodes.
5. Write `~<agent-user>/flowtree-agent/agent.env` (mode `0600`, from
   `flowtree/runtime/agent/macos/agent.env.example`) and
   `~<agent-user>/flowtree-agent/nodes.properties` (the node list above).

Verify before going further:

```bash
# as <service-user>
docker info                      # reaches the service account's own daemon
docker compose version           # plugin present
docker run --rm -v /Users/Shared/flowtree:/m alpine ls /m   # mount is real

# as <agent-user>
docker --context colima info     # the context the Colima Nodes name
docker --context colima run --rm alpine true
```

The `ls /m` command is the check for risk 2.

### Phase 2 — cutover (one window, stack is down)

1. Close job intake (`POST /api/config/accept-automated-jobs` with
   `{"accept":false}`) and wait for `GET /api/jobs/in-flight` to report none.
2. As `<personal-user>`: stop the stack and the old agent pool and prevent them
   restarting at login (`docker compose -f flowtree/runtime/controller/docker-compose.yml down`,
   `docker compose -f flowtree/runtime/agent/docker-compose.yml down --remove-orphans`,
   then quit Docker Desktop and disable its start-at-login).
3. Confirm nothing holds the ports: `lsof -nP -iTCP:7780 -iTCP:8010 -sTCP:LISTEN`.
4. As `<service-user>`, from a checkout `<service-user>` owns:
   `./flowtree/runtime/rebuild.sh` (no `--cache`; see the deploy workflow's
   comment on why).
5. As `<agent-user>`, from a checkout `<agent-user>` owns:
   `./flowtree/runtime/agent/macos/install.sh`. On a host where the daemon was
   never registered it stops and prints the one `sudo register-daemon.sh`
   command for an administrator; run it, then run `install.sh` again.
6. Reopen intake and verify: `/api/health` on the controller, `/_health` on
   ar-manager, the documentation-corpus count inside the ar-manager container,
   and — the real test — one job on the native Node and one on a Colima Node
   end to end (submit one with `required_labels` `platform=macos` and one with
   `platform=linux`).

Rollback at any point: quit both Colima daemons, start Docker Desktop as
`<personal-user>`, re-run `rebuild.sh --agents` from a commit before the
Server-in-a-container layout was retired. Same bind mounts, same state.

### Phase 3 — make it survive a reboot

Colima under a service account needs a **LaunchDaemon** (runs at boot as the
named user), not a LaunchAgent (needs a GUI session — the very thing being
avoided). Register one for each account's Colima (`UserName` set to that
account, running `colima start` in the foreground). The agent host Server is
already a LaunchDaemon (`com.almostrealism.flowtree-agent`), but launchd does
not order the two: the Server advertises its container Nodes as soon as it
connects, and a job that reaches a Colima Node while `<agent-user>`'s Colima is
still starting fails its `docker run`. The Node counts that job as an error and
does not retry it (a Node keeps failed jobs for a retry only when `nodes.mfj` is set),
so the race loses work. Until the Nodes wait for their runtime themselves, keep
intake closed after a reboot until `docker --context colima info` succeeds as
`<agent-user>`, then restart the agent daemon
(`sudo launchctl kickstart -k system/com.almostrealism.flowtree-agent`) and
reopen intake. Confirm by rebooting the machine and checking that the stack
returns and the host Server reconnects with no one logged in.

### Phase 4 — hand deployment to the runners

Re-register the deploy runner as `<service-user>` with
`RUNNER_LABELS=self-hosted,macos,ar-deploy`, its own `RUNNER_NAME` and
`RUNNER_DIR`, and the agent deploy runner as `<agent-user>` with the
`ar-deploy-agent` label, then trigger the deploy workflow manually and watch it
complete. Only then remove `<personal-user>`'s runner registration.

---

## Open questions to settle on the machine

- Does anything else on `<deploy-host>` depend on `<personal-user>`'s Docker
  Desktop? If not, uninstalling it after Phase 3 removes the split-brain risk
  permanently.
- Should the CI test runners also move to a service account? Same argument
  applies to them — they run repository code too — but they do not need
  Docker, so it is a separate decision.
- Is a local LLM in use (`--with-llm`)? If not, the `OPENCODE_*` half of risk 5
  is moot.
