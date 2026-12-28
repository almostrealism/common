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
    Each ``cd`` / ``pushd`` the shell runs (one in command position, not an
    argument such as ``echo cd``) moves the directory later targets resolve
    against, until the end of the ``( ... )`` subshell it runs in. A script
    handed to a shell (``bash -c '...'``, the arguments of ``eval``, a script
    file ``bash`` is given or ``source`` / ``.`` reads, the arguments of
    ``env -S``) and the body of a command substitution are read as commands of
    their own; a script file that does not exist yet, that the command names
    again (and may write first) or that is too large to read whole is blocked.
    A shell, ``env``, ``git`` or ``eval`` word that is only an argument
    (``grep -rn bash dir``) blocks only a target that resolves into another
    worktree. ``$NAME`` / ``${NAME}`` and a leading ``~`` are expanded from the
    hook's environment and a glob from the file system. A target that cannot be
    known before the command runs (``cd -``, a ``pushd`` stack rotation, a
    ``popd`` past the stack the command built, a variable the environment does
    not define or the command itself assigns, a command substitution, a brace
    expansion, a glob matching more than one directory, a script a shell reads
    from standard input, a command name such as ``$cmd`` or the ``"$script"`` of
    ``eval`` / ``bash -c`` that expands such a variable) is blocked, since it could name any worktree. A
    ``GIT_DIR`` / ``GIT_WORK_TREE`` assignment is a target like ``git -C``, as is
    one the session inherits from its environment (a relative one from every
    directory the command moves to), and a tree's git directory, including a
    linked tree's ``.git/worktrees/<name>``, counts as that tree. The body of a
    ``<(...)`` / ``>(...)`` process substitution is read as a
    subshell. A here-document body is data, read only for the command
    substitutions it expands, and a ``<<`` shift in arithmetic starts none; a
    ``trap`` action is read as commands from each directory it may run in, and a
    ``BASH_ENV`` startup script, assigned or inherited, as commands; ``source`` searches ``PATH``;
    ``$PWD`` / ``$OLDPWD`` follow each move and ``cd``
    searches ``CDPATH`` as the shell does; a script whose quoting cannot be parsed
    is blocked;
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
import itertools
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
STACK_POPPER = "popd"
DECLARATION_COMMANDS = frozenset({"export", "declare", "typeset", "local", "readonly"})
GIT_DIRECTORY_VARIABLES = ("GIT_DIR", "GIT_WORK_TREE")
GIT_DIRECTORY_ASSIGNMENT = re.compile(r"(?:GIT_DIR|GIT_WORK_TREE)=(.+)", re.DOTALL)
STARTUP_SCRIPT_ASSIGNMENT = re.compile(r"BASH_ENV=(.+)", re.DOTALL)
TRAP_COMMAND = "trap"
EXIT_SIGNALS = frozenset({"EXIT", "SIGEXIT", "0"})
SHELL_INFORMATION_OPTIONS = frozenset({"--version", "--help"})
REDIRECTION_CHARS = frozenset("<>&")
SOURCE_COMMANDS = frozenset({"source", "."})
COMMAND_PREFIXES = frozenset({"!", "{", "if", "then", "else", "elif", "do", "while", "until",
                              "time", "builtin", "command", "coproc"})
GROUP_OPENER = "{"
PREFIXES_WITH_P_OPTION = frozenset({"time", "command"})
PREFIXES_WITH_END_OF_OPTIONS = frozenset({"time", "builtin", "command", "-p"})
END_OF_OPTIONS = "--"
INVOKING_COMMANDS = frozenset({"env", "git", "eval"})
COMMAND_WRAPPERS = frozenset({"env", "exec", "nohup", "nice", "timeout", "gtimeout", "sudo", "doas",
                              "xargs", "stdbuf", "setsid", "ionice", "chrt", "taskset", "caffeinate",
                              "flock", "unbuffer", "watch"})
ASSIGNMENT = re.compile(r"[A-Za-z_]\w*=")
GIT_DIRECTORY_OPTIONS = frozenset({"-C", "--work-tree", "--git-dir"})
SHELL_OPERATOR_CHARS = frozenset("();<>|&\n")
COMMAND_SEPARATOR_CHARS = frozenset("();|&\n")
WORD_BOUNDARY_CHARS = SHELL_OPERATOR_CHARS | frozenset(" \t\r")
QUOTED_OPERATOR = {char: chr(0xE000 + offset) for offset, char in enumerate(sorted(SHELL_OPERATOR_CHARS))}
UNQUOTED_OPERATOR = str.maketrans({mark: char for char, mark in QUOTED_OPERATOR.items()})
ANSI_C_ESCAPE = re.compile(r"\\(?:([abeEfnrtv\\'\"?])|([0-7]{1,3})|x([0-9A-Fa-f]{1,2})"
                           r"|u([0-9A-Fa-f]{1,4})|U([0-9A-Fa-f]{1,8})|c(.))", re.DOTALL)
ANSI_C_SIMPLE = {"a": "\a", "b": "\b", "e": "\x1b", "E": "\x1b", "f": "\f", "n": "\n", "r": "\r",
                 "t": "\t", "v": "\v"}
ENV_SHORT_OPTS_WITH_ARG = frozenset("uCSa")
ENV_LONG_OPTS_WITH_ARG = {"--unset": "-u", "--chdir": "-C", "--split-string": "-S", "--argv0": "-a"}
VARIABLE_REFERENCE = re.compile(r"\$(?:\{(\w+)\}|(\w+))")
PARAMETER_EXPANSION = re.compile(r"\$(?![(`]|$)")
BRACE_EXPANSION = re.compile(r"\{[^{}]*(?:,|\.\.)[^{}]*\}")
SCRIPT_FILE_LIMIT = 1 << 20
NESTED_TOO_DEEP = "<shell script nested more than %d levels deep>" % MAX_NESTING_DEPTH
SCRIPT_NOT_A_FILE = "<script {name}, which is not a file the hook can read before the command runs>"
SCRIPT_NAMED_AGAIN = "<script {name}, which the command names again and so may write before running it>"
SCRIPT_TOO_LARGE = "<script {name}, larger than the %d bytes the hook reads>" % SCRIPT_FILE_LIMIT
SCRIPT_ON_STANDARD_INPUT = "<script {name} reads from standard input>"
POPD_UNKNOWN = "<{command}, which leaves a directory stack entry the command did not push>"
NO_SOURCED_FILE = "<{command} with no file the hook can read>"
DYNAMIC_COMMAND = "<command {word}, whose name only the shell can expand>"
TRAP_MOVES = "<trap {action}, which changes the directory between later commands>"
STARTUP_MOVES = "<BASH_ENV script {name}, which changes the directory a later shell starts in>"
UNPARSEABLE = "<shell script whose quoting the hook cannot parse>"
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
REASON_BASH_INHERITED = ("This session's {name}='{value}' points git at the worktree {tree}. "
                         "Unset it and work in {project}.")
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
    if own is None:
        return None
    administered = _administered_tree(directory, own[1])
    if administered is not None:
        return administered if administered != own[0] else None
    there = _git_paths(directory)
    if there is None:
        return None
    if there[0] != own[0] and there[1] == own[1]:
        return there[0]
    return None


def _administered_tree(directory, common):
    """Top level of the working tree whose git directory holds ``directory``, else None.

    A git directory is not inside any working tree, so ``git rev-parse`` finds no
    top level there, yet ``GIT_DIR`` / ``--git-dir`` naming it selects that tree's
    ``HEAD`` and index. Under the shared ``common`` directory, ``worktrees/<name>``
    is a linked tree's git directory and names the tree in its ``gitdir`` file; the
    rest of ``common`` is the main tree's, whose top level is its parent unless the
    repository is bare. Returns None for a path outside ``common``, and for a linked
    tree whose ``gitdir`` file cannot be read.
    """
    common = os.path.realpath(common)
    directory = os.path.realpath(directory)
    if os.path.commonpath([directory, common]) != common:
        return None
    linked = os.path.relpath(directory, os.path.join(common, "worktrees"))
    if linked != os.curdir and not linked.startswith(os.pardir):
        name = linked.split(os.sep)[0]
        try:
            with open(os.path.join(common, "worktrees", name, "gitdir"), encoding="utf-8") as handle:
                gitdir = handle.read().strip()
        except OSError:
            return None
        return os.path.realpath(os.path.dirname(gitdir)) if gitdir else None
    if os.path.basename(common) != ".git":
        return None
    return os.path.dirname(common)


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
    if index >= len(tokens) or _is_operator(tokens[index]):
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


def _expanded(text, env, command):
    """``text`` with each ``$NAME`` / ``${NAME}`` replaced by its value in ``env``, or None when unknowable.

    It is unknowable when ``command`` itself assigns one of the variables (see
    ``_is_reassigned``), or when a ``$`` or backtick is left after the replacement:
    a variable ``env`` does not define, a command substitution, ``$@`` and the like.
    """
    names = [match.group(1) or match.group(2) for match in VARIABLE_REFERENCE.finditer(text)]
    if any(_is_reassigned(name, command) for name in names):
        return None
    expanded = VARIABLE_REFERENCE.sub(
        lambda match: env.get(match.group(1) or match.group(2), match.group(0)), text)
    if "$" in expanded or "`" in expanded:
        return None
    return expanded


def _expanded_command_name(word, env, command):
    """The command name the shell runs for the expanding command ``word``, or None when unknowable.

    That is ``word`` expanded from ``env`` (see ``_expanded``). A value holding
    whitespace or an operator character is unknowable too: the shell splits it into
    several words, and ``eval`` re-reads it as a script.
    """
    expanded = _expanded(word, env, command)
    if expanded is None or any(char in WORD_BOUNDARY_CHARS for char in expanded):
        return None
    return expanded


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
    if (target == "~" or target.startswith("~/")) and _is_reassigned("HOME", command):
        return None
    expanded = _expanded(target, env, command)
    if expanded is None or BRACE_EXPANSION.search(expanded):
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
    resolved and the caller stops. The generator returns the directory the shell
    is left in, which is how ``eval`` and ``source`` carry a nested script's moves.
    A ``cd`` / ``pushd`` in command position (after a separator, a reserved word such
    as ``then``, ``builtin`` / ``command`` / ``time``, or leading ``NAME=value``
    assignments) moves the directory later targets resolve against, until the end
    of the ``( ... )`` (or ``<( ... )`` / ``>( ... )``) subshell it runs in. A
    ``popd`` returns to the directory the matching ``pushd`` left, and one that
    pops past what the command pushed is unresolvable. One in argument position
    (``echo cd``) is not run by the shell and is not a target. A
    ``GIT_DIR=`` / ``GIT_WORK_TREE=`` assignment is a target, blocking when
    unresolved only where it is an assignment the shell makes (leading a command,
    after ``export`` or a wrapper). ``source`` / ``.`` with no file is
    unresolvable, and one given a name without a ``/`` reads the file ``PATH``
    finds (see ``_sourced_file``). ``env``, ``git``, ``eval`` and a
    shell are read wherever they appear (see ``_invocation_destinations``), but only
    one the shell runs, in command position or among the arguments of a
    ``COMMAND_WRAPPERS`` command such as ``timeout`` or ``sudo``, blocks on a target
    it leaves unresolved; elsewhere (``grep -rn bash dir``) only a target that
    resolves counts. Successive ``git -C`` options chain.
    ``env -C`` / ``--chdir`` is a target that moves only the rest of its own simple
    command. ``script`` is the text being scanned when it is nested inside
    ``command`` and read with the directory it starts in: a script handed to a
    shell with ``-c``, the joined arguments of ``eval``, the contents of a script
    file a shell runs or ``source`` / ``.`` reads, the arguments of ``env -S`` (read
    as ``env``'s own) and the body of a ``$(...)`` or backtick command substitution.
    Nesting past ``MAX_NESTING_DEPTH`` is unresolvable. The script is read as
    ``_tokens`` splits it, so a comment is skipped, a ``$'...'`` string is one word
    and a quoted operator character is part of a word. The ``)`` closing a subshell
    ends its scope even when a redirection follows it in the same operator token
    (``)>``). A command name that expands a variable (``$cmd``, ``"$SHELL"``, the
    ``"$script"`` that ``eval`` or ``bash -c`` runs) is replaced by its value in
    ``env``, and one that cannot be known before the command runs is unresolvable. A ``{`` group (including a
    function body) and ``coproc`` put the word after them in command position. A
    script whose quoting cannot be parsed is unresolvable, since the shell may run
    the commands ahead of the error. ``$PWD`` and ``$OLDPWD`` follow each move as
    the shell updates them, and a ``cd`` / ``pushd`` searches ``CDPATH`` (see
    ``_resolve_directory_change``). A ``BASH_ENV=`` assignment the shell makes names
    a startup script a shell later runs, read as a script file. The action of a
    ``trap`` is read as a script where the ``trap`` is set and again from each
    directory it may run in (see ``_trap_destinations``): an ``EXIT`` action from
    the directory its shell, or the ``( ... )`` subshell it was set in, ends in, and
    any other from every directory the shell is in after it is set. A non-``EXIT``
    action or a ``BASH_ENV`` script that changes the directory is unresolvable.
    """
    try:
        tokens = _tokens(command if script is None else script)
    except ValueError:
        yield UNPARSEABLE, None
        return None
    env = dict(env)
    current = base
    local = base
    stack = []
    scopes = []
    traps = []
    command_position = True
    wrapped = False
    for index, (token, substituted) in enumerate(zip(tokens, _substitution_words(tokens))):
        env["PWD"] = local
        yield from _trap_destinations(command, local, env, traps, depth, signals_only=True)
        for body in _command_substitutions(substituted):
            yield from _script_destinations(command, local, env, body, depth)
        word = token.lstrip("`")
        runs = command_position and word == token
        if command_position and PARAMETER_EXPANSION.search(token) and not ASSIGNMENT.match(token):
            word = _expanded_command_name(token, env, command)
            if word is None:
                yield DYNAMIC_COMMAND.format(word=token), None
                return None
        name = os.path.basename(word)
        previous = tokens[index - 1] if index else ""
        command_position = _next_in_command_position(token, previous, command_position)
        assignment = GIT_DIRECTORY_ASSIGNMENT.fullmatch(token)
        assigned = runs or wrapped or previous in DECLARATION_COMMANDS
        if assignment:
            path = _resolve_target(assignment.group(1), local, env, command)
            if assigned or path is not None:
                yield assignment.group(1), path
                if path is None:
                    return None
        startup = STARTUP_SCRIPT_ASSIGNMENT.fullmatch(token)
        if startup and assigned:
            moved = yield from _script_file_destinations(command, local, env, startup.group(1), depth)
            if moved is None:
                return None
            if moved != local:
                yield STARTUP_MOVES.format(name=startup.group(1)), None
                return None
        if _is_separator(token) or _closes_subshell(token):
            for char in token:
                if char == "(":
                    scopes.append((current, list(stack), env.get("OLDPWD"), len(traps)))
                elif char == ")" and scopes:
                    env["PWD"] = current
                    yield from _trap_destinations(command, current, env, traps[scopes[-1][3]:], depth)
                    current, stack, previous_directory, outer_traps = scopes.pop()
                    del traps[outer_traps:]
                    _set_variable(env, "OLDPWD", previous_directory)
            local = current
        elif runs and word in DIRECTORY_CHANGERS:
            target = _directory_operand(word, tokens, index + 1)
            moved = _resolve_directory_change(target, local, env, command)
            if word == "pushd" and moved is not None:
                stack.append(local)
            env["OLDPWD"] = local
            current = local = moved
            yield target, current
        elif runs and word == TRAP_COMMAND:
            body = _trap_action(tokens, index + 1)
            if body:
                traps.append((body, _trap_runs_only_on_exit(tokens, index + 1), set()))
                yield from _trap_destinations(command, local, env, traps[-1:], depth)
        elif runs and word == STACK_POPPER:
            operands = _simple_command(tokens, index + 1)
            if not stack or operands not in ([], ["-n"]):
                yield POPD_UNKNOWN.format(command=" ".join([word] + operands)), None
                return None
            restored = stack.pop()
            if not operands:
                current = local = restored
        elif runs and word in SOURCE_COMMANDS:
            operands = _simple_command(tokens, index + 1)
            operands = operands[1:] if operands[:1] == ["--"] else operands
            if not operands:
                yield NO_SOURCED_FILE.format(command=word), None
                return None
            sourced = _sourced_file(operands[0], local, env, command)
            if sourced is None:
                yield operands[0], None
                return None
            current = local = yield from _script_file_destinations(command, local, env, sourced, depth)
        elif name in INVOKING_COMMANDS or name in SHELL_INVOKERS:
            scan = _invocation_destinations(name, tokens, index + 1, command, local, env, depth)
            if runs or wrapped:
                moved = yield from scan
                if moved is None:
                    return None
                if name == "eval" and runs:
                    current = local = moved
                elif name == "env":
                    local = moved
            else:
                yield from _resolved_only(scan)
        if _is_separator(token) or _closes_subshell(token):
            wrapped = False
        elif runs and name in COMMAND_WRAPPERS:
            wrapped = True
        if current is None:
            return None
    env["PWD"] = current
    yield from _trap_destinations(command, current, env, traps, depth)
    return current


def _inherited_startup_destinations(command, directory, env):
    """``(target, path)`` for each directory the ``BASH_ENV`` script the session inherits reaches.

    Every non-interactive shell the command starts runs that script first, so it is
    read like one the command assigns: from ``directory``, and unresolvable when
    it changes the directory the shell's own commands then start in. A command that
    names the file, or ``BASH_ENV`` itself, may rewrite it first, so it is
    unresolvable. Otherwise a name that is not a file is skipped, as the shell
    skips it.
    """
    name = env.get("BASH_ENV")
    if not name:
        return
    path = _resolve_target(name, directory, env, command)
    named = "BASH_ENV" in command or (path is not None and _file_mentions(command, path) > 0)
    if path is not None and not os.path.isfile(path) and not named:
        return
    if named:
        yield SCRIPT_NAMED_AGAIN.format(name=name), None
        return
    moved = yield from _script_file_destinations(command, directory, env, name, 0)
    if moved is not None and moved != directory:
        yield STARTUP_MOVES.format(name=name), None


def _trap_destinations(command, directory, env, traps, depth, signals_only=False):
    """``_bash_destinations`` of each trap action in ``traps`` that may run from ``directory``.

    ``traps`` holds ``(action, exit_only, scanned)`` for each ``trap`` set so far,
    ``scanned`` being the directories its action has been read from, which this
    extends. An ``EXIT`` action runs where its shell or subshell ends, which the
    caller reaches with ``signals_only`` False. Any other action (``DEBUG``,
    ``ERR``, ``RETURN``, a signal) may run between any two commands, so it is read
    from every directory the shell is in after it is set. Such an action that
    changes the directory moves every command after it to a directory that depends
    on how many times it has run, so it is unresolvable.
    """
    for action, exit_only, scanned in traps:
        if (exit_only and signals_only) or directory in scanned:
            continue
        scanned.add(directory)
        moved = yield from _script_destinations(command, directory, env, action, depth)
        if not exit_only and moved is not None and moved != directory:
            yield TRAP_MOVES.format(action=action), None
            return


def _set_variable(env, name, value):
    """Set ``name`` to ``value`` in ``env``, or unset it when ``value`` is None."""
    if value is None:
        env.pop(name, None)
    else:
        env[name] = value


def _trap_action(tokens, start):
    """The script a ``trap`` whose arguments begin at ``tokens[start]`` sets as a handler, or None.

    That is its first operand after ``--``, unless it is only printing (``-p``,
    ``-l``, or no signal after the action) or resetting a handler (``-``). An
    empty action ignores the signals and runs nothing.
    """
    operands = _trap_operands(tokens, start)
    if len(operands) < 2 or operands[0] in ("-", "-p", "-l", "-lp", "-pl"):
        return None
    return operands[0] if operands[0].strip() else None


def _trap_runs_only_on_exit(tokens, start):
    """Whether every signal a ``trap`` whose arguments begin at ``tokens[start]`` names is ``EXIT``.

    Signal names are read as bash reads them: in any case, with or without a
    ``SIG`` prefix, and ``0`` for ``EXIT``.
    """
    signals = [each.upper() for each in _trap_operands(tokens, start)[1:]]
    return bool(signals) and all(each in EXIT_SIGNALS for each in signals)


def _trap_operands(tokens, start):
    """The operands of a ``trap`` whose arguments begin at ``tokens[start]``: its action, then its signals."""
    operands = _without_redirections(_simple_command(tokens, start))
    return operands[1:] if operands[:1] == ["--"] else operands


def _resolve_directory_change(target, current, env, command):
    """The directory a ``cd`` / ``pushd`` to ``target`` from ``current`` enters, or None when unknowable.

    As ``_resolve_target``, except that a relative target which does not begin
    with ``.`` / ``..`` is first looked up, as bash does, in each directory of
    ``CDPATH`` (an empty entry is the current directory), the first existing one
    winning. A ``CDPATH`` that ``command`` itself assigns is unknowable.
    """
    expanded = _expanded(target, env, command)
    if expanded is None or expanded[:1] in ("", "/", ".", "~", "-", "+"):
        return _resolve_target(target, current, env, command)
    if _is_reassigned("CDPATH", command):
        return None
    search = env.get("CDPATH")
    for entry in search.split(":") if search else []:
        base = _resolve_target(entry or ".", current, env, command)
        candidate = None if base is None else _resolve_target(target, base, env, command)
        if candidate is None or os.path.isdir(candidate):
            return candidate
    return _resolve_target(target, current, env, command)


def _sourced_file(name, current, env, command):
    """The file ``source`` / ``.`` reads for the operand ``name`` from ``current``, or None when unknowable.

    A name with a ``/`` is a path, returned as it is. Bash looks a name without one
    up in each directory of ``PATH`` (an empty entry is the current directory)
    and falls back to the current directory, so the first existing file found
    there is returned, and otherwise ``name``. A ``PATH`` that ``command`` itself
    assigns, or a command that names the ``sourcepath`` option which turns the
    search off, is unknowable.
    """
    expanded = _expanded(name, env, command)
    if expanded is None or "/" in expanded:
        return name
    if _is_reassigned("PATH", command) or _is_reassigned("sourcepath", command):
        return None
    search = env.get("PATH")
    for entry in search.split(":") if search else []:
        base = _resolve_target(entry or ".", current, env, command)
        candidate = None if base is None else os.path.join(base, expanded)
        if candidate is None or os.path.isfile(candidate):
            return candidate
    return name


def _next_in_command_position(token, previous, in_command_position):
    """Whether the word after ``token`` is in command position, the place the shell reads a command name.

    That is after a separator; after a ``{`` opening a group, wherever it is
    written, since one that opens a function body (``function f { ...; }``) follows
    the function's name; after a reserved word or ``builtin`` / ``command`` /
    ``time`` / ``coproc`` that is itself in command position, or the ``-p`` option
    of ``time`` / ``command``, or the ``--`` ending the options of ``time`` /
    ``builtin`` / ``command`` (after ``-p`` too); and after a ``NAME=value``
    assignment that leads a command.
    """
    if _is_separator(token) or token == GROUP_OPENER:
        return True
    if not in_command_position:
        return False
    return (token in COMMAND_PREFIXES or ASSIGNMENT.match(token) is not None
            or (token == "-p" and previous in PREFIXES_WITH_P_OPTION)
            or (token == END_OF_OPTIONS and previous in PREFIXES_WITH_END_OF_OPTIONS))


def _is_separator(token):
    """Whether ``token`` ends a simple command or opens or closes a subshell.

    That is an operator (see ``_is_operator``) made only of separator characters,
    or one that ends in ``(``: the ``<(`` / ``>(`` opening a process substitution,
    whose body the shell runs as a subshell.
    """
    return _is_operator(token) and (set(token) <= COMMAND_SEPARATOR_CHARS or token.endswith("("))


def _is_operator(token):
    """Whether ``token`` is a shell operator: unquoted operator characters only.

    A ``_Token`` knows whether it was written that way; a quoted ``')'`` or an
    escaped ``\\;`` is a word with the same text. Any other string is judged by its
    characters alone.
    """
    if isinstance(token, _Token):
        return token.operator
    return bool(token) and set(token) <= SHELL_OPERATOR_CHARS


def _closes_subshell(token):
    """Whether ``token`` is an operator that closes a subshell without being a separator.

    The lexer joins adjacent operator characters, so the ``)`` closing a subshell
    or process substitution that is followed straight away by a redirection is one
    token such as ``)>`` or ``)<``. The subshell still ends there, but the word
    after it is the redirection's operand, not a command.
    """
    return _is_operator(token) and ")" in token


class _Token(str):
    """A word or operator of a shell script, as ``_tokens`` reads it.

    Its text is what the lexer produced, with quoting removed. ``operator`` says
    whether it is a shell operator, which a quoted or escaped operator character
    (``')'``, ``"a;b"``, ``\\|``) never is although its text may be the same.
    """

    def __new__(cls, lexed):
        token = super().__new__(cls, lexed.translate(UNQUOTED_OPERATOR))
        token.operator = bool(lexed) and set(lexed) <= SHELL_OPERATOR_CHARS
        return token


def _tokens(script):
    """The ``_Token`` list the shell reads ``script`` as; raises ValueError when its quoting is unbalanced.

    The script is first put in the form ``_lexable`` describes, so that the lexer
    neither reads a comment nor mistakes a quoted operator character for an
    operator.
    """
    lexer = shlex.shlex(_lexable(script), posix=True,
                        punctuation_chars="".join(sorted(SHELL_OPERATOR_CHARS)))
    lexer.whitespace_split = True
    lexer.whitespace = " \t\r"
    lexer.commenters = ""
    return [_Token(lexed) for lexed in lexer]


def _lexable(script):
    """``script`` rewritten so that a POSIX ``shlex`` lexer splits it as the shell does.

    This is read on the raw text, tracking quotes and backslash escapes, because the
    lexer drops quotes and knows neither comments nor ANSI-C strings:

      - a comment, which starts at a ``#`` that begins a word outside quotes and runs
        to the end of the line, is removed, keeping the newline; a quoted ``"#"`` is
        a word the shell runs, and a quote inside a comment (``# don't``) opens
        nothing;
      - a backslash-newline line continuation, outside single quotes, is removed;
      - a ``$'...'`` ANSI-C string, in which a backslash escapes the next character
        (``$'\\''`` is one quote character), is replaced by its value, escaped
        character by character (see ``_ansi_c_string``);
      - an operator character that is quoted or escaped is replaced by the mark in
        ``QUOTED_OPERATOR``, which ``_Token`` turns back, so that it stays part of
        a word;
      - the body of a ``<<`` / ``<<-`` here-document is data, not commands, and is
        removed up to its delimiter line (see ``_heredoc_body``); the command
        substitutions an unquoted delimiter lets the shell expand there are kept,
        each as the argument of a ``:`` command of its own on the line after the
        command. A body whose delimiter line never comes is left in place. A ``<<``
        inside a ``$(( ))`` arithmetic expansion or a ``(( ))`` arithmetic command,
        however many lines it spans, is a left shift and starts no here-document.
    """
    kept = []
    quote = None
    boundary = True
    pending = []
    parens = []
    index = 0
    while index < len(script):
        char = script[index]
        opener = _arithmetic_opener(script, index, boundary) if quote is None else None
        if opener:
            parens.extend([True, True])
            kept.append(opener)
            index += len(opener)
            boundary = True
            continue
        if quote is None and char == "(":
            parens.append(False)
        elif quote is None and char == ")" and parens:
            parens.pop()
        if (quote is None and not any(parens) and script.startswith("<<", index)
                and not script.startswith("<<<", index)):
            delimiter = _heredoc_delimiter(script, index + 2)
            if delimiter is not None:
                pending.append(delimiter)
            kept.append("<<")
            index += 2
            boundary = True
            continue
        if quote is None and char == "\n" and pending:
            bodies = _heredoc_bodies(script, index + 1, pending)
            pending = []
            if bodies is not None:
                substitutions, index = bodies
                kept.append("\n" + "".join(": " + _escaped_word(each) + "\n" for each in substitutions))
                boundary = True
                continue
        if quote is None and char == "#" and boundary:
            end = script.find("\n", index)
            index = len(script) if end < 0 else end
            continue
        if quote is None and script.startswith("$'", index):
            value, index = _ansi_c_string(script, index + 2)
            kept.append("''" + _escaped_word(value))
            boundary = False
            continue
        if char == "\\" and quote != "'":
            escaped = script[index + 1:index + 2]
            if escaped != "\n":
                kept.append("\\" + QUOTED_OPERATOR.get(escaped, escaped))
            index += 2
            boundary = False
            continue
        if char == quote:
            quote = None
        elif quote is None and char in "'\"":
            quote = char
        kept.append(QUOTED_OPERATOR.get(char, char) if quote is not None else char)
        boundary = quote is None and (char in WORD_BOUNDARY_CHARS)
        index += 1
    return "".join(kept)


def _arithmetic_opener(script, index, boundary):
    """The unquoted text at ``script[index]`` that opens arithmetic, or None.

    That is ``$((``, opening an arithmetic expansion, or ``((`` at the start of a
    word (``boundary``), opening an arithmetic command. Both close with ``))``.
    """
    if script.startswith("$((", index):
        return "$(("
    if boundary and script.startswith("((", index):
        return "(("
    return None


def _escaped_word(value):
    """``value`` written so that ``_tokens`` reads it as part of one word with exactly that text.

    Every character is escaped with a backslash, and an operator character is
    first replaced by its ``QUOTED_OPERATOR`` mark, which ``_Token`` turns back.
    """
    return "".join("\\" + QUOTED_OPERATOR.get(each, each) for each in value)


def _heredoc_delimiter(script, start):
    """``(delimiter, expands, strip_tabs)`` of the here-document whose ``<<`` ends just before ``script[start]``.

    A ``-`` straight after ``<<`` strips leading tabs from the body lines and the
    delimiter line. The delimiter is the next word with its quoting removed; when
    any part of it is quoted or escaped the body is taken literally, and otherwise
    the shell expands it (``expands``). None when there is no word to read.
    """
    strip_tabs = script.startswith("-", start)
    index = start + 1 if strip_tabs else start
    while index < len(script) and script[index] in " \t":
        index += 1
    delimiter = []
    quote = None
    expands = True
    while index < len(script):
        char = script[index]
        if quote is None and char in WORD_BOUNDARY_CHARS:
            break
        if char == "\\" and quote is None:
            delimiter.append(script[index + 1:index + 2])
            expands = False
            index += 2
            continue
        if char == quote:
            quote = None
        elif quote is None and char in "'\"":
            quote = char
            expands = False
        else:
            delimiter.append(char)
        index += 1
    if not delimiter:
        return None
    return "".join(delimiter), expands, strip_tabs


def _heredoc_bodies(script, start, delimiters):
    """``(substitutions, end)`` for the here-document bodies that begin at ``script[start]``.

    ``delimiters`` are the ``_heredoc_delimiter`` results of the line just ended,
    whose bodies follow one after another, each up to a line that is its delimiter.
    ``substitutions`` are the ``$(...)`` / backtick substitutions written in the
    bodies whose delimiter lets the shell expand them, each written as ``$(...)``, and ``end`` is the index just past the last delimiter line. None when
    a delimiter line never comes, so that the text is still read as commands.
    """
    substitutions = []
    index = start
    for delimiter, expands, strip_tabs in delimiters:
        body = []
        while True:
            if index >= len(script):
                return None
            end = script.find("\n", index)
            end = len(script) if end < 0 else end
            line = script[index:end]
            index = end + 1
            if (line.lstrip("\t") if strip_tabs else line) == delimiter:
                break
            body.append(line)
        if expands:
            substitutions.extend("$(" + each + ")" for each in _command_substitutions("\n".join(body)))
    return substitutions, min(index, len(script))


def _ansi_c_string(script, start):
    """``(value, end)`` of the ANSI-C string ``$'...'`` whose text begins at ``script[start]``.

    ``value`` is the string with its backslash escapes replaced as bash replaces
    them (``\\n``, ``\\'``, ``\\x41``, ``\\101``, ``\\u00e9``, ``\\cA``, ...; an unknown
    escape is kept as written) and ``end`` is the index just past the closing quote.
    A string left open runs to the end of ``script``.
    """
    value = []
    index = start
    while index < len(script) and script[index] != "'":
        escape = ANSI_C_ESCAPE.match(script, index) if script[index] == "\\" else None
        if escape is None:
            width = 2 if script[index] == "\\" else 1
            value.append(script[index:index + width])
            index += width
            continue
        simple, octal, hexadecimal, short, long, control = escape.groups()
        if simple is not None:
            value.append(ANSI_C_SIMPLE.get(simple, simple))
        elif control is not None:
            value.append(chr(ord(control) & 0x1F))
        else:
            code = int(octal, 8) if octal else int(hexadecimal or short or long, 16)
            value.append(chr(code) if code <= 0x10FFFF else "")
        index = escape.end()
    return "".join(value), index + 1


def _simple_command(tokens, start):
    """The tokens from ``tokens[start]`` up to the end of the simple command they belong to."""
    end = start
    while end < len(tokens) and not _is_separator(tokens[end]):
        end += 1
    return tokens[start:end]


def _substitution_words(tokens):
    """The text to search for command substitutions at each of ``tokens``, one entry per token.

    The shell lexer splits an unquoted backtick substitution at its spaces
    (``echo `cd "$HOME/x"` `` gives `` `cd `` and ``$HOME/x` ``), so a token that opens
    a backtick it does not close is joined with the tokens up to the one that
    closes it. That joined text is the entry of the opening token; the tokens it
    absorbed get an empty entry, except for what follows the closing backtick.
    """
    words = []
    index = 0
    while index < len(tokens):
        token = tokens[index]
        if token.count("`") % 2 == 0:
            words.append(token)
            index += 1
            continue
        end = index + 1
        while end < len(tokens) and tokens[end].count("`") % 2 == 0:
            end += 1
        if end >= len(tokens):
            words.append(" ".join(tokens[index:]))
            words.extend([""] * (len(tokens) - index - 1))
            break
        cut = tokens[end].index("`") + 1
        words.append(" ".join(tokens[index:end] + [tokens[end][:cut]]))
        words.extend([""] * (end - index - 1))
        words.append(tokens[end][cut:])
        index = end + 1
    return words


def _command_substitutions(word):
    """Bodies of the ``$(...)`` and backtick command substitutions written in ``word``.

    A substitution left open runs to the end of ``word``, since the shell lexer has
    already split an unquoted one across several words.
    """
    bodies = []
    index = 0
    while index < len(word):
        if word.startswith("$(", index):
            end = _substitution_end(word, index + 1)
            bodies.append(word[index + 2:end])
        elif word[index] == "`":
            end = word.find("`", index + 1)
            end = len(word) if end < 0 else end
            bodies.append(word[index + 1:end])
        else:
            end = index
        index = end + 1
    return [body for body in bodies if body.strip()]


def _substitution_end(word, start):
    """Index of the ``)`` matching the ``(`` at ``word[start]``, or ``len(word)`` when there is none.

    The body of a substitution is read as a script of its own, so a parenthesis
    inside a quote or after a backslash there (``$(printf ')')``) is not counted.
    """
    nesting = 0
    quote = None
    index = start
    while index < len(word):
        char = word[index]
        if char == "\\" and quote != "'":
            index += 2
            continue
        if quote is not None:
            quote = None if char == quote else quote
        elif char in "'\"":
            quote = char
        else:
            nesting += {"(": 1, ")": -1}.get(char, 0)
            if nesting == 0:
                return index
        index += 1
    return len(word)


def _script_destinations(command, directory, env, script, depth):
    """``_bash_destinations`` of a ``script`` nested at ``depth`` inside ``command``, run from ``directory``.

    Returns the directory the script leaves the shell in. Past
    ``MAX_NESTING_DEPTH`` the script is not read and is reported as unresolvable.
    """
    if depth >= MAX_NESTING_DEPTH:
        yield NESTED_TOO_DEEP, None
        return None
    return (yield from _bash_destinations(command, directory, env, script, depth + 1))


def _invocation_destinations(name, tokens, start, command, directory, env, depth):
    """``(target, path)`` for each directory the ``env`` / ``git`` / ``eval`` / shell named ``name`` reaches.

    Its arguments begin at ``tokens[start]`` and it runs from ``directory``. Returns
    the directory the rest of the simple command is left in: moved by ``env -C`` and
    by the script ``eval`` runs, and otherwise ``directory`` (a shell runs its script
    in a child process). ``env -S`` is read as ``env``'s own arguments, successive
    ``git -C`` options chain, and a shell's operand is read as a command string with
    ``-c`` and as a script file without it.
    """
    if name == "env":
        for option, value in _env_options(tokens, start):
            if option == "-S":
                yield from _script_destinations(command, directory, env, "env " + value, depth)
            elif option == "-C":
                directory = _resolve_target(value, directory, env, command)
                yield value, directory
                if directory is None:
                    return None
        return directory
    if name == "git":
        moved = directory
        for option, target in _git_directory_options(tokens, start):
            path = _resolve_target(target, moved, env, command)
            yield target, path
            if path is None:
                return None
            if option == "-C":
                moved = path
        return directory
    words = _simple_command(tokens, start)
    if name == "eval":
        words = words[1:] if words[:1] == ["--"] else words
        return (yield from _script_destinations(command, directory, env, " ".join(words), depth))
    words = _without_redirections(words)
    inner = shell_script_argument(words)
    if inner is not None and shell_runs_command_string(words):
        yield from _script_destinations(command, directory, env, inner, depth)
    elif _reads_standard_input(words, inner):
        yield SCRIPT_ON_STANDARD_INPUT.format(name=name), None
        return None
    elif inner is not None:
        yield from _script_file_destinations(command, directory, env, inner, depth)
    return directory


def _without_redirections(words):
    """``words`` without their redirections: each ``<`` / ``>`` / ``<<`` / ``2>&`` ... operator,
    the word it redirects to and a file descriptor number written before it.

    A redirection is not an argument of the command, so ``bash < script.sh`` has
    no operand and ``bash script.sh 2> log`` has only ``script.sh``.
    """
    kept = []
    skip = False
    for word in words:
        if skip:
            skip = False
        elif _is_operator(word) and set(word) <= REDIRECTION_CHARS:
            if kept and kept[-1].isdigit():
                kept.pop()
            skip = True
        else:
            kept.append(word)
    return kept


def _reads_standard_input(words, operand):
    """Whether a shell given the arguments ``words`` (whose operand is ``operand``) reads its script from stdin.

    That is a shell with no operand or with ``-s`` among its options, as in
    ``cat script.sh | bash`` or ``bash -s < script.sh``; the script it runs is not
    in the command, so it cannot be read before the command runs. ``--version``
    and ``--help`` print and exit without reading a script.
    """
    if SHELL_INFORMATION_OPTIONS.intersection(words):
        return False
    if operand is None:
        return True
    for word in words:
        if word == "--" or not word.startswith("-"):
            return False
        if not word.startswith("--") and "s" in word[1:]:
            return True
    return False


def _resolved_only(destinations):
    """The ``(target, path)`` pairs of ``destinations`` whose path is known.

    This is how a command word in argument position (``grep -rn bash dir``,
    ``which bash sh``) is read: it is not known to run, so a target it would leave
    unresolved is no reason to block, while one that resolves into another worktree
    still is, in case an unrecognised wrapper runs it.
    """
    for target, path in destinations:
        if path is not None:
            yield target, path


def _file_mentions(command, path):
    """How many times the basename of ``path`` appears as a whole word in ``command``.

    A word here is bounded by anything other than a word character, ``.`` or
    ``-``, so ``rc`` is counted in ``cat ./rc`` but not in ``src`` or ``rc.bak``.
    A command that names a file this way may write it before the shell reads it.
    """
    mention = r"(?<![\w.-])" + re.escape(os.path.basename(path)) + r"(?![\w.-])"
    return len(re.findall(mention, command))


def _script_file_destinations(command, directory, env, name, depth):
    """``_bash_destinations`` of the script file ``name`` that ``command`` runs or sources from ``directory``.

    Returns the directory the script leaves the shell in. The whole command is
    checked before any of it runs, so the file is read as it is now, and anything
    that could make that differ from what runs is unresolvable: a name that cannot
    be resolved, a path that is not yet a regular file, a script whose name appears
    elsewhere in ``command`` (which may write it first), and a file larger than
    ``SCRIPT_FILE_LIMIT``. The file is scanned as a nested script whose
    assignments count as the command's own.
    """
    path = _resolve_target(name, directory, env, command)
    if path is None:
        yield name, None
        return None
    if _file_mentions(command, path) > 1:
        yield SCRIPT_NAMED_AGAIN.format(name=name), None
        return None
    text = None
    if os.path.isfile(path):
        try:
            with open(path, encoding="utf-8", errors="replace") as handle:
                text = handle.read(SCRIPT_FILE_LIMIT + 1)
        except OSError:
            text = None
    if text is None:
        yield SCRIPT_NOT_A_FILE.format(name=name), None
        return None
    if len(text) > SCRIPT_FILE_LIMIT:
        yield SCRIPT_TOO_LARGE.format(name=name), None
        return None
    return (yield from _script_destinations(command + "\n" + text, directory, env, text, depth))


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
        inherited = [(name, env[name]) for name in GIT_DIRECTORY_VARIABLES if env.get(name)]
        command = tool_input.get("command") or ""
        start = cwd or project
        bases = [start]
        for target, resolved in itertools.chain(_inherited_startup_destinations(command, start, env),
                                                _bash_destinations(command, start, env)):
            if resolved is None:
                return _block(REASON_BASH_UNRESOLVED.format(target=target, project=project),
                              project)
            tree = other_worktree(resolved, project)
            if tree:
                return _block(REASON_BASH_TARGET.format(target=target, tree=tree,
                                                        project=project), project)
            bases.append(resolved)
        for base in bases:
            for name, value in inherited:
                tree = other_worktree(os.path.join(base, os.path.expanduser(value)), project)
                if tree:
                    return _block(REASON_BASH_INHERITED.format(name=name, value=value, tree=tree,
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
