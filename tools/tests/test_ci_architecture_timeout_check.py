"""Guard: CI_ARCHITECTURE.md describes the test-timeout-check job as analysis.yaml defines it.

The section once said the job runs ``@TestProperties(knownIssue = true)`` tests
under an extended timeout. The job has a single test step, "Check Test
Timeouts", which runs only ``CodePolicyEnforcementTest#enforceTestTimeouts``,
the annotation scan that every ``@Test`` declares a timeout. These tests read
the workflow and the document and fail when the two disagree again.
"""

import os
import re
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")
_DOC = os.path.join(_REPO_ROOT, ".github", "CI_ARCHITECTURE.md")
_JOB = "test-timeout-check"


def _job():
    with open(_WORKFLOW) as f:
        return yaml.safe_load(f)["jobs"][_JOB]


def _section():
    """Return the document's "Job Reference: test-timeout-check" section."""
    with open(_DOC) as f:
        text = f.read()
    start = text.index("## Job Reference: " + _JOB)
    end = text.find("\n## ", start + 1)
    return text[start:] if end < 0 else text[start:end]


def _test_selectors(job):
    """Return every ``-Dtest=`` selector the job's run steps pass to Maven,
    leaving out the advice a summary step echoes to the reader."""
    selectors = []
    for step in job.get("steps", []):
        for line in str(step.get("run", "")).splitlines():
            if not line.lstrip().startswith("echo"):
                selectors += re.findall(r"-Dtest=(\S+)", line)
    return selectors


class CiArchitectureTimeoutCheckTest(unittest.TestCase):

    def test_every_test_the_job_runs_is_named(self):
        section = _section()
        selectors = _test_selectors(_job())
        self.assertTrue(selectors, "the job runs at least one test selector")
        for selector in selectors:
            self.assertIn(selector, section)

    def test_the_section_does_not_claim_the_job_runs_known_issue_tests(self):
        selectors = " ".join(_test_selectors(_job()))
        self.assertNotIn("knownIssue", selectors)
        section = _section()
        steps = section.split("### Steps", 1)[1].split("\n### ", 1)[0]
        self.assertNotIn("knownIssue", steps)
        self.assertNotIn("complete within their extended timeout", section)

    def test_the_needs_line_matches_the_workflow(self):
        needs = _job().get("needs", [])
        needs = [needs] if isinstance(needs, str) else needs
        line = re.search(r"\*\*Needs\*\*:([^\n]*)", _section()).group(1)
        self.assertEqual(sorted(needs), sorted(re.findall(r"`([^`]+)`", line)))

    def test_the_test_step_is_named(self):
        steps = _job().get("steps", [])
        names = [s.get("name", "") for s in steps if _test_selectors({"steps": [s]})]
        self.assertTrue(names, "the job has a test step")
        section = _section()
        for name in names:
            self.assertIn(name, section)


if __name__ == "__main__":
    unittest.main()
