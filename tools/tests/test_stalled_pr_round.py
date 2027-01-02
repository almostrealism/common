"""Guard: the stalled-pull-request round gathers its facts without an agent,
selects the right pull requests, never comments twice on an unchanged one, and
reaches an agent only when there is something to write.

The round is a built-in of the reusable ``qa-round.yaml`` (``prompt:
stalled-pr``) whose leads-script, ``tools/ci/stalled-pr-digest.py``, reads the
repository and prints a draft comment per stalled pull request; the agent writes
only each comment's last sentence. Three things are pinned here:

  - the digest, driven by a recorded-payload fake of the GitHub client: the
    selection rule (stalled for a day, or open for a week), the blockers it
    reports, the fingerprint that keeps an unchanged pull request from being
    commented on again, and an empty result when nothing qualifies;
  - ``qa-round.yaml``'s ``require-leads`` input, under which an empty or failed
    leads section creates no workstream and submits no job — run for real
    against the collect step's own shell;
  - the caller in ``master-agent-dispatch.yaml`` and the built-in template,
    rendered as a consuming repository renders it.
"""

import datetime
import importlib.util
import json
import os
import subprocess
import tempfile
import unittest
import urllib.error

import yaml

from test_master_agent_dispatch import _REPO_ROOT, _ON, _qa_jobs, _workflow
from test_post_merge_defect_sweep import render, submit_lints

_DIGEST = os.path.join(_REPO_ROOT, "tools", "ci", "stalled-pr-digest.py")
_QA_ROUND = os.path.join(_REPO_ROOT, ".github", "workflows", "qa-round.yaml")

_spec = importlib.util.spec_from_file_location("stalled_pr_digest", _DIGEST)
digest = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(digest)

NOW = datetime.datetime(2026, 12, 22, 12, 0, tzinfo=datetime.timezone.utc)


def _iso(moment):
    return moment.strftime("%Y-%m-%dT%H:%M:%SZ")


def _ago(**delta):
    return _iso(NOW - datetime.timedelta(**delta))


class FakeClient:
    """The GitHub reads the digest makes, answered from a dict keyed by the
    repository-relative path. A value that is an exception is raised, the way
    a refused or failed request surfaces."""

    repo = "example/consumer"

    def __init__(self, answers, threads=None):
        self.answers = answers
        self.threads = threads or {}
        self.paths = []

    def _answer(self, path):
        self.paths.append(path)
        value = self.answers.get(path)
        if isinstance(value, Exception):
            raise value
        if value is None:
            raise urllib.error.HTTPError(path, 404, "not found", {}, None)
        return value

    def get(self, path):
        return self._answer(path)

    def get_all(self, path, key=None):
        value = self._answer(path)
        return value.get(key, []) if key else value

    def graphql(self, query, variables):
        nodes = self.threads.get(variables["number"], [])
        return {"data": {"repository": {"pullRequest": {"reviewThreads": {
            "pageInfo": {"hasNextPage": False, "endCursor": None}, "nodes": nodes}}}}}


def _pr(number, created, head="sha%d", branch="feature/%d", labels=()):
    return {"number": number, "title": "Change %d" % number,
            "html_url": "https://github.com/example/consumer/pull/%d" % number,
            "created_at": created, "draft": False,
            "head": {"sha": head % number, "ref": branch % number,
                     "repo": {"full_name": "example/consumer"}},
            "labels": [{"name": name} for name in labels]}


def _waiting_thread():
    return {"isResolved": False,
            "comments": {"totalCount": 1, "nodes": [{
                "url": "https://github.com/example/consumer/pull/1#discussion_r9",
                "path": "src/a.py", "body": "This drops the last item.",
                "createdAt": _ago(days=2), "author": {"login": "reviewer"}}]},
            "latest": {"nodes": [{
                "url": "https://github.com/example/consumer/pull/1#discussion_r9",
                "body": "This drops the last item.", "createdAt": _ago(days=2)}]}}


def _stalled_repository(comments=None):
    """Three open pull requests: #1 stalled for 30 hours with every kind of
    blocker, #2 opened yesterday and not stalled, #3 open for ten days with
    nothing mechanical in its way."""
    stalled = _pr(1, _ago(days=3), labels=("ci: auto-review", "ci: stalled"))
    stalled.update(mergeable_state="dirty", mergeable=False)
    fresh = _pr(2, _ago(days=1), labels=("ci: validating",))
    old = _pr(3, _ago(days=10), labels=("ci: ready for review",))
    old.update(mergeable_state="clean", mergeable=True)
    answers = {
        "pulls?state=open": [stalled, fresh, old],
        "issues/1/events": [
            {"event": "labeled", "label": {"name": "ci: stalled"}, "created_at": _ago(days=3)},
            {"event": "unlabeled", "label": {"name": "ci: stalled"}, "created_at": _ago(days=2)},
            {"event": "labeled", "label": {"name": "ci: stalled"}, "created_at": _ago(hours=30)},
        ],
        "issues/2/events": [],
        "issues/3/events": [],
        "pulls/1": stalled,
        "pulls/3": old,
        "commits/sha1/check-runs": {"check_runs": [
            {"id": 1, "name": "build", "conclusion": "failure"},
            {"id": 2, "name": "build", "conclusion": "success"},
            {"id": 3, "name": "test (1)", "conclusion": "failure"},
            {"id": 4, "name": "lint", "conclusion": "success"},
        ]},
        "commits/sha3/check-runs": {"check_runs": []},
        "commits/sha1/statuses": [
            {"context": "remediation-outcome", "state": "failure",
             "description": "Clearing it needs owner action", "created_at": _ago(hours=20)},
            {"context": "dependent-repo", "state": "success", "created_at": _ago(days=3)},
        ],
        "commits/sha3/statuses": [],
        "pulls/1/commits": [
            {"sha": "aaaa1111aaaa", "parents": [{}],
             "commit": {"message": "Add the parser\n\nbody",
                        "committer": {"date": _ago(days=3)}}},
            {"sha": "bbbb2222bbbb", "parents": [{}, {}],
             "commit": {"message": "Merge master", "committer": {"date": _ago(days=1)}}},
        ],
        "pulls/3/commits": [
            {"sha": "cccc3333cccc", "parents": [{}],
             "commit": {"message": "Tidy", "committer": {"date": _ago(days=10)}}},
        ],
        "commits/aaaa1111aaaa": {"files": [{"filename": "src/parser.py"},
                                           {"filename": "README.md"}]},
        "commits/cccc3333cccc": {"files": [{"filename": "docs/a.md"}]},
        "branches": [{"name": "master", "commit": {"sha": "m"}},
                     {"name": "rescue/job-1", "commit": {"sha": "r1"}},
                     {"name": "rescue/job-2", "commit": {"sha": "r2"}}],
        "compare/sha1...r1": {"status": "diverged",
                              "merge_base_commit": {"sha": "aaaa1111aaaa"}},
        "compare/sha1...r2": {"status": "diverged",
                              "merge_base_commit": {"sha": "elsewhere"}},
        "compare/sha3...r1": {"status": "diverged", "merge_base_commit": {"sha": "m"}},
        "compare/sha3...r2": {"status": "diverged", "merge_base_commit": {"sha": "m"}},
        "issues/1/comments": comments or [],
        "issues/3/comments": [],
    }
    return FakeClient(answers, threads={1: [_waiting_thread()]})


class SelectionRuleTests(unittest.TestCase):
    """Stalled for a day, or open for a week — and nothing else."""

    def _labelled(self, hours):
        return [{"event": "labeled", "label": {"name": "ci: stalled"},
                 "created_at": _ago(hours=hours)}]

    def test_a_pull_request_stalled_for_a_day_is_selected(self):
        since = digest.stalled_since(self._labelled(24))
        reason = digest.selection_reason(_pr(1, _ago(days=2)), since, NOW)
        self.assertEqual('labelled "ci: stalled" for 24 hours', reason)

    def test_a_pull_request_stalled_for_less_than_a_day_is_not(self):
        since = digest.stalled_since(self._labelled(23))
        self.assertIsNone(digest.selection_reason(_pr(1, _ago(days=2)), since, NOW))

    def test_a_pull_request_open_for_a_week_is_selected_without_the_label(self):
        self.assertEqual("open for 7 days",
                         digest.selection_reason(_pr(1, _ago(days=7)), None, NOW))
        self.assertIsNone(digest.selection_reason(_pr(1, _ago(days=6, hours=23)), None, NOW))

    def test_both_reasons_are_named_when_both_hold(self):
        since = digest.stalled_since(self._labelled(48))
        reason = digest.selection_reason(_pr(1, _ago(days=9)), since, NOW)
        self.assertIn("48 hours", reason)
        self.assertIn("open for 9 days", reason)

    def test_the_stalled_period_restarts_when_the_label_returns(self):
        events = [
            {"event": "labeled", "label": {"name": "ci: stalled"}, "created_at": _ago(days=5)},
            {"event": "unlabeled", "label": {"name": "ci: stalled"}, "created_at": _ago(days=4)},
            {"event": "labeled", "label": {"name": "ci: other"}, "created_at": _ago(days=4)},
            {"event": "labeled", "label": {"name": "ci: stalled"}, "created_at": _ago(hours=3)},
        ]
        self.assertEqual(NOW - datetime.timedelta(hours=3), digest.stalled_since(events))

    def test_a_label_that_was_removed_is_not_stalled(self):
        events = self._labelled(48) + [
            {"event": "unlabeled", "label": {"name": "ci: stalled"}, "created_at": _ago(hours=1)}]
        self.assertIsNone(digest.stalled_since(events))


class DigestTests(unittest.TestCase):
    """The leads section, read from a recorded repository."""

    def test_it_reports_every_blocker_of_a_stalled_pull_request(self):
        text = digest.collect(_stalled_repository(), NOW)
        section = text.split("## #1")[1]
        for phrase in ("Merge conflict with the base branch.",
                       "Failing checks on the head commit: test (1) (failure).",
                       "1 unanswered review thread(s): "
                       "https://github.com/example/consumer/pull/1#discussion_r9",
                       "A companion of an owning pull request in another repository",
                       "The last remediation agent stopped without a commit: "
                       "Clearing it needs owner action",
                       "Unmerged work on rescue branch(es): rescue/job-1.",
                       "CI status labels: ci: auto-review, ci: stalled.",
                       'Selected because: labelled "ci: stalled" for 30 hours',
                       "aaaa1111aa", "Add the parser (README.md, src/)",
                       "bbbb2222bb", "Merge master (a merge)",
                       digest.DECISION_PLACEHOLDER):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, section)
        self.assertNotIn("build (failure)", section,
                         "a check whose newest run passed is not failing")
        self.assertNotIn("rescue/job-2", section,
                         "a rescue branch off another line of history is not this PR's")

    def test_only_the_selected_pull_requests_are_reported_oldest_first(self):
        text = digest.collect(_stalled_repository(), NOW)
        self.assertIn("## #3 Change 3", text)
        self.assertNotIn("## #2", text)
        self.assertLess(text.index("## #3"), text.index("## #1"))
        self.assertIn("Nothing mechanical blocks it", text.split("## #3")[1].split("## #1")[0])

    def test_an_unchanged_pull_request_is_not_commented_on_again(self):
        client = _stalled_repository()
        first = digest.collect(client, NOW)
        mark = first.split("## #1")[1].split("Fingerprint: ")[1].split("\n")[0]
        later = NOW + datetime.timedelta(hours=6)
        again = digest.collect(_stalled_repository(comments=[
            {"body": digest.MARKER_FORMAT % mark + "\nOld comment"}]), later)
        self.assertNotIn("## #1", again)
        self.assertIn("Left out because their last comment already describes "
                      "their current state: #1.", again)

    def test_a_changed_pull_request_gets_a_new_fingerprint(self):
        facts = {"head_sha": "a", "labels": ["ci: stalled"], "unanswered_threads": []}
        moved = dict(facts, head_sha="b")
        answered = dict(facts, unanswered_threads=None)
        self.assertEqual(digest.fingerprint(facts), digest.fingerprint(dict(facts)))
        self.assertNotEqual(digest.fingerprint(facts), digest.fingerprint(moved))
        self.assertNotEqual(digest.fingerprint(facts), digest.fingerprint(answered))

    def test_a_section_becoming_readable_changes_the_fingerprint(self):
        """A comment that reported unreadable statuses or a truncated rescue
        list is stale once that changes, even when every other fact agrees."""
        facts = {"head_sha": "a", "labels": [], "unanswered_threads": [],
                 "statuses_unreadable": True, "companion": False, "capped": False,
                 "verdict": None, "rescues": [], "rescues_truncated": False}
        readable = dict(facts, statuses_unreadable=False)
        truncated = dict(facts, rescues_truncated=True)
        self.assertNotEqual(digest.fingerprint(facts), digest.fingerprint(readable))
        self.assertNotEqual(digest.fingerprint(facts), digest.fingerprint(truncated))

    def test_nothing_is_printed_when_no_pull_request_qualifies(self):
        client = FakeClient({"pulls?state=open": [_pr(2, _ago(days=1))],
                             "issues/2/events": []})
        self.assertEqual("", digest.collect(client, NOW))

    def test_an_unreadable_section_is_reported_not_omitted(self):
        client = _stalled_repository()
        client.answers["commits/sha1/check-runs"] = urllib.error.HTTPError(
            "check-runs", 403, "forbidden", {}, None)
        client.answers["commits/sha1/statuses"] = urllib.error.HTTPError(
            "statuses", 403, "forbidden", {}, None)
        section = digest.collect(client, NOW).split("## #1")[1]
        self.assertIn("Checks on the head commit could not be read.", section)
        self.assertIn("Commit statuses could not be read", section)

    def test_the_run_is_bounded_and_says_what_it_left(self):
        text = digest.collect(_stalled_repository(), NOW, limit=1)
        self.assertIn("## #3", text)
        self.assertNotIn("## #1", text)
        self.assertIn("over the limit of", text)
        self.assertIn("#1", text.split("over the limit of")[1].split("\n")[0])

    def test_free_text_cannot_smuggle_a_placeholder_into_the_prompt(self):
        """The prompt builder refuses a prompt with a surviving ${...}; a pull
        request title is free text."""
        client = _stalled_repository()
        client.answers["pulls?state=open"][2]["title"] = "Use ${HOME} in paths"
        self.assertNotIn("${", digest.collect(client, NOW))


class RequireLeadsTests(unittest.TestCase):
    """qa-round.yaml submits a require-leads round only when its leads exist."""

    def setUp(self):
        with open(_QA_ROUND) as f:
            self.workflow = yaml.safe_load(f)
        self.inputs = self.workflow[_ON]["workflow_call"]["inputs"]
        self.steps = next(iter(self.workflow["jobs"].values()))["steps"]

    def _step(self, name):
        return next(s for s in self.steps if s["name"] == name)

    def test_the_input_defaults_to_the_existing_behaviour(self):
        self.assertEqual("false", self.inputs["require-leads"]["default"])
        self.assertIn("stalled-pr", self.inputs["prompt"]["description"])
        self.assertIn("post-merge-sweep", self.inputs["prompt"]["description"])

    def test_no_prompt_workstream_or_job_without_leads(self):
        clause = "(inputs.require-leads != 'true' || steps.leads.outputs.found == 'true')"
        for name in ("Build the round's prompt", "Register workstream",
                     "Submit the round's agent job"):
            with self.subTest(step=name):
                self.assertIn(clause, self._step(name)["if"])
        self.assertEqual("leads", self._step("Collect the round's leads")["id"])

    def _collect(self, script_body):
        """Runs the collect step's shell with a stand-in leads-script and
        returns what it wrote to GITHUB_OUTPUT."""
        step = self._step("Collect the round's leads")
        with tempfile.TemporaryDirectory() as tmp:
            os.makedirs(os.path.join(tmp, "framework", "tools"))
            with open(os.path.join(tmp, "framework", "tools", "leads.py"), "w") as f:
                f.write(script_body)
            output = os.path.join(tmp, "output")
            env = dict(os.environ, FRAMEWORK=os.path.join(tmp, "framework"),
                       LEADS_SCRIPT="tools/leads.py", GITHUB_OUTPUT=output)
            run = step["run"].replace("${{ runner.temp }}", tmp)
            result = subprocess.run(["bash", "-e", "-c", run], env=env,
                                    capture_output=True, text=True, timeout=60)
            self.assertEqual(0, result.returncode, result.stderr)
            with open(output) as f:
                return f.read()

    def test_a_script_that_prints_leads_marks_them_found(self):
        self.assertIn("found=true", self._collect("print('## #1')\n"))

    def test_a_script_that_prints_nothing_marks_none_found(self):
        self.assertIn("found=false", self._collect("pass\n"))

    def test_a_failed_script_marks_none_found(self):
        self.assertIn("found=false", self._collect("raise SystemExit(1)\n"))


class StalledPrCallerTests(unittest.TestCase):
    """The caller in master-agent-dispatch.yaml and the template it renders."""

    def setUp(self):
        self.workflow = _workflow()
        self.caller = self.workflow["jobs"]["stalled-pr"]
        self.job = _qa_jobs(self.workflow)["stalled-pr"]

    def test_it_is_a_thin_qa_round_caller_under_the_shared_limit(self):
        self.assertEqual("./.github/workflows/qa-round.yaml", self.caller["uses"])
        self.assertEqual("qa/stalled-pr-", self.job["env"]["BRANCH_PREFIX"])
        self.assertEqual(14, self.caller["with"]["max-open-prs"])
        self.assertIn("stalled-pr",
                      self.workflow[_ON]["workflow_dispatch"]["inputs"]["agent"]["options"])
        self.assertIn("ignore_interval_stalled_pr",
                      self.workflow[_ON]["workflow_dispatch"]["inputs"])

    def test_its_leads_come_from_the_digest_and_gate_the_job(self):
        with_ = self.caller["with"]
        self.assertEqual("stalled-pr", with_["prompt"])
        self.assertEqual("tools/ci/stalled-pr-digest.py", with_["leads-script"])
        self.assertTrue(os.path.isfile(os.path.join(_REPO_ROOT, with_["leads-script"])))
        self.assertEqual("true", with_["require-leads"])
        self.assertEqual({"TRACKER_PROJECT": "Common"}, json.loads(with_["template-vars"]))

    def test_it_grants_the_reads_the_digest_needs_and_no_tracker_role(self):
        permissions = self.caller["permissions"]
        self.assertEqual("read", permissions["checks"])
        self.assertEqual("read", permissions["statuses"])
        self.assertNotIn("tracker-capabilities", self.caller["with"])
        submit = next(s for s in self.job["steps"]
                      if "submit-agent-job.sh" in s.get("run", ""))
        self.assertEqual("false", submit["env"].get("ENFORCE_CHANGES", "false"))


class StalledPrPromptTests(unittest.TestCase):
    """The built-in template, rendered with a digest the way the round is."""

    @classmethod
    def setUpClass(cls):
        leads = digest.collect(_stalled_repository(), NOW)
        cls.result, cls.text = render("stalled-pr", {"TRACKER_PROJECT": "Example"},
                                      interval="1", leads=leads)

    def test_it_renders_the_digest_as_quoted_data(self):
        self.assertEqual(0, self.result.returncode, self.result.stderr)
        self.assertNotIn("${", self.text)
        self.assertIn("> ## #1 Change 1", self.text)
        self.assertIn("Tracker project: Example", self.text)

    def test_the_agent_writes_only_the_decision(self):
        for phrase in ("Replace `DECISION` with a single sentence",
                       "one decision", "Change nothing else in the draft",
                       "keep the hidden marker line"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)

    def test_posting_is_marked_as_waiting_on_a_tool(self):
        for phrase in ("**This step is waiting on that tool.**",
                       "not as a reply inside a review thread",
                       "not by rewriting its description", "not through `gh`",
                       "send_message"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)

    def test_it_never_comments_twice_or_changes_files(self):
        for phrase in ("for its fingerprint", "tag `stalled-pr`",
                       "This round changes no files and pushes nothing",
                       "`incident_report` tool", "Recording writes no file",
                       "never write a file for it"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)

    def test_a_caller_that_names_no_tracker_project_fails_the_build(self):
        result, _ = render("stalled-pr", {}, interval="1")
        self.assertNotEqual(0, result.returncode)

    def test_it_passes_the_submit_prompt_lints(self):
        self.assertEqual([], submit_lints(self.text))


if __name__ == "__main__":
    unittest.main()
