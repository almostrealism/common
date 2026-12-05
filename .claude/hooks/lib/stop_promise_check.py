#!/usr/bin/env python3
"""Stop-hook decision: refuse a reply that promises a future action nothing will trigger.

An interactive assistant only ever runs again when the user sends another
message, or when a mechanism the assistant set up this session fires: a
scheduled prompt (``CronCreate`` / ``ScheduleWakeup``), a ``Monitor``, or a
background ``Bash`` / ``Agent`` / ``Workflow`` that notifies on completion.
Yet assistants routinely close a turn with "I'll let you know when the job
finishes" or "once CI passes I'll rebuild" with none of those in place. The
promise is false and the owner never hears back.

This core is the single source of truth for detecting that situation. It is
invoked by ``.claude/hooks/block-unbacked-promise.sh`` (Claude Code, via
``--stdin``) and prints the decision as JSON for an opencode adapter when given
a positional argument. It is stdlib-only and performs no network or subprocess
work.

The decision model
------------------

On ``Stop`` the hook finds the final assistant text of the *current turn* (the
turn starts after the last real user prompt; tool results and ``isMeta``
injected entries are not user prompts). If that text contains a first-person
future commitment that depends on a later event, and the turn/session set up no
mechanism that would wake the assistant to honour it, the stop is blocked with
``{"decision": "block", "reason": ...}`` so the assistant has to rewrite the
reply. Commitments conditioned on the user's own next message ("if you want,
I'll...") and actions taken in the current turn ("I'll commit it now") are not
future-event promises and are left alone.

A promise is *backed* when the session has a ``CronCreate`` not later removed by
a ``CronDelete``, or the current turn started a ``ScheduleWakeup`` (not a
stop-form one), a ``Monitor``, a ``Workflow``, a background ``Agent``, or a
``Bash`` with ``run_in_background``.

State
-----

Per-session state (a running total of unbacked promises and the current
consecutive-block streak) lives in a small JSON file under the user's
``~/.claude/state`` directory, keyed by ``session_id``; each hit is also
appended to a log file next to it. To avoid an endless loop on a false
positive, the stop is allowed after four consecutive blocks in one turn; the
streak is reset at the start of a turn, detected via ``stop_hook_active``.
"""
import json
import os
import re
import sys
import time


# A first-person future commitment: "I'll", "I will", "I'm going to", "I'd", ...
I_WILL = r"(?:I'll|I’ll|I will|I'm going to|I’m going to|I am going to|I'd|I’d)"

# The later event a conditional promise waits on.
EVENT = (
    r"(?:lands?|finish(?:es|ed)?|complet(?:es|ed)|is done|are done|succeed(?:s|ed)?"
    r"|pass(?:es|ed)?|merge[sd]?|is merged|is ready|are ready|returns?|arrives?"
    r"|comes? back|reports?|goes green|is green|fails?|is up|is live)"
)

PROMISES = [
    # Direct: "I'll let you know", "I will check back", "I'm going to monitor" ...
    re.compile(
        I_WILL
        + r"\s+(?:\w+\s+){0,2}(?:let you know|tell you|notify you|ping you|alert you"
        r"|report back|get back to you|check (?:back|again|in|on)|follow up|update you"
        r"|keep you (?:posted|updated|informed)|circle back|come back to|keep an eye"
        r"|keep watching|watch (?:for|it|the)|poll|monitor)",
        re.I,
    ),
    # Conditional, event first: "once X finishes, I'll ..."
    re.compile(
        r"\b(?:when|once|after|as soon as)\b[^.?!\n]{0,140}?\b"
        + EVENT
        + r"\b[^.?!\n]{0,60}?"
        + I_WILL
        + r"\b",
        re.I,
    ),
    # Conditional, promise first: "I'll ... once X finishes"
    re.compile(
        I_WILL
        + r"\b[^.?!\n]{0,140}?\b(?:when|once|after|as soon as)\b[^.?!\n]{0,100}?\b"
        + EVENT
        + r"\b",
        re.I,
    ),
]

# A commitment conditioned on the user's own next action is not a future-event
# promise ("if you want, I'll...", "once you confirm, I'll...").
USER_TRIGGERED = re.compile(
    r"\byou(?:'re| are)? (?:\w+ )?(?:confirm|say|reply|approve|ask|answer|decide"
    r"|tell me|send|want|ready|choose|pick|review|give)"
    r"|\bif you\b|\bwhen you\b|\bonce you\b|\bafter you\b"
    r"|\byour (?:go-ahead|answer|reply|approval|call)",
    re.I,
)

# Tools that, if used in the current turn, will wake the assistant to act.
TURN_MECHANISM_TOOLS = {"Monitor", "Workflow"}
# The subagent-spawn tool surfaces under either of these names.
AGENT_TOOLS = {"Agent", "Task"}

STREAK_CAP = 4


# --- transcript parsing -------------------------------------------------------

def load_entries(transcript_path):
    """Parse a Claude Code transcript JSONL file into a list of entry dicts.

    Returns an empty list when the path is missing or unreadable. Malformed
    lines are skipped individually.
    """
    entries = []
    try:
        with open(transcript_path, "r", encoding="utf-8") as handle:
            for line in handle:
                line = line.strip()
                if not line:
                    continue
                try:
                    entries.append(json.loads(line))
                except (ValueError, TypeError):
                    continue
    except OSError:
        return []
    return entries


def _content_blocks(entry):
    """Return the message content of an entry as a list of blocks.

    A string content is wrapped as a single synthetic text block so callers can
    treat both shapes uniformly.
    """
    message = entry.get("message")
    if not isinstance(message, dict):
        return []
    content = message.get("content")
    if isinstance(content, str):
        return [{"type": "text", "text": content}]
    if isinstance(content, list):
        return [block for block in content if isinstance(block, dict)]
    return []


def is_real_user_prompt(entry):
    """True when an entry is a genuine user prompt, not a tool result or meta.

    A real user prompt is ``type == "user"``, not ``isMeta``, whose content is
    text (a string, or blocks that are all ``text``). A user entry whose content
    carries a ``tool_result`` block is a tool result the turn produced, not a new
    prompt.
    """
    if entry.get("type") != "user" or entry.get("isMeta"):
        return False
    blocks = _content_blocks(entry)
    if not blocks:
        return False
    return all(block.get("type") == "text" for block in blocks)


def turn_entries(entries):
    """Return the entries belonging to the current turn.

    The current turn starts immediately after the last real user prompt. When no
    real user prompt is present every entry is treated as the current turn.
    """
    last_prompt = -1
    for index, entry in enumerate(entries):
        if is_real_user_prompt(entry):
            last_prompt = index
    return entries[last_prompt + 1:]


def _entry_text(entry):
    """Join the ``text`` blocks of an assistant entry."""
    parts = [
        block.get("text", "")
        for block in _content_blocks(entry)
        if block.get("type") == "text"
    ]
    return "\n".join(part for part in parts if part)


def final_assistant_text(turn):
    """Return the text of the last assistant message in the turn that has text."""
    for entry in reversed(turn):
        if entry.get("type") == "assistant":
            text = _entry_text(entry)
            if text:
                return text
    return ""


def _tool_uses(entries):
    """Yield ``(name, input_dict)`` for every ``tool_use`` block in the entries."""
    for entry in entries:
        for block in _content_blocks(entry):
            if block.get("type") == "tool_use":
                tool_input = block.get("input")
                yield block.get("name", ""), tool_input if isinstance(tool_input, dict) else {}


def has_active_cron(entries):
    """True when a ``CronCreate`` in the session was not undone by a later ``CronDelete``."""
    active = 0
    for name, _ in _tool_uses(entries):
        if name == "CronCreate":
            active += 1
        elif name == "CronDelete" and active > 0:
            active -= 1
    return active > 0


def turn_is_backed(turn):
    """True when the current turn set up a mechanism that will wake the assistant."""
    for name, tool_input in _tool_uses(turn):
        if name in TURN_MECHANISM_TOOLS:
            return True
        if name == "ScheduleWakeup" and not tool_input.get("stop"):
            return True
        if name in AGENT_TOOLS and tool_input.get("run_in_background"):
            return True
        if name == "Bash" and tool_input.get("run_in_background"):
            return True
    return False


def is_backed(entries, turn):
    """True when a promise in this turn is backed by a session or turn mechanism."""
    return has_active_cron(entries) or turn_is_backed(turn)


# --- promise detection --------------------------------------------------------

def strip_noncommittal(text):
    """Blank out fenced code blocks, inline code and quoted lines before matching.

    The spans are replaced with spaces rather than removed so that character
    offsets of the surviving prose are preserved for sentence extraction.
    """
    def blank(match):
        return re.sub(r"[^\n]", " ", match.group(0))

    text = re.sub(r"```.*?```", blank, text, flags=re.S)
    text = re.sub(r"`[^`\n]*`", blank, text)
    lines = []
    for line in text.split("\n"):
        if line.lstrip().startswith(">"):
            lines.append(" " * len(line))
        else:
            lines.append(line)
    return "\n".join(lines)


def _sentence_around(text, start, end):
    """Return the sentence of ``text`` spanning the ``[start, end)`` match, trimmed."""
    left = max(
        text.rfind(".", 0, start),
        text.rfind("?", 0, start),
        text.rfind("!", 0, start),
        text.rfind("\n", 0, start),
    )
    right_candidates = [pos for pos in (
        text.find(".", end),
        text.find("?", end),
        text.find("!", end),
        text.find("\n", end),
    ) if pos != -1]
    right = min(right_candidates) + 1 if right_candidates else len(text)
    return text[left + 1:right].strip()


def find_promise(text):
    """Return the promising sentence in ``text``, or ``None`` if there is none.

    Code, inline code and quoted lines are ignored, and a match whose sentence
    reads as conditioned on the user's own next action is not treated as a
    future-event promise.
    """
    cleaned = strip_noncommittal(text)
    for pattern in PROMISES:
        for match in pattern.finditer(cleaned):
            sentence = _sentence_around(cleaned, match.start(), match.end())
            if USER_TRIGGERED.search(sentence):
                continue
            return sentence or match.group(0).strip()
    return None


# --- decision -----------------------------------------------------------------

def _build_reason(count, quote):
    return (
        "Unbacked promise #{n} this session: '{quote}'. Nothing will wake you to "
        "act on this: an interactive assistant only runs again when the user sends "
        "a message, or when a mechanism it set up this session fires (a scheduled "
        "wakeup, a Monitor, a background Bash/Agent/Workflow, or a cron), and this "
        "turn set up none. Rewrite the response: either set up the mechanism now "
        "and say what it is and what ends it (it is session-only), or state plainly "
        "that it will not happen unless the user asks, and tell them what they can "
        "check themselves."
    ).format(n=count, quote=quote)


def evaluate(payload, entries, session_state):
    """Pure decision core.

    Given a Stop-hook ``payload``, the parsed transcript ``entries`` and the
    prior per-session state, return ``(decision, new_state, log_quote)`` where
    ``decision`` is the Stop-hook JSON dict (or ``None`` to allow the stop),
    ``new_state`` is the state to persist for the session, and ``log_quote`` is
    the promise text to append to the log (or ``None`` when nothing was logged).
    """
    state = dict(session_state) if isinstance(session_state, dict) else {}
    total = int(state.get("total", 0) or 0)
    streak = int(state.get("streak", 0) or 0)

    # stop_hook_active is false on the natural first stop of a turn; use it to
    # reset the per-turn consecutive-block streak.
    if not payload.get("stop_hook_active"):
        streak = 0

    turn = turn_entries(entries)
    text = final_assistant_text(turn)
    if not text:
        text = payload.get("last_assistant_message") or ""

    promise = find_promise(text) if text else None

    if promise is None or is_backed(entries, turn):
        state["total"] = total
        state["streak"] = 0
        return None, state, None

    if streak >= STREAK_CAP:
        # Avoid an endless loop on a false positive: release the stop after the
        # cap of consecutive blocks in this turn.
        state["total"] = total
        state["streak"] = 0
        return None, state, None

    total += 1
    streak += 1
    state["total"] = total
    state["streak"] = streak
    decision = {"decision": "block", "reason": _build_reason(total, promise)}
    return decision, state, promise


# --- Claude Code adapter ------------------------------------------------------

def state_dir():
    """The directory that holds the state and log files, created if missing."""
    path = os.path.join(os.path.expanduser("~"), ".claude", "state")
    try:
        os.makedirs(path, exist_ok=True)
    except OSError:
        pass
    return path


def _state_path():
    return os.path.join(state_dir(), "unbacked_promise_state.json")


def _log_path():
    return os.path.join(state_dir(), "unbacked_promise.log")


def _load_state():
    try:
        with open(_state_path(), "r", encoding="utf-8") as handle:
            data = json.load(handle)
        if isinstance(data, dict):
            return data
    except (OSError, ValueError):
        pass
    return {}


def _save_state(data):
    path = _state_path()
    try:
        tmp = path + ".tmp"
        with open(tmp, "w", encoding="utf-8") as handle:
            json.dump(data, handle)
        os.replace(tmp, path)
    except OSError:
        pass


def _append_log(session_id, count, quote):
    try:
        stamp = time.strftime("%Y-%m-%dT%H:%M:%S")
        with open(_log_path(), "a", encoding="utf-8") as handle:
            handle.write(json.dumps({
                "time": stamp,
                "session_id": session_id,
                "count": count,
                "promise": quote,
            }) + "\n")
    except OSError:
        pass


def _run_stdin():
    try:
        payload = json.load(sys.stdin)
    except (ValueError, TypeError):
        sys.exit(0)
    if not isinstance(payload, dict):
        sys.exit(0)

    session_id = payload.get("session_id", "") or ""
    entries = load_entries(payload.get("transcript_path", ""))

    all_state = _load_state()
    session_state = all_state.get(session_id, {}) if session_id else {}

    decision, new_state, quote = evaluate(payload, entries, session_state)

    if session_id:
        all_state[session_id] = new_state
        _save_state(all_state)

    if decision is not None:
        _append_log(session_id, new_state.get("total", 0), quote)
        print(json.dumps(decision))
    sys.exit(0)


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv and argv[0] == "--stdin":
        _run_stdin()
        return

    # Positional mode for a non-Claude-Code adapter: read a payload JSON path and
    # print the decision (or an empty object) as JSON.
    if not argv:
        sys.stderr.write("usage: stop_promise_check.py --stdin | <payload.json>\n")
        sys.exit(2)
    try:
        with open(argv[0], "r", encoding="utf-8") as handle:
            payload = json.load(handle)
    except (OSError, ValueError):
        print("{}")
        sys.exit(0)
    entries = load_entries(payload.get("transcript_path", ""))
    decision, _, _ = evaluate(payload, entries, {})
    print(json.dumps(decision if decision is not None else {}))
    sys.exit(0)


if __name__ == "__main__":
    main()
