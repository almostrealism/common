"""The GitHub token permissions the manager's tools may name, and nothing else.

Every GitHub request the tools make goes through the controller's proxy, which
authenticates with one fine-grained personal access token per org
(``githubOrgs`` in the controller's ``workstreams.yaml``). When GitHub refuses
a request with HTTP 403, :func:`permission_error` explains the refusal. It may
name only a permission that exists for that credential type:
:data:`REPOSITORY_PERMISSIONS` is the complete list of repository permissions
GitHub documents for fine-grained personal access tokens, copied from
:data:`PERMISSIONS_DOCUMENTATION`, and :func:`permission` refuses any other
name when the endpoint table below is built, so a table entry naming a
permission that does not exist fails at import.

Settled, and the reason this module exists: **a fine-grained personal access
token has no "Checks" permission.** GitHub's reference for
``GET /repos/{owner}/{repo}/commits/{ref}/check-runs``
(:data:`CHECK_RUNS_DOCUMENTATION`) lists only GitHub App user access tokens
and GitHub App installation access tokens, which have a "Checks" permission,
and says the endpoint can be used without those permissions only for public
resources. So the check runs read on a public repository and are refused on a
private one, and no setting of this token can change that. The endpoint is
therefore in :data:`UNAVAILABLE_ENDPOINTS`, never in
:data:`ENDPOINT_PERMISSIONS`; CI on a private repository is judged from the
workflow runs of the head commit and their jobs ("Actions"). Advice to grant
a "Checks" permission has been written into these tools more than once by
someone reasoning "a 403 means a missing permission"; ``test_github_permissions``
fails if it comes back.
"""

import re
from typing import Optional

# The credential type the controller's proxy authenticates with.
CREDENTIAL_TYPE = "fine-grained personal access token"

# Where REPOSITORY_PERMISSIONS was taken from.
PERMISSIONS_DOCUMENTATION = ("https://docs.github.com/en/rest/authentication/"
                             "permissions-required-for-fine-grained-personal-access-tokens")

# The reference page for the check-runs endpoints, naming the token types they serve.
CHECK_RUNS_DOCUMENTATION = "https://docs.github.com/en/rest/checks/runs"

# Every repository permission of a fine-grained personal access token, named
# exactly as PERMISSIONS_DOCUMENTATION names them. There is no "Checks" entry.
REPOSITORY_PERMISSIONS = frozenset({
    "Actions", "Administration", "Agent secrets", "Agent variables",
    "Artifact metadata", "Attestations", "Code quality", "Code scanning alerts",
    "Codespaces", "Codespaces lifecycle admin", "Codespaces metadata",
    "Codespaces secrets", "Commit statuses", "Contents", "Copilot agent settings",
    "Custom properties", "Dependabot alerts", "Dependabot secrets", "Deployments",
    "Environments", "GitHub App installation repository access", "Issues",
    "Metadata", "Pages", "Pull requests", "Repository creation",
    "Repository security advisories", "Secret scanning alerts", "Secrets",
    "Variables", "Webhooks", "Workflows",
})

# The access levels GitHub offers for a repository permission.
ACCESS_LEVELS = ("Read-only", "Read and write")


def permission(name: str, access: str) -> str:
    """The text naming one permission at one access level, as GitHub shows it.

    Args:
        name: A permission from :data:`REPOSITORY_PERMISSIONS`.
        access: One of :data:`ACCESS_LEVELS`.

    Returns:
        ``"<name>: <access>"``, e.g. ``"Actions: Read-only"``.

    Raises:
        ValueError: when ``name`` is not a permission of the credential type
            or ``access`` is not an access level, so advice naming a
            permission that does not exist can never be built.
    """
    if name not in REPOSITORY_PERMISSIONS:
        raise ValueError(f"'{name}' is not a repository permission of a "
                         f"{CREDENTIAL_TYPE} (see {PERMISSIONS_DOCUMENTATION})")
    if access not in ACCESS_LEVELS:
        raise ValueError(f"'{access}' is not a GitHub access level")
    return f"{name}: {access}"


def either(*permissions: str) -> str:
    """Several permissions, any one of which GitHub accepts for an endpoint."""
    first, *rest = permissions
    return first + "".join(f" (or {other})" for other in rest)


_REPO = r"^/repos/[^/]+/[^/]+"

# Settled: check runs serve only GitHub App tokens, so no permission of this
# token reads them on a private repository. Never move this entry to
# ENDPOINT_PERMISSIONS; see the module docstring and CHECK_RUNS_DOCUMENTATION.
UNAVAILABLE_ENDPOINTS = (
    (("GET",), _REPO + r"/commits/[^/]+/check-runs$",
     "GET /repos/{owner}/{repo}/commits/{ref}/check-runs", CHECK_RUNS_DOCUMENTATION),
)

# (methods, path pattern, endpoint, permission) for each endpoint the tools
# call; the first match wins. Every permission is built by ``permission``, so
# a name that does not exist for this token type fails at import.
ENDPOINT_PERMISSIONS = (
    (("GET",), _REPO + r"/commits/[^/]+/status$",
     "GET /repos/{owner}/{repo}/commits/{ref}/status",
     permission("Commit statuses", "Read-only")),
    (("GET",), _REPO + r"/actions/runs/\d+/jobs$",
     "GET /repos/{owner}/{repo}/actions/runs/{run_id}/jobs",
     permission("Actions", "Read-only")),
    (("GET",), _REPO + r"/actions/(runs|workflows/[^/]+/runs)$",
     "GET /repos/{owner}/{repo}/actions/runs", permission("Actions", "Read-only")),
    (("GET",), _REPO + r"/actions/.+$",
     "GET /repos/{owner}/{repo}/actions/...", permission("Actions", "Read-only")),
    (("POST",), _REPO + r"/actions/.+$",
     "POST /repos/{owner}/{repo}/actions/...", permission("Actions", "Read and write")),
    (("GET",), _REPO + r"/issues/\d+/comments$",
     "GET /repos/{owner}/{repo}/issues/{number}/comments",
     either(permission("Pull requests", "Read-only"),
            permission("Issues", "Read-only"))),
    (("POST",), _REPO + r"/issues/\d+/comments$",
     "POST /repos/{owner}/{repo}/issues/{number}/comments",
     either(permission("Pull requests", "Read and write"),
            permission("Issues", "Read and write"))),
    (("PUT",), _REPO + r"/pulls/\d+/merge$",
     "PUT /repos/{owner}/{repo}/pulls/{number}/merge",
     permission("Contents", "Read and write")),
    (("GET",), _REPO + r"/pulls(/.*)?$",
     "GET /repos/{owner}/{repo}/pulls/...", permission("Pull requests", "Read-only")),
    (("POST", "PATCH", "PUT"), _REPO + r"/pulls(/.*)?$",
     "{method} /repos/{owner}/{repo}/pulls/...",
     permission("Pull requests", "Read and write")),
    (("GET",), _REPO + r"/rules/branches/.+$",
     "GET /repos/{owner}/{repo}/rules/branches/{branch}",
     permission("Metadata", "Read-only")),
    (("GET",), _REPO + r"/branches/.+$",
     "GET /repos/{owner}/{repo}/branches/{branch}", permission("Contents", "Read-only")),
    (("GET",), _REPO + r"/contents/.*$",
     "GET /repos/{owner}/{repo}/contents/{path}", permission("Contents", "Read-only")),
)


def _match(table: tuple, method: str, path: str) -> Optional[tuple]:
    """The first entry of ``table`` whose methods and pattern match the request."""
    bare = path.split("?", 1)[0]
    for entry in table:
        if method.upper() in entry[0] and re.match(entry[1], bare):
            return entry
    return None


def required_permission(method: str, path: str) -> Optional[tuple]:
    """The endpoint and token permission a REST request needs.

    Args:
        method: The HTTP method.
        path: The GitHub API path, with or without a query string.

    Returns:
        ``(endpoint, permission)`` from :data:`ENDPOINT_PERMISSIONS`, or
        ``None`` for a request the table does not cover, including every
        endpoint of :data:`UNAVAILABLE_ENDPOINTS`.
    """
    entry = _match(ENDPOINT_PERMISSIONS, method, path)
    if entry is None:
        return None
    return entry[2].replace("{method}", method.upper()), entry[3]


def unavailable_endpoint(method: str, path: str) -> Optional[tuple]:
    """The endpoint and its documentation when the credential type cannot use it.

    Args:
        method: The HTTP method.
        path: The GitHub API path, with or without a query string.

    Returns:
        ``(endpoint, documentation URL)`` from :data:`UNAVAILABLE_ENDPOINTS`,
        or ``None`` when some permission of the credential type serves it.
    """
    entry = _match(UNAVAILABLE_ENDPOINTS, method, path)
    return None if entry is None else (entry[2], entry[3])


def _repository(path: str) -> tuple:
    """``(owner, "owner/repo")`` of a ``/repos/{owner}/{repo}/...`` path."""
    parts = path.split("?", 1)[0].split("/")
    owner = parts[2] if len(parts) > 2 else ""
    return owner, "/".join(parts[2:4]) if len(parts) > 3 else ""


def permission_error(method: str, path: str, error: dict) -> dict:
    """Explain a GitHub ``403`` refusal in terms of the credential type.

    GitHub's own message ("Resource not accessible by personal access token")
    says neither what is missing nor whether anything can be. Two cases:

    - The endpoint is one the credential type cannot use at all
      (:data:`UNAVAILABLE_ENDPOINTS`): the result says exactly that and that
      no token setting can change it, carries ``unavailable_to_credential``,
      ``endpoint``, ``repository`` and ``documentation``, and names no
      permission.
    - The endpoint needs a permission of :data:`ENDPOINT_PERMISSIONS`: the
      result names it and carries ``permission_error``, ``endpoint``,
      ``missing_permission``, ``repository`` and ``documentation``. That is
      a setting of the org's one token, changed once; retrying cannot help.

    Args:
        method: The HTTP method of the refused request.
        path: The GitHub API path of the refused request.
        error: The ``{"ok": False, "error": ...}`` dict for the refusal.

    Returns:
        ``error`` extended as above, or unchanged when neither table covers
        the endpoint.
    """
    owner, repository = _repository(path)
    unavailable = unavailable_endpoint(method, path)
    if unavailable is not None:
        endpoint, documentation = unavailable
        return dict(
            error,
            error=(f"{error['error']}. {endpoint} cannot be used with a "
                   f"{CREDENTIAL_TYPE} on a private repository: GitHub serves it "
                   "only to GitHub App tokens, or to anyone for public "
                   f"resources ({documentation}). This is not a setting of the "
                   "token, and no token setting can change it."),
            unavailable_to_credential=True,
            endpoint=endpoint,
            repository=repository,
            documentation=documentation,
        )
    needed = required_permission(method, path)
    if needed is None:
        return error
    endpoint, missing = needed
    return dict(
        error,
        error=(f"{error['error']}. {endpoint} needs the fine-grained token "
               f"permission '{missing}' on {repository}; the controller's "
               f"GitHub token for org '{owner}' (githubOrgs in workstreams.yaml) "
               "does not grant it there. Grant it on that token once: retrying "
               f"will not help ({PERMISSIONS_DOCUMENTATION})."),
        permission_error=True,
        endpoint=endpoint,
        missing_permission=missing,
        repository=repository,
        documentation=PERMISSIONS_DOCUMENTATION,
    )
