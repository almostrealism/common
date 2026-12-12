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
injected entries are not user prompts, while text and image prompts are). If that text contains a first-person
future commitment that depends on a later event, and the turn/session set up no
mechanism that would wake the assistant to honour it, the stop is blocked with
``{"decision": "block", "reason": ...}`` so the assistant has to rewrite the
reply. Commitments conditioned on the user's own next message ("if you want,
I'll..."), negated commitments, and direct commitments carried out within the
reply itself ("I'll tell you how below") are not future-event promises and are
left alone. Each commitment in a sentence is judged on its own clause. When the
transcript cannot be read the turn cannot be verified, and the stop is allowed.

A promise is *backed* when the session has a ``CronCreate`` whose job was not
later removed by a ``CronDelete`` of that job id, or the current turn started a ``ScheduleWakeup`` (not a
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

# A negated commitment ("I will not ...", "I'll never ...") is a refusal, not a promise.
NOT_NEGATED = r"(?!\s+(?:not|never)\b)"

# The later event a conditional promise waits on.
EVENT = (
    r"(?:lands?|finish(?:es|ed)?|complet(?:es|ed|e)|is done|are done|succeed(?:s|ed)?"
    r"|pass(?:es|ed)?|merge[sd]?|is merged|is ready|are ready|returns?|arrives?"
    r"|comes? back|reports?|goes green|is green|fails?|is up|is live)"
)

# Direct: "I'll let you know", "I will check back", "I'm going to monitor" ...
DIRECT_PROMISE = re.compile(
    I_WILL
    + NOT_NEGATED
    + r"\s+(?:(?!not\b|never\b)\w+\s+){0,2}(?:let you know|tell you|notify you|ping you|alert you"
    r"|report back|get back to you|check (?:back|again|in|on)|follow up|update you"
    r"|keep you (?:posted|updated|informed)|circle back|come back to|keep an eye"
    r"|keep watching|watch (?:for|it|the)|poll|monitor)",
    re.I,
)

CONDITIONAL_PROMISES = [
    # Conditional, event first: "once X finishes, I'll ..."
    re.compile(
        r"\b(?:when|once|after|as soon as)\b[^.?!\n]{0,140}?\b"
        + EVENT
        + r"\b[^.?!\n]{0,60}?"
        + I_WILL
        + r"\b"
        + NOT_NEGATED,
        re.I,
    ),
    # Conditional, promise first: "I'll ... once X finishes"
    re.compile(
        I_WILL
        + r"\b"
        + NOT_NEGATED
        + r"[^.?!\n]{0,140}?\b(?:when|once|after|as soon as)\b[^.?!\n]{0,100}?\b"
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
    r"|\bthe user(?:'s)? (?:\w+ )?(?:confirm|say|repl|approve|ask|answer|decide"
    r"|respond|send|want|ready|choose|pick|review|give)"
    r"|\bif you\b|\bwhen you\b|\bonce you\b|\bafter you\b"
    r"|\byour (?:go-ahead|answer|reply|approval|call)",
    re.I,
)

# A direct commitment carried out within the reply itself ("I'll tell you how
# below") is not a future promise, unless a later-event condition also applies.
SAME_TURN = re.compile(
    r"\b(?:below|right now|as follows|the following"
    r"|in (?:this|my) (?:reply|message|response|answer))\b|(?<!for )\bnow\b",
    re.I,
)

# Where one commitment clause ends and the next begins within a sentence.
CLAUSE_BREAK = re.compile(r",?\s+(?:and|but|then)\s+|;", re.I)

# Tools that, if used in the current turn, will wake the assistant to act.
TURN_MECHANISM_TOOLS = {"Monitor", "Workflow"}
# The subagent-spawn tool surfaces under either of these names.
AGENT_TOOLS = {"Agent", "Task"}

STREAK_CAP = 4


# --- transcript parsing -------------------------------------------------------

def load_entries(transcript_path):
    """Parse a Claude Code transcript JSONL file into a list of entry dicts.

    Returns ``None`` when the path is missing or unreadable, so a caller can
    tell an unverifiable turn from an empty transcript. Malformed lines and
    lines whose JSON value is not an object are skipped individually.
    """
    if not transcript_path:
        return None
    entries = []
    try:
        with open(transcript_path, "r", encoding="utf-8") as handle:
            for line in handle:
                line = line.strip()
                if not line:
                    continue
                try:
                    entry = json.loads(line)
                except (ValueError, TypeError):
                    continue
                if isinstance(entry, dict):
                    entries.append(entry)
    except (OSError, UnicodeDecodeError):
        return None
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
        return [{"type": "text", "text": content}] if content.strip() else []
    if isinstance(content, list):
        return [block for block in content if isinstance(block, dict)]
    return []


def is_real_user_prompt(entry):
    """True when an entry is a genuine user prompt, not a tool result or meta.

    A real user prompt is ``type == "user"``, not ``isMeta``, with non-empty
    content (a string, or blocks such as ``text`` and ``image``). A user entry
    whose content carries a ``tool_result`` block is a tool result the turn
    produced, not a new prompt.
    """
    if entry.get("type") != "user" or entry.get("isMeta"):
        return False
    blocks = _content_blocks(entry)
    if not blocks:
        return False
    return not any(block.get("type") == "tool_result" for block in blocks)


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
    """Yield ``(name, input_dict, tool_use_id)`` for every ``tool_use`` block in the entries."""
    for entry in entries:
        for block in _content_blocks(entry):
            if block.get("type") == "tool_use":
                tool_input = block.get("input")
                yield (block.get("name", ""),
                       tool_input if isinstance(tool_input, dict) else {},
                       block.get("id"))


def _result_text(block):
    """Flatten the content of a ``tool_result`` block to a string."""
    content = block.get("content")
    if isinstance(content, str):
        return content
    if isinstance(content, list):
        return "\n".join(part.get("text", "") for part in content
                         if isinstance(part, dict) and isinstance(part.get("text"), str))
    return ""


def _tool_results(entries):
    """Map each ``tool_use_id`` to the text of its ``tool_result``."""
    results = {}
    for entry in entries:
        for block in _content_blocks(entry):
            if block.get("type") == "tool_result" and block.get("tool_use_id"):
                results[block["tool_use_id"]] = _result_text(block)
    return results


def has_active_cron(entries):
    """True when a ``CronCreate`` in the session was not undone by a ``CronDelete`` of its job.

    A ``CronDelete`` names the job id that ``CronCreate`` returned in its tool
    result, so a delete removes only the created job whose result carries that
    id. A delete matching no known job (stale, duplicate, or for a job whose
    result is unavailable) removes nothing.
    """
    results = _tool_results(entries)
    active = []
    for name, tool_input, use_id in _tool_uses(entries):
        if name == "CronCreate":
            active.append(results.get(use_id, ""))
        elif name == "CronDelete":
            job_id = str(tool_input.get("id") or "").strip()
            if not job_id:
                continue
            # Match the id on token boundaries so a short id does not cancel an
            # unrelated job whose result merely contains it as a substring.
            token = re.compile(r"\b" + re.escape(job_id) + r"\b")
            for index, result in enumerate(active):
                if token.search(result):
                    del active[index]
                    break
    return bool(active)


def turn_is_backed(turn):
    """True when the current turn set up a mechanism that will wake the assistant."""
    for name, tool_input, _ in _tool_uses(turn):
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
    """Blank out fenced code, inline code, double-quoted spans and quoted lines before matching.

    Both Markdown fence markers (``` and ~~~) are recognised, but only when the
    opening marker begins a line (optionally indented), as a Markdown fence must;
    a delimiter appearing mid-sentence in prose is not treated as a fence and so
    cannot suppress the rest of the reply. A fence left open at the end of the
    reply is blanked to the end of the text. A double-quoted span on one line is
    an example being discussed, not the assistant's own commitment, and is
    blanked whatever its length.

    The spans are replaced with spaces rather than removed so that character
    offsets of the surviving prose are preserved for sentence extraction.
    """
    def blank(match):
        return re.sub(r"[^\n]", " ", match.group(0))

    text = re.sub(r"^[ \t]*(```|~~~).*?(?:^[ \t]*\1|\Z)", blank, text,
                  flags=re.S | re.M)
    text = re.sub(r"`[^`\n]*`", blank, text)
    text = re.sub(r'"[^"\n]+"|“[^”\n]+”', blank, text)
    lines = []
    for line in text.split("\n"):
        if line.lstrip().startswith(">"):
            lines.append(" " * len(line))
        else:
            lines.append(line)
    return "\n".join(lines)


def commitment_clauses(sentence):
    """Split a sentence into one clause per first-person commitment.

    Each clause runs from its lead-in to the start of the next commitment. The
    first commitment's lead-in is the start of the sentence; a later one's is the
    text after the last clause break (", and", "; ", ...) following the previous
    commitment, so "if you want, I'll X, and I'll Y" gives the condition to X
    only. A sentence without a commitment yields no clauses.
    """
    starts = [match.start() for match in re.finditer(I_WILL, sentence, re.I)]
    if not starts:
        return []
    bounds = [0]
    for previous, start in zip(starts, starts[1:]):
        breaks = list(CLAUSE_BREAK.finditer(sentence, previous, start))
        if breaks:
            bounds.extend([breaks[-1].start(), breaks[-1].end()])
        else:
            bounds.extend([start, start])
    bounds.append(len(sentence))
    return [sentence[bounds[i]:bounds[i + 1]].strip() for i in range(0, len(bounds), 2)]


def is_promise_clause(clause):
    """True when a single commitment clause is a future-event promise.

    A clause conditioned on the user's own next action is not one. A direct
    commitment ("I'll tell you ...") carried out within the reply itself is not
    one either, unless a later-event condition also applies to it.
    """
    if USER_TRIGGERED.search(clause):
        return False
    if any(pattern.search(clause) for pattern in CONDITIONAL_PROMISES):
        return True
    return bool(DIRECT_PROMISE.search(clause)) and not SAME_TURN.search(clause)


def _sentence_is_promise(sentence):
    """True when a sentence contains a commitment clause that is a future promise."""
    return any(is_promise_clause(clause) for clause in commitment_clauses(sentence.strip()))


def find_promise(text):
    """Return the promising sentence in ``text``, or ``None`` if there is none.

    Code, inline code, double-quoted spans and quoted lines are ignored, and each
    commitment in a sentence is judged on its own clause (see
    ``commitment_clauses``). Detection runs on the blanked copy so ignored spans
    cannot match, but the sentence returned is sliced from the original ``text``
    at the same offsets, so the quoted reason shows the real wording rather than
    the blanked-out spaces. ``strip_noncommittal`` preserves character offsets.
    """
    cleaned = strip_noncommittal(text)
    start = 0
    for match in re.finditer(r"[.?!\n]", cleaned):
        if _sentence_is_promise(cleaned[start:match.start()]):
            return text[start:match.start()].strip()
        start = match.end()
    if _sentence_is_promise(cleaned[start:]):
        return text[start:].strip()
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


def _as_count(value):
    """A non-negative integer counter from a persisted state value; invalid values count as zero."""
    try:
        return max(int(value or 0), 0)
    except (ValueError, TypeError):
        return 0


def evaluate(payload, entries, session_state):
    """Pure decision core.

    Given a Stop-hook ``payload``, the parsed transcript ``entries`` (``None``
    when the transcript could not be read, which allows the stop) and the
    prior per-session state, return ``(decision, new_state, log_quote)`` where
    ``decision`` is the Stop-hook JSON dict (or ``None`` to allow the stop),
    ``new_state`` is the state to persist for the session, and ``log_quote`` is
    the promise text to append to the log (or ``None`` when nothing was logged).
    """
    state = dict(session_state) if isinstance(session_state, dict) else {}
    total = _as_count(state.get("total"))
    streak = _as_count(state.get("streak"))

    # stop_hook_active is false on the natural first stop of a turn; use it to
    # reset the per-turn consecutive-block streak.
    if not payload.get("stop_hook_active"):
        streak = 0

    if entries is None:
        # The transcript could not be read, so whether the turn set up a
        # mechanism cannot be verified: fail open.
        state["total"] = total
        state["streak"] = 0
        return None, state, None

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
    if not isinstance(session_state, dict):
        session_state = {}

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
    if not isinstance(payload, dict):
        print("{}")
        sys.exit(0)
    entries = load_entries(payload.get("transcript_path", ""))
    decision, _, _ = evaluate(payload, entries, {})
    print(json.dumps(decision if decision is not None else {}))
    sys.exit(0)


if __name__ == "__main__":
    main()
