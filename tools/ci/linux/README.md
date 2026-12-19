# AR CI Linux Host Runner

A GitHub Actions runner that runs directly on a Linux host, as a service
account, under systemd. It is for jobs that act on the host itself (above all
the deploy-agent runner, which installs the FlowTree host Server of that
machine), and so is separate from the container fleets in `../rocm` and
`../cuda`, whose runners each live in a throwaway container.

It is the Linux counterpart of the macOS runner (`../macos`), and shares its
`runner.sh` wrapper. It is written for Ubuntu (an AMD AI Halo machine) and
the Ubuntu-based NVIDIA DGX OS (DGX Spark), x86_64 and aarch64.

## The deploy-agent runner: one command

From a checkout you own, as an administrator (an account with sudo, not
root):

```bash
tools/bin/fleet linux install --instance deploy-agent-<server>
```

`<server>` names this agent host. That is all of it:

- `deploy-agent-<server>` is a runner role (`tools/ci/runner-role.sh`). The
  install asks for a GitHub token (or reads `GITHUB_PAT` from the
  environment), checks that GitHub accepts it for the repository's runners,
  and writes `tools/ci/linux/deploy-agent-<server>.env` (mode 600, ignored by
  git): runner name `deploy-agent-<server>`, labels
  `self-hosted,linux,ar-deploy-agent,ar-deploy-agent-<server>`, and the
  repository the checkout was cloned from. Re-running the install reuses the
  file; delete it to be asked for a new token.
- The agent jobs in `.github/workflows/deploy.yaml` ask for
  `[self-hosted, macos, ar-deploy-agent]` and install the native macOS agent,
  so this runner registers and stays online but takes none of them. It runs
  only a job that asks for `[self-hosted, linux, ar-deploy-agent]`.
- The runner runs as `worker` (pass `--user` for another account), the
  account the FlowTree host Server runs as, because the deploy job writes
  that account's install directory and restarts its process.
- The install checks everything before it changes anything, stages the
  runner under `~worker/ci-runner-deploy-agent-<server>`, registers the
  system unit `almostrealism-ci-runner-deploy-agent-<server>` through
  `flowtree/runtime/agent/linux/register-unit.sh`, and returns once GitHub
  lists the runner online.

The runner account needs JDK 17 (exactly), Maven, curl, jq and git. The
install finds a JDK under `/usr/lib/jvm` by itself and says what is missing:

```bash
sudo apt-get install openjdk-17-jdk-headless maven jq curl git
```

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
