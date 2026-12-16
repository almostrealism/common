# AR CI CUDA Runner

Self-hosted GitHub Actions runners for the **CUDA lane**: jobs labelled
`[self-hosted, linux, ar-ci-cuda]` — `test-cuda` and `test-media-cuda` in
`.github/workflows/analysis.yaml`. They run the compute and media suites with
`AR_HARDWARE_DRIVER=native,cuda`, so the CUDA backend is exercised on a real
NVIDIA GPU. The lane runs in parallel with the OpenCL lane (`tools/ci/rocm`) on
its own machine.

The lane is **required**: it is in `analysis.needs`, `all-checks` and
`auto-resolve`, so a failure blocks a merge and is routed to an agent like any
other lane's.

## Labels: CUDA Is a Capability, the CPU Lane Is Optional

Every runner in this fleet carries `ar-ci-cuda`, and the CUDA jobs require it.
Only this fleet adds that label, and only after its preflight has proved the GPU,
so CUDA jobs never land on a machine without an NVIDIA GPU. An arm64 or x86 host
without one runs the plain CPU fleet (`../docker`, label `ar-ci`) and is never
offered a CUDA job.

`RUNNER_EXTRA_LABELS` adds further labels. With `ar-ci` (the default in
`.env.example`), these runners also take the CPU lane's self-hosted stage, `test`,
so a GPU host can serve both lanes with one set of runners instead of running a
CPU fleet beside this one. (`test-media`, the CPU lane's second stage, runs on a
GitHub-hosted `ubuntu-latest` runner and never lands here.) That is safe because
the two lanes differ only in configuration:

- Both fleets build the same image (`../docker`).
- Every step of `test` sets `AR_HARDWARE_DRIVER=native`, so the framework
  creates no CUDA context and `Hardware.isAvailable(GPU)` reports no GPU.
- The exception is the CUDA bridge tests in `base/hardware` (`CudaBridgeTest`,
  `CudaDataContextLifecycleTest`), which use the GPU directly whenever one is
  present, whatever the driver setting. On these runners they run in `test`
  as well as `test-cuda`, so the container must be a complete CUDA environment
  for every job, whatever a step does to `LD_LIBRARY_PATH` (the CPU lane's steps
  overwrite it). NVRTC loads `libnvrtc-builtins` by bare name, so the preflight
  registers the mounted toolkit in the container's loader cache (`ldconfig`, as
  the host does through `/etc/ld.so.conf.d`) and refuses to register the runner
  unless the cache resolves it. Only the container's own `/etc` is written.
- `test-cuda` starts alongside `test` and `test-mac`, so within one pipeline it
  runs beside the CPU lane and the two compete for these runners; across
  concurrent pipelines every stage shares them. The cost is queueing, not
  correctness. `test-media-cuda` waits only for `test-cuda`, so it can likewise run
  beside `test`.

`AR_HARDWARE_DRIVER=native` governs only which backend the framework selects.
It does not isolate the job: a CPU-lane job on these runners still has the GPU
device and the read-only sample library mount, which runners in the plain CPU
fleet do not. That is not a new trust boundary: `test-media-cuda` runs the same
pull request's code on the same runners with both. If the CPU lane must keep the CPU fleet's
isolation from the sample data, leave `RUNNER_EXTRA_LABELS` empty and run
`../docker` beside this fleet.

When this host replaces a CPU fleet (`docker compose down` in `../docker`), count
the CPU lane in the runner count and the memory limit: `test` runs as a single
job (no matrix), so one runner holds it at once. `test-media` runs on a hosted
runner and needs no capacity here.

### Also serving the `build` job (`ar-build`)

Every runner in this fleet also carries `ar-build` (baked into
`docker-compose.yml` as `ar-ci-cuda,ar-build`). The FlowTree controller sends the
bounded `build` job here when a CUDA runner is idle, keeping the GPU host busy
between CUDA jobs rather than dedicating a separate machine to builds. `build`
produces only jars, so it holds the GPU for nothing and is short; the controller
prefers an idle CUDA runner for it over the other fleets (see the default fleet
order in "Controller-driven build-runner selection" in
[`docs/ci/analysis-jobs.md`](../../../docs/ci/analysis-jobs.md)) and falls back to a
GitHub-hosted runner when no fleet is free. Sharing the fleet costs `build` at
most a short queue behind `test-cuda` / `test-media-cuda`, never a dedicated
machine. The runners are ephemeral and re-register on every job, so this
committed label is the only durable place for it.

## JDK Version (Baked Into the Shared Image)

This fleet has no image of its own — it builds the Linux CPU fleet's image
(`../docker`) unchanged, so it inherits that image's JDK. The CUDA jobs
(`test-cuda`, `test-media-cuda`) do **not** download a JDK with
`actions/setup-java`; they verify the runner's `java` against the workflow-level
`EXPECTED_JDK_MAJOR` in `.github/workflows/analysis.yaml` and fail fast, naming
the runner, on a mismatch. The major version is the single `JDK_MAJOR` build arg
in [`../docker/Dockerfile`](../docker/Dockerfile) (default `17`), passed through
this fleet's [`docker-compose.yml`](docker-compose.yml) as `JDK_MAJOR`.

The runners are ephemeral, so the JDK changes only on an image rebuild. To move
this fleet to a new major version:

1. Change `EXPECTED_JDK_MAJOR` in `.github/workflows/analysis.yaml` (one value,
   shared by every self-hosted lane), on a `ci/...` branch.
2. On the DGX host, set `JDK_MAJOR` in `.env` to the same number and rebuild:

   ```bash
   echo 'JDK_MAJOR=21' >> .env     # omit to keep the default (17)
   ./fleet.sh up                   # rebuilds the shared image and restarts the runner
   ```

With `JDK_MAJOR` unset the compose default (`17`) is built. A host left on the
old image turns the CUDA lane red at the verify step, so a missed rebuild is
reported rather than running the wrong JDK.

## Design: Nothing Installed on the Host

The target host is an NVIDIA DGX Spark (GB10, aarch64) running NVIDIA's own OS
image, and the fleet is built so that **running it changes nothing NVIDIA
configured**:

- **Runtime:** the Docker engine and NVIDIA Container Toolkit that ship with the
  host. GPU access is the toolkit's standard device reservation in the compose
  file; no runtime or toolkit configuration is edited.
- **Image:** the Linux CPU fleet's image (`../docker`), built unchanged. The
  only CUDA-specific pieces are runtime mounts and a preflight script.
- **CUDA toolkit:** the host's own, bind-mounted read-only at `/usr/local/cuda`.
  The CUDA backend's JNI library loads NVRTC from there (its runpath is
  `/usr/local/cuda/lib64`), and the driver library (`libcuda`) is injected by the
  NVIDIA runtime. Using the host's toolkit keeps it matched to the host driver
  by construction, the same trade the ROCm fleet makes with `/opt/rocm`.

This differs from the ROCm fleet, which uses rootless podman under a dedicated
service account. Rootless podman would require installing packages and changing
user-namespace configuration on this host, which is exactly what we avoid here.
The cost is that the runner containers run under the root Docker daemon. That is
acceptable only because **CI does not run for pull requests from forks**; if that
ever changes, revisit this choice before anything else.

## Prerequisites

Already present on a DGX Spark as shipped:

- Docker with the compose plugin, and the NVIDIA Container Toolkit
- The CUDA toolkit at `/usr/local/cuda` (with NVRTC)
- `curl` and `jq` on the host — `fleet.sh up` uses them to resolve the current
  `actions/runner` release (skipped only when `RUNNER_VERSION` is pinned in `.env`)

You need to provide:

- A **GitHub token** with `admin:org` (classic) or the organization
  "Self-hosted runners" permission (fine-grained), for org-scoped registration
- An account in the `docker` group to run `fleet.sh`
- The **sample library** directory (see *Test Data*)

Check the GPU is reachable from a container before anything else:

```bash
docker run --rm --gpus all ubuntu nvidia-smi -L
```

## Quick Start

```bash
cd tools/ci/cuda
cp .env.example .env
$EDITOR .env                  # set GITHUB_PAT
./fleet.sh up                 # build the image and start one runner
./fleet.sh logs -f            # the GPU preflight is the first thing logged
```

Start with **one** runner. This host has a single GPU whose memory is unified with
system RAM, and the workflow's own `max-parallel` (3 for both `test-cuda` and
`test-media-cuda`) bounds what a single pipeline can use. Raise the count with
`./fleet.sh up 2` only after measuring, and keep `RUNNER_MEMORY_LIMIT` times the
runner count well below the host's memory: the limit applies to every runner,
so the default 32g fits three runners on a 128 GB host, and 48g fits only two.
`.env.example` still sets `RUNNER_MEMORY_LIMIT=48g`, which overrides the compose
default, so a `.env` copied from it must be lowered to `32g` before running a
third runner.

## How It Works

Each runner container:

1. Runs `cuda-preflight.sh`, which checks that `nvidia-smi` lists a GPU, that
   NVRTC is present in the mounted toolkit, and that a staged sample library is
   readable. If any check fails it explains the
   likely cause and exits **without registering**. A runner that cannot see the
   GPU would otherwise take CUDA jobs and report results that measure nothing.
2. Hands over to the CPU fleet's entrypoint, which claims the lowest free
   `<prefix>-N` name and registers as an **ephemeral** runner with
   `--disableupdate`. The name is claimed with a lock in a volume that every
   replica shares (`RUNNER_SLOT_DIR`), not by asking GitHub which names are online.
   Replicas that start together therefore cannot pick the same name, and the
   registration's `--replace` cannot evict a live sibling. The lock is host-local,
   so give each host its own `RUNNER_PREFIX`.
3. Runs one job, exits, and is restarted by Docker, which registers it afresh.

### Why `--disableupdate`, and why `fleet.sh up` resolves the agent version

An ephemeral runner whose agent is one release behind updates itself at the
moment it reports a job's result. When that happens, GitHub can lose the
completion, and the job shows "in progress" for hours (see the ROCm README,
*Jobs stay "in progress"*). So the runners never self-update, and `fleet.sh up`
builds the image with the current `actions/runner` release instead, unless
`RUNNER_VERSION` is pinned in `.env`. Re-run `./fleet.sh up` every few weeks.
GitHub refuses work to agents that fall too far behind.

## Test Data (Sample Library)

`test-media-cuda` runs the studio suites, which read a curated audio sample
library through `AR_RINGS_LIBRARY` / `AR_RINGS_PATTERNS`. The compose file mounts
`AR_CI_SAMPLES_DIR` (default `/srv/ar-ci/music`) read-only at `/opt/ar-samples`,
laid out as in the ROCm fleet:

```
/srv/ar-ci/music/
├── Samples/
└── pattern-factory.json
```

The directory must exist before `fleet.sh up`. The mount is declared with
`create_host_path: false` precisely so that Docker never creates directories on
the host behind your back. Stage it with `tools/ci/sync-music-samples.sh` (see
the ROCm README's *Test Data*). Until it is staged, the tests that call
`AudioSceneTestBase.requireCuratedLibrary()` fail, and because the lane is
required, so does the merge gate.

`sync-music-samples.sh` makes the tree readable by its `--group` only, and the
image's `runner` user belongs to no host group. So `fleet.sh up` reads the
numeric group that owns `AR_CI_SAMPLES_DIR` and the compose file adds it to every
runner with `group_add`. If the tree is owned by a different group, pin the gid
by adding a line `AR_CI_SAMPLES_GID=<numeric gid>` to `.env`. The template does
not list this setting, and leaving it out (or empty) means "use the group that
owns `AR_CI_SAMPLES_DIR`". Because the group is read from the directory,
stage the library **before** running `fleet.sh up`. A directory still owned by
the root group (gid 0), for example one just created with `sudo mkdir`, is
refused instead of adding the root group to the runner. The preflight refuses to
register a runner that cannot read a library that is staged, and logs a
warning when no library has been staged yet.

## Operations

```bash
./fleet.sh up [N]       # build and start N runners (default 1); also how to scale
./fleet.sh down         # stop all; each runner deregisters on SIGTERM
./fleet.sh status
./fleet.sh logs [-f]
```

`tools/bin/fleet cuda <command>` is the same thing from anywhere in the
checkout — the fleet-wide entry point, which takes the same commands for every
platform.

`down` cancels any job in flight. Runners are ephemeral, so that only costs a
retry.

Verify registration:

```bash
gh api orgs/almostrealism/actions/runners \
    --jq '.runners[] | select(.labels[].name == "ar-ci-cuda") | {name, status}'
```

For org scope, grant the runner group access to the repository once (Org
Settings → Actions → Runner groups → Repository access), or jobs queue forever
against a runner that reports healthy.

## Maven dependency cache

Like the other ephemeral Linux fleets, these runners re-resolve the whole plugin
and dependency set from Maven Central on every job without a persistent cache,
which hits Central's 429 rate limit (full design: "Maven dependency caching" in
[`../README.md`](../README.md#maven-dependency-caching)). `docker-compose.yml`
mounts a **named volume** `ar-maven-cache` at `/opt/ar-maven-cache` — the shared
`../docker` image already creates that mount point owned by the runner user — and
the CI jobs point `maven.repo.local` at a per-runner subdirectory of it.

**Enable it** (safe any time; CI falls back to the empty per-container repository
until applied):

```bash
./fleet.sh up [N]       # recreates the containers so they mount the named volume
```

**Verify / roll back** (a cold cache resolves from Central, only slower):

```bash
docker volume inspect ar-ci-cuda_ar-maven-cache     # exists after `fleet.sh up`
./fleet.sh down
docker volume rm ar-ci-cuda_ar-maven-cache          # discard; rebuilds on next job
./fleet.sh up [N]
```

A job log's `Select Maven repository` step prints the repository it chose
(`using persistent shared Maven cache /opt/ar-maven-cache/<runner>` once warm).

## Files

```
tools/ci/cuda/
├── .env.example        # Credentials and runner settings template
├── docker-compose.yml  # GPU reservation, mounts, labels; builds ../docker
├── cuda-preflight.sh   # GPU and NVRTC checks before registering
├── fleet.sh            # up / down / status / logs
└── README.md           # This file
```

For the CPU fleet see [`../docker/`](../docker/); for the OpenCL fleet see
[`../rocm/`](../rocm/).
