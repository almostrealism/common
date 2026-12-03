#!/usr/bin/env python3
"""The one definition, for the CI scripts, of whether a path is marked as not
requiring review by a ``.ftignore`` marker file.

A directory that contains a file named ``.ftignore`` is marked, recursively:
that directory and everything beneath it is ignored. Presence of the marker is
what matters — the contents of the marker file are not interpreted. A purely
generated or bookkeeping directory (the vendor-promotion inventory, for one)
carries the marker so that a commit touching only such directories counts as
"no change that requires review" everywhere FlowTree or CI asks whether
something changed.

The matching algorithm is shared with the Java implementation in
``flowtree/base/.../io/flowtree/git/FtignoreMatcher.java``; both are driven by
the same fixtures in ``tools/ci/testdata/ftignore-cases.json`` so they cannot
drift apart. "Ignored" means: some ancestor directory of the path (the
repository root included) contains the marker file. The path's own basename is
never treated as a directory, so a marker only ignores paths strictly beneath
its directory, and the marker file itself is ignored because it sits inside the
directory it marks.

Deciding whether a change needs no review is a trust question, so the marker
directories must be read from the trusted base/parent tree the change is
measured against, never from the changed tree itself: otherwise a change could
add ``src/.ftignore`` beside ``src/Changed.java`` and exempt its own code. Pass
``--base <ref>`` to resolve markers from that git ref's tree rather than the
working tree. A path that is itself a ``.ftignore`` marker is always treated as
a reviewable change (never exempt), which is what makes resolving from the base
tree safe: the marker's introduction is always reviewed before any later change
relies on it.

Subcommands (paths are read from the arguments, or one per line from stdin when
none are given):

``filter``       print the input paths that are NOT exempt, one per line. The
                 CI change-detection step keeps only the paths that still count
                 as a change by piping its diff through this.
``all-ignored``  exit 0 when the input is non-empty and every path is exempt,
                 1 otherwise. An empty input is never "all ignored". The
                 auto-review step decides whether a push changed only ignored
                 paths with this.
``ignored``      exit 0 when the single path argument is exempt, 1 otherwise.
"""

import argparse
import os
import subprocess
import sys

MARKER_FILE_NAME = ".ftignore"


def ancestor_directories(repo_relative_path):
    """The ancestor directories of ``repo_relative_path``, repository root
    first, as repository-relative ``/``-separated strings (the root is the
    empty string). The path's own final segment is the file name and is never
    returned as a directory. Returns ``[]`` for an empty path."""
    if repo_relative_path is None:
        return []
    normalized = repo_relative_path.replace("\\", "/").strip()
    while normalized.startswith("./"):
        normalized = normalized[2:]
    normalized = normalized.lstrip("/")
    if not normalized:
        return []
    segments = normalized.split("/")
    directories = [""]
    current = []
    for segment in segments[:-1]:
        current.append(segment)
        directories.append("/".join(current))
    return directories


def is_ignored_with_markers(marker_directories, repo_relative_path):
    """Whether ``repo_relative_path`` is ignored given the set of directories
    that contain a marker. This is the pure form of the rule, with no
    filesystem access, used by the shared fixtures. A marker directory is
    repository-relative and ``/``-separated, with the empty string denoting the
    repository root."""
    if not marker_directories:
        return False
    normalized_markers = {m.replace("\\", "/").rstrip("/") for m in marker_directories}
    return any(directory in normalized_markers
               for directory in ancestor_directories(repo_relative_path))


def marker_directories(tracked_paths):
    """The directories that contain a ``.ftignore`` marker among
    ``tracked_paths``, repository-relative and ``/``-separated (``""`` is the
    repository root). A path is a marker only when its basename is exactly
    ``.ftignore``, so a file such as ``foo.ftignore`` is not one. This is how a
    caller resolves the marker set from a trusted ref's file listing."""
    markers = set()
    for path in tracked_paths or []:
        if path is None:
            continue
        normalized = path.replace("\\", "/").strip()
        while normalized.startswith("./"):
            normalized = normalized[2:]
        normalized = normalized.lstrip("/")
        if not normalized:
            continue
        head, _, tail = normalized.rpartition("/")
        if tail == MARKER_FILE_NAME:
            markers.add(head)
    return markers


def marker_directories_from_tree(ref, root="."):
    """The marker directories in the git tree at ``ref``. Fails safe to an empty
    set when the ref cannot be read (unknown ref, not a repository, fetch not yet
    performed), so an unreadable base exempts nothing — the safe direction."""
    try:
        result = subprocess.run(
            ["git", "ls-tree", "-r", "--name-only", ref],
            cwd=root, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL,
            check=False, text=True)
    except OSError:
        return set()
    if result.returncode != 0:
        return set()
    return marker_directories(result.stdout.splitlines())


def is_marker_file(repo_relative_path):
    """Whether the path is itself a ``.ftignore`` marker file (by basename). Such
    a path is always a reviewable change, so adding, editing or removing a marker
    is never exempt from review."""
    if not repo_relative_path:
        return False
    normalized = repo_relative_path.replace("\\", "/").strip().rstrip("/")
    if not normalized:
        return False
    return normalized.rpartition("/")[2] == MARKER_FILE_NAME


def is_ignored(root, repo_relative_path):
    """Whether ``repo_relative_path`` is ignored under the working tree rooted
    at ``root``, reading marker files from disk."""
    for directory in ancestor_directories(repo_relative_path):
        marker = os.path.join(root, directory, MARKER_FILE_NAME) if directory \
            else os.path.join(root, MARKER_FILE_NAME)
        if os.path.isfile(marker):
            return True
    return False


def all_ignored(root, paths):
    """Whether ``paths`` is non-empty and every entry is ignored under
    ``root``. An empty collection is not "all ignored": a change set that
    touched nothing has its own settled handling and must not be reported as an
    ignored-only change."""
    paths = [p for p in paths if p]
    if not paths:
        return False
    return all(is_ignored(root, path) for path in paths)


def _read_paths(args):
    """The path arguments, or one path per non-empty line of stdin when none
    were given."""
    if args:
        return args
    return [line.strip() for line in sys.stdin if line.strip()]


def _exempt_predicate(args):
    """A predicate for whether a changed path is exempt from review: it lies
    under a marked directory and is not itself a marker file. With ``--base`` the
    marker directories come from that trusted git ref's tree, so a marker added
    in the same change cannot exempt its siblings; without it they are read from
    the working tree (the local, untrusted form)."""
    base = getattr(args, "base", None)
    if base:
        markers = marker_directories_from_tree(base, args.root)

        def geometric(path):
            return is_ignored_with_markers(markers, path)
    else:
        def geometric(path):
            return is_ignored(args.root, path)

    def exempt(path):
        return geometric(path) and not is_marker_file(path)

    return exempt


def _main(argv):
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--root", default=".", help="repository working tree root")
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("filter", "all-ignored", "ignored"):
        sub = commands.add_parser(name)
        sub.add_argument("--base", default=None,
                         help="resolve markers from this git ref's tree instead of the working tree")
        sub.add_argument("paths", nargs="*")
    args = parser.parse_args(argv)

    exempt = _exempt_predicate(args)
    if args.command == "filter":
        for path in _read_paths(args.paths):
            if not exempt(path):
                print(path)
        return 0
    if args.command == "all-ignored":
        paths = [path for path in _read_paths(args.paths) if path]
        return 0 if paths and all(exempt(path) for path in paths) else 1
    paths = _read_paths(args.paths)
    if len(paths) != 1:
        print("ftignore: 'ignored' takes exactly one path", file=sys.stderr)
        return 2
    return 0 if exempt(paths[0]) else 1


if __name__ == "__main__":
    sys.exit(_main(sys.argv[1:]))
