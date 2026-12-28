"""Unit tests for channel destinations in :class:`MemoryStore`.

A memory has one destination, a branch or a workspace channel. These tests
cover the store side of that: the workspace registry the controller pushes,
writing a channel row, the channel merge scope, keeping channel rows out of
every read that does not ask for them, unioning subscribed channels into a
search with read-time de-duplication, and workspace scope on reads and
deletes.
"""

import os
import sys
import unittest
from tempfile import TemporaryDirectory

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
sys.path.insert(
    0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "common"))

try:
    from store import (
        CHANNEL_NAME_RE, MemoryStore, UnknownWorkspaceError, normalize_channel_name,
    )
    from test_near_duplicate_merge import _KeywordEmbedder
    _IMPORT_ERROR = None
except Exception as exc:  # numpy/faiss not installed in this environment
    _IMPORT_ERROR = exc

_REPO = "git@github.com:almostrealism/common.git"
_BRANCH = "feature/channels"
_W1 = "main"
_W2 = "other"


@unittest.skipIf(_IMPORT_ERROR is not None, f"store deps unavailable: {_IMPORT_ERROR}")
class ChannelNameTests(unittest.TestCase):
    """The channel naming rule."""

    def test_folds_case_and_trims(self):
        self.assertEqual("ci-health", normalize_channel_name("  CI-Health "))

    def test_rejects_malformed_and_reserved_names(self):
        for bad in ("", "a", "-lead", "under_score", "x" * 64, "ws-alpha", "job-1", None):
            with self.subTest(name=bad):
                with self.assertRaises(ValueError):
                    normalize_channel_name(bad)

    def test_refusals_name_the_input_and_the_broken_rule(self):
        """A malformed name cites the pattern; a reserved one cites its prefix."""
        with self.assertRaises(ValueError) as malformed:
            normalize_channel_name("under_score")
        self.assertIn("invalid channel name", str(malformed.exception))
        self.assertIn(repr("under_score"), str(malformed.exception))
        self.assertIn(CHANNEL_NAME_RE.pattern, str(malformed.exception))
        with self.assertRaises(ValueError) as reserved:
            normalize_channel_name("Job-7")
        self.assertIn(repr("Job-7"), str(reserved.exception))
        self.assertIn(repr("job-"), str(reserved.exception))
        self.assertIn("reserved", str(reserved.exception))

    def test_boundary_lengths_are_accepted(self):
        """The shortest and the longest legal names pass unchanged."""
        self.assertEqual("a1", normalize_channel_name("A1"))
        self.assertEqual("x" * 63, normalize_channel_name("x" * 63))


@unittest.skipIf(_IMPORT_ERROR is not None, f"store deps unavailable: {_IMPORT_ERROR}")
class ChannelStoreTests(unittest.TestCase):
    """Channel rows in the store."""

    def setUp(self):
        self._tmp = TemporaryDirectory()
        self.addCleanup(self._tmp.cleanup)
        self.store = MemoryStore(embedder=_KeywordEmbedder(), data_dir=self._tmp.name)
        self.store.set_workspaces([{"id": _W1, "name": "Main"}, {"id": _W2}])

    def _branch(self, content, namespace="bugs", **origin):
        return self.store.store(content=content, namespace=namespace,
                                repo_url=_REPO, branch=_BRANCH, **origin)

    def _channel(self, content, channel="ci-health", workspace=_W1,
                 namespace="bugs", **origin):
        return self.store.store(content=content, namespace=namespace,
                                workspace_id=workspace, channel=channel, **origin)

    def test_workspace_registry_replaces_and_counts(self):
        self.assertEqual(2, self.store.workspace_count())
        self.assertEqual(1, self.store.set_workspaces([{"id": _W1}]))
        self.assertFalse(self.store.is_known_workspace(_W2))
        with self.assertRaises(ValueError):
            self.store.set_workspaces([{"name": "no id"}])

    def test_channel_row_has_channel_destination_and_origin(self):
        entry = self._channel("alpha finding", channel="CI-Health",
                              origin_workstream_id="wsA", origin_job_id="jobA",
                              origin_kind="agent")
        self.assertEqual("ci-health", entry["channel"])
        self.assertEqual(_W1, entry["workspace_id"])
        self.assertIsNone(entry["repo_url"])
        self.assertIsNone(entry["branch"])
        stored = self.store.get_entry(entry["id"])
        self.assertEqual("jobA", stored["origin_job_id"])
        self.assertEqual("agent", stored["origin_kind"])

    def test_branch_row_records_origin(self):
        entry = self._branch("beta note", origin_workstream_id="wsA",
                             origin_job_id="jobA", origin_kind="agent")
        stored = self.store.get_entry(entry["id"])
        self.assertEqual("jobA", stored["origin_job_id"])
        self.assertIsNone(stored["channel"])

    def test_channel_write_requires_known_workspace_and_single_destination(self):
        with self.assertRaises(UnknownWorkspaceError):
            self._channel("alpha", workspace="nowhere")
        with self.assertRaises(ValueError):
            self.store.store(content="alpha", workspace_id=_W1, channel="ci-health",
                             repo_url=_REPO, branch=_BRANCH)
        with self.assertRaises(ValueError):
            self._channel("alpha", origin_kind="bogus")

    def test_channel_merge_is_scoped_by_origin_workstream(self):
        first = self._channel("alpha beta", origin_workstream_id="wsA")
        other_origin = self._channel("alpha beta", origin_workstream_id="wsB")
        self.assertEqual([], other_origin["merged_ids"])
        same_origin = self._channel("alpha beta", origin_workstream_id="wsA")
        self.assertEqual([first["id"]], same_origin["merged_ids"])

    def test_channel_and_branch_rows_never_merge(self):
        branch_row = self._branch("alpha beta")
        channel_row = self._channel("alpha beta")
        self.assertEqual([], channel_row["merged_ids"])
        self.assertIsNotNone(self.store.get_entry(branch_row["id"]))

    def test_syndication_rows_merge_only_with_syndication_rows(self):
        agent_row = self._channel("gamma summary", origin_workstream_id="wsA",
                                  origin_kind="agent")
        summary = self._channel("gamma summary", origin_workstream_id="wsA",
                                origin_kind="syndication")
        self.assertEqual([], summary["merged_ids"])
        repeat = self._channel("gamma summary", origin_workstream_id="wsA",
                               origin_kind="syndication")
        self.assertEqual([summary["id"]], repeat["merged_ids"])
        self.assertIsNotNone(self.store.get_entry(agent_row["id"]))

    def test_unfiltered_reads_exclude_channel_rows_unless_asked(self):
        branch_row = self._branch("alpha one")
        channel_row = self._channel("alpha beta two")

        searched = [e["id"] for e in self.store.search("alpha", namespace="bugs")]
        self.assertEqual([branch_row["id"]], searched)
        listed = [e["id"] for e in self.store.list_entries(namespace="bugs")]
        self.assertEqual([branch_row["id"]], listed)
        self.assertEqual(1, self.store.namespace_stats()[0]["count"])
        self.assertEqual({"bugs": 1}, self.store.branch_namespace_counts())

        with_channels = self.store.search("alpha", namespace="bugs", include_channels=True)
        self.assertEqual({branch_row["id"], channel_row["id"]},
                         {e["id"] for e in with_channels})
        listed_all = self.store.list_entries(namespace="bugs", include_channels=True)
        self.assertEqual(2, len(listed_all))
        channel_stats = self.store.namespace_stats(workspace_id=_W1, channel="ci-health")
        self.assertEqual(1, channel_stats[0]["count"])

    def test_branch_lookup_never_returns_channel_rows(self):
        self._channel("alpha")
        self.assertEqual([], self.store.search_by_branch(_REPO, _BRANCH, namespace=None))

    def test_search_unions_subscribed_channels(self):
        own = self._branch("alpha alpha")
        sub = self._channel("beta beta", channel="ci-health")
        unsubscribed = self._channel("gamma gamma", channel="other-topic")
        results = self.store.search(
            "alpha beta gamma", namespace="bugs", limit=10, repo_url=_REPO,
            branch=_BRANCH, channels=[(_W1, "ci-health")])
        ids = {e["id"] for e in results}
        self.assertEqual({own["id"], sub["id"]}, ids)
        self.assertNotIn(unsubscribed["id"], ids)

    def test_channels_only_search_reads_one_channel(self):
        self._branch("alpha alpha")
        sub = self._channel("alpha beta", channel="ci-health")
        results = self.store.search("alpha", namespace="bugs", limit=10,
                                    channels=[(_W1, "ci-health")], channels_only=True)
        self.assertEqual([sub["id"]], [e["id"] for e in results])

    def test_search_drops_own_origin_channel_rows(self):
        self._channel("delta note", origin_workstream_id="wsB")
        results = self.store.search("delta", namespace="bugs", limit=10,
                                    repo_url=_REPO, branch=_BRANCH,
                                    channels=[(_W1, "ci-health")],
                                    exclude_origin_workstream_id="wsB")
        self.assertEqual([], results)

    def test_branch_and_channel_copy_of_one_note_appears_once_and_own_wins(self):
        own = self._branch("epsilon zeta finding", origin_workstream_id="wsB")
        self._channel("epsilon zeta finding", origin_workstream_id="wsC")
        results = self.store.search("epsilon zeta", namespace="bugs", limit=10,
                                    repo_url=_REPO, branch=_BRANCH,
                                    channels=[(_W1, "ci-health")])
        self.assertEqual([own["id"]], [e["id"] for e in results])

    def test_near_identical_channel_rows_keep_newer(self):
        self._channel("zeta zeta", origin_workstream_id="wsA")
        newer = self._channel("zeta zeta", origin_workstream_id="wsC")
        results = self.store.search("zeta", namespace="bugs", limit=10,
                                    channels=[(_W1, "ci-health")], channels_only=True)
        self.assertEqual([newer["id"]], [e["id"] for e in results])

    def test_tie_goes_to_own_memory(self):
        channel_row = self._channel("alpha beta gamma", origin_workstream_id="wsC")
        own = self._branch("alpha beta gamma")
        self.store.store(content="delta", namespace="bugs", repo_url=_REPO, branch=_BRANCH)
        with_dedupe_off = self.store.search(
            "alpha beta gamma", namespace="bugs", limit=10, repo_url=_REPO,
            branch=_BRANCH, channels=[(_W1, "ci-health")])
        self.assertEqual(own["id"], with_dedupe_off[0]["id"])
        self.assertNotIn(channel_row["id"], [e["id"] for e in with_dedupe_off])

    def test_workspace_scope_hides_other_workspace_channels(self):
        foreign = self._channel("alpha", workspace=_W2)
        scoped = frozenset({_W1})
        self.assertEqual([], self.store.search(
            "alpha", namespace="bugs", channels=[(_W2, "ci-health")],
            channels_only=True, workspace_scope=scoped))
        self.assertEqual([], self.store.list_entries(
            namespace="bugs", include_channels=True, workspace_scope=scoped))
        self.assertEqual([], self.store.namespace_stats(
            workspace_id=_W2, channel="ci-health", workspace_scope=scoped))
        self.assertEqual([], self.store.search_by_channels(
            [(_W2, "ci-health")], workspace_scope=scoped))
        refused = self.store.delete(foreign["id"], namespace="bugs", workspace_scope=scoped)
        self.assertFalse(refused["deleted"])
        self.assertIsNotNone(self.store.get_entry(foreign["id"]))
        allowed = self.store.delete(foreign["id"], namespace="bugs",
                                    workspace_scope=frozenset({_W2}))
        self.assertTrue(allowed["deleted"])

    def test_search_by_channels_newest_first_without_own_origin(self):
        older = self._channel("alpha", namespace="notes", origin_workstream_id="wsA")
        newer = self._channel("beta", namespace="notes", origin_workstream_id="wsA")
        self._channel("gamma", namespace="notes", origin_workstream_id="wsB")
        rows = self.store.search_by_channels(
            [(_W1, "ci-health")], limit=10, exclude_origin_workstream_id="wsB")
        self.assertEqual([newer["id"], older["id"]], [e["id"] for e in rows])

    def test_rename_rewrites_workspace_on_entries(self):
        entry = self._channel("alpha")
        rewritten = self.store.rename_workspace(_W1, "renamed")
        self.assertEqual(1, rewritten)
        self.assertEqual("renamed", self.store.get_entry(entry["id"])["workspace_id"])
        self.assertTrue(self.store.is_known_workspace("renamed"))
        self.assertFalse(self.store.is_known_workspace(_W1))
        with self.assertRaises(UnknownWorkspaceError):
            self.store.rename_workspace(_W1, "again")
        with self.assertRaises(ValueError):
            self.store.rename_workspace("renamed", _W2)

    def test_truncation_flag_when_overfetch_exhausted(self):
        for i in range(60):
            self.store.store(content="alpha " * (i + 1), namespace="bugs",
                             repo_url=_REPO, branch=_BRANCH, merge_near_duplicates=False)
        self._channel("beta", channel="ci-health")
        found = self.store.search_detailed(
            "beta", namespace="bugs", limit=5, channels=[(_W1, "rare-topic")],
            channels_only=True)
        self.assertEqual([], found["results"])
        self.assertTrue(found["truncated"])

    def test_migration_adds_columns_to_legacy_database(self):
        legacy_dir = TemporaryDirectory()
        self.addCleanup(legacy_dir.cleanup)
        import sqlite3
        conn = sqlite3.connect(os.path.join(legacy_dir.name, "memory.db"))
        conn.execute(
            "CREATE TABLE entries (id TEXT PRIMARY KEY, namespace TEXT NOT NULL, "
            "content TEXT NOT NULL, tags TEXT, source TEXT, created_at TEXT NOT NULL, "
            "repo_url TEXT, branch TEXT)")
        conn.execute(
            "INSERT INTO entries VALUES ('old', 'bugs', 'alpha', NULL, NULL, "
            "'2026-01-01T00:00:00Z', ?, ?)", (_REPO, _BRANCH))
        conn.commit()
        conn.close()
        migrated = MemoryStore(embedder=_KeywordEmbedder(), data_dir=legacy_dir.name)
        legacy = migrated.get_entry("old")
        self.assertIsNone(legacy["channel"])
        self.assertIsNone(legacy["origin_kind"])
        self.assertEqual(["old"], [e["id"] for e in migrated.search("alpha", namespace="bugs")])


if __name__ == "__main__":
    unittest.main()
