#!/usr/bin/env bash
#
# FlowTree agent worker entrypoint.
#
# The agent image is the per-job worker a host Server's docker/colima Node
# starts, once per job. This entrypoint checks the container's mounts,
# applies the git identity, and runs one io.flowtree.jobs.CodingAgentJobWorker:
# the worker reads the encoded job from standard input, runs it, writes its
# framed result to standard output, and exits. It never starts a FlowTree
# Server — the Server runs on the host and owns this container's Node.
#
# Environment (forwarded by the Node from the host Server's environment;
# everything else the job needs rides the serialized job itself):
#   CLAUDE_CODE_OAUTH_TOKEN  - agent credential (or ANTHROPIC_API_KEY)
#   FLOWTREE_ROOT_HOST       - controller hostname, for the job's tool URLs
#   FLOWTREE_ROOT_PORT       - controller port
#   FLOWTREE_WORKING_DIR     - container-local workspace root
#   GIT_USER_NAME            - fallback git author name
#   GIT_USER_EMAIL           - fallback git author email
#   MAVEN_OPTS               - JVM options for the worker: the host's
#                              AGENT_JVM_OPTS (default: -Xmx2048m)

set -euo pipefail

# ── Writable-volume guard (refuse to start on any UNSANCTIONED writable mount) ──
#
# Writable shared volumes caused the April 2026 cross-workstream collision
# documented in FLOWTREE_COLLISIONS.md: two agent containers mounting the
# same `flowtree_workspaces` volume wrote to the same git working tree
# concurrently, and the advisory file lock failed because git stash
# unlinked the lock file mid-job. More broadly, any writable directory
# shared between agents is a cross-workstream data-exfiltration channel.
#
# The deeper invariant is therefore: NO two agents may share data through
# a volume. The one writable mount agents are permitted is the per-agent
# transcript sink at /agent-transcripts, and its cross-agent isolation
# (each agent binding a DISTINCT host subdirectory) is verified at the
# per-job launch by the host Server's container Node, which binds a fresh
# host subdirectory for every job — this in-container guard cannot see
# other containers' mounts, so it only enforces the local half: the ONLY
# writable mount allowed here is /agent-transcripts. Any other writable
# mount aborts startup, and the Node records the job as failed.
#
# Read-only bind mounts (ssh keys, models, samples) are always fine — a
# read-only mount cannot carry data from one agent to another.
#
# System mounts managed by Docker (overlay rootfs, proc, sys, dev, run,
# /etc/hostname, /etc/hosts, /etc/resolv.conf) are exempt — these are
# not operator-controlled and are unavoidably writable.
_flowtree_check_mount_writability() {
    local violations
    violations=$(awk '
        {
            mp = $5
            opts = $6
            # Skip kernel/pseudo filesystems and Docker-managed /etc files.
            if (mp == "/" \
                || mp == "/proc" || index(mp, "/proc/") == 1 \
                || mp == "/sys"  || index(mp, "/sys/")  == 1 \
                || mp == "/dev"  || index(mp, "/dev/")  == 1 \
                || mp == "/run"  || index(mp, "/run/")  == 1 \
                || mp == "/etc/hostname" \
                || mp == "/etc/hosts" \
                || mp == "/etc/resolv.conf") {
                next
            }
            # The single sanctioned writable mount: the per-agent transcript
            # sink. Exact match only — no subpaths — so a stray writable mount
            # like /agent-transcripts-evil is still reported.
            if (mp == "/agent-transcripts") {
                next
            }
            # Mount options (field 6) begin with rw or ro.
            split(opts, flags, ",")
            if (flags[1] == "rw") print mp
        }
    ' /proc/self/mountinfo | sort -u)

    if [ -n "${violations}" ]; then
        cat >&2 <<EOF
ERROR: FlowTree agent worker refuses to start -- unsanctioned writable volumes are attached.

Writable mounts detected:
$(printf '  %s\n' "${violations//$'\n'/$'\n'  }")

The ONLY writable mount an agent may have is the per-agent transcript
sink at /agent-transcripts. Every other mount must be read-only.

This guard exists because writable shared volumes caused the April 2026
cross-workstream collision documented in FLOWTREE_COLLISIONS.md: two
agent containers mounting the same volume at /workspace/project wrote
to the same git working tree simultaneously, and the in-repo advisory
file lock failed because 'git stash --include-untracked' unlinked the
lock file mid-job. A shared writable directory is also a cross-workstream
data-exfiltration channel between unrelated agents.

To fix the misconfiguration:
  * Remove every '-v' flag from 'docker run' that is not marked ':ro',
    except the per-job transcript bind '<host>/<job>:/agent-transcripts'
    that the host Server's container Node adds.
  * Each job's container must clone the repository onto its own
    overlay filesystem. Expect a cold 'git clone' for every job --
    this is deliberate: it is the only way to guarantee isolation.
  * Read-only reference mounts (ssh keys, models, samples) are fine
    and should continue to be passed as ':ro' binds.
  * If you add a writable transcript mount, give EACH agent a DISTINCT
    host subdirectory so no two agents can read each other's data.
EOF
        exit 1
    fi
}

_flowtree_check_mount_writability

# ── Git identity (fallback for repositories the job does not configure) ──

if [ -n "${GIT_USER_NAME:-}" ]; then
    git config --global user.name "${GIT_USER_NAME}"
fi
if [ -n "${GIT_USER_EMAIL:-}" ]; then
    git config --global user.email "${GIT_USER_EMAIL}"
fi

# ── Run one job ─────────────────────────────────────────────────────
#
# Standard output is the worker's only channel back to the host Node, so
# nothing above writes to it on success. The grant sits outside MAVEN_OPTS
# so an operator setting cannot drop it. exec keeps standard input (the
# encoded job) attached to the worker.

JAVA_OPTS="${MAVEN_OPTS:--Xmx2048m}"

# The grant sits outside JAVA_OPTS so an operator MAVEN_OPTS cannot drop it.
# JAVA_OPTS is split into words on purpose: it carries several JVM options.
# shellcheck disable=SC2086
exec java --enable-native-access=ALL-UNNAMED ${JAVA_OPTS} \
    -cp "/app/lib/*" \
    io.flowtree.jobs.CodingAgentJobWorker
