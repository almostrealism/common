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
``DockerCliContainerLauncher``, and for podman in ``PodmanNodeTest``.

The agent ``docker-compose.yml`` therefore only builds that image. This script
parses it and fails (exit 1) when any of the following is true:

1. **A Server-in-a-container service.** An agent service declares
   ``volumes``, ``volumes_from``, a ``restart`` policy, a ``command`` or an
   ``entrypoint``, directly or through ``extends``. An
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
   channel. A service's mounts include those it inherits through ``extends``
   and the very volumes it takes through ``volumes_from``; one this file
   cannot resolve is a violation. Where a source's position is not known (a
   relative path against an absolute one, a home directory, an unset
   variable) it is taken to overlap, and a service that may run more than one
   replica shares its writable mounts with itself.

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
import unicodedata
from typing import Dict, List, Optional, Tuple

import yaml

# The one mount point agents are allowed to have writable. Kept in lockstep
# with entrypoint.sh and OpencodeTranscriptWriter.WELL_KNOWN_TRANSCRIPT_DIR.
SANCTIONED_WRITABLE_TARGET = "/agent-transcripts"

# Path to the agent Dockerfile, used to recognise agent services regardless
# of how they are named.
AGENT_DOCKERFILE_SUFFIX = "flowtree/runtime/agent/Dockerfile"

# Service keys only a long-running (Server-in-a-container) agent service
# needs. An agent service that only builds the worker image declares none.
SERVER_IN_A_CONTAINER_KEYS = ("volumes", "volumes_from", "restart", "command", "entrypoint")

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

# The stand-in :func:`resolve_env` leaves for an unset variable.
_PLACEHOLDER = re.compile(r"<<[A-Za-z_][A-Za-z0-9_]*>>")

# The compose project name, unknown to the validator: ``-p`` and
# ``COMPOSE_PROJECT_NAME`` override the file's ``name:`` when compose runs.
_PROJECT_PLACEHOLDER = "<<COMPOSE_PROJECT_NAME>>"

# Docker's default data root, which holds every named and anonymous volume. A
# bind that may reach it reaches them all. A daemon configured with another
# data root is not visible to this validator.
DOCKER_DATA_ROOT = "/var/lib/docker"


class Volume:
    """A single parsed volume mount on a service.

    ``source`` is the source as the compose file spells it (after variable
    interpolation) and is what messages name. ``store`` is the backing store
    it denotes, which is what sharing is decided on: a host path for a bind,
    or the resolved identity of a named volume (see :meth:`resolve_named_store`).
    An anonymous volume is created for the container of the service that
    declares it, so its store names that service and its target; a service
    that takes it through ``volumes_from`` shares that same store.
    """

    def __init__(self, source: Optional[str], target: str, read_only: bool,
                 bind: bool = False):
        self.source = source
        self.store = source
        self.target = target
        self.read_only = read_only
        self.bind = bind

    def owned_by(self, service: str) -> "Volume":
        """Give an anonymous volume the identity of the *service* whose
        container creates it; any other volume is returned unchanged."""
        if self.is_anonymous:
            self.store = "anonymous:%s:%s" % (service, self.target)
        return self

    def mounted(self, read_only: bool) -> "Volume":
        """This volume as another service mounts it through ``volumes_from``:
        the same store, read-only when either mount is."""
        copy = Volume(self.source, self.target, self.read_only or read_only, self.bind)
        copy.store = self.store
        return copy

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
        keys with the same such name are one volume. A plain key is created as
        ``<project>_<key>``, and the project name can be overridden when compose
        runs, so it is compared with the project as an unknown placeholder:
        an explicit name ending in ``_<key>`` may be the same volume.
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
            self.store = "volume:" + _PROJECT_PLACEHOLDER + "_" + self.source


def resolve_env(value: str) -> str:
    """Substitute compose variable interpolation in *value*.

    Defaults follow compose: ``${VAR-default}`` uses the default only when
    the variable is unset, ``${VAR:-default}`` also when it is empty, and
    ``${VAR+alt}`` uses ``alt`` when the variable is set. The environment the
    validator runs in stands for the deploy environment, as it does for a
    variable with no default. ``$$`` is a literal ``$``. A variable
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
            return env if is_set else arg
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
    when its build ``dockerfile`` points at the agent Dockerfile. Its volumes
    are those of its effective spec (:func:`effective_services`) and every
    volume it takes from another service through ``volumes_from``.
    """
    return _agent_mounts(compose)[0]


def effective_services(compose: dict) -> Dict[str, Tuple[dict, List[str]]]:
    """Return ``{service_name: (spec, problems)}`` with each service's
    ``extends`` chain applied, as compose applies it.

    A base service's keys are inherited unless the service sets them (a
    mapping both set is merged key by key), its ``volumes`` are merged by
    target and its ``volumes_from`` are added. An
    ``extends`` that names another file, or a service this file does not
    define, cannot be followed; it is recorded in ``problems``, because the
    mounts it would add cannot be verified.
    """
    services = compose.get("services") or {}
    resolved: Dict[str, Tuple[dict, List[str]]] = {}

    def resolve(name, chain):
        if name in resolved:
            return resolved[name]
        spec = services.get(name)
        if not isinstance(spec, dict) or name in chain:
            return {}, ["%s extends %r, which is not a service this file defines "
                        "without a cycle; its mounts cannot be verified." % (chain[-1], name)]
        merged: dict = {}
        problems: List[str] = []
        extends = spec.get("extends")
        if extends is not None:
            base = extends.get("service") if isinstance(extends, dict) else extends
            if not isinstance(base, str) or (isinstance(extends, dict)
                                             and extends.get("file") is not None):
                problems.append("%s extends a service in another file; the mounts it "
                                "inherits cannot be verified." % name)
            else:
                base_spec, base_problems = resolve(base, chain + (name,))
                merged = dict(base_spec)
                problems.extend(base_problems)
        for key, value in spec.items():
            if key == "extends":
                continue
            if key == "volumes":
                merged[key] = _merge_by_target(merged.get(key) or [], value or [])
            elif key == "volumes_from":
                merged[key] = list(merged.get(key) or []) + list(value or [])
            else:
                merged[key] = _merge_mapping(merged.get(key), value)
        resolved[name] = (merged, problems)
        return resolved[name]

    for name in services:
        if isinstance(services[name], dict):
            resolve(name, ())
    return resolved


def _merge_mapping(base, own):
    """The value of a key a service sets over the one it extends: two mappings
    are merged key by key, as compose merges them, so a base ``deploy`` or
    ``build`` setting the service does not override is kept; any other value
    replaces the base's."""
    if not isinstance(base, dict) or not isinstance(own, dict):
        return own
    merged = dict(base)
    for key, value in own.items():
        merged[key] = _merge_mapping(base.get(key), value)
    return merged


def _merge_by_target(base: list, own: list) -> list:
    """The ``volumes`` of a service that extends a base: its own entries, and
    every base entry whose target none of them replaces."""
    targets = {parsed.target for parsed in map(parse_volume, own) if parsed is not None}
    kept = [entry for entry in base
            if parse_volume(entry) is None or parse_volume(entry).target not in targets]
    return kept + list(own)


def _agent_mounts(compose: dict) -> Tuple[Dict[str, List[Volume]], List[str]]:
    """The volumes of every agent service, and the problems found resolving
    them (an ``extends`` or ``volumes_from`` whose mounts cannot be verified)."""
    effective = effective_services(compose)
    definitions = compose.get("volumes") or {}
    result: Dict[str, List[Volume]] = {}
    problems: List[str] = []
    for name, (spec, spec_problems) in effective.items():
        if not _is_agent_service(name, spec):
            continue
        problems.extend(spec_problems)
        result[name] = _service_volumes(effective, definitions, name, (), problems)
    return result, list(dict.fromkeys(problems))


def _service_volumes(effective, definitions, name, chain, problems) -> List[Volume]:
    """The volumes mounted into *name*'s container: its own, and through
    ``volumes_from`` the very volumes of the service it names (read-only when
    the entry says ``ro``). A ``container:`` entry or an unknown service names
    mounts this file does not describe, and is recorded in *problems*."""
    spec = effective[name][0]
    volumes: List[Volume] = []
    for entry in spec.get("volumes") or []:
        parsed = parse_volume(entry)
        if parsed is None:
            continue
        if not parsed.is_anonymous and not parsed.is_bind:
            parsed.resolve_named_store(definitions)
        volumes.append(parsed.owned_by(name))
    for entry in spec.get("volumes_from") or []:
        fields = resolve_env(str(entry)).split(":")
        if fields[0] == "container" or fields[0] not in effective:
            problems.append("%s takes volumes from %r, which is not a service this "
                            "file defines; its mounts cannot be verified." % (name, entry))
            continue
        if fields[0] in chain or fields[0] == name:
            continue
        read_only = len(fields) > 1 and "ro" in fields[1].split(",")
        for volume in _service_volumes(effective, definitions, fields[0],
                                       chain + (name,), problems):
            volumes.append(volume.mounted(read_only))
    return volumes


def _is_agent_service(name: str, spec: dict) -> bool:
    if name == "agent" or name.startswith("agent-"):
        return True
    build = spec.get("build")
    if isinstance(build, dict):
        dockerfile = str(build.get("dockerfile", ""))
        if dockerfile.endswith(AGENT_DOCKERFILE_SUFFIX):
            return True
    return False


def _fold(text: str) -> str:
    """*text* case-folded and NFC-normalized: a host filesystem may be case-
    and normalization-insensitive (the macOS default), so every spelling it
    equates is compared alike."""
    return unicodedata.normalize("NFC", text).casefold()


def _locate(source: str) -> Tuple[str, int, List[str]]:
    """Where a bind source points: ``(anchor, climb, parts)``.

    The anchor is the directory the source is relative to: ``/`` for an
    absolute path, ``.`` for the compose directory, the home directory a
    leading ``~`` or ``~user`` names, or the prefix up to the last component
    holding an unset variable's placeholder (whose value may be any path).
    Only ``/`` has a known position. ``climb`` counts the ``..`` components
    that rise above the anchor, and ``parts`` are the components below.
    """
    marks = list(_PLACEHOLDER.finditer(source))
    text = _fold(source)
    if marks:
        cut = source.find(os.sep, marks[-1].end())
        cut = len(source) if cut < 0 else cut
        anchor, rest = "var:" + re.sub(r"/+", "/", source[:cut]), _fold(source[cut:])
    elif text.startswith("~"):
        cut = text.find(os.sep)
        cut = len(text) if cut < 0 else cut
        anchor, rest = "home:" + text[:cut], text[cut:]
    elif text.startswith(os.sep):
        anchor, rest = os.sep, text
    else:
        anchor, rest = os.curdir, text
    if anchor == os.sep:
        parts = os.path.normpath(rest).split(os.sep)
    else:
        parts = os.path.normpath(rest.lstrip(os.sep) or os.curdir).split(os.sep)
    parts = [part for part in parts if part and part != os.curdir]
    climb = len(list(itertools.takewhile(lambda part: part == os.pardir, parts)))
    return anchor, climb, parts[climb:]


def paths_overlap(a: str, b: str) -> bool:
    """True when bind sources *a* and *b* may be the same or nested.

    Either being an ancestor of the other constitutes overlap: if agent A can
    write ``/data`` and agent B mounts ``/data/sub``, A can deposit a file for
    B to read. The filesystem root is an ancestor of every absolute path.

    Two sources relative to the same anchor (see :func:`_locate`) are compared
    by position under it: ``.`` contains ``./data``, ``..`` contains ``.``, and
    because the names of the anchor's own ancestors are unknown, ``../agent``
    may be the compose directory itself. Sources relative to different anchors
    (an absolute path and a relative one, two home directories, an unset
    variable and anything else) may be nested wherever the anchors lie, so
    they are taken to overlap. Components compare case-insensitively.
    """
    anchor_a, climb_a, parts_a = _locate(a)
    anchor_b, climb_b, parts_b = _locate(b)
    if anchor_a != anchor_b:
        return True
    depth = max(climb_a, climb_b)
    walk_a = [(None, level) for level in range(depth - climb_a)] + parts_a
    walk_b = [(None, level) for level in range(depth - climb_b)] + parts_b
    for step_a, step_b in zip(walk_a, walk_b):
        if step_a != step_b and isinstance(step_a, str) and isinstance(step_b, str):
            return False
    return True


def _names_may_match(a: str, b: str) -> bool:
    """True when two volume identities may name the same volume. An unset
    variable's placeholder may stand for any text, so after the parts both
    spell alike are set aside, a placeholder on one side matches anything and
    placeholders on both sides are taken to match."""
    tokens_a = _PLACEHOLDER.split(a), _PLACEHOLDER.findall(a)
    tokens_b = _PLACEHOLDER.split(b), _PLACEHOLDER.findall(b)
    if not tokens_a[1] and not tokens_b[1]:
        return a == b
    seq_a = _interleave(*tokens_a)
    seq_b = _interleave(*tokens_b)
    while seq_a and seq_b and seq_a[0] == seq_b[0]:
        seq_a, seq_b = seq_a[1:], seq_b[1:]
    while seq_a and seq_b and seq_a[-1] == seq_b[-1]:
        seq_a, seq_b = seq_a[:-1], seq_b[:-1]
    held_a = any(_PLACEHOLDER.fullmatch(token) for token in seq_a)
    held_b = any(_PLACEHOLDER.fullmatch(token) for token in seq_b)
    if held_a and held_b:
        return True
    if not held_a and not held_b:
        return "".join(seq_a) == "".join(seq_b)
    pattern, text = (seq_a, seq_b) if held_a else (seq_b, seq_a)
    regex = "".join(".*" if _PLACEHOLDER.fullmatch(token) else re.escape(token)
                    for token in pattern)
    return re.fullmatch(regex, "".join(text), re.DOTALL) is not None


def _interleave(literals: List[str], placeholders: List[str]) -> List[str]:
    """Rejoin ``re.split`` literals and the placeholders between them as one
    token list, dropping empty literals."""
    tokens: List[str] = []
    for index, literal in enumerate(literals):
        if literal:
            tokens.append(literal)
        if index < len(placeholders):
            tokens.append(placeholders[index])
    return tokens


def _sources_overlap(va: Volume, vb: Volume) -> bool:
    """True when two volumes may resolve to a shared backing store.

    Two binds share one when their paths may be nested. A bind and a volume
    share one when the bind may reach Docker's data root, where every volume
    lives. Two volumes share one when their identities may be equal.
    """
    if va.store is None or vb.store is None:
        return False
    if va.is_bind and vb.is_bind:
        return paths_overlap(va.store, vb.store)
    if va.is_bind or vb.is_bind:
        bind = va if va.is_bind else vb
        return paths_overlap(bind.store, DOCKER_DATA_ROOT)
    return _names_may_match(va.store, vb.store)


def find_server_in_container_services(compose: dict) -> List[str]:
    """Return a violation for every agent service that is not a build only.

    An agent service that declares any of ``SERVER_IN_A_CONTAINER_KEYS`` is
    a long-running agent, the layout that ran a Server in a container. Agents
    now run as one host Server per machine whose container Nodes launch one
    container per job, so the compose file may only build the worker image.
    An agent service must therefore also build that image from the agent
    Dockerfile: one that only names an ``image`` would leave a deploy using
    whatever worker image already exists while this check stays green.
    Keys are read from the service's effective spec, so one it inherits
    through ``extends`` counts as declared.
    """
    violations: List[str] = []
    effective = effective_services(compose)
    for name in sorted(effective):
        spec = effective[name][0]
        if not _is_agent_service(name, spec):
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
    agents, violations = _agent_mounts(compose)
    effective = effective_services(compose)

    # A service scaled past one container runs several agents on its mounts.
    for name, volumes in sorted(agents.items()):
        shared = [vol for vol in volumes
                  if not vol.read_only and vol.store != "anonymous:%s:%s" % (name, vol.target)]
        if shared and _may_run_replicas(effective[name][0]):
            violations.append(
                "%s may run more than one replica, and every replica mounts its "
                "writable %r -> %s; one agent could pass data to another."
                % (name, shared[0].source, shared[0].target)
            )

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
                if va.read_only:
                    continue
                for vb in agents[b_name]:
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


def _may_run_replicas(spec: dict) -> bool:
    """Whether a service may run more than one container: its ``scale`` or
    ``deploy.replicas`` is above one or is not a number this file fixes."""
    deploy = spec.get("deploy")
    counts = [spec.get("scale"), deploy.get("replicas") if isinstance(deploy, dict) else None]
    for count in counts:
        if count is None:
            continue
        try:
            if isinstance(count, bool) or int(resolve_env(str(count))) > 1:
                return True
        except ValueError:
            return True
    return False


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
