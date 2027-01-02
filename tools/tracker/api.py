"""HTTP REST API for ar-tracker.

Provides Starlette routes for CRUD on projects, releases, and tasks,
plus full-text search and bulk import.
"""

import json
import re
import logging
from typing import Optional

from starlette.applications import Starlette
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route

from store import (
    ARTIFACT_TYPES,
    CLOSE_OUT_OUTCOMES,
    FOLLOW_UP_SOURCE_PREFIX,
    GOAL_SOURCE_PREFIX,
    UNSET,
    PreconditionFailed,
    ReadySlotTaken,
    is_timestamp,
)

log = logging.getLogger(__name__)

# Allowed status values
_VALID_STATUSES = {"open", "closed"}

# Allowed stage values; the database CHECK constraint mirrors this set.
_VALID_STAGES = {"backlog", "ready", "declined"}

# Allowed artifact types; the database CHECK constraint mirrors this set.
_VALID_ARTIFACT_TYPES = set(ARTIFACT_TYPES)

# Allowed task provenance: a person, or a task an agent derived from a named
# goal document ("goals:<document>"). The database CHECK constraint mirrors
# this, so a value that never reaches the API cannot be persisted either.
_PERSON_SOURCE = "person"


def _valid_source(value: object) -> bool:
    """Return True when *value* is a recognised task provenance.

    A source is the literal ``person``, ``goals:<document>`` naming a non-empty
    document, or ``follow-up:<...>`` naming a non-empty filing job. A bare
    prefix and free-form strings are rejected. This mirrors the database CHECK
    constraint (see ``migrate._SCHEMA_V3`` and ``migrate._SCHEMA_V4``).
    """
    if not isinstance(value, str):
        return False
    source = value.strip()
    if source == _PERSON_SOURCE:
        return True
    return any(source.startswith(prefix) and len(source) > len(prefix)
               for prefix in (GOAL_SOURCE_PREFIX, FOLLOW_UP_SOURCE_PREFIX))

# Priority is a signed integer; database CHECK constraint mirrors this range.
_MIN_PRIORITY = -2
_MAX_PRIORITY = 2

# Optional free-text and foreign-key task fields. Each accepts a string or
# null; any other JSON type (a number, boolean, list or object) is refused
# with a 400 before it reaches the store, where create_task and update_task
# bind it straight to sqlite and a list or dict raises sqlite3.ProgrammingError
# — turning ordinary client input into a 500.
_NULLABLE_TEXT_FIELDS = ("description", "project_id", "release_id", "workstream_id")


def _validate_priority(value: object) -> tuple:
    """Coerce and range-check a priority value from a request body.

    Args:
        value: Raw value from the JSON body (int, str, or None).

    Returns:
        A (priority_int, error_response) tuple. On success ``error_response``
        is None. On failure ``priority_int`` is None and ``error_response``
        is a 400 JSONResponse ready to return.
    """
    if isinstance(value, bool):
        return None, JSONResponse(
            {"ok": False, "error": "priority must be an integer in [-2, 2]"},
            status_code=400,
        )
    try:
        priority = int(value)
    except (TypeError, ValueError):
        return None, JSONResponse(
            {"ok": False, "error": "priority must be an integer in [-2, 2]"},
            status_code=400,
        )
    if priority < _MIN_PRIORITY or priority > _MAX_PRIORITY:
        return None, JSONResponse(
            {"ok": False, "error": "priority must be an integer in [-2, 2]"},
            status_code=400,
        )
    return priority, None


def _one_of(value: object, allowed: set) -> bool:
    """Return True when *value* is a string in *allowed*.

    JSON can carry a list or an object where a string is expected, and those
    are unhashable, so a bare ``value in allowed`` raises ``TypeError`` (a 500)
    instead of reporting the invalid value.
    """
    return isinstance(value, str) and value in allowed


def _text_field(body, key: str) -> Optional[str]:
    """Return the string at ``body[key]`` with surrounding whitespace removed.

    An absent or null field reads as the empty string. A field holding any
    other JSON type (a number, list or object) returns None, so the caller
    refuses it with a 400 rather than failing on ``.strip()`` with a 500.
    """
    value = body.get(key)
    if value is None:
        return ""
    if not isinstance(value, str):
        return None
    return value.strip()


def _workspace_ids(params) -> Optional[list]:
    """Return the workspaces a list request is limited to, or None for no limit.

    The ``workspace_id`` query parameter holds one or more comma-separated
    workspace ids. A parameter that is present but names none limits the
    request to nothing rather than lifting the limit, so a caller that meant
    to restrict a query can never widen it by sending an empty value.
    """
    if "workspace_id" not in params:
        return None
    return [w.strip() for w in params.get("workspace_id", "").split(",") if w.strip()]


# Every project is owned by a workspace. The column is nullable only because
# projects created before workspaces existed have none until a person assigns
# one; nothing written through the API may create or restore that state.
_WORKSPACE_REQUIRED = "workspace_id is required: every project is owned by a workspace"

# A task id prefix GET /v1/tasks/{id} resolves when no task has that exact id:
# the leading hex digits of a UUID (at least 6, the dashes kept), as a listing
# shows them. A unique match is returned; several are refused as ambiguous.
_ID_PREFIX = re.compile(r"[0-9a-fA-F]{6,8}(?:-[0-9a-fA-F]{0,12}){0,4}")

# The most ids an ambiguous prefix refusal lists.
_PREFIX_MATCH_LIMIT = 10


def _bad_request(message: str) -> JSONResponse:
    """Return a 400 response carrying *message*."""
    return JSONResponse({"ok": False, "error": message}, status_code=400)


def _task_field_error(store, body: dict, task_id: Optional[str] = None,
                      pending_ids: frozenset = frozenset()) -> Optional[str]:
    """Check the stage, source, blocked_by and optional text/id fields of a task body.

    Only fields present in *body* are checked. The optional free-text and
    foreign-key fields (see :data:`_NULLABLE_TEXT_FIELDS`) must each be a string
    or null.

    Args:
        store: The TrackerStore, used to confirm blocking tasks exist.
        body: The parsed JSON body.
        task_id: The task being updated, or None when creating one.
        pending_ids: Ids of tasks written by the same request, which a
            blocker may name even though they are not stored yet.

    Returns:
        A message describing the first problem, or None when the fields are
        valid.
    """
    if "stage" in body and not _one_of(body["stage"], _VALID_STAGES):
        return f"stage must be one of: {sorted(_VALID_STAGES)}"
    if "source" in body and not _valid_source(body["source"]):
        return "source must be 'person', 'goals:<document>' or 'follow-up:<...>'"
    for key in _NULLABLE_TEXT_FIELDS:
        if key in body and body[key] is not None and not isinstance(body[key], str):
            return f"{key} must be a string or null"
    if "blocked_by" in body:
        blockers = body["blocked_by"]
        if blockers is None:
            return None
        if not isinstance(blockers, list) or not all(isinstance(b, str) for b in blockers):
            return "blocked_by must be a list of task ids"
        for blocker in blockers:
            if blocker == task_id:
                return "a task cannot block itself"
            if blocker not in pending_ids and not store.get_task(blocker):
                return f"blocked_by names an unknown task: {blocker}"
    return None


def _possible_duplicates(store, body: dict, project_id: str, title: str,
                         source: str) -> tuple:
    """Find the open tasks an agent's new task may duplicate, and decide
    whether they hold up its creation.

    Every open task of the project whose title closely matches *title* (see
    :meth:`TrackerStore.similar_open_tasks`) holds up the creation until the
    caller confirms the new task is distinct from it, by naming it in the
    body's ``not_duplicate_of`` list. Two kinds of match never hold it up: a
    task the caller named there, and, for a task derived from a goal document,
    an earlier task of the same document whose title is not the same, since
    that is another item of the same plan.

    Returns:
        ``(error, similar)``: a response to return instead of creating the
        task (a 400 for a malformed ``not_duplicate_of``, a 409 naming the
        matches to confirm), or None; and every match, which a created task's
        response reports as ``similar_tasks``.
    """
    confirmed = body.get("not_duplicate_of") or []
    if not isinstance(confirmed, list) or not all(isinstance(i, str) for i in confirmed):
        return _bad_request("not_duplicate_of must be a list of task ids"), []
    similar = store.similar_open_tasks(project_id, title, source)
    blocking = [
        match for match in similar
        if match["id"] not in confirmed
        and not (source.startswith(GOAL_SOURCE_PREFIX) and match["source"] == source
                 and match["similarity"] < 1.0)
    ]
    if not blocking:
        return None, similar
    own = sum(1 for match in blocking if match["same_workstream"])
    return JSONResponse({
        "ok": False,
        "error": (
            f"Not created: {len(blocking)} open task(s) of this project have closely matching "
            f"titles ({own} filed from your own workstream). If one of them already covers "
            "this work, add what you found to it as an artifact instead. If the new task is "
            "distinct from every one of them, repeat the call with not_duplicate_of naming "
            "their ids."),
        "possible_duplicates": blocking,
        "not_duplicate_of": [match["id"] for match in blocking],
    }, status_code=409), similar


def _created(task: dict, similar: list) -> JSONResponse:
    """Return the 201 response for a created *task*, naming the *similar*
    open tasks the caller confirmed it is distinct from, if any."""
    body = {"ok": True, "task": task}
    if similar:
        body["similar_tasks"] = similar
    return JSONResponse(body, status_code=201)


def _conflict(refusal) -> JSONResponse:
    """Return the 409 response for a write the store refused because of the
    task's current state: a :class:`ReadySlotTaken` (the body names the
    workstream and the task holding its ready slot) or a
    :class:`PreconditionFailed` (the body carries the task as it is now).
    Either body says what to do instead."""
    return JSONResponse(refusal.to_response(), status_code=409)


def _preconditions(body: dict):
    """Return ``(preconditions, error)`` for the optional ``expected_status``
    and ``expected_revision`` of an update body, as keyword arguments of
    ``TrackerStore.update_task``. An absent one is UNSET; a malformed one is
    a 400 response."""
    status = body.get("expected_status", UNSET)
    if status is not UNSET and not _one_of(status, _VALID_STATUSES):
        return None, _bad_request(
            f"expected_status must be one of: {sorted(_VALID_STATUSES)}")
    revision = body.get("expected_revision", UNSET)
    if revision is not UNSET and (isinstance(revision, bool)
                                  or not isinstance(revision, int) or revision < 0):
        return None, _bad_request("expected_revision must be a non-negative integer")
    return {"expected_status": status, "expected_revision": revision}, None


def create_http_app(store, auth_token: Optional[str] = None,
                    incident_store=None) -> Starlette:
    """Create the Starlette application for ar-tracker.

    Args:
        store: A TrackerStore instance.
        auth_token: Optional bearer token. If None, the API is open.
        incident_store: Optional IncidentStore; when given, the incident
            routes of :mod:`incident_api` are served beside the tracker's.

    Returns:
        A Starlette application.
    """

    async def _check_auth(request: Request) -> Optional[JSONResponse]:
        if not auth_token:
            return None
        header = request.headers.get("authorization", "")
        if header.startswith("Bearer ") and header[7:].strip() == auth_token:
            return None
        return JSONResponse(
            {"ok": False, "error": "Unauthorized: valid Bearer token required"},
            status_code=401,
            headers={"WWW-Authenticate": 'Bearer realm="ar-tracker"'},
        )

    async def _json_body(request: Request):
        # Every endpoint reads named fields, so a well-formed body that is not
        # a JSON object ([] or null) is refused here rather than failing with
        # an AttributeError (500) at the first body.get(...).
        try:
            body = await request.json()
        except (json.JSONDecodeError, ValueError):
            return None, _bad_request("Invalid JSON body")
        if not isinstance(body, dict):
            return None, _bad_request("JSON body must be an object")
        return body, None

    # ------------------------------------------------------------------
    # Health
    # ------------------------------------------------------------------

    async def health(request: Request) -> JSONResponse:
        """GET /api/health"""
        return JSONResponse({
            "ok": True,
            "counts": store.counts(),
        })

    # ------------------------------------------------------------------
    # Projects
    # ------------------------------------------------------------------

    async def list_projects(request: Request) -> JSONResponse:
        """GET /v1/projects[?workspace_id=<id>[,<id>...]]"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        return JSONResponse({"ok": True, "projects": store.list_projects(
            workspace_ids=_workspace_ids(request.query_params))})

    async def create_project(request: Request) -> JSONResponse:
        """POST /v1/projects"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        name = _text_field(body, "name")
        if not name:
            return JSONResponse(
                {"ok": False, "error": "name is required"}, status_code=400
            )
        workspace_id = _text_field(body, "workspace_id")
        if not workspace_id:
            return _bad_request(_WORKSPACE_REQUIRED)
        project = store.create_project(name, workspace_id)
        return JSONResponse({"ok": True, "project": project}, status_code=201)

    async def get_project(request: Request) -> JSONResponse:
        """GET /v1/projects/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        project = store.get_project(request.path_params["id"])
        if not project:
            return JSONResponse(
                {"ok": False, "error": "Project not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "project": project})

    async def update_project(request: Request) -> JSONResponse:
        """PUT /v1/projects/{id}

        Body: ``{"name", "workspace_id"}``, each optional; an absent field is
        left unchanged. A project's workspace can be changed but never
        cleared.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        name: object = UNSET
        if "name" in body:
            name = _text_field(body, "name")
            if not name:
                return JSONResponse(
                    {"ok": False, "error": "name cannot be empty"}, status_code=400
                )
        workspace_id: object = UNSET
        if "workspace_id" in body:
            workspace_id = _text_field(body, "workspace_id")
            if not workspace_id:
                return _bad_request(_WORKSPACE_REQUIRED)
        project = store.update_project(request.path_params["id"], name, workspace_id)
        if not project:
            return JSONResponse(
                {"ok": False, "error": "Project not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "project": project})

    async def delete_project(request: Request) -> JSONResponse:
        """DELETE /v1/projects/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        deleted = store.delete_project(request.path_params["id"])
        if not deleted:
            return JSONResponse(
                {"ok": False, "error": "Project not found"}, status_code=404
            )
        return JSONResponse({"ok": True})

    # ------------------------------------------------------------------
    # Releases
    # ------------------------------------------------------------------

    async def list_releases(request: Request) -> JSONResponse:
        """GET /v1/releases[?project_id=<id>][&workspace_id=<id>[,<id>...]]"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        project_id = request.query_params.get("project_id")
        return JSONResponse({"ok": True, "releases": store.list_releases(
            project_id, workspace_ids=_workspace_ids(request.query_params))})

    async def create_release(request: Request) -> JSONResponse:
        """POST /v1/releases"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        name = _text_field(body, "name")
        if not name:
            return JSONResponse(
                {"ok": False, "error": "name is required"}, status_code=400
            )
        release = store.create_release(name, body.get("project_id") or None)
        return JSONResponse({"ok": True, "release": release}, status_code=201)

    async def get_release(request: Request) -> JSONResponse:
        """GET /v1/releases/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        release = store.get_release(request.path_params["id"])
        if not release:
            return JSONResponse(
                {"ok": False, "error": "Release not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "release": release})

    async def update_release(request: Request) -> JSONResponse:
        """PUT /v1/releases/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        # Validate name: if provided it must be non-empty after stripping.
        if "name" in body:
            name_raw = body["name"]
            if not isinstance(name_raw, str) or not name_raw.strip():
                return JSONResponse(
                    {"ok": False, "error": "name cannot be empty"}, status_code=400
                )
            name = name_raw.strip()
        else:
            name = UNSET
        # project_id: absent → leave unchanged; null → clear; non-empty string → set.
        # An explicitly provided empty string is rejected to avoid FK IntegrityError.
        if "project_id" in body:
            pid_raw = body["project_id"]
            if pid_raw is None:
                project_id = None
            elif isinstance(pid_raw, str) and pid_raw.strip():
                project_id = pid_raw
            else:
                return JSONResponse(
                    {"ok": False,
                     "error": "project_id must be a non-empty UUID string or null"},
                    status_code=400,
                )
        else:
            project_id = UNSET
        release = store.update_release(request.path_params["id"], name, project_id)
        if not release:
            return JSONResponse(
                {"ok": False, "error": "Release not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "release": release})

    async def delete_release(request: Request) -> JSONResponse:
        """DELETE /v1/releases/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        deleted = store.delete_release(request.path_params["id"])
        if not deleted:
            return JSONResponse(
                {"ok": False, "error": "Release not found"}, status_code=404
            )
        return JSONResponse({"ok": True})

    # ------------------------------------------------------------------
    # Tasks
    # ------------------------------------------------------------------

    async def list_tasks(request: Request) -> JSONResponse:
        """GET /v1/tasks

        Accepts an optional ``fields`` query parameter:
        - ``full`` (default) — returns all fields including description.
        - ``headlines`` — omits description; use when scanning large backlogs.

        ``workspace_id`` (comma-separated) limits the result to tasks whose
        project one of those workspaces owns.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        qp = request.query_params
        try:
            limit = min(int(qp.get("limit", 50)), 200)
            offset = int(qp.get("offset", 0))
        except ValueError:
            return JSONResponse(
                {"ok": False, "error": "limit and offset must be integers"},
                status_code=400,
            )
        if limit < 0 or offset < 0:
            return JSONResponse(
                {"ok": False, "error": "limit and offset must be non-negative"},
                status_code=400,
            )
        status = qp.get("status")
        if status and status not in _VALID_STATUSES:
            return JSONResponse(
                {"ok": False, "error": f"status must be one of: {sorted(_VALID_STATUSES)}"},
                status_code=400,
            )
        fields = qp.get("fields", "full")
        if fields not in ("full", "headlines"):
            return JSONResponse(
                {"ok": False, "error": "fields must be 'full' or 'headlines'"},
                status_code=400,
            )
        stage = qp.get("stage")
        if stage and stage not in _VALID_STAGES:
            return _bad_request(f"stage must be one of: {sorted(_VALID_STAGES)}")
        result = store.list_tasks(
            stage=stage or None,
            project_id=qp.get("project_id") or None,
            release_id=qp.get("release_id") or None,
            workstream_id=qp.get("workstream_id") or None,
            status=status or None,
            limit=limit,
            offset=offset,
            sort=qp.get("sort", "created_at"),
            order=qp.get("order", "desc"),
            headlines_only=(fields == "headlines"),
            workspace_ids=_workspace_ids(qp),
        )
        return JSONResponse({"ok": True, **result})

    async def create_task(request: Request) -> JSONResponse:
        """POST /v1/tasks"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        title = _text_field(body, "title")
        if not title:
            return JSONResponse(
                {"ok": False, "error": "title is required"}, status_code=400
            )
        status = body.get("status", "open")
        if not _one_of(status, _VALID_STATUSES):
            return JSONResponse(
                {"ok": False, "error": f"status must be one of: {sorted(_VALID_STATUSES)}"},
                status_code=400,
            )
        priority = 0
        if "priority" in body:
            priority, err_resp = _validate_priority(body["priority"])
            if err_resp:
                return err_resp
        field_error = _task_field_error(store, body)
        if field_error:
            return _bad_request(field_error)
        source = (body.get("source") or _PERSON_SOURCE).strip()
        similar = []
        if source != _PERSON_SOURCE and body.get("project_id"):
            refusal, similar = _possible_duplicates(
                store, body, body["project_id"], title, source)
            if refusal:
                return refusal
        try:
            task = store.create_task(
                title=title,
                description=body.get("description") or None,
                status=status,
                priority=priority,
                project_id=body.get("project_id") or None,
                release_id=body.get("release_id") or None,
                workstream_id=body.get("workstream_id") or None,
                stage=body.get("stage") or "backlog",
                source=source,
                blocked_by=body.get("blocked_by") or None,
            )
        except ReadySlotTaken as refusal:
            return _conflict(refusal)
        return _created(task, similar)

    async def get_task(request: Request) -> JSONResponse:
        """GET /v1/tasks/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        task_id = request.path_params["id"]
        task = store.get_task(task_id)
        if task:
            return JSONResponse({"ok": True, "task": task})
        if _ID_PREFIX.fullmatch(task_id):
            matches = store.find_task_ids_by_prefix(task_id, limit=_PREFIX_MATCH_LIMIT)
            if len(matches) == 1:
                return JSONResponse({"ok": True, "task": store.get_task(matches[0]),
                                     "resolved_from_prefix": task_id})
            if matches:
                return JSONResponse({
                    "ok": False, "refusal": "ambiguous-prefix", "matches": matches,
                    "error": f"ambiguous prefix {task_id}: it matches {len(matches)} "
                             "tasks; copy the full id from a tool result"},
                    status_code=409)
        return JSONResponse({"ok": False, "error": "Task not found"}, status_code=404)

    async def update_task(request: Request) -> JSONResponse:
        """PUT /v1/tasks/{id}

        The optional ``expected_status`` and ``expected_revision`` make the
        update conditional on the task still having them (see
        ``TrackerStore.update_task``); when it no longer does, nothing is
        written and the answer is a 409 carrying the task as it is now.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        task_id = request.path_params["id"]

        existing = store.get_task(task_id)
        if not existing:
            return JSONResponse(
                {"ok": False, "error": "Task not found"}, status_code=404
            )

        status = body.get("status")
        if status is not None and not _one_of(status, _VALID_STATUSES):
            return JSONResponse(
                {"ok": False, "error": f"status must be one of: {sorted(_VALID_STATUSES)}"},
                status_code=400,
            )

        if "title" in body and not _text_field(body, "title"):
            return JSONResponse(
                {"ok": False, "error": "title cannot be empty"}, status_code=400
            )

        field_error = _task_field_error(store, body, task_id=task_id)
        if field_error:
            return _bad_request(field_error)

        priority_field: object = UNSET
        if "priority" in body:
            priority_value, err_resp = _validate_priority(body["priority"])
            if err_resp:
                return err_resp
            priority_field = priority_value

        preconditions, err_resp = _preconditions(body)
        if err_resp:
            return err_resp

        def _field(key: str, coerce=None):
            """Return UNSET if key absent from body, else body value (possibly None)."""
            if key not in body:
                return UNSET
            val = body[key]
            if val is None:
                return None
            return coerce(val) if coerce else val

        try:
            task = store.update_task(
                task_id=task_id,
                title=_field("title", coerce=lambda v: v.strip()),
                description=_field("description"),
                status=status if status is not None else UNSET,
                priority=priority_field,
                project_id=_field("project_id"),
                release_id=_field("release_id"),
                workstream_id=_field("workstream_id"),
                stage=_field("stage"),
                source=_field("source", coerce=lambda v: v.strip()),
                blocked_by=_field("blocked_by"),
                **preconditions,
            )
        except (ReadySlotTaken, PreconditionFailed) as refusal:
            return _conflict(refusal)
        if task is None:
            return JSONResponse(
                {"ok": False, "error": "Task not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "task": task})

    async def delete_task(request: Request) -> JSONResponse:
        """DELETE /v1/tasks/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        deleted = store.delete_task(request.path_params["id"])
        if not deleted:
            return JSONResponse(
                {"ok": False, "error": "Task not found"}, status_code=404
            )
        return JSONResponse({"ok": True})

    # ------------------------------------------------------------------
    # Task artifacts
    # ------------------------------------------------------------------

    async def list_task_artifacts(request: Request) -> JSONResponse:
        """GET /v1/tasks/{id}/artifacts

        Lists the artifacts attached to a task, oldest first. A task that does
        not exist is a 404 rather than an empty list, so a caller can tell a
        task with no artifacts from one that is not there.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        task_id = request.path_params["id"]
        if not store.get_task(task_id):
            return JSONResponse(
                {"ok": False, "error": "Task not found"}, status_code=404
            )
        return JSONResponse(
            {"ok": True, "task_id": task_id, "artifacts": store.list_artifacts(task_id)}
        )

    async def create_task_artifact(request: Request) -> JSONResponse:
        """POST /v1/tasks/{id}/artifacts  {"artifact_type", "content", "author"}

        Attaches an artifact to a task. ``artifact_type`` is one of
        ``comment``, ``reference`` or ``memory``; ``content`` is the payload
        (the comment body, the reference target, or the memory id); ``author``
        records who added it. The task must exist.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        artifact_type = body.get("artifact_type")
        if not _one_of(artifact_type, _VALID_ARTIFACT_TYPES):
            return _bad_request(
                f"artifact_type must be one of: {sorted(_VALID_ARTIFACT_TYPES)}")
        content = _text_field(body, "content")
        if content is None:
            return _bad_request("content must be a string")
        if not content:
            return _bad_request("content is required")
        author = _text_field(body, "author")
        if author is None:
            return _bad_request("author must be a string")
        if not author:
            return _bad_request("author is required")
        artifact = store.create_artifact(
            task_id=request.path_params["id"],
            artifact_type=artifact_type,
            content=content,
            author=author,
        )
        if artifact is None:
            return JSONResponse(
                {"ok": False, "error": "Task not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "artifact": artifact}, status_code=201)

    async def get_artifact(request: Request) -> JSONResponse:
        """GET /v1/artifacts/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        artifact = store.get_artifact(request.path_params["id"])
        if not artifact:
            return JSONResponse(
                {"ok": False, "error": "Artifact not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "artifact": artifact})

    async def delete_artifact(request: Request) -> JSONResponse:
        """DELETE /v1/artifacts/{id}"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        deleted = store.delete_artifact(request.path_params["id"])
        if not deleted:
            return JSONResponse(
                {"ok": False, "error": "Artifact not found"}, status_code=404
            )
        return JSONResponse({"ok": True})

    # ------------------------------------------------------------------
    # Search
    # ------------------------------------------------------------------

    async def search_tasks(request: Request) -> JSONResponse:
        """GET /v1/search/tasks

        Accepts an optional ``fields`` query parameter:
        - ``full`` (default) — returns all fields including description.
        - ``headlines`` — omits description; use when scanning large backlogs.

        ``workspace_id`` (comma-separated) limits the result to tasks whose
        project one of those workspaces owns.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        qp = request.query_params
        query = (qp.get("q") or "").strip()
        if not query:
            return JSONResponse(
                {"ok": False, "error": "q (search query) is required"}, status_code=400
            )
        try:
            limit = min(int(qp.get("limit", 20)), 100)
            offset = int(qp.get("offset", 0))
        except ValueError:
            return JSONResponse(
                {"ok": False, "error": "limit and offset must be integers"},
                status_code=400,
            )
        if limit < 0 or offset < 0:
            return JSONResponse(
                {"ok": False, "error": "limit and offset must be non-negative"},
                status_code=400,
            )
        fields = qp.get("fields", "full")
        if fields not in ("full", "headlines"):
            return JSONResponse(
                {"ok": False, "error": "fields must be 'full' or 'headlines'"},
                status_code=400,
            )
        result = store.search_tasks(
            query=query,
            project_id=qp.get("project_id") or None,
            status=qp.get("status") or None,
            limit=limit,
            offset=offset,
            headlines_only=(fields == "headlines"),
            workspace_ids=_workspace_ids(qp),
        )
        return JSONResponse({"ok": True, **result})

    # ------------------------------------------------------------------
    # Project summary
    # ------------------------------------------------------------------

    async def project_summary(request: Request) -> JSONResponse:
        """GET /v1/projects/{id}/summary"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        summary = store.project_summary(request.path_params["id"])
        if summary is None:
            return JSONResponse(
                {"ok": False, "error": "Project not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "summary": summary})

    # ------------------------------------------------------------------
    # Bulk import
    # ------------------------------------------------------------------

    async def bulk_import(request: Request) -> JSONResponse:
        """POST /v1/import"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        # Only an absent collection defaults to empty; a supplied one of the
        # wrong type ({} or "" included) is refused rather than coerced.
        projects = body.get("projects", [])
        releases = body.get("releases", [])
        tasks = body.get("tasks", [])
        for key, entries in (("projects", projects), ("releases", releases), ("tasks", tasks)):
            if not isinstance(entries, list):
                return _bad_request(f"{key} must be a list")
        for key, entries in (("projects", projects), ("releases", releases)):
            for idx, entry in enumerate(entries):
                if not isinstance(entry, dict):
                    return _bad_request(f"{key}[{idx}] must be an object")
        # Every task is checked before anything is written, with the same
        # rules as a single create or update; a blocker may name any task in
        # this import, since the store links blockers after all are written.
        imported_ids = frozenset(
            t["id"] for t in tasks if isinstance(t, dict) and isinstance(t.get("id"), str))
        for idx, t in enumerate(tasks):
            if not isinstance(t, dict):
                return _bad_request(f"tasks[{idx}] must be an object")
            if "status" in t and not _one_of(t["status"], _VALID_STATUSES):
                return _bad_request(
                    f"tasks[{idx}]: status must be one of: {sorted(_VALID_STATUSES)}")
            if "priority" in t:
                priority = t["priority"]
                if (isinstance(priority, bool) or not isinstance(priority, int)
                        or priority < _MIN_PRIORITY or priority > _MAX_PRIORITY):
                    return _bad_request(
                        f"tasks[{idx}]: priority must be an integer in [-2, 2]")
            field_error = _task_field_error(
                store, t, task_id=t.get("id"), pending_ids=imported_ids)
            if field_error:
                return _bad_request(f"tasks[{idx}]: {field_error}")
        result = store.bulk_import(projects, releases, tasks)
        if "error" in result:
            return JSONResponse({"ok": False, "error": result["error"]}, status_code=400)
        return JSONResponse({"ok": True, **result})

    # ------------------------------------------------------------------
    # Sub-resource shortcuts
    # ------------------------------------------------------------------

    async def project_tasks(request: Request) -> JSONResponse:
        """GET /v1/projects/{id}/tasks"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        qp = request.query_params
        try:
            limit = min(int(qp.get("limit", 50)), 200)
            offset = int(qp.get("offset", 0))
        except ValueError:
            return JSONResponse(
                {"ok": False, "error": "limit and offset must be integers"},
                status_code=400,
            )
        result = store.list_tasks(
            project_id=request.path_params["id"],
            limit=limit,
            offset=offset,
        )
        return JSONResponse({"ok": True, **result})

    async def release_tasks(request: Request) -> JSONResponse:
        """GET /v1/releases/{id}/tasks"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        qp = request.query_params
        try:
            limit = min(int(qp.get("limit", 50)), 200)
            offset = int(qp.get("offset", 0))
        except ValueError:
            return JSONResponse(
                {"ok": False, "error": "limit and offset must be integers"},
                status_code=400,
            )
        result = store.list_tasks(
            release_id=request.path_params["id"],
            limit=limit,
            offset=offset,
        )
        return JSONResponse({"ok": True, **result})

    async def workstream_tasks(request: Request) -> JSONResponse:
        """GET /v1/workstreams/{id}/tasks"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        qp = request.query_params
        try:
            limit = min(int(qp.get("limit", 50)), 200)
            offset = int(qp.get("offset", 0))
        except ValueError:
            return JSONResponse(
                {"ok": False, "error": "limit and offset must be integers"},
                status_code=400,
            )
        result = store.list_tasks(
            workstream_id=request.path_params["id"],
            limit=limit,
            offset=offset,
        )
        return JSONResponse({"ok": True, **result})

    # ------------------------------------------------------------------
    # Claiming work
    # ------------------------------------------------------------------

    def _named_release(params) -> tuple:
        """Resolve the ``project`` and ``release`` names in *params*.

        Returns:
            A (release_or_None, error_response_or_None) tuple. A release that
            does not exist is not an error: it is returned as None.
        """
        project = _text_field(params, "project")
        release = _text_field(params, "release")
        if not project or not release:
            return None, _bad_request("project and release names are required")
        return store.find_release(project, release), None

    async def lookup_release(request: Request) -> JSONResponse:
        """GET /v1/releases/lookup?project=<name>&release=<name>"""
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        release, err = _named_release(request.query_params)
        if err:
            return err
        if not release:
            return JSONResponse(
                {"ok": False, "error": "Release not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "release": release})

    async def ensure_release(request: Request) -> JSONResponse:
        """POST /v1/releases/ensure  {"project", "release"}

        Returns the named release, creating it in the named project when it
        does not exist yet. Unlike a lookup followed by ``POST /v1/releases``,
        concurrent callers can never create duplicate releases for the same
        names. The project is never created: a missing project is a 404.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        project = _text_field(body, "project")
        name = _text_field(body, "release")
        if not project or not name:
            return _bad_request("project and release names are required")
        release, created = store.ensure_release(project, name)
        if not release:
            return JSONResponse(
                {"ok": False, "error": "Project not found"}, status_code=404
            )
        return JSONResponse({"ok": True, "release": release, "created": created},
                            status_code=201 if created else 200)

    async def claimable(request: Request) -> JSONResponse:
        """GET /v1/claimable?project=<name>&release=<name>

        Counts the tasks an agent could claim in the named release right now.
        A release that does not exist has nothing to claim, so it reports a
        count of zero rather than an error.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        release, err = _named_release(request.query_params)
        if err:
            return err
        count = store.count_claimable(release["id"]) if release else 0
        return JSONResponse({
            "ok": True,
            "release_id": release["id"] if release else None,
            "count": count,
        })

    async def claim(request: Request) -> JSONResponse:
        """POST /v1/claim  {"project", "release", "workstream_id"}

        Links the next claimable task in the named release to the workstream
        and returns it, or returns ``"task": null`` when there is none.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        workstream_id = _text_field(body, "workstream_id")
        if not workstream_id:
            return _bad_request("workstream_id is required")
        release, err = _named_release(body)
        if err:
            return err
        try:
            task = store.claim_next(release["id"], workstream_id) if release else None
        except ReadySlotTaken as refusal:
            return _conflict(refusal)
        return JSONResponse({"ok": True, "task": task})

    async def close_out_pending(request: Request) -> JSONResponse:
        """GET /v1/close-out

        Lists the workstreams that have a claimed task still open and ready,
        i.e. the branches whose pull-request outcome is yet to be applied.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        return JSONResponse({"ok": True,
                             "workstream_ids": store.workstreams_awaiting_close_out()})

    async def close_out(request: Request) -> JSONResponse:
        """POST /v1/close-out  {"workstream_id", "outcome", "merged_at"}

        Applies a branch's pull-request outcome to the claimed tasks linked to
        the workstream: ``merged`` closes them, ``closed`` declines and unlinks
        them. Tasks no longer open and ready are left alone, so a repeated
        call changes nothing. The optional ``merged_at`` (ISO 8601) is when
        the pull request merged: a task closed before and changed since then
        was reopened after that merge, and is left open (see
        ``TrackerStore.close_out``). Returns the ids of the tasks changed.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        workstream_id = _text_field(body, "workstream_id")
        if not workstream_id:
            return _bad_request("workstream_id is required")
        outcome = body.get("outcome")
        if not _one_of(outcome, set(CLOSE_OUT_OUTCOMES)):
            return _bad_request(f"outcome must be one of: {sorted(CLOSE_OUT_OUTCOMES)}")
        merged_at = body.get("merged_at")
        if merged_at is not None and not is_timestamp(merged_at):
            return _bad_request("merged_at must be an ISO 8601 timestamp when given")
        changed = store.close_out(workstream_id, outcome, merged_at)
        return JSONResponse({"ok": True, "outcome": outcome, "task_ids": changed})

    async def file_follow_up_task(request: Request) -> JSONResponse:
        """POST /v1/follow-up-tasks

        Body: ``{"project_id", "title", "source", "description", "release_id"}``.

        Files a coding agent's follow-up task into the project's backlog. The
        task is always open, in stage ``backlog``, with no workstream link and
        priority 0, so it is never claimable and survives the merge of the
        branch that raised it. ``source`` must start with ``follow-up:``; it is
        the filing job's provenance and the count of the job's existing
        follow-up tasks is capped. Without a release the task goes into the
        next release the store chooses. The project must exist; the release, when
        given, is used as-is.

        An open task of the project whose title closely matches holds the
        filing up with a 409 until the body's ``not_duplicate_of`` names it;
        see :func:`_possible_duplicates`. ``POST /v1/tasks`` applies the same
        check to every task an agent files into a project.
        """
        auth_err = await _check_auth(request)
        if auth_err:
            return auth_err
        body, err = await _json_body(request)
        if err:
            return err
        project_id = _text_field(body, "project_id")
        if not project_id:
            return _bad_request("project_id is required")
        title = _text_field(body, "title")
        if not title:
            return _bad_request("title is required")
        source = _text_field(body, "source") or ""
        if (not source.startswith(FOLLOW_UP_SOURCE_PREFIX)
                or len(source) <= len(FOLLOW_UP_SOURCE_PREFIX)):
            return _bad_request("source must be 'follow-up:<...>'")
        # Validate the optional free-text/id fields as the other task endpoints
        # do, so a non-string value is refused with a 400 rather than binding
        # straight to sqlite and surfacing as a 500.
        for key in ("description", "release_id"):
            if key in body and body[key] is not None and not isinstance(body[key], str):
                return _bad_request(f"{key} must be a string or null")
        refusal, similar = _possible_duplicates(store, body, project_id, title, source)
        if refusal:
            return refusal
        result = store.file_follow_up_task(
            title=title,
            source=source,
            project_id=project_id,
            description=(body.get("description") or None),
            release_id=(body.get("release_id") or None),
        )
        status = result["status"]
        if status == "project_not_found":
            return JSONResponse({"ok": False, "error": "Project not found"}, status_code=404)
        if status == "cap_reached":
            return JSONResponse(
                {"ok": False,
                 "error": f"This job has already filed its maximum of {result['cap']} "
                          "follow-up tasks",
                 "count": result["count"], "cap": result["cap"]},
                status_code=429,
            )
        if status == "db_error":
            return _bad_request(f"write rejected by the database: {result['error']}")
        return _created(result["task"], similar)

    routes = [
        Route("/api/health", health),
        Route("/v1/projects", list_projects, methods=["GET"]),
        Route("/v1/projects", create_project, methods=["POST"]),
        Route("/v1/projects/{id}", get_project, methods=["GET"]),
        Route("/v1/projects/{id}", update_project, methods=["PUT"]),
        Route("/v1/projects/{id}", delete_project, methods=["DELETE"]),
        Route("/v1/projects/{id}/summary", project_summary, methods=["GET"]),
        Route("/v1/projects/{id}/tasks", project_tasks, methods=["GET"]),
        Route("/v1/releases", list_releases, methods=["GET"]),
        Route("/v1/releases", create_release, methods=["POST"]),
        Route("/v1/releases/lookup", lookup_release, methods=["GET"]),
        Route("/v1/releases/ensure", ensure_release, methods=["POST"]),
        Route("/v1/releases/{id}", get_release, methods=["GET"]),
        Route("/v1/releases/{id}", update_release, methods=["PUT"]),
        Route("/v1/releases/{id}", delete_release, methods=["DELETE"]),
        Route("/v1/releases/{id}/tasks", release_tasks, methods=["GET"]),
        Route("/v1/tasks", list_tasks, methods=["GET"]),
        Route("/v1/tasks", create_task, methods=["POST"]),
        Route("/v1/tasks/{id}", get_task, methods=["GET"]),
        Route("/v1/tasks/{id}", update_task, methods=["PUT"]),
        Route("/v1/tasks/{id}", delete_task, methods=["DELETE"]),
        Route("/v1/tasks/{id}/artifacts", list_task_artifacts, methods=["GET"]),
        Route("/v1/tasks/{id}/artifacts", create_task_artifact, methods=["POST"]),
        Route("/v1/artifacts/{id}", get_artifact, methods=["GET"]),
        Route("/v1/artifacts/{id}", delete_artifact, methods=["DELETE"]),
        Route("/v1/workstreams/{id}/tasks", workstream_tasks, methods=["GET"]),
        Route("/v1/search/tasks", search_tasks, methods=["GET"]),
        Route("/v1/claimable", claimable, methods=["GET"]),
        Route("/v1/claim", claim, methods=["POST"]),
        Route("/v1/close-out", close_out_pending, methods=["GET"]),
        Route("/v1/close-out", close_out, methods=["POST"]),
        Route("/v1/follow-up-tasks", file_follow_up_task, methods=["POST"]),
        Route("/v1/import", bulk_import, methods=["POST"]),
    ]
    if incident_store is not None:
        # Imported here: incident_api imports this module's helpers.
        from incident_api import incident_routes
        routes += incident_routes(incident_store, _check_auth, _json_body)

    return Starlette(routes=routes)
