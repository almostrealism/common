"""Guard: the post-merge defect sweep is wired as a bounded, tracker-only round.

The sweep looks for defects in code merged since the previous sweep and files
each verified one as a tracker task. The backlog it files into already grows
faster than it is triaged, so what makes the round useful rather than noisy is
its bounds: only verified defects, a priority from impact, at most ten a sweep,
a count of rejected candidates, unverified ones kept out of the tracker, and no
file change (a commit would open a pull request of bookkeeping alone). Those
bounds live in a prompt and a caller, so they are pinned here: by rendering the
built-in template exactly as ``qa-round.yaml`` does, and by resolving the
caller in ``master-agent-dispatch.yaml`` into the job it runs.
"""

import json
import os
import subprocess
import sys
import tempfile
import unittest

from test_master_agent_dispatch import _REPO_ROOT, _ON, _qa_jobs, _workflow

_PROMPT_DIR = os.path.join(_REPO_ROOT, "tools", "ci", "prompts")
_BUILDER = os.path.join(_PROMPT_DIR, "build-qa-round-prompt.sh")
_JOB = "post-merge-sweep"


def render(prompt, template_vars, interval="3", leads=None):
    """Renders a built-in qa-round template through the generic builder with
    the environment qa-round.yaml's build step gives it; returns
    (process, text-or-None)."""
    with tempfile.TemporaryDirectory() as tmp:
        output = os.path.join(tmp, "prompt.txt")
        env = dict(os.environ)
        env.update({
            "BRANCH": "qa/round-20261222-000000",
            "BASE_BRANCH": "master",
            "REPO_URL": "git@github.com:example/consumer.git",
            "PROMPT": prompt,
            "TEMPLATE_VARS": json.dumps(template_vars),
            "TEST_RUNNER_FRAGMENT": "test-runner-generic.txt",
            "MIN_INTERVAL_DAYS": interval,
        })
        env.pop("LEADS_FILE", None)
        if leads is not None:
            leads_file = os.path.join(tmp, "leads.txt")
            with open(leads_file, "w") as f:
                f.write(leads)
            env["LEADS_FILE"] = leads_file
        result = subprocess.run(["bash", _BUILDER, _REPO_ROOT, output], env=env,
                                capture_output=True, text=True, timeout=60)
        text = None
        if os.path.exists(output):
            with open(output) as f:
                text = f.read()
        return result, text


def submit_lints(text):
    """The submit-side prompt lints every round's prompt passes through: no
    commit sequencing, no instruction to open a pull request, no broad test
    run. Returns their combined findings."""
    sys.path.insert(0, os.path.join(_REPO_ROOT, "tools", "mcp", "manager"))
    from prompt_linting import (_lint_prompt_for_commit_sequencing,
                                _lint_prompt_for_pr_instructions)
    from prompt_test_lint import lint_prompt_for_broad_test_instructions
    return (_lint_prompt_for_commit_sequencing(text)
            + _lint_prompt_for_pr_instructions(text)
            + lint_prompt_for_broad_test_instructions(text))


class PostMergeDefectSweepPromptTests(unittest.TestCase):
    """The built-in template, rendered as a consuming repository renders it."""

    @classmethod
    def setUpClass(cls):
        cls.result, cls.text = render("post-merge-sweep",
                                      {"TRACKER_PROJECT": "Example"})

    def test_it_renders_with_only_the_tracker_project_supplied(self):
        self.assertEqual(0, self.result.returncode, self.result.stderr)
        self.assertNotIn("${", self.text)
        self.assertIn('Tracker project: Example', self.text)
        self.assertIn("git@github.com:example/consumer.git", self.text)

    def test_a_caller_that_names_no_tracker_project_fails_the_build(self):
        """The round files into a project; guessing which one is how a task
        lands in another repository's backlog."""
        result, _ = render("post-merge-sweep", {})
        self.assertNotEqual(0, result.returncode)
        self.assertIn("TRACKER_PROJECT", result.stderr)

    def test_its_window_starts_at_the_previous_sweep_with_a_derived_fallback(self):
        """The window is the merges since the previous sweep, read from that
        sweep's memory, falling back to the interval-derived window — never a
        literal number of days that drifts from the configured interval."""
        template = open(os.path.join(_PROMPT_DIR, "post-merge-sweep.txt")).read()
        for name in ("${LOOKBACK_DAYS}", "${LOOKBACK_SINCE}"):
            with self.subTest(name=name):
                self.assertIn(name, template)
        for phrase in ("memory_recall", "the previous sweep", "git log --first-parent",
                       "Merge pull request #"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)

    def test_it_states_the_sweep_shape(self):
        """Split into areas, verify by a failing reproduction or an exact code
        reading, check the backlog first, and name the introducing merge."""
        for phrase in ("Split the window into areas", "a failing reproduction",
                       "an exact code reading", "Check the backlog before filing",
                       "tracker_search_tasks", "the merge that introduced",
                       "tracker_create_task"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)

    def test_it_files_only_verified_defects_with_a_priority_and_a_cap(self):
        for phrase in ("at most **ten** tasks in one sweep", "Set `priority`",
                       "`2` —", "`1` —", "`0` —", "`-1` —",
                       "never in the tracker", "how many candidates you rejected",
                       "leaving\nthe stage at `backlog` and the release unset"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)

    def test_it_changes_no_files_not_even_a_vendor_log_entry(self):
        """A commit would open a pull request of bookkeeping alone, which then
        draws review passes of its own. An interest-conflict incident is
        recorded with the incident tool, which writes no file, and never as a
        file of its own, so it is named here."""
        for phrase in ("This round changes no files", "do not open a pull request",
                       "`incident_report` tool", "Recording writes no",
                       "never write a file for it", "send_message",
                       "memory_store"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, self.text)

    def test_it_scopes_every_tracker_call_to_its_project(self):
        self.assertIn("tracker_list_projects", self.text)
        self.assertIn("pass that `project_id` on every", self.text)

    def test_it_passes_the_submit_prompt_lints(self):
        self.assertEqual([], submit_lints(self.text))


class PostMergeDefectSweepCallerTests(unittest.TestCase):
    """The caller in master-agent-dispatch.yaml, resolved into the job it runs."""

    def setUp(self):
        self.workflow = _workflow()
        self.caller = self.workflow["jobs"][_JOB]
        self.job = _qa_jobs(self.workflow)[_JOB]

    def _step(self, script):
        return next(s for s in self.job["steps"] if script in s.get("run", ""))

    def test_it_is_a_qa_round_under_the_shared_admission_limit(self):
        self.assertEqual("./.github/workflows/qa-round.yaml", self.caller["uses"])
        self.assertEqual("qa/post-merge-sweep-", self.job["env"]["BRANCH_PREFIX"])
        self.assertEqual("3", str(self.job["env"]["MIN_INTERVAL_DAYS"]))
        gate = self._step("qa-cadence.sh")
        self.assertEqual("true", gate["env"]["CHECK_BACKLOG"])
        self.assertEqual(self.workflow["env"]["MAX_OPEN_PRS"], str(gate["env"]["MAX_OPEN_PRS"]))
        self.assertEqual("${{ github.event.inputs.ignore_interval_defect_sweep || 'false' }}",
                         gate["env"]["IGNORE_INTERVAL"])
        self.assertEqual(_JOB, self.caller["concurrency"]["group"])
        self.assertIn("defect-sweep",
                      self.workflow[_ON]["workflow_dispatch"]["inputs"]["agent"]["options"])

    def test_no_other_rounds_prefix_reads_its_branches(self):
        """qa-cadence.sh matches branches by prefix, so a prefix that starts
        another round's (qa/defect- is the defect hunt's) would make each read
        the other's rounds as its own history."""
        prefix = self.job["env"]["BRANCH_PREFIX"]
        for name, job in _qa_jobs(self.workflow).items():
            other = job["env"]["BRANCH_PREFIX"]
            if name == _JOB:
                continue
            with self.subTest(round=name):
                self.assertFalse(prefix.startswith(other) or other.startswith(prefix))

    def test_it_renders_the_builtin_template_for_its_own_tracker_project(self):
        self.assertEqual("post-merge-sweep", self.caller["with"]["prompt"])
        self.assertEqual({"TRACKER_PROJECT": "Common"},
                         json.loads(self.caller["with"]["template-vars"]))

    def test_it_holds_the_planner_role_to_set_priorities(self):
        """tracker_create_task refuses a priority from a workstream without the
        planner role, so a sweep without it would file every task at the
        default — the backlog's existing problem."""
        register = self._step("register-workstream.sh")
        self.assertEqual("planner", register["env"]["TRACKER_CAPABILITIES"])

    def test_a_sweep_that_commits_nothing_settles_without_a_rerun(self):
        submit = self._step("submit-agent-job.sh")
        self.assertEqual("false", submit["env"].get("ENFORCE_CHANGES", "false"))
        self.assertNotEqual("true", submit["env"].get("PR_DRAFT", "false"))
        primary = json.loads(submit["env"]["PHASE_CONFIGS"])["primary"]
        self.assertEqual("opus", primary["model"])


if __name__ == "__main__":
    unittest.main()
