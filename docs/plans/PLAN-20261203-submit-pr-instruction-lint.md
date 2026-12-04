---
status: completed
created: 2026-12-03
closed: 2026-12-04
tracker: [c70dcf14-3da5-4a7f-b4c9-595ff9297f37]
---

# Refuse job prompts that tell the agent to open a pull request

**Tracker task:** c70dcf14-3da5-4a7f-b4c9-595ff9297f37 — "workstream_submit_task: when a
prompt tells the agent to open a PR, remind the caller to use auto_create_pr instead"
(targeted at the release under development; see the root `pom.xml` version).

## Motivation

Coding agents do not open pull requests. The controller opens one when a job succeeds,
and only when the submission set `auto_create_pr` (`payload["autoCreatePr"]` in
`workstream_submit_task`, then `AutoPrContext`/`GitHubProxyHandler` on the controller).
Some callers of `workstream_submit_task`, such as the owner's manager session or another
dispatching agent, write "open the PR against master" into the prompt and leave
`auto_create_pr` off. The job pushes its commits and ends SUCCESS, but no pull request
exists, so nobody sees the work until someone notices. Two jobs on 2026-12-03 ended this
way, and their pull requests (#1237, #1238) had to be opened by hand.

The fix is aimed at the **calling agent**. The submission is refused, and the refusal
explains the right mechanism. Nothing changes for the coding agent.

## Scope

In scope (all under `tools/mcp/manager/`, plus one Java discovery-test assertion in
`flowtree/runtime/src/test/java/io/flowtree/jobs/McpToolDiscoveryTest.java`):

1. A phrase matcher that finds an instruction to open, create or raise a pull request
   in a prompt.
2. A refusal in `workstream_submit_task` when the matcher fires and `auto_create_pr` is
   false.
3. A new override parameter, `allow_pr_instruction: bool = False`.
4. Guidance in the docstrings of `auto_create_pr` and the new parameter, and a short
   section in `tools/mcp/manager/README.md`.
5. Unit tests.

Out of scope:

- **Agent-side behaviour.** The agent prompts, the harness and the controller's
  auto-PR logic stay as they are.
- **The controller's `/api/submit`.** CI submits through `tools/ci/submit-agent-job.sh`,
  which posts to the controller directly. Those prompts never pass through this check.
  That is fine: CI rounds that need a pull request already set `AUTO_CREATE_PR`. The
  task targets orchestrating callers of the MCP tool. A Java mirror of the check would
  be a separate task, and this plan does not propose one.
- **Shell jobs.** A shell job's prompt is already blanked before linting.

## Approach

### 1. The matcher: `tools/mcp/manager/prompt_linting.py`

This module already holds the commit-sequencing linter (`_COMMIT_SEQUENCING_PATTERNS`,
`_lint_prompt_for_commit_sequencing`). Its purpose is "instructions in a prompt that the
harness, not the agent, carries out". Pull-request creation is the second instance of
that, so the new matcher belongs here rather than in a new module. The module docstring
will be widened to cover both. The file is 91 lines, well under the 1600-line Python cap.

Add the following:

- `_PR_INSTRUCTION_PATTERNS`, a short list of `(pattern, reason, exemption)`
  entries (the same triple shape as `_COMMIT_SEQUENCING_PATTERNS`; see the
  shared-helper note below), all case-insensitive and matched per line:
  - verb + optional article + PR noun, guarded on both sides so the match is an
    instruction to *create* a pull request and not a reference to an existing
    one:
    `(?<!\bthe\s)(?<!\ban\s)(?<!\ba\s)(?<!\bon\s)(?<!\bits\s)(?<!\bthis\s)(?<!\byour\s)(?<!\bhas\s)(?<!\bhad\s)(?<!\bno\s)(?<!\bany\s)(?<!\bexisting\s)(?<!\balready\s)\b(?:open|opens|opening|create|creates|creating|raise|raises|raising|file|files|filing|submit|submits|submitting)\s+(?:a|an|the|your|this|its)?\s*(?:new\s+|draft\s+)?(?:pull\s+request|PR)\b(?!\s+(?:review|reviews|comment|comments|description|descriptions|thread|threads|page|link|url|number|#))`.
    This covers "open the PR", "open a pull request", "create a PR", "raise a PR",
    "opens the PR against master", "open a draft PR", "open PR against master"
    (no article), "filing a PR" and "submitting a PR". Every verb is listed in
    all of its forms; an earlier draft listed only bare `file`/`submit`, so
    "filing a PR" and "submitting a PR" slipped through.

    The leading negative lookbehinds stop *adjectival* "open"/"opening" from
    matching: in "update the open PR description", "reply on the open pull
    request", "the branch already has an open PR", "if there is no open PR",
    "push to the existing open PR branch" and "check any open PR", "open" is an
    adjective on the noun, preceded by a determiner or similar word (`the`/`an`/
    `a`/`on`/`its`/`this`/`your`/`has`/`had`/`no`/`any`/`existing`/`already`),
    and the lookbehind suppresses it. Without the last four, the first draft of
    this pattern flagged "if there is no open PR", "the existing open PR" and
    "any open PR". The list is a heuristic: an adjectival "open" after a word
    not on it still matches (see Open questions), and the override covers it.
    A plural noun ("open PRs", "open pull requests") never matches, because `\b`
    after the noun fails before the `s`. The trailing
    negative lookahead excludes a PR noun followed by a word that makes the
    phrase a reference to an existing pull request's artifact — "submit the PR
    **review**", "update the PR **description**", "reply on the PR **thread**" —
    so only an instruction to open the pull request itself matches. Each
    lookbehind alternative is a single fixed-width term, which Python's `re`
    requires.
  - the tool name: `\bgithub_create_pr\b`.
- `_PR_INSTRUCTION_NEGATION`, a narrow exemption for a clause that tells the agent *not*
  to open one: `\b(?:do\s+not|don't|never|no\s+need\s+to|must\s+not|should\s+not)\b`
  placed before the verb **within the same clause** as the match. The exemption is
  scoped to the clause, not the whole line: `_scan_lines` splits each line on clause
  boundaries (`;` and `.`) and applies the negation only to the clause that contains the
  matched verb. So "Do not open a PR; the harness does" passes (the negation and the verb
  share a clause), while "Do not push to master; open a PR instead" is still flagged —
  its second clause instructs the agent to open one and carries no negation. A
  whole-line exemption would wrongly accept the second phrasing; see Open question 5.
- `_lint_prompt_for_pr_instructions(prompt) -> list` returns
  `(line_number, snippet, reason)` tuples. It has the same shape and the same
  first-match-per-line rule as `_lint_prompt_for_commit_sequencing`. To avoid
  duplicating the line loop, both functions will share one private
  `_scan_lines(prompt, patterns, clause_scoped)` helper inside the module. Two differences
  between the two linters have to survive that sharing:
  - **Per-pattern exemption, and its scope.** The commit patterns are
    `(pattern, reason, exemption)` triples, where a third-element regex
    (`_COMMIT_READ_CONTEXT`) cancels a match. The PR patterns carry their
    exemption the same way — `(pattern, reason, _PR_INSTRUCTION_NEGATION)` — so
    both lists are the same triple shape and `_scan_lines` applies the third
    element uniformly (a `None` third element means "no exemption"). The regex
    guards above are *inside* the pattern; the exemption is applied on top. The
    two linters differ only in the **span** the exemption is tested against, and
    that span is a parameter of `_scan_lines` (`clause_scoped: bool`): the commit
    linter leaves it off, so `_COMMIT_READ_CONTEXT` cancels a match anywhere on
    the same line, exactly as today — the shared helper must not change
    `TestSubmitCommitLanguageLinter`/`TestCommitLanguageReadContext` behaviour;
    the PR linter turns it on, so `_PR_INSTRUCTION_NEGATION` cancels a match only
    when the negation sits in the same `;`/`.`-delimited clause as the matched
    verb. The line number reported is the original line's, not the clause's.
  - **Minimum length.** `_COMMIT_LINTER_MIN_LEN = 50` is a property of the
    commit linter, not of the scan. It stays in `_lint_prompt_for_commit_sequencing`,
    which returns early before calling `_scan_lines`; `_scan_lines` itself does
    no length check. The PR matcher applies **no** minimum length — "open a PR"
    is a short, unambiguous instruction and a short prompt must not slip past
    the check — so `_lint_prompt_for_pr_instructions` calls `_scan_lines`
    directly.

**The existing-PR exception** ("update the PR description", "reply on the PR") needs no
GitHub lookup. The verbs the matcher fires on are *open/create/raise/file/submit*, so
lines built on `update`, `edit`, `reply`, `comment` and `read` do not match, with or
without an open pull request. The two cases that *look* like exceptions but share a verb
with the matcher — adjectival "open" ("update the **open** PR description", "the branch
has an **open** PR") and "submit the PR **review**" — are handled by the lookbehind and
lookahead guards described above, not by a verb filter alone. This meets the requirement
("only instructions to open/create one count") without a network call in the submit
path. Tests will pin all of these down.

The matcher will be re-exported from `server.py` next to `_lint_prompt_for_commit_sequencing`,
which is the same name-based access the submit module and tests already use.

### 2. The refusal: `tools/mcp/manager/workstream_submit_tools.py`

Add `allow_pr_instruction: bool = False` to the `workstream_submit_task` signature.
It goes **after** `inactivity_timeout_seconds`, because the in-file comment requires any
new parameter to follow the legacy positional slots.

Directly after the commit-language linter block (the `if not allow_commit_language:`
branch), add the following:

```python
if not auto_create_pr and not allow_pr_instruction:
    pr_hits = server._lint_prompt_for_pr_instructions(prompt)
    if pr_hits:
        return _pr_instruction_rejection(pr_hits)
```

`_pr_instruction_rejection` is a module-private builder like `_operator_only_rejection`.
It returns `{"ok": False, "error": ..., "next_steps": [...]}`, whose error says, in this
order:

- the lines that matched (line number, reason, snippet), in the format the other linters
  use;
- coding agents cannot reliably open pull requests: the harness opens one, and only when
  `auto_create_pr=true` is set;
- the official mechanism is `auto_create_pr=true`, plus `create_pr_as_draft=true` when
  the pull request carries a plan that awaits approval;
- a pull-request instruction in the prompt produces a pushed branch with no pull request,
  so the work is invisible until someone notices;
- resubmit with `auto_create_pr=true` and remove the instruction from the prompt;
- if the job really must open a pull request itself, pass `allow_pr_instruction=true`.

`next_steps` repeats the resubmit action and the override.

With `auto_create_pr=true` the phrase is harmless, so the check is skipped. A rejected
submission never reaches the controller, so it never creates a workstream or a job.

### 3. Docstrings and README

- `auto_create_pr`: add that this flag is the **only** way the controller opens a job's
  pull request — it does so on success — that coding agents do not reliably open pull
  requests themselves, and that a prompt telling the agent to open one while this flag is
  false is refused unless the caller deliberately overrides with `allow_pr_instruction`
  (see that parameter). The "only" is about the controller's path, not an absolute: a job
  can still open its own pull request when the caller sets `allow_pr_instruction`, which is
  the exceptional case that parameter exists for.
- `allow_pr_instruction`: the escape hatch, worded like `allow_commit_language`. It is
  for the rare job that must open a pull request itself. Most callers should set
  `auto_create_pr` instead.
- `tools/mcp/manager/README.md`: one short subsection beside "Test Execution Limits"
  that describes the check, the existing-PR non-match and the override.

### 4. Tests

`test_workstream_submit.py` is already at 1519 lines, against a 1600-line cap. The tests
therefore go in a new file, `tools/mcp/manager/test_prompt_pr_lint.py`. It follows the
`unittest` style and the `_controller_post` mocking that `TestSubmitCommitLanguageLinter`
uses.

Matcher unit tests:

- Each example phrase is detected: "open the PR", "open a pull request",
  "create a PR", "raise a PR", "github_create_pr", "opens the PR against master",
  "Open a draft PR", "open PR against master", "filing a PR", "submitting a PR".
- These are not flagged: "update the PR description", "reply on the PR",
  "read the PR review comments", "do not open a PR, the harness does",
  "PR #1230 fixed this", and an empty or short prompt.
- These share a verb with the matcher but are still not flagged (the guard
  cases): "update the open PR description", "reply on the open pull request",
  "the branch already has an open PR", "if there is no open PR, stop",
  "push to the existing open PR branch", "check any open PR for conflicts"
  (adjectival "open"), and "submit the PR review" (an existing PR's artifact).
- Clause-scoped negation: "Do not open a PR; the harness does" is not flagged
  (the negation and the verb share a clause), but "Do not push to master; open a
  PR instead" **is** flagged — the negation sits in the first clause and the
  open-a-PR instruction in the second, so the clause-scoped exemption does not
  reach it. This pins down the choice behind Open question 5.

Submission tests (with the controller post mocked):

- A prompt containing an instruction with `auto_create_pr=False` is refused. The error
  names `auto_create_pr=true`, `create_pr_as_draft` and the matched line, and
  `_controller_post` is not called.
- The same prompt with `allow_pr_instruction=True` is accepted and posted.
- The same prompt with `auto_create_pr=True` is accepted. The payload carries
  `autoCreatePr`.
- A prompt that says "update the PR description and reply on the PR" is accepted with
  `auto_create_pr=False`. This is the existing-PR case.

The Java side gets one assertion in `McpToolDiscoveryTest.managerToolParametersAreProperlyDeclaredInSignatures`:
`workstream_submit_task` declares `allow_pr_instruction`. This follows
`tools/mcp/CLAUDE.md`, step 5. No new tool is added, so the tool registries and
`McpConfigBuilder` do not change.

## Success criteria

- `workstream_submit_task` refuses a coding-agent prompt that tells the agent to open,
  create or raise a pull request when `auto_create_pr` is false. The refusal message
  carries all four points the task lists.
- `allow_pr_instruction=true` and `auto_create_pr=true` each let the same prompt through.
- Update/reply instructions about an existing pull request are not flagged: every
  "not flagged" and guard-case phrase listed under Tests passes. ("Open" in the sense
  of *view* is still flagged; that false positive is accepted, see Open question 4.)
- The `auto_create_pr` docstring carries the guidance.
- These pass:
  `python -m pytest tools/mcp/manager/test_prompt_pr_lint.py`,
  the existing `TestSubmitCommitLanguageLinter` and `TestCommitLanguageReadContext`
  node ids (the shared line-scanner must not change their behaviour), and
  `McpToolDiscoveryTest` (module `flowtree/runtime`, run through the test runner with
  `test_classes`).
- `scripts/check-python-file-lengths.sh`, the inline-comment check and the
  temporary-identifier check pass on the diff.

## Dependencies

None. The task has no `blocked_by` entries, and the parts it builds on are already on
master: `auto_create_pr`/`create_pr_as_draft` and the commit-language linter. The work
runs anywhere, so no workstream settings file is needed.

## Open questions

1. **Third-person statements.** "The harness opens the PR for you" matches the verb
   pattern. The plan exempts only explicit negations. Should a subject of "harness" or
   "controller" also be exempt? The override covers it either way. The plan's default is
   no exemption, because such a sentence in a prompt with `auto_create_pr=false` is
   itself wrong.
2. **Open-PR lookup.** The task frames the update/reply exception as applying "when the
   workstream's branch already has an open PR". The plan meets it by never matching
   those verbs, with no GitHub call. If the owner also wants "open the PR" to pass when
   a pull request already exists, that needs a `github_api` lookup in the submit path.
   The plan does not propose it, because the instruction is still misleading to the
   agent then.
3. **Direct `/api/submit` callers** are not covered, as stated under Scope. Mirroring
   the check in the controller would be a separate task if the owner wants it.
4. **"Open" meaning "view".** "Open PR 1239 and read its comments" or "open the PR's
   description" use "open" to mean *look at*, not *create*, and the pattern still
   matches them (a bare number after the noun is not excluded; only `#` is). With
   `auto_create_pr=false` such a prompt is refused and needs `allow_pr_instruction=true`
   or a reword ("read PR #1239"). The plan accepts this false positive, because
   telling the two meanings apart from the text alone is unreliable. If such prompts
   turn out to be common, excluding a noun followed by a number or `'s` is the narrow
   fix.
5. **Negation scope (resolved).** An earlier draft exempted the whole line when a
   negation appeared anywhere before the verb, which would wrongly accept "Do not push
   to master; open a PR instead" even though its second clause does instruct the agent
   to open one. The plan now scopes the negation to the matched verb's `;`/`.`-delimited
   clause (see "Per-pattern exemption, and its scope" under Approach), and the Tests
   section pins both phrasings down. The remaining judgement for the approver is only
   whether clause splitting on `;` and `.` is the right granularity, or whether a
   bounded word window before the verb would be clearer; the behaviour on the two test
   phrasings is the same either way.
6. **Adjectival "open" after unlisted words.** The lookbehind list is finite. "Rebase
   the still-open PR" or "the currently open PR" still matches. The override covers
   these; the list should not grow without a real prompt that needed it.
7. **Stacked refusals.** The commit-language block returns as soon as it fires, so a
   prompt that trips both linters is refused for commit language first and, once
   fixed, refused again for the pull-request instruction. That is acceptable for a
   rare case, but the implementation could instead collect both linters' hits and
   return one combined error. The plan's default is the simpler sequential order;
   the approver may prefer the combined error.

## Estimated complexity

Small: one matcher, one refusal branch, docstrings, one new test file and one Java
assertion.
