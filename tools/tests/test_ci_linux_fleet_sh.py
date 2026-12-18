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
"""Tests for ``tools/ci/linux/fleet.sh``, the Linux host runner.

Installing needs sudo and systemd, so the install itself cannot run here.
What can: the dispatcher, the argument guards (which run before the Linux
check), the shared runner wrapper's choice of download, and the unit
template, which must carry only what ``register-unit.sh`` accepts, with the
values it pins, once every placeholder is filled.
"""

import os
import platform
import re
import shutil
import subprocess
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_FLEET = os.path.join(_REPO_ROOT, "tools", "bin", "fleet")
_LINUX_FLEET = os.path.join(_REPO_ROOT, "tools", "ci", "linux", "fleet.sh")
_TEMPLATE = os.path.join(_REPO_ROOT, "tools", "ci", "linux", "ci-runner.service")
_REGISTER = os.path.join(_REPO_ROOT, "flowtree", "runtime", "agent", "linux", "register-unit.sh")
_RUNNER = os.path.join(_REPO_ROOT, "tools", "ci", "macos", "runner.sh")


def setUpModule():
    """Refuse to run as root, where a guard that failed to fire could install."""
    if os.geteuid() == 0:
        raise unittest.SkipTest("fleet tests must not run as root")


def _run(script, *args):
    return subprocess.run(["bash", script, *args], capture_output=True, text=True, timeout=30)


class LinuxDispatchTests(unittest.TestCase):

    def test_the_entry_point_lists_the_linux_platform_and_the_role_command(self):
        result = _run(_FLEET)
        self.assertEqual(0, result.returncode)
        self.assertIn("linux", result.stdout)
        self.assertIn("install --instance deploy-agent-<server>", result.stdout)

    def test_the_entry_point_dispatches_to_the_linux_script(self):
        result = _run(_FLEET, "linux", "--help")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("tools/bin/fleet linux install", result.stdout)
        self.assertIn("deploy-agent-<server>", result.stdout)


class LinuxArgumentGuardTests(unittest.TestCase):

    def test_rejects_an_instance_that_could_escape_a_path(self):
        result = _run(_LINUX_FLEET, "install", "--instance", "../x")
        self.assertEqual(1, result.returncode)
        self.assertIn("--instance", result.stderr)

    def test_rejects_root_as_the_runner_account(self):
        result = _run(_LINUX_FLEET, "install", "--user", "root")
        self.assertEqual(1, result.returncode)
        self.assertIn("must not be root", result.stderr)

    def test_rejects_an_unknown_argument(self):
        result = _run(_LINUX_FLEET, "install", "--monitor")
        self.assertEqual(2, result.returncode)
        self.assertIn("unknown argument", result.stderr)

    @unittest.skipIf(platform.system() == "Linux", "the platform check only fires off Linux")
    def test_refuses_to_run_off_linux(self):
        result = _run(_LINUX_FLEET, "status")
        self.assertEqual(1, result.returncode)
        self.assertIn("this is the Linux host runner", result.stderr)


def _allowed(name):
    with open(_REGISTER) as f:
        match = re.search(rf'^{name}="([^"]*)"', f.read(), re.MULTILINE)
    return set(match.group(1).split())


def _rendered():
    values = {
        "UNIT_NAME": "almostrealism-ci-runner-deploy-agent-spark",
        "RUNNER_USER": "worker",
        "RUNNER_GROUP": "worker",
        "RUNNER_HOME": "/home/worker",
        "RUNNER_PATH": "/home/worker/.local/bin:/usr/lib/jvm/java-17-openjdk-arm64/bin:/usr/bin:/bin",
        "RUNNER_DIR": "/home/worker/actions-runner-deploy-agent-spark",
        "STAGE_DIR": "/home/worker/ci-runner-deploy-agent-spark",
    }
    with open(_TEMPLATE) as f:
        text = f.read()
    for key, value in values.items():
        text = text.replace(f"@{key}@", value)
    return text


def _directives(text):
    section, found = None, []
    for line in text.splitlines():
        if not line or line.startswith(("#", ";")):
            continue
        if line.startswith("["):
            section = line
            continue
        key, _, value = line.partition("=")
        found.append((section, key, value))
    return found


class UnitTemplateTests(unittest.TestCase):

    def test_every_placeholder_is_filled(self):
        self.assertNotIn("@", "\n".join(
            line for line in _rendered().splitlines() if not line.startswith("#")))

    def test_every_directive_is_one_register_unit_accepts(self):
        allowed = {
            "[Unit]": _allowed("ALLOWED_UNIT"),
            "[Service]": _allowed("ALLOWED_SERVICE"),
            "[Install]": _allowed("ALLOWED_INSTALL"),
        }
        for section, key, _ in _directives(_rendered()):
            with self.subTest(section=section, key=key):
                self.assertIn(section, allowed)
                self.assertIn(key, allowed[section])

    def test_the_pinned_values_are_the_ones_register_unit_demands(self):
        values = {}
        for _, key, value in _directives(_rendered()):
            values.setdefault(key, []).append(value)
        self.assertEqual(["true"], values["NoNewPrivileges"])
        self.assertEqual(["always"], values["Restart"])
        self.assertEqual(["30"], values["RestartSec"])
        self.assertEqual(["0"], values["StartLimitIntervalSec"])
        self.assertEqual(["simple"], values["Type"])
        self.assertEqual(["worker"], values["User"])
        self.assertTrue(values["ExecStart"][0].startswith("/bin/bash /"))

    def test_the_runner_directory_is_the_fourth_word_of_exec_start(self):
        """load_installed reads the runner directory back from that position."""
        exec_start = [v for _, k, v in _directives(_rendered()) if k == "ExecStart"][0]
        self.assertEqual("/home/worker/actions-runner-deploy-agent-spark", exec_start.split()[3])


class ShellcheckTests(unittest.TestCase):

    def test_the_linux_fleet_and_the_role_library_are_shellcheck_clean(self):
        if shutil.which("shellcheck") is None:
            self.skipTest("shellcheck is not installed on this host")
        for path in (_LINUX_FLEET, os.path.join(_REPO_ROOT, "tools", "ci", "runner-role.sh")):
            with self.subTest(script=os.path.relpath(path, _REPO_ROOT)):
                result = subprocess.run(["shellcheck", "-x", os.path.basename(path)],
                                        cwd=os.path.dirname(path), capture_output=True,
                                        text=True, timeout=120)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)


class SharedRunnerTests(unittest.TestCase):

    def test_the_runner_download_follows_the_operating_system(self):
        with open(_RUNNER) as f:
            text = f.read()
        self.assertIn('Linux)  RUNNER_OS="linux"', text)
        self.assertIn('Darwin) RUNNER_OS="osx"', text)
        self.assertIn('actions-runner-${RUNNER_OS}-${RUNNER_ARCH}-${RUNNER_VERSION}.tar.gz', text)
        self.assertIn("arm64|aarch64", text)

    def test_the_default_labels_follow_the_operating_system(self):
        """A Linux host without RUNNER_LABELS must not advertise macos."""
        with open(_RUNNER) as f:
            text = f.read()
        self.assertIn('RUNNER_LABELS="${RUNNER_LABELS:-self-hosted,${HOST_LABEL},ar-ci,ar-build}"', text)
        self.assertNotIn("self-hosted,macos,ar-ci,ar-build}", text)

    def test_the_token_never_reaches_a_curl_command_line(self):
        """``ps`` shows every argument to the jobs the runner executes."""
        with open(_RUNNER) as f:
            text = f.read()
        self.assertIsNone(re.search(r'-H\s+"Authorization: token \$\{GITHUB_PAT\}"', text))
        self.assertRegex(text, r'printf \'header = "Authorization: token %s"\\n\' "\$\{GITHUB_PAT\}"')
        self.assertIn("--config -", text)


class LinuxInstallPreflightTests(unittest.TestCase):
    """Preflight checks of ``cmd_install``, read from the script's source."""

    def setUp(self):
        with open(_LINUX_FLEET) as f:
            self.src = f.read()

    def test_a_repo_scope_without_github_repo_is_refused(self):
        self.assertIn('[ "${ENV_RUNNER_SCOPE:-repo}" = "repo" ] && [ -z "${ENV_GITHUB_REPO}" ]', self.src)
        self.assertIn("GITHUB_REPO is required when RUNNER_SCOPE=repo", self.src)

    def test_the_work_directory_is_screened_with_the_runner_directories(self):
        self.assertIn('for dir in "${STAGE_DIR}" "${RUNNER_DIR}" "${ENV_RUNNER_WORKDIR:-${RUNNER_DIR}/_work}"; do',
                      self.src)

    def test_a_failed_preflight_reports_the_env_file_it_wrote(self):
        """The role's env file is kept for the re-run, so "nothing was changed" would be false."""
        self.assertIn("wrote_env=true", self.src)
        self.assertIn('if [ "${wrote_env}" = true ]; then', self.src)


if __name__ == "__main__":
    unittest.main()
