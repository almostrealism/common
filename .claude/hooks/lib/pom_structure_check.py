#!/usr/bin/env python3
"""Decide whether a pom.xml change alters the dependency or module structure.

The dependency and module structure of the Maven build is changed only on a
branch whose name starts with ``structure/``. That name is chosen before the
work starts and is visible in the pull request, so it declares that the
structure IS the subject of the branch and is reviewed as such, the same way a
``ci/`` branch declares the pipeline. Everywhere else a structural change is
refused. This module is the one definition of "structural" and of the branch
exception, shared by every route that enforces it:

  - ``block-pom-write.sh`` (PreToolUse, Write/Edit/MultiEdit) refuses the edit;
  - ``source_write_check.py`` (PostToolUse, Bash) reports a pom.xml a shell
    command changed, which no edit hook sees;
  - ``tools/ci/agent-protection/check-pom-structure.sh`` runs a copy of this
    file read from the branch's merge base and fails the ``changes`` job.

A change is structural when a line it adds or removes opens or closes a
``<dependency>``, ``<dependencies>`` or ``<dependencyManagement>`` element, or
touches a ``<module>``, ``<modules>`` or ``<parent>`` element. Every other line
of a pom (versions, properties, group and artifact ids, exclusions, plugin
configuration) may change on any branch. Lines are compared with difflib, so
only lines that actually differ count, never the context around them.

The branch is read from the repository that holds the pom.xml, not from the
session's directory: a job's checkout and a dependent repository checked out
beside it are each on their own branch (the harness prepares both on the job's
target branch). A detached HEAD, a path outside any repository, or a git that
cannot be run leaves the branch unknown, and an unknown branch is never a
``structure/`` branch: the structural change is refused.

This file depends on the standard library only, so the CI check can run a copy
of it extracted from a commit with ``python3 -I``.

CLI:

  python3 pom_structure_check.py --stdin
      Claude Code PreToolUse adapter. Reads the hook payload from stdin; exits
      2 with the reason on stderr to block, 0 to allow.

  python3 pom_structure_check.py --ci <merge-base> <branch>
      CI check, run at the top of a checkout of the branch head. Compares every
      pom.xml that differs between <merge-base> and HEAD. Exits 0 when nothing
      structural changed or the branch is a structure/ branch, 4 when a
      structural change is on any other branch, 1 when the comparison could not
      be made.
"""

import difflib
import json
import os
import re
import subprocess
import sys

#: The branch prefix on which structural pom.xml changes are allowed.
STRUCTURE_BRANCH_PREFIX = "structure/"

#: Lines that define the dependency and module graph. A changed line matching
#: any of these is a structural change.
STRUCTURAL_PATTERNS = (
    re.compile(r"<dependenc"),      # <dependency>, <dependencies>, <dependencyManagement>
    re.compile(r"</?modules?\b"),   # <module>, <modules>, </module>, </modules>
    re.compile(r"</?parent\b"),     # <parent>, </parent>
)

#: Exit code of the CI mode when a structural change is on the wrong branch.
EXIT_BLOCKED = 4

#: Exit code of the CI mode when the comparison could not be made.
EXIT_UNCHECKED = 1


def is_pom(path):
    """Whether a path names a Maven build file."""
    return bool(path) and path.endswith("pom.xml")


def is_structure_branch(branch):
    """Whether a branch name declares the build structure as its subject.

    :param branch: the branch name, or ``None`` when it is not known
    :return: ``True`` only for a known name that starts with ``structure/``
    """
    return bool(branch) and branch.startswith(STRUCTURE_BRANCH_PREFIX)


def structural_lines(old_lines, new_lines):
    """Return the added or removed lines that change the build structure.

    :param old_lines: the text before the change, as a list of lines
    :param new_lines: the text after the change, as a list of lines
    :return: the stripped structural lines among those that differ, in diff order
    """
    found = []
    for line in difflib.unified_diff(old_lines, new_lines, lineterm=""):
        if line.startswith("+++") or line.startswith("---"):
            continue
        if not (line.startswith("+") or line.startswith("-")):
            continue
        content = line[1:]
        if any(pattern.search(content) for pattern in STRUCTURAL_PATTERNS):
            found.append(content.strip())
    return found


def _git(directory, *args):
    """Run git in ``directory``; return stripped stdout, or ``None`` on failure."""
    try:
        done = subprocess.run(("git", "-C", directory) + args,
                              capture_output=True, text=True, timeout=10)
    except (OSError, subprocess.SubprocessError):
        return None
    if done.returncode != 0:
        return None
    return done.stdout.strip()


def repository_branch(path):
    """Return the branch checked out in the repository that holds ``path``.

    The nearest existing directory at or above the path is asked, so a pom.xml
    that does not exist yet (a new module) is judged by the repository it is
    being written into.

    :param path: an absolute path to a file, existing or not
    :return: the short branch name, or ``None`` when HEAD is detached, the path
        is in no repository, or git cannot be run
    """
    directory = os.path.dirname(os.path.abspath(path))
    while directory and not os.path.isdir(directory):
        parent = os.path.dirname(directory)
        if parent == directory:
            return None
        directory = parent
    branch = _git(directory, "symbolic-ref", "--quiet", "--short", "HEAD")
    return branch or None


def _payload_lines(tool, tool_input, file_path):
    """Return ``(old_lines, new_lines)`` pairs for the change a tool call makes."""
    if tool == "Write":
        try:
            with open(file_path, encoding="utf-8", errors="replace") as handle:
                old_lines = handle.read().splitlines()
        except FileNotFoundError:
            old_lines = []
        return [(old_lines, str(tool_input.get("content", "")).splitlines())]
    if tool == "Edit":
        return [(str(tool_input.get("old_string", "")).splitlines(),
                 str(tool_input.get("new_string", "")).splitlines())]
    if tool == "MultiEdit":
        return [(str(edit.get("old_string", "")).splitlines(),
                 str(edit.get("new_string", "")).splitlines())
                for edit in tool_input.get("edits") or [] if isinstance(edit, dict)]
    return []


def refusal(file_path, lines, branch, blocked=True):
    """Return the message a structural change receives.

    The edit hook refuses the edit before it happens, so its message opens with
    ``BLOCKED``. The shell-write check only learns of a change after a command
    has made it, so it passes ``blocked=False`` and the message reports the
    change instead of claiming to have stopped it.

    :param file_path: the pom.xml being changed
    :param lines: the structural lines the change adds or removes
    :param branch: the branch of the pom's repository, or ``None`` when unknown
    :param blocked: whether the change was refused, rather than already made
    """
    where = ("branch %r" % branch) if branch else (
        "a branch that could not be determined (detached HEAD, or no repository)")
    opening = ("BLOCKED: This pom.xml edit changes" if blocked
               else "A shell command changed this pom.xml's")
    return "\n".join(
        [opening + " dependency or module structure, "
         "which may change only on a structure/ branch.",
         "",
         "File: %s" % file_path,
         "It is on %s." % where,
         "",
         "Offending lines:"]
        + ["    %s" % line for line in lines]
        + ["",
           "Structure means <dependency>, <dependencies>, <dependencyManagement>,",
           "<module>, <modules> and <parent> entries added, removed or rewritten.",
           "Structural changes belong on a branch named structure/..., chosen before",
           "the work starts; CI fails the same change on any other branch.",
           "Non-structural changes (versions, properties, group and artifact ids,",
           "exclusions, plugin configuration) are allowed on every branch."])


def decide(payload):
    """Decide a PreToolUse hook payload.

    :param payload: the hook payload (``tool_name``, ``tool_input``, ``cwd``)
    :return: ``None`` to allow, or the refusal message
    """
    tool = payload.get("tool_name", "")
    tool_input = payload.get("tool_input") or {}
    file_path = str(tool_input.get("file_path", ""))
    if not is_pom(file_path):
        return None
    if not os.path.isabs(file_path):
        file_path = os.path.join(payload.get("cwd") or os.getcwd(), file_path)

    lines = []
    for old_lines, new_lines in _payload_lines(tool, tool_input, file_path):
        lines.extend(structural_lines(old_lines, new_lines))
    if not lines:
        return None

    branch = repository_branch(file_path)
    if is_structure_branch(branch):
        return None
    return refusal(file_path, lines, branch)


def _show(ref, path):
    """Return a file's lines at ``ref`` (``[]`` when absent there), or raise."""
    spec = "%s:%s" % (ref, path)
    exists = subprocess.run(("git", "cat-file", "-e", spec), capture_output=True)
    if exists.returncode != 0:
        return []
    done = subprocess.run(("git", "show", spec), capture_output=True)
    if done.returncode != 0:
        raise RuntimeError("git show %s failed: %s"
                           % (spec, done.stderr.decode("utf-8", "replace").strip()))
    return done.stdout.decode("utf-8", "replace").splitlines()


def changed_structure(merge_base):
    """Return ``{path: structural lines}`` for each pom.xml changed since ``merge_base``.

    :raises RuntimeError: when git cannot list or read the changed files
    """
    listed = subprocess.run(("git", "diff", "--name-only", "--no-renames", "-z",
                             merge_base, "HEAD"), capture_output=True)
    if listed.returncode != 0:
        raise RuntimeError("git diff %s HEAD failed: %s"
                           % (merge_base, listed.stderr.decode("utf-8", "replace").strip()))
    found = {}
    for path in listed.stdout.decode("utf-8", "replace").split("\0"):
        if not is_pom(path):
            continue
        lines = structural_lines(_show(merge_base, path), _show("HEAD", path))
        if lines:
            found[path] = lines
    return found


def check_branch(merge_base, branch):
    """Run the CI check and return its exit code, printing the verdict."""
    try:
        found = changed_structure(merge_base)
    except RuntimeError as error:
        print("::error::The pom.xml structure check could not compare the branch "
              "with its merge base: %s" % error)
        return EXIT_UNCHECKED

    if not found:
        print("No pom.xml dependency or module structure changed.")
        return 0

    listing = []
    for path in sorted(found):
        listing.append("  %s" % path)
        listing.extend("      %s" % line for line in found[path])

    if is_structure_branch(branch):
        print("Branch %s is a structure/ branch: the dependency and module "
              "structure may change on it." % branch)
        print("\n".join(listing))
        return 0

    print("::error::The dependency or module structure of pom.xml changed on %s, "
          "which is not a structure/... branch" % (branch or "this branch"))
    print("")
    print("Adding or removing <dependency>, <dependencies>, <dependencyManagement>,")
    print("<module>, <modules> or <parent> entries is allowed only on a branch named")
    print("structure/..., chosen before the work starts because the build structure")
    print("is its subject. Move this change to such a branch, or revert it here.")
    print("Versions, properties and coordinates of existing entries may change on any branch.")
    print("")
    print("Structural changes:")
    print("\n".join(listing))
    return EXIT_BLOCKED


def main(argv=None):
    """Command-line entry point; see the module docstring."""
    argv = list(sys.argv[1:] if argv is None else argv)
    if argv[:1] == ["--stdin"]:
        try:
            payload = json.load(sys.stdin)
        except ValueError:
            return 0
        message = decide(payload if isinstance(payload, dict) else {})
        if message is None:
            return 0
        print(message, file=sys.stderr)
        return 2
    if argv[:1] == ["--ci"] and len(argv) == 3:
        return check_branch(argv[1], argv[2])
    print("usage: pom_structure_check.py --stdin | --ci <merge-base> <branch>",
          file=sys.stderr)
    return EXIT_UNCHECKED


if __name__ == "__main__":
    sys.exit(main())
