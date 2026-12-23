"""Guard: the defect hunt files its verified, unfixed side findings as tasks.

A defect-hunt round fixes one defect. Anything else it verified used to be
noted only in its summary and memory, where triage never sees it: a person
reads the tracker, and the memories of a finished round are not read again. The
template now requires a follow-up task for each verified side finding, after a
search for an existing one, the way review passes route out-of-scope points.
This renders the built-in template as ``qa-round.yaml`` does — for this
framework and for a consumer with the generic test-runner fragment — and pins
that section.
"""

import os
import unittest

from test_post_merge_defect_sweep import render, submit_lints


class DefectHuntSideFindingsTests(unittest.TestCase):

    def _render(self):
        result, text = render("defect-hunt", {}, interval="2")
        self.assertEqual(0, result.returncode, result.stderr)
        return text

    def test_a_verified_side_finding_becomes_a_follow_up_task(self):
        text = self._render()
        for phrase in ("## Side findings", "every side finding you **verified**",
                       "becomes a follow-up task", "tracker_create_task",
                       "**demonstrated** by a run", "**proved by reading** only",
                       "List the task ids"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)

    def test_it_checks_for_an_existing_task_in_its_own_project_first(self):
        text = self._render()
        for phrase in ("Check for an existing task first", "tracker_search_tasks",
                       "tracker_list_projects", "`project_id`",
                       "Do not refile a finding whose task a person closed or\n   declined"):
            with self.subTest(phrase=phrase):
                self.assertIn(phrase, text)
        self.assertLess(text.index("Check for an existing task first"),
                        text.index("**File it**"))

    def test_an_unverified_suspicion_stays_out_of_the_tracker(self):
        text = self._render()
        self.assertIn("A side finding you only suspect and did not verify is not filed", text)

    def test_the_constraint_points_at_the_section_instead_of_the_summary(self):
        """The old constraint sent other findings to the summary alone."""
        text = self._render()
        self.assertIn('file the others as described under "Side findings" below', text)
        self.assertNotIn("take the\n  most serious and note the others in your summary", text)

    def test_it_still_passes_the_submit_prompt_lints(self):
        self.assertEqual([], submit_lints(self._render()))


if __name__ == "__main__":
    unittest.main()
