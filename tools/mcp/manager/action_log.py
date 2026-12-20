"""
Server-side action log: one record for every ar-manager tool call.

The orchestrating agent's own account of what it did is not evidence. This
module records, on the server, every tool call with its caller, arguments,
outcome and the ids it created or read, so a later audit can reconstruct what
happened from records instead of from a session's recollection.

The record is written by a single wrapper installed on the tool registry
(:func:`install`), not by per-tool calls, so a tool cannot forget it:
:func:`unlogged_tools` lists any registered tool the wrapper did not see, and
the server refuses to start while that list is non-empty (``startup.py``).

Records are appended as JSON lines to the file named by
``AR_MANAGER_ACTION_LOG``. The file is append-only: nothing in ar-manager
rewrites or deletes it, and a ``server-start`` record is written each time the
log is installed, so a restart shows up as a marked gap instead of a silent
one. Records that could not be written are counted and marked by a
``write-gap`` record once writing succeeds again (see :func:`append`).

What a record holds:

* ``ts_start``, ``ts_end``, ``latency_ms``
* ``caller``: the token label (``tmp:<workstream>/<job>`` for a job token, the
  static token's label otherwise), the MCP session id sent by the client and
  the client address, each when available
* ``tool`` and ``arguments``; a string argument longer than
  :data:`ARGUMENT_HEAD_BYTES` is stored as its SHA-256, length and first
  :data:`ARGUMENT_HEAD_BYTES` characters, a prompt named in
  :data:`DIGESTED_ARGUMENTS` is stored that way whatever its length (with a
  head of at most half its text, so it is never kept in full), and the
  arguments named in :data:`REDACTED_ARGUMENTS` are replaced by
  ``"<redacted>"``
* ``outcome``: ``ok``, ``refused`` or ``error``, with the refusal ``code`` a
  tool reported in its result's ``refusal`` field (``permission`` for a
  :class:`PermissionError`)
* ``ids_created`` and ``ids_read``, and ``job_ids_affected`` so the log can be
  joined to job records
"""

import functools
import hashlib
import inspect
import json
import os
import sys
import threading
import time
from datetime import datetime, timezone
from typing import Callable, Optional

# The longest string argument stored verbatim; longer ones keep only a head,
# their length and their digest.
ARGUMENT_HEAD_BYTES = 2048

# Arguments whose values are never written, declared per tool. Redaction is by
# declaration so that a value is never guessed to be harmless from its shape.
REDACTED_ARGUMENTS = {
    "workspace_secret_render_file": ("template",),
}

# Prompt arguments, declared per tool, that are always stored as a digest and a
# head, never in full, however short they are.
DIGESTED_ARGUMENTS = {
    "workstream_submit_task": ("prompt",),
}

# The attribute the wrapper sets on every function it registers.
_LOGGED_MARKER = "__action_logged__"

_DEFAULT_PATH = os.path.expanduser("~/.config/ar/action-log.jsonl")

_lock = threading.Lock()


def log_path() -> str:
    """Return the file the action log is appended to.

    Read on every call rather than at import so a test can point the log at a
    temporary file through the environment.
    """
    return os.environ.get("AR_MANAGER_ACTION_LOG", "").strip() or _DEFAULT_PATH


def _now() -> str:
    """Return the current UTC time as an ISO-8601 string."""
    return datetime.now(timezone.utc).isoformat()


# Records that could not be written since the last successful write: their
# count, the times of the first and last failure, and the last error.
_unwritten = {"count": 0, "first": None, "last": None, "error": None}


def _open_private(path: str):
    """Open *path* for appending, readable and writable by its owner only.

    The log holds caller identities, prompt heads and record ids, so it is
    created with mode ``0600`` whatever the process umask, and an existing
    file whose mode is wider is narrowed to ``0600`` before anything is added.

    Args:
        path: The log file.

    Returns:
        A text-mode file object positioned for appending.
    """
    fd = os.open(path, os.O_WRONLY | os.O_APPEND | os.O_CREAT, 0o600)
    try:
        if os.fstat(fd).st_mode & 0o077:
            os.fchmod(fd, 0o600)
        return os.fdopen(fd, "a", encoding="utf-8")
    except BaseException:
        os.close(fd)
        raise


def append(record: dict) -> None:
    """Append one record to the log.

    A write failure never fails the tool call whose record it was. It is
    reported on stderr and counted, and the count is not lost: the next write
    that succeeds is preceded by a ``write-gap`` record naming how many records
    were dropped and when, and until then :func:`unwritten` reports the
    pending loss, which ``action_log_query`` returns beside its records. A
    reader can therefore always tell missing records from no activity.

    Args:
        record: The JSON-serialisable record to append.
    """
    path = log_path()
    with _lock:
        lines = []
        if _unwritten["count"]:
            lines.append(json.dumps(dict(_unwritten, event="write-gap", ts_start=_now()),
                                    default=str, sort_keys=True))
        lines.append(json.dumps(record, default=str, sort_keys=True))
        try:
            directory = os.path.dirname(path)
            if directory:
                os.makedirs(directory, mode=0o700, exist_ok=True)
            with _open_private(path) as handle:
                handle.write("\n".join(lines) + "\n")
                handle.flush()
        except OSError as e:
            now = _now()
            _unwritten["count"] += 1
            _unwritten["first"] = _unwritten["first"] or now
            _unwritten["last"] = now
            _unwritten["error"] = str(e)
            print(f"ar-manager: action log write failed: {e}", file=sys.stderr)
            return
        _unwritten.update(count=0, first=None, last=None, error=None)


def unwritten() -> Optional[dict]:
    """Return the records lost since the last successful write, or None.

    Returns:
        ``{"count", "first", "last", "error"}`` while records are being
        dropped, None when the log is being written normally.
    """
    with _lock:
        return dict(_unwritten) if _unwritten["count"] else None


def summarize_argument(value, digest: bool = False):
    """Return the form of an argument value that is written to the log.

    A string up to :data:`ARGUMENT_HEAD_BYTES` characters is kept as it is. A
    longer one becomes ``{"sha256", "length", "head"}`` so the full text can
    still be matched against the job record that stores it. With *digest*, a
    string of any length becomes that summary, and its head is at most half
    of the text, so the value is never stored in full.

    Args:
        value: The argument value.
        digest: Whether the value is a declared prompt that is never kept in
            full (see :data:`DIGESTED_ARGUMENTS`).

    Returns:
        The value to record.
    """
    if not isinstance(value, str) or not (digest or len(value) > ARGUMENT_HEAD_BYTES):
        return value
    head = min(ARGUMENT_HEAD_BYTES, len(value) // 2) if digest else ARGUMENT_HEAD_BYTES
    return {
        "sha256": hashlib.sha256(value.encode("utf-8")).hexdigest(),
        "length": len(value),
        "head": value[:head],
    }


def recorded_arguments(tool: str, arguments: dict) -> dict:
    """Return the arguments of a call as they are written to the log.

    Args:
        tool: The tool name, which selects the declared redactions.
        arguments: The call's keyword arguments.

    Returns:
        A new dict; the input is not modified.
    """
    redacted = REDACTED_ARGUMENTS.get(tool, ())
    digested = DIGESTED_ARGUMENTS.get(tool, ())
    return {name: ("<redacted>" if name in redacted
                   else summarize_argument(value, name in digested))
            for name, value in arguments.items()}


def classify_result(result) -> tuple:
    """Classify a tool's return value as an outcome.

    Args:
        result: What the tool returned.

    Returns:
        ``(outcome, code)``: ``("ok", None)``, ``("refused", <code>)`` when the
        result is a failure carrying a ``refusal`` code, or ``("error", None)``
        for any other failure.
    """
    if isinstance(result, dict) and result.get("ok") is False:
        code = result.get("refusal")
        if code:
            return "refused", str(code)
        if result.get("rate_limited"):
            return "refused", "rate-limited"
        return "error", None
    return "ok", None


def created_ids(result) -> dict:
    """Return the ids a successful tool result says it created.

    Args:
        result: What the tool returned.

    Returns:
        A dict mapping a kind (``job``, ``task``, ``workstream``, ``memory``,
        ``artifact``) to the created id; empty when none.
    """
    if not isinstance(result, dict) or result.get("ok") is False:
        return {}
    ids = {}
    job_id = result.get("jobId") or result.get("job_id")
    if isinstance(job_id, str) and job_id:
        ids["job"] = job_id
    if result.get("workstreamCreated") or result.get("created_workstream"):
        ws = result.get("created_workstream") or result.get("workstreamId")
        if ws:
            ids["workstream"] = ws
    for kind in ("task", "artifact"):
        record = result.get(kind)
        if isinstance(record, dict) and record.get("id"):
            ids[kind] = record["id"]
    if isinstance(result.get("id"), str) and result.get("namespace"):
        ids["memory"] = result["id"]
    return ids


# Id-valued arguments whose names do not end in ``_id`` or ``_ids``.
_ID_ARGUMENTS = ("blocked_by",)


def _is_id_value(value) -> bool:
    """Report whether *value* is a non-empty id: a string, or an integer such
    as a GitHub run or comment id (a bool is not an id)."""
    if isinstance(value, bool):
        return False
    return (isinstance(value, str) and bool(value.strip())) or isinstance(value, int)


def read_ids(arguments: dict) -> dict:
    """Return the id-valued arguments of a call: every argument whose name ends
    in ``_id`` or ``_ids``, or is listed in :data:`_ID_ARGUMENTS`, and whose
    value is a non-empty string, an integer, or a list of those.

    Args:
        arguments: The call's keyword arguments.

    Returns:
        A dict of argument name to value; a list keeps only its id entries and
        is left out when none remain. Integer ids of ``0``, which tools use to
        mean "not given", are left out.
    """
    ids = {}
    for name, value in arguments.items():
        if not (name.endswith("_id") or name.endswith("_ids") or name in _ID_ARGUMENTS):
            continue
        if isinstance(value, (list, tuple)):
            entries = [v for v in value if _is_id_value(v) and v != 0]
            if entries:
                ids[name] = entries
        elif _is_id_value(value) and value != 0:
            ids[name] = value
    return ids


def _caller() -> dict:
    """Describe the caller of the in-flight tool call.

    Every part is best-effort: outside a request (a test calling the wrapper
    directly) only the token label is known.
    """
    import auth  # deferred: auth is loaded by server before any tool runs
    caller = {"label": auth._get_token_label()}
    try:
        import server as _s  # deferred to avoid a circular import
        request = _s.mcp.get_context().request_context.request
    except Exception:
        request = None
    if request is not None:
        try:
            session = request.headers.get("mcp-session-id")
            if session:
                caller["session_id"] = session
            if request.client:
                caller["address"] = request.client.host
        except Exception:
            pass
    return caller


def _job_ids(arguments: dict, created: dict) -> list:
    """Return the job ids a call touched: the ``job_id``/``job_ids`` it named
    (a comma-separated string or a list of strings) and the job it created.
    An integer ``job_id`` is a GitHub Actions job, not a FlowTree job, and is
    left out."""
    ids = []
    for name in ("job_id", "job_ids"):
        value = arguments.get(name)
        if isinstance(value, str):
            value = value.split(",")
        if isinstance(value, (list, tuple)):
            ids.extend(v.strip() for v in value if isinstance(v, str) and v.strip())
    if created.get("job"):
        ids.append(created["job"])
    return ids


def record_call(tool: str, arguments: dict, started: float, result=None,
                exception: Optional[BaseException] = None) -> dict:
    """Build and append the record of one finished tool call.

    Args:
        tool: The tool name.
        arguments: The call's keyword arguments.
        started: ``time.time()`` when the call began.
        result: The value the tool returned, when it returned.
        exception: The exception the tool raised, when it raised.

    Returns:
        The record that was appended.
    """
    ended = time.time()
    if exception is not None:
        if isinstance(exception, PermissionError):
            outcome, code = "refused", "permission"
        else:
            outcome, code = "error", None
    else:
        outcome, code = classify_result(result)
    created = created_ids(result)
    record = {
        "event": "tool-call",
        "ts_start": datetime.fromtimestamp(started, timezone.utc).isoformat(),
        "ts_end": datetime.fromtimestamp(ended, timezone.utc).isoformat(),
        "latency_ms": int((ended - started) * 1000),
        "caller": _caller(),
        "tool": tool,
        "arguments": recorded_arguments(tool, arguments),
        "outcome": outcome,
        "ids_created": created,
        "ids_read": read_ids(arguments),
        "job_ids_affected": _job_ids(arguments, created),
    }
    if code:
        record["code"] = code
    if outcome != "ok":
        message = str(exception) if exception is not None else (
            result.get("error") if isinstance(result, dict) else None)
        if message:
            record["message"] = summarize_argument(str(message))
    append(record)
    return record


def record_rate_limited(caller: dict, retry_after: int, limit_per_minute: int,
                        refusals: int = 1) -> dict:
    """Append the record of requests the HTTP rate limiter refused.

    The limiter answers before the request body is read, so the tool and its
    arguments are unknown: ``tool`` is None and ``arguments`` is empty. The
    record is otherwise an ordinary ``tool-call`` record with outcome
    ``refused`` and code ``rate-limited``, so ``action_log_query`` returns it
    beside the refusals tools report themselves.

    Args:
        caller: The caller as the limiter knows it (``label``, ``session_id``,
            ``address`` and ``rate_limit_key``, each when known).
        retry_after: The seconds the caller was told to wait.
        limit_per_minute: The per-caller limit that was exceeded.
        refusals: How many refused requests this record accounts for: this
            one and those the limiter refused without a record since the
            caller's previous one.

    Returns:
        The record that was appended.
    """
    now = _now()
    record = {
        "event": "tool-call",
        "ts_start": now,
        "ts_end": now,
        "latency_ms": 0,
        "caller": caller,
        "tool": None,
        "arguments": {},
        "outcome": "refused",
        "code": "rate-limited",
        "message": f"Rate limit exceeded ({limit_per_minute} requests a minute); "
                   f"retry after {retry_after}s.",
        "refusals": refusals,
        "ids_created": {},
        "ids_read": {},
        "job_ids_affected": [],
    }
    append(record)
    return record


def logged(fn: Callable, tool: str) -> Callable:
    """Wrap a tool function so that every call is recorded.

    The wrapper keeps the function's signature, annotations and docstring
    (``functools.wraps``), which is what FastMCP reads to build the tool's
    schema, so wrapping does not change what clients see.

    Args:
        fn: The tool function, synchronous or asynchronous.
        tool: The name the tool is registered under.

    Returns:
        The wrapping function, marked as logged.
    """
    if inspect.iscoroutinefunction(fn):
        @functools.wraps(fn)
        async def async_wrapper(*args, **kwargs):
            started = time.time()
            try:
                result = await fn(*args, **kwargs)
            except BaseException as e:
                record_call(tool, kwargs, started, exception=e)
                raise
            record_call(tool, kwargs, started, result=result)
            return result
        setattr(async_wrapper, _LOGGED_MARKER, True)
        return async_wrapper

    @functools.wraps(fn)
    def wrapper(*args, **kwargs):
        started = time.time()
        try:
            result = fn(*args, **kwargs)
        except BaseException as e:
            record_call(tool, kwargs, started, exception=e)
            raise
        record_call(tool, kwargs, started, result=result)
        return result
    setattr(wrapper, _LOGGED_MARKER, True)
    return wrapper


def install(server_mcp) -> None:
    """Make every tool registered on ``server_mcp`` from now on recorded.

    Replaces the instance's ``add_tool`` (which its ``tool()`` decorator calls)
    with one that registers the :func:`logged` wrapper instead of the bare
    function. The decorator still returns the bare function to the module that
    defines it, so direct in-process calls (the unit tests) are unaffected.

    Args:
        server_mcp: The FastMCP instance.
    """
    original = server_mcp.add_tool

    def add_tool(fn, name=None, *args, **kwargs):
        return original(logged(fn, name or fn.__name__), name, *args, **kwargs)

    server_mcp.add_tool = add_tool


def record_server_start() -> None:
    """Append the ``server-start`` record that marks a (re)start in the log.

    Called by the startup routine once it has decided to serve, so the time
    between the last record before it and this one is a visible gap.
    """
    append({"event": "server-start", "ts_start": _now(), "pid": os.getpid()})


def unlogged_tools(registered: dict) -> list:
    """Return the names of registered tools whose function is not wrapped.

    Args:
        registered: The tool registry, a mapping of name to FastMCP ``Tool``.

    Returns:
        Sorted tool names; empty when every tool is recorded.
    """
    return sorted(name for name, tool in registered.items()
                  if not getattr(getattr(tool, "fn", None), _LOGGED_MARKER, False))


def _parse_ts(value: str) -> Optional[datetime]:
    """Parse an ISO-8601 timestamp, or return None when it is not one."""
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except (AttributeError, ValueError):
        return None
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed


def matches(record: dict, caller: str = "", tool: str = "", since: str = "",
            until: str = "", outcome: str = "", job_id: str = "") -> bool:
    """Report whether a record passes the given filters (empty means any).

    Args:
        record: A log record.
        caller: Substring of the caller's label or session id.
        tool: Exact tool name.
        since: ISO-8601 lower bound on ``ts_start``.
        until: ISO-8601 upper bound on ``ts_start``.
        outcome: ``ok``, ``refused`` or ``error``.
        job_id: A job id the call affected.

    Returns:
        True when every given filter holds.
    """
    if tool and record.get("tool") != tool:
        return False
    if outcome and record.get("outcome") != outcome:
        return False
    if caller:
        who = record.get("caller") or {}
        if caller not in (who.get("label") or "") and caller != who.get("session_id"):
            return False
    if job_id and job_id not in (record.get("job_ids_affected") or []):
        return False
    ts = _parse_ts(record.get("ts_start") or "")
    for bound, later in ((since, True), (until, False)):
        if not bound:
            continue
        limit = _parse_ts(bound)
        if limit is None or ts is None:
            return False
        if (later and ts < limit) or (not later and ts > limit):
            return False
    return True


def _read(event: str, keep: Callable[[dict], bool]) -> list:
    """Return every record of *event* in the log that *keep* accepts, oldest
    first; empty when the log does not exist yet."""
    path = log_path()
    if not os.path.exists(path):
        return []
    found = []
    with _lock:
        with open(path, encoding="utf-8") as handle:
            for line in handle:
                try:
                    record = json.loads(line)
                except json.JSONDecodeError:
                    continue
                if record.get("event") == event and keep(record):
                    found.append(record)
    return found


def query(limit: int = 100, **filters) -> list:
    """Return the most recent records that pass the filters, newest last.

    Args:
        limit: The most records to return.
        **filters: The filters of :func:`matches`.

    Returns:
        A list of records; empty when the log does not exist yet.
    """
    found = _read("tool-call", lambda record: matches(record, **filters))
    return found[-limit:] if limit > 0 else found


def write_gaps(since: str = "", until: str = "") -> list:
    """Return the ``write-gap`` records whose loss overlaps *since*..*until*.

    Each one says how many tool-call records were lost and over what span
    (from its ``first`` failure to the ``ts_start`` it was written at), so a
    query over a window that span overlaps is known to be incomplete.

    Args:
        since: ISO-8601 time; only gaps marked at or after it.
        until: ISO-8601 time; only gaps marked at or before it.

    Returns:
        The gap records, oldest first.
    """
    return _read("write-gap", lambda record: (
        matches(record, since=since) and matches(dict(record, ts_start=record.get("first")),
                                                 until=until)))
