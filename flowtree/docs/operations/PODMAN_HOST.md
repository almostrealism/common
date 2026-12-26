# Container Nodes on a podman host

A Linux host whose container engine is podman runs container Nodes the way a
Docker host does: one FlowTree host Server per machine, and one container per
job. Podman is a setting of the `docker` Node kind, not a kind of its own:

```properties
nodes.0.kind=docker
nodes.0.engine=podman
nodes.0.labels.platform=linux
nodes.0.image=localhost/flowtree/agent:latest
nodes.0.cpus=4
nodes.0.memory=8g
```

Without `engine`, a Node uses docker exactly as before. The engine is never
detected, so a host with both installed uses the one its node list names.

> **Not yet proven on a real host.** The command lines and refusals described
> here are tested against a stand-in for podman. Go through
> [Checking a new host](#checking-a-new-host) on the first real one.

## Prerequisites

| Needed | Why |
|---|---|
| Linux with systemd and cgroup v2 | rootless podman limits containers only under cgroup v2 |
| podman 4.3 or later | `--userns=keep-id:uid=...,gid=...` |
| `newuidmap`/`newgidmap` (package `uidmap`) | rootless user namespaces |
| `/etc/subuid` and `/etc/subgid` ranges for the account | the same |
| lingering for the account (`loginctl enable-linger`) | its systemd manager, which owns its podman service and containers, runs from boot without a login |
| the `cpu` and `memory` controllers delegated to `user@<uid>.service` | without them the limits are refused |
| `crun` as podman's OCI runtime | only it keeps the account's device groups (needed for `/dev` devices) |

The podman service here is the account's own `podman.socket`, not a root
daemon. The account must not be in the `docker` group and needs no other
privilege.

## Setting up N podman Nodes

On Debian or Ubuntu, from a checkout you own, as an administrator:

```bash
tools/bin/fleet linux host --container-engine podman --host-nodes 0 --container-nodes N
```

This does everything in the table, writes the node list and installs the host
Server (see `tools/ci/linux/README.md`). Use `--host-nodes 0` on a machine that
also runs CI: a native Node runs jobs in the Server's own process, with no
limit of its own.

By hand, for an account `<user>` with user ID `<uid>`:

1. Install podman, `uidmap`, `crun` and `dbus-user-session` (or your
   distribution's equivalents), and give the account ranges in `/etc/subuid`
   and `/etc/subgid` that overlap no other account's.
2. `sudo loginctl enable-linger <user>`
3. Create `/etc/systemd/system/user@<uid>.service.d/50-flowtree-delegate.conf`:

   ```ini
   [Service]
   Delegate=cpu cpuset io memory pids
   ```

   then `sudo systemctl daemon-reload && sudo systemctl restart user@<uid>.service`.
4. Write `nodes.properties` with one block like the one above per Node, the
   indices contiguous from 0, and `agent.env` as on any Linux host.
5. As the account, run `flowtree/runtime/agent/linux/install.sh`.

The installer enables the account's `podman.socket`, builds the image with
podman, and starts one container per Node to check it before it replaces the
running Server. It refuses limits that together cover the whole machine.

### Changing the number of Nodes, and removing them

Edit `nodes.properties` (keep the indices contiguous from 0) and run the
installer again. Deleting every podman entry leaves the Server without them;
there is no per-Node unit to remove. To undo the host's preparation as well:

```bash
# as the account
systemctl --user disable --now podman.socket
podman rmi localhost/flowtree/agent:latest
# as an administrator, if nothing else of the account uses them
sudo loginctl disable-linger <user>
sudo rm /etc/systemd/system/user@<uid>.service.d/50-flowtree-delegate.conf
sudo systemctl daemon-reload
```

## What differs from docker

Everything above the command line is shared. `PodmanCliContainerLauncher`
holds the differences:

| | docker | podman |
|---|---|---|
| Who starts the container | the root daemon | the account's own podman service (`--url unix://$XDG_RUNTIME_DIR/podman/podman.sock`). The Server's unit sets `NoNewPrivileges`, under which podman's setuid helpers do not work, so the Server never starts a container itself |
| File ownership in mounts | the image's user ID as it is on the host | `--userns=keep-id:uid=1000,gid=1000`: the image's `agent` account is the Server's account on the host, so transcripts belong to it |
| SELinux | not handled | transcript directory `:Z` (this container only), SSH keys `:ro,z` (shared by containers). `nodes.<i>.mounts` are not relabelled |
| Image | a missing one is looked up on Docker Hub | `--pull=never`. The Dockerfile names its base images' registry, because podman may resolve no short names |
| Reaching the network | the bridge network | podman's rootless default. A worker only makes outbound connections; no peer ever connects to it |
| Restart | the Server's unit restarts the Server; a job's container is never restarted | the same, so no unit is generated per Node. Lingering plus `podman.socket` replace the daemon being up at boot |
| Containers left by a Server that was killed | they finish on their own | removed when the Node next starts, since they would use resources beside the new ones. Containers of a running Server are left alone |
| Removing a container | `rm -f` | `rm -f -t 0`; podman otherwise waits ten seconds |
| Logs | the daemon's log driver | `--log-driver=k8s-file`, removed with the container. `podman logs <name>` works while the job runs; the job's output goes to the Server either way |
| Limits | always applied | proven at start, below |
| Devices | not configurable | an explicit list, below |
| How the job describes itself | `(docker)` | `(podman)`; `(no container)` on a host |

Every container Node, whatever its engine, also gives its containers the host
name `<host>-node-<index>`, which is the name a job reports. Two Nodes of one
host are therefore told apart and both name the host. A container Node is
labelled `container-engine=docker` or `container-engine=podman` as well as
`node-kind`, so a job can require one engine.

### Addresses

Inside a container, `localhost` is the container. When the controller or an
inference endpoint runs on the same host, name it in `agent.env` by an address
containers can reach, such as `host.containers.internal`. Depending on podman's
version and network helper, the host's own LAN address may not be reachable
from a rootless container.

## Resource limits

`nodes.<i>.cpus` and `nodes.<i>.memory` are required. When the Server builds a
podman Node it starts one short container with the Node's own options and the
mounts a job gets (the SSH keys and a transcript directory), without network or
tokens, and reads `cpu.max` and `memory.max` from inside it. If either is `max`,
or the container cannot start, write its transcript directory or run as the
image's `agent` account (user and group ID 1000), the Server refuses to start
and its log says what to configure. systemd retries it every 30 seconds, so it
recovers by itself once the host is fixed. The refusal stops the whole Server,
including its other Nodes; `install.sh` makes the same check first, so an
install never replaces a working Server with one that refuses.

`nodes.<i>.limits=optional` accepts a Node without enforced limits. It still
passes both, so one that works applies, and logs a warning about one that does
not. Only where no container starts with limits are both left out. Do not set
it on a host that also runs CI.

The limits are per container, and a Node runs one job at a time, so the Nodes
together use at most the sum of their limits.

## GPUs

A Node gets exactly the devices it lists. No container is privileged, and
seccomp, dropped capabilities and SELinux separation stay on. The check
container must be able to open every `/dev` device, or the Node is refused.

Only the image's OpenCL loader and `clinfo` come from the image. The driver
comes from the host, because it must match the host's kernel.

### AMD (OpenCL through ROCm)

```properties
nodes.0.devices=/dev/kfd,/dev/dri/renderD128
nodes.0.mounts=/opt/rocm
nodes.0.labels.gpu=opencl
```

- List the one render node of the GPU (`ls -l /dev/dri/by-path`), not
  `/dev/dri`.
- The account must be in the group that owns both files, usually `render`:
  `sudo usermod -aG render <user>`, then restart `user@<uid>.service`, since
  its podman service keeps the groups it started with. The container keeps all
  of the account's supplementary groups, so give the account no others.
- `/opt/rocm` is the host's ROCm. The image names its OpenCL library by
  absolute path; `tools/ci/rocm/README.md` explains why.
- On a host where SELinux is enforcing, a container may be denied `/dev/kfd`
  until the `container_use_devices` boolean is on. That boolean loosens device
  access for every container on the host, so nothing here sets it: it is the
  owner's decision.

### NVIDIA (Container Device Interface)

```properties
nodes.0.devices=nvidia.com/gpu=0
nodes.0.labels.gpu=cuda
```

Install the NVIDIA Container Toolkit and generate the specification on the
host with `sudo nvidia-ctk cdi generate --output=/etc/cdi/nvidia.yaml`, again
after every driver update. It carries the device files and driver libraries, so
no `mounts` are needed. The check cannot open a device named this way; confirm
it with step 5 below.

## Credentials

As on a docker host: values are read from `agent.env` and passed to podman by
name, never in an argument list, a unit file or the image. `SSH_KEY_DIR` must
name a directory whose key belongs to the Server's account, since that is who
the container runs as. Use a directory made for this: where SELinux is
enforcing it is relabelled for containers, which needs the account to own it.
The check container mounts it too, so a refused relabel stops the Node at start.

## Checking a new host

Nothing below has been run by the tests. Do it once on the first host:

1. **One Node.** Set up a host with `--container-nodes 1`. The installer must
   pass its container check and report the agent connected.
2. **A job.** Submit a job that requires `server:<name>,container-engine:podman`
   and check that it succeeds and that its start message says `(podman)` and
   names `<host>-node-0`.
3. **File ownership.** On the host, as the account,
   `ls -ln ~/.flowtree/agent-transcripts/*`: every file must have the account's
   own user ID and be readable without `podman unshare`.
4. **The CPU limit under load.** Submit a shell job that runs
   `timeout 60 sh -c 'for i in $(seq $(nproc)); do while :; do :; done & done; wait'`.
   While it runs, `podman stats --no-stream`, as the account, must show at most
   `cpus` × 100 %, and CI jobs on the host must keep running normally.
5. **The GPU.** Submit a shell job that runs `clinfo -l`; it must list the GPU.
   For NVIDIA also run `nvidia-smi`.
6. **A second Node.** Add `nodes.1.*` and run the installer again. Submit two
   jobs that each run `hostname; pwd; touch marker; ls; sleep 60` at the same
   time. They must report `<host>-node-0` and `<host>-node-1`, and neither may
   see the other's files.
7. **A refusal.** Remove the delegation drop-in, restart `user@<uid>.service`
   and run `install.sh --no-build`. It must refuse and name `Delegate=`. Put
   the drop-in back afterwards.
