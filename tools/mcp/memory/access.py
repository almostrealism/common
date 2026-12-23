"""
Authentication and workspace scope for the ar-memory HTTP API.

Callers present a bearer token from a token file in the ar-manager format::

    {"tokens": [
        {"value": "...", "label": "controller", "workspaceScopes": "*",
         "delegating": true},
        {"value": "...", "label": "qa-census", "workspaceScopes": ["main"]}
    ]}

``workspaceScopes`` is ``"*"`` (every workspace) or a list of workspace ids;
an absent or empty value means ``"*"``, as it does in ar-manager. A
*delegating* token belongs to a service acting for someone else (ar-manager,
the controller). It sends ``X-AR-Workspace-Scopes`` with the scope of the
caller it acts for, and proves that claim with ``X-AR-Workspace-Delegation``:
a short-lived HMAC over the exact header value, keyed by the delegation
secret (``AR_MEMORY_DELEGATION_SECRET``) that only the delegating services
and this server hold (see ``tools/mcp/common/memory_auth.py``). The effective
scope of the request is the token's scope intersected with a verified claim.

Every request that cannot be verified gets the empty scope, never a wider
one: a delegating token that sends no claim, or a claim whose delegation is
missing, malformed, expired, signed with another secret or signed for another
scope; any delegated claim while the server has no delegation secret; and
every request while no token is configured. A non-delegating token's header
is ignored.

Scope governs channel rows only. Legacy branch rows (``channel IS NULL``)
are served as before, whatever the scope.

A scope is represented as ``None`` (every workspace) or a ``frozenset`` of
workspace ids.
"""

import hmac
import json
import logging
import os
import sys
import time
from dataclasses import dataclass
from typing import Optional

# The header name and wildcard are owned by tools/mcp/common/memory_auth.py,
# which the clients that send them use too.
_COMMON_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "common")
if _COMMON_DIR not in sys.path:
    sys.path.insert(0, _COMMON_DIR)

from memory_auth import ALL_WORKSPACES, DELEGATION_HEADER, DELEGATION_TTL_SECONDS
from memory_auth import DELEGATION_VERSION, SCOPE_HEADER, delegation_signature
from memory_auth import delegation_secret as configured_delegation_secret

log = logging.getLogger(__name__)

# Clock difference tolerated between a delegating service and this server.
_CLOCK_SKEW_SECONDS = 60


def parse_scope(value) -> Optional[frozenset]:
    """Parse a scope from a token file value or a header value.

    Args:
        value: ``"*"``, a list of ids, or a comma-separated string of ids.
            ``None``, an empty string and an empty list mean every workspace.

    Returns:
        ``None`` for every workspace, else the frozenset of workspace ids.
    """
    if value is None:
        return None
    if isinstance(value, str):
        text = value.strip()
        if not text or text == ALL_WORKSPACES:
            return None
        items = [part.strip() for part in text.split(",")]
    elif isinstance(value, list):
        if not value:
            return None
        items = [str(part).strip() for part in value]
    else:
        raise ValueError(f"invalid workspace scope: {value!r}")
    if ALL_WORKSPACES in items:
        return None
    return frozenset(item for item in items if item)


def intersect_scopes(a: Optional[frozenset], b: Optional[frozenset]) -> Optional[frozenset]:
    """Intersect two scopes, where ``None`` is the unrestricted scope."""
    if a is None:
        return b
    if b is None:
        return a
    return a & b


@dataclass(frozen=True)
class TokenEntry:
    """One configured bearer token.

    Attributes:
        value: The secret token value.
        label: A name for logs and audit.
        workspace_scope: ``None`` for every workspace, else the ids.
        delegating: Whether the token acts for other callers and so asserts
            their scope with :data:`SCOPE_HEADER`.
    """

    value: str
    label: str
    workspace_scope: Optional[frozenset]
    delegating: bool

    @classmethod
    def from_dict(cls, data: dict) -> "TokenEntry":
        """Build an entry from one item of a token file's ``tokens`` list."""
        return cls(
            value=str(data.get("value", "")),
            label=str(data.get("label", "unlabeled")),
            workspace_scope=parse_scope(data.get("workspaceScopes")),
            delegating=bool(data.get("delegating", False)),
        )


class AccessControl:
    """Authenticates requests and computes their effective workspace scope.

    With no tokens configured, authentication is off: every request is
    accepted, but no caller is verifiable, so every request gets the empty
    scope. Branch rows are served as before; channel rows and the workspace
    routes need a configured token.

    Args:
        tokens: The configured bearer tokens.
        delegation_secret: The secret that signs delegated scope claims.
            Empty means no delegated claim can be verified, so every one is
            refused.
    """

    def __init__(self, tokens: list[TokenEntry], delegation_secret: str = ""):
        self._tokens = [t for t in tokens if t.value]
        self._delegation_secret = delegation_secret or ""

    @property
    def enabled(self) -> bool:
        """Whether any token is configured."""
        return bool(self._tokens)

    @classmethod
    def from_environment(
        cls,
        token_file: Optional[str] = None,
        legacy_token: Optional[str] = None,
        delegation_secret: Optional[str] = None,
    ) -> "AccessControl":
        """Load tokens from ``AR_MEMORY_TOKEN_FILE`` or the legacy shared token.

        Args:
            token_file: Path of the token file. Defaults to the
                ``AR_MEMORY_TOKEN_FILE`` environment variable.
            legacy_token: The single shared ``AR_MEMORY_AUTH_TOKEN``, used
                only when no token file is configured. It becomes a
                delegating ``"*"`` token, so a caller that asserts a scope is
                confined to it and one that asserts none sees no channel rows.
            delegation_secret: The secret that verifies delegated claims.
                Defaults to the ``AR_MEMORY_DELEGATION_SECRET`` environment
                variable.

        Returns:
            The configured access control.

        Raises:
            ValueError: If the token file cannot be read or parsed. A
                configured but unreadable file must not silently turn
                authentication off.
        """
        secret = (delegation_secret if delegation_secret is not None
                  else configured_delegation_secret())
        path = token_file if token_file is not None else os.environ.get(
            "AR_MEMORY_TOKEN_FILE", "").strip()
        if path:
            try:
                with open(path, encoding="utf-8") as handle:
                    data = json.load(handle)
            except (OSError, json.JSONDecodeError) as exc:
                raise ValueError(f"cannot load AR_MEMORY_TOKEN_FILE {path}: {exc}") from exc
            tokens = [TokenEntry.from_dict(item) for item in data.get("tokens", [])]
            log.info("loaded %d ar-memory token(s) from %s", len(tokens), path)
            return cls(tokens, secret)
        legacy = (legacy_token if legacy_token is not None
                  else os.environ.get("AR_MEMORY_AUTH_TOKEN", "")).strip()
        if legacy:
            return cls([TokenEntry(legacy, "legacy-shared-token", None, True)], secret)
        return cls([], secret)

    @property
    def verifies_delegation(self) -> bool:
        """Whether a delegation secret is configured, so delegated claims can be verified."""
        return bool(self._delegation_secret)

    def authenticate(self, authorization: str) -> tuple[bool, Optional[TokenEntry]]:
        """Match an ``Authorization`` header against the configured tokens.

        Returns:
            ``(accepted, entry)``. With authentication off every request is
            accepted with no entry.
        """
        if not self.enabled:
            return True, None
        if not authorization.startswith("Bearer "):
            return False, None
        presented = authorization[7:].strip()
        for entry in self._tokens:
            if hmac.compare_digest(presented, entry.value):
                return True, entry
        return False, None

    def effective_scope(
        self,
        entry: Optional[TokenEntry],
        header: Optional[str],
        delegation: Optional[str],
        now: Optional[float] = None,
    ) -> Optional[frozenset]:
        """The workspace scope a request acts with.

        Args:
            entry: The authenticated token, or ``None`` with authentication off.
            header: The ``X-AR-Workspace-Scopes`` value, or ``None``.
            delegation: The ``X-AR-Workspace-Delegation`` value, or ``None``.
            now: The current Unix time; defaults to the clock.

        Returns:
            ``None`` for every workspace, else the frozenset of ids. Any
            request that cannot be verified gets the empty frozenset.
        """
        if entry is None:
            return frozenset()
        if not entry.delegating:
            return entry.workspace_scope
        if header is None:
            return frozenset()
        reason = self._delegation_refusal(header, delegation, time.time() if now is None else now)
        if reason is not None:
            log.warning("refused delegated workspace claim of token %s: %s", entry.label, reason)
            return frozenset()
        asserted = parse_scope(header) if header.strip() else frozenset()
        return intersect_scopes(entry.workspace_scope, asserted)

    def _delegation_refusal(self, header: str, delegation: Optional[str],
                            now: float) -> Optional[str]:
        """Why a delegated claim of ``header`` is not proven, or ``None`` when it is.

        The returned reason never contains the delegation or the secret.
        """
        if not self._delegation_secret:
            return "no delegation secret is configured on this server"
        if not delegation:
            return "no delegation was sent"
        parts = delegation.strip().split(".")
        if len(parts) != 3 or parts[0] != DELEGATION_VERSION or not parts[1].isdigit():
            return "the delegation is malformed"
        expires = int(parts[1])
        if expires < now:
            return "the delegation has expired"
        if expires > now + DELEGATION_TTL_SECONDS + _CLOCK_SKEW_SECONDS:
            return "the delegation outlives the permitted lifetime"
        expected = delegation_signature(self._delegation_secret, header, expires)
        if not hmac.compare_digest(expected, parts[2]):
            return "the delegation signature does not match the claimed scope"
        return None
