#!/usr/bin/env python3
# Copyright 2026 Michael Murray
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Provisions and checks the Python environment an agent host's MCP servers run from.

An agent session launches every stdio MCP server declared in ``.mcp.json``
with the interpreter of the managed virtual environment, ``~/.flowtree/venv``
of the account the job runs as (``EnvironmentManagedJob.getPythonCommand`` in
``flowtree/runtime``). Nothing else installs the servers' requirements on a
native host, so this script is what the host installers run, for the Server's
account and for every account Node:

``install``
    Creates the virtual environment, or updates it, and installs every MCP
    requirements file of the source tree into it: ``tools/mcp/requirements.txt``,
    ``docs/mcp/requirements.txt`` and each ``tools/mcp/<server>/requirements.txt``.
    A combined hash of those files is recorded, so an update reinstalls exactly
    when one of them changed. The interpreter is chosen the way the runtime
    chooses it, and recorded where the runtime looks for it, so the runtime
    neither recreates nor reinstalls an environment this script left current.

``check``
    Starts each enabled stdio server of ``.mcp.json`` with that environment's
    interpreter, from a scratch copy of the source tree, and requires it to
    answer the MCP ``initialize`` handshake and list at least one tool. Prints
    one ``host=... account=... server=... status=...`` line per server and,
    when any server does not start, an ``ERROR`` naming the host, the account
    and every server that failed, and exits 1. ``--summary`` appends the same
    result as a Markdown table (for ``GITHUB_STEP_SUMMARY``).

The script uses the standard library only and runs under any Python 3.9 or
later, because it runs before the environment it creates exists.
"""

import argparse
import getpass
import hashlib
import json
import os
import queue
import shutil
import socket
import subprocess
import sys
import tempfile
import threading
import time

#: Interpreters tried in order when the environment is created. Kept identical
#: to ``EnvironmentManagedJob.PYTHON_CANDIDATES``: the runtime recreates an
#: environment whose recorded interpreter differs from its own choice.
PYTHON_CANDIDATES = ("python3.13", "python3.12", "python3.11", "python3.10", "python3")

#: The oldest Python the ``mcp`` package installs on.
MINIMUM_PYTHON = (3, 10)

#: File in the environment naming the interpreter that created it (runtime's ``PYTHON_STAMP``).
PYTHON_STAMP = ".python-exe"

#: File in the environment holding the SHA-256 of ``tools/mcp/requirements.txt``, as the runtime records it.
RUNTIME_HASH = ".requirements-hash"

#: File in the environment holding the combined hash of every MCP requirements file.
HOST_HASH = ".mcp-requirements-hash"

#: The requirements file the runtime installs for a job of this repository.
PRIMARY_REQUIREMENTS = os.path.join("tools", "mcp", "requirements.txt")

#: Directory names never copied into the scratch tree a check runs servers from.
SCRATCH_IGNORED = ("runs", "__pycache__", ".pytest_cache", "venv", ".venv")

#: Files outside ``tools/mcp`` that a server imports at start-up: ``ar-commit``'s
#: ``commit_check`` loads the hook checks (and their allowlist) and the
#: temporary-identifier script. ``stage_mcp_source`` in ``install-lib.sh`` stages the same paths.
SUPPORT_PATHS = (
    os.path.join(".claude", "hooks", "lib"),
    os.path.join(".claude", "hooks", "exfil-allowlist.txt"),
    os.path.join("scripts", "check-temporary-identifiers.py"),
)

#: Environment variable name fragments withheld from a server started by a check.
WITHHELD_VARIABLES = ("TOKEN", "KEY", "SECRET", "PASSWORD", "PASSWD", "CREDENTIAL")

#: MCP protocol revision offered in the ``initialize`` request of a check.
PROTOCOL_VERSION = "2024-11-05"


def default_venv():
    """Returns the managed environment of the invoking account, ``~/.flowtree/venv``."""
    return os.path.join(os.path.expanduser("~"), ".flowtree", "venv")


def venv_python(venv):
    """Returns the interpreter path inside ``venv``."""
    return os.path.join(venv, "bin", "python3")


def requirement_files(source):
    """Returns every MCP requirements file under ``source``, relative to it.

    ``tools/mcp/requirements.txt`` first, then ``docs/mcp/requirements.txt``,
    then each server's own file in name order; only files that exist.
    """
    found = []
    for candidate in (PRIMARY_REQUIREMENTS, os.path.join("docs", "mcp", "requirements.txt")):
        if os.path.isfile(os.path.join(source, candidate)):
            found.append(candidate)
    servers = os.path.join(source, "tools", "mcp")
    if os.path.isdir(servers):
        for name in sorted(os.listdir(servers)):
            candidate = os.path.join("tools", "mcp", name, "requirements.txt")
            if os.path.isfile(os.path.join(source, candidate)):
                found.append(candidate)
    return found


def combined_hash(source, files):
    """Returns the SHA-256 over the names and contents of ``files`` under ``source``."""
    digest = hashlib.sha256()
    for relative in files:
        digest.update(relative.encode("utf-8") + b"\0")
        with open(os.path.join(source, relative), "rb") as handle:
            digest.update(handle.read())
        digest.update(b"\0")
    return digest.hexdigest()


def interpreter_version(command):
    """Returns ``(major, minor)`` of ``command``, or ``None`` when it cannot be run."""
    try:
        result = subprocess.run([command, "-c", "import sys; print(sys.version_info[0], sys.version_info[1])"],
                                capture_output=True, text=True, timeout=30, check=False)
    except (OSError, subprocess.SubprocessError):
        return None
    if result.returncode != 0:
        return None
    parts = result.stdout.split()
    return (int(parts[0]), int(parts[1])) if len(parts) == 2 else None


def choose_interpreter():
    """Returns ``(command, version)`` for the first runnable candidate, as the runtime picks it."""
    for candidate in PYTHON_CANDIDATES:
        version = interpreter_version(candidate)
        if version is not None:
            return candidate, version
    return None, None


def read_text(path):
    """Returns the stripped content of ``path``, or ``None`` when it does not exist."""
    try:
        with open(path, encoding="utf-8") as handle:
            return handle.read().strip()
    except OSError:
        return None


def write_text(path, text):
    """Writes ``text`` to ``path``."""
    with open(path, "w", encoding="utf-8") as handle:
        handle.write(text)


def run_step(command, description):
    """Runs ``command``, streaming its output, and raises ``RuntimeError`` on failure."""
    print("Running: " + " ".join(command), flush=True)
    if subprocess.run(command, check=False).returncode != 0:
        raise RuntimeError(description + " failed: " + " ".join(command))


def install(source, venv):
    """Creates or updates ``venv`` with every MCP requirements file under ``source``.

    Returns 0 when the environment is current, 1 when it could not be made so.
    """
    files = requirement_files(source)
    if PRIMARY_REQUIREMENTS not in files:
        print("ERROR: " + os.path.join(source, PRIMARY_REQUIREMENTS) + " does not exist; "
              + "the MCP servers' requirements cannot be installed.", file=sys.stderr)
        return 1
    interpreter, version = choose_interpreter()
    if interpreter is None or version < MINIMUM_PYTHON:
        found = "none" if interpreter is None else "%s (%d.%d)" % (interpreter, version[0], version[1])
        print("ERROR: no Python %d.%d or later among %s for %s on %s (found: %s). The MCP servers need it; "
              "install one on the PATH the agent runs with." % (MINIMUM_PYTHON + (", ".join(PYTHON_CANDIDATES),
                                                                 getpass.getuser(), socket.gethostname(), found)),
              file=sys.stderr)
        return 1

    wanted = combined_hash(source, files)
    exists = os.path.exists(venv_python(venv))
    if exists and read_text(os.path.join(venv, PYTHON_STAMP)) != interpreter:
        print("The MCP environment %s was not created by %s; recreating it." % (venv, interpreter))
        shutil.rmtree(venv)
        exists = False
    if exists and read_text(os.path.join(venv, HOST_HASH)) == wanted:
        print("The MCP environment %s is current (%s, %d requirements files)." % (venv, interpreter, len(files)))
        return 0

    try:
        if not exists:
            os.makedirs(os.path.dirname(venv), exist_ok=True)
            run_step([interpreter, "-m", "venv", venv], "Creating the MCP environment")
            write_text(os.path.join(venv, PYTHON_STAMP), interpreter)
        pip = os.path.join(venv, "bin", "pip3")
        run_step([pip, "install", "--upgrade", "pip"], "Upgrading pip in the MCP environment")
        command = [pip, "install", "--no-cache-dir"]
        for relative in files:
            command += ["-r", os.path.join(source, relative)]
        run_step(command, "Installing the MCP requirements")
    except RuntimeError as failure:
        print("ERROR: %s (account %s on host %s)." % (failure, getpass.getuser(), socket.gethostname()),
              file=sys.stderr)
        return 1

    with open(os.path.join(source, PRIMARY_REQUIREMENTS), encoding="utf-8") as handle:
        primary = handle.read()
    write_text(os.path.join(venv, RUNTIME_HASH), hashlib.sha256(primary.encode("utf-8")).hexdigest())
    write_text(os.path.join(venv, HOST_HASH), wanted)
    print("Installed %d MCP requirements files into %s (%s)." % (len(files), venv, interpreter))
    return 0


def declared_servers(source):
    """Returns ``[(name, relative source path)]`` for each enabled stdio Python server.

    Reads ``.mcp.json`` and the ``enabledMcpjsonServers`` list of
    ``.claude/settings.json`` the way the runtime's ``McpConfigBuilder`` does:
    an empty or absent list enables every server. A server not launched with a
    Python interpreter (an HTTP server, a native binary) is not started here.
    """
    with open(os.path.join(source, ".mcp.json"), encoding="utf-8") as handle:
        servers = json.load(handle).get("mcpServers", {})
    enabled = []
    settings = os.path.join(source, ".claude", "settings.json")
    if os.path.isfile(settings):
        with open(settings, encoding="utf-8") as handle:
            enabled = json.load(handle).get("enabledMcpjsonServers", []) or []
    declared = []
    for name, entry in servers.items():
        if enabled and name not in enabled:
            continue
        command = os.path.basename(str(entry.get("command", "")))
        args = entry.get("args") or []
        if not command.startswith("python") or not args or not str(args[0]).endswith(".py"):
            continue
        declared.append((name, str(args[0])))
    return declared


def scratch_copy(source, servers, destination):
    """Copies ``.mcp.json``, the settings, each server's top two directories and
    the ``SUPPORT_PATHS`` that exist into ``destination``.

    A check runs servers from a copy the checking account owns, as a job runs
    them from its own checkout: a server writes its run records beside itself.
    """
    roots = sorted({os.path.join(*path.split("/")[:2]) for _, path in servers if path.count("/") >= 2})
    for root in roots:
        shutil.copytree(os.path.join(source, root), os.path.join(destination, root),
                        ignore=shutil.ignore_patterns(*SCRATCH_IGNORED))
    for relative in (".mcp.json", os.path.join(".claude", "settings.json")) + SUPPORT_PATHS:
        origin, target = os.path.join(source, relative), os.path.join(destination, relative)
        if os.path.isdir(origin):
            shutil.copytree(origin, target, ignore=shutil.ignore_patterns(*SCRATCH_IGNORED))
        elif os.path.isfile(origin):
            os.makedirs(os.path.dirname(target), exist_ok=True)
            shutil.copy2(origin, target)


def server_environment():
    """Returns this process's environment without any variable that may hold a credential."""
    return {name: value for name, value in os.environ.items()
            if not any(fragment in name.upper() for fragment in WITHHELD_VARIABLES)}


def _send(process, message):
    """Writes one JSON-RPC message to the server's standard input."""
    process.stdin.write((json.dumps(message) + "\n").encode("utf-8"))
    process.stdin.flush()


def _await_response(lines, request_id, deadline):
    """Returns the response to ``request_id`` read from ``lines``, or ``None`` at ``deadline`` or end of output."""
    while True:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            return None
        try:
            line = lines.get(timeout=remaining)
        except queue.Empty:
            return None
        if line is None:
            return None
        try:
            message = json.loads(line)
        except ValueError:
            continue
        if isinstance(message, dict) and message.get("id") == request_id:
            return message


def probe_server(python, root, relative, timeout):
    """Starts one server and performs the MCP handshake; returns ``(ok, detail)``."""
    try:
        process = subprocess.Popen([python, relative], cwd=root, env=server_environment(),
                                   stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    except OSError as failure:
        return False, "could not be launched: %s" % failure
    lines = queue.Queue()

    def pump():
        for raw in process.stdout:
            lines.put(raw.decode("utf-8", "replace"))
        lines.put(None)

    errors = []

    def drain():
        for raw in process.stderr:
            errors.append(raw.decode("utf-8", "replace").rstrip())

    pumper = threading.Thread(target=pump, daemon=True)
    drainer = threading.Thread(target=drain, daemon=True)
    pumper.start()
    drainer.start()
    deadline = time.monotonic() + timeout
    try:
        _send(process, {"jsonrpc": "2.0", "id": 1, "method": "initialize",
                        "params": {"protocolVersion": PROTOCOL_VERSION, "capabilities": {},
                                   "clientInfo": {"name": "host-environment-check", "version": "1"}}})
        reply = _await_response(lines, 1, deadline)
        if reply is not None and "result" in reply:
            _send(process, {"jsonrpc": "2.0", "method": "notifications/initialized"})
            _send(process, {"jsonrpc": "2.0", "id": 2, "method": "tools/list", "params": {}})
            listing = _await_response(lines, 2, deadline)
            tools = ((listing or {}).get("result") or {}).get("tools") or []
            if tools:
                return True, "%d tools" % len(tools)
            reason = "answered initialize but listed no tools"
        elif reply is not None:
            reason = "refused initialize: %s" % json.dumps(reply.get("error"))
        elif process.poll() is not None:
            reason = "exited with status %s before answering" % process.returncode
        else:
            reason = "did not answer initialize within %ds" % timeout
    except OSError as failure:
        reason = "closed its input: %s" % failure
    finally:
        if process.poll() is None:
            process.kill()
        process.wait()
        for thread in (pumper, drainer):
            thread.join(timeout=5)
        for stream in (process.stdin, process.stdout, process.stderr):
            try:
                stream.close()
            except OSError:
                pass
    tail = [line for line in errors if line.strip()][-3:]
    return False, reason + ("; stderr: " + " | ".join(tail) if tail else "")


def check(source, venv, timeout, summary):
    """Starts every declared server with ``venv``'s interpreter; returns 0 when all start, else 1."""
    host, account = socket.gethostname(), getpass.getuser()
    servers = declared_servers(source)
    results = []
    python = venv_python(venv)
    if not servers:
        results.append(("(none)", False, "no stdio Python server is declared in " + os.path.join(source, ".mcp.json")))
    elif not os.path.exists(python):
        for name, _ in servers:
            results.append((name, False, "the MCP environment %s does not exist; run the host install" % venv))
    else:
        scratch = tempfile.mkdtemp(prefix="mcp-host-check-")
        try:
            scratch_copy(source, servers, scratch)
            for name, relative in servers:
                ok, detail = probe_server(python, scratch, relative, timeout)
                results.append((name, ok, detail))
        finally:
            shutil.rmtree(scratch, ignore_errors=True)

    for name, ok, detail in results:
        print("host=%s account=%s server=%s status=%s detail=%s"
              % (host, account, name, "ok" if ok else "FAILED", detail), flush=True)
    if summary:
        with open(summary, "a", encoding="utf-8") as handle:
            handle.write("\n### MCP servers on %s (account %s)\n\n| Server | Starts | Detail |\n| --- | --- | --- |\n"
                         % (host, account))
            for name, ok, detail in results:
                handle.write("| %s | %s | %s |\n" % (name, "yes" if ok else "**NO**", detail.replace("|", "/")))
    failed = [name for name, ok, _ in results if not ok]
    if failed:
        print("ERROR: on host %s, account %s: MCP server(s) %s do not start with %s. Sessions on this host "
              "cannot use them; run the host install again and read its output." % (host, account, ", ".join(failed),
                                                                                  python), file=sys.stderr)
        return 1
    print("All %d MCP servers start on host %s for account %s." % (len(results), host, account))
    return 0


def main(argv=None):
    """Parses the command line and runs ``install`` or ``check``."""
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("mode", choices=("install", "check"))
    parser.add_argument("--source", required=True,
                        help="tree holding .mcp.json, .claude/settings.json, tools/mcp and docs/mcp")
    parser.add_argument("--venv", default=None, help="the environment (default: ~/.flowtree/venv)")
    parser.add_argument("--timeout", type=int, default=60, help="seconds each server has to answer (check)")
    parser.add_argument("--summary", default=None, help="Markdown file the check result is appended to")
    options = parser.parse_args(argv)
    source = os.path.abspath(options.source)
    venv = os.path.abspath(options.venv or default_venv())
    if options.mode == "install":
        return install(source, venv)
    return check(source, venv, options.timeout, options.summary)


if __name__ == "__main__":
    sys.exit(main())
