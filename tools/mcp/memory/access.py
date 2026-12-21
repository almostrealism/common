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
caller it acts for, and the effective scope of the request is the token's
scope intersected with that assertion. A delegating token that sends no
header gets an empty scope, never its own full scope. A non-delegating
token's header is ignored.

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
from dataclasses import dataclass
from typing import Optional

# The header name and wildcard are owned by tools/mcp/common/memory_auth.py,
# which the clients that send them use too.
_COMMON_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "common")
if _COMMON_DIR not in sys.path:
    sys.path.insert(0, _COMMON_DIR)

from memory_auth import ALL_WORKSPACES, SCOPE_HEADER

log = logging.getLogger(__name__)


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
    accepted, and a scope header (from any caller) can only narrow the
    unrestricted scope. That is the pre-channel behaviour, kept so an
    unconfigured development server still works; a deployment that stores
    channel memories configures a token file.
    """

    def __init__(self, tokens: list[TokenEntry]):
        self._tokens = [t for t in tokens if t.value]

    @property
    def enabled(self) -> bool:
        """Whether any token is configured."""
        return bool(self._tokens)

    @classmethod
    def from_environment(
        cls,
        token_file: Optional[str] = None,
        legacy_token: Optional[str] = None,
    ) -> "AccessControl":
        """Load tokens from ``AR_MEMORY_TOKEN_FILE`` or the legacy shared token.

        Args:
            token_file: Path of the token file. Defaults to the
                ``AR_MEMORY_TOKEN_FILE`` environment variable.
            legacy_token: The single shared ``AR_MEMORY_AUTH_TOKEN``, used
                only when no token file is configured. It becomes a
                delegating ``"*"`` token, so a caller that asserts a scope is
                confined to it and one that asserts none sees no channel rows.

        Returns:
            The configured access control.

        Raises:
            ValueError: If the token file cannot be read or parsed. A
                configured but unreadable file must not silently turn
                authentication off.
        """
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
            return cls(tokens)
        legacy = (legacy_token if legacy_token is not None
                  else os.environ.get("AR_MEMORY_AUTH_TOKEN", "")).strip()
        if legacy:
            return cls([TokenEntry(legacy, "legacy-shared-token", None, True)])
        return cls([])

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

    @staticmethod
    def effective_scope(entry: Optional[TokenEntry], header: Optional[str]) -> Optional[frozenset]:
        """The workspace scope a request acts with.

        Args:
            entry: The authenticated token, or ``None`` with authentication off.
            header: The ``X-AR-Workspace-Scopes`` value, or ``None``.

        Returns:
            ``None`` for every workspace, else the frozenset of ids.
        """
        if header is not None and not header.strip():
            asserted: Optional[frozenset] = frozenset()
        else:
            asserted = parse_scope(header) if header is not None else None
        if entry is None:
            return asserted
        if not entry.delegating:
            return entry.workspace_scope
        if header is None:
            return frozenset()
        return intersect_scopes(entry.workspace_scope, asserted)
