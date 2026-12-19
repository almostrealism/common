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
import re
import subprocess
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

    def test_a_running_host_server_is_left_to_the_deploy_workflow(self):
        src = _source()
        running = src.index('= active ]; then')
        self.assertLess(running, src.index('INSTALLER="${SOURCE}'))
        self.assertIn("exit 0", src[running:src.index('ORIGIN=')])

    def test_maven_comes_from_the_version_the_ci_image_builds_with(self):
        self.assertIn('sed -n \'s/^ARG MAVEN_VERSION=//p\' "${MAVEN_DOCKERFILE}"', _source())
        with open(os.path.join(_REPO_ROOT, "tools", "ci", "docker", "Dockerfile")) as handle:
            self.assertRegex(handle.read(), r"(?m)^ARG MAVEN_VERSION=\d")

    def test_the_maven_download_is_checked_against_its_published_checksum(self):
        src = _source()
        self.assertIn('"${MAVEN_URL}.sha512"', src)
        self.assertLess(src.index("sha512sum"), src.index("sudo tar -xzf"))


if __name__ == "__main__":
    unittest.main()
