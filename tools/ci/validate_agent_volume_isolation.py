#!/usr/bin/env python3
# Copyright 2026 Michael Murray
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Validate that FlowTree agent jobs cannot share data via a volume.

The single hard invariant for agents is that **no two agent jobs may
exchange data through a mounted volume**. A shared writable directory is both
a source of cross-workstream git collisions (see ``FLOWTREE_COLLISIONS.md``)
and a covert data-exfiltration channel between unrelated workstreams.

Each machine runs one FlowTree host Server. Its container Nodes start one
container per job from the agent worker image, and that launch is where
isolation is now expressed: every job gets a distinct host subdirectory bound
to ``/agent-transcripts`` and no other writable mount, and SSH keys are mounted
read-only. Those properties are asserted in Java, by
``DockerNodeTest.eachJobGetsAnIsolatedTranscriptDirectory`` and
``DockerNodeTest.sshKeysAreMountedReadOnly``, against ``DockerNode`` and
``DockerCliContainerLauncher``.

The agent ``docker-compose.yml`` therefore only builds that image. This script
parses it and fails (exit 1) when any of the following is true:

1. **A Server-in-a-container service.** An agent service declares
   ``volumes``, a ``restart`` policy, a ``command`` or an ``entrypoint``. An
   image-build service needs none of them; a long-running agent service is
   the retired layout, in which a container ran a Server and isolation
   depended on per-service compose mounts.

2. **No agent services.** The file defines no agent service at all, so it
   cannot silently vanish or be emptied.

For any compose file (including one passed explicitly), the per-service
checks of the retired layout still apply as well:

3. **Cross-agent sharing.** Some host path / named volume is mounted
   *writable* by one agent and is *also reachable* (writable or read-only,
   via the same path or an ancestor/descendant path) by a different agent.
   Read-only mounts shared across agents are fine — a read-only mount cannot
   carry data *from* one agent *to* another — so only writable sources open a
   channel.

4. **Guard drift.** Some agent has a writable mount whose target is not the
   single sanctioned sink ``/agent-transcripts``. The in-container guard in
   ``entrypoint.sh`` refuses to start such a container; this check fails CI
   for the same condition so the misconfiguration is caught before deploy.

The companion in-container guard (``entrypoint.sh``) enforces the *local*
half of the invariant (a container permits only ``/agent-transcripts``
writable) for every job the image runs.

Usage::

    python tools/ci/validate_agent_volume_isolation.py [COMPOSE_FILE ...]

With no arguments it validates ``flowtree/runtime/agent/docker-compose.yml``
relative to the repository root.
"""

from __future__ import annotations

import itertools
import os
import re
import sys
from typing import Dict, List, Optional

import yaml

# The one mount point agents are allowed to have writable. Kept in lockstep
# with entrypoint.sh and OpencodeTranscriptWriter.WELL_KNOWN_TRANSCRIPT_DIR.
SANCTIONED_WRITABLE_TARGET = "/agent-transcripts"

# Path to the agent Dockerfile, used to recognise agent services regardless
# of how they are named.
AGENT_DOCKERFILE_SUFFIX = "flowtree/runtime/agent/Dockerfile"

# Service keys only a long-running (Server-in-a-container) agent service
# needs. An agent service that only builds the worker image declares none.
SERVER_IN_A_CONTAINER_KEYS = ("volumes", "restart", "command", "entrypoint")

# Matches the interpolation forms compose expands: ``$$`` (a literal ``$``),
# ``${VAR}``, ``${VAR-default}`` / ``${VAR:-default}``, ``${VAR?err}`` /
# ``${VAR:?err}``, ``${VAR+alt}`` / ``${VAR:+alt}``, and the unbraced ``$VAR``.
_ENV_PATTERN = re.compile(
    r"\$(?:(?P<escape>\$)"
    r"|\{(?P<braced>[A-Za-z_][A-Za-z0-9_]*)(?:(?P<op>:?[-?+])(?P<arg>[^}]*))?\}"
    r"|(?P<bare>[A-Za-z_][A-Za-z0-9_]*))")

# Strings that, besides the boolean true, make a long-syntax mount read-only.
# Anything else, including ``"false"`` and ``"no"``, leaves it writable.
_READ_ONLY_TRUE = ("true", "True")


class Volume:
    """A single parsed volume mount on a service.

    ``source`` is the source as the compose file spells it (after variable
    interpolation) and is what messages name. ``store`` is the backing store
    it denotes, which is what sharing is decided on: a host path for a bind,
    or the resolved identity of a named volume (see :meth:`resolve_named_store`).
    """

    def __init__(self, source: Optional[str], target: str, read_only: bool,
                 bind: bool = False):
        self.source = source
        self.store = source
        self.target = target
        self.read_only = read_only
        self.bind = bind

    @property
    def is_anonymous(self) -> bool:
        """Anonymous volumes (target only, no source) are per-container."""
        return self.source is None

    @property
    def is_bind(self) -> bool:
        """True when the store denotes a host path rather than a named volume.

        A long-syntax ``type: bind`` mount is a host path however its source
        is spelled; in the short syntax compose reads a source starting with
        ``/``, ``.`` or ``~`` as a host path and anything else as a volume name.
        A source that starts with an unset variable's placeholder is compared
        as a path too, so ``${DIR}/data`` contains ``${DIR}/data/sub``.
        """
        return self.store is not None and (
            self.bind or self.store.startswith(("/", ".", "~", "<<"))
        )

    def resolve_named_store(self, definitions) -> None:
        """Point a named volume's ``store`` at the storage it actually denotes.

        A ``local`` volume whose ``driver_opts`` bind a host ``device`` is that host
        directory, so it is compared as a bind. Otherwise the volume is the one its
        ``name:`` gives, or for an ``external`` volume without one its key; two
        keys with the same such name are one volume. A plain key is scoped to the
        compose project, which no explicit name is taken to coincide with.
        """
        definition = definitions.get(self.source) if isinstance(definitions, dict) else None
        if not isinstance(definition, dict):
            definition = {}
        options = definition.get("driver_opts")
        if isinstance(options, dict) and options.get("device") is not None:
            flags = str(options.get("o", "")).split(",")
            if "bind" in flags or "rbind" in flags:
                self.store = resolve_env(str(options["device"]))
                self.bind = True
                return
        external = definition.get("external")
        explicit = definition.get("name")
        if explicit is None and isinstance(external, dict):
            explicit = external.get("name")
        if explicit is not None:
            self.store = "volume:" + resolve_env(str(explicit))
        elif external:
            self.store = "volume:" + self.source
        else:
            self.store = "project-volume:" + self.source


def resolve_env(value: str) -> str:
    """Substitute compose variable interpolation in *value*.

    A variable with a default uses that default, and ``${VAR+alt}`` uses
    ``alt`` when the variable is set. ``$$`` is a literal ``$``. A variable
    with no default, braced or not, takes its value from the environment;
    when it is unset it is replaced by a stable placeholder unique to the
    variable name (``<<VAR>>``) so that two services referencing the same
    undefined variable still compare equal — i.e. accidental sharing through an
    unset variable is detected rather than hidden.
    """

    def _sub(match: "re.Match[str]") -> str:
        if match.group("escape") is not None:
            return "$"
        name = match.group("braced") or match.group("bare")
        op, arg = match.group("op"), match.group("arg")
        env = os.environ.get(name)
        is_set = env is not None and (env != "" or not (op or "").startswith(":"))
        if op is not None and op.endswith("-"):
            return arg
        if op is not None and op.endswith("+"):
            return arg if is_set else ""
        if env is not None and env != "":
            return env
        return "<<%s>>" % name

    return _ENV_PATTERN.sub(_sub, value)


def parse_volume(entry) -> Optional[Volume]:
    """Parse one compose ``volumes`` entry (short string or long mapping)."""
    if isinstance(entry, dict):
        target = entry.get("target")
        if target is None:
            return None
        source = entry.get("source")
        value = entry.get("read_only")
        read_only = value is True or (isinstance(value, str) and value in _READ_ONLY_TRUE)
        return Volume(
            resolve_env(source) if source is not None else None,
            resolve_env(target),
            read_only,
            bind=entry.get("type") == "bind",
        )

    if isinstance(entry, str):
        text = resolve_env(entry)
        # Split into at most 3 fields: SOURCE:TARGET:MODE. Anonymous volumes
        # are a single field (the target).
        parts = text.split(":")
        if len(parts) == 1:
            return Volume(None, parts[0], False)
        if len(parts) == 2:
            return Volume(parts[0], parts[1], False)
        source, target, mode = parts[0], parts[1], parts[2]
        read_only = "ro" in mode.split(",")
        return Volume(source, target, read_only)

    return None


def agent_services(compose: dict) -> Dict[str, List[Volume]]:
    """Return ``{service_name: [Volume, ...]}`` for every agent service.

    A service is treated as an agent when its name starts with ``agent`` or
    when its build ``dockerfile`` points at the agent Dockerfile.
    """
    services = compose.get("services") or {}
    definitions = compose.get("volumes") or {}
    result: Dict[str, List[Volume]] = {}
    for name, spec in services.items():
        if not isinstance(spec, dict):
            continue
        if not _is_agent_service(name, spec):
            continue
        volumes: List[Volume] = []
        for entry in spec.get("volumes") or []:
            parsed = parse_volume(entry)
            if parsed is not None:
                if not parsed.is_anonymous and not parsed.is_bind:
                    parsed.resolve_named_store(definitions)
                volumes.append(parsed)
        result[name] = volumes
    return result


def _is_agent_service(name: str, spec: dict) -> bool:
    if name == "agent" or name.startswith("agent-"):
        return True
    build = spec.get("build")
    if isinstance(build, dict):
        dockerfile = str(build.get("dockerfile", ""))
        if dockerfile.endswith(AGENT_DOCKERFILE_SUFFIX):
            return True
    return False


def _normalize(source: str) -> str:
    """Normalise a bind source for comparison.

    ``~`` is expanded as compose expands it, and the leading ``//`` that
    ``normpath`` keeps (POSIX leaves its meaning to the implementation; Linux
    reads it as ``/``) is collapsed, so every spelling of a path compares equal.
    """
    path = os.path.normpath(os.path.expanduser(source))
    if path.startswith("//"):
        path = "/" + path.lstrip("/")
    return path


def _relative_anchor(*sources: str) -> str:
    """An absolute stand-in for the compose directory of *sources*.

    Each normalised relative source climbs at most its count of leading
    ``..`` components; the anchor is one level deeper than the largest climb,
    so no source resolves above the filesystem root and the anchor's
    component names cannot coincide with a real directory name in a source.
    """
    climb = max(
        len(list(itertools.takewhile(lambda part: part == os.pardir,
                                     source.split(os.sep))))
        for source in sources)
    return os.sep + os.sep.join(
        "\0compose-ancestor-%d" % level for level in range(climb + 1))


def paths_overlap(a: str, b: str) -> bool:
    """True when bind sources *a* and *b* are the same or nested.

    Either being an ancestor of the other constitutes overlap: if agent A can
    write ``/data`` and agent B mounts ``/data/sub``, A can deposit a file for
    B to read. The filesystem root is an ancestor of every absolute path.

    Two relative sources are both resolved against the compose directory, so
    ``.`` contains ``./data``, and ``..`` contains ``.`` and ``data``. Their
    position is compared under a synthetic anchor deep enough for every
    ``..`` they climb; the compose directory's own name is unknown, so
    ``../elsewhere`` is never taken to be the compose directory. An absolute
    and a relative source are never compared as nested.
    """
    na, nb = _normalize(a), _normalize(b)
    if not os.path.isabs(na) and not os.path.isabs(nb):
        anchor = _relative_anchor(na, nb)
        na = os.path.normpath(os.path.join(anchor, na))
        nb = os.path.normpath(os.path.join(anchor, nb))
    try:
        common = os.path.commonpath([na, nb])
    except ValueError:
        return False
    return common in (na, nb)


def _sources_overlap(va: Volume, vb: Volume) -> bool:
    """True when two volumes resolve to a shared backing store."""
    if va.store is None or vb.store is None:
        return False
    if va.is_bind and vb.is_bind:
        return paths_overlap(va.store, vb.store)
    # Named volumes (or a named volume vs. a bind): they share storage only
    # when the resolved identities are exactly equal.
    return va.store == vb.store


def find_server_in_container_services(compose: dict) -> List[str]:
    """Return a violation for every agent service that is not a build only.

    An agent service that declares any of ``SERVER_IN_A_CONTAINER_KEYS`` is
    a long-running agent, the layout that ran a Server in a container. Agents
    now run as one host Server per machine whose container Nodes launch one
    container per job, so the compose file may only build the worker image.
    An agent service must therefore also build that image from the agent
    Dockerfile: one that only names an ``image`` would leave a deploy using
    whatever worker image already exists while this check stays green.
    """
    violations: List[str] = []
    services = compose.get("services") or {}
    for name in sorted(services):
        spec = services[name]
        if not isinstance(spec, dict) or not _is_agent_service(name, spec):
            continue
        build = spec.get("build")
        dockerfile = str(build.get("dockerfile", "")) if isinstance(build, dict) else ""
        if not dockerfile.endswith(AGENT_DOCKERFILE_SUFFIX):
            violations.append(
                "%s does not build the worker image from %s: the agent compose "
                "file exists only to build that image."
                % (name, AGENT_DOCKERFILE_SUFFIX)
            )
        declared = [key for key in SERVER_IN_A_CONTAINER_KEYS if key in spec]
        if declared:
            violations.append(
                "%s declares %s: it is a Server-in-a-container service. The "
                "agent compose file may only build the worker image; a host "
                "Server's container Nodes start one isolated container per job."
                % (name, ", ".join(declared))
            )
    return violations


def find_violations(compose: dict) -> List[str]:
    """Return the cross-agent sharing and guard-drift violations.

    These are the per-service checks of the retired layout, kept so that any
    compose file that does mount volumes into agent services is still held to
    them. Returns a list of human-readable messages (empty when clean).
    """
    agents = agent_services(compose)
    violations: List[str] = []

    # Check 2 (guard drift): writable mounts must target the sanctioned sink.
    for name, volumes in sorted(agents.items()):
        for vol in volumes:
            if vol.read_only:
                continue
            if vol.target != SANCTIONED_WRITABLE_TARGET:
                violations.append(
                    "%s has a writable mount targeting %r; the only writable "
                    "mount an agent may have targets %r (entrypoint.sh would "
                    "refuse to start this container)."
                    % (name, vol.target, SANCTIONED_WRITABLE_TARGET)
                )

    # Check 1 (cross-agent sharing): a source writable by one agent must not be
    # reachable by any other agent. Ordered pairs, so either agent may be the
    # writer; a writable-writable pair is reported once, from its first name.
    names = sorted(agents)
    for a_name in names:
        for b_name in names:
            if a_name == b_name:
                continue
            for va in agents[a_name]:
                if va.read_only or va.is_anonymous:
                    continue
                for vb in agents[b_name]:
                    if vb.is_anonymous:
                        continue
                    if not vb.read_only and b_name < a_name:
                        continue
                    if _sources_overlap(va, vb):
                        violations.append(
                            "%s (writable %r -> %s) and %s (%r -> %s) share a "
                            "volume source; one agent could pass data to the "
                            "other. Give each agent a DISTINCT source."
                            % (
                                a_name, va.source, va.target,
                                b_name, vb.source, vb.target,
                            )
                        )
    return violations


def load_compose(path: str) -> dict:
    """Load a compose file, returning the parsed mapping."""
    with open(path, "r", encoding="utf-8") as handle:
        return yaml.safe_load(handle)


def validate_file(path: str) -> List[str]:
    """Validate a single compose file, returning violation messages."""
    compose = load_compose(path)
    if not isinstance(compose, dict):
        return ["%s: not a valid compose mapping" % path]
    agents = agent_services(compose)
    if not agents:
        return ["%s: no agent services found to validate" % path]
    return find_server_in_container_services(compose) + find_violations(compose)


def _default_compose_path() -> str:
    repo_root = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
    return os.path.join(repo_root, "flowtree", "runtime", "agent", "docker-compose.yml")


def main(argv: List[str]) -> int:
    paths = argv[1:] or [_default_compose_path()]
    failed = False
    for path in paths:
        try:
            violations = validate_file(path)
        except FileNotFoundError:
            print("ERROR: compose file not found: %s" % path, file=sys.stderr)
            failed = True
            continue
        if violations:
            failed = True
            print("FAIL: %s" % path, file=sys.stderr)
            for message in violations:
                print("  - %s" % message, file=sys.stderr)
        else:
            print("OK: %s — agent services only build the worker image" % path)
    if failed:
        print(
            "\nAgent volume isolation check FAILED. Two agent jobs must never "
            "be able to share data through a volume, and the agent compose "
            "file may only build the worker image. See the volume policy in "
            "flowtree/runtime/agent/docker-compose.yml.",
            file=sys.stderr,
        )
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv))
