"""Network-capable command checks for the exfiltration guard.

Three things live here:

1. The patterns that mark an inline program or a script file as
   network-capable (``NETWORK_CODE_PATTERNS``, ``SHELL_SCRIPT_PATTERNS``)
   and the helpers that scan for them (``_scan_code``, ``_scan_shell_script``).
2. The URL and curl/wget handling, where the destination has to be an
   allowlisted lab host unless the request is a read.
3. The other tools that reach the network — ssh family, raw sockets, probe
   tools — which are only allowed against allowlisted lab hosts.

Network access is only ever permitted to a host the allowlist recognises.
A request that names a host and cannot be verified is a block; the
guard fails closed.
"""
import fnmatch
import glob
import os
import pwd
import re
import subprocess
import sys
import tempfile
import unicodedata

if __name__ != "__main__" and not __package__:
    HERE = os.path.dirname(os.path.abspath(__file__))
    if HERE not in sys.path:
        sys.path.insert(0, HERE)

from urllib.parse import urlparse

from exfil_bash_lex import (GuardError, SSH_REFUSED_ENV, SYSTEM_PREFIXES,
                            is_glob_or_brace, is_shell_expanded, normalize_host,
                            short_option_cluster, shutil_which)


# Patterns that mark an inline program (or a script file) as network-capable.
#
# What is matched is the means, not a mention. A bare `https://…` used to
# be on this list, which reads a URL anywhere in the program — including
# one inside a string the program merely writes to a file — as an attempt
# to reach it. That cost more than it bought: quoting a URL in prose is
# ordinary, and every way of actually fetching one still appears here as
# a module, an API, or a shell-out (`urllib`, `requests`, `fetch(`,
# `open("https:`, `subprocess`, `os.system`, …).
#
# The trade is deliberate and it is not free: a program using a network
# API nobody listed, against a URL literal, now passes where the bare URL
# would have caught it. That is the accepted cost of a guard people can
# work with — one that blocks prose teaches its way around itself, which
# buys nothing at all. For the same reason, most entries below match a
# *use* of the module or API it names — an import, a module-qualified
# call, a constructor — never the bare word on its own: a string literal
# that happens to contain "socket" or "subprocess" is prose, not code.
# A handful of entries with no natural qualified form still match a bare
# identifier, on the same accepted-cost basis as everywhere else in this
# list -- see docs/internals/exfiltration-guard.md for which ones.
NETWORK_CODE_PATTERNS = [re.compile(p) for p in (
    r"\bimport\s+requests\b|\bfrom\s+requests(?:\.\w+)*\s+import\b|\brequests\.\w+\s*\(",
    r"\bimport\s+urllib\b|\bfrom\s+urllib\s+import\b|\burllib\.\w+",
    r"\bhttp\.client\b",
    r"\bimport\s+httplib\b|\bfrom\s+httplib\s+import\b|\bhttplib\.\w+",
    r"\bimport\s+httpx\b|\bfrom\s+httpx\s+import\b|\bhttpx\.\w+",
    r"\bimport\s+aiohttp\b|\bfrom\s+aiohttp\s+import\b|\baiohttp\.\w+",
    r"\bimport\s+socket\b|\bfrom\s+socket\s+import\b|\bsocket\.\w+|\bsocket\(",
    r"\bimport\s+smtplib\b|\bfrom\s+smtplib\s+import\b|\bsmtplib\.\w+",
    r"\bimport\s+ftplib\b|\bfrom\s+ftplib\s+import\b|\bftplib\.\w+",
    r"\bimport\s+telnetlib\b|\bfrom\s+telnetlib\s+import\b|\btelnetlib\.\w+",
    r"\bimport\s+paramiko\b|\bfrom\s+paramiko\s+import\b|\bparamiko\.\w+",
    r"\bimport\s+boto3\b|\bfrom\s+boto3\s+import\b|\bboto3\.\w+",
    r"\bimport\s+botocore\b|\bfrom\s+botocore\s+import\b|\bbotocore\.\w+",
    r"\bimport\s+pycurl\b|\bfrom\s+pycurl\s+import\b|\bpycurl\.\w+",
    r"\bimport\s+websockets?\b|\bfrom\s+websockets?\s+import\b|\bwebsockets?\.\w+|"
    r"\bnew\s+WebSocket(?:\(|\s+\(\s*['\"`])|require\(\s*['\"]ws['\"]\s*\)|"
    r"\bimport\b[^\n]*\bfrom\s+['\"]ws['\"]",
    r"\bfetch\s*\(", r"\bXMLHttpRequest\b",
    r"\bhttps?\.request\b", r"\bnet\.connect\b", r"\bnet\.createConnection\b",
    r"require\(\s*['\"]dgram['\"]\s*\)|\bimport\b[^\n]*\bfrom\s+['\"]dgram['\"]|\bdgram\.\w+",
    r"\bgot\s*\(",
    r"require\(\s*['\"]axios['\"]\s*\)|\bimport\b[^\n]*\bfrom\s+['\"]axios['\"]|\baxios\.\w+|\baxios\(",
    r"\bnode-fetch\b", r"\bNet::", r"\bLWP::", r"\bIO::Socket\b",
    r"\bHTTP::Tiny\b", r"\bcurl_", r"\bfsockopen\b", r"\bstream_socket_client\b",
    r"\bInvoke-WebRequest\b", r"\bInvoke-RestMethod\b", r"\bNet\.WebClient\b",
    r"\bSystem\.Net\b", r"\bHttpClient\b", r"\bURLConnection\b", r"\bjava\.net\b",
    r"\bnew\s+URL\s*\(", r"\bSocket\s*\(", r"\bdo shell script\b",
    r"\bsystem\s*\(",
    r"\bimport\s+subprocess\b|\bfrom\s+subprocess\s+import\b|\bsubprocess\.\w+",
    r"\bos\.system\b",
    r"\bchild_process\b", r"\bexec\s*\(", r"\b[Pp]open\(", r"/inet/",
    r"\|\s*getline\b", r"\bopen\s*\(\s*['\"]https?:",
)]


# Shell script FILES are scanned by pattern rather than parsed as command
# lines: array literals, case arms and multi-line strings defeat a
# tokenizer that was built for one command. Comment lines are dropped
# first; anything else that names a network tool, a push, or a raw socket
# counts. Prose in an echo still trips it — that is the accepted cost.
SHELL_SCRIPT_PATTERNS = [re.compile(p) for p in (
    r"(?<![\w./-])(?:curl|wget|scp|sftp|rsync|ssh|nc|ncat|netcat|socat|telnet|ftp|lftp|tftp)"
    r"(?![\w.-])",
    r"/dev/(?:tcp|udp)/",
    r"\bgit\s+push\b",
    r"\bgh\s+(?:gist|release|api|secret|variable|repo\s+create)\b",
    r"(?<![\w./-])(?:aws|gsutil|gcloud|az|rclone|s3cmd|mail|mailx|sendmail|osascript|ngrok|"
    r"cloudflared|docker\s+push|npm\s+publish|twine)(?![\w.-])",
    r"\bopenssl\s+s_client\b",
)]


# Programs that take a destination host and are allowed only to lab hosts.
UPLOAD_TOOLS = frozenset({"curl", "wget"})
SSH_FAMILY = frozenset({"ssh", "scp", "sftp", "rsync"})
RAW_SOCKET_TOOLS = frozenset({"nc", "ncat", "netcat", "socat", "telnet", "ftp",
                              "lftp", "tftp", "openssl"})
PROBE_TOOLS = frozenset({"ping", "ping6", "dig", "nslookup", "host", "traceroute",
                         "mtr", "nmap", "whois"})


_HOSTISH = re.compile(r"^(?:[A-Za-z0-9_.-]+@)?\[?[A-Za-z0-9.:_-]+\]?(?::\d+)?$")
_REMOTE_SPEC = re.compile(r"^(?:[A-Za-z0-9_.-]+@)?(\[[0-9A-Fa-f:.]+\]|[A-Za-z0-9][A-Za-z0-9.-]*)::?(?!//)")

# A GET is allowed to any host, but a URL long enough to carry a payload in
# its query string is not.
MAX_URL_LENGTH = 512


def _scan_code(code, label):
    for pattern in NETWORK_CODE_PATTERNS:
        if pattern.search(code):
            raise _GuardError(f"{label} contains network-capable code ({pattern.pattern}); "
                              f"inline programs that can open a connection are denied")


def _scan_shell_script(text, label):
    """Block when a shell script file names a network tool outside comments."""
    code = "\n".join(line for line in text.split("\n") if not line.lstrip().startswith("#"))
    for pattern in SHELL_SCRIPT_PATTERNS:
        match = pattern.search(code)
        if match:
            raise _GuardError(f"{label} invokes {match.group(0).strip()!r}; a script that can reach "
                              f"the network does not run through the guard")


def _extract_hosts_from_url(token):
    if "://" not in token:
        return None
    parsed = urlparse(token)
    if parsed.scheme in ("file", ""):
        return ""
    return parsed.hostname or ""


_CURL_VALUE_CLUSTER = "oHAbceuUxmwKTdFXryYzCEQtPD"
_WGET_VALUE_CLUSTER = "OoaPUTtwQBeiFl"


def _url_positionals(argv, value_flags, cluster_chars):
    """Tokens that name a destination for curl/wget-style programs."""
    urls = []
    i = 1
    while i < len(argv):
        tok = argv[i]
        if tok == "--url" and i + 1 < len(argv):
            urls.append(argv[i + 1])
            i += 2
            continue
        if tok.startswith("--url="):
            urls.append(tok.split("=", 1)[1])
        elif tok.startswith("-") and tok != "-":
            if tok in value_flags or (len(tok) == 2 and tok in value_flags):
                i += 1
            elif not tok.startswith("--") and len(tok) > 2 and tok[-1] in cluster_chars:
                i += 1
        else:
            urls.append(tok)
        i += 1
    return urls


_CURL_VALUE_FLAGS = frozenset({
    "-o", "-H", "-A", "-b", "-c", "-e", "-u", "-U", "-x", "-m", "-w", "-K", "-T",
    "-d", "-F", "-X", "-r", "-y", "-Y", "-z", "-C", "-E", "-Q", "-t", "--output",
    "--header", "--user-agent", "--cookie", "--cookie-jar", "--referer", "--user",
    "--proxy-user", "--proxy", "--max-time", "--write-out", "--config",
    "--upload-file", "--data", "--data-ascii", "--data-binary", "--data-raw",
    "--data-urlencode", "--form", "--form-string", "--request", "--connect-timeout",
    "--retry", "--cacert", "--cert", "--key", "--resolve", "--interface",
    "--dns-servers", "--unix-socket", "--abstract-unix-socket", "--range",
    "--json", "--max-filesize", "--limit-rate", "--speed-limit", "--speed-time",
    "--stderr", "--trace", "--trace-ascii", "--dump-header", "--output-dir",
    "--create-file-mode", "--aws-sigv4", "--oauth2-bearer", "--proto",
    "--proto-redir", "--tls-max", "--tlsuser", "--tlspassword", "--variable",
    "--expect100-timeout", "--happy-eyeballs-timeout-ms", "--keepalive-time",
    "--local-port", "--max-redirs", "--noproxy", "--pinnedpubkey", "--retry-delay",
    "--retry-max-time", "--socks5", "--socks4", "--socks4a", "--socks5-hostname",
    "--time-cond", "--tcp-fastopen", "--url-query", "--service-name", "--sasl-authzid",
})
_CURL_UPLOAD_LONG = frozenset({
    "--data", "--data-ascii", "--data-binary", "--data-raw", "--data-urlencode",
    "--form", "--form-string", "--upload-file", "--json", "--url-query",
})
_CURL_REDIRECTING = frozenset({"--proxy", "-x", "--resolve", "--dns-servers", "--unix-socket",
                               "--abstract-unix-socket", "--socks5", "--socks4", "--socks4a",
                               "--socks5-hostname", "--connect-to", "--interface", "-K", "--config",
                               "--aws-sigv4"})


def _curl_uploads(argv):
    """Whether this curl invocation sends a body, and whether it redirects its destination."""
    uploads, redirects = False, False
    i = 1
    while i < len(argv):
        tok = argv[i]
        base = tok.split("=", 1)[0]
        if base in _CURL_UPLOAD_LONG:
            uploads = True
        if base in _CURL_REDIRECTING:
            redirects = True
        if base in ("-X", "--request"):
            value = tok.split("=", 1)[1] if "=" in tok else (argv[i + 1] if i + 1 < len(argv) else "")
            if value.upper() not in ("GET", "HEAD"):
                uploads = True
        if tok.startswith("-") and not tok.startswith("--") and len(tok) > 1:
            for ch in tok[1:]:
                if ch in "dFTKX":
                    if ch == "X":
                        idx = tok.index("X") + 1
                        value = tok[idx:] or (argv[i + 1] if i + 1 < len(argv) else "")
                        if value.upper() not in ("GET", "HEAD"):
                            uploads = True
                    elif ch == "K":
                        redirects = True
                    else:
                        uploads = True
                    break
        i += 1
    return uploads, redirects


_WGET_UPLOAD = ("--post-data", "--post-file", "--body-data", "--body-file")
_WGET_VALUE_FLAGS = frozenset({
    "-O", "-o", "-a", "-P", "-U", "-T", "-t", "-w", "-Q", "-B", "-e", "-i", "-F",
    "--output-document", "--output-file", "--append-output", "--directory-prefix",
    "--user-agent", "--timeout", "--tries", "--wait", "--quota", "--base", "--execute",
    "--input-file", "--header", "--user", "--password", "--http-user", "--http-password",
    "--referer", "--method", "--limit-rate", "--bind-address", "--ca-certificate",
    "--certificate", "--private-key", "--load-cookies", "--save-cookies", "--level", "-l",
})


def _wget_uploads(argv):
    uploads, redirects = False, False
    for i, tok in enumerate(argv[1:], 1):
        base = tok.split("=", 1)[0]
        if base in _WGET_UPLOAD:
            uploads = True
        if base in ("-e", "--execute", "--bind-address"):
            redirects = True
        if base == "--method":
            value = tok.split("=", 1)[1] if "=" in tok else (argv[i + 1] if i + 1 < len(argv) else "")
            if value.upper() not in ("GET", "HEAD"):
                uploads = True
    return uploads, redirects


def _normalize_host(host):
    """Wrap the shared ``normalize_host`` so callers in this module can
    keep the leading underscore that signals "module-private"."""
    return normalize_host(host)


def _check_upload_tool(prog, argv, piped, ctx):
    uploads, redirects = (_curl_uploads if prog == "curl" else _wget_uploads)(argv)
    if piped and prog == "curl":
        uploads = True
    if redirects:
        raise _GuardError(f"{prog} is given a proxy/resolve/config option that changes where "
                          f"the request actually goes; the destination cannot be verified")
    if prog == "curl":
        urls = _url_positionals(argv, _CURL_VALUE_FLAGS, _CURL_VALUE_CLUSTER)
    else:
        urls = _url_positionals(argv, _WGET_VALUE_FLAGS, _WGET_VALUE_CLUSTER)
    if not urls:
        raise _GuardError(f"{prog} destination could not be determined from the command")
    for url in urls:
        if url.startswith("$") or url.startswith("@"):
            raise _GuardError(f"{prog} destination {url!r} is not a literal; cannot be verified")
        host = _extract_hosts_from_url(url)
        if host is None:
            host = _normalize_host(url.split("/", 1)[0])
        if host == "":
            continue
        if ctx.allowlist.is_lab_host(host):
            continue
        if uploads:
            raise _GuardError(f"{prog} would send data to {host!r}, which is not an allowlisted "
                              f"lab host (upload flag, mutating method, or piped stdin present)")
        if len(url) > MAX_URL_LENGTH:
            raise _GuardError(f"{prog} URL to {host!r} is {len(url)} characters long; a URL that "
                              f"long is a data channel, not a fetch")
    return f"{prog}:" + ",".join(urls)


# Option tables, one per program, because ``-F``/``-o`` mean the same thing to
# ssh/scp/sftp but the other value flags differ (ssh's ``-l`` is a login name,
# scp's is a bandwidth limit). Each lists the short options whose value is the
# next token (or is attached), so ``_ssh_parse`` does not read a value as a
# positional or vice versa. ssh gains ``-w`` (tunnel device), which the old
# shared table omitted.
_SSH_VALUE_FLAGS = frozenset({"-p", "-l", "-i", "-o", "-F", "-J", "-L", "-R", "-D", "-W",
                              "-w", "-b", "-c", "-e", "-m", "-O", "-Q", "-S", "-E", "-B",
                              "-I", "-P"})
_SCP_VALUE_FLAGS = frozenset({"-c", "-D", "-F", "-i", "-J", "-l", "-o", "-P", "-S"})
_SFTP_VALUE_FLAGS = frozenset({"-B", "-b", "-D", "-F", "-i", "-J", "-l", "-o", "-P",
                               "-R", "-S", "-s"})
_VALUE_FLAGS_FOR = {"ssh": _SSH_VALUE_FLAGS, "scp": _SCP_VALUE_FLAGS,
                    "sftp": _SFTP_VALUE_FLAGS, "rsync": _SSH_VALUE_FLAGS}

# The forwarding/control short flags refused outright on an ``ssh`` command
# (owner decision 7): local/remote/dynamic forwarding and tunnelling route
# traffic to an endpoint the allowlist never sees, and the control socket can
# attach to a master whose connection leads anywhere.
_SSH_FORWARD_FLAGS = frozenset({"-W", "-L", "-R", "-D", "-w", "-O", "-S", "-M"})

# Resolution bounds.
_MAX_PROXYJUMP_DEPTH = 10
_MAX_SSH_RESOLUTIONS = 16
_MAX_INCLUDE_FILES = 64
_MAX_INCLUDE_BYTES = 1 << 20
_MAX_INCLUDE_GLOB_MATCHES = 64
_MAX_INCLUDE_DEPTH = 16
_SSH_RESOLVE_TIMEOUT = 5
_MAX_BINARY_SCAN_BYTES = 32 << 20

# The system-wide client config path OpenSSH compiles in, per install prefix.
# OpenSSH's ``_PATH_HOST_CONFIG_FILE`` is ``$(sysconfdir)/ssh_config``; these are
# the packagers' defaults. The table is load-bearing (owner decision 10): the
# resolver reads a system config, and resolves scp/sftp, only when the path a
# binary embeds equals this table's entry for the binary's prefix — a binary
# with no entry, or a mismatch, blocks rather than resolving against a guessed
# file. Confirm each entry against the lab nodes' binaries before trusting it.
_KNOWN_SSH_SYSCONF = {
    "/usr/": "/etc/ssh/ssh_config",
    "/opt/homebrew/": "/opt/homebrew/etc/ssh/ssh_config",
    "/opt/local/": "/opt/local/etc/ssh/ssh_config",
}

# These environment variables choose or redirect rsync's transport, so any of
# them can route a copy off the host even when the destination itself is
# allowlisted. ``RSYNC_RSH`` names the remote shell rsync runs, exactly like the
# ``-e`` flag the guard already refuses (``ssh -oProxyCommand=…``, or any command
# at all). ``RSYNC_CONNECT_PROG`` names the program rsync runs to open a
# daemon connection, and ``RSYNC_PROXY`` points the daemon connection through an
# HTTP proxy host — either one sends the data through an attacker-chosen hop.
# They are refused inline, exported, and through a wrapper.
_RSYNC_TRANSPORT_ENV = frozenset({"RSYNC_RSH", "RSYNC_CONNECT_PROG", "RSYNC_PROXY"})


def is_rsync_transport_env(name):
    """Whether ``name`` chooses or redirects rsync's transport (the remote
    shell, the daemon-connection program, or an HTTP proxy)."""
    return name in _RSYNC_TRANSPORT_ENV


def _ssh_positionals(argv, value_flags):
    """Positional arguments and the option values that matter for routing."""
    positionals, options = [], []
    i = 1
    while i < len(argv):
        tok = argv[i]
        if tok in value_flags and i + 1 < len(argv):
            options.append((tok, argv[i + 1]))
            i += 2
            continue
        if tok.startswith("-") and len(tok) > 2 and tok[:2] in value_flags:
            options.append((tok[:2], tok[2:]))
        elif not tok.startswith("-"):
            positionals.append(tok)
        i += 1
    return positionals, options


def _expand_option_clusters(prog, argv, value_flags, options_after_first_operand):
    """``(argv with each option cluster split, the option letters seen)``.

    ssh/scp/sftp read their options with ``getopt``, so ``-vM`` is ``-v -M`` and
    ``-vL spec`` is ``-v -L spec``: a cluster's letters are separate options and
    the first letter in ``value_flags`` takes the rest of the token, or the next
    argument, as its value. Every parser after this one reads only whole
    ``-X`` tokens, so without the split a clustered forwarding or control flag
    went unseen and its value was read as the destination. Only the option
    region is split: options before the first operand and, for ssh (which
    parses options again after the host), before the second; the rest is the
    remote command or the operands and is kept as written. A long option is
    refused — none of these programs has one, so it can only be misread.
    """
    letters = frozenset(flag[1] for flag in value_flags)
    out, seen = [argv[0]], []
    i, operands = 1, 0
    while i < len(argv):
        tok = argv[i]
        if tok == "--":
            out += argv[i:]
            break
        if not tok.startswith("-") or tok == "-":
            operands += 1
            if operands == 1 and options_after_first_operand:
                out.append(tok)
                i += 1
                continue
            out += argv[i:]
            break
        if tok.startswith("--"):
            raise _GuardError(f"{prog} has no long options, so {tok!r} cannot be parsed; denied")
        flags, value, takes_next = short_option_cluster(tok, letters)
        for letter in flags:
            seen.append("-" + letter)
            out.append("-" + letter)
        if value is not None:
            out.append(value)
        elif takes_next and i + 1 < len(argv):
            i += 1
            out.append(argv[i])
        i += 1
    return out, seen


def _require_lab(host, prog, ctx):
    if not host or host.startswith("$"):
        raise _GuardError(f"{prog} destination could not be determined ({host!r})")
    if not ctx.allowlist.is_lab_host(host):
        raise _GuardError(f"{prog} destination {_normalize_host(host)!r} is not an allowlisted "
                          f"lab host (see .claude/hooks/exfil-allowlist.txt)")


# --- Testing seams -------------------------------------------------------
# The resolver reads its config roots and locates ``ssh`` through these
# module-level names so a test can point them at a fixture tree and a fake
# binary without touching the real environment (see the design plan's
# "Testing seam").

def _passwd_home():
    """The invoking user's home from the passwd database — where OpenSSH reads
    ``~/.ssh/config`` and expands ``~``, regardless of ``$HOME`` — or ``None``
    when the uid has no passwd entry (resolution then blocks, fail closed)."""
    try:
        return pwd.getpwuid(os.getuid()).pw_dir
    except KeyError:
        return None


def _read_binary_head(path):
    """The first bytes of a binary (capped), or ``None`` if it cannot be read."""
    try:
        with open(path, "rb") as handle:
            return handle.read(_MAX_BINARY_SCAN_BYTES)
    except OSError:
        return None


def _embedded_paths(binary_path, suffix):
    """Absolute paths ending in ``suffix`` found as whole tokens in ``binary_path``.

    A compiled-in path is a run of printable, non-space bytes starting at ``/``
    and ending exactly at ``suffix`` (not followed by another path byte), so
    ``/etc/ssh/ssh_config`` is found while the ``/ssh`` inside it is not matched
    for the ``/ssh`` suffix. Works on a real binary's NUL-terminated strings and
    on a fixture script that merely contains the literal path.
    """
    data = _read_binary_head(binary_path)
    if data is None:
        return []
    pattern = re.compile(rb"(?<![\x21-\x7e])(/[\x21-\x7e]*?" + re.escape(suffix.encode()) + rb")(?![\x21-\x7e])")
    out = []
    seen = set()
    for match in pattern.finditer(data):
        value = match.group(1).decode("utf-8", "replace")
        if value not in seen:
            seen.add(value)
            out.append(value)
    return out


def _system_ssh_config_path(binary_realpath):
    """The validated system-wide config path for the binary the resolver runs.

    Owner decision 10: the ``_KNOWN_SSH_SYSCONF`` table is load-bearing. The
    binary's install prefix must have a table entry, the binary must embed that
    exact path, and the embedded path must be unique — otherwise the resolver
    cannot prove which file ``ssh -G`` reads and the caller blocks. Returns the
    validated path (which may not exist on disk — that is an absent system
    config), or ``None`` to signal a block.
    """
    prefix = next((p for p in _KNOWN_SSH_SYSCONF if binary_realpath.startswith(p)), None)
    if prefix is None:
        return None
    expected = _KNOWN_SSH_SYSCONF[prefix]
    candidates = _embedded_paths(binary_realpath, "/ssh_config")
    if candidates != [expected]:
        return None
    return expected


def _trusted_binary_realpath(name):
    """The realpath of ``name`` on ``PATH`` when it is a trusted system binary.

    Returns the realpath (under ``SYSTEM_PREFIXES``), ``None`` when ``name`` is
    not found on ``PATH`` at all (the command cannot run; the caller reproduces
    the base branch's literal match), or the sentinel ``_UNTRUSTED`` when it is
    found but outside the system prefixes (owner decision 2: block).
    """
    path = shutil_which(name)
    if path is None:
        return None
    real = os.path.realpath(path)
    return real if real.startswith(SYSTEM_PREFIXES) else _UNTRUSTED


_UNTRUSTED = object()


def _scp_helper_ssh(binary_realpath):
    """The ssh helper a trusted scp/sftp binary execs, validated as the sibling
    ``ssh`` (OpenSSH's ``$(bindir)/ssh``), or ``None`` to signal a block.

    The helper path is read statically (byte search, nothing executed) and must
    be the only embedded ``/ssh`` candidate, name an existing file under
    ``SYSTEM_PREFIXES``, and equal the realpath of the ``ssh`` installed beside
    the scp/sftp binary (owner decision 10 / review decision 45).
    """
    sibling = os.path.join(os.path.dirname(binary_realpath), "ssh")
    candidates = _embedded_paths(binary_realpath, "/ssh")
    if len(candidates) != 1:
        return None
    helper = candidates[0]
    if not os.path.exists(helper):
        return None
    helper_real = os.path.realpath(helper)
    if not helper_real.startswith(SYSTEM_PREFIXES):
        return None
    if not os.path.exists(sibling) or os.path.realpath(sibling) != helper_real:
        return None
    return helper_real


# --- Config-chain scanning ----------------------------------------------

_INCLUDE_UNCERTAIN = re.compile(r"[%$]")


def _config_directive_dangerous(key, rest):
    """Whether a config ``key`` with the remaining tokens ``rest`` is one the
    scan must block on: it executes a command during resolution (``Match exec``)
    or on the real connection (``ProxyCommand``/``LocalCommand``/
    ``KnownHostsCommand``/``PermitLocalCommand yes``), performs canonicalization
    DNS, loads an attacker-named provider library, or opens a forwarding/control
    channel the allowlist never sees (owner decisions 7, 11)."""
    key_l = key.lower()
    value = " ".join(rest).strip()
    value_l = value.lower()
    if key_l == "match":
        return any(tok.lower().lstrip("!").split("=", 1)[0] == "exec" for tok in rest)
    if key_l == "proxycommand":
        return value_l not in ("", "none")
    if key_l in ("localcommand", "knownhostscommand"):
        return bool(value)
    if key_l == "permitlocalcommand":
        return value_l in ("yes", "true")
    if key_l == "canonicalizehostname":
        return value_l not in ("", "no", "false")
    if key_l in ("canonicaldomains", "canonicalizepermittedcnames"):
        return bool(value)
    if key_l in ("pkcs11provider", "securitykeyprovider"):
        return value_l not in ("", "none")
    if key_l in ("localforward", "remoteforward", "dynamicforward", "tunnel",
                 "tunneldevice", "controlmaster", "controlpath"):
        return value_l not in ("", "no", "none")
    return False


def _config_keyword(line):
    """``(keyword, remainder)`` of a stripped config line, read as OpenSSH's
    ``strdelim`` reads it: a double-quoted keyword loses its quotes, an
    unquoted one ends at whitespace or ``=``, and one ``=`` between the keyword
    and its arguments is dropped. ``"ProxyCommand" x`` is a ProxyCommand. A
    quote inside an unquoted keyword (``Proxy"Command"``) is also stripped by
    ``strdelim``, which this reading does not reproduce, so it blocks. One
    leading ``=`` is skipped too, as ``strdelim`` returns an empty first token
    for it and OpenSSH reads the next one, so ``= Match exec x`` is a Match."""
    if line.startswith("="):
        line = line[1:].lstrip()
    if line.startswith('"'):
        end = line.find('"', 1)
        if end < 0:
            raise _ScanBlock("an SSH config line has a quote that is never closed; the config "
                             "cannot be vouched for")
        keyword, rest = line[1:end], line[end + 1:]
        if not keyword:
            raise _ScanBlock("an SSH config line starts with an empty quoted keyword, after "
                             "which OpenSSH reads the next word; the config cannot be vouched for")
        if rest.lstrip().startswith("="):
            raise _ScanBlock("an SSH config quoted keyword is followed by '=', which OpenSSH "
                             "keeps as part of an argument; the config cannot be vouched for")
    else:
        match = re.match(r"[^\s=]*", line)
        keyword, rest = match.group(0), line[match.end():]
        if '"' in keyword:
            raise _ScanBlock("an SSH config keyword contains a quote, which OpenSSH strips; the "
                             "config cannot be vouched for")
    rest = rest.lstrip()
    if rest.startswith("="):
        rest = rest[1:].lstrip()
    return keyword, rest


def _config_args(text):
    """A config line's arguments, split as OpenSSH's ``argv_split`` splits them.

    Whitespace separates arguments; single or double quotes group one (and are
    removed); a backslash escapes a quote, a backslash, or (unquoted) a space;
    an unquoted ``#`` at the start of an argument ends the line. A quote that
    never closes is the parse error OpenSSH reports, and blocks the scan. A
    plain ``split()`` read ``Include "/a b/c"`` as the two paths ``"/a`` and
    ``b/c"`` and scanned neither of the files the real ssh reads.
    """
    args, i, n = [], 0, len(text)
    while i < n:
        if text[i] in " \t":
            i += 1
            continue
        if text[i] == "#":
            break
        arg, quote = [], None
        while i < n:
            ch = text[i]
            nxt = text[i + 1] if i + 1 < n else ""
            if ch == "\\" and (nxt in ("'", '"', "\\") or (quote is None and nxt == " ")):
                arg.append(nxt)
                i += 2
                continue
            if quote is None and ch in " \t":
                break
            if quote is None and ch in "'\"":
                quote = ch
            elif quote is not None and ch == quote:
                quote = None
            else:
                arg.append(ch)
            i += 1
        if quote is not None:
            raise _ScanBlock("an SSH config line has a quote that is never closed; the config "
                             "cannot be vouched for")
        args.append("".join(arg))
    return args


class _ScanBlock(Exception):
    """Raised inside the config scan to abort with a block reason."""

    def __init__(self, reason):
        super().__init__(reason)
        self.reason = reason


class _ConfigScan:
    """Scans the reachable SSH config chain without executing anything.

    Produces the block/clean/absent verdict, the inlined snapshot text (so the
    resolver's ``ssh -G`` reads the exact bytes the scan cleared — owner
    decision 6), the set of every path the chain reaches, and every Include glob
    pattern it expanded (so an earlier same-line write into the chain, or one
    creating a file a glob will match, poisons the scan)."""

    def __init__(self, passwd_home):
        self.passwd_home = passwd_home
        self.chain_paths = set()
        self.include_globs = set()
        self.files_read = 0
        self.bytes_read = 0
        self.any_present = False

    def _expand(self, path, base_dir):
        if _INCLUDE_UNCERTAIN.search(path):
            raise _ScanBlock("an SSH config Include path uses a %-token or ${ENV} the scanner "
                             "cannot reproduce; the config it names cannot be vouched for")
        if path.startswith("~"):
            if self.passwd_home is None:
                raise _ScanBlock("the invoking user has no passwd entry, so the SSH config path "
                                 "cannot be located; resolution is refused")
            path = os.path.join(self.passwd_home, path[2:]) if path.startswith("~/") else None
            if path is None:
                raise _ScanBlock("an SSH config Include uses ~user expansion the scanner cannot "
                                 "reproduce; the config it names cannot be vouched for")
        elif not os.path.isabs(path):
            path = os.path.join(base_dir, path)
        return os.path.normpath(path)

    def _glob(self, pattern):
        if pattern.startswith("/") and set(pattern[:3]) <= set("/*?"):
            raise _ScanBlock("an SSH config Include glob is rooted at the filesystem root; its "
                             "traversal cannot be bounded, so the config cannot be vouched for")
        matches = []
        for path in glob.iglob(pattern):
            matches.append(path)
            if len(matches) > _MAX_INCLUDE_GLOB_MATCHES:
                raise _ScanBlock("an SSH config Include glob matches more files than the scan "
                                 "will read; the config cannot be vouched for")
        return sorted(matches)

    def scan_file(self, path, base_dir, depth, out):
        """Scan one config file into ``out`` (inlined snapshot lines)."""
        self.chain_paths.add(path)
        if depth > _MAX_INCLUDE_DEPTH:
            raise _ScanBlock("the SSH config Include chain is deeper than the scanner follows; "
                             "the config cannot be vouched for")
        if not os.path.exists(path):
            return
        self.any_present = True
        self.files_read += 1
        if self.files_read > _MAX_INCLUDE_FILES:
            raise _ScanBlock("the SSH config chain includes more files than the scan will read; "
                             "the config cannot be vouched for")
        try:
            with open(path, "rb") as handle:
                raw = handle.read(_MAX_INCLUDE_BYTES + 1)
        except OSError:
            raise _ScanBlock(f"an SSH config file in the chain ({path}) cannot be read; the "
                             f"config cannot be vouched for")
        if len(raw) > _MAX_INCLUDE_BYTES:
            raise _ScanBlock("an SSH config file in the chain is larger than the scan will read; "
                             "the config cannot be vouched for")
        self.bytes_read += len(raw)
        if self.bytes_read > _MAX_INCLUDE_BYTES:
            raise _ScanBlock("the SSH config chain is larger than the scan will read; the config "
                             "cannot be vouched for")
        try:
            text = raw.decode("utf-8")
        except UnicodeDecodeError:
            raise _ScanBlock("an SSH config file in the chain is not valid text; the config "
                             "cannot be vouched for")
        for line in text.splitlines():
            stripped = line.strip()
            if not stripped or stripped.startswith("#"):
                out.append(line)
                continue
            key, raw_rest = _config_keyword(stripped)
            if not key or key.startswith("#"):
                out.append(line)
                continue
            rest = _config_args(raw_rest)
            if _config_directive_dangerous(key, rest):
                raise _ScanBlock(f"an SSH config directive ({key}) would execute a command, load "
                                 f"a library, canonicalize a hostname or open a forwarding channel "
                                 f"during or after resolution; denied")
            if key.lower() == "include":
                if any(ch in raw_rest for ch in "'\\#"):
                    raise _ScanBlock("an SSH config Include uses a single quote, a backslash escape "
                                     "or a trailing comment, which OpenSSH versions read differently; "
                                     "the config it names cannot be vouched for")
                for spec in rest:
                    self._include(spec, base_dir, depth, out)
                continue
            out.append(line)

    def _include(self, spec, base_dir, depth, out):
        """Scan the files a relative-or-absolute Include ``spec`` names. A
        relative spec resolves against the chain's ``base_dir`` — ``~/.ssh``
        for the user (or ``-F``) config and the system config directory for
        the system config — at every depth, as OpenSSH resolves it; never
        against the directory of the file that holds the Include."""
        resolved = self._expand(spec, base_dir)
        if glob.has_magic(resolved):
            self.include_globs.add(resolved)
            matched = self._glob(resolved)
        else:
            matched = [resolved]
        for path in matched:
            self.chain_paths.add(path)
            self.scan_file(path, base_dir, depth + 1, out)


def _scan_chain(roots, passwd_home):
    """Scan the config roots (each ``(path, base_dir)``). Returns
    ``(status, snapshot_text, chain_paths, include_globs)`` with status
    ``"block"``, ``"clean"`` or ``"absent"``. A block carries its reason as the
    snapshot."""
    scan = _ConfigScan(passwd_home)
    out = []
    try:
        for path, base_dir in roots:
            scan.scan_file(path, base_dir, 0, out)
    except _ScanBlock as exc:
        return "block", exc.reason, scan.chain_paths, scan.include_globs
    status = "clean" if scan.any_present else "absent"
    return status, "\n".join(out) + "\n", scan.chain_paths, scan.include_globs


def _check_ssh_family(prog, argv, env, markers, ctx):
    """Check an ssh/scp/sftp/rsync command, resolving each destination through
    ``ssh -G`` before the allowlist match. See the design plan for the full
    contract; every uncertain condition fails closed."""
    if prog == "rsync":
        _check_rsync_transport(argv)
    resolver = _SshResolver(prog, argv, env, markers, ctx)
    return resolver.run()


def _check_rsync_transport(argv):
    for a in argv[1:]:
        if a == "--":
            break
        if a == "--rsync-path" or a.startswith("--rsync-path="):
            raise _GuardError("rsync --rsync-path runs an arbitrary command on the remote "
                              "host, which can forward the transferred data to an "
                              "unallowlisted destination; denied")
        # ``-e``/``--rsh`` substitutes the transport with an arbitrary command,
        # which can forward the transferred data onward even to an allowlisted
        # host. ``e`` is rsync's only lowercase short option that does this
        # (capital ``-E`` is ``--executability``), so any single-dash cluster
        # containing a lowercase ``e`` is refused along with the long spellings.
        if a == "--rsh" or a.startswith("--rsh="):
            raise _GuardError("rsync --rsh substitutes the transport with an arbitrary "
                              "command, which can forward the transferred data to an "
                              "unallowlisted destination; denied")
        if a.startswith("-") and not a.startswith("--") and "e" in a[1:]:
            raise _GuardError("rsync -e substitutes the transport with an arbitrary command, "
                              "which can forward the transferred data to an unallowlisted "
                              "destination; denied")


_REMOTE_SPEC_FULL = re.compile(
    r"^((?:[A-Za-z0-9_.-]+)@)?(\[[0-9A-Fa-f:.]+\]|[A-Za-z0-9][A-Za-z0-9.-]*)(::?)(?!//)")
_O_REJECT_KEYS = frozenset({
    "proxycommand", "proxyjump", "localcommand", "knownhostscommand", "include",
    "localforward", "remoteforward", "dynamicforward", "tunnel", "tunneldevice",
    "controlmaster", "controlpath", "canonicaldomains", "canonicalizepermittedcnames",
    "pkcs11provider", "securitykeyprovider",
})


class _ResolveFailed(Exception):
    """``ssh -G`` could not be launched, timed out, or exited non-zero."""


def _dest_userhost(token):
    """``(user@host-with-port-stripped, had_user)`` for an ssh destination token."""
    if "://" in token:
        parsed = urlparse(token)
        host = parsed.hostname or ""
        if parsed.username:
            return f"{parsed.username}@{host}", True
        return host, False
    user = ""
    rest = token
    if "@" in rest:
        user, rest = rest.rsplit("@", 1)
    if rest.startswith("[") and "]" in rest:
        host = rest[:rest.index("]") + 1]
    else:
        host = rest.split(":", 1)[0]
    return (f"{user}@{host}" if user else host), bool(user)


def _reject_o_value(prog, value):
    """Raise when a command-line ``-o key=value`` names a routing, command-
    executing, canonicalization, provider, config-source or forwarding/control
    key the resolver refuses before resolution."""
    key, _, val = value.partition("=")
    key_l = key.strip().lower()
    val_l = val.strip().lower()
    if key_l in _O_REJECT_KEYS:
        raise _GuardError(f"{prog} -o {value!r} routes the session, executes a command, loads a "
                          f"library, canonicalizes the host or adds an unscanned config; denied")
    if key_l == "permitlocalcommand" and val_l in ("yes", "true"):
        raise _GuardError(f"{prog} -o {value!r} enables local command execution; denied")
    if key_l == "canonicalizehostname" and val_l not in ("", "no", "false"):
        raise _GuardError(f"{prog} -o {value!r} would make resolution perform canonicalization "
                          f"DNS; denied")


def _forward_region(tokens, value_flags, snapshot):
    """Rebuild an ssh option region for ``ssh -G``: swap any ``-F`` value for the
    isolated ``snapshot``, drop ``-J`` (its hops are resolved separately), and
    keep every other option (and its value) in place and in order."""
    out = []
    saw_f = False
    i = 0
    while i < len(tokens):
        tok = tokens[i]
        if tok == "-F":
            out += ["-F", snapshot]
            saw_f = True
            i += 2
            continue
        if tok.startswith("-F") and len(tok) > 2:
            out += ["-F", snapshot]
            saw_f = True
            i += 1
            continue
        if tok == "-J":
            i += 2
            continue
        if tok.startswith("-J") and len(tok) > 2:
            i += 1
            continue
        if tok in value_flags and i + 1 < len(tokens):
            out += [tok, tokens[i + 1]]
            i += 2
            continue
        out.append(tok)
        i += 1
    return out, saw_f


class _SshResolver:
    """Resolves an ssh/scp/sftp/rsync command's destinations through ``ssh -G``
    before the allowlist match, failing closed on every uncertainty."""

    def __init__(self, prog, argv, env, markers, ctx):
        self.prog = prog
        self.argv = argv
        self.env = env
        self.markers = markers
        self.ctx = ctx
        self.value_flags = _VALUE_FLAGS_FOR[prog]
        self.option_flags = []
        if prog != "rsync":
            self.argv, self.option_flags = _expand_option_clusters(prog, argv, self.value_flags,
                                                                   prog == "ssh")
        self.resolve = True
        self.resolver_ssh = None
        self.snapshot = None
        self.primary_pre = []
        self.primary_post = []
        self.f_value = None
        self.has_override = False
        self.chain_absent = True
        self.resolutions = 0
        self.visited = set()

    # -- step 1 ----------------------------------------------------------
    def _refuse_environment(self):
        for name, _value in self.env:
            if name in SSH_REFUSED_ENV:
                raise _GuardError(f"{self.prog} runs under a command-scoped {name}= override, which "
                                  f"changes which binary, library or config it uses; denied")
        if self.ctx.ssh_env_names & SSH_REFUSED_ENV:
            name = sorted(self.ctx.ssh_env_names & SSH_REFUSED_ENV)[0]
            raise _GuardError(f"{self.prog} follows an earlier {name}= override (assignment, export, "
                              f"unset, source or eval) on the same line, which changes which binary, "
                              f"library or config it uses; denied")
        if self.markers.env_override:
            raise _GuardError(f"{self.prog} runs under an env -i/-u that clears or unsets a "
                              f"binary/library/config-selecting variable; denied")

    # -- step 2 ----------------------------------------------------------
    def _locate_binaries(self):
        if "/" in self.argv[0]:
            raise _GuardError(f"{self.prog} is invoked by path ({self.argv[0]!r}); a path-qualified "
                              f"ssh-family program is not the trusted system binary; denied")
        if self.markers.uid_wrapper:
            raise _GuardError(f"{self.prog} runs under a uid-changing wrapper (sudo/doas); it reads "
                              f"another user's SSH config the guard cannot inspect; denied")
        if self.prog in self.ctx.ssh_hashed_names:
            raise _GuardError(f"{self.prog}'s command lookup was redefined by an earlier hash "
                              f"builtin on the same line; the real binary is not the trusted one; "
                              f"denied")
        family = _trusted_binary_realpath(self.prog)
        if family is None:
            self.resolve = False
            return
        if family is _UNTRUSTED:
            raise _GuardError(f"{self.prog} on PATH resolves outside the trusted system prefixes; "
                              f"denied")
        if self.prog in ("ssh", "rsync"):
            ssh_real = _trusted_binary_realpath("ssh") if self.prog == "rsync" else family
            if ssh_real is None:
                self.resolve = False
                return
            if ssh_real is _UNTRUSTED:
                raise _GuardError("the ssh used to resolve the destination resolves outside the "
                                  "trusted system prefixes; denied")
            self.resolver_ssh = ssh_real
        else:
            helper = _scp_helper_ssh(family)
            if helper is None:
                raise _GuardError(f"{self.prog}'s compiled-in ssh helper cannot be validated as the "
                                  f"trusted sibling ssh; denied")
            self.resolver_ssh = helper

    # -- step 4/5 --------------------------------------------------------
    def _reject_whole_argv(self):
        _, options = _ssh_positionals(self.argv, self.value_flags)
        for flag, value in options:
            if flag == "-o":
                _reject_o_value(self.prog, value)
            if flag == "-S" and self.prog in ("scp", "sftp"):
                raise _GuardError(f"{self.prog} -S substitutes the transport program; denied")
            if flag == "-D" and self.prog in ("scp", "sftp"):
                raise _GuardError(f"{self.prog} -D connects to a local server, bypassing ssh; denied")
        for flag in [flag for flag, _value in options] + self.option_flags:
            if flag in _SSH_FORWARD_FLAGS and self.prog == "ssh":
                raise _GuardError(f"ssh {flag} opens a forwarding or control channel to an endpoint "
                                  f"the allowlist never checks; denied")

    def _note_f_value(self, value):
        if value.startswith("~"):
            raise _GuardError(f"{self.prog} -F {value!r} begins with a tilde whose expansion the "
                              f"guard cannot determine unambiguously; pass an absolute path; denied")
        if "$" in value or "`" in value:
            raise _GuardError(f"{self.prog} -F {value!r} is computed at run time; denied")
        self.f_value = value
        self.has_override = True

    # -- parsing (pre-scan: discover destination, hops and -F) ------------
    def _collect(self):
        self.dest_tokens, self.jump_tokens, self.literal_tokens = [], [], []
        self._pre, self._post, self._scp_o = [], [], []
        if self.prog == "ssh":
            self._collect_ssh()
        elif self.prog in ("scp", "sftp"):
            self._collect_scp()
        else:
            self._collect_rsync()

    def _collect_opt(self, argv, i, out):
        tok = argv[i]
        flag, value = None, None
        if len(tok) > 2 and tok[:2] in self.value_flags:
            flag, value = tok[:2], tok[2:]
            out.append(tok)
            i += 1
        elif tok in self.value_flags:
            flag = tok
            out.append(tok)
            if i + 1 < len(argv):
                value = argv[i + 1]
                out.append(argv[i + 1])
                i += 2
            else:
                i += 1
        else:
            out.append(tok)
            i += 1
        if flag == "-F" and value is not None:
            self._note_f_value(value)
        if flag == "-l" and self.prog == "ssh":
            self.has_override = True
        if flag == "-o" and value is not None:
            self.has_override = True
        return i

    def _region_jumps(self, tokens):
        hops = []
        i = 0
        while i < len(tokens):
            tok = tokens[i]
            if tok == "-J" and i + 1 < len(tokens):
                hops += tokens[i + 1].split(",")
                i += 2
                continue
            if tok.startswith("-J") and len(tok) > 2:
                hops += tok[2:].split(",")
            i += 1
        return hops

    def _add_jump(self, hop):
        self.jump_tokens.append(_dest_userhost(hop)[0])

    def _collect_ssh(self):
        argv = self.argv
        i, dest = 1, None
        while i < len(argv) and argv[i].startswith("-") and argv[i] not in ("-", "--"):
            i = self._collect_opt(argv, i, self._pre)
        if i < len(argv) and argv[i] == "--":
            i += 1
        if i < len(argv):
            dest = argv[i]
            i += 1
        while i < len(argv) and argv[i].startswith("-") and argv[i] not in ("-", "--"):
            i = self._collect_opt(argv, i, self._post)
        if i < len(argv) and argv[i] == "--":
            i += 1
        remote = argv[i:]
        if dest is None:
            raise _GuardError("ssh has no host argument")
        for hop in self._region_jumps(self._pre + self._post):
            self._add_jump(hop)
        self._literal_remote_jumps(remote)
        userhost, had_user = _dest_userhost(dest)
        if had_user:
            self.has_override = True
        self.dest_tokens = [userhost]

    def _literal_remote_jumps(self, remote):
        i = 0
        while i < len(remote):
            if remote[i] == "-J" and i + 1 < len(remote):
                for hop in remote[i + 1].split(","):
                    _require_lab(_dest_userhost(hop)[0], f"{self.prog} jump host", self.ctx)
                i += 2
                continue
            i += 1

    def _collect_scp(self):
        argv = self.argv
        i, operands = 1, []
        while i < len(argv):
            tok = argv[i]
            if tok == "--":
                operands = argv[i + 1:]
                break
            if tok.startswith("-") and tok != "-":
                i = self._collect_opt(argv, i, self._pre)
                continue
            operands = argv[i:]
            break
        for tok in operands:
            if tok.startswith("-") and tok != "-":
                raise _GuardError(f"{self.prog} has an option-like token after an operand "
                                  f"({tok!r}); whether it is parsed as an option depends on the "
                                  f"build, so it is refused as ambiguous; denied")
        for hop in self._region_jumps(self._pre):
            self._add_jump(hop)
        for flag, value in _ssh_positionals(["x"] + self._pre, self.value_flags)[1]:
            if flag == "-o":
                self._scp_o += ["-o", value]
        for tok in operands:
            spec = self._remote_host(tok)
            if spec is not None:
                self.dest_tokens.append(spec)
        if self.prog == "sftp" and not self.dest_tokens:
            for tok in operands:
                if tok and not tok.startswith("-"):
                    self.dest_tokens.append(_dest_userhost(tok)[0])
                    break

    def _collect_rsync(self):
        positionals, _options = _ssh_positionals(self.argv, self.value_flags)
        for tok in positionals:
            if "://" in tok:
                self.literal_tokens.append(_extract_hosts_from_url(tok) or "")
                continue
            match = _REMOTE_SPEC_FULL.match(tok)
            if match and not re.match(r"^[A-Za-z]:[\\/]", tok):
                host = (match.group(1) or "") + match.group(2)
                if match.group(3) == "::":
                    self.literal_tokens.append(host)
                else:
                    self.dest_tokens.append(host)

    def _remote_host(self, tok):
        if "://" in tok:
            parsed = urlparse(tok)
            if not parsed.hostname:
                return None
            return (f"{parsed.username}@{parsed.hostname}" if parsed.username
                    else parsed.hostname)
        match = _REMOTE_SPEC_FULL.match(tok)
        if match and match.group(3) == ":" and not re.match(r"^[A-Za-z]:[\\/]", tok):
            return (match.group(1) or "") + match.group(2)
        return None

    # -- forwarding (post-scan, once the snapshot path exists) -----------
    def _build_forwarding(self):
        if self.prog == "ssh":
            pre_f, saw1 = _forward_region(self._pre, self.value_flags, self.snapshot)
            post_f, saw2 = _forward_region(self._post, self.value_flags, self.snapshot)
            if not (saw1 or saw2):
                pre_f = ["-F", self.snapshot] + pre_f
            self.primary_pre, self.primary_post = pre_f, post_f
        elif self.prog in ("scp", "sftp"):
            self.primary_pre = ["-F", self.snapshot] + self._scp_o
            self.primary_post = []
        else:
            self.primary_pre = ["-F", self.snapshot]
            self.primary_post = []

    # -- step 3 (config chain scan and snapshot) -------------------------
    def _config_roots(self):
        home = _passwd_home()
        user_config = os.path.normpath(os.path.join(home, ".ssh", "config")) if home else None
        if self.f_value is not None:
            path = self.f_value
            if not os.path.isabs(path):
                base = self.ctx.require_cwd(f"cannot locate {self.prog} -F {path!r}")
                path = os.path.join(base, path)
            user_base = os.path.join(home, ".ssh") if home else os.path.dirname(path)
            roots = [(os.path.normpath(path), user_base)]
            extra = {user_config} if user_config else set()
        else:
            if home is None:
                raise _GuardError(f"{self.prog}: the invoking user has no passwd entry, so the SSH "
                                  f"config cannot be located; denied")
            system = _system_ssh_config_path(self.resolver_ssh)
            if system is None:
                raise _GuardError(f"{self.prog}: the system SSH config path cannot be confirmed for "
                                  f"the resolving binary against the known-paths table; denied")
            roots = [(user_config, os.path.join(home, ".ssh")),
                     (system, os.path.dirname(system))]
            extra = set()
        return roots, extra

    def _scan(self):
        roots, extra = self._config_roots()
        status, snapshot_text, chain_paths, include_globs = _scan_chain(roots, _passwd_home())
        if status == "block":
            raise _GuardError(f"{self.prog}: {snapshot_text}")
        self.chain_absent = status == "absent"
        self._check_poison({os.path.normpath(p) for p in chain_paths} | extra, include_globs)
        handle, path = tempfile.mkstemp(prefix="exfil-ssh-cfg-")
        with os.fdopen(handle, "w", encoding="utf-8") as snap:
            snap.write(snapshot_text)
        self.snapshot = path

    def _check_poison(self, chain_paths, include_globs=()):
        """Refuse when an earlier write on the line may reach the config chain.

        A write reaches it when its target is a chain file (by spelling,
        ``realpath`` or file identity), a directory that holds one (a copy into
        it can replace that file), or a path an Include glob will match or a
        directory on the way to one (the scan never saw the file it creates,
        but the real ssh reads it). Paths compare case- and
        normalization-insensitively, as on the default macOS filesystem."""
        if self.ctx.ssh_chain_poison:
            raise _GuardError(f"{self.prog} follows an earlier command on the same line that is not "
                              f"proven to leave the SSH config chain untouched; the scan cannot be "
                              f"trusted, so resolution is refused; denied")
        home = _passwd_home()
        chain_real = {os.path.realpath(p) for p in chain_paths}
        chain_ids = {_file_identity(p) for p in chain_paths} - {None}
        reached = [_path_parts(p) for p in set(chain_paths) | chain_real]
        spellings = _glob_spellings(include_globs) if self.ctx.ssh_chain_writes else set()
        if spellings is None:
            raise _GuardError(f"{self.prog}: an SSH config Include glob reaches more directories "
                              f"than the poison check will follow; the config cannot be vouched for")
        globs = [_path_parts(g) for g in spellings]
        for token, cwd in self.ctx.ssh_chain_writes:
            resolved = _resolve_config_path(token, cwd, home)
            if (resolved is None or resolved in chain_paths
                    or os.path.realpath(resolved) in chain_real
                    or _file_identity(resolved) in chain_ids
                    or _write_reaches(resolved, reached, globs)):
                raise _GuardError(f"{self.prog} follows a write into the SSH config chain earlier on "
                                  f"the same line (or its own redirection); the scanned config may "
                                  f"differ from what the real ssh reads; denied")

    # -- resolution ------------------------------------------------------
    def _run_ssh_g(self, argv):
        try:
            result = subprocess.run(argv, capture_output=True, text=True,
                                    timeout=_SSH_RESOLVE_TIMEOUT, check=False)
        except (OSError, subprocess.SubprocessError):
            raise _ResolveFailed()
        if result.returncode != 0:
            raise _ResolveFailed()
        return result.stdout

    def _parse_g_output(self, output):
        values = {}
        for line in output.splitlines():
            parts = line.strip().split(None, 1)
            if not parts:
                continue
            key = parts[0].lower()
            if key in ("hostname", "proxyjump", "proxycommand"):
                if key in values:
                    raise _GuardError(f"{self.prog}: ssh -G reported a duplicate {key} line; the "
                                      f"resolution cannot be trusted; denied")
                if len(parts) < 2:
                    raise _GuardError(f"{self.prog}: ssh -G reported a {key} line with no value; "
                                      f"the resolution cannot be trusted; denied")
                values[key] = parts[1]
        if "hostname" not in values:
            raise _GuardError(f"{self.prog}: ssh -G reported no hostname; the resolution cannot be "
                              f"trusted; denied")
        return values

    def _resolve(self, argv, dest, is_hop, depth):
        self.resolutions += 1
        if self.resolutions > _MAX_SSH_RESOLUTIONS:
            raise _GuardError(f"{self.prog}: resolving the destination needed more ssh -G calls than "
                              f"allowed (a deep or cyclic ProxyJump chain); denied")
        try:
            output = self._run_ssh_g(argv)
        except _ResolveFailed:
            if is_hop:
                raise _GuardError(f"{self.prog}: a ProxyJump hop could not be resolved; denied")
            if self.has_override or not self.chain_absent:
                raise _GuardError(f"{self.prog}: ssh -G failed and the command carries a "
                                  f"host/config-selecting override or a reachable config, so the "
                                  f"literal destination is not provably the effective one; denied")
            return [_dest_userhost(dest)[0]]
        values = self._parse_g_output(output)
        if values.get("proxycommand", "none").strip().lower() not in ("", "none"):
            raise _GuardError(f"{self.prog}: the resolved config routes through a ProxyCommand; "
                              f"denied")
        hosts = [values["hostname"]]
        proxyjump = values.get("proxyjump", "none").strip()
        if proxyjump.lower() not in ("", "none"):
            for hop in proxyjump.split(","):
                hosts += self._resolve_hop(hop, depth + 1)
        return hosts

    def _resolve_primary(self, dest):
        argv = [self.resolver_ssh, "-G"] + self.primary_pre + [dest] + self.primary_post
        return self._resolve(argv, dest, False, 0)

    def _resolve_hop(self, hop, depth):
        if depth > _MAX_PROXYJUMP_DEPTH:
            raise _GuardError(f"{self.prog}: the ProxyJump chain is deeper than the resolver "
                              f"follows; denied")
        userhost = _dest_userhost(hop)[0]
        key = normalize_host(userhost)
        if key in self.visited:
            raise _GuardError(f"{self.prog}: the ProxyJump chain cycles through {key!r}; denied")
        self.visited.add(key)
        argv = [self.resolver_ssh, "-G", "-F", self.snapshot, userhost]
        return self._resolve(argv, userhost, True, depth)

    # -- orchestration ---------------------------------------------------
    def run(self):
        self._refuse_environment()
        self._locate_binaries()
        self._reject_whole_argv()
        self._collect()
        if not self.resolve:
            return self._literal_only()
        self._scan()
        try:
            self._build_forwarding()
            return self._resolve_all()
        finally:
            if self.snapshot and os.path.exists(self.snapshot):
                os.unlink(self.snapshot)

    def _resolve_all(self):
        checked = []
        self.visited = set()
        for hop in self.jump_tokens:
            for host in self._resolve_hop(hop, 1):
                _require_lab(host, f"{self.prog} jump host", self.ctx)
                checked.append(host)
        for dest in self.dest_tokens:
            self.visited = set()
            for host in self._resolve_primary(dest):
                _require_lab(host, self.prog, self.ctx)
                checked.append(host)
        for tok in self.literal_tokens:
            _require_lab(tok, self.prog, self.ctx)
            checked.append(tok)
        if not checked and self.prog in ("ssh", "sftp"):
            raise _GuardError(f"{self.prog} has no host argument")
        return f"{self.prog}:" + ",".join(_normalize_host(h) for h in checked)

    def _literal_only(self):
        checked = []
        for tok in self.jump_tokens:
            _require_lab(tok, f"{self.prog} jump host", self.ctx)
            checked.append(tok)
        for tok in self.dest_tokens + self.literal_tokens:
            _require_lab(tok, self.prog, self.ctx)
            checked.append(tok)
        if not checked and self.prog in ("ssh", "sftp"):
            raise _GuardError(f"{self.prog} has no host argument")
        return f"{self.prog}:" + ",".join(_normalize_host(h) for h in checked)


def _file_identity(path):
    """``(st_dev, st_ino)`` of the file ``path`` names, or ``None`` when it does
    not exist. The poison check compares writes with chain files by this and by
    ``realpath``, not by spelling: a write through a symlink, to a symlinked
    chain file's target, or to a hard link reaches the scanned file all the same."""
    try:
        st = os.stat(path)
    except OSError:
        return None
    return st.st_dev, st.st_ino


def _path_parts(path):
    """The components of an absolute ``path``, case-folded and NFC-normalized,
    so the poison check treats every spelling the filesystem may equate alike."""
    parts = unicodedata.normalize("NFC", path).casefold().split(os.sep)
    return parts[:1] + [part for part in parts[1:] if part]


def _glob_spellings(include_globs):
    """Each Include glob as written and as it reads through every directory
    symlink on its way: for each existing directory a leading part of the
    pattern names (literally or by a glob), the rest of the pattern below that
    directory's ``realpath``, so a write to the real directory behind a
    symlinked directory the glob traverses matches too. ``None`` when there are
    more spellings than the scan will read, which the caller treats as poison."""
    spellings = set()
    pending = [os.path.normpath(pattern) for pattern in include_globs]
    while pending:
        pattern = pending.pop()
        if pattern in spellings:
            continue
        spellings.add(pattern)
        if len(spellings) > _MAX_INCLUDE_GLOB_MATCHES:
            return None
        parts = pattern.split(os.sep)
        for cut in range(2, len(parts)):
            prefix = os.sep.join(parts[:cut])
            directories = glob.glob(prefix) if glob.has_magic(prefix) else [prefix]
            if len(directories) > _MAX_INCLUDE_GLOB_MATCHES:
                return None
            for directory in directories:
                real = os.path.realpath(directory)
                if real != os.path.normpath(directory):
                    pending.append(os.path.normpath(os.path.join(real, *parts[cut:])))
    return spellings


def _glob_component_matches(name, pattern):
    """Whether one path component matches one glob component. ``[^...]`` is
    read as the negated class glob(3) takes it for, and a leading dot is
    matched by a wildcard too, which only ever widens what poisons the scan."""
    return fnmatch.fnmatchcase(name, pattern.replace("[^", "[!"))


def _write_reaches(target, reached, globs):
    """Whether a write to ``target`` can create or replace a file of the chain:
    ``target`` (or its ``realpath``) is a chain path in any spelling the
    filesystem may equate, or an ancestor of one, which catches a case variant
    of a chain file that does not exist yet; or each of
    its components matches the corresponding component of an Include glob (the
    file the glob will match, a directory on the way to it, or a path below
    one). ``reached`` and ``globs`` are :func:`_path_parts` lists."""
    for spelling in {target, os.path.realpath(target)}:
        parts = _path_parts(spelling)
        for chain in reached:
            if len(parts) <= len(chain) and chain[:len(parts)] == parts:
                return True
        for pattern in globs:
            if all(_glob_component_matches(name, part)
                   for name, part in zip(parts, pattern)):
                return True
    return False


def _resolve_config_path(token, cwd, passwd_home):
    """Resolve a write target to the absolute path it names, for the config-chain
    poison check, or ``None`` when it cannot be resolved (a computed/glob target,
    a ``~user``, or a relative path with an unknown cwd — each fails closed)."""
    if is_shell_expanded(token) or is_glob_or_brace(token):
        return None
    if token.startswith("~"):
        if token.startswith("~/") and passwd_home:
            token = os.path.join(passwd_home, token[2:])
        else:
            return None
    if not os.path.isabs(token):
        if cwd is None:
            return None
        token = os.path.join(cwd, token)
    return os.path.normpath(token)


def _check_raw_socket_tool(prog, argv, ctx):
    args = argv[1:]
    if prog in ("nc", "ncat", "netcat") and any(a.startswith("-") and "l" in a[1:] for a in args):
        raise _GuardError(f"{prog} in listen mode exposes this machine to inbound connections; denied")
    if prog == "openssl":
        if "s_client" not in args:
            return "openssl:local"
        if "-connect" in args:
            _require_lab(args[args.index("-connect") + 1], "openssl s_client", ctx)
            return "openssl:" + args[args.index("-connect") + 1]
        raise _GuardError("openssl s_client without -connect; destination undetermined")
    hosts = []
    if prog == "socat":
        for a in args:
            if re.match(r"(?i)^(tcp|udp|sctp|openssl|ssl|socks4|socks4a|socks5|proxy)[46]?-listen:", a):
                raise _GuardError("socat listen address exposes this machine; denied")
            m = re.match(r"(?i)^(?:tcp|udp|sctp|openssl|ssl)[46]?:([^:,]+)", a)
            if m:
                hosts.append(m.group(1))
            elif re.match(r"(?i)^(exec|system|shell):", a):
                raise _GuardError("socat exec/system address runs an arbitrary command; denied")
            elif re.match(r"(?i)^(socks|proxy)", a):
                raise _GuardError("socat via a proxy; destination undetermined")
    else:
        for a in args:
            if a.startswith("-"):
                continue
            if "://" in a:
                hosts.append(_extract_hosts_from_url(a) or "")
            elif _HOSTISH.match(a) and not a.isdigit():
                hosts.append(a)
                if prog != "lftp":
                    break
    if not hosts:
        raise _GuardError(f"{prog} destination could not be determined")
    for host in hosts:
        _require_lab(host, prog, ctx)
    return f"{prog}:" + ",".join(_normalize_host(h) for h in hosts)


def _check_probe_tool(prog, argv, ctx):
    hosts = [a.lstrip("@") for a in argv[1:] if not a.startswith("-") and not a.isdigit()]
    if not hosts:
        raise _GuardError(f"{prog} has no host argument")
    for host in hosts:
        _require_lab(host, prog, ctx)
    return f"{prog}:" + ",".join(hosts)


# Backward-compatible alias: earlier callers raised ``_GuardError``
# because each module had its own stub. They now share ``GuardError``
# from ``exfil_bash_lex``; this alias keeps any code that named the
# local stub still working.
_GuardError = GuardError