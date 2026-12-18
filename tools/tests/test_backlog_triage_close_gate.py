"""Guard: backlog triage closes a task only behind its evidence gate.

The backlog-triage round (``tools/ci/prompts/backlog-triage.txt``) may close a
tracker task it judges already fixed, which no other round may do. These tests
render the prompt exactly as ``qa-round.yaml`` does and pin each condition of
that authority: the fixing commit verified in its code and still standing on
master, a master run in which every named test passed in every job and shard
that ran it, a dated closing note, the evidence re-checked against the task as
it reads just before the close, named tests found in the task's artifacts as
well as its text, and no re-closing of a reopened task, judged by the tracker's
undeletable `first_closed_at` record.
"""

import os
import shutil
import sys
import tempfile
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from test_prompt_builders import _read, render_backlog_triage  # noqa: E402


class BacklogTriageCloseGateTests(unittest.TestCase):
    """Renders the backlog-triage prompt in a throwaway directory."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp(prefix="backlog-triage-test-")
        self.output = os.path.join(self.tmp, "agent-prompt.txt")

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _render_backlog_triage(self, interval):
        """Renders the prompt into this test's output file."""
        return render_backlog_triage(self.output, interval)

    def test_backlog_triage_closes_only_behind_the_evidence_gate(self):
        """The round may close an already-fixed task only when it cites the
        fixing commit on master, verified by reading the code rather than
        matching a title, and, for a task naming a test, a master run at or
        after the fixing commit in which that test ran and passed. Rendered as
        qa-round.yaml renders it, the prompt must state each gate against the
        substituted base branch,
        record the closure in a dated note written in the same
        `tracker_update_task` call, and refuse every other kind of closure."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        self.assertIn("## Closing an already-fixed task", text)
        for phrase in ("git merge-base --is-ancestor <sha> origin/master",
                       "read the code at that commit",
                       "A commit whose title or message matches the task is not evidence on its own",
                       "Listing the later commits is not that check",
                       "git diff <sha> origin/master -- <paths the fix changed>",
                       "git log <sha>..origin/master -- <paths>",
                       "a revert, a partial revert or a rewrite of the fixed code all count",
                       "a master run that includes the fix, in which that test passed",
                       "`analysis.yaml` and branch `master`",
                       "git merge-base --is-ancestor <fixing sha> <run's head sha>",
                       "is the fixing commit or a descendant of it",
                       "A run at the fixing commit itself qualifies",
                       "A run whose head precedes the fix",
                       "`github_job_logs`", "A green run is not enough by itself",
                       "no failure, error or skip",
                       "When the task names a whole Java test class or a Python test file, every test in it must appear so",
                       "Closed by backlog triage: <date>. Fixed by <full SHA>",
                       "date -u +%Y-%m-%d", "sets `status` to `closed`",
                       "followed by the task's existing description, unchanged",
                       "anyone who disagrees reopens the task",
                       "a person reopened it"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)

    def test_backlog_triage_holds_python_tests_to_the_run_gate(self):
        """This repository's master workflow runs Python suites as well as
        Java ones, so a task naming a Python test — a test file, a pytest node
        id, a unittest id or a `test_*` function — must face the same run gate
        as a `Class#method`. Otherwise such a task could be closed with no
        master run showing its test passed."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        for phrase in ("names a Java test class or a `Class#method`, or a Python test",
                       "a pytest node id (`path/test_x.py::test_name`)",
                       "a unittest id (`module.Class.test_name`",
                       "or a `test_*` function",
                       "Python tests are held to this gate exactly as Java tests are",
                       "a Python test that no job of that workflow runs can never pass this gate",
                       "its own `ok`/`PASSED` line"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)
        gate = text[text.index("## Closing an already-fixed task"):
                    text.index("3. **A closing note on the task")]
        self.assertIn("pytest node id", gate)
        self.assertNotIn("names a test class or a `Class#method`. For such", text)

    def test_backlog_triage_never_recloses_a_task_a_person_reopened(self):
        """The record of an automated closure must survive a person editing the
        description, and a reopen made after the round first read the task must
        win. The prompt therefore re-reads the task and its artifacts just
        before closing, repeats the closing note as a `comment` artifact, and
        treats a note found in either place on an open task as a person's
        reopen, not as a candidate to close again."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        for phrase in ("Immediately before closing, read the task again with `tracker_get_task`",
                       "its artifacts with `tracker_list_artifacts`",
                       "close it only if it is still open",
                       "anything a person did since you first read it wins",
                       "record the same note as a `comment` artifact with `tracker_add_artifact`",
                       "its description contains a \"Closed by backlog triage:\" line anywhere, or any of its artifacts does"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)
        self.assertNotIn("already begins with a \"Closed by backlog triage:\" line", text)
        self.assertNotIn("the artifact keeps a record of the closure on the task that the reopen check can still find", text)
        self.assertLess(text.index("Immediately before closing"),
                        text.index("Close the task with one `tracker_update_task` call"))

    def test_backlog_triage_closes_nothing_else_and_reports_every_closure(self):
        """Beyond the evidence gate the round still closes nothing — not a
        stale-looking task, not a duplicate — never declines a task and never
        promotes a non-blocking one, and an unsure candidate stays listed. Its
        summary opens with every closure and the evidence behind it, and the
        gate section sits between the numbered steps that refer to it and the
        limits that stay with a person."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        for phrase in ("Nothing else is closed by this round",
                       "looks stale, abandoned, superseded",
                       "Duplicates are folded as step 1 describes, never closed",
                       "never close a task because it looks stale",
                       "do not decline any task",
                       "do not move a non-master-blocking task to `ready`",
                       "the task stays open and goes on the shortlist",
                       "Report every closure",
                       "never summarize closures as a count",
                       "no tasks closed",
                       "the master run's URL and every job in which it passed"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)
        self.assertNotIn("Do not close them yourself", text)
        self.assertLess(text.index("Report every closure"),
                        text.index("## Closing an already-fixed task"))
        self.assertLess(text.index("## Closing an already-fixed task"),
                        text.index("## What stays with a person"))

    def test_backlog_triage_checks_every_job_and_shard_that_runs_a_test(self):
        """A lane can shard one class across several matrix jobs, so the run
        gate must read every job and shard that runs the named tests rather
        than one job, must fail on a failure in any of them, and the closing
        note must name every job in which the test passed."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        for phrase in ("find every job that runs the test",
                       "read each such job's log with `github_job_logs`",
                       "sharded across several matrix jobs, and one lane's job",
                       "every shard included, until each test is accounted for",
                       "a test you cannot find as passed in some job",
                       "a test that failed or errored in any job that ran it",
                       "jobs <every job name in which it passed>"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)
        self.assertNotIn("find the job that runs the test", text)
        self.assertNotIn(", job <job name>.", text)

    def test_backlog_triage_closing_note_names_every_test(self):
        """A task can name several tests, and gate 2 checks each of them, so
        the closing note's single test sentence must repeat once per named test
        on the same first line; otherwise the note records the evidence for
        only one test and the closure is not reviewable for the rest."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        self.assertIn("When the task names several tests, write one test sentence "
                      "for each, still on that first line", text)
        self.assertLess(text.index("Closed by backlog triage: <date>. Fixed by"),
                        text.index("write one test sentence for each"))
        self.assertLess(text.index("write one test sentence for each"),
                        text.index("record the same note as a `comment` artifact"))

    def test_backlog_triage_revalidates_evidence_against_the_task_as_reread(self):
        """Evidence gathered against the task's first read does not cover a
        requirement or test a person added since. The re-read just before
        closing must send the round back through gates 1 and 2 for the
        current scope, and must come before the closing update."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        for phrase in ("Your evidence was gathered against the task as you first read it",
                       "a new requirement, a newly named test",
                       "run gates 1 and 2 again against what you just read",
                       "write the closing note for that current scope, or leave the task open"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)
        self.assertLess(text.index("run gates 1 and 2 again"),
                        text.index("Close the task with one `tracker_update_task` call"))

    def test_backlog_triage_finds_tests_named_in_artifacts(self):
        """A person often names the failing test in an artifact added after
        filing, and gate 3's scope-change rule re-runs gate 2 for a newly named
        test. Gate 2's named-test detection must therefore read the artifacts,
        or a task whose only named test sits in an artifact would close with no
        passing master run."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        gate = text[text.index("2. **For a task that names a test"):
                    text.index("3. **A closing note on the task")]
        for phrase in ("A task names a test when its title, its description or any of its artifacts names",
                       "read the task's artifacts with `tracker_list_artifacts` before deciding whether it names a test",
                       "a test named only in a `comment` or `reference` artifact is held to this gate",
                       "never treated as naming no test until you have read them all"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, gate)
        self.assertNotIn("A task names a test when its title or description names", text)
        self.assertIn("a newly named test", text)

    def test_backlog_triage_reopen_check_rests_on_an_undeletable_record(self):
        """The description can be edited and artifacts deleted
        (`tracker_delete_artifact`), so a reopen guard built only on them can
        be erased and the task closed again. The guard must read the tracker's
        `first_closed_at`, which no tracker call can clear, re-read just before
        closing, and close nothing when the tracker lacks that field."""
        result = self._render_backlog_triage("1")
        self.assertEqual(0, result.returncode, result.stderr)
        text = " ".join(_read(self.output).split())
        for phrase in ("Do not close a task that has been closed before and is open again",
                       "records a task's first closure in the `first_closed_at` field",
                       "no tracker call can clear or change it",
                       "an open task whose `first_closed_at` is set was closed before, whoever closed it",
                       "That field is the reopen check",
                       "The description and the artifacts cannot be the check",
                       "(`tracker_delete_artifact`)",
                       "has no `first_closed_at` field at all",
                       "close nothing this round and say so in your summary"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)
        self.assertLess(text.index("Immediately before closing"),
                        text.index("That field is the reopen check"))
        self.assertNotIn("Do not close a task that was closed by this round before", text)

    def test_tracker_records_first_closure_permanently(self):
        """The field the reopen check reads must exist in the tracker schema,
        be returned on every task record and be protected by a trigger that
        refuses any change once set."""
        root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        tracker = os.path.join(root, "tracker")
        migrate_src = _read(os.path.join(tracker, "migrate.py"))
        store_src = _read(os.path.join(tracker, "store.py"))
        self.assertIn("ADD COLUMN first_closed_at", migrate_src)
        self.assertIn("tasks_first_closed_immutable", migrate_src)
        self.assertIn('"first_closed_at",', store_src)
        self.assertIn("def _record_first_closures", store_src)


if __name__ == "__main__":
    unittest.main()
