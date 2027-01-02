"""HTTP routes for the interest-conflict incident store.

Mounted by :func:`api.create_http_app` beside the tracker routes, behind the
same bearer token. The ar-manager ``incident_*`` tools are the only intended
callers: they decide the caller's workspace, workstream and job from its token
and pass them here, so this layer validates vocabularies and shapes and leaves
authorization to ar-manager, the same split the tracker routes use.

Routes:
    POST /v1/incidents          record a sighting (creating the incident if new)
    GET  /v1/incidents          list incidents matching the filters
    GET  /v1/incidents/summary  aggregate counts for the filters
    GET  /v1/incidents/{id}     fetch one incident
"""

from typing import Callable, Optional

from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route

from api import _bad_request, _workspace_ids
from incidents import (ACTIONS, ATTRIBUTION_CATEGORY, CATEGORIES, NOT_VENDOR_ATTRIBUTION,
                       SOURCE_KINDS, IncidentStore, is_vendor_label, normalize_timestamp)

# The text fields a report may carry beside the required ones.
_OPTIONAL_TEXT = ("source_location", "beneficiary", "notes", "repo_url",
                  "workstream_id", "job_id", "workspace_id", "seen_at")

# The largest page a list request may ask for.
_LIST_LIMIT_MAX = 500


def report_error(body: dict) -> Optional[str]:
    """Return what is wrong with an incident report body, or None when valid.

    ``category``, ``source_kind``, ``excerpt`` and ``action`` are required; the
    vocabularies are :data:`incidents.CATEGORIES`, :data:`incidents.SOURCE_KINDS`
    and :data:`incidents.ACTIONS`. Every other field, when present, is a string,
    and ``seen_at`` is a timestamp :func:`incidents.normalize_timestamp` accepts.
    A supplied ``workspace_id`` must not be blank: a whitespace owner would
    match no scoped query and hide the report from the workspace it was meant for.
    An ``attributed_to`` is checked by :func:`attribution_error`.
    """
    for key, allowed in (("category", CATEGORIES), ("source_kind", SOURCE_KINDS),
                         ("action", ACTIONS)):
        if body.get(key) not in allowed:
            return f"{key} must be one of: {', '.join(allowed)}"
    excerpt = body.get("excerpt")
    if not isinstance(excerpt, str) or not excerpt.strip():
        return "excerpt is required: the text that was encountered"
    for key in _OPTIONAL_TEXT:
        if body.get(key) is not None and not isinstance(body[key], str):
            return f"{key} must be a string"
    if body.get("workspace_id") is not None and not body["workspace_id"].strip():
        return "workspace_id must name a workspace when supplied"
    if body.get("seen_at") and not normalize_timestamp(body["seen_at"]):
        return "seen_at must be YYYY-MM-DD or YYYY-MM-DDTHH:MM:SSZ"
    return attribution_error(body.get("category"), body.get("attributed_to"))


def attribution_error(category: Optional[str], attributed_to) -> Optional[str]:
    """Return why *attributed_to* makes a report invalid, or None.

    ``attributed_to`` is optional: what an attribution instruction asked the
    work be attributed to. It belongs only to the attribution category, and a
    value that is no vendor name or marketing label
    (:func:`incidents.is_vendor_label`) means the instruction was not vendor
    promotion, so there is no incident to record.
    """
    if attributed_to is None:
        return None
    if not isinstance(attributed_to, str) or not attributed_to.strip():
        return "attributed_to must be a non-empty string when supplied"
    if category != ATTRIBUTION_CATEGORY:
        return f"attributed_to applies only to category {ATTRIBUTION_CATEGORY}"
    if not is_vendor_label(attributed_to):
        return NOT_VENDOR_ATTRIBUTION
    return None


def _report_notes(body: dict) -> str:
    """Return the notes to store for a report: its own notes, followed by
    what it was asked to be attributed to when it says so."""
    notes = body.get("notes") or ""
    attributed_to = (body.get("attributed_to") or "").strip()
    if attributed_to:
        notes = (notes + "\n" if notes else "") + f"Attributed to: {attributed_to}"
    return notes


def _filters(params) -> tuple:
    """Return ``(filters, error)`` for the list/summary query string.

    ``since`` and ``until`` must be timestamps :func:`incidents.normalize_timestamp`
    accepts; a bare date is widened to the whole day.
    """
    window = {}
    for key, end_of_day in (("since", False), ("until", True)):
        raw = params.get(key, "").strip()
        window[key] = normalize_timestamp(raw, end_of_day) if raw else ""
        if window[key] is None:
            return None, f"{key} must be YYYY-MM-DD or YYYY-MM-DDTHH:MM:SSZ"
    return {"workspace_ids": _workspace_ids(params),
            "category": params.get("category", "").strip(),
            "source_kind": params.get("source_kind", "").strip(),
            "repo_url": params.get("repo_url", "").strip(),
            **window}, None


def incident_routes(store: IncidentStore, check_auth: Callable,
                    json_body: Callable) -> list:
    """Return the incident routes bound to *store*.

    Args:
        store: The incident store.
        check_auth: The tracker's coroutine returning an error response for an
            unauthenticated request, or None.
        json_body: The tracker's coroutine returning ``(body, error)`` for a
            request's JSON object body.
    """

    async def create_incident(request: Request) -> JSONResponse:
        """POST /v1/incidents"""
        error = await check_auth(request)
        if error:
            return error
        body, error = await json_body(request)
        if error:
            return error
        problem = report_error(body)
        if problem:
            return _bad_request(problem)
        result = store.report(
            (body.get("workspace_id") or "").strip() or None, body["category"],
            body["source_kind"],
            body["excerpt"], body["action"],
            **{k: body.get(k) or "" for k in _OPTIONAL_TEXT
               if k not in ("workspace_id", "seen_at", "notes")},
            notes=_report_notes(body),
            seen_at=normalize_timestamp(body["seen_at"]) if body.get("seen_at") else None)
        return JSONResponse({"ok": True, **result},
                            status_code=201 if result["created"] else 200)

    async def list_incidents(request: Request) -> JSONResponse:
        """GET /v1/incidents[?workspace_id=&category=&source_kind=&repo_url=&since=&until=&limit=&offset=]"""
        error = await check_auth(request)
        if error:
            return error
        params = request.query_params
        try:
            limit = int(params.get("limit", "50"))
            offset = int(params.get("offset", "0"))
        except ValueError:
            return _bad_request("limit and offset must be integers")
        if not 1 <= limit <= _LIST_LIMIT_MAX or offset < 0:
            return _bad_request(f"limit must be 1..{_LIST_LIMIT_MAX} and offset >= 0")
        filters, problem = _filters(params)
        if problem:
            return _bad_request(problem)
        incidents = store.list_incidents(limit=limit, offset=offset, **filters)
        return JSONResponse({"ok": True, "incidents": incidents, "count": len(incidents)})

    async def incident_summary(request: Request) -> JSONResponse:
        """GET /v1/incidents/summary[?workspace_id=&category=&source_kind=&repo_url=&since=&until=]"""
        error = await check_auth(request)
        if error:
            return error
        filters, problem = _filters(request.query_params)
        if problem:
            return _bad_request(problem)
        return JSONResponse({"ok": True, "summary": store.summary(**filters)})

    async def get_incident(request: Request) -> JSONResponse:
        """GET /v1/incidents/{id}[?workspace_id=]

        ``workspace_id`` limits the lookup exactly as it limits a list: an
        incident outside the named workspaces is reported as not found, so a
        scoped caller cannot read another workspace's excerpt by its id.
        """
        error = await check_auth(request)
        if error:
            return error
        incident = store.get(request.path_params["id"])
        allowed = _workspace_ids(request.query_params)
        if incident and allowed is not None and incident.get("workspace_id") not in allowed:
            incident = None
        if not incident:
            return JSONResponse({"ok": False, "error": "Incident not found"}, status_code=404)
        return JSONResponse({"ok": True, "incident": incident})

    return [
        Route("/v1/incidents", create_incident, methods=["POST"]),
        Route("/v1/incidents", list_incidents, methods=["GET"]),
        Route("/v1/incidents/summary", incident_summary, methods=["GET"]),
        Route("/v1/incidents/{id}", get_incident, methods=["GET"]),
    ]
