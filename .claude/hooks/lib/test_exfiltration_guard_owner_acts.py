#!/usr/bin/env python3
"""Exfiltration-guard tests for the ``gh`` operations that are the owner's acts.

Merging a pull request, marking one ready, and dispatching a workflow with
the ``override_integrity_checks`` input belong to the project owner. The
guard refuses each of them with a message that says so, whatever spelling
the command uses. The ``gh pr`` reads an agent needs (view, list, checks)
still pass.

Built on the shared :class:`GuardFixture` from test_exfiltration_guard_check.py.
CI runs this module via ``python3 -m unittest discover -p "test_exfiltration_guard_*.py"``.
"""
import unittest

from test_exfiltration_guard_check import GuardFixture


class PullRequestMergeTests(GuardFixture):
    """``gh pr merge`` is refused in any form."""

    def test_gh_pr_merge_blocks(self):
        for cmd in ("gh pr merge", "gh pr merge 12", "gh pr merge 12 --admin",
                    "gh pr merge 12 --squash --auto", "gh pr merge --merge 12",
                    "gh pr -R almostrealism/common merge 12",
                    "gh pr --repo almostrealism/common merge 12",
                    "gh pr --repo=almostrealism/common merge 12",
                    "gh pr -Ralmostrealism/common merge 12",
                    "gh --hostname github.com pr merge 12"):
            with self.subTest(cmd=cmd):
                self.assertBlocked(self.bash(cmd), "gh pr merge", "owner's act")

    def test_gh_pr_merge_inside_compound_command_blocks(self):
        self.assertBlocked(self.bash("gh pr checks 12 && gh pr merge 12 --admin"),
                           "gh pr merge", "owner's act")

    def test_gh_pr_action_computed_at_run_time_blocks(self):
        self.assertBlocked(self.bash("gh pr $ACTION 12"), "computed at run time")

    def test_gh_api_merge_put_blocks(self):
        for cmd in ("gh api -X PUT repos/almostrealism/common/pulls/12/merge",
                    "gh api --method PUT repos/almostrealism/common/pulls/12/merge",
                    "gh api --method=PUT repos/almostrealism/common/pulls/12/merge",
                    "gh api -XPUT repos/almostrealism/common/pulls/12/merge/",
                    "gh api repos/almostrealism/common/pulls/12/merge -X PUT",
                    "gh api repos/almostrealism/common/pulls/12/merge -f merge_method=squash"):
            with self.subTest(cmd=cmd):
                self.assertBlocked(self.bash(cmd), "merge endpoint", "owner's act")

    def test_gh_api_graphql_merge_mutation_blocks(self):
        for mutation in ("mergePullRequest", "enablePullRequestAutoMerge",
                         "markPullRequestReadyForReview"):
            with self.subTest(mutation=mutation):
                cmd = f"gh api graphql -f query='mutation {{ {mutation}(input: {{}}) {{ x }} }}'"
                self.assertBlocked(self.bash(cmd), "mutation", "owner's act")

    def test_gh_api_merge_get_allows(self):
        """``GET .../merge`` only reports whether the pull request is merged."""
        self.assertAllowed(self.bash("gh api repos/almostrealism/common/pulls/12/merge"))
        self.assertAllowed(self.bash("gh api -X GET repos/almostrealism/common/pulls/12/merge"))


class PullRequestReadyTests(GuardFixture):
    """``gh pr ready`` can dispatch plan implementation, so it is refused."""

    def test_gh_pr_ready_blocks(self):
        for cmd in ("gh pr ready", "gh pr ready 12", "gh pr ready 12 --undo",
                    "gh pr -R almostrealism/common ready 12"):
            with self.subTest(cmd=cmd):
                self.assertBlocked(self.bash(cmd), "gh pr ready", "owner's act")


class OverrideDispatchTests(GuardFixture):
    """Dispatching a workflow with ``override_integrity_checks`` is refused."""

    def test_gh_workflow_run_with_override_blocks(self):
        for cmd in ("gh workflow run analysis.yaml -f override_integrity_checks=true",
                    "gh workflow run analysis.yaml -foverride_integrity_checks=true",
                    "gh workflow run analysis.yaml -F override_integrity_checks=true",
                    "gh workflow run analysis.yaml --field override_integrity_checks=true",
                    "gh workflow run analysis.yaml --field=override_integrity_checks=true",
                    "gh workflow run analysis.yaml --raw-field override_integrity_checks=true",
                    "gh workflow run analysis.yaml --ref master -f OVERRIDE_INTEGRITY_CHECKS=true"):
            with self.subTest(cmd=cmd):
                self.assertBlocked(self.bash(cmd), "override_integrity_checks", "owner's act")

    def test_gh_workflow_run_with_unseen_inputs_blocks(self):
        for cmd in ("gh workflow run analysis.yaml --input inputs.json",
                    "gh workflow run analysis.yaml --json"):
            with self.subTest(cmd=cmd):
                self.assertBlocked(self.bash(cmd), "the guard cannot read")

    def test_gh_workflow_run_with_computed_input_blocks(self):
        self.assertBlocked(self.bash("gh workflow run analysis.yaml -f $INPUT"),
                           "computed at run time")

    def test_gh_workflow_run_without_override_allows(self):
        self.assertAllowed(self.bash("gh workflow run analysis.yaml --ref ci/x -f depth=2"))
        self.assertAllowed(self.bash("gh workflow list"))
        self.assertAllowed(self.bash("gh workflow view analysis.yaml"))

    def test_gh_api_dispatch_with_override_blocks(self):
        endpoint = "repos/almostrealism/common/actions/workflows/analysis.yaml/dispatches"
        for body in ("-f ref=master -f inputs[override_integrity_checks]=true",
                     "-F inputs[override_integrity_checks]=true",
                     "--field inputs[override_integrity_checks]=true",
                     "--raw-field inputs[override_integrity_checks]=true",
                     "--input body.json"):
            with self.subTest(body=body):
                self.assertBlocked(self.bash(f"gh api -X POST {endpoint} {body}"),
                                   "override_integrity_checks", "owner's act")


class RunRerunTests(GuardFixture):
    """``gh run rerun`` replays the original dispatch's inputs, so it is refused."""

    def test_gh_run_rerun_blocks(self):
        for cmd in ("gh run rerun", "gh run rerun 123", "gh run rerun 123 --failed",
                    "gh run rerun 123 --job 456", "gh run rerun --failed 123",
                    "gh run -R almostrealism/common rerun 123",
                    "gh run --repo=almostrealism/common rerun 123",
                    "gh run view 123 && gh run rerun 123"):
            with self.subTest(cmd=cmd):
                self.assertBlocked(self.bash(cmd), "gh run rerun", "override_integrity_checks")

    def test_gh_run_action_computed_at_run_time_blocks(self):
        self.assertBlocked(self.bash("gh run $ACTION 123"), "computed at run time")

    def test_gh_api_rerun_post_blocks(self):
        for endpoint in ("repos/almostrealism/common/actions/runs/123/rerun",
                         "repos/almostrealism/common/actions/runs/123/rerun-failed-jobs"):
            with self.subTest(endpoint=endpoint):
                self.assertBlocked(self.bash(f"gh api -X POST {endpoint}"), "mutating")

    def test_gh_run_reads_allow(self):
        for cmd in ("gh run list", "gh run list --branch ci/x --limit 5", "gh run view 123",
                    "gh run view 123 --log-failed", "gh run watch 123",
                    "gh run -R almostrealism/common view 123", "gh run view rerun"):
            with self.subTest(cmd=cmd):
                self.assertAllowed(self.bash(cmd))


class PullRequestReadsTests(GuardFixture):
    """The ``gh pr`` reads an agent needs still pass."""

    def test_gh_pr_reads_allow(self):
        for cmd in ("gh pr view", "gh pr view 12 --json title,state", "gh pr list",
                    "gh pr list --state open --limit 5", "gh pr checks 12",
                    "gh pr -R almostrealism/common view 12",
                    "gh pr --repo almostrealism/common checks 12",
                    "gh pr view merge-branch-name"):
            with self.subTest(cmd=cmd):
                self.assertAllowed(self.bash(cmd))


if __name__ == "__main__":
    unittest.main()
