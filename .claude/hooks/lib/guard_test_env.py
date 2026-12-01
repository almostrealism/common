#!/usr/bin/env python3
"""Shared test-support for the exfiltration-guard suites.

The ssh-family resolver (``_SshResolver`` in ``exfil_bash_network.py``) scans
the reachable SSH config chain before matching the host allowlist, locating the
per-user config from the invoking user's passwd home and the system-wide config
from the resolving binary. A command-executing directive anywhere in that chain
(for example a ``ProxyCommand`` under a ``Host *`` block) is a fail-closed block
for *every* ssh/scp/rsync command the resolver handles.

That makes any test that drives a real ssh-family command depend on the ambient
machine's ``~/.ssh/config`` and system ``ssh_config``: it passes on a host whose
config is clean (or carries only commented directives) and blocks on a host
whose config carries such a directive. GitHub's hosted runners ship a config
that trips this, so the allow/block assertions that predate the resolver fail
only in CI. :func:`isolate_ssh_config` removes that dependency by pointing the
resolver's two config seams at an empty tree for the duration of a test, so the
baseline chain is absent and resolution is deterministic. ``ssh -G`` itself is
already isolated (the resolver always runs it with ``-F <snapshot>``), so the
scan roots are the only ambient reads this needs to neutralise. Suites that
exercise alias resolution layer their own fake binaries on top of this clean
baseline.
"""
import os
import shutil
import tempfile

import exfil_bash_network as net


def isolate_ssh_config(testcase):
    """Redirect the resolver's config seams to an empty tree for ``testcase``.

    Patches ``_passwd_home`` (the per-user config root) and
    ``_system_ssh_config_path`` (the system-wide config) on
    ``exfil_bash_network`` so both resolve to a non-existent file, making the
    scanned config chain absent. Both originals are restored through
    ``testcase.addCleanup``. Returns the temporary home directory.
    """
    home = os.path.realpath(tempfile.mkdtemp(prefix="exfil-ssh-home-"))
    testcase.addCleanup(shutil.rmtree, home, True)
    absent = os.path.join(home, "absent_ssh_config")
    for name, value in (("_passwd_home", lambda: home),
                        ("_system_ssh_config_path", lambda _binary: absent)):
        testcase.addCleanup(setattr, net, name, getattr(net, name))
        setattr(net, name, value)
    return home
