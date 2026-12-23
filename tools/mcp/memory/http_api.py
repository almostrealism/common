"""
HTTP REST API for the ar-memory server.

Provides FastAPI routes for storing, searching, and managing memories.
This module is used by server.py to add HTTP endpoints alongside or
instead of the MCP transport.

Every route but ``/api/health`` authenticates the caller (see
:mod:`access`) and acts with its effective workspace scope; a delegated
scope counts only when its signed delegation verifies. Scope governs
channel rows (``channel IS NOT NULL``): a channel row outside the scope is
invisible to reads, answers 404 to a delete, and a store or import into it
answers 403. A store into a channel the controller pushed as archived answers
409. Branch rows are served as before.
"""

import json
import logging
from typing import Optional

from starlette.applications import Starlette
from starlette.middleware.cors import CORSMiddleware
from starlette.requests import Request
from starlette.responses import JSONResponse
from starlette.routing import Route

from access import DELEGATION_HEADER, SCOPE_HEADER, AccessControl, TokenEntry
from store import ArchivedChannelError, UnknownWorkspaceError, normalize_channel_name

log = logging.getLogger(__name__)

# The workspace count is reported under this key by the health route.
_WORKSPACE_COUNT_KEY = "workspace_count"


class _Refusal(Exception):
    """A request refused with a specific HTTP status."""

    def __init__(self, status: int, message: str):
        super().__init__(message)
        self.status = status


def _flag(value) -> bool:
    """Read a boolean from a JSON body value or a query-string value."""
    if isinstance(value, bool):
        return value
    return str(value or "").strip().lower() in ("1", "true", "yes", "on")


def _in_scope(scope: Optional[frozenset], workspace_id: Optional[str]) -> bool:
    """Whether ``workspace_id`` is inside ``scope`` (``None`` is every workspace)."""
    return scope is None or workspace_id in scope


def _channel_pairs(raw) -> list:
    """Parse a ``channels`` body value into ``(workspace_id, channel)`` pairs.

    Raises:
        ValueError: If an item is not ``{"workspace_id", "channel"}``.
    """
    pairs = []
    for item in raw or []:
        if not isinstance(item, dict) or not item.get("workspace_id"):
            raise ValueError("each channel must be {\"workspace_id\", \"channel\"}")
        pairs.append((str(item["workspace_id"]), normalize_channel_name(item.get("channel"))))
    return pairs


def _destination(body: dict) -> dict:
    """Read and validate a write's single destination and its origin.

    Raises:
        ValueError: If the body names both a branch and a channel, neither,
            or a channel without its workspace.
    """
    repo_url = body.get("repo_url") or None
    branch = body.get("branch") or None
    channel = body.get("channel") or None
    workspace_id = body.get("workspace_id") or None
    if channel:
        if repo_url or branch:
            raise ValueError(
                "a memory has one destination: name a branch (repo_url and "
                "branch) or a channel (workspace_id and channel), never both")
        if not workspace_id:
            raise ValueError("workspace_id is required with channel")
    else:
        if not repo_url:
            raise ValueError("repo_url is required (or name a channel)")
        if not branch:
            raise ValueError("branch is required (or name a channel)")
    return {
        "repo_url": repo_url,
        "branch": branch,
        "workspace_id": workspace_id,
        "channel": channel,
        "origin_workstream_id": body.get("origin_workstream_id") or None,
        "origin_job_id": body.get("origin_job_id") or None,
        "origin_kind": body.get("origin_kind") or None,
    }


def create_http_app(
    store,
    auth_token: Optional[str] = None,
    access: Optional[AccessControl] = None,
) -> Starlette:
    """Create a Starlette HTTP application with REST endpoints for memory operations.

    Args:
        store: A MemoryStore instance.
        auth_token: Legacy single shared bearer token, used only when
            ``access`` is not given. It becomes a delegating ``"*"`` token.
        access: The token configuration. Defaults to one built from
            ``auth_token`` (no authentication when that is empty too).

    Returns:
        A Starlette application.
    """
    if access is None:
        access = AccessControl(
            [TokenEntry(auth_token, "legacy-shared-token", None, True)] if auth_token else [])

    def _unauthorized() -> JSONResponse:
        return JSONResponse(
            {"ok": False, "error": "Unauthorized: valid Bearer token required"},
            status_code=401,
            headers={"WWW-Authenticate": 'Bearer realm="ar-memory"'},
        )

    def _caller(request: Request) -> tuple[bool, Optional[frozenset]]:
        """Authenticate a request and compute its effective scope."""
        accepted, entry = access.authenticate(request.headers.get("authorization", ""))
        if not accepted:
            return False, frozenset()
        return True, access.effective_scope(entry, request.headers.get(SCOPE_HEADER),
                                            request.headers.get(DELEGATION_HEADER))

    async def _json_body(request: Request) -> dict:
        try:
            body = await request.json()
        except json.JSONDecodeError as exc:
            raise _Refusal(400, "Invalid JSON body") from exc
        if not isinstance(body, dict):
            raise _Refusal(400, "JSON body must be an object")
        return body

    def _require_channel_scope(scope: Optional[frozenset], destination: dict) -> None:
        """Refuse a write into a channel outside the caller's scope."""
        if destination.get("channel") and not _in_scope(scope, destination["workspace_id"]):
            raise _Refusal(403, "channel is outside the caller's workspace scope")

    async def health(request: Request) -> JSONResponse:
        """GET /api/health - Server health check.

        Counts cover branch rows only, and workspaces are reported by count,
        so this unauthenticated route never reveals channel activity or
        workspace ids.
        """
        namespace_counts = store.branch_namespace_counts()
        return JSONResponse({
            "ok": True,
            "version": "1.0.0",
            "namespaces": list(namespace_counts.keys()),
            "namespace_counts": namespace_counts,
            "total_entries": sum(namespace_counts.values()),
            _WORKSPACE_COUNT_KEY: store.workspace_count(),
            "auth_enabled": access.enabled,
        })

    async def memory_store_endpoint(request: Request) -> JSONResponse:
        """POST /api/memory/store - Store a memory entry in a branch or a channel."""
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()
        body = await _json_body(request)
        if not body.get("content"):
            raise _Refusal(400, "content is required")
        destination = _destination(body)
        _require_channel_scope(scope, destination)
        entry = store.store(
            content=body["content"],
            namespace=body.get("namespace", "default"),
            tags=body.get("tags"),
            source=body.get("source"),
            **destination,
        )
        return JSONResponse(entry, status_code=201)

    async def memory_search_endpoint(request: Request) -> JSONResponse:
        """POST /api/memory/search - Semantic search.

        Optional body fields beyond the branch filters: ``channels`` (a list
        of ``{"workspace_id", "channel"}`` to union in), ``channels_only``,
        ``include_channels`` and ``exclude_origin_workstream_id``.
        """
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()
        body = await _json_body(request)
        query = body.get("query")
        if not query:
            raise _Refusal(400, "query is required")
        found = store.search_detailed(
            query=query,
            namespace=body.get("namespace", "default"),
            limit=body.get("limit", 5),
            tag=body.get("tag"),
            repo_url=body.get("repo_url"),
            branch=body.get("branch"),
            channels=_channel_pairs(body.get("channels")),
            channels_only=_flag(body.get("channels_only")),
            include_channels=_flag(body.get("include_channels")),
            workspace_scope=scope,
            exclude_origin_workstream_id=body.get("exclude_origin_workstream_id") or None,
        )
        results = found["results"]
        return JSONResponse({
            "results": results,
            "count": len(results),
            "recall_truncated": found["truncated"],
        })

    async def memory_branch_endpoint(request: Request) -> JSONResponse:
        """POST /api/memory/branch - Recency lookup of a branch, channels or a job.

        Either ``repo_url`` and ``branch``, a ``channels`` list (with an
        optional ``exclude_origin_workstream_id``), or an ``origin_job_id``
        (with optional ``origin_kind`` / ``exclude_origin_kind``) for the
        memories one job wrote.
        """
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()
        body = await _json_body(request)

        # Default is the "default" namespace for backwards compatibility, but
        # callers can pass ``None`` / ``""`` to get memories across every
        # namespace sorted by recency.
        namespace = body.get("namespace", "default")
        if namespace == "":
            namespace = None
        limit = body.get("limit", 20)

        if body.get("origin_job_id"):
            results = store.search_by_origin_job(
                origin_job_id=body["origin_job_id"],
                origin_kind=body.get("origin_kind") or None,
                exclude_origin_kind=body.get("exclude_origin_kind") or None,
                limit=limit,
                workspace_scope=scope,
            )
            return JSONResponse({"results": results, "count": len(results)})

        channels = _channel_pairs(body.get("channels"))
        if channels:
            results = store.search_by_channels(
                channels=channels,
                namespace=namespace,
                limit=limit,
                workspace_scope=scope,
                exclude_origin_workstream_id=body.get("exclude_origin_workstream_id") or None,
            )
            return JSONResponse({"results": results, "count": len(results)})

        repo_url = body.get("repo_url", "")
        branch = body.get("branch", "")
        if not repo_url or not branch:
            raise _Refusal(400, "repo_url and branch (or channels) are required")
        results = store.search_by_branch(
            repo_url=repo_url,
            branch=branch,
            namespace=namespace,
            limit=limit,
        )
        return JSONResponse({"results": results, "count": len(results)})

    async def memory_delete_endpoint(request: Request) -> JSONResponse:
        """DELETE /api/memory/{entry_id} - Delete by ID."""
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()

        entry_id = request.path_params["entry_id"]
        namespace = request.query_params.get("namespace", "default")

        result = store.delete(entry_id=entry_id, namespace=namespace, workspace_scope=scope)
        status = 200 if result.get("deleted") else 404
        return JSONResponse(result, status_code=status)

    async def memory_list_endpoint(request: Request) -> JSONResponse:
        """GET /api/memory/list - List entries.

        Branch rows only, unless ``workspace_id`` and ``channel`` name a
        channel or ``include_channels`` asks for the visible channel rows.
        """
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()

        params = request.query_params
        results = store.list_entries(
            namespace=params.get("namespace", "default"),
            tag=params.get("tag"),
            limit=int(params.get("limit", "20")),
            offset=int(params.get("offset", "0")),
            workspace_id=params.get("workspace_id") or None,
            channel=params.get("channel") or None,
            include_channels=_flag(params.get("include_channels")),
            workspace_scope=scope,
        )
        return JSONResponse({"entries": results, "count": len(results)})

    async def memory_import_endpoint(request: Request) -> JSONResponse:
        """POST /api/memory/import - Bulk import entries.

        Each entry names a branch or a channel. A request naming any channel
        outside the caller's scope is refused as a whole with 403.
        """
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()
        body = await _json_body(request)

        entries = body.get("entries", [])
        dedup_strategy = body.get("dedup_strategy", "skip")

        for entry in entries:
            if isinstance(entry, dict) and entry.get("channel") \
                    and not _in_scope(scope, entry.get("workspace_id")):
                raise _Refusal(403, "an entry names a channel outside the caller's workspace scope")

        imported = 0
        skipped = 0
        errors = []

        for i, entry in enumerate(entries):
            try:
                content = entry.get("content", "")
                if not content:
                    errors.append({"index": i, "error": "empty content"})
                    continue

                try:
                    destination = _destination(entry)
                except ValueError as exc:
                    errors.append({"index": i, "error": str(exc)})
                    continue
                if not destination["origin_kind"]:
                    destination["origin_kind"] = "import"

                # Check for duplicates by content hash
                if dedup_strategy == "skip":
                    if destination["channel"]:
                        channel_pair = [(destination["workspace_id"], destination["channel"])]
                        existing = store.search(
                            query=content,
                            namespace=entry.get("namespace", "default"),
                            limit=1,
                            channels=channel_pair,
                            channels_only=True,
                            workspace_scope=scope,
                        )
                    else:
                        existing = store.search(
                            query=content,
                            namespace=entry.get("namespace", "default"),
                            limit=1,
                            repo_url=destination["repo_url"],
                            branch=destination["branch"],
                        )
                    if existing and existing[0].get("score", 999) < 0.01:
                        skipped += 1
                        continue

                # Imports preserve every entry: dedup_strategy (not the store's
                # loop-collapse merge) is the caller's dedup contract, so merging
                # is opted out to avoid silently deleting same-branch history.
                store.store(
                    content=content,
                    namespace=entry.get("namespace", "default"),
                    tags=entry.get("tags"),
                    source=entry.get("source"),
                    merge_near_duplicates=False,
                    **destination,
                )
                imported += 1
            except Exception as e:
                errors.append({"index": i, "error": str(e)})

        return JSONResponse({
            "ok": True,
            "imported": imported,
            "skipped": skipped,
            "errors": errors,
        })

    async def namespaces_endpoint(request: Request) -> JSONResponse:
        """GET /api/memory/namespaces - Per-namespace counts and latest timestamp.

        Optional ``repo_url`` and ``branch`` query params scope the summary.
        ``workspace_id`` and ``channel`` count one channel instead, and
        ``include_channels`` adds the visible channel rows to the counts.
        """
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()

        params = request.query_params
        stats = store.namespace_stats(
            repo_url=params.get("repo_url") or None,
            branch=params.get("branch") or None,
            workspace_id=params.get("workspace_id") or None,
            channel=params.get("channel") or None,
            include_channels=_flag(params.get("include_channels")),
            workspace_scope=scope,
        )
        return JSONResponse({"namespaces": stats, "count": len(stats)})

    async def workspaces_put_endpoint(request: Request) -> JSONResponse:
        """PUT /api/workspaces - Replace the known workspaces.

        The controller pushes its whole workspace list,
        ``[{id, name, archivedChannels}]``.
        Only a caller whose effective scope is every workspace may do so.
        """
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()
        if scope is not None:
            raise _Refusal(403, "only an unscoped (\"*\") caller may set workspaces")
        try:
            body = await request.json()
        except json.JSONDecodeError as exc:
            raise _Refusal(400, "Invalid JSON body") from exc
        if isinstance(body, dict):
            body = body.get("workspaces")
        if not isinstance(body, list):
            raise _Refusal(400, "body must be a list of {id, name}")
        count = store.set_workspaces(body)
        return JSONResponse({"ok": True, _WORKSPACE_COUNT_KEY: count})

    async def workspace_rename_endpoint(request: Request) -> JSONResponse:
        """POST /api/workspaces/{old_id}/rename - Rename a workspace.

        Body ``{"newId": ...}``. Rewrites ``workspace_id`` on every entry.
        Only a caller whose effective scope is every workspace may do so.
        """
        accepted, scope = _caller(request)
        if not accepted:
            return _unauthorized()
        if scope is not None:
            raise _Refusal(403, "only an unscoped (\"*\") caller may rename workspaces")
        body = await _json_body(request)
        new_id = body.get("newId") or body.get("new_id") or ""
        try:
            rewritten = store.rename_workspace(request.path_params["old_id"], new_id)
        except UnknownWorkspaceError as exc:
            raise _Refusal(404, str(exc)) from exc
        return JSONResponse({"ok": True, "entries_rewritten": rewritten})

    routes = [
        Route("/api/health", health, methods=["GET"]),
        Route("/api/memory/store", memory_store_endpoint, methods=["POST"]),
        Route("/api/memory/search", memory_search_endpoint, methods=["POST"]),
        Route("/api/memory/branch", memory_branch_endpoint, methods=["POST"]),
        Route("/api/memory/namespaces", namespaces_endpoint, methods=["GET"]),
        Route("/api/memory/{entry_id}", memory_delete_endpoint, methods=["DELETE"]),
        Route("/api/memory/list", memory_list_endpoint, methods=["GET"]),
        Route("/api/memory/import", memory_import_endpoint, methods=["POST"]),
        Route("/api/workspaces", workspaces_put_endpoint, methods=["PUT"]),
        Route("/api/workspaces/{old_id}/rename", workspace_rename_endpoint, methods=["POST"]),
    ]

    async def _refusal_handler(request: Request, exc: _Refusal) -> JSONResponse:
        return JSONResponse({"ok": False, "error": str(exc)}, status_code=exc.status)

    async def _archived_handler(request: Request, exc: ArchivedChannelError) -> JSONResponse:
        return JSONResponse({"ok": False, "error": str(exc)}, status_code=409)

    async def _value_error_handler(request: Request, exc: ValueError) -> JSONResponse:
        # Store-layer validation (e.g. malformed namespace or channel name,
        # an unknown workspace) surfaces as ValueError. Map to 400 so the
        # caller sees a clean rejection rather than a 500.
        return JSONResponse({"ok": False, "error": str(exc)}, status_code=400)

    app = Starlette(
        routes=routes,
        exception_handlers={_Refusal: _refusal_handler, ArchivedChannelError: _archived_handler,
                            ValueError: _value_error_handler},
    )

    # Add CORS middleware for browser-based clients
    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_methods=["GET", "POST", "PUT", "DELETE", "OPTIONS"],
        allow_headers=["*"],
    )

    return app
