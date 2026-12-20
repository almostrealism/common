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
    ``cd`` / ``pushd`` or points git at one with ``-C`` / ``--work-tree`` /
    ``--git-dir`` among its global options, or runs a command there with
    ``env -C``. Builtin options (``-P``, ``-L``, ``-e``, ``-@``, ``-n``, ``--``) are
    skipped to reach the directory operand; ``cd`` alone goes home.
    Each ``cd`` / ``pushd`` moves the directory later targets resolve against,
    until the end of the ``( ... )`` subshell it runs in. A script handed to a
    shell (``bash -c '...'``, the arguments of ``eval``, a script file ``bash``
    is given, the arguments of ``env -S``) and the body of a command
    substitution are read as commands of their own. ``$NAME`` / ``${NAME}`` and
    a leading ``~`` are expanded from the hook's environment and a glob from the
    file system. A
    target that cannot be known before the command runs (``cd -``, a ``pushd``
    stack rotation, a variable the environment does not define or the command
    itself assigns, a command substitution, a brace expansion, a glob matching
    more than one directory) is blocked, since it could name any worktree;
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

import glob
import json
import os
import re
import shlex
import subprocess
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from git_command_check import (  # noqa: E402
    GIT_GLOBAL_OPTS_WITH_ARG, MAX_NESTING_DEPTH, SHELL_INVOKERS, shell_runs_command_string,
    shell_script_argument)

EDIT_TOOLS = frozenset({"Edit", "Write", "MultiEdit", "NotebookEdit"})
SUBAGENT_TOOLS = frozenset({"Agent", "Task"})
DIRECTORY_CHANGERS = frozenset({"cd", "pushd"})
GIT_DIRECTORY_OPTIONS = frozenset({"-C", "--work-tree", "--git-dir"})
SHELL_OPERATOR_CHARS = frozenset("();<>|&")
COMMAND_SEPARATOR_CHARS = frozenset("();|&")
ENV_SHORT_OPTS_WITH_ARG = frozenset("uCSa")
ENV_LONG_OPTS_WITH_ARG = {"--unset": "-u", "--chdir": "-C", "--split-string": "-S", "--argv0": "-a"}
VARIABLE_REFERENCE = re.compile(r"\$(?:\{(\w+)\}|(\w+))")
BRACE_EXPANSION = re.compile(r"\{[^{}]*(?:,|\.\.)[^{}]*\}")
SCRIPT_FILE_LIMIT = 1 << 20
NESTED_TOO_DEEP = "<shell script nested more than %d levels deep>" % MAX_NESTING_DEPTH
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


def _directory_operand(changer, tokens, start):
    """The directory operand of the ``changer`` (cd/pushd) whose arguments begin at ``tokens[start]``.

    Builtin options are skipped up to ``--`` or the first non-option. ``-`` (the
    previous directory) and a ``pushd`` stack rotation (``+N`` / ``-N``) are returned
    as they are, for ``_resolve_target`` to report as unresolvable. With no operand,
    ``cd`` goes home (``~``) and ``pushd`` swaps the top two stack entries, which is
    the rotation ``+1``.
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
        return "~" if changer == "cd" else "+1"
    return tokens[index]


def _git_directory_options(tokens, start):
    """``(option, value)`` for each ``-C`` / ``--work-tree`` among git's global options at ``tokens[start]``.

    Every global option is skipped, with the value of those that take one, up to
    the subcommand, so ``git -c k=v -C dir`` and ``git --no-pager -C dir`` are read
    as fully as ``git -C dir``. ``--work-tree=dir`` is reported as ``--work-tree``.
    """
    found = []
    index = start
    while index < len(tokens) and tokens[index].startswith("-"):
        option, _, value = tokens[index].partition("=")
        if value and option in GIT_DIRECTORY_OPTIONS:
            found.append((option, value))
        elif option in GIT_GLOBAL_OPTS_WITH_ARG and not value and index + 1 < len(tokens):
            if option in GIT_DIRECTORY_OPTIONS:
                found.append((option, tokens[index + 1]))
            index += 1
        index += 1
    return found


def _env_options(tokens, start):
    """``(option, value)`` for each option taking a value among ``env``'s options at ``tokens[start]``.

    Long forms are reported as their short equivalents, so ``--chdir=dir`` and
    ``-Cdir`` are both ``("-C", "dir")`` and ``--split-string`` is ``-S``. Options
    and ``NAME=value`` assignments are read up to ``--`` or the command ``env`` runs.
    """
    found = []
    index = start
    while index < len(tokens):
        token = tokens[index]
        following = tokens[index + 1] if index + 1 < len(tokens) else None
        if token == "--" or not (token.startswith("-") or "=" in token):
            break
        if token.startswith("--"):
            option, equals, value = token.partition("=")
            if option in ENV_LONG_OPTS_WITH_ARG and following is not None and not equals:
                value = following
                index += 1
            if option in ENV_LONG_OPTS_WITH_ARG:
                found.append((ENV_LONG_OPTS_WITH_ARG[option], value))
        elif token.startswith("-"):
            for position, letter in enumerate(token[1:], start=2):
                if letter in ENV_SHORT_OPTS_WITH_ARG:
                    value = token[position:]
                    if not value and following is not None:
                        value = following
                        index += 1
                    found.append(("-" + letter, value))
                    break
        index += 1
    return found


def _is_reassigned(name, command):
    """Whether ``command`` names the variable ``name`` other than by reading it as ``$name`` / ``${name}``.

    That is how a command assigns it (``name=``, ``export name``, ``read name``,
    ``for name in``), so its value when a later target is reached is not the one in
    the hook's environment. A mere mention of the word is treated the same way.
    """
    pattern = r"(?<![\w${])" + re.escape(name) + r"(?![\w}])"
    return re.search(pattern, command) is not None


def _resolve_target(target, current, env, command):
    """Absolute path a Bash target names from ``current``, or None when it cannot be known in advance.

    ``$NAME``, ``${NAME}`` and a leading ``~`` are replaced by their values in
    ``env`` (``~`` falls back to the hook's own home), unless ``command`` itself
    assigns the variable. Any ``$`` or backtick left after that, a brace expansion,
    ``-`` and a ``+N`` / ``-N`` stack rotation are unresolvable. A glob is matched
    against the file system: one match is the target, none leaves it literal as the
    shell does, and several are unresolvable.
    """
    if target == NESTED_TOO_DEEP or target == "-" or (target[:1] in "+-" and target[1:].isdigit()):
        return None
    names = [match.group(1) or match.group(2) for match in VARIABLE_REFERENCE.finditer(target)]
    if target == "~" or target.startswith("~/"):
        names.append("HOME")
    if any(_is_reassigned(name, command) for name in names):
        return None
    expanded = VARIABLE_REFERENCE.sub(
        lambda match: env.get(match.group(1) or match.group(2), match.group(0)), target)
    if "$" in expanded or "`" in expanded or BRACE_EXPANSION.search(expanded):
        return None
    if (expanded == "~" or expanded.startswith("~/")) and env.get("HOME"):
        expanded = env["HOME"] + expanded[1:]
    path = os.path.normpath(os.path.join(current, os.path.expanduser(expanded)))
    if not glob.has_magic(path):
        return path
    matches = glob.glob(path)
    if len(matches) > 1:
        return None
    return matches[0] if matches else path


def _bash_destinations(command, base, env, script=None, depth=0):
    """``(target, path)`` for each directory ``command`` moves into or points git at, in order.

    ``target`` is as written and ``path`` is what it resolves to, or None when that
    cannot be known before the command runs, after which nothing later can be
    resolved and the caller stops.
    ``cd`` / ``pushd`` move the directory later targets resolve against, until the
    end of the ``( ... )`` subshell they run in; successive ``git -C`` options chain.
    ``env -C`` / ``--chdir`` is a target that moves only the rest of its own simple
    command. ``script`` is the text being scanned when it is nested inside
    ``command`` and read with the directory it starts in: a script handed to a
    shell with ``-c``, the joined arguments of ``eval``, the contents of a script
    file a shell is given, the arguments of ``env -S`` (read as ``env``'s own) and
    the body of a ``$(...)`` or backtick command substitution. Nesting past
    ``MAX_NESTING_DEPTH`` is unresolvable. A command whose quoting cannot be parsed
    yields nothing.
    """
    lexer = shlex.shlex(command if script is None else script, posix=True, punctuation_chars=True)
    lexer.whitespace_split = True
    try:
        tokens = list(lexer)
    except ValueError:
        return
    current = base
    local = base
    scopes = []
    for index, token in enumerate(tokens):
        for body in _command_substitutions(token):
            yield from _script_destinations(command, local, env, body, depth)
        word = token.lstrip("`")
        name = os.path.basename(word)
        if _is_separator(token):
            for char in token:
                if char == "(":
                    scopes.append(current)
                elif char == ")" and scopes:
                    current = scopes.pop()
            local = current
        elif word in DIRECTORY_CHANGERS:
            # TODO(review): a cd word in argument position (`echo cd; cd ../wt`) moves current to HOME, so the next cd misresolves.
            target = _directory_operand(word, tokens, index + 1)
            current = local = _resolve_target(target, local, env, command)
            yield target, current
        elif name == "env":
            for option, value in _env_options(tokens, index + 1):
                if option == "-S":
                    yield from _script_destinations(command, local, env, "env " + value, depth)
                elif option == "-C":
                    local = _resolve_target(value, local, env, command)
                    yield value, local
                    if local is None:
                        return
        elif name == "git":
            directory = local
            for option, target in _git_directory_options(tokens, index + 1):
                path = _resolve_target(target, directory, env, command)
                yield target, path
                if path is None:
                    return
                if option == "-C":
                    directory = path
        elif name == "eval":
            words = _simple_command(tokens, index + 1)
            if words[:1] == ["--"]:
                words = words[1:]
            yield from _script_destinations(command, local, env, " ".join(words), depth)
        elif name in SHELL_INVOKERS:
            arguments = _simple_command(tokens, index + 1)
            inner = shell_script_argument(arguments)
            if inner is not None and shell_runs_command_string(arguments):
                yield from _script_destinations(command, local, env, inner, depth)
            elif inner is not None:
                yield from _script_file_destinations(command, local, env, inner, depth)
        if current is None:
            return


def _is_separator(token):
    """Whether ``token`` is made only of characters that end a simple command or open or close a subshell."""
    return bool(token) and set(token) <= COMMAND_SEPARATOR_CHARS


def _simple_command(tokens, start):
    """The tokens from ``tokens[start]`` up to the end of the simple command they belong to."""
    end = start
    while end < len(tokens) and not _is_separator(tokens[end]):
        end += 1
    return tokens[start:end]


def _command_substitutions(word):
    """Bodies of the ``$(...)`` and backtick command substitutions written in ``word``.

    A substitution left open runs to the end of ``word``, since the shell lexer has
    already split an unquoted one across several words.
    """
    bodies = []
    index = 0
    while index < len(word):
        if word.startswith("$(", index):
            end, nesting = index + 1, 0
            while end < len(word):
                nesting += {"(": 1, ")": -1}.get(word[end], 0)
                if nesting == 0:
                    break
                end += 1
            bodies.append(word[index + 2:end])
        elif word[index] == "`":
            end = word.find("`", index + 1)
            end = len(word) if end < 0 else end
            bodies.append(word[index + 1:end])
        else:
            end = index
        index = end + 1
    return [body for body in bodies if body.strip()]


def _script_destinations(command, directory, env, script, depth):
    """``_bash_destinations`` of a ``script`` nested at ``depth`` inside ``command``, run from ``directory``.

    Past ``MAX_NESTING_DEPTH`` the script is not read and is reported as unresolvable.
    """
    if depth >= MAX_NESTING_DEPTH:
        yield NESTED_TOO_DEEP, None
    else:
        yield from _bash_destinations(command, directory, env, script, depth + 1)


def _script_file_destinations(command, directory, env, name, depth):
    """``_bash_destinations`` of the script file ``name`` a shell inside ``command`` runs from ``directory``.

    A name that cannot be resolved is unresolvable. A regular file is read (up to
    ``SCRIPT_FILE_LIMIT`` bytes) and scanned as a nested script whose assignments
    count as the command's own; anything else is not a script the shell can run.
    """
    path = _resolve_target(name, directory, env, command)
    if path is None:
        yield name, None
        return
    if not os.path.isfile(path):
        return
    try:
        with open(path, encoding="utf-8", errors="replace") as handle:
            text = handle.read(SCRIPT_FILE_LIMIT)
    except OSError:
        return
    yield from _script_destinations(command + "\n" + text, directory, env, text, depth)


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
        for target, resolved in _bash_destinations(tool_input.get("command") or "",
                                                   cwd or project, env):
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
