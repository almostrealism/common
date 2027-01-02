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
"""Collects the agent hosts from the repository's ``FLOWTREE_AGENT_HOST_<SERVER>`` variables.

Each agent host is one repository variable holding ``{"server", "os",
"account"}``, written by the install of that host's deploy-agent runner
(``runner_role_publish_host`` in ``tools/ci/runner-role.sh``). The
``Deploy Controller Stack`` workflow and the ``Agent Host MCP Check`` workflow
both build their per-host matrix from this script, so the two always reach the
same hosts.

Reads the JSON of the repository's variables (``toJSON(vars)``) from
``REPOSITORY_VARIABLES`` and appends ``hosts=<json list>`` (sorted by server)
to the file ``GITHUB_OUTPUT`` names. Exits 2 while the old shared
``FLOWTREE_AGENT_HOSTS`` variable still exists (its migration is unfinished,
so hosts may be missing), and 1 when there is no host, the variables cannot be
read, or any entry is not exactly server, os (macos or linux) and account, the
server in the fleet scripts' ``--instance`` grammar and matching the
variable's name, the account in their ``--user`` grammar and never root.
"""

import json
import os
import re
import sys

PREFIX = "FLOWTREE_AGENT_HOST_"


def valid(name, host):
    """Returns whether ``host`` is a well-formed entry for the variable ``name``."""
    return (isinstance(host, dict) and sorted(host) == ["account", "os", "server"]
            and isinstance(host["server"], str)
            and re.fullmatch(r"[a-z0-9][a-z0-9-]*", host["server"]) is not None
            and name.upper() == PREFIX + host["server"].upper().replace("-", "_")
            and isinstance(host["account"], str)
            and re.fullmatch(r"[a-z_][a-z0-9._-]*", host["account"]) is not None
            and host["account"] != "root"
            and host["os"] in ("macos", "linux"))


def main():
    """Writes the collected hosts to ``GITHUB_OUTPUT``; see the module docstring for exit codes."""
    variables = json.loads(os.environ["REPOSITORY_VARIABLES"])
    if any(k.upper() == "FLOWTREE_AGENT_HOSTS" for k in variables):
        return 2
    found = {k: v for k, v in variables.items() if k.upper().startswith(PREFIX)}
    hosts = [json.loads(v) for v in found.values()]
    if not hosts or not all(valid(n, h) for n, h in zip(found, hosts)):
        return 1
    hosts.sort(key=lambda h: h["server"])
    with open(os.environ["GITHUB_OUTPUT"], "a") as out:
        out.write("hosts=" + json.dumps(hosts, separators=(",", ":")) + "\n")
    return 0


if __name__ == "__main__":
    sys.exit(main())
