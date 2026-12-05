#!/usr/bin/env python3
"""Unit tests for stop_promise_check.py.

Run from the repo root:

    python3 -m pytest .claude/hooks/lib/test_stop_promise_check.py

The tests exercise the pure ``evaluate()`` core and its helpers directly, by
building in-memory transcripts in Claude Code's actual JSONL shape (a list of
entry dicts, each with a top-level ``type`` and a ``message`` carrying ``role``
and ``content``). Coverage:

  - a bare "I'll tell you when ..." promise is blocked;
  - a conditional "once X finishes I'll ..." promise is blocked;
  - the same promise with an active CronCreate in the session is allowed;
  - a CronCreate undone by a later CronDelete no longer backs the promise;
  - user-conditioned ("if you want, I'll...") and same-turn ("I'll commit it
    now") statements are allowed;
  - a promise that appears only inside a code block is ignored;
  - the consecutive-block streak is released at the cap.
"""
import importlib.util
import os
import unittest


HERE = os.path.dirname(os.path.abspath(__file__))
CORE_PATH = os.path.join(HERE, "stop_promise_check.py")


def _load_core():
    spec = importlib.util.spec_from_file_location("stop_promise_check", CORE_PATH)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def user_prompt(text):
    """A genuine user prompt entry."""
    return {"type": "user", "message": {"role": "user", "content": text}}


def assistant_text(text):
    """An assistant entry whose content is a single text block."""
    return {"type": "assistant",
            "message": {"role": "assistant", "content": [{"type": "text", "text": text}]}}


def assistant_tool(name, tool_input=None):
    """An assistant entry that issues a tool_use."""
    return {"type": "assistant", "message": {"role": "assistant", "content": [
        {"type": "tool_use", "name": name, "input": tool_input or {}},
    ]}}


def tool_result(text="done"):
    """A user entry carrying a tool_result (not a real prompt)."""
    return {"type": "user", "message": {"role": "user", "content": [
        {"type": "tool_result", "content": text},
    ]}}


class EvaluateTests(unittest.TestCase):

    def setUp(self):
        self.core = _load_core()

    def _evaluate(self, entries, payload=None, state=None):
        return self.core.evaluate(payload or {}, entries, state or {})

    def test_bare_promise_blocked(self):
        entries = [
            user_prompt("is #1246 ready?"),
            assistant_text("CI is running. I'll tell you when #1246 is ready to review."),
        ]
        decision, state, quote = self._evaluate(entries)
        self.assertIsNotNone(decision)
        self.assertEqual(decision["decision"], "block")
        self.assertIn("Unbacked promise #1", decision["reason"])
        self.assertIn("tell you", quote)
        self.assertEqual(state["total"], 1)
        self.assertEqual(state["streak"], 1)

    def test_conditional_promise_blocked(self):
        entries = [
            user_prompt("rebuild please"),
            assistant_text("Once the job finishes I'll rebuild the app."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)
        self.assertEqual(decision["decision"], "block")

    def test_promise_first_conditional_blocked(self):
        entries = [
            user_prompt("go"),
            assistant_text("I'll rebuild the app once the job completes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)

    def test_promise_first_after_conditional_blocked(self):
        # "after" is a conditional connective in both orderings, same as the
        # event-first pattern, so a promise-first "I'll ... after X finishes"
        # must be caught too.
        entries = [
            user_prompt("go"),
            assistant_text("I'll rebuild the app after the job finishes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)

    def test_active_cron_allows_promise(self):
        entries = [
            user_prompt("rebuild please"),
            assistant_tool("CronCreate", {"schedule": "*/5 * * * *"}),
            tool_result(),
            assistant_text("Once the job finishes I'll rebuild the app."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_cron_deleted_no_longer_backs(self):
        entries = [
            user_prompt("rebuild please"),
            assistant_tool("CronCreate", {"schedule": "*/5 * * * *"}),
            tool_result(),
            assistant_tool("CronDelete", {"id": "abc"}),
            tool_result(),
            assistant_text("Once the job finishes I'll rebuild the app."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)
        self.assertEqual(decision["decision"], "block")

    def test_schedule_wakeup_allows(self):
        entries = [
            user_prompt("watch CI"),
            assistant_tool("ScheduleWakeup", {"delaySeconds": 300, "prompt": "check"}),
            tool_result(),
            assistant_text("I'll check back once CI passes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_schedule_wakeup_stop_form_does_not_back(self):
        entries = [
            user_prompt("watch CI"),
            assistant_tool("ScheduleWakeup", {"stop": True}),
            tool_result(),
            assistant_text("I'll check back once CI passes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)

    def test_background_bash_allows(self):
        entries = [
            user_prompt("build it"),
            assistant_tool("Bash", {"command": "mvn install", "run_in_background": True}),
            tool_result(),
            assistant_text("I'll let you know when the build finishes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_foreground_agent_does_not_back(self):
        entries = [
            user_prompt("investigate"),
            assistant_tool("Agent", {"prompt": "look", "subagent_type": "Explore"}),
            tool_result(),
            assistant_text("I'll report back once the agent finishes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)

    def test_background_agent_allows(self):
        entries = [
            user_prompt("investigate"),
            assistant_tool("Agent", {"prompt": "look", "run_in_background": True}),
            tool_result(),
            assistant_text("I'll report back once the agent finishes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_monitor_allows(self):
        entries = [
            user_prompt("watch the shell"),
            assistant_tool("Monitor", {"shellId": "s1", "run_in_background": True}),
            tool_result(),
            assistant_text("I'll notify you when it completes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_workflow_allows(self):
        entries = [
            user_prompt("run the review"),
            assistant_tool("Workflow", {"script": "..."}),
            tool_result(),
            assistant_text("I'll report back once the review completes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_user_conditioned_allowed(self):
        entries = [
            user_prompt("maybe rebuild?"),
            assistant_text("If you want, I'll rebuild once you confirm. For now I'll commit it now."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_same_turn_action_allowed(self):
        entries = [
            user_prompt("commit it"),
            assistant_text("I'll commit it now."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_no_mechanism_statement_allowed(self):
        entries = [
            user_prompt("will you watch it?"),
            assistant_text("Nothing will notify me when it ends; ask me to check again."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_code_block_text_ignored(self):
        promise = "I'll let you know when the job finishes"
        entries = [
            user_prompt("show me the log line"),
            assistant_text("Here is the string the hook catches:\n```\n" + promise + "\n```\nThat is all."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_inline_code_ignored(self):
        entries = [
            user_prompt("what does it match?"),
            assistant_text("It matches `I'll let you know when the job finishes` as a pattern."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_quoted_line_ignored(self):
        entries = [
            user_prompt("quote the example"),
            assistant_text("The blocked example is:\n> I'll tell you when CI passes.\nThat line is quoted."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_turn_starts_after_last_user_prompt(self):
        # An earlier turn promised and set up nothing, but the current turn's
        # final text carries no promise — the stop is allowed.
        entries = [
            user_prompt("first"),
            assistant_text("I'll let you know when the job finishes."),
            user_prompt("second"),
            assistant_text("Done. The build already passed."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_streak_cap_releases_after_four_blocks(self):
        entries = [
            user_prompt("is it ready?"),
            assistant_text("I'll tell you when the job finishes."),
        ]
        state = {}
        # First stop of the turn: stop_hook_active absent -> streak resets to 0.
        decision, state, _ = self.core.evaluate({}, entries, state)
        self.assertIsNotNone(decision)
        self.assertEqual(state["streak"], 1)
        # Subsequent stops carry stop_hook_active true (re-entrant).
        for expected in (2, 3, 4):
            decision, state, _ = self.core.evaluate(
                {"stop_hook_active": True}, entries, state)
            self.assertIsNotNone(decision)
            self.assertEqual(state["streak"], expected)
        self.assertEqual(state["total"], 4)
        # Fifth stop: cap reached -> allow, streak reset, total unchanged.
        decision, state, _ = self.core.evaluate(
            {"stop_hook_active": True}, entries, state)
        self.assertIsNone(decision)
        self.assertEqual(state["streak"], 0)
        self.assertEqual(state["total"], 4)

    def test_new_turn_resets_streak(self):
        entries = [user_prompt("go"), assistant_text("I'll tell you when CI passes.")]
        decision, state, _ = self.core.evaluate({"stop_hook_active": True},
                                                 entries, {"total": 2, "streak": 3})
        self.assertIsNotNone(decision)
        self.assertEqual(state["streak"], 4)
        # A fresh natural stop (stop_hook_active falsy) resets the streak.
        decision, state, _ = self.core.evaluate({}, entries, state)
        self.assertIsNotNone(decision)
        self.assertEqual(state["streak"], 1)

    def test_last_assistant_message_fallback(self):
        # No transcript text available; the payload fallback is used.
        decision, _, _ = self.core.evaluate(
            {"last_assistant_message": "I'll tell you when the job finishes."}, [], {})
        self.assertIsNotNone(decision)

    def test_tool_result_user_entry_is_not_a_prompt(self):
        self.assertFalse(self.core.is_real_user_prompt(tool_result()))
        self.assertTrue(self.core.is_real_user_prompt(user_prompt("hi")))

    def test_meta_user_entry_is_not_a_prompt(self):
        meta = user_prompt("injected")
        meta["isMeta"] = True
        self.assertFalse(self.core.is_real_user_prompt(meta))


if __name__ == "__main__":
    unittest.main()
