"""Tests for the shared memory-channel naming rule in :mod:`channel_name`."""

import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from channel_name import normalize_channel_name  # noqa: E402


class NormalizeChannelNameTests(unittest.TestCase):
    """The rule both ar-manager and ar-memory apply to a channel name."""

    def test_folds_case_and_trims_only(self):
        """A legal name is folded and trimmed and otherwise left as it is."""
        self.assertEqual("ci-health", normalize_channel_name("  CI-Health\t"))
        self.assertEqual("a1", normalize_channel_name("a1"))
        self.assertEqual("x" * 63, normalize_channel_name("x" * 63))

    def test_malformed_name_message_quotes_input_and_pattern(self):
        """A name outside the pattern is refused with the pattern it broke."""
        with self.assertRaises(ValueError) as raised:
            normalize_channel_name("Under_Score")
        self.assertEqual(
            "invalid channel name 'Under_Score': a FlowTree memory channel name "
            "must match ^[a-z0-9][a-z0-9-]{1,62}$", str(raised.exception))

    def test_reserved_prefix_message_quotes_input_and_prefix(self):
        """A name with a reserved prefix is refused even though it is well-formed."""
        with self.assertRaises(ValueError) as raised:
            normalize_channel_name("WS-Mine")
        self.assertEqual(
            "invalid channel name 'WS-Mine': the prefix 'ws-' is reserved",
            str(raised.exception))

    def test_absent_and_out_of_range_names_are_refused(self):
        """No name, one character, a leading hyphen and 64 characters all fail."""
        for bad in (None, "", "   ", "a", "-lead", "x" * 64, "job-1"):
            with self.subTest(name=bad), self.assertRaises(ValueError):
                normalize_channel_name(bad)


if __name__ == "__main__":
    unittest.main()
