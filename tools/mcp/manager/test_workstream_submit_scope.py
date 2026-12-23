"""Scope gates of ``workstream_submit_task`` for workspace-scoped callers.

A scoped caller (a token bound to one workspace, not a coding agent's token)
may address its target by ``target_branch`` instead of ``workstream_id``. The
submission is authorized on the address the controller will resolve: an
existing workstream on that branch must be in the caller's scope, and a branch
no workstream owns must be in a repository (and GitHub org) the caller's
workspace covers. Each allowed case sits beside the nearest refused one:
another workspace's branch of the same repository, another workspace's
repository, an ambiguous branch with no repository.

Kept apart from ``test_workstream_submit.py`` and
``test_workstream_submit_collision.py``, both near the Python file-length cap.
The controller is a fake that filters its workstream listing by ``repoUrl``
the way the real listing does, so the real scope helpers run unpatched.
"""

import os
import sys
import unittest
from unittest.mock import patch
from urllib.parse import parse_qs, urlparse

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402

MINE = "TAAA"
THEIRS = "TBBB"
SHARED_REPO = "git@github.com:org/repo.git"
SOLO_REPO = "git@github.com:solo/tool.git"
FOREIGN_REPO = "git@github.com:other/secret.git"

WORKSTREAMS = [
    {"workstreamId": "ws-mine", "workspaceId": MINE, "repoUrl": SHARED_REPO,
     "defaultBranch": "feature/mine"},
    {"workstreamId": "ws-theirs", "workspaceId": THEIRS, "repoUrl": SHARED_REPO,
     "defaultBranch": "feature/theirs"},
    {"workstreamId": "ws-tool", "workspaceId": MINE, "repoUrl": SOLO_REPO,
     "defaultBranch": "master"},
    {"workstreamId": "ws-secret", "workspaceId": THEIRS, "repoUrl": FOREIGN_REPO,
     "defaultBranch": "master"},
    {"workstreamId": "ws-dup-a", "workspaceId": MINE, "repoUrl": SOLO_REPO,
     "defaultBranch": "feature/dup"},
    {"workstreamId": "ws-dup-b", "workspaceId": THEIRS, "repoUrl": FOREIGN_REPO,
     "defaultBranch": "feature/dup"},
    {"workstreamId": "ws-loose", "workspaceId": MINE, "defaultBranch": "feature/loose"},
    {"workstreamId": "ws-loose-theirs", "workspaceId": THEIRS,
     "defaultBranch": "feature/loose-theirs"},
]


def _same_repo(a: str, b: str) -> bool:
    """Repository identity as the controller's listing filter compares it."""
    return server._extract_owner_repo(a) == server._extract_owner_repo(b)


class FakeController:
    """Answers the controller reads the submit path makes.

    ``/api/workstreams?...`` is the listing, filtered by ``repoUrl`` when one
    is given; ``.../jobs/active`` and ``.../jobs/pending`` answer from
    ``active``. Anything else answers an empty list.
    """

    def __init__(self, workstreams, active=None):
        self.workstreams = workstreams
        self.active = active or {}

    def __call__(self, path, *args, **kwargs):
        parsed = urlparse(path)
        if parsed.path == "/api/workstreams":
            repo = parse_qs(parsed.query).get("repoUrl", [""])[0]
            return [dict(w) for w in self.workstreams
                    if not repo or _same_repo(w.get("repoUrl", ""), repo)]
        if path.endswith("/jobs/active"):
            return self.active.get(path.split("/")[3], [])
        return []


class ScopedSubmitTestBase(unittest.TestCase):
    """A caller scoped to workspace ``TAAA`` with no workstream binding."""

    def setUp(self):
        _grant_all_scopes()
        server._set_workspace_scopes([MINE])
        server._set_token_context(workstream_id=None, job_id=None)
        self._reset_cache()
        self.controller = FakeController(WORKSTREAMS)
        get = patch.object(server, "_controller_get", side_effect=self.controller)
        get.start()
        self.addCleanup(get.stop)
        pr = patch.object(server, "_find_open_pr_by_branch",
                          return_value={"ok": True, "found": False})
        pr.start()
        self.addCleanup(pr.stop)
        post = patch.object(server, "_controller_post",
                            return_value={"ok": True, "jobId": "job-1"})
        self.post = post.start()
        self.addCleanup(post.stop)

    def tearDown(self):
        server._request_workspace_scopes.set(None)
        if hasattr(server._thread_local, "workspace_scopes"):
            del server._thread_local.workspace_scopes
        self._reset_cache()

    @staticmethod
    def _reset_cache():
        server._workspace_map_cache["map"] = None
        server._workspace_map_cache["fetched"] = 0.0

    def submit(self, **kwargs):
        """Submit a plain task with the given address."""
        return server.workstream_submit_task(prompt="Do the work.", **kwargs)


class TestScopedTargetBranchSubmission(ScopedSubmitTestBase):
    """A scoped caller addressing a workstream by its branch."""

    def test_in_scope_workstream_by_branch_is_submitted(self):
        result = self.submit(target_branch="feature/mine", repo_url=SHARED_REPO)
        self.assertTrue(result["ok"], msg=result)
        self.assertEqual("feature/mine", self.post.call_args[0][1]["targetBranch"])

    def test_in_scope_workstream_by_branch_alone_is_submitted(self):
        result = self.submit(target_branch="feature/mine")
        self.assertTrue(result["ok"], msg=result)

    def test_new_branch_in_in_scope_repository_is_submitted(self):
        result = self.submit(target_branch="feature/new", repo_url=SOLO_REPO,
                             create_workstream_if_missing=True)
        self.assertTrue(result["ok"], msg=result)
        self.assertTrue(self.post.call_args[0][1]["createWorkstreamIfMissing"])

    def test_other_workspaces_branch_of_the_same_repository_is_refused(self):
        with self.assertRaisesRegex(PermissionError, THEIRS):
            self.submit(target_branch="feature/theirs", repo_url=SHARED_REPO)
        self.post.assert_not_called()

    def test_other_workspaces_branch_by_name_alone_is_refused(self):
        with self.assertRaisesRegex(PermissionError, THEIRS):
            self.submit(target_branch="feature/theirs")
        self.post.assert_not_called()

    def test_new_branch_in_out_of_scope_repository_is_refused(self):
        with self.assertRaises(PermissionError):
            self.submit(target_branch="feature/new", repo_url=FOREIGN_REPO,
                        create_workstream_if_missing=True)
        self.post.assert_not_called()

    def test_ambiguous_branch_without_repository_is_refused(self):
        with self.assertRaisesRegex(PermissionError, "repo_url"):
            self.submit(target_branch="feature/dup")
        self.post.assert_not_called()

    def test_unregistered_branch_without_repository_is_refused(self):
        with self.assertRaises(PermissionError):
            self.submit(target_branch="feature/nowhere",
                        create_workstream_if_missing=True)
        self.post.assert_not_called()

    def test_no_address_at_all_is_refused(self):
        with self.assertRaises(PermissionError):
            self.submit()
        self.post.assert_not_called()

    def test_out_of_scope_workstream_id_is_still_refused(self):
        with self.assertRaises(PermissionError):
            self.submit(workstream_id="ws-theirs")
        self.post.assert_not_called()

    def test_collision_guard_runs_for_scoped_branch_submission(self):
        self.controller.active = {"ws-mine": [
            {"jobId": "job-busy", "state": "RUNNING", "description": "busy",
             "ageSeconds": 60}]}
        result = self.submit(target_branch="feature/mine", repo_url=SHARED_REPO)
        self.assertFalse(result["ok"])
        self.assertEqual("collision", result["refusal"])
        self.assertIn("job-busy", result["error"])
        self.post.assert_not_called()


class TestRepoLessBranchOwner(ScopedSubmitTestBase):
    """A branch that resolves through the controller's fallback to a
    workstream naming no repository. The controller checks the job out in the
    request's ``repoUrl``, so owning the repo-less workstream authorizes the
    branch but not an arbitrary repository passed beside it."""

    def test_repo_less_owner_with_foreign_repository_is_refused(self):
        with self.assertRaises(PermissionError):
            self.submit(target_branch="feature/loose", repo_url=FOREIGN_REPO)
        self.post.assert_not_called()

    def test_repo_less_owner_with_unparseable_repository_is_refused(self):
        with self.assertRaisesRegex(PermissionError, "repo_url"):
            self.submit(target_branch="feature/loose", repo_url="not-a-repo")
        self.post.assert_not_called()

    def test_repo_less_owner_with_in_scope_repository_is_submitted(self):
        result = self.submit(target_branch="feature/loose", repo_url=SOLO_REPO)
        self.assertTrue(result["ok"], msg=result)
        self.assertEqual(SOLO_REPO, self.post.call_args[0][1]["repoUrl"])

    def test_repo_less_owner_without_repository_is_submitted(self):
        result = self.submit(target_branch="feature/loose")
        self.assertTrue(result["ok"], msg=result)
        self.assertEqual("feature/loose", self.post.call_args[0][1]["targetBranch"])

    def test_other_workspaces_repo_less_owner_is_refused_even_with_own_repository(self):
        with self.assertRaisesRegex(PermissionError, THEIRS):
            self.submit(target_branch="feature/loose-theirs", repo_url=SOLO_REPO)
        self.post.assert_not_called()


FORK_REPO = "git@github.com:org/fork.git"

ARCHIVE_WORKSTREAMS = [
    {"workstreamId": "ws-live", "workspaceId": MINE, "repoUrl": SHARED_REPO,
     "defaultBranch": "feature/live"},
    {"workstreamId": "ws-fork-archived", "workspaceId": THEIRS, "repoUrl": FORK_REPO,
     "defaultBranch": "feature/live", "archived": True},
    {"workstreamId": "ws-tool-live", "workspaceId": MINE, "repoUrl": SOLO_REPO,
     "defaultBranch": "feature/live"},
]


class TestArchivedBranchOfAnotherRepository(ScopedSubmitTestBase):
    """A live ``workstream_id`` must not carry a job onto another repository's
    archived round. The controller applies a request ``repoUrl`` to the job
    factory and checks the job out on ``targetBranch`` (or the workstream's
    default branch when none is given), so the archived-branch guard compares
    repositories as well as branch names. The caller is unscoped (an
    operator) unless a test scopes it; the parent's ``tearDown`` clears the
    workspace scope it set."""

    def setUp(self):
        super().setUp()
        self.tearDown()
        self.controller.workstreams = ARCHIVE_WORKSTREAMS

    def test_live_id_with_other_repositorys_archived_branch_of_same_name_is_refused(self):
        result = self.submit(workstream_id="ws-live", repo_url=FORK_REPO,
                             target_branch="feature/live")
        self.assertFalse(result["ok"])
        self.assertIn("archived", result["error"])
        self.assertIn("ws-fork-archived", result["error"])
        self.post.assert_not_called()

    def test_live_id_with_other_repository_and_no_branch_is_refused(self):
        result = self.submit(workstream_id="ws-live", repo_url=FORK_REPO)
        self.assertFalse(result["ok"])
        self.assertIn("ws-fork-archived", result["error"])
        self.post.assert_not_called()

    def test_scoped_caller_cannot_reach_out_of_scope_archived_round(self):
        server._set_workspace_scopes([MINE])
        result = self.submit(workstream_id="ws-live", repo_url=FORK_REPO,
                             target_branch="feature/live")
        self.assertFalse(result["ok"])
        self.assertIn("ws-fork-archived", result["error"])
        self.post.assert_not_called()

    def test_live_id_with_own_repository_in_another_spelling_is_submitted(self):
        result = self.submit(workstream_id="ws-live",
                             repo_url="https://github.com/org/repo",
                             target_branch="feature/live")
        self.assertTrue(result["ok"], msg=result)

    def test_live_id_with_other_repositorys_live_branch_of_same_name_is_submitted(self):
        result = self.submit(workstream_id="ws-live", repo_url=SOLO_REPO,
                             target_branch="feature/live")
        self.assertTrue(result["ok"], msg=result)

    def test_live_id_on_its_own_branch_is_submitted(self):
        result = self.submit(workstream_id="ws-live", target_branch="feature/live")
        self.assertTrue(result["ok"], msg=result)


if __name__ == "__main__":
    unittest.main()
