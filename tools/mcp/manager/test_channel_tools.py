"""Tests for the FlowTree memory-channel surface of ar-manager.

Covers the channel naming and list parsing helpers, the channel parameters
of the configuration, memory, messaging and context tools, the channel rule
of consult tiering, and ``job_syndicate``. Every controller and ar-memory
call is mocked; what is asserted is what each tool sends and refuses.
"""

import unittest
from datetime import datetime, timedelta, timezone
from unittest.mock import MagicMock, patch

from manager_test_support import (  # noqa: F401
    server, Synthesis, _grant_all_scopes, _grant_scopes, _clear_workspaces,
)
import channel_tools  # noqa: E402
import github_api  # noqa: E402
import syndication_tools  # noqa: E402
from consult_evidence import TIER_CURRENT, TIER_HISTORICAL, TIER_STALE  # noqa: E402
from consult_tiers import BranchState, Caller, tier  # noqa: E402

WORKSPACE = "T-WS"
WRITER = {
    "workstreamId": "w1", "workspaceId": WORKSPACE,
    "repoUrl": "git@github.com:org/repo.git", "defaultBranch": "feature/a",
    "subscribedChannels": ["design+slack"], "syndicationChannels": ["digest", "ops"],
}
OTHER = {
    "workstreamId": "w2", "workspaceId": WORKSPACE,
    "repoUrl": "git@github.com:org/elsewhere.git", "defaultBranch": "feature/b",
}


def _find(workstream_id):
    """The two workstreams the tests know about."""
    return {"w1": WRITER, "w2": OTHER}.get(workstream_id)


class _ChannelTestBase(unittest.TestCase):
    """An unscoped person's request, restored after every test."""

    def setUp(self):
        _grant_all_scopes()
        _clear_workspaces()
        server._set_token_context(None, None)
        self.addCleanup(server._set_token_context, None, None)
        self.addCleanup(_clear_workspaces)


class TestChannelNames(unittest.TestCase):
    """The naming rule and the list parameter format."""

    def test_names_are_trimmed_and_case_folded(self):
        self.assertEqual("design-notes", channel_tools.normalize_channel_name("  Design-Notes "))

    def test_malformed_and_reserved_names_are_refused(self):
        for name in ("", "a", "-lead", "has space", "x" * 64, "ws-mine", "job-1234"):
            with self.subTest(name=name), self.assertRaises(ValueError):
                channel_tools.normalize_channel_name(name)

    def test_refusals_name_the_input_and_the_broken_rule(self):
        """A malformed name cites the pattern; a reserved one cites its prefix."""
        with self.assertRaises(ValueError) as malformed:
            channel_tools.normalize_channel_name("Has Space")
        self.assertIn("invalid channel name", str(malformed.exception))
        self.assertIn(repr("Has Space"), str(malformed.exception))
        self.assertIn(channel_tools.CHANNEL_NAME_RE.pattern, str(malformed.exception))
        with self.assertRaises(ValueError) as reserved:
            channel_tools.normalize_channel_name("WS-Mine")
        self.assertIn(repr("WS-Mine"), str(reserved.exception))
        self.assertIn(repr("ws-"), str(reserved.exception))
        self.assertIn("reserved", str(reserved.exception))

    def test_none_is_refused_and_two_character_names_accepted(self):
        """The rule's boundaries: no name at all, and the shortest legal name."""
        with self.assertRaises(ValueError):
            channel_tools.normalize_channel_name(None)
        self.assertEqual("a1", channel_tools.normalize_channel_name("A1"))
        self.assertEqual("x" * 63, channel_tools.normalize_channel_name("x" * 63))

    def test_list_formats_and_presence(self):
        self.assertIsNone(channel_tools.parse_channel_list(""))
        self.assertEqual([], channel_tools.parse_channel_list("[]"))
        self.assertEqual(["a1", "b2"], channel_tools.parse_channel_list("A1, b2 ,a1"))
        self.assertEqual(["a1", "b2"], channel_tools.parse_channel_list('["a1", "B2"]'))

    def test_slack_suffix_only_on_subscriptions(self):
        self.assertEqual(["design+slack"],
                         channel_tools.parse_channel_list("Design+Slack", allow_slack_suffix=True))
        with self.assertRaises(ValueError):
            channel_tools.parse_channel_list("design+slack")

    def test_subscription_cap(self):
        names = ",".join(f"c{i:02d}" for i in range(channel_tools.MAX_SUBSCRIPTIONS + 1))
        with self.assertRaises(ValueError):
            channel_tools.parse_channel_list(names)

    def test_interleave_caps_channel_rows_at_half(self):
        own = [{"id": f"o{i}", "created_at": f"2026-01-0{i}"} for i in range(1, 5)]
        channel_rows = [{"id": f"c{i}", "created_at": f"2026-02-0{5 - i}", "channel": "d"}
                        for i in range(1, 5)]
        merged = channel_tools.interleave_by_recency(own, channel_rows, 4)
        self.assertEqual(6, len(merged))
        self.assertEqual(2, sum(1 for m in merged if m.get("channel")))
        self.assertEqual("c1", merged[0]["id"])

    def test_subscription_target_ignores_token_for_another_branch(self):
        with patch.object(server, "_get_token_workstream_id", return_value="w1"):
            self.assertEqual("w1", channel_tools.subscription_target(""))
            self.assertEqual("w2", channel_tools.subscription_target("w2"))
            self.assertEqual("", channel_tools.subscription_target("", repo_url="r", branch="b"))


class TestConfigurationParameters(_ChannelTestBase):
    """Channel lists on workstreams and the syndication switches on workspaces."""

    @patch.object(server, "_controller_post", return_value={"ok": True})
    @patch.object(server, "_find_workstream", side_effect=_find)
    def test_update_config_forwards_normalized_lists(self, _find_mock, post):
        result = server.workstream_update_config(
            workstream_id="w1", subscribed_channels="Design+slack, ops",
            syndication_channels="[]")
        self.assertTrue(result["ok"])
        payload = post.call_args[0][1]
        self.assertEqual(["design+slack", "ops"], payload["subscribedChannels"])
        self.assertEqual([], payload["syndicationChannels"])

    @patch.object(server, "_controller_post", return_value={"ok": True})
    @patch.object(server, "_find_workstream", side_effect=_find)
    def test_update_config_refuses_a_bad_name_before_the_controller(self, _find_mock, post):
        result = server.workstream_update_config(
            workstream_id="w1", subscribed_channels="ws-reserved")
        self.assertFalse(result["ok"])
        post.assert_not_called()

    @patch.object(server, "_controller_post", return_value={"ok": True})
    def test_workspace_syndication_switches(self, post):
        server.workspace_update_config(workspace_id=WORKSPACE, syndication_daily_limit=50,
                                       syndication_enabled="false")
        payload = post.call_args[0][1]
        self.assertEqual(50, payload["syndicationDailyLimit"])
        self.assertIs(False, payload["syndicationEnabled"])
        self.assertFalse(server.workspace_update_config(
            workspace_id=WORKSPACE, syndication_enabled="maybe")["ok"])


class TestMemoryStoreChannel(_ChannelTestBase):
    """``memory_store`` with a channel destination."""

    def setUp(self):
        super().setUp()
        self.client = MagicMock()
        self.client.store.return_value = {"id": "m1"}
        for target, value in (("_get_memory_client", self.client),
                              ("_find_workstream", None)):
            patcher = patch.object(server, target, return_value=value)
            patcher.start()
            self.addCleanup(patcher.stop)
        server._find_workstream.side_effect = _find
        self.post = patch.object(server, "_controller_post",
                                 return_value={"ok": True, "created": True}).start()
        self.addCleanup(patch.stopall)

    def test_channel_write_records_workspace_and_origin(self):
        result = server.memory_store(content="Decided X", channel="Design",
                                     workstream_id="w1", reformulate=False)
        self.assertTrue(result["ok"])
        self.assertTrue(result["channel_created"])
        self.assertEqual("/api/channels/T-WS/design/use", self.post.call_args[0][0])
        kwargs = self.client.store.call_args.kwargs
        self.assertEqual(WORKSPACE, kwargs["workspace_id"])
        self.assertEqual("design", kwargs["channel"])
        self.assertEqual("w1", kwargs["origin_workstream_id"])
        self.assertEqual("agent", kwargs["origin_kind"])
        self.assertNotIn("repo_url", kwargs)

    def test_archived_channel_refuses_the_write(self):
        self.post.return_value = {"ok": True, "archived": True}
        result = server.memory_store(content="x", channel="design", workstream_id="w1",
                                     reformulate=False)
        self.assertFalse(result["ok"])
        self.client.store.assert_not_called()

    def test_channel_and_branch_together_are_refused(self):
        result = server.memory_store(content="x", channel="design", repo_url="r",
                                     branch="b", reformulate=False)
        self.assertFalse(result["ok"])
        self.client.store.assert_not_called()

    def test_registry_refusal_refuses_the_write(self):
        self.post.return_value = {"ok": False, "error": "channel cap reached"}
        result = server.memory_store(content="x", channel="design", workstream_id="w1",
                                     reformulate=False)
        self.assertFalse(result["ok"])
        self.assertEqual("Channel registry refused the write: channel cap reached",
                         result["error"])
        self.client.store.assert_not_called()

    def test_bad_channel_name_is_refused_before_the_registry(self):
        result = server.memory_store(content="x", channel="ws-reserved", workstream_id="w1",
                                     reformulate=False)
        self.assertFalse(result["ok"])
        self.post.assert_not_called()
        self.client.store.assert_not_called()


class TestRequireWritableChannel(_ChannelTestBase):
    """The registry gate every channel write passes through."""

    def _require(self, answer):
        with patch.object(server, "_controller_post", return_value=answer) as post:
            result = channel_tools.require_writable_channel(
                "message", "messages", WORKSPACE, "design", "w1")
        self.assertEqual("/api/channels/T-WS/design/use", post.call_args[0][0])
        self.assertEqual("w1", post.call_args[0][1]["createdByWorkstream"])
        return result

    def test_new_channel_is_allowed_and_reports_creation(self):
        registry, err = self._require({"ok": True, "created": True})
        self.assertIsNone(err)
        self.assertTrue(registry["created"])

    def test_existing_live_channel_is_allowed(self):
        registry, err = self._require({"ok": True, "created": False, "archived": False})
        self.assertIsNone(err)
        self.assertFalse(registry["created"])

    def test_archived_channel_is_refused_with_the_content_noun(self):
        registry, err = self._require({"ok": True, "archived": True})
        self.assertIsNone(registry)
        self.assertEqual({"ok": False, "error": "Channel 'design' is archived: it stays "
                                                "readable but refuses new messages."}, err)

    def test_registry_refusal_names_the_write_and_its_detail(self):
        registry, err = self._require({"ok": False, "error": "channel cap reached"})
        self.assertIsNone(registry)
        self.assertEqual("Channel registry refused the message: channel cap reached",
                         err["error"])

    def test_refusal_without_detail_still_refuses(self):
        registry, err = self._require({"ok": False})
        self.assertIsNone(registry)
        self.assertFalse(err["ok"])
        self.assertTrue(err["error"].startswith("Channel registry refused the message"))

    def test_non_dict_answer_is_refused(self):
        registry, err = self._require("controller unreachable")
        self.assertIsNone(registry)
        self.assertFalse(err["ok"])
        self.assertIn("controller unreachable", err["error"])


class TestRecallAndContextSubscriptions(_ChannelTestBase):
    """Subscribed channels join ``memory_recall`` and ``workstream_context``."""

    def setUp(self):
        super().setUp()
        self.client = MagicMock()
        patch.object(server, "_get_memory_client", return_value=self.client).start()
        patch.object(server, "_find_workstream", side_effect=_find).start()
        patch.object(server, "_resolve_scope_context",
                     return_value=(WRITER["repoUrl"], "", None)).start()
        self.addCleanup(patch.stopall)

    def test_recall_unions_subscriptions_and_excludes_own_writes(self):
        self.client.search_detailed.return_value = {
            "results": [{"id": "c1", "content": "from a peer", "channel": "design",
                         "origin_workstream_id": "w2", "namespace": "default"}],
            "recall_truncated": True,
        }
        with self.assertLogs(server.audit_log, level="INFO") as logs:
            result = server.memory_recall(query="q", workstream_id="w1")
        self.assertTrue(any("tool=memory_recall" in line and "ids=c1:design" in line
                            for line in logs.output), logs.output)
        kwargs = self.client.search_detailed.call_args.kwargs
        self.assertEqual([(WORKSPACE, "design")], kwargs["channels"])
        self.assertEqual("w1", kwargs["exclude_origin_workstream_id"])
        memory = result["memories"][0]
        self.assertEqual("design", memory["channel"])
        self.assertEqual(OTHER["repoUrl"], memory["origin_repo_url"])
        self.assertTrue(result["recall_truncated"])

    def test_recall_without_subscriptions_searches_only_the_branch(self):
        self.client.search.return_value = []
        server.memory_recall(query="q", workstream_id="w1", include_subscriptions=False)
        self.client.search_detailed.assert_not_called()
        self.assertNotIn("channels", self.client.search.call_args.kwargs)

    def test_recall_of_one_channel_searches_only_it(self):
        self.client.search.return_value = []
        server.memory_recall(query="q", workstream_id="w1", channel="Design")
        kwargs = self.client.search.call_args.kwargs
        self.assertEqual([(WORKSPACE, "design")], kwargs["channels"])
        self.assertTrue(kwargs["channels_only"])

    @patch.object(server, "_resolve_branch_context",
                  return_value=(WRITER["repoUrl"], "feature/a", None))
    def test_context_interleaves_subscribed_rows(self, _ctx):
        self.client.search_by_branch.return_value = [
            {"id": "o1", "content": "own", "created_at": "2026-12-01T00:00:00Z"}]
        self.client.search_by_channels.return_value = [
            {"id": "c1", "content": "peer", "channel": "design", "origin_workstream_id": "w2",
             "created_at": "2026-12-02T00:00:00Z"}]
        result = server.workstream_context(workstream_id="w1", include_commits=False,
                                           job_limit=0, limit=4)
        self.assertEqual(["c1", "o1"], [m["id"] for m in result["memories"]])
        self.assertIsNone(result["memories"][1]["channel"])
        args = self.client.search_by_channels.call_args
        self.assertEqual([(WORKSPACE, "design")], args[0][0])
        self.assertEqual("w1", args.kwargs["exclude_origin_workstream_id"])
        self.assertEqual(2, args.kwargs["limit"])


class TestChannelMessaging(_ChannelTestBase):
    """``send_message`` and ``mailbox_peek`` on a channel."""

    def setUp(self):
        super().setUp()
        patch.object(server, "_find_workstream", side_effect=_find).start()
        self.addCleanup(patch.stopall)

    @patch.object(server, "_controller_post",
                  side_effect=[{"ok": True, "created": False, "archived": False},
                               {"ok": True, "seq": 7, "fanout": 3}])
    def test_send_posts_to_the_channel_with_origin(self, post):
        result = server.send_message(text="hello", workstream_id="w1", job_id="j1",
                                     channel="Design")
        self.assertEqual(2, post.call_count)
        self.assertEqual("/api/channels/T-WS/design/messages", post.call_args[0][0])
        body = post.call_args[0][1]
        self.assertEqual("w1", body["workstreamId"])
        self.assertEqual("j1", body["jobId"])
        self.assertEqual("job:j1", body["sender"])
        self.assertEqual(3, result["fanout"])
        self.assertIs(False, result["channel_created"])

    @patch.object(server, "_controller_post",
                  side_effect=[{"ok": True, "created": True, "archived": False},
                               {"ok": True, "seq": 1, "fanout": 0}])
    def test_first_send_to_an_unknown_channel_creates_it(self, post):
        result = server.send_message(text="hello", workstream_id="w1", job_id="j1",
                                     channel="New-Topic")
        self.assertTrue(result["ok"])
        self.assertIs(True, result["channel_created"])
        use_path, use_body = post.call_args_list[0][0]
        self.assertEqual("/api/channels/T-WS/new-topic/use", use_path)
        self.assertEqual("w1", use_body["createdByWorkstream"])
        self.assertEqual("/api/channels/T-WS/new-topic/messages", post.call_args_list[1][0][0])

    @patch.object(server, "_controller_post",
                  return_value={"ok": True, "created": False, "archived": True})
    def test_archived_channel_refuses_the_send_before_posting(self, post):
        result = server.send_message(text="hello", workstream_id="w1", job_id="j1",
                                     channel="design")
        self.assertFalse(result["ok"])
        self.assertIn("archived", result["error"])
        self.assertEqual(1, post.call_count)
        self.assertTrue(post.call_args[0][0].endswith("/design/use"))

    @patch.object(server, "_controller_post",
                  return_value={"ok": False, "error": "Workspace 'T-WS' already has 200 live channels"})
    def test_registry_refusal_is_reported_and_nothing_is_sent(self, post):
        result = server.send_message(text="hello", workstream_id="w1", job_id="j1",
                                     channel="design")
        self.assertFalse(result["ok"])
        self.assertIn("200 live channels", result["error"])
        self.assertEqual(1, post.call_count)

    @patch.object(server, "_controller_post",
                  side_effect=[{"ok": True, "created": False, "archived": False},
                               {"ok": False, "error": "rate", "retryAfterSeconds": 12}])
    def test_rate_limited_send_reports_retry_after(self, _post):
        result = server.send_message(text="hello", workstream_id="w1", job_id="j1",
                                     channel="design")
        self.assertFalse(result["ok"])
        self.assertEqual(12, result["retry_after_seconds"])

    @patch.object(server, "_controller_post")
    def test_bad_channel_name_is_refused_before_the_controller(self, post):
        result = server.send_message(text="hi", workstream_id="w1", job_id="j1",
                                     channel="job-x")
        self.assertFalse(result["ok"])
        post.assert_not_called()

    @patch.object(server, "_controller_get",
                  return_value={"ok": True, "messages": [], "head": 0})
    def test_peek_reads_the_channel_mailbox(self, get):
        server.mailbox_peek(workstream_id="w1", channel="design")
        self.assertTrue(get.call_args[0][0].startswith("/api/channels/T-WS/design/mailbox?"))


class TestChannelTiering(unittest.TestCase):
    """The channel rule of consult tiering."""

    NOW = datetime(2026, 12, 20, tzinfo=timezone.utc)

    def _tier(self, days_old, absent=(), foreign=False):
        note = {"channel": "design",
                "created_at": (self.NOW - timedelta(days=days_old)).isoformat()}
        return tier(note, BranchState(), Caller(branch="feature/a"),
                    self.NOW.isoformat(), list(absent), now=self.NOW,
                    foreign_repo=foreign)[0]

    def test_recent_channel_note_is_current_and_old_is_historical(self):
        self.assertEqual(TIER_CURRENT, self._tier(3))
        self.assertEqual(TIER_HISTORICAL, self._tier(90))

    def test_snapshot_checks_apply_only_to_the_same_repository(self):
        self.assertEqual(TIER_STALE, self._tier(3, absent=["GoneType"]))
        self.assertEqual(TIER_CURRENT, self._tier(3, absent=["GoneType"], foreign=True))


class TestJobSyndicate(_ChannelTestBase):
    """``job_syndicate``: checks, idempotency, verification and storage."""

    JOB = {"jobId": "j1", "workstreamId": "w1", "status": "SUCCESS",
           "description": "Fix the widget parser", "commitHash": "abc",
           "stagedFiles": ["src/WidgetParser.java"],
           "pullRequestUrl": "https://github.com/org/repo/pull/5"}

    def setUp(self):
        super().setUp()
        _grant_scopes("syndicate")
        self.client = MagicMock()
        self.client.search_by_origin_job.return_value = []
        self.client.store.return_value = {"id": "s1"}
        self.llm = MagicMock()
        self.llm.synthesize.return_value = Synthesis(
            "The job changed src/WidgetParser.java [I4]. It also deleted "
            "GadgetRegistryService.java [I1].", "fake")
        self.job = dict(self.JOB)
        patch.object(server, "_get_memory_client", return_value=self.client).start()
        patch.object(server, "_get_llm", return_value=self.llm).start()
        patch.object(server, "_find_workstream", side_effect=_find).start()
        patch.object(server, "_workspace_for_workstream", return_value=WORKSPACE).start()
        patch.object(server, "_controller_get", side_effect=self._get).start()
        self.github = patch.object(github_api, "_github_request", side_effect=self._github).start()
        self.addCleanup(patch.stopall)

    @staticmethod
    def _github(method, path, *args, **kwargs):
        if "/commits/" in path:
            return {"stats": {"additions": 12, "deletions": 3}, "files": [{}, {}],
                    "commit": {"message": "Reject null input in WidgetParser"}}
        if path.endswith("/pulls/5"):
            return {"title": "Widget parser fix", "state": "closed",
                    "merged_at": "2026-12-19T00:00:00Z"}
        return {"ok": False}

    def _get(self, path, **_kwargs):
        if path.startswith("/api/jobs/"):
            return self.job
        return {"ok": True, "messages": []}

    def test_stores_only_supported_sentences_in_each_channel(self):
        result = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertEqual("stored", result["outcome"])
        self.assertEqual({"digest", "ops"}, set(result["channels"]))
        kwargs = self.client.store.call_args.kwargs
        self.assertEqual("syndication", kwargs["namespace"])
        self.assertEqual("syndication", kwargs["origin_kind"])
        self.assertEqual(WORKSPACE, kwargs["workspace_id"])
        self.assertIn("prompt:1", kwargs["tags"])
        self.assertIn("WidgetParser.java", kwargs["content"])
        self.assertNotIn("GadgetRegistryService", kwargs["content"])
        self.assertIn("syndicated from branch feature/a", kwargs["content"])
        prompt = self.llm.synthesize.call_args[0][0]
        self.assertIn("2 files, +12 -3", prompt)
        self.assertIn("Widget parser fix; state: merged", prompt)
        self.assertNotIn("patch", " ".join(c[0][1] for c in self.github.call_args_list))

    def test_channels_already_holding_the_summary_are_skipped(self):
        self.client.search_by_origin_job.return_value = [
            {"channel": "digest", "tags": ["syndicated", "prompt:1"]}]
        result = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertEqual({"ops"}, set(result["channels"]))

    def test_a_failed_channel_store_fails_the_call_so_the_retry_fills_it(self):
        self.client.store.side_effect = [{"id": "s1"}, ConnectionError("down")]
        result = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertFalse(result["ok"])
        self.assertEqual("failed", result["outcome"])
        self.assertTrue(result["channels"]["digest"]["ok"])
        self.assertFalse(result["channels"]["ops"]["ok"])

        self.client.store.reset_mock(side_effect=True)
        self.client.store.return_value = {"id": "s2"}
        self.client.search_by_origin_job.side_effect = lambda job_id, **kw: (
            [{"channel": "digest", "tags": ["syndicated", "prompt:1"]}]
            if kw.get("origin_kind") == "syndication" else [])
        retry = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertEqual("stored", retry["outcome"])
        self.assertEqual({"ops"}, set(retry["channels"]))
        self.assertEqual("ops", self.client.store.call_args.kwargs["channel"])

    def test_nothing_to_report_stores_nothing(self):
        self.llm.synthesize.return_value = Synthesis("NOTHING-TO-REPORT", "fake")
        result = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertEqual("nothing", result["outcome"])
        self.client.store.assert_not_called()

    def test_degraded_backend_fails_without_storing(self):
        self.llm.synthesize.return_value = Synthesis(None, "fake", reason="down")
        result = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertTrue(result["degraded"])
        self.client.store.assert_not_called()

    def test_job_must_be_terminal_and_on_the_named_workstream(self):
        self.job["status"] = "STARTED"
        self.assertEqual("failed", server.job_syndicate(workstream_id="w1", job_id="j1")["outcome"])
        self.job.update(status="SUCCESS", workstreamId="w2")
        self.assertEqual("failed", server.job_syndicate(workstream_id="w1", job_id="j1")["outcome"])
        self.client.store.assert_not_called()

    def test_requires_the_syndicate_scope_and_a_person(self):
        _grant_scopes("read", "write", "memory-write")
        with self.assertRaises(PermissionError):
            server.job_syndicate(workstream_id="w1", job_id="j1")
        _grant_scopes("syndicate")
        server._set_token_context("w1", "j1")
        with self.assertRaises(PermissionError):
            server.job_syndicate(workstream_id="w1", job_id="j1")
        self.client.store.assert_not_called()

    def test_reports_the_synthesis_cost_on_every_outcome_after_a_synthesis(self):
        self.llm.synthesize.return_value = Synthesis(
            "The job changed src/WidgetParser.java [I4].", "fake", cost_usd=0.0042)
        self.assertEqual(0.0042, server.job_syndicate(workstream_id="w1", job_id="j1")["cost_usd"])
        self.llm.synthesize.return_value = Synthesis("NOTHING-TO-REPORT", "fake", cost_usd=0.001)
        nothing = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertEqual(("nothing", 0.001), (nothing["outcome"], nothing["cost_usd"]))

    def test_an_unreported_synthesis_cost_is_null_not_zero(self):
        result = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertEqual("stored", result["outcome"])
        self.assertIn("cost_usd", result)
        self.assertIsNone(result["cost_usd"])

    def test_a_call_that_made_no_synthesis_costs_zero(self):
        self.client.search_by_origin_job.return_value = [
            {"channel": c, "tags": ["syndicated", "prompt:1"]} for c in ("digest", "ops")]
        already = server.job_syndicate(workstream_id="w1", job_id="j1")
        self.assertEqual(("already-stored", 0.0), (already["outcome"], already["cost_usd"]))
        self.job["status"] = "STARTED"
        self.assertEqual(0.0, server.job_syndicate(workstream_id="w1", job_id="j1")["cost_usd"])
        self.llm.synthesize.assert_not_called()


if __name__ == "__main__":
    unittest.main()
