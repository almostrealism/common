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
"""Tests for ``tools/mcp/host_environment.py``, which provisions and checks the
venv an agent host's MCP servers run from.

The check is exercised against stand-in servers in a scratch source tree, run
with this interpreter through a fake venv: one that answers the MCP handshake,
one that cannot import its dependencies (the failure native hosts had), and
one that never answers. The install is exercised with its process steps
recorded instead of run, so no package is downloaded.
"""

import hashlib
import io
import json
import os
import re
import shutil
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(_REPO_ROOT, "tools", "mcp"))

import host_environment  # noqa: E402

_ANSWERING_SERVER = r"""
import json, sys
for line in sys.stdin:
    message = json.loads(line)
    if message.get("method") == "initialize":
        result = {"protocolVersion": "2024-11-05", "capabilities": {}, "serverInfo": {"name": "fake", "version": "1"}}
    elif message.get("method") == "tools/list":
        result = {"tools": [{"name": "run_tests", "inputSchema": {}}]}
    else:
        continue
    print(json.dumps({"jsonrpc": "2.0", "id": message["id"], "result": result}), flush=True)
"""

# Drops site-packages first, so mcp is missing even where the running interpreter has it installed.
_UNIMPORTABLE_SERVER = ("import sys\n"
                        "sys.path[:] = [p for p in sys.path if not p.endswith(('site-packages', 'dist-packages'))]\n"
                        "from mcp.server import Server\n")

_SILENT_SERVER = "import time\ntime.sleep(60)\n"


def _write(path, text):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


def _read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


class _Tree(unittest.TestCase):
    """A scratch source tree and venv directory."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="mcp_host_environment_")
        self.addCleanup(shutil.rmtree, self.tmp, True)
        self.source = os.path.join(self.tmp, "source")
        self.venv = os.path.join(self.tmp, "venv")

    def declare(self, servers, enabled=None):
        """Writes ``servers`` ({name: source text}) under tools/mcp/<name>/server.py and declares them."""
        entries = {}
        for name, text in servers.items():
            relative = "tools/mcp/%s/server.py" % name
            _write(os.path.join(self.source, relative), text)
            entries[name] = {"command": "python3", "args": [relative]}
        _write(os.path.join(self.source, ".mcp.json"), json.dumps({"mcpServers": entries}))
        if enabled is not None:
            _write(os.path.join(self.source, ".claude", "settings.json"),
                   json.dumps({"enabledMcpjsonServers": enabled}))

    def fake_venv(self):
        """A venv whose interpreter is the one running these tests."""
        os.makedirs(os.path.join(self.venv, "bin"))
        os.symlink(sys.executable, host_environment.venv_python(self.venv))

    def run_main(self, *args):
        out, err = io.StringIO(), io.StringIO()
        with redirect_stdout(out), redirect_stderr(err):
            status = host_environment.main(list(args))
        return status, out.getvalue(), err.getvalue()


class DeclaredServerTests(_Tree):

    def test_only_enabled_python_stdio_servers_are_started(self):
        self.declare({"one": "", "two": ""}, enabled=["one", "remote"])
        mcp = json.loads(_read(os.path.join(self.source, ".mcp.json")))
        mcp["mcpServers"]["native"] = {"command": "/usr/local/bin/Native"}
        mcp["mcpServers"]["remote"] = {"type": "http", "url": "http://controller"}
        _write(os.path.join(self.source, ".mcp.json"), json.dumps(mcp))
        self.assertEqual([("one", "tools/mcp/one/server.py")], host_environment.declared_servers(self.source))

    def test_without_an_enabled_list_every_server_is_started(self):
        self.declare({"one": "", "two": ""})
        self.assertEqual(["one", "two"], [n for n, _ in host_environment.declared_servers(self.source)])

    def test_this_repository_declares_the_mandatory_servers(self):
        names = [n for n, _ in host_environment.declared_servers(_REPO_ROOT)]
        for mandatory in ("ar-test-runner", "ar-build-validator", "ar-jmx", "ar-profile-analyzer", "ar-commit"):
            self.assertIn(mandatory, names)


class ScratchCopyTests(_Tree):

    def test_the_files_ar_commit_imports_are_copied(self):
        self.declare({"ar-commit": ""})
        support = {os.path.join(".claude", "hooks", "lib", "private_url_check.py"): "",
                   os.path.join(".claude", "hooks", "exfil-allowlist.txt"): "[lab-hosts]\n",
                   os.path.join("scripts", "check-temporary-identifiers.py"): ""}
        for relative, text in support.items():
            _write(os.path.join(self.source, relative), text)
        destination = os.path.join(self.tmp, "scratch")
        host_environment.scratch_copy(self.source, host_environment.declared_servers(self.source), destination)
        for relative in list(support) + ["tools/mcp/ar-commit/server.py", ".mcp.json"]:
            self.assertTrue(os.path.isfile(os.path.join(destination, relative)), relative)

    def test_this_repository_has_every_support_path(self):
        for relative in host_environment.SUPPORT_PATHS:
            self.assertTrue(os.path.exists(os.path.join(_REPO_ROOT, relative)), relative)


class CheckTests(_Tree):

    def test_servers_that_answer_pass(self):
        self.declare({"ar-test-runner": _ANSWERING_SERVER})
        self.fake_venv()
        summary = os.path.join(self.tmp, "summary.md")
        status, out, err = self.run_main("check", "--source", self.source, "--venv", self.venv,
                                         "--summary", summary)
        self.assertEqual(0, status, out + err)
        self.assertIn("server=ar-test-runner status=ok detail=1 tools", out)
        self.assertIn("| ar-test-runner | yes | 1 tools |", _read(summary))

    def test_a_server_that_cannot_import_its_requirements_fails_naming_host_and_server(self):
        self.declare({"ar-test-runner": _ANSWERING_SERVER, "ar-build-validator": _UNIMPORTABLE_SERVER})
        self.fake_venv()
        status, out, err = self.run_main("check", "--source", self.source, "--venv", self.venv)
        self.assertEqual(1, status)
        self.assertIn("server=ar-build-validator status=FAILED", out)
        self.assertIn("No module named 'mcp'", out)
        self.assertIn("server=ar-test-runner status=ok", out)
        self.assertRegex(err, r"ERROR: on host [^,]+, account [^:]+: MCP server\(s\) ar-build-validator do not start")

    def test_a_server_that_never_answers_fails(self):
        self.declare({"ar-jmx": _SILENT_SERVER})
        self.fake_venv()
        status, out, _ = self.run_main("check", "--source", self.source, "--venv", self.venv, "--timeout", "2")
        self.assertEqual(1, status)
        self.assertIn("did not answer initialize within 2s", out)

    def test_a_missing_venv_fails_every_server(self):
        self.declare({"ar-test-runner": _ANSWERING_SERVER})
        status, out, _ = self.run_main("check", "--source", self.source, "--venv", self.venv)
        self.assertEqual(1, status)
        self.assertIn("server=ar-test-runner status=FAILED", out)
        self.assertIn("does not exist; run the host install", out)

    def test_servers_run_from_a_scratch_copy_without_credentials(self):
        probe = ("import os, json, sys\n"
                 "line = sys.stdin.readline()\n"
                 "leaked = [n for n in os.environ if 'TOKEN' in n]\n"
                 "print(json.dumps({'jsonrpc': '2.0', 'id': 1, 'error': {'cwd': os.getcwd(), 'leaked': leaked}}),"
                 " flush=True)\n")
        self.declare({"probe": probe})
        self.fake_venv()
        os.environ["HOST_ENVIRONMENT_TEST_TOKEN"] = "secret"
        self.addCleanup(os.environ.pop, "HOST_ENVIRONMENT_TEST_TOKEN", None)
        status, out, _ = self.run_main("check", "--source", self.source, "--venv", self.venv)
        self.assertEqual(1, status)
        self.assertIn('"leaked": []', out)
        self.assertNotIn(self.source, out)
        self.assertFalse(os.path.exists(os.path.join(self.source, "tools", "mcp", "probe", "runs")))


class InstallTests(_Tree):

    def setUp(self):
        super().setUp()
        _write(os.path.join(self.source, "tools", "mcp", "requirements.txt"), "mcp>=1.0.0,<2\n")
        _write(os.path.join(self.source, "tools", "mcp", "test-runner", "requirements.txt"), "mcp\n")
        _write(os.path.join(self.source, "docs", "mcp", "requirements.txt"), "mcp\n")
        self.steps = []
        self.interpreter = ("python3.11", (3, 11))
        originals = (host_environment.run_step, host_environment.choose_interpreter)
        self.addCleanup(self._restore, originals)
        host_environment.run_step = self._record
        host_environment.choose_interpreter = lambda: self.interpreter

    @staticmethod
    def _restore(originals):
        host_environment.run_step, host_environment.choose_interpreter = originals

    def _record(self, command, description):
        self.steps.append(command)
        if command[1:3] == ["-m", "venv"]:
            os.makedirs(os.path.join(command[3], "bin"))
            _write(host_environment.venv_python(command[3]), "")

    def install(self):
        return self.run_main("install", "--source", self.source, "--venv", self.venv)

    def test_every_requirements_file_is_installed_into_a_new_venv(self):
        status, out, err = self.install()
        self.assertEqual(0, status, out + err)
        self.assertEqual(["python3.11", "-m", "venv", self.venv], self.steps[0])
        install = self.steps[-1]
        files = [install[i + 1] for i, arg in enumerate(install) if arg == "-r"]
        self.assertEqual([os.path.join(self.source, f) for f in
                          ("tools/mcp/requirements.txt", "docs/mcp/requirements.txt",
                           "tools/mcp/test-runner/requirements.txt")], files)
        self.assertEqual("python3.11", _read(os.path.join(self.venv, ".python-exe")))
        self.assertEqual(hashlib.sha256(b"mcp>=1.0.0,<2\n").hexdigest(),
                         _read(os.path.join(self.venv, ".requirements-hash")))

    def test_an_unchanged_venv_is_left_alone(self):
        self.install()
        self.steps.clear()
        status, out, _ = self.install()
        self.assertEqual(0, status)
        self.assertEqual([], self.steps)
        self.assertIn("is current", out)

    def test_a_changed_requirements_file_is_reinstalled(self):
        self.install()
        self.steps.clear()
        _write(os.path.join(self.source, "tools", "mcp", "test-runner", "requirements.txt"), "mcp\npyyaml\n")
        status, _, _ = self.install()
        self.assertEqual(0, status)
        self.assertTrue(self.steps)
        self.assertNotIn(["python3.11", "-m", "venv", self.venv], self.steps)

    def test_a_venv_made_by_another_interpreter_is_recreated(self):
        self.install()
        self.steps.clear()
        self.interpreter = ("python3.12", (3, 12))
        status, _, _ = self.install()
        self.assertEqual(0, status)
        self.assertEqual(["python3.12", "-m", "venv", self.venv], self.steps[0])

    def test_a_python_too_old_for_mcp_is_refused(self):
        self.interpreter = ("python3", (3, 9))
        status, _, err = self.install()
        self.assertEqual(1, status)
        self.assertIn("no Python 3.10 or later", err)
        self.assertEqual([], self.steps)

    def test_a_failed_pip_install_fails_and_records_nothing(self):
        def failing(command, description):
            self._record(command, description)
            if "-r" in command:
                raise RuntimeError(description + " failed")
        host_environment.run_step = failing
        status, _, err = self.install()
        self.assertEqual(1, status)
        self.assertIn("Installing the MCP requirements failed", err)
        self.assertFalse(os.path.exists(os.path.join(self.venv, host_environment.HOST_HASH)))


class RuntimeAgreementTests(unittest.TestCase):
    """The venv this script makes is the one the runtime uses without recreating it."""

    def test_candidates_match_the_runtime(self):
        java = _read(os.path.join(_REPO_ROOT, "flowtree", "runtime", "src", "main", "java", "io", "flowtree",
                                  "jobs", "EnvironmentManagedJob.java"))
        block = re.search(r"PYTHON_CANDIDATES = \{(.*?)\};", java, re.S).group(1)
        self.assertEqual(list(host_environment.PYTHON_CANDIDATES), re.findall(r'"([^"]+)"', block))
        self.assertIn('PYTHON_STAMP = "%s"' % host_environment.PYTHON_STAMP, java)
        self.assertIn('resolve(".requirements-hash")', java)
        self.assertEqual(".requirements-hash", host_environment.RUNTIME_HASH)


class WorkflowWiringTests(unittest.TestCase):
    """The deploy and the fleet check reach the same hosts and run the same check."""

    def test_both_workflows_collect_hosts_with_the_shared_script_and_run_the_check(self):
        for name in ("deploy.yaml", "agent-host-mcp-check.yaml"):
            text = _read(os.path.join(_REPO_ROOT, ".github", "workflows", name))
            self.assertIn("python3 tools/ci/agent_hosts.py", text, name)
            self.assertIn("./flowtree/runtime/agent/host/check-mcp.sh", text, name)


if __name__ == "__main__":
    unittest.main()
