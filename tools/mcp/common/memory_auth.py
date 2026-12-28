"""
How a client authenticates to ar-memory and asserts a workspace scope.

ar-memory reads its tokens from ``AR_MEMORY_TOKEN_FILE`` (see
``tools/mcp/memory/access.py``). A client holds one token value from that
file in ``AR_MEMORY_TOKEN``. The legacy shared ``AR_MEMORY_AUTH_TOKEN`` is
still read when ``AR_MEMORY_TOKEN`` is unset, so a deployment can move to
the token file without changing every client at once.

A *delegating* client (ar-manager, the controller) also sends
:data:`SCOPE_HEADER` with the workspace scope of the caller it acts for, and
proves the claim with :data:`DELEGATION_HEADER`: a short-lived HMAC over the
exact scope value, keyed by the secret in :data:`DELEGATION_SECRET_ENV` that
only the delegating services and ar-memory hold. ar-memory refuses a claimed
scope without a valid delegation, so holding a delegating bearer token alone
does not let a caller choose its workspaces.
"""

import hashlib
import hmac
import os
import time
from typing import Iterable, Optional

# Environment variable holding this client's ar-memory bearer token.
CLIENT_TOKEN_ENV = "AR_MEMORY_TOKEN"

# The single shared token that predates the token file.
LEGACY_TOKEN_ENV = "AR_MEMORY_AUTH_TOKEN"

# Header a delegating token uses to assert the scope of the caller it acts for.
SCOPE_HEADER = "X-AR-Workspace-Scopes"

# The unrestricted scope.
ALL_WORKSPACES = "*"

# Header carrying the signed delegation that proves a SCOPE_HEADER claim.
DELEGATION_HEADER = "X-AR-Workspace-Delegation"

# Environment variable holding the delegation secret shared with ar-memory.
DELEGATION_SECRET_ENV = "AR_MEMORY_DELEGATION_SECRET"

# Version tag of the signed message and of the delegation header value.
DELEGATION_VERSION = "v1"

# How long a delegation a client signs stays valid, in seconds.
DELEGATION_TTL_SECONDS = 300


def delegation_secret() -> str:
    """The delegation secret from :data:`DELEGATION_SECRET_ENV`, or ``""``."""
    return os.environ.get(DELEGATION_SECRET_ENV, "").strip()


def delegation_signature(secret: str, scope_value: str, expires: int) -> str:
    """The hex HMAC-SHA256 that binds a scope claim to its expiry.

    The signed message is ``v1``, the scope header value exactly as sent, and
    the expiry in Unix seconds, joined by newlines. The controller signs the
    same message (``io.flowtree.channel.MemoryService``).

    Args:
        secret: The shared delegation secret.
        scope_value: The :data:`SCOPE_HEADER` value.
        expires: The expiry, in Unix seconds.

    Returns:
        The lower-case hex digest.
    """
    message = f"{DELEGATION_VERSION}\n{scope_value}\n{int(expires)}"
    return hmac.new(secret.encode("utf-8"), message.encode("utf-8"),
                    hashlib.sha256).hexdigest()


def sign_delegation(secret: str, scope_value: str, expires: Optional[int] = None) -> str:
    """The :data:`DELEGATION_HEADER` value proving a claim of ``scope_value``.

    Args:
        secret: The shared delegation secret.
        scope_value: The :data:`SCOPE_HEADER` value being claimed.
        expires: The expiry in Unix seconds; defaults to
            :data:`DELEGATION_TTL_SECONDS` from now.

    Returns:
        ``v1.<expires>.<hex signature>``.
    """
    if expires is None:
        expires = int(time.time()) + DELEGATION_TTL_SECONDS
    signature = delegation_signature(secret, scope_value, expires)
    return f"{DELEGATION_VERSION}.{int(expires)}.{signature}"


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


def auth_headers(token: Optional[str] = None, workspace_ids=False,
                 secret: Optional[str] = None) -> dict:
    """Headers that authenticate a request and optionally assert a scope.

    Args:
        token: The bearer token; defaults to :func:`client_token`.
        workspace_ids: ``False`` (the default) sends no scope header;
            otherwise the scope to assert, as :func:`format_scope` takes it.
        secret: The delegation secret that signs an asserted scope; defaults
            to :func:`delegation_secret`. Without one the scope is sent
            unsigned, and ar-memory refuses it.

    Returns:
        A header dict, empty when there is neither token nor scope.
    """
    headers = {}
    value = token if token is not None else client_token()
    if value:
        headers["Authorization"] = f"Bearer {value}"
    if workspace_ids is not False:
        scope_value = format_scope(workspace_ids)
        headers[SCOPE_HEADER] = scope_value
        key = secret if secret is not None else delegation_secret()
        if key:
            headers[DELEGATION_HEADER] = sign_delegation(key, scope_value)
    return headers
