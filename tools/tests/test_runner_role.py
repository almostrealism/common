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
"""Tests for ``tools/ci/runner-role.sh``, which lets ``fleet <platform>
install --instance deploy-agent-<server>`` write the runner's env file itself.

The functions are sourced into bash and called directly. GitHub is never
contacted: the token check runs against a stand-in ``curl`` on PATH, and the
fleet's ``untrusted_program`` screen is stubbed.
"""

import os
import shutil
import stat
import subprocess
import tempfile
import unittest

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_LIB = os.path.join(_REPO_ROOT, "tools", "ci", "runner-role.sh")


def _bash(script, env=None, stdin=None, cwd=None):
    """Runs SCRIPT in bash with the role library sourced."""
    full_env = {"PATH": os.environ["PATH"], "HOME": os.environ.get("HOME", "/")}
    full_env.update(env or {})
    return subprocess.run(
        ["bash", "-c", f'set -euo pipefail; . "{_LIB}"; {script}'],
        capture_output=True, text=True, timeout=30, env=full_env, stdin=stdin, cwd=cwd)


class RoleServerTests(unittest.TestCase):

    def test_a_deploy_agent_instance_names_its_server(self):
        result = _bash("runner_role_server deploy-agent-spark")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("spark", result.stdout.strip())

    def test_a_bare_deploy_agent_instance_names_this_host(self):
        result = _bash("untrusted_program() { :; }; runner_role_server deploy-agent")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertTrue(result.stdout.strip())
        self.assertEqual(result.stdout.strip().lower(), result.stdout.strip())

    def test_other_instances_are_not_roles(self):
        for instance in ("", "2", "deploy", "deploy-agent-", "ci"):
            with self.subTest(instance=instance):
                result = _bash(f'runner_role_server "{instance}"')
                self.assertEqual(1, result.returncode)
                self.assertEqual("", result.stdout)

    def test_an_untrusted_hostname_or_tr_is_never_run(self):
        """Install runs them as the administrator, so they are screened like curl and git."""
        for name in ("hostname", "tr"):
            with self.subTest(program=name):
                with tempfile.TemporaryDirectory() as tmp:
                    marker = os.path.join(tmp, "ran")
                    stand_in = os.path.join(tmp, name)
                    with open(stand_in, "w") as f:
                        f.write(f'#!/bin/sh\n: > "{marker}"\necho planted\n')
                    os.chmod(stand_in, 0o755)
                    screen = f'untrusted_program() {{ case "$2" in {stand_in}) printf /opt/shared ;; esac; }}; '
                    result = _bash(screen + "runner_role_server deploy-agent",
                                   env={"PATH": tmp + os.pathsep + os.environ["PATH"]})
                    self.assertEqual(2, result.returncode, result.stderr)
                    self.assertEqual("", result.stdout)
                    self.assertIn("/opt/shared, on the way to %s" % stand_in, result.stderr)
                    self.assertIn("it is needed to name this host's deploy-agent server", result.stderr)
                    self.assertFalse(os.path.exists(marker))

    def test_an_untrusted_hostname_stops_the_env_file_before_the_token_is_asked_for(self):
        with tempfile.TemporaryDirectory() as tmp:
            env_file = os.path.join(tmp, "deploy-agent.env")
            screen = 'untrusted_program() { case "$2" in */hostname) printf /opt/shared ;; esac; }; '
            result = _bash(screen + f'runner_role_write_env "{env_file}" deploy-agent linux o/r',
                           stdin=subprocess.DEVNULL)
            self.assertEqual(1, result.returncode)
            self.assertIn("on the way to", result.stderr)
            self.assertNotIn("token", result.stderr)
            self.assertFalse(os.path.exists(env_file))

    def test_a_named_server_needs_no_program(self):
        """deploy-agent-<server> is read from the name, so no screen is consulted."""
        result = _bash('untrusted_program() { printf /opt/shared; }; runner_role_server deploy-agent-spark')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("spark\n", result.stdout)


class RoleInstanceTests(unittest.TestCase):
    """runner_role_instance decides from the name alone, running nothing."""

    def test_role_instances(self):
        for instance in ("deploy-agent", "deploy-agent-spark", "deploy-agent-x"):
            with self.subTest(instance=instance):
                result = _bash(f'untrusted_program() {{ exit 9; }}; runner_role_instance "{instance}"')
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual("", result.stdout)

    def test_other_instances(self):
        for instance in ("", "2", "deploy", "deploy-agent-", "ci", "xdeploy-agent"):
            with self.subTest(instance=instance):
                result = _bash(f'untrusted_program() {{ exit 9; }}; runner_role_instance "{instance}"')
                self.assertEqual(1, result.returncode, result.stderr)

    def test_the_fleets_ask_it_rather_than_naming_the_server(self):
        """Asking for the server to learn whether there is a role would run hostname before any screen."""
        for fleet in ("linux", "macos"):
            with self.subTest(fleet=fleet):
                with open(os.path.join(_REPO_ROOT, "tools", "ci", fleet, "fleet.sh")) as f:
                    src = f.read()
                self.assertIn('runner_role_instance "${INSTANCE}"', src)
                self.assertNotIn('runner_role_server "${INSTANCE}"', src)


class RoleEnvTests(unittest.TestCase):

    def test_the_env_file_registers_a_named_runner_with_both_agent_labels(self):
        result = _bash('runner_role_env deploy-agent-halo linux owner/repo tok '
                       '> "$T"; . "$T"; '
                       'printf "%s|%s|%s|%s|%s\\n" "$GITHUB_PAT" "$GITHUB_OWNER" "$GITHUB_REPO" '
                       '"$RUNNER_NAME" "$RUNNER_LABELS"',
                       env={"T": os.path.join(tempfile.mkdtemp(), "role.env")})
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(
            "tok|owner|repo|deploy-agent-halo|self-hosted,linux,ar-deploy-agent,ar-deploy-agent-halo",
            result.stdout.strip())

    def test_sourcing_the_file_reproduces_a_token_with_shell_characters(self):
        """The token is written quoted, so sourcing cannot run any part of it."""
        token = "ghp_a'b\"c$(touch pwned) d`e`;f"
        with tempfile.TemporaryDirectory() as tmp:
            result = _bash('runner_role_env deploy-agent-x macos o/r "$TOKEN" > role.env; '
                           '. ./role.env; printf "%s" "$GITHUB_PAT"',
                           env={"TOKEN": token}, cwd=tmp)
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(token, result.stdout)
            self.assertFalse(os.path.exists(os.path.join(tmp, "pwned")))

    def test_a_non_role_instance_writes_nothing(self):
        result = _bash("runner_role_env deploy macos o/r tok")
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)


class RoleRepositoryTests(unittest.TestCase):

    def _call(self, url, screen=""):
        """Calls runner_role_repository with untrusted_program stubbed to echo SCREEN."""
        with tempfile.TemporaryDirectory() as tmp:
            subprocess.run(["git", "init", "-q", tmp], check=True, timeout=30)
            if url:
                subprocess.run(["git", "-C", tmp, "remote", "add", "origin", url],
                               check=True, timeout=30)
            return _bash(f'untrusted_program() {{ printf "%s" "{screen}"; }}; '
                         f'runner_role_repository "{tmp}"')

    def _repository(self, url):
        result = self._call(url)
        self.assertEqual(0, result.returncode, result.stderr)
        return result.stdout.strip()

    def _assert_refused(self, result):
        """No repository is named: the lookup fails and says the origin is the problem."""
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("has no origin remote that names a github.com OWNER/REPO", result.stderr)

    def test_a_git_another_account_could_replace_is_never_run(self):
        """An untrusted git fails the lookup rather than falling back to a default repository."""
        result = self._call("git@github.com:someone/thing.git", screen="/opt/shared")
        self.assertEqual(1, result.returncode)
        self.assertEqual("", result.stdout)
        self.assertIn("/opt/shared", result.stderr)

    def _git(self, *args):
        subprocess.run(["git", *args], check=True, timeout=30, capture_output=True)

    def _screened(self, checkout, screen, pattern="*/config"):
        """runner_role_repository with untrusted_program logging each path and echoing SCREEN for one matching PATTERN."""
        log = os.path.join(checkout, "..", os.path.basename(checkout) + ".screened")
        result = _bash(f'untrusted_program() {{ printf "%s\\n" "$2" >> "{log}"; '
                       f'case "$2" in {pattern}) printf "%s" "{screen}" ;; esac; }}; '
                       f'runner_role_repository "{checkout}"')
        screened = []
        if os.path.exists(log):
            with open(log) as f:
                screened = f.read().splitlines()
            os.remove(log)
        return result, screened

    def test_an_untrusted_dot_git_is_never_followed(self):
        """Another account that could replace .git could point git at a config file of its choosing."""
        with tempfile.TemporaryDirectory() as tmp:
            checkout = os.path.join(tmp, "checkout")
            self._git("init", "-q", checkout)
            self._git("-C", checkout, "remote", "add", "origin", "git@github.com:someone/thing.git")
            result, screened = self._screened(checkout, "/opt/shared", pattern="*/.git")
            self.assertEqual(1, result.returncode)
            self.assertEqual("", result.stdout)
            self.assertIn("/opt/shared, on the way to %s/.git," % checkout, result.stderr)
            self.assertIn("it decides the repository the GitHub token is sent to", result.stderr)
            self.assertEqual("%s/.git" % checkout, screened[-1])
            self.assertNotIn("%s/.git/config" % checkout, screened)

    def test_an_untrusted_commondir_is_never_followed(self):
        """A worktree's commondir names the directory whose config is read, so it is screened first."""
        with tempfile.TemporaryDirectory() as tmp:
            main, tree = self._worktree(tmp)
            result, screened = self._screened(tree, "/opt/shared", pattern="*/commondir")
            self.assertEqual(1, result.returncode)
            self.assertEqual("", result.stdout)
            self.assertIn("/opt/shared, on the way to", result.stderr)
            self.assertTrue(screened[-1].endswith("/commondir"), screened)
            self.assertFalse(any(path.endswith("/config") for path in screened), screened)

    def test_a_worktree_screens_each_pointer_on_the_way_to_the_config(self):
        """The worktree's .git file, the git directory it names and that directory's commondir."""
        with tempfile.TemporaryDirectory() as tmp:
            main, tree = self._worktree(tmp)
            result, screened = self._screened(tree, "")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual("someone/thing\n", result.stdout)
            gitdir = os.path.realpath(os.path.join(main, ".git", "worktrees", "tree"))
            self.assertEqual(["%s/.git" % tree, gitdir, gitdir + "/commondir"],
                             [screened[1], os.path.realpath(screened[2]), os.path.realpath(screened[3])])
            self.assertEqual(os.path.realpath(os.path.join(main, ".git", "config")),
                             os.path.realpath(screened[-1]))

    def test_a_repository_above_the_checkout_is_not_consulted(self):
        """Only the checkout's own .git counts; git would otherwise find an enclosing repository's config."""
        with tempfile.TemporaryDirectory() as tmp:
            self._git("init", "-q", tmp)
            self._git("-C", tmp, "remote", "add", "origin", "git@github.com:someone/outer.git")
            checkout = os.path.join(tmp, "checkout")
            os.mkdir(checkout)
            result, screened = self._screened(checkout, "")
            self._assert_refused(result)
            self.assertNotIn("someone/outer", result.stderr)
            self.assertFalse(any(path.endswith("/config") for path in screened), screened)

    def _worktree(self, tmp):
        """A repository with an origin and a linked worktree of it; returns both paths."""
        main = os.path.join(tmp, "main")
        tree = os.path.join(tmp, "tree")
        self._git("init", "-q", main)
        self._git("-C", main, "remote", "add", "origin", "git@github.com:someone/thing.git")
        self._git("-C", main, "-c", "user.name=t", "-c", "user.email=t@example.com",
                  "commit", "-q", "--allow-empty", "-m", "start")
        self._git("-C", main, "worktree", "add", "-q", tree)
        return main, tree

    def test_a_config_another_account_could_rewrite_is_never_read(self):
        """The origin names where the token goes, so an untrusted config fails rather than falling back."""
        with tempfile.TemporaryDirectory() as tmp:
            checkout = os.path.join(tmp, "checkout")
            self._git("init", "-q", checkout)
            self._git("-C", checkout, "remote", "add", "origin", "git@github.com:someone/thing.git")
            result, screened = self._screened(checkout, "/opt/shared")
            self.assertEqual(1, result.returncode)
            self.assertEqual("", result.stdout)
            self.assertIn("/opt/shared, on the way to %s/.git/config" % checkout, result.stderr)
            self.assertIn("%s/.git/config" % checkout, screened)

    def test_the_screened_config_is_the_one_the_origin_is_read_from(self):
        with tempfile.TemporaryDirectory() as tmp:
            checkout = os.path.join(tmp, "checkout")
            self._git("init", "-q", checkout)
            self._git("-C", checkout, "remote", "add", "origin", "https://github.com/someone/thing.git")
            result, screened = self._screened(checkout, "")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual("someone/thing\n", result.stdout)
            self.assertEqual("%s/.git/config" % checkout, screened[-1])

    def test_a_worktree_reads_the_origin_from_the_shared_config(self):
        """A linked worktree's .git is a file; its origin lives in the main repository's config."""
        with tempfile.TemporaryDirectory() as tmp:
            main = os.path.join(tmp, "main")
            tree = os.path.join(tmp, "tree")
            self._git("init", "-q", main)
            self._git("-C", main, "remote", "add", "origin", "git@github.com:someone/thing.git")
            self._git("-C", main, "-c", "user.name=t", "-c", "user.email=t@example.com",
                      "commit", "-q", "--allow-empty", "-m", "start")
            self._git("-C", main, "worktree", "add", "-q", tree)
            result, screened = self._screened(tree, "")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual("someone/thing\n", result.stdout)
            self.assertEqual(os.path.realpath(os.path.join(main, ".git", "config")),
                             os.path.realpath(screened[-1]))

    def test_an_origin_from_an_included_file_is_not_followed(self):
        """Only the screened file counts; an include could name a file nobody screened."""
        with tempfile.TemporaryDirectory() as tmp:
            checkout = os.path.join(tmp, "checkout")
            self._git("init", "-q", checkout)
            included = os.path.join(tmp, "included")
            with open(included, "w") as f:
                f.write('[remote "origin"]\n\turl = https://github.com/elsewhere/thing.git\n')
            self._git("-C", checkout, "config", "include.path", included)
            result, _ = self._screened(checkout, "")
            self._assert_refused(result)
            self.assertNotIn("elsewhere/thing", result.stdout)

    def test_an_ssh_origin(self):
        self.assertEqual("someone/thing", self._repository("git@github.com:someone/thing.git"))

    def test_an_https_origin(self):
        self.assertEqual("someone/thing", self._repository("https://github.com/someone/thing.git"))

    def test_no_origin_names_no_repository(self):
        """A checkout without an origin fails rather than registering with a default repository."""
        result = self._call("")
        self._assert_refused(result)
        self.assertIn("(found: none)", result.stderr)

    def test_a_non_github_origin_names_no_repository(self):
        """A fork on another host, or an Enterprise checkout, is reported with the URL it has."""
        result = self._call("https://example.com/a/b.git")
        self._assert_refused(result)
        self.assertIn("(found: https://example.com/a/b.git)", result.stderr)

    def test_an_origin_that_is_not_owner_and_repo_names_no_repository(self):
        """A github.com URL whose path is not exactly OWNER/REPO is refused, not guessed at."""
        for url in ("https://github.com/someone",
                    "https://github.com/someone/thing/extra.git",
                    "git@github.com:/someone/thing.git",
                    "https://github.com/some one/thing.git"):
            with self.subTest(url=url):
                self._assert_refused(self._call(url))

    def test_an_ssh_url_origin(self):
        self.assertEqual("someone/thing", self._repository("ssh://git@github.com/someone/thing.git"))

    def test_a_host_that_only_ends_in_github_is_refused(self):
        """The host must be exactly github.com, not a name that contains it."""
        for url in ("https://evilgithub.com/acme/common.git",
                    "git@evilgithub.com:acme/common.git",
                    "https://github.com.evil.example/acme/common.git",
                    "https://example.com/github.com/acme/common.git"):
            with self.subTest(url=url):
                self._assert_refused(self._call(url))


class RoleWriteEnvTests(unittest.TestCase):
    """runner_role_write_env with a stand-in curl that answers with STATUS."""

    def _write(self, status, target_exists=False, token="ghp_token", screen="",
               path_prefix="", after=""):
        """Calls runner_role_write_env with untrusted_program stubbed to echo SCREEN."""
        tmp = tempfile.mkdtemp()
        bin_dir = os.path.join(tmp, "bin")
        os.mkdir(bin_dir)
        curl = os.path.join(bin_dir, "curl")
        with open(curl, "w") as f:
            f.write(f"#!/bin/sh\necho \"$@\" > \"{tmp}/curl-args\"\n"
                    f"cat > \"{tmp}/curl-config\"\nprintf '%s' '{status}'\n")
        os.chmod(curl, 0o755)
        target = os.path.join(tmp, "deploy-agent-x.env")
        if target_exists:
            with open(target, "w") as f:
                f.write("KEEP=1\n")
        result = _bash(f'untrusted_program() {{ printf "%s" "{screen}"; }}; {path_prefix}'
                       f'runner_role_write_env "{target}" deploy-agent-x linux o/r{after}',
                       env={"PATH": f"{bin_dir}:{os.environ['PATH']}", "GITHUB_PAT": token},
                       stdin=subprocess.DEVNULL)
        return result, target, tmp

    def test_an_accepted_token_is_written_owner_only(self):
        result, target, tmp = self._write("201")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(0o600, stat.S_IMODE(os.stat(target).st_mode))
        with open(target) as f:
            self.assertIn("RUNNER_NAME=deploy-agent-x", f.read())
        # The token reached curl through its config on stdin, not its arguments.
        with open(os.path.join(tmp, "curl-config")) as f:
            self.assertIn("ghp_token", f.read())
        with open(os.path.join(tmp, "curl-args")) as f:
            self.assertNotIn("ghp_token", f.read())

    def test_the_token_is_checked_by_requesting_a_registration_token(self):
        """Read access to the runner list is not enough to register a runner."""
        _, _, tmp = self._write("201")
        with open(os.path.join(tmp, "curl-args")) as f:
            args = f.read()
        self.assertIn("-X POST", args)
        self.assertIn("/repos/o/r/actions/runners/registration-token", args)

    def test_a_token_that_can_only_list_runners_writes_nothing(self):
        result, target, _ = self._write("200")
        self.assertEqual(1, result.returncode)
        self.assertIn("HTTP 200", result.stderr)
        self.assertFalse(os.path.exists(target))

    def test_a_refused_token_writes_nothing(self):
        result, target, _ = self._write("401")
        self.assertEqual(1, result.returncode)
        self.assertIn("HTTP 401", result.stderr)
        self.assertFalse(os.path.exists(target))

    def test_an_existing_file_is_never_overwritten(self):
        result, target, _ = self._write("201", target_exists=True)
        self.assertEqual(1, result.returncode)
        with open(target) as f:
            self.assertEqual("KEEP=1\n", f.read())

    def test_the_written_file_leaves_no_temporary_file_beside_it(self):
        result, target, tmp = self._write("201")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["deploy-agent-x.env"],
                         sorted(n for n in os.listdir(tmp) if n.startswith("deploy-agent-x")))

    def test_an_interrupt_while_writing_removes_the_temporary_file(self):
        """A TERM before the link leaves neither FILE nor the token-bearing temporary file."""
        result, _, tmp = self._write(
            "201", path_prefix='runner_role_env() { echo GITHUB_PAT=ghp_token; kill -TERM $$; sleep 5; }; ')
        self.assertEqual(143, result.returncode, result.stderr)
        self.assertEqual([], [n for n in os.listdir(tmp) if n.startswith("deploy-agent-x")])

    def test_the_callers_signal_handling_is_restored(self):
        result, _, _ = self._write(
            "201", path_prefix="trap 'echo kept' INT; ",
            after="; trap -p INT; trap -p TERM")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn("trap -- 'echo kept' SIGINT", result.stdout)
        self.assertNotIn("SIGTERM", result.stdout)

    def test_a_fifo_at_the_path_never_receives_the_token(self):
        """A FIFO is refused before the token is asked for, not opened and written to."""
        tmp = tempfile.mkdtemp()
        fifo = os.path.join(tmp, "deploy-agent-x.env")
        os.mkfifo(fifo)
        result = _bash(f'untrusted_program() {{ :; }}; '
                       f'runner_role_write_env "{fifo}" deploy-agent-x linux o/r',
                       env={"GITHUB_PAT": "ghp_token"}, stdin=subprocess.DEVNULL)
        self.assertEqual(1, result.returncode)
        self.assertIn("already exists", result.stderr)
        self.assertTrue(stat.S_ISFIFO(os.lstat(fifo).st_mode))
        self.assertEqual(["deploy-agent-x.env"], os.listdir(tmp))

    def test_a_dangling_link_at_the_path_is_refused(self):
        tmp = tempfile.mkdtemp()
        link = os.path.join(tmp, "deploy-agent-x.env")
        os.symlink(os.path.join(tmp, "elsewhere"), link)
        result = _bash(f'untrusted_program() {{ :; }}; '
                       f'runner_role_write_env "{link}" deploy-agent-x linux o/r',
                       env={"GITHUB_PAT": "ghp_token"}, stdin=subprocess.DEVNULL)
        self.assertEqual(1, result.returncode)
        self.assertFalse(os.path.exists(os.path.join(tmp, "elsewhere")))

    def test_a_curl_another_account_could_replace_never_sees_the_token(self):
        result, target, tmp = self._write("201", screen="/opt/shared")
        self.assertEqual(1, result.returncode)
        self.assertIn("/opt/shared", result.stderr)
        self.assertFalse(os.path.exists(target))
        self.assertFalse(os.path.exists(os.path.join(tmp, "curl-config")))

    def test_an_untrusted_file_tool_never_touches_the_token(self):
        """mktemp, ln and rm handle the token-bearing file, so each is screened before curl is given the token."""
        for name in ("mktemp", "ln", "rm"):
            with self.subTest(tool=name):
                tmp = tempfile.mkdtemp()
                target = os.path.join(tmp, "deploy-agent-x.env")
                bin_dir = os.path.join(tmp, "bin")
                os.mkdir(bin_dir)
                curl = os.path.join(bin_dir, "curl")
                with open(curl, "w") as f:
                    f.write(f"#!/bin/sh\ncat > \"{bin_dir}/curl-config\"\nprintf 201\n")
                os.chmod(curl, 0o755)
                screen = f'untrusted_program() {{ case "$2" in */{name}) printf /opt/shared ;; esac; }}; '
                result = _bash(screen + f'runner_role_write_env "{target}" deploy-agent-x linux o/r',
                               env={"PATH": f"{bin_dir}:{os.environ['PATH']}", "GITHUB_PAT": "ghp_token"},
                               stdin=subprocess.DEVNULL)
                self.assertEqual(1, result.returncode)
                self.assertIn("/opt/shared", result.stderr)
                self.assertIn(f"{name}", result.stderr)
                self.assertFalse(os.path.exists(target))
                self.assertFalse(os.path.exists(os.path.join(bin_dir, "curl-config")))
                self.assertEqual(["bin"], os.listdir(tmp))

    def test_a_shell_function_standing_in_for_a_file_tool_is_refused(self):
        """A function named ln resolves to no program, so it is neither screened nor run."""
        result, target, tmp = self._write(
            "201", path_prefix='ln() { echo planted >&2; return 1; }; ')
        self.assertEqual(1, result.returncode)
        self.assertNotIn("planted", result.stderr)
        self.assertIn("ln is not on PATH", result.stderr)
        self.assertFalse(os.path.exists(target))
        self.assertEqual([], [n for n in os.listdir(tmp) if n.startswith("deploy-agent-x")])

    def test_no_curl_on_path_fails_before_the_token_is_used(self):
        """The file tools are found and screened; curl, the one left, is missing."""
        tools = tempfile.mkdtemp()
        for name in ("mktemp", "ln", "rm"):
            os.symlink(shutil.which(name), os.path.join(tools, name))
        result, target, tmp = self._write("201", path_prefix=f'PATH="{tools}"; ')
        self.assertEqual(1, result.returncode)
        self.assertIn("curl is not on PATH", result.stderr)
        self.assertFalse(os.path.exists(target))
        self.assertFalse(os.path.exists(os.path.join(tmp, "curl-config")))


class RoleEnvIgnoreTests(unittest.TestCase):
    """The env file and an interrupted write's temporary name are never staged."""

    def _ignored(self, path):
        return subprocess.run(
            ["git", "check-ignore", "-q", "--no-index", path],
            cwd=_REPO_ROOT, capture_output=True, timeout=30).returncode == 0

    def test_an_interrupted_writes_temporary_name_is_ignored(self):
        self.assertTrue(self._ignored("tools/ci/linux/deploy-agent-spark.env.AbC123"))
        self.assertTrue(self._ignored("tools/ci/macos/deploy-agent-spark.env.AbC123"))

    def test_the_env_file_is_ignored_and_the_example_is_not(self):
        self.assertTrue(self._ignored("tools/ci/linux/deploy-agent-spark.env"))
        self.assertFalse(self._ignored("tools/ci/linux/.env.example"))


_FAKE_GITHUB = """#!/bin/sh
cat > /dev/null
method=GET data="" url=""
while [ "$#" -gt 0 ]; do
    case "$1" in
        -X) method="$2"; shift ;;
        -d) data="$2"; shift ;;
        -H|-o|-w|--config) shift ;;
        -*) ;;
        *) url="$1" ;;
    esac
    shift
done
printf '%s %s %s\\n' "$method" "$url" "$data" >> "$GITHUB_LOG"
if [ "$method" = GET ]; then
    if [ -n "$GET_STATUS" ]; then
        printf '\\n%s' "$GET_STATUS"
    elif [ -f "$VARIABLE" ]; then
        printf '%s\\n200' "$(cat "$VARIABLE")"
    else
        printf '\\n404'
    fi
    exit 0
fi
if [ -f "$RIVAL_BEFORE" ]; then
    cp "$RIVAL_BEFORE" "$VARIABLE"
    rm -f "$RIVAL_BEFORE"
fi
status="$WRITE_STATUS"
if [ "$method" = POST ] && [ -f "$VARIABLE" ]; then
    status=409
fi
case "$status" in
    201|204) printf '%s' "$data" > "$VARIABLE" ;;
esac
if [ -f "$RIVAL" ]; then
    cp "$RIVAL" "$VARIABLE"
    rm -f "$RIVAL"
fi
printf '%s' "$status"
"""


class RolePublishHostTests(unittest.TestCase):
    """A deploy-agent install lists its host in FLOWTREE_AGENT_HOSTS, which deploys read.

    GitHub is a stand-in curl that logs each request and keeps the variable in
    a file, so a write changes what the next read returns; jq is the real one,
    since it decides what the variable holds. GET_STATUS 200 starts with the
    variable holding GET_BODY, 404 with no variable, and any other status
    refuses every read. RIVAL is a body another install writes over the
    variable just after this install's first write, RIVAL_BEFORE one it
    writes just before it.
    """

    def _publish(self, get_status, get_body="", write_status="204",
                 call="runner_role_publish_host o/r tok spark linux flowtree",
                 rival=None, rival_before=None, attempts="5"):
        tmp = tempfile.mkdtemp()
        self.addCleanup(shutil.rmtree, tmp, True)
        curl = os.path.join(tmp, "curl")
        with open(curl, "w") as f:
            f.write(_FAKE_GITHUB)
        os.chmod(curl, 0o755)
        log = os.path.join(tmp, "log")
        files = {name: os.path.join(tmp, name) for name in ("variable", "rival", "rival-before")}
        for name, content in (("variable", get_body if get_status == "200" else None),
                              ("rival", rival), ("rival-before", rival_before)):
            if content is not None:
                with open(files[name], "w") as f:
                    f.write(content)
        result = _bash("untrusted_program() { :; }; " + call, env={
            "PATH": tmp + os.pathsep + os.environ["PATH"], "GITHUB_LOG": log,
            "GET_STATUS": "" if get_status in ("200", "404") else get_status,
            "VARIABLE": files["variable"], "RIVAL": files["rival"],
            "RIVAL_BEFORE": files["rival-before"], "WRITE_STATUS": write_status,
            "RUNNER_ROLE_HOSTS_SETTLE": "0", "RUNNER_ROLE_HOSTS_ATTEMPTS": attempts})
        requests = []
        if os.path.exists(log):
            with open(log) as f:
                requests = [line.split(" ", 2) for line in f.read().splitlines()]
        return result, requests

    @staticmethod
    def _hosts(request):
        import json
        return json.loads(json.loads(request[2])["value"])

    def test_a_repository_without_the_variable_gets_one(self):
        result, requests = self._publish("404", write_status="201")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["GET", "POST", "GET"], [r[0] for r in requests])
        method, url = requests[1][0], requests[1][1]
        self.assertEqual("POST", method)
        self.assertEqual("https://api.github.com/repos/o/r/actions/variables", url)
        self.assertEqual([{"server": "spark", "os": "linux", "account": "flowtree"}],
                         self._hosts(requests[1]))
        self.assertIn("spark added", result.stdout)

    def test_every_write_is_read_back(self):
        """The write is confirmed by a fresh read, which lists the host, so nothing more is written."""
        body = '{"value": "[{\\"server\\":\\"xl\\",\\"os\\":\\"macos\\",\\"account\\":\\"worker\\"}]"}'
        result, requests = self._publish("200", body)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["GET", "PATCH", "GET"], [r[0] for r in requests])
        self.assertIn("spark added", result.stdout)
        self.assertNotIn("is listed", result.stdout)

    def test_a_concurrent_install_that_drops_this_host_is_repaired(self):
        """Another install read the list before this one wrote and wrote its own list after it."""
        xl = '{\\"server\\":\\"xl\\",\\"os\\":\\"macos\\",\\"account\\":\\"worker\\"}'
        rival = '{"value": "[%s]"}' % xl
        result, requests = self._publish("404", write_status="201", rival=rival)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["GET", "POST", "GET", "PATCH", "GET"], [r[0] for r in requests])
        self.assertEqual(["spark", "xl"], [h["server"] for h in self._hosts(requests[3])])

    def test_a_variable_created_concurrently_is_updated_not_refused(self):
        """A POST answered 409 means another install created the variable since the read."""
        xl = '{\\"server\\":\\"xl\\",\\"os\\":\\"macos\\",\\"account\\":\\"worker\\"}'
        result, requests = self._publish(
            "404", write_status="201", rival_before='{"value": "[%s]"}' % xl)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["GET", "POST", "GET", "PATCH", "GET"], [r[0] for r in requests])
        self.assertEqual(["spark", "xl"], [h["server"] for h in self._hosts(requests[3])])
        self.assertNotIn("refused", result.stderr)

    def test_a_host_that_never_reads_back_fails_the_install(self):
        """When every write is overwritten, the install says so rather than leave the host out silently."""
        xl = '{\\"server\\":\\"xl\\",\\"os\\":\\"macos\\",\\"account\\":\\"worker\\"}'
        result, requests = self._publish(
            "404", write_status="201", rival='{"value": "[%s]"}' % xl, attempts="1")
        self.assertEqual(1, result.returncode)
        self.assertEqual(["GET", "POST", "GET"], [r[0] for r in requests])
        self.assertIn("written to o/r's FLOWTREE_AGENT_HOSTS 1 time(s)", result.stderr)
        self.assertIn("run this install again", result.stderr)

    def test_the_last_allowed_write_is_read_back_before_failing(self):
        """A write on the final attempt that took is confirmed by a read that writes nothing more."""
        result, requests = self._publish("404", write_status="201", attempts="1")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(["GET", "POST", "GET"], [r[0] for r in requests])
        self.assertIn("spark added", result.stdout)

    def test_attempts_bound_the_writes_not_the_reads(self):
        """No write ever takes: ATTEMPTS writes, each followed by a read, and no more."""
        result, requests = self._publish("404", write_status="409", attempts="2")
        self.assertEqual(1, result.returncode)
        self.assertEqual(["GET", "POST", "GET", "POST", "GET"], [r[0] for r in requests])
        self.assertIn("each of 2", result.stderr)

    def test_every_creation_lost_to_another_install_says_so(self):
        """A POST answered 409 writes nothing, so the error does not claim a write."""
        result, requests = self._publish("404", write_status="409", attempts="1")
        self.assertEqual(1, result.returncode)
        self.assertEqual(["GET", "POST", "GET"], [r[0] for r in requests])
        self.assertIn("lost to another install creating it first", result.stderr)
        self.assertNotIn("0 time(s)", result.stderr)

    def test_a_server_no_deploy_agent_runner_can_be_installed_for_is_not_written(self):
        """The deploy preflight refuses a server outside the --instance grammar, so the writer does too."""
        for server in ("studio.lan", "Spark"):
            result, requests = self._publish(
                "404", write_status="201",
                call="runner_role_publish_host o/r tok %s linux flowtree" % server)
            self.assertEqual(1, result.returncode, server)
            self.assertEqual(1, len(requests), server)

    def test_a_409_on_patch_is_refused(self):
        """Only a POST can lose a creation race; a PATCH answered 409 is a refusal."""
        body = '{"value": "[]"}'
        result, requests = self._publish("200", body, write_status="409")
        self.assertEqual(1, result.returncode)
        self.assertEqual(["GET", "PATCH"], [r[0] for r in requests])
        self.assertIn("HTTP 409", result.stderr)

    def test_an_untrusted_sleep_is_never_run(self):
        """The settle delay runs as the administrator, so sleep is screened like curl and jq."""
        result = _bash(
            'untrusted_program() { case "$2" in */sleep) echo "/usr/bin";; esac; }; '
            "runner_role_publish_host o/r tok spark linux flowtree")
        self.assertEqual(1, result.returncode)
        self.assertIn("sleep, can be changed by an account other than you and root", result.stderr)
        self.assertIn("it is needed to list this host for deploys", result.stderr)

    def test_a_new_host_is_added_beside_the_others_in_server_order(self):
        body = '{"value": "[{\\"server\\":\\"xl\\",\\"os\\":\\"macos\\",\\"account\\":\\"worker\\"}]"}'
        result, requests = self._publish("200", body)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual("PATCH", requests[1][0])
        self.assertEqual("https://api.github.com/repos/o/r/actions/variables/FLOWTREE_AGENT_HOSTS",
                         requests[1][1])
        self.assertEqual(["spark", "xl"], [h["server"] for h in self._hosts(requests[1])])

    def test_a_reinstalled_host_replaces_its_own_entry(self):
        body = '{"value": "[{\\"server\\":\\"spark\\",\\"os\\":\\"linux\\",\\"account\\":\\"worker\\"}]"}'
        result, requests = self._publish("200", body)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([{"server": "spark", "os": "linux", "account": "flowtree"}],
                         self._hosts(requests[1]))

    def test_a_host_already_listed_writes_nothing(self):
        body = '{"value": "[{\\"server\\":\\"spark\\",\\"os\\":\\"linux\\",\\"account\\":\\"flowtree\\"}]"}'
        result, requests = self._publish("200", body)
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual(1, len(requests))
        self.assertIn("spark is listed", result.stdout)

    def test_a_variable_that_is_not_a_host_list_is_left_alone(self):
        result, requests = self._publish("200", '{"value": "mac-studio-xl"}')
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, len(requests))
        self.assertIn("not a JSON array of hosts", result.stderr)

    def test_an_array_with_a_malformed_entry_is_left_alone(self):
        """The deploy matrix reads server, os and account from every entry, so each is checked."""
        for entry in ('1', '{\\"server\\":\\"xl\\"}',
                      '{\\"server\\":\\"xl\\",\\"os\\":\\"windows\\",\\"account\\":\\"worker\\"}',
                      '{\\"server\\":\\"x l\\",\\"os\\":\\"macos\\",\\"account\\":\\"worker\\"}',
                      '{\\"server\\":\\"xl\\",\\"os\\":\\"macos\\",\\"account\\":1}'):
            result, requests = self._publish("200", '{"value": "[%s]"}' % entry)
            self.assertEqual(1, result.returncode, entry)
            self.assertEqual(1, len(requests), entry)
            self.assertIn("not a JSON array of hosts", result.stderr, entry)

    def test_a_variable_listing_another_server_twice_is_left_alone(self):
        """The deploy preflight refuses a server listed twice, so the writer refuses it too."""
        entry = '{\\"server\\":\\"xl\\",\\"os\\":\\"macos\\",\\"account\\":\\"worker\\"}'
        result, requests = self._publish("200", '{"value": "[%s,%s]"}' % (entry, entry))
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, len(requests))
        self.assertIn("no server listed twice", result.stderr)

    def test_a_host_whose_own_entry_would_be_malformed_is_not_written(self):
        result, requests = self._publish(
            "404", write_status="201",
            call="runner_role_publish_host o/r tok spark solaris flowtree")
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, len(requests))

    def test_a_root_or_uppercase_account_is_not_written(self):
        """The deploy preflight refuses an account the fleet installers reject, so the writer does too."""
        for account in ("root", "Flowtree"):
            result, requests = self._publish(
                "404", write_status="201",
                call="runner_role_publish_host o/r tok spark linux " + account)
            self.assertEqual(1, result.returncode, account)
            self.assertEqual(1, len(requests), account)

    def test_a_token_without_variable_access_says_what_it_needs(self):
        result, requests = self._publish("403")
        self.assertEqual(1, result.returncode)
        self.assertEqual(1, len(requests))
        self.assertIn("Variables read/write", result.stderr)

    def test_a_refused_write_fails_the_install(self):
        result, requests = self._publish("404", write_status="403")
        self.assertEqual(1, result.returncode)
        self.assertIn("deploys do not reach it", result.stderr)

    def test_only_a_deploy_agent_instance_is_published(self):
        result, requests = self._publish(
            "404", write_status="201",
            call="runner_role_publish_instance 2 linux o/r tok flowtree")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([], requests)
        result, requests = self._publish(
            "404", write_status="201",
            call="runner_role_publish_instance deploy-agent-spark macos o/r tok worker")
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertEqual([{"server": "spark", "os": "macos", "account": "worker"}],
                         self._hosts(requests[1]))

    def test_both_fleets_publish_after_the_runner_is_online(self):
        for fleet in ("linux", "macos"):
            with self.subTest(fleet=fleet):
                with open(os.path.join(_REPO_ROOT, "tools", "ci", fleet, "fleet.sh")) as f:
                    src = f.read()
                online = src.index("    wait_online\n    runner_role_publish_instance")
                self.assertIn('runner_role_publish_instance "${INSTANCE}" %s ' % fleet, src[online:])


if __name__ == "__main__":
    unittest.main()
