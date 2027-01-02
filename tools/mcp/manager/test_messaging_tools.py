"""Tests for the messaging tools.

Split from ``test_server.py``, which had grown past the file-length cap. The
tests are unchanged; shared fixtures live in ``manager_test_support``.
"""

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

# Imported after ``manager_test_support`` so ``server`` is fully loaded:
# ``messaging_tools`` imports ``server``, which imports the tools back.
import messaging_tools  # noqa: E402

# Mirrors AgentRunner.DEFAULT_INACTIVITY_TIMEOUT_MILLIS: the duration of
# agent stdout silence after which AgentInactivityMonitor destroys the
# process tree. A blocking await emits nothing, so the await cap has to
# stay under this.
INACTIVITY_WATCHDOG_SECONDS = 35 * 60


class TestAwaitMessage(unittest.TestCase):
    """Tests for ``await_message``, the receiving half of agent collaboration.

    Every test mocks ``_controller_get``, so nothing here blocks on a real
    long poll; what is asserted is the request the tool builds, the cursor
    it threads through successive calls, and the shape of what it returns.
    """

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-1", job_id="job-1")

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)

    @staticmethod
    def _message(seq, text, sender="job:other"):
        """Builds one message as the controller renders it."""
        return {"seq": seq, "createdAt": "2026-09-08T19:00:00Z",
                "sender": sender, "text": text}

    @patch.object(server, "_controller_get")
    def test_delivered_message_is_returned_with_next_cursor(self, mock_get):
        """A message ends the wait and reports the cursor for the next call."""
        mock_get.return_value = {"ok": True, "nextSince": 7,
                                 "messages": [self._message(7, "ready")]}
        result = server.await_message()
        self.assertTrue(result["ok"])
        self.assertFalse(result["timed_out"])
        self.assertEqual(result["next_since"], 7)
        self.assertEqual(result["messages"][0]["text"], "ready")

    @patch.object(server, "_controller_get")
    def test_reader_excludes_its_own_messages(self, mock_get):
        """The job's own identity is excluded so it does not hear its echo."""
        mock_get.return_value = {"ok": True, "nextSince": 1, "messages": []}
        server.await_message(timeout_seconds=0)
        path = mock_get.call_args[0][0]
        self.assertIn("exclude=job%3Ajob-1", path)

    @patch.object(server, "_controller_get")
    def test_include_own_drops_the_exclusion(self, mock_get):
        """A caller that wants the full record gets no sender filter."""
        mock_get.return_value = {"ok": True, "nextSince": 1, "messages": []}
        server.await_message(timeout_seconds=0, include_own=True)
        self.assertNotIn("exclude=", mock_get.call_args[0][0])

    @patch.object(server, "_controller_get")
    def test_default_since_waits_for_new_messages(self, mock_get):
        """The default cursor asks the controller to start at the head."""
        mock_get.return_value = {"ok": True, "nextSince": 4, "messages": []}
        server.await_message(timeout_seconds=0)
        self.assertIn("since=-1", mock_get.call_args[0][0])

    @patch.object(server, "_controller_get")
    def test_explicit_since_replays_the_conversation(self, mock_get):
        """``since=0`` is how a later job picks up the whole history."""
        mock_get.return_value = {"ok": True, "nextSince": 2,
                                 "messages": [self._message(1, "earlier"),
                                              self._message(2, "later")]}
        result = server.await_message(since=0, timeout_seconds=0)
        self.assertIn("since=0", mock_get.call_args[0][0])
        self.assertEqual(len(result["messages"]), 2)

    @patch.object(server, "_controller_get")
    def test_timeout_is_success_not_failure(self, mock_get):
        """An empty wait returns ok with guidance to call again."""
        mock_get.return_value = {"ok": True, "nextSince": 3, "messages": []}
        result = server.await_message(timeout_seconds=0)
        self.assertTrue(result["ok"])
        self.assertTrue(result["timed_out"])
        self.assertEqual(result["next_since"], 3)
        self.assertIn("await_message again", result["hint"])

    @patch.object(server, "_controller_get")
    def test_budget_spans_several_controller_polls(self, mock_get):
        """A wait longer than one poll is composed from successive polls."""
        mock_get.side_effect = [
            {"ok": True, "nextSince": 1, "messages": []},
            {"ok": True, "nextSince": 2, "messages": [self._message(2, "go")]},
        ]
        with patch.object(messaging_tools, "CONTROLLER_POLL_SECONDS", 0), \
                patch.object(messaging_tools, "MINIMUM_POLL_INTERVAL_SECONDS", 0):
            result = server.await_message(timeout_seconds=5)
        self.assertEqual(mock_get.call_count, 2)
        self.assertEqual(result["messages"][0]["text"], "go")
        self.assertIn("since=1", mock_get.call_args[0][0])

    @patch.object(server, "_controller_get")
    def test_a_controller_that_does_not_block_is_not_polled_hot(self, mock_get):
        """A long poll answered instantly must not become a spin loop.

        With the controller returning immediately, the number of polls a
        five-second budget can produce is bounded by the interval floor.
        Without the floor this loop runs as fast as the interpreter allows.
        """
        mock_get.return_value = {"ok": True, "nextSince": 0, "messages": []}
        with patch.object(messaging_tools, "CONTROLLER_POLL_SECONDS", 0):
            result = server.await_message(timeout_seconds=3)
        self.assertTrue(result["timed_out"])
        self.assertLessEqual(mock_get.call_count, 5)

    @patch.object(server, "_controller_get")
    def test_wait_beyond_the_cap_is_clamped(self, mock_get):
        """A caller asking for more than the cap is clamped and told so."""
        mock_get.return_value = {"ok": True, "nextSince": 0, "messages": []}
        with patch.object(messaging_tools, "MAX_AWAIT_SECONDS", 0):
            result = server.await_message(timeout_seconds=99999)
        self.assertTrue(result["clamped_to_max_await_seconds"])
        self.assertTrue(result["timed_out"])

    def test_max_await_stays_below_the_inactivity_watchdog(self):
        """The real cap must leave room inside the stdout-silence watchdog.

        Kept apart from the clamping test, and deliberately patching
        nothing, because this asserts a property of the shipped constant
        rather than of any one call: raising MAX_AWAIT_SECONDS past the
        watchdog would let a single await outlast it and have the agent's
        process tree killed mid-wait.
        """
        self.assertLess(messaging_tools.MAX_AWAIT_SECONDS,
                        INACTIVITY_WATCHDOG_SECONDS)

    @patch.object(server, "_controller_get")
    def test_controller_error_is_reported(self, mock_get):
        """A rejected read fails loudly rather than looking like a timeout."""
        mock_get.return_value = {"ok": False, "error": "Unknown workstream: ws-1"}
        result = server.await_message(since=4, timeout_seconds=0)
        self.assertFalse(result["ok"])
        self.assertEqual(result["next_since"], 4)
        self.assertIn("Unknown workstream", result["error"])

    @patch.object(server, "_controller_get")
    def test_unresolvable_workstream_never_calls_the_controller(self, mock_get):
        """Without a workstream there is no conversation to read."""
        server._set_token_context(workstream_id=None, job_id=None)
        with patch.object(server, "_decode_current_request_token_full",
                          return_value=(None, None, None, "no_request")):
            result = server.await_message()
        self.assertFalse(result["ok"])
        self.assertIn("workstream_id", result["error"])
        mock_get.assert_not_called()

    def test_read_scope_is_required(self):
        """An unauthenticated request cannot read a conversation."""
        _clear_scopes()
        try:
            with self.assertRaises(PermissionError):
                server.await_message()
        finally:
            _grant_all_scopes()


class FakeMailbox:
    """Stands in for the controller's mailbox endpoint.

    Answers ``GET .../mailbox?since=&wait=&exclude=&limit=`` the way
    ``WorkstreamMailbox.read`` does, and ``tail=true`` the way
    ``WorkstreamMailbox.tail`` does: a negative ``since`` starts at the head,
    excluded senders are skipped but still advance ``nextSince``, a positive
    ``limit`` stops collection with ``nextSince`` at the last message
    delivered, ``head`` is the highest ``seq`` ever assigned, and nothing the
    reader asks for changes what the mailbox holds.
    """

    def __init__(self, messages, head=None):
        self.messages = messages
        self.assigned = head
        self.paths = []
        self.served = 0

    def get(self, path, timeout=None):
        """Serve one mailbox read."""
        self.paths.append(path)
        query = dict(part.split("=", 1) for part in path.split("?", 1)[1].split("&") if part)
        head = self.assigned if self.assigned is not None else (
            self.messages[-1]["seq"] if self.messages else 0)
        since = int(query.get("since", "-1"))
        limit = int(query.get("limit", "0"))
        cursor = head if since < 0 else since
        exclude = query.get("exclude", "").replace("%3A", ":")
        if query.get("tail") == "true":
            kept = [m for m in self.messages if m["sender"] != exclude]
            shown = kept[-limit:] if limit > 0 else kept
            self.served += len(shown)
            return {"ok": True, "messages": shown, "head": head, "nextSince": head}
        shown, next_since = [], cursor
        for m in self.messages:
            if 0 < limit <= len(shown):
                break
            if m["seq"] <= cursor:
                continue
            next_since = m["seq"]
            if m["sender"] != exclude:
                shown.append(m)
        self.served += len(shown)
        return {"ok": True, "messages": shown, "head": head,
                "nextSince": max(next_since, cursor)}


class TestMailboxPeek(unittest.TestCase):
    """Tests for ``mailbox_peek``, the read-only view of a conversation."""

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-1", job_id="job-1")
        self.mailbox = FakeMailbox([
            {"seq": seq, "createdAt": "2026-11-26T19:00:00Z",
             "sender": "job:job-1" if seq % 2 else "job:other", "text": f"m{seq}"}
            for seq in range(1, 31)
        ])
        patcher = patch.object(server, "_controller_get", side_effect=self.mailbox.get)
        patcher.start()
        self.addCleanup(patcher.stop)

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)

    def test_default_shows_the_most_recent_messages(self):
        """With no cursor the peek is the tail of the conversation."""
        result = server.mailbox_peek()
        self.assertTrue(result["ok"])
        self.assertEqual([m["seq"] for m in result["messages"]], list(range(11, 31)))
        self.assertEqual(result["latest_seq"], 30)
        self.assertTrue(result["truncated"])

    def test_every_sender_is_shown_and_nothing_waits(self):
        """A peek includes the caller's own messages and never long-polls."""
        result = server.mailbox_peek(limit=4)
        self.assertEqual({m["sender"] for m in result["messages"]},
                         {"job:job-1", "job:other"})
        self.assertIn("tail=true", self.mailbox.paths[-1])
        self.assertNotIn("exclude=", self.mailbox.paths[-1])
        server.mailbox_peek(since=3, limit=4)
        self.assertIn("wait=0", self.mailbox.paths[-1])
        self.assertNotIn("exclude=", self.mailbox.paths[-1])

    def test_since_shows_the_messages_after_it(self):
        """A cursor selects the first ``limit`` messages that follow it."""
        result = server.mailbox_peek(since=25, limit=3)
        self.assertEqual([m["seq"] for m in result["messages"]], [26, 27, 28])
        self.assertTrue(result["truncated"])
        everything = server.mailbox_peek(since=25, limit=50)
        self.assertEqual([m["seq"] for m in everything["messages"]], [26, 27, 28, 29, 30])
        self.assertFalse(everything["truncated"])

    def test_limit_is_bounded(self):
        """A limit outside 1..MAX_PEEK_LIMIT is brought inside it."""
        self.assertEqual(len(server.mailbox_peek(limit=0)["messages"]), 1)
        self.assertEqual(len(server.mailbox_peek(since=0, limit=10_000)["messages"]), 30)
        self.assertGreaterEqual(messaging_tools.MAX_PEEK_LIMIT, 30)

    def test_empty_mailbox(self):
        """An empty conversation is a successful, empty peek."""
        self.mailbox.messages = []
        result = server.mailbox_peek()
        self.assertEqual(result, {"ok": True, "messages": [], "latest_seq": 0,
                                  "truncated": False})

    def test_since_beyond_the_head_reports_the_real_head(self):
        """``latest_seq`` is the mailbox head, never the requested cursor echoed back."""
        result = server.mailbox_peek(since=100)
        self.assertEqual(result, {"ok": True, "messages": [], "latest_seq": 30,
                                  "truncated": False})

    def test_controller_bounds_the_read(self):
        """Only the messages shown are fetched: ``limit`` reaches the controller."""
        result = server.mailbox_peek()
        self.assertEqual(len(result["messages"]), 20)
        self.assertEqual(self.mailbox.served, 21)
        self.assertEqual(len(self.mailbox.paths), 1)
        self.assertIn("tail=true&limit=21", self.mailbox.paths[-1])

        self.mailbox.served = 0
        server.mailbox_peek(since=0, limit=5)
        self.assertEqual(self.mailbox.served, 6)

    def test_tail_shorter_than_limit_is_not_truncated(self):
        """A conversation that fits in ``limit`` is shown whole and not marked truncated."""
        result = server.mailbox_peek(limit=30)
        self.assertEqual([m["seq"] for m in result["messages"]], list(range(1, 31)))
        self.assertFalse(result["truncated"])
        self.assertEqual(len(server.mailbox_peek(limit=29)["messages"]), 29)
        self.assertTrue(server.mailbox_peek(limit=29)["truncated"])

    def test_fully_pruned_mailbox_still_reports_its_head(self):
        """When retention dropped every message, the head is still the last seq assigned."""
        self.mailbox.messages = []
        self.mailbox.assigned = 7
        result = server.mailbox_peek()
        self.assertTrue(result["ok"])
        self.assertEqual(result["messages"], [])
        self.assertEqual(result["latest_seq"], 7)

    def test_tail_after_retention_pruning_is_not_truncated(self):
        """A tail that shows every retained message is not truncated, however high the head."""
        self.mailbox.messages = self.mailbox.messages[20:]
        result = server.mailbox_peek(limit=20)
        self.assertEqual([m["seq"] for m in result["messages"]], list(range(21, 31)))
        self.assertEqual(result["latest_seq"], 30)
        self.assertFalse(result["truncated"])

        self.assertTrue(server.mailbox_peek(limit=9)["truncated"])
        self.assertFalse(server.mailbox_peek(limit=10)["truncated"])

    def test_since_after_full_pruning_is_not_truncated(self):
        """A ``since`` view whose window retention has emptied is not marked truncated."""
        self.mailbox.messages = []
        self.mailbox.assigned = 7
        result = server.mailbox_peek(since=0)
        self.assertEqual(result["messages"], [])
        self.assertEqual(result["latest_seq"], 7)
        self.assertFalse(result["truncated"])

    def test_since_truncation_counts_retained_messages(self):
        """A ``since`` view holds messages back only when the extra one is retained."""
        full = server.mailbox_peek(since=25, limit=5)
        self.assertEqual([m["seq"] for m in full["messages"]], [26, 27, 28, 29, 30])
        self.assertFalse(full["truncated"])
        bounded = server.mailbox_peek(since=25, limit=4)
        self.assertEqual([m["seq"] for m in bounded["messages"]], [26, 27, 28, 29])
        self.assertTrue(bounded["truncated"])

    def test_tail_with_seq_gaps_still_shows_limit_messages(self):
        """Gaps in ``seq`` do not shrink the tail below ``limit``."""
        self.mailbox.messages = [m for m in self.mailbox.messages if m["seq"] % 3]
        result = server.mailbox_peek(limit=5)
        self.assertEqual([m["seq"] for m in result["messages"]], [23, 25, 26, 28, 29])
        self.assertTrue(result["truncated"])

    def test_tail_is_one_controller_read(self):
        """The tail and its head come from one read, so an append between reads cannot skew them."""
        result = server.mailbox_peek(limit=3)
        self.assertEqual(len(self.mailbox.paths), 1)
        self.assertEqual(result["latest_seq"], result["messages"][-1]["seq"])

    def test_controller_without_head_is_refused(self):
        """A controller that ignores ``limit`` is reported, not shown as a bounded read."""
        with patch.object(server, "_controller_get",
                          return_value={"ok": True, "messages": [], "nextSince": 0}):
            result = server.mailbox_peek()
        self.assertFalse(result["ok"])
        self.assertIn("head", result["error"])

    def test_peek_does_not_change_what_await_message_returns(self):
        """A peek between two awaits leaves the second await's result unchanged."""
        first = server.await_message(since=20, timeout_seconds=0)
        expected = server.await_message(since=first["next_since"] - 4, timeout_seconds=0)

        server.mailbox_peek()
        server.mailbox_peek(since=0, limit=200)

        again = server.await_message(since=first["next_since"] - 4, timeout_seconds=0)
        self.assertEqual(again, expected)
        self.assertEqual([m["seq"] for m in again["messages"]], [28, 30])

    def test_controller_error_is_reported(self):
        """A rejected read fails loudly rather than looking like an empty mailbox."""
        with patch.object(server, "_controller_get",
                          return_value={"ok": False, "error": "Unknown workstream: ws-1"}):
            result = server.mailbox_peek()
        self.assertFalse(result["ok"])
        self.assertIn("Unknown workstream", result["error"])

    def test_unresolvable_workstream_never_calls_the_controller(self):
        """Without a workstream there is no conversation to show."""
        server._set_token_context(workstream_id=None, job_id=None)
        with patch.object(server, "_decode_current_request_token_full",
                          return_value=(None, None, None, "no_request")):
            result = server.mailbox_peek()
        self.assertFalse(result["ok"])
        self.assertIn("workstream_id", result["error"])
        self.assertEqual(self.mailbox.paths, [])

    def test_read_scope_is_required(self):
        """An unauthenticated request cannot read a conversation."""
        _clear_scopes()
        try:
            with self.assertRaises(PermissionError):
                server.mailbox_peek()
        finally:
            _grant_all_scopes()


class TestSendMessageSenderIdentity(unittest.TestCase):
    """``send_message`` must name its sender, or peers cannot filter echoes."""

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-1", job_id="job-1")

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)

    @patch.object(server, "_controller_post")
    def test_job_identifies_itself_by_job_id(self, mock_post):
        mock_post.return_value = {"ok": True}
        server.send_message(text="ready")
        self.assertEqual(mock_post.call_args[0][1]["sender"], "job:job-1")

    @patch.object(server, "_controller_post")
    def test_operator_identifies_itself_by_token_label(self, mock_post):
        mock_post.return_value = {"ok": True}
        server._set_token_context(workstream_id=None, job_id=None)
        server.send_message(text="proceed", workstream_id="ws-1")
        self.assertEqual(mock_post.call_args[0][1]["sender"], "caller:test")


class TestSendMessageIdentity(unittest.TestCase):
    """``send_message`` names every message so a timed-out call can be retried.

    The controller deduplicates on ``messageId``; what is asserted here is
    that the tool always sends one, that a retry with the same text carries
    the same one without the caller minting anything, and that an explicit
    id wins.
    """

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-1", job_id="job-1")

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)
        os.environ.pop("AR_AGENT_ACTIVITY", None)

    @patch.object(server, "_controller_post")
    def test_retry_with_the_same_text_carries_the_same_id(self, mock_post):
        mock_post.return_value = {"ok": True, "seq": 7}
        server.send_message(text="final report")
        first = mock_post.call_args[0][1]["messageId"]
        server.send_message(text="final report")
        second = mock_post.call_args[0][1]["messageId"]
        self.assertEqual(first, second)
        self.assertEqual(len(first), messaging_tools.DERIVED_MESSAGE_ID_LENGTH)

    @patch.object(server, "_controller_post")
    def test_different_text_sender_or_activity_yields_a_different_id(self, mock_post):
        mock_post.return_value = {"ok": True}
        server.send_message(text="ready")
        base = mock_post.call_args[0][1]["messageId"]

        server.send_message(text="ready?")
        self.assertNotEqual(base, mock_post.call_args[0][1]["messageId"])

        server.send_message(text="ready", activity="review")
        self.assertNotEqual(base, mock_post.call_args[0][1]["messageId"])

        server._set_token_context(workstream_id="ws-1", job_id="job-2")
        server.send_message(text="ready")
        self.assertNotEqual(base, mock_post.call_args[0][1]["messageId"])

    @patch.object(server, "_controller_post")
    def test_explicit_message_id_is_sent_verbatim(self, mock_post):
        mock_post.return_value = {"ok": True}
        server.send_message(text="ready", message_id="report-2")
        self.assertEqual(mock_post.call_args[0][1]["messageId"], "report-2")

    @patch.object(server, "_controller_post")
    def test_duplicate_verdict_is_passed_through(self, mock_post):
        mock_post.return_value = {"ok": True, "seq": 7, "duplicate": True}
        result = server.send_message(text="final report")
        self.assertTrue(result["duplicate"])
        self.assertEqual(result["seq"], 7)


class TestSendMessageArchived(unittest.TestCase):
    """``send_message`` refuses an archived workstream.

    Archived workstreams are read-only: their conversation stays readable but
    accepts no new messages, because posting appends to the frozen round's own
    history. Resolving an archived workstream's ownership now succeeds (so the
    read tools can see it), which reopened this write path for scoped callers;
    these tests pin that the explicit archived guard closes it again, and that
    a live workstream is unaffected.
    """

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-1", job_id="job-1")

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)

    @patch.object(server, "_controller_post")
    @patch.object(server, "_find_workstream")
    def test_send_message_rejected_for_archived(self, mock_find, mock_post):
        """A message aimed at an archived workstream is refused before the
        controller is contacted."""
        mock_find.return_value = {"workstreamId": "ws-arch", "archived": True}
        result = server.send_message(text="note", workstream_id="ws-arch")
        self.assertFalse(result["ok"])
        self.assertIn("archived", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_controller_post")
    @patch.object(server, "_find_workstream")
    def test_send_message_allowed_for_live(self, mock_find, mock_post):
        """A live workstream is unaffected by the archived guard."""
        mock_find.return_value = {"workstreamId": "ws-live"}
        mock_post.return_value = {"ok": True, "seq": 1}
        result = server.send_message(text="note", workstream_id="ws-live")
        self.assertTrue(result["ok"])
        mock_post.assert_called_once()


class TestAwaitMessageTransportDefault(unittest.TestCase):
    """The default wait must fit under an interactive MCP client's per-call timeout."""

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-1", job_id="job-1")

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)

    def test_default_is_the_transport_safe_wait(self):
        self.assertEqual(messaging_tools.DEFAULT_AWAIT_SECONDS,
                         messaging_tools.TRANSPORT_SAFE_AWAIT_SECONDS)
        self.assertLess(messaging_tools.TRANSPORT_SAFE_AWAIT_SECONDS, 60)
        self.assertLess(messaging_tools.TRANSPORT_SAFE_AWAIT_SECONDS,
                        messaging_tools.MAX_AWAIT_SECONDS)

    @staticmethod
    def _delivered():
        """A controller answer that ends the wait on the first poll."""
        return {"ok": True, "nextSince": 1, "messages": [
            {"seq": 1, "createdAt": "2026-09-08T19:00:00Z",
             "sender": "job:other", "text": "go"}]}

    @patch.object(server, "_controller_get")
    def test_default_call_asks_the_controller_for_the_safe_wait(self, mock_get):
        mock_get.return_value = self._delivered()
        result = server.await_message()
        self.assertFalse(result["timed_out"])
        first_url = mock_get.call_args_list[0][0][0]
        wait = int(first_url.rsplit("wait=", 1)[1])
        self.assertLessEqual(wait, messaging_tools.TRANSPORT_SAFE_AWAIT_SECONDS)
        self.assertGreaterEqual(wait, messaging_tools.TRANSPORT_SAFE_AWAIT_SECONDS - 1)

    @patch.object(server, "_controller_get")
    def test_explicit_long_wait_is_still_honoured_up_to_the_cap(self, mock_get):
        mock_get.return_value = self._delivered()
        with patch.object(messaging_tools, "CONTROLLER_POLL_SECONDS", 1000):
            result = server.await_message(timeout_seconds=600)
        self.assertFalse(result["clamped_to_max_await_seconds"])
        first_url = mock_get.call_args_list[0][0][0]
        wait = int(first_url.rsplit("wait=", 1)[1])
        self.assertGreaterEqual(wait, 599)
        self.assertLessEqual(wait, 600)


class TestSendMessageActivity(unittest.TestCase):

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-1", job_id="job-1")

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)
        # Clear any AR_AGENT_ACTIVITY env var set by tests
        os.environ.pop("AR_AGENT_ACTIVITY", None)

    @patch.object(server, "_controller_post")
    def test_activity_passed_to_controller(self, mock_post):
        """Explicit activity parameter is forwarded in the POST body."""
        mock_post.return_value = {"ok": True}
        server.send_message(text="Hello", activity="deduplication")
        mock_post.assert_called_once()
        call_args = mock_post.call_args
        body = call_args[0][1]
        self.assertEqual(body["text"], "Hello")
        self.assertEqual(body["activity"], "deduplication")

    @patch.object(server, "_controller_post")
    def test_no_activity_omits_field(self, mock_post):
        """When no activity is given and env var is unset, body has no activity field."""
        mock_post.return_value = {"ok": True}
        os.environ.pop("AR_AGENT_ACTIVITY", None)
        server.send_message(text="Primary work")
        body = mock_post.call_args[0][1]
        self.assertNotIn("activity", body)

    @patch.object(server, "_controller_post")
    def test_env_var_fallback(self, mock_post):
        """AR_AGENT_ACTIVITY env var is used when activity param is empty."""
        mock_post.return_value = {"ok": True}
        os.environ["AR_AGENT_ACTIVITY"] = "organizational_placement"
        server.send_message(text="Audit msg")
        body = mock_post.call_args[0][1]
        self.assertEqual(body["activity"], "organizational_placement")

    @patch.object(server, "_controller_post")
    def test_explicit_activity_overrides_env_var(self, mock_post):
        """Explicit activity takes precedence over AR_AGENT_ACTIVITY env var."""
        mock_post.return_value = {"ok": True}
        os.environ["AR_AGENT_ACTIVITY"] = "organizational_placement"
        server.send_message(text="Override", activity="deduplication")
        body = mock_post.call_args[0][1]
        self.assertEqual(body["activity"], "deduplication")

class TestSendMessageWorkstreamIdOptional(unittest.TestCase):
    """Regression tests for the silent-opencode fix: ``send_message`` must
    accept a call with only ``{text, activity}`` when the in-flight request's
    HMAC temp token resolves to a workstream and job. The reported failure
    mode was the agent's very first ``send_message`` call returning
    ``"workstream_id is required ..."`` and the agent then giving up on
    operator status updates for the entire session. The fix ensures that
    token-based resolution is the default path; the explicit
    ``workstream_id`` argument remains an operator-side override.
    """

    def setUp(self):
        # Clear any leftover ContextVar / thread-local state so the
        # resolution paths are tested in isolation. The base behaviour
        # of opencode primary-phase jobs is "no prior state on the
        # server-task" since the streamable-HTTP transport is stateless.
        server._request_workstream_id.set(None)
        server._request_job_id.set(None)
        if hasattr(server._thread_local, "workstream_id"):
            del server._thread_local.workstream_id
        if hasattr(server._thread_local, "job_id"):
            del server._thread_local.job_id

    def tearDown(self):
        server._request_workstream_id.set(None)
        server._request_job_id.set(None)
        if hasattr(server._thread_local, "workstream_id"):
            del server._thread_local.workstream_id
        if hasattr(server._thread_local, "job_id"):
            del server._thread_local.job_id

    @staticmethod
    def _fake_context_with_bearer(token_value):
        """Build a stand-in MCP context whose request carries ``token_value``
        as its Bearer header — the same shape as a real opencode/Claude
        Code stateless-HTTP request."""
        headers = {}
        if token_value is not None:
            headers["authorization"] = "Bearer " + token_value
        fake_request = MagicMock()
        fake_request.headers = headers
        fake_request_context = MagicMock()
        fake_request_context.request = fake_request
        fake_ctx = MagicMock()
        fake_ctx.request_context = fake_request_context
        return fake_ctx

    @patch.object(server, "SHARED_SECRET", "test-secret")
    @patch.object(server, "_controller_post")
    def test_resolves_workstream_from_temp_token_with_only_text(self, mock_post):
        """The headline regression: a job session's ``send_message`` call with
        only ``text`` (no workstream_id, no job_id) must succeed and post to
        the workstream/job the temp token resolves to.
        """
        _grant_all_scopes()
        token = server._mint_temp_token("ws-A", "job-7", ttl_seconds=60)
        mock_post.return_value = {"ok": True}
        with patch.object(server.mcp, "get_context",
                          return_value=self._fake_context_with_bearer(token)):
            result = server.send_message(text="Hello from opencode")
        self.assertTrue(result["ok"], msg=result.get("error"))
        mock_post.assert_called_once()
        called_path = mock_post.call_args[0][0]
        self.assertIn("/api/workstreams/ws-A/jobs/job-7/messages",
                      called_path)

    @patch.object(server, "SHARED_SECRET", "test-secret")
    @patch.object(server, "_controller_post")
    def test_text_and_activity_only_resolves_via_token(self, mock_post):
        """A call with ``{text, activity}`` only — the exact shape an
        opencode agent emits during its first status update — must succeed
        when the bearer is a valid temp token."""
        _grant_all_scopes()
        token = server._mint_temp_token("ws-B", "job-9", ttl_seconds=60)
        mock_post.return_value = {"ok": True}
        with patch.object(server.mcp, "get_context",
                          return_value=self._fake_context_with_bearer(token)):
            result = server.send_message(
                text="Starting work", activity="primary")
        self.assertTrue(result["ok"], msg=result.get("error"))
        body = mock_post.call_args[0][1]
        self.assertEqual(body["text"], "Starting work")
        self.assertEqual(body["activity"], "primary")
        called_path = mock_post.call_args[0][0]
        self.assertIn("ws-B", called_path)
        self.assertIn("job-9", called_path)

    @patch.object(server, "SHARED_SECRET", "test-secret")
    @patch.object(server, "_controller_post")
    def test_explicit_workstream_id_overrides_token(self, mock_post):
        """The override path: an explicit workstream_id still wins when
        supplied, even if the bearer resolves to a different workstream.
        This preserves the operator-side ability to route messages
        deliberately."""
        _grant_all_scopes()
        token = server._mint_temp_token("ws-TOKEN", "job-TOKEN", ttl_seconds=60)
        mock_post.return_value = {"ok": True}
        with patch.object(server.mcp, "get_context",
                          return_value=self._fake_context_with_bearer(token)):
            result = server.send_message(
                text="Routed elsewhere", workstream_id="ws-OVERRIDE")
        self.assertTrue(result["ok"], msg=result.get("error"))
        called_path = mock_post.call_args[0][0]
        self.assertIn("ws-OVERRIDE", called_path)
        self.assertNotIn("ws-TOKEN", called_path)

    @patch.object(server, "SHARED_SECRET", "test-secret")
    @patch.object(server, "_controller_post")
    def test_falls_back_to_thread_local_when_token_decode_fails(
            self, mock_post):
        """When the per-request bearer decode finds nothing (e.g. a static
        admin token on the wire), the legacy ContextVar/thread-local set by
        the auth middleware is still consulted. This keeps in-process tests
        and stdio-transport callers working."""
        _grant_all_scopes()
        server._set_token_context("ws-LOCAL", "job-LOCAL")
        mock_post.return_value = {"ok": True}
        # No request context → per-request decode returns ``no_context``;
        # the call must still resolve via the thread-local fallback.
        with patch.object(server.mcp, "get_context",
                          side_effect=LookupError("no active request")):
            result = server.send_message(text="Fallback path")
        self.assertTrue(result["ok"], msg=result.get("error"))
        called_path = mock_post.call_args[0][0]
        self.assertIn("ws-LOCAL", called_path)
        self.assertIn("job-LOCAL", called_path)

    @patch.object(server, "_controller_post")
    def test_genuinely_unresolvable_call_returns_clear_error(self, mock_post):
        """When there is no explicit workstream_id, no resolvable bearer,
        and no ContextVar/thread-local context, the call must error with a
        message that names both the override path and the token path so
        the caller can fix the missing context. This is the genuinely-
        unresolvable case — not the common opencode failure mode the
        token-fallback fix addresses."""
        _grant_all_scopes()
        # Explicitly clear any leftover state so this is truly unresolvable.
        server._set_token_context("", "")
        # No MCP context at all (the typical out-of-request test path).
        with patch.object(server.mcp, "get_context",
                          side_effect=LookupError("no active request")):
            result = server.send_message(text="Nowhere to go")
        self.assertFalse(result["ok"])
        self.assertIn("workstream_id", result["error"])
        # The new error message names both the explicit arg and the token
        # path so the caller knows the two ways to provide context.
        self.assertIn("token", result["error"].lower())
        # No POST attempted — the call short-circuits at validation.
        mock_post.assert_not_called()


class TestSendAlert(unittest.TestCase):
    """Covers the send_alert pass-through to the controller alert endpoint."""

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-1", job_id="job-1")

    def tearDown(self):
        server._set_token_context(workstream_id=None, job_id=None)

    @patch.object(server, "_controller_post")
    def test_posts_to_alert_endpoint(self, mock_post):
        """A well-formed call reaches /api/alerts with the parsed recipients."""
        mock_post.return_value = {"ok": True, "delivered": ["michael"]}
        result = server.send_alert(text="Build is green", recipients="michael")

        mock_post.assert_called_once()
        path, body = mock_post.call_args[0][0], mock_post.call_args[0][1]
        self.assertEqual(path, "/api/alerts")
        self.assertEqual(body["text"], "Build is green")
        self.assertEqual(body["recipients"], ["michael"])
        self.assertEqual(body["severity"], "INFO")
        self.assertTrue(result["ok"])

    @patch.object(server, "_controller_post")
    def test_recipients_are_split_and_trimmed(self, mock_post):
        """A comma-separated list becomes a JSON array with blanks dropped."""
        mock_post.return_value = {"ok": True}
        server.send_alert(text="Note", recipients=" michael , mmurray ,, ")

        self.assertEqual(mock_post.call_args[0][1]["recipients"],
                         ["michael", "mmurray"])

    @patch.object(server, "_controller_post")
    def test_severity_is_forwarded(self, mock_post):
        """An explicit severity is passed through untouched."""
        mock_post.return_value = {"ok": True}
        server.send_alert(text="Disk full", recipients="michael", severity="ERROR")

        self.assertEqual(mock_post.call_args[0][1]["severity"], "ERROR")

    @patch.object(server, "_controller_post")
    def test_caller_is_the_token_label(self, mock_post):
        """The rate-limit key is the same identity the audit log records."""
        mock_post.return_value = {"ok": True}
        server.send_alert(text="Note", recipients="michael")

        self.assertEqual(mock_post.call_args[0][1]["caller"],
                         server._get_token_label())

    @patch.object(server, "_controller_post")
    def test_missing_recipients_is_rejected_locally(self, mock_post):
        """An empty recipient list fails without reaching the controller."""
        result = server.send_alert(text="Note", recipients="  , ")

        self.assertFalse(result["ok"])
        self.assertIn("recipients", result["error"])
        mock_post.assert_not_called()

    @patch.object(server, "_controller_post")
    def test_missing_text_is_rejected_locally(self, mock_post):
        """Blank text fails without reaching the controller."""
        result = server.send_alert(text="   ", recipients="michael")

        self.assertFalse(result["ok"])
        mock_post.assert_not_called()

    @patch.object(server, "_controller_post")
    def test_overlong_text_is_rejected_locally(self, mock_post):
        """Text past the controller's limit fails without a round trip."""
        result = server.send_alert(text="x" * (server.MAX_ALERT_TEXT_LEN + 1),
                                   recipients="michael")

        self.assertFalse(result["ok"])
        mock_post.assert_not_called()

    @patch.object(server, "_controller_post")
    def test_text_at_the_limit_is_accepted(self, mock_post):
        """The boundary itself is allowed, matching the controller."""
        mock_post.return_value = {"ok": True}
        server.send_alert(text="x" * server.MAX_ALERT_TEXT_LEN, recipients="michael")

        mock_post.assert_called_once()

    def test_alert_limit_is_below_the_content_limit(self):
        """send_alert must not validate against the general content cap.

        The controller rejects an alert body past MAX_ALERT_TEXT_LEN, so
        validating against MAX_CONTENT_LEN would forward payloads that were
        always going to be refused.
        """
        self.assertLess(server.MAX_ALERT_TEXT_LEN, server.MAX_CONTENT_LEN)

    def test_requires_write_scope(self):
        """A read-only token cannot send an alert."""
        _grant_scopes(["read"])
        try:
            with self.assertRaises(PermissionError):
                server.send_alert(text="Note", recipients="michael")
        finally:
            _grant_all_scopes()


@patch.object(server, "_controller_post")
class TestJobReportBlockedRerun(unittest.TestCase):
    """Tests for ``job_report_blocked``'s ``rerun_required_labels``.

    The tool resolves the job from the token context set here; the
    controller post is mocked, so what is asserted is the body sent to the
    job's ``/blocked`` endpoint and the refusals made before any post.
    """

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-A", job_id="job-7")
        self._no_request = patch.object(
            server.mcp, "get_context", side_effect=LookupError("no active request"))
        self._no_request.start()

    def tearDown(self):
        self._no_request.stop()
        server._set_token_context(workstream_id=None, job_id=None)

    def test_posts_rerun_labels_with_the_block(self, mock_post):
        """Labels in key:value form travel as an object beside the block."""
        mock_post.return_value = {"ok": True, "rerunRequested": True}
        result = server.job_report_blocked(
            category="missing_resource", detail="no Metal device on this host",
            rerun_required_labels="platform:macos")
        self.assertTrue(result["ok"], msg=result.get("error"))
        path, body = mock_post.call_args[0][0], mock_post.call_args[0][1]
        self.assertIn("/api/workstreams/ws-A/jobs/job-7/blocked", path)
        self.assertEqual(body["category"], "missing_resource")
        self.assertEqual(body["rerunRequiredLabels"], {"platform": "macos"})

    def test_accepts_labels_as_a_json_object(self, mock_post):
        """A JSON object names the labels as well as the CSV form does."""
        mock_post.return_value = {"ok": True}
        server.job_report_blocked(
            category="missing_resource", detail="needs CUDA",
            rerun_required_labels='{"platform": "linux", "gpu": "cuda"}')
        self.assertEqual(mock_post.call_args[0][1]["rerunRequiredLabels"],
                         {"platform": "linux", "gpu": "cuda"})

    def test_block_without_labels_asks_for_no_rerun(self, mock_post):
        """A plain block sends exactly the category and detail, as before."""
        mock_post.return_value = {"ok": True}
        server.job_report_blocked(category="missing_resource", detail="model absent")
        self.assertEqual(mock_post.call_args[0][1],
                         {"category": "missing_resource", "detail": "model absent"})

    def test_rerun_labels_require_missing_resource(self, mock_post):
        """A re-run is only for a missing resource; another category is refused."""
        result = server.job_report_blocked(
            category="guardrail", detail="hook denied the edit",
            rerun_required_labels="platform:macos")
        self.assertFalse(result["ok"])
        self.assertIn("missing_resource", result["error"])
        mock_post.assert_not_called()

    def test_rerun_labels_must_name_labels(self, mock_post):
        """A value with no key:value pair is refused rather than ignored."""
        result = server.job_report_blocked(
            category="missing_resource", detail="no Metal device",
            rerun_required_labels="macos")
        self.assertFalse(result["ok"])
        self.assertIn("rerun_required_labels", result["error"])
        mock_post.assert_not_called()

    def test_rerun_is_only_for_the_token_job(self, mock_post):
        """A job session cannot ask for another job to be re-run."""
        result = server.job_report_blocked(
            category="missing_resource", detail="no Metal device",
            job_id="job-other", rerun_required_labels="platform:macos")
        self.assertFalse(result["ok"])
        self.assertIn("job-7", result["error"])
        mock_post.assert_not_called()

    def test_rerun_of_the_token_job_may_name_it(self, mock_post):
        """Naming the token's own job explicitly is the same as leaving it out."""
        mock_post.return_value = {"ok": True}
        result = server.job_report_blocked(
            category="missing_resource", detail="no Metal device",
            job_id="job-7", rerun_required_labels="platform:macos")
        self.assertTrue(result["ok"], msg=result.get("error"))
        self.assertIn("/jobs/job-7/blocked", mock_post.call_args[0][0])


@patch.object(server, "_controller_post")
class TestJobReportBlockedOwnerAction(unittest.TestCase):
    """Tests for ``job_report_blocked``'s structured owner-action verdict.

    The verdict travels as fields beside the free-text detail, so the
    controller never has to parse prose to recover the gate or the paths.
    """

    def setUp(self):
        _grant_all_scopes()
        server._set_token_context(workstream_id="ws-A", job_id="job-7")
        self._no_request = patch.object(
            server.mcp, "get_context", side_effect=LookupError("no active request"))
        self._no_request.start()

    def tearDown(self):
        self._no_request.stop()
        server._set_token_context(workstream_id=None, job_id=None)

    def test_posts_the_verdict_beside_the_detail(self, mock_post):
        """The gate and paths are sent as structured fields; the text is kept."""
        mock_post.return_value = {"ok": True}
        result = server.job_report_blocked(
            category="guardrail", detail="the test-integrity gate needs an override",
            owner_action=True, gate="test-integrity",
            paths=["engine/ml/src/test/java/FooTest.java", " "])
        self.assertTrue(result["ok"], msg=result.get("error"))
        body = mock_post.call_args[0][1]
        self.assertEqual(body["detail"], "the test-integrity gate needs an override")
        self.assertTrue(body["ownerAction"])
        self.assertEqual(body["gate"], "test-integrity")
        self.assertEqual(body["paths"], ["engine/ml/src/test/java/FooTest.java"])

    def test_owner_action_needs_a_gate_and_a_path(self, mock_post):
        """A verdict that names no gate or no path cannot be held, so it is refused."""
        for gate, paths in (("", ["a.java"]), ("test-integrity", None),
                            ("test-integrity", [])):
            result = server.job_report_blocked(
                category="guardrail", detail="needs the owner",
                owner_action=True, gate=gate, paths=paths)
            self.assertFalse(result["ok"])
            self.assertIn("gate", result["error"])
        mock_post.assert_not_called()

    def test_gate_without_owner_action_is_refused(self, mock_post):
        """Half a verdict is refused rather than silently dropped."""
        result = server.job_report_blocked(
            category="guardrail", detail="hook denied", gate="ci-file-lock")
        self.assertFalse(result["ok"])
        self.assertIn("owner_action", result["error"])
        mock_post.assert_not_called()

    def test_already_done_is_never_an_owner_action(self, mock_post):
        """An already-done verdict has a mechanical cure, not an owner one."""
        result = server.job_report_blocked(
            category="already_done", detail="master carries the fix",
            owner_action=True, gate="test-integrity", paths=["a.java"])
        self.assertFalse(result["ok"])
        mock_post.assert_not_called()
