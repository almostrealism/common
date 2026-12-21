#!/usr/bin/env python3
"""Decide whether a bash tool call violates one of the Class A git policies.

This module is the single source of truth for the Class A git
policies: block-git-commit, block-git-worktree, warn-git-log, and
block-branch-track-master. It is invoked by:

  - .claude/hooks/block-git-commit.sh              (Claude Code, --stdin)
  - .claude/hooks/block-git-worktree.sh            (Claude Code, --stdin)
  - .claude/hooks/warn-git-log.sh                  (Claude Code, --stdin)
  - .claude/hooks/block-branch-track-master.sh     (Claude Code, --stdin)
  - .opencode/plugins/block-git-commit.ts          (opencode, argv)
  - .opencode/plugins/block-git-worktree.ts        (opencode, argv)
  - .opencode/plugins/warn-git-log.ts              (opencode, argv)
  - .opencode/plugins/block-branch-track-master.ts (opencode, argv)
  - .opencode/plugins/_lib/command_pattern.ts      (helper, argv)

``decide`` answers whether a command matches a policy. Both CLI entry
points go through ``decide_for_session``, which allows a policy in
``JOB_ONLY_POLICIES`` outside a FlowTree job (see agent_session.py). That set
is empty: block-git-worktree holds in every session, since a session's hooks
guard only the working tree it was started in.

The decision logic is the simple pattern match that used to live in
each of the three .sh scripts, centralized here so all six call sites
agree. The matchers are the original `grep -E` patterns translated to
Python regex (POSIX [[:space:]] → Python \\s).

Two CLI entry points:

  python3 git_command_check.py <policy> <command>
      Used by the .ts adapter. Returns the Decision as a JSON
      object on stdout, exit 0 always. The .ts adapter does the
      harness-native rendering (throw on block, mutate output.output
      on warn).

  python3 git_command_check.py --stdin <policy>
      Used by the .sh adapters. Reads a Claude-Code-style hook
      payload from stdin (one JSON object: {"tool_input":
      {"command": "..."}}), computes the Decision, and renders
      natively (exit 2 + stderr on block, exit 0 on allow/warn, with
      the warn banner written to stderr).

The Decision shape (always JSON):

    {
      "action":  "block" | "allow" | "warn",
      "reason":  "str",   # shown to the model on block; printed to stderr
      "context": "str",   # injected into the model's next turn on warn
      "stderr":  "str",   # always printed to stderr for the human
    }

Unknown policies return "allow" with a non-empty `stderr` so a typo
in the adapter cannot accidentally block the agent.
"""
import json
import os
import re
import shlex
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_session import is_flowtree_job  # noqa: E402


# Original shell patterns, translated to Python regex.
#
#   block-git-commit: 'git(\s+--[a-z-]+)*\s+commit'
#       matches `git commit`, `git --no-pager commit`, `git commit --amend`,
#       `git --no-pager commit --amend`, etc.
#
#   Retained as the fallback for a command the tokenizer cannot parse, and
#   as the pattern the nested-invocation scan applies to a string it has
#   given up on. `git_subcommand_invoked` is the primary detector; see the
#   note on its false-positive history.
BLOCK_GIT_COMMIT = re.compile(r"git(?:\s+--[a-z-]+)*\s+commit")
#
#   block-git-worktree: 'worktree([[:space:]]+-[^[:space:]]+)*[[:space:]]+add([[:space:]]|$)'
#       matches `worktree add`, `worktree --track add`, `worktree -d add` (not
#       a real flag but the pattern doesn't care — `git worktree -d add` is
#       also blocked, which is the original behavior). Does NOT match
#       `worktree list`, `worktree remove`, `worktree prune`, etc.
#
#       Retained as the fallback for an unparseable command. The primary
#       detector is `git_subcommand_invoked(..., "worktree", follow="add")`,
#       which additionally requires `git` in command position. The bare
#       `worktree add` the pattern also matched is no longer blocked on its
#       own: `worktree` is not an executable, so without `git` in front of
#       it nothing creates a worktree, and matching it was what blocked
#       searching or documenting the phrase.
BLOCK_GIT_WORKTREE = re.compile(r"worktree(?:\s+-\S+)*\s+add(?:\s|$)")
#
#   warn-git-log: '(^|[[:space:]|;&])git([[:space:]]+--[a-z-]+)*[[:space:]]+log([[:space:]]|$)'
#       matches `git log`, `git --no-pager log`, `git log --oneline`, etc.
#       The `git` is anchored to start, whitespace, or shell separator so
#       `git/log` (path) and `git log.txt` (file) are not false positives.
WARN_GIT_LOG = re.compile(r"(?:^|[\s|;&])git(?:\s+--[a-z-]+)*\s+log(?:\s|$)")

# Subcommands that create a commit object. `commit-tree` is plumbing, and
# is the documented route a previous session used to commit while this
# guard was in force, so an exact match on "commit" alone is not enough.
# `commit-graph` is deliberately NOT here: it writes a cache file and
# creates no commit. The substring pattern blocked it; that was a false
# positive rather than a property worth keeping.
COMMIT_CREATING_SUBCOMMANDS = frozenset({"commit", "commit-tree"})

# Opening marker of a heredoc, with the delimiter word that ends its body.
_HEREDOC_START = re.compile(r"<<-?\s*(?P<q>['\"]?)(?P<word>[A-Za-z_][A-Za-z0-9_]*)(?P=q)")

# Tokens that end one command and begin the next. Recognised on the token
# stream, so the same characters inside a quoted argument are left alone.
_SHELL_SEPARATOR_TOKENS = frozenset({";", "&&", "||", "|", "&", "\n", "(", ")"})

# Wrappers that execute a command supplied to them as a string. Without
# recursing into these, `bash -c "<command>"` would evade a detector that
# only looks at the outer command line.
SHELL_INVOKERS = frozenset({"bash", "sh", "zsh", "ksh", "dash", "eval"})

# Ceiling on `bash -c "bash -c ..."` nesting. Reaching it reports a match
# rather than giving up: a command nested this deep is not something a
# legitimate caller writes, and the guard fails closed.
MAX_NESTING_DEPTH = 3

# Shell options whose value is the next argument, ahead of the command string.
SHELL_OPTS_WITH_ARG = frozenset({"-o", "+o", "-O", "+O", "--rcfile", "--init-file"})


BLOCK_GIT_COMMIT_REASON = (
    "BLOCKED: git commit is not permitted for agents.\n"
    "Stage changes with 'git add' only. The developer reviews and commits.\n"
    "This rule exists to prevent unauthorized commits. See CLAUDE.md.\n"
)

BLOCK_GIT_WORKTREE_REASON = (
    "BLOCKED: 'git worktree add' is not permitted in any session.\n"
    "A session's hooks are loaded from, and check, only the working tree it was started in,\n"
    "so work in another worktree escapes them; in a FlowTree job it is also lost when the job\n"
    "ends. Make every change in this tree, and check another branch out here to work on it.\n"
    "Read-only 'git worktree list' is allowed. See CLAUDE.md.\n"
)

WARN_GIT_LOG_BANNER = (
    "\n"
    "+--------------------------------------------------------------------------+\n"
    "|  REMINDER: `git log` is the wrong tool for catching up on a branch.  |\n"
    "+--------------------------------------------------------------------------+\n"
    "|                                                                          |\n"
    "|  `git log` shows commit TITLES. It does not show what other agents     |\n"
    "|  tried, found, decided, or abandoned. Those live in the branch         |\n"
    "|  memories, which is exactly what memory_branch_context returns:        |\n"
    "|                                                                          |\n"
    "|      mcp__ar-manager__memory_branch_context(                           |\n"
    "|          workstream_id=<from workstream_list>,                         |\n"
    "|          include_messages=false,                                       |\n"
    "|          limit=25,                                                     |\n"
    "|          job_limit=10)                                                 |\n"
    "|                                                                          |\n"
    "|  It returns memories (cross-namespace, newest-first), recent jobs,     |\n"
    "|  and a commit list relative to the base branch — in one call.          |\n"
    "|                                                                          |\n"
    "|  Keep using `git log` if you specifically need a commit SHA or the     |\n"
    "|  commit author of a particular change — that's what it's for. But      |\n"
    "|  if the goal is \"what's been happening on this branch\", stop and     |\n"
    "|  call memory_branch_context instead.                                   |\n"
    "|                                                                          |\n"
    "+--------------------------------------------------------------------------+\n"
    "\n"
)

WARN_GIT_LOG_CONTEXT = (
    "`git log` shows commit TITLES only. To catch up on a branch — what other "
    "agents tried, found, decided, or abandoned — call "
    "mcp__ar-manager__memory_branch_context instead. Keep `git log` for when "
    "you specifically need a commit SHA."
)


# ---------------------------------------------------------------------------
# block-branch-track-master
#
# The recurring footgun this policy prevents: creating a local branch FROM a
# remote-tracking ref (e.g. `git checkout -b feature origin/master`) makes git
# set the new branch's upstream to origin/master, so a later `git push` aims at
# MASTER instead of the feature branch. This policy refuses every command shape
# that would:
#   (a) create a non-master branch tracking a remote master/main start point
#       (allowed WITH --no-track, which does not configure the upstream),
#   (b) set a non-master branch's upstream to a remote master/main, or
#   (c) push over a remote master/main from a ref that is not master/main
#       (a NAME:master / HEAD:master / :master refspec, or a force-push).
#
# Unlike the three grep policies above, this one tokenizes the command
# (segments split on shell separators, then shlex per segment) so flag order
# and `git -C <path>` style global options do not fool it. It is still a pure
# function of the command STRING: a bare `git push` on an already-mistracked
# branch is not visible here. branch_upstream_check.py covers that: it reads
# the branch's configured upstream before every tool call and refuses all
# work until a mistracked upstream is fixed.
# ---------------------------------------------------------------------------

PROTECTED_BRANCHES = ("master", "main")

# Matches a token naming master/main on a remote: origin/master, upstream/main,
# refs/remotes/origin/master. This is the kind of start point that makes
# `git checkout -b` configure a tracking upstream.
_PROTECTED_REMOTE_REF = re.compile(
    r"^(?:refs/remotes/)?[A-Za-z0-9][A-Za-z0-9._-]*/(?:master|main)$"
)

# git global options that consume the following token as their value, so the
# subcommand scanner can skip them to find the real subcommand.
GIT_GLOBAL_OPTS_WITH_ARG = {
    "-C", "-c", "--git-dir", "--work-tree", "--namespace", "--exec-path",
}

BLOCK_BRANCH_TRACK_MASTER_REASON = (
    "BLOCKED: creating branch {name!r} from a remote master/main ref.\n"
    "\n"
    "Branching off a remote-tracking ref (e.g. origin/master) makes git set\n"
    "{name}'s upstream to master, so a later `git push` would target MASTER\n"
    "instead of your branch. This is the recurring footgun this guard stops.\n"
    "\n"
    "Do one of these instead (neither tracks master):\n"
    "  git fetch origin && git checkout -b {name} --no-track origin/master\n"
    "  git checkout master && git pull --ff-only && git checkout -b {name}\n"
    "Then publish under the branch's own name:  git push -u origin {name}\n"
)

SET_UPSTREAM_MASTER_REASON = (
    "BLOCKED: refusing to set a non-master branch's upstream to a remote "
    "master/main.\n"
    "That makes `git push` on this branch target master. Track master only on\n"
    "the master branch itself; publish feature branches with\n"
    "  git push -u origin <branch>\n"
)

PUSH_TO_MASTER_REASON = (
    "BLOCKED: this push would update remote {dst!r} from a ref that is not "
    "{dst!r}.\n"
    "Refusing to overwrite a protected branch. Push your branch under its own\n"
    "name instead:  git push -u origin <your-branch>\n"
)

FORCE_PUSH_TO_MASTER_REASON = (
    "BLOCKED: refusing a force-push to protected branch {dst!r}.\n"
    "Force-pushing master/main can destroy shared history.\n"
)


def _segments(command):
    """Split a command line into top-level segments on &&, ||, |, ;, &, newline."""
    return re.split(r"&&|\|\||[|;&\n]", command)


def _git_calls(segment):
    """Return a list of ``(subcommand, args)`` for each git invocation in a segment."""
    try:
        tokens = shlex.split(segment)
    except ValueError:
        tokens = segment.split()

    calls = []
    i = 0
    while i < len(tokens):
        if tokens[i].rsplit("/", 1)[-1] == "git":
            j = i + 1
            while j < len(tokens):
                token = tokens[j]
                if token in GIT_GLOBAL_OPTS_WITH_ARG:
                    j += 2
                    continue
                if token.startswith("-"):
                    j += 1
                    continue
                break
            if j < len(tokens):
                calls.append((tokens[j], tokens[j + 1:]))
                i = j + 1
                continue
        i += 1
    return calls


def _nested_invocation_runs(tokens, verb, fallback, follow, depth):
    """Whether a shell wrapper inside ``tokens`` executes ``verb`` itself.

    ``bash -c "<command>"`` hands its argument to a shell, so the argument
    has to be examined as a command in its own right. Without this,
    narrowing the outer match to command position would open an evasion
    the previous substring match happened to close. ``eval`` joins all of
    its arguments, up to the end of its simple command, into the script it
    runs, so ``eval git commit -m x`` is read as ``git commit -m x``.
    """
    for i, token in enumerate(tokens):
        invoker = token.rsplit("/", 1)[-1]
        if invoker not in SHELL_INVOKERS:
            continue
        if invoker == "eval":
            words = []
            for word in tokens[i + 1:]:
                if word in _SHELL_SEPARATOR_TOKENS:
                    break
                words.append(word)
            words = words[1:] if words[:1] == ["--"] else words
            script = " ".join(words) if words else None
        else:
            script = shell_script_argument(tokens[i + 1:])
        if script is not None and git_subcommand_invoked(script, verb, fallback, follow, depth + 1):
            return True
    return False


def shell_script_argument(args):
    """The command string a shell invoker given ``args`` runs, or None when it has none.

    That is the first argument that is not an option. Options are skipped
    together with the value of those that take one (``-o pipefail``,
    ``+O extglob``, ``--rcfile file``, and a cluster ending in one of them such
    as ``-euo pipefail``), so the value is never mistaken for the script.
    ``--`` and a lone ``-`` end the options. Whether that argument is a command
    string or the name of a script file is :func:`shell_runs_command_string`.
    """
    index, _ = _shell_operand(args)
    return args[index] if index < len(args) else None


def shell_runs_command_string(args):
    """Whether a shell invoker given ``args`` runs its operand as a command string (``-c``).

    Without ``-c`` among its options, the operand :func:`shell_script_argument`
    returns is the name of a script file the shell reads and runs.
    """
    return _shell_operand(args)[1]


def _shell_operand(args):
    """``(index, command_string)``: where the operand of a shell invoker given ``args`` is, and
    whether ``-c`` was among the options before it.

    ``index`` is ``len(args)`` when there is no operand.
    """
    index = 0
    command_string = False
    while index < len(args):
        arg = args[index]
        if arg in ("--", "-"):
            return index + 1, command_string
        if not arg or arg[0] not in "-+":
            return index, command_string
        if arg[0] == "-" and not arg.startswith("--") and "c" in arg[1:]:
            command_string = True
        if arg in SHELL_OPTS_WITH_ARG or (not arg.startswith("--") and arg[-1] in "oO"):
            index += 1
        index += 1
    return min(index, len(args)), command_string


def git_subcommand_invoked(command, verb, fallback, follow=None, depth=0):
    """Whether ``command`` actually runs ``git <verb>``.

    Distinguishes running the subcommand from merely naming it. The
    original guards matched ``git <verb>`` as a substring anywhere in the
    command line, which blocked ``grep 'git <verb>' docs/`` and any
    heredoc writing documentation that mentions it — the guard fired on
    reading and writing *prose about* the rule. Tokenizing and requiring
    ``git`` in command position removes that class of false positive.

    The narrowing is deliberately not a weakening. Quoted strings handed
    to a shell wrapper are still followed (see
    :func:`_nested_invocation_runs`), a command whose quoting cannot be
    parsed still falls back to the substring pattern, and nesting past
    :data:`MAX_NESTING_DEPTH` reports a match rather than giving up. Every
    spelling that previously blocked and could actually execute still
    blocks.

    :param command: the shell command to examine
    :param verb: the git subcommand to detect, e.g. ``"commit"``, or a
        collection of subcommands any one of which counts
    :param fallback: pattern applied when the command cannot be tokenized
    :param follow: when set, the first non-option argument the subcommand
        must carry for this to count, e.g. ``"add"`` for ``worktree``.
        ``None`` matches the subcommand whatever its arguments.
    :param depth: current shell-wrapper nesting depth
    :return: True when the command would run ``git <verb>``
    """
    if not command or not command.strip():
        return False
    if depth > MAX_NESTING_DEPTH:
        return True

    verbs = frozenset([verb]) if isinstance(verb, str) else frozenset(verb)
    stripped, bodies = _strip_heredoc_bodies(command)
    tokens = _tokenize(stripped)
    if tokens is None:
        # Unbalanced quoting leaves nothing reliable to tokenize. Fall
        # back to the substring pattern and accept its false positives
        # rather than letting the command through unread.
        return bool(fallback.search(command))

    if _tokens_run_git_verb(tokens, verbs, follow):
        return True
    if _nested_invocation_runs(tokens, verb, fallback, follow, depth):
        return True

    # A heredoc body is data, not a command — unless it is fed to a shell.
    # `cat <<EOF | bash` runs its body, so when a shell invoker survives
    # the strip the bodies are examined as commands in their own right.
    if bodies and any(t.rsplit("/", 1)[-1] in SHELL_INVOKERS for t in tokens):
        for body in bodies:
            if git_subcommand_invoked(body, verb, fallback, follow, depth + 1):
                return True
    return False


def _tokenize(command):
    """Tokenize a command, keeping shell separators as their own tokens.

    :param command: the command text
    :return: the token list, or ``None`` when the quoting cannot be parsed
    """
    try:
        lexer = shlex.shlex(command, posix=True, punctuation_chars=True)
        lexer.whitespace_split = True
        return list(lexer)
    except ValueError:
        return None


def _strip_heredoc_bodies(command):
    """Remove heredoc bodies from ``command``, returning them separately.

    A heredoc body is input to a program, not part of the command line,
    but :mod:`shlex` has no notion of one and tokenizes it as if it were
    arguments. Prose in a body — an apostrophe in an ordinary English
    word is enough — then fails to parse, which sends the whole command
    to the substring fallback and blocks a file that merely *describes*
    the command. Documenting these guards kept tripping them for exactly
    this reason.

    :param command: the command text
    :return: ``(command_without_bodies, [body, ...])``
    """
    if "<<" not in command:
        return command, []

    lines = command.split("\n")
    kept = []
    bodies = []
    i = 0
    while i < len(lines):
        line = lines[i]
        match = _HEREDOC_START.search(line)
        if not match:
            kept.append(line)
            i += 1
            continue
        kept.append(line[:match.start()] + line[match.end():])
        delimiter = match.group("word")
        body = []
        i += 1
        while i < len(lines) and lines[i].strip() != delimiter:
            body.append(lines[i])
            i += 1
        i += 1
        bodies.append("\n".join(body))
    return "\n".join(kept), bodies


def _tokens_run_git_verb(tokens, verbs, follow):
    """Whether ``tokens`` contain a ``git <verb>`` call in command position.

    Separator handling is done on the token stream rather than on the raw
    string because a separator inside a quoted argument does not start a
    new command. Splitting the text on ``&&`` would treat the ``&&``
    inside ``"cd /repo && git ..."`` — an argument, not a pipeline — as a
    real separator, which is how a document *describing* a command came to
    be read as one.
    """
    at_command_position = True
    i = 0
    while i < len(tokens):
        token = tokens[i]
        if token in _SHELL_SEPARATOR_TOKENS:
            at_command_position = True
            i += 1
            continue
        if at_command_position and token.rsplit("/", 1)[-1] == "git":
            j = i + 1
            while j < len(tokens):
                candidate = tokens[j]
                if candidate in GIT_GLOBAL_OPTS_WITH_ARG:
                    j += 2
                    continue
                if candidate.startswith("-"):
                    j += 1
                    continue
                break
            if j < len(tokens) and tokens[j] in verbs:
                if follow is None or _next_positional(tokens[j + 1:], 0) == follow:
                    return True
        at_command_position = False
        i += 1
    return False


def _next_positional(args, start):
    """Return the first non-option token at or after index ``start``, else None."""
    for k in range(start, len(args)):
        if not args[k].startswith("-"):
            return args[k]
    return None


def _ref_is_protected(ref):
    """True if ``ref`` denotes the local master/main branch."""
    if ref.startswith("+"):
        ref = ref[1:]
    if ref.startswith("refs/heads/"):
        ref = ref[len("refs/heads/"):]
    return ref in PROTECTED_BRANCHES


def _is_protected_remote_ref(token):
    """True if ``token`` names master/main on a remote (origin/master, etc.)."""
    return bool(_PROTECTED_REMOTE_REF.match(token))


def _branch_create_violation(sub, args):
    """Reason if this call creates a non-master branch tracking remote master/main."""
    name = None
    if sub == "checkout":
        for k, token in enumerate(args):
            if token in ("-b", "-B"):
                name = _next_positional(args, k + 1)
                break
    elif sub == "switch":
        for k, token in enumerate(args):
            if token in ("-c", "-C", "--create"):
                name = _next_positional(args, k + 1)
                break
    elif sub == "branch":
        # Only a plain `git branch NAME [start]` creates a branch; listing,
        # deletion, move, copy, and upstream forms are not branch creation.
        non_create = (
            "-d", "-D", "--delete", "-m", "-M", "--move", "-c", "-C", "--copy",
            "-l", "--list", "-a", "--all", "-r", "--remotes", "--show-current",
            "-u", "--set-upstream-to", "--unset-upstream", "--edit-description",
        )
        if not any(a in non_create for a in args) and not any(
                a.startswith("--set-upstream-to=") for a in args):
            name = _next_positional(args, 0)

    if name is None or _ref_is_protected(name) or "--no-track" in args:
        return ""

    if any(_is_protected_remote_ref(a) for a in args if a != name):
        return BLOCK_BRANCH_TRACK_MASTER_REASON.format(name=name)
    return ""


def _set_upstream_violation(sub, args):
    """Reason if this call sets a non-master branch's upstream to remote master/main."""
    if sub != "branch":
        return ""
    for k, token in enumerate(args):
        value = None
        rest = None
        if token in ("-u", "--set-upstream-to"):
            value = args[k + 1] if k + 1 < len(args) else None
            rest = k + 2
        elif token.startswith("--set-upstream-to="):
            value = token.split("=", 1)[1]
            rest = k + 1
        if value is not None and _is_protected_remote_ref(value):
            target = _next_positional(args, rest)
            if target is None or not _ref_is_protected(target):
                return SET_UPSTREAM_MASTER_REASON
    return ""


def _push_violation(args):
    """Reason if this push would overwrite a remote master/main from another ref."""
    force = any(a in ("-f", "--force", "--force-with-lease") for a in args) or any(
        a.startswith("--force-with-lease=") or a.startswith("--force=") for a in args)
    delete = any(a in ("-d", "--delete") for a in args)
    positionals = [a for a in args if not a.startswith("-")]

    if delete:
        targets = positionals[1:] if len(positionals) >= 2 else positionals
        for t in targets:
            t_name = t[len("refs/heads/"):] if t.startswith("refs/heads/") else t
            if t_name in PROTECTED_BRANCHES:
                return PUSH_TO_MASTER_REASON.format(dst=t_name)
        return ""

    if len(positionals) >= 2:
        refspecs = positionals[1:]
    elif len(positionals) == 1 and (":" in positionals[0] or positionals[0].startswith("+")):
        refspecs = positionals
    else:
        refspecs = []

    for spec in refspecs:
        body = spec[1:] if spec.startswith("+") else spec
        if ":" in body:
            src, dst = body.split(":", 1)
        else:
            src, dst = body, body
        dst_name = dst[len("refs/heads/"):] if dst.startswith("refs/heads/") else dst
        src_name = src[1:] if src.startswith("+") else src
        if src_name.startswith("refs/heads/"):
            src_name = src_name[len("refs/heads/"):]
        if dst_name in PROTECTED_BRANCHES and src_name != dst_name:
            return PUSH_TO_MASTER_REASON.format(dst=dst_name)
        if dst_name in PROTECTED_BRANCHES and force:
            return FORCE_PUSH_TO_MASTER_REASON.format(dst=dst_name)
    return ""


def _violation_for_call(sub, args):
    """Reason if a single git (subcommand, args) call violates the policy, else ''."""
    if sub in ("checkout", "switch", "branch"):
        return _branch_create_violation(sub, args) or _set_upstream_violation(sub, args)
    if sub == "push":
        return _push_violation(args)
    return ""


def _branch_track_master_violation(command):
    """Reason for the first block-branch-track-master violation in ``command``, else ''."""
    for segment in _segments(command):
        for sub, args in _git_calls(segment):
            reason = _violation_for_call(sub, args)
            if reason:
                return reason
    return ""


POLICIES = {
    "block-git-commit",
    "block-git-worktree",
    "warn-git-log",
    "block-branch-track-master",
}

# Policies that hold only in a FlowTree job session (see agent_session.py).
# None do: block-git-worktree holds in interactive sessions too.
JOB_ONLY_POLICIES = frozenset()

_ALLOW = {"action": "allow", "reason": "", "context": "", "stderr": ""}


def decide(command, policy):
    """Return a Decision dict for a (command, policy) pair.

    The result is harness-neutral; each adapter renders it in its own
    native way (exit code + stderr for Claude Code; throw / mutate
    output.output for opencode).
    """
    if not command or not command.strip():
        return {"action": "allow", "reason": "", "context": "", "stderr": ""}

    if policy not in POLICIES:
        return {
            "action": "allow",
            "reason": "",
            "context": "",
            "stderr": f"git_command_check: unknown policy {policy!r}",
        }

    if policy == "block-git-commit":
        if git_subcommand_invoked(command, COMMIT_CREATING_SUBCOMMANDS,
                                  BLOCK_GIT_COMMIT):
            return {
                "action": "block",
                "reason": BLOCK_GIT_COMMIT_REASON,
                "context": "",
                "stderr": BLOCK_GIT_COMMIT_REASON,
            }
        return {"action": "allow", "reason": "", "context": "", "stderr": ""}

    if policy == "block-git-worktree":
        if git_subcommand_invoked(command, "worktree", BLOCK_GIT_WORKTREE,
                                  follow="add"):
            return {
                "action": "block",
                "reason": BLOCK_GIT_WORKTREE_REASON,
                "context": "",
                "stderr": BLOCK_GIT_WORKTREE_REASON,
            }
        return {"action": "allow", "reason": "", "context": "", "stderr": ""}

    if policy == "warn-git-log":
        if WARN_GIT_LOG.search(command):
            return {
                "action": "warn",
                "reason": "",
                "context": WARN_GIT_LOG_CONTEXT,
                "stderr": WARN_GIT_LOG_BANNER,
            }
        return {"action": "allow", "reason": "", "context": "", "stderr": ""}

    if policy == "block-branch-track-master":
        reason = _branch_track_master_violation(command)
        if reason:
            return {"action": "block", "reason": reason, "context": "", "stderr": reason}
        return {"action": "allow", "reason": "", "context": "", "stderr": ""}

    return {"action": "allow", "reason": "", "context": "", "stderr": ""}


def decide_for_session(command, policy, environ=None):
    """``decide`` scoped to the session: a job-only policy allows outside a job."""
    if policy in JOB_ONLY_POLICIES and not is_flowtree_job(environ):
        return dict(_ALLOW)
    return decide(command, policy)


def _read_stdin_command():
    """Read a Claude-Code-style hook payload from stdin and return the command."""
    raw = sys.stdin.read()
    try:
        payload = json.loads(raw)
    except Exception:
        return ""
    return (payload.get("tool_input", {}) or {}).get("command", "") or ""


def _render_harness_native(decision):
    """Render a Decision in the Claude Code hook contract (exit code + stderr)."""
    action = decision.get("action")
    reason = decision.get("reason", "") or ""
    context = decision.get("context", "") or ""
    stderr_msg = decision.get("stderr", "") or ""

    if action == "block":
        sys.stderr.write(reason)
        sys.exit(2)

    if action == "warn":
        if stderr_msg:
            sys.stderr.write(stderr_msg)
        sys.exit(0)

    sys.exit(0)


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv and argv[0] == "--stdin":
        if len(argv) < 2:
            sys.stderr.write("usage: git_command_check.py --stdin <policy>\n")
            sys.exit(2)
        policy = argv[1]
        command = _read_stdin_command()
        _render_harness_native(decide_for_session(command, policy))
        return

    if len(argv) < 2:
        sys.stderr.write("usage: git_command_check.py <policy> <command>\n")
        sys.exit(2)

    policy = argv[0]
    command = argv[1]
    print(json.dumps(decide_for_session(command, policy)))
    sys.exit(0)


if __name__ == "__main__":
    main()
