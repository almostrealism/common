#!/usr/bin/env python3
"""PreToolUse: keep every session's work in the session's own working tree.

Every hook a session runs is loaded from the working tree the session was
started in (``CLAUDE_PROJECT_DIR``), and every hook that inspects the working
tree inspects that one. Work done in another git worktree of the same
repository is therefore held to another branch's hooks, and escapes the
checks that read the session's tree: an agent that moves into a sibling
worktree has stepped outside its guards. In a FlowTree job it is also lost,
since the harness stages, commits and pushes only the job's own working tree
and the job still reports success. So this applies to interactive sessions
and FlowTree jobs alike; work on another branch is done by checking that
branch out here, or in a session started in that tree.

It blocks every route into another worktree that a tool call exposes:

  - ``EnterWorktree``, which creates a worktree and moves the session into it;
  - ``Agent`` / ``Task`` with ``isolation: "worktree"``, which runs a subagent
    in a fresh worktree whose changes never reach this tree;
  - ``Edit`` / ``Write`` / ``MultiEdit`` / ``NotebookEdit`` on a file inside
    another worktree of the same repository;
  - ``Bash`` run from inside another worktree, or that moves into one with
    ``cd`` / ``pushd`` or points git at one with ``git -C``. Builtin options
    (``-P``, ``-L``, ``-e``, ``-@``, ``-n``, ``--``) are skipped to reach the
    directory operand, and ``$NAME`` / ``${NAME}`` are expanded from the hook's
    environment. A target that cannot be known before the command runs (``cd -``,
    a ``pushd`` stack rotation, a variable the environment does not define, a
    command substitution) is blocked, since it could name any worktree;
  - an MCP tool given a path into another worktree in one of its
    ``PATH_ARGUMENTS`` (``repo_path`` of the commit tool, ``project`` of the
    build validator, ...), which would commit, build or test that tree.

``git worktree add`` itself is the ``block-git-worktree`` policy in
``git_command_check.py``. "Another worktree" means a working tree whose
top level differs from the project's while sharing its git common directory,
so unrelated repositories and plain directories are not this hook's concern.

Usage (Claude Code adapter): ``python3 job_worktree_check.py --stdin``, with
the hook payload on stdin; exits 2 with the reason on stderr to block.
"""

import json
import os
import re
import shlex
import subprocess
import sys

EDIT_TOOLS = frozenset({"Edit", "Write", "MultiEdit", "NotebookEdit"})
SUBAGENT_TOOLS = frozenset({"Agent", "Task"})
DIRECTORY_CHANGERS = frozenset({"cd", "pushd"})
SHELL_OPERATOR_CHARS = frozenset("();<>|&")
VARIABLE_REFERENCE = re.compile(r"\$(?:\{(\w+)\}|(\w+))")
PATH_ARGUMENTS = ("repo_path", "project", "project_dir", "working_directory", "cwd",
                  "path", "file_path", "out_dir", "root")

REASON_PREAMBLE = (
    "BLOCKED: no session may work in another git worktree; all work stays in {project}.\n"
    "This session's hooks are loaded from, and check, only that working tree, so work in\n"
    "another worktree escapes them; in a FlowTree job it is also lost when the job ends.\n"
    "To work on another branch, check it out in {project}.\n"
)
REASON_MCP = "{tool} was given {argument}='{path}', which is in the worktree {tree}."
REASON_ENTER = "EnterWorktree would move this session into a new worktree."
REASON_SUBAGENT = ("A subagent with isolation \"worktree\" works in a separate worktree. "
                   "Run it without isolation, in this tree.")
REASON_EDIT = "{path} is in the worktree {tree}. Make the change in this tree instead."
REASON_BASH_CWD = ("This command would run in the worktree {tree}. "
                   "Return to {project} first.")
REASON_BASH_TARGET = "'{target}' is in the worktree {tree}. Work in {project} instead."
REASON_BASH_UNRESOLVED = ("'{target}' cannot be resolved to a directory before the command runs, "
                          "so it may be another worktree. Use a literal path in {project}.")


def _git_paths(directory):
    """(toplevel, common_dir) of the work tree containing ``directory``, or None."""
    try:
        result = subprocess.run(
            ["git", "-C", directory, "rev-parse", "--show-toplevel", "--git-common-dir"],
            capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.SubprocessError):
        return None
    lines = result.stdout.splitlines()
    if result.returncode != 0 or len(lines) < 2:
        return None
    toplevel = os.path.realpath(lines[0])
    common = lines[1]
    if not os.path.isabs(common):
        common = os.path.join(directory, common)
    return toplevel, os.path.realpath(common)


def _existing_directory(path):
    """The nearest existing directory at or above ``path``."""
    current = os.path.abspath(path)
    while not os.path.isdir(current):
        parent = os.path.dirname(current)
        if parent == current:
            return None
        current = parent
    return current


def other_worktree(path, project):
    """Top level of the other worktree of ``project``'s repository holding ``path``, else None.

    A leading ``~`` is expanded first, as the shell and the MCP servers that take
    a path (the commit tool's ``repo_path``) expand it; a relative path is then
    resolved against ``project``.
    """
    if not path or not project:
        return None
    path = os.path.expanduser(path)
    directory = _existing_directory(path if os.path.isabs(path) else os.path.join(project, path))
    if directory is None:
        return None
    own = _git_paths(project)
    there = _git_paths(directory)
    if own is None or there is None:
        return None
    if there[0] != own[0] and there[1] == own[1]:
        return there[0]
    return None


def _directory_operand(tokens, start):
    """The directory operand of the cd/pushd whose arguments begin at ``tokens[start]``.

    Builtin options are skipped up to ``--`` or the first non-option. ``-`` (the
    previous directory) and a ``pushd`` stack rotation (``+N`` / ``-N``) are returned
    as they are, for ``_resolve_target`` to report as unresolvable; a call with no
    operand (``cd`` alone goes home) returns None.
    """
    index = start
    while index < len(tokens):
        token = tokens[index]
        if token == "--":
            index += 1
            break
        if token == "-" or not token.startswith("-") or token[1:].isdigit():
            break
        index += 1
    if index >= len(tokens) or set(tokens[index]) <= SHELL_OPERATOR_CHARS:
        return None
    return tokens[index]


def _bash_targets(command):
    """Directories a command moves into (cd/pushd) or points git at (-C), as written."""
    lexer = shlex.shlex(command, posix=True, punctuation_chars=True)
    lexer.whitespace_split = True
    try:
        tokens = list(lexer)
    except ValueError:
        return []
    targets = []
    for i, token in enumerate(tokens):
        if token in DIRECTORY_CHANGERS:
            operand = _directory_operand(tokens, i + 1)
            if operand is not None:
                targets.append(operand)
        # TODO(review): git global options before -C (git -c k=v -C dir) hide the target; pre-existing gap.
        elif token == "-C" and 0 < i < len(tokens) - 1 and os.path.basename(tokens[i - 1]) == "git":
            targets.append(tokens[i + 1])
    return targets


def _resolve_target(target, base, env):
    """Absolute path a Bash target names, or None when it cannot be known in advance.

    ``$NAME`` and ``${NAME}`` are replaced by their values in ``env``; any ``$`` left
    after that, ``-`` and a ``+N`` / ``-N`` stack rotation are unresolvable.
    """
    if target == "-" or (target[:1] in "+-" and target[1:].isdigit()):
        return None
    # TODO(review): a variable the command itself assigns (HOME=/x; cd $HOME/..) expands from the hook env instead.
    expanded = VARIABLE_REFERENCE.sub(
        lambda match: env.get(match.group(1) or match.group(2), match.group(0)), target)
    if "$" in expanded:
        return None
    expanded = os.path.expanduser(expanded)
    return expanded if os.path.isabs(expanded) else os.path.join(base, expanded)


def _block(message, project):
    return {"action": "block", "reason": REASON_PREAMBLE.format(project=project) + message + "\n"}


def decide(payload, environ=None):
    """Return ``{"action": "allow"|"block", "reason": str}`` for a hook payload."""
    env = os.environ if environ is None else environ
    tool = payload.get("tool_name") or ""
    tool_input = payload.get("tool_input") or {}
    cwd = payload.get("cwd") if isinstance(payload.get("cwd"), str) else ""
    project = env.get("CLAUDE_PROJECT_DIR") or cwd

    if tool == "EnterWorktree":
        return _block(REASON_ENTER, project)
    if tool in SUBAGENT_TOOLS and tool_input.get("isolation") == "worktree":
        return _block(REASON_SUBAGENT, project)
    if tool in EDIT_TOOLS:
        path = tool_input.get("file_path") or tool_input.get("notebook_path") or ""
        tree = other_worktree(path, project)
        if tree:
            return _block(REASON_EDIT.format(path=path, tree=tree), project)
    if tool == "Bash":
        tree = other_worktree(cwd, project)
        if tree:
            return _block(REASON_BASH_CWD.format(tree=tree, project=project), project)
        base = cwd or project
        for target in _bash_targets(tool_input.get("command") or ""):
            resolved = _resolve_target(target, base, env)
            if resolved is None:
                return _block(REASON_BASH_UNRESOLVED.format(target=target, project=project),
                              project)
            tree = other_worktree(resolved, project)
            if tree:
                return _block(REASON_BASH_TARGET.format(target=target, tree=tree,
                                                        project=project), project)
    if tool.startswith("mcp__"):
        for argument in PATH_ARGUMENTS:
            path = tool_input.get(argument)
            tree = other_worktree(path, project) if isinstance(path, str) else None
            if tree:
                return _block(REASON_MCP.format(tool=tool, argument=argument, path=path,
                                                tree=tree), project)
    return {"action": "allow", "reason": ""}


def main(argv=None):
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv != ["--stdin"]:
        sys.stderr.write("usage: job_worktree_check.py --stdin\n")
        sys.exit(2)
    try:
        payload = json.loads(sys.stdin.read() or "{}")
    except ValueError:
        sys.exit(0)
    decision = decide(payload if isinstance(payload, dict) else {})
    if decision["action"] == "block":
        sys.stderr.write(decision["reason"])
        sys.exit(2)
    sys.exit(0)


if __name__ == "__main__":
    main()
