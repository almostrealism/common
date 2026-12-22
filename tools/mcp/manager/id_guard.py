"""
Validation of the ids a caller hands to ar-manager.

An id written from memory instead of copied from a tool result is the failure
this guards against: a tracker task linked to a workstream that does not
exist, or a job prompt naming a task id whose first eight characters are real
and whose remainder was invented. Both were accepted because nothing checked
them. :func:`require_existing` checks one id against the record it names, and
:func:`prompt_id_refusal` finds the ids a prompt names next to the words
``task``, ``job`` or ``workstream`` and checks each of them.

Every check is a refusal or nothing. A prompt is never rewritten: a prefix is
refused with the full id it would expand to, so the submitter copies it.

Helpers are reached as ``server.<name>`` so the tests' patches on the server
module apply here too.
"""

import re
from typing import Optional

import server

# A complete UUID, the form every task, job and workstream id takes.
_UUID = re.compile(
    r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", re.IGNORECASE)

# An id written in a prompt next to the kind of record it names: the word,
# optionally "id", then a run starting with eight hex digits. Scanning only
# beside those words keeps short git SHAs (a hash after "commit") out of it.
_PROMPT_REFERENCE = re.compile(
    r"\b(task|job|workstream)s?(?:[\s_-]+(?:id|uuid))?[\s:#=`'\"(]*"
    r"([0-9a-f]{8}(?:-[0-9a-f]{1,12}){0,4})(?![0-9a-z])",
    re.IGNORECASE)

# The most prompt references a submission may carry. Each one is looked up, so
# a prompt naming more is refused whole rather than checked in part.
_MAX_PROMPT_REFERENCES = 20

_COPY_HINT = "copy ids from a tool result (tracker_list_tasks, workstream_list, " \
             "workstream_get_job) rather than writing them from memory"


def is_uuid(value: str) -> bool:
    """Report whether *value* is a complete UUID."""
    return bool(_UUID.fullmatch(value or ""))


def _refusal(kind: str, value: str, reason: str, matches=None) -> dict:
    """Build the refusal for an id that does not name exactly one record.

    Args:
        kind: The kind of record (``workstream``, ``task``, ``job``).
        value: The id as the caller wrote it.
        reason: Why it was refused.
        matches: Real ids that share its prefix, when any are known.

    Returns:
        A failure dict carrying the ``unknown-id`` refusal code.
    """
    message = f"{reason}; {_COPY_HINT}."
    if matches:
        message += f" Real {kind} ids sharing its prefix: {', '.join(matches)}."
    result = {"ok": False, "refusal": "unknown-id", "error": message,
              "kind": kind, "id": value}
    if matches:
        result["matches"] = list(matches)
    return result


def _unverifiable(kind: str, value: str, detail: str) -> dict:
    """Build the refusal for an id whose record could not be read."""
    return {"ok": False, "refusal": "unverifiable-id", "kind": kind, "id": value,
            "error": f"could not verify {kind} id {value} ({detail}); retry later"}


def _not_found(result) -> bool:
    """Report whether a controller or tracker response says "not found"."""
    return isinstance(result, dict) and "not found" in str(result.get("error", "")).lower()


def _workstream_ids() -> Optional[list]:
    """Return the ids of the workstreams the caller may see, or None when the
    controller could not be read."""
    listing = server._controller_get("/api/workstreams?includeArchived=true")
    if not isinstance(listing, list):
        return None
    scoped = bool(server._get_workspace_scopes())
    return [ws.get("workstreamId") for ws in listing
            if isinstance(ws, dict) and ws.get("workstreamId")
            and (not scoped or server._is_workspace_allowed(
                ws.get("workspaceId") or ws.get("slackWorkspaceId")))]


def _check_workstream(value: str) -> Optional[dict]:
    """Check a workstream id against the controller's list (see
    :func:`require_existing`). The exact lookup is ``server._find_workstream``,
    which applies the caller's workspace scope; the full list is read only to
    describe an id that did not resolve."""
    if server._find_workstream(value):
        return None
    ids = _workstream_ids()
    if ids is None:
        return _unverifiable("workstream", value, "the controller's workstream list "
                                                  "could not be read")
    if value in ids:
        return None
    lowered = value.lower()
    prefixed = sorted(i for i in ids if i.lower().startswith(lowered))
    if prefixed:
        return _refusal("workstream", value, f"{value} is a prefix, not a workstream "
                                             "id", prefixed[:10])
    near = sorted(i for i in ids if i[:8].lower() == lowered[:8])
    return _refusal("workstream", value, f"unknown workstream id {value}", near[:10])


def _task_visible(task) -> bool:
    """Report whether the caller's workspace scope lets it see *task*, a
    tracker task record (see ``server._require_tracker_record_in_scope``)."""
    try:
        server._require_tracker_record_in_scope(task, "task")
    except PermissionError:
        return False
    return True


def _visible_task_ids(ids) -> list:
    """Return the ids in *ids* naming tasks the caller may see.

    The tracker resolves prefixes across every workspace, so a match it
    reports may belong to a workspace outside the caller's scope. A caller
    not limited to a workspace sees every id unchanged; for a limited caller
    each id is read back and kept only when its task is in scope, so a
    refusal never discloses another workspace's task id.
    """
    ids = [i for i in (ids or []) if i]
    if not server._get_workspace_scopes():
        return ids
    visible = []
    for task_id in ids:
        answer = server._tracker_get(f"/v1/tasks/{task_id}")
        task = answer.get("task") if isinstance(answer, dict) and answer.get("ok") else None
        if isinstance(task, dict) and task.get("id") == task_id and _task_visible(task):
            visible.append(task_id)
    return visible


def _check_task(value: str) -> Optional[dict]:
    """Check a task id against the tracker (see :func:`require_existing`).

    A task outside the caller's workspace scope is reported exactly as an
    unknown id is, and only in-scope ids are offered as matches, so a
    workspace-limited caller cannot learn another workspace's task id by
    submitting a prefix of it."""
    result = server._tracker_get(f"/v1/tasks/{value}")
    if isinstance(result, dict) and result.get("ok"):
        task = result.get("task") or {}
        if not _task_visible(task):
            return _refusal("task", value, f"unknown task id {value}")
        if task.get("id") == value:
            return None
        return _refusal("task", value, f"{value} is a prefix, not a task id",
                        [task.get("id")])
    if isinstance(result, dict) and result.get("refusal") == "ambiguous-prefix":
        matches = _visible_task_ids(result.get("matches"))
        if len(matches) == 1:
            return _refusal("task", value, f"{value} is a prefix, not a task id", matches)
        if not matches:
            return _refusal("task", value, f"unknown task id {value}")
        return _refusal("task", value, f"{value} is an ambiguous prefix", matches)
    if not _not_found(result):
        return _unverifiable("task", value, (result or {}).get("error", "no answer"))
    near = []
    if len(value) > 8:
        nearby = server._tracker_get(f"/v1/tasks/{value[:8]}")
        if isinstance(nearby, dict) and nearby.get("ok"):
            near = [(nearby.get("task") or {}).get("id")]
        elif isinstance(nearby, dict):
            near = nearby.get("matches") or []
    return _refusal("task", value, f"unknown task id {value}", _visible_task_ids(near))


def _check_job(value: str) -> Optional[dict]:
    """Check a job id against the controller (see :func:`require_existing`).

    Only a job record whose ``jobId`` is *value* accepts the id. Any other
    answer, such as an empty body or an error without "not found", is refused
    as unverifiable rather than taken as proof the job exists."""
    if not is_uuid(value):
        return _refusal("job", value, f"{value} is not a complete job id (jobs cannot "
                                      "be looked up by prefix)")
    result = server._controller_get(f"/api/jobs/{value}")
    if _not_found(result):
        return _refusal("job", value, f"unknown job id {value}")
    if isinstance(result, dict) and str(result.get("jobId", "")).lower() == value.lower():
        return None
    detail = result.get("error") if isinstance(result, dict) else None
    return _unverifiable("job", value, detail or "the controller returned no job record")


_CHECKS = {
    "workstream": _check_workstream,
    "task": _check_task,
    "job": _check_job,
}


def require_existing(kind: str, value: str) -> Optional[dict]:
    """Check that *value* is the complete id of a real record of *kind*.

    A prefix is refused even when it names one record, with that record's id
    in the refusal, so the caller copies the full id rather than relying on
    an expansion it never saw. An id whose record cannot be read because the
    controller or tracker did not answer is refused as unverifiable: the id
    may be wrong, and nothing would catch it later.

    Args:
        kind: ``workstream``, ``task`` or ``job``.
        value: The id as the caller passed it.

    Returns:
        None when the id names a real record, else a failure dict with the
        refusal code ``unknown-id`` (or ``unverifiable-id``) and an error
        naming the id and, when known, the real ids that share its prefix.

    Raises:
        ValueError: *kind* is not one of the supported kinds.
    """
    if kind not in _CHECKS:
        raise ValueError(f"unsupported id kind: {kind}")
    return _CHECKS[kind](value.strip())


def prompt_references(prompt: str) -> list:
    """Return the ``(kind, id)`` pairs a prompt names next to a kind word.

    Args:
        prompt: The prompt text.

    Returns:
        Every distinct pair, in order of appearance, with the kind lower-cased.
        The list is never truncated: :func:`prompt_id_refusal` refuses a
        prompt naming more than :data:`_MAX_PROMPT_REFERENCES` of them.
    """
    found = []
    for match in _PROMPT_REFERENCE.finditer(prompt or ""):
        pair = (match.group(1).lower(), match.group(2))
        if pair not in found:
            found.append(pair)
    return found


def prompt_id_refusal(prompt: str) -> Optional[dict]:
    """Refuse a prompt that names a task, job or workstream id that is not real.

    Every id written beside one of those words must be the complete id of a
    real record of that kind. A prefix is refused with the full id it
    expands to (the prompt is not rewritten for the caller), and an invented
    completion of a real prefix is refused with the real id sharing that
    prefix. A prompt naming more than :data:`_MAX_PROMPT_REFERENCES` ids is
    refused before any lookup, since checking only some of them would let an
    invented id through behind the others.

    Args:
        prompt: The job prompt.

    Returns:
        None when every referenced id resolves, else a failure dict with the
        refusal code ``unknown-id`` listing each problem under ``problems``,
        or ``too-many-ids`` when the prompt names more ids than are checked.
    """
    references = prompt_references(prompt)
    if len(references) > _MAX_PROMPT_REFERENCES:
        return {
            "ok": False,
            "refusal": "too-many-ids",
            "count": len(references),
            "limit": _MAX_PROMPT_REFERENCES,
            "error": (f"The prompt names {len(references)} task, job or workstream ids; "
                      f"at most {_MAX_PROMPT_REFERENCES} are checked per submission. "
                      "Name fewer records, or split the work into several jobs."),
        }
    problems = []
    for kind, value in references:
        refusal = require_existing(kind, value)
        if refusal:
            problems.append(refusal)
    if not problems:
        return None
    lines = [f"  - {p['error']}" for p in problems]
    code = "unknown-id" if any(p["refusal"] == "unknown-id" for p in problems) \
        else "unverifiable-id"
    return {
        "ok": False,
        "refusal": code,
        "error": ("The prompt names ids that do not resolve to real records. A job "
                  "acting on an invented id fails or acts on the wrong record.\n"
                  + "\n".join(lines)
                  + "\nReplace each with the complete id, copied from a tool result."),
        "problems": problems,
    }
