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
  - a promise that appears only inside a code block or double quotes is ignored;
  - the consecutive-block streak is released at the cap;
  - a CronDelete cancels only the CronCreate job whose result names its id;
  - a text-and-image or image-only prompt starts a new turn;
  - a user condition exempts only its own commitment clause;
  - negated and in-reply ("below", "now") commitments are allowed;
  - an unreadable transcript, non-object JSONL lines and corrupt state
    counters fail open.
"""
import importlib.util
import json
import os
import tempfile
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


def assistant_tool(name, tool_input=None, use_id=None):
    """An assistant entry that issues a tool_use, optionally with a ``tool_use`` id."""
    block = {"type": "tool_use", "name": name, "input": tool_input or {}}
    if use_id is not None:
        block["id"] = use_id
    return {"type": "assistant", "message": {"role": "assistant", "content": [block]}}


def tool_result(text="done", use_id=None):
    """A user entry carrying a tool_result (not a real prompt) for ``use_id``."""
    block = {"type": "tool_result", "content": text}
    if use_id is not None:
        block["tool_use_id"] = use_id
    return {"type": "user", "message": {"role": "user", "content": [block]}}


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
            assistant_tool("CronCreate", {"cron": "*/5 * * * *"}, use_id="tu1"),
            tool_result("Scheduled job abc (every 5 minutes)", use_id="tu1"),
            assistant_tool("CronDelete", {"id": "abc"}, use_id="tu2"),
            tool_result("Cancelled abc", use_id="tu2"),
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

    def test_double_quoted_example_ignored(self):
        for text in ('The example "I\'ll let you know when CI finishes" now blocks.',
                     "The example “I\'ll tell you when the job finishes” is caught."):
            entries = [user_prompt("what changed?"), assistant_text(text)]
            decision, _, _ = self._evaluate(entries)
            self.assertIsNone(decision, text)

    def test_promise_outside_quotes_still_blocked(self):
        entries = [
            user_prompt("status?"),
            assistant_text('I fixed the "cron" matcher, and I\'ll let you know when CI finishes.'),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)

    def test_complete_adjective_conditional_blocked(self):
        # "is complete" is a completion event just like "finishes"/"completed".
        entries = [
            user_prompt("rebuild please"),
            assistant_text("Once the job is complete, I'll rebuild the app."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)
        self.assertEqual(decision["decision"], "block")

    def test_the_user_condition_allowed(self):
        # A commitment conditioned on the user's own next action, phrased in the
        # third person, is not a future-event promise.
        for text in ("Once the user confirms, I'll merge it.",
                     "After the user replies, I'll apply the change.",
                     "I'll merge it once the user approves the PR."):
            entries = [user_prompt("merge?"), assistant_text(text)]
            decision, _, _ = self._evaluate(entries)
            self.assertIsNone(decision, text)

    def test_the_user_notification_still_blocked(self):
        # "the user" without a trigger verb is not a user condition: a promise to
        # notify the user about a later event is still an unbacked promise.
        entries = [
            user_prompt("watch CI"),
            assistant_text("I'll tell the user when CI finishes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)

    def test_tilde_fence_text_ignored(self):
        promise = "I'll let you know when the job finishes"
        entries = [
            user_prompt("show me the log line"),
            assistant_text("Here is the matched string:\n~~~\n" + promise + "\n~~~\nThat is all."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_unterminated_fence_ignored(self):
        promise = "I'll let you know when the job finishes"
        entries = [
            user_prompt("show me the log line"),
            assistant_text("The hook catches this pattern:\n```\n" + promise),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_inline_fence_delimiter_does_not_suppress_promise(self):
        # A ``` or ~~~ appearing mid-line in prose is not a Markdown fence and
        # must not blank the rest of the reply; a real promise on a later line
        # still blocks.
        promise = "I'll let you know when the job finishes."
        entries = [
            user_prompt("explain the fence syntax"),
            assistant_text("You can wrap it like ``` inline.\n" + promise),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)

    def test_long_quoted_example_ignored(self):
        # A quoted example longer than any arbitrary length cap is still a quoted
        # span and must not block.
        promise = "I'll let you know when the job finishes"
        filler = "x" * 400
        entries = [
            user_prompt("what does it catch?"),
            assistant_text('It catches "' + filler + " " + promise + '" as a match.'),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_empty_string_user_content_is_not_a_prompt(self):
        self.assertFalse(self.core.is_real_user_prompt(
            {"type": "user", "message": {"role": "user", "content": ""}}))
        self.assertFalse(self.core.is_real_user_prompt(
            {"type": "user", "message": {"role": "user", "content": "   "}}))
        # An empty placeholder entry must not end the turn and hide an earlier
        # unbacked promise.
        entries = [
            user_prompt("go"),
            assistant_text("I'll let you know when the job finishes."),
            {"type": "user", "message": {"role": "user", "content": ""}},
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNotNone(decision)

    def test_cron_delete_substring_does_not_cancel(self):
        # Deleting "abc" must not cancel a job whose result names "abc123".
        entries = [
            user_prompt("rebuild please"),
            assistant_tool("CronCreate", {"cron": "*/5 * * * *"}, use_id="tu1"),
            tool_result("Scheduled job abc123", use_id="tu1"),
            assistant_tool("CronDelete", {"id": "abc"}, use_id="tu2"),
            tool_result("No such job abc", use_id="tu2"),
            assistant_text("Once the job finishes I'll rebuild the app."),
        ]
        self.assertTrue(self.core.has_active_cron(entries))
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_promise_quote_preserves_original_text(self):
        # The quoted reason shows the real wording, not the blanked-out span.
        entries = [
            user_prompt("status?"),
            assistant_text('I fixed the "cron" matcher, and I\'ll let you know when CI finishes.'),
        ]
        decision, _, quote = self._evaluate(entries)
        self.assertIsNotNone(decision)
        self.assertIn('"cron"', quote)
        self.assertIn("let you know", quote)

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

    def test_stale_cron_delete_does_not_cancel_active_cron(self):
        entries = [
            user_prompt("rebuild please"),
            assistant_tool("CronCreate", {"cron": "*/5 * * * *"}, use_id="tu1"),
            tool_result("Scheduled job abc", use_id="tu1"),
            assistant_tool("CronDelete", {"id": "zzz"}, use_id="tu2"),
            tool_result("No such job zzz", use_id="tu2"),
            assistant_tool("CronDelete", {"id": "zzz"}, use_id="tu3"),
            assistant_text("Once the job finishes I'll rebuild the app."),
        ]
        self.assertTrue(self.core.has_active_cron(entries))
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_cron_delete_removes_only_its_own_job(self):
        entries = [
            assistant_tool("CronCreate", {"cron": "1 * * * *"}, use_id="tu1"),
            tool_result("Scheduled job aaa", use_id="tu1"),
            assistant_tool("CronCreate", {"cron": "2 * * * *"}, use_id="tu2"),
            tool_result("Scheduled job bbb", use_id="tu2"),
            assistant_tool("CronDelete", {"id": "aaa"}),
            assistant_tool("CronDelete", {"id": "aaa"}),
        ]
        self.assertTrue(self.core.has_active_cron(entries))
        entries.append(assistant_tool("CronDelete", {"id": "bbb"}))
        self.assertFalse(self.core.has_active_cron(entries))

    def test_cron_result_as_text_blocks_is_matched(self):
        entries = [
            assistant_tool("CronCreate", {"cron": "1 * * * *"}, use_id="tu1"),
            {"type": "user", "message": {"role": "user", "content": [
                {"type": "tool_result", "tool_use_id": "tu1",
                 "content": [{"type": "text", "text": "Scheduled job ccc"}]}]}},
            assistant_tool("CronDelete", {"id": "ccc"}),
        ]
        self.assertFalse(self.core.has_active_cron(entries))

    def test_cron_delete_without_id_is_ignored(self):
        entries = [
            assistant_tool("CronCreate", {"cron": "1 * * * *"}, use_id="tu1"),
            tool_result("Scheduled job ddd", use_id="tu1"),
            assistant_tool("CronDelete", {}),
            assistant_tool("CronDelete", {"id": ""}),
        ]
        self.assertTrue(self.core.has_active_cron(entries))

    def test_multimodal_prompt_starts_a_turn(self):
        text_and_image = {"type": "user", "message": {"role": "user", "content": [
            {"type": "text", "text": "what is in this screenshot?"},
            {"type": "image", "source": {"type": "base64", "data": "..."}},
        ]}}
        image_only = {"type": "user", "message": {"role": "user", "content": [
            {"type": "image", "source": {"type": "base64", "data": "..."}},
        ]}}
        self.assertTrue(self.core.is_real_user_prompt(text_and_image))
        self.assertTrue(self.core.is_real_user_prompt(image_only))
        for prompt in (text_and_image, image_only):
            entries = [
                user_prompt("first"),
                assistant_text("I'll let you know when the job finishes."),
                prompt,
                assistant_text("The screenshot shows a passing build."),
            ]
            decision, _, _ = self._evaluate(entries)
            self.assertIsNone(decision)

    def test_empty_user_content_is_not_a_prompt(self):
        self.assertFalse(self.core.is_real_user_prompt(
            {"type": "user", "message": {"role": "user", "content": []}}))
        self.assertFalse(self.core.is_real_user_prompt({"type": "user"}))

    def test_user_condition_exempts_only_its_own_clause(self):
        entries = [
            user_prompt("rebuild?"),
            assistant_text("If you want, I'll rebuild once you confirm, and I'll let you "
                           "know when CI finishes."),
        ]
        decision, _, quote = self._evaluate(entries)
        self.assertIsNotNone(decision)
        self.assertIn("let you know", quote)

    def test_user_condition_on_later_clause_is_exempt(self):
        entries = [
            user_prompt("rebuild?"),
            assistant_text("I'll summarize the diff, and once you confirm, I'll merge it "
                           "when CI passes."),
        ]
        decision, _, _ = self._evaluate(entries)
        self.assertIsNone(decision)

    def test_commitment_clauses_split(self):
        clauses = self.core.commitment_clauses(
            "If you want, I'll rebuild once you confirm, and I'll let you know")
        self.assertEqual(clauses, ["If you want, I'll rebuild once you confirm",
                                   "I'll let you know"])
        self.assertEqual(self.core.commitment_clauses("The build passed"), [])

    def test_negated_commitment_allowed(self):
        for text in ("I will not let you know when CI passes, so check the run page.",
                     "I'll never check back once the job completes.",
                     "Once the build finishes, I will not rebuild anything."):
            entries = [user_prompt("will you watch?"), assistant_text(text)]
            decision, _, _ = self._evaluate(entries)
            self.assertIsNone(decision, text)

    def test_same_turn_explanation_allowed(self):
        for text in ("I'll tell you how to reproduce this below.",
                     "I'll let you know what I found in this reply.",
                     "I'll update you now: the tests pass."):
            entries = [user_prompt("explain"), assistant_text(text)]
            decision, _, _ = self._evaluate(entries)
            self.assertIsNone(decision, text)

    def test_same_turn_marker_does_not_hide_later_event(self):
        for text in ("I'll let you know right now when CI finishes.",
                     "For now I'll keep you posted."):
            entries = [user_prompt("status?"), assistant_text(text)]
            decision, _, _ = self._evaluate(entries)
            self.assertIsNotNone(decision, text)

    def test_malformed_state_counters_reset(self):
        entries = [user_prompt("go"), assistant_text("I'll tell you when CI passes.")]
        for bad in ({"total": "bad", "streak": "x"}, {"total": None, "streak": [1]},
                    {"total": -3, "streak": -1}):
            decision, state, _ = self.core.evaluate({}, entries, bad)
            self.assertIsNotNone(decision)
            self.assertEqual(state["total"], 1)
            self.assertEqual(state["streak"], 1)
        decision, state, _ = self.core.evaluate({}, entries, "not a dict")
        self.assertEqual(state["total"], 1)

    def test_unreadable_transcript_fails_open(self):
        payload = {"last_assistant_message": "I'll tell you when the job finishes."}
        decision, state, quote = self.core.evaluate(payload, None, {"total": 2, "streak": 1})
        self.assertIsNone(decision)
        self.assertIsNone(quote)
        self.assertEqual(state["total"], 2)
        self.assertEqual(state["streak"], 0)


class LoadEntriesTests(unittest.TestCase):

    def setUp(self):
        self.core = _load_core()
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)

    def _write(self, lines):
        path = os.path.join(self.tmp.name, "transcript.jsonl")
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("\n".join(lines) + "\n")
        return path

    def test_missing_or_empty_path_is_none(self):
        self.assertIsNone(self.core.load_entries(os.path.join(self.tmp.name, "absent.jsonl")))
        self.assertIsNone(self.core.load_entries(""))
        self.assertIsNone(self.core.load_entries(None))

    def test_empty_transcript_is_empty_list(self):
        self.assertEqual(self.core.load_entries(self._write([""])), [])

    def test_non_object_and_malformed_lines_skipped(self):
        prompt = json.dumps(user_prompt("go"))
        reply = json.dumps(assistant_text("I'll tell you when CI passes."))
        path = self._write(["[]", "null", "42", "\"text\"", "{broken", prompt, reply])
        entries = self.core.load_entries(path)
        self.assertEqual(len(entries), 2)
        decision, _, _ = self.core.evaluate({}, entries, {})
        self.assertIsNotNone(decision)


if __name__ == "__main__":
    unittest.main()
