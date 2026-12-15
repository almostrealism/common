"""Tests for plan_front_matter."""

import datetime
import unittest

from plan_front_matter import PlanFrontMatter, is_plan_path, with_header

TODAY = datetime.date(2026, 10, 23)


def _header(status="in-progress", created="2026-10-01", closed="", tracker="[]"):
    return "---\nstatus: %s\ncreated: %s\nclosed: %s\ntracker: %s\n---\n\n# Plan\n" % (
        status, created, closed, tracker)


class IsPlanPathTest(unittest.TestCase):

    def test_markdown_plan_is_a_plan(self):
        self.assertTrue(is_plan_path("docs/plans/PLAN-20261023-x.md"))
        self.assertTrue(is_plan_path("docs/plans/topic/NOTES.md"))

    def test_exempt_files_are_not_plans(self):
        self.assertFalse(is_plan_path("docs/plans/CLAUDE.md"))
        self.assertFalse(is_plan_path("docs/plans/MANAGER_LOG.md"))
        self.assertFalse(is_plan_path("docs/plans/0.76/PLAN.md"))
        self.assertFalse(is_plan_path("docs/plans/plan-x-workstream.yaml"))
        self.assertFalse(is_plan_path("docs/internals/x.md"))

    def test_exempt_names_count_only_at_the_top_level(self):
        self.assertTrue(is_plan_path("docs/plans/topic/CLAUDE.md"))


class ParseTest(unittest.TestCase):

    def test_valid_open_plan(self):
        header, problems = PlanFrontMatter.parse(_header(tracker="[a1, b2]"))
        self.assertEqual(problems, [])
        self.assertEqual(header.status, "in-progress")
        self.assertEqual(header.created, datetime.date(2026, 10, 1))
        self.assertIsNone(header.closed)
        self.assertEqual(header.tracker, ["a1", "b2"])

    def test_valid_closed_plan(self):
        _, problems = PlanFrontMatter.parse(_header(status="completed", closed="2026-10-20"))
        self.assertEqual(problems, [])

    def test_missing_block(self):
        header, problems = PlanFrontMatter.parse("# Plan\n")
        self.assertIsNone(header)
        self.assertIn("missing front-matter", problems[0])

    def test_unclosed_block(self):
        _, problems = PlanFrontMatter.parse("---\nstatus: proposed\n# Plan\n")
        self.assertIn("not closed", problems[0])

    def test_unknown_status(self):
        _, problems = PlanFrontMatter.parse(_header(status="done"))
        self.assertTrue(any("is not one of" in p for p in problems), problems)

    def test_closed_status_needs_closed_date(self):
        _, problems = PlanFrontMatter.parse(_header(status="abandoned"))
        self.assertIn("status 'abandoned' requires a closed date", problems)

    def test_open_status_must_not_have_closed_date(self):
        _, problems = PlanFrontMatter.parse(_header(closed="2026-10-20"))
        self.assertIn("status 'in-progress' must not have a closed date", problems)

    def test_bad_dates(self):
        _, problems = PlanFrontMatter.parse(_header(created="Oct 1"))
        self.assertTrue(any("not an ISO date" in p for p in problems), problems)
        _, problems = PlanFrontMatter.parse(_header(created=""))
        self.assertIn("created date is required", problems)

    def test_closed_before_created(self):
        _, problems = PlanFrontMatter.parse(
            _header(status="completed", created="2026-10-10", closed="2026-10-01"))
        self.assertIn("closed date precedes created date", problems)

    def test_tracker_must_be_a_list(self):
        _, problems = PlanFrontMatter.parse(_header(tracker="abc"))
        self.assertTrue(any("must be a list" in p for p in problems), problems)

    def test_unknown_field(self):
        _, problems = PlanFrontMatter.parse("---\nstatus: proposed\ncreated: 2026-10-01\n"
                                            "closed:\ntracker: []\nowner: me\n---\n")
        self.assertTrue(any("unrecognised" in p for p in problems), problems)


class RenderAndExpiryTest(unittest.TestCase):

    def test_new_header_round_trips(self):
        text = PlanFrontMatter.new(TODAY, ["t1"]).render() + "\n# Plan\n"
        header, problems = PlanFrontMatter.parse(text)
        self.assertEqual(problems, [])
        self.assertEqual((header.status, header.created, header.tracker), ("proposed", TODAY, ["t1"]))

    def test_expiry_is_strictly_after_the_retention_window(self):
        header = PlanFrontMatter("completed", datetime.date(2026, 9, 1), datetime.date(2026, 10, 9))
        self.assertFalse(header.is_expired(TODAY, 14))
        header.closed = datetime.date(2026, 10, 8)
        self.assertTrue(header.is_expired(TODAY, 14))

    def test_open_plan_never_expires(self):
        self.assertFalse(PlanFrontMatter.new(datetime.date(2020, 1, 1)).is_expired(TODAY, 14))


class WithHeaderTest(unittest.TestCase):

    def test_adds_header_when_missing(self):
        text, problems = with_header("# Plan\n", TODAY)
        self.assertEqual(problems, [])
        self.assertTrue(text.startswith(PlanFrontMatter.new(TODAY).render() + "\n# Plan"))

    def test_keeps_valid_header(self):
        original = _header()
        self.assertEqual(with_header(original, TODAY), (original, []))

    def test_reports_invalid_header(self):
        _, problems = with_header(_header(status="completed"), TODAY)
        self.assertTrue(problems)

    def test_byte_order_mark_before_header(self):
        original = "\ufeff" + _header(tracker="[t1]")
        self.assertEqual(with_header(original, TODAY), (original, []))
        header, problems = PlanFrontMatter.parse(original)
        self.assertEqual(problems, [])
        self.assertEqual((header.status, header.tracker), ("in-progress", ["t1"]))

    def test_byte_order_mark_without_header_gets_one(self):
        text, problems = with_header("\ufeff# Plan\n", TODAY)
        self.assertEqual(problems, [])
        self.assertTrue(text.startswith(PlanFrontMatter.new(TODAY).render()))
        self.assertEqual(PlanFrontMatter.parse(text)[1], [])

    def test_byte_order_mark_is_not_kept_after_added_header(self):
        text, _ = with_header("\ufeff\ufeff# Plan\nBody\n", TODAY)
        self.assertNotIn("\ufeff", text)
        self.assertEqual(text, PlanFrontMatter.new(TODAY).render() + "\n# Plan\nBody\n")


class IsPlanPathCustomDirTest(unittest.TestCase):
    """is_plan_path applied to a consumer's own plan directory."""

    def test_custom_dir_recognises_its_own_plans(self):
        self.assertTrue(is_plan_path("planning/PLAN-20261023-x.md", "planning"))
        self.assertTrue(is_plan_path("planning/topic/NOTES.md", "planning"))

    def test_custom_dir_excludes_the_default_dir(self):
        self.assertFalse(is_plan_path("docs/plans/PLAN-x.md", "planning"))

    def test_custom_dir_applies_the_same_exemptions(self):
        self.assertFalse(is_plan_path("planning/CLAUDE.md", "planning"))
        self.assertFalse(is_plan_path("planning/MANAGER_LOG.md", "planning"))
        self.assertFalse(is_plan_path("planning/0.76/PLAN.md", "planning"))
        self.assertFalse(is_plan_path("planning/notes.txt", "planning"))

    def test_custom_dir_keeps_the_top_level_exemption_scoped(self):
        self.assertTrue(is_plan_path("planning/topic/CLAUDE.md", "planning"))

    def test_custom_dir_tolerates_a_trailing_slash(self):
        self.assertTrue(is_plan_path("planning/PLAN-x.md", "planning/"))

    def test_nested_custom_dir(self):
        self.assertTrue(is_plan_path("design/plans/PLAN-x.md", "design/plans"))
        self.assertFalse(is_plan_path("design/plans/CLAUDE.md", "design/plans"))

    def test_root_dir_recognises_top_level_plans(self):
        self.assertTrue(is_plan_path("PLAN-x.md", "."))
        self.assertTrue(is_plan_path("./PLAN-x.md", "."))
        self.assertTrue(is_plan_path("topic/NOTES.md", "./"))

    def test_root_dir_applies_the_same_exemptions(self):
        self.assertFalse(is_plan_path("CLAUDE.md", "."))
        self.assertFalse(is_plan_path("MANAGER_LOG.md", "."))
        self.assertFalse(is_plan_path("0.76/PLAN.md", "."))
        self.assertFalse(is_plan_path("notes.txt", "."))

    def test_root_dir_rejects_paths_outside_the_repository(self):
        self.assertFalse(is_plan_path("../PLAN-x.md", "."))
        self.assertFalse(is_plan_path("/abs/PLAN-x.md", "."))
        self.assertFalse(is_plan_path("a/../../PLAN-x.md", "."))
        self.assertTrue(is_plan_path("..notes/PLAN-x.md", "."))

    def test_default_dir_is_the_common_layout(self):
        self.assertTrue(is_plan_path("docs/plans/PLAN-x.md"))
        self.assertFalse(is_plan_path("planning/PLAN-x.md"))


if __name__ == "__main__":
    unittest.main()
