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
"""Pins the deploy-time wiring that keeps the controller stack's operator
settings across a deploy.

A deploy runs from a fresh checkout whose ``actions/checkout`` clean step
deletes ignored files, including the compose project's gitignored ``.env``.
Any operator setting kept only there (``AR_CONSULTANT_BACKEND`` was the one
that bit us) therefore reset to its compose default on every deploy. The fix
is an operator settings file outside the checkout, located through
``FLOWTREE_CONTROLLER_ENV`` and carried into the compose ``.env`` by
``rebuild.sh``; the workflow reports the effective non-secret settings in the
job summary so a reset is visible on the deploy that causes it. These tests
hold both ends of that wiring in place so a later edit to either file cannot
silently drop it.
"""

import json
import os
import subprocess
import tempfile
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_DEPLOY = os.path.join(_REPO_ROOT, ".github", "workflows", "deploy.yaml")
_REBUILD = os.path.join(_REPO_ROOT, "flowtree", "runtime", "rebuild.sh")


def _read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


class RebuildScriptWiringTest(unittest.TestCase):
    """``rebuild.sh`` reads the operator settings file and carries it into the
    compose env file that compose actually interpolates."""

    def setUp(self):
        self.script = _read(_REBUILD)

    def test_controller_env_is_located_outside_the_checkout(self):
        # The default lives beside the deploy secrets, and the location is
        # overridable the same way the agent env file is.
        self.assertIn('CONTROLLER_ENV="${FLOWTREE_CONTROLLER_ENV:-${SECRETS_DIR}/controller.env}"',
                      self.script)

    def test_compose_env_is_derived_from_the_operator_settings_file(self):
        # The compose env file is rewritten from CONTROLLER_ENV, not from its
        # own prior contents (which a deploy wipes).
        self.assertIn("write_compose_env", self.script)
        self.assertIn('grep -v \'^FLEET_BIND_ADDR=\' "${CONTROLLER_ENV}"', self.script)
        # The superseded helper, which seeded the compose env from itself and so
        # lost every operator setting on a deploy, must be gone.
        self.assertNotIn("persist_fleet_bind_addr", self.script)

    def test_operator_value_wins_over_the_computed_fleet_bind_addr(self):
        # An operator FLEET_BIND_ADDR in the settings file is consulted before
        # detection, so a value the operator sets wins over the computed default.
        self.assertIn('operator_setting FLEET_BIND_ADDR', self.script)

    def test_help_text_documents_the_file_and_the_precedence(self):
        self.assertIn("FLOWTREE_CONTROLLER_ENV", self.script)
        # The precedence an operator relies on is stated in the usage text.
        self.assertIn("wins over the default", self.script)


class _DeployWorkflow(unittest.TestCase):
    """Shared access to the parsed ``deploy`` job and its steps."""

    @classmethod
    def setUpClass(cls):
        cls.text = _read(_DEPLOY)
        cls.doc = yaml.safe_load(cls.text)
        cls.deploy_steps = cls.doc["jobs"]["deploy"]["steps"]

    def _step(self, name):
        for step in self.deploy_steps:
            if step.get("name") == name:
                return step
        self.fail("no deploy step named %r" % name)


class DeployWorkflowWiringTest(_DeployWorkflow):

    def test_rebuild_step_passes_the_controller_env_location(self):
        step = self._step("Rebuild and restart the controller stack")
        env = step.get("env", {})
        self.assertEqual(env.get("FLOWTREE_CONTROLLER_ENV"),
                         "${{ vars.FLOWTREE_CONTROLLER_ENV }}")

    def test_the_summary_reports_the_consultant_backend(self):
        step = self._step("Report effective operator settings")
        run = step["run"]
        # The backend name is the setting whose reset started this; it must be
        # one of the reported settings, written to the job summary.
        self.assertIn("AR_CONSULTANT_BACKEND", run)
        self.assertIn("GITHUB_STEP_SUMMARY", run)
        # Effective settings are read from the running services, not from the
        # checkout or the env file, so the summary reflects what actually came up.
        self.assertIn("docker compose", run)
        self.assertIn("printenv", run)

    def test_a_service_that_is_down_is_not_reported_as_a_reset(self):
        step = self._step("Report effective operator settings")
        run = step["run"]
        # A service with no running container is reported as unavailable, not as
        # "reset to compose default" — printenv's exit status alone cannot tell
        # an unset variable from a failed exec, so the running state is probed
        # first. Without this a down service would read as the very reset this
        # step exists to surface.
        self.assertIn("ps --status running --services", run)
        self.assertIn("unavailable", run)

    def test_the_summary_never_prints_a_secret(self):
        step = self._step("Report effective operator settings")
        run = step["run"]
        # A credential-named setting is redacted, by name, before any value is
        # read — the guard that keeps a secret out of the summary.
        for marker in ("KEY", "TOKEN", "SECRET", "PASSWORD"):
            self.assertIn(marker, run, "secret-name guard missing %r" % marker)
        self.assertIn("redacted", run)
        # The whole-container environment is never dumped: only named settings
        # are read (printenv NAME), so an unlisted secret cannot leak. A bare
        # `printenv` with no argument, or `env`-dumping the container, would.
        self.assertNotIn("printenv\n", run)
        self.assertNotIn("printenv |", run)

    def test_no_api_key_or_token_setting_is_listed_for_reporting(self):
        # Belt and braces: the explicit report() calls name only non-secret
        # settings, so even without the redaction guard nothing secret is read.
        step = self._step("Report effective operator settings")
        for line in step["run"].splitlines():
            stripped = line.strip()
            if not stripped.startswith("report "):
                continue
            name = stripped.split()[-1]
            for marker in ("KEY", "TOKEN", "SECRET", "PASSWORD", "PASSWD"):
                self.assertNotIn(marker, name,
                                 "a credential-named setting is listed for reporting: %s" % name)


class DeploySafetyPropertiesPreservedTest(_DeployWorkflow):
    """The change must not weaken any existing deploy safety property."""

    def test_the_drain_and_reopen_bracket_is_intact(self):
        names = [s.get("name") for s in self.deploy_steps]
        self.assertIn("Stop accepting new agent jobs", names)
        self.assertIn("Wait for in-flight agent jobs to finish", names)
        self.assertIn("Resume accepting agent jobs", names)

    def test_the_deploy_still_ships_master(self):
        checkout = self._step("Checkout master")
        self.assertEqual(checkout["with"]["ref"], "master")


class AgentHostListCheckTest(_DeployWorkflow):
    """``deploy`` gathers the agent hosts, one ``FLOWTREE_AGENT_HOST_<SERVER>``
    repository variable each, into the ``deploy-agent`` matrix, and refuses an
    agent deploy with no valid host before it quiesces or rebuilds anything.
    GitHub rejects an empty or unparseable matrix only after ``deploy`` has
    run, so without this check the controller is replaced and the agent deploy
    then errors."""

    STEP = "Collect the agent hosts to deploy to"
    SPARK = '{"server":"spark","os":"linux","account":"flowtree"}'

    def _run(self, variables):
        """Runs the step with ``variables`` (a mapping of repository variable
        names to their values, or the raw ``toJSON(vars)`` text when a string)
        and returns the result, with the hosts it wrote as ``hosts``."""
        step = self._step(self.STEP)
        env = dict(os.environ)
        env.pop("REPOSITORY_VARIABLES", None)
        if variables is not None:
            env["REPOSITORY_VARIABLES"] = (variables if isinstance(variables, str)
                                           else json.dumps(dict({"OTHER_SETTING": "x"}, **variables)))
        with tempfile.NamedTemporaryFile("r", suffix=".out") as out:
            env["GITHUB_OUTPUT"] = out.name
            result = subprocess.run(["bash", "-c", step["run"]], env=env,
                                    capture_output=True, text=True, timeout=30)
            written = out.read()
        result.hosts = (json.loads(written.split("=", 1)[1])
                        if written.startswith("hosts=") else None)
        return result

    def _one(self, value, server="spark"):
        """Runs the step with the single host variable of ``server`` set to ``value``."""
        return self._run({"FLOWTREE_AGENT_HOST_" + server.upper().replace("-", "_"): value})

    def test_runs_only_for_an_agent_deploy_and_reads_the_variable(self):
        step = self._step(self.STEP)
        self.assertEqual(step["if"], "env.DEPLOY_AGENTS == 'true'")
        self.assertEqual(step["env"]["REPOSITORY_VARIABLES"], "${{ toJSON(vars) }}")

    def test_the_matrix_is_the_hosts_this_step_collects(self):
        jobs = self.doc["jobs"]
        self.assertEqual("${{ steps.hosts.outputs.hosts }}", jobs["deploy"]["outputs"]["agent_hosts"])
        self.assertEqual("hosts", self._step(self.STEP)["id"])
        self.assertEqual("${{ fromJSON(needs.deploy.outputs.agent_hosts || '[]') }}",
                         jobs["deploy-agent"]["strategy"]["matrix"]["host"])

    def test_runs_before_intake_is_closed(self):
        names = [s.get("name") for s in self.deploy_steps]
        self.assertLess(names.index(self.STEP), names.index("Stop accepting new agent jobs"))

    def test_a_listed_host_passes(self):
        result = self._one(self.SPARK)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual([json.loads(self.SPARK)], result.hosts)

    def test_an_empty_list_is_refused(self):
        """No FLOWTREE_AGENT_HOST_ variable among the repository's variables."""
        result = self._run({})
        self.assertEqual(result.returncode, 1)
        self.assertIn("redeploy_agents=false", result.stderr)

    def test_an_unset_variable_is_refused(self):
        self.assertEqual(self._run(None).returncode, 1)
        self.assertEqual(self._run("").returncode, 1)

    def test_malformed_json_is_refused(self):
        self.assertEqual(self._one('{"server":').returncode, 1)

    def test_a_json_value_that_is_not_a_list_is_refused(self):
        """A host variable holds one object; any other JSON value is refused."""
        self.assertEqual(self._one('[' + self.SPARK + ']').returncode, 1)
        self.assertEqual(self._one('"spark"').returncode, 1)

    def test_several_valid_hosts_pass(self):
        result = self._run({"FLOWTREE_AGENT_HOST_STUDIO_2": '{"server":"studio-2","os":"macos","account":"_worker"}',
                            "FLOWTREE_AGENT_HOST_SPARK": self.SPARK})
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(["spark", "studio-2"], [h["server"] for h in result.hosts])

    def test_a_server_no_deploy_agent_runner_can_be_installed_for_is_refused(self):
        """The fleet installers take only lower-case letters, digits and '-' in --instance."""
        for server in ("studio.lan", "Spark", "spark_2"):
            with self.subTest(server=server):
                value = '{"server":"%s","os":"linux","account":"flowtree"}' % server
                self.assertEqual(self._one(value, server).returncode, 1)

    def test_an_unfinished_migration_is_refused(self):
        """While the old shared variable exists, hosts it lists may have no variable of their own."""
        result = self._run({"FLOWTREE_AGENT_HOST_SPARK": self.SPARK,
                            "FLOWTREE_AGENT_HOSTS": "[" + self.SPARK + "]"})
        self.assertEqual(result.returncode, 1)
        self.assertIsNone(result.hosts)
        self.assertIn("migration", result.stderr)

    def test_a_server_listed_twice_is_refused(self):
        """A variable whose name is not its own server's could list a server twice."""
        result = self._run({"FLOWTREE_AGENT_HOST_SPARK": self.SPARK,
                            "FLOWTREE_AGENT_HOST_OTHER": '{"server":"spark","os":"linux","account":"other"}'})
        self.assertEqual(result.returncode, 1)
        self.assertIn("for that server", result.stderr)

    def test_a_variable_named_for_another_server_is_refused(self):
        self.assertEqual(self._one(self.SPARK, "studio").returncode, 1)

    def test_an_entry_that_is_not_an_object_is_refused(self):
        self.assertEqual(self._one("1").returncode, 1)
        self.assertEqual(self._one('"spark"').returncode, 1)
        self.assertEqual(self._one("null").returncode, 1)

    def test_one_bad_entry_among_good_ones_is_refused(self):
        result = self._run({"FLOWTREE_AGENT_HOST_SPARK": self.SPARK, "FLOWTREE_AGENT_HOST_X": "1"})
        self.assertEqual(result.returncode, 1)
        self.assertIn("redeploy_agents=false", result.stderr)

    def test_an_entry_missing_or_adding_a_field_is_refused(self):
        self.assertEqual(self._one('{"server":"spark","os":"linux"}').returncode, 1)
        self.assertEqual(self._one('{"server":"spark","os":"linux","account":"f","x":1}').returncode, 1)

    def test_an_unknown_os_is_refused(self):
        self.assertEqual(self._one('{"server":"spark","os":"windows","account":"f"}').returncode, 1)
        self.assertEqual(self._one('{"server":"spark","os":null,"account":"f"}').returncode, 1)

    def test_a_server_that_cannot_name_a_runner_label_is_refused(self):
        for server in ('""', '"-spark"', '"spark host"', '"spark,x"', "7", '"spark\\n"'):
            with self.subTest(server=server):
                value = '{"server":%s,"os":"linux","account":"flowtree"}' % server
                self.assertEqual(self._one(value).returncode, 1)

    def test_an_account_that_is_not_a_plain_name_is_refused(self):
        for account in ('""', '"-x"', '"a b"', '"../root"', "[]"):
            with self.subTest(account=account):
                value = '{"server":"spark","os":"linux","account":%s}' % account
                self.assertEqual(self._one(value).returncode, 1)

    def test_an_account_the_fleet_installers_reject_is_refused(self):
        for account in ('"root"', '"Flowtree"', '"7runner"', '"flow+tree"'):
            with self.subTest(account=account):
                value = '{"server":"spark","os":"linux","account":%s}' % account
                self.assertEqual(self._one(value).returncode, 1)


_DEPLOYMENT_DOC = os.path.join(_REPO_ROOT, "docs", "ci", "deployment.md")

_STUB_GH = """#!/bin/bash
printf '%s\\n' "$*" >> "${GH_LOG}"
case "$1 $2" in
    "variable get") [ -n "${GH_FAIL_GET}" ] && exit 1; printf '%s\\n' "${GH_HOSTS}" ;;
    "variable set") [ "$3" = "${GH_FAIL_SET}" ] && exit 1 ;;
esac
exit 0
"""


class HostVariableMigrationSnippetTest(unittest.TestCase):
    """The one-time ``FLOWTREE_AGENT_HOSTS`` migration in ``docs/ci/deployment.md``
    copies each entry into its per-host variable and deletes the old variable
    only when it was read and every copy succeeded, so a failure never removes
    the last copy of a host. The snippet is run as written against a stub
    ``gh`` that records its calls."""

    HOSTS = ('[{"server":"dgx-spark","os":"linux","account":"flowtree"},'
             '{"server":"mac","os":"macos","account":"worker"}]')

    @classmethod
    def setUpClass(cls):
        doc = _read(_DEPLOYMENT_DOC)
        section = doc[doc.index("**Migrating a fleet listed in `FLOWTREE_AGENT_HOSTS`.**"):]
        start = section.index("```bash\n") + len("```bash\n")
        cls.snippet = section[start:section.index("```", start)]

    def _run(self, hosts=HOSTS, fail_get=False, fail_set=""):
        """Runs the snippet with the stub ``gh`` and returns the calls it made."""
        with tempfile.TemporaryDirectory() as directory:
            stub = os.path.join(directory, "gh")
            with open(stub, "w", encoding="utf-8") as handle:
                handle.write(_STUB_GH)
            os.chmod(stub, 0o755)
            log = os.path.join(directory, "gh.log")
            open(log, "w", encoding="utf-8").close()
            env = dict(os.environ, PATH=directory + os.pathsep + os.environ.get("PATH", ""),
                       GH_LOG=log, GH_HOSTS=hosts, GH_FAIL_GET="1" if fail_get else "",
                       GH_FAIL_SET=fail_set)
            subprocess.run(["bash", "-c", self.snippet], env=env, capture_output=True,
                           text=True, timeout=30, check=False)
            return _read(log).splitlines()

    def test_every_entry_is_copied_and_then_the_old_variable_deleted(self):
        calls = self._run()
        self.assertEqual(calls, [
            "variable get FLOWTREE_AGENT_HOSTS --repo OWNER/REPO",
            "variable set FLOWTREE_AGENT_HOST_DGX_SPARK --repo OWNER/REPO --body "
            '{"server":"dgx-spark","os":"linux","account":"flowtree"}',
            "variable set FLOWTREE_AGENT_HOST_MAC --repo OWNER/REPO --body "
            '{"server":"mac","os":"macos","account":"worker"}',
            "variable delete FLOWTREE_AGENT_HOSTS --repo OWNER/REPO",
        ])

    def test_a_failed_copy_keeps_the_old_variable(self):
        calls = self._run(fail_set="FLOWTREE_AGENT_HOST_DGX_SPARK")
        self.assertEqual(len([c for c in calls if c.startswith("variable set ")]), 2)
        self.assertFalse([c for c in calls if c.startswith("variable delete")])

    def test_a_failed_read_copies_and_deletes_nothing(self):
        calls = self._run(fail_get=True)
        self.assertEqual(calls, ["variable get FLOWTREE_AGENT_HOSTS --repo OWNER/REPO"])

    def test_an_empty_list_deletes_nothing(self):
        calls = self._run(hosts="[]")
        self.assertEqual(calls, ["variable get FLOWTREE_AGENT_HOSTS --repo OWNER/REPO"])

    def test_a_malformed_entry_is_not_copied_and_keeps_the_old_variable(self):
        for entry in ('{"os":"linux","account":"flowtree"}',
                      '{"server":"spark","os":"linux"}',
                      '{"server":"spark","os":"windows","account":"flowtree"}',
                      '{"server":"spark","os":"linux","account":"root"}'):
            with self.subTest(entry=entry):
                calls = self._run(hosts='[' + entry + ',{"server":"mac","os":"macos","account":"worker"}]')
                self.assertEqual(calls, [
                    "variable get FLOWTREE_AGENT_HOSTS --repo OWNER/REPO",
                    "variable set FLOWTREE_AGENT_HOST_MAC --repo OWNER/REPO --body "
                    '{"server":"mac","os":"macos","account":"worker"}',
                ])

    def test_a_server_listed_twice_is_copied_once_and_keeps_the_old_variable(self):
        """Two entries for one server name the same variable; the second would
        overwrite the first, so it is not copied and the old list is kept."""
        calls = self._run(hosts='[{"server":"spark","os":"linux","account":"flowtree"},'
                                '{"server":"mac","os":"macos","account":"worker"},'
                                '{"server":"spark","os":"linux","account":"other"}]')
        self.assertEqual(calls, [
            "variable get FLOWTREE_AGENT_HOSTS --repo OWNER/REPO",
            "variable set FLOWTREE_AGENT_HOST_SPARK --repo OWNER/REPO --body "
            '{"server":"spark","os":"linux","account":"flowtree"}',
            "variable set FLOWTREE_AGENT_HOST_MAC --repo OWNER/REPO --body "
            '{"server":"mac","os":"macos","account":"worker"}',
        ])


if __name__ == "__main__":
    unittest.main()
