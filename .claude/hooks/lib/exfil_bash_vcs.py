"""``git`` and ``gh`` handling for the exfiltration guard.

Both are the official channel to the project's origin — ``git push`` is
the only way the harness is supposed to publish — so the rule is
narrow: ``git push`` must go to ``origin``, ``origin`` must be this
project's origin (or a repository the allowlist pins in ``[git-remotes]``,
exactly or by owner), and it must be an allowlisted git remote.
``gh`` is allowed for the read/write operations on issues, PRs, runs and
workflows, and ``gh api`` is limited to read requests; anything that
uploads a body (``--body-file``, ``-f``, ``-F``) is a block.

Some ``gh`` operations are the project owner's acts. The guard refuses them
with a message that says so:

- merging a pull request: ``gh pr merge`` in any form, a mutating request
  to a ``.../merge`` endpoint, or the GraphQL merge mutations;
- marking a pull request ready with ``gh pr ready``, which can dispatch
  plan implementation;
- dispatching a workflow with the ``override_integrity_checks`` input,
  through ``gh workflow run`` or a ``gh api`` request to
  ``.../dispatches``, because that input waives the integrity gates;
- rerunning a run with ``gh run rerun``, which replays the original
  dispatch's inputs where the guard cannot see them.

This module is the leaf of the bash dispatch tree — no other guard
module imports from it.
"""
import os
import re
import sys

if __name__ != "__main__" and not __package__:
    HERE = os.path.dirname(os.path.abspath(__file__))
    if HERE not in sys.path:
        sys.path.insert(0, HERE)

from exfil_bash_lex import (GuardError, is_glob_or_brace, is_shell_expanded,
                            match_flag, owner_repo)


# `gh` subcommands allowed at all, and the flags that turn an allowed one
# into an upload.
GH_ALLOWED_SUBCOMMANDS = frozenset({
    "pr", "issue", "run", "workflow", "search", "status", "browse", "label",
    "cache", "auth", "repo", "release", "api", "extension", "alias", "config",
    "help", "version", "--version", "--help",
})
GH_ALLOWED_SECOND = {
    "auth": {"status"},
    "repo": {"view", "list", "clone"},
    "release": {"list", "view", "download"},
    "extension": {"list"},
    "alias": {"list"},
    "config": {"get", "list"},
    "cache": {"list", "delete"},
}
GH_BODY_FILE_FLAGS = frozenset({"--body-file", "-F"})
GH_API_BODY_FLAGS = frozenset({"-f", "-F", "--field", "--raw-field", "--input"})
GH_API_METHOD_FLAGS = frozenset({"-X", "--method"})
# The one ``gh pr``/``gh workflow``/``gh run`` option that can precede the action word with a value.
GH_REPO_FLAGS = frozenset({"-R", "--repo"})
GH_PR_OWNER_ACTS = {
    "merge": "gh pr merge: merging a pull request is the owner's act",
    "ready": "gh pr ready: marking a pull request ready can dispatch plan "
             "implementation; that is the owner's act",
}
GH_WORKFLOW_FIELD_FLAGS = frozenset({"-f", "-F", "--field", "--raw-field"})
# ``--json`` reads workflow inputs from stdin and ``--input`` from a file; neither is visible.
GH_WORKFLOW_UNSEEN_INPUT_FLAGS = frozenset({"--json", "--input"})
_OVERRIDE_INPUT = re.compile(r"override_integrity_checks", re.IGNORECASE)
_GH_API_DISPATCH = re.compile(r"/dispatches/?(\?.*)?$")
_GH_API_MERGE = re.compile(r"/merge/?(\?.*)?$")
_GH_GRAPHQL_OWNER_ACTS = re.compile(
    r"mergePullRequest|enablePullRequestAutoMerge|markPullRequestReadyForReview")

GIT_BLOCKED_SUBCOMMANDS = frozenset({
    "send-email", "svn", "p4", "daemon", "instaweb", "credential",
    "credential-store", "credential-cache", "imap-send", "request-pull",
})
_GIT_REMOTE_MUTATORS = frozenset({"add", "set-url", "rename"})
_GIT_CONFIG_SENSITIVE = re.compile(
    r"^(remote\.|url\.|http\.|https\.|core\.sshcommand|credential\.|core\.gitproxy|"
    r"core\.askpass|gpg\.program|diff\.external|sendemail\.|branch\.|include\.|"
    r"includeif\.)", re.IGNORECASE)
_GIT_GLOBAL_OPTS_WITH_ARG = {
    "-C", "-c", "--config-env", "--git-dir", "--work-tree", "--namespace", "--exec-path",
}
_GIT_PUSH_BLOCKED_FLAGS = ("--repo", "--receive-pack", "--exec")
# Environment variables that point git at a different repository, index or
# object store. They do the same thing as ``--git-dir`` / ``--work-tree`` but
# through the environment, so ``GIT_DIR=/tmp/other.git git push origin HEAD``
# looks like an ordinary push while git operates elsewhere.
_GIT_REPO_SELECTING_ENV = frozenset({
    "GIT_DIR", "GIT_WORK_TREE", "GIT_COMMON_DIR", "GIT_OBJECT_DIRECTORY",
    "GIT_ALTERNATE_OBJECT_DIRECTORIES", "GIT_NAMESPACE", "GIT_INDEX_FILE",
})
# Environment variables that override git's configuration or transport. They
# are the environment-borne equivalents of the ``-c`` / ``--config-env`` and
# remote/transport settings the guard already refuses on the command line:
# ``GIT_CONFIG_COUNT`` + ``GIT_CONFIG_KEY_n`` / ``GIT_CONFIG_VALUE_n`` inject
# config (including ``remote.origin.url``) after the guard has read the on-disk
# origin; ``GIT_CONFIG`` / ``GIT_CONFIG_GLOBAL`` / ``GIT_CONFIG_SYSTEM`` point
# config at an attacker-controlled file; and ``GIT_SSH`` / ``GIT_SSH_COMMAND``
# / ``GIT_PROXY_COMMAND`` / ``GIT_ASKPASS`` / ``GIT_EXTERNAL_DIFF`` run an
# arbitrary program as the transport. ``GIT_CONFIG_PARAMETERS`` is a second
# channel for the same ``-c`` config overrides (git reads it as a list of
# ``'key'='value'`` pairs), so it can rewrite ``remote.origin.url`` after the
# guard has read the on-disk origin just as ``GIT_CONFIG_COUNT`` can.
# ``GIT_EXEC_PATH`` is where git looks up its subcommands and the
# ``git-remote-*`` transport helpers; pointing it at an attacker-controlled
# directory replaces the transport with an arbitrary program, so it is the
# environment-borne equivalent of the ``--exec-path`` option refused below.
# ``GIT_PAGER`` / ``GIT_EDITOR`` are not here and stay allowed.
_GIT_CONFIG_TRANSPORT_ENV = frozenset({
    "GIT_CONFIG", "GIT_CONFIG_GLOBAL", "GIT_CONFIG_SYSTEM", "GIT_CONFIG_COUNT",
    "GIT_CONFIG_PARAMETERS", "GIT_SSH", "GIT_SSH_COMMAND", "GIT_PROXY_COMMAND",
    "GIT_ASKPASS", "GIT_EXTERNAL_DIFF", "GIT_EXEC_PATH",
})
# The indexed config variables come in numbered pairs, so they are matched by
# prefix rather than enumerated.
_GIT_CONFIG_TRANSPORT_ENV_PREFIXES = ("GIT_CONFIG_KEY_", "GIT_CONFIG_VALUE_")
# ``HOME`` / ``XDG_CONFIG_HOME`` relocate where git reads its user/global
# config from, so pointing them at an attacker-controlled directory loads a
# config that can rewrite ``remote.origin.url`` — the same outcome as
# ``GIT_CONFIG_GLOBAL``, through a different door.
_GIT_CONFIG_SEARCH_ENV = frozenset({"HOME", "XDG_CONFIG_HOME"})
# Standard proxy variables route git's connection through another host. They
# are honoured by git's HTTP transport regardless of case, so they are matched
# case-insensitively.
_PROXY_ENV_NAMES = frozenset({"http_proxy", "https_proxy", "all_proxy", "ftp_proxy"})


def _is_proxy_env(name):
    """Whether ``name`` is a standard proxy variable (case-insensitive)."""
    return name.lower() in _PROXY_ENV_NAMES


def is_repo_selecting_or_transport_env(name):
    """Whether ``name`` is a git environment variable that selects another
    repository, overrides git's configuration or transport, relocates where
    git reads its config, or routes the connection through another host.

    Shared with the dispatch module so that an ``export``/``declare`` of one of
    these in a separate simple command (``export GIT_DIR=…; git …``) is refused
    at the export, where the leading-assignment capture cannot see it."""
    return (name in _GIT_REPO_SELECTING_ENV or name in _GIT_CONFIG_TRANSPORT_ENV
            or name.startswith(_GIT_CONFIG_TRANSPORT_ENV_PREFIXES)
            or name in _GIT_CONFIG_SEARCH_ENV or _is_proxy_env(name))


def _git_call(argv):
    """Return (subcommand, args, global_opts) for a git argv."""
    opts = []
    j = 1
    while j < len(argv):
        tok = argv[j]
        if tok in _GIT_GLOBAL_OPTS_WITH_ARG:
            opts.append((tok, argv[j + 1] if j + 1 < len(argv) else ""))
            j += 2
            continue
        if tok.startswith("-"):
            opts.append((tok.split("=", 1)[0], tok.split("=", 1)[1] if "=" in tok else ""))
            j += 1
            continue
        break
    if j >= len(argv):
        return "", [], opts
    return argv[j], argv[j + 1:], opts


def _git_common_dir(ctx, directory):
    """Absolute git common directory of the repository found at ``directory``, else None."""
    rc, out = ctx.git.run(["rev-parse", "--git-common-dir"], cwd=directory)
    out = out.strip() if rc == 0 else ""
    if not out:
        return None
    return os.path.realpath(out if os.path.isabs(out) else os.path.join(directory, out))


def _linked_worktree_of(ctx, directory, toplevel):
    """True when ``directory`` is in a different work tree of the project's own repository.

    Linked worktrees share one common directory (objects, refs, configuration
    and remotes); a nested or separate repository has its own.
    """
    if not os.path.isdir(directory):
        return False
    rc, there = ctx.git.run(["rev-parse", "--show-toplevel"], cwd=directory)
    if rc != 0 or os.path.realpath(there.strip()) == toplevel:
        return False
    common = _git_common_dir(ctx, directory)
    return common is not None and common == _git_common_dir(ctx, toplevel)


def _git_working_dir(ctx, opts):
    """The directory a git invocation runs in, after its global options.

    ``-C`` inside this project's work tree only changes where git runs, so
    it is followed — provided the repository git finds there is this
    project's own work tree, not a nested repository inside it (a nested
    work tree or a bare repo both resolve to their own git directory). ``-C``
    into a linked worktree of this repository (``git worktree add``), inside
    the work tree or not, is followed too: it shares this repository's git
    common directory, and with it the configuration and remotes a push is
    checked against. ``-C`` anywhere else, a ``-C`` path the shell expands (``$DIR``, ``~/x``, a glob
    or brace list), and ``--git-dir`` / ``--work-tree`` at all, point git at
    another repository and are a block. ``--exec-path=DIR`` points git at
    another set of helper programs (``git-remote-*``) and is a block when a
    value is given; a bare ``--exec-path`` only prints the path and stays
    allowed. ``-c`` and ``--config-env`` that set
    remote or transport configuration, or whose value the shell computes, are
    a block. Successive ``-C`` options compose
    in git, which the guard does not follow, so more than one is a block
    too. Returns ``ctx.command_cwd`` itself when there is no ``-C``.
    """
    c_values = []
    for opt, value in opts:
        if opt in ("--git-dir", "--work-tree"):
            raise _GuardError(f"git {opt} points at another repository; only this project's "
                              f"origin may be pushed to")
        if opt == "--exec-path" and value:
            raise _GuardError("git --exec-path points git at another set of helper programs "
                              "(git-remote-*), which can replace the transport; denied")
        if opt in ("-c", "--config-env"):
            if is_shell_expanded(value):
                raise _GuardError(f"git {opt} {value!r} is computed at run time; the guard "
                                  f"cannot tell what configuration it sets, so write it out "
                                  f"literally")
            if _GIT_CONFIG_SENSITIVE.match(value):
                raise _GuardError(f"git {opt} {value!r} rewrites remote/transport "
                                  f"configuration; denied")
        if opt == "-C":
            c_values.append(value)
    if not c_values:
        return ctx.command_cwd
    if len(c_values) > 1:
        raise _GuardError("git with more than one -C; the guard does not compose successive "
                          "directory changes, so pass a single -C")
    target = c_values[0]
    if is_shell_expanded(target) or is_glob_or_brace(target) or target.startswith("~"):
        raise _GuardError(f"git -C {target} names a directory the shell expands at run time; "
                          f"the guard cannot confirm it is inside this project, so write the "
                          f"path out literally")
    base = ctx.require_cwd("git -C")
    resolved = os.path.realpath(target if os.path.isabs(target) else os.path.join(base, target))
    toplevel = os.path.realpath(ctx.project_toplevel)
    if _linked_worktree_of(ctx, resolved, toplevel):
        return resolved
    if os.path.commonpath([resolved, toplevel]) != toplevel:
        raise _GuardError(f"git -C {target} points at another repository ({resolved}); only "
                          f"this project's origin may be pushed to")
    # Containment means ``resolved`` is under the work tree, not that it is the
    # work tree: a repository nested inside it (its own ``.git``, or a bare repo
    # with no work tree at all) also passes. Compare the git directory git
    # actually selects — an in-tree plain directory resolves up to this
    # project's ``.git`` (allowed); a nested repository resolves to its own.
    rc, gitdir = ctx.git.run(["rev-parse", "--absolute-git-dir"], cwd=resolved)
    rc_proj, proj_gitdir = ctx.git.run(["rev-parse", "--absolute-git-dir"], cwd=toplevel)
    if rc == 0 and rc_proj == 0 and (
            os.path.realpath(gitdir.strip()) != os.path.realpath(proj_gitdir.strip())):
        raise _GuardError(f"git -C {target} selects a nested repository ({gitdir.strip()}); only "
                          f"this project's own work tree may be used")
    return resolved


def _check_git(argv, ctx, env=()):
    for name, _value in env:
        if name in _GIT_REPO_SELECTING_ENV:
            raise _GuardError(f"git with {name} set points it at another repository; only this "
                              f"project's origin may be pushed to")
        if is_repo_selecting_or_transport_env(name):
            raise _GuardError(f"git with {name} set overrides its configuration or transport, "
                              f"relocates the config git reads, or routes the connection through "
                              f"another host, which can rewrite the remote; denied")
    sub, args, opts = _git_call(argv)
    cwd = _git_working_dir(ctx, opts)
    if cwd is not ctx.command_cwd:
        ctx = ctx.at(cwd)
    if sub in GIT_BLOCKED_SUBCOMMANDS:
        raise _GuardError(f"git {sub} sends data or credentials somewhere else; denied")
    if sub == "remote" and args and args[0] in _GIT_REMOTE_MUTATORS:
        raise _GuardError(f"git remote {args[0]} changes where pushes go; a human edits remotes")
    if sub == "config":
        keys = [a for a in args if not a.startswith("-")]
        if any(_GIT_CONFIG_SENSITIVE.match(k) for k in keys) and not any(
                a in ("--get", "--get-all", "--get-regexp", "-l", "--list") for a in args):
            raise _GuardError("git config write to remote/url/http/credential settings; denied")
        return "git:config"
    if sub != "push":
        return f"git:{sub or 'none'}"
    for a in args:
        if a.split("=", 1)[0] in _GIT_PUSH_BLOCKED_FLAGS:
            raise _GuardError(f"git push {a} overrides the remote; denied")
    ctx.require_cwd("git push")
    positionals = [a for a in args if not a.startswith("-")]
    remote = positionals[0] if positionals else None
    if remote is None:
        rc, branch = ctx.git.run(["branch", "--show-current"], cwd=ctx.command_cwd)
        branch = branch.strip()
        if rc != 0 or not branch:
            raise _GuardError("git push with no remote on a detached HEAD; denied")
        rc, configured = ctx.git.run(["config", "--get", f"branch.{branch}.remote"],
                                     cwd=ctx.command_cwd)
        if rc != 0 or not configured.strip():
            raise _GuardError(f"git push with no remote and no configured remote for "
                              f"{branch!r}; name the remote explicitly (origin)")
        remote = configured.strip()
    if remote != "origin":
        raise _GuardError(f"git push to {remote!r}; only `origin` may be pushed to")
    rc, url = ctx.git.run(["remote", "get-url", "origin"], cwd=ctx.command_cwd)
    if rc != 0:
        raise _GuardError("origin has no URL in the directory this command runs in; denied")
    target = _owner_repo(url)
    project = ctx.project_origin()
    if target is None or project is None:
        raise _GuardError(f"origin URL {url.strip()!r} could not be compared with the project's origin")
    if target != project and not ctx.allowlist.pins_git_remote(target[0], target[1]):
        raise _GuardError(f"origin here is {target[0]}:{target[1]}, not the project's "
                          f"{project[0]}:{project[1]}, and that repository is not pinned in "
                          f"[git-remotes]; pushing another repository is denied")
    if not ctx.allowlist.is_git_remote(target[0], target[1]):
        raise _GuardError(f"origin {target[0]}/{target[1]} is not an allowlisted git remote")
    return f"git:push:{target[0]}/{target[1]}"


def _check_gh(argv, ctx):
    args = argv[1:]
    hostname = None
    i = 0
    while i < len(args) and args[i].startswith("-"):
        if args[i] in ("--hostname", "-h") and i + 1 < len(args):
            hostname = args[i + 1]
            i += 2
            continue
        if args[i].startswith("--hostname="):
            hostname = args[i].split("=", 1)[1]
        i += 1
    if hostname and not ctx.allowlist.is_git_remote(hostname):
        raise _GuardError(f"gh --hostname {hostname!r} is not an allowlisted git remote")
    rest = args[i:]
    if not rest:
        return "gh:none"
    sub = rest[0]
    if sub not in GH_ALLOWED_SUBCOMMANDS:
        raise _GuardError(f"gh {sub} is not a sanctioned operation (only pr/issue/run/workflow "
                          f"reads and writes with inline bodies are allowed)")
    if sub in GH_ALLOWED_SECOND:
        second = next((a for a in rest[1:] if not a.startswith("-")), "")
        if second not in GH_ALLOWED_SECOND[sub]:
            raise _GuardError(f"gh {sub} {second} is not a sanctioned operation")
    if sub == "pr":
        _check_gh_pr_action(rest)
    if sub == "workflow":
        _check_gh_workflow_run(rest)
    if sub == "run":
        _check_gh_run_rerun(rest)
    if sub in ("pr", "issue"):
        for a in rest[1:]:
            flag, _ = _match_flag(a, GH_BODY_FILE_FLAGS)
            if flag:
                raise _GuardError(f"gh {sub} with {a}: a body read from a file cannot be reviewed "
                                  f"in the transcript; pass --body with the text inline")
    if sub == "api":
        _check_gh_api_owner_acts(rest)
        for flag, _value in _gh_flag_values(rest, GH_API_BODY_FLAGS):
            raise _GuardError(f"gh api with {flag}: request bodies are denied")
        for value in _gh_api_methods(rest):
            if value.upper() not in ("GET", "HEAD"):
                raise _GuardError(f"gh api with method {value}: mutating requests are denied")
    return f"gh:{sub}"


def _gh_flag_values(rest, flags):
    """The ``(flag, value)`` pairs of ``flags`` in a ``gh`` argv tail.

    ``rest`` starts with the ``gh`` subcommand. When a value is given as the
    next token, it is read from that token, so every pair carries its value
    whichever of the spellings ``match_flag`` accepts was used."""
    pairs = []
    for k, a in enumerate(rest[1:], 1):
        flag, value = _match_flag(a, flags)
        if flag:
            if value is None:
                value = rest[k + 1] if k + 1 < len(rest) else ""
            pairs.append((flag, value))
    return pairs


def _gh_api_methods(rest):
    """The HTTP methods a ``gh api`` argv tail names with ``-X``/``--method``."""
    return [v[1:] if v.startswith("=") else v
            for _flag, v in _gh_flag_values(rest, GH_API_METHOD_FLAGS)]


def _gh_action(rest):
    """The action word of a ``gh <sub>`` argv tail: the first positional
    after the subcommand, skipping the value of a separate ``-R``/``--repo``."""
    k = 1
    while k < len(rest):
        tok = rest[k]
        if tok in GH_REPO_FLAGS:
            k += 2
            continue
        if not tok.startswith("-"):
            return tok
        k += 1
    return ""


def _require_literal_action(sub, action):
    """Refuse a ``gh`` action word that the shell computes at run time,
    because the guard cannot tell which operation it names."""
    if is_shell_expanded(action) or is_glob_or_brace(action):
        raise _GuardError(f"gh {sub} {action}: the action is computed at run time and the guard "
                          f"cannot tell which operation it names; write it out literally")


def _check_gh_pr_action(rest):
    """Refuse the ``gh pr`` actions that belong to the owner: merge and ready."""
    action = _gh_action(rest)
    _require_literal_action("pr", action)
    if action in GH_PR_OWNER_ACTS:
        raise _GuardError(GH_PR_OWNER_ACTS[action])


def _check_gh_run_rerun(rest):
    """Refuse ``gh run rerun``.

    A rerun replays the inputs of the dispatch that started the run, and the
    guard cannot see them, so rerunning a run that was dispatched with
    ``override_integrity_checks`` would repeat the owner's act. A new dispatch
    through ``gh workflow run`` states its inputs inline, where the guard
    checks them.

    The refusal covers every rerun, flaky-job retries included. The ar-manager
    ``github_rerun_failed_jobs`` tool is a separate route this shell guard does
    not see; screening its replayed inputs belongs to that tool and is tracked
    in the backlog."""
    action = _gh_action(rest)
    _require_literal_action("run", action)
    if action == "rerun":
        raise _GuardError("gh run rerun: a rerun replays the original dispatch's inputs, which the "
                          "guard cannot see and which may set override_integrity_checks; dispatch "
                          "a new run with gh workflow run and inline inputs instead")


def _check_gh_workflow_run(rest):
    """Refuse ``gh workflow run`` when it sets ``override_integrity_checks``,
    or when it passes inputs the guard cannot read."""
    action = _gh_action(rest)
    _require_literal_action("workflow", action)
    if action != "run":
        return
    for a in rest[1:]:
        flag, _ = _match_flag(a, GH_WORKFLOW_UNSEEN_INPUT_FLAGS)
        if flag:
            raise _GuardError(f"gh workflow run with {flag}: the inputs come from stdin or a file "
                              f"the guard cannot read, so they may set override_integrity_checks; "
                              f"pass each input inline with -f")
    for flag, value in _gh_flag_values(rest, GH_WORKFLOW_FIELD_FLAGS):
        if is_shell_expanded(value):
            raise _GuardError(f"gh workflow run with {flag} {value!r}: the input is computed at run "
                              f"time, so the guard cannot tell whether it sets "
                              f"override_integrity_checks; write it out literally")
        if _OVERRIDE_INPUT.search(value):
            raise _GuardError("gh workflow run with override_integrity_checks: waiving the "
                              "integrity checks is the owner's act")


def _check_gh_api_owner_acts(rest):
    """Refuse ``gh api`` requests that merge a pull request, mark one ready,
    or dispatch a workflow with ``override_integrity_checks``.

    The generic body and method checks refuse these as well. This check runs
    first so that the refusal names the owner's act being attempted."""
    endpoints = [a for a in rest[1:] if not a.startswith("-")]
    fields = _gh_flag_values(rest, GH_API_BODY_FLAGS)
    if any(_GH_API_DISPATCH.search(e) for e in endpoints):
        if any(flag == "--input" or _OVERRIDE_INPUT.search(value) for flag, value in fields):
            raise _GuardError("gh api dispatch with override_integrity_checks (or a body the guard "
                              "cannot read): waiving the integrity checks is the owner's act")
    if any(_GH_API_MERGE.search(e) for e in endpoints):
        methods = _gh_api_methods(rest)
        if fields or any(m.upper() not in ("GET", "HEAD") for m in methods):
            raise _GuardError("gh api request to a merge endpoint: merge is the owner's act")
    if any(_GH_GRAPHQL_OWNER_ACTS.search(value) for _flag, value in fields):
        raise _GuardError("gh api with a pull request merge or ready-for-review mutation: "
                          "merge is the owner's act")


# Backward-compatible alias: earlier callers raised ``_GuardError``
# because each module had its own stub. They now share ``GuardError``
# from ``exfil_bash_lex``; this alias keeps any code that named the
# local stub still working.
_GuardError = GuardError


def _match_flag(tok, flags):
    """Wrap the shared ``match_flag`` so callers in this module can keep
    the leading underscore that signals "module-private"."""
    return match_flag(tok, flags)


def _owner_repo(url):
    """Wrap the shared ``owner_repo`` so callers in this module can keep
    the leading underscore that signals "module-private"."""
    return owner_repo(url)
