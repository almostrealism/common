# AR CI Linux Host Runner

A GitHub Actions runner that runs directly on a Linux host, as a service
account, under systemd. It is for jobs that act on the host itself (above all
the deploy-agent runner, which installs the FlowTree host Server of that
machine), and so is separate from the container fleets in `../rocm` and
`../cuda`, whose runners each live in a throwaway container.

It is the Linux counterpart of the macOS runner (`../macos`), and shares its
`runner.sh` wrapper. It is written for Ubuntu (an AMD AI Halo machine) and
the Ubuntu-based NVIDIA DGX OS (DGX Spark), x86_64 and aarch64.

## Adding a machine to the agent fleet: one command

From a checkout you own, as an administrator (an account with sudo, not
root):

```bash
tools/bin/fleet linux host
```

When it returns, the machine runs a FlowTree host Server connected to the
controller, and every deploy of the `Deploy Controller Stack` workflow
reinstalls it there. Nothing else is done on the machine, then or later.
`tools/ci/linux/host.sh` does, in order:

1. Creates the service account, `flowtree` (`--user` for another), when it
   does not exist.
2. Installs what that account needs: JDK 17, jq, Maven (the version the CI
   image builds with, from Apache, when the distribution's is older than 3.9),
   and the claude CLI under the account's own npm prefix. When the machine
   gets container Nodes, the account joins the `docker` group. With
   `--container-engine podman` it prepares rootless podman for the account
   instead, and the account stays out of that group (see
   `flowtree/docs/operations/PODMAN_HOST.md`).
3. Gives that account GitHub access over SSH, which jobs clone and push
   with. It records GitHub's host keys in `~flowtree/.ssh/known_hosts`, read
   from `https://api.github.com/meta` so nothing is trusted on first sight.
   When GitHub does not accept the account's key it generates
   `~flowtree/.ssh/id_ed25519` (if there is none), prints the public key and <!-- temporary-identifier-ok: an SSH key type, not an id -->
   waits while you add it to GitHub: to the account the agents push as
   (Settings > SSH and GPG keys), or to the repository as a deploy key with
   write access. On a re-run that already reaches GitHub it only says so.
   Container Nodes clone with the same key. A container runs as its image's
   own account, not `flowtree`, so step 4 gives it a copy owned by that
   account's user ID (read from the image), with GitHub's host keys, in
   `/var/lib/flowtree-agent/flowtree-ssh`, a directory only root can write,
   and sets `SSH_KEY_DIR` to it in `agent.env`. (Under podman a container
   runs as `flowtree` itself, so there the copy belongs to `flowtree`. One copy
   cannot belong to both, so a node list with docker Nodes of both engines is
   refused before either engine is prepared.) The host account with the
   same user ID, if there is one, can read that copy too. When the image is
   not on the machine yet this is skipped with a warning; build it and run
   the setup again. When the host Server is already running, the setup offers
   to restart it so container Nodes pick the key up (jobs running on the host
   stop); otherwise the next deploy does.
4. Detects the CPUs, memory, NVIDIA GPU and Docker, proposes a number of
   Nodes, and writes `~flowtree/flowtree-agent/nodes.properties` and
   `agent.env`. A host Node on a GPU machine needs no configuration: the
   Server labels it `gpu=cuda` itself (`gpu=metal` on a Mac), so a job that
   requires `gpu:cuda` lands only there.
   Every Node is also labelled `server=<this host's name>` (added to a
   `nodes.properties` kept from an earlier run too), and the Server labels
   each Node with its kind (`node-kind=native`, `docker`, ...), so
   `server:dgx-spark,node-kind:docker` reaches that host's containers alone.
5. Installs the deploy-agent runner as that account (the next section), which
   also lists the machine in its own repository variable,
   `FLOWTREE_AGENT_HOST_<SERVER>`.
   The deploy workflow installs to every host on that list, so adding a
   machine never edits the workflow.
6. Builds the host Server as the account from a clone of the repository,
   registers its systemd unit (the one step that needs root, run from your
   checkout, never the account's), and waits until it is connected. The
   clone is a fresh one of `--ref` (default `master`), not your checkout, so
   to install a branch that is not yet merged pass `--ref <branch>`, which
   also replaces a host Server that is already running; the setup warns at the start when your checkout is on another branch.

It asks for five things, each of which can be given up front so that a
machine can be added unattended with `--yes`:

| Asked for | Instead |
|---|---|
| this host's name, proposing the short hostname (or, on a re-run, the name it already has) | `--server dgx-spark` |
| the controller's address | `--controller mac-studio` (or `FLOWTREE_ROOT_HOST`) |
| the Nodes to run, with a proposal | `--host-nodes N --container-nodes M` |
| the engine that runs the container Nodes (never asked; docker unless given) | `--container-engine podman` |
| the Claude token for the agent | `--token-file FILE` (or `CLAUDE_CODE_OAUTH_TOKEN`) |
| the GitHub token for the runner | `GITHUB_PAT` |

When GitHub does not accept the account's SSH key, it also waits while you
add the key it prints. With `--yes`, or with no terminal, it prints the key
with a warning and goes on; jobs on the host cannot clone until the key is
added, and running the setup again checks it.

The GitHub token needs the `repo` scope (classic), or Administration and
Variables read/write on the repository (fine-grained): the first to register
the runner, the second to list the host for deploys.

Re-running it is safe: it keeps the files it wrote (`--reconfigure` writes
them again), updates the runner, and leaves a running host Server to the
deploy workflow, which drains the controller before it restarts one. Given
`--ref` explicitly, it installs that branch over a running host Server too,
after asking (jobs running on the host stop), and the installer restarts the
Server onto it. Never stop the Server by hand to get a new build: a stopped
unit stays down, and the installer cannot start it.

A host installed while the fleet was still listed in the shared
`FLOWTREE_AGENT_HOSTS` variable is not deployed until it has a variable of
its own: re-run this command on it, or copy the whole old list over once as
`docs/ci/deployment.md` ("Migrating a fleet listed in `FLOWTREE_AGENT_HOSTS`")
describes. Agent deploys are refused while the old variable exists, so delete
it (the copy does) once every host it lists has its own.

To take a machine out of the fleet, uninstall its runner (below) and remove
its `FLOWTREE_AGENT_HOST_<SERVER>` variable (Settings → Secrets and variables →
Actions → Variables); a listed host whose runner is offline holds up the
deploy legs behind it.

## The deploy-agent runner on its own

`tools/bin/fleet linux host` runs this; it is also a command of its own:

```bash
tools/bin/fleet linux install --instance deploy-agent-<server> --user flowtree
```

- `deploy-agent-<server>` is a runner role (`tools/ci/runner-role.sh`). The
  install asks for a GitHub token (or reads `GITHUB_PAT` from the
  environment), checks that GitHub accepts it for the repository's runners,
  and writes `tools/ci/linux/deploy-agent-<server>.env` (mode 600, ignored by
  git): runner name `deploy-agent-<server>`, labels
  `self-hosted,linux,ar-deploy-agent,ar-deploy-agent-<server>`, and the
  repository the checkout was cloned from. Re-running the install reuses the
  file; delete it to be asked for a new token.
- Once the runner is online, the install adds
  `{"server": "<server>", "os": "linux", "account": "<user>"}` as
  `FLOWTREE_AGENT_HOST_<SERVER>` (the server upper-cased, `-` becoming `_`). The `deploy-agent` job of
  `.github/workflows/deploy.yaml` runs once per entry, on the runner labelled
  `ar-deploy-agent-<server>`, and installs the host Server with
  `flowtree/runtime/agent/<os>/install.sh`.
- The runner runs as the account the FlowTree host Server runs as (`--user`;
  the default is `worker`, for the hosts set up before `flowtree` was the
  convention), because the deploy job writes that account's install directory
  and restarts its process.
- The install checks everything before it changes anything, stages the
  runner under `~<user>/ci-runner-deploy-agent-<server>`, registers the
  system unit `almostrealism-ci-runner-deploy-agent-<server>` through
  `flowtree/runtime/agent/linux/register-unit.sh`, and returns once GitHub
  lists the runner online.

The runner account needs JDK 17 (exactly), Maven, curl, jq and git, which
`fleet linux host` installs. On its own, the install finds a JDK under
`/usr/lib/jvm` by itself and says what is missing.

## Everyday commands

```bash
tools/bin/fleet linux status    --instance deploy-agent-<server>
tools/bin/fleet linux logs      --instance deploy-agent-<server> [-f]
tools/bin/fleet linux stop      --instance deploy-agent-<server> [--if-idle]
tools/bin/fleet linux start     --instance deploy-agent-<server>
tools/bin/fleet linux restart   --instance deploy-agent-<server>
tools/bin/fleet linux uninstall --instance deploy-agent-<server>
```

`stop` deregisters the runner from GitHub and keeps it stopped across
reboots until `start`. Re-running `install` is how a runner picks up a
`git pull` or an edited env file. The runner's output goes to the journal,
since `register-unit.sh` does not let systemd open a log file as root.

## Other runners

A runner that is not a role reads `tools/ci/linux/.env` (or `NAME.env` for
`--instance NAME`); start from `.env.example`. A named instance needs its
own `RUNNER_NAME` there.
