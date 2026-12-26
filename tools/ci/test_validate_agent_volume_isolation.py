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
"""Tests for validate_agent_volume_isolation.

Run with:  python -m pytest tools/ci/test_validate_agent_volume_isolation.py
"""

import os

import yaml

import validate_agent_volume_isolation as v

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
REAL_COMPOSE = os.path.join(REPO_ROOT, "flowtree", "runtime", "agent", "docker-compose.yml")


def _compose(yaml_text):
    return yaml.safe_load(yaml_text)


# --- The real compose file must always pass. ---

def test_real_agent_compose_is_clean():
    assert v.validate_file(REAL_COMPOSE) == []


# --- A per-agent isolated config (the sanctioned pattern) passes. ---

ISOLATED = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/host/ssh:/home/agent/.ssh:ro"
      - "/host/models:/models:ro"
      - "/host/transcripts/agent-1:/agent-transcripts:rw"
  agent-2:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/host/ssh:/home/agent/.ssh:ro"
      - "/host/models:/models:ro"
      - "/host/transcripts/agent-2:/agent-transcripts:rw"
"""


def test_per_agent_isolated_transcript_dirs_pass():
    assert v.find_violations(_compose(ISOLATED)) == []


# --- A single shared writable transcript dir is the exact mistake to catch. ---

SHARED_SINK = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/host/transcripts:/agent-transcripts:rw"
  agent-2:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/host/transcripts:/agent-transcripts:rw"
"""


def test_shared_writable_sink_is_flagged():
    violations = v.find_violations(_compose(SHARED_SINK))
    assert violations
    assert any("share a volume source" in m for m in violations)


# --- One agent writable, another mounts a nested path under it. ---

NESTED = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/data:/agent-transcripts:rw"
  agent-2:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/data/sub:/agent-transcripts:ro"
"""


def test_nested_paths_are_flagged():
    violations = v.find_violations(_compose(NESTED))
    assert any("share a volume source" in m for m in violations)


# --- Shared READ-ONLY mounts are safe and must NOT be flagged. ---

SHARED_RO = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/host/models:/models:ro"
      - "/host/transcripts/agent-1:/agent-transcripts:rw"
  agent-2:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/host/models:/models:ro"
      - "/host/transcripts/agent-2:/agent-transcripts:rw"
"""


def test_shared_readonly_mounts_are_allowed():
    assert v.find_violations(_compose(SHARED_RO)) == []


# --- A writable mount targeting something other than the sink is guard drift. ---

WRONG_TARGET = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/host/work/agent-1:/workspace/project:rw"
"""


def test_writable_non_sink_target_is_flagged():
    violations = v.find_violations(_compose(WRONG_TARGET))
    assert any("/workspace/project" in m for m in violations)
    assert any("refuse to start" in m for m in violations)


# --- An undefined shared variable (no default) must still be detected. ---

SHARED_UNDEFINED_VAR = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "${SHARED_DIR}:/agent-transcripts:rw"
  agent-2:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "${SHARED_DIR}:/agent-transcripts:rw"
"""


def test_shared_undefined_variable_is_flagged():
    # Both resolve to the same <<SHARED_DIR>> placeholder -> overlap.
    violations = v.find_violations(_compose(SHARED_UNDEFINED_VAR))
    assert any("share a volume source" in m for m in violations)


# --- Env interpolation with a default resolves to the default when unset. ---

def test_resolve_env_uses_default(monkeypatch):
    monkeypatch.delenv("FOO", raising=False)
    assert v.resolve_env("${FOO:-/x}/agent-1") == "/x/agent-1"


def test_resolve_env_distinct_suffixes_do_not_overlap(monkeypatch):
    monkeypatch.delenv("T", raising=False)
    a = v.resolve_env("${T:-/d}/agent-1")
    b = v.resolve_env("${T:-/d}/agent-2")
    assert not v.paths_overlap(a, b)


# --- Anonymous volumes are per-container and never shared. ---

ANON = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/cache"
  agent-2:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/cache"
"""


def test_anonymous_volumes_are_not_shared():
    # Anonymous volumes have no source; they cannot be a cross-agent channel.
    # However, they ARE writable mounts, and entrypoint.sh rejects any writable
    # mount whose target is not exactly /agent-transcripts. So guard-drift
    # now flags them.
    violations = v.find_violations(_compose(ANON))
    assert violations
    assert any("/agent-transcripts" in m for m in violations)


# --- The compose file may only build the worker image. ---

def _validate_text(tmp_path, yaml_text):
    path = tmp_path / "docker-compose.yml"
    path.write_text(yaml_text)
    return v.validate_file(str(path))


BUILD_ONLY = """
services:
  agent:
    build:
      context: ../../..
      dockerfile: flowtree/runtime/agent/Dockerfile
"""


def test_build_only_agent_service_passes(tmp_path):
    assert _validate_text(tmp_path, BUILD_ONLY) == []


SERVER_WITH_TRANSCRIPT_VOLUME = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    volumes:
      - "/host/transcripts/agent-1:/agent-transcripts:rw"
"""


def test_agent_service_with_a_transcript_volume_is_a_server_in_a_container(tmp_path):
    # The mount passes the cross-agent and guard-drift checks on its own;
    # only the retired-layout check rejects it.
    assert v.find_violations(_compose(SERVER_WITH_TRANSCRIPT_VOLUME)) == []
    violations = _validate_text(tmp_path, SERVER_WITH_TRANSCRIPT_VOLUME)
    assert any("a Server-in-a-container service" in m and "agent-1" in m
               and "volumes" in m for m in violations)


SERVER_WITH_RESTART = """
services:
  agent-1:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    restart: unless-stopped
"""


def test_agent_service_with_a_restart_policy_is_a_server_in_a_container(tmp_path):
    violations = _validate_text(tmp_path, SERVER_WITH_RESTART)
    assert any("a Server-in-a-container service" in m and "restart" in m
               for m in violations)


SERVER_WITH_COMMAND = """
services:
  worker:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    command: ["java", "io.flowtree.Server"]
"""


def test_agent_service_with_a_command_is_a_server_in_a_container(tmp_path):
    # Recognised as an agent by its Dockerfile, not by its name.
    violations = _validate_text(tmp_path, SERVER_WITH_COMMAND)
    assert any("a Server-in-a-container service" in m and "worker" in m
               and "command" in m for m in violations)


SERVER_WITH_ENTRYPOINT = """
services:
  agent:
    build: {dockerfile: flowtree/runtime/agent/Dockerfile}
    entrypoint: ["/entrypoint.sh", "server"]
"""


def test_agent_service_with_an_entrypoint_is_a_server_in_a_container(tmp_path):
    violations = _validate_text(tmp_path, SERVER_WITH_ENTRYPOINT)
    assert any("a Server-in-a-container service" in m and "entrypoint" in m
               for m in violations)


NO_AGENTS = """
services:
  controller:
    image: flowtree/controller
"""


def test_a_file_with_no_agent_services_is_an_error(tmp_path):
    violations = _validate_text(tmp_path, NO_AGENTS)
    assert any("no agent services found" in m for m in violations)


IMAGE_ONLY_AGENT = """
services:
  agent:
    image: flowtree/agent
"""


def test_agent_service_that_does_not_build_the_worker_image_is_flagged(tmp_path):
    violations = _validate_text(tmp_path, IMAGE_ONLY_AGENT)
    assert any("does not build the worker image" in m and "agent" in m
               for m in violations)


# --- Cross-agent sharing is found whichever agent holds the writable mount. ---

def _writer_reader(writer, reader):
    return {"services": {
        writer: {"volumes": ["/data:/agent-transcripts"]},
        reader: {"volumes": ["/data:/data:ro"]},
    }}


def test_writable_mount_on_later_sorted_agent_is_flagged():
    violations = v.find_violations(_writer_reader("agent-2", "agent-1"))
    assert len(violations) == 1
    assert "agent-2 (writable '/data'" in violations[0]


def test_writable_mount_on_earlier_sorted_agent_is_flagged():
    violations = v.find_violations(_writer_reader("agent-1", "agent-2"))
    assert len(violations) == 1
    assert "agent-1 (writable '/data'" in violations[0]


def test_two_writers_of_one_source_are_reported_once():
    compose = {"services": {
        "agent-1": {"volumes": ["/data:/agent-transcripts"]},
        "agent-2": {"volumes": ["/data:/agent-transcripts"]},
    }}
    assert len(v.find_violations(compose)) == 1


def test_root_overlaps_every_absolute_path():
    assert v.paths_overlap("/", "/data")
    assert v.paths_overlap("/data/sub", "/")
    assert v.paths_overlap("/data", "/data/sub")
    assert not v.paths_overlap("/data", "/database")
    assert v.paths_overlap("/data", "data")


def test_paths_overlap_current_dir_is_ancestor_of_relative():
    assert v.paths_overlap(".", "./data")
    assert v.paths_overlap("./", "./data/x")
    assert v.paths_overlap("data", ".")
    assert v.paths_overlap(".", "../elsewhere")
    assert v.paths_overlap(".", "/data")
    compose = {"services": {
        "agent-1": {"volumes": ["./:/agent-transcripts"]},
        "agent-2": {"volumes": ["./data:/data:ro"]},
    }}
    violations = v.find_violations(compose)
    assert len(violations) == 1
    assert "agent-1 (writable" in violations[0]


def test_paths_overlap_parent_dir_is_ancestor_of_compose_dir():
    assert v.paths_overlap("..", ".")
    assert v.paths_overlap(".", "..")
    assert v.paths_overlap("../", "data")
    assert v.paths_overlap("../..", "../sibling/x")
    assert v.paths_overlap("..", "../sibling")
    assert not v.paths_overlap("../a", "../b")
    assert v.paths_overlap("../elsewhere", "data")
    assert v.paths_overlap("..", "/data")
    compose = {"services": {
        "agent-1": {"volumes": ["..:/agent-transcripts"]},
        "agent-2": {"volumes": [".:/data:ro"]},
    }}
    violations = v.find_violations(compose)
    assert len(violations) == 1
    assert "agent-1 (writable" in violations[0]


# --- Every spelling of a host path is compared as the path it names. ---

def _shared(writer_source, reader_source):
    """A writable sink on agent-1 and a read-only mount on agent-2."""
    return {"services": {
        "agent-1": {"volumes": [writer_source]},
        "agent-2": {"volumes": [reader_source]},
    }}


def _bind(source, target, **extra):
    entry = {"type": "bind", "source": source, "target": target}
    entry.update(extra)
    return entry


def test_tilde_sources_are_bind_mounts_under_the_home_directory(monkeypatch):
    monkeypatch.setenv("HOME", "/home/runner")
    for writer, reader in (("~/data", "~/data/sub"), ("~", "~/x"),
                           ("~/data", "/home/runner/data"), ("/home/runner", "~/data")):
        violations = v.find_violations(_shared(writer + ":/agent-transcripts",
                                               reader + ":/data:ro"))
        assert len(violations) == 1, (writer, reader)
    assert v.find_violations(_shared("~/a:/agent-transcripts", "~/b:/data:ro")) == []


def test_unbraced_variables_are_resolved(monkeypatch):
    monkeypatch.setenv("SHARED_ROOT", "/srv")
    monkeypatch.delenv("UNSET_ROOT", raising=False)
    for writer, reader in (("$SHARED_ROOT/data", "$SHARED_ROOT/data/sub"),
                           ("$SHARED_ROOT/data", "/srv/data/x"),
                           ("$UNSET_ROOT/data", "${UNSET_ROOT}/data/sub")):
        violations = v.find_violations(_shared(writer + ":/agent-transcripts",
                                               reader + ":/data:ro"))
        assert len(violations) == 1, (writer, reader)


def test_required_and_escaped_variable_forms_are_resolved(monkeypatch):
    monkeypatch.delenv("REQUIRED_ROOT", raising=False)
    assert v.resolve_env("${REQUIRED_ROOT:?must be set}/d") == "<<REQUIRED_ROOT>>/d"
    assert v.resolve_env("${REQUIRED_ROOT?must be set}/d") == "<<REQUIRED_ROOT>>/d"
    assert v.resolve_env("$$HOME/d") == "$HOME/d"
    violations = v.find_violations(_shared("${REQUIRED_ROOT:?x}/d:/agent-transcripts",
                                           "${REQUIRED_ROOT?x}/d/s:/data:ro"))
    assert len(violations) == 1


def test_leading_double_slash_names_the_same_path():
    assert v.paths_overlap("//data", "/data")
    assert v.paths_overlap("//", "/data")
    assert v.paths_overlap("///data/sub", "/data")
    assert not v.paths_overlap("//data", "/database")


def test_long_syntax_bind_with_bare_relative_source_is_a_bind():
    compose = {"services": {
        "agent-1": {"volumes": [_bind("data", "/agent-transcripts")]},
        "agent-2": {"volumes": ["./data/x:/data:ro"]},
    }}
    assert len(v.find_violations(compose)) == 1
    reversed_compose = {"services": {
        "agent-1": {"volumes": ["./data:/agent-transcripts"]},
        "agent-2": {"volumes": [_bind("data/x", "/data", read_only=True)]},
    }}
    assert len(v.find_violations(reversed_compose)) == 1


def test_read_only_is_only_a_true_boolean():
    for value in ("false", "no", 0, "", None, "yes"):
        compose = _shared(_bind("/data", "/agent-transcripts", read_only=value),
                          "/data:/data:ro")
        assert len(v.find_violations(compose)) == 1, value
    for value in (True, "true", "True"):
        compose = _shared("/data:/agent-transcripts",
                          _bind("/data", "/data", read_only=value))
        violations = v.find_violations(compose)
        assert len(violations) == 1 and "agent-2 ('/data' -> /data)" in violations[0], value


def test_named_volume_backed_by_a_host_directory_is_that_directory():
    compose = {
        "services": {
            "agent-1": {"volumes": ["transcripts:/agent-transcripts"]},
            "agent-2": {"volumes": ["/srv/transcripts/sub:/data:ro"]},
        },
        "volumes": {"transcripts": {"driver": "local", "driver_opts": {
            "type": "none", "o": "bind", "device": "/srv/transcripts"}}},
    }
    assert len(v.find_violations(compose)) == 1


def test_named_volumes_sharing_one_name_are_one_volume():
    compose = {
        "services": {
            "agent-1": {"volumes": ["first:/agent-transcripts"]},
            "agent-2": {"volumes": ["second:/data:ro"]},
        },
        "volumes": {"first": {"name": "shared"}, "second": {"name": "shared"}},
    }
    assert len(v.find_violations(compose)) == 1
    external = {
        "services": {
            "agent-1": {"volumes": ["first:/agent-transcripts"]},
            "agent-2": {"volumes": ["first-alias:/data:ro"]},
        },
        "volumes": {"first": {"external": True}, "first-alias": {"name": "first"}},
    }
    assert len(v.find_violations(external)) == 1
    distinct = {
        "services": {
            "agent-1": {"volumes": ["first:/agent-transcripts"]},
            "agent-2": {"volumes": ["second:/data:ro"]},
        },
        "volumes": {"first": None, "second": None},
    }
    assert v.find_violations(distinct) == []


def test_default_value_forms_use_a_set_variable(monkeypatch):
    monkeypatch.setenv("SET_ROOT", "/srv")
    monkeypatch.setenv("EMPTY_ROOT", "")
    monkeypatch.delenv("UNSET_ROOT", raising=False)
    assert v.resolve_env("${SET_ROOT-/def}/d") == "/srv/d"
    assert v.resolve_env("${SET_ROOT:-/def}/d") == "/srv/d"
    assert v.resolve_env("${EMPTY_ROOT-/def}/d") == "/d"
    assert v.resolve_env("${EMPTY_ROOT:-/def}/d") == "/def/d"
    assert v.resolve_env("${UNSET_ROOT-/def}/d") == "/def/d"
    assert v.resolve_env("${UNSET_ROOT:-/def}/d") == "/def/d"
    violations = v.find_violations(_shared("${SET_ROOT-/def}/d:/agent-transcripts",
                                           "/srv/d/sub:/data:ro"))
    assert len(violations) == 1
    assert v.find_violations(_shared("${SET_ROOT-/def}/d:/agent-transcripts",
                                     "/def/d/sub:/data:ro")) == []


def test_alternate_value_forms_follow_whether_the_variable_is_set(monkeypatch):
    monkeypatch.setenv("SET_ROOT", "/srv")
    monkeypatch.setenv("EMPTY_ROOT", "")
    monkeypatch.delenv("UNSET_ROOT", raising=False)
    assert v.resolve_env("${SET_ROOT+/alt}/d") == "/alt/d"
    assert v.resolve_env("${SET_ROOT:+/alt}/d") == "/alt/d"
    assert v.resolve_env("${EMPTY_ROOT+/alt}/d") == "/alt/d"
    assert v.resolve_env("${EMPTY_ROOT:+/alt}/d") == "/d"
    assert v.resolve_env("${UNSET_ROOT+/alt}/d") == "/d"
    assert v.resolve_env("${UNSET_ROOT:+/alt}/d") == "/d"
    violations = v.find_violations(_shared("${SET_ROOT:+/alt}/d:/agent-transcripts",
                                           "/alt/d/sub:/data:ro"))
    assert len(violations) == 1
    assert v.find_violations(_shared("${UNSET_ROOT:+/alt}/d:/agent-transcripts",
                                     "/alt/d/sub:/data:ro")) == []


def test_legacy_external_name_is_the_volume_it_names():
    compose = {
        "services": {
            "agent-1": {"volumes": ["first:/agent-transcripts"]},
            "agent-2": {"volumes": ["second:/data:ro"]},
        },
        "volumes": {"first": {"external": {"name": "shared"}}, "second": {"name": "shared"}},
    }
    assert len(v.find_violations(compose)) == 1
    project_key = {
        "services": {
            "agent-1": {"volumes": ["shared:/agent-transcripts"]},
            "agent-2": {"volumes": ["second:/data:ro"]},
        },
        "volumes": {"shared": None, "second": {"name": "shared"}},
    }
    assert v.find_violations(project_key) == []


# --- A source whose position is unknown is compared as possibly nested. ---

def test_absolute_and_relative_sources_may_be_nested():
    for absolute, relative in (("/", "./data"), ("/", ".."), ("/srv", "."),
                               ("/data", "./data"), ("/srv/x", "../..")):
        assert v.paths_overlap(absolute, relative), (absolute, relative)
        assert v.paths_overlap(relative, absolute), (absolute, relative)
        violations = v.find_violations(_shared(relative + ":/agent-transcripts",
                                               absolute + ":/data:ro"))
        assert len(violations) == 1, (absolute, relative)


def test_parent_relative_source_may_name_the_compose_directory():
    assert v.paths_overlap("../agent", ".")
    assert v.paths_overlap("../agent", "data")
    assert v.paths_overlap("../../x/y", "z")
    assert not v.paths_overlap("../agent/a", "../agent/b")
    assert not v.paths_overlap("./a", "./b")


def test_home_directories_are_unknown_against_other_anchors(monkeypatch):
    monkeypatch.setenv("HOME", "/home/runner")
    for writer, reader in (("~", "/home"), ("~", "/srv/x"), ("~other/x", "~/x"),
                           ("~/x", "./x"), ("~/../x", "~/y")):
        violations = v.find_violations(_shared(writer + ":/agent-transcripts",
                                               reader + ":/data:ro"))
        assert len(violations) == 1, (writer, reader)
    assert v.find_violations(_shared("~/a:/agent-transcripts", "~/b:/data:ro")) == []


def test_unset_variable_anywhere_in_a_source_is_unknown(monkeypatch):
    monkeypatch.delenv("UNSET_ROOT", raising=False)
    monkeypatch.delenv("OTHER_ROOT", raising=False)
    for writer, reader in (("${UNSET_ROOT}", "/data"), ("/srv/${UNSET_ROOT}/x", "/srv/b"),
                           ("${UNSET_ROOT}/x", "${OTHER_ROOT}/y"),
                           ("${UNSET_ROOT}/..", "${UNSET_ROOT}/x"),
                           ("/srv/b", "/srv/$UNSET_ROOT")):
        violations = v.find_violations(_shared(writer + ":/agent-transcripts",
                                               reader + ":/data:ro"))
        assert len(violations) == 1, (writer, reader)
    assert v.find_violations(_shared("${UNSET_ROOT}/a:/agent-transcripts",
                                     "${UNSET_ROOT}/b:/data:ro")) == []


def test_named_volume_with_an_unset_variable_may_be_any_volume(monkeypatch):
    monkeypatch.delenv("UNSET_SUFFIX", raising=False)
    compose = {
        "services": {
            "agent-1": {"volumes": ["first:/agent-transcripts"]},
            "agent-2": {"volumes": ["second:/data:ro"]},
        },
        "volumes": {"first": {"name": "shared-${UNSET_SUFFIX}"}, "second": {"name": "shared-a"}},
    }
    assert len(v.find_violations(compose)) == 1


def test_bind_of_the_docker_data_root_reaches_every_named_volume():
    for bind in ("/", "/var/lib/docker", "/var/lib/docker/volumes/x"):
        compose = {"services": {
            "agent-1": {"volumes": [bind + ":/agent-transcripts"]},
            "agent-2": {"volumes": ["cache:/data:ro"]},
        }}
        assert len(v.find_violations(compose)) == 1, bind
        reversed_compose = {"services": {
            "agent-1": {"volumes": ["cache:/agent-transcripts"]},
            "agent-2": {"volumes": [bind + ":/data:ro"]},
        }}
        assert len(v.find_violations(reversed_compose)) == 1, bind


# --- Mounts a service takes from another service are its mounts too. ---

def test_volumes_from_another_agent_shares_its_mounts():
    for entry in ("agent-1", "agent-1:ro", "agent-1:rw"):
        compose = {"services": {
            "agent-1": {"volumes": ["/data/agent-1:/agent-transcripts"]},
            "agent-2": {"volumes_from": [entry]},
        }}
        assert any("share a volume source" in m for m in v.find_violations(compose)), entry
    anonymous = {"services": {
        "agent-1": {"volumes": ["/agent-transcripts"]},
        "agent-2": {"volumes_from": ["agent-1:ro"]},
    }}
    assert any("share a volume source" in m for m in v.find_violations(anonymous))


def test_volumes_from_an_unverifiable_source_is_flagged():
    for entry in ("container:other", "container:other:ro", "missing-service"):
        compose = {"services": {
            "agent-1": {"volumes": ["/data/agent-1:/agent-transcripts"]},
            "agent-2": {"volumes_from": [entry]},
        }}
        assert v.find_violations(compose), entry


def test_extends_inherits_the_base_service_mounts():
    compose = {"services": {
        "base": {"volumes": ["/data:/agent-transcripts"]},
        "agent-1": {"extends": {"service": "base"}},
        "agent-2": {"extends": "base"},
    }}
    assert any("share a volume source" in m for m in v.find_violations(compose))
    other_file = {"services": {
        "agent-1": {"extends": {"service": "agent", "file": "other.yml"}},
    }}
    assert v.find_violations(other_file)


def test_build_only_agent_may_not_take_mounts_from_elsewhere(tmp_path):
    for extra in ("    volumes_from: [helper]\n",
                  "    extends: {service: helper}\n"):
        text = BUILD_ONLY + extra + "  helper:\n    image: x\n    volumes: ['/data:/data']\n"
        assert _validate_text(tmp_path, text), extra


def test_replicas_of_one_agent_share_its_writable_mounts():
    for spec in ({"scale": 2}, {"deploy": {"replicas": 3}}, {"scale": "${N}"}):
        service = {"volumes": ["/data/agent-1:/agent-transcripts"]}
        service.update(spec)
        compose = {"services": {"agent-1": service}}
        assert any("replica" in m for m in v.find_violations(compose)), spec
    single = {"services": {"agent-1": {"volumes": ["/data/agent-1:/agent-transcripts"],
                                       "deploy": {"replicas": 1}}}}
    assert v.find_violations(single) == []


def test_extends_merges_mappings_rather_than_replacing_them():
    compose = {"services": {
        "base": {"volumes": ["/data/agent-1:/agent-transcripts"],
                 "deploy": {"replicas": 3}},
        "agent-1": {"extends": "base", "deploy": {"resources": {"limits": {"cpus": "1"}}}},
    }}
    spec = v.effective_services(compose)["agent-1"][0]
    assert spec["deploy"] == {"replicas": 3, "resources": {"limits": {"cpus": "1"}}}
    assert any("replica" in m for m in v.find_violations(compose))
    overridden = {"services": {
        "base": {"volumes": ["/data/agent-1:/agent-transcripts"],
                 "deploy": {"replicas": 3}},
        "agent-1": {"extends": "base", "deploy": {"replicas": 1}},
    }}
    assert v.effective_services(overridden)["agent-1"][0]["deploy"] == {"replicas": 1}
    assert not any("replica" in m for m in v.find_violations(overridden))
    replaced = {"services": {
        "base": {"command": ["a", "b"]},
        "agent-1": {"extends": "base", "command": ["c"]},
    }}
    assert v.effective_services(replaced)["agent-1"][0]["command"] == ["c"]


def test_case_and_normalization_variants_name_the_same_directory():
    for writer, reader in (("/Data", "/data/sub"), ("/srv/CAFÉ", "/srv/café"),
                           ("./Data", "./data")):
        violations = v.find_violations(_shared(writer + ":/agent-transcripts",
                                               reader + ":/data:ro"))
        assert len(violations) == 1, (writer, reader)


def test_project_scoped_volume_may_be_an_explicitly_named_one():
    compose = {
        "name": "flowtree",
        "services": {
            "agent-1": {"volumes": ["cache:/agent-transcripts"]},
            "agent-2": {"volumes": ["alias:/data:ro"]},
        },
        "volumes": {"cache": None, "alias": {"name": "flowtree_cache"}},
    }
    assert len(v.find_violations(compose)) == 1
