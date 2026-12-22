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
"""Tests for ``tools/fleet/security-inventory.sh``.

The script reads a host's exposure through system commands (``ss``,
``lsof``, ``getent``, ``docker``, ``sudo`` ...). Each test runs it with a
``PATH`` holding only stub versions of those commands, plus the few real
tools the script itself needs, so the report is deterministic and nothing
on the machine running the tests is consulted. The stub ``sudo`` runs its
command unprivileged; the sudoers files, Docker daemon configuration and
system-wide tunnel configuration are fixtures, located through the
``SUDOERS_FILE``, ``DOCKER_DAEMON_JSON`` and ``CLOUDFLARED_SYSTEM_CONFIG``
overrides (the per-user tunnel configuration follows ``HOME``).

What is pinned is what the inventory must not miss and must not leak:
IPv6 addresses on macOS, UDP listeners, every uid 0 account, every
root-equivalent group and every sudoers rule (not only passwordless ones,
and including those reached through ``#include``/``@include`` directives),
a failure to list Docker contexts, a Linux host whose firewall no known
tool could inspect, and only the network settings of ``daemon.json``, never
credentials stored beside them, nor a credential in the userinfo, query or
fragment of a tunnel service URL.
"""

import json
import os
import shutil
import subprocess
import tempfile
import textwrap
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "fleet", "security-inventory.sh")

_REAL_TOOLS = ("awk", "cat", "grep", "id", "ls", "test")

_LINUX_STUBS = {
    "uname": 'if [ "$1" = -s ]; then echo Linux; else echo "Linux 6.0 x86_64"; fi',
    "hostname": "echo stubhost",
    "ip": 'echo "ip $*"',
    "ss": 'echo "ss $*"; echo "udp UNCONN 0 0 0.0.0.0:5353 users:((\\"mdns\\"))"',
    "sudo": 'exec "$@"',
    "nft": 'echo "nft $*"',
    "getent": textwrap.dedent("""\
        if [ "$1" = passwd ]; then
            echo "root:x:0:0:root:/root:/bin/bash"
            echo "alice:x:1000:1000::/home/alice:/bin/bash"
            echo "toor:pw-hash-secret:0:0::/root:/bin/sh"
            exit 0
        fi
        case "$2" in
            sudo) echo "sudo:x:27:alice" ;;
            docker) echo "docker:x:999:flowtree" ;;
            *) exit 2 ;;
        esac"""),
    "docker": textwrap.dedent("""\
        if [ "$1" = context ]; then echo default; exit 0; fi
        printf 'controller\\t0.0.0.0:7780->7780/tcp\\n'"""),
}

_DARWIN_STUBS = {
    "uname": 'if [ "$1" = -s ]; then echo Darwin; else echo "Darwin 24.0 arm64"; fi',
    "hostname": "echo stubmac",
    "ifconfig": textwrap.dedent("""\
        printf 'en0: flags=8863<UP> mtu 1500\\n'
        printf '\\tinet6 fe80::1%%en0 prefixlen 64 scopeid 0x4\\n'
        printf '\\tinet 192.0.2.10 netmask 0xffffff00 broadcast 192.0.2.255\\n'
        printf '\\tinet6 2001:db8::10 prefixlen 64 autoconf secured\\n'
        printf '\\tether 00:00:5e:00:53:01\\n'"""),
    "route": 'echo "route $*"',
    "lsof": 'echo "lsof $*"',
    "sudo": 'exec "$@"',
    "dscl": textwrap.dedent("""\
        if [ "$2" = -list ]; then printf 'root 0\\nalice 501\\nbackdoor 0\\n'; exit 0; fi
        echo 'GroupMembership: root alice'"""),
    "defaults": "exit 1",
}


class SecurityInventoryTestBase(unittest.TestCase):
    """Builds a stub ``PATH`` and the sudoers fixtures, and runs the script."""

    stubs = _LINUX_STUBS
    with_python = True

    def setUp(self):
        self.root = tempfile.mkdtemp(prefix="security-inventory-")
        self.addCleanup(shutil.rmtree, self.root)
        self.bin = os.path.join(self.root, "bin")
        os.mkdir(self.bin)
        real_tools = _REAL_TOOLS + (("python3",) if self.with_python else ())
        for tool in real_tools:
            path = shutil.which(tool)
            self.assertIsNotNone(path, "the test needs %s on PATH" % tool)
            os.symlink(path, os.path.join(self.bin, tool))
        for name, body in self.stubs.items():
            self._stub(name, body)

        sudoers_dir = os.path.join(self.root, "sudoers.d")
        os.mkdir(sudoers_dir)
        self.sudoers = os.path.join(self.root, "sudoers")
        self._write(self.sudoers, textwrap.dedent("""\
            # User privilege specification
            root ALL=(ALL:ALL) ALL
            #includes are not a directive without whitespace

            %wheel ALL=(ALL) ALL
              alice ALL=(ALL) NOPASSWD: ALL
            #1001 ALL=(ALL) ALL
            #includedir sudoers.d
            @include "EXTRA"
            @include host-%h
            """).replace("EXTRA", os.path.join(self.root, "extra")))
        self._write(os.path.join(sudoers_dir, "flowtree"), "bob ALL=(ALL) ALL\n")
        self._write(os.path.join(sudoers_dir, "disabled.bak"), "mallory ALL=(ALL) ALL\n")
        self._write(os.path.join(sudoers_dir, "flowtree~"), "trudy ALL=(ALL) ALL\n")
        self._write(os.path.join(self.root, "extra"),
                    "dave ALL=(ALL) NOPASSWD: ALL\n#include sudoers\n")
        self._write(os.path.join(self.root, "host-stubhost"), "carol ALL=(ALL) ALL\n")
        self.daemon_json = os.path.join(self.root, "daemon.json")
        self.system_tunnel_config = os.path.join(self.root, "etc-cloudflared", "config.yml")

    def _write(self, path, content):
        with open(path, "w") as handle:
            handle.write(content)

    def _stub(self, name, body):
        path = os.path.join(self.bin, name)
        self._write(path, "#!%s\n%s\n" % (shutil.which("bash"), body))
        os.chmod(path, 0o755)

    def run_inventory(self):
        """Runs the script on the stub ``PATH`` and returns its stdout."""
        env = {
            "PATH": self.bin,
            "HOME": self.root,
            "SUDOERS_FILE": self.sudoers,
            "DOCKER_DAEMON_JSON": self.daemon_json,
            "CLOUDFLARED_SYSTEM_CONFIG": self.system_tunnel_config,
        }
        result = subprocess.run(
            [shutil.which("bash"), _SCRIPT], capture_output=True, text=True,
            timeout=60, env=env, cwd=self.root)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("== Done ==", result.stdout)
        return result.stdout


class LinuxInventoryTests(SecurityInventoryTestBase):

    def test_lists_tcp_and_udp_listeners(self):
        out = self.run_inventory()
        self.assertIn("== Listening sockets (TCP and UDP) ==", out)
        self.assertIn("ss -Htulnp", out)
        self.assertIn("0.0.0.0:5353", out)

    def test_reports_every_root_equivalent_group(self):
        out = self.run_inventory()
        self.assertIn("sudo:x:27:alice", out)
        self.assertIn("docker:x:999:flowtree", out)
        self.assertIn("no wheel group", out)
        self.assertIn("no admin group", out)

    def test_reports_password_and_passwordless_sudoers_rules(self):
        out = self.run_inventory()
        self.assertIn("root ALL=(ALL:ALL) ALL", out)
        self.assertIn("%wheel ALL=(ALL) ALL", out)
        self.assertIn("alice ALL=(ALL) NOPASSWD: ALL", out)
        self.assertIn("bob ALL=(ALL) ALL", out)
        self.assertNotIn("User privilege specification", out)
        self.assertNotIn("#includes are not", out)

    def test_numeric_user_id_rule_is_not_taken_for_a_comment(self):
        out = self.run_inventory()
        self.assertIn("#1001 ALL=(ALL) ALL", out)

    def test_follows_sudoers_includes_as_sudo_does(self):
        out = self.run_inventory()
        self.assertIn("-- %s/flowtree\n" % os.path.join(self.root, "sudoers.d"), out)
        self.assertIn("dave ALL=(ALL) NOPASSWD: ALL", out)
        self.assertIn("carol ALL=(ALL) ALL", out)
        self.assertNotIn("mallory", out)
        self.assertNotIn("trudy", out)
        self.assertEqual(1, out.count("root ALL=(ALL:ALL) ALL"),
                         "an include cycle must be read once")

    def test_missing_include_targets_are_reported(self):
        self._write(self.sudoers, "#includedir /nonexistent.d\n@include /nonexistent\n")
        out = self.run_inventory()
        self.assertIn("-- /nonexistent.d/ (not found)", out)
        self.assertIn("-- /nonexistent (not found)", out)

    def test_unreadable_sudoers_file_is_reported(self):
        extra = os.path.join(self.root, "extra")
        self._stub("sudo", textwrap.dedent("""\
            if [ "$1" = cat ] && [ "$2" = "%s" ]; then
                echo "cat: permission denied" >&2; exit 1
            fi
            exec "$@\"""" % extra))
        out = self.run_inventory()
        self.assertIn("-- %s (read failed with exit 1; rules NOT listed)" % extra, out)
        self.assertIn("cat: permission denied", out)
        self.assertNotIn("dave ALL", out)
        self.assertIn("bob ALL=(ALL) ALL", out)

    def test_unlistable_sudoers_directory_is_reported(self):
        sudoers_dir = os.path.join(self.root, "sudoers.d")
        self._stub("sudo", textwrap.dedent("""\
            if [ "$1" = ls ]; then echo "ls: permission denied" >&2; exit 2; fi
            exec "$@\""""))
        out = self.run_inventory()
        self.assertIn("-- %s/ (list failed with exit 2; rules NOT listed)" % sudoers_dir, out)
        self.assertIn("ls: permission denied", out)
        self.assertNotIn("bob ALL", out)
        self.assertIn("dave ALL=(ALL) NOPASSWD: ALL", out)

    def test_includedir_entry_with_a_space_is_read_whole(self):
        sudoers_dir = os.path.join(self.root, "sudoers.d")
        self._write(os.path.join(sudoers_dir, "ops team"), "erin ALL=(ALL) ALL\n")
        out = self.run_inventory()
        self.assertIn("-- %s/ops team\n" % sudoers_dir, out)
        self.assertIn("erin ALL=(ALL) ALL", out)
        self.assertNotIn("(not found)", out)

    def test_sudo_warning_is_not_taken_for_a_rule_or_entry(self):
        sudoers_dir = os.path.join(self.root, "sudoers.d")
        self._stub("sudo", textwrap.dedent("""\
            echo "sudo: unable to resolve host stubhost: Name or service not known" >&2
            exec "$@\""""))
        out = self.run_inventory()
        self.assertIn("sudo: unable to resolve host stubhost", out)
        self.assertIn("bob ALL=(ALL) ALL", out)
        self.assertIn("dave ALL=(ALL) NOPASSWD: ALL", out)
        self.assertNotIn("(not found)", out)
        self.assertNotIn("%s/sudo: unable" % sudoers_dir, out)
        for line in out.splitlines():
            if "unable to resolve host" in line:
                self.assertTrue(line.startswith("sudo: "), line)

    def test_sudo_failure_is_not_reported_as_a_missing_file(self):
        self._write(self.sudoers, "#includedir /nonexistent.d\n@include /nonexistent\n")
        self._stub("sudo", textwrap.dedent("""\
            if [ "$1" = test ] && [ "$3" != "%s" ]; then
                echo "sudo: a password is required" >&2; exit 1
            fi
            exec "$@\"""" % self.sudoers))
        out = self.run_inventory()
        self.assertIn("-- /nonexistent.d/ (sudo failed with exit 1; rules NOT listed)", out)
        self.assertIn("-- /nonexistent (sudo failed with exit 1; rules NOT listed)", out)
        self.assertNotIn("(not found)", out)

    def test_include_of_a_non_directory_is_reported_as_unlisted(self):
        extra = os.path.join(self.root, "extra")
        self._write(self.sudoers, "#includedir %s\n" % extra)
        out = self.run_inventory()
        self.assertIn("-- %s/ (list failed with exit" % extra, out)
        self.assertNotIn("dave ALL", out)

    def test_passwd_lookup_failure_is_reported(self):
        self._stub("getent", textwrap.dedent("""\
            if [ "$1" = passwd ]; then echo "root:x:0:0::/root:/bin/sh"; exit 1; fi
            exit 2"""))
        out = self.run_inventory()
        self.assertIn("(getent passwd failed with exit 1; uid 0 accounts NOT listed)", out)
        self.assertNotIn("uid 0: root", out)
        self.assertIn("no sudo group", out)

    def test_group_lookup_failure_is_not_reported_as_a_missing_group(self):
        self._stub("getent", textwrap.dedent("""\
            if [ "$1" = passwd ]; then echo "root:x:0:0::/root:/bin/sh"; exit 0; fi
            case "$2" in
                sudo) exit 3 ;;
                docker) echo "docker:x:999:flowtree" ;;
                *) exit 2 ;;
            esac"""))
        out = self.run_inventory()
        self.assertIn("(getent group sudo failed with exit 3; members NOT listed)", out)
        self.assertNotIn("no sudo group", out)
        self.assertIn("no wheel group", out)
        self.assertIn("docker:x:999:flowtree", out)
        self.assertIn("uid 0: root", out)

    def test_tunnel_service_credentials_are_removed(self):
        self._stub("cloudflared", "exit 0")
        os.mkdir(os.path.join(self.root, ".cloudflared"))
        config = os.path.join(self.root, ".cloudflared", "config.yml")
        self._write(config, textwrap.dedent("""\
            tunnel: 6ff42ae2
            credentials-file: /root/.cloudflared/tunnel.json
            ingress:
              - hostname: app.example.com
                service: https://user:tunnel-secret@origin.internal:8443/path
              - service: http://localhost:7780
            """))
        out = self.run_inventory()
        self.assertIn("hostnames and services of %s" % config, out)
        self.assertIn("hostname: app.example.com", out)
        self.assertIn("service: https://(removed)@origin.internal:8443/path", out)
        self.assertIn("service: http://localhost:7780", out)
        self.assertNotIn("tunnel-secret", out)
        self.assertNotIn("user:", out)
        self.assertNotIn("tunnel.json", out)

    def test_tunnel_query_and_fragment_credentials_are_removed(self):
        self._stub("cloudflared", "exit 0")
        os.mkdir(os.path.join(self.root, ".cloudflared"))
        config = os.path.join(self.root, ".cloudflared", "config.yml")
        self._write(config, textwrap.dedent("""\
            ingress:
              - hostname: app.example.com
                service: https://origin.internal:8443/api?access_token=query-secret&x=1
              - service: "http://u:pw-secret@origin.internal/#token=fragment-secret"
              - service: http://localhost:7780 # plain comment
            """))
        out = self.run_inventory()
        self.assertIn("    service: https://origin.internal:8443/api?(removed)\n", out)
        self.assertIn('  - service: "http://(removed)@origin.internal/?(removed)"\n', out)
        self.assertIn("  - service: http://localhost:7780 # plain comment\n", out)
        self.assertNotIn("query-secret", out)
        self.assertNotIn("fragment-secret", out)
        self.assertNotIn("pw-secret", out)
        self.assertNotIn("x=1", out)

    def test_firewalld_is_inspected(self):
        self._stub("firewall-cmd", 'echo "firewall-cmd $*"')
        out = self.run_inventory()
        self.assertIn("$ sudo firewall-cmd --state", out)
        self.assertIn("firewall-cmd --list-all-zones", out)
        self.assertIn("nft list ruleset", out)
        self.assertNotIn("firewall state NOT listed", out)

    def test_firewalld_alone_counts_as_an_inspected_firewall(self):
        os.remove(os.path.join(self.bin, "nft"))
        self._stub("firewall-cmd", 'echo "firewall-cmd $*"')
        out = self.run_inventory()
        self.assertIn("firewall-cmd --list-all-zones", out)
        self.assertNotIn("firewall state NOT listed", out)

    def test_host_with_no_firewall_tool_is_reported(self):
        os.remove(os.path.join(self.bin, "nft"))
        out = self.run_inventory()
        self.assertIn("(none of ufw, firewall-cmd, nft or iptables is installed; "
                      "firewall state NOT listed)", out)

    def test_reports_every_uid_zero_account_without_password_fields(self):
        out = self.run_inventory()
        self.assertIn("uid 0: root", out)
        self.assertIn("uid 0: toor", out)
        self.assertNotIn("uid 0: alice", out)
        self.assertNotIn("pw-hash-secret", out)

    def test_reports_published_container_ports(self):
        out = self.run_inventory()
        self.assertIn("-- docker context default", out)
        self.assertIn("0.0.0.0:7780->7780/tcp", out)

    def test_docker_context_failure_is_reported(self):
        self._stub("docker", 'echo "cannot read context store" >&2; exit 3')
        out = self.run_inventory()
        self.assertIn("(docker context ls failed with exit 3; container ports NOT listed)", out)
        self.assertIn("cannot read context store", out)

    def test_docker_context_warning_is_not_taken_for_context_names(self):
        self._stub("docker", textwrap.dedent("""\
            if [ "$1" = context ]; then
                echo "Warning: DOCKER_HOST environment variable overrides the active context." >&2
                printf 'default\\nremote\\n'; exit 0
            fi
            printf 'controller-%s\\t0.0.0.0:7780->7780/tcp\\n' "$2\""""))
        out = self.run_inventory()
        self.assertIn("Warning: DOCKER_HOST environment variable overrides", out)
        self.assertIn("-- docker context default\ncontroller-default", out)
        self.assertIn("-- docker context remote\ncontroller-remote", out)
        self.assertEqual(2, out.count("-- docker context "))
        self.assertNotIn("NOT listed", out)

    def test_no_docker_contexts_is_reported(self):
        self._stub("docker", "exit 0")
        out = self.run_inventory()
        self.assertIn("(no docker contexts; container ports NOT listed)", out)

    def test_failing_context_is_reported(self):
        self._stub("docker", textwrap.dedent("""\
            if [ "$1" = context ]; then echo remote; exit 0; fi
            echo "cannot connect" >&2; exit 1"""))
        out = self.run_inventory()
        self.assertIn("-- docker context remote", out)
        self.assertIn("cannot connect", out)
        self.assertIn("(exit 1; container ports NOT listed)", out)

    def test_daemon_json_shows_network_settings_and_withholds_the_rest(self):
        self._write(self.daemon_json, json.dumps({
            "hosts": ["unix:///var/run/docker.sock", "tcp://0.0.0.0:2375"],
            "userns-remap": "default",
            "proxies": {"http-proxy": "http://user:proxy-secret@proxy:3128"},
            "registry-mirrors": ["https://mirror-user:mirror-secret@mirror"],
        }))
        out = self.run_inventory()
        self.assertIn("tcp://0.0.0.0:2375", out)
        self.assertIn('"userns-remap": "default"', out)
        self.assertIn("(2 other setting(s) not shown)", out)
        self.assertNotIn("proxy-secret", out)
        self.assertNotIn("mirror-secret", out)
        self.assertNotIn("proxies", out)

    def test_daemon_json_with_no_network_settings_shows_none(self):
        self._write(self.daemon_json, json.dumps({"auths": {"r": {"auth": "c2VjcmV0"}}}))
        out = self.run_inventory()
        self.assertIn("(1 other setting(s) not shown)", out)
        self.assertNotIn("c2VjcmV0", out)

    def test_invalid_daemon_json_is_not_printed(self):
        self._write(self.daemon_json, '{"proxies": "http://u:broken-secret@p", ')
        out = self.run_inventory()
        self.assertIn("(not valid JSON; not printed)", out)
        self.assertNotIn("broken-secret", out)

    def test_missing_daemon_json_prints_no_settings(self):
        out = self.run_inventory()
        self.assertNotIn("network settings of", out)

    def test_daemon_json_probe_failure_is_reported(self):
        self._write(self.daemon_json, json.dumps({"hosts": ["tcp://0.0.0.0:2375"]}))
        self._stub("sudo", textwrap.dedent("""\
            if [ "$1" = test ] && [ "$3" != "%s" ]; then
                echo "sudo: a password is required" >&2; exit 1
            fi
            exec "$@\"""" % self.sudoers))
        out = self.run_inventory()
        self.assertIn("(sudo failed with exit 1; network settings of %s NOT listed)"
                      % self.daemon_json, out)
        self.assertNotIn("tcp://0.0.0.0:2375", out)

    def test_daemon_json_read_failure_is_reported(self):
        self._write(self.daemon_json, json.dumps({"hosts": ["tcp://0.0.0.0:2375"]}))
        self._stub("sudo", textwrap.dedent("""\
            if [ "$1" = cat ] && [ "$2" = "%s" ]; then
                echo "cat: permission denied" >&2; exit 1
            fi
            exec "$@\"""" % self.daemon_json))
        out = self.run_inventory()
        self.assertIn("(read failed with exit 1; network settings NOT listed)", out)
        self.assertIn("cat: permission denied", out)
        self.assertNotIn("not valid JSON", out)
        self.assertNotIn("tcp://0.0.0.0:2375", out)

    def _tunnel_config(self):
        self._stub("cloudflared", "exit 0")
        os.mkdir(os.path.join(self.root, ".cloudflared"))
        config = os.path.join(self.root, ".cloudflared", "config.yml")
        self._write(config, "ingress:\n  - hostname: app.example.com\n")
        return config

    def test_tunnel_config_is_read_through_sudo(self):
        config = self._tunnel_config()
        self._stub("sudo", textwrap.dedent("""\
            if [ "$1" = cat ] && [ "$2" = "%s" ]; then
                echo "  service: http://read-as-root:7780"; exit 0
            fi
            exec "$@\"""" % config))
        out = self.run_inventory()
        self.assertIn("hostnames and services of %s" % config, out)
        self.assertIn("service: http://read-as-root:7780", out)
        self.assertNotIn("app.example.com", out)

    def test_tunnel_config_probe_failure_is_reported(self):
        config = self._tunnel_config()
        self._stub("sudo", textwrap.dedent("""\
            if [ "$1" = test ] && [ "$3" != "%s" ]; then
                echo "sudo: a password is required" >&2; exit 1
            fi
            exec "$@\"""" % self.sudoers))
        out = self.run_inventory()
        self.assertIn("(sudo failed with exit 1; hostnames and services of %s NOT listed)"
                      % config, out)
        self.assertIn("(sudo failed with exit 1; hostnames and services of %s NOT listed)"
                      % self.system_tunnel_config, out)
        self.assertNotIn("app.example.com", out)

    def test_tunnel_config_read_failure_is_reported(self):
        config = self._tunnel_config()
        self._stub("sudo", textwrap.dedent("""\
            if [ "$1" = cat ] && [ "$2" = "%s" ]; then
                echo "cat: permission denied" >&2; exit 1
            fi
            exec "$@\"""" % config))
        out = self.run_inventory()
        self.assertIn("(read of %s failed with exit 1; hostnames and services NOT listed)"
                      % config, out)
        self.assertIn("cat: permission denied", out)
        self.assertNotIn("app.example.com", out)

    def test_missing_tunnel_configs_print_nothing(self):
        self._stub("cloudflared", "exit 0")
        out = self.run_inventory()
        self.assertNotIn("hostnames and services", out)

    def test_system_tunnel_config_is_listed_before_the_user_config(self):
        user_config = self._tunnel_config()
        os.mkdir(os.path.dirname(self.system_tunnel_config))
        self._write(self.system_tunnel_config, textwrap.dedent("""\
            ingress:
              - hostname: system.example.com
                service: http://localhost:7766?token=system-secret
            """))
        out = self.run_inventory()
        system_heading = "hostnames and services of %s" % self.system_tunnel_config
        user_heading = "hostnames and services of %s" % user_config
        self.assertIn(system_heading, out)
        self.assertIn(user_heading, out)
        self.assertLess(out.index(system_heading), out.index(user_heading))
        self.assertIn("hostname: system.example.com", out)
        self.assertIn("service: http://localhost:7766?(removed)", out)
        self.assertNotIn("system-secret", out)
        self.assertIn("hostname: app.example.com", out)


class LinuxInventoryWithoutPythonTests(SecurityInventoryTestBase):

    with_python = False

    def test_daemon_json_is_withheld_when_it_cannot_be_filtered(self):
        self._write(self.daemon_json, '{"proxies": "http://u:nopython-secret@p"}')
        out = self.run_inventory()
        self.assertIn("python3 not installed; not printed", out)
        self.assertNotIn("nopython-secret", out)


class DarwinInventoryTests(SecurityInventoryTestBase):

    stubs = _DARWIN_STUBS

    def test_lists_ipv4_and_ipv6_addresses(self):
        out = self.run_inventory()
        self.assertIn("en0: 192.0.2.10", out)
        self.assertIn("en0: 2001:db8::10", out)
        self.assertIn("en0: fe80::1%en0", out)
        self.assertNotIn("00:00:5e:00:53:01", out)

    def test_lists_tcp_and_udp_listeners(self):
        out = self.run_inventory()
        self.assertIn("lsof -nP -iTCP -sTCP:LISTEN", out)
        self.assertIn("lsof -nP -iUDP", out)

    def test_reports_admin_group_and_every_sudoers_rule(self):
        out = self.run_inventory()
        self.assertIn("GroupMembership: root alice", out)
        self.assertIn("uid 0: root", out)
        self.assertIn("uid 0: backdoor", out)
        self.assertNotIn("uid 0: alice", out)
        self.assertIn("%wheel ALL=(ALL) ALL", out)
        self.assertIn("bob ALL=(ALL) ALL", out)

    def test_account_directory_failure_is_reported(self):
        self._stub("dscl", textwrap.dedent("""\
            if [ "$2" = -list ]; then printf 'root 0\\n'; echo "dscl: DS error" >&2; exit 1; fi
            echo 'GroupMembership: root alice'"""))
        out = self.run_inventory()
        self.assertIn("(dscl . -list /Users UniqueID failed with exit 1; "
                      "uid 0 accounts NOT listed)", out)
        self.assertNotIn("uid 0: root", out)
        self.assertIn("GroupMembership: root alice", out)


if __name__ == "__main__":
    unittest.main()
