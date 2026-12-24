"""companion-sync.py restarts an owning pipeline for new review feedback.

The failure this pins: Copilot or the owner left review threads on a companion
pull request, nothing moved on the owning repository, so no review pass ever ran
and the owning pull request sat in ``ci: auto-review`` (then ``ci: stalled``)
until a fix job was launched by hand. With ``review_threads`` on, an unanswered
thread newer than the newest run is movement like a companion commit: it
restarts the validate run once per new comment, and its link is part of the
``sync=`` key. Uses the fakes of ``test_companion_sync.py``.
"""
import importlib.util
import os
import unittest

_HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "test_companion_sync", os.path.join(_HERE, "test_companion_sync.py"))
base = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(base)
sync = base.sync

CONFIG = dict(base.CONFIG, review_threads=True)


def waiting(link, at="2026-12-13T10:00:00Z"):
    """An unanswered thread whose latest comment is ``link`` at ``at``."""
    return {"url": link + "-root", "path": "A.java", "latest_url": link, "latest_at": at}


class ThreadOwner(base.FakeOwner):
    def __init__(self, *args, threads=(), **kwargs):
        super().__init__(*args, **kwargs)
        self.threads = list(threads)

    def unanswered_threads(self, branch, number=None):
        return self.threads


class ThreadCompanion(base.FakeCompanion):
    repo = base.COMPANION

    def __init__(self, threads=(), **kwargs):
        super().__init__(**kwargs)
        self.threads = threads

    def unanswered_threads(self, branch, number=None):
        return None if self.threads is None else list(self.threads)


def restart(owner, companion, config=CONFIG):
    return sync.restart(owner, {base.COMPANION: companion}, config,
                        log=lambda *a: None)


class CompanionThreadRestartTest(unittest.TestCase):

    def test_a_new_companion_thread_restarts_an_unmoved_pair(self):
        owner = ThreadOwner([base.pr()], runs=[base.run(11)],
                            statuses=[base.recorded("new1")])
        companion = ThreadCompanion([waiting("c#1")])
        summary = restart(owner, companion)
        self.assertEqual(["feature"], summary["restarted"])
        self.assertEqual([11], owner.reran)
        description = owner.set_statuses[0][3]
        self.assertEqual(sync.sync_key({}, [waiting("c#1")]), sync.marked_key(description))
        self.assertIn("1 new unanswered review thread", description)

    def test_a_new_owning_thread_restarts_too(self):
        owner = ThreadOwner([base.pr()], runs=[base.run(11)],
                            statuses=[base.recorded("new1")], threads=[waiting("o#1")])
        summary = restart(owner, ThreadCompanion([]))
        self.assertEqual(["feature"], summary["restarted"])

    def test_a_thread_older_than_the_newest_run_is_current(self):
        owner = ThreadOwner([base.pr()], runs=[base.run(11, started="2026-12-13T11:00:00Z")],
                            statuses=[base.recorded("new1")])
        summary = restart(owner, ThreadCompanion([waiting("c#1", "2026-12-13T10:00:00Z")]))
        self.assertEqual("current", base.reasons(summary)["feature"])
        self.assertEqual([], owner.reran)

    def test_the_same_thread_restarts_once(self):
        marker = base.status(sync.SYNC_STATUS,
                             sync.marker_description({}, [waiting("c#1")]),
                             created="2026-12-13T10:30:00Z")
        owner = ThreadOwner([base.pr()],
                            runs=[base.run(11, started="2026-12-13T09:00:00Z")],
                            statuses=[marker, base.recorded("new1")])
        # The validate run has not been re-run since the marker: still the old run,
        # but the key matches, so only a re-run (not a second status) is issued.
        summary = restart(owner, ThreadCompanion([waiting("c#1")]))
        self.assertEqual(["feature"], summary["restarted"])
        self.assertEqual([], owner.set_statuses)

        restarted = ThreadOwner([base.pr()],
                                runs=[base.run(11, started="2026-12-13T11:00:00Z")],
                                statuses=[marker, base.recorded("new1")])
        summary = restart(restarted, ThreadCompanion([waiting("c#1", "2026-12-13T10:00:00Z")]))
        self.assertEqual("current", base.reasons(summary)["feature"])

    def test_a_new_comment_on_the_same_thread_is_a_new_key(self):
        self.assertNotEqual(sync.sync_key({}, [waiting("c#1")]),
                            sync.sync_key({}, [waiting("c#2")]))
        self.assertEqual(sync.sync_key({base.COMPANION: "a"}),
                         sync.sync_key({base.COMPANION: "a"}, []))

    def test_unreadable_threads_restart_nothing(self):
        owner = ThreadOwner([base.pr()], runs=[base.run(11)],
                            statuses=[base.recorded("new1")])
        summary = restart(owner, ThreadCompanion(None))
        self.assertEqual("current", base.reasons(summary)["feature"])

    def test_threads_are_not_read_when_the_setting_is_off(self):
        owner = ThreadOwner([base.pr()], runs=[base.run(11)],
                            statuses=[base.recorded("new1")])
        summary = restart(owner, ThreadCompanion([waiting("c#1")]), base.CONFIG)
        self.assertEqual("current", base.reasons(summary)["feature"])


class RepositoryConstructorTest(unittest.TestCase):
    """``Repository`` keeps the inherited ``api`` argument and takes the
    any-reply switch only by keyword, so an API host is never read as the
    switch."""

    def test_defaults_to_the_public_api_with_the_switch_off(self):
        repository = sync.Repository("o/r", "t")
        self.assertEqual("https://api.github.com", repository.api)
        self.assertEqual("o/r", repository.repo)
        self.assertEqual("t", repository.token)
        self.assertIs(False, repository.accept_any_reply)

    def test_a_positional_api_is_the_host_not_the_switch(self):
        repository = sync.Repository("o/r", "t", "https://ghe.example/api/v3/")
        self.assertEqual("https://ghe.example/api/v3", repository.api)
        self.assertIs(False, repository.accept_any_reply)

    def test_api_and_switch_by_keyword(self):
        repository = sync.Repository("o/r", "t", api="https://ghe.example",
                                     accept_any_reply=True)
        self.assertEqual("https://ghe.example", repository.api)
        self.assertIs(True, repository.accept_any_reply)

    def test_the_switch_cannot_be_passed_positionally(self):
        with self.assertRaises(TypeError):
            sync.Repository("o/r", "t", "https://ghe.example", True)

    def test_thread_reads_apply_the_switch(self):
        seen = []
        original = sync.threads.read_unanswered
        sync.threads.read_unanswered = lambda *a: seen.append(a) or []
        try:
            for switch in (False, True):
                repository = sync.Repository("o/r", "t", accept_any_reply=switch)
                self.assertEqual([], repository.unanswered_threads("b", 7))
        finally:
            sync.threads.read_unanswered = original
        self.assertEqual([("o/r", 7, False), ("o/r", 7, True)],
                         [a[1:] for a in seen])


if __name__ == "__main__":
    unittest.main()
