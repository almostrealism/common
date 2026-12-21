"""Contract cases for workspace scope on the ar-memory HTTP API.

For each of the seven scoped endpoints (store, search, branch lookup,
namespaces, list, delete and import) a channel row of workspace ``W2`` is
probed by:

* a token scoped to ``W1`` (refused);
* an unscoped (``"*"``) token (granted);
* a delegating token that sends no scope header (refused: empty scope);
* a non-delegating ``W1`` token that forges a ``W2`` scope header (refused);
* a delegating token asserting ``W2`` (granted) and ``W1`` (refused).

The two workspace routes accept only an unscoped caller. The health route
counts branch rows only and reports workspaces by count. The cases are kept
as data (``_ENDPOINT_PROBES``, ``_CALLERS``) so another implementation of the
service can be run against the same table.
"""

import os
import sys
import unittest
from tempfile import TemporaryDirectory

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(
    0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "common"))

try:
    from starlette.testclient import TestClient
    from access import AccessControl, TokenEntry
    from http_api import create_http_app
    from store import MemoryStore
    from test_near_duplicate_merge import _KeywordEmbedder
    _IMPORT_ERROR = None
except Exception as exc:  # starlette/httpx/faiss not installed in this environment
    _IMPORT_ERROR = exc

_W1 = "w1"
_W2 = "w2"
_CHANNEL = "ci-health"
_REPO = "git@github.com:almostrealism/common.git"
_BRANCH = "feature/scope"


def _probe_store(client, headers, entry_id):
    response = client.post("/api/memory/store", headers=headers, json={
        "content": "beta probe", "namespace": "bugs",
        "workspace_id": _W2, "channel": _CHANNEL})
    return response.status_code == 201, response.status_code


def _probe_search(client, headers, entry_id):
    response = client.post("/api/memory/search", headers=headers, json={
        "query": "alpha", "namespace": "bugs", "limit": 5, "channels_only": True,
        "channels": [{"workspace_id": _W2, "channel": _CHANNEL}]})
    ids = [e["id"] for e in response.json().get("results", [])]
    return entry_id in ids, response.status_code


def _probe_branch(client, headers, entry_id):
    response = client.post("/api/memory/branch", headers=headers, json={
        "namespace": "", "channels": [{"workspace_id": _W2, "channel": _CHANNEL}]})
    ids = [e["id"] for e in response.json().get("results", [])]
    return entry_id in ids, response.status_code


def _probe_namespaces(client, headers, entry_id):
    response = client.get("/api/memory/namespaces", headers=headers, params={
        "workspace_id": _W2, "channel": _CHANNEL})
    return response.json().get("count", 0) > 0, response.status_code


def _probe_list(client, headers, entry_id):
    response = client.get("/api/memory/list", headers=headers, params={
        "namespace": "bugs", "include_channels": "true"})
    ids = [e["id"] for e in response.json().get("entries", [])]
    return entry_id in ids, response.status_code


def _probe_delete(client, headers, entry_id):
    response = client.delete(f"/api/memory/{entry_id}", headers=headers,
                             params={"namespace": "bugs"})
    return response.status_code == 200, response.status_code


def _probe_import(client, headers, entry_id):
    response = client.post("/api/memory/import", headers=headers, json={
        "dedup_strategy": "none",
        "entries": [{"content": "gamma import", "namespace": "bugs",
                     "workspace_id": _W2, "channel": _CHANNEL}]})
    granted = response.status_code == 200 and response.json().get("imported") == 1
    return granted, response.status_code


# endpoint name -> (probe, status codes a refusal may carry)
_ENDPOINT_PROBES = {
    "store": (_probe_store, {403}),
    "search": (_probe_search, {200}),
    "branch": (_probe_branch, {200}),
    "namespaces": (_probe_namespaces, {200}),
    "list": (_probe_list, {200}),
    "delete": (_probe_delete, {404}),
    "import": (_probe_import, {403}),
}

# caller name -> (headers, whether access to a W2 channel is granted)
_CALLERS = {
    "w1-scoped": ({"Authorization": "Bearer w1-token"}, False),
    "unscoped": ({"Authorization": "Bearer controller-token"}, True),
    "delegating-no-header": ({"Authorization": "Bearer manager-token"}, False),
    "forged-header": ({"Authorization": "Bearer w1-token",
                       "X-AR-Workspace-Scopes": _W2}, False),
    "delegating-w2": ({"Authorization": "Bearer manager-token",
                       "X-AR-Workspace-Scopes": _W2}, True),
    "delegating-w1": ({"Authorization": "Bearer manager-token",
                       "X-AR-Workspace-Scopes": _W1}, False),
}


@unittest.skipIf(_IMPORT_ERROR is not None, f"http deps unavailable: {_IMPORT_ERROR}")
class ChannelScopeContractTests(unittest.TestCase):
    """Workspace scope on every scoped endpoint and the workspace routes."""

    def setUp(self):
        self._tmp = TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.store = MemoryStore(embedder=_KeywordEmbedder(), data_dir=self._tmp.name)
        self.store.set_workspaces([{"id": _W1}, {"id": _W2}])
        access = AccessControl([
            TokenEntry("controller-token", "controller", None, False),
            TokenEntry("manager-token", "ar-manager", None, True),
            TokenEntry("w1-token", "w1-census", frozenset({_W1}), False),
        ])
        self.client = TestClient(create_http_app(self.store, access=access))

    def _seed_w2_channel_row(self):
        return self.store.store(content="alpha seed", namespace="bugs",
                                workspace_id=_W2, channel=_CHANNEL,
                                merge_near_duplicates=False)["id"]

    def test_every_scoped_endpoint_against_every_caller(self):
        for endpoint, (probe, refusal_codes) in _ENDPOINT_PROBES.items():
            for caller, (headers, expected) in _CALLERS.items():
                with self.subTest(endpoint=endpoint, caller=caller):
                    entry_id = self._seed_w2_channel_row()
                    granted, status = probe(self.client, headers, entry_id)
                    self.assertEqual(expected, granted, f"status {status}")
                    if not expected:
                        self.assertIn(status, refusal_codes)

    def test_missing_or_wrong_token_is_unauthorized(self):
        for headers in ({}, {"Authorization": "Bearer nope"}):
            with self.subTest(headers=headers):
                response = self.client.post("/api/memory/search", headers=headers,
                                            json={"query": "alpha"})
                self.assertEqual(401, response.status_code)

    def test_branch_rows_unaffected_by_scope(self):
        entry = self.store.store(content="delta", namespace="bugs",
                                 repo_url=_REPO, branch=_BRANCH)
        response = self.client.post(
            "/api/memory/branch", headers={"Authorization": "Bearer manager-token"},
            json={"repo_url": _REPO, "branch": _BRANCH, "namespace": ""})
        self.assertEqual([entry["id"]], [e["id"] for e in response.json()["results"]])

    def test_store_rejects_two_destinations_and_none(self):
        headers = {"Authorization": "Bearer controller-token"}
        both = self.client.post("/api/memory/store", headers=headers, json={
            "content": "x", "repo_url": _REPO, "branch": _BRANCH,
            "workspace_id": _W1, "channel": _CHANNEL})
        self.assertEqual(400, both.status_code)
        neither = self.client.post("/api/memory/store", headers=headers,
                                   json={"content": "x"})
        self.assertEqual(400, neither.status_code)
        unknown = self.client.post("/api/memory/store", headers=headers, json={
            "content": "x", "workspace_id": "nowhere", "channel": _CHANNEL})
        self.assertEqual(400, unknown.status_code)

    def test_store_records_origin(self):
        response = self.client.post(
            "/api/memory/store", headers={"Authorization": "Bearer controller-token"},
            json={"content": "zeta", "repo_url": _REPO, "branch": _BRANCH,
                  "origin_workstream_id": "wsA", "origin_job_id": "jobA",
                  "origin_kind": "message"})
        self.assertEqual(201, response.status_code)
        self.assertEqual("jobA", self.store.get_entry(response.json()["id"])["origin_job_id"])

    def test_workspace_routes_accept_only_unscoped_callers(self):
        body = [{"id": _W1}, {"id": _W2}, {"id": "w3"}]
        for caller, (headers, _) in _CALLERS.items():
            with self.subTest(caller=caller):
                put = self.client.put("/api/workspaces", headers=headers, json=body)
                rename = self.client.post("/api/workspaces/w3/rename", headers=headers,
                                          json={"newId": "w3-renamed"})
                if caller == "unscoped":
                    self.assertEqual(200, put.status_code)
                    self.assertEqual(3, put.json()["workspace_count"])
                    self.assertEqual(200, rename.status_code)
                    self.store.set_workspaces([{"id": _W1}, {"id": _W2}])
                else:
                    self.assertEqual(403, put.status_code)
                    self.assertEqual(403, rename.status_code)

    def test_rename_of_unknown_workspace_is_404(self):
        response = self.client.post(
            "/api/workspaces/missing/rename",
            headers={"Authorization": "Bearer controller-token"}, json={"newId": "x"})
        self.assertEqual(404, response.status_code)

    def test_health_counts_branch_rows_only_and_workspaces_by_count(self):
        self.store.store(content="alpha", namespace="bugs", repo_url=_REPO, branch=_BRANCH)
        self._seed_w2_channel_row()
        body = self.client.get("/api/health").json()
        self.assertEqual({"bugs": 1}, body["namespace_counts"])
        self.assertEqual(1, body["total_entries"])
        self.assertEqual(2, body["workspace_count"])
        self.assertNotIn(_W2, str(body))


@unittest.skipIf(_IMPORT_ERROR is not None, f"http deps unavailable: {_IMPORT_ERROR}")
class AccessControlTests(unittest.TestCase):
    """Token loading and scope arithmetic."""

    def test_token_file_is_loaded(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        path = os.path.join(tmp.name, "tokens.json")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write('{"tokens": [{"value": "v", "label": "l", '
                         '"workspaceScopes": ["a", "b"], "delegating": true}]}')
        access = AccessControl.from_environment(token_file=path, legacy_token="")
        accepted, entry = access.authenticate("Bearer v")
        self.assertTrue(accepted)
        self.assertEqual(frozenset({"a", "b"}), entry.workspace_scope)
        self.assertTrue(entry.delegating)
        self.assertEqual(frozenset({"a"}), AccessControl.effective_scope(entry, "a,c"))
        self.assertEqual(frozenset(), AccessControl.effective_scope(entry, None))
        self.assertEqual(frozenset(), AccessControl.effective_scope(entry, ""))

    def test_unreadable_token_file_is_an_error(self):
        with self.assertRaises(ValueError):
            AccessControl.from_environment(token_file="/nonexistent/tokens.json")

    def test_legacy_token_is_delegating_and_unscoped(self):
        access = AccessControl.from_environment(token_file="", legacy_token="shared")
        accepted, entry = access.authenticate("Bearer shared")
        self.assertTrue(accepted)
        self.assertIsNone(AccessControl.effective_scope(entry, "*"))
        self.assertEqual(frozenset(), AccessControl.effective_scope(entry, None))

    def test_auth_off_header_only_narrows(self):
        access = AccessControl([])
        accepted, entry = access.authenticate("")
        self.assertTrue(accepted)
        self.assertIsNone(AccessControl.effective_scope(entry, None))
        self.assertEqual(frozenset({"a"}), AccessControl.effective_scope(entry, "a"))


if __name__ == "__main__":
    unittest.main()
