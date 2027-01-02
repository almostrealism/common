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
"""Tests for the native Linux host install path, ``flowtree/runtime/agent/linux``.

``install.sh`` is run for real, as an ordinary user, against a copy of the
scripts placed in a fixture tree that stands in for the repository: a fake
built runtime JAR and dependency under ``flowtree/runtime/target``, and fake
``systemctl``, ``ss``, ``mvn``, ``java``, ``docker`` and ``uname`` commands
ahead of the real ones on ``PATH``. The fake ``systemctl`` answers ``show``
from files the test writes, which is how a test decides whether the unit is
registered, where systemd loaded it from, whether it needs a daemon-reload,
and which pid it runs.

The central check mirrors the macOS installer's ``cmp -s`` guard: the unit
``install.sh`` renders must be byte-for-byte the unit systemd loaded, or the
install stops and prints the registration command. Around it are the
preconditions (env file, Maven 3.9 for the split local repository, a
reachable Docker daemon for a docker Node), the atomic JAR staging, the
restart-by-identity and the controller-connection verification.

``register-unit.sh`` runs only as root, so it is not executed here; instead
the template's directives are checked against the lists it accepts, so the
two cannot drift apart. ``smoke.sh`` is the operations end-to-end check and
is not run here beyond its argument handling.
"""

import os
import shutil
import signal
import subprocess
import tempfile
import time
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_AGENT_DIR = os.path.join(_REPO_ROOT, "flowtree", "runtime", "agent")
_LINUX_DIR = os.path.join(_AGENT_DIR, "linux")
_UNIT_NAME = "almostrealism-flowtree-agent.service"

# Every script the host Server deploy runs, relative to _AGENT_DIR: the
# installers, the worker image's entrypoint and the deploy's rebuild.sh.
_SCRIPTS = [
    "linux/install.sh",
    "linux/run.sh",
    "linux/register-unit.sh",
    "linux/smoke.sh",
    "host/install-lib.sh",
    "macos/install.sh",
    "entrypoint.sh",
    "../rebuild.sh",
    "host/account-worker.sh",
    "host/check-mcp.sh",
]

_FAKE_SYSTEMCTL = r"""#!/bin/bash
# Answers `systemctl show -p PROP ... [--value] UNIT` from ${FAKE_SYSTEMD_STATE}/PROP.
# The first MainPID read promotes MainPID.next, so a test can hand the
# installer an old process first and a replacement after it.
state="${FAKE_SYSTEMD_STATE:?}"
[ "$1" = show ] || exit 0
shift
props=()
value=false
while [ "$#" -gt 0 ]; do
    case "$1" in
        -p) props+=("$2"); shift ;;
        --value) value=true ;;
    esac
    shift
done
for p in "${props[@]}"; do
    v="$(cat "${state}/${p}" 2>/dev/null || true)"
    if [ "${p}" = MainPID ] && [ -f "${state}/MainPID.next" ]; then
        mv "${state}/MainPID.next" "${state}/MainPID"
    fi
    if [ "${value}" = true ]; then echo "${v}"; else echo "${p}=${v}"; fi
done
"""

_FAKE_SS = r"""#!/bin/bash
# Reports one established connection owned by the unit's current pid when
# ${FAKE_SYSTEMD_STATE}/connected exists.
state="${FAKE_SYSTEMD_STATE:?}"
if [ -f "${state}/connected" ]; then
    echo "0 0 10.0.0.1:50000 10.0.0.2:7766 users:((\"java\",pid=$(cat "${state}/MainPID"),fd=12))"
fi
"""

_FAKE_UNAME = r"""#!/bin/bash
if [ "$1" = -s ]; then echo Linux; else /usr/bin/uname "$@"; fi
"""

_FAKE_MVN = r"""#!/bin/bash
echo "Apache Maven ${FAKE_MVN_VERSION:-3.9.10} (fake)"
"""


def _fake_mvn(version):
    """A stand-in ``mvn`` that reports a fixed version.

    Unlike ``_FAKE_MVN`` (whose version follows ``FAKE_MVN_VERSION`` at run
    time), this bakes the version in, so a single install can see two mvn
    binaries that report different versions in different PATH directories —
    which is how the precedence tests decide which one the installer picks.
    """
    return "#!/bin/bash\necho \"Apache Maven %s (fake)\"\n" % version

_FAKE_DOCKER = r"""#!/bin/bash
[ -n "${FAKE_DOCKER_LOG:-}" ] && echo "$*" >> "${FAKE_DOCKER_LOG}"
for arg in "$@"; do
    [ "$arg" = info ] && exit "${FAKE_DOCKER_INFO_RC:-0}"
    [ "$arg" = build ] && exit "${FAKE_DOCKER_BUILD_RC:-0}"
done
exit 0
"""

_FAKE_SUDO = r"""#!/bin/bash
# Records its arguments to ${FAKE_SUDO_LOG} and exits ${FAKE_SUDO_EXIT:-0},
# or ${FAKE_SUDO_MCP_EXIT:-0} for an account worker's `mcp` mode, which
# drains its stdin first when FAKE_SUDO_MCP_READS_STDIN is set (as a prompting pip would).
echo "$*" >> "${FAKE_SUDO_LOG:?}"
case " $* " in
    *" mcp "*)
        [ -n "${FAKE_SUDO_MCP_READS_STDIN:-}" ] && cat > /dev/null
        exit "${FAKE_SUDO_MCP_EXIT:-0}" ;;
esac
exit "${FAKE_SUDO_EXIT:-0}"
"""


_FAKE_HOST_ENVIRONMENT = r"""#!/usr/bin/env python3
# Stands in for tools/mcp/host_environment.py: records its mode and exits
# ${FAKE_MCP_<MODE>_EXIT:-0}.
import os, sys
with open(os.environ["FAKE_MCP_LOG"], "a") as log:
    log.write(" ".join(sys.argv[1:]) + "\n")
sys.exit(int(os.environ.get("FAKE_MCP_%s_EXIT" % sys.argv[1].upper(), "0")))
"""


def _write(path, text, executable=False):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w") as f:
        f.write(text)
    if executable:
        os.chmod(path, 0o755)


def _read(path):
    with open(path) as f:
        return f.read()


def _detached_sleep():
    """Starts a `sleep` that is not this process's child and returns its pid.

    The installer signals the agent's process and waits for it to vanish; a
    direct child of the test would linger as a zombie until reaped, and so
    look alive to `ps` for the whole wait.
    """
    out = subprocess.run(["bash", "-c", "sleep 120 >/dev/null 2>&1 & echo $!"],
                         capture_output=True, text=True, timeout=10, check=True)
    return int(out.stdout.strip())


def _pid_alive(pid):
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


class _InstallFixture(unittest.TestCase):
    """A repository stand-in, an install directory and a fake systemd."""

    def setUp(self):
        # install.sh refuses root, so what it does after that refusal can
        # only be observed as an ordinary user.
        if os.geteuid() == 0:
            self.skipTest("install.sh refuses to run as root")
        self.tmp = tempfile.mkdtemp(prefix="linux_host_install_")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.pids = []
        self.addCleanup(self._kill_pids)

        repo = os.path.join(self.tmp, "repo")
        agent = os.path.join(repo, "flowtree", "runtime", "agent")
        for name in ("install.sh", "run.sh", "flowtree-agent.service"):
            dest = os.path.join(agent, "linux", name)
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            shutil.copy2(os.path.join(_LINUX_DIR, name), dest)
        os.makedirs(os.path.join(agent, "host"), exist_ok=True)
        for name in ("install-lib.sh", "account-worker.sh", "check-mcp.sh"):
            shutil.copy2(os.path.join(_AGENT_DIR, "host", name),
                         os.path.join(agent, "host", name))
        self.check_mcp_sh = os.path.join(agent, "host", "check-mcp.sh")
        module = os.path.join(repo, "flowtree", "runtime")
        _write(os.path.join(module, "conf", "agent.properties"), "server.port=-1\n")
        _write(os.path.join(module, "target", "ar-flowtree-runtime-1.0.jar"), "jar")
        _write(os.path.join(module, "target", "ar-flowtree-runtime-1.0-sources.jar"), "src")
        _write(os.path.join(module, "target", "dependency", "dep-1.0.jar"), "dep")
        self.install_sh = os.path.join(agent, "linux", "install.sh")
        # The MCP sources install.sh stages, with a stand-in host_environment.py.
        _write(os.path.join(repo, ".mcp.json"), '{"mcpServers": {}}\n')
        _write(os.path.join(repo, ".claude", "settings.json"), "{}\n")
        _write(os.path.join(repo, "docs", "mcp", "server.py"), "")
        _write(os.path.join(repo, ".claude", "hooks", "lib", "private_url_check.py"), "")
        _write(os.path.join(repo, ".claude", "hooks", "exfil-allowlist.txt"), "")
        _write(os.path.join(repo, "scripts", "check-temporary-identifiers.py"), "")
        _write(os.path.join(repo, "tools", "mcp", "requirements.txt"), "mcp\n")
        _write(os.path.join(repo, "tools", "mcp", "host_environment.py"), _FAKE_HOST_ENVIRONMENT, True)
        self.mcp_log = os.path.join(self.tmp, "mcp.log")

        self.home = os.path.join(self.tmp, "home")
        self.agent_home = os.path.join(self.home, "flowtree-agent")
        os.makedirs(self.agent_home)
        self.env_file = os.path.join(self.agent_home, "agent.env")
        _write(self.env_file, "FLOWTREE_ROOT_HOST=controller\nFLOWTREE_ROOT_PORT=7766\n"
                              "CLAUDE_CODE_OAUTH_TOKEN=token\n")
        os.chmod(self.env_file, 0o600)
        self.rendered_unit = os.path.join(self.agent_home, "conf", _UNIT_NAME)

        self.state = os.path.join(self.tmp, "systemd")
        os.makedirs(self.state)
        self.registered_unit = os.path.join(self.tmp, "etc", "systemd", "system", _UNIT_NAME)
        self.set_state(LoadState="not-found")

        self.bin = os.path.join(self.tmp, "bin")
        _write(os.path.join(self.bin, "systemctl"), _FAKE_SYSTEMCTL, True)
        _write(os.path.join(self.bin, "ss"), _FAKE_SS, True)
        _write(os.path.join(self.bin, "uname"), _FAKE_UNAME, True)
        _write(os.path.join(self.bin, "mvn"), _FAKE_MVN, True)
        _write(os.path.join(self.bin, "docker"), _FAKE_DOCKER, True)
        _write(os.path.join(self.bin, "java"), "#!/bin/bash\nexit 0\n", True)
        _write(os.path.join(self.bin, "sudo"), _FAKE_SUDO, True)
        self.sudo_log = os.path.join(self.tmp, "sudo.log")

    def _kill_pids(self):
        for pid in self.pids:
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass

    def set_state(self, **props):
        for key, value in props.items():
            _write(os.path.join(self.state, key), "%s\n" % value)

    def register(self, content=None):
        """Places a unit where the fake systemd says it loaded one from."""
        _write(self.registered_unit, content if content is not None else _read(self.rendered_unit))
        self.set_state(LoadState="loaded", FragmentPath=self.registered_unit,
                       NeedDaemonReload="no", UnitFileState="enabled", MainPID="0")

    def spawn(self):
        pid = _detached_sleep()
        self.pids.append(pid)
        return pid

    def run_install(self, *args, timeout_seconds="20", build=False, umask=None, **env_overrides):
        env = {
            "PATH": self.bin + os.pathsep + "/usr/bin:/bin:/usr/sbin:/sbin",
            "HOME": self.home,
            "FAKE_SYSTEMD_STATE": self.state,
            "FAKE_SUDO_LOG": self.sudo_log,
            "FAKE_MCP_LOG": self.mcp_log,
            "FLOWTREE_AGENT_HOME": self.agent_home,
            "CONNECT_TIMEOUT_SECONDS": timeout_seconds,
        }
        env.update(env_overrides)
        flags = [] if build else ["--no-build"]
        return subprocess.run(["bash", self.install_sh, *flags, *args],
                              capture_output=True, text=True, env=env, timeout=90,
                              preexec_fn=None if umask is None else (lambda: os.umask(umask)))

    def render(self):
        """Runs an install against an unregistered unit, leaving it rendered."""
        result = self.run_install()
        self.assertEqual(1, result.returncode, result.stderr)
        return result


class RenderedUnitTests(_InstallFixture):

    def test_unregistered_unit_stages_files_and_prints_registration(self):
        result = self.render()
        self.assertIn("is not registered with systemd", result.stderr)
        self.assertIn("register-unit.sh almostrealism-flowtree-agent", result.stderr)
        unit = _read(self.rendered_unit)
        self.assertNotIn("@", unit.split("[Unit]", 1)[1])
        self.assertIn("User=%s\n" % subprocess.run(["id", "-un"], capture_output=True,
                                                    text=True).stdout.strip(), unit)
        self.assertIn("ExecStart=/bin/bash %s/bin/run.sh\n" % self.agent_home, unit)
        self.assertIn("Environment=FLOWTREE_AGENT_ENV=%s\n" % self.env_file, unit)
        self.assertIn("WorkingDirectory=%s\n" % self.agent_home, unit)

    def test_a_loose_umask_leaves_nothing_registration_would_refuse(self):
        """register-unit.sh refuses a unit another account could change, so a caller's umask
        (002 under sudo on Ubuntu) must not reach what the install creates, and a directory an
        earlier run left group-writable is repaired."""
        conf = os.path.join(self.agent_home, "conf")
        os.makedirs(conf)
        os.chmod(conf, 0o775)
        _write(self.rendered_unit, "stale\n")
        os.chmod(self.rendered_unit, 0o664)
        os.chmod(self.agent_home, 0o775)
        result = self.run_install(umask=0o002)
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("is not registered with systemd", result.stderr)
        for path in (self.agent_home, conf, os.path.join(self.agent_home, "bin"),
                     os.path.join(self.agent_home, "logs"), os.path.join(self.agent_home, "lib")):
            self.assertEqual(0, os.stat(path).st_mode & 0o022, path)
        self.assertEqual(0o644, os.stat(self.rendered_unit).st_mode & 0o777)

    def test_jars_are_swapped_in_with_provenance(self):
        self.render()
        lib = sorted(os.listdir(os.path.join(self.agent_home, "lib")))
        self.assertEqual(["BUILD_PROVENANCE", "ar-flowtree-runtime-1.0.jar", "dep-1.0.jar"], lib)
        self.assertIn("built=false", _read(os.path.join(self.agent_home, "lib", "BUILD_PROVENANCE")))
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib.staging")))
        self.render()
        self.assertTrue(os.path.isdir(os.path.join(self.agent_home, "lib.previous")))
        self.assertTrue(os.access(os.path.join(self.agent_home, "bin", "run.sh"), os.X_OK))

    def test_registered_unit_that_differs_is_refused(self):
        self.render()
        self.register(_read(self.rendered_unit).replace("RestartSec=30", "RestartSec=5"))
        result = self.run_install()
        self.assertEqual(1, result.returncode)
        self.assertIn("differs from %s" % self.rendered_unit, result.stderr)
        self.assertIn("register-unit.sh", result.stderr)

    def test_unit_that_needs_daemon_reload_is_refused(self):
        self.render()
        self.register()
        self.set_state(NeedDaemonReload="yes")
        result = self.run_install()
        self.assertEqual(1, result.returncode)
        self.assertIn("changed on disk since systemd loaded it", result.stderr)

    def test_unit_not_enabled_at_boot_is_refused(self):
        self.render()
        self.register()
        self.set_state(UnitFileState="disabled")
        result = self.run_install()
        self.assertEqual(1, result.returncode)
        self.assertIn("not enabled", result.stderr)

    def test_matching_unit_with_connected_agent_succeeds(self):
        self.render()
        self.register()
        _write(os.path.join(self.state, "MainPID.next"), "%d\n" % self.spawn())
        _write(os.path.join(self.state, "connected"), "")
        result = self.run_install()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("registered but has no process", result.stdout)
        self.assertIn("connected to the controller", result.stdout)

    def test_running_agent_is_restarted_and_replacement_verified(self):
        self.render()
        self.register()
        old_pid = self.spawn()
        self.set_state(MainPID=old_pid)
        _write(os.path.join(self.state, "MainPID.next"), "%d\n" % self.spawn())
        _write(os.path.join(self.state, "connected"), "")
        result = self.run_install()
        self.assertEqual(0, result.returncode, result.stdout + result.stderr)
        self.assertIn("Restarting the agent", result.stdout)
        self.assertFalse(_pid_alive(old_pid), "the old agent process was not stopped")

    def test_agent_that_never_connects_fails(self):
        self.render()
        self.register()
        _write(os.path.join(self.state, "MainPID.next"), "%d\n" % self.spawn())
        result = self.run_install(timeout_seconds="1")
        self.assertEqual(1, result.returncode)
        self.assertIn("did not connect to controller:7766", result.stderr)


class McpProvisioningTests(_InstallFixture):
    """install.sh provisions the MCP servers' venv for every account and stops,
    before the swap, when a server does not start; check-mcp.sh only checks."""

    def mcp_calls(self):
        return _read(self.mcp_log).splitlines() if os.path.exists(self.mcp_log) else []

    def sudo_calls(self):
        return _read(self.sudo_log).splitlines() if os.path.exists(self.sudo_log) else []

    def run_check(self, summary=None, **env_overrides):
        env = {"PATH": self.bin + os.pathsep + "/usr/bin:/bin", "HOME": self.home,
               "FAKE_SUDO_LOG": self.sudo_log, "FAKE_MCP_LOG": self.mcp_log,
               "FLOWTREE_AGENT_HOME": self.agent_home}
        if summary:
            env["GITHUB_STEP_SUMMARY"] = summary
        env.update(env_overrides)
        return subprocess.run(["bash", self.check_mcp_sh], capture_output=True, text=True,
                              env=env, timeout=60)

    def test_install_stages_the_sources_then_installs_and_checks(self):
        self.render()
        source = os.path.join(self.agent_home, "mcp")
        self.assertEqual(["install --source %s" % source, "check --source %s" % source], self.mcp_calls())
        for staged in (".mcp.json", ".claude/settings.json", "tools/mcp/requirements.txt", "docs/mcp/server.py"):
            self.assertTrue(os.path.isfile(os.path.join(source, staged)), staged)
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "mcp.staging")))

    def test_install_stages_the_files_ar_commit_imports(self):
        self.render()
        source = os.path.join(self.agent_home, "mcp")
        for staged in (".claude/hooks/lib/private_url_check.py", ".claude/hooks/exfil-allowlist.txt",
                       "scripts/check-temporary-identifiers.py"):
            self.assertTrue(os.path.isfile(os.path.join(source, staged)), staged)

    def test_a_server_that_does_not_start_stops_the_install_before_the_swap(self):
        result = self.run_install(FAKE_MCP_CHECK_EXIT="1")
        self.assertEqual(1, result.returncode)
        self.assertIn("the MCP servers do not start for", result.stderr)
        self.assertNotIn("is not registered", result.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib")))

    def test_a_failed_requirements_install_is_not_followed_by_a_check(self):
        result = self.run_install(FAKE_MCP_INSTALL_EXIT="1")
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, len(self.mcp_calls()))
        self.assertTrue(self.mcp_calls()[0].startswith("install "))

    def test_each_account_node_is_provisioned_through_the_account_worker(self):
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=account\nnodes.1.account=agent1\n")
        self.render()
        script = os.path.join(self.agent_home, "bin", "account-worker.sh")
        self.assertIn("-n -H -u agent1 -- %s mcp install-and-check" % script, self.sudo_calls())

    def test_an_account_whose_servers_do_not_start_stops_the_install(self):
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=account\nnodes.0.account=agent1\n")
        result = self.run_install(FAKE_SUDO_MCP_EXIT="1")
        self.assertEqual(1, result.returncode)
        self.assertIn("for account(s) agent1", result.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib")))

    def test_check_only_checks_every_account(self):
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=account\nnodes.0.account=agent1\n")
        summary = os.path.join(self.tmp, "summary.md")
        result = self.run_check(summary)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["check --source %s --summary %s" % (os.path.join(self.agent_home, "mcp"), summary)],
                         self.mcp_calls())
        script = os.path.join(self.agent_home, "bin", "account-worker.sh")
        self.assertEqual(["-n -H -u agent1 -- %s mcp check" % script], self.sudo_calls())
        self.assertIn("MCP servers for account agent1", _read(summary))

    def test_an_account_reading_stdin_does_not_hide_the_next_account(self):
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=account\nnodes.0.account=agent1\n"
               "nodes.1.kind=account\nnodes.1.account=agent2\n")
        result = self.run_check(FAKE_SUDO_MCP_READS_STDIN="1")
        self.assertEqual(0, result.returncode, result.stderr)
        script = os.path.join(self.agent_home, "bin", "account-worker.sh")
        self.assertEqual(["-n -H -u agent1 -- %s mcp check" % script,
                          "-n -H -u agent2 -- %s mcp check" % script], self.sudo_calls())

    def test_check_fails_naming_the_host_when_a_server_does_not_start(self):
        result = self.run_check(FAKE_MCP_CHECK_EXIT="1")
        self.assertEqual(1, result.returncode)
        self.assertIn("on host ", result.stderr)
        self.assertIn("not every MCP server starts", result.stderr)

    def test_check_of_a_host_with_no_install_directory_fails(self):
        result = self.run_check(FLOWTREE_AGENT_HOME=os.path.join(self.tmp, "missing"))
        self.assertEqual(1, result.returncode)
        self.assertIn("no host Server is installed", result.stderr)

    def test_each_installer_provisions_after_the_account_check_and_before_the_swap(self):
        for installer in ("macos/install.sh", "linux/install.sh"):
            text = _read(os.path.join(_AGENT_DIR, installer))
            accounts = text.find('\nrequire_account_access "${AGENT_HOME}/lib.staging"\n')
            provision = text.find("\nprovision_mcp_environments\n")
            swap = text.find("\nstage_runtime\n")
            self.assertGreater(provision, accounts, installer)
            self.assertGreater(swap, provision, installer)


class PreconditionTests(_InstallFixture):

    def test_missing_env_file_fails_before_staging(self):
        os.remove(self.env_file)
        result = self.run_install()
        self.assertEqual(1, result.returncode)
        self.assertIn("agent env file not found", result.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib")))

    def test_maven_without_split_repository_support_is_refused(self):
        result = self.run_install(FAKE_MVN_VERSION="3.8.6")
        self.assertEqual(1, result.returncode)
        self.assertIn("older than 3.9", result.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib")))

    def test_maven_with_split_repository_support_is_accepted(self):
        result = self.run_install(FAKE_MVN_VERSION="4.0.0")
        self.assertNotIn("older than 3.9", result.stderr)
        self.assertIn("is not registered", result.stderr)

    def test_maven_reached_only_through_agent_path_is_found(self):
        # The mvn on the ordinary PATH (and so any system mvn behind it) is too
        # old; the only new-enough mvn lives in a directory nothing but
        # FLOWTREE_AGENT_PATH names. Reaching the registration step therefore
        # proves the installer used the agent-path mvn — had it ignored the
        # setting, it would have fallen through to the 3.8.6 and refused it.
        _write(os.path.join(self.bin, "mvn"), _fake_mvn("3.8.6"), True)
        tools = os.path.join(self.tmp, "opt", "maven", "bin")
        _write(os.path.join(tools, "mvn"), _fake_mvn("3.9.10"), True)
        with open(self.env_file, "a") as f:
            f.write("FLOWTREE_AGENT_PATH=%s\n" % tools)
        result = self.run_install()
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertNotIn("older than 3.9", result.stderr)
        self.assertNotIn("mvn is not on PATH", result.stderr)
        self.assertIn("is not registered", result.stderr)

    def test_agent_path_replaces_the_default_tool_path(self):
        # A too-old mvn sits in the default tool path (~/.local/bin), a
        # new-enough one in the fixture bin behind it. Without the setting the
        # default path wins and the install refuses the 3.8.6; pointing
        # FLOWTREE_AGENT_PATH elsewhere must DROP the default path entirely
        # (replace, not augment), so the fixture bin's 3.9.10 is reached. A
        # system mvn cannot decide either case: the fixture bin's mvn precedes
        # it on PATH in both runs.
        default_tools = os.path.join(self.home, ".local", "bin")
        _write(os.path.join(default_tools, "mvn"), _fake_mvn("3.8.6"), True)
        _write(os.path.join(self.bin, "mvn"), _fake_mvn("3.9.10"), True)

        refused = self.run_install()
        self.assertEqual(1, refused.returncode, refused.stderr)
        self.assertIn("older than 3.9", refused.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib")))

        elsewhere = os.path.join(self.tmp, "agent-path")
        os.makedirs(elsewhere)
        with open(self.env_file, "a") as f:
            f.write("FLOWTREE_AGENT_PATH=%s\n" % elsewhere)
        result = self.run_install()
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertNotIn("older than 3.9", result.stderr)
        self.assertIn("is not registered", result.stderr)

    def test_installer_and_launcher_share_the_default_tool_path(self):
        def default_tool_path(name):
            for line in _read(os.path.join(_LINUX_DIR, name)).splitlines():
                if line.startswith("DEFAULT_TOOL_PATH="):
                    return line
            raise AssertionError("DEFAULT_TOOL_PATH not found in %s" % name)
        self.assertEqual(default_tool_path("run.sh"), default_tool_path("install.sh"))

    def test_docker_node_requires_a_reachable_daemon(self):
        self.use_fake_tools_only()
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=docker\n")
        result = self.run_install(FAKE_DOCKER_INFO_RC="1")
        self.assertEqual(1, result.returncode)
        self.assertIn("'docker info' fails", result.stderr)

    def test_docker_node_detection_is_case_insensitive(self):
        self.use_fake_tools_only()
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=Docker\n")
        result = self.run_install(FAKE_DOCKER_INFO_RC="1")
        self.assertEqual(1, result.returncode)
        self.assertIn("'docker info' fails", result.stderr)

    def test_docker_node_detection_accepts_every_properties_separator(self):
        self.use_fake_tools_only()
        # java.util.Properties ends a key at `=`, `:` or whitespace, so each of
        # these lines configures a Docker Node for the runtime.
        for line in ("nodes.1.kind:docker", "nodes.1.kind docker", "nodes.1.kind = docker",
                     "nodes.1.kind\t:\tDocker", "  nodes.1.kind=docker  "):
            with self.subTest(line=line):
                _write(os.path.join(self.agent_home, "nodes.properties"),
                       "nodes.0.kind=native\n%s\n" % line)
                result = self.run_install(FAKE_DOCKER_INFO_RC="1")
                self.assertEqual(1, result.returncode)
                self.assertIn("'docker info' fails", result.stderr)

    def test_non_docker_kinds_do_not_require_a_daemon(self):
        self.use_fake_tools_only()
        # Neither a different value nor a different key is a Docker Node, so
        # an unreachable daemon must not stop the install.
        for line in ("nodes.1.kind=dockerish", "nodes.1.kinds=docker",
                     "nodes.1.labels.kind=docker", "# nodes.1.kind=docker"):
            with self.subTest(line=line):
                _write(os.path.join(self.agent_home, "nodes.properties"),
                       "nodes.0.kind=native\n%s\n" % line)
                result = self.run_install(FAKE_DOCKER_INFO_RC="1")
                self.assertEqual(1, result.returncode)
                self.assertNotIn("configures a docker Node", result.stderr)
                self.assertIn("is not registered", result.stderr)

    def use_fake_tools_only(self):
        """Puts the fake bin first on the tool path install.sh prepends, so a real
        docker in /usr/local/bin cannot answer for the fake."""
        with open(self.env_file, "a") as f:
            f.write("FLOWTREE_AGENT_PATH=%s\n" % self.bin)

    def test_colima_node_checks_its_own_context(self):
        self.use_fake_tools_only()
        # A Colima Node with no context drives Colima's own `colima` context,
        # exactly as ColimaNode resolves it, never the ambient one.
        log = os.path.join(self.tmp, "docker.log")
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=colima\nnodes.1.image=flowtree/agent:latest\n"
               "nodes.2.kind=colima\nnodes.2.context=colima-agents\n"
               "nodes.2.image=flowtree/agent:latest\n")
        result = self.run_install(FAKE_DOCKER_LOG=log)
        self.assertIn("is not registered", result.stderr)
        calls = _read(log).splitlines()
        self.assertIn("--context colima info", calls)
        self.assertIn("--context colima-agents info", calls)
        self.assertNotIn("info", calls)

    def test_unreachable_colima_context_is_refused(self):
        self.use_fake_tools_only()
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=colima\nnodes.1.image=flowtree/agent:latest\n")
        result = self.run_install(FAKE_DOCKER_INFO_RC="1")
        self.assertEqual(1, result.returncode)
        self.assertIn("'docker info' fails", result.stderr)
        self.assertIn("'colima'", result.stderr)

    def test_container_node_without_an_image_is_refused(self):
        self.use_fake_tools_only()
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=docker\n")
        result = self.run_install()
        self.assertEqual(1, result.returncode)
        self.assertIn("without nodes.1.image", result.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib")))

    def test_no_build_leaves_the_worker_images_alone(self):
        self.use_fake_tools_only()
        log = os.path.join(self.tmp, "docker.log")
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=docker\nnodes.1.image=flowtree/agent:latest\n")
        result = self.run_install(FAKE_DOCKER_LOG=log)
        self.assertIn("is not registered", result.stderr)
        self.assertFalse(any(" build " in " %s " % call for call in _read(log).splitlines()))

    def test_failed_worker_image_build_leaves_the_installed_runtime_alone(self):
        self.use_fake_tools_only()
        self.render()
        lib = os.path.join(self.agent_home, "lib")
        provenance = _read(os.path.join(lib, "BUILD_PROVENANCE"))
        properties = os.path.join(self.agent_home, "conf", "agent.properties")
        installed_properties = _read(properties)
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=docker\nnodes.1.image=flowtree/agent:latest\n")
        log = os.path.join(self.tmp, "docker.log")
        result = self.run_install(build=True, FAKE_DOCKER_LOG=log, FAKE_DOCKER_BUILD_RC="1")
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("Building the agent worker image flowtree/agent:latest", result.stdout)
        self.assertTrue(any(call.startswith("build ") for call in _read(log).splitlines()))
        self.assertEqual(provenance, _read(os.path.join(lib, "BUILD_PROVENANCE")))
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib.previous")))
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib.staging")))
        self.assertEqual(installed_properties, _read(properties))
        self.assertNotIn("is not registered", result.stderr)

    def test_successful_worker_image_build_proceeds_to_the_swap(self):
        self.use_fake_tools_only()
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.1.kind=docker\nnodes.1.image=flowtree/agent:latest\n")
        result = self.run_install(build=True)
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("is not registered", result.stderr)
        self.assertIn("built=true", _read(os.path.join(self.agent_home, "lib", "BUILD_PROVENANCE")))
        self.assertIn("nodes.1.kind=docker",
                      _read(os.path.join(self.agent_home, "conf", "agent.properties")))

    def test_env_file_readable_by_other_accounts_is_refused(self):
        for mode in (0o644, 0o640, 0o604, 0o620, 0o602):
            with self.subTest(mode=oct(mode)):
                os.chmod(self.env_file, mode)
                result = self.run_install()
                self.assertEqual(1, result.returncode)
                self.assertIn("readable or writable by other accounts", result.stderr)
                self.assertIn("chmod 600 %s" % self.env_file, result.stderr)
                self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib")))

    def test_writable_env_file_is_refused_before_its_contents_are_sourced(self):
        # The env file is sourced as shell to read its keys, so the permission
        # check must run first: a group/world-writable file an attacker owns
        # must be rejected before any command it holds can run as the installer.
        sentinel = os.path.join(self.tmp, "sourced-marker")
        with open(self.env_file, "a") as f:
            f.write("touch %s\n" % sentinel)
        os.chmod(self.env_file, 0o666)
        result = self.run_install()
        self.assertEqual(1, result.returncode)
        self.assertIn("readable or writable by other accounts", result.stderr)
        self.assertFalse(os.path.exists(sentinel),
                         "env file was sourced before its permissions were checked")

    def test_owner_only_env_file_reached_through_a_symlink_is_accepted(self):
        # The mode that matters is the file's, not the link's (always 0777).
        target = os.path.join(self.tmp, "secrets", "agent.env")
        os.makedirs(os.path.dirname(target))
        shutil.move(self.env_file, target)
        os.chmod(target, 0o400)
        os.symlink(target, self.env_file)
        result = self.run_install()
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertNotIn("readable or writable by other accounts", result.stderr)
        self.assertIn("is not registered", result.stderr)

    def test_missing_ps_is_refused_before_staging(self):
        # Without ps the agent cannot be identified by start time, so every
        # process would look as if it had exited. Mask ps from a PATH that
        # otherwise holds every system command.
        masked = os.path.join(self.tmp, "system-without-ps")
        os.makedirs(masked)
        for directory in ("/usr/bin", "/bin", "/usr/sbin", "/sbin"):
            for name in os.listdir(directory):
                link = os.path.join(masked, name)
                if name != "ps" and not os.path.lexists(link):
                    os.symlink(os.path.join(directory, name), link)
        empty = os.path.join(self.tmp, "agent-path")
        os.makedirs(empty)
        with open(self.env_file, "a") as f:
            f.write("FLOWTREE_AGENT_PATH=%s\n" % empty)
        result = self.run_install(PATH=self.bin + os.pathsep + masked)
        self.assertEqual(1, result.returncode)
        self.assertIn("ps is not on PATH", result.stderr)
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib")))

    def test_launcher_is_replaced_by_rename_not_rewritten_in_place(self):
        # A rewrite in place keeps the inode systemd may be executing; a rename
        # swaps in a new one, so a restart reads the old launcher or the new.
        self.render()
        launcher = os.path.join(self.agent_home, "bin", "run.sh")
        first = os.stat(launcher).st_ino
        self.render()
        self.assertNotEqual(first, os.stat(launcher).st_ino)
        self.assertEqual(_read(os.path.join(_LINUX_DIR, "run.sh")), _read(launcher))
        self.assertTrue(os.access(launcher, os.X_OK))
        self.assertFalse(os.path.exists(launcher + ".new"))

    def test_node_list_is_appended_to_the_installed_properties(self):
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=native\nnodes.0.labels.runtime=native\n")
        self.render()
        properties = _read(os.path.join(self.agent_home, "conf", "agent.properties"))
        self.assertTrue(properties.startswith("server.port=-1\n"))
        self.assertIn("nodes.0.kind=native\nnodes.0.labels.runtime=native\n", properties)

    def test_without_a_node_list_the_module_defaults_are_installed_unchanged(self):
        self.render()
        self.assertEqual("server.port=-1\n",
                         _read(os.path.join(self.agent_home, "conf", "agent.properties")))

    def test_install_dir_unsafe_for_a_unit_is_refused(self):
        unsafe = os.path.join(self.tmp, "agent home")
        os.makedirs(unsafe)
        shutil.copy2(self.env_file, os.path.join(unsafe, "agent.env"))
        result = self.run_install(FLOWTREE_AGENT_HOME=unsafe)
        self.assertEqual(1, result.returncode)
        self.assertIn("may contain only", result.stderr)

    def test_account_node_that_cannot_run_its_worker_leaves_the_installed_runtime_alone(self):
        self.render()
        lib = os.path.join(self.agent_home, "lib")
        provenance = _read(os.path.join(lib, "BUILD_PROVENANCE"))
        properties = os.path.join(self.agent_home, "conf", "agent.properties")
        installed_properties = _read(properties)
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=account\nnodes.0.account=agent0\n")
        result = self.run_install(FAKE_SUDO_EXIT="1")
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("cannot run its worker as agent0", result.stderr)
        self.assertEqual(provenance, _read(os.path.join(lib, "BUILD_PROVENANCE")))
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib.previous")))
        self.assertEqual(installed_properties, _read(properties))
        self.assertNotIn("is not registered", result.stderr)

    def test_account_node_is_checked_against_the_staged_jars_then_installed(self):
        _write(os.path.join(self.agent_home, "nodes.properties"),
               "nodes.0.kind=account\nnodes.0.account=agent0\n")
        result = self.run_install()
        self.assertEqual(1, result.returncode, result.stderr)
        self.assertIn("is not registered", result.stderr)
        script = os.path.join(self.agent_home, "bin", "account-worker.sh")
        self.assertEqual(["-n -H -u agent0 -- %s check %s"
                          % (script, os.path.join(self.agent_home, "lib.staging")),
                          "-n -H -u agent0 -- %s mcp install-and-check" % script],
                         _read(self.sudo_log).splitlines())
        self.assertEqual(_read(os.path.join(_AGENT_DIR, "host", "account-worker.sh")), _read(script))
        self.assertTrue(os.access(script, os.X_OK))
        self.assertFalse(os.path.exists(script + ".new"))
        self.assertIn("nodes.0.kind=account",
                      _read(os.path.join(self.agent_home, "conf", "agent.properties")))
        self.assertTrue(os.path.exists(os.path.join(self.agent_home, "lib", "BUILD_PROVENANCE")))
        self.assertFalse(os.path.exists(os.path.join(self.agent_home, "lib.staging")))

    def test_without_account_nodes_no_account_is_checked(self):
        self.render()
        self.assertFalse(os.path.exists(self.sudo_log))


class UnitTemplateTests(unittest.TestCase):
    """The template may only use directives register-unit.sh accepts."""

    @staticmethod
    def _allowed(name):
        for line in _read(os.path.join(_LINUX_DIR, "register-unit.sh")).splitlines():
            if line.startswith(name + '="'):
                return set(line.split('"')[1].split())
        raise AssertionError("%s not found in register-unit.sh" % name)

    def test_every_template_directive_is_accepted_by_the_registrar(self):
        allowed = {
            "[Unit]": self._allowed("ALLOWED_UNIT"),
            "[Service]": self._allowed("ALLOWED_SERVICE"),
            "[Install]": self._allowed("ALLOWED_INSTALL"),
        }
        section = None
        users = 0
        for line in _read(os.path.join(_LINUX_DIR, "flowtree-agent.service")).splitlines():
            if not line or line.startswith("#"):
                continue
            if line.startswith("["):
                self.assertIn(line, allowed)
                section = line
                continue
            key = line.split("=", 1)[0]
            self.assertIn(key, allowed[section], "%s %s" % (section, key))
            users += key == "User"
        self.assertEqual(1, users)

    def test_registrar_restricts_wants_and_after_to_the_template_target(self):
        script = _read(os.path.join(_LINUX_DIR, "register-unit.sh"))
        self.assertIn('Wants|After)', script,
                      "register-unit.sh must value-check Wants=/After=; Wants= has systemd start the named unit as root")
        accepted = set()
        for line in script.splitlines():
            stripped = line.strip()
            if stripped.startswith('[ "${value}" = "') and "network" in stripped:
                accepted.add(stripped.split('"')[3])
        template_targets = set()
        for line in _read(os.path.join(_LINUX_DIR, "flowtree-agent.service")).splitlines():
            if line.startswith(("Wants=", "After=")):
                template_targets.add(line.split("=", 1)[1])
        self.assertTrue(template_targets)
        self.assertTrue(template_targets.issubset(accepted),
                        "template Wants/After %s not all accepted by the registrar %s"
                        % (template_targets, accepted))

    def test_registrar_pins_the_template_values_of_sensitive_directives(self):
        script = _read(os.path.join(_LINUX_DIR, "register-unit.sh"))
        template = {}
        for line in _read(os.path.join(_LINUX_DIR, "flowtree-agent.service")).splitlines():
            if "=" in line and not line.startswith("#"):
                key, value = line.split("=", 1)
                template[key] = value
        for key in ("NoNewPrivileges", "Restart", "RestartSec", "StartLimitIntervalSec"):
            self.assertIn(key, template, "template no longer sets %s" % key)
            self.assertIn("only %s=%s." % (key, template[key]), script,
                          "register-unit.sh must accept only the template's %s=%s"
                          % (key, template[key]))
        for required in ("NoNewPrivileges=true", "Restart=always"):
            self.assertIn("exactly one %s line is required" % required, script,
                          "register-unit.sh must refuse a unit that omits %s" % required)

    def test_template_never_has_systemd_open_files_as_root(self):
        text = _read(os.path.join(_LINUX_DIR, "flowtree-agent.service"))
        for directive in ("EnvironmentFile=", "StandardOutput=", "StandardError=", "ExecStartPre="):
            self.assertNotIn("\n" + directive, text)


class WorkerImageTests(unittest.TestCase):
    """The shared helper that builds the agent worker image for container Nodes."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="worker_image_")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.bin = os.path.join(self.tmp, "bin")
        _write(os.path.join(self.bin, "docker"), _FAKE_DOCKER, True)
        self.log = os.path.join(self.tmp, "docker.log")
        self.nodes = os.path.join(self.tmp, "nodes.properties")

    def build(self, nodes_text, build="true"):
        _write(self.nodes, nodes_text)
        script = ('. "%s"; BUILD=%s; PROJECT_ROOT=/repo; NODES_FILE="%s"; build_worker_images'
                  % (os.path.join(_AGENT_DIR, "host", "install-lib.sh"), build, self.nodes))
        env = {"PATH": self.bin + os.pathsep + "/usr/bin:/bin", "FAKE_DOCKER_LOG": self.log}
        result = subprocess.run(["bash", "-c", script], capture_output=True, text=True,
                                env=env, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        return _read(self.log).splitlines() if os.path.exists(self.log) else []

    def test_image_is_built_into_each_container_nodes_daemon_once(self):
        calls = self.build(
            "nodes.0.kind=native\n"
            "nodes.1.kind=colima\nnodes.1.image=flowtree/agent:latest\n"
            "nodes.2.kind=colima\nnodes.2.image=flowtree/agent:latest\n"
            "nodes.3.kind=docker\nnodes.3.image=flowtree/agent:latest\n")
        dockerfile = "-f /repo/flowtree/runtime/agent/Dockerfile -t flowtree/agent:latest /repo"
        self.assertEqual(["--context colima build " + dockerfile, "build " + dockerfile], calls)

    def test_no_build_builds_no_image(self):
        calls = self.build("nodes.0.kind=colima\nnodes.0.image=flowtree/agent:latest\n",
                           build="false")
        self.assertEqual([], calls)

    def test_native_only_node_list_builds_no_image(self):
        self.assertEqual([], self.build("nodes.0.kind=native\nnodes.1.kind=native\n"))

    def test_each_installer_builds_worker_images_before_the_swap(self):
        for installer in ("macos/install.sh", "linux/install.sh"):
            text = _read(os.path.join(_AGENT_DIR, installer))
            images = text.find("\nbuild_worker_images\n")
            swap = text.find("\nstage_runtime\n")
            self.assertGreater(images, 0, installer)
            self.assertGreater(swap, 0, installer)
            self.assertLess(images, swap, installer)


_FAKE_PODMAN = r"""#!/bin/bash
echo "$*" >> "${FAKE_PODMAN_LOG:?}"
case " $* " in
    *" --version "*) echo "podman version ${FAKE_PODMAN_VERSION:-4.9.3}" ;;
    *" info "*) exit "${FAKE_PODMAN_INFO_RC:-0}" ;;
    *" build "*) exit "${FAKE_PODMAN_BUILD_RC:-0}" ;;
esac
"""

# Logs its arguments, and answers the container check with ${FAKE_CHECK_RC:-0}.
_FAKE_JAVA = r"""#!/bin/bash
echo "$*" >> "${FAKE_JAVA_LOG:?}"
case " $* " in
    *ContainerEngine*)
        echo "mounts ${SSH_KEY_DIR:-} ${TRANSCRIPT_DIR_HOST:-}" >> "${FAKE_JAVA_LOG}"
        exit "${FAKE_CHECK_RC:-0}" ;;
esac
"""


class PodmanNodeInstallTests(_InstallFixture):
    """install.sh with podman Nodes: preconditions, the image build, and the check before the swap."""

    def setUp(self):
        super().setUp()
        self.podman_log = os.path.join(self.tmp, "podman.log")
        self.java_log = os.path.join(self.tmp, "java.log")
        self.nodes = os.path.join(self.agent_home, "nodes.properties")
        self.lib = os.path.join(self.agent_home, "lib")
        self.socket = "--url unix:///run/user/test/podman/podman.sock "
        _write(os.path.join(self.bin, "podman"), _FAKE_PODMAN, True)
        _write(os.path.join(self.bin, "java"), _FAKE_JAVA, True)
        with open(self.env_file, "a") as f:
            f.write("FLOWTREE_AGENT_PATH=%s\n" % self.bin)

    def install(self, nodes=1, extra="", cpus="0.5", memory="64m", **env):
        text = "".join("nodes.%d.kind=docker\nnodes.%d.engine=Podman\n"
                       "nodes.%d.image=localhost/flowtree/agent:latest\n" % (i, i, i)
                       + ("nodes.%d.cpus=%s\n" % (i, cpus) if cpus else "")
                       + ("nodes.%d.memory=%s\n" % (i, memory) if memory else "")
                       for i in range(nodes))
        _write(self.nodes, text + extra)
        build = env.pop("build", False)
        return self.run_install(build=build, FAKE_PODMAN_LOG=self.podman_log, FAKE_JAVA_LOG=self.java_log,
                                XDG_RUNTIME_DIR="/run/user/test", **env)

    def calls(self, log):
        return _read(log).splitlines() if os.path.exists(log) else []

    def assert_refused(self, result, *messages):
        self.assertEqual(1, result.returncode, result.stderr)
        for message in messages:
            self.assertIn(message, result.stderr)
        self.assertFalse(os.path.exists(self.lib))

    def test_the_image_is_built_once_through_the_accounts_service(self):
        result = self.install(nodes=2, build=True)
        self.assertIn("is not registered", result.stderr)
        repo = os.path.join(self.tmp, "repo")
        self.assertEqual(
            [self.socket + "build -f %s/flowtree/runtime/agent/Dockerfile "
             "-t localhost/flowtree/agent:latest %s" % (repo, repo)],
            [call for call in self.calls(self.podman_log) if " build " in call])

    def test_docker_is_not_needed(self):
        result = self.install(FAKE_DOCKER_INFO_RC="1")
        self.assertIn("is not registered", result.stderr)
        self.assertTrue(os.path.isdir(self.lib))

    def test_the_nodes_are_checked_with_the_staged_runtime(self):
        self.install()
        self.assertEqual(["-cp %s/lib.staging/* io.flowtree.node.ContainerEngine %s"
                          % (self.agent_home, self.nodes)],
                         [call for call in self.calls(self.java_log) if "ContainerEngine" in call])

    def test_the_check_mounts_what_the_env_file_gives_jobs(self):
        with open(self.env_file, "a") as f:
            f.write("SSH_KEY_DIR=/keys\nTRANSCRIPT_DIR_HOST=/transcripts\n")
        self.install()
        self.assertIn("mounts /keys /transcripts", self.calls(self.java_log))

    def test_limits_are_read_in_every_form_podman_reads(self):
        self.assert_refused(self.install(memory="100t"), "whole machine or more")
        for memory in ("0.0625g", "64mb", "64MiB", "65536k", "67108864"):
            self.assertIn("is not registered", self.install(cpus=".5", memory=memory).stderr, memory)

    def test_a_node_that_fails_the_check_leaves_the_installed_runtime_alone(self):
        self.assert_refused(self.install(FAKE_CHECK_RC="1"), "cannot run on this host")

    def test_an_old_podman_is_refused(self):
        self.assert_refused(self.install(FAKE_PODMAN_VERSION="3.4.4"), "podman 4.3 or later")
        self.assert_refused(self.install(FAKE_PODMAN_VERSION="4.2.0"), "podman 4.3 or later")

    def test_an_account_without_a_podman_service_is_told_to_linger(self):
        self.assert_refused(self.install(FAKE_PODMAN_INFO_RC="125"),
                            "/run/user/test/podman/podman.sock", "loginctl enable-linger")

    def test_a_node_without_both_limits_is_refused(self):
        self.assert_refused(self.install(cpus=None), "nodes.0.cpus", "nodes.0.limits=optional")
        self.assert_refused(self.install(memory=None), "nodes.0.memory", "nodes.0.limits=optional")

    def test_an_operator_can_accept_a_node_without_limits(self):
        result = self.install(cpus=None, memory=None, extra="nodes.0.limits=optional\n")
        self.assertIn("is not registered", result.stderr)

    def test_nodes_that_may_take_the_whole_machine_are_refused(self):
        half = str(os.cpu_count() / 2)
        self.assert_refused(self.install(nodes=2, cpus=half), "whole machine or more")
        self.assert_refused(self.install(memory="100000g"), "whole machine or more")

    def test_an_unknown_engine_is_refused(self):
        self.assert_refused(self.install(extra="nodes.1.kind=docker\nnodes.1.engine=containerd\n"),
                            "unknown engine 'containerd'")

    def test_docker_nodes_are_not_checked_with_podman(self):
        _write(self.nodes, "nodes.0.kind=docker\nnodes.0.image=flowtree/agent:latest\n")
        self.run_install(FAKE_PODMAN_LOG=self.podman_log, FAKE_JAVA_LOG=self.java_log)
        self.assertEqual([], self.calls(self.podman_log))
        self.assertFalse(any("ContainerEngine" in call for call in self.calls(self.java_log)))

    def test_the_launcher_names_the_accounts_runtime_directory(self):
        self.assertIn('export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"',
                      _read(os.path.join(_LINUX_DIR, "run.sh")))


class AccountNodeAccessTests(unittest.TestCase):
    """The shared helpers that list account Nodes and check each account can run a worker."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="account_nodes_")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.bin = os.path.join(self.tmp, "bin")
        _write(os.path.join(self.bin, "sudo"), _FAKE_SUDO, True)
        self.log = os.path.join(self.tmp, "sudo.log")
        self.nodes = os.path.join(self.tmp, "nodes.properties")

    def run_helper(self, helper, nodes_text, sudo_exit=0):
        _write(self.nodes, nodes_text)
        script = ('. "%s"; AGENT_HOME=/home/worker/flowtree-agent; NODES_FILE="%s"; %s'
                  % (os.path.join(_AGENT_DIR, "host", "install-lib.sh"), self.nodes, helper))
        env = {"PATH": self.bin + os.pathsep + "/usr/bin:/bin", "FAKE_SUDO_LOG": self.log,
               "FAKE_SUDO_EXIT": str(sudo_exit)}
        return subprocess.run(["bash", "-c", script], capture_output=True, text=True,
                              env=env, timeout=30)

    def sudo_calls(self):
        return _read(self.log).splitlines() if os.path.exists(self.log) else []

    def test_account_nodes_are_listed_with_their_accounts(self):
        result = self.run_helper("account_nodes",
                                 "nodes.0.kind=native\n"
                                 "nodes.1.kind=Account\nnodes.1.account=agent1\n"
                                 "nodes.2.kind=colima\nnodes.2.image=flowtree/agent:latest\n"
                                 "nodes.3.kind=account\nnodes.3.account: agent2\n")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["1 agent1", "3 agent2"], result.stdout.splitlines())

    def test_account_nodes_are_not_container_nodes(self):
        result = self.run_helper("container_nodes",
                                 "nodes.0.kind=account\nnodes.0.account=agent0\n"
                                 "nodes.1.kind=colima\nnodes.1.image=flowtree/agent:latest\n")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["1 colima colima flowtree/agent:latest"], result.stdout.splitlines())

    def test_each_account_is_checked_through_the_installed_script(self):
        result = self.run_helper("require_account_access /staged/lib",
                                 "nodes.0.kind=account\nnodes.0.account=agent0\n"
                                 "nodes.1.kind=account\nnodes.1.account=agent1\n")
        self.assertEqual(0, result.returncode, result.stderr)
        script = "/home/worker/flowtree-agent/bin/account-worker.sh"
        self.assertEqual(["-n -H -u agent0 -- %s check /staged/lib" % script,
                          "-n -H -u agent1 -- %s check /staged/lib" % script], self.sudo_calls())

    def test_an_account_that_cannot_run_the_worker_is_refused(self):
        result = self.run_helper("require_account_access /staged/lib",
                                 "nodes.0.kind=account\nnodes.0.account=agent1\n", sudo_exit=1)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("sudoers", result.stderr)

    def test_an_account_node_without_an_account_is_refused(self):
        result = self.run_helper("require_account_access /staged/lib", "nodes.0.kind=account\n")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("nodes.0.account", result.stderr)
        self.assertEqual([], self.sudo_calls())

    def test_each_installer_checks_accounts_after_installing_the_script_and_before_the_swap(self):
        for installer in ("macos/install.sh", "linux/install.sh"):
            text = _read(os.path.join(_AGENT_DIR, installer))
            assembled = text.find("\nassemble_runtime\n")
            installed = text.find("\ninstall_account_worker\n")
            check = text.find('\nrequire_account_access "${AGENT_HOME}/lib.staging"\n')
            swap = text.find("\nstage_runtime\n")
            self.assertGreater(assembled, 0, installer)
            self.assertGreater(installed, 0, installer)
            self.assertGreater(check, max(assembled, installed), installer)
            self.assertGreater(swap, check, installer)

    def test_commented_out_account_nodes_are_not_listed(self):
        result = self.run_helper("account_nodes",
                                 "nodes.0.kind=native\n"
                                 "# nodes.1.kind=account\n# nodes.1.account=agent0\n")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], result.stdout.splitlines())

    def test_shipped_node_lists_need_no_account_setup(self):
        """The copy-as-is examples must install on a host with no extra accounts or sudoers grant."""
        for platform in ("macos", "linux"):
            example = os.path.join(_AGENT_DIR, platform, "nodes.properties.example")
            result = self.run_helper("account_nodes", _read(example))
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual([], result.stdout.splitlines(), platform)
            entries = self.run_helper("node_entries", _read(example))
            self.assertEqual("0 native - - -", entries.stdout.splitlines()[0], platform)

    def test_each_launcher_points_account_nodes_at_the_installed_script(self):
        export = ('export FLOWTREE_ACCOUNT_WORKER="${FLOWTREE_ACCOUNT_WORKER:-'
                  '${AGENT_HOME}/bin/account-worker.sh}"')
        for launcher in ("macos/run.sh", "linux/run.sh"):
            self.assertIn(export, _read(os.path.join(_AGENT_DIR, launcher)), launcher)


class AccountWorkerScriptTests(unittest.TestCase):
    """``account-worker.sh`` run directly as the current account, without sudo."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="account_worker_")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.home = os.path.join(self.tmp, "home")
        os.makedirs(self.home)
        self.pids = []
        self.addCleanup(self._kill_pids)

    def _kill_pids(self):
        for pid in self.pids:
            try:
                os.kill(pid, signal.SIGKILL)
            except OSError:
                pass

    def script(self, *args):
        return subprocess.run(["bash", os.path.join(_AGENT_DIR, "host", "account-worker.sh"), *args],
                              capture_output=True, text=True, timeout=60,
                              env={"HOME": self.home, "PATH": "/usr/bin:/bin"})

    def spawn_worker(self, name):
        """Starts a detached process whose command line carries the worker's launch argument.

        Detached, like ``_detached_sleep``: a direct child of the test would
        linger as a zombie after the kill and still look alive.
        """
        out = subprocess.run(["bash", "-c",
                              'bash -c "sleep 120; :" "-Dflowtree.launch=$1" >/dev/null 2>&1 & echo $!',
                              "bash", name],
                             capture_output=True, text=True, timeout=10, check=True)
        pid = int(out.stdout.strip())
        self.pids.append(pid)
        return pid

    def test_kill_of_a_dotted_name_does_not_stop_a_name_the_dot_would_match(self):
        if shutil.which("pgrep") is None:
            self.skipTest("pgrep is not installed on this host")
        other = self.spawn_worker("job-aXb")
        result = self.script("kill", "job-a.b")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(_pid_alive(other), "kill job-a.b stopped the worker named job-aXb")

    def test_kill_stops_the_worker_with_exactly_that_name(self):
        if shutil.which("pgrep") is None:
            self.skipTest("pgrep is not installed on this host")
        target = self.spawn_worker("job-a.b")
        other = self.spawn_worker("job-a.bc")
        result = self.script("kill", "job-a.b")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(_pid_alive(target))
        self.assertTrue(_pid_alive(other))

    def test_kill_also_stops_the_processes_the_worker_started(self):
        if shutil.which("pgrep") is None:
            self.skipTest("pgrep is not installed on this host")
        target = self.spawn_worker("job-tree")
        children = []
        for _ in range(50):
            found = subprocess.run(["pgrep", "-P", str(target)], capture_output=True, text=True)
            children = [int(pid) for pid in found.stdout.split()]
            if children:
                break
            time.sleep(0.1)
        self.assertTrue(children, "the spawned worker never started its child process")
        self.pids.extend(children)
        result = self.script("kill", "job-tree")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(_pid_alive(target))
        for child in children:
            self.assertFalse(_pid_alive(child), "kill left the worker's child %d running" % child)

    def test_kill_of_a_name_with_no_running_worker_succeeds(self):
        result = self.script("kill", "job-never-started")
        self.assertEqual(0, result.returncode, result.stderr)

    def test_run_refuses_a_name_outside_the_generated_alphabet(self):
        for name in ("", "a b", "a;b", "$(id)"):
            with self.subTest(name=name):
                result = self.script("run", name)
                self.assertEqual(2, result.returncode)
                self.assertIn("invalid worker name", result.stderr)
                self.assertFalse(os.path.exists(os.path.join(self.home, "flowtree-agent")),
                                 "run created the workspace before validating the name")

    def test_kill_refuses_a_name_outside_the_generated_alphabet(self):
        for name in ("", "a b", "a*", "a|b", "$(id)"):
            with self.subTest(name=name):
                result = self.script("kill", name)
                self.assertEqual(2, result.returncode)
                self.assertIn("invalid worker name", result.stderr)

    def test_check_reads_the_jars_of_the_lib_directory_it_is_given(self):
        empty = os.path.join(self.tmp, "empty-lib")
        os.makedirs(empty)
        result = self.script("check", empty)
        self.assertEqual(1, result.returncode)
        self.assertIn("cannot read the JARs under %s" % empty, result.stderr)

        staged = os.path.join(self.tmp, "staged-lib")
        _write(os.path.join(staged, "ar-flowtree-runtime-1.0.jar"), "jar")
        result = self.script("check", staged)
        self.assertNotIn("cannot read the JARs", result.stderr)
        self.assertTrue(os.path.isdir(os.path.join(self.home, "flowtree-agent", "workspace")))

    def test_check_of_a_missing_lib_directory_reports_it_and_still_checks_the_workspace(self):
        missing = os.path.join(self.tmp, "no-such-lib")
        result = self.script("check", missing)
        self.assertEqual(1, result.returncode)
        self.assertIn("cannot read the JARs under %s" % missing, result.stderr)
        self.assertTrue(os.path.isdir(os.path.join(self.home, "flowtree-agent", "workspace")),
                        "check stopped before checking the workspace")

    def test_unknown_mode_prints_usage(self):
        result = self.script("start")
        self.assertEqual(2, result.returncode)
        self.assertIn("check [<lib>]", result.stderr)

    def installed_worker(self):
        """Copies the worker to an install-like tree with a stand-in host_environment.py beside it."""
        home = os.path.join(self.tmp, "agent-home")
        worker = os.path.join(home, "bin", "account-worker.sh")
        os.makedirs(os.path.dirname(worker))
        shutil.copy2(os.path.join(_AGENT_DIR, "host", "account-worker.sh"), worker)
        _write(os.path.join(home, "mcp", "tools", "mcp", "host_environment.py"), _FAKE_HOST_ENVIRONMENT, True)
        return home, worker

    def run_mcp(self, worker, mode, **env):
        log = os.path.join(self.tmp, "mcp.log")
        result = subprocess.run(["bash", worker, "mcp", mode], capture_output=True, text=True, timeout=60,
                                env=dict({"HOME": self.home, "PATH": "/usr/bin:/bin", "FAKE_MCP_LOG": log}, **env))
        result.calls = _read(log).splitlines() if os.path.exists(log) else []
        return result

    def test_mcp_install_and_check_provisions_then_checks_from_the_staged_sources(self):
        home, worker = self.installed_worker()
        result = self.run_mcp(worker, "install-and-check")
        self.assertEqual(0, result.returncode, result.stderr)
        source = os.path.join(home, "mcp")
        self.assertEqual(["install --source %s" % source, "check --source %s" % source], result.calls)

    def test_mcp_check_installs_nothing(self):
        _, worker = self.installed_worker()
        result = self.run_mcp(worker, "check")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(1, len(result.calls))
        self.assertTrue(result.calls[0].startswith("check "))

    def test_mcp_failed_install_is_not_followed_by_a_check(self):
        _, worker = self.installed_worker()
        result = self.run_mcp(worker, "install-and-check", FAKE_MCP_INSTALL_EXIT="1")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(1, len(result.calls))

    def test_mcp_of_an_unknown_mode_prints_usage(self):
        _, worker = self.installed_worker()
        result = self.run_mcp(worker, "upgrade")
        self.assertEqual(2, result.returncode)
        self.assertIn("mcp <install-and-check|check>", result.stderr)

    def test_mcp_without_staged_sources_fails(self):
        result = self.script("mcp", "check")
        self.assertEqual(1, result.returncode)
        self.assertIn("the installer stages it", result.stderr)


class AgentToolPathTests(unittest.TestCase):
    """``apply_agent_tool_path`` and its use by both host installers."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="agent-tool-path-")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.env_file = os.path.join(self.tmp, "agent.env")

    def _path_after_apply(self, env_text, default):
        _write(self.env_file, env_text)
        script = ('. "%s"; apply_agent_tool_path "$1"; printf %%s "$PATH"'
                  % os.path.join(_AGENT_DIR, "host", "install-lib.sh"))
        result = subprocess.run(["bash", "-c", script, "bash", default],
                                env={"ENV_FILE": self.env_file, "PATH": "/usr/bin:/bin"},
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def test_configured_agent_path_replaces_the_default(self):
        path = self._path_after_apply("FLOWTREE_AGENT_PATH=/opt/tools/bin\n", "/default/bin")
        self.assertEqual("/opt/tools/bin:/usr/bin:/bin", path)

    def test_default_is_used_when_the_agent_path_is_unset_or_empty(self):
        for env_text in ("FLOWTREE_ROOT_HOST=controller\n", "FLOWTREE_AGENT_PATH=\n"):
            self.assertEqual("/default/bin:/usr/bin:/bin",
                             self._path_after_apply(env_text, "/default/bin"), env_text)

    def test_macos_installer_and_launcher_share_the_default_tool_path(self):
        def default_tool_path(name):
            for line in _read(os.path.join(_AGENT_DIR, "macos", name)).splitlines():
                if line.startswith("DEFAULT_TOOL_PATH="):
                    return line
            raise AssertionError("DEFAULT_TOOL_PATH not found in macos/%s" % name)
        self.assertEqual(default_tool_path("run.sh"), default_tool_path("install.sh"))

    def test_each_installer_applies_the_tool_path_before_probing_tools(self):
        for installer in ("macos/install.sh", "linux/install.sh"):
            text = _read(os.path.join(_AGENT_DIR, installer))
            applied = text.find('apply_agent_tool_path "${DEFAULT_TOOL_PATH}"')
            self.assertGreater(applied, 0, installer)
            for probe in ("command -v", "\nrequire_container_runtimes"):
                self.assertLess(applied, text.find(probe), "%s: %s" % (installer, probe))


class ScriptHygieneTests(unittest.TestCase):

    def test_scripts_parse(self):
        for script in _SCRIPTS:
            result = subprocess.run(["bash", "-n", os.path.join(_AGENT_DIR, script)],
                                    capture_output=True, text=True, timeout=30)
            self.assertEqual(0, result.returncode, "%s: %s" % (script, result.stderr))

    def test_scripts_are_shellcheck_clean(self):
        if shutil.which("shellcheck") is None:
            self.skipTest("shellcheck is not installed on this host")
        for script in _SCRIPTS:
            path = os.path.join(_AGENT_DIR, script)
            result = subprocess.run(["shellcheck", "-x", os.path.basename(path)],
                                    cwd=os.path.dirname(path),
                                    capture_output=True, text=True, timeout=60)
            self.assertEqual(0, result.returncode, "%s:\n%s" % (script, result.stdout))

    def test_entry_points_are_executable(self):
        for script in _SCRIPTS:
            if script.startswith("linux/"):
                self.assertTrue(os.access(os.path.join(_AGENT_DIR, script), os.X_OK), script)

    def test_smoke_requires_a_workstream(self):
        result = subprocess.run(["bash", os.path.join(_LINUX_DIR, "smoke.sh")],
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(1, result.returncode)
        self.assertIn("--workstream is required", result.stderr)

    def test_smoke_help_describes_it_as_operations_only(self):
        result = subprocess.run(["bash", os.path.join(_LINUX_DIR, "smoke.sh"), "--help"],
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode)
        self.assertIn("Operations only", result.stdout)


class MacosServiceFileModeTests(unittest.TestCase):
    """The macOS install replaces run.sh and the plist with fresh files of a set
    mode, so a file an earlier loose-umask install left writable by another
    account is not kept: the daemon runs run.sh and root trusts the plist."""

    def setUp(self):
        self.src = _read(os.path.join(_AGENT_DIR, "macos", "install.sh"))

    def test_run_sh_is_renamed_into_place_with_a_set_mode(self):
        new = '"${AGENT_HOME}/bin/run.sh.new"'
        self.assertIn('chmod 755 ' + new, self.src)
        self.assertIn('mv -f ' + new + ' "${AGENT_HOME}/bin/run.sh"', self.src)
        self.assertNotIn('cp "${SCRIPT_DIR}/run.sh" "${AGENT_HOME}/bin/run.sh"\n', self.src)

    def test_the_plist_is_renamed_into_place_with_a_set_mode(self):
        self.assertIn('> "${PLIST}.new"', self.src)
        self.assertIn('chmod 644 "${PLIST}.new"', self.src)
        self.assertLess(self.src.index('mv -f "${PLIST}.new" "${PLIST}"'),
                        self.src.index('plutil -lint -s "${PLIST}"'))


class LinuxLauncherReplacementTests(unittest.TestCase):
    """The Linux install replaces run.sh through a fresh run.sh.new of mode 755,
    so a run.sh.new an interrupted install left writable by another account
    does not pass its mode on to the launcher systemd runs."""

    def _replacement(self):
        src = _read(os.path.join(_LINUX_DIR, "install.sh"))
        start = src.index('rm -f "${AGENT_HOME}/bin/run.sh.new"')
        end = src.index('"${AGENT_HOME}/bin/run.sh"\n', start) + len('"${AGENT_HOME}/bin/run.sh"\n')
        return src[start:end]

    def test_a_stale_loose_run_sh_new_does_not_pass_its_mode_on(self):
        tmp = tempfile.mkdtemp(prefix="linux_run_sh_")
        self.addCleanup(shutil.rmtree, tmp, True)
        script_dir = os.path.join(tmp, "src")
        agent_home = os.path.join(tmp, "home")
        os.makedirs(os.path.join(agent_home, "bin"))
        _write(os.path.join(script_dir, "run.sh"), "#!/bin/bash\necho launcher\n")
        stale = os.path.join(agent_home, "bin", "run.sh.new")
        _write(stale, "stale\n")
        os.chmod(stale, 0o777)
        result = subprocess.run(
            ["bash", "-c", "set -euo pipefail\numask 022\n" + self._replacement()],
            env=dict(os.environ, SCRIPT_DIR=script_dir, AGENT_HOME=agent_home),
            capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        run_sh = os.path.join(agent_home, "bin", "run.sh")
        self.assertEqual(0o755, os.stat(run_sh).st_mode & 0o777)
        self.assertEqual("#!/bin/bash\necho launcher\n", _read(run_sh))
        self.assertFalse(os.path.lexists(stale))


class AgentPropertiesReplacementTests(unittest.TestCase):
    """``install_agent_properties`` writes a fresh ``agent.properties.new`` of
    mode 644 and renames it into place, so a temporary file an interrupted
    install left writable by another account never becomes the
    ``agent.properties`` the Server trusts."""

    def _install(self, stale_mode=None, nodes_text=None):
        """Runs ``install_agent_properties`` and returns the installed file's path."""
        tmp = tempfile.mkdtemp(prefix="agent_properties_")
        self.addCleanup(shutil.rmtree, tmp, True)
        module_dir = os.path.join(tmp, "module")
        agent_home = os.path.join(tmp, "home")
        os.makedirs(os.path.join(agent_home, "conf"))
        _write(os.path.join(module_dir, "conf", "agent.properties"), "defaults=1\n")
        nodes = os.path.join(tmp, "nodes.properties")
        if nodes_text is not None:
            _write(nodes, nodes_text)
        stale = os.path.join(agent_home, "conf", "agent.properties.new")
        if stale_mode is not None:
            _write(stale, "stale=1\n")
            os.chmod(stale, stale_mode)
        result = subprocess.run(
            ["bash", "-c", 'set -euo pipefail\numask 022\n. "$1"\ninstall_agent_properties',
             "bash", os.path.join(_AGENT_DIR, "host", "install-lib.sh")],
            env=dict(os.environ, MODULE_DIR=module_dir, AGENT_HOME=agent_home, NODES_FILE=nodes),
            capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(os.path.lexists(stale))
        return os.path.join(agent_home, "conf", "agent.properties")

    def test_a_stale_world_writable_temporary_file_does_not_pass_its_mode_on(self):
        installed = self._install(stale_mode=0o666)
        self.assertEqual(0o644, os.stat(installed).st_mode & 0o777)
        self.assertEqual("defaults=1\n", _read(installed))

    def test_without_a_stale_temporary_file_the_mode_is_still_set(self):
        installed = self._install(nodes_text="nodes.0.kind=native\n")
        self.assertEqual(0o644, os.stat(installed).st_mode & 0o777)
        self.assertIn("nodes.0.kind=native\n", _read(installed))
        self.assertNotIn("stale", _read(installed))


class LauncherTests(unittest.TestCase):
    """``run.sh`` builds the JVM command and execs the Server.

    The launcher is run for real against a fake ``java`` that records the
    argument vector it was handed, so the test can assert how each JVM option
    survives shell expansion.
    """

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="linux_launcher_")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.agent_home = os.path.join(self.tmp, "flowtree-agent")
        os.makedirs(os.path.join(self.agent_home, "bin"))
        shutil.copy2(os.path.join(_LINUX_DIR, "run.sh"),
                     os.path.join(self.agent_home, "bin", "run.sh"))
        self.argv_out = os.path.join(self.tmp, "java.argv")
        self.bin = os.path.join(self.tmp, "bin")
        _write(os.path.join(self.bin, "java"),
               "#!/bin/bash\n: > \"${JAVA_ARGV_OUT}\"\n"
               "for a in \"$@\"; do printf '%s\\n' \"$a\" >> \"${JAVA_ARGV_OUT}\"; done\n"
               "exit 0\n", True)

    def _run(self, **env_keys):
        env_file = os.path.join(self.agent_home, "agent.env")
        lines = ["FLOWTREE_ROOT_HOST=controller\n", "CLAUDE_CODE_OAUTH_TOKEN=token\n"]
        lines += ["%s=\"%s\"\n" % (k, v) for k, v in env_keys.items()]
        _write(env_file, "".join(lines))
        os.chmod(env_file, 0o600)
        env = {
            "PATH": "/usr/bin:/bin",
            "HOME": self.tmp,
            "FLOWTREE_AGENT_PATH": self.bin,
            "JAVA_ARGV_OUT": self.argv_out,
        }
        result = subprocess.run(["bash", os.path.join(self.agent_home, "bin", "run.sh")],
                                capture_output=True, text=True, env=env, timeout=60)
        log = os.path.join(self.agent_home, "logs", "agent.log")
        self.assertEqual(0, result.returncode, _read(log) if os.path.exists(log) else result.stderr)
        with open(self.argv_out) as f:
            return f.read().splitlines()

    def test_working_directory_with_spaces_is_one_jvm_argument(self):
        workspace = os.path.join(self.tmp, "work space dir")
        argv = self._run(FLOWTREE_WORKING_DIR=workspace)
        self.assertIn("-Dflowtree.workingDirectory=%s" % workspace, argv)

    def test_agent_jvm_opts_are_split_into_separate_arguments(self):
        argv = self._run(AGENT_JVM_OPTS="-Xmx512m -Xms256m")
        self.assertIn("-Xmx512m", argv)
        self.assertIn("-Xms256m", argv)

    def test_native_access_grant_precedes_the_configured_options(self):
        argv = self._run(AGENT_JVM_OPTS="-Xmx512m")
        self.assertEqual("--enable-native-access=ALL-UNNAMED", argv[0])
        self.assertIn("io.flowtree.Server", argv)


if __name__ == "__main__":
    unittest.main()
