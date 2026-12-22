"""
How a client authenticates to ar-memory and asserts a workspace scope.

ar-memory reads its tokens from ``AR_MEMORY_TOKEN_FILE`` (see
``tools/mcp/memory/access.py``). A client holds one token value from that
file in ``AR_MEMORY_TOKEN``. The legacy shared ``AR_MEMORY_AUTH_TOKEN`` is
still read when ``AR_MEMORY_TOKEN`` is unset, so a deployment can move to
the token file without changing every client at once.

A *delegating* client (ar-manager, the controller) also sends
:data:`SCOPE_HEADER` with the workspace scope of the caller it acts for.
"""

import os
from typing import Iterable, Optional

# Environment variable holding this client's ar-memory bearer token.
CLIENT_TOKEN_ENV = "AR_MEMORY_TOKEN"

# The single shared token that predates the token file.
LEGACY_TOKEN_ENV = "AR_MEMORY_AUTH_TOKEN"

# Header a delegating token uses to assert the scope of the caller it acts for.
SCOPE_HEADER = "X-AR-Workspace-Scopes"

# The unrestricted scope.
ALL_WORKSPACES = "*"


def client_token(explicit: Optional[str] = None) -> str:
    """The bearer token this client presents to ar-memory.

    Args:
        explicit: A token given on a command line; wins when non-empty.

    Returns:
        The token, or an empty string when none is configured.
    """
    if explicit and explicit.strip():
        return explicit.strip()
    return (os.environ.get(CLIENT_TOKEN_ENV, "").strip()
            or os.environ.get(LEGACY_TOKEN_ENV, "").strip())


def format_scope(workspace_ids: Optional[Iterable[str]]) -> str:
    """Render a scope for :data:`SCOPE_HEADER`.

    Args:
        workspace_ids: ``None`` for every workspace, else the ids. An empty
            iterable renders as an empty header, which ar-memory reads as
            the empty scope.

    Returns:
        ``"*"`` or a comma-separated list of ids.
    """
    if workspace_ids is None:
        return ALL_WORKSPACES
    return ",".join(sorted(str(w) for w in workspace_ids))


def auth_headers(token: Optional[str] = None, workspace_ids=False) -> dict:
    """Headers that authenticate a request and optionally assert a scope.

    Args:
        token: The bearer token; defaults to :func:`client_token`.
        workspace_ids: ``False`` (the default) sends no scope header;
            otherwise the scope to assert, as :func:`format_scope` takes it.

    Returns:
        A header dict, empty when there is neither token nor scope.
    """
    headers = {}
    value = token if token is not None else client_token()
    if value:
        headers["Authorization"] = f"Bearer {value}"
    if workspace_ids is not False:
        headers[SCOPE_HEADER] = format_scope(workspace_ids)
    return headers
