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
from incidents import ACTIONS, CATEGORIES, SOURCE_KINDS, IncidentStore

# The text fields a report may carry beside the required ones.
_OPTIONAL_TEXT = ("source_location", "beneficiary", "notes", "repo_url",
                  "workstream_id", "job_id", "workspace_id", "seen_at")

# The largest page a list request may ask for.
_LIST_LIMIT_MAX = 500


def report_error(body: dict) -> Optional[str]:
    """Return what is wrong with an incident report body, or None when valid.

    ``category``, ``source_kind``, ``excerpt`` and ``action`` are required; the
    vocabularies are :data:`incidents.CATEGORIES`, :data:`incidents.SOURCE_KINDS`
    and :data:`incidents.ACTIONS`. Every other field, when present, is a string.
    """
    for key, allowed in (("category", CATEGORIES), ("source_kind", SOURCE_KINDS),
                         ("action", ACTIONS)):
        if body.get(key) not in allowed:
            return f"{key} must be one of: {', '.join(allowed)}"
    excerpt = body.get("excerpt")
    if not isinstance(excerpt, str) or not excerpt.strip():
        return "excerpt is required: the text that was encountered"
    # TODO(review): validate seen_at as an ISO 8601 timestamp, not only as a string.
    for key in _OPTIONAL_TEXT:
        if body.get(key) is not None and not isinstance(body[key], str):
            return f"{key} must be a string"
    return None


def _filters(params) -> dict:
    """Return the list/summary filter arguments named in the query string."""
    return {"workspace_ids": _workspace_ids(params),
            "category": params.get("category", "").strip(),
            "source_kind": params.get("source_kind", "").strip(),
            "repo_url": params.get("repo_url", "").strip(),
            "since": params.get("since", "").strip(),
            "until": params.get("until", "").strip()}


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
            body.get("workspace_id") or None, body["category"], body["source_kind"],
            body["excerpt"], body["action"],
            **{k: body.get(k) or "" for k in _OPTIONAL_TEXT
               if k not in ("workspace_id", "seen_at")},
            seen_at=body.get("seen_at") or None)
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
        incidents = store.list_incidents(limit=limit, offset=offset, **_filters(params))
        return JSONResponse({"ok": True, "incidents": incidents, "count": len(incidents)})

    async def incident_summary(request: Request) -> JSONResponse:
        """GET /v1/incidents/summary[?workspace_id=&category=&source_kind=&repo_url=&since=&until=]"""
        error = await check_auth(request)
        if error:
            return error
        return JSONResponse({"ok": True, "summary": store.summary(**_filters(request.query_params))})

    async def get_incident(request: Request) -> JSONResponse:
        """GET /v1/incidents/{id}"""
        error = await check_auth(request)
        if error:
            return error
        incident = store.get(request.path_params["id"])
        if not incident:
            return JSONResponse({"ok": False, "error": "Incident not found"}, status_code=404)
        return JSONResponse({"ok": True, "incident": incident})

    return [
        Route("/v1/incidents", create_incident, methods=["POST"]),
        Route("/v1/incidents", list_incidents, methods=["GET"]),
        Route("/v1/incidents/summary", incident_summary, methods=["GET"]),
        Route("/v1/incidents/{id}", get_incident, methods=["GET"]),
    ]
