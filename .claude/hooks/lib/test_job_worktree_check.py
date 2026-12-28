#!/usr/bin/env python3
"""Tests for job_worktree_check.py and agent_session.py.

Run from the repo root:

    python3 -m unittest discover -s .claude/hooks/lib -p "test_job_worktree_check.py" -v

The worktree cases build a scratch repository with a real linked worktree, so
the hook's git queries run exactly as they do in a session.
"""
import importlib.util
import json
import os
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

HERE = os.path.dirname(os.path.abspath(__file__))
CORE_PATH = os.path.join(HERE, "job_worktree_check.py")
sys.path.insert(0, HERE)

import agent_session  # noqa: E402


def _load_core():
    spec = importlib.util.spec_from_file_location("job_worktree_check", CORE_PATH)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def _git(cwd, *args):
    subprocess.run(["git", "-C", cwd, *args], check=True, capture_output=True, text=True)


class AgentSessionTests(unittest.TestCase):
    """How a hook tells a FlowTree job from an interactive session."""

    def test_marker_marks_a_job(self):
        self.assertTrue(agent_session.is_flowtree_job({"AR_FLOWTREE_JOB": "1"}))

    def test_legacy_workstream_url_marks_a_job(self):
        self.assertTrue(agent_session.is_flowtree_job(
            {"AR_WORKSTREAM_URL": "http://controller/api/workstreams/w1"}))

    def test_interactive_session_is_not_a_job(self):
        self.assertFalse(agent_session.is_flowtree_job({"HOME": "/home/dev"}))
        self.assertFalse(agent_session.is_flowtree_job({"AR_FLOWTREE_JOB": "  "}))


class JobWorktreeTests(unittest.TestCase):
    """job_worktree_check.decide against a repository with a linked worktree."""

    @classmethod
    def setUpClass(cls):
        cls.core = _load_core()
        cls.root = os.path.realpath(tempfile.mkdtemp(prefix="job-worktree-"))
        cls.project = os.path.join(cls.root, "project")
        cls.tree = os.path.join(cls.root, "other-tree")
        cls.unrelated = os.path.join(cls.root, "unrelated")
        for repo in (cls.project, cls.unrelated):
            os.makedirs(repo)
            _git(repo, "init", "-q")
            _git(repo, "-c", "user.name=t", "-c", "user.email=t@example.com",
                 "commit", "-q", "--allow-empty", "-m", "init")
        _git(cls.project, "worktree", "add", "-q", "-b", "side", cls.tree)
        cls.job = {"AR_FLOWTREE_JOB": "1", "CLAUDE_PROJECT_DIR": cls.project}
        cls.interactive = {"CLAUDE_PROJECT_DIR": cls.project}

    @classmethod
    def tearDownClass(cls):
        shutil.rmtree(cls.root, ignore_errors=True)

    def _decide(self, tool, tool_input, cwd=None, env=None):
        payload = {"tool_name": tool, "tool_input": tool_input, "cwd": cwd or self.project}
        return self.core.decide(payload, env if env is not None else self.job)

    def assertBlocked(self, decision):
        self.assertEqual(decision["action"], "block", decision)
        self.assertIn("BLOCKED: no session may work in another git worktree", decision["reason"])

    def assertAllowed(self, decision):
        self.assertEqual(decision["action"], "allow", decision)

    def test_enter_worktree_blocked_in_job(self):
        self.assertBlocked(self._decide("EnterWorktree", {}))

    def test_worktree_isolated_subagent_blocked_in_job(self):
        for tool in ("Agent", "Task"):
            self.assertBlocked(self._decide(tool, {"prompt": "x", "isolation": "worktree"}))

    def test_subagent_without_isolation_allowed_in_job(self):
        self.assertAllowed(self._decide("Agent", {"prompt": "x"}))

    def test_edit_in_other_worktree_blocked_in_job(self):
        for tool in ("Edit", "Write", "MultiEdit"):
            decision = self._decide(tool, {"file_path": os.path.join(self.tree, "a.txt")})
            self.assertBlocked(decision)
            self.assertIn(self.tree, decision["reason"])
        self.assertBlocked(self._decide(
            "NotebookEdit", {"notebook_path": os.path.join(self.tree, "n.ipynb")}))

    def test_edit_in_new_directory_of_other_worktree_blocked_in_job(self):
        path = os.path.join(self.tree, "not", "yet", "there.txt")
        self.assertBlocked(self._decide("Write", {"file_path": path}))

    def test_edit_in_own_tree_allowed_in_job(self):
        self.assertAllowed(self._decide("Edit", {"file_path": os.path.join(self.project, "a.txt")}))
        self.assertAllowed(self._decide("Write", {"file_path": "relative/b.txt"}))

    def test_edit_outside_the_repository_allowed_in_job(self):
        self.assertAllowed(self._decide("Write", {"file_path": os.path.join(self.unrelated, "c")}))
        self.assertAllowed(self._decide("Write", {"file_path": os.path.join(self.root, "d")}))

    def test_bash_from_other_worktree_blocked_in_job(self):
        self.assertBlocked(self._decide("Bash", {"command": "git status"}, cwd=self.tree))

    def test_bash_moving_into_other_worktree_blocked_in_job(self):
        for command in (f"cd {self.tree} && echo x > a.txt",
                        f"pushd {self.tree}; make",
                        f"git -C {self.tree} add a.txt",
                        "cd ../other-tree && git add -A"):
            self.assertBlocked(self._decide("Bash", {"command": command}))

    def test_bash_in_own_tree_allowed_in_job(self):
        for command in ("git status", f"cd {self.project}/sub && ls",
                        f"git -C {self.unrelated} status", "git worktree list"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_interactive_session_unaffected(self):
        """Named for the exemption interactive sessions once had. They are held to the same rule:
        a session's hooks guard only the tree it was started in, so another worktree escapes them."""
        env = self.interactive
        self.assertBlocked(self._decide("EnterWorktree", {}, env=env))
        self.assertBlocked(self._decide("Agent", {"prompt": "x", "isolation": "worktree"}, env=env))
        self.assertBlocked(self._decide(
            "Edit", {"file_path": os.path.join(self.tree, "a.txt")}, env=env))
        self.assertBlocked(self._decide("Bash", {"command": "git status"}, cwd=self.tree, env=env))
        self.assertBlocked(self._decide(
            "Bash", {"command": f"cd {self.tree} && git push"}, env=env))

    def test_mcp_tool_pointed_at_other_worktree_blocked(self):
        for tool, argument in (("mcp__ar-commit__commit", "repo_path"),
                               ("mcp__ar-build-validator__start_validation", "project"),
                               ("mcp__ar-test-runner__start_test_run", "working_directory")):
            decision = self._decide(tool, {argument: self.tree}, env=self.interactive)
            self.assertBlocked(decision)
            self.assertIn(argument, decision["reason"])
        self.assertBlocked(self._decide("mcp__ar-commit__commit", {"repo_path": "../other-tree"},
                                        env=self.interactive))

    def test_home_relative_path_into_other_worktree_blocked(self):
        """A leading ``~`` is expanded, as the commit tool and the shell expand it, rather
        than being joined under the project as a literal directory named ``~``."""
        with mock.patch.dict(os.environ, {"HOME": self.root}):
            decision = self._decide("mcp__ar-commit__commit", {"repo_path": "~/other-tree"},
                                    env=self.interactive)
            self.assertBlocked(decision)
            self.assertIn(self.tree, decision["reason"])
            self.assertBlocked(self._decide("Write", {"file_path": "~/other-tree/a.txt"}))
            self.assertBlocked(self._decide("Bash", {"command": "cd ~/other-tree && git add -A"}))
            self.assertAllowed(self._decide("mcp__ar-commit__commit", {"repo_path": "~/project"},
                                            env=self.interactive))
            self.assertAllowed(self._decide("Write", {"file_path": "~/unrelated/c"}))

    def _assert_bash_blocked(self, command, env=None):
        self.assertBlocked(self._decide("Bash", {"command": command}, env=env))

    def test_cd_double_dash_into_other_worktree_blocked(self):
        self._assert_bash_blocked("cd -- ../other-tree && git push")

    def test_cd_physical_option_into_other_worktree_blocked(self):
        self._assert_bash_blocked("cd -P ../other-tree")
        self._assert_bash_blocked(f"cd -Pe {self.tree} && git push")

    def test_cd_logical_option_into_other_worktree_blocked(self):
        self._assert_bash_blocked(f"cd -L {self.tree}")

    def test_cd_exit_status_option_into_other_worktree_blocked(self):
        self._assert_bash_blocked("cd -P -e -- ../other-tree && git add -A")

    def test_cd_xattr_option_into_other_worktree_blocked(self):
        self._assert_bash_blocked(f"cd -@ {self.tree}")

    def test_pushd_no_change_option_into_other_worktree_blocked(self):
        self._assert_bash_blocked(f"pushd -n {self.tree}; git push")

    def test_cd_previous_directory_blocked_as_unresolvable(self):
        """``cd -`` goes to the previous directory, which the hook cannot know."""
        self._assert_bash_blocked("cd - && git push")
        self._assert_bash_blocked("cd -")

    def test_pushd_stack_rotation_blocked_as_unresolvable(self):
        self._assert_bash_blocked("pushd +1 && git push")

    def test_cd_options_into_own_tree_allowed(self):
        for command in (f"cd -P {self.project}/sub && ls", f"cd -- {self.project}",
                        f"cd -L {self.unrelated}", "cd && ls"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_cd_dollar_home_into_other_worktree_blocked(self):
        env = dict(self.job, HOME=self.root)
        self._assert_bash_blocked('cd "$HOME/other-tree" && git push', env=env)

    def test_cd_braced_home_into_other_worktree_blocked(self):
        env = dict(self.job, HOME=self.root)
        self._assert_bash_blocked("cd ${HOME}/other-tree && git push", env=env)

    def test_git_dash_c_with_known_variable_into_other_worktree_blocked(self):
        env = dict(self.job, SCRATCH=self.root)
        self._assert_bash_blocked('git -C "$SCRATCH/other-tree" push', env=env)

    def test_unexpanded_variable_target_blocked_as_unresolvable(self):
        env = dict(self.job)
        env.pop("UNSET_WORKTREE_VAR", None)
        for command in ('git -C "$UNSET_WORKTREE_VAR/x" push',
                        "cd ${UNSET_WORKTREE_VAR}/x && git push",
                        'cd "$(git rev-parse --show-toplevel)/../other-tree"'):
            self._assert_bash_blocked(command, env=env)

    def test_known_variable_into_own_tree_allowed(self):
        env = dict(self.job, HOME=self.root, SCRATCH=self.root)
        for command in ('cd "$HOME/project/sub" && ls', "git -C ${SCRATCH}/unrelated status"):
            self.assertAllowed(self._decide("Bash", {"command": command}, env=env))

    def test_git_global_options_before_dash_c_into_other_worktree_blocked(self):
        for command in (f"git -c core.quotePath=false -C {self.tree} status",
                        "git --no-pager -C ../other-tree push",
                        "git -c a=b --git-dir .git -C ../other-tree add -A",
                        f"/usr/bin/git -c a=b -C {self.tree} push"):
            self._assert_bash_blocked(command)

    def test_git_work_tree_option_into_other_worktree_blocked(self):
        self._assert_bash_blocked("git --work-tree=../other-tree add -A")
        self._assert_bash_blocked(f"git --work-tree {self.tree} status")

    def test_git_dash_c_options_chain(self):
        """``git -C a -C b`` runs in ``a/b``, so the second is resolved from the first."""
        self._assert_bash_blocked(f"git -C {self.root} -C other-tree push")
        self._assert_bash_blocked("git -C .. --work-tree other-tree status")
        self.assertAllowed(self._decide("Bash", {"command": f"git -C {self.root} -C unrelated log"}))

    def test_git_global_options_into_own_tree_allowed(self):
        for command in (f"git -c core.quotePath=false -C {self.unrelated} status",
                        "git -c user.name=x status", "git --no-pager log -C",
                        f"git --work-tree={self.project} status"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_shell_wrapper_into_other_worktree_blocked(self):
        for command in ("bash -c 'cd ../other-tree && git push'",
                        'sh -c "git -C ../other-tree push"',
                        "zsh -lc 'cd -P ../other-tree'",
                        "eval 'cd ../other-tree && git add -A'",
                        "bash -c \"bash -c 'cd ../other-tree'\"",
                        "cd .. && bash -c 'cd other-tree && git push'"):
            self._assert_bash_blocked(command)

    def test_shell_wrapper_with_valued_options_into_other_worktree_blocked(self):
        """``-o pipefail`` and similar take a value, which is not the script the shell runs."""
        for command in ("bash -o pipefail -c 'cd ../other-tree && git push'",
                        "bash -euo pipefail -c 'cd ../other-tree && git push'",
                        "bash +O extglob -c 'git -C ../other-tree push'",
                        "bash +e -c 'cd ../other-tree'",
                        "sh --rcfile /dev/null -c 'cd ../other-tree'"):
            self._assert_bash_blocked(command)
        self.assertAllowed(self._decide("Bash", {"command": "bash -o pipefail -c 'cd sub && ls'"}))

    def test_env_chdir_into_other_worktree_blocked(self):
        for command in ("env -C ../other-tree git push",
                        "env -C../other-tree git push",
                        "env --chdir=../other-tree git push",
                        "env --chdir ../other-tree git push",
                        "/usr/bin/env -i -C ../other-tree git push",
                        "env -iC ../other-tree git push",
                        "env FOO=1 -u BAR -C ../other-tree git push",
                        "env -C .. git -C other-tree push",
                        "env -C .. bash -c 'cd other-tree'",
                        "env -S 'git -C ../other-tree push'",
                        f"env --split-string='git -C {self.tree} push'"):
            self._assert_bash_blocked(command)

    def test_env_chdir_moves_only_its_own_command(self):
        """``env -C`` runs one command elsewhere; the next command starts where the shell is."""
        for command in ("env -C .. ls && git -C other-tree status",
                        "env -C .. ls; cd other-tree",
                        "env -u other-tree git status",
                        f"env -C {self.unrelated} git status",
                        "env -- -C ../other-tree"):
            self.assertAllowed(self._decide("Bash", {"command": command}))
        self._assert_bash_blocked("env -C ../other-tree ls && cd .. && cd other-tree")

    def test_env_chdir_unresolvable_blocked(self):
        decision = self._decide("Bash", {"command": "env -C $(pwd)/../other-tree git push"})
        self.assertBlocked(decision)
        self.assertIn("cannot be resolved", decision["reason"])

    def test_env_split_string_read_as_env_arguments(self):
        """GNU ``env -S`` splits its string into arguments of ``env`` itself, options included."""
        for command in ("env -S '-C ../other-tree git push'",
                        "env -S'--chdir=../other-tree git push'",
                        "env --split-string '-i -C .. git -C other-tree push'"):
            self._assert_bash_blocked(command)
        self.assertAllowed(self._decide("Bash", {"command": "env -S '-C sub git status'"}))

    def test_git_dir_option_into_other_worktree_blocked(self):
        for command in ("git --git-dir=../other-tree/.git status",
                        "git --git-dir ../other-tree/.git log",
                        "git -C .. --git-dir=other-tree/.git status"):
            self._assert_bash_blocked(command)
        for command in ("git --git-dir=.git status",
                        f"git --git-dir={self.unrelated}/.git status"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_command_substitution_into_other_worktree_blocked(self):
        for command in ('echo "$(git -C ../other-tree add -A)"',
                        "echo $(git -C ../other-tree add -A)",
                        'x="$(cd ../other-tree && git push)"',
                        'echo "`git -C ../other-tree add -A`"',
                        "echo `git -C ../other-tree add -A`",
                        'echo "$(echo "$(cd ../other-tree)")"',
                        "cd .. && echo \"$(git -C other-tree push)\""):
            self._assert_bash_blocked(command)
        for command in ('echo "$(git rev-parse HEAD)"', "echo `pwd`",
                        f'echo "$(git -C {self.unrelated} status)"'):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_subshell_directory_does_not_leak(self):
        """A ``cd`` inside ``( ... )`` ends with the subshell; the next command starts where the shell is."""
        self._assert_bash_blocked("(cd ../unrelated); cd ../other-tree")
        self._assert_bash_blocked("(cd .. && ls) && git -C ../other-tree push")
        self._assert_bash_blocked("( (cd ../unrelated) ; cd .. ) ; cd ../other-tree")
        self._assert_bash_blocked("(cd .. && cd other-tree)")
        for command in ("(cd ..) && cd other-tree", "(cd ../unrelated); cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_eval_joins_its_arguments(self):
        """``eval`` joins all its arguments into one script, so an unquoted ``cd`` is still read."""
        for command in ("eval cd ../other-tree", "eval -- cd ../other-tree && ls",
                        "eval git -C ../other-tree push", "eval 'cd ..;' cd other-tree"):
            self._assert_bash_blocked(command)
        for command in ("eval cd sub", "eval echo cd; cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_shell_script_file_is_read(self):
        """``bash file`` runs the file, so the file's own commands are scanned."""
        scripts = os.path.join(self.root, "scripts")
        os.makedirs(scripts, exist_ok=True)
        moving = os.path.join(scripts, "moving.sh")
        staying = os.path.join(scripts, "staying.sh")
        with open(moving, "w", encoding="utf-8") as handle:
            handle.write("#!/bin/sh\nset -e\ncd ../other-tree\ngit push\n")
        with open(staying, "w", encoding="utf-8") as handle:
            handle.write("#!/bin/sh\ncd sub && ls\n")
        for command in (f"bash {moving}", f"sh -e {moving}", f"bash -o pipefail -- {moving} a b",
                        f"ls; zsh {moving}"):
            self._assert_bash_blocked(command)
        decision = self._decide("Bash", {"command": "bash $NO_SUCH_SCRIPT_VARIABLE"})
        self.assertBlocked(decision)
        self.assertIn("cannot be resolved", decision["reason"])
        for command in ("bash no-such-file.sh", f"bash {scripts}"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("not a file the hook can read", decision["reason"])
        for command in (f"bash {staying}", "which bash && ls", "bash -c 'ls'"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def _write_script(self, name, text):
        scripts = os.path.join(self.root, "scripts")
        os.makedirs(scripts, exist_ok=True)
        path = os.path.join(scripts, name)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)
        return path

    def test_script_written_by_the_same_command_blocked(self):
        """The command is checked before it runs, so a script it writes first cannot be read yet."""
        path = os.path.join(self.root, "scripts", "generated.sh")
        for command in (f"printf 'cd ../other-tree\\n' > {path}; bash {path}",
                        f"echo 'cd ../other-tree' > {path} && source {path}"):
            if os.path.exists(path):
                os.remove(path)
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("cannot be resolved", decision["reason"])
        self.assertFalse(os.path.exists(path))

    def test_script_rewritten_by_the_same_command_blocked(self):
        """An existing script the command names again may be overwritten before it runs."""
        path = self._write_script("rewritten.sh", "ls\n")
        for command in (f"printf 'cd ../other-tree\\n' > {path}; bash {path}",
                        f"cp /dev/null rewritten.sh; sh {path}"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("names again", decision["reason"])
        self.assertAllowed(self._decide("Bash", {"command": f"bash {path} && ls"}))

    def test_script_larger_than_the_read_limit_blocked(self):
        """A script the hook cannot read in full could escape after the part it read."""
        padding = "# " + "x" * 78 + "\n"
        text = padding * (self.core.SCRIPT_FILE_LIMIT // len(padding) + 1) + "cd ../other-tree\n"
        path = self._write_script("large.sh", text)
        decision = self._decide("Bash", {"command": f"bash {path}"})
        self.assertBlocked(decision)
        self.assertIn("larger than", decision["reason"])
        limit = self._write_script("limit.sh", "l" * self.core.SCRIPT_FILE_LIMIT)
        self.assertAllowed(self._decide("Bash", {"command": f"bash {limit}"}))

    def test_sourced_script_is_read(self):
        """``source`` / ``.`` run a script in this shell, so its moves carry to what follows."""
        moving = self._write_script("sourced-moving.sh", "cd ../other-tree\n")
        parent = self._write_script("sourced-parent.sh", "cd ..\n")
        staying = self._write_script("sourced-staying.sh", "cd sub\n")
        for command in (f"source {moving}", f". {moving} && git push",
                        f"source -- {moving}", f"source {parent}; cd other-tree && git push",
                        f"if true; then . {parent}; fi; git -C other-tree push"):
            self._assert_bash_blocked(command)
        for command in (f"source {staying}; ls", f"source {parent}; cd unrelated",
                        "find . -name '*.sh'", "ls -a ."):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_cd_word_in_argument_position_does_not_move(self):
        """Only a ``cd`` the shell runs moves the directory; ``echo cd`` leaves it where it was."""
        env = dict(self.job, HOME=self.unrelated)
        for command in ("echo cd; cd ../other-tree && git push",
                        "git log --grep cd; cd ../other-tree && git push",
                        "echo pushd; git -C ../other-tree push",
                        "printf '%s' cd | cat\ncd ../other-tree"):
            self._assert_bash_blocked(command, env=env)
        for command in ("echo cd; cd sub && ls", "echo pushd && ls", "echo cd -; ls",
                        "echo cd ../other-tree", "`cd`; cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}, env=env))

    def test_cd_after_a_command_prefix_moves(self):
        """``cd`` after reserved words, ``builtin``, ``command -p``, ``time -p`` and assignments is run."""
        for command in ("if cd ..; then cd other-tree; fi", "{ cd ..; cd other-tree; }",
                        "builtin cd .. && cd other-tree", "command -p cd ..; cd other-tree",
                        "time -p cd ..; cd other-tree", "X=1 cd .. && cd other-tree",
                        "while true; do cd ..; cd other-tree; done", "! cd ..; cd other-tree",
                        "cd ..\ncd other-tree\ngit push", "eval cd ..; cd other-tree"):
            self._assert_bash_blocked(command)
        self.assertAllowed(self._decide("Bash", {"command": "command -v cd; cd sub"},
                                        env=dict(self.job, HOME=self.unrelated)))

    def test_cd_after_a_command_prefix_and_double_dash_moves(self):
        """``--`` ends the options of ``command`` / ``builtin`` / ``time``; the word after it is still the command."""
        for command in ("command -- cd ../other-tree", "builtin -- cd ../other-tree",
                        "time -- cd ../other-tree", "command -p -- cd ../other-tree",
                        "time -p -- cd ..; cd other-tree"):
            self._assert_bash_blocked(command)
        self.assertAllowed(self._decide("Bash", {"command": "echo -- cd ../other-tree"}))

    def test_command_words_in_argument_position_do_not_block_unresolved(self):
        """A shell, ``env``, ``git`` or ``eval`` that is only an argument is not run by the shell.

        Its unresolvable operands (a directory or missing file read as a script, an
        unset variable) are no reason to block, but a path into another worktree is.
        """
        scripts = os.path.join(self.root, "scripts")
        os.makedirs(scripts, exist_ok=True)
        env = dict(self.job, HOME=self.unrelated)
        for command in (f"grep -rn bash {scripts}", "which bash sh", "rg -n sh no-such-dir",
                        "type -a zsh bash", "echo eval cd $NO_SUCH_VARIABLE",
                        "echo env -C $NO_SUCH_VARIABLE ls", "echo git -C $NO_SUCH_VARIABLE log",
                        "grep -n bash no-such-file.sh; ls"):
            self.assertAllowed(self._decide("Bash", {"command": command}, env=env))
        for command in ("echo git -C ../other-tree status", "echo env -C ../other-tree ls",
                        "grep eval cd ../other-tree"):
            self._assert_bash_blocked(command, env=env)

    def test_command_words_after_a_wrapper_block_unresolved(self):
        """``timeout``, ``sudo``, ``nohup``, ``xargs`` and ``env`` run the command that follows them."""
        for command in ("timeout 60 bash no-such-file.sh", "nohup sh no-such-file.sh",
                        "sudo -u root bash no-such-file.sh", "env bash no-such-file.sh",
                        "xargs git -C $NO_SUCH_VARIABLE push", "nice -n 5 env -C $NO_SUCH_VARIABLE ls",
                        "ls; timeout 5 eval cd $NO_SUCH_VARIABLE"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
        for command in ("timeout 60 git -C ../other-tree push", "nohup bash -c 'cd ../other-tree'"):
            self._assert_bash_blocked(command)
        self.assertAllowed(self._decide("Bash", {"command": "timeout 60 ls; grep -rn bash ."}))

    def test_process_substitution_body_is_read_as_a_subshell(self):
        """``<(...)`` / ``>(...)`` run their body in a subshell, so a ``cd`` there is a target that ends with it."""
        for command in ("cat <(cd ../other-tree && git status)", "tee >(cd ../other-tree) > /dev/null",
                        "diff <(ls) <(git -C ../other-tree log)", "cat <(cd ..; cd other-tree)"):
            self._assert_bash_blocked(command)
        self._assert_bash_blocked("cat <(cd ../unrelated); cd ../other-tree")
        for command in ("diff <(ls) <(git log)", "cat <(cd ../unrelated); cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_backtick_split_across_words_is_read_whole(self):
        """An unquoted backtick substitution with spaces is split by the lexer and rejoined before it is read."""
        env = dict(self.job, HOME=self.root)
        for command in ('echo `cd "$HOME/other-tree"`', "echo `cd .. && git -C other-tree push` done",
                        "x=`git -C ../other-tree log --oneline` && echo $x"):
            self._assert_bash_blocked(command, env=env)
        for command in ('echo `cd "$HOME/unrelated"`', "echo `git log -1` `pwd` && ls",
                        "echo `ls -a` x`pwd`y"):
            self.assertAllowed(self._decide("Bash", {"command": command}, env=env))

    def test_substitution_words_join_split_backticks(self):
        words = self.core._substitution_words(["echo", "`cd", "a", "b`x", "`pwd`", "`open"])
        self.assertEqual(words, ["echo", "`cd a b`", "", "x", "`pwd`", "`open"])
        self.assertEqual(self.core._substitution_words([]), [])
        self.assertEqual(self.core._substitution_words(["`a", "b"]), ["`a b", ""])

    def test_shell_reading_standard_input_blocked(self):
        """A script a shell reads from stdin is not in the command, so the hook cannot read it first."""
        script = self._write_script("piped.sh", "cd ../other-tree && git push\n")
        for command in (f"cat {script} | bash", f"bash -s < {script}", f"bash -s arg < {script}",
                        "curl -s example.invalid | sh", f"timeout 5 bash < {script}",
                        "bash <<'EOF'\nls\nEOF"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("reads from standard input", decision["reason"])
        for command in ("bash --version", "sh --help", "which bash", "grep -n bash README.md",
                        "bash -c 'ls' < /dev/null", "echo bash | cat", "# cat x | bash\nls"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_git_directory_variable_into_other_worktree_blocked(self):
        """``GIT_DIR`` and ``GIT_WORK_TREE`` point git at a tree just as ``--git-dir`` / ``--work-tree`` do."""
        for command in ("GIT_DIR=../other-tree/.git git status", "GIT_WORK_TREE=../other-tree git add -A",
                        "export GIT_WORK_TREE=../other-tree; git add -A",
                        "env GIT_DIR=../other-tree/.git git push", "X=1 GIT_DIR=../other-tree/.git git log",
                        "cd .. && GIT_WORK_TREE=other-tree git status"):
            self._assert_bash_blocked(command)
        for command in ("GIT_DIR=$NO_SUCH_VARIABLE git status", "export GIT_DIR=$NO_SUCH_VARIABLE"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("cannot be resolved", decision["reason"])
        for command in ("GIT_DIR=.git git status", f"GIT_WORK_TREE={self.unrelated} git status",
                        "echo GIT_DIR=$NO_SUCH_VARIABLE", "GIT_DIR= git status"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_inherited_git_directory_variable_into_other_worktree_blocked(self):
        """A ``GIT_DIR`` / ``GIT_WORK_TREE`` the session inherits points every git command at that tree."""
        for name, value in (("GIT_WORK_TREE", self.tree), ("GIT_DIR", os.path.join(self.tree, ".git"))):
            decision = self._decide("Bash", {"command": "git status"}, env=dict(self.job, **{name: value}))
            self.assertBlocked(decision)
            self.assertIn(name, decision["reason"])
        for name, value in (("GIT_WORK_TREE", self.project), ("GIT_DIR", os.path.join(self.project, ".git")),
                            ("GIT_WORK_TREE", "")):
            self.assertAllowed(self._decide("Bash", {"command": "git status"},
                                            env=dict(self.job, **{name: value})))

    def test_git_directory_of_other_worktree_blocked(self):
        """A linked tree's git directory (``.git/worktrees/<name>``) selects that tree's HEAD and index."""
        admin = os.path.join(self.project, ".git", "worktrees", os.path.basename(self.tree))
        self.assertEqual(self.core.other_worktree(admin, self.project), self.tree)
        self.assertEqual(self.core.other_worktree(os.path.join(admin, "HEAD"), self.project), self.tree)
        for command in ("GIT_DIR=.git/worktrees/other-tree git status",
                        "git --git-dir=.git/worktrees/other-tree commit -m x",
                        f"git --git-dir {admin} log"):
            self._assert_bash_blocked(command)
        decision = self._decide("Bash", {"command": "git status"}, env=dict(self.job, GIT_DIR=admin))
        self.assertBlocked(decision)
        self.assertIn("GIT_DIR", decision["reason"])
        self.assertBlocked(self._decide("Write", {"file_path": os.path.join(admin, "HEAD")}))
        for command in ("GIT_DIR=.git git status", "git --git-dir=.git/worktrees log",
                        "GIT_DIR=.git/objects git status"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_main_git_directory_from_linked_worktree_blocked(self):
        """From a linked tree, the main tree's ``.git`` selects the main tree."""
        env = {"AR_FLOWTREE_JOB": "1", "CLAUDE_PROJECT_DIR": self.tree}
        main_git = os.path.join(self.project, ".git")
        decision = self._decide("Bash", {"command": f"GIT_DIR={main_git} git status"},
                                cwd=self.tree, env=env)
        self.assertBlocked(decision)
        self.assertIn(self.project, decision["reason"])
        admin = os.path.join(main_git, "worktrees", os.path.basename(self.tree))
        self.assertAllowed(self._decide("Bash", {"command": f"GIT_DIR={admin} git status"},
                                        cwd=self.tree, env=env))

    def test_administered_tree_without_gitdir_file_is_none(self):
        """A ``worktrees/<name>`` entry whose ``gitdir`` file is missing names no tree."""
        common = os.path.join(self.root, "bare-common")
        os.makedirs(os.path.join(common, "worktrees", "gone"), exist_ok=True)
        self.assertIsNone(self.core._administered_tree(os.path.join(common, "worktrees", "gone"), common))
        self.assertIsNone(self.core._administered_tree(os.path.join(common, "objects"), common))
        self.assertIsNone(self.core._administered_tree(self.unrelated, common))

    def test_relative_inherited_git_variable_follows_directory_changes(self):
        """A relative inherited ``GIT_WORK_TREE`` / ``GIT_DIR`` resolves from wherever the command moves to."""
        for name, value in (("GIT_WORK_TREE", "other-tree"), ("GIT_DIR", "other-tree/.git")):
            env = dict(self.job, **{name: value})
            for command in ("cd .. && git status", "pushd .. && git add -A", "git -C .. status"):
                decision = self._decide("Bash", {"command": command}, env=env)
                self.assertBlocked(decision)
                self.assertIn(name, decision["reason"], command)
            for command in ("git status", "cd sub && git status", "ls .."):
                self.assertAllowed(self._decide("Bash", {"command": command}, env=env))

    def test_inherited_bash_env_startup_script_is_read(self):
        """Every shell the command starts runs the ``BASH_ENV`` file the session inherits."""
        escape = self._write_script("inherited-escape.sh", "cd ../other-tree && git push\n")
        mover = self._write_script("inherited-mover.sh", "cd ..\n")
        harmless = self._write_script("inherited-harmless.sh", "set -u\n")
        decision = self._decide("Bash", {"command": "bash -c 'git status'"},
                                env=dict(self.job, BASH_ENV=escape))
        self.assertBlocked(decision)
        decision = self._decide("Bash", {"command": "bash -c 'cd other-tree && git push'"},
                                env=dict(self.job, BASH_ENV=mover))
        self.assertBlocked(decision)
        self.assertIn("changes the directory a later shell starts in", decision["reason"])
        for command in (f"echo 'cd ..' > {harmless}; bash -c true", "echo 'cd ..' >> $BASH_ENV"):
            decision = self._decide("Bash", {"command": command}, env=dict(self.job, BASH_ENV=harmless))
            self.assertBlocked(decision)
            self.assertIn("may write before running it", decision["reason"], command)
        for value in (harmless, os.path.join(self.root, "no-such-startup.sh")):
            self.assertAllowed(self._decide("Bash", {"command": "bash -c 'git status'"},
                                            env=dict(self.job, BASH_ENV=value)))

    def test_inherited_bash_env_name_is_matched_as_a_whole_word(self):
        """Only a whole-word mention of the inherited ``BASH_ENV`` file counts as naming it."""
        short = self._write_script("rc", "set -u\n")
        env = dict(self.job, BASH_ENV=short)
        for command in ("grep -rn src .", "ls rc.bak", "cat my-rc", "bash -c 'git status'"):
            self.assertAllowed(self._decide("Bash", {"command": command}, env=env))
        for command in ("echo 'cd ..' > rc; bash -c true", "cat ./rc", f"vi {short}"):
            decision = self._decide("Bash", {"command": command}, env=env)
            self.assertBlocked(decision)
            self.assertIn("may write before running it", decision["reason"], command)

    def test_popd_returns_to_the_directory_pushd_left(self):
        """``popd`` restores the directory before the matching ``pushd``; one past that stack is unknown."""
        for command in ("pushd ../unrelated; popd; cd ../other-tree",
                        "pushd .. && pushd unrelated && popd && cd other-tree",
                        "(pushd ..); pushd ../unrelated && popd && cd ../other-tree"):
            self._assert_bash_blocked(command)
        for command in ("pushd sub && make && popd && ls", "pushd .. && pushd unrelated && popd -n && cd sub",
                        "pushd ../unrelated; popd; cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}))
        for command in ("cd ../unrelated; popd; cd other-tree", "pushd sub && popd +1",
                        "(pushd sub); popd"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("did not push", decision["reason"])

    def test_comment_is_not_read_as_commands(self):
        """A ``#`` word in command position comments out the rest of its line, and only that line."""
        staying = self._write_script("commented.sh", "#!/bin/sh\n# cd ../other-tree\ncd sub\n")
        moving = self._write_script("commented-moving.sh", "#!/bin/sh\n# setup\ncd ../other-tree\n")
        for command in (f"bash {staying}", "# cd ../other-tree\nls", "ls; # cd ../other-tree"):
            self.assertAllowed(self._decide("Bash", {"command": command}))
        for command in (f"bash {moving}", "# note\ncd ../other-tree", "echo '#'; cd ../other-tree"):
            self._assert_bash_blocked(command)

    def test_quoted_hash_is_a_word_not_a_comment(self):
        """A quoted or escaped ``#`` is a word the shell runs, so the commands after it are still read."""
        for command in ('"#"; cd ../other-tree', "'#x' && cd ../other-tree", "\\#; cd ../other-tree",
                        "echo \\ #; cd ../other-tree", "ls a#b; cd ../other-tree",
                        'echo "a # b"; cd ../other-tree'):
            self._assert_bash_blocked(command)

    def test_comment_quotes_do_not_hide_later_lines(self):
        """A quote inside a comment opens nothing, and a comment after a command ends at its line."""
        for command in ("# don't\ncd ../other-tree", "ls # it's fine\ncd ../other-tree",
                        "ls #; cd ../unrelated\ncd ../other-tree"):
            self._assert_bash_blocked(command)
        for command in ("# don't\ncd sub", "ls # cd ../other-tree", "echo $# ${#x}; cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_subshell_closed_next_to_a_redirection_ends_its_scope(self):
        """``)>`` is one operator token, but the subshell it closes still ends there."""
        for command in ("(cd sub)>/dev/null; cd ../other-tree", "(cd sub)<x; cd ../other-tree",
                        "(cd sub)>>log && cd ../other-tree", "cat <(cd sub)>x; cd ../other-tree"):
            self._assert_bash_blocked(command)
        for command in ("(cd sub)>/dev/null; cd sub", "(cd ..)>x; cd other-tree"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_ansi_c_string_is_one_word(self):
        """In ``$'...'`` a backslash escapes the quote, so a ``'`` or ``#`` inside it hides nothing."""
        for command in ("$'\\'' ' #'; cd ../other-tree", "printf %s $'foo\\' #'; cd ../other-tree",
                        "cd $'../other-tree'", "cd $'..\\x2fother-tree'", "cd $'..\\057other-tree'",
                        "echo $'a;b'\ncd ../other-tree"):
            self._assert_bash_blocked(command)
        for command in ("printf $'a\\nb'; cd sub", "echo $'it\\'s'; cd sub", "echo $'x;'; ls",
                        "echo \"$'\"; cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_ansi_c_string_value(self):
        """Each escape bash knows is replaced by its value; an unknown one is kept as written."""
        value, end = self.core._ansi_c_string("a\\nb\\x41\\101\\cA\\u00e9\\q\\'z' tail", 0)
        self.assertEqual(value, "a\nbAA\x01é\\q'z")
        self.assertEqual(end, len("a\\nb\\x41\\101\\cA\\u00e9\\q\\'z'"))
        self.assertEqual(self.core._ansi_c_string("open", 0), ("open", 5))
        self.assertEqual(self.core._ansi_c_string("'", 0), ("", 1))

    def test_quoted_operator_is_part_of_a_word(self):
        """A quoted or escaped ``)`` / ``;`` is not an operator: it neither ends a subshell nor a command."""
        for command in ("echo \"$(printf ')'; cd ../other-tree)\"", "(cd ..; printf ')'; cd other-tree)",
                        "(cd ..; echo \\); cd other-tree)", "echo $(echo \"(\"; cd ../other-tree)",
                        "cd \\\n../other-tree"):
            self._assert_bash_blocked(command)
        for command in ("echo ';' cd ../other-tree", "echo \"a|b\" cd ../other-tree",
                        "echo \\; cd ../other-tree", "(cd ..; printf ')'); cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}))
        tokens = self.core._tokens("printf ')' ; a\\|b \"x&y\"")
        self.assertEqual(tokens, ["printf", ")", ";", "a|b", "x&y"])
        self.assertEqual([token.operator for token in tokens], [False, False, True, False, False])

    def test_substitution_end_skips_quoted_parentheses(self):
        self.assertEqual(self.core._substitution_end("(printf ')'; ls) x", 0), 15)
        self.assertEqual(self.core._substitution_end("(a \"(\" \\) (b)) c", 0), 13)
        self.assertEqual(self.core._substitution_end("(open", 0), 5)

    def test_command_name_the_shell_expands_blocked_when_unknowable(self):
        """``eval "$x"``, ``bash -c "$x"`` and ``$cmd`` run a command only the shell can name."""
        for command in ("target='cd ../other-tree'; eval \"$target\"",
                        "script='cd ../other-tree'; bash -c \"$script\"",
                        "c=cd; $c ../other-tree", "eval \"$UNDEFINED_IN_HOOK_ENV\"", "\"$@\" ../x",
                        "${c}d ../other-tree"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("only the shell can expand", decision["reason"])
        shell = dict(self.job, SHELL="/bin/bash", TOOL="ls", SPLIT="cd ../other-tree")
        self._assert_bash_blocked("\"$SHELL\" -c 'cd ../other-tree'", env=shell)
        self._assert_bash_blocked("eval \"$SPLIT\"", env=shell)
        for command in ("\"$SHELL\" -c 'cd sub'", "$TOOL -la", "${TOOL} sub", "X=$(pwd) ls"):
            self.assertAllowed(self._decide("Bash", {"command": command}, env=shell))

    def test_function_and_coproc_bodies_are_read_as_commands(self):
        for command in ("function f { cd ../other-tree; git push; }; f",
                        "coproc { cd ../other-tree && git push; }", "coproc cd ../other-tree",
                        "f() { cd ../other-tree; }; f"):
            self._assert_bash_blocked(command)
        for command in ("function f { cd sub; }; f", "coproc { ls; }"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_source_without_a_file_blocked(self):
        """``source <(...)`` runs text the hook cannot read before the command runs."""
        for command in ("source <(cat x.sh)", ". <(echo cd ../unrelated); cd other-tree", "source"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("no file the hook can read", decision["reason"])

    def test_unparseable_eval_does_not_hide_later_targets(self):
        self._assert_bash_blocked("eval \"echo 'x\"; cd ../other-tree")

    def test_unparseable_script_blocked(self):
        """The shell runs the commands ahead of a quoting error, so an unparseable script is not a no-op."""
        for command in ("cd ../other-tree && git push; echo 'unterminated", "echo \"open",
                        "bash -c \"cd ../other-tree; echo 'x\""):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("cannot parse", decision["reason"])

    def test_heredoc_body_is_data_not_commands(self):
        for command in ("cat > notes.md <<'EOF'\n$UNDEFINED_WORKTREE_VAR is a variable\nEOF",
                        "cat <<EOF\n$UNDEFINED_WORKTREE_VAR\ncd ../other-tree\nEOF\nls",
                        "cat <<-EOF > x\n\tcd ../other-tree\n\tEOF\nls",
                        "cat <<A <<'B'\ncd ../other-tree\nA\n$(cd ../other-tree)\nB\nls",
                        "python3 - <<'PY'\nprint('it''s; (fine)')\nPY",
                        "cat <<'EOF'\n$(cd ../other-tree && git push)\nEOF",
                        "x=$(cat <<'EOF'\ncd ../other-tree\nEOF\n); echo \"$x\""):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_heredoc_body_does_not_move_later_targets(self):
        """A ``cd`` written in a body is not run, so a later target still resolves from the real directory."""
        for command in ("cat <<'EOF'\ncd sub\nEOF\ncd ../other-tree",
                        "cat <<EOF\ncd sub\nEOF\ngit -C ../other-tree push",
                        "cat <<'EOF' && cd ../other-tree\ncd sub\nEOF"):
            self._assert_bash_blocked(command)

    def test_heredoc_substitutions_are_read_when_the_body_expands(self):
        for command in ("cat <<EOF\nvalue: $(cd ../other-tree && git push)\nEOF",
                        "cat <<EOF\n`git -C ../other-tree push`\nEOF"):
            self._assert_bash_blocked(command)

    def test_unterminated_heredoc_is_still_read_as_commands(self):
        self._assert_bash_blocked("cat <<EOF\ncd ../other-tree && git push")
        self._assert_bash_blocked("x=$((1<<2))\ncd ../other-tree")

    def test_arithmetic_shift_is_not_a_heredoc(self):
        """A ``<<`` in ``$(( ))`` or ``(( ))`` is a left shift, so a later line equal to its operand ends nothing."""
        for command in ("x=$((1<<2))\ncd ../other-tree\n2",
                        "x=$((1<<2\n))\necho ok\ncd ../other-tree\n2\n",
                        "x=$(( (1) << 2 ))\ncd ../other-tree\n2",
                        "(( y = 1<<2 ))\ncd ../other-tree\n2",
                        "echo $(( $(echo 1) <<2 ))\ngit -C ../other-tree push\n2"):
            self._assert_bash_blocked(command)
        for command in ("x=$((1<<2)); cat <<'EOF'\ncd ../other-tree\nEOF",
                        "(( y = 1<<2 )) && cat <<EOF\ncd ../other-tree\nEOF\nls"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_lexable_keeps_arithmetic_shifts(self):
        self.assertEqual(self.core._lexable("x=$((1<<2))\nls\n2"), "x=$((1<<2))\nls\n2")
        self.assertEqual(self.core._lexable("((a<<b))\nls\nb"), "((a<<b))\nls\nb")
        self.assertEqual(self.core._lexable("(cat <<E\nls\nE\n)"), "(cat <<E\n)")
        self.assertIsNone(self.core._arithmetic_opener("x ((", 2, False))
        self.assertEqual(self.core._arithmetic_opener("x ((", 2, True), "((")
        self.assertEqual(self.core._arithmetic_opener("$((", 0, False), "$((")

    def test_here_string_is_not_a_heredoc(self):
        self._assert_bash_blocked("cat <<< word\ncd ../other-tree")

    def test_lexable_removes_heredoc_bodies(self):
        tokens = self.core._tokens("cat <<'EOF' > out\ncd ../x\nEOF\nls")
        self.assertEqual(list(tokens), ["cat", "<<", "EOF", ">", "out", "\n", "ls"])
        tokens = self.core._tokens("cat <<EOF\na $(pwd; ls) b\nEOF\n")
        self.assertEqual(list(tokens), ["cat", "<<", "EOF", "\n", ":", "$(pwd; ls)", "\n"])
        self.assertFalse(tokens[5].operator)

    def test_heredoc_delimiter(self):
        self.assertEqual(self.core._heredoc_delimiter("EOF\n", 0), ("EOF", True, False))
        self.assertEqual(self.core._heredoc_delimiter("- 'E O'\n", 0), ("E O", False, True))
        self.assertEqual(self.core._heredoc_delimiter("\\EOF;", 0), ("EOF", False, False))
        self.assertEqual(self.core._heredoc_delimiter("\"EOF\"x", 0), ("EOFx", False, False))
        self.assertIsNone(self.core._heredoc_delimiter(" \n", 0))
        self.assertIsNone(self.core._heredoc_delimiter("", 0))

    def test_bash_env_startup_script_is_read(self):
        """A shell runs the ``BASH_ENV`` file before its ``-c`` command."""
        escape = self._write_script("startup-escape.sh", "cd ../other-tree && git push\n")
        harmless = self._write_script("startup-harmless.sh", "set -u\n")
        for command in (f"BASH_ENV={escape} bash -c 'true'", f"export BASH_ENV={escape}; bash -c true",
                        f"env BASH_ENV={escape} bash -c true", "BASH_ENV=missing-file.sh bash -c true"):
            self._assert_bash_blocked(command)
        for command in (f"BASH_ENV={harmless} bash -c 'true'", f"echo BASH_ENV={escape}",
                        "ENV=production ls"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_bash_env_startup_script_that_changes_directory_is_unresolvable(self):
        """A ``BASH_ENV`` script that moves the shell moves the ``-c`` command run after it."""
        mover = self._write_script("startup-mover.sh", "cd ..\n")
        returner = self._write_script("startup-returner.sh", "cd .. && cd project\n")
        for command in (f"BASH_ENV={mover} bash -c 'cd other-tree && git push'",
                        f"env BASH_ENV={mover} bash -c true", f"export BASH_ENV={mover}; ls"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("changes the directory a later shell starts in", decision["reason"], command)
        self.assertAllowed(self._decide("Bash", {"command": f"BASH_ENV={returner} bash -c 'ls'"}))

    def test_trap_action_is_read_as_commands(self):
        """A ``trap`` action runs later, and an ``EXIT`` one from the directory the command ends in."""
        for command in ("trap 'cd ../other-tree && git push' EXIT", "trap -- 'git -C ../other-tree push' EXIT",
                        "trap 'cd other-tree' EXIT; cd ..", "trap \"$UNDEFINED_WORKTREE_VAR\" EXIT"):
            self._assert_bash_blocked(command)
        for command in ("trap 'rm -f tmp' EXIT", "trap - EXIT", "trap -p", "trap '' INT",
                        "echo trap 'cd ../other-tree'", "trap 'cd sub' EXIT; ls"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_exit_trap_set_in_a_subshell_runs_where_the_subshell_ends(self):
        for command in ("(trap 'cd other-tree && git push' EXIT; cd ..)",
                        "(trap 'git -C other-tree push' 0; cd ..); ls",
                        "ls <(trap 'cd other-tree' EXIT; cd ..)"):
            self._assert_bash_blocked(command)
        for command in ("(trap 'cd other-tree' EXIT); cd ..", "(trap 'cd sub' EXIT; cd ..)"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_non_exit_trap_runs_from_every_later_directory(self):
        """A ``DEBUG`` / ``ERR`` / signal action may run between any two commands, not only at the end."""
        for command in ("trap 'cd other-tree' DEBUG; cd ..; cd sub",
                        "trap 'git -C other-tree push' ERR; cd ..; cd project",
                        "trap 'cd other-tree' sigint; pushd ..; popd",
                        "trap 'cd other-tree' EXIT RETURN; cd ..; cd project"):
            self._assert_bash_blocked(command)
        for command in ("trap 'rm -f tmp' DEBUG; cd ..; cd project",
                        "trap 'cd other-tree' EXIT; cd ..; cd project"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_non_exit_trap_that_changes_directory_is_unresolvable(self):
        """A ``DEBUG`` / ``ERR`` / signal action that moves the shell moves every later target with it."""
        for command in ("trap 'cd ..' DEBUG; cd other-tree && git push",
                        "trap 'cd ..' ERR; cd other-tree",
                        "trap 'pushd ..' DEBUG; ls",
                        "trap 'cd other-tree' DEBUG; cd sub",
                        f"cd ..; trap 'cd {self.project}' DEBUG; ls",
                        "(trap 'cd ..' DEBUG; true); ls"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("changes the directory between later commands", decision["reason"], command)
        for command in ("trap 'cd ..' EXIT; ls", "trap 'cd sub && cd ..' DEBUG; ls",
                        f"trap 'cd {self.project}' DEBUG; ls", "trap 'echo cd ..' DEBUG; cd sub"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_trap_runs_only_on_exit(self):
        for text in ("trap x EXIT", "trap -- x exit 0", "trap x SIGEXIT"):
            self.assertTrue(self.core._trap_runs_only_on_exit(self.core._tokens(text), 1), text)
        for text in ("trap x EXIT INT", "trap x DEBUG", "trap x ERR", "trap x", "trap"):
            self.assertFalse(self.core._trap_runs_only_on_exit(self.core._tokens(text), 1), text)

    def test_sourced_name_is_looked_up_in_path(self):
        """Bash searches ``PATH`` for a ``source`` operand without a ``/`` before the current directory."""
        self._write_script("path-moving.sh", "cd ../other-tree\n")
        self._write_script("path-staying.sh", "cd sub\n")
        searching = dict(self.job, PATH=os.path.join(self.root, "scripts"))
        for command in ("source path-moving.sh", ". path-moving.sh && git push"):
            self._assert_bash_blocked(command, env=searching)
        for command in ("PATH=../other-tree:$PATH; source setup.sh",
                        "export PATH=../other-tree; . setup.sh", "shopt -u sourcepath; source path-staying.sh"):
            decision = self._decide("Bash", {"command": command}, env=searching)
            self.assertBlocked(decision)
            self.assertIn("cannot be resolved", decision["reason"])
        self.assertAllowed(self._decide("Bash", {"command": "source path-staying.sh; ls"}, env=searching))

    def test_sourced_file(self):
        scripts = os.path.join(self.root, "scripts")
        self._write_script("path-found.sh", "ls\n")
        env = {"PATH": "/nonexistent-dir:" + scripts}
        found = self.core._sourced_file("path-found.sh", self.project, env, "source path-found.sh")
        self.assertEqual(found, os.path.join(scripts, "path-found.sh"))
        self.assertEqual(self.core._sourced_file("absent.sh", self.project, env, "source absent.sh"), "absent.sh")
        self.assertEqual(self.core._sourced_file("./a.sh", self.project, env, "source ./a.sh"), "./a.sh")
        self.assertEqual(self.core._sourced_file("absent.sh", self.project, {}, "source absent.sh"), "absent.sh")
        self.assertIsNone(self.core._sourced_file("a.sh", self.project, env, "PATH=x source a.sh"))

    def test_trap_action(self):
        tokens = self.core._tokens("trap -- 'cd x' EXIT; ls")
        self.assertEqual(self.core._trap_action(tokens, 1), "cd x")
        for text in ("trap - EXIT", "trap -p EXIT", "trap -l", "trap 'cd x'", "trap '' INT", "trap"):
            self.assertIsNone(self.core._trap_action(self.core._tokens(text), 1), text)

    def test_shell_given_s_and_an_operand_reads_standard_input(self):
        script = self._write_script("operand.sh", "ls\n")
        decision = self._decide("Bash", {"command": f"bash -s {script}"})
        self.assertBlocked(decision)
        self.assertIn("reads from standard input", decision["reason"])
        self.assertAllowed(self._decide("Bash", {"command": f"bash {script}"}))

    def test_cdpath_is_searched_for_relative_cd(self):
        """Bash looks a relative ``cd`` target up in ``CDPATH`` before the current directory."""
        self._assert_bash_blocked("CDPATH=.. cd other-tree")
        self._assert_bash_blocked("export CDPATH=..; pushd other-tree")
        searching = dict(self.job, CDPATH=":" + self.root)
        self._assert_bash_blocked("cd other-tree && git push", env=searching)
        for command in ("cd ./other-tree", "cd sub", "cd /tmp", "cd"):
            self.assertAllowed(self._decide("Bash", {"command": command}, env=searching))
        self.assertAllowed(self._decide("Bash", {"command": "cd other-tree"}))

    def test_pwd_follows_each_move(self):
        """The shell updates ``PWD`` and ``OLDPWD`` on every ``cd``, so they resolve from the modelled directory."""
        stale = dict(self.job, PWD=self.project, OLDPWD=self.project)
        for command in ("cd .. && cd \"$PWD/other-tree\"", "cd .. && cd sub && cd \"$OLDPWD/other-tree\"",
                        "cd .. && git -C \"${PWD}/other-tree\" push", "cd .. && bash -c 'cd $PWD/other-tree'"):
            self._assert_bash_blocked(command, env=stale)
        for command in ("cd \"$PWD/sub\"", "(cd ..); cd \"$PWD/sub\"", "cd sub && cd \"$OLDPWD\""):
            self.assertAllowed(self._decide("Bash", {"command": command}, env=stale))

    def test_shell_wrapper_nested_too_deep_blocked_as_unresolvable(self):
        command = "ls"
        for _ in range(self.core.MAX_NESTING_DEPTH + 2):
            command = "bash -c " + shlex.quote(command)
        decision = self._decide("Bash", {"command": command})
        self.assertBlocked(decision)
        self.assertIn("nested", decision["reason"])

    def test_shell_wrapper_in_own_tree_allowed(self):
        for command in ("bash -c 'cd sub && ls'", f"sh -c 'git -C {self.unrelated} status'",
                        "bash -c \"bash -c 'git status'\""):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_sequential_cd_resolves_from_the_previous_directory(self):
        self._assert_bash_blocked("cd .. && cd other-tree && git push")
        self._assert_bash_blocked(f"cd {self.root}; git -C other-tree push")
        self.assertAllowed(self._decide("Bash", {"command": "cd .. && cd unrelated && ls"}))

    def test_variable_assigned_by_the_command_blocked_as_unresolvable(self):
        """The hook's environment does not hold a value the command assigns before the target."""
        env = dict(self.job, HOME=self.unrelated, SCRATCH=self.unrelated)
        for command in (f"HOME={self.root}; cd $HOME/other-tree && git push",
                        f"export SCRATCH={self.root}; git -C ${{SCRATCH}}/other-tree push",
                        "for SCRATCH in ..; do cd $SCRATCH/other-tree; done",
                        f"HOME={self.tree}; cd && git push",
                        f"HOME={self.root} && cd ~/other-tree"):
            decision = self._decide("Bash", {"command": command}, env=env)
            self.assertBlocked(decision)
            self.assertIn("cannot be resolved", decision["reason"])
        self.assertAllowed(self._decide("Bash", {"command": "cd $HOME/sub && ls"}, env=env))

    def test_backtick_substitution_blocked_as_unresolvable(self):
        for command in ("cd `printf ../other-tree` && git push",
                        "git -C `echo ../other-tree` push"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("cannot be resolved", decision["reason"])

    def test_glob_into_other_worktree_blocked(self):
        for command in ("cd ../other-* && git push", "cd ../other-tre? && git push",
                        "git -C ../o[t]her-tree push"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn(self.tree, decision["reason"])

    def test_glob_matching_several_directories_blocked_as_unresolvable(self):
        decision = self._decide("Bash", {"command": "cd ../*e* && git push"})
        self.assertBlocked(decision)
        self.assertIn("cannot be resolved", decision["reason"])

    def test_brace_expansion_blocked_as_unresolvable(self):
        for command in ("cd ../other-{tree,x}", "git -C ../{other-tree,} push"):
            decision = self._decide("Bash", {"command": command})
            self.assertBlocked(decision)
            self.assertIn("cannot be resolved", decision["reason"])

    def test_glob_outside_other_worktrees_allowed(self):
        for command in ("cd ../unrel* && ls", "cd ../no-such-* ; ls", "ls *.txt"):
            self.assertAllowed(self._decide("Bash", {"command": command}))

    def test_bare_cd_goes_home(self):
        """``cd`` with no operand goes to ``$HOME``, which may itself be another worktree."""
        self._assert_bash_blocked("cd && git push", env=dict(self.job, HOME=self.tree))
        self._assert_bash_blocked("cd; git push", env=dict(self.job, HOME=self.tree))
        self.assertAllowed(self._decide("Bash", {"command": "cd && ls"},
                                        env=dict(self.job, HOME=self.unrelated)))

    def test_bare_pushd_blocked_as_unresolvable(self):
        """``pushd`` with no operand swaps the top two stack entries, which the hook cannot know."""
        decision = self._decide("Bash", {"command": "pushd && git push"})
        self.assertBlocked(decision)
        self.assertIn("cannot be resolved", decision["reason"])

    def test_mcp_tool_in_own_tree_or_elsewhere_allowed(self):
        for path in (self.project, os.path.join(self.project, "sub"), self.unrelated, ""):
            self.assertAllowed(self._decide("mcp__ar-commit__commit", {"repo_path": path},
                                            env=self.interactive))
        self.assertAllowed(self._decide("mcp__ar-commit__commit", {}, env=self.interactive))
        self.assertAllowed(self._decide("mcp__x__y", {"project": 7}, env=self.interactive))

    def test_stdin_adapter_exits_2_on_block(self):
        payload = json.dumps({"tool_name": "EnterWorktree", "tool_input": {}, "cwd": self.project})
        env = dict(os.environ, **self.job)
        result = subprocess.run([sys.executable, CORE_PATH, "--stdin"], input=payload,
                                capture_output=True, text=True, timeout=10, env=env)
        self.assertEqual(result.returncode, 2)
        self.assertIn("EnterWorktree", result.stderr)

    def test_stdin_adapter_exits_0_outside_a_job(self):
        """Named for the exemption sessions outside a job once had; the adapter now blocks there
        too, and exits 0 only for a call that touches no other worktree."""
        payload = json.dumps({"tool_name": "EnterWorktree", "tool_input": {}, "cwd": self.project})
        env = {k: v for k, v in os.environ.items()
               if k not in ("AR_FLOWTREE_JOB", "AR_WORKSTREAM_URL")}
        result = subprocess.run([sys.executable, CORE_PATH, "--stdin"], input=payload,
                                capture_output=True, text=True, timeout=10, env=env)
        self.assertEqual(result.returncode, 2)
        self.assertIn("EnterWorktree", result.stderr)
        allowed = json.dumps({"tool_name": "Bash", "tool_input": {"command": "git status"},
                              "cwd": self.project})
        result = subprocess.run([sys.executable, CORE_PATH, "--stdin"], input=allowed,
                                capture_output=True, text=True, timeout=10,
                                env=dict(env, CLAUDE_PROJECT_DIR=self.project))
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stderr, "")


if __name__ == "__main__":
    unittest.main()
