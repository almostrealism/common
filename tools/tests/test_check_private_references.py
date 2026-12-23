#!/usr/bin/env python3
# Copyright 2026 Michael Murray
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#    http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Pins ``tools/ci/check_private_references.py`` and its place in the merge gate.

A public repository's pull request (its title, description and commit
messages) must not name or link a private repository. Which repositories are
private comes from configuration or from GitHub, never from this repository,
so every repository and product named here is invented.
"""

import contextlib
import importlib.util
import io
import os
import unittest
import urllib.error

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_SCRIPT = os.path.join(_REPO_ROOT, "tools", "ci", "check_private_references.py")
_ANALYSIS = os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml")

OWN = "example-org/open-framework"
PRIVATE = "example-org/closed-app"


def _load():
    spec = importlib.util.spec_from_file_location("check_private_references", _SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


MODULE = _load()


class FakeGitHub:
    """Answers the check's reads from a table; a repository not listed is hidden (404)."""

    def __init__(self, title="", body="", commits=(), public=(OWN,), own_private=False):
        self.pull = {"title": title, "body": body}
        self.commits = [{"sha": "%040d" % index, "commit": {"message": message}}
                        for index, message in enumerate(commits, start=1)]
        self.public = {repository.lower() for repository in public}
        self.own_private = own_private
        self.lookups = []

    def get(self, path):
        if path == "/repos/" + OWN:
            return {"private": self.own_private}
        if "/commits?" in path:
            return self.commits if "page=1" in path else []
        if "/pulls/" in path:
            return self.pull
        raise AssertionError(path)

    def is_public(self, repository):
        self.lookups.append(repository)
        return repository in self.public

    def pull_request_texts(self, repository, number):
        return MODULE.GitHub.pull_request_texts(self, repository, number)


def _check(github, environ=None):
    """Runs the check; returns its exit code and printed output."""
    out = io.StringIO()
    with contextlib.redirect_stdout(out):
        code = MODULE.check(github, OWN, 7, environ or {})
    return code, out.getvalue()


class DependentPullRequestTest(unittest.TestCase):
    """A public dependent repository's pull request may not point at the private main one."""

    def test_a_link_to_the_private_main_pull_request_is_refused(self):
        github = FakeGitHub(body="Needed by https://github.com/%s/pull/41.\n" % PRIVATE)
        code, out = _check(github)
        self.assertEqual(1, code)
        self.assertIn("description line 1 " + MODULE.NOT_PUBLIC_REPOSITORY, out)
        self.assertEqual([PRIVATE], github.lookups)

    def test_a_cross_reference_in_the_title_is_refused(self):
        code, out = _check(FakeGitHub(title="Companion of %s#41" % PRIVATE))
        self.assertEqual(1, code)
        self.assertIn("title line 1", out)

    def test_a_private_repository_url_in_a_commit_message_is_refused(self):
        code, out = _check(FakeGitHub(commits=[
            "Add the hook\n\nFor git@github.com:%s.git\n" % PRIVATE]))
        self.assertEqual(1, code)
        self.assertIn("commit %s message line 3" % ("%040d" % 1)[:12], out)

    def test_a_configured_private_repository_is_refused_without_a_lookup(self):
        github = FakeGitHub(body="Pairs with %s, see the README.\n" % PRIVATE.upper())
        code, out = _check(github, {MODULE.REPOSITORIES_VARIABLE: PRIVATE})
        self.assertEqual(1, code)
        self.assertIn(MODULE.CONFIGURED_REPOSITORY, out)
        self.assertEqual([], github.lookups)

    def test_a_configured_product_name_is_refused(self):
        code, out = _check(FakeGitHub(body="Line one.\nAsked for by Lanternfish users.\n"),
                           {MODULE.NAMES_VARIABLE: "lanternfish"})
        self.assertEqual(1, code)
        self.assertIn("description line 2 " + MODULE.PRODUCT_NAME, out)

    def test_a_capitalised_product_name_matches_only_as_written(self):
        environ = {MODULE.NAMES_VARIABLE: "Harbor"}
        self.assertEqual(0, _check(FakeGitHub(body="Every harbor is listed.\n"), environ)[0])
        self.assertEqual(1, _check(FakeGitHub(body="Asked for by Harbor.\n"), environ)[0])

    def test_a_repository_named_after_a_product_is_private(self):
        github = FakeGitHub(body="See https://github.com/someone/lanternfish/issues/2\n")
        code, _ = _check(github, {MODULE.NAMES_VARIABLE: "lanternfish"})
        self.assertEqual(1, code)
        self.assertEqual([], github.lookups)

    def test_the_matched_text_and_configuration_are_never_printed(self):
        environ = {MODULE.REPOSITORIES_VARIABLE: PRIVATE, MODULE.NAMES_VARIABLE: "lanternfish"}
        code, out = _check(FakeGitHub(
            title="lanternfish support",
            body="https://github.com/%s/pull/41 and other-org/hidden#3\n" % PRIVATE), environ)
        self.assertEqual(1, code)
        for secret in ("closed-app", "lanternfish", "hidden", "other-org"):
            self.assertNotIn(secret, out.lower())


class AllowedTextTest(unittest.TestCase):
    """Text that names only public repositories passes."""

    def test_public_links_and_relative_paths_pass(self):
        github = FakeGitHub(
            title="Pin actions/checkout",
            body=("See https://github.com/actions/checkout/releases and %s#12.\n"
                  "Touches docs/ci and tools/ci only.\n" % OWN),
            public=(OWN, "actions/checkout"))
        code, out = _check(github)
        self.assertEqual(0, code, out)
        self.assertEqual(["actions/checkout"], github.lookups,
                         "the pull request's own repository is never looked up")

    def test_site_pages_are_not_repositories(self):
        github = FakeGitHub(body="https://github.com/orgs/example-org/projects/3\n")
        self.assertEqual(0, _check(github)[0])
        self.assertEqual([], github.lookups)

    def test_a_look_alike_host_is_not_github(self):
        github = FakeGitHub(body="https://notgithub.com/%s and https://gist.github.com/x/y\n" % PRIVATE)
        self.assertEqual(0, _check(github)[0])

    def test_a_private_repository_may_name_anything(self):
        code, out = _check(FakeGitHub(body="https://github.com/%s/pull/41\n" % PRIVATE,
                                      own_private=True))
        self.assertEqual(0, code)
        self.assertIn("is not public", out)


class FailClosedTest(unittest.TestCase):
    """Text the check could not fully read fails rather than passes."""

    def test_more_repositories_than_the_lookup_limit_fail(self):
        body = " ".join("https://github.com/example-org/lib-%d" % index
                        for index in range(MODULE.MAX_LOOKUPS + 1))
        github = FakeGitHub(body=body)
        code, out = _check(github)
        self.assertEqual(1, code)
        self.assertIn("Could not check", out)
        self.assertEqual([], github.lookups)

    def test_a_lookup_that_cannot_be_answered_fails(self):
        github = FakeGitHub(body="https://github.com/example-org/lib\n")

        def unanswered(repository):
            raise MODULE.UncheckedReferences("a repository lookup failed with HTTP 500")

        github.is_public = unanswered
        code, out = _check(github)
        self.assertEqual(1, code)
        self.assertIn("Could not check", out)

    def test_a_hidden_repository_is_not_public_but_a_server_error_is_unanswered(self):
        client = MODULE.GitHub("https://api.example", "token")

        def raising(code):
            def get(path):
                raise urllib.error.HTTPError(path, code, "status", {}, None)
            return get

        client.get = raising(404)
        self.assertFalse(client.is_public(PRIVATE))
        client.get = raising(503)
        with self.assertRaises(MODULE.UncheckedReferences):
            client.is_public(PRIVATE)
        client.get = lambda path: {"private": True}
        self.assertFalse(client.is_public(PRIVATE))
        client.get = lambda path: {}
        self.assertFalse(client.is_public(PRIVATE), "an answer without the flag is not public")


class MergeGateWiringTest(unittest.TestCase):
    """The check runs on every pull request and the merge gate requires it."""

    def setUp(self):
        with open(_ANALYSIS, encoding="utf-8") as handle:
            self.jobs = yaml.safe_load(handle)["jobs"]
        self.job = self.jobs["private-reference-check"]

    def test_it_runs_on_every_pull_request_without_a_path_gate(self):
        condition = self.job["if"]
        self.assertIn("github.event_name == 'pull_request'", condition)
        self.assertNotIn("outputs.", condition)
        self.assertEqual("read", self.job["permissions"]["pull-requests"])

    def test_it_runs_the_script_from_the_default_branch_when_there(self):
        script = "\n".join(step.get("run", "") for step in self.job["steps"])
        self.assertIn("check_private_references.py", script)
        self.assertIn("github.event.pull_request.number", str(self.job))
        checkouts = [step for step in self.job["steps"] if "actions/checkout" in step.get("uses", "")]
        self.assertTrue(any("default_branch" in str(step.get("with", {})) for step in checkouts))

    def test_it_reads_the_private_repositories_from_configuration(self):
        env = {}
        for step in self.job["steps"]:
            env.update(step.get("env", {}))
        self.assertEqual("${{ vars.AR_PRIVATE_REPOSITORIES }}", env[MODULE.REPOSITORIES_VARIABLE])
        self.assertEqual("${{ vars.AR_PRIVATE_PRODUCT_NAMES }}", env[MODULE.NAMES_VARIABLE])

    def test_the_merge_gate_requires_it(self):
        gate = self.jobs["all-checks"]
        self.assertIn("private-reference-check", gate["needs"])
        evaluate = next(step for step in gate["steps"] if step.get("id") == "evaluate")
        self.assertEqual("${{ needs.private-reference-check.result }}",
                         evaluate["env"]["PRIVATE_REFERENCE_RESULT"])
        self.assertIn('check_job "private-reference-check" "$PRIVATE_REFERENCE_RESULT"', evaluate["run"])


if __name__ == "__main__":
    unittest.main()
