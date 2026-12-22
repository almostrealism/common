"""The pull request labeller's readings for a draft pull request.

A draft is a plan awaiting the owner's approval: the planning jobs open their
pull requests as drafts and the implementation is launched only when the owner
marks one ready for review. Its validate and test runs passing therefore must
never read as ``ci: ready for review``; it reads ``ci: ready to launch`` when
approving it would launch an implementation here, and ``ci: awaiting approval``
otherwise. Kept out of ``test_pr_status_labels.py`` because that file is near
the line cap; it loads the same module the same way.
"""
import contextlib
import importlib.util
import io
import os
import tempfile
import unittest
from unittest import mock

ROOT = os.path.abspath(os.path.join(os.path.dirname(__file__), "..", ".."))
_spec = importlib.util.spec_from_file_location(
    "pr_status_labels", os.path.join(ROOT, "tools", "ci", "pr-status-labels.py"))
labels = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(labels)


class FakeClient:
    """Answers ``get`` from (path prefix, payload) routes, longest prefix
    first, and records every write ``send`` makes."""

    def __init__(self, routes, repo="owner/repo"):
        self.routes = sorted(routes, key=lambda route: -len(route[0]))
        self.repo = repo
        self.sent = []

    def get(self, path):
        for prefix, payload in self.routes:
            if path.startswith(prefix):
                return payload(path) if callable(payload) else payload
        raise KeyError(path)

    def get_all(self, path, key=None):
        payload = self.get(path)
        return payload.get(key, []) if key else payload

    def graphql(self, query, variables):
        """No review thread is waiting (test_pr_status_labels_threads.py covers some)."""
        return {"data": {"repository": {"pullRequest": {"reviewThreads": {
            "pageInfo": {"hasNextPage": False}, "nodes": []}}}}}

    def send(self, method, path, body=None):
        self.sent.append((method, path, body))


def pull_request(draft, ref="project/plan-x"):
    """A pull request detail of this repository, targeting its default branch."""
    return {"number": 7, "draft": draft, "mergeable_state": "clean",
            "title": "Plan", "labels": [],
            "base": {"ref": "master", "repo": {"default_branch": "master"}},
            "head": {"ref": ref, "sha": "abc",
                     "repo": {"full_name": "owner/repo"}}}


def passing_client(detail, files, conclusion="success"):
    """A client whose pull request's validate and test runs both passed, or
    both concluded ``conclusion`` when it is given."""
    return FakeClient([
        ("pulls?state=open", [detail]),
        ("pulls/7/files", files),
        ("pulls/7", detail),
        ("actions/workflows/", {"workflow_runs": [{
            "id": 1, "event": "deployment", "status": "completed",
            "conclusion": conclusion, "run_attempt": 1,
            "head_branch": detail["head"]["ref"],
            "created_at": "2026-12-15T00:00:00Z",
            "run_started_at": "2026-12-15T00:01:00Z",
            "updated_at": "2026-12-15T00:30:00Z"}]}),
        ("commits/abc/check-runs", {"check_runs": [
            {"id": 1, "name": "All Checks", "conclusion": conclusion},
            {"id": 2, "name": "Test Checks", "conclusion": conclusion}]}),
        ("actions/runs/", {"jobs": []}),
        ("commits/abc/statuses", []),
        ("labels", [{"name": name} for name in labels.LABELS]),
    ])


def run_main(client):
    """Run ``main`` (labels applied through ``client``) and return its stdout."""
    handle = tempfile.NamedTemporaryFile("w+", suffix=".md", delete=False)
    handle.close()
    env = {"REPO": "owner/repo", "GH_TOKEN": "", "GITHUB_STEP_SUMMARY": handle.name}
    out = io.StringIO()
    try:
        with mock.patch.object(labels, "StatusClient", lambda *a, **k: client), \
                mock.patch.dict(os.environ, env), contextlib.redirect_stdout(out):
            labels.main([])
    finally:
        os.unlink(handle.name)
    return out.getvalue()


def added(client):
    """The labels ``main`` added to pull request 7."""
    return [name for method, path, body in client.sent
            if method == "POST" and path == "issues/7/labels"
            for name in body["labels"]]


class DraftWantedLabelsTest(unittest.TestCase):
    """The composition rule in ``wanted_labels``."""

    def test_a_draft_is_never_ready_for_review(self):
        for stage in labels.LABELS:
            for stalled in (False, True):
                for ready in (False, True):
                    for plan in (False, True):
                        wanted = labels.wanted_labels(stage, stalled, ready, plan,
                                                      draft=True)
                        self.assertNotIn(labels.READY, wanted,
                                         (stage, stalled, ready, plan))

    def test_a_launchable_draft_plan_reads_ready_to_launch(self):
        self.assertEqual(
            labels.wanted_labels(labels.READY, False, True, True, draft=True),
            {labels.READY_TO_LAUNCH})

    def test_any_other_passing_draft_reads_awaiting_approval(self):
        self.assertEqual(
            labels.wanted_labels(labels.READY, False, False, False, draft=True),
            {labels.AWAITING_APPROVAL})

    def test_an_unlaunchable_plan_only_draft_reads_awaiting_approval(self):
        # Plan-only, but not launchable here (a fork, or a base that is not
        # the default branch): still a draft awaiting approval, not a failure.
        self.assertEqual(
            labels.wanted_labels(labels.READY, False, False, True, draft=True),
            {labels.AWAITING_APPROVAL})
        self.assertEqual(
            labels.wanted_labels(labels.READY, True, False, True, draft=True),
            {labels.AWAITING_APPROVAL, labels.STALLED})

    def test_a_plan_only_pr_off_draft_still_needs_attention(self):
        self.assertEqual(
            labels.wanted_labels(labels.READY, False, False, True, draft=False),
            {labels.NEEDS_ATTENTION})

    def test_marking_the_draft_ready_returns_ready_for_review(self):
        add, remove = labels.label_changes(
            [labels.AWAITING_APPROVAL], labels.READY, False, draft=False)
        self.assertEqual((add, remove), ([labels.READY], [labels.AWAITING_APPROVAL]))

    def test_an_unreported_draft_flag_is_never_ready_for_review(self):
        for draft in (None, "false", 0, 1, [], {}):
            for ready in (False, True):
                for plan in (False, True):
                    self.assertEqual(
                        labels.wanted_labels(labels.READY, False, ready, plan,
                                             draft=draft),
                        {labels.NEEDS_ATTENTION}, (draft, ready, plan))

    def test_an_unreported_draft_flag_keeps_other_stages(self):
        for stage in labels.IN_PROGRESS | {labels.NEEDS_ATTENTION}:
            self.assertEqual(labels.wanted_labels(stage, False, False, draft=None),
                             {stage})

    def test_a_draft_in_progress_keeps_its_stage(self):
        for stage in labels.IN_PROGRESS:
            self.assertEqual(labels.wanted_labels(stage, False, False, draft=True),
                             {stage})

    def test_awaiting_approval_is_settled_and_never_stalls(self):
        self.assertNotIn(labels.AWAITING_APPROVAL, labels.IN_PROGRESS)
        self.assertIsNone(labels.LABELS[labels.AWAITING_APPROVAL][2])


class LabelDescriptionTest(unittest.TestCase):
    """Every label says what is true and what to do next."""

    def test_every_description_names_the_next_action(self):
        for name, (_, description, _) in labels.LABELS.items():
            self.assertIn("Next:", description, name)

    def test_every_description_fits_githubs_limit(self):
        for name, (_, description, _) in labels.LABELS.items():
            self.assertLessEqual(len(description), 100, name)

    def test_the_draft_labels_say_not_ready_to_merge(self):
        for name in (labels.READY_TO_LAUNCH, labels.AWAITING_APPROVAL):
            self.assertIn("not ready to merge", labels.LABELS[name][1])

    def test_a_drifted_description_is_brought_back(self):
        listing = [{"name": name, "color": colour, "description": description}
                   for name, (colour, description, _) in labels.LABELS.items()]
        listing[0] = dict(listing[0], description="an old description")
        client = FakeClient([("labels", listing)])
        labels.ensure_labels(client)
        name, (colour, description, _) = next(iter(labels.LABELS.items()))
        self.assertEqual(client.sent, [
            ("PATCH", "labels/" + labels.urllib.parse.quote(name),
             {"color": colour, "description": description})])

    def test_labels_already_current_are_left_alone(self):
        listing = [{"name": name, "color": colour, "description": description}
                   for name, (colour, description, _) in labels.LABELS.items()]
        client = FakeClient([("labels", listing)])
        labels.ensure_labels(client)
        self.assertEqual(client.sent, [])


class DraftMainTest(unittest.TestCase):
    """``main`` end to end: what a passing draft is labelled."""

    def test_a_passing_draft_plan_is_ready_to_launch_not_ready_for_review(self):
        client = passing_client(pull_request(draft=True),
                                [{"filename": "docs/plans/PLAN-x.md",
                                  "status": "added"}])
        stdout = run_main(client)
        self.assertEqual(added(client), [labels.READY_TO_LAUNCH])
        self.assertNotIn(labels.READY, stdout)

    def test_a_passing_draft_with_code_is_awaiting_approval(self):
        client = passing_client(pull_request(draft=True),
                                [{"filename": "src/Foo.java", "status": "added"}])
        stdout = run_main(client)
        self.assertEqual(added(client), [labels.AWAITING_APPROVAL])
        self.assertNotIn(labels.READY, stdout)

    def test_the_same_pull_request_off_draft_is_ready_for_review(self):
        client = passing_client(pull_request(draft=False),
                                [{"filename": "src/Foo.java", "status": "added"}])
        run_main(client)
        self.assertEqual(added(client), [labels.READY])

    def test_a_pull_request_without_a_draft_flag_needs_attention(self):
        for draft in (None, "false"):
            detail = pull_request(draft=draft)
            if draft is None:
                del detail["draft"]
            client = passing_client(detail,
                                    [{"filename": "src/Foo.java", "status": "added"}])
            stdout = run_main(client)
            self.assertEqual(added(client), [labels.NEEDS_ATTENTION], draft)
            self.assertIn("did not report whether the PR is a draft", stdout)

    def test_a_failing_plan_with_a_malformed_draft_flag_is_not_ready_to_launch(self):
        for draft in (None, "false", "true", 1):
            detail = pull_request(draft=draft)
            if draft is None:
                del detail["draft"]
            client = passing_client(detail,
                                    [{"filename": "docs/plans/PLAN-x.md",
                                      "status": "added"}], conclusion="failure")
            run_main(client)
            self.assertEqual(added(client), [labels.NEEDS_ATTENTION], draft)

    def test_a_failing_draft_plan_is_still_ready_to_launch(self):
        client = passing_client(pull_request(draft=True),
                                [{"filename": "docs/plans/PLAN-x.md",
                                  "status": "added"}], conclusion="failure")
        run_main(client)
        self.assertEqual(sorted(added(client)),
                         sorted([labels.NEEDS_ATTENTION, labels.READY_TO_LAUNCH]))


class DraftPlanPrTest(unittest.TestCase):
    """``draft_plan_pr`` and ``ready_to_launch`` confirm a draft only from
    ``draft is True``."""

    PLAN = [{"filename": "docs/plans/PLAN-x.md", "status": "added"}]

    def test_a_confirmed_draft_plan_is_ready_to_launch(self):
        detail = pull_request(draft=True)
        self.assertTrue(labels.draft_plan_pr(detail, "owner/repo"))
        self.assertTrue(labels.ready_to_launch(
            {"pr": detail, "files": self.PLAN}, "owner/repo"))

    def test_a_malformed_draft_flag_is_never_a_draft_plan(self):
        for draft in ("false", "true", 1, [True], {"draft": True}):
            detail = pull_request(draft=draft)
            self.assertFalse(labels.draft_plan_pr(detail, "owner/repo"), draft)
            self.assertFalse(labels.ready_to_launch(
                {"pr": detail, "files": self.PLAN}, "owner/repo"), draft)

    def test_a_missing_or_false_draft_flag_is_never_a_draft_plan(self):
        missing = pull_request(draft=None)
        del missing["draft"]
        for detail in (missing, pull_request(draft=None), pull_request(draft=False)):
            self.assertFalse(labels.draft_plan_pr(detail, "owner/repo"))
            self.assertFalse(labels.ready_to_launch(
                {"pr": detail, "files": self.PLAN}, "owner/repo"))


if __name__ == "__main__":
    unittest.main()
