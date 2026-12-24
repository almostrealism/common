"""Tests for reading a pull request's whole review history.

``github_pr_review_comments(full_history=True)`` must return every comment of
every review thread across ``offset``/``limit`` pages, including threads with
no recent comment and the middle of threads longer than one GraphQL page.
``github_pr_reviews`` pages review bodies the same way. No response may leave
items out without saying so in ``truncated`` and its counts, and calls that
pass none of the new parameters must return what they returned before.

The GraphQL and REST transports are fakes that page the way GitHub does:
review threads 100 at a time, a thread's comments in pages of the requested
size behind an opaque cursor, and reviews 100 per REST page.
"""

import os
import sys
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
import companion_prs  # noqa: E402
import review_threads  # noqa: E402


def _comment(comment_id, created, reply_to=None, user="reviewer"):
    """A GraphQL review comment node."""
    return {
        "databaseId": comment_id, "path": "A.java", "line": 1, "originalLine": 1,
        "body": f"comment {comment_id}", "author": {"login": user},
        "createdAt": created,
        "replyTo": {"databaseId": reply_to} if reply_to else None,
    }


def _stamp(day, minute):
    """An ISO timestamp ``minute`` minutes into 2026-01-``day``."""
    return f"2026-01-{day:02d}T{minute // 60:02d}:{minute % 60:02d}:00Z"


class FakeGitHub:
    """A paging GraphQL transport over a list of review threads.

    Each thread is ``{"id", "resolved", "comments": [nodes in thread order]}``.
    Threads are served 100 per page. The history listing carries only each
    thread's root (``comments(first: 1)``) and the default listing its root
    plus newest ``threadPage``; a thread's comments are served in pages of
    ``commentPage`` with integer-string cursors. ``deleted_after_listing``
    names comment ids the thread-paging query no longer returns, as when a
    comment is deleted between the two requests.
    """

    def __init__(self, threads):
        self.threads = threads
        self.requests = []
        self.deleted_after_listing = set()

    def __call__(self, query, variables):
        self.requests.append((query, dict(variables)))
        if "node(id: $id)" in query:
            return self._thread_page(variables)
        start = int(variables.get("cursor") or 0)
        page = self.threads[start:start + 100]
        nodes = [self._thread_node(t, query, variables) for t in page]
        has_next = start + 100 < len(self.threads)
        return {"data": {
            "viewer": {"login": "agent-account"},
            "repository": {"pullRequest": {"reviewThreads": {
                "pageInfo": {"hasNextPage": has_next,
                             "endCursor": str(start + 100) if has_next else None},
                "nodes": nodes,
            }}},
        }}

    def _thread_node(self, thread, query, variables):
        comments = thread["comments"]
        node = {"id": thread["id"], "isResolved": thread["resolved"]}
        if "threadPage" not in variables:
            node["comments"] = {
                "totalCount": len(comments),
                "pageInfo": {"hasNextPage": len(comments) > 1, "endCursor": "1"},
                "nodes": comments[:1],
            }
            node["newest"] = {"nodes": [{"databaseId": c["databaseId"]}
                                        for c in comments[-1:]]}
        else:
            node["comments"] = {"totalCount": len(comments), "nodes": comments[:1]}
            node["latest"] = {"nodes": comments[-variables["threadPage"]:]}
        return node

    def _thread_page(self, variables):
        thread = next(t for t in self.threads if t["id"] == variables["id"])
        start = int(variables["cursor"])
        size = variables["commentPage"]
        end = start + size
        nodes = [c for c in thread["comments"][start:end]
                 if c["databaseId"] not in self.deleted_after_listing]
        return {"data": {"node": {"comments": {
            "pageInfo": {"hasNextPage": end < len(thread["comments"]),
                         "endCursor": str(end)},
            "nodes": nodes,
        }}}}

    def thread_page_requests(self):
        """The ``node(id:)`` requests made, as ``(thread_id, cursor)`` pairs."""
        return [(v["id"], v["cursor"]) for q, v in self.requests if "node(id: $id)" in q]


def _many_threads(count, recent_from):
    """``count`` two-comment threads; those at index ``recent_from`` or later
    are recent, the earlier ones months older, so the newest-50 default view
    cannot reach the oldest threads."""
    threads = []
    for i in range(count):
        day = 20 if i >= recent_from else 1
        root_id = 10_000 + 10 * i
        threads.append({"id": f"T{i}", "resolved": False, "comments": [
            _comment(root_id, _stamp(day, 2 * i)),
            _comment(root_id + 1, _stamp(day, 2 * i + 1), reply_to=root_id),
        ]})
    return threads


def _long_thread(length, thread_id="LONG"):
    """One thread of ``length`` comments: a root and its replies."""
    comments = [_comment(1, _stamp(2, 0))]
    comments += [_comment(1 + i, _stamp(2, i), reply_to=1) for i in range(1, length)]
    return {"id": thread_id, "resolved": False, "comments": comments}


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "feature/x", None))
class TestFullReviewHistory(unittest.TestCase):
    """``full_history=True`` returns every comment of every thread, in order."""

    def setUp(self):
        _grant_all_scopes()

    def _pages(self, fake, limit, **kwargs):
        """Follow ``next_offset`` from 0 and return every page."""
        pages = []
        offset = 0
        with patch.object(server, "_github_graphql_request", fake):
            while offset is not None:
                page = server.github_pr_review_comments(
                    pr_number=7, full_history=True, offset=offset, limit=limit, **kwargs)
                self.assertTrue(page["ok"], msg=page)
                pages.append(page)
                offset = page["next_offset"]
                self.assertLessEqual(len(pages), 100, "paging must terminate")
        return pages

    def test_120_threads_with_old_ones_are_all_returned_across_pages(self, *_):
        threads = _many_threads(120, recent_from=60)
        fake = FakeGitHub(threads)

        pages = self._pages(fake, limit=50)

        expected = [c["databaseId"] for t in threads for c in t["comments"]]
        returned = [c["id"] for p in pages for c in p["comments"]]
        self.assertEqual(expected, returned, "every comment, oldest thread first")
        self.assertEqual(5, len(pages))
        for page in pages:
            self.assertEqual(240, page["total"])
            self.assertEqual(120, page["thread_count"])
        self.assertIn(10_000, returned, "the oldest thread, with no recent comment")

    def test_default_view_of_the_same_pr_reports_its_cut(self, *_):
        fake = FakeGitHub(_many_threads(120, recent_from=60))
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(pr_number=7)

        ids = {c["id"] for c in result["comments"]}
        self.assertNotIn(10_000, ids, "the default view drops the oldest threads")
        self.assertTrue(result["truncated"])
        self.assertFalse(result["complete"])
        self.assertEqual(240, result["total"])
        self.assertEqual(240 - result["count"], result["omitted"])
        self.assertIn("full_history", result["note"])

    def test_130_comment_thread_is_returned_whole_and_in_order(self, *_):
        thread = _long_thread(130)
        fake = FakeGitHub([thread])

        pages = self._pages(fake, limit=40)

        returned = [c["id"] for p in pages for c in p["comments"]]
        self.assertEqual(list(range(1, 131)), returned)
        self.assertEqual(["LONG"], sorted({t for t, _ in fake.thread_page_requests()}))
        self.assertIn(("LONG", "101"), fake.thread_page_requests(),
                      "the middle is read by paging the thread's comments")
        root = pages[0]["comments"][0]
        self.assertEqual(130, root["thread_comment_count"])
        self.assertEqual(1, root["thread_root_id"])
        self.assertTrue(all(c["thread_root_id"] == 1
                            for p in pages for c in p["comments"]))

    def test_single_page_holding_everything_is_complete(self, *_):
        fake = FakeGitHub([_long_thread(130)])
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(
                pr_number=7, full_history=True, limit=200)

        self.assertEqual(130, result["count"])
        self.assertEqual(130, result["total"])
        self.assertIsNone(result["next_offset"])
        self.assertTrue(result["complete"])
        self.assertFalse(result["truncated"])
        self.assertNotIn("omitted_before", result)

    def test_page_fields_of_first_middle_and_last_pages(self, *_):
        fake = FakeGitHub(_many_threads(10, recent_from=0))
        with patch.object(server, "_github_graphql_request", fake):
            first = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=0, limit=8)
            middle = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=8, limit=8)
            last = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=16, limit=8)
            beyond = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=40, limit=8)

        self.assertEqual((8, 8, False, True, 0, 12),
                         (first["count"], first["next_offset"], first["complete"],
                          first["truncated"], first["omitted_before"],
                          first["omitted_after"]))
        self.assertEqual((8, 16, True, 8, 4),
                         (middle["count"], middle["next_offset"], middle["truncated"],
                          middle["omitted_before"], middle["omitted_after"]))
        self.assertEqual((4, None, False, True, 16, 0),
                         (last["count"], last["next_offset"], last["complete"],
                          last["truncated"], last["omitted_before"],
                          last["omitted_after"]))
        self.assertEqual((0, None, True, 20),
                         (beyond["count"], beyond["next_offset"], beyond["truncated"],
                          beyond["omitted_before"]))

    def test_only_threads_overlapping_the_page_are_paged(self, *_):
        fake = FakeGitHub([_long_thread(130, "A"), _long_thread(130, "B")])
        for comment in fake.threads[1]["comments"]:
            comment["databaseId"] += 1000
            comment["createdAt"] = comment["createdAt"].replace("01-02", "01-03")
        with patch.object(server, "_github_graphql_request", fake):
            server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=0, limit=10)

        self.assertEqual([("A", "1"), ("A", "101")], fake.thread_page_requests())

    def test_resolved_threads_follow_include_resolved(self, *_):
        threads = _many_threads(3, recent_from=0)
        threads[1]["resolved"] = True
        fake = FakeGitHub(threads)
        with patch.object(server, "_github_graphql_request", fake):
            hidden = server.github_pr_review_comments(pr_number=7, full_history=True)
            shown = server.github_pr_review_comments(
                pr_number=7, full_history=True, include_resolved=True)

        self.assertEqual(4, hidden["total"])
        self.assertNotIn("is_resolved", hidden["comments"][0])
        self.assertEqual(6, shown["total"])
        self.assertEqual([False, False, True, True, False, False],
                         [c["is_resolved"] for c in shown["comments"]])

    def test_listing_reads_only_each_threads_root(self, *_):
        fake = FakeGitHub([_long_thread(130, "A"), _long_thread(130, "B")])
        with patch.object(server, "_github_graphql_request", fake):
            server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=0, limit=10)

        listings = [v for q, v in fake.requests if "node(id: $id)" not in q]
        self.assertTrue(listings)
        self.assertTrue(all("commentPage" not in v for v in listings),
                        "the threads listing does not page comments")
        self.assertIn("comments(first: 1)", review_threads.REVIEW_HISTORY_QUERY)

    def test_thread_read_short_of_its_count_is_reported(self, *_):
        fake = FakeGitHub([_long_thread(130)])
        fake.deleted_after_listing = {50}
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(
                pr_number=7, full_history=True, limit=200)

        self.assertEqual(129, result["count"])
        self.assertEqual(130, result["total"])
        self.assertNotIn(50, [c["id"] for c in result["comments"]])
        self.assertFalse(result["complete"])
        self.assertTrue(result["truncated"])
        self.assertEqual([{"thread_id": "LONG", "expected": 130, "read": 129}],
                         result["changed_threads"])
        self.assertIn("read the page again", result["note"])

    def test_change_in_a_thread_outside_the_page_is_not_reported(self, *_):
        fake = FakeGitHub([_long_thread(130, "A"), _long_thread(130, "B")])
        for comment in fake.threads[1]["comments"]:
            comment["databaseId"] += 1000
            comment["createdAt"] = comment["createdAt"].replace("01-02", "01-03")
        fake.deleted_after_listing = {1050}
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=0, limit=10)

        self.assertNotIn("changed_threads", result)
        self.assertEqual(10, result["count"])
        self.assertEqual(10, result["next_offset"])

    def test_thread_page_repeating_its_cursor_is_an_error(self, *_):
        fake = FakeGitHub([_long_thread(130)])
        fake._thread_page = lambda variables: {"data": {"node": {"comments": {
            "pageInfo": {"hasNextPage": True, "endCursor": "1"},
            "nodes": [],
        }}}}
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(
                pr_number=7, full_history=True, limit=200)

        self.assertFalse(result["ok"])
        self.assertIn("repeats comment cursor 1", result["error"])
        self.assertEqual([("LONG", "1")], fake.thread_page_requests(),
                         "paging stops at the first repeated cursor")

    def test_graphql_error_while_paging_a_thread_is_returned(self, *_):
        fake = FakeGitHub([_long_thread(130)])
        fake._thread_page = lambda variables: {"errors": [{"message": "rate limited"}]}
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(
                pr_number=7, full_history=True, limit=200)

        self.assertEqual({"ok": False, "error": "rate limited"}, result)

    def test_pages_of_an_unchanged_listing_share_a_version(self, *_):
        pages = self._pages(FakeGitHub(_many_threads(10, recent_from=0)), limit=8)

        versions = {p["listing_version"] for p in pages}
        self.assertEqual(3, len(pages))
        self.assertEqual(1, len(versions), "one listing, one version")
        self.assertRegex(next(iter(versions)), r"^[0-9a-f]{16}$")

    def test_comment_added_before_the_next_page_changes_the_version(self, *_):
        fake = FakeGitHub(_many_threads(4, recent_from=0))
        with patch.object(server, "_github_graphql_request", fake):
            first = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=0, limit=4)
            fake.threads[0]["comments"].append(
                _comment(10_002, _stamp(1, 30), reply_to=10_000))
            second = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=first["next_offset"], limit=4)

        self.assertEqual([10_000, 10_001, 10_010, 10_011],
                         [c["id"] for c in first["comments"]])
        self.assertEqual(10_011, second["comments"][0]["id"],
                         "the added comment shifts the next page by one")
        self.assertNotEqual(first["listing_version"], second["listing_version"],
                            "the repeat is detectable from the version")

    def test_resolving_a_thread_changes_the_version_of_the_unresolved_listing(self, *_):
        fake = FakeGitHub(_many_threads(3, recent_from=0))
        with patch.object(server, "_github_graphql_request", fake):
            before = server.github_pr_review_comments(pr_number=7, full_history=True)
            fake.threads[0]["resolved"] = True
            after = server.github_pr_review_comments(pr_number=7, full_history=True)
            with_resolved = server.github_pr_review_comments(
                pr_number=7, full_history=True, include_resolved=True)

        self.assertNotEqual(before["listing_version"], after["listing_version"])
        self.assertEqual(before["listing_version"], with_resolved["listing_version"],
                         "resolution alone moves no position when resolved are kept")

    def test_delete_and_add_in_one_thread_changes_the_version(self, *_):
        fake = FakeGitHub(_many_threads(4, recent_from=0))
        fake.threads[0]["comments"].append(
            _comment(10_002, _stamp(1, 30), reply_to=10_000))
        with patch.object(server, "_github_graphql_request", fake):
            first = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=0, limit=4)
            del fake.threads[0]["comments"][1]
            fake.threads[0]["comments"].append(
                _comment(10_003, _stamp(1, 31), reply_to=10_000))
            second = server.github_pr_review_comments(
                pr_number=7, full_history=True, offset=first["next_offset"], limit=4)

        self.assertEqual(first["total"], second["total"], "the count is unchanged")
        self.assertEqual([10_000, 10_001, 10_002, 10_010],
                         [c["id"] for c in first["comments"]])
        returned = [c["id"] for p in (first, second) for c in p["comments"]]
        self.assertEqual(10_011, second["comments"][0]["id"])
        self.assertNotIn(10_003, returned,
                         "the added reply lands before next_offset and is skipped")
        self.assertNotEqual(first["listing_version"], second["listing_version"],
                            "the skip is detectable from the version")

    def test_editing_a_comment_keeps_the_version(self, *_):
        fake = FakeGitHub(_many_threads(3, recent_from=0))
        with patch.object(server, "_github_graphql_request", fake):
            before = server.github_pr_review_comments(pr_number=7, full_history=True)
            fake.threads[1]["comments"][1]["body"] = "edited"
            after = server.github_pr_review_comments(pr_number=7, full_history=True)

        self.assertEqual(before["listing_version"], after["listing_version"],
                         "an edit moves no position")
        self.assertEqual("edited", after["comments"][3]["body"])

    def test_listing_query_reads_the_newest_comment_id(self, *_):
        self.assertIn("newest: comments(last: 1)", review_threads.REVIEW_HISTORY_QUERY)

    def test_listing_version_depends_on_newest_comment(self, *_):
        a = {"id": "A", "comments": {"totalCount": 2},
             "newest": {"nodes": [{"databaseId": 11}]}}
        a_replaced = dict(a, newest={"nodes": [{"databaseId": 12}]})
        no_newest = {"id": "A", "comments": {"totalCount": 2}}

        self.assertNotEqual(review_threads.listing_version([a]),
                            review_threads.listing_version([a_replaced]))
        self.assertNotEqual(review_threads.listing_version([a]),
                            review_threads.listing_version([no_newest]))
        self.assertEqual(review_threads.listing_version([no_newest]),
                         review_threads.listing_version(
                             [dict(no_newest, newest={"nodes": []})]),
                         "an empty newest connection reads as no newest comment")

    def test_listing_version_depends_on_order_and_counts(self, *_):
        a = {"id": "A", "comments": {"totalCount": 2}}
        b = {"id": "B", "comments": {"totalCount": 3}}
        b_grown = {"id": "B", "comments": {"totalCount": 4}}

        self.assertEqual(review_threads.listing_version([a, b]),
                         review_threads.listing_version([dict(a), dict(b)]))
        self.assertNotEqual(review_threads.listing_version([a, b]),
                            review_threads.listing_version([b, a]))
        self.assertNotEqual(review_threads.listing_version([a, b]),
                            review_threads.listing_version([a, b_grown]))
        self.assertNotEqual(review_threads.listing_version([a, b]),
                            review_threads.listing_version([a]))
        self.assertRegex(review_threads.listing_version([]), r"^[0-9a-f]{16}$")

    def test_offset_and_limit_without_full_history_are_refused(self, *_):
        result = server.github_pr_review_comments(pr_number=7, offset=10)
        self.assertFalse(result["ok"])
        self.assertIn("full_history", result["error"])

    def test_out_of_range_page_requests_are_refused(self, *_):
        too_big = server.github_pr_review_comments(
            pr_number=7, full_history=True, limit=review_threads.HISTORY_MAX_LIMIT + 1)
        negative = server.github_pr_review_comments(
            pr_number=7, full_history=True, offset=-1)
        self.assertFalse(too_big["ok"])
        self.assertFalse(negative["ok"])


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "feature/x", None))
class TestDefaultReviewCommentsUnchanged(unittest.TestCase):
    """A call with no new parameter returns the comments it returned before."""

    def setUp(self):
        _grant_all_scopes()

    def test_default_call_matches_the_previous_selection(self, *_):
        threads = _many_threads(40, recent_from=20) + [_long_thread(70)]
        fake = FakeGitHub(threads)
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(pr_number=7)

        read = []
        for t in threads:
            nodes = t["comments"]
            read.extend(review_threads.thread_comments({
                "isResolved": False,
                "comments": {"totalCount": len(nodes), "nodes": nodes[:1]},
                "latest": {"nodes": nodes[-review_threads.THREAD_PAGE:]},
            }))
        expected = review_threads.newest_with_roots(read, review_threads.MAX_COMMENTS)
        self.assertEqual(expected, result["comments"])
        self.assertEqual(len(expected), result["count"])
        self.assertEqual("agent-account", result["agent_login"])
        self.assertTrue(all("threadPage" in v for _, v in fake.requests),
                        "the default view uses the root-plus-newest query")
        self.assertEqual(150, result["total"])
        self.assertEqual(150 - len(expected), result["omitted"])

    def test_small_pr_default_call_is_not_truncated(self, *_):
        fake = FakeGitHub(_many_threads(3, recent_from=0))
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(pr_number=7)

        self.assertEqual(6, result["count"])
        self.assertEqual(
            {"ok", "comments", "count", "agent_login", "total", "truncated", "complete"},
            set(result))
        self.assertFalse(result["truncated"])
        self.assertTrue(result["complete"])

    def test_long_thread_middle_counts_as_omitted(self, *_):
        fake = FakeGitHub([_long_thread(60)])
        with patch.object(server, "_github_graphql_request", fake):
            result = server.github_pr_review_comments(pr_number=7)

        self.assertEqual(51, result["count"], "the root plus the newest 50")
        self.assertEqual(60, result["total"])
        self.assertTrue(result["truncated"])
        self.assertEqual(9, result["omitted"])


def _review(review_id, user, submitted):
    """A REST pull-request review object."""
    return {"id": review_id, "user": {"login": user}, "state": "COMMENTED",
            "submitted_at": submitted, "commit_id": "sha", "body": f"review {review_id}"}


class FakeReviewsEndpoint:
    """Serves ``GET /pulls/{n}/reviews`` 100 per page, as GitHub does."""

    def __init__(self, reviews):
        self.reviews = reviews

    def __call__(self, method, path):
        page = int(path.rsplit("page=", 1)[1])
        return self.reviews[(page - 1) * 100:page * 100]


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "main", None))
class TestReviewPaging(unittest.TestCase):
    """``github_pr_reviews`` pages review bodies and filters by author."""

    def setUp(self):
        _grant_all_scopes()
        self.reviews = [_review(i, "copilot" if i % 3 else "owner",
                                f"2026-01-01T{i // 60:02d}:{i % 60:02d}:00Z")
                        for i in range(130)]

    def _call(self, **kwargs):
        with patch.object(server, "_github_request", FakeReviewsEndpoint(self.reviews)):
            return server.github_pr_reviews(pr_number=5, **kwargs)

    def test_default_call_returns_every_review_untruncated(self, *_):
        result = self._call()
        self.assertEqual(130, result["count"])
        self.assertEqual(list(range(129, -1, -1)), [r["id"] for r in result["reviews"]])
        self.assertFalse(result["truncated"])
        self.assertTrue(result["complete"])
        self.assertIsNone(result["next_offset"])
        self.assertEqual(130, result["total"])

    def test_pages_cover_every_review_once(self, *_):
        ids = []
        offset = 0
        while offset is not None:
            page = self._call(offset=offset, limit=50)
            self.assertEqual(130, page["total"])
            if page["next_offset"] is not None:
                self.assertTrue(page["truncated"])
            ids.extend(r["id"] for r in page["reviews"])
            offset = page["next_offset"]
        self.assertEqual(list(range(129, -1, -1)), ids)

    def test_page_reports_what_it_leaves_out(self, *_):
        page = self._call(offset=50, limit=50)
        self.assertEqual((50, 100, True, False, 50, 30),
                         (page["count"], page["next_offset"], page["truncated"],
                          page["complete"], page["omitted_before"],
                          page["omitted_after"]))

    def test_author_filter_counts_only_that_author(self, *_):
        result = self._call(author="OWNER", limit=10)
        owners = [r for r in self.reviews if r["user"]["login"] == "owner"]
        self.assertEqual(len(owners), result["total"])
        self.assertEqual(10, result["count"])
        self.assertTrue(all(r["user"] == "owner" for r in result["reviews"]))
        self.assertEqual("OWNER", result["author"])
        self.assertTrue(result["truncated"])

    def test_page_reports_its_limit(self, *_):
        self.assertEqual(50, self._call(offset=0, limit=50)["limit"])
        self.assertEqual(0, self._call()["limit"], "0 means every review")

    def test_limit_above_maximum_is_refused(self, *_):
        result = self._call(limit=101)
        self.assertFalse(result["ok"])
        self.assertIn("limit", result["error"])


@patch.object(server, "_resolve_github_repo",
              return_value=("owner", "repo", "feature/x", None))
class TestListingCompleteAcrossPages(unittest.TestCase):
    """A listing longer than one page can still be reported as wholly read.

    ``complete`` describes one page, and a page holds at most 200 comments, so
    a caller that pages a 300-comment history needs ``listing_complete``: it
    passes the first page's ``listing_version`` on every later page, and the
    last page reports ``listing_complete`` only when the listing still has that
    version.
    """

    def setUp(self):
        _grant_all_scopes()

    def _comments(self, fake, **kwargs):
        with patch.object(server, "_github_graphql_request", fake):
            return server.github_pr_review_comments(pr_number=7, full_history=True,
                                                    **kwargs)

    def test_paging_300_comments_under_one_version_reports_listing_complete(self, *_):
        fake = FakeGitHub(_many_threads(150, recent_from=0))
        first = self._comments(fake, offset=0, limit=200)
        version = first["listing_version"]
        last = self._comments(fake, offset=first["next_offset"], limit=200,
                              listing_version=version)

        self.assertEqual(300, first["total"])
        self.assertFalse(first["listing_complete"], "more pages remain")
        self.assertIsNone(last["next_offset"])
        self.assertFalse(last["complete"], "one page is not the whole history")
        self.assertTrue(last["listing_complete"], msg=last)
        returned = [c["id"] for p in (first, last) for c in p["comments"]]
        self.assertEqual(300, len(set(returned)))

    def test_last_page_without_the_version_is_not_listing_complete(self, *_):
        fake = FakeGitHub(_many_threads(150, recent_from=0))
        last = self._comments(fake, offset=200, limit=200)
        self.assertIsNone(last["next_offset"])
        self.assertFalse(last["listing_complete"])

    def test_history_changed_since_the_first_page_is_not_listing_complete(self, *_):
        fake = FakeGitHub(_many_threads(150, recent_from=0))
        first = self._comments(fake, offset=0, limit=200)
        thread = fake.threads[-1]
        thread["comments"].append(
            _comment(99_999, _stamp(28, 0), reply_to=thread["comments"][0]["databaseId"]))
        last = self._comments(fake, offset=200, limit=200,
                              listing_version=first["listing_version"])

        self.assertFalse(last["listing_complete"])
        self.assertTrue(last["listing_changed"])
        self.assertIn("offset 0", last["note"])

    def test_changed_thread_on_the_last_page_is_not_listing_complete(self, *_):
        fake = FakeGitHub(_many_threads(150, recent_from=0))
        version = self._comments(fake, offset=0, limit=200)["listing_version"]
        fake.deleted_after_listing.add(fake.threads[-1]["comments"][1]["databaseId"])
        last = self._comments(fake, offset=200, limit=200, listing_version=version)

        self.assertTrue(last["changed_threads"])
        self.assertFalse(last["listing_complete"])

    def test_single_complete_page_is_listing_complete(self, *_):
        fake = FakeGitHub(_many_threads(10, recent_from=0))
        page = self._comments(fake, limit=200)
        self.assertTrue(page["complete"])
        self.assertTrue(page["listing_complete"])

    def test_listing_version_without_full_history_is_refused(self, *_):
        result = server.github_pr_review_comments(pr_number=7, listing_version="abc")
        self.assertFalse(result["ok"])
        self.assertIn("full_history", result["error"])

    def test_reviews_paged_under_one_version_report_listing_complete(self, *_):
        reviews = [_review(i, "copilot", f"2026-01-0{1 + i // 100}T00:{i % 60:02d}:"
                                         f"{i % 37:02d}Z") for i in range(230)]
        with patch.object(server, "_github_request", FakeReviewsEndpoint(reviews)):
            pages = [server.github_pr_reviews(pr_number=5, offset=0, limit=100)]
            version = pages[0]["listing_version"]
            while pages[-1]["next_offset"] is not None:
                pages.append(server.github_pr_reviews(
                    pr_number=5, offset=pages[-1]["next_offset"], limit=100,
                    listing_version=version))
            reviews.append(_review(999, "owner", "2026-02-01T00:00:00Z"))
            changed = server.github_pr_reviews(pr_number=5, offset=200, limit=100,
                                               listing_version=version)

        self.assertEqual(3, len(pages))
        self.assertEqual([False, False, True], [p["listing_complete"] for p in pages])
        self.assertEqual(230, len({r["id"] for p in pages for r in p["reviews"]}))
        self.assertFalse(changed["listing_complete"])
        self.assertTrue(changed["listing_changed"])


class TestCompanionPaging(unittest.TestCase):
    """Merging companion listings keeps each repository's paging fields."""

    def test_truncation_in_one_repository_is_reported(self):
        listings = {
            ("owner", "repo"): {"ok": True, "reviews": [{"id": 1}],
                                **review_threads.page_fields(1, 0, 1)},
            ("other", "dep"): {"ok": True, "reviews": [{"id": 2}],
                               **review_threads.page_fields(3, 0, 1)},
        }
        with patch.object(companion_prs, "find_prs",
                          return_value=[{"repo": "other/dep", "found": True, "number": 9}]):
            result = companion_prs.combine(
                "reviews", "owner", "repo", 7, "feature/x", [("other", "dep")],
                lambda o, r, n: listings[(o, r)])

        self.assertTrue(result["truncated"])
        self.assertEqual([False, True], [p["truncated"] for p in result["prs"]])
        self.assertEqual([1, 3], [p["total"] for p in result["prs"]])
        self.assertEqual(1, result["prs"][1]["next_offset"])

    def test_changed_threads_are_kept_on_the_repositorys_entry(self):
        changed = [{"thread_id": "T", "expected": 3, "read": 2}]
        listings = {
            ("owner", "repo"): {"ok": True, "comments": [{"id": 1}],
                                **review_threads.page_fields(1, 0, 1)},
            ("other", "dep"): {"ok": True, "comments": [{"id": 2}],
                               **review_threads.page_fields(3, 0, 3),
                               "complete": False, "truncated": True,
                               "changed_threads": changed},
        }
        with patch.object(companion_prs, "find_prs",
                          return_value=[{"repo": "other/dep", "found": True, "number": 9}]):
            result = companion_prs.combine(
                "comments", "owner", "repo", 7, "feature/x", [("other", "dep")],
                lambda o, r, n: listings[(o, r)])

        self.assertTrue(result["truncated"])
        self.assertNotIn("changed_threads", result["prs"][0])
        self.assertEqual(changed, result["prs"][1]["changed_threads"])

    def test_listing_version_is_kept_per_repository(self):
        listings = {
            ("owner", "repo"): {"ok": True, "comments": [{"id": 1}],
                                "listing_version": "aaaa",
                                **review_threads.page_fields(1, 0, 1)},
            ("other", "dep"): {"ok": True, "comments": [{"id": 2}],
                               "listing_version": "bbbb",
                               **review_threads.page_fields(1, 0, 1)},
        }
        with patch.object(companion_prs, "find_prs",
                          return_value=[{"repo": "other/dep", "found": True, "number": 9}]):
            result = companion_prs.combine(
                "comments", "owner", "repo", 7, "feature/x", [("other", "dep")],
                lambda o, r, n: listings[(o, r)])

        self.assertEqual(["aaaa", "bbbb"],
                         [p["listing_version"] for p in result["prs"]])
        self.assertNotIn("listing_version", result)

    def test_listing_complete_needs_every_repository(self):
        def listing(item_id, version, total):
            page = {"ok": True, "comments": [{"id": item_id}], "listing_version": version,
                    **review_threads.page_fields(total, total - 1, 1)}
            return review_threads.apply_listing_version(page, "aaaa,bbbb")

        for dep_version, expected in (("bbbb", True), ("cccc", False)):
            listings = {("owner", "repo"): listing(1, "aaaa", 300),
                        ("other", "dep"): listing(2, dep_version, 250)}
            with patch.object(companion_prs, "find_prs",
                              return_value=[{"repo": "other/dep", "found": True,
                                             "number": 9}]):
                result = companion_prs.combine(
                    "comments", "owner", "repo", 7, "feature/x", [("other", "dep")],
                    lambda o, r, n: listings[(o, r)])
            self.assertEqual(expected, result["listing_complete"], msg=dep_version)
            self.assertEqual([True, expected],
                             [p["listing_complete"] for p in result["prs"]])


if __name__ == "__main__":
    unittest.main()
