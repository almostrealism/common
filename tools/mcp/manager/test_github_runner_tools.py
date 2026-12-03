"""Tests for ``github_list_runners``, the read-only runner-list diagnostic tool.

The basic proxying cases (listing runners, passing an explicit org) live with
the other GitHub tools in ``test_github_tools.py``. This file covers the
organization-scope boundary the tool shares with its neighbors: a scoped token
must not be able to read the runners of an org outside its workspace, and must
not fall through to the controller's default org when it passes an empty
``org``. Those paths run only when the request carries a workspace scope, which
the all-scopes fixtures in ``test_github_tools.py`` never set, so without these
cases the ``_require_org_in_scope`` call could be removed with every test still
green.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import (  # noqa: E402
    server, _grant_all_scopes, _grant_scopes, _clear_scopes,
    _set_workspaces, _clear_workspaces, _reset_workspace_cache,
)


class TestGithubListRunnersScope(unittest.TestCase):
    """``github_list_runners`` is gated like the other ``github_*`` tools:
    the ``github`` scope, then the per-org workspace boundary, both enforced
    before the controller is asked for the runner list."""

    def setUp(self):
        _grant_all_scopes()
        _clear_workspaces()
        _reset_workspace_cache()

    def tearDown(self):
        _clear_workspaces()
        _reset_workspace_cache()

    @staticmethod
    def _controller_responder(runner_calls):
        """Return a ``_controller_get`` stand-in that serves the workspace map
        (which ``_require_org_in_scope`` reads) and records every
        ``/api/runners`` request into ``runner_calls`` so a test can assert the
        runner list was never fetched once the scope check refused the caller.
        Workspace ``TAAA`` owns ``almostrealism``; ``TBBB`` owns ``other-org``.
        """
        workstreams = [
            {"workstreamId": "w-1", "slackWorkspaceId": "TAAA",
             "repoUrl": "git@github.com:almostrealism/common.git"},
            {"workstreamId": "w-2", "slackWorkspaceId": "TBBB",
             "repoUrl": "https://github.com/other-org/private.git"},
        ]

        def responder(path, *args, **kwargs):
            if path.startswith("/api/workstreams"):
                return workstreams
            runner_calls.append(path)
            return {"ok": True, "listed": True, "runners": []}

        return responder

    @patch.object(server, "_controller_get")
    def test_requires_github_scope(self, mock_get):
        _grant_scopes("read", "write")
        with self.assertRaises(PermissionError):
            server.github_list_runners(org="almostrealism")
        mock_get.assert_not_called()

    @patch.object(server, "_controller_get")
    def test_scoped_token_cannot_list_another_orgs_runners(self, mock_get):
        runner_calls = []
        mock_get.side_effect = self._controller_responder(runner_calls)
        _set_workspaces("TAAA")
        with self.assertRaises(PermissionError):
            server.github_list_runners(org="other-org")
        self.assertEqual([], runner_calls)

    @patch.object(server, "_controller_get")
    def test_scoped_token_rejected_for_empty_default_org(self, mock_get):
        runner_calls = []
        mock_get.side_effect = self._controller_responder(runner_calls)
        _set_workspaces("TAAA")
        with self.assertRaises(PermissionError):
            server.github_list_runners()
        self.assertEqual([], runner_calls)

    @patch.object(server, "_controller_get")
    def test_scoped_token_lists_its_own_orgs_runners(self, mock_get):
        runner_calls = []
        mock_get.side_effect = self._controller_responder(runner_calls)
        _set_workspaces("TAAA")
        result = server.github_list_runners(org="almostrealism")
        self.assertTrue(result["ok"])
        self.assertEqual(["/api/runners?org=almostrealism"], runner_calls)


if __name__ == "__main__":
    unittest.main()
