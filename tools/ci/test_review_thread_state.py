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


def _node(bodies, resolved=False, author="owner"):
    comments = [{"url": "u%d" % i, "path": "A.java", "body": body,
                 "createdAt": "2026-12-16T0%d:00:00Z" % i,
                 "author": {"login": author}} for i, body in enumerate(bodies)]
    return {"isResolved": resolved,
            "comments": {"totalCount": len(comments), "nodes": comments[:1]},
            "latest": {"nodes": comments[-1:]}}


class SharedFixtureTest(unittest.TestCase):

    def test_marker_matches(self):
        self.assertEqual(_fixtures()["marker"], state.AGENT_REPLY_MARKER)

    def test_every_case(self):
        for case in _fixtures()["cases"]:
            bodies = [c["body"] for c in case["comments"]]
            self.assertEqual(case["answered"], state.is_answered(bodies), case["name"])
            waiting = state.unanswered([_node(bodies)]) if bodies else []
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


if __name__ == "__main__":
    unittest.main()
