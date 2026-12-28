#!/usr/bin/env python3
"""Unit tests for git_command_check.py.

Run from the repo root:

    python3 -m unittest .claude/hooks/lib/test_git_command_check.py -v

or:

    python3 .claude/hooks/lib/test_git_command_check.py

The tests exercise the pure `decide(command, policy)` function
directly and also drive the CLI entry points (argv mode and
--stdin mode) to verify the rendering contract used by the .sh
and .ts adapters.

Coverage:
  - decide() cases across the four policies (block, allow, warn)
  - --stdin mode cases (verifies the Claude Code adapter contract)
  - argv mode cases (verifies the .ts adapter contract)
  - 1 bit-for-bit equivalence test: the new core's decision matches
    the original inline .sh grep -E patterns on a sample of
    representative commands.

The equivalence test is the load-bearing one — it proves the
extraction from the .sh scripts into a shared core didn't change
the decision for any input.
"""
import importlib.util
import json
import os
import re
import subprocess
import sys
import unittest


HERE = os.path.dirname(os.path.abspath(__file__))
CORE_PATH = os.path.join(HERE, "git_command_check.py")


def _session_env(job):
    """The current environment as a FlowTree job session, or as an interactive one."""
    env = {k: v for k, v in os.environ.items()
           if k not in ("AR_FLOWTREE_JOB", "AR_WORKSTREAM_URL")}
    if job:
        env["AR_FLOWTREE_JOB"] = "1"
    return env


def _load_core():
    spec = importlib.util.spec_from_file_location("git_command_check", CORE_PATH)
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


class BlockGitCommitTests(unittest.TestCase):
    """block-git-commit policy: blocks `git commit ...`."""

    def setUp(self):
        self.core = _load_core()

    def test_plain_git_commit_blocks(self):
        d = self.core.decide("git commit -m 'fix'", "block-git-commit")
        self.assertEqual(d["action"], "block")
        self.assertIn("BLOCKED", d["reason"])
        self.assertIn("git add", d["reason"])

    def test_git_commit_no_message_blocks(self):
        d = self.core.decide("git commit", "block-git-commit")
        self.assertEqual(d["action"], "block")

    def test_git_commit_amend_blocks(self):
        d = self.core.decide("git commit --amend", "block-git-commit")
        self.assertEqual(d["action"], "block")

    def test_git_no_pager_commit_blocks(self):
        d = self.core.decide("git --no-pager commit -m x", "block-git-commit")
        self.assertEqual(d["action"], "block")

    def test_git_status_allows(self):
        d = self.core.decide("git status", "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_git_log_allows(self):
        # log is warn-git-log's job, not block-git-commit's
        d = self.core.decide("git log", "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_git_diff_allows(self):
        d = self.core.decide("git diff", "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_ls_allows(self):
        d = self.core.decide("ls -la", "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_empty_allows(self):
        d = self.core.decide("", "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_whitespace_allows(self):
        d = self.core.decide("   ", "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_naming_the_command_in_a_quoted_argument_allows(self):
        # Changed deliberately, with the repository owner's approval.
        #
        # The original inline-grep .sh matched the substring anywhere in
        # the command line, and the extraction into this core preserved
        # that bit-for-bit. The cost turned out to be higher than "false
        # positives in echo output": it blocked `grep` for the phrase and
        # any heredoc writing documentation that mentions the rule, so
        # the guard fired on reading and writing prose *about* itself.
        #
        # The replacement requires `git` in command position. The tests
        # below pin the other half of the bargain — every spelling that
        # can actually execute still blocks.
        for command in ('echo "git commit"',
                        "grep -rn 'git commit' docs/",
                        "rg 'git commit' --files-with-matches"):
            d = self.core.decide(command, "block-git-commit")
            self.assertEqual(d["action"], "allow", command)

    def test_shell_wrapper_around_the_command_still_blocks(self):
        # The narrowing must not open an evasion. A command string handed
        # to a shell wrapper is followed and examined in its own right.
        for command in ('bash -c "git commit -m x"',
                        "sh -c 'git commit'",
                        'eval "git commit"',
                        'bash -c "bash -c \'git commit\'"'):
            d = self.core.decide(command, "block-git-commit")
            self.assertEqual(d["action"], "block", command)

    def test_eval_reads_all_of_its_arguments(self):
        # eval joins every argument into the script it runs, not just the first one.
        for command in ("eval git commit -m x",
                        "eval -- git commit",
                        "ls && eval git commit",
                        "bash -c 'ls' && eval git commit -m x",
                        "sh -c 'echo hi'; bash -c 'git commit'"):
            d = self.core.decide(command, "block-git-commit")
            self.assertEqual(d["action"], "block", command)
        for command in ("eval echo git commit",
                        "eval git status; echo commit",
                        "eval"):
            d = self.core.decide(command, "block-git-commit")
            self.assertEqual(d["action"], "allow", command)

    def test_shell_wrapper_with_valued_options_still_blocks(self):
        # An option's value (pipefail, extglob, an rcfile) is not the command string.
        for command in ('bash -o pipefail -c "git commit -m x"',
                        "bash -euo pipefail -c 'git commit'",
                        "bash +O extglob -c 'git commit'",
                        "bash --rcfile /dev/null -c 'git commit'",
                        "bash +e -c 'git commit'",
                        "sh -- 'git commit'"):
            d = self.core.decide(command, "block-git-commit")
            self.assertEqual(d["action"], "block", command)

    def test_shell_script_argument(self):
        argument = self.core.shell_script_argument
        self.assertEqual(argument(["-o", "pipefail", "-c", "s"]), "s")
        self.assertEqual(argument(["-euo", "pipefail", "-c", "s"]), "s")
        self.assertEqual(argument(["+e", "-c", "s", "argv0"]), "s")
        self.assertEqual(argument(["--noprofile", "-c", "s"]), "s")
        self.assertEqual(argument(["-c", "--", "-s"]), "-s")
        self.assertEqual(argument(["-", "s"]), "s")
        self.assertEqual(argument([""]), "")
        self.assertIsNone(argument([]))
        self.assertIsNone(argument(["-o"]))
        self.assertIsNone(argument(["-o", "pipefail"]))
        self.assertIsNone(argument(["--"]))

    def test_shell_runs_command_string(self):
        runs = self.core.shell_runs_command_string
        self.assertTrue(runs(["-c", "s"]))
        self.assertTrue(runs(["-lc", "s"]))
        self.assertTrue(runs(["-euo", "pipefail", "-c", "s"]))
        self.assertTrue(runs(["-co", "pipefail", "s"]))
        self.assertFalse(runs(["script.sh"]))
        self.assertFalse(runs(["-e", "script.sh", "-c"]))
        self.assertFalse(runs(["-o", "noclobber", "script.sh"]))
        self.assertFalse(runs(["-C", "script.sh"]))
        self.assertFalse(runs(["--rcfile", "c", "script.sh"]))
        self.assertFalse(runs([]))

    def test_command_position_variants_still_block(self):
        for command in ("git add -A && git commit -m x",
                        "cd /tmp; git commit",
                        "/usr/bin/git commit",
                        "true | git commit"):
            d = self.core.decide(command, "block-git-commit")
            self.assertEqual(d["action"], "block", command)

    def test_unparseable_quoting_falls_back_to_the_substring_pattern(self):
        # Nothing reliable to tokenize, so the guard fails closed rather
        # than letting the command through unread.
        d = self.core.decide('git commit -m "unterminated', "block-git-commit")
        self.assertEqual(d["action"], "block")

    def test_commit_tree_plumbing_still_blocks(self):
        # `commit-tree` creates a commit object. The substring pattern
        # blocked it because `git commit` is a prefix of it; matching the
        # subcommand exactly released it, and a prior session is on record
        # using exactly this route to commit while the guard was in force.
        d = self.core.decide("git commit-tree $T -p $P -m msg", "block-git-commit")
        self.assertEqual(d["action"], "block")

    def test_commit_graph_is_allowed(self):
        # Writes a cache file and creates no commit. The substring pattern
        # blocked it; that was a false positive, not a property to keep.
        d = self.core.decide("git commit-graph write", "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_separator_inside_a_quoted_argument_is_not_a_separator(self):
        # Splitting the raw text on `&&` treats the one inside this
        # argument as a pipeline boundary, which turns a string
        # *describing* a command into a command. Separators are therefore
        # recognised on the token stream, where quoting still applies.
        d = self.core.decide('echo "cd /repo && git commit -m x"',
                             "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_heredoc_documenting_the_command_allows(self):
        # The shape that blocked this guard's own test file being written.
        command = (
            "python3 - <<'PY'\n"
            "cases = ('bash -c \"git commit\"', \"cd /r && git commit\")\n"
            "PY"
        )
        d = self.core.decide(command, "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_heredoc_prose_with_an_apostrophe_allows(self):
        # shlex has no notion of a heredoc and tokenizes the body as
        # arguments, so one apostrophe in an ordinary English word made
        # the whole command unparseable and sent it to the substring
        # fallback. Writing prose about the guard tripped the guard.
        command = (
            "cat > notes.md <<'EOF'\n"
            "Don't run git commit here; the developer's the one who does.\n"
            "EOF"
        )
        d = self.core.decide(command, "block-git-commit")
        self.assertEqual(d["action"], "allow")

    def test_heredoc_piped_into_a_shell_still_blocks(self):
        # The body is data right up until something executes it.
        for invoker in ("bash", "sh"):
            command = "cat <<'EOF' | " + invoker + "\ngit commit -m x\nEOF"
            d = self.core.decide(command, "block-git-commit")
            self.assertEqual(d["action"], "block", invoker)


class BlockGitWorktreeTests(unittest.TestCase):
    """block-git-worktree policy: blocks `git worktree add ...`."""

    def setUp(self):
        self.core = _load_core()

    def test_plain_worktree_add_blocks(self):
        d = self.core.decide("git worktree add /tmp/wt", "block-git-worktree")
        self.assertEqual(d["action"], "block")
        self.assertIn("BLOCKED", d["reason"])
        self.assertIn("working tree", d["reason"])

    def test_worktree_list_allows(self):
        d = self.core.decide("git worktree list", "block-git-worktree")
        self.assertEqual(d["action"], "allow")

    def test_worktree_remove_allows(self):
        d = self.core.decide("git worktree remove /tmp/wt", "block-git-worktree")
        self.assertEqual(d["action"], "allow")

    def test_worktree_prune_allows(self):
        d = self.core.decide("git worktree prune", "block-git-worktree")
        self.assertEqual(d["action"], "allow")

    def test_worktree_with_flag_add_blocks(self):
        d = self.core.decide("git worktree --track add /tmp/wt", "block-git-worktree")
        self.assertEqual(d["action"], "block")

    def test_worktree_with_short_flag_add_blocks(self):
        d = self.core.decide("git worktree -d add /tmp/wt", "block-git-worktree")
        self.assertEqual(d["action"], "block")

    def test_naming_the_command_in_a_quoted_argument_allows(self):
        # Same deliberate change as block-git-commit: naming the command
        # is not running it, and matching the mention blocked searching
        # and documenting the rule.
        for command in ('echo "git worktree add"',
                        "grep -rn 'git worktree add' docs/"):
            d = self.core.decide(command, "block-git-worktree")
            self.assertEqual(d["action"], "allow", command)

    def test_bare_worktree_add_without_git_allows(self):
        # The legacy pattern was not anchored on `git`, so a bare
        # `worktree add` blocked. `worktree` is not an executable, so
        # without `git` in front of it nothing creates a worktree.
        d = self.core.decide("worktree add /tmp/wt", "block-git-worktree")
        self.assertEqual(d["action"], "allow")

    def test_shell_wrapper_around_worktree_add_still_blocks(self):
        for command in ('bash -c "git worktree add /tmp/wt"',
                        "sh -c 'git worktree add /tmp/wt'"):
            d = self.core.decide(command, "block-git-worktree")
            self.assertEqual(d["action"], "block", command)

    def test_worktree_command_position_variants_still_block(self):
        for command in ("cd /repo && git worktree add /tmp/wt",
                        "cd /repo; git worktree add /tmp/wt",
                        "/usr/bin/git worktree add /tmp/wt",
                        "git --git-dir=/repo/.git worktree add /tmp/wt"):
            d = self.core.decide(command, "block-git-worktree")
            self.assertEqual(d["action"], "block", command)

    def test_worktree_unparseable_quoting_falls_back(self):
        d = self.core.decide('git worktree add "/tmp/unterminated',
                             "block-git-worktree")
        self.assertEqual(d["action"], "block")

    def test_worktree_list_still_allows_alongside_the_narrowing(self):
        # The read-only subcommand is the one the rule explicitly permits;
        # `follow="add"` is what keeps it out of the block.
        for command in ("git worktree list",
                        "git worktree list --porcelain",
                        "git worktree remove /tmp/wt",
                        "git worktree prune"):
            d = self.core.decide(command, "block-git-worktree")
            self.assertEqual(d["action"], "allow", command)

    def test_git_status_allows(self):
        d = self.core.decide("git status", "block-git-worktree")
        self.assertEqual(d["action"], "allow")

    def test_ls_allows(self):
        d = self.core.decide("ls -la", "block-git-worktree")
        self.assertEqual(d["action"], "allow")

    def test_empty_allows(self):
        d = self.core.decide("", "block-git-worktree")
        self.assertEqual(d["action"], "allow")


class WarnGitLogTests(unittest.TestCase):
    """warn-git-log policy: warns on `git log ...`."""

    def setUp(self):
        self.core = _load_core()

    def test_plain_git_log_warns(self):
        d = self.core.decide("git log", "warn-git-log")
        self.assertEqual(d["action"], "warn")
        self.assertIn("memory_branch_context", d["context"])
        # The stderr field carries the human-visible banner.
        self.assertIn("REMINDER", d["stderr"])
        self.assertIn("memory_branch_context", d["stderr"])

    def test_git_log_with_flags_warns(self):
        for cmd in [
            "git log --oneline -5",
            "git log -p",
            "git --no-pager log",
            "git log --all --graph",
            "git log --author=alice",
        ]:
            with self.subTest(cmd=cmd):
                d = self.core.decide(cmd, "warn-git-log")
                self.assertEqual(d["action"], "warn")

    def test_git_shortlog_allows(self):
        # `shortlog` is a different subcommand, not `log`
        d = self.core.decide("git shortlog", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_git_status_allows(self):
        d = self.core.decide("git status", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_git_commit_allows(self):
        # commit is block-git-commit's job
        d = self.core.decide("git commit -m x", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_ls_allows(self):
        d = self.core.decide("ls -la", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_empty_allows(self):
        d = self.core.decide("", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_whitespace_allows(self):
        d = self.core.decide("   ", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_git_log_dot_txt_allows(self):
        # False positive guard: a file called `log.txt`
        d = self.core.decide("git log.txt", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_cat_git_log_allows(self):
        # False positive guard: a path `git/log`
        d = self.core.decide("cat git/log", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_local_log_allows(self):
        # False positive guard: a local binary `./log`
        d = self.core.decide("./log", "warn-git-log")
        self.assertEqual(d["action"], "allow")

    def test_echo_with_git_log_allows(self):
        # `git log` as a quoted argument
        d = self.core.decide('echo "git log"', "warn-git-log")
        self.assertEqual(d["action"], "allow")


class BlockBranchTrackMasterTests(unittest.TestCase):
    """block-branch-track-master: refuse non-master branches that track or push to remote master/main."""

    def setUp(self):
        self.core = _load_core()

    def _action(self, command):
        return self.core.decide(command, "block-branch-track-master")["action"]

    # --- the exact recurring footgun: branch off a remote master/main ref ---
    def test_checkout_b_off_origin_master_blocks(self):
        d = self.core.decide("git checkout -b feature/x origin/master", "block-branch-track-master")
        self.assertEqual(d["action"], "block")
        self.assertIn("BLOCKED", d["reason"])
        self.assertIn("--no-track", d["reason"])
        self.assertIn("feature/x", d["reason"])

    def test_checkout_b_off_origin_main_blocks(self):
        self.assertEqual(self._action("git checkout -b feature origin/main"), "block")

    def test_checkout_capital_b_off_origin_master_blocks(self):
        self.assertEqual(self._action("git checkout -B feature origin/master"), "block")

    def test_switch_c_off_origin_master_blocks(self):
        self.assertEqual(self._action("git switch -c feature origin/master"), "block")

    def test_switch_create_long_off_origin_master_blocks(self):
        self.assertEqual(self._action("git switch --create feature origin/master"), "block")

    def test_branch_off_origin_master_blocks(self):
        self.assertEqual(self._action("git branch feature origin/master"), "block")

    def test_off_upstream_master_blocks(self):
        self.assertEqual(self._action("git checkout -b feature upstream/master"), "block")

    def test_compound_cd_then_checkout_blocks(self):
        self.assertEqual(self._action("cd /repo && git checkout -b feature origin/master"), "block")

    def test_git_dash_c_path_global_option_blocks(self):
        self.assertEqual(self._action("git -C /repo checkout -b feature origin/master"), "block")

    # --- correct forms are allowed ---
    def test_no_track_form_allows(self):
        self.assertEqual(self._action("git checkout -b feature --no-track origin/master"), "allow")

    def test_checkout_b_no_start_point_allows(self):
        self.assertEqual(self._action("git checkout -b feature"), "allow")

    def test_off_local_master_allows(self):
        self.assertEqual(self._action("git checkout -b feature master"), "allow")

    def test_recreate_master_from_origin_master_allows(self):
        self.assertEqual(self._action("git checkout -b master origin/master"), "allow")

    def test_branch_name_with_master_suffix_allows(self):
        self.assertEqual(self._action("git checkout -b feature/master"), "allow")

    def test_plain_checkout_allows(self):
        self.assertEqual(self._action("git checkout master"), "allow")

    def test_switch_existing_allows(self):
        self.assertEqual(self._action("git switch develop"), "allow")

    def test_branch_list_allows(self):
        self.assertEqual(self._action("git branch -a"), "allow")

    def test_branch_delete_allows(self):
        self.assertEqual(self._action("git branch -d feature"), "allow")

    # --- set-upstream to remote master/main ---
    def test_set_upstream_eq_origin_master_blocks(self):
        self.assertEqual(self._action("git branch --set-upstream-to=origin/master"), "block")

    def test_set_upstream_space_origin_master_blocks(self):
        self.assertEqual(self._action("git branch --set-upstream-to origin/master feature"), "block")

    def test_set_upstream_short_u_blocks(self):
        self.assertEqual(self._action("git branch -u origin/master feature"), "block")

    def test_set_upstream_for_master_allows(self):
        self.assertEqual(self._action("git branch --set-upstream-to=origin/master master"), "allow")

    def test_set_upstream_to_feature_allows(self):
        self.assertEqual(self._action("git branch --set-upstream-to=origin/feature mybranch"), "allow")

    # --- pushes that overwrite a protected branch ---
    def test_push_head_to_master_blocks(self):
        self.assertEqual(self._action("git push origin HEAD:master"), "block")

    def test_push_branch_to_master_blocks(self):
        self.assertEqual(self._action("git push origin feature:master"), "block")

    def test_push_delete_master_blocks(self):
        self.assertEqual(self._action("git push origin :master"), "block")
        self.assertEqual(self._action("git push origin --delete master"), "block")

    def test_push_head_to_main_blocks(self):
        self.assertEqual(self._action("git push origin HEAD:main"), "block")

    def test_force_push_to_master_blocks(self):
        self.assertEqual(self._action("git push --force origin develop:master"), "block")

    def test_push_master_to_master_allows(self):
        self.assertEqual(self._action("git push origin master"), "allow")

    def test_push_master_to_main_blocks(self):
        self.assertEqual(self._action("git push origin master:main"), "block")

    def test_push_main_to_master_blocks(self):
        self.assertEqual(self._action("git push origin main:master"), "block")

    def test_push_feature_to_own_name_allows(self):
        self.assertEqual(self._action("git push -u origin feature"), "allow")

    def test_push_same_name_refspec_allows(self):
        self.assertEqual(self._action("git push origin feature:feature"), "allow")

    def test_bare_push_allows(self):
        # not visible from the command string; covered by the config layer
        self.assertEqual(self._action("git push"), "allow")

    # --- unrelated commands ---
    def test_git_status_allows(self):
        self.assertEqual(self._action("git status"), "allow")

    def test_ls_allows(self):
        self.assertEqual(self._action("ls -la"), "allow")

    def test_empty_allows(self):
        self.assertEqual(self._action(""), "allow")


class UnknownPolicyTests(unittest.TestCase):
    """Unknown policies are allowed (defensive) but log to stderr."""

    def setUp(self):
        self.core = _load_core()

    def test_unknown_policy_allows(self):
        d = self.core.decide("anything goes", "block-git-foo")
        self.assertEqual(d["action"], "allow")

    def test_unknown_policy_logs_to_stderr(self):
        d = self.core.decide("anything goes", "block-git-foo")
        self.assertIn("unknown policy", d["stderr"])


class StdinModeTests(unittest.TestCase):
    """The .sh adapter contract: --stdin mode renders natively."""

    def _run_stdin(self, policy, command, job=True):
        payload = json.dumps({"tool_input": {"command": command}})
        r = subprocess.run(
            ["python3", CORE_PATH, "--stdin", policy],
            input=payload,
            capture_output=True,
            text=True,
            timeout=5,
            env=_session_env(job),
        )
        return r

    def test_block_git_commit_exits_2_with_stderr(self):
        r = self._run_stdin("block-git-commit", "git commit -m x")
        self.assertEqual(r.returncode, 2)
        self.assertIn("BLOCKED", r.stderr)
        self.assertIn("git add", r.stderr)
        self.assertEqual(r.stdout, "")

    def test_block_git_commit_allow_exits_0_silently(self):
        r = self._run_stdin("block-git-commit", "git status")
        self.assertEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertEqual(r.stderr, "")

    def test_block_git_worktree_exits_2_with_stderr(self):
        r = self._run_stdin("block-git-worktree", "git worktree add /tmp/wt")
        self.assertEqual(r.returncode, 2)
        self.assertIn("BLOCKED", r.stderr)
        self.assertIn("working tree", r.stderr)

    def test_block_git_worktree_allow_exits_0_silently(self):
        r = self._run_stdin("block-git-worktree", "git worktree list")
        self.assertEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertEqual(r.stderr, "")

    def test_worktree_add_allowed_in_interactive_session(self):
        """Named for the exemption interactive sessions once had; they are now blocked too,
        since a session's hooks guard only the working tree it was started in."""
        r = self._run_stdin("block-git-worktree", "git worktree add /tmp/wt", job=False)
        self.assertEqual(r.returncode, 2)
        self.assertIn("not permitted in any session", r.stderr)

    def test_legacy_workstream_url_marks_a_job(self):
        # A node running a harness from before AR_FLOWTREE_JOB still sets
        # AR_WORKSTREAM_URL, and must keep the block.
        payload = json.dumps({"tool_input": {"command": "git worktree add /tmp/wt"}})
        env = _session_env(False)
        env["AR_WORKSTREAM_URL"] = "http://controller/api/workstreams/w1"
        r = subprocess.run(
            ["python3", CORE_PATH, "--stdin", "block-git-worktree"],
            input=payload, capture_output=True, text=True, timeout=5, env=env)
        self.assertEqual(r.returncode, 2)
        self.assertIn("FlowTree job", r.stderr)

    def test_other_policies_ignore_the_session(self):
        r = self._run_stdin("block-git-commit", "git commit -m x", job=False)
        self.assertEqual(r.returncode, 2)

    def test_warn_git_log_exits_0_with_banner(self):
        r = self._run_stdin("warn-git-log", "git log")
        self.assertEqual(r.returncode, 0)
        self.assertIn("REMINDER", r.stderr)
        self.assertIn("memory_branch_context", r.stderr)
        # warn does not emit JSON on stdout; the model sees the
        # reminder in the (Claude Code) tool output stream instead.
        self.assertEqual(r.stdout, "")

    def test_warn_git_log_allow_exits_0_silently(self):
        r = self._run_stdin("warn-git-log", "git status")
        self.assertEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertEqual(r.stderr, "")

    def test_block_branch_track_master_exits_2_with_stderr(self):
        r = self._run_stdin("block-branch-track-master", "git checkout -b feature origin/master")
        self.assertEqual(r.returncode, 2)
        self.assertIn("BLOCKED", r.stderr)
        self.assertIn("--no-track", r.stderr)
        self.assertEqual(r.stdout, "")

    def test_block_branch_track_master_allow_exits_0_silently(self):
        r = self._run_stdin("block-branch-track-master", "git checkout -b feature --no-track origin/master")
        self.assertEqual(r.returncode, 0)
        self.assertEqual(r.stdout, "")
        self.assertEqual(r.stderr, "")

    def test_malformed_json_exits_0_silently(self):
        r = subprocess.run(
            ["python3", CORE_PATH, "--stdin", "block-git-commit"],
            input="not json",
            capture_output=True,
            text=True,
            timeout=5,
        )
        self.assertEqual(r.returncode, 0)


class ArgvModeTests(unittest.TestCase):
    """The .ts adapter contract: argv mode returns JSON, exit 0."""

    def _run_argv(self, policy, command, job=True):
        r = subprocess.run(
            ["python3", CORE_PATH, policy, command],
            capture_output=True,
            text=True,
            timeout=5,
            env=_session_env(job),
        )
        return r

    def test_block_git_commit_returns_block_json(self):
        r = self._run_argv("block-git-commit", "git commit -m x")
        self.assertEqual(r.returncode, 0)
        obj = json.loads(r.stdout)
        self.assertEqual(obj["action"], "block")
        self.assertIn("BLOCKED", obj["reason"])
        self.assertEqual(r.stderr, "")

    def test_block_git_worktree_returns_block_json(self):
        r = self._run_argv("block-git-worktree", "git worktree add /tmp/wt")
        self.assertEqual(r.returncode, 0)
        obj = json.loads(r.stdout)
        self.assertEqual(obj["action"], "block")

    def test_worktree_add_returns_allow_json_in_interactive_session(self):
        """Named for the exemption interactive sessions once had; the argv adapter now blocks too."""
        r = self._run_argv("block-git-worktree", "git worktree add /tmp/wt", job=False)
        self.assertEqual(json.loads(r.stdout)["action"], "block")

    def test_warn_git_log_returns_warn_json(self):
        r = self._run_argv("warn-git-log", "git log")
        self.assertEqual(r.returncode, 0)
        obj = json.loads(r.stdout)
        self.assertEqual(obj["action"], "warn")
        self.assertIn("memory_branch_context", obj["context"])
        self.assertIn("REMINDER", obj["stderr"])
        self.assertEqual(r.stderr, "")

    def test_allow_returns_allow_json(self):
        r = self._run_argv("block-git-commit", "git status")
        self.assertEqual(r.returncode, 0)
        obj = json.loads(r.stdout)
        self.assertEqual(obj["action"], "allow")
        self.assertEqual(obj["reason"], "")
        self.assertEqual(obj["context"], "")

    def test_block_branch_track_master_returns_block_json(self):
        r = self._run_argv("block-branch-track-master", "git checkout -b feature origin/master")
        self.assertEqual(r.returncode, 0)
        obj = json.loads(r.stdout)
        self.assertEqual(obj["action"], "block")
        self.assertIn("BLOCKED", obj["reason"])
        self.assertEqual(r.stderr, "")


class BitForBitEquivalenceTests(unittest.TestCase):
    """The core must agree with the original inline .sh grep -E
    patterns on a sample of representative commands. This is the
    load-bearing regression test for the extraction from the three
    .sh scripts into a shared core.

    One documented exception, approved by the repository owner: for the
    two block-* git policies, a command that merely *names* the
    subcommand in a quoted argument no longer blocks, and for
    `block-git-worktree` the subcommand must now be reached through
    `git`. See the two `*_diverges_from_inline_grep_*` tests below for
    the exact boundaries. Equivalence still holds for every command that
    can actually execute the subcommand, which is the property the guards
    exist to enforce.
    """

    def setUp(self):
        self.core = _load_core()

    def _legacy_grep(self, command, policy):
        """The pre-extraction grep -E pattern from the original .sh
        scripts, translated to Python regex (POSIX [[:space:]] →
        \\s). Returns True if the original .sh would have taken the
        action (block for block-*, warn for warn-*)."""
        if policy == "block-git-commit":
            pattern = r'git(?:\s+--[a-z-]+)*\s+commit'
        elif policy == "block-git-worktree":
            pattern = r'worktree(?:\s+-\S+)*\s+add(?:\s|$)'
        elif policy == "warn-git-log":
            pattern = r'(?:^|[\s|;&])git(?:\s+--[a-z-]+)*\s+log(?:\s|$)'
        else:
            return False
        return bool(re.search(pattern, command))

    def test_block_git_commit_sample_matches_inline_grep(self):
        sample = [
            ("git commit -m 'fix'", "block"),
            ("git commit", "block"),
            ("git commit --amend", "block"),
            ("git --no-pager commit -m x", "block"),
            ("git status", "allow"),
            ("git log", "allow"),
            ("git diff", "allow"),
            ("ls -la", "allow"),
            ("", "allow"),
            ("   ", "allow"),
        ]
        for cmd, _ in sample:
            with self.subTest(cmd=cmd):
                expected_block = self._legacy_grep(cmd, "block-git-commit")
                expected_action = "block" if expected_block else "allow"
                actual_action = self.core.decide(cmd, "block-git-commit")["action"]
                self.assertEqual(actual_action, expected_action,
                                 f"block-git-commit: {cmd!r}: expected {expected_action!r}, got {actual_action!r}")

    def test_block_git_commit_diverges_from_inline_grep_on_mentions(self):
        """The one approved divergence, pinned so it stays exactly this size.

        A mention no longer blocks; anything that can execute still does.
        Asserting the legacy pattern would have blocked these is the point
        — it documents that the change is intentional rather than a
        regression that happened to go unnoticed.
        """
        mentions = ('echo "git commit"', "grep -rn 'git commit' docs/")
        for cmd in mentions:
            with self.subTest(cmd=cmd):
                self.assertTrue(self._legacy_grep(cmd, "block-git-commit"),
                                "sample no longer exercises the divergence")
                self.assertEqual(
                    "allow", self.core.decide(cmd, "block-git-commit")["action"])

        executable = ('bash -c "git commit"', "git add -A && git commit")
        for cmd in executable:
            with self.subTest(cmd=cmd):
                self.assertTrue(self._legacy_grep(cmd, "block-git-commit"))
                self.assertEqual(
                    "block", self.core.decide(cmd, "block-git-commit")["action"],
                    "narrowing must not release a command that can execute")

    def test_block_git_worktree_sample_matches_inline_grep(self):
        sample = [
            ("git worktree add /tmp/wt", "block"),
            ("git worktree list", "allow"),
            ("git worktree remove /tmp/wt", "allow"),
            ("git worktree prune", "allow"),
            ("git worktree --track add /tmp/wt", "block"),
            ("git worktree -d add /tmp/wt", "block"),
            ("git status", "allow"),
            ("ls -la", "allow"),
            ("", "allow"),
        ]
        for cmd, _ in sample:
            with self.subTest(cmd=cmd):
                expected_block = self._legacy_grep(cmd, "block-git-worktree")
                expected_action = "block" if expected_block else "allow"
                actual_action = self.core.decide(cmd, "block-git-worktree")["action"]
                self.assertEqual(actual_action, expected_action,
                                 f"block-git-worktree: {cmd!r}: expected {expected_action!r}, got {actual_action!r}")

    def test_block_git_worktree_diverges_from_inline_grep_on_mentions(self):
        """The approved worktree divergences, pinned so they stay this size.

        Asserting the legacy pattern would have blocked these documents
        that the change is intentional rather than an unnoticed
        regression.
        """
        released = ('echo "git worktree add /tmp/wt"', "worktree add /tmp/wt")
        for cmd in released:
            with self.subTest(cmd=cmd):
                self.assertTrue(self._legacy_grep(cmd, "block-git-worktree"),
                                "sample no longer exercises the divergence")
                self.assertEqual(
                    "allow", self.core.decide(cmd, "block-git-worktree")["action"])

        executable = ('bash -c "git worktree add /tmp/wt"',
                      "cd /repo && git worktree add /tmp/wt")
        for cmd in executable:
            with self.subTest(cmd=cmd):
                self.assertTrue(self._legacy_grep(cmd, "block-git-worktree"))
                self.assertEqual(
                    "block", self.core.decide(cmd, "block-git-worktree")["action"],
                    "narrowing must not release a command that can execute")

    def test_warn_git_log_sample_matches_inline_grep(self):
        sample = [
            ("git log", "warn"),
            ("git log --oneline -5", "warn"),
            ("git log -p", "warn"),
            ("git --no-pager log", "warn"),
            ("git log --all --graph", "warn"),
            ("git shortlog", "allow"),
            ("git status", "allow"),
            ("git commit -m x", "allow"),
            ("ls -la", "allow"),
            ("", "allow"),
            ("git log.txt", "allow"),
            ("cat git/log", "allow"),
            ("./log", "allow"),
        ]
        for cmd, _ in sample:
            with self.subTest(cmd=cmd):
                expected_warn = self._legacy_grep(cmd, "warn-git-log")
                expected_action = "warn" if expected_warn else "allow"
                actual_action = self.core.decide(cmd, "warn-git-log")["action"]
                self.assertEqual(actual_action, expected_action,
                                 f"warn-git-log: {cmd!r}: expected {expected_action!r}, got {actual_action!r}")


if __name__ == "__main__":
    unittest.main(verbosity=2)
