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
"""Tests for ``tools/ci/agent_hosts.py``, which turns the repository's
``FLOWTREE_AGENT_HOST_<SERVER>`` variables into the per-host matrix of the
deploy and the agent host MCP check workflows.
"""

import json
import os
import sys
import tempfile
import unittest
from unittest import mock

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(_REPO_ROOT, "tools", "ci"))

import agent_hosts  # noqa: E402


def _host(server, os_name="linux", account="flowtree"):
    """Returns the JSON a host's variable holds."""
    return json.dumps({"server": server, "os": os_name, "account": account})


class CollectTests(unittest.TestCase):
    """``main`` reads ``REPOSITORY_VARIABLES`` and appends the hosts to ``GITHUB_OUTPUT``."""

    def setUp(self):
        handle, self.output = tempfile.mkstemp(prefix="agent-hosts-output-")
        os.close(handle)
        self.addCleanup(os.remove, self.output)

    def collect(self, variables):
        """Runs ``main`` against ``variables``; returns its exit code and the output file's text."""
        env = {"REPOSITORY_VARIABLES": json.dumps(variables), "GITHUB_OUTPUT": self.output}
        with mock.patch.dict(os.environ, env):
            status = agent_hosts.main()
        with open(self.output, encoding="utf-8") as handle:
            return status, handle.read()

    def test_hosts_are_written_sorted_by_server(self):
        status, output = self.collect({
            "FLOWTREE_AGENT_HOST_ZETA": _host("zeta", "macos", "agent0"),
            "FLOWTREE_AGENT_HOST_ALPHA_1": _host("alpha-1"),
            "UNRELATED_VARIABLE": "ignored",
        })
        self.assertEqual(0, status)
        self.assertTrue(output.startswith("hosts=") and output.endswith("\n"), output)
        hosts = json.loads(output[len("hosts="):])
        self.assertEqual(["alpha-1", "zeta"], [h["server"] for h in hosts])
        self.assertEqual({"server": "zeta", "os": "macos", "account": "agent0"}, hosts[1])
        self.assertNotIn(" ", output, "the output is compact JSON")

    def test_the_old_shared_variable_refuses_with_2_whatever_its_case(self):
        for name in ("FLOWTREE_AGENT_HOSTS", "flowtree_agent_hosts"):
            status, output = self.collect({name: "[]", "FLOWTREE_AGENT_HOST_A": _host("a")})
            self.assertEqual(2, status, name)
            self.assertEqual("", output)

    def test_no_host_refuses_with_1(self):
        self.assertEqual((1, ""), self.collect({"OTHER": "x"}))

    def test_one_malformed_host_refuses_every_host(self):
        status, output = self.collect({
            "FLOWTREE_AGENT_HOST_GOOD": _host("good"),
            "FLOWTREE_AGENT_HOST_BAD": _host("bad", account="root"),
        })
        self.assertEqual(1, status)
        self.assertEqual("", output)


class ValidTests(unittest.TestCase):
    """``valid`` accepts exactly server, os and account in the fleet scripts' grammars."""

    def test_a_well_formed_host_is_valid(self):
        self.assertTrue(agent_hosts.valid("FLOWTREE_AGENT_HOST_MAC_STUDIO",
                                          {"server": "mac-studio", "os": "macos", "account": "agent0"}))

    def test_the_variable_name_matches_case_insensitively(self):
        self.assertTrue(agent_hosts.valid("flowtree_agent_host_box",
                                          {"server": "box", "os": "linux", "account": "flowtree"}))

    def test_malformed_hosts_are_invalid(self):
        base = {"server": "box", "os": "linux", "account": "flowtree"}
        cases = {
            "not a dict": ["box", "linux", "flowtree"],
            "missing key": {"server": "box", "os": "linux"},
            "extra key": dict(base, port=22),
            "uppercase server": dict(base, server="Box"),
            "server starting with a dash": dict(base, server="-box"),
            "server with an underscore": dict(base, server="my_box"),
            "non-string server": dict(base, server=7),
            "root account": dict(base, account="root"),
            "account starting with a digit": dict(base, account="1agent"),
            "account with a space": dict(base, account="a b"),
            "non-string account": dict(base, account=None),
            "unknown os": dict(base, os="windows"),
        }
        for description, host in cases.items():
            self.assertFalse(agent_hosts.valid("FLOWTREE_AGENT_HOST_BOX", host), description)

    def test_a_name_naming_another_server_is_invalid(self):
        self.assertFalse(agent_hosts.valid("FLOWTREE_AGENT_HOST_OTHER",
                                           {"server": "box", "os": "linux", "account": "flowtree"}))


if __name__ == "__main__":
    unittest.main()
