"""
HTTP client for the ar-memory server.

Provides a high-level interface for storing, searching, and managing
memories via the ar-memory REST API. Used by ar-manager to access the
centralized memory service.
"""

import json
import logging
import os
import socket
import time
from typing import Callable, Optional
from urllib.error import HTTPError, URLError
from urllib.parse import quote, urlencode
from urllib.request import Request, urlopen

try:
    from .memory_text import encode_dual_source
except ImportError:
    from memory_text import encode_dual_source

try:
    from .health import HealthCache
    from .memory_auth import auth_headers
except ImportError:
    # Imported as a flat module (tools/mcp/common on sys.path), not as a package.
    from health import HealthCache
    from memory_auth import auth_headers

log = logging.getLogger(__name__)

# Default port for the ar-memory HTTP service
_DEFAULT_PORT = 8020

# Connection pool timeout for health checks
_HEALTH_TIMEOUT = 3

# Request timeout for normal operations
_REQUEST_TIMEOUT = 15

# Maximum retries for transient failures
_MAX_RETRIES = 2

# Delay between retries (seconds)
_RETRY_DELAY = 0.5


class MemoryServerError(ConnectionError):
    """An HTTP error status (400 or above) answered by the ar-memory server.

    ar-memory answers its errors with a JSON body such as
    ``{"ok": false, "error": "content is required"}``. That body describes a
    failed request, never a result, so it is raised rather than returned.
    Subclassing :class:`ConnectionError` keeps every caller's existing error
    path in force.

    Args:
        status: The HTTP status code.
        message: The server's ``error`` field, or the start of the raw body
            when the body carries none.
    """

    def __init__(self, status: int, message: str):
        super().__init__(f"ar-memory HTTP {status}: {message}")
        self.status = status
        self.message = message

    @classmethod
    def from_http_error(cls, error: HTTPError) -> "MemoryServerError":
        """Build the error from an :class:`HTTPError`, reading its body.

        Args:
            error: The error raised by ``urlopen``.

        Returns:
            The error carrying the status and the server's message.
        """
        try:
            body = error.read().decode("utf-8", errors="replace")
        except (OSError, AttributeError):
            body = ""
        message = body[:300]
        try:
            parsed = json.loads(body)
            if isinstance(parsed, dict) and parsed.get("error"):
                message = str(parsed["error"])
        except json.JSONDecodeError:
            pass
        return cls(error.code, message or str(error.reason))


class MemoryResponseError(ConnectionError):
    """A successful ar-memory answer whose body does not have the expected shape.

    A listing endpoint answers its list under a known key. A body without
    that key (an ``{"ok": false, "error": ...}`` answered with a success
    status, or any other unexpected shape) is not an HTTP error status, so it
    is kept distinct from :class:`MemoryServerError`. Subclassing
    :class:`ConnectionError` keeps every caller's existing error path in force.

    Args:
        message: What the body lacked, or the body's own ``error`` field.
    """

    def __init__(self, message: str):
        super().__init__(f"ar-memory response malformed: {message}")
        self.message = message


class MemoryHTTPClient:
    """HTTP client for the ar-memory REST API.

    Provides semantic memory storage and retrieval through the centralized
    ar-memory HTTP server. Supports automatic service discovery and retry
    logic for transient failures.

    Args:
        base_url: Explicit server URL. If not provided, auto-discovers
            the server using environment variables and well-known hosts.
        scope_provider: For a delegating client, a callable returning the
            workspace scope of the caller it currently acts for: ``None``
            for every workspace, or a list of workspace ids. It is called
            on every request and its answer sent as the scope header.
            Without it no scope header is sent.
    """

    def __init__(
        self,
        base_url: Optional[str] = None,
        scope_provider: Optional[Callable[[], Optional[list]]] = None,
    ):
        self._base_url = base_url or _discover_memory_server()
        self._health = HealthCache(self._probe)
        self._scope_provider = scope_provider

    @property
    def base_url(self) -> str:
        """The resolved base URL of the ar-memory server."""
        return self._base_url

    def _probe(self) -> bool:
        try:
            self.health()
            return True
        except (ConnectionError, OSError):
            return False

    @property
    def available(self) -> bool:
        """Whether the ar-memory server is reachable.

        Re-checked once the cached result goes stale. A result cached for
        the life of the process would report the state at first call
        forever: a server that died would still read as up, and one that
        came back would stay marked down until every consumer restarted.
        """
        return self._health.healthy

    def store(
        self,
        content: str,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        namespace: str = "default",
        tags: Optional[list[str]] = None,
        source: Optional[str] = None,
        workspace_id: Optional[str] = None,
        channel: Optional[str] = None,
        origin_workstream_id: Optional[str] = None,
        origin_job_id: Optional[str] = None,
        origin_kind: Optional[str] = None,
    ) -> dict:
        """Store a memory entry in a branch or in a channel.

        A memory has one destination: a branch (``repo_url`` and
        ``branch``) or a channel (``workspace_id`` and ``channel``). The
        server refuses a request that names both or neither.

        Args:
            content: The text content to store.
            repo_url: Repository URL of a branch destination.
            branch: Branch name of a branch destination.
            namespace: Logical grouping (e.g., "decisions", "bugs").
            tags: Optional tags for categorical filtering.
            source: Optional source identifier.
            workspace_id: Workspace of the destination. Required with
                ``channel``; recorded on a branch memory when known.
            channel: Channel name of a channel destination.
            origin_workstream_id: Workstream of the writer.
            origin_job_id: Job of the writer.
            origin_kind: ``agent``, ``message``, ``syndication`` or ``import``.

        Returns:
            The created entry with its ID and metadata.
        """
        payload = {"content": content, "namespace": namespace}
        optional = {
            "repo_url": repo_url,
            "branch": branch,
            "tags": tags,
            "source": source,
            "workspace_id": workspace_id,
            "channel": channel,
            "origin_workstream_id": origin_workstream_id,
            "origin_job_id": origin_job_id,
            "origin_kind": origin_kind,
        }
        payload.update({key: value for key, value in optional.items() if value})

        return self._post("/api/memory/store", payload)

    def store_dual(
        self,
        original: str,
        reformulated: str,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        namespace: str = "default",
        tags: Optional[list[str]] = None,
        source: Optional[str] = None,
        **destination,
    ) -> dict:
        """Store a memory that carries both the author's text and a rewrite.

        The rewrite becomes the entry's ``content`` (it is what gets embedded
        and ranked) and the author's text is preserved in the ``source``
        wrapper, so retrieval can return either. Every writer of a
        reformulated memory goes through here, which is what keeps the dual
        encoding identical across the servers that produce them.

        Args:
            original: The note as its author wrote it.
            reformulated: The rewritten version to index on.
            repo_url: Repository URL (required).
            branch: Branch name (required).
            namespace: Logical grouping.
            tags: Optional tags for categorical filtering.
            source: The caller's own source identifier, preserved inside
                the wrapper alongside the original text.
            **destination: The channel destination and origin keywords of
                :meth:`store` (``workspace_id``, ``channel``,
                ``origin_workstream_id``, ``origin_job_id``, ``origin_kind``).

        Returns:
            The created entry, augmented with ``original`` and
            ``reformulated`` so the caller can echo both back.
        """
        entry = self.store(
            content=reformulated,
            repo_url=repo_url,
            branch=branch,
            namespace=namespace,
            tags=tags,
            source=encode_dual_source(original, source),
            **destination,
        )

        if isinstance(entry, dict) and "error" not in entry:
            entry["original"] = original
            entry["reformulated"] = reformulated

        return entry

    def search(
        self,
        query: str,
        namespace: str = "default",
        limit: int = 5,
        tag: Optional[str] = None,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        channels: Optional[list] = None,
        channels_only: bool = False,
        exclude_origin_workstream_id: Optional[str] = None,
    ) -> list[dict]:
        """Semantic search for memory entries.

        Args:
            query: Natural language search query.
            namespace: Namespace to search within.
            limit: Maximum number of results.
            tag: Optional tag filter.
            repo_url: Optional repository URL filter.
            branch: Optional branch name filter.
            channels: ``(workspace_id, channel)`` pairs whose rows are
                unioned into the result.
            channels_only: Search only ``channels``, no branch rows.
            exclude_origin_workstream_id: Drop channel rows this workstream
                wrote.

        Returns:
            Ranked list of matching entries with similarity scores.
        """
        return self.search_detailed(
            query, namespace=namespace, limit=limit, tag=tag, repo_url=repo_url,
            branch=branch, channels=channels, channels_only=channels_only,
            exclude_origin_workstream_id=exclude_origin_workstream_id,
        )["results"]

    def search_detailed(
        self,
        query: str,
        namespace: str = "default",
        limit: int = 5,
        tag: Optional[str] = None,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        channels: Optional[list] = None,
        channels_only: bool = False,
        exclude_origin_workstream_id: Optional[str] = None,
    ) -> dict:
        """Semantic search returning the results and the truncation flag.

        Takes the arguments of :meth:`search`.

        Returns:
            ``{"results": [...], "recall_truncated": bool}``.
            ``recall_truncated`` is true when the server's over-fetch ran out
            before ``limit`` hits were found.
        """
        payload: dict = {
            "query": query,
            "namespace": namespace,
            "limit": limit,
        }
        if tag:
            payload["tag"] = tag
        if repo_url:
            payload["repo_url"] = repo_url
        if branch:
            payload["branch"] = branch
        if channels:
            payload["channels"] = self._channel_payload(channels)
        if channels_only:
            payload["channels_only"] = True
        if exclude_origin_workstream_id:
            payload["exclude_origin_workstream_id"] = exclude_origin_workstream_id

        result = self._post("/api/memory/search", payload, idempotent=True)
        truncated = bool(result.get("recall_truncated")) if isinstance(result, dict) else False
        return {"results": self._unwrap(result, "results"), "recall_truncated": truncated}

    @staticmethod
    def _channel_payload(channels: list) -> list:
        """Render ``(workspace_id, channel)`` pairs for a request body."""
        return [{"workspace_id": w, "channel": c} for w, c in channels]

    def search_by_channels(
        self,
        channels: list,
        namespace: Optional[str] = None,
        limit: int = 20,
        exclude_origin_workstream_id: Optional[str] = None,
    ) -> list[dict]:
        """Non-semantic lookup of the newest memories of some channels.

        Args:
            channels: ``(workspace_id, channel)`` pairs.
            namespace: Namespace to read, or ``None``/empty for every one.
            limit: Maximum results.
            exclude_origin_workstream_id: Drop rows this workstream wrote.

        Returns:
            Entries ordered by creation time (newest first).
        """
        payload: dict = {
            "channels": self._channel_payload(channels),
            "namespace": namespace or "",
            "limit": limit,
        }
        if exclude_origin_workstream_id:
            payload["exclude_origin_workstream_id"] = exclude_origin_workstream_id
        result = self._post("/api/memory/branch", payload, idempotent=True)
        return self._unwrap(result, "results")

    def search_by_origin_job(
        self,
        origin_job_id: str,
        origin_kind: Optional[str] = None,
        exclude_origin_kind: Optional[str] = None,
        limit: int = 10,
    ) -> list[dict]:
        """The newest memories one job wrote, in any destination.

        Args:
            origin_job_id: The writing job.
            origin_kind: Only rows of this origin kind.
            exclude_origin_kind: Leave out rows of this origin kind.
            limit: Maximum results.

        Returns:
            Entries ordered by creation time (newest first).
        """
        payload: dict = {"origin_job_id": origin_job_id, "namespace": "", "limit": limit}
        if origin_kind:
            payload["origin_kind"] = origin_kind
        if exclude_origin_kind:
            payload["exclude_origin_kind"] = exclude_origin_kind
        result = self._post("/api/memory/branch", payload, idempotent=True)
        return self._unwrap(result, "results")

    def search_by_branch(
        self,
        repo_url: str,
        branch: str,
        namespace: Optional[str] = "default",
        limit: int = 20,
    ) -> list[dict]:
        """Non-semantic lookup of memories by branch.

        Args:
            repo_url: Repository URL to match.
            branch: Branch name to match.
            namespace: Namespace to search within. Pass ``None`` or an empty
                string to search across every namespace and receive the
                combined result sorted newest-first.
            limit: Maximum results.

        Returns:
            List of memory entries ordered by creation time (newest first).
        """
        payload = {
            "repo_url": repo_url,
            "branch": branch,
            "namespace": "" if not namespace else namespace,
            "limit": limit,
        }
        result = self._post("/api/memory/branch", payload, idempotent=True)
        return self._unwrap(result, "results")

    def delete(self, entry_id: str, namespace: str = "default") -> dict:
        """Delete a memory entry by ID.

        Args:
            entry_id: The UUID of the entry to delete.
            namespace: The namespace the entry belongs to.

        A DELETE is retried after a 5xx answer or a failure that leaves open
        whether the server received it. When such an attempt did commit, the
        retry finds the id gone and ar-memory answers 404; that answer, and
        only on a retry that follows such a failure, reports the delete as
        done, with ``repeated`` set.

        Returns:
            Status of the deletion.

        Raises:
            MemoryServerError: If no such entry exists; ar-memory answers
                an unknown id with a 404.
        """
        result = self._request(
            "DELETE",
            f"/api/memory/{quote(entry_id, safe='')}?namespace={quote(namespace, safe='')}",
            idempotent=True,
            settled_status=404,
        )
        if result is None:
            return {"deleted": True, "id": entry_id, "namespace": namespace, "repeated": True}
        return result

    def list_entries(
        self,
        namespace: str = "default",
        tag: Optional[str] = None,
        limit: int = 20,
        offset: int = 0,
    ) -> list[dict]:
        """List memory entries, newest first.

        Args:
            namespace: Namespace to list from.
            tag: Optional tag to filter by.
            limit: Maximum number of entries.
            offset: Number of entries to skip for pagination.

        Returns:
            List of memory entries ordered by creation time.
        """
        params: dict = {"namespace": namespace, "limit": limit, "offset": offset}
        if tag:
            params["tag"] = tag
        result = self._get(f"/api/memory/list?{urlencode(params)}")
        return self._unwrap(result, "entries")

    def namespace_stats(
        self,
        repo_url: Optional[str] = None,
        branch: Optional[str] = None,
        workspace_id: Optional[str] = None,
        channel: Optional[str] = None,
    ) -> list[dict]:
        """List every namespace with its entry count and most-recent timestamp.

        Args:
            repo_url: Optional repository URL filter.
            branch: Optional branch name filter.
            workspace_id: Workspace of ``channel``.
            channel: Count this channel's rows instead of branch rows.

        Returns:
            List of dicts ``{namespace, count, latest_created_at, latest_id}``
            ordered newest-namespace-first.
        """
        params: dict = {}
        for key, value in (("repo_url", repo_url), ("branch", branch),
                           ("workspace_id", workspace_id), ("channel", channel)):
            if value:
                params[key] = value
        path = "/api/memory/namespaces"
        if params:
            path += f"?{urlencode(params)}"
        result = self._get(path)
        return self._unwrap(result, "namespaces")

    def health(self) -> dict:
        """Health check for the ar-memory server.

        Returns:
            Dictionary with server status, version, namespace list, and entry count.

        Raises:
            ConnectionError: If the server is unreachable.
        """
        return self._get("/api/health", timeout=_HEALTH_TIMEOUT)

    def bulk_import(
        self,
        entries: list[dict],
        source: str = "migration",
        dedup_strategy: str = "skip",
    ) -> dict:
        """Import entries in bulk.

        Args:
            entries: List of entry dicts to import.
            source: Source identifier for the import.
            dedup_strategy: "skip", "overwrite", or "rename".

        Returns:
            Dictionary with imported/skipped/error counts.
        """
        payload = {
            "entries": entries,
            "source": source,
            "dedup_strategy": dedup_strategy,
        }
        return self._post("/api/memory/import", payload, timeout=60)

    # -----------------------------------------------------------------
    # Internal HTTP methods
    # -----------------------------------------------------------------

    @staticmethod
    def _unwrap(result: dict | list, key: str) -> list:
        """Extract the list a listing endpoint returns under ``key``.

        Args:
            result: The parsed response body.
            key: The field that holds the list.

        Returns:
            The list itself, or ``result`` when it already is one.

        Raises:
            MemoryResponseError: If the body is a dict without ``key`` — an
                error answer (``{"ok": false, "error": ...}``) or an
                unexpected shape — so it never stands in for the list.
        """
        if isinstance(result, list):
            return result
        if isinstance(result, dict) and isinstance(result.get(key), list):
            return result[key]
        message = result.get("error") if isinstance(result, dict) else None
        raise MemoryResponseError(str(message or f"response has no '{key}' list"))

    @staticmethod
    def _never_reached_server(error: BaseException) -> bool:
        """Whether a transport failure proves the request was never received.

        A refused connection or an unresolvable host fails before any byte
        of the request is sent, so repeating even a write is harmless. A
        timeout, a reset, or any other failure may have happened after the
        server read and committed the request, so it proves nothing.

        Args:
            error: The exception ``urlopen`` or the response read raised.

        Returns:
            True only for a refused connection or a name-resolution failure,
            whether raised bare or wrapped in a :class:`URLError`.
        """
        cause = error.reason if isinstance(error, URLError) else error
        return isinstance(cause, (ConnectionRefusedError, socket.gaierror))

    def _get(self, path: str, timeout: int = _REQUEST_TIMEOUT) -> dict | list:
        """GET a JSON resource from the ar-memory server."""
        return self._request("GET", path, timeout=timeout, idempotent=True)

    def _post(
        self,
        path: str,
        payload: dict,
        timeout: int = _REQUEST_TIMEOUT,
        idempotent: bool = False,
    ) -> dict | list:
        """POST a JSON payload to the ar-memory server.

        Args:
            path: URL path.
            payload: JSON body.
            timeout: Request timeout in seconds.
            idempotent: True for a read carried over POST (a search), whose
                5xx answer may be retried; False for a write, which may
                already have been committed when the 5xx was answered.
        """
        return self._request("POST", path, payload=payload, timeout=timeout,
                             idempotent=idempotent)

    def _request(
        self,
        method: str,
        path: str,
        payload: Optional[dict] = None,
        timeout: int = _REQUEST_TIMEOUT,
        idempotent: bool = False,
        settled_status: Optional[int] = None,
    ) -> dict | list | None:
        """Make an HTTP request with retry logic.

        Args:
            method: HTTP method.
            path: URL path.
            payload: Optional JSON body.
            timeout: Request timeout in seconds.
            idempotent: Whether repeating the request is harmless. A 5xx
                answer, a timeout, or a connection dropped mid-exchange is
                retried only when it is; a write carries no idempotency key,
                so retrying it could store it twice. A write is retried only
                after a failure that proves the server never received it
                (see :meth:`_never_reached_server`).
            settled_status: A status that, answered to a retry after an
                attempt that may have been committed, means that attempt
                succeeded (a 404 to a repeated DELETE).

        Returns:
            Parsed JSON response, or ``None`` when ``settled_status`` was
            answered to such a retry.

        Raises:
            MemoryServerError: If the server answers with any status of 400
                or above. A 4xx answer, and a 5xx answer to a request that
                is not idempotent, is raised at once; a 5xx answer to an
                idempotent request is retried and raised when the retries
                are spent.
            ConnectionError: If the server is unreachable after retries, or
                at once when a request that is not idempotent fails in a way
                that leaves open whether the server received it.
        """
        url = self._base_url.rstrip("/") + path
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8") if payload else None
        headers = {"Accept": "application/json"}
        if data:
            headers["Content-Type"] = "application/json; charset=utf-8"

        # The bearer token, and for a delegating client the scope of the
        # caller it acts for.
        scope = self._scope_provider() if self._scope_provider is not None else False
        headers.update(auth_headers(workspace_ids=scope))

        last_error = None
        # Whether an earlier attempt may have been committed by the server.
        maybe_committed = False
        for attempt in range(_MAX_RETRIES + 1):
            try:
                req = Request(url, data=data, headers=headers, method=method)
                with urlopen(req, timeout=timeout) as resp:
                    body = resp.read().decode("utf-8")
                    if not body:
                        return {"ok": True}
                    return json.loads(body)
            except HTTPError as e:
                if maybe_committed and settled_status is not None and e.code == settled_status:
                    return None
                last_error = MemoryServerError.from_http_error(e)
                if e.code < 500 or not idempotent:
                    raise last_error from e
                maybe_committed = True
            except (URLError, OSError, TimeoutError) as e:
                last_error = ConnectionError(
                    f"ar-memory unreachable at {url}: {e}"
                )
                reached = not self._never_reached_server(e)
                if not idempotent and reached:
                    raise last_error from e
                maybe_committed = maybe_committed or reached

            if attempt < _MAX_RETRIES:
                time.sleep(_RETRY_DELAY)

        raise last_error


def _ping(url: str) -> bool:
    """Check if a URL responds to a health check."""
    try:
        req = Request(f"{url}/api/health", method="GET")
        with urlopen(req, timeout=_HEALTH_TIMEOUT) as resp:
            data = json.loads(resp.read())
            return data.get("ok", False)
    except (URLError, OSError, TimeoutError, json.JSONDecodeError):
        return False


def _discover_memory_server() -> str:
    """Auto-discover the ar-memory HTTP server.

    Tries in order:
    1. AR_MEMORY_URL environment variable
    2. Same host as FlowTree controller (AR_CONTROLLER_URL) + port 8020
    3. localhost:8020
    4. mac-studio:8020
    5. Docker host (host.docker.internal:8020) if in a container

    Returns:
        The first responding server URL.

    Raises:
        ConnectionError: If no server is found.
    """
    from urllib.parse import urlparse

    # 1. Explicit environment variable
    explicit_url = os.environ.get("AR_MEMORY_URL", "").strip()
    if explicit_url:
        if _ping(explicit_url):
            log.info("ar-memory found via AR_MEMORY_URL: %s", explicit_url)
            return explicit_url
        log.warning(
            "AR_MEMORY_URL=%s is set but server is not responding", explicit_url
        )

    # 2. Same host as FlowTree controller
    controller_url = os.environ.get("AR_CONTROLLER_URL", "").strip()
    if controller_url:
        host = urlparse(controller_url).hostname
        if host:
            url = f"http://{host}:{_DEFAULT_PORT}"
            if _ping(url):
                log.info("ar-memory found via controller host: %s", url)
                return url

    # 3. Localhost
    localhost_url = f"http://localhost:{_DEFAULT_PORT}"
    if _ping(localhost_url):
        log.info("ar-memory found on localhost: %s", localhost_url)
        return localhost_url

    # 4. Known infrastructure host
    mac_studio_url = f"http://mac-studio:{_DEFAULT_PORT}"
    if _ping(mac_studio_url):
        log.info("ar-memory found on mac-studio: %s", mac_studio_url)
        return mac_studio_url

    # 5. Docker host (container environment)
    in_container = (
        os.path.exists("/.dockerenv") or os.path.exists("/run/.containerenv")
    )
    if in_container:
        docker_url = f"http://host.docker.internal:{_DEFAULT_PORT}"
        if _ping(docker_url):
            log.info("ar-memory found via Docker host: %s", docker_url)
            return docker_url

    raise ConnectionError(
        "ar-memory server not found. Start the server or set AR_MEMORY_URL. "
        f"Tried: {explicit_url or '(not set)'}, "
        f"{controller_url + ' host' if controller_url else '(no controller)'}, "
        f"localhost:{_DEFAULT_PORT}, mac-studio:{_DEFAULT_PORT}"
        + (f", host.docker.internal:{_DEFAULT_PORT}" if in_container else "")
    )
