"""Guard: the agent-autonomy QA round is wired into Master Agent Dispatch.

The per-round checks every QA job shares live in
``test_master_agent_dispatch.py``; this module holds the checks that name the
autonomy round itself — its pilot status, its cadence, its template and the
report contract its prompt and ledger must agree on. They reuse that module's
discovery helpers so both read the workflow the same way.
"""

import json
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from test_master_agent_dispatch import _ON, _REPO_ROOT, _qa_jobs, _workflow  # noqa: E402


class AutonomyQaDispatchTests(unittest.TestCase):
    """Structural checks over the autonomy-qa job of the dispatch workflow."""

    def setUp(self):
        self.workflow = _workflow()
        self.jobs = self.workflow["jobs"]
        self.qa_jobs = _qa_jobs(self.workflow)

    def test_the_autonomy_pilot_does_not_raise_the_open_pr_limit(self):
        """The agent-autonomy round is a pilot like the security round: gated by
        the shared backlog limit and passing the shared value, and adding it did
        not raise MAX_OPEN_PRS, which is the reviewer's capacity."""
        self.assertIn("autonomy-qa", self.qa_jobs,
                      "the autonomy pilot must be a QA round")
        self.assertEqual("14", self.workflow["env"]["MAX_OPEN_PRS"])
        self.assertEqual(self.workflow["env"]["MAX_OPEN_PRS"],
                         str(self.jobs["autonomy-qa"]["with"]["max-open-prs"]))
        gate = next(s for s in self.qa_jobs["autonomy-qa"]["steps"]
                    if "qa-cadence.sh" in s.get("run", ""))
        self.assertEqual("true", gate["env"].get("CHECK_BACKLOG"))

    def test_the_autonomy_round_is_wired_like_every_qa_round(self):
        """Names the autonomy round so a discovery change cannot drop it from
        the shared per-round checks unnoticed: intake before the gate, a PR
        grace window, its own interval override, no archive on a forced run, its
        workstream registered directly before the submission, its own
        concurrency group and its own dispatch selector."""
        job = self.qa_jobs["autonomy-qa"]
        steps = job["steps"]

        def index(script):
            return next(i for i, s in enumerate(steps) if script in s.get("run", ""))

        self.assertLess(index("automated-intake.sh"), index("qa-cadence.sh"))
        gate = steps[index("qa-cadence.sh")]
        self.assertEqual("qa/autonomy-", job["env"]["BRANCH_PREFIX"])
        self.assertGreater(int(gate["env"]["PR_GRACE_HOURS"]), 0)
        self.assertEqual("${{ github.event.inputs.ignore_interval_autonomy || 'false' }}",
                         gate["env"]["IGNORE_INTERVAL"])
        archive = steps[index("archive-stale-workstreams.sh")]
        self.assertIn("steps.decide.outputs.reason != 'forced'", archive.get("if", ""))
        self.assertEqual(index("register-workstream.sh") + 1, index("submit-agent-job.sh"))
        self.assertEqual("autonomy-qa", self.jobs["autonomy-qa"]["concurrency"]["group"])
        self.assertIn("autonomy",
                      self.workflow[_ON]["workflow_dispatch"]["inputs"]["agent"]["options"])

    def test_the_autonomy_round_runs_every_eight_days_through_the_cadence_gate(self):
        """GitHub cron cannot express "every 8 days", so the round uses the
        technique every QA round here uses: the workflow is evaluated hourly
        (and on every merge, and by hand), and the shared cadence gate holds the
        round off until its newest branch is 8 days old. No cron entry of the
        round's own may appear, since a calendar schedule would fire regardless
        of when the previous round actually ran. tools/tests/test_qa_cadence.py
        drives the gate itself with this interval."""
        triggers = self.workflow[_ON]
        self.assertEqual([{"cron": "17 * * * *"}], triggers["schedule"])
        self.assertIn("push", triggers)
        self.assertIn("workflow_dispatch", triggers)
        caller = self.jobs["autonomy-qa"]
        self.assertEqual(8, caller["with"]["min-interval-days"])
        gate = next(s for s in self.qa_jobs["autonomy-qa"]["steps"]
                    if "qa-cadence.sh" in s.get("run", ""))
        self.assertEqual("8", str(gate["env"]["MIN_INTERVAL_DAYS"]))
        self.assertIn("github.event_name != 'workflow_dispatch'", caller["if"])
        self.assertIn("github.event.inputs.agent == 'autonomy'", caller["if"])

    def test_the_autonomy_round_is_a_test_locked_max_effort_round_with_its_own_template(self):
        """The round implements one improvement a round, so it keeps the test
        lock on, and every round must leave at least its report and ledger row,
        so it sets enforce-changes with no re-run, as the retrospective does. It
        pins claude/opus at effort max. Its template is this repository's own,
        passed by path, and its report directory and vision document arrive as
        template variables; both must exist, the report directory inside a plan
        directory so a report may cite job ids, with a ledger whose header
        matches what the prompt tells the round to append. It files follow-ups
        as backlog tasks, which needs no tracker role."""
        caller = self.jobs["autonomy-qa"]
        prompt = caller["with"]["prompt"]
        self.assertEqual("tools/ci/prompts/agent-autonomy.txt", prompt)
        self.assertTrue(os.path.isfile(os.path.join(_REPO_ROOT, prompt)))
        self.assertNotIn("tracker-capabilities", caller["with"])
        template_vars = json.loads(caller["with"]["template-vars"])
        report_dir = template_vars["REPORT_DIR"]
        self.assertTrue(report_dir.startswith("docs/qa/retrospectives/"),
                        "reports cite job ids, so they belong in a plan directory")
        self.assertTrue(os.path.isfile(os.path.join(_REPO_ROOT, report_dir, "README.md")))
        with open(os.path.join(_REPO_ROOT, report_dir, "ledger.tsv")) as f:
            header = f.readline().rstrip("\n").split("\t")
        self.assertEqual(
            ["run_utc", "branch", "window_since", "jobs_surveyed", "interventions_found",
             "proposal_ids", "previous_demonstration", "follow_up_tasks", "report_path"],
            header)
        with open(os.path.join(_REPO_ROOT, prompt)) as f:
            self.assertIn(", ".join(header), " ".join(f.read().split()))
        self.assertEqual("docs/internals/flowtree-agent-autonomy.md",
                         template_vars["VISION_DOC"])
        self.assertTrue(os.path.isfile(os.path.join(_REPO_ROOT, template_vars["VISION_DOC"])))
        submit = next(s for s in self.qa_jobs["autonomy-qa"]["steps"]
                      if "submit-agent-job.sh" in s.get("run", ""))
        env = submit["env"]
        self.assertEqual("true", env["PROTECT_TEST_FILES"])
        self.assertEqual("true", env["ENFORCE_CHANGES"])
        self.assertEqual("0", env["MAX_ENFORCE_CHANGES_RETRIES"])
        self.assertEqual("", env.get("REQUIRED_LABELS", ""))
        primary = json.loads(env["PHASE_CONFIGS"])["primary"]
        self.assertEqual(
            {"runner": "claude", "model": "opus", "effort": "max", "provider": "anthropic"},
            primary)


if __name__ == "__main__":
    unittest.main()
