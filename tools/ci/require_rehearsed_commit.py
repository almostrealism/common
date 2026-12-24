#!/usr/bin/env python3
"""Refuse to deploy a commit whose deploy rehearsal did not pass, and hand the
deploy the images that rehearsal tested.

The Deploy Controller Stack workflow runs this before it changes anything. It
looks up the "Build and Test" push runs of the commit being deployed and
succeeds only when the latest attempt of one of them has a ``Deploy rehearsal``
job that concluded ``success``. That job runs ``flowtree/runtime/rebuild.sh
--rehearse`` -- the deploy's own build and preflight -- and, in master's push
run, publishes the controller-stack images it built and preflighted and uploads
their content digests as the ``rehearsed-images`` artifact. This script fetches
that manifest from the same run whose rehearsal passed, refuses it unless it
names exactly the commit being deployed and pins every controller-stack service
to one sha256 digest, and writes it to OUTPUT. The deploy then ships those
digests (``rebuild.sh --images=OUTPUT``) and builds nothing.

Usage:
    require_rehearsed_commit.py SHA OUTPUT

Environment:
    GITHUB_TOKEN       token with ``actions: read`` on the repository
    GITHUB_REPOSITORY  ``owner/name``
    GITHUB_API_URL     API root (default ``https://api.github.com``)

Exit codes:
    0  the commit's rehearsal passed and OUTPUT holds its image manifest
    1  no passing rehearsal (not run yet, still running, failed, unknown), or
       no valid image manifest recorded by it
"""

import io
import json
import os
import re
import sys
import urllib.request
import zipfile

#: The ``name:`` of the rehearsal job in ``.github/workflows/analysis.yaml``.
REHEARSAL_JOB_NAME = "Deploy rehearsal"

#: The workflow file whose push runs carry the rehearsal.
WORKFLOW_FILE = "analysis.yaml"

#: The only branch whose push run the deploy accepts. A deploy ships a master
#: commit, so the rehearsal that clears it must be master's own push run: GitHub
#: returns a push run for every branch that carried the commit, and a feature
#: branch's rehearsal must not satisfy the gate for a commit later fast-forwarded
#: onto master whose master push run is missing or failed.
DEPLOY_BRANCH = "master"

#: The artifact the rehearsal uploads its image manifest as, and the file in it.
MANIFEST_ARTIFACT = "rehearsed-images"
MANIFEST_FILE = "rehearsed-images.manifest"

#: The services an image manifest must name, each exactly once: the
#: controller-stack services ``rebuild.sh`` lists in ``PREFLIGHT_SERVICES``.
MANIFEST_SERVICES = ("ar-memory", "ar-tracker", "flowtree-controller", "ar-manager")

_COMMIT = re.compile(r"^[0-9a-f]{40}$")
_REFERENCE = re.compile(r"^[a-z0-9][a-z0-9._/:-]*@sha256:[0-9a-f]{64}$")


def rehearsed_run(runs, jobs_of):
    """Find the run whose rehearsal of a commit passed.

    Args:
        runs: the ``workflow_runs`` list of the commit's push runs, any order.
        jobs_of: a callable taking a run id and returning the ``jobs`` list of
            that run's latest attempt.

    Returns:
        ``(run_id, reason)``: ``run_id`` is the newest run whose latest attempt
        has a rehearsal job that concluded ``success``, or None; ``reason``
        explains the decision either way.
    """
    if not runs:
        return None, "no Build and Test push run exists for this commit yet"

    seen = []
    for run in sorted(runs, key=lambda r: r.get("run_number", 0), reverse=True):
        for job in jobs_of(run["id"]):
            if job.get("name") != REHEARSAL_JOB_NAME:
                continue
            state = job.get("conclusion") or job.get("status") or "unknown"
            if state == "success":
                return run["id"], "rehearsal passed in run %s" % run["id"]
            seen.append("run %s: %s" % (run["id"], state))

    if not seen:
        return None, "no %r job in any push run of this commit" % REHEARSAL_JOB_NAME
    return None, "the rehearsal has not passed (%s)" % "; ".join(seen)


def rehearsal_verdict(runs, jobs_of):
    """Decide whether a commit's rehearsal passed.

    Returns:
        ``(passed, reason)``: ``passed`` is True only when some run's latest
        attempt has a rehearsal job that concluded ``success``.
    """
    run_id, reason = rehearsed_run(runs, jobs_of)
    return run_id is not None, reason


def parse_manifest(text, sha):
    """Validate an image manifest recorded by the rehearsal of ``sha``.

    Args:
        text: the manifest: ``commit <sha>``, then ``<service> <ref>@sha256:<hex>``
            per line.
        sha: the commit being deployed.

    Returns:
        ``{service: reference}`` for every service of ``MANIFEST_SERVICES``.

    Raises:
        ValueError: the manifest names another commit, a service twice, one that
            is not a controller-stack service, misses one, or carries a
            reference not pinned to one sha256 digest.
    """
    lines = [line.split() for line in text.splitlines() if line.strip()]
    if not lines or len(lines[0]) != 2 or lines[0][0] != "commit" or not _COMMIT.match(lines[0][1]):
        raise ValueError("the image manifest does not start with the commit it was built from")
    if lines[0][1] != sha:
        raise ValueError("the image manifest was recorded for commit %s, not %s" % (lines[0][1], sha))
    images = {}
    for fields in lines[1:]:
        if len(fields) != 2 or not _REFERENCE.match(fields[1]):
            raise ValueError("the image manifest has an entry not pinned to one sha256 digest")
        service, reference = fields
        if service not in MANIFEST_SERVICES:
            raise ValueError("the image manifest names %s, which is not a controller-stack service"
                             % service)
        if service in images:
            raise ValueError("the image manifest names %s twice" % service)
        images[service] = reference
    missing = [service for service in MANIFEST_SERVICES if service not in images]
    if missing:
        raise ValueError("the image manifest names no image for %s" % ", ".join(missing))
    return images


def _request(url, token):
    """A GitHub API request whose token is never forwarded on a redirect.

    An artifact download redirects to a storage host; the token is meant for
    the API alone, so it is an unredirected header.
    """
    request = urllib.request.Request(url, headers={
        "Accept": "application/vnd.github+json",
        "X-GitHub-Api-Version": "2022-11-28",
    })
    request.add_unredirected_header("Authorization", "Bearer " + token)
    return request


def _get(url, token):
    """Returns the decoded JSON body of a GitHub API GET."""
    with urllib.request.urlopen(_request(url, token), timeout=30) as response:
        return json.load(response)


def _download(url, token):
    """Returns the bytes of a GitHub API download, following its redirect."""
    with urllib.request.urlopen(_request(url, token), timeout=120) as response:
        return response.read()


def manifest_text(artifacts, download):
    """Read the manifest out of a run's ``rehearsed-images`` artifact.

    Args:
        artifacts: the ``artifacts`` list of the run.
        download: a callable taking an ``archive_download_url`` and returning
            the zip archive's bytes.

    Returns:
        The manifest text.

    Raises:
        ValueError: the run has no unexpired manifest artifact, or it holds no
            manifest file.
    """
    usable = [artifact for artifact in artifacts
              if artifact.get("name") == MANIFEST_ARTIFACT and not artifact.get("expired")]
    if not usable:
        raise ValueError("the passing rehearsal recorded no %r artifact (expired, or "
                         "the run predates image publishing)" % MANIFEST_ARTIFACT)
    newest = max(usable, key=lambda artifact: artifact.get("created_at") or "")
    archive = zipfile.ZipFile(io.BytesIO(download(newest["archive_download_url"])))
    if MANIFEST_FILE not in archive.namelist():
        raise ValueError("the %r artifact holds no %s" % (MANIFEST_ARTIFACT, MANIFEST_FILE))
    return archive.read(MANIFEST_FILE).decode("utf-8")


def main(argv):
    """Checks the commit named on the command line, writes its manifest, reports the verdict."""
    if len(argv) != 3:
        print("usage: require_rehearsed_commit.py SHA OUTPUT", file=sys.stderr)
        return 1
    sha, output = argv[1], argv[2]
    token = os.environ["GITHUB_TOKEN"]
    repo = os.environ["GITHUB_REPOSITORY"]
    api = os.environ.get("GITHUB_API_URL", "https://api.github.com")
    base = "%s/repos/%s/actions" % (api, repo)

    runs = _get("%s/workflows/%s/runs?event=push&branch=%s&head_sha=%s&per_page=20"
                % (base, WORKFLOW_FILE, DEPLOY_BRANCH, sha), token).get("workflow_runs", [])

    def jobs_of(run_id):
        return _get("%s/runs/%s/jobs?filter=latest&per_page=100" % (base, run_id),
                    token).get("jobs", [])

    run_id, reason = rehearsed_run(runs, jobs_of)
    if run_id is None:
        print("::error::Refusing to deploy %s: %s. A deploy ships only a commit whose "
              "master push run passed the deploy rehearsal; wait for that run, or fix "
              "what the rehearsal reports." % (sha, reason))
        return 1

    try:
        artifacts = _get("%s/runs/%s/artifacts?name=%s&per_page=100"
                         % (base, run_id, MANIFEST_ARTIFACT), token).get("artifacts", [])
        images = parse_manifest(manifest_text(artifacts, lambda url: _download(url, token)), sha)
    except (ValueError, zipfile.BadZipFile, UnicodeDecodeError) as problem:
        print("::error::Refusing to deploy %s: %s, in run %s. A deploy ships only the image "
              "digests the rehearsal of the commit recorded." % (sha, problem, run_id))
        return 1

    with open(output, "w", encoding="utf-8") as handle:
        handle.write("commit %s\n" % sha)
        for service in MANIFEST_SERVICES:
            handle.write("%s %s\n" % (service, images[service]))
    print("Commit %s: %s; deploying its rehearsed images:" % (sha, reason))
    for service in MANIFEST_SERVICES:
        print("  %s %s" % (service, images[service]))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
