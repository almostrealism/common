#!/usr/bin/env python3
"""Tests for ``tools/ci/review_thread_state.py``.

The fixture-driven test shares ``testdata/review-thread-cases.json`` with the
ar-manager reply tool's test (``test_review_threads.py``) and the Java
``ReviewThreadTest``, so the three implementations of "answered" cannot drift.
"""

import json
import os
import unittest

import review_thread_state as state

FIXTURES = os.path.join(os.path.dirname(__file__), "testdata", "review-thread-cases.json")


def _fixtures():
    with open(FIXTURES, encoding="utf-8") as handle:
        return json.load(handle)


def _node(bodies, resolved=False, author="owner", association="OWNER"):
    comments = [{"url": "u%d" % i, "path": "A.java", "body": body,
                 "createdAt": "2026-12-16T0%d:00:00Z" % i,
                 "author": {"login": author}} for i, body in enumerate(bodies)]
    for comment in comments:
        if association is not None:
            comment["authorAssociation"] = association
    return {"isResolved": resolved,
            "comments": {"totalCount": len(comments), "nodes": comments[:1]},
            "latest": {"nodes": comments[-1:]}}


def _latest_association(case):
    """The ``authorAssociation`` of a fixture case's latest comment, or None
    when the case's latest comment was read without one."""
    return case["comments"][-1].get("association") if case["comments"] else None


class SharedFixtureTest(unittest.TestCase):

    def test_marker_matches(self):
        self.assertEqual(_fixtures()["marker"], state.AGENT_REPLY_MARKER)

    def test_every_case(self):
        for case in _fixtures()["cases"]:
            bodies = [c["body"] for c in case["comments"]]
            association = _latest_association(case)
            self.assertEqual(case["answered"],
                             state.is_answered(bodies, latest_association=association),
                             case["name"])
            waiting = state.unanswered([_node(bodies, association=association)]) if bodies else []
            self.assertEqual(not case["answered"] and bool(bodies), bool(waiting), case["name"])


class UnansweredTest(unittest.TestCase):

    def test_identifies_a_thread_by_its_latest_comment(self):
        waiting = state.unanswered([_node(["root", "follow-up"])])
        self.assertEqual([{"url": "u0", "path": "A.java", "latest_url": "u1",
                           "latest_at": "2026-12-16T01:00:00Z"}], waiting)

    def test_resolved_threads_never_wait(self):
        self.assertEqual([], state.unanswered([_node(["root"], resolved=True)]))

    def test_coderabbit_threads_never_wait(self):
        self.assertEqual([], state.unanswered([_node(["root"], author="coderabbitai[bot]")]))
        self.assertEqual([], state.unanswered([_node(["root", "more"], author="CodeRabbitAI")]))

    def test_other_authors_and_deleted_accounts_still_wait(self):
        reviewer = _node(["root"], author="copilot-pull-request-reviewer")
        self.assertEqual(1, len(state.unanswered([reviewer])))
        deleted = _node(["root"])
        deleted["comments"]["nodes"][0]["author"] = None
        self.assertEqual(1, len(state.unanswered([deleted])))

    def test_reply_bearing_thread_without_its_latest_comment_is_unreadable(self):
        node = _node(["root", "reply"])
        node["latest"] = {"nodes": []}
        self.assertIsNone(state.read_thread(node))
        self.assertIsNone(state.unanswered([_node(["other"]), node]))
        del node["latest"]
        self.assertIsNone(state.unanswered([node]))

    def test_single_comment_thread_needs_no_latest_comment(self):
        node = _node(["root"])
        del node["latest"]
        self.assertEqual([{"url": "u0", "path": "A.java", "latest_url": "u0",
                           "latest_at": "2026-12-16T00:00:00Z"}], state.unanswered([node]))

    def test_malformed_nodes_are_unreadable(self):
        unresolved_unknown = _node(["root"])
        del unresolved_unknown["isResolved"]
        bad_count = _node(["root"])
        bad_count["comments"]["totalCount"] = "2"
        negative = _node(["root"])
        negative["comments"]["totalCount"] = -1
        rootless = _node(["root"])
        rootless["comments"]["nodes"] = [None]
        for node in (unresolved_unknown, bad_count, negative, rootless, None):
            self.assertIsNone(state.unanswered([node]))

    def test_comments_without_a_link_are_unreadable(self):
        for bad in (None, "", "  ", 7):
            root_without = _node(["root"])
            root_without["comments"]["nodes"][0]["url"] = bad
            self.assertIsNone(state.read_thread(root_without), repr(bad))
            self.assertIsNone(state.unanswered([root_without]), repr(bad))
            reply_without = _node(["root", "reply"])
            reply_without["latest"]["nodes"][0]["url"] = bad
            self.assertIsNone(state.unanswered([reply_without]), repr(bad))
        no_key = _node(["root"])
        del no_key["comments"]["nodes"][0]["url"]
        self.assertIsNone(state.unanswered([no_key]))

    def test_single_comment_latest_without_a_link_uses_the_root(self):
        node = _node(["root"])
        node["latest"]["nodes"] = [{"body": "root"}]
        self.assertEqual("u0", state.unanswered([node])[0]["latest_url"])

    def test_has_link(self):
        self.assertTrue(state.has_link({"url": "u"}))
        for comment in (None, {}, {"url": None}, {"url": ""}, {"url": " "}, {"url": 1}, "u"):
            self.assertFalse(state.has_link(comment), repr(comment))

    def test_missing_total_count_is_the_node_count(self):
        node = _node(["root"])
        del node["comments"]["totalCount"]
        self.assertEqual(1, len(state.unanswered([node])))
        empty = {"isResolved": False, "comments": {"nodes": []}}
        self.assertEqual([], state.unanswered([empty]))

    def test_quoting_the_marker_does_not_answer_a_thread(self):
        quoted = "Why is %s in your reply? Still broken." % state.AGENT_REPLY_MARKER
        self.assertEqual(1, len(state.unanswered([_node(["root", quoted])])))
        reply = "Fixed.\n\n%s\n" % state.AGENT_REPLY_MARKER
        self.assertEqual([], state.unanswered([_node(["root", reply])]))

    def test_unreadable_page_makes_the_read_none(self):
        node = _node(["root", "reply"])
        node["latest"] = {"nodes": []}
        page = {"data": {"repository": {"pullRequest": {"reviewThreads": {
            "pageInfo": {"hasNextPage": False, "endCursor": None}, "nodes": [node]}}}}}
        self.assertIsNone(state.read_unanswered(lambda q, v: page, "o/r", 5))

    def test_expects_reply(self):
        self.assertFalse(state.expects_reply("coderabbitai"))
        self.assertTrue(state.expects_reply("owner"))
        self.assertTrue(state.expects_reply(None))
        self.assertTrue(state.expects_reply(""))

    def test_query_selects_the_root_author(self):
        self.assertIn("author { login }", state.THREADS_QUERY)

    def test_pages_are_followed(self):
        pages = [
            {"data": {"repository": {"pullRequest": {"reviewThreads": {
                "pageInfo": {"hasNextPage": True, "endCursor": "c1"},
                "nodes": [_node(["one"])]}}}}},
            {"data": {"repository": {"pullRequest": {"reviewThreads": {
                "pageInfo": {"hasNextPage": False, "endCursor": None},
                "nodes": [_node(["two"])]}}}}},
        ]
        cursors = []

        def graphql(query, variables):
            cursors.append(variables["cursor"])
            return pages[len(cursors) - 1]

        self.assertEqual(2, len(state.read_unanswered(graphql, "o/r", 5)))
        self.assertEqual([None, "c1"], cursors)

    def test_partial_or_failed_reads_are_none(self):
        self.assertIsNone(state.read_unanswered(lambda q, v: {"errors": [{}]}, "o/r", 5))
        self.assertIsNone(state.read_unanswered(lambda q, v: {}, "o/r", 5))
        missing_page_info = {"data": {"repository": {"pullRequest": {
            "reviewThreads": {"nodes": []}}}}}
        self.assertIsNone(state.read_unanswered(lambda q, v: missing_page_info, "o/r", 5))



class AcceptAnyReplyTest(unittest.TestCase):
    """The temporary ``REVIEW_THREADS_ACCEPT_ANY_REPLY`` switch."""

    UNMARKED = ["Rename this.", "Renamed."]

    def test_only_exact_true_turns_it_on(self):
        self.assertTrue(state.accepts_any_reply("true"))
        for value in (None, "", "false", "TRUE", "True", " true", "true ", "yes", "1"):
            self.assertFalse(state.accepts_any_reply(value), repr(value))

    def test_on_a_reply_without_the_marker_answers(self):
        self.assertTrue(state.is_answered(self.UNMARKED, accept_any_reply=True))
        self.assertEqual([], state.unanswered([_node(self.UNMARKED)], accept_any_reply=True))
        self.assertTrue(state.is_answered(["root", ""], accept_any_reply=True))

    def test_off_the_same_thread_waits(self):
        self.assertFalse(state.is_answered(self.UNMARKED))
        self.assertEqual(1, len(state.unanswered([_node(self.UNMARKED)])))
        for value in (None, "", "false", "TRUE", "yes"):
            self.assertEqual(1, len(state.unanswered(
                [_node(self.UNMARKED)], state.accepts_any_reply(value))), repr(value))

    def test_single_comment_thread_is_never_answered(self):
        for on in (True, False):
            self.assertFalse(state.is_answered(["root"], accept_any_reply=on))
            self.assertFalse(state.is_answered([], accept_any_reply=on))
            self.assertEqual(1, len(state.unanswered([_node(["root"])], on)))

    def test_resolved_and_coderabbit_threads_are_unchanged(self):
        for on in (True, False):
            self.assertEqual([], state.unanswered([_node(["root"], resolved=True)], on))
            self.assertEqual([], state.unanswered(
                [_node(["root"], author="coderabbitai[bot]")], on))

    def test_shared_cases_still_pass_with_it_off(self):
        for case in _fixtures()["cases"]:
            bodies = [c["body"] for c in case["comments"]]
            self.assertEqual(case["answered"],
                             state.is_answered(bodies, accept_any_reply=False,
                                               latest_association=_latest_association(case)),
                             case["name"])

    def test_read_unanswered_passes_it_on(self):
        page = {"data": {"repository": {"pullRequest": {"reviewThreads": {
            "pageInfo": {"hasNextPage": False, "endCursor": None},
            "nodes": [_node(self.UNMARKED)]}}}}}
        self.assertEqual([], state.read_unanswered(lambda q, v: page, "o/r", 5, True))
        self.assertEqual(1, len(state.read_unanswered(lambda q, v: page, "o/r", 5)))


if __name__ == "__main__":
    unittest.main()
