#!/usr/bin/env python3
"""Refuse a public repository's pull request whose text names or links a private repository.

A pull request in a public repository is public text: its title, its
description and the messages of its commits can be read by anyone. A
workstream whose primary repository is private and whose dependent repository
is public must therefore keep every reference to the private side out of the
public pull request. The controller already refuses such a write when it makes
it (``GitHubWriteGuard`` with ``PrivateReferenceDetector``); this is the check
that catches the text however it got there, and fails the pull request's
pipeline until it is removed.

Which repositories are private is never written into this repository. It comes
from two places, and either one is enough to fail the check:

  configuration   ``AR_PRIVATE_REPOSITORIES`` (``owner/repo``, comma-separated)
                  and ``AR_PRIVATE_PRODUCT_NAMES`` (comma-separated product
                  names; a repository with such a name is private too), the
                  same variables the controller and the commit tool read. A
                  name written in lower case matches in any case, a name with
                  capitals only as written.
  GitHub          every repository the text links (a GitHub URL in web, API or
                  git form) or cross-references (``owner/repo#N``) other than
                  the pull request's own is looked up; one GitHub does not show
                  to be public (private, or absent) is a finding. At most
                  ``MAX_LOOKUPS`` repositories are looked up; text that would
                  need more fails rather than passing unchecked, and so does a
                  lookup that cannot be answered.

A finding is reported by its place (title, description line, commit and line)
and kind only. The matched text is never printed, since the job's log is as
public as the pull request, and neither are the configured names.

A private repository's pull request may name anything, so the check passes
there without reading it.

Usage:
    check_private_references.py PR_NUMBER

Environment:
    GITHUB_TOKEN              token with read access to the pull request
    GITHUB_REPOSITORY         ``owner/name`` of the pull request's repository
    GITHUB_API_URL            API root (default ``https://api.github.com``)
    AR_PRIVATE_REPOSITORIES   configured private repositories (may be unset)
    AR_PRIVATE_PRODUCT_NAMES  configured private product names (may be unset)

Exit codes:
    0  no reference to a private repository or product
    1  a reference was found, or the text could not be fully checked
"""

import json
import os
import re
import sys
import urllib.error
import urllib.request

#: The environment variable listing private repositories as ``owner/repo``.
REPOSITORIES_VARIABLE = "AR_PRIVATE_REPOSITORIES"

#: The environment variable listing private product names.
NAMES_VARIABLE = "AR_PRIVATE_PRODUCT_NAMES"

#: The most repositories looked up for one pull request.
MAX_LOOKUPS = 20

#: The most commits read: GitHub lists at most this many for a pull request.
MAX_COMMITS = 250

PRODUCT_NAME = "names a private product"
CONFIGURED_REPOSITORY = "names a private repository"
NOT_PUBLIC_REPOSITORY = "links a repository that is not public (private, or absent)"

# A GitHub repository URL in web, API or git form, capturing owner and name. The
# host must stand alone (not ``notgithub.com``, not ``gist.github.com``); a
# backslash separates segments as a browser reads it; an empty port is no port.
GITHUB_URL = re.compile(
    r"(?i)(?:(?:https?|ssh)://(?:[^/@\s]+@)?|git@)?"
    r"(?<![A-Za-z0-9.-])"
    r"(?:(?:www\.)?github\.com(?::[0-9]*)?[/\\]"
    r"|api\.github\.com(?::[0-9]*)?[/\\](?:repos[/\\])?"
    r"|(?:www\.|api\.)?github\.com:)"
    r"([A-Za-z0-9_.-]+)[/\\]([A-Za-z0-9_.-]+)")

# A cross-reference to an issue or pull request of another repository.
ISSUE_REFERENCE = re.compile(r"(?<![\w./-])([A-Za-z0-9][A-Za-z0-9-]*)/([A-Za-z0-9_.-]+)#[0-9]+\b")

# First path segments of github.com that are site pages, not owners.
SITE_PATHS = frozenset({
    "about", "apps", "collections", "codespaces", "contact", "customer-stories",
    "dashboard", "enterprise", "explore", "features", "login", "marketplace",
    "new", "notifications", "organizations", "orgs", "pricing", "pulls",
    "issues", "readme", "search", "security", "settings", "site", "sponsors",
    "team", "topics", "trending", "users",
})


class UncheckedReferences(Exception):
    """The text references more repositories than may be looked up, or a lookup failed."""


def configured(variable, environ=None):
    """Returns the comma-separated entries of ``variable``, stripped, empties dropped."""
    raw = (os.environ if environ is None else environ).get(variable, "")
    return [entry.strip() for entry in raw.split(",") if entry.strip()]


def _repository(owner, name):
    """Normalises an ``owner``/``name`` pair to lower-case ``owner/name``, or None for a site page."""
    name = name.rstrip(".")
    if name.lower().endswith(".git"):
        name = name[:-4]
    if not owner or not name or owner.lower() in SITE_PATHS:
        return None
    return "%s/%s" % (owner.lower(), name.lower())


def referenced_repositories(text):
    """Returns the repositories ``text`` links or cross-references, lower case, in order."""
    found = []
    for pattern in (GITHUB_URL, ISSUE_REFERENCE):
        for match in pattern.finditer(text):
            repository = _repository(match.group(1), match.group(2))
            if repository and repository not in found:
                found.append(repository)
    return found


def _word(name):
    """A whole-word pattern for a product name: any case when written in lower case."""
    flags = re.IGNORECASE if name == name.lower() else 0
    return re.compile(r"(?<![A-Za-z0-9_])" + re.escape(name) + r"(?![A-Za-z0-9_])", flags)


def _slug(repository):
    """A pattern for a bare ``owner/repo`` slug of a configured private repository."""
    return re.compile(r"(?<![\w.-])" + re.escape(repository) + r"(?![\w-])", re.IGNORECASE)


def findings(texts, own_repository, private_repositories, product_names, is_public):
    """Finds every reference to a private repository or product in ``texts``.

    Args:
        texts: ``(place, text)`` pairs; a finding is reported at ``place`` and
            the line of ``text`` it is on.
        own_repository: the pull request's repository, ``owner/name``; it is
            public by the premise of the check and is never looked up.
        private_repositories: configured private repositories, ``owner/name``.
        product_names: configured private product names.
        is_public: a callable taking ``owner/name`` and returning whether GitHub
            shows that repository to be public; it may raise
            :class:`UncheckedReferences`.

    Returns:
        ``(place, kind)`` pairs, in order, without the matched text.

    Raises:
        UncheckedReferences: more than ``MAX_LOOKUPS`` repositories would need
            looking up, or a lookup could not be answered.
    """
    own = own_repository.lower()
    private = {repository.lower() for repository in private_repositories}
    names = [_word(name) for name in product_names]
    product_repositories = {name.lower() for name in product_names}
    slugs = [_slug(repository) for repository in sorted(private)]

    to_look_up = []
    for _, text in texts:
        for repository in referenced_repositories(text):
            if (repository != own and repository not in private
                    and repository.split("/", 1)[1] not in product_repositories
                    and repository not in to_look_up):
                to_look_up.append(repository)
    if len(to_look_up) > MAX_LOOKUPS:
        raise UncheckedReferences("the text references %d repositories; at most %d are looked up"
                                  % (len(to_look_up), MAX_LOOKUPS))
    not_public = {repository for repository in to_look_up if not is_public(repository)}

    result = []
    for place, text in texts:
        for number, line in enumerate(text.splitlines(), start=1):
            at = "%s line %d" % (place, number)
            kinds = []
            linked = referenced_repositories(line)
            if any(pattern.search(line) for pattern in names):
                kinds.append(PRODUCT_NAME)
            if (any(pattern.search(line) for pattern in slugs)
                    or any(repository in private
                           or repository.split("/", 1)[1] in product_repositories
                           for repository in linked)):
                kinds.append(CONFIGURED_REPOSITORY)
            if any(repository in not_public for repository in linked):
                kinds.append(NOT_PUBLIC_REPOSITORY)
            result.extend((at, kind) for kind in kinds)
    return result


class GitHub:
    """The few GitHub API reads the check makes."""

    def __init__(self, api, token):
        self.api = api.rstrip("/")
        self.token = token

    def get(self, path):
        """Returns the decoded JSON of ``GET path``; raises ``urllib.error.HTTPError``."""
        request = urllib.request.Request(self.api + path, headers={
            "Accept": "application/vnd.github+json",
            "X-GitHub-Api-Version": "2022-11-28",
        })
        request.add_unredirected_header("Authorization", "Bearer " + self.token)
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)

    def is_public(self, repository):
        """Whether GitHub shows ``repository`` to be public; a repository it hides is not."""
        try:
            return not self.get("/repos/" + repository).get("private", True)
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return False
            raise UncheckedReferences("a repository lookup failed with HTTP %d" % error.code)
        except (urllib.error.URLError, OSError, ValueError) as error:
            raise UncheckedReferences("a repository lookup failed (%s)" % type(error).__name__)

    def pull_request_texts(self, repository, number):
        """Returns the ``(place, text)`` pairs of a pull request: title, description, commits."""
        pull = self.get("/repos/%s/pulls/%d" % (repository, number))
        texts = [("title", pull.get("title") or ""), ("description", pull.get("body") or "")]
        for page in range(1, MAX_COMMITS // 100 + 2):
            commits = self.get("/repos/%s/pulls/%d/commits?per_page=100&page=%d"
                               % (repository, number, page))
            for commit in commits:
                texts.append(("commit %s message" % commit["sha"][:12],
                              commit.get("commit", {}).get("message") or ""))
            if len(commits) < 100:
                break
        return texts


def check(github, repository, number, environ=None):
    """Checks pull request ``number`` of ``repository``; returns the exit code."""
    try:
        if github.get("/repos/" + repository).get("private", True):
            print("%s is not public, so its pull requests may name private repositories."
                  % repository)
            return 0
        texts = github.pull_request_texts(repository, number)
        found = findings(texts, repository, configured(REPOSITORIES_VARIABLE, environ),
                         configured(NAMES_VARIABLE, environ), github.is_public)
    except (UncheckedReferences, urllib.error.URLError, OSError, ValueError) as problem:
        print("::error::Could not check pull request #%d for references to private "
              "repositories: %s. The check fails rather than pass text it did not read."
              % (number, problem))
        return 1
    for place, kind in found:
        print("::error::Pull request #%d: %s %s. Remove it: a public repository's pull "
              "request must not name or link a private repository." % (number, place, kind))
    if found:
        return 1
    print("Pull request #%d names and links no private repository." % number)
    return 0


def main(argv):
    """Checks the pull request named on the command line."""
    if len(argv) != 2 or not argv[1].isdigit():
        print("usage: check_private_references.py PR_NUMBER", file=sys.stderr)
        return 1
    github = GitHub(os.environ.get("GITHUB_API_URL", "https://api.github.com"),
                    os.environ["GITHUB_TOKEN"])
    return check(github, os.environ["GITHUB_REPOSITORY"], int(argv[1]))


if __name__ == "__main__":
    sys.exit(main(sys.argv))
