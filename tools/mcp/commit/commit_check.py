#!/usr/bin/env python3
"""Decide whether a staged change and its ``commit.txt`` may be committed.

Agents do not run ``git commit``: the Bash hook ``block-git-commit`` refuses it.
They commit through the ``ar-commit`` server instead, which runs the checks in
this module first and commits only when none of them finds a problem. The
checks are the commit-message rules of the root ``CLAUDE.md``:

  attribution       the message may not attribute authorship: no
                    ``Co-Authored-By:``-style trailer, no tool credit such as
                    "Generated with <assistant>", no line that is only an
                    assistant identity. The patterns are those of
                    ``io.flowtree.jobs.AuthorAttribution``, which applies the
                    same rule to the messages of FlowTree jobs; this module
                    refuses a message carrying any of them rather than
                    removing it, because the message is the agent's to rewrite.
  private link      the message may not carry a link only its author or the
                    project's own network can open, as decided by
                    ``.claude/hooks/lib/private_url_check.py``.
  temporary id      neither the message nor a line the change adds may carry a
                    temporary identifier, as decided by
                    ``scripts/check-temporary-identifiers.py``: a plan
                    document's handles anywhere, and the generic shapes (an id
                    beside a word such as task, job, run or commit, a
                    timestamped round branch name) on added lines. Which
                    directories hold plan documents is read from
                    ``AR_PLAN_DIRECTORIES`` (comma-separated), defaulting to
                    this repository's ``docs/plans/`` and
                    ``docs/qa/retrospectives/``, so a consumer whose plans live
                    elsewhere configures its own.
  private product   neither the message nor a line the change adds may name a
                    private downstream product. The names are configuration of
                    the machine, not of this public repository: they are read
                    from ``AR_PRIVATE_PRODUCT_NAMES`` (comma-separated). This
                    check applies only when the repository being committed is
                    not itself one of those products; a private product's own
                    repository (identified by its ``origin`` remote name,
                    compared case-insensitively) naturally names itself, so the
                    check is skipped there while every other check still runs.

  inline comment    a comment the change wrote into may not be a long inline
                    comment, as decided by
                    ``.claude/hooks/lib/inline_comment_check.py``: the staged
                    file is judged as it will be committed, so a comment built
                    up over several edits, or written by a script, is refused
                    here whichever way it reached the index.

Besides the content checks, a commit needs a branch other than the default
branch, a staged change, and a message whose first line is not blank; and
``commit.txt`` must not be part of the change.
"""
import importlib.util
import os
import re
import sys
from pathlib import Path
from typing import Callable, Iterable, NamedTuple, Optional

REPOSITORY = Path(__file__).resolve().parents[3]

sys.path.insert(0, str(REPOSITORY / ".claude" / "hooks" / "lib"))
import inline_comment_check  # noqa: E402
import private_url_check  # noqa: E402


def _load_identifier_check():
    """Loads ``scripts/check-temporary-identifiers.py``, whose file name is not importable."""
    path = REPOSITORY / "scripts" / "check-temporary-identifiers.py"
    spec = importlib.util.spec_from_file_location("check_temporary_identifiers", path)
    module = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = module
    spec.loader.exec_module(module)
    return module


identifier_check = _load_identifier_check()

MESSAGE_FILE = "commit.txt"
"""The file an agent writes its commit message to, at the top of the working tree."""

DEFAULT_BRANCHES = frozenset({"master", "main"})
"""Branches an agent never commits to directly."""

PRIVATE_NAMES_VARIABLE = "AR_PRIVATE_PRODUCT_NAMES"
"""The environment variable listing the private product names, comma-separated."""

PRIVATE_REPOSITORIES_VARIABLE = "AR_PRIVATE_REPOSITORIES"
"""The environment variable listing the private repositories as ``owner/name``, comma-separated."""

ASSISTANTS = r"(?:claude|anthropic|copilot|chatgpt|openai|gpt-?[0-9]|codex|cursor|gemini)"

TRAILER_LINE = re.compile(r"(?i)^[\W\d_]*(?:co[- ]?)?(?:authored|written|assisted)[- ]?by[ \t]*:.*$")
"""A git trailer naming an author or co-author, e.g. ``Co-Authored-By: <name>``."""

TOOL_CREDIT_LINE = re.compile(
    r"(?i)^[\W\d_]*(?:co[- ]?)?(?:generated|created|authored|produced|written|assisted)"
    r"[- ]?(?:with|by)\b.*\b" + ASSISTANTS + r"\b.*$")
"""A line crediting a named assistant or vendor, e.g. ``Generated with <assistant>``."""

IDENTITY_LINE = re.compile(
    r"(?i)^[\W\d_]*(?:https?://)?"
    r"(?:noreply@anthropic\.com|claude\.com/claude-code|claude\.ai/code)[\W\d_]*$")
"""A line that is nothing but an assistant's e-mail address or product URL."""

INLINE_MARKER = re.compile(
    r"(?i)(?:co[- ]?)?(?:authored|written|assisted)[- ]?by[ \t]*:"
    r"|(?:co[- ]?)?(?:generated|created|produced|authored|written|assisted)"
    r"[- ]?(?:with|by)[ \t]+" + ASSISTANTS)
"""Attribution inside a line that also carries other text."""


class Problem(NamedTuple):
    """One reason a commit is refused."""

    check: str
    location: str
    text: str

    def describe(self) -> str:
        """Returns the report line for this problem."""
        return f"{self.check}: {self.location}: {self.text}"


def attribution_lines(message: str) -> list[tuple[int, str]]:
    """Returns the numbered lines of ``message`` that attribute authorship."""
    found = []
    for number, line in enumerate(message.splitlines(), start=1):
        if (TRAILER_LINE.match(line) or TOOL_CREDIT_LINE.match(line)
                or IDENTITY_LINE.match(line) or INLINE_MARKER.search(line)):
            found.append((number, line.strip()))
    return found


def private_product_names(value: Optional[str] = None) -> list[str]:
    """Returns the configured private product names; ``value`` overrides the environment."""
    raw = os.environ.get(PRIVATE_NAMES_VARIABLE, "") if value is None else value
    return [name.strip() for name in raw.split(",") if name.strip()]


def private_repositories(value: Optional[str] = None) -> list[str]:
    """Returns the configured private repositories, ``owner/name``; ``value`` overrides the environment.

    Read from ``AR_PRIVATE_REPOSITORIES``, the variable the controller's
    ``PrivateReferenceDetector`` and the pull request check
    (``tools/ci/check_private_references.py``) read. Each is matched in any case
    wherever its slug stands as a whole, which includes every GitHub URL of it.
    An entry without exactly one ``/`` is not a repository and is ignored.
    """
    raw = os.environ.get(PRIVATE_REPOSITORIES_VARIABLE, "") if value is None else value
    entries = [entry.strip().lower() for entry in raw.split(",")]
    return [entry for entry in entries if entry.count("/") == 1 and "" not in entry.split("/")]


def repository_slug(origin_url: str) -> Optional[str]:
    """Returns a repository's ``owner/name`` from the URL of its ``origin`` remote, or None."""
    name = repository_name(origin_url)
    url = origin_url.strip().rstrip("/")
    if url.endswith(".git"):
        url = url[:-len(".git")]
    parts = [part for part in re.split(r"[/:]", url.rstrip("/")) if part]
    if not name or len(parts) < 2:
        return None
    return f"{parts[-2]}/{name}"


def repository_name(origin_url: str) -> Optional[str]:
    """Returns a repository's name from the URL of its ``origin`` remote, or None.

    The name is the last path component with any trailing ``.git`` removed, for
    both the ``git@host:owner/name.git`` and ``https://host/owner/name(.git)``
    forms. An empty or nameless URL (no origin remote) yields None, so a caller
    can treat the absence of an origin as "name unknown".
    """
    url = origin_url.strip().rstrip("/")
    if url.endswith(".git"):
        url = url[:-len(".git")]
    url = url.rstrip("/")
    tail = re.split(r"[/:]", url)[-1] if url else ""
    return tail or None


def names_own_repository(repository: Optional[str], names: Iterable[str]) -> bool:
    """Returns whether a repository's own name is one of the private product names.

    The comparison is case-insensitive: a repository is its own product whatever
    the case of either name. A ``None`` repository (no origin remote) is never a
    match, so the product-name check stays in force when the repository is unknown.
    """
    if not repository:
        return False
    lowered = repository.lower()
    return any(lowered == name.lower() for name in names)


def private_product_pattern(names: Iterable[str]) -> Optional["re.Pattern[str]"]:
    """Compiles the names into one whole-word pattern, or returns None when there are none.

    A name written in lower case matches in any case; a name with capitals
    matches only as written, so a product named like an ordinary word is not
    found in prose that uses the word.
    """
    parts = [re.escape(name) if name != name.lower() else "(?i:" + re.escape(name) + ")"
             for name in names]
    return re.compile(r"\b(?:" + "|".join(parts) + r")\b") if parts else None


def message_problems(message: str, root: Path, tracked: Iterable[str],
                     products: Optional["re.Pattern[str]"],
                     read_ledger: Optional[Callable[[str], str]] = None,
                     plan_directories: Optional[Iterable[str]] = None) -> list[Problem]:
    """Returns every problem with the text of a commit message.

    ``root`` is the working tree being committed and ``tracked`` its tracked
    files, from which the plan documents defining temporary identifiers are read.
    ``read_ledger`` supplies a ledger's text from the staged snapshot; see
    ``change_problems``. ``plan_directories`` names the directories holding plan
    documents; when it is None they are resolved from the environment, so a
    consumer whose plans live elsewhere configures ``AR_PLAN_DIRECTORIES``.
    """
    directories = (identifier_check.plan_directories() if plan_directories is None
                   else tuple(plan_directories))
    problems = []
    lines = message.splitlines()
    if not lines or not lines[0].strip():
        problems.append(Problem("message", f"{MESSAGE_FILE}:1", "the first line (the subject) is blank"))
    for number, line in attribution_lines(message):
        problems.append(Problem("attribution", f"{MESSAGE_FILE}:{number}", line))
    for link in private_url_check.private_links(message, private_url_check.lab_hosts()):
        problems.append(Problem("private link", MESSAGE_FILE, link))
    plans = [path for path in tracked if identifier_check.is_plan_path(path, directories)]
    for identifier in identifier_check.discover_identifiers(root, plans, read_ledger):
        for match in identifier.pattern.finditer(message):
            number = message.count("\n", 0, match.start()) + 1
            problems.append(Problem("temporary id", f"{MESSAGE_FILE}:{number}",
                                    f"'{match.group(0)}' {identifier.source}"))
    for index, line in enumerate(lines):
        preceding = "\n".join(lines[max(0, index - identifier_check.CONTEXT_LINES):index])
        following = "\n".join(lines[index + 1:index + 1 + identifier_check.CONTEXT_LINES])
        for violation in identifier_check.generic_identifiers(MESSAGE_FILE, index + 1, line,
                                                              preceding, following):
            problems.append(Problem("temporary id", f"{MESSAGE_FILE}:{index + 1}",
                                    f"'{violation.text}' is {violation.source}"))
        if products is not None:
            for match in products.finditer(line):
                problems.append(Problem("private product", f"{MESSAGE_FILE}:{index + 1}",
                                        f"names '{match.group(0)}'"))
    return problems


def change_problems(diff: str, root: Path, staged: Iterable[str], tracked: Iterable[str],
                    products: Optional["re.Pattern[str]"],
                    read_ledger: Optional[Callable[[str], str]] = None,
                    plan_directories: Optional[Iterable[str]] = None) -> list[Problem]:
    """Returns every problem with the lines a staged change adds.

    ``diff`` is the staged change as a unified diff, ``staged`` the paths it
    touches, and ``tracked`` the working tree's tracked files. ``read_ledger``
    supplies a tracked file's text from the staged snapshot rather than the
    working tree — a plan ledger when discovering identifiers, and a staged
    file when deciding whether it is generated — so an unstaged edit or deletion
    of a tracked file does not change which identifiers are enforced for this
    commit or abort the read. ``plan_directories`` names the directories holding
    plan documents; when it is None they are resolved from the environment, so a
    consumer whose plans live elsewhere configures ``AR_PLAN_DIRECTORIES``.

    ``commit.txt`` must be neither staged (it would be committed) nor already
    tracked (the commit would delete the committed copy); added lines of a plan
    document are exempt from the temporary-identifier check but not from the
    private-product check.
    """
    directories = (identifier_check.plan_directories() if plan_directories is None
                   else tuple(plan_directories))
    staged = list(staged)
    tracked = list(tracked)
    problems = []
    if MESSAGE_FILE in staged:
        problems.append(Problem("message", MESSAGE_FILE, "is staged; it must not be part of the commit"))
    elif MESSAGE_FILE in tracked:
        problems.append(Problem("message", MESSAGE_FILE,
                                "is a tracked file; it must be an untracked scratch file so the commit "
                                "does not delete committed content"))
    plans = [path for path in tracked if identifier_check.is_plan_path(path, directories)]
    identifiers = identifier_check.discover_identifiers(root, plans, read_ledger)
    changed = identifier_check.parse_diff(diff)
    for path in staged:
        if path not in changed:
            continue
        plan = identifier_check.is_plan_path(path, directories)
        for number, line in sorted(changed[path].items()):
            if not line.added:
                continue
            if not plan:
                for violation in identifier_check.plan_identifiers(path, number, line.text, identifiers):
                    problems.append(Problem("temporary id", f"{path}:{number}",
                                            f"'{violation.text}' {violation.source}"))
            if products is not None:
                for match in products.finditer(line.text):
                    problems.append(Problem("private product", f"{path}:{number}",
                                            f"names '{match.group(0)}'"))
    for violation in identifier_check.scan_added(root, diff, staged, read_ledger,
                                                 plan_directories=directories):
        problems.append(Problem("temporary id", f"{violation.path}:{violation.line}",
                                f"'{violation.text}' is {violation.source}"))
    problems.extend(comment_problems(diff, root, staged, read_ledger))
    return problems


def comment_problems(diff: str, root: Path, staged: Iterable[str],
                     read_staged: Optional[Callable[[str], str]] = None) -> list[Problem]:
    """Returns the long inline comments a staged change wrote into.

    Each staged source file is read from the staged snapshot (``read_staged``)
    when one is supplied, otherwise from the working tree, and judged whole;
    a finding is a problem when the change added any line of the comment it
    sits in. A file that cannot be read is a problem too, since a change that
    cannot be judged is not allowed through.
    """
    problems = []
    added = inline_comment_check.diff_added(diff)
    for path in staged:
        if not inline_comment_check.governs(path) or not added.get(path):
            continue
        try:
            text = (read_staged(path) if read_staged is not None
                    else (root / path).read_text(encoding="utf-8", errors="replace"))
        except Exception as failure:
            problems.append(Problem("inline comment", path, f"could not be read ({failure})"))
            continue
        for line, reason in inline_comment_check.violations(path, text, added[path]):
            problems.append(Problem("inline comment", f"{path}:{line}",
                                    f"{reason}; move the text to the javadoc or delete it"))
    return problems


def branch_problems(branch: str, defaults: Iterable[str] = DEFAULT_BRANCHES) -> list[Problem]:
    """Returns the problems with committing on ``branch``.

    ``defaults`` are the repository's default branches; the server adds the
    branch each remote's HEAD points at to ``DEFAULT_BRANCHES``.
    """
    if not branch:
        return [Problem("branch", "HEAD", "is detached; check out a branch first")]
    if branch in set(defaults):
        return [Problem("branch", branch, "is a default branch; commit on a feature branch")]
    return []
