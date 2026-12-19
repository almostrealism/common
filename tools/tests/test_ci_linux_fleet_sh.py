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


def _functions(*names):
    """The definitions of the named shell functions in the Linux fleet script."""
    with open(_LINUX_FLEET) as f:
        src = f.read()
    parts = []
    for name in names:
        match = re.search(r"^%s\(\) \{\n.*?^\}\n" % re.escape(name), src, re.M | re.S)
        if match is None:
            raise AssertionError("no function %s in %s" % (name, _LINUX_FLEET))
        parts.append(match.group(0))
    return "".join(parts)


def _bash(script, *args):
    return subprocess.run(["bash", "-c", "set -euo pipefail\n" + script, "_", *args],
                          capture_output=True, text=True, timeout=30)


def _run_path_entries(value):
    """The RUNNER_PATH entries the install's preflight refuses, one per line."""
    with open(_LINUX_FLEET) as f:
        src = f.read()
    match = re.search(r"    local entry\n.*?\n    done\n", src, re.S)
    if match is None:
        raise AssertionError("no RUNNER_PATH entry check in %s" % _LINUX_FLEET)
    body = "f() {\n errors=0\n" + match.group(0) + " echo \"errors=${errors}\"\n}\nf\n"
    return _bash('RUNNER_PATH="$1"\n' + body, value)


class RequireSystemToolsTests(unittest.TestCase):
    """require_system_tools: what the script runs as the administrator comes from the system directories."""

    _SYSTEM_PATH = "/usr/bin:/bin:/usr/sbin:/sbin"

    def setUp(self):
        self.dir = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir, True)

    def _call(self, path, *names, prelude=""):
        script = _functions("require_system_tools") + prelude + 'PATH="$1"\nshift\nrequire_system_tools "$@"\necho ok\n'
        return _bash(script, path, *names)

    def test_tools_in_the_system_directories_pass(self):
        result = self._call(self._SYSTEM_PATH, "sed", "id", "uname")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("ok\n", result.stdout)

    def test_a_tool_found_only_on_the_inherited_path_is_refused(self):
        tool = os.path.join(self.dir, "ar-fleet-admin-tool")
        with open(tool, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(tool, 0o755)
        result = self._call(self._SYSTEM_PATH + ":" + self.dir, "sed", "ar-fleet-admin-tool")
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("ar-fleet-admin-tool resolves to %s" % tool, result.stderr)

    def test_a_missing_tool_is_refused(self):
        result = self._call(self._SYSTEM_PATH, "ar-fleet-no-such-tool")
        self.assertEqual(1, result.returncode)
        self.assertIn("ar-fleet-no-such-tool is not available", result.stderr)

    def test_a_shell_function_standing_in_for_a_tool_is_refused(self):
        result = self._call(self._SYSTEM_PATH, "sed", prelude="sed() { :; }\n")
        self.assertEqual(1, result.returncode)
        self.assertIn("sed resolves to sed,", result.stderr)

    def test_the_privileged_tools_are_held_to_the_system_directories(self):
        with open(_LINUX_FLEET) as f:
            src = f.read()
        required = set()
        for call in re.findall(r"^require_system_tools ((?:[^\n]*\\\n)*[^\n]*)$", src, re.M):
            required.update(call.replace("\\\n", " ").split())
        for name in ("sudo", "systemctl", "journalctl", "getent", "stat", "awk", "find", "ps"):
            with self.subTest(tool=name):
                self.assertIn(name, required)
        self.assertNotIn("curl", required)
        self.assertNotIn("jq", required)

    def test_a_path_entry_that_only_starts_like_a_system_directory_is_refused(self):
        """/usr/bin/../.. leads out of the system directories, whatever it starts with."""
        tool = os.path.join(self.dir, "ar-fleet-admin-tool")
        with open(tool, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(tool, 0o755)
        escape = "/usr/bin/../.." + self.dir
        result = self._call(self._SYSTEM_PATH + ":" + escape, "ar-fleet-admin-tool")
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("ar-fleet-admin-tool resolves to %s/ar-fleet-admin-tool" % escape, result.stderr)

    def test_the_tools_that_pass_are_recorded_for_the_screen(self):
        script = (_functions("require_system_tools") + 'PATH="$1"\nshift\nrequire_system_tools "$@"\n'
                  + 'printf "%s\\n" "${SYSTEM_TOOLS[@]}"\n')
        result = _bash(script, self._SYSTEM_PATH, "sed", "uname")
        self.assertEqual(0, result.returncode, result.stderr)
        recorded = result.stdout.split()
        self.assertEqual(2, len(recorded), recorded)
        self.assertTrue(recorded[0].endswith("/sed"), recorded)
        self.assertTrue(recorded[1].endswith("/uname"), recorded)
        for path in recorded:
            self.assertIn(os.path.dirname(path), ("/usr/bin", "/bin", "/usr/sbin", "/sbin"))

    def test_uninstall_removes_the_unit_with_a_screened_rm(self):
        """cmd_uninstall runs rm through sudo, so rm is held to the system directories too."""
        with open(_LINUX_FLEET) as f:
            src = f.read()
        required = set()
        for call in re.findall(r"^require_system_tools ((?:[^\n]*\\\n)*[^\n]*)$", src, re.M):
            required.update(call.replace("\\\n", " ").split())
        self.assertIn("sudo rm -f", _functions("cmd_uninstall"))
        self.assertIn("rm", required)

    def test_the_system_tools_are_screened_before_any_command_runs(self):
        with open(_LINUX_FLEET) as f:
            src = f.read()
        dispatch = src.index("# ---------- Dispatch ----------")
        screen = src.index("\nscreen_system_tools\n", dispatch)
        self.assertLess(screen, src.index('case "${COMMAND}" in\n    install|up', dispatch))


class SystemToolScreenTests(unittest.TestCase):
    """screen_system_tools: a system tool is also judged by every link on the way to it."""

    def setUp(self):
        if platform.system() != "Linux":
            self.skipTest("the screen uses GNU stat, and the Linux fleet runs only on Linux")
        self.dir = os.path.realpath(tempfile.mkdtemp())
        os.chmod(self.dir, 0o755)
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.helpers = _functions("untrusted_path", "untrusted_target", "untrusted_ancestor",
                                  "untrusted_program", "system_regular_file", "root_only_chain",
                                  "screen_walk_tools", "screen_system_tools")

    def _screen(self, *tools):
        script = self.helpers + 'SYSTEM_TOOLS=("$@")\nscreen_system_tools\necho ok\n'
        return _bash(script, *tools)

    def test_the_system_tools_pass(self):
        tools = [shutil.which(name, path="/usr/bin:/bin") for name in ("sed", "id", "readlink")]
        result = self._screen(*tools)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("ok\n", result.stdout)

    def test_no_recorded_tools_pass(self):
        result = self._screen()
        self.assertEqual("ok\n", result.stdout, result.stderr)

    def test_a_walk_tool_reached_through_a_link_is_refused_before_it_runs(self):
        """The walk cannot screen the programs it runs to screen, so a link among them is refused."""
        bin_dir = os.path.join(self.dir, "bin")
        os.mkdir(bin_dir)
        marker = os.path.join(self.dir, "ran")
        planted = os.path.join(self.dir, "planted")
        with open(planted, "w") as f:
            f.write('#!/bin/sh\n: > "%s"\n' % marker)
        os.chmod(planted, 0o755)
        os.symlink(planted, os.path.join(bin_dir, "stat"))
        script = (self.helpers + 'PATH="$1:$PATH"\nSYSTEM_TOOLS=()\n'
                  + 'screen_system_tools\necho ok\n')
        result = _bash(script, bin_dir)
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("%s is not a regular file directly in /usr/bin" % os.path.join(bin_dir, "stat"),
                      result.stderr)
        self.assertFalse(os.path.exists(marker))

    def test_a_link_to_a_program_another_account_could_replace_is_refused(self):
        shared = os.path.join(self.dir, "shared")
        os.mkdir(shared)
        os.chmod(shared, 0o777)
        target = os.path.join(shared, "real")
        with open(target, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(target, 0o755)
        link = os.path.join(self.dir, "tool")
        os.symlink(target, link)
        result = self._screen(shutil.which("sed", path="/usr/bin:/bin"), link)
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)
        match = re.search(r"ERROR: (.*), on the way to %s," % re.escape(link), result.stderr)
        self.assertIsNotNone(match, result.stderr)
        self.assertTrue(shared.startswith(match.group(1)), match.group(1))

    def test_a_dangling_link_is_refused(self):
        link = os.path.join(self.dir, "dangling")
        os.symlink(os.path.join(self.dir, "missing"), link)
        result = self._screen(link)
        self.assertEqual(1, result.returncode)
        self.assertIn("%s, on the way to %s" % (link, link), result.stderr)


    def _chain(self, path):
        script = self.helpers + 'root_only_chain "$(system_regular_file perl)" "$1" && echo ok\n'
        return _bash(script, path)

    def test_a_link_only_root_can_redirect_passes_the_chain(self):
        """Some distributions ship coreutils as links to one program; such a link is accepted."""
        if not os.path.islink("/bin/sh"):
            self.skipTest("/bin/sh is not a link on this host")
        result = self._chain("/bin/sh")
        self.assertEqual("ok\n", result.stdout, result.stderr)

    def test_a_link_into_a_directory_root_does_not_own_fails_the_chain(self):
        target = os.path.join(self.dir, "real")
        with open(target, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(target, 0o755)
        link = os.path.join(self.dir, "tool")
        os.symlink(target, link)
        result = self._chain(link)
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)

    def test_the_perl_that_follows_a_walk_tool_link_is_recorded_for_the_walk(self):
        """The perl run before the walk is screened by the walk afterwards, like the walk tools."""
        if not os.path.islink("/usr/bin/sh") or os.readlink("/usr/bin/sh").startswith("/"):
            self.skipTest("/usr/bin/sh is not a relative link on this host")
        perl = shutil.which("perl", path="/usr/bin:/bin")
        if perl is None:
            self.skipTest("no perl in a system directory on this host")
        script = (self.helpers
                  + 'command() { if [ "$1" = -v ] && [ "$2" = id ]; then echo /usr/bin/sh; '
                  + 'else builtin command "$@"; fi; }\n'
                  + 'SYSTEM_TOOLS=()\nscreen_walk_tools\nprintf "%s\\n" "${SYSTEM_TOOLS[@]}"\n')
        result = _bash(script)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([perl], result.stdout.splitlines())

    def test_the_perl_is_recorded_once_when_every_walk_tool_is_a_link(self):
        """Distributions whose coreutils are all links to one program still record the perl once."""
        link = None
        for directory in ("/usr/bin", "/bin"):
            for name in sorted(os.listdir(directory)):
                if os.path.islink(os.path.join(directory, name)):
                    link = os.path.join(directory, name)
                    break
            if link is not None:
                break
        if link is None:
            self.skipTest("no link in a system directory on this host")
        script = (self.helpers
                  + 'system_regular_file() { [ "$1" = perl ] && echo /usr/bin/perl; }\n'
                  + 'root_only_chain() { return 0; }\n'
                  + 'command() { if [ "$1" = -v ]; then echo "$LINK"; '
                  + 'else builtin command "$@"; fi; }\n'
                  + 'LINK="$1"\nSYSTEM_TOOLS=()\nscreen_walk_tools\nprintf "%s\\n" "${SYSTEM_TOOLS[@]}"\n')
        result = _bash(script, link)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["/usr/bin/perl"], result.stdout.splitlines())

    def test_no_perl_is_recorded_when_every_walk_tool_is_a_regular_file(self):
        for name in ("id", "dirname", "basename", "readlink", "stat", "ls", "cut", "bash"):
            path = shutil.which(name, path="/usr/bin:/bin")
            if path is None or os.path.islink(path):
                self.skipTest("%s is not a regular file in a system directory on this host" % name)
        script = self.helpers + 'SYSTEM_TOOLS=()\nscreen_walk_tools\necho "count=${#SYSTEM_TOOLS[@]}"\n'
        result = _bash(script)
        self.assertEqual("count=0\n", result.stdout, result.stderr)

    def test_a_dangling_link_fails_the_chain(self):
        result = self._chain("/usr/bin/" + os.path.basename(self.dir) + "-missing")
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)


class RunnerPathEntryTests(unittest.TestCase):
    """systemd resolves a relative or empty PATH entry from the stage directory."""

    def test_absolute_entries_pass(self):
        result = _run_path_entries("/usr/local/bin:/usr/bin:/bin")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_a_relative_entry_is_refused(self):
        result = _run_path_entries("tools:/usr/bin")
        self.assertEqual("errors=1\n", result.stdout)
        self.assertIn("RUNNER_PATH entry 'tools'", result.stderr)

    def test_an_empty_entry_is_refused_wherever_it_is(self):
        for value in ("/usr/bin::/bin", ":/usr/bin", "/usr/bin:"):
            with self.subTest(value=value):
                result = _run_path_entries(value)
                self.assertEqual("errors=1\n", result.stdout)
                self.assertIn("RUNNER_PATH entry ''", result.stderr)


class TrustHelperTests(unittest.TestCase):
    """untrusted_path, untrusted_target and untrusted_program on a scratch tree."""

    _HELPERS = None

    def setUp(self):
        if platform.system() != "Linux":
            self.skipTest("the helpers use GNU stat, and the Linux fleet runs only on Linux")
        if TrustHelperTests._HELPERS is None:
            TrustHelperTests._HELPERS = _functions(
                "untrusted_path", "untrusted_target", "untrusted_ancestor", "untrusted_program")
        self.dir = os.path.realpath(tempfile.mkdtemp())
        os.chmod(self.dir, 0o755)
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.user = subprocess.run(["id", "-un"], capture_output=True, text=True, check=True).stdout.strip()

    def _call(self, function, path):
        result = _bash(self._HELPERS + '%s "$1" "$2"\n' % function, self.user, path)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.strip()

    def _program(self, name, mode=0o755):
        path = os.path.join(self.dir, name)
        with open(path, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(path, mode)
        return path

    def test_a_file_only_its_owner_can_write_passes(self):
        path = self._program("tool")
        self.assertEqual("", self._call("untrusted_path", path))
        self.assertEqual("", self._call("untrusted_target", path))

    def test_a_group_writable_file_is_reported(self):
        path = self._program("tool", 0o775)
        self.assertEqual(path, self._call("untrusted_path", path))
        self.assertEqual(path, self._call("untrusted_target", path))

    def test_a_symlink_is_refused_by_path_and_judged_by_its_target(self):
        target = self._program("real")
        link = os.path.join(self.dir, "link")
        os.symlink(target, link)
        self.assertEqual(link, self._call("untrusted_path", link))
        self.assertEqual("", self._call("untrusted_target", link))
        os.chmod(target, 0o777)
        self.assertEqual(link, self._call("untrusted_target", link))

    def test_a_safe_program_adds_nothing_to_its_directory_walk(self):
        path = self._program("tool")
        self.assertEqual(self._call("untrusted_ancestor", self.dir), self._call("untrusted_program", path))

    def test_a_link_to_a_writable_program_is_reported(self):
        """The search path can be trusted while what it links to is not."""
        writable = os.path.join(self.dir, "shared")
        os.mkdir(writable)
        os.chmod(writable, 0o777)
        target = os.path.join(writable, "real")
        with open(target, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(target, 0o755)
        link = os.path.join(self.dir, "tool")
        os.symlink(target, link)
        bad = self._call("untrusted_program", link)
        self.assertNotEqual("", bad)
        self.assertTrue(writable.startswith(bad), bad)

    def test_a_program_whose_links_cannot_be_followed_is_reported(self):
        dangling = os.path.join(self.dir, "dangling")
        os.symlink(os.path.join(self.dir, "missing"), dangling)
        self.assertEqual(dangling, self._call("untrusted_program", dangling))

    def test_the_default_system_path_passes_the_runner_path_screen(self):
        """On Ubuntu /bin and /sbin are links to usr/bin and usr/sbin, which the screen must accept."""
        with open(_LINUX_FLEET) as f:
            src = f.read()
        match = re.search(r"    local dir real\n.*?\n    done\n", src, re.S)
        self.assertIsNotNone(match, "no RUNNER_PATH directory screen in %s" % _LINUX_FLEET)
        script = (self._HELPERS + 'sudo() { "$@"; }\nf() {\n RUNNER_USER="$1"; RUNNER_PATH="$2"; errors=0\n'
                  + match.group(0) + ' echo "errors=${errors}"\n}\nf "$1" "$2"\n')
        result = _bash(script, self.user, "/usr/bin:/bin:/usr/sbin:/sbin")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)
        loop = os.path.join(self.dir, "loop")
        os.symlink(loop, loop)
        self.assertEqual(loop, self._call("untrusted_program", loop))


class ProgramWalkNewlineTests(unittest.TestCase):
    """untrusted_program refuses a newline anywhere on its walk.

    The walk passes its hops back one per line, so a newline in a name would
    split it into paths that were never the ones screened. untrusted_ancestor
    is stubbed to pass every hop and log it, so each case shows what the walk
    itself does on any OS: only the refusal can make it report anything.
    """

    def setUp(self):
        self.dir = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.log = os.path.join(self.dir, "hops.log")

    def _call(self, path):
        stub = 'untrusted_ancestor() {\n printf "%s\\0" "$2" >> "$LOG"\n}\n'
        script = stub + _functions("untrusted_program") + 'LOG="$2"\nuntrusted_program "$(id -un)" "$1"\n'
        result = _bash(script, path, self.log)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def _hops(self):
        if not os.path.exists(self.log):
            return []
        with open(self.log) as f:
            return [hop for hop in f.read().split("\0") if hop]

    def _program(self, name, directory=None):
        path = os.path.join(directory or self.dir, name)
        with open(path, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(path, 0o777)
        return path

    def test_a_plain_program_and_its_link_pass_with_every_hop_screened(self):
        target = self._program("real")
        link = os.path.join(self.dir, "tool")
        os.symlink("real", link)
        self.assertEqual("", self._call(link))
        self.assertEqual([link, target], self._hops())

    def test_a_program_with_a_newline_inside_its_name_is_reported(self):
        path = self._program("tool\nwith-newline")
        self.assertEqual(path + "\n", self._call(path))
        self.assertEqual([], self._hops())

    def test_a_program_whose_name_ends_in_a_newline_is_reported(self):
        self._program("tool")
        path = self._program("tool\n")
        self.assertEqual(path + "\n", self._call(path))
        self.assertEqual([], self._hops())

    def test_a_program_in_a_directory_with_a_newline_in_its_name_is_reported(self):
        directory = os.path.join(self.dir, "bin\n")
        os.mkdir(directory)
        path = self._program("tool", directory)
        self.assertEqual(path + "\n", self._call(path))

    def test_a_link_to_a_target_ending_in_a_newline_is_reported_not_read_as_its_neighbour(self):
        """readlink's output loses a trailing newline; the walk must not then screen the file without it."""
        self._program("real")
        self._program("real\n")
        link = os.path.join(self.dir, "tool")
        os.symlink("real\n", link)
        out = self._call(link)
        self.assertEqual([], self._hops())
        self.assertEqual(link + "\n", out)
        self.assertNotIn(os.path.join(self.dir, "real"), self._hops())

    def test_a_link_to_a_target_with_a_newline_inside_it_is_reported(self):
        self._program("evil\nname")
        link = os.path.join(self.dir, "tool")
        os.symlink(os.path.join(self.dir, "evil\nname"), link)
        self.assertEqual(link + "\n", self._call(link))


class JdkMajorTests(unittest.TestCase):
    """jdk_major reads the major version from the first line of ``java -version``."""

    def _major(self, line):
        result = _bash(_functions("jdk_major") + 'jdk_major "$1"\n', line)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.strip()

    def test_an_openjdk_banner(self):
        self.assertEqual("17", self._major('openjdk version "17.0.9" 2023-10-17'))

    def test_a_major_only_version(self):
        self.assertEqual("21", self._major('openjdk version "21" 2023-09-19'))

    def test_a_line_naming_no_version_gives_nothing(self):
        for line in ("", "bash: java: command not found", 'openjdk version "x"'):
            with self.subTest(line=line):
                self.assertEqual("", self._major(line))


class WritableTreeTests(unittest.TestCase):
    """writable_in_tree on a scratch runner directory."""

    def setUp(self):
        self.dir = os.path.realpath(tempfile.mkdtemp())
        os.chmod(self.dir, 0o755)
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.work = os.path.join(self.dir, "_work")
        os.makedirs(os.path.join(self.dir, "bin"))
        os.mkdir(self.work)
        for d in (os.path.join(self.dir, "bin"), self.work):
            os.chmod(d, 0o755)
        self.run_sh = os.path.join(self.dir, "bin", "run.sh")
        with open(self.run_sh, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(self.run_sh, 0o755)

    def _scan(self, root=None):
        result = _bash(_functions("writable_in_tree") + 'writable_in_tree "$1" "$2"\n',
                       root or self.dir, self.work)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def test_a_tree_only_its_owner_can_write_passes(self):
        self.assertEqual("", self._scan())

    def test_a_group_writable_file_is_reported(self):
        os.chmod(self.run_sh, 0o775)
        self.assertEqual(self.run_sh, self._scan())

    def test_a_world_writable_directory_is_reported(self):
        os.chmod(os.path.join(self.dir, "bin"), 0o757)
        self.assertEqual(os.path.join(self.dir, "bin"), self._scan())

    def test_the_job_work_tree_is_not_scanned(self):
        shared = os.path.join(self.work, "checkout")
        os.mkdir(shared)
        os.chmod(shared, 0o777)
        self.assertEqual("", self._scan())

    def test_a_link_to_a_writable_file_outside_the_tree_is_skipped(self):
        """The link's own mode means nothing; its target is outside what the service runs."""
        outside = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, outside, True)
        target = os.path.join(outside, "shared")
        with open(target, "w") as f:
            f.write("")
        os.chmod(target, 0o666)
        os.symlink(target, os.path.join(self.dir, "bin", "link"))
        self.assertEqual("", self._scan())

    def test_a_tree_that_cannot_be_scanned_is_reported(self):
        missing = os.path.join(self.dir, "missing")
        self.assertEqual(missing, self._scan(missing).strip())

    def test_a_file_with_an_acl_is_reported(self):
        if platform.system() != "Linux" or shutil.which("setfacl") is None:
            self.skipTest("needs setfacl on Linux")
        acl = subprocess.run(["setfacl", "-m", "u:root:rw", self.run_sh], capture_output=True, text=True)
        if acl.returncode != 0:
            self.skipTest("this filesystem does not take ACLs: " + acl.stderr)
        found = self._scan()
        self.assertTrue(found.rstrip().endswith(self.run_sh), found)
        self.assertEqual("+", found[10])

    def test_an_acl_is_named_before_the_group_bits_its_mask_sets(self):
        """An ACL entry turns the group bits into its mask, so the file also looks group-writable.

        A stand-in ``ls`` reports an ACL on every file, as a host with ACLs would.
        """
        os.chmod(self.run_sh, 0o775)
        bin_dir = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, bin_dir, True)
        with open(os.path.join(bin_dir, "ls"), "w") as f:
            f.write('#!/bin/sh\nshift\nfor f in "$@"; do printf -- "-rwxrwxr-x+ 1 u g 0 Jan  1 00:00 %s\\n" "$f"; done\n')
        os.chmod(os.path.join(bin_dir, "ls"), 0o755)
        result = _bash(_functions("writable_in_tree") + 'PATH="$3:$PATH"\nwritable_in_tree "$1" "$2"\n',
                       self.dir, self.work, bin_dir)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("+", result.stdout[10], result.stdout)


class LinkInTreeTests(unittest.TestCase):
    """untrusted_link_in_tree: a link in the runner tree is judged by where it leads."""

    def setUp(self):
        self.dir = os.path.realpath(tempfile.mkdtemp())
        os.chmod(self.dir, 0o755)
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.work = os.path.join(self.dir, "_work")
        os.makedirs(os.path.join(self.dir, "bin"))
        os.mkdir(self.work)
        self.run_sh = os.path.join(self.dir, "bin", "run.sh")
        with open(self.run_sh, "w") as f:
            f.write("#!/bin/sh\n")

    def _stubbed(self, screen, root=None):
        """Runs the scan with untrusted_program stubbed: it logs each path and echoes SCREEN for a link named bad*."""
        log = os.path.join(self.dir, "calls")
        stub = ('untrusted_program() {\n printf "%s|%s|%s\\n" "$1" "$2" "${3:-}" >> "$LOG"\n'
                ' case "${2##*/}" in bad*) printf "%s" "$SCREEN" ;; esac\n}\n')
        script = (stub + _functions("untrusted_link_in_tree")
                  + 'LOG="$3"\nSCREEN="$4"\nuntrusted_link_in_tree runner "$1" "$2"\n')
        result = _bash(script, root or self.dir, self.work, log, screen)
        calls = []
        if os.path.exists(log):
            with open(log) as f:
                calls = f.read().splitlines()
        return result, calls

    def test_a_tree_without_links_screens_nothing(self):
        result, calls = self._stubbed("/opt/shared")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("", result.stdout)
        self.assertEqual([], calls)

    def test_every_link_is_screened_for_the_runner(self):
        os.symlink(self.run_sh, os.path.join(self.dir, "run.sh"))
        os.symlink("bin/run.sh", os.path.join(self.dir, "config.sh"))
        result, calls = self._stubbed("/opt/shared")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("", result.stdout)
        self.assertEqual(sorted(["runner|%s/run.sh|" % self.dir, "runner|%s/config.sh|" % self.dir]),
                         sorted(calls))

    def test_a_link_whose_target_fails_the_screen_is_reported(self):
        os.symlink(self.run_sh, os.path.join(self.dir, "bin", "bad-config.sh"))
        result, _ = self._stubbed("/opt/shared")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("/opt/shared\n", result.stdout)

    def test_links_in_the_job_work_tree_are_not_screened(self):
        os.symlink("/nonexistent", os.path.join(self.work, "bad-checkout-link"))
        result, calls = self._stubbed("/opt/shared")
        self.assertEqual("", result.stdout, result.stderr)
        self.assertEqual([], calls)

    def test_a_link_with_a_newline_in_its_name_is_screened_whole(self):
        name = os.path.join(self.dir, "bad\nrun.sh")
        os.symlink(self.run_sh, name)
        result, _ = self._stubbed("/opt/shared")
        self.assertEqual("/opt/shared\n", result.stdout, result.stderr)

    def test_a_tree_that_cannot_be_scanned_is_reported(self):
        missing = os.path.join(self.dir, "missing")
        result, _ = self._stubbed("", root=missing)
        self.assertEqual(missing + "\n", result.stdout, result.stderr)

    def test_a_link_to_a_file_another_account_could_replace_is_reported(self):
        """The real screen, unstubbed: the link's target sits in a world-writable directory."""
        if platform.system() != "Linux":
            self.skipTest("the screen uses GNU stat, and the Linux fleet runs only on Linux")
        shared = os.path.join(self.dir, "shared")
        os.mkdir(shared)
        os.chmod(shared, 0o777)
        target = os.path.join(shared, "Runner.Listener")
        with open(target, "w") as f:
            f.write("#!/bin/sh\n")
        os.symlink(target, os.path.join(self.dir, "bin", "Runner.Listener"))
        script = (_functions("untrusted_path", "untrusted_target", "untrusted_ancestor", "untrusted_program",
                             "untrusted_link_in_tree")
                  + 'untrusted_link_in_tree "$(id -un)" "$1" "$2"\n')
        result = _bash(script, self.dir, self.work)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(result.stdout.strip(), "a link into a world-writable directory must be reported")
        self.assertTrue(shared.startswith(result.stdout.strip()), result.stdout)

    def test_install_screens_the_links_of_the_runner_tree(self):
        with open(_LINUX_FLEET) as f:
            src = f.read()
        self.assertIn('link_bad="$(untrusted_link_in_tree "${RUNNER_USER}" "${RUNNER_DIR}" "${WORK_DIR}" sudo)"',
                      src)
        install = _functions("cmd_install")
        self.assertLess(install.index("untrusted_link_in_tree"), install.index('if [ "${errors}" -gt 0 ]; then'),
                        "the link screen must count toward the errors that stop the install")


def _work_dir_overlap(runner_dir, work_dir):
    """Runs the install's check that the work tree does not hold the runner directory."""
    with open(_LINUX_FLEET) as f:
        src = f.read()
    match = re.search(r"    local work_real\n.*?\n    esac\n", src, re.S)
    if match is None:
        raise AssertionError("no work directory overlap check in %s" % _LINUX_FLEET)
    body = "f() {\n errors=0\n" + match.group(0) + " echo \"errors=${errors}\"\n}\nf\n"
    return _bash(_functions("resolved_path") + 'RUNNER_DIR="$1"\nWORK_DIR="$2"\n' + body, runner_dir, work_dir)


class WorkDirOverlapTests(unittest.TestCase):
    """The runner tree scan prunes the work tree, so the work tree must not hold the runner."""

    def test_the_default_work_tree_inside_the_runner_passes(self):
        result = _work_dir_overlap("/home/r/actions-runner", "/home/r/actions-runner/_work")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_a_separate_work_tree_passes(self):
        result = _work_dir_overlap("/home/r/actions-runner", "/home/r/actions-runner-work")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_the_runner_directory_itself_is_refused(self):
        for work in ("/home/r/actions-runner", "/home/r/actions-runner/", "/home/r/./actions-runner"):
            with self.subTest(work=work):
                result = _work_dir_overlap("/home/r/actions-runner", work)
                self.assertEqual("errors=1\n", result.stdout)
                self.assertIn("must not be /home/r/actions-runner", result.stderr)

    def test_a_directory_above_the_runner_is_refused(self):
        for work in ("/home/r", "/"):
            with self.subTest(work=work):
                result = _work_dir_overlap("/home/r/actions-runner", work)
                self.assertEqual("errors=1\n", result.stdout)


class ResolvedPathTests(unittest.TestCase):
    """resolved_path is GNU ``realpath -m`` done with bash builtins, on any host."""

    def setUp(self):
        self.dir = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.dir, True)

    def _resolve(self, path, env_path=None):
        script = _functions("resolved_path") + 'resolved_path "$1"\n'
        if env_path is not None:
            script = 'PATH="%s"\n' % env_path + script
        result = _bash(script, path)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def test_a_missing_path_is_normalised_lexically(self):
        cases = (("/nonexistent-a/b/c", "/nonexistent-a/b/c"),
                 ("/nonexistent-a/./b/", "/nonexistent-a/b"),
                 ("/nonexistent-a//b/../c", "/nonexistent-a/c"),
                 ("/nonexistent-a/..", "/"),
                 ("/..", "/"),
                 ("/", "/"),
                 ("//", "/"))
        for path, expected in cases:
            with self.subTest(path=path):
                self.assertEqual(expected + "\n", self._resolve(path))

    def test_an_existing_link_is_replaced_by_where_it_leads(self):
        target = os.path.join(self.dir, "real")
        os.mkdir(target)
        os.symlink(target, os.path.join(self.dir, "link"))
        self.assertEqual(target + "/later/x\n", self._resolve(self.dir + "/link/later/x"))
        self.assertEqual(self.dir + "/other\n", self._resolve(self.dir + "/link/../other"))

    def test_it_runs_no_program_from_path(self):
        """Nothing it needs comes from PATH, so an empty PATH changes nothing."""
        os.mkdir(os.path.join(self.dir, "d"))
        self.assertEqual(self.dir + "/d/new\n", self._resolve(self.dir + "/./d/new/", env_path=""))


class WithSystemDirsTests(unittest.TestCase):
    """with_system_dirs keeps the commands runner.sh runs by name on a custom RUNNER_PATH."""

    _DEFAULT = "/home/worker/.local/bin:/usr/lib/jvm/java-17-openjdk-amd64/bin:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"

    def _with(self, search):
        result = _bash(_functions("with_system_dirs") + 'with_system_dirs "$1"\n', search)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def test_the_default_path_comes_back_unchanged(self):
        self.assertEqual(self._DEFAULT + "\n", self._with(self._DEFAULT))

    def test_a_path_of_job_tools_alone_gains_every_system_directory_after_them(self):
        self.assertEqual("/opt/jdk/bin:/opt/maven/bin:/usr/bin:/bin:/usr/sbin:/sbin\n",
                         self._with("/opt/jdk/bin:/opt/maven/bin"))

    def test_only_the_missing_directories_are_appended(self):
        self.assertEqual("/sbin:/opt/tools:/bin:/usr/bin:/usr/sbin\n", self._with("/sbin:/opt/tools:/bin"))

    def test_a_directory_that_only_starts_like_a_system_one_does_not_count(self):
        self.assertEqual("/usr/bin2:/usr/bin/x:/usr/bin:/bin:/usr/sbin:/sbin\n",
                         self._with("/usr/bin2:/usr/bin/x"))

    def test_an_empty_entry_survives_for_the_entry_check_to_refuse(self):
        widened = self._with("/opt/jdk/bin:").strip()
        result = _run_path_entries(widened)
        self.assertEqual("errors=1\n", result.stdout)
        self.assertIn("RUNNER_PATH entry ''", result.stderr)

    def test_install_widens_the_runner_path_it_screens_and_renders(self):
        with open(_LINUX_FLEET) as f:
            src = f.read()
        install = src[src.index("cmd_install() {"):src.index("stage_file() {")]
        assigned = install.index('RUNNER_PATH="$(with_system_dirs \\')
        self.assertLess(assigned, install.index('local entry\n'))
        self.assertLess(assigned, install.index('-e "s|@RUNNER_PATH@|${RUNNER_PATH}|g"'))


def _array(name):
    """The words of the bash array NAME assigned in the Linux fleet script."""
    with open(_LINUX_FLEET) as f:
        match = re.search(r"^%s=\(([^)]*)\)$" % re.escape(name), f.read(), re.M)
    if match is None:
        raise AssertionError("no array %s in %s" % (name, _LINUX_FLEET))
    return match.group(1).split()


class RunnerHelperScreenTests(unittest.TestCase):
    """The system commands the staged scripts run are required and screened like the job tools."""

    def setUp(self):
        with open(_LINUX_FLEET) as f:
            src = f.read()
        self.install = src[src.index("cmd_install() {"):src.index("stage_file() {")]
        self.src = src

    def test_the_helpers_include_what_the_runner_and_watcher_run_first(self):
        helpers = set(_array("RUNNER_HELPERS"))
        for name in ("dirname", "uname", "sed", "head", "tail", "tar", "rm", "mkdir", "hostname",
                     "ps", "awk", "tr", "sleep", "renice"):
            with self.subTest(tool=name):
                self.assertIn(name, helpers)

    def test_the_helpers_are_looked_up_and_screened_with_the_job_tools(self):
        lookups = re.findall(r'_ "\$\{REQUIRED_TOOLS\[@\]\}" "\$\{RUNNER_HELPERS\[@\]\}"', self.install)
        self.assertEqual(2, len(lookups), "both the missing-tool check and the program screen must name them")
        screen = self.install.index('bad="$(untrusted_program "${RUNNER_USER}" "${program}" sudo)"')
        self.assertLess(self.install.rindex('"${RUNNER_HELPERS[@]}"'), screen)

    def test_the_program_walk_runs_only_system_tools(self):
        """untrusted_program runs dirname, basename and readlink as the administrator."""
        required = set()
        for call in re.findall(r"^require_system_tools ((?:[^\n]*\\\n)*[^\n]*)$", self.src, re.M):
            required.update(call.replace("\\\n", " ").split())
        for name in ("readlink", "dirname", "basename"):
            with self.subTest(tool=name):
                self.assertIn(name, required)
        first_walk = self.src.index('untrusted_program "$(id -un)"')
        self.assertLess(self.src.index("hostname env sleep readlink"), self.src.index("cmd_install() {"))
        self.assertLess(self.src.index("hostname env sleep readlink"), first_walk)


def _program_screen(runner_path, screened_log):
    """Runs the install's program screen for java with sudo run in place and untrusted_program logging each path."""
    with open(_LINUX_FLEET) as f:
        src = f.read()
    match = re.search(r"    local programs program\n.*?\nEOF\n", src, re.S)
    if match is None:
        raise AssertionError("no program screen in %s" % _LINUX_FLEET)
    stubs = ('sudo() { shift 2; "$@"; }\n'
             'untrusted_program() { printf "%s\\0" "$2" >> "${SCREENED_LOG}"; }\n')
    body = ("f() {\n errors=0\n REQUIRED_TOOLS=(java)\n RUNNER_HELPERS=()\n ENV_JAVA_HOME=\n"
            " RUNNER_USER=me\n RUNNER_HOME=/nonexistent\n"
            + match.group(0) + " echo \"errors=${errors}\"\n}\nf\n")
    return _bash('RUNNER_PATH="$1"\nSCREENED_LOG="$2"\n' + stubs + body, runner_path, screened_log)


class ProgramScreenTransportTests(unittest.TestCase):
    """The programs found on the service PATH reach untrusted_program whole, or are refused."""

    def _screen(self, directory_name):
        root = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, root, True)
        directory = os.path.join(root, directory_name)
        os.mkdir(directory)
        java = os.path.join(directory, "java")
        with open(java, "w") as f:
            f.write("#!/bin/sh\n")
        os.chmod(java, 0o755)
        log = os.path.join(root, "screened")
        result = _program_screen(directory, log)
        screened = []
        if os.path.exists(log):
            with open(log) as f:
                screened = [p for p in f.read().split("\0") if p]
        return result, java, screened

    def test_a_plain_path_is_screened_whole(self):
        result, java, screened = self._screen("bin")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("errors=0\n", result.stdout)
        self.assertEqual([java], screened)

    def test_a_path_holding_a_newline_is_refused_not_split(self):
        result, java, screened = self._screen("a\nb")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("errors=1\n", result.stdout)
        self.assertIn("the path to java on me's service PATH holds a newline", result.stderr)
        self.assertEqual([], screened)

    def test_a_directory_ending_in_a_newline_is_refused(self):
        result, java, screened = self._screen("bin\n")
        self.assertEqual("errors=1\n", result.stdout)
        self.assertIn("holds a newline", result.stderr)
        self.assertEqual([], screened)


def _java_home_form(value):
    """Runs the install's check of the JAVA_HOME an env file sets."""
    with open(_LINUX_FLEET) as f:
        src = f.read()
    match = re.search(r'    case "\$\{ENV_JAVA_HOME\}" in\n.*?\n    esac\n', src, re.S)
    if match is None:
        raise AssertionError("no JAVA_HOME form check in %s" % _LINUX_FLEET)
    body = "f() {\n errors=0\n" + match.group(0) + " echo \"errors=${errors}\"\n}\nf\n"
    return _bash('ENV_JAVA_HOME="$1"\n' + body, value)


class JavaHomeTests(unittest.TestCase):
    """A JAVA_HOME in the env file names a java runner.sh runs; install holds it to the PATH tools' standard."""

    def test_unset_and_plain_absolute_values_pass(self):
        for value in ("", "/usr/lib/jvm/java-17-openjdk-amd64", "/opt/jdk-17.0.9+9"):
            with self.subTest(value=value):
                self.assertEqual("errors=0\n", _java_home_form(value).stdout)

    def test_relative_and_unusual_values_are_refused(self):
        for value in ("usr/lib/jvm/jdk", "./jdk", "/opt/my jdk", "/opt/jdk$(id)", "/opt/jdk:x"):
            with self.subTest(value=value):
                result = _java_home_form(value)
                self.assertEqual("errors=1\n", result.stdout)
                self.assertIn("JAVA_HOME '%s'" % value, result.stderr)

    def test_read_env_reads_it_from_the_env_file(self):
        directory = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, directory, True)
        env_file = os.path.join(directory, "runner.env")
        script = _functions("read_env") + 'RUNNER_HOME=/nonexistent\nread_env "$1"\nprintf "[%s]" "${ENV_JAVA_HOME}"\n'
        for content, expected in (("JAVA_HOME=/opt/jdk-17\n", "[/opt/jdk-17]"), ("RUNNER_NAME=x\n", "[]")):
            with self.subTest(content=content):
                with open(env_file, "w") as f:
                    f.write(content)
                result = _bash(script, env_file)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(expected, result.stdout)

    def test_its_java_is_screened_and_version_checked_only_after_the_screens(self):
        with open(_LINUX_FLEET) as f:
            src = f.read()
        install = src[src.index("cmd_install() {"):src.index("stage_file() {")]
        form = install.index('case "${ENV_JAVA_HOME}" in')
        appended = install.index('${ENV_JAVA_HOME}/bin/java"')
        screen = install.index('bad="$(untrusted_program "${RUNNER_USER}" "${program}" sudo)"')
        gate = install.index('if [ "${errors}" -eq "${screened_errors}" ] && [ -z "${missing}" ]; then')
        run = install.index('"$1/bin/java" -version')
        self.assertLess(install.index('local screened_errors="${errors}"'), form)
        self.assertLess(form, gate)
        self.assertLess(appended, screen)
        self.assertLess(gate, run)


class GithubStatusTests(unittest.TestCase):
    """github_status with stand-in jq and curl, and untrusted_program stubbed to echo SCREEN."""

    def _status(self, screen, screened=None):
        """SCREEN is echoed for every program, or only for the one whose name is SCREENED."""
        tmp = os.path.realpath(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, tmp, True)
        with open(os.path.join(tmp, "curl"), "w") as f:
            f.write('#!/bin/sh\ncat > "%s/curl-config"\necho "{}"\n' % tmp)
        with open(os.path.join(tmp, "jq"), "w") as f:
            f.write('#!/bin/sh\ntouch "%s/jq-ran"\ncat >/dev/null 2>&1 || true\necho online\n' % tmp)
        for name in ("curl", "jq"):
            os.chmod(os.path.join(tmp, name), 0o755)
        match = f'"$2" = "{tmp}/{screened}"' if screened else "true"
        script = (f'untrusted_program() {{ if [ {match} ]; then printf "%s" "{screen}"; fi; }}\n'
                  + _functions("github_status")
                  + 'PATH="$1:$PATH" API_BASE=https://api.github.com/repos/o/r ENV_RUNNER_NAME=r '
                    'ENV_GITHUB_PAT=ghp_secret github_status\n')
        return _bash(script, tmp), tmp

    def test_a_trusted_curl_gets_the_token_on_stdin(self):
        result, tmp = self._status("")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("online", result.stdout.strip())
        with open(os.path.join(tmp, "curl-config")) as f:
            self.assertIn("ghp_secret", f.read())

    def test_a_curl_another_account_could_replace_never_sees_the_token(self):
        result, tmp = self._status("/opt/shared")
        self.assertEqual(1, result.returncode)
        self.assertIn("/opt/shared", result.stderr)
        self.assertFalse(os.path.exists(os.path.join(tmp, "curl-config")))

    def test_a_jq_another_account_could_replace_is_never_run(self):
        """jq decides whether the answer says online, so it is screened like curl."""
        result, tmp = self._status("/opt/shared", screened="jq")
        self.assertEqual(1, result.returncode)
        self.assertIn("/opt/shared", result.stderr)
        self.assertIn(os.path.join(tmp, "jq"), result.stderr)
        self.assertFalse(os.path.exists(os.path.join(tmp, "jq-ran")))
        self.assertFalse(os.path.exists(os.path.join(tmp, "curl-config")))

    def test_the_refused_program_is_the_one_named(self):
        result, tmp = self._status("/opt/shared", screened="curl")
        self.assertEqual(1, result.returncode)
        self.assertIn(os.path.join(tmp, "curl"), result.stderr)


class WaitOnlineTests(unittest.TestCase):
    """wait_online with github_status, sleep, sudo and exit stubbed."""

    def _wait(self, status_body):
        script = ("github_status() { " + status_body + " }\n"
                  "sleep() { :; }\nsudo() { echo \"sudo $*\"; }\n"
                  + _functions("wait_online")
                  + "ENV_RUNNER_NAME=r UNIT_NAME=u ONLINE_TIMEOUT_SECONDS=10 wait_online\n")
        return _bash(script)

    def test_an_online_runner_returns_at_once(self):
        result = self._wait('echo "online false [x]";')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("online false [x]", result.stdout)
        self.assertNotIn("disable", result.stdout)

    def test_a_runner_that_stays_offline_reports_the_timeout(self):
        result = self._wait('echo "offline false [x]";')
        self.assertEqual(1, result.returncode)
        self.assertIn("is not online in GitHub after 10s", result.stderr)
        self.assertIn("sudo systemctl disable --now u.service", result.stdout)

    def test_an_untrusted_program_is_not_reported_as_a_timeout(self):
        result = self._wait("return 1;")
        self.assertEqual(1, result.returncode)
        self.assertIn("could not be checked in GitHub", result.stderr)
        self.assertNotIn("after 10s", result.stderr)
        self.assertIn("sudo systemctl disable --now u.service", result.stdout)


def _claimed_directories(unit_dir, runner_dir, work_dir, installed="almostrealism-ci-runner-me.service",
                         stage_dir="/home/r/ci-runner-me"):
    """Runs the install's check that no other installed unit uses this unit's directories."""
    with open(_LINUX_FLEET) as f:
        src = f.read()
    match = re.search(r"    local other_unit other_dir other_stage other_work claimed mine hint\n.*?\n    done\n"
                      r"(?=    # systemd runs the service)", src, re.S)
    if match is None:
        raise AssertionError("no claimed directory check in %s" % _LINUX_FLEET)
    body = "f() {\n errors=0\n" + match.group(0) + " echo \"errors=${errors}\"\n}\nf\n"
    return _bash(_functions("unit_value", "resolved_path", "paths_overlap")
                 + 'UNIT_DIR="$1"\nUNIT_BASE=almostrealism-ci-runner\n'
                 + 'INSTALLED_UNIT="$1/$4"\nRUNNER_DIR="$2"\nWORK_DIR="$3"\nSTAGE_DIR="$5"\n' + body,
                 unit_dir, runner_dir, work_dir, installed, stage_dir)


class ClaimedDirectoryTests(unittest.TestCase):
    """Two installed units must not share a runner or work directory."""

    def setUp(self):
        self.units = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.units, True)

    def _unit(self, name, runner_dir, stage_dir=None, work_dir=None):
        with open(os.path.join(self.units, name), "w") as f:
            f.write("[Service]\n")
            f.write("Environment=HOME=/home/r\n")
            if work_dir is not None:
                f.write("Environment=RUNNER_WORKDIR=%s\n" % work_dir)
            if stage_dir is not None:
                f.write("WorkingDirectory=%s\n" % stage_dir)
            f.write("ExecStart=/bin/bash /s/bin/runner.sh /s/runner.env %s\n" % runner_dir)

    def test_a_custom_work_directory_another_unit_records_is_refused(self):
        """A custom RUNNER_WORKDIR lives outside the other runner's directory, so only its unit names it."""
        for mine_dir, mine_work in (("/home/r/actions-runner-me", "/srv/work-b"),
                                    ("/srv/work-b/", "/srv/work-me"),
                                    ("/home/r/actions-runner-me", "/srv/./work-b")):
            with self.subTest(runner_dir=mine_dir, work_dir=mine_work):
                self._unit("almostrealism-ci-runner-b.service", "/home/r/actions-runner-b", work_dir="/srv/work-b")
                result = _claimed_directories(self.units, mine_dir, mine_work)
                self.assertEqual("errors=1\n", result.stdout, result.stderr)
                self.assertIn("as /srv/work-b", result.stderr)

    def test_a_directory_inside_or_holding_a_recorded_work_directory_is_refused(self):
        """The other unit's jobs write anywhere in its work tree, so nesting either way collides."""
        for mine_dir, mine_work, claimed in (("/srv/work-b/runner-me", "/srv/work-me", "/srv/work-b"),
                                             ("/home/r/actions-runner-me", "/srv/work-b/me", "/srv/work-b"),
                                             ("/home/r/actions-runner-me", "/srv", "/srv/work-b"),
                                             ("/home/r/actions-runner-me", "/home/r", "/home/r/actions-runner-b")):
            with self.subTest(runner_dir=mine_dir, work_dir=mine_work):
                self._unit("almostrealism-ci-runner-b.service", "/home/r/actions-runner-b", work_dir="/srv/work-b")
                result = _claimed_directories(self.units, mine_dir, mine_work, stage_dir="/opt/stage-me")
                self.assertEqual("errors=1\n", result.stdout, result.stderr)
                self.assertIn("as %s" % claimed, result.stderr)

    def test_a_directory_inside_another_units_runner_directory_is_refused(self):
        self._unit("almostrealism-ci-runner-b.service", "/home/r/actions-runner-b")
        result = _claimed_directories(self.units, "/home/r/actions-runner-b/me", "/srv/work-me")
        self.assertEqual("errors=1\n", result.stdout, result.stderr)
        self.assertIn("as /home/r/actions-runner-b", result.stderr)

    def test_a_directory_overlapping_several_claims_is_reported_once(self):
        """A work tree holding both of another unit's claims is one collision, not two."""
        self._unit("almostrealism-ci-runner-b.service", "/home/r/actions-runner-b", work_dir="/home/r/work-b")
        result = _claimed_directories(self.units, "/srv/runner-me", "/home/r", stage_dir="/opt/stage-me")
        self.assertEqual("errors=1\n", result.stdout, result.stderr)

    def test_a_distinct_work_directory_beside_a_recorded_one_passes(self):
        self._unit("almostrealism-ci-runner-b.service", "/home/r/actions-runner-b", work_dir="/srv/work-b")
        result = _claimed_directories(self.units, "/home/r/actions-runner-me", "/srv/work-b2")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_a_unit_without_a_recorded_work_directory_still_claims_its_default(self):
        """Units installed before the work directory was recorded fall back to <runner dir>/_work."""
        self._unit("almostrealism-ci-runner-b.service", "/home/r/actions-runner-b")
        result = _claimed_directories(self.units, "/home/r/actions-runner-me", "/home/r/actions-runner-b/_work")
        self.assertEqual("errors=1\n", result.stdout, result.stderr)

    def test_no_other_unit_passes(self):
        result = _claimed_directories(self.units, "/home/r/actions-runner-me", "/home/r/actions-runner-me/_work")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_distinct_directories_pass(self):
        self._unit("almostrealism-ci-runner.service", "/home/r/actions-runner")
        result = _claimed_directories(self.units, "/home/r/actions-runner-me", "/home/r/actions-runner-me/_work")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_this_units_own_registration_is_not_a_collision(self):
        """Re-running install for the same instance replaces its own unit."""
        self._unit("almostrealism-ci-runner-me.service", "/home/r/actions-runner-me")
        result = _claimed_directories(self.units, "/home/r/actions-runner-me", "/home/r/actions-runner-me/_work")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_a_runner_directory_another_unit_uses_is_refused(self):
        self._unit("almostrealism-ci-runner.service", "/home/r/actions-runner")
        result = _claimed_directories(self.units, "/home/r/./actions-runner/", "/home/r/other-work")
        self.assertEqual("errors=1\n", result.stdout)
        self.assertIn("almostrealism-ci-runner.service", result.stderr)

    def test_a_work_directory_another_unit_uses_is_refused(self):
        for work in ("/home/r/actions-runner", "/home/r/actions-runner/_work"):
            with self.subTest(work=work):
                self._unit("almostrealism-ci-runner-b.service", "/home/r/actions-runner")
                result = _claimed_directories(self.units, "/home/r/actions-runner-me", work)
                self.assertEqual("errors=1\n", result.stdout)

    def test_a_directory_overlapping_another_units_stage_directory_is_refused(self):
        for runner_dir in ("/home/r/ci-runner", "/home/r/ci-runner/x", "/home/r"):
            with self.subTest(runner_dir=runner_dir):
                self._unit("almostrealism-ci-runner.service", "/home/r/actions-runner", "/home/r/ci-runner")
                result = _claimed_directories(self.units, runner_dir, "/srv/work-me", stage_dir="/srv/stage-me")
                self.assertEqual("errors=1\n", result.stdout, result.stderr)
                self.assertIn("stage directory /home/r/ci-runner", result.stderr)

    def test_a_work_directory_inside_another_units_stage_directory_is_refused(self):
        self._unit("almostrealism-ci-runner.service", "/home/r/actions-runner", "/home/r/ci-runner")
        result = _claimed_directories(self.units, "/home/r/actions-runner-me", "/home/r/ci-runner/work")
        self.assertEqual("errors=1\n", result.stdout, result.stderr)

    def test_a_directory_overlapping_this_units_stage_directory_is_refused(self):
        result = _claimed_directories(self.units, "/home/r/ci-runner-me/runner", "/srv/work-me")
        self.assertEqual("errors=1\n", result.stdout, result.stderr)
        self.assertIn("this unit's stage directory", result.stderr)

    def test_a_sibling_whose_name_shares_a_prefix_is_not_an_overlap(self):
        self._unit("almostrealism-ci-runner.service", "/home/r/actions-runner", "/home/r/ci-runner")
        result = _claimed_directories(self.units, "/home/r/ci-runner2", "/home/r/ci-runner2/_work")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_this_units_stage_directory_inside_another_units_directory_is_refused(self):
        """Staging writes runner.sh and runner.env there, over the other unit's live files."""
        for runner_dir, work_dir in (("/home/r/ci-runner-me", None),
                                     ("/home/r/actions-runner-b", "/home/r/ci-runner-me"),
                                     ("/home/r/actions-runner-b", "/home/r")):
            with self.subTest(runner_dir=runner_dir, work_dir=work_dir):
                self._unit("almostrealism-ci-runner-b.service", runner_dir, "/home/r/ci-runner-b", work_dir)
                result = _claimed_directories(self.units, "/srv/runner-me", "/srv/work-me")
                self.assertEqual("errors=1\n", result.stdout, result.stderr)
                self.assertIn("/home/r/ci-runner-me overlaps a directory almostrealism-ci-runner-b.service",
                              result.stderr)
                self.assertIn("choose another --instance", result.stderr)

    def test_this_units_stage_directory_beside_another_units_directories_passes(self):
        self._unit("almostrealism-ci-runner-b.service", "/home/r/actions-runner-b", "/home/r/ci-runner-b",
                   "/home/r/ci-runner-me2")
        result = _claimed_directories(self.units, "/srv/runner-me", "/srv/work-me")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)

    def test_units_of_other_services_are_ignored(self):
        self._unit("unrelated.service", "/home/r/actions-runner-me")
        result = _claimed_directories(self.units, "/home/r/actions-runner-me", "/home/r/actions-runner-me/_work")
        self.assertEqual("errors=0\n", result.stdout, result.stderr)


class StageFileTests(unittest.TestCase):
    """stage_file replaces a staged file by rename, never by rewriting it in place."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.dest = os.path.join(self.dir, "runner.sh")
        # sudo -u ACCOUNT is the identity here; the test runs as one account.
        self.script = 'sudo() { shift 2; "$@"; }\n' + _functions("stage_file") + 'stage_file "$1" "$2"\n'

    def _stage(self, content, mode="755"):
        return subprocess.run(["bash", "-c", self.script, "_", self.dest, mode], input=content,
                              capture_output=True, text=True, timeout=30)

    def test_a_reader_of_the_old_file_keeps_its_complete_copy(self):
        self.assertEqual(0, self._stage("old contents\n").returncode)
        with open(self.dest) as reader:
            result = self._stage("new\n", "600")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual("old contents\n", reader.read())
        with open(self.dest) as f:
            self.assertEqual("new\n", f.read())
        self.assertEqual(0o600, os.stat(self.dest).st_mode & 0o777)
        self.assertEqual(["runner.sh"], os.listdir(self.dir))

    def test_a_failed_write_leaves_the_old_file_in_place(self):
        self.assertEqual(0, self._stage("old\n").returncode)
        os.chmod(self.dir, 0o555)
        self.addCleanup(os.chmod, self.dir, 0o755)
        self.assertNotEqual(0, self._stage("new\n").returncode)
        with open(self.dest) as f:
            self.assertEqual("old\n", f.read())
        self.assertEqual(["runner.sh"], os.listdir(self.dir))

    def test_a_program_on_the_inherited_path_never_receives_the_content(self):
        """The staged content can be runner.env; a cat planted ahead on PATH must not read it."""
        planted = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, planted, True)
        marker = os.path.join(planted, "ran")
        for name in ("cat", "chmod", "mv", "rm"):
            tool = os.path.join(planted, name)
            with open(tool, "w") as f:
                f.write('#!/bin/sh\necho %s >> "%s"\nexit 1\n' % (name, marker))
            os.chmod(tool, 0o755)
        env = dict(os.environ, PATH=planted + ":" + os.environ["PATH"])
        result = subprocess.run(["bash", "-c", self.script, "_", self.dest, "600"],
                                input="GITHUB_PAT=ghp_token\n", env=env,
                                capture_output=True, text=True, timeout=30)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(os.path.exists(marker))
        with open(self.dest) as f:
            self.assertEqual("GITHUB_PAT=ghp_token\n", f.read())
        self.assertEqual(0o600, os.stat(self.dest).st_mode & 0o777)

    def test_the_stage_directory_is_created_with_a_fixed_path(self):
        """The runner-side mkdir of the stage directory does not search an inherited PATH."""
        with open(_LINUX_FLEET) as f:
            src = f.read()
        line = next(l for l in src.splitlines() if 'mkdir -p "$1/bin"' in l)
        self.assertIn("PATH=/usr/bin:/bin && export PATH && ", line)

    def test_the_programs_the_stage_runs_are_required_and_screened(self):
        """runner.env passes through cat, chmod and mv, so they are screened like the admin tools."""
        with open(_LINUX_FLEET) as f:
            src = f.read()
        required = set()
        for call in re.findall(r"^require_system_tools ((?:[^\n]*\\\n)*[^\n]*)$", src, re.M):
            required.update(call.replace("\\\n", " ").split())
        stage = _functions("stage_file")
        for name in ("cat", "chmod", "mv", "rm"):
            with self.subTest(tool=name):
                self.assertIsNotNone(re.search(r"\b%s\b" % name, stage), name)
                self.assertIn(name, required)
        self.assertIn("mkdir", required)
        recorded = src.index("SYSTEM_TOOLS+=(/bin/sh /bin/bash)")
        dispatch = src.index("# ---------- Dispatch ----------")
        self.assertLess(recorded, src.index("\nscreen_system_tools\n", dispatch))
        self.assertIn("sudo -u \"${RUNNER_USER}\" /bin/sh -c", _functions("stage_file"))

    def test_the_recorded_shells_reach_the_screen(self):
        """The shells the stage starts by absolute path are recorded as named, beside the looked-up tools."""
        with open(_LINUX_FLEET) as f:
            src = f.read()
        line = next(l for l in src.splitlines() if l.startswith("SYSTEM_TOOLS+=("))
        script = (_functions("require_system_tools") + 'PATH=/usr/bin:/bin:/usr/sbin:/sbin\n'
                  + 'require_system_tools cat\n' + line + '\nprintf "%s\\n" "${SYSTEM_TOOLS[@]}"\n')
        result = _bash(script)
        self.assertEqual(0, result.returncode, result.stderr)
        recorded = result.stdout.split()
        self.assertEqual(3, len(recorded), recorded)
        self.assertTrue(recorded[0].endswith("/cat"), recorded)
        self.assertEqual(["/bin/sh", "/bin/bash"], recorded[1:])


if __name__ == "__main__":
    unittest.main()
