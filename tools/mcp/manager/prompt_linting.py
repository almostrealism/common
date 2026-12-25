"""
Prompt linting for the AR Manager MCP server.

Scans a submitted prompt for instructions that describe work the harness, not
the agent, carries out. Two such instructions live here:

- commit sequencing — the project's agents commit once; a prompt that tells one
  to split its work across several commits produces a branch nobody asked for.
- pull-request creation — the controller opens a job's pull request on success
  (and only when ``auto_create_pr`` is set); a prompt that tells the agent to
  open one instead produces a pushed branch with no pull request.

Kept apart from ``server`` so the pattern sets and their exemptions can be read
as one piece, and re-exported there because callers and tests reach them by
that name.
"""

import re


# Verbs that make a commit reference a READ rather than an instruction to
# produce one. "diff commit 123 against its parent" names an existing commit;
# "Commit 1: add the parser" plans a new one. The bare commit-number pattern
# below cannot tell them apart on its own, and rejecting the read case sent
# operators hunting for the allow_commit_language escape hatch.
# Kept deliberately narrow. Generic words that merely often appear near a
# commit reference — "before", "after", "since", "check" — would exempt
# instructions too ("commit this before running the tests"), turning a
# narrowed heuristic into a disabled one. Only verbs that make the commit the
# OBJECT OF AN INSPECTION belong here.
_COMMIT_READ_CONTEXT = re.compile(
    r"\b(?:diff|compare|revert|reverting|inspect|examine|review|reviewing|"
    r"cherry-?pick|analyse|analyze|look\s+at|refer\s+to|based\s+on)\b",
    re.IGNORECASE)

# Each entry is (pattern, reason, exemption). A line matching `pattern` is a
# violation unless `exemption` also matches it — which is how a read-only
# reference to an existing commit is distinguished from an instruction to
# create commits. Most patterns need no exemption because their wording is
# already imperative.
#
# The commit-number pattern accepts at most six digits. Git abbreviates a hash
# to at least seven characters, and a hash made only of decimal digits
# ("see commit 4093218875") names an existing commit, not a planned one.
_COMMIT_SEQUENCING_PATTERNS = [
    (re.compile(r"\bcommit\s+\d{1,6}\b", re.IGNORECASE),
     "commit-number phrase (e.g. \"Commit 1\", \"commit 2\")",
     _COMMIT_READ_CONTEXT),
    (re.compile(r"\bfirst\s+commit\b", re.IGNORECASE),
     '"first commit" phrase', None),
    (re.compile(r"\bnext\s+commit\b", re.IGNORECASE),
     '"next commit" phrase', None),
    (re.compile(r"\bfinal\s+commit\b", re.IGNORECASE),
     '"final commit" phrase', None),
    (re.compile(r"\bas\s+(?:its\s+own|separate|individual)\s+commits?\b", re.IGNORECASE),
     '"as separate/individual commits" phrase', None),
    (re.compile(r"\b(?:in|across|over)\s+\d+\s+commits?\b", re.IGNORECASE),
     '"in/across/over N commits" phrase', None),
    (re.compile(
        r"\b(?:your|the)\s+commit\s+message\s+(?:should|will|must)\b", re.IGNORECASE),
     '"commit message should/will/must" phrase', None),
    (re.compile(
        r"\bcommit\s+(?:this|that|each|the)\s+(?:as|with|before)\b", re.IGNORECASE),
     '"commit this/that/each/the as/with/before" phrase', None),
    (re.compile(
        r"\bcommit\s+(?:between|after|before)\s+(?:each|every)\b", re.IGNORECASE),
     '"commit between/after/before each/every" phrase', None),
]

# Minimum prompt length below which the commit linter is skipped (false-positive
# ratio is too high on very short strings and they almost never contain the
# multi-word phrases we are looking for).
_COMMIT_LINTER_MIN_LEN = 50

# A negation that governs the match directly after it: anchored to the end of
# the text preceding the match, with at most two words between ("do not
# open", "do not try to open", "never use github_create_pr"). See
# _clause_scoped_hit for why a looser negation is not enough.
_PR_INSTRUCTION_NEGATION = re.compile(
    r"\b(?:do\s+not|don't|never|no\s+need\s+to|must\s+not|should\s+not)"
    r"(?:\s+[\w']+){0,2}\s*$",
    re.IGNORECASE)

# Each entry is (pattern, reason, exemption), the same triple shape as the
# commit patterns. A match of `pattern` is a violation unless `exemption` also
# matches; for the PR linter only the text before the match in its clause counts.
#
# The verb pattern is an instruction to CREATE a pull request, guarded on both
# sides so it does not match a reference to an existing one:
#   - the leading negative lookbehinds suppress an adjectival "open"/"opening"
#     preceded by a determiner or similar word ("update the open PR
#     description", "the branch already has an open PR", "if there is no open
#     PR"); the list is a heuristic, and an adjectival "open" after a word not
#     on it still matches — the allow_pr_instruction override covers that.
#   - a plural noun ("open PRs", "open pull requests") never matches, because
#     the \b after the noun fails before the trailing "s".
#   - the trailing negative lookahead excludes a PR noun followed by a word
#     that makes the phrase a reference to an existing pull request's artifact
#     ("submit the PR review", "update the PR description", "reply on the PR
#     thread"), so only an instruction to open the pull request itself matches.
# Each lookbehind alternative is a single fixed-width term, which Python's re
# requires.
_PR_INSTRUCTION_PATTERNS = [
    (re.compile(
        r"(?<!\bthe\s)(?<!\ban\s)(?<!\ba\s)(?<!\bon\s)(?<!\bits\s)"
        r"(?<!\bthis\s)(?<!\byour\s)(?<!\bhas\s)(?<!\bhad\s)(?<!\bno\s)"
        r"(?<!\bany\s)(?<!\bexisting\s)(?<!\balready\s)"
        r"\b(?:open|opens|opening|create|creates|creating|raise|raises|"
        r"raising|file|files|filing|submit|submits|submitting)\s+"
        r"(?:a|an|the|your|this|its)?\s*(?:new\s+|draft\s+)?"
        r"(?:pull\s+request|PR)\b"
        r"(?!\s+(?:review|reviews|comment|comments|description|descriptions|"
        r"thread|threads|page|link|url|number|#))",
        re.IGNORECASE),
     "pull-request creation instruction (e.g. \"open a PR\", "
     "\"create a pull request\")",
     _PR_INSTRUCTION_NEGATION),
    (re.compile(r"\bgithub_create_pr\b", re.IGNORECASE),
     "github_create_pr tool invocation",
     _PR_INSTRUCTION_NEGATION),
]

# Clause boundaries for the clause-scoped exemption (see _scan_lines and
# _clause_scoped_hit). A negation cannot reach past the clause it sits in, so a
# line that negates one instruction but gives another in a later clause is
# still flagged; within a clause the negation exempts only the match it
# directly precedes.
_CLAUSE_SPLIT = re.compile(r"[;.]")


def _clause_scoped_hit(line: str, pattern, exemption) -> bool:
    """Report whether any ``;``/``.``-delimited clause of ``line`` contains a
    match of ``pattern`` that ``exemption`` does not cancel.

    Each match is judged on its own. ``exemption`` is searched in the text that
    precedes that match within the clause — between the end of the previous
    match (or the clause start) and this match's start. For the PR linter the
    exemption is anchored to the end of that span, so only a negation that
    directly governs the matched verb or tool name cancels it. A negation of a
    different action earlier in the clause does not: "Do not push to master,
    then open a PR instead" and "Do not open a PR, but call github_create_pr"
    are both hits, as are "Do not open a PR, but open a PR anyway" and "Open a
    PR, but do not open a PR", while "Do not open a PR, the harness does"
    passes. Splitting into clauses first keeps a negation in one clause from
    reaching a match in a later one ("Do not open a PR; open a PR anyway").
    """
    for clause in _CLAUSE_SPLIT.split(line):
        prev_end = 0
        for match in pattern.finditer(clause):
            preceding = clause[prev_end:match.start()]
            prev_end = match.end()
            if exemption is not None and exemption.search(preceding):
                continue
            return True
    return False


def _scan_lines(prompt: str, patterns: list, clause_scoped: bool = False) -> list:
    """Scan ``prompt`` line by line against ``patterns``.

    ``patterns`` is a list of ``(pattern, reason, exemption)`` triples. A line
    is a violation when a ``pattern`` matches and its ``exemption`` (when not
    ``None``) does not. The first non-exempt pattern wins per line; a pattern
    whose exemption cancels it is skipped so a later pattern can still match.

    When ``clause_scoped`` is ``False`` (the commit linter), both the pattern
    and its exemption are tested against the whole line. When ``True`` (the PR
    linter), the pattern is located in a single ``;``/``.``-delimited clause
    and the exemption is tested only against the text that precedes each match
    within that clause (see ``_clause_scoped_hit``), so a negation in a
    different clause, after the match, or governing a different action earlier
    in the clause, does not cancel it. The reported
    line number is always the original line's.

    Returns a list of ``(line_number, snippet, reason)`` tuples — one per
    matched line. This function is pure (no I/O) and best-effort.
    """
    violations = []
    for lineno, line in enumerate(prompt.splitlines(), 1):
        for pattern, reason, exemption in patterns:
            if clause_scoped:
                if not _clause_scoped_hit(line, pattern, exemption):
                    continue
            else:
                if not pattern.search(line):
                    continue
                if exemption is not None and exemption.search(line):
                    continue
            snippet = line.strip()[:120]
            violations.append((lineno, snippet, reason))
            break  # one violation entry per line, first pattern wins
    return violations


def _lint_prompt_for_commit_sequencing(prompt: str) -> list:
    """Scan ``prompt`` for forbidden commit-sequencing phrases.

    Returns a list of ``(line_number, snippet, reason)`` tuples — one per
    matched line (first matching pattern wins per line).  Returns an empty
    list when the prompt is short (< 50 chars) or contains no matches.

    This function is pure (no I/O) and intentionally best-effort: it may
    produce false positives for prompts that quote commit messages or use
    the word "commit" in an unrelated context.  Callers that need to bypass
    the check should pass ``allow_commit_language=True`` to
    ``workstream_submit_task``.
    """
    if len(prompt) < _COMMIT_LINTER_MIN_LEN:
        return []
    return _scan_lines(prompt, _COMMIT_SEQUENCING_PATTERNS, clause_scoped=False)


def _lint_prompt_for_pr_instructions(prompt: str) -> list:
    """Scan ``prompt`` for instructions to open, create or raise a pull request.

    Returns a list of ``(line_number, snippet, reason)`` tuples — one per
    matched line (first matching pattern wins per line). Returns an empty list
    when the prompt contains no matches.

    Unlike the commit linter there is no minimum-length gate: "open a PR" is a
    short, unambiguous instruction and a short prompt must not slip past the
    check. The negation exemption is clause-scoped (see ``_scan_lines``).

    This function is pure (no I/O) and intentionally best-effort: "open" in the
    sense of *view* ("open PR 1239 and read its comments") is still matched.
    Callers that need to bypass the check should pass
    ``allow_pr_instruction=True`` to ``workstream_submit_task``.
    """
    return _scan_lines(prompt, _PR_INSTRUCTION_PATTERNS, clause_scoped=True)
