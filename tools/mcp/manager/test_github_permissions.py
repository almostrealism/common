"""The guard on the token permissions the manager's tools may name.

Advice to grant the org's token a "Checks" permission has been written into
these tools more than once, by someone who saw the check runs refused on a
private repository and reasoned that a 403 means a missing permission. A
fine-grained personal access token has no such permission, and GitHub serves
the check-runs endpoint only to GitHub App tokens, so the advice can never be
followed. These tests pin the fact itself and fail on any remediation text
naming a permission the token type does not have. The reasoning is in the
module docstring of ``github_permissions`` and in the README section "The
GitHub credential and the permissions each read needs".
"""

import os
import re
import sys
import unittest

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

import github_permissions  # noqa: E402

SETTLED = (
    "This was settled; read the README section 'The GitHub credential and the "
    "permissions each read needs' and the module docstring of github_permissions "
    "before changing it. A fine-grained personal access token has no 'Checks' "
    "permission (" + github_permissions.PERMISSIONS_DOCUMENTATION + "), and the "
    "check-runs endpoint serves only GitHub App tokens, or public resources ("
    + github_permissions.CHECK_RUNS_DOCUMENTATION + ").")

CHECK_RUNS = "/repos/o/r/commits/abc/check-runs?per_page=100&page=1"

# A permission named in text: "<Name>: Read-only" or "<Name>: Read and write".
# TODO(review): prose like "The token needs Actions: Read-only" captures the leading words too.
_NAMED = re.compile(r"([A-Z][A-Za-z ]*?): (?:Read-only|Read and write)")

REFUSAL = {"ok": False,
           "error": "GitHub returned HTTP 403: Resource not accessible by "
                    "personal access token"}


def named_permissions(text: str) -> list:
    """Every permission name ``text`` names at an access level."""
    return _NAMED.findall(text)


def sample_path(endpoint: str) -> str:
    """A concrete request path for a documented endpoint of the table."""
    path = endpoint.split(" ", 1)[1]
    for placeholder, value in (("{owner}", "o"), ("{repo}", "r"), ("{ref}", "abc"),
                               ("{run_id}", "7"), ("{number}", "42"),
                               ("{branch}", "master"), ("{path}", "README.md")):
        path = path.replace(placeholder, value)
    return path.replace("...", "runs") if "/actions/" in path \
        else path.replace("/...", "/42")


class PermissionListTest(unittest.TestCase):
    """Every permission the tools can name exists for the credential type."""

    def test_checks_is_not_a_permission_of_the_token(self):
        self.assertNotIn("Checks", github_permissions.REPOSITORY_PERMISSIONS, SETTLED)
        with self.assertRaises(ValueError, msg=SETTLED):
            github_permissions.permission("Checks", "Read-only")

    def test_the_documented_permissions_are_listed(self):
        for name in ("Actions", "Commit statuses", "Contents", "Metadata",
                     "Pull requests", "Issues"):
            self.assertIn(name, github_permissions.REPOSITORY_PERMISSIONS)
        self.assertTrue(github_permissions.PERMISSIONS_DOCUMENTATION.startswith(
            "https://docs.github.com/"))

    def test_an_unknown_name_or_access_level_is_refused(self):
        for name, access in (("Statuses", "Read-only"), ("actions", "Read-only"),
                             ("Actions", "Read"), ("Actions", "Write")):
            with self.assertRaises(ValueError, msg=(name, access)):
                github_permissions.permission(name, access)
        self.assertEqual(github_permissions.permission("Actions", "Read-only"),
                         "Actions: Read-only")

    def test_every_table_entry_names_only_listed_permissions(self):
        for _, _, endpoint, text in github_permissions.ENDPOINT_PERMISSIONS:
            names = named_permissions(text)
            self.assertTrue(names, endpoint)
            for name in names:
                self.assertIn(name, github_permissions.REPOSITORY_PERMISSIONS,
                              f"{endpoint} names '{name}'. {SETTLED}")


class CheckRunsAreUnavailableTest(unittest.TestCase):
    """The settled fact: no permission of the token reads the check runs."""

    def test_check_runs_map_to_no_permission(self):
        self.assertIsNone(github_permissions.required_permission("GET", CHECK_RUNS),
                          SETTLED)
        for _, pattern, endpoint, _ in github_permissions.ENDPOINT_PERMISSIONS:
            self.assertNotIn("check-runs", endpoint, SETTLED)
            self.assertIsNone(re.match(pattern, CHECK_RUNS.split("?")[0]),
                              f"{endpoint} matches the check runs. {SETTLED}")

    def test_check_runs_are_an_unavailable_endpoint(self):
        self.assertEqual(github_permissions.unavailable_endpoint("GET", CHECK_RUNS), (
            "GET /repos/{owner}/{repo}/commits/{ref}/check-runs",
            github_permissions.CHECK_RUNS_DOCUMENTATION), SETTLED)

    def test_a_refusal_of_the_check_runs_names_no_permission(self):
        result = github_permissions.permission_error("GET", CHECK_RUNS, dict(REFUSAL))
        self.assertTrue(result["unavailable_to_credential"])
        self.assertNotIn("missing_permission", result, SETTLED)
        self.assertNotIn("permission_error", result, SETTLED)
        self.assertEqual(named_permissions(result["error"]), [], SETTLED)
        self.assertIn("not a setting of the token", result["error"])
        self.assertIn("no token setting can change it", result["error"])


class RemediationTextTest(unittest.TestCase):
    """No remediation text, generated or written, names an unlisted permission."""

    def test_every_generated_refusal_names_only_listed_permissions(self):
        for methods, _, endpoint, _ in github_permissions.ENDPOINT_PERMISSIONS:
            for method in methods:
                path = sample_path(endpoint)
                result = github_permissions.permission_error(method, path, dict(REFUSAL))
                self.assertTrue(result.get("permission_error"), (method, path))
                self.assertEqual(result["documentation"],
                                 github_permissions.PERMISSIONS_DOCUMENTATION)
                for name in named_permissions(result["error"]):
                    self.assertIn(name, github_permissions.REPOSITORY_PERMISSIONS,
                                  f"{method} {path}: '{name}'. {SETTLED}")

    def test_no_source_or_document_names_an_unlisted_permission(self):
        mcp_dir = os.path.dirname(_MANAGER_DIR)
        this_file = os.path.abspath(__file__)
        scanned = 0
        for root, dirs, files in os.walk(mcp_dir):
            dirs[:] = [d for d in dirs if d not in ("venv", ".venv", "__pycache__",
                                                     "node_modules")]
            for name in files:
                path = os.path.join(root, name)
                if not name.endswith((".py", ".md")) or path == this_file:
                    continue
                with open(path, encoding="utf-8") as source:
                    text = source.read()
                scanned += 1
                for permission in named_permissions(text):
                    self.assertIn(permission, github_permissions.REPOSITORY_PERMISSIONS,
                                  f"{path} names '{permission}'. {SETTLED}")
        self.assertGreater(scanned, 10)


if __name__ == "__main__":
    unittest.main()
