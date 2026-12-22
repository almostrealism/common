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
import tempfile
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


def _bash(script, *args):
    return subprocess.run(["bash", "-c", "set -euo pipefail\n" + script, "_", *args],
                          capture_output=True, text=True, timeout=30)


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


class BootstrapTests(unittest.TestCase):
    """What runs before screen_system_tools: bash builtins only, so nothing unscreened runs."""

    def _help(self, cwd, script):
        result = subprocess.run(["bash", script, "--help"], cwd=cwd, capture_output=True,
                                text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.splitlines()

    def _check_help(self, lines):
        self.assertTrue(lines[0].startswith("─── Install, start, stop"), lines[0])
        self.assertIn("  tools/bin/fleet linux install   [--instance NAME] [--user worker] [--env FILE]", lines)
        self.assertEqual("also removes the unit, and leaves the stage and runner directories in place.",
                         lines[-1])
        self.assertIn("", lines)
        for line in lines:
            with self.subTest(line=line):
                self.assertFalse(line.startswith("#"), line)
        self.assertFalse(any("PATH is anchored" in line for line in lines))

    def test_help_from_a_bare_script_name(self):
        """bash fleet.sh, run from its own directory, gives BASH_SOURCE no slash to cut at."""
        self._check_help(self._help(os.path.dirname(_LINUX_FLEET), os.path.basename(_LINUX_FLEET)))

    def test_help_from_a_relative_path(self):
        self._check_help(self._help(_REPO_ROOT, os.path.relpath(_LINUX_FLEET, _REPO_ROOT)))

    def test_help_from_an_absolute_path_elsewhere(self):
        self._check_help(self._help("/", _LINUX_FLEET))

    def test_no_program_runs_before_the_screen(self):
        with open(_LINUX_FLEET) as f:
            src = f.read()
        top = src[:src.index("# ---------- Helpers ----------")]
        top = re.sub(r"^require_system_tools\(\) \{\n.*?^\}\n", "", top, flags=re.M | re.S)
        top = re.sub(r"^require_system_tools (?:[^\n]*\\\n)*[^\n]*\n", "", top, flags=re.M)
        code = "\n".join(line for line in top.splitlines()
                         if not line.lstrip().startswith("#") and not re.match(r"[A-Z_]+=\(", line))
        self.assertEqual({"cd"}, set(re.findall(r"\$\((\w+)", code)),
                         "only cd may run in a command substitution before the screen")
        for name in ("dirname", "basename", "sed", "uname", "id", "head", "cut"):
            with self.subTest(tool=name):
                self.assertIsNone(re.search(r"(^|[\s;|(&])%s\s" % name, code), name)
        self.assertIn('case "${OSTYPE:-}" in', code)
        self.assertIn('if [ "${EUID}" -eq 0 ]; then', code)

    def test_the_tools_the_script_still_runs_are_screened(self):
        """sed and id run after the screen, and the program walk runs dirname and basename."""
        with open(_LINUX_FLEET) as f:
            src = f.read()
        required = set()
        for call in re.findall(r"^require_system_tools ((?:[^\n]*\\\n)*[^\n]*)$", src, re.M):
            required.update(call.replace("\\\n", " ").split())
        for name in ("dirname", "basename", "sed", "id"):
            with self.subTest(tool=name):
                self.assertIn(name, required)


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
        "WORK_DIR": "/srv/work-deploy-agent-spark",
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

    def test_the_work_directory_is_recorded_for_the_collision_check(self):
        """Installing another instance reads this line back to find the work tree this one claims."""
        environment = [v for _, k, v in _directives(_rendered()) if k == "Environment"]
        self.assertIn("RUNNER_WORKDIR=/srv/work-deploy-agent-spark", environment)

    def test_install_fills_every_placeholder_the_template_uses(self):
        with open(_TEMPLATE) as f:
            used = set(re.findall(r"@([A-Z_]+)@", f.read()))
        with open(_LINUX_FLEET) as f:
            filled = set(re.findall(r'-e "s\|@([A-Z_]+)@\|', f.read()))
        self.assertIn("WORK_DIR", used)
        self.assertEqual(used, filled)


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

    def test_the_env_file_cannot_override_the_detected_operating_system(self):
        """A stray RUNNER_OS or HOST_LABEL in the env file must not pick the download or labels."""
        with open(_RUNNER) as f:
            text = f.read()
        match = re.search(r'^source "\$\{ENV_FILE\}"\n.*?^esac\n', text, re.M | re.S)
        self.assertIsNotNone(match, "the OS must be derived after the env file is sourced")
        expected = {"Darwin": ("osx", "macos"), "Linux": ("linux", "linux")}.get(platform.system())
        if expected is None:
            self.skipTest("runner.sh supports only macOS and Linux hosts")
        directory = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, directory, True)
        env_file = os.path.join(directory, "runner.env")
        wrong = "linux" if expected[0] == "osx" else "osx"
        with open(env_file, "w") as f:
            f.write("RUNNER_OS=%s\nHOST_LABEL=%s\n" % (wrong, wrong))
        result = _bash('ENV_FILE="$1"\n' + match.group(0) + 'echo "${RUNNER_OS} ${HOST_LABEL}"\n', env_file)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("%s %s\n" % expected, result.stdout)

    def test_a_uname_on_the_runner_path_is_never_run(self):
        """uname picks the runner build, so a planted one ahead on PATH must neither run nor decide it."""
        with open(_RUNNER) as f:
            text = f.read()
        match = re.search(r'^source "\$\{ENV_FILE\}"\n.*?^esac\n', text, re.M | re.S)
        self.assertIsNotNone(match)
        expected = {"Darwin": ("osx", "macos"), "Linux": ("linux", "linux")}.get(platform.system())
        if expected is None:
            self.skipTest("runner.sh supports only macOS and Linux hosts")
        directory = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, directory, True)
        marker = os.path.join(directory, "ran")
        planted = os.path.join(directory, "uname")
        with open(planted, "w") as f:
            f.write('#!/bin/sh\n: > "%s"\necho FreeBSD\n' % marker)
        os.chmod(planted, 0o755)
        env_file = os.path.join(directory, "runner.env")
        with open(env_file, "w") as f:
            f.write('PATH="%s:$PATH"\n' % directory)
        result = _bash('ENV_FILE="$1"\n' + match.group(0) + 'echo "${RUNNER_OS} ${HOST_LABEL} ${UNAME}"\n',
                       env_file)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(os.path.exists(marker), "the uname on PATH ran")
        os_name, label, uname = result.stdout.split()
        self.assertEqual(expected, (os_name, label))
        self.assertIn(uname, ("/usr/bin/uname", "/bin/uname"))
        self.assertNotIn("$(uname", text, "every uname in runner.sh must go through the resolved system one")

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
        self.assertIn('WORK_DIR="${ENV_RUNNER_WORKDIR:-${RUNNER_DIR}/_work}"', self.src)
        self.assertIn('for dir in "${STAGE_DIR}" "${RUNNER_DIR}" "${WORK_DIR}"; do', self.src)

    def test_the_work_directory_must_be_absolute(self):
        """A relative RUNNER_WORKDIR would be walked from / rather than from where runner.sh runs."""
        self.assertIn('for value in "${RUNNER_HOME}" "${RUNNER_DIR}" "${STAGE_DIR}" "${WORK_DIR}" "${RUNNER_PATH}"; do',
                      self.src)

    def test_an_existing_non_directory_is_refused(self):
        self.assertIn('elif sudo test -e "${dir}" && ! sudo test -d "${dir}"; then', self.src)

    def test_every_required_program_is_screened(self):
        self.assertIn('bad="$(untrusted_program "${RUNNER_USER}" "${program}" sudo)"', self.src)

    def test_nothing_on_the_runner_path_runs_before_it_is_screened(self):
        """A java planted in a writable RUNNER_PATH entry must never run as the runner."""
        install = self.src[self.src.index("cmd_install() {"):self.src.index("stage_file() {")]
        first_run = install.index("java -version 2>&1")
        self.assertEqual(1, install.count("java -version 2>&1"))
        self.assertLess(install.index('untrusted_ancestor "${RUNNER_USER}" "${dir}" sudo untrusted_target'), first_run)
        self.assertLess(install.index('untrusted_program "${RUNNER_USER}" "${program}" sudo'), first_run)
        self.assertIn('if [ "${errors}" -eq "${screened_errors}" ] && [ -z "${missing}" ]; then', install)

    def test_an_existing_runner_directory_is_scanned_for_writable_files(self):
        self.assertIn('writable="$(writable_in_tree "${RUNNER_DIR}" "${WORK_DIR}" sudo)"', self.src)

    def test_a_failed_preflight_reports_the_env_file_it_wrote(self):
        """The role's env file is kept for the re-run, so "nothing was changed" would be false."""
        self.assertIn("wrote_env=true", self.src)
        self.assertIn('if [ "${wrote_env}" = true ]; then', self.src)
