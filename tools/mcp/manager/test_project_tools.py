"""Tests for the project and planning-document tools.

Split from ``test_server.py``, which had grown past the file-length cap. The
tests are unchanged; shared fixtures live in ``manager_test_support``.
"""

import base64
import json
import os
import subprocess
import sys
import unittest
from unittest import mock
from unittest.mock import MagicMock, patch
from urllib.error import HTTPError, URLError

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_all_scopes, _grant_scopes, _clear_scopes,
    _set_workspaces, _clear_workspaces, _reset_workspace_cache,
)
from inference import Synthesis  # noqa: E402
import plan_front_matter  # noqa: E402


class TestProjectCreateBranch(unittest.TestCase):

    def setUp(self):
        # The dispatched workflow registers a workstream, so the tool first
        # passes the controller's registration gate; these tests start from a
        # gate that has cleared the dispatch.
        patcher = patch.object(server, "_controller_post",
                               return_value={"ok": True, "cleared": True})
        self.mock_gate = patcher.start()
        self.addCleanup(patcher.stop)

    @patch.object(server, "_github_request")
    def test_gate_refusal_stops_the_dispatch(self, mock_gh):
        """A first call is refused by the gate, and nothing is dispatched: the
        workflow would register a workstream without the gate otherwise."""
        _grant_all_scopes()
        self.mock_gate.return_value = {
            "ok": False, "refusal": "confirmation-required", "confirmationToken": "tok",
            "ownerAnnouncement": "You MUST also tell the owner."}
        mock_gh.return_value = {"ok": True, "status": 204}
        result = server.project_create_branch(
            plan_title="HPC enforcement bootstrap", justification="x" * 60)
        self.assertFalse(result["ok"])
        self.assertEqual("tok", result["confirmationToken"])
        self.assertIn("You MUST also tell the owner.", result["next_steps"])
        self.assertFalse(any("/dispatches" in c[0][1] for c in mock_gh.call_args_list))

    @patch.object(server, "_github_request")
    def test_uncleared_ok_answer_is_reported_as_not_dispatched(self, mock_gh):
        """An ``ok`` answer without ``cleared`` (the branch already has a
        workstream) dispatches nothing, so the tool must not report success."""
        _grant_all_scopes()
        self.mock_gate.return_value = {"ok": True, "workstreamId": "ws-existing"}
        mock_gh.return_value = {"ok": True, "status": 204}
        result = server.project_create_branch(
            plan_title="HPC enforcement bootstrap", justification="x" * 60)
        self.assertFalse(result["ok"])
        self.assertIn("did not clear", result["error"])
        self.assertFalse(any("/dispatches" in c[0][1] for c in mock_gh.call_args_list))

    @patch.object(server, "_github_request")
    def test_gate_request_is_dispatch_only_and_attributed(self, mock_gh):
        """The gate is asked to clear, not create, and is told who is asking
        and why, so the justification is recorded before the dispatch."""
        _grant_all_scopes()
        mock_gh.return_value = {"ok": True, "status": 204}
        server.project_create_branch(
            plan_title="HPC enforcement bootstrap", justification="j" * 50,
            confirmation_token="tok", checked_workstreams="statement")
        path, body = self.mock_gate.call_args[0]
        self.assertEqual("/api/workstreams", path)
        self.assertTrue(body["dispatchOnly"])
        self.assertEqual("project/plan-hpc-enforcement-bootstrap", body["defaultBranch"])
        self.assertEqual("j" * 50, body["justification"])
        self.assertEqual("tok", body["confirmationToken"])
        self.assertEqual("statement", body["checkedStatement"])
        self.assertTrue(body["registrationCaller"].startswith("ar-manager:"))

    @patch.object(server, "_github_request")
    def test_gate_branch_for_titles_without_slug_characters(self, mock_gh):
        """A title with no letters or digits, or none at all, is judged as
        ``project/plan-untitled``; punctuation runs collapse to one hyphen and
        never lead or trail, so the first and second gate calls agree."""
        _grant_all_scopes()
        mock_gh.return_value = {"ok": True, "status": 204}
        expected = {
            "": "project/plan-untitled",
            "!!! ???": "project/plan-untitled",
            "  --Data / Loader v2!! ": "project/plan-data-loader-v2",
        }
        for title, branch in expected.items():
            server.project_create_branch(plan_title=title, justification="j" * 50)
            body = self.mock_gate.call_args[0][1]
            self.assertEqual(branch, body["defaultBranch"], title)

    @patch.object(server, "_github_request")
    def test_dispatch_default_repo(self, mock_gh):
        _grant_all_scopes()
        mock_gh.return_value = {"ok": True, "status": 204}
        result = server.project_create_branch(plan_title="my-feature")
        mock_gh.assert_called_once()
        call_path = mock_gh.call_args[0][1]
        self.assertIn("almostrealism/common", call_path)
        self.assertIn("master-agent-dispatch.yaml", call_path)
        self.assertEqual(
            "project-manager", mock_gh.call_args[0][2]["inputs"]["agent"])
        self.assertTrue(result["ok"])
        self.assertTrue(result["triggered"])

    @patch.object(server, "_github_request")
    def test_dispatch_forwards_plan_inputs(self, mock_gh):
        """plan_title/plan_content reach the workflow as declared inputs."""
        _grant_all_scopes()
        mock_gh.return_value = {"ok": True, "status": 204}
        server.project_create_branch(
            plan_title="my-feature", plan_content="# Plan\n\nDo the thing.")
        inputs = mock_gh.call_args[0][2]["inputs"]
        self.assertEqual("project-manager", inputs["agent"])
        self.assertEqual("my-feature", inputs["plan_title"])
        self.assertEqual("# Plan\n\nDo the thing.", inputs["plan_content"])

    @patch.object(server, "_github_request")
    def test_dispatch_omits_absent_plan_inputs(self, mock_gh):
        """Absent optional inputs are not sent at all."""
        _grant_all_scopes()
        mock_gh.return_value = {"ok": True, "status": 204}
        server.project_create_branch()
        inputs = mock_gh.call_args[0][2]["inputs"]
        self.assertEqual({"agent": "project-manager"}, inputs)

    @patch.object(server, "_github_request")
    def test_dispatch_explicit_repo(self, mock_gh):
        _grant_all_scopes()
        mock_gh.return_value = {"status": 204}
        result = server.project_create_branch(
            repo_url="https://github.com/myorg/myrepo")
        call_path = mock_gh.call_args[0][1]
        self.assertIn("myorg/myrepo", call_path)
        self.assertTrue(result["ok"])

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_dispatch_from_workstream(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "baseBranch": "main",
        }
        mock_gh.return_value = {"status": 204}
        result = server.project_create_branch(workstream_id="ws-test")
        payload = mock_gh.call_args[0][2]
        self.assertEqual(payload["ref"], "main")
        self.assertTrue(result["ok"])

    @patch.object(server, "_find_workstream")
    def test_workstream_not_found(self, mock_find):
        _grant_all_scopes()
        mock_find.return_value = None
        result = server.project_create_branch(workstream_id="ws-bad")
        self.assertFalse(result["ok"])
        self.assertIn("not found", result["error"])

    @patch.object(server, "_github_request")
    def test_workflow_failure(self, mock_gh):
        _grant_all_scopes()
        mock_gh.return_value = {"ok": False, "error": "Not Found"}
        result = server.project_create_branch()
        self.assertIn("next_steps", result)

    def test_requires_pipeline_scope(self):
        _grant_scopes("read", "write")
        with self.assertRaises(PermissionError):
            server.project_create_branch()

class TestProjectVerifyBranch(unittest.TestCase):

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_dispatch_verify(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
            "baseBranch": "master",
        }
        mock_gh.return_value = {"status": 204}
        result = server.project_verify_branch(workstream_id="ws-test")
        call_path = mock_gh.call_args[0][1]
        self.assertIn("verify-completion.yaml", call_path)
        payload = mock_gh.call_args[0][2]
        self.assertEqual(payload["ref"], "feature/x")
        self.assertTrue(result["ok"])

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_custom_branch(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        mock_gh.return_value = {"status": 204}
        server.project_verify_branch(
            workstream_id="ws-test", branch="feature/custom")
        payload = mock_gh.call_args[0][2]
        self.assertEqual(payload["ref"], "feature/custom")

    @patch.object(server, "_find_workstream")
    def test_missing_repo_url(self, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {"defaultBranch": "feature/x"}
        result = server.project_verify_branch(workstream_id="ws-test")
        self.assertFalse(result["ok"])

    @patch.object(server, "_find_workstream")
    def test_workstream_not_found(self, mock_find):
        _grant_all_scopes()
        mock_find.return_value = None
        result = server.project_verify_branch(workstream_id="ws-bad")
        self.assertFalse(result["ok"])
        self.assertIn("not found", result["error"])

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_defaults_plan_file_to_planning_document(self, mock_gh, mock_find):
        """An omitted plan_file falls back to the workstream's configured
        planningDocument rather than dispatching with no plan_file at all."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
            "planningDocument": "docs/plans/EXISTING.md",
        }
        mock_gh.return_value = {"status": 204}
        server.project_verify_branch(workstream_id="ws-test")
        payload = mock_gh.call_args[0][2]
        self.assertEqual("docs/plans/EXISTING.md", payload["inputs"]["plan_file"])

class TestProjectCommitPlan(unittest.TestCase):

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_commit_plan(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        mock_gh.side_effect = [
            {"sha": "abc123"},  # GET existing file
            {"content": {"sha": "new"}, "commit": {"sha": "def456"}},  # PUT
        ]
        result = server.project_commit_plan(
            workstream_id="ws-test",
            content="# Plan\nDo stuff",
            path="docs/plans/PLAN.md",
        )
        self.assertTrue(result["ok"])
        self.assertEqual(result["path"], "docs/plans/PLAN.md")
        self.assertEqual(result["commit_sha"], "def456")

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_auto_generates_path(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/my-plan",
        }
        mock_gh.side_effect = [
            {},  # GET existing (not found)
            {"content": {"sha": "new"}, "commit": {"sha": "abc"}},
        ]
        result = server.project_commit_plan(
            workstream_id="ws-test", content="# Plan")
        self.assertTrue(result["ok"])
        self.assertIn("PLAN-", result["path"])
        self.assertIn("feature-my-plan", result["path"])

    @patch.object(server, "_controller_post")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_defaults_path_to_configured_planning_document(
            self, mock_gh, mock_find, mock_post):
        """An omitted path uses the workstream's planningDocument instead of
        auto-generating a new one."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
            "planningDocument": "docs/plans/EXISTING.md",
        }
        mock_gh.side_effect = [
            {"sha": "abc123"},
            {"content": {"sha": "new"}, "commit": {"sha": "def456"}},
        ]
        result = server.project_commit_plan(
            workstream_id="ws-test", content="# Plan")
        self.assertTrue(result["ok"])
        self.assertEqual("docs/plans/EXISTING.md", result["path"])
        # The workstream already had a planningDocument, so no update call.
        mock_post.assert_not_called()

    @patch.object(server, "_controller_post")
    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_sets_planning_document_when_workstream_has_none(
            self, mock_gh, mock_find, mock_post):
        """A successful commit sets planningDocument when it was unset."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        mock_gh.side_effect = [
            {"sha": "abc123"},
            {"content": {"sha": "new"}, "commit": {"sha": "def456"}},
        ]
        result = server.project_commit_plan(
            workstream_id="ws-test",
            content="# Plan",
            path="docs/plans/NEW.md",
        )
        self.assertTrue(result["ok"])
        update_path, update_payload = mock_post.call_args[0]
        self.assertIn("ws-test", update_path)
        self.assertEqual("docs/plans/NEW.md", update_payload["planningDocument"])

    @patch.object(server, "_find_workstream")
    def test_path_traversal_blocked(self, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        result = server.project_commit_plan(
            workstream_id="ws-test",
            content="# Plan",
            path="../../../etc/passwd",
        )
        self.assertFalse(result["ok"])

    @patch.object(server, "_find_workstream")
    def test_sensitive_path_blocked(self, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        result = server.project_commit_plan(
            workstream_id="ws-test",
            content="# Plan",
            path=".github/workflows/evil.yaml",
        )
        self.assertFalse(result["ok"])

    def test_rejects_oversized_content(self):
        _grant_all_scopes()
        result = server.project_commit_plan(
            workstream_id="ws-test", content="x" * 100_001)
        self.assertFalse(result["ok"])
        self.assertIn("maximum length", result["error"])

    def _committed_text(self, mock_gh):
        payload = mock_gh.call_args_list[-1][0][2]
        return base64.b64decode(payload["content"]).decode("utf-8")

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_plan_without_header_gets_proposed_header(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        mock_gh.side_effect = [{}, {"content": {"sha": "new"}, "commit": {"sha": "c"}}]
        result = server.project_commit_plan(
            workstream_id="ws-test", content="# Plan\nDo stuff",
            path="docs/plans/PLAN-x.md")
        self.assertTrue(result["ok"])
        text = self._committed_text(mock_gh)
        self.assertTrue(text.startswith("---\nstatus: proposed\ncreated: "), text)
        self.assertIn("\nclosed: \ntracker: []\n---\n\n# Plan\nDo stuff", text)

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_plan_with_valid_header_is_committed_unchanged(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        mock_gh.side_effect = [{}, {"content": {"sha": "new"}, "commit": {"sha": "c"}}]
        content = ("---\nstatus: approved\ncreated: 2026-10-01\nclosed:\n"
                   "tracker: [abc]\n---\n\n# Plan\n")
        result = server.project_commit_plan(
            workstream_id="ws-test", content=content, path="docs/plans/PLAN-x.md")
        self.assertTrue(result["ok"])
        self.assertEqual(self._committed_text(mock_gh), content)

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_plan_with_malformed_header_is_refused(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        content = "---\nstatus: completed\ncreated: 2026-10-01\nclosed:\ntracker: []\n---\n"
        result = server.project_commit_plan(
            workstream_id="ws-test", content=content, path="docs/plans/PLAN-x.md")
        self.assertFalse(result["ok"])
        self.assertIn("requires a closed date", result["error"])
        mock_gh.assert_not_called()

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_non_plan_path_gets_no_header(self, mock_gh, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        mock_gh.side_effect = [{}, {"content": {"sha": "new"}, "commit": {"sha": "c"}}]
        result = server.project_commit_plan(
            workstream_id="ws-test", content="# Log\n", path="docs/plans/MANAGER_LOG.md")
        self.assertTrue(result["ok"])
        self.assertEqual(self._committed_text(mock_gh), "# Log\n")

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_custom_plans_dir_gets_lifecycle_header(self, mock_gh, mock_find):
        """A plan under a consumer-supplied plans_dir gets the same header a
        docs/plans plan would — the directory is the only thing that changes."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        mock_gh.side_effect = [{}, {"content": {"sha": "new"}, "commit": {"sha": "c"}}]
        result = server.project_commit_plan(
            workstream_id="ws-test", content="# Plan\nDo stuff",
            path="planning/PLAN-x.md", plans_dir="planning")
        self.assertTrue(result["ok"])
        text = self._committed_text(mock_gh)
        self.assertTrue(text.startswith("---\nstatus: proposed\ncreated: "), text)
        self.assertIn("\nclosed: \ntracker: []\n---\n\n# Plan\nDo stuff", text)

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_custom_plans_dir_auto_path_lands_there(self, mock_gh, mock_find):
        """An auto-generated path uses the supplied plans_dir, not docs/plans."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/my-plan",
        }
        mock_gh.side_effect = [{}, {"content": {"sha": "new"}, "commit": {"sha": "abc"}}]
        result = server.project_commit_plan(
            workstream_id="ws-test", content="# Plan", plans_dir="planning")
        self.assertTrue(result["ok"])
        self.assertTrue(result["path"].startswith("planning/PLAN-"), result["path"])

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_root_plans_dir_auto_path_gets_lifecycle_header(self, mock_gh, mock_find):
        """A plans_dir of "." puts the auto-generated plan at the repository
        root, with no "./" prefix, and still applies the lifecycle header."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/my-plan",
        }
        mock_gh.side_effect = [{}, {"content": {"sha": "new"}, "commit": {"sha": "abc"}}]
        result = server.project_commit_plan(
            workstream_id="ws-test", content="# Plan", plans_dir=".")
        self.assertTrue(result["ok"])
        self.assertTrue(result["path"].startswith("PLAN-"), result["path"])
        text = self._committed_text(mock_gh)
        self.assertTrue(text.startswith("---\nstatus: proposed\ncreated: "), text)

    @patch.object(server, "_find_workstream")
    @patch.object(server, "_github_request")
    def test_malformed_header_guidance_names_no_repository_path(self, mock_gh, mock_find):
        """The repair guidance for a refused header describes the fields
        itself rather than pointing at a document a consumer may not have."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        content = "---\nstatus: completed\ncreated: 2026-10-01\nclosed:\ntracker: []\n---\n"
        result = server.project_commit_plan(
            workstream_id="ws-test", content=content,
            path="planning/PLAN-x.md", plans_dir="planning")
        self.assertFalse(result["ok"])
        self.assertIn("requires a closed date", result["error"])
        guidance = " ".join(result["next_steps"])
        self.assertNotIn("docs/plans", guidance)
        self.assertIn("in-progress", guidance)
        self.assertIn("closed is an ISO date", guidance)
        self.assertIn(
            "when status is " + " or ".join(plan_front_matter.CLOSED_STATUSES),
            guidance)
        mock_gh.assert_not_called()


class TestProjectReadPlan(unittest.TestCase):

    @patch.object(server, "github_read_file")
    @patch.object(server, "_find_workstream")
    def test_read_plan(self, mock_find, mock_read_file):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
            "planningDocument": "docs/plans/PLAN.md",
        }
        mock_read_file.return_value = {
            "ok": True,
            "path": "docs/plans/PLAN.md",
            "content": "# My Plan",
            "sha": "abc123",
            "ref": "feature/x",
            "repo": "org/repo",
        }
        result = server.project_read_plan(workstream_id="ws-test")
        self.assertTrue(result["ok"])
        self.assertEqual(result["content"], "# My Plan")
        self.assertEqual(result["path"], "docs/plans/PLAN.md")

    @patch.object(server, "github_read_file")
    @patch.object(server, "_find_workstream")
    def test_delegates_to_github_read_file(self, mock_find, mock_read_file):
        """project_read_plan must resolve the planningDocument and delegate to github_read_file."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
            "planningDocument": "docs/plans/PLAN.md",
        }
        mock_read_file.return_value = {
            "ok": True,
            "path": "docs/plans/PLAN.md",
            "content": "# My Plan",
            "sha": "abc123",
            "repo": "org/repo",
        }
        result = server.project_read_plan(workstream_id="ws-test")
        mock_read_file.assert_called_once_with(
            path="docs/plans/PLAN.md",
            repo_url="https://github.com/org/repo",
            branch="feature/x",
            workstream_id="ws-test",
        )
        self.assertTrue(result["ok"])
        next_steps = result.get("next_steps", [])
        self.assertTrue(
            any("project_commit_plan" in s for s in next_steps),
            "Expected project_commit_plan in next_steps",
        )

    @patch.object(server, "github_read_file")
    @patch.object(server, "_find_workstream")
    def test_delegate_uses_explicit_branch(self, mock_find, mock_read_file):
        """An explicit branch parameter is forwarded to github_read_file."""
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "master",
            "planningDocument": "docs/plans/PLAN.md",
        }
        mock_read_file.return_value = {
            "ok": True,
            "path": "docs/plans/PLAN.md",
            "content": "# Plan",
            "sha": "def456",
            "repo": "org/repo",
        }
        server.project_read_plan(workstream_id="ws-test", branch="feature/x")
        mock_read_file.assert_called_once_with(
            path="docs/plans/PLAN.md",
            repo_url="https://github.com/org/repo",
            branch="feature/x",
            workstream_id="ws-test",
        )

    @patch.object(server, "_find_workstream")
    def test_no_planning_document(self, mock_find):
        _grant_all_scopes()
        mock_find.return_value = {
            "repoUrl": "https://github.com/org/repo",
            "defaultBranch": "feature/x",
        }
        result = server.project_read_plan(workstream_id="ws-test")
        self.assertFalse(result["ok"])
        self.assertIn("planning document", result["error"])

    @patch.object(server, "_find_workstream")
    def test_workstream_not_found(self, mock_find):
        _grant_all_scopes()
        mock_find.return_value = None
        result = server.project_read_plan(workstream_id="ws-bad")
        self.assertFalse(result["ok"])
        self.assertIn("not found", result["error"])

    def test_requires_github_scope(self):
        _grant_scopes("read", "write")
        with self.assertRaises(PermissionError):
            server.project_read_plan(workstream_id="ws-test")
