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
"""Tests for ``tools/ci/linux/host.sh``, reached as ``tools/bin/fleet linux host``.

The script changes a whole machine (accounts, packages, a systemd unit), so
these tests run only what it does before it touches anything: the dispatch,
the help text and the refusal of arguments it cannot use. The steps that do
change the machine are covered by running it on a real host.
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
_HOST = os.path.join(_REPO_ROOT, "tools", "ci", "linux", "host.sh")


def _fleet(*args):
    return subprocess.run([_FLEET, *args], capture_output=True, text=True, timeout=30)


def _source():
    with open(_HOST) as handle:
        return handle.read()


class DispatchTests(unittest.TestCase):

    def test_fleet_linux_host_reaches_the_host_setup(self):
        result = _fleet("linux", "host", "--help")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("Make this Linux machine a FlowTree agent host", result.stdout)

    def test_other_linux_commands_still_reach_the_runner_fleet(self):
        result = _fleet("linux", "--help")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("Install, start, stop, and inspect a Linux host runner", result.stdout)

    def test_an_unknown_argument_is_refused_before_anything_runs(self):
        result = _fleet("linux", "host", "--bogus")
        self.assertEqual(2, result.returncode)
        self.assertIn("unknown argument '--bogus'", result.stderr)

    def test_the_script_is_executable(self):
        self.assertTrue(os.access(_HOST, os.X_OK))


class SetupOrderTests(unittest.TestCase):
    """The order of the setup is what makes one command enough."""

    def test_the_runner_install_is_the_deploy_agent_role_of_this_server(self):
        self.assertIn('"${SCRIPT_DIR}/fleet.sh" install --instance "deploy-agent-${SERVER}" '
                      '--user "${SERVICE_USER}"', _source())

    def test_root_only_runs_the_unit_registration_from_this_checkout(self):
        src = _source()
        self.assertIn('REGISTER_SCRIPT="${CHECKOUT}/flowtree/runtime/agent/linux/register-unit.sh"', src)
        self.assertIn('sudo "${REGISTER_SCRIPT}" "${AGENT_UNIT}" "${RENDERED}"', src)
        self.assertNotIn('sudo "${SOURCE}', src)
        self.assertNotIn('sudo /bin/bash "${INSTALLER}"', src)

    def test_a_unit_left_by_an_earlier_run_is_removed_before_the_installer_runs(self):
        """Only a unit this run rendered proves its build succeeded, so a stale one is removed first."""
        src = _source()
        remove = src.index('as_service /bin/rm -f "${RENDERED}"')
        self.assertLess(src.index('RENDERED="${AGENT_HOME}/conf/${AGENT_UNIT}.service"'), remove)
        self.assertLess(remove, src.index('as_service /bin/bash "${INSTALLER}" || true'))
        self.assertLess(remove, src.index('if ! sudo test -f "${RENDERED}"; then'))

    def test_the_host_server_is_built_as_the_service_account(self):
        src = _source()
        for line in re.findall(r'^.*"\$\{INSTALLER\}".*$', src, re.M):
            if "INSTALLER=" in line:
                continue
            self.assertIn("as_service /bin/bash", line)

    def test_service_commands_start_in_the_service_accounts_home(self):
        """Run from the administrator's 750 home, Maven's launcher loops forever as the account."""
        src = _source()
        body = src[src.index("as_service() {"):]
        body = body[:body.index("\n}\n")]
        self.assertIn('sudo -u "${SERVICE_USER}" -H env -i -C "${SERVICE_HOME}"', body)

    def test_a_running_host_server_is_left_to_the_deploy_workflow(self):
        src = _source()
        running = src.index('= active ]; then')
        self.assertLess(running, src.index('INSTALLER="${SOURCE}'))
        self.assertIn("exit 0", src[running:src.index('REPOSITORY=')])

    def test_the_source_clone_is_never_reused(self):
        """A job can rewrite a clone left by an earlier run, so it is removed and recloned."""
        src = _source()
        start = src.index('SOURCE="${AGENT_HOME}/source"')
        block = src[start:src.index('INSTALLER="${SOURCE}')]
        remove = block.index('as_service /bin/rm -rf "${SOURCE}"')
        clone = block.index("git clone")
        self.assertLess(remove, clone)
        self.assertNotIn("fetch", block)
        self.assertNotIn('git -C "${SOURCE}"', src)
        self.assertNotRegex(block, r"(?m)^\s*(if|else)\b")

    def test_the_source_is_cloned_from_the_checked_origin_without_global_config(self):
        src = _source()
        block = src[src.index('SOURCE="${AGENT_HOME}/source"'):src.index('INSTALLER="${SOURCE}')]
        self.assertIn('as_service GIT_CONFIG_GLOBAL=/dev/null git clone', block)
        self.assertIn('"https://github.com/${REPOSITORY}.git" "${SOURCE}"', block)
        self.assertLess(src.index('REPOSITORY="$("${SCRIPT_DIR}/fleet.sh" repository)"'), src.index(block))

    def test_the_origin_is_read_only_through_screened_git_metadata(self):
        """Another account that could rewrite the checkout's .git/config could pick what is cloned and run."""
        src = _source()
        self.assertNotIn("remote.origin.url", src)
        self.assertNotIn('git -C "${CHECKOUT}"', src)
        with open(os.path.join(_REPO_ROOT, "tools", "ci", "linux", "fleet.sh")) as handle:
            fleet = handle.read()
        command = fleet[fleet.index("cmd_repository() {"):]
        command = command[:command.index("\n}\n")]
        self.assertIn("load_role_lib", command)
        self.assertIn('runner_role_repository "${CHECKOUT}" || exit 1', command)
        self.assertIn("    repository) cmd_repository ;;", fleet)

    def test_maven_comes_from_the_version_the_ci_image_builds_with(self):
        self.assertIn('sed -n \'s/^ARG MAVEN_VERSION=//p\' "${MAVEN_DOCKERFILE}"', _source())
        with open(os.path.join(_REPO_ROOT, "tools", "ci", "docker", "Dockerfile")) as handle:
            self.assertRegex(handle.read(), r"(?m)^ARG MAVEN_VERSION=\d")

    def test_the_maven_download_is_checked_against_its_published_checksum(self):
        src = _source()
        self.assertIn('"${MAVEN_URL}.sha512"', src)
        self.assertLess(src.index("sha512sum"), src.index("sudo tar -xzf"))

    @staticmethod
    def _screen_of(src, path):
        """Where the screen loop that covers PATH starts; fails when no screened list names it."""
        loop = src.index("for TRUSTED_FILE in ")
        listed = src[loop:src.index("; do", loop)]
        if path not in listed:
            raise AssertionError("%s is not in the screened files: %s" % (path, listed))
        src.index('UNTRUSTED="$(changeable_by_others "${TRUSTED_FILE}")"', loop)
        return loop

    def test_the_registration_script_is_screened_before_the_machine_is_changed(self):
        """Root runs register-unit.sh, so its path is screened before any sudo step."""
        src = _source()
        definition = src.index("changeable_by_others() {")
        screen = self._screen_of(src, '"${REGISTER_SCRIPT}"')
        self.assertLess(screen, src.index("sudo", definition))
        self.assertNotIn("sudo", src[src.index("\n", definition):screen])
        self.assertLess(screen, src.index('sudo "${REGISTER_SCRIPT}"'))

    def test_the_maven_dockerfile_is_screened_before_the_machine_is_changed(self):
        """MAVEN_DOCKERFILE chooses the release root installs under /opt, so it is screened too."""
        src = _source()
        definition = src.index("changeable_by_others() {")
        screen = self._screen_of(src, '"${MAVEN_DOCKERFILE}"')
        self.assertLess(screen, src.index("sudo", definition))
        self.assertNotIn("sudo", src[src.index("\n", definition):screen])
        self.assertLess(screen, src.index('sed -n \'s/^ARG MAVEN_VERSION=//p\''))

    def test_the_runner_install_and_what_it_loads_are_screened_before_they_run(self):
        """fleet.sh calls sudo as the administrator, so it and the files it sources are screened."""
        src = _source()
        for path in ('"${SCRIPT_DIR}/fleet.sh"', '"${CHECKOUT}/tools/ci/runner-role.sh"',
                     '"${CHECKOUT}/tools/ci/macos/runner.sh"'):
            with self.subTest(path=path):
                screen = self._screen_of(src, path)
                self.assertLess(screen, src.index('"${SCRIPT_DIR}/fleet.sh" install'))
                self.assertLess(screen, src.index('"${SCRIPT_DIR}/fleet.sh" repository'))

    def test_only_a_plain_maven_version_reaches_the_root_install(self):
        """The version becomes a path under /opt that root extracts into and chowns."""
        src = _source()
        check = src.index('=~ ^[0-9]+\\.[0-9]+\\.[0-9]+$ ]]')
        self.assertLess(src.index('sed -n \'s/^ARG MAVEN_VERSION=//p\''), check)
        self.assertLess(check, src.index("sudo tar -xzf"))


def _changeable_by_others(path):
    """Runs host.sh's changeable_by_others on PATH and returns what it reports."""
    match = re.search(r"^changeable_by_others\(\) \{\n.*?^\}\n", _source(), re.M | re.S)
    if match is None:
        raise AssertionError("no changeable_by_others in %s" % _HOST)
    result = subprocess.run(["bash", "-c", "set -euo pipefail\n" + match.group(0) + 'changeable_by_others "$1"\n',
                             "_", path], capture_output=True, text=True, timeout=30)
    if result.returncode != 0:
        raise AssertionError(result.stderr)
    return result.stdout.strip()


class RegisterScriptScreenTests(unittest.TestCase):
    """changeable_by_others: what root runs from the checkout only root and the administrator can change."""

    def setUp(self):
        if platform.system() != "Linux":
            self.skipTest("the check uses GNU stat, and the host setup runs only on Linux")
        # /tmp is world-writable, so the scratch tree goes under the home directory.
        self.dir = os.path.realpath(tempfile.mkdtemp(dir=os.path.expanduser("~")))
        os.chmod(self.dir, 0o755)
        self.addCleanup(shutil.rmtree, self.dir, True)
        bad = _changeable_by_others(self.dir)
        if bad:
            self.skipTest("the scratch directory's own ancestors fail the check here: %s" % bad)

    def _script(self, parent, mode=0o755):
        path = os.path.join(parent, "register-unit.sh")
        with open(path, "w") as handle:
            handle.write("#!/bin/bash\n")
        os.chmod(path, mode)
        return path

    def test_a_script_only_the_administrator_and_root_can_change_passes(self):
        self.assertEqual("", _changeable_by_others(self._script(self.dir)))

    def test_root_alone_passes(self):
        self.assertEqual("", _changeable_by_others("/"))

    def test_a_group_writable_script_is_reported(self):
        path = self._script(self.dir, 0o775)
        self.assertEqual(path, _changeable_by_others(path))

    def test_a_world_writable_directory_on_the_way_is_reported(self):
        shared = os.path.join(self.dir, "shared")
        os.mkdir(shared)
        os.chmod(shared, 0o777)
        inner = os.path.join(shared, "checkout")
        os.mkdir(inner)
        self.assertEqual(shared, _changeable_by_others(self._script(inner)))

    def test_a_symlink_on_the_way_is_reported(self):
        real = os.path.join(self.dir, "real")
        os.mkdir(real)
        self._script(real)
        link = os.path.join(self.dir, "link")
        os.symlink(real, link)
        self.assertEqual(link, _changeable_by_others(os.path.join(link, "register-unit.sh")))

    def test_a_checkout_under_a_world_writable_directory_is_reported(self):
        if not os.stat("/tmp").st_mode & 0o002:
            self.skipTest("/tmp is not world-writable on this host")
        self.assertEqual("/tmp", _changeable_by_others("/tmp/checkout/register-unit.sh"))

    def test_a_missing_script_is_reported_rather_than_passed(self):
        missing = os.path.join(self.dir, "register-unit.sh")
        self.assertEqual(missing, _changeable_by_others(missing))


def _write_as_service(path, content):
    """Runs host.sh's write_as_service on PATH with CONTENT on stdin, as the current account."""
    match = re.search(r"^write_as_service\(\) \{\n.*?^\}\n", _source(), re.M | re.S)
    if match is None:
        raise AssertionError("no write_as_service in %s" % _HOST)
    return subprocess.run(["bash", "-c", 'as_service() { "$@"; }\n' + match.group(0) + 'write_as_service "$1"\n',
                           "_", path], input=content, capture_output=True, text=True, timeout=30)


class WriteAsServiceTests(unittest.TestCase):
    """write_as_service: a credential file is replaced through an exclusive temporary file."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.target = os.path.join(self.dir, "agent.env")

    def test_the_content_replaces_the_file_owner_only(self):
        with open(self.target, "w") as handle:
            handle.write("OLD=1\n")
        os.chmod(self.target, 0o644)
        result = _write_as_service(self.target, "TOKEN=secret\n")
        self.assertEqual(0, result.returncode, result.stderr)
        with open(self.target) as handle:
            self.assertEqual("TOKEN=secret\n", handle.read())
        self.assertEqual(0o600, os.stat(self.target).st_mode & 0o777)
        self.assertEqual(["agent.env"], os.listdir(self.dir))

    def test_a_link_planted_at_the_old_temporary_name_is_not_written_through(self):
        victim = os.path.join(self.dir, "victim")
        with open(victim, "w") as handle:
            handle.write("untouched\n")
        os.symlink(victim, self.target + ".new")
        result = _write_as_service(self.target, "TOKEN=secret\n")
        self.assertEqual(0, result.returncode, result.stderr)
        with open(victim) as handle:
            self.assertEqual("untouched\n", handle.read())
        self.assertFalse(os.path.islink(self.target))
        with open(self.target) as handle:
            self.assertEqual("TOKEN=secret\n", handle.read())

    def test_a_failed_write_leaves_no_temporary_file_and_reports_failure(self):
        os.mkdir(self.target)
        result = _write_as_service(self.target, "TOKEN=secret\n")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual(["agent.env"], os.listdir(self.dir))
        self.assertEqual([], os.listdir(self.target))

    def test_an_unwritable_directory_is_reported_without_writing(self):
        if os.geteuid() == 0:
            self.skipTest("root can write to a read-only directory")
        os.chmod(self.dir, 0o555)
        self.addCleanup(os.chmod, self.dir, 0o755)
        result = _write_as_service(self.target, "TOKEN=secret\n")
        self.assertNotEqual(0, result.returncode)
        self.assertEqual([], os.listdir(self.dir))


def _choose_server(script_dir, hostname, server="", assume_yes=True):
    """Runs host.sh's server-name choice with a stand-in hostname; prints the name chosen."""
    src = _source()
    start = src.index("# Whether there is a terminal to ask on.")
    end = src.index("# Runs a command as the service account")
    bin_dir = tempfile.mkdtemp()
    with open(os.path.join(bin_dir, "hostname"), "w") as handle:
        handle.write("#!/bin/sh\nprintf '%s\\n' \"$HOSTNAME_STUB\"\n")
    os.chmod(os.path.join(bin_dir, "hostname"), 0o755)
    block = src[start:end]
    probe = "have_tty() { { : < /dev/tty; } 2>/dev/null; }"
    if probe not in block:
        raise AssertionError("host.sh no longer probes the terminal with: " + probe)
    block = block.replace(probe, "have_tty() { return 1; }")
    script = "SCRIPT_DIR=\"$1\"; SERVER=\"$2\"; ASSUME_YES=\"$3\"\n" + block + 'echo "SERVER=${SERVER}"\n'
    try:
        return subprocess.run(
            ["bash", "-c", script, "_", script_dir, server, "true" if assume_yes else "false"],
            capture_output=True, text=True, timeout=30, stdin=subprocess.DEVNULL,
            env=dict(os.environ, PATH=bin_dir + os.pathsep + os.environ["PATH"],
                     HOSTNAME_STUB=hostname))
    finally:
        shutil.rmtree(bin_dir, ignore_errors=True)


class ServerNameTests(unittest.TestCase):
    """The host's name outlives a hostname change, so it is proposed and confirmed, never assumed."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, True)

    def _role(self, server):
        open(os.path.join(self.dir, "deploy-agent-%s.env" % server), "w").close()

    def test_the_short_hostname_is_proposed_in_lower_case(self):
        result = _choose_server(self.dir, "DGX-Spark")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("SERVER=dgx-spark", result.stdout)

    def test_a_rerun_keeps_the_name_of_this_checkouts_runner(self):
        self._role("dgx-spark")
        result = _choose_server(self.dir, "spark-c69f")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("SERVER=dgx-spark", result.stdout)

    def test_several_runners_leave_the_hostname_as_the_proposal(self):
        self._role("one")
        self._role("two")
        self.assertIn("SERVER=spark", _choose_server(self.dir, "spark").stdout)

    def test_a_given_server_is_used_as_is(self):
        self._role("dgx-spark")
        self.assertIn("SERVER=studio", _choose_server(self.dir, "spark", server="studio").stdout)

    def test_an_unusable_given_server_is_refused(self):
        result = _choose_server(self.dir, "spark", server="Studio_1")
        self.assertEqual(1, result.returncode)
        self.assertIn("--server 'Studio_1'", result.stderr)

    def test_an_unusable_hostname_without_a_terminal_asks_for_server(self):
        for assume_yes in (True, False):
            with self.subTest(assume_yes=assume_yes):
                result = _choose_server(self.dir, "spark_1", assume_yes=assume_yes)
                self.assertEqual(1, result.returncode)
                self.assertIn("pass --server", result.stderr)

    def test_the_name_is_settled_before_anything_uses_it(self):
        src = _source()
        chosen = src.index('SERVER="$(ask ')
        self.assertLess(chosen, src.index('echo "Setting up ${SERVER}'))
        self.assertNotIn("${SERVER}", src[:src.index("# Whether NAME can be")])


def _checkout_branch(checkout):
    """Runs host.sh's checkout_branch against CHECKOUT and returns its output."""
    match = re.search(r"^checkout_branch\(\) \{\n.*?^\}\n", _source(), re.M | re.S)
    if match is None:
        raise AssertionError("no checkout_branch in %s" % _HOST)
    return subprocess.run(["bash", "-c", 'CHECKOUT="$1"\n' + match.group(0) + "checkout_branch\n",
                           "_", checkout], capture_output=True, text=True, timeout=30).stdout


class BuildBranchTests(unittest.TestCase):
    """The host Server is built from a fresh clone of --ref, which need not be the checkout's branch."""

    def setUp(self):
        self.checkout = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.checkout, True)
        os.makedirs(os.path.join(self.checkout, ".git"))

    def _head(self, content):
        with open(os.path.join(self.checkout, ".git", "HEAD"), "w") as handle:
            handle.write(content)

    def test_the_checkouts_branch_is_read_from_head(self):
        self._head("ref: refs/heads/ci/fleet-agent-hosts-followup\n")
        self.assertEqual("ci/fleet-agent-hosts-followup\n", _checkout_branch(self.checkout))

    def test_a_detached_or_missing_head_names_no_branch(self):
        self._head("0123456789abcdef0123456789abcdef01234567\n")
        self.assertEqual("", _checkout_branch(self.checkout))
        os.remove(os.path.join(self.checkout, ".git", "HEAD"))
        self.assertEqual("", _checkout_branch(self.checkout))

    def test_the_build_branch_is_announced_and_a_mismatch_warned_before_anything_runs(self):
        src = _source()
        warning = src.index("but ${REF} is what will be installed")
        self.assertIn('[ "${CHECKOUT_BRANCH}" != "${REF}" ]', src[:warning])
        self.assertIn("add --ref ${CHECKOUT_BRANCH}", src[warning:warning + 300])
        self.assertLess(src.index("will be built from ${REF}"), src.index("\nsudo -v"))
        self.assertLess(warning, src.index("\nsudo -v"))


def _run_function(name, call, stdin="", path_dir=None):
    """Runs host.sh's function NAME, with as_service running commands directly, then CALL."""
    match = re.search(r"^%s\(\) \{\n.*?^\}\n" % name, _source(), re.M | re.S)
    if match is None:
        raise AssertionError("no %s in %s" % (name, _HOST))
    env = dict(os.environ)
    if path_dir is not None:
        env["PATH"] = path_dir + os.pathsep + env["PATH"]
    return subprocess.run(["bash", "-c", 'as_service() { "$@"; }\n' + match.group(0) + call],
                          input=stdin, capture_output=True, text=True, timeout=30, env=env)


class GithubAccessTests(unittest.TestCase):
    """Jobs clone over SSH as the service account, so the setup gives it GitHub access."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, True)

    def _ssh_answers(self, text, code):
        with open(os.path.join(self.dir, "ssh"), "w") as handle:
            handle.write("#!/bin/sh\nprintf '%%s\\n' %s >&2\nexit %d\n"
                         % ("'" + text.replace("'", "'\\''") + "'", code))
        os.chmod(os.path.join(self.dir, "ssh"), 0o755)

    def test_an_accepted_key_names_the_github_account(self):
        self._ssh_answers("Hi flowtree-bot! You've successfully authenticated, "
                          "but GitHub does not provide shell access.", 1)
        result = _run_function("github_account", "github_account\n", path_dir=self.dir)
        self.assertEqual("flowtree-bot\n", result.stdout)

    def test_a_refused_key_names_no_account(self):
        self._ssh_answers("git@github.com: Permission denied (publickey).", 255)
        result = _run_function("github_account", "github_account\n", path_dir=self.dir)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("", result.stdout)

    def test_an_unknown_host_key_is_refused_not_trusted(self):
        src = _source()
        check = src[src.index("github_account() {"):src.index("trust_github_host_keys() {")]
        self.assertIn("StrictHostKeyChecking=yes", check)
        self.assertIn("BatchMode=yes", check)
        self.assertNotIn("accept-new", src)
        self.assertIn("https://api.github.com/meta", src)

    def test_host_keys_are_added_once_and_existing_lines_kept(self):
        known = os.path.join(self.dir, "known_hosts")
        with open(known, "w") as handle:
            handle.write("other.example ssh-ed25519 AAAAother\ngithub.com ssh-ed25519 AAAAone\n")
        keys = "github.com ssh-ed25519 AAAAone\ngithub.com ecdsa-sha2-nistp256 AAAAtwo\n"
        for _ in range(2):
            result = _run_function("trust_github_host_keys",
                                   'trust_github_host_keys "%s"\n' % known, stdin=keys)
            self.assertEqual(0, result.returncode, result.stderr)
        with open(known) as handle:
            self.assertEqual(["other.example ssh-ed25519 AAAAother",
                              "github.com ssh-ed25519 AAAAone",
                              "github.com ecdsa-sha2-nistp256 AAAAtwo"],
                             handle.read().splitlines())

    def test_a_new_known_hosts_file_is_owner_only(self):
        known = os.path.join(self.dir, "known_hosts")
        result = _run_function("trust_github_host_keys", 'trust_github_host_keys "%s"\n' % known,
                               stdin="github.com ssh-ed25519 AAAAone\n")  # temporary-identifier-ok: an SSH key type, not an id
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(0o600, os.stat(known).st_mode & 0o777)

    def test_a_loose_known_hosts_file_is_made_owner_only(self):
        known = os.path.join(self.dir, "known_hosts")
        with open(known, "w") as handle:
            handle.write("github.com ssh-ed25519 AAAAone\n")  # temporary-identifier-ok: an SSH key type, not an id
        os.chmod(known, 0o666)
        result = _run_function("trust_github_host_keys", 'trust_github_host_keys "%s"\n' % known,
                               stdin="github.com ssh-ed25519 AAAAone\n")  # temporary-identifier-ok: an SSH key type, not an id
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(0o600, os.stat(known).st_mode & 0o777)

    def test_a_linked_known_hosts_file_is_refused(self):
        target = os.path.join(self.dir, "elsewhere")
        open(target, "w").close()
        known = os.path.join(self.dir, "known_hosts")
        os.symlink(target, known)
        result = _run_function("trust_github_host_keys", 'trust_github_host_keys "%s"\n' % known,
                               stdin="github.com ssh-ed25519 AAAAone\n")  # temporary-identifier-ok: an SSH key type, not an id
        self.assertNotEqual(0, result.returncode)
        with open(target) as handle:
            self.assertEqual("", handle.read())

    def _secure_key(self, key):
        return _run_function("secure_github_key", 'secure_github_key "%s"\n' % key)

    def test_a_loose_existing_key_is_made_owner_only(self):
        key = os.path.join(self.dir, "id_ed25519")  # temporary-identifier-ok: an SSH key type, not an id
        with open(key, "w") as handle:
            handle.write("private\n")
        os.chmod(key, 0o666)
        result = self._secure_key(key)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(0o600, os.stat(key).st_mode & 0o777)
        with open(key) as handle:
            self.assertEqual("private\n", handle.read())

    def test_a_linked_key_is_refused_and_its_target_left_alone(self):
        target = os.path.join(self.dir, "elsewhere")
        with open(target, "w") as handle:
            handle.write("someone else's key\n")
        os.chmod(target, 0o644)
        key = os.path.join(self.dir, "id_ed25519")  # temporary-identifier-ok: an SSH key type, not an id
        os.symlink(target, key)
        self.assertNotEqual(0, self._secure_key(key).returncode)
        self.assertEqual(0o644, os.stat(target).st_mode & 0o777)

    def test_a_dangling_linked_key_is_refused(self):
        key = os.path.join(self.dir, "id_ed25519")  # temporary-identifier-ok: an SSH key type, not an id
        os.symlink(os.path.join(self.dir, "missing"), key)
        self.assertNotEqual(0, self._secure_key(key).returncode)

    def test_a_key_that_is_not_a_plain_file_is_refused(self):
        key = os.path.join(self.dir, "id_ed25519")  # temporary-identifier-ok: an SSH key type, not an id
        os.mkdir(key)
        self.assertNotEqual(0, self._secure_key(key).returncode)

    def test_no_key_yet_passes_without_creating_one(self):
        key = os.path.join(self.dir, "id_ed25519")  # temporary-identifier-ok: an SSH key type, not an id
        result = self._secure_key(key)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertFalse(os.path.lexists(key))

    def test_the_key_is_secured_before_it_is_used_or_reused(self):
        src = _source()
        step = src[src.index("# ── 3. GitHub access"):src.index("# ── 4. Nodes")]
        secured = step.index('if ! secure_github_key "${GITHUB_KEY}"; then')
        self.assertLess(secured, step.index('GITHUB_ACCOUNT="$(github_account)"'))
        self.assertLess(secured, step.index("ssh-keygen -q -t ed25519"))
        self.assertIn("exit 1", step[secured:secured + 300])

    def test_an_existing_ssh_directory_is_made_owner_only(self):
        self.assertIn("""mkdir -p "$1" && chmod 700 "$1"' _ "${SSH_DIR}\"""", _source())

    def test_access_is_settled_before_jobs_can_reach_the_host(self):
        src = _source()
        step = src.index("# ── 3. GitHub access")
        self.assertLess(src.index("# ── 2. Tools"), step)
        self.assertLess(step, src.index('"${SCRIPT_DIR}/fleet.sh" install'))
        self.assertLess(step, src.index('as_service /bin/bash "${INSTALLER}"'))
        self.assertIn("ssh:openssh-client", src[:step])

    def test_a_key_is_generated_only_when_there_is_none(self):
        src = _source()
        step = src[src.index("# ── 3. GitHub access"):src.index("# ── 4. Nodes")]
        keygen = step.index("ssh-keygen -q -t ed25519")
        self.assertIn('if ! sudo test -f "${GITHUB_KEY}"', step[:keygen])
        self.assertIn('-N ""', step[keygen:keygen + 120])
        self.assertIn('[ "${ASSUME_YES}" != true ] && have_tty', step)


class ServerLabelTests(unittest.TestCase):
    """Each Node carries the host's name, so a job can require one host's Nodes."""

    def _missing(self, properties, server="dgx-spark"):
        result = _run_function("missing_server_labels",
                               'missing_server_labels "%s"\n' % server, stdin=properties)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout

    def test_each_node_without_the_label_gets_it_in_index_order(self):
        properties = ("nodes.0.kind=native\n\n"
                      "nodes.10.kind=docker\nnodes.10.labels.platform=linux\n\n"
                      "nodes.2.kind=docker\n")
        self.assertEqual("nodes.0.labels.server=dgx-spark\n"
                         "nodes.2.labels.server=dgx-spark\n"
                         "nodes.10.labels.server=dgx-spark\n", self._missing(properties))

    def test_a_node_already_labelled_is_left_alone(self):
        properties = ("nodes.0.kind=native\nnodes.0.labels.server=studio\n"
                      "nodes.1.kind=docker\n")
        self.assertEqual("nodes.1.labels.server=dgx-spark\n", self._missing(properties))

    def test_every_properties_separator_is_read_as_java_reads_it(self):
        """A hand-written label with `:` or spaces is still the Node's label;
        appending another would replace it, since a later key wins."""
        properties = ("  nodes.0.kind = native\nnodes.0.labels.server: studio\n"
                      "nodes.1.kind docker\nnodes.1.labels.server studio\n"
                      "nodes.2.kind:docker\n"
                      "# nodes.3.kind=docker\nnodes.4.kinds=docker\n")
        self.assertEqual("nodes.2.labels.server=dgx-spark\n", self._missing(properties))

    def test_a_fully_labelled_file_needs_nothing(self):
        self.assertEqual("", self._missing("nodes.0.kind=native\nnodes.0.labels.server=dgx-spark\n"))

    def test_kept_and_new_files_both_get_the_label_and_a_restart_is_offered(self):
        src = _source()
        kept = src.index("(--reconfigure writes it again)\"\nfi\n")
        label = src.index('missing_server_labels "${SERVER}" < <(as_service cat "${NODES_FILE}")')
        self.assertLess(kept, label)
        self.assertLess(label, src.index('"${SCRIPT_DIR}/fleet.sh" install'))
        self.assertIn('RESTART_FOR="${RESTART_FOR:+${RESTART_FOR} and }the Node labels"',
                      src[label:label + 600])


class PodmanSetupTests(unittest.TestCase):
    """--container-engine podman prepares the machine for rootless containers under limits."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, True)

    def _tool(self, name, body):
        with open(os.path.join(self.dir, name), "w") as handle:
            handle.write("#!/bin/sh\n" + body)
        os.chmod(os.path.join(self.dir, name), 0o755)

    def _drives(self, engine, nodes):
        return _run_function("has_engine_node", "has_engine_node %s\n" % engine, stdin=nodes).returncode == 0

    def test_an_engine_other_than_docker_or_podman_is_refused(self):
        result = _fleet("linux", "host", "--container-engine", "containerd")
        self.assertEqual(2, result.returncode)
        self.assertIn("must be docker or podman", result.stderr)

    def test_docker_is_the_default_engine(self):
        self.assertIn('\nCONTAINER_ENGINE="docker"\n', _source())
        self.assertIn("docker (the default", _fleet("linux", "host", "--help").stdout)

    def test_a_docker_node_is_driven_by_docker_unless_it_names_podman(self):
        plain = "nodes.0.kind=native\nnodes.1.kind=docker\n"
        self.assertTrue(self._drives("docker", plain))
        self.assertFalse(self._drives("podman", plain))
        podman = "nodes.0.kind = Docker\nnodes.0.engine: Podman\n"
        self.assertFalse(self._drives("docker", podman))
        self.assertTrue(self._drives("podman", podman))
        self.assertTrue(self._drives("docker", podman + "nodes.1.kind docker\n"))
        self.assertFalse(self._drives("docker", "nodes.0.kind=native\n# nodes.1.kind=docker\n"))

    def test_an_account_whose_nodes_all_use_podman_does_not_join_the_docker_group(self):
        src = _source()
        condition = src[src.index("if sudo grep -q '^nodes"):src.index("usermod -aG docker")]
        self.assertIn('[ "${DOCKER_DRIVEN}" = true ]', condition)

    def test_a_host_mixing_docker_and_podman_nodes_is_refused_before_it_is_changed(self):
        """One GitHub key copy cannot belong to both the image's account and the service account."""
        src = _source()
        refusal = src.index('if [ "${DOCKER_DRIVEN}" = true ] && [ "${PODMAN_DRIVEN}" = true ]; then')
        block = src[refusal:src.index("fi\n", refusal)]
        self.assertIn("driven by docker and by podman", block)
        self.assertIn("exit 1", block)
        self.assertLess(src.index("PODMAN_DRIVEN=true; fi"), refusal)
        self.assertLess(refusal, src.index('if [ "${PODMAN_DRIVEN}" = true ]; then prepare_podman; fi'))
        self.assertLess(refusal, src.index("usermod -aG docker"))
        self.assertLess(refusal, src.index('install -d -o root -g root -m 755 "${AGENT_SSH_ROOT}"'))
        self.assertTrue(self._drives("docker", "nodes.0.kind=docker\nnodes.1.kind=docker\nnodes.1.engine=podman\n"))
        self.assertTrue(self._drives("podman", "nodes.0.kind=docker\nnodes.1.kind=docker\nnodes.1.engine=podman\n"))

    def test_subordinate_ids_start_above_every_range_already_given_out(self):
        for name, text in (("uid", "a:100000:65536\nb:300000:65536\n"), ("gid", "a:100000:65536\n")):
            with open(os.path.join(self.dir, name), "w") as handle:
                handle.write(text)
        call = 'next_subordinate_id "%s/uid" "%s/gid"\n' % (self.dir, self.dir)
        self.assertEqual("365536\n", _run_function("next_subordinate_id", call).stdout)
        call = 'next_subordinate_id "%s/none"\n' % self.dir
        self.assertEqual("100000\n", _run_function("next_subordinate_id", call).stdout)

    def test_a_missing_subordinate_id_file_does_not_end_the_setup(self):
        """host.sh runs under errexit and pipefail, where a failed read would stop it silently."""
        call = 'set -euo pipefail\nfirst="$(next_subordinate_id "%s/none")"\necho "$first"\n' % self.dir
        result = _run_function("next_subordinate_id", call)
        self.assertEqual((0, "100000\n"), (result.returncode, result.stdout))

    def test_the_account_gets_ids_lingering_and_the_delegated_controllers(self):
        log = os.path.join(self.dir, "log")
        self._tool("sudo", 'echo "$*" >> "%s"\ncase "$1" in tee) cat >> "%s" ;; esac\n' % (log, log))
        self._tool("id", "echo 4321\n")
        self._tool("podman", "echo podman version 4.9.3\n")
        self._tool("newuidmap", "")
        self._tool("crun", "")
        result = _run_function(
            "prepare_podman",
            "next_subordinate_id() { echo 200000; }\nSERVICE_USER=no-such-account\nprepare_podman\n",
            path_dir=self.dir)
        self.assertEqual(0, result.returncode, result.stderr)
        with open(log) as handle:
            calls = [line for line in handle.read().splitlines() if "apt-get" not in line]
        dropin = "/etc/systemd/system/user@4321.service.d"
        self.assertEqual([
            "usermod --add-subuids 200000-265535 --add-subgids 200000-265535 no-such-account",
            "loginctl enable-linger no-such-account",
            "install -d -o root -g root -m 755 " + dropin,
            "tee %s/50-flowtree-delegate.conf" % dropin,
            "[Service]",
            "Delegate=cpu cpuset io memory pids",
            "systemctl daemon-reload",
            "systemctl restart user@4321.service"], calls)

    def test_podman_nodes_name_their_engine_and_limits(self):
        src = _source()
        written = src[src.index("nodes.%d.kind=docker"):src.index('| write_as_service "${NODES_FILE}"')]
        self.assertIn("nodes.%d.engine=podman", written)
        self.assertIn("nodes.%d.cpus=%d", written)
        self.assertIn("nodes.%d.memory=%dg", written)


class ContainerKeyTests(unittest.TestCase):
    """Container Nodes clone with a copy of the service account's key that their account can read."""

    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, self.dir, True)
        self.log = os.path.join(self.dir, "docker.log")
        with open(os.path.join(self.dir, "sudo"), "w") as handle:
            handle.write('#!/bin/sh\nexec "$@"\n')
        os.chmod(os.path.join(self.dir, "sudo"), 0o755)

    def _docker(self, has_image=True, uid="1000"):
        with open(os.path.join(self.dir, "docker"), "w") as handle:
            handle.write('#!/bin/sh\necho "$*" >> "%s"\n' % self.log)
            handle.write('[ "$1 $2" = "image inspect" ] && exit %d\n' % (0 if has_image else 1))
            handle.write("printf '%%s\\n' '%s'\n" % uid)
        os.chmod(os.path.join(self.dir, "docker"), 0o755)

    def _uid(self, image):
        return _run_function("container_uid", 'container_uid "%s"\n' % image, path_dir=self.dir)

    def test_the_uid_is_read_from_the_image_without_a_network(self):
        self._docker()
        result = self._uid("flowtree/agent:latest")
        self.assertEqual("1000\n", result.stdout, result.stderr)
        with open(self.log) as handle:
            self.assertIn("run --rm --network none --entrypoint id flowtree/agent:latest -u",
                          handle.read())

    def test_an_image_not_on_the_machine_is_never_pulled(self):
        self._docker(has_image=False)
        self.assertEqual("", self._uid("flowtree/agent:latest").stdout)
        with open(self.log) as handle:
            self.assertNotIn("run", handle.read())

    def test_an_unusable_image_name_or_answer_gives_no_uid(self):
        self._docker()
        self.assertEqual("", self._uid("--privileged").stdout)
        self.assertEqual("", self._uid("agent;rm").stdout)
        self._docker(uid="agent")
        self.assertEqual("", self._uid("flowtree/agent:latest").stdout)

    @unittest.skipUnless(platform.system() == "Linux", "mv -T is GNU")
    def test_the_copy_replaces_the_file_with_the_given_mode(self):
        target = os.path.join(self.dir, "id_key")
        with open(target, "w") as handle:
            handle.write("old\n")
        call = 'write_owned_by "%s" "%d" 600\n' % (target, os.getuid())
        result = _run_function("write_owned_by", call, stdin="secret\n", path_dir=self.dir)
        self.assertEqual(0, result.returncode, result.stderr)
        with open(target) as handle:
            self.assertEqual("secret\n", handle.read())
        self.assertEqual(0o600, os.stat(target).st_mode & 0o777)
        self.assertEqual(["id_key", "sudo"], sorted(os.listdir(self.dir)))

    def test_the_copy_is_made_only_for_container_nodes_under_a_root_only_directory(self):
        src = _source()
        step = src[src.index("# Container Nodes clone with the same key"):src.index("# ── 5. Deploy runner")]
        self.assertIn("^nodes\\.[0-9]*\\.kind=docker", step)
        self.assertIn('install -d -o root -g root -m 755 "${AGENT_SSH_ROOT}" "${AGENT_SSH_DIR}"', step)
        self.assertIn('as_service cat "${GITHUB_KEY}" | write_owned_by', step)
        self.assertIn('"${CONTAINER_UID}" 600', step)
        self.assertIn("SSH_KEY_DIR=", step)
        self.assertLess(src.index('ENV_FILE="${AGENT_HOME}/agent.env"'), src.index(step))

    def test_a_running_server_is_restarted_only_when_asked(self):
        src = _source()
        running = src[src.index('ActiveState --value "${AGENT_UNIT}.service"'):]
        offer = running[:running.index("nothing more to do")]
        self.assertIn('[ -n "${RESTART_FOR}" ]', offer)
        self.assertIn('stop (yes/no)" no)', offer)
        self.assertIn("y|yes)", offer)

    def test_an_explicit_ref_is_installed_over_a_running_server(self):
        src = _source()
        self.assertIn('--ref) REF="$2"; REF_GIVEN=true ;;', src)
        self.assertIn('[ "${SERVER_RUNNING}" = true ] && [ "${REF_GIVEN}" = false ]', src)
        step = src[src.index("nothing more to do"):src.index('INSTALLER="${SOURCE}')]
        self.assertIn('if [ "${SERVER_RUNNING}" = true ]; then', step)
        self.assertIn('stop (yes/no)" yes)', step)
        self.assertNotIn("systemctl stop", step)


if __name__ == "__main__":
    unittest.main()
