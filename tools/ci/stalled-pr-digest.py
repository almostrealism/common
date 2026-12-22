#!/usr/bin/env python3
"""Gather, without an agent, what holds up each stalled pull request.

The leads-script of the stalled-pull-request round (``prompt: stalled-pr`` of
the reusable ``qa-round.yaml``). It reads the round's repository through the
GitHub API and prints, for every open pull request the round should comment
on, the facts a person needs and a draft comment built from them, so the agent
writes only the comment's last sentence: the one decision the pull request
needs from a person. When no pull request needs a comment it prints nothing,
and the round (``require-leads: "true"``) then submits no job.

Which pull requests (``selection_reason``): every open pull request from the
repository's own branches that has carried ``ci: stalled`` for at least
``STALLED_HOURS`` hours without a break, or has been open for at least
``OPEN_DAYS`` days. The oldest ``MAX_PULL_REQUESTS`` are reported; the rest are
counted, so a backlog of stalls is visible without flooding one run.

What it gathers for each (``blockers`` and ``recent_changes``):

- a merge conflict, from the pull request's mergeability;
- failing check runs on the head commit, or that the checks could not be read;
- review threads still waiting for an answer (``review_thread_state.py``, the
  CI scripts' one definition of an unanswered thread);
- a companion pairing, from the ``dependent-repo`` commit status;
- rescue branches (``rescue/<job>``) holding a job's unmerged work on top of
  one of the pull request's own commits;
- the last remediation verdict (the controller's ``remediation-outcome``
  status, set when a dispatched agent stopped without a commit, with its
  reason), the remediation cap, and a conflict-resolution job in flight;
- the ``ci: ...`` labels the repository's own status labeller set;
- the last few commits, with the top-level paths each touched.

Not commenting twice on an unchanged pull request (``fingerprint``): the facts
that describe the pull request's state, and none that merely age, are hashed
into a fingerprint carried in the draft comment as a hidden marker. A pull
request whose conversation already holds a comment with the same marker is
left out. Until the round can post comments, its agent also checks its own
memory for the fingerprint, so an unchanged pull request is not reported again.

Environment: ``GITHUB_REPOSITORY`` (owner/name) and ``GITHUB_TOKEN``, which
``qa-round.yaml`` passes to every leads-script. The token needs pull-requests
read, and checks and statuses read for those sections; a section it cannot read
says so rather than reading as "nothing there". ``STALLED_HOURS``,
``OPEN_DAYS`` and ``MAX_PULL_REQUESTS`` override the defaults for a local run.
"""

import datetime
import hashlib
import importlib.util
import json
import os
import sys
import time
import urllib.error

_HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "pr_status_labels", os.path.join(_HERE, "pr-status-labels.py"))
labels = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(labels)
review_threads = labels.review_threads

STALLED_HOURS = 24
OPEN_DAYS = 7
MAX_PULL_REQUESTS = 10

# How many commits of each pull request the draft comment lists.
RECENT_COMMITS = 5

# Rescue branches are compared against a pull request one by one, so their
# number is bounded; a repository with more says so in the digest.
MAX_RESCUE_BRANCHES = 50
RESCUE_PREFIX = "rescue/"

MARKER_FORMAT = "<!-- stalled-pr-digest %s -->"

# The line the agent replaces with the one decision a person must make.
DECISION_PLACEHOLDER = "**Decision needed:** DECISION"

FAILING_CONCLUSIONS = frozenset(
    {"failure", "timed_out", "cancelled", "action_required", "startup_failure"})


def stalled_since(events):
    """When the pull request's current, unbroken ``ci: stalled`` period began,
    as an aware datetime, or None when it does not carry the label. ``events``
    is the issue's event list in the order GitHub returns it, oldest first; an
    ``unlabeled`` event ends a period and a later ``labeled`` one starts a new
    one, so a label that came and went counts from its last return."""
    since = None
    for event in events:
        if (event.get("label") or {}).get("name") != labels.STALLED:
            continue
        if event.get("event") == "labeled":
            since = labels.parse_time(event.get("created_at"))
        elif event.get("event") == "unlabeled":
            since = None
    return since


def selection_reason(pr, stalled_at, now, stalled_hours=STALLED_HOURS,
                     open_days=OPEN_DAYS):
    """Why the round comments on ``pr``, or None when it does not.

    ``stalled_at`` is from :func:`stalled_since`. A pull request is selected
    when it has been stalled for ``stalled_hours`` or longer, or has been open
    for ``open_days`` or longer; both reasons are named when both hold."""
    reasons = []
    if stalled_at is not None and now - stalled_at >= datetime.timedelta(hours=stalled_hours):
        hours = int((now - stalled_at).total_seconds() // 3600)
        reasons.append('labelled "%s" for %d hours' % (labels.STALLED, hours))
    created = labels.parse_time(pr.get("created_at"))
    if created is not None and now - created >= datetime.timedelta(days=open_days):
        reasons.append("open for %d days" % (now - created).days)
    return " and ".join(reasons) if reasons else None


def failing_checks(check_runs):
    """The newest run of each named check whose conclusion is a failure, as
    sorted ``(name, conclusion)`` pairs. Newest is the highest id, as
    ``pr-status-labels.check_conclusion`` reads it."""
    newest = {}
    for run in check_runs:
        name = run.get("name")
        if name is None or run.get("id") is None:
            continue
        if name not in newest or run["id"] > newest[name]["id"]:
            newest[name] = run
    return sorted((name, run.get("conclusion")) for name, run in newest.items()
                  if run.get("conclusion") in FAILING_CONCLUSIONS)


def blockers(facts):
    """What holds the pull request up, one line each, from ``facts`` as
    :func:`gather` collects them. A section that could not be read is reported
    as unreadable, never left out, so a missing permission does not read as a
    clean bill of health."""
    lines = []
    state = facts.get("mergeable_state")
    if state == "dirty":
        lines.append("Merge conflict with the base branch.")
    elif state in (None, "unknown"):
        lines.append("GitHub has not computed whether it merges cleanly.")
    elif state == "behind":
        lines.append("Behind the base branch, which requires it to be up to date.")
    if facts.get("conflict_resolving"):
        lines.append("A conflict-resolution job is in flight.")
    checks = facts.get("failing_checks")
    if checks is None:
        lines.append("Checks on the head commit could not be read.")
    elif checks:
        lines.append("Failing checks on the head commit: %s." % ", ".join(
            "%s (%s)" % pair for pair in checks))
    threads = facts.get("unanswered_threads")
    if threads is None:
        lines.append("Review threads could not be read.")
    elif threads:
        lines.append(review_threads.describe(threads) + ".")
    if facts.get("statuses_unreadable"):
        lines.append("Commit statuses could not be read, so the companion pairing, "
                     "the remediation cap and the last agent verdict are unknown.")
    if facts.get("companion"):
        lines.append("A companion of an owning pull request in another repository; "
                     "it merges together with that one.")
    if facts.get("capped"):
        lines.append("The automated remediation pass limit was reached.")
    verdict = facts.get("verdict")
    if verdict:
        lines.append("The last remediation agent stopped without a commit: %s" % verdict)
    rescues = facts.get("rescues")
    if rescues is None:
        lines.append("Rescue branches could not be read.")
    elif rescues:
        lines.append("Unmerged work on rescue branch(es): %s." % ", ".join(rescues))
    if facts.get("rescues_truncated"):
        lines.append("More than %d rescue branches exist; only the first %d were checked."
                     % (MAX_RESCUE_BRANCHES, MAX_RESCUE_BRANCHES))
    return lines


def context(facts):
    """What the pull request's own labels say about it, which a reader weighs
    the blockers against but which block nothing themselves: the ``ci: ...``
    labels the repository's status labeller set, and whether it is a draft."""
    lines = []
    stage = [name for name in facts.get("labels", ()) if name.startswith("ci: ")]
    if stage:
        lines.append("CI status labels: %s." % ", ".join(sorted(stage)))
    if facts.get("draft"):
        lines.append("A draft.")
    return lines


def recent_changes(commits, files_by_sha):
    """The last ``RECENT_COMMITS`` commits, one line each: short SHA, date,
    subject and the top-level paths it touched. A merge commit (more than one
    parent) is named as a merge and its paths are not listed, since they are
    the merged branch's. ``files_by_sha`` maps a SHA to its changed file names,
    or to None when they could not be read."""
    lines = []
    for commit in commits[-RECENT_COMMITS:]:
        sha = commit.get("sha", "")
        detail = commit.get("commit") or {}
        subject = (detail.get("message") or "").splitlines()[0:1]
        subject = subject[0] if subject else ""
        date = ((detail.get("committer") or {}).get("date")
                or (detail.get("author") or {}).get("date") or "")
        if len(commit.get("parents") or []) > 1:
            where = "a merge"
        else:
            files = files_by_sha.get(sha)
            if files is None:
                where = "paths not read"
            else:
                tops = sorted({name.split("/", 1)[0] + ("/" if "/" in name else "")
                               for name in files})
                where = ", ".join(tops) if tops else "no files"
        lines.append("%s %s %s (%s)" % (sha[:10], date[:10], subject, where))
    return lines


def fingerprint(facts):
    """A short hash of the facts that describe the pull request's state. Time
    alone never changes it: the hours stalled and days open are left out, so
    the same state read a day later has the same fingerprint, while a new
    commit, label, check result, thread, verdict or rescue branch changes it.
    Whether a section could be read is part of the state: a comment that said
    the statuses were unreadable is not left standing once they can be read."""
    stable = {key: facts.get(key) for key in (
        "head_sha", "mergeable_state", "conflict_resolving", "failing_checks",
        "companion", "capped", "verdict", "rescues", "draft",
        "statuses_unreadable", "rescues_truncated")}
    stable["labels"] = sorted(facts.get("labels", ()))
    threads = facts.get("unanswered_threads")
    stable["threads"] = None if threads is None else sorted(
        thread.get("latest_url") or "" for thread in threads)
    stable["commits"] = [commit.get("sha") for commit in facts.get("commits", [])]
    payload = json.dumps(stable, sort_keys=True, default=list)
    return hashlib.sha256(payload.encode("utf-8")).hexdigest()[:16]


def already_posted(comments, mark):
    """Whether a conversation comment already carries the marker for this
    fingerprint, so the same state is not commented on twice."""
    marker = MARKER_FORMAT % mark
    return any(marker in (comment.get("body") or "") for comment in comments)


def draft_comment(facts, mark, now):
    """The comment the round posts, complete but for its last line, which
    carries :data:`DECISION_PLACEHOLDER` for the agent to replace."""
    lines = [MARKER_FORMAT % mark,
             "**Why this pull request is not merging** (as of %s)" % now.strftime("%Y-%m-%d"),
             ""]
    found = blockers(facts)
    if found:
        lines.extend("- " + line for line in found)
    else:
        lines.append("- Nothing mechanical blocks it: no conflict, no failing check, "
                     "no waiting thread.")
    lines.extend("- " + line for line in context(facts))
    lines.extend(["", "**What the last passes changed**", ""])
    changes = facts.get("recent_changes")
    if changes is None:
        lines.append("- The commits could not be read.")
    else:
        lines.extend("- " + line for line in changes)
    lines.extend(["", DECISION_PLACEHOLDER])
    return "\n".join(lines)


def _read(section, reader):
    """``reader()``, or None when the API refused or failed it, so the section
    is reported as unreadable."""
    try:
        return reader()
    except (urllib.error.URLError, KeyError, ValueError) as error:
        sys.stderr.write("could not read %s: %s\n" % (section, error))
        return None


def rescue_branches(client):
    """The repository's rescue branches as ``(name, sha)``, the first
    ``MAX_RESCUE_BRANCHES`` of them, and whether there were more; None when
    they could not be listed."""
    listed = _read("branches", lambda: client.get_all("branches"))
    if listed is None:
        return None
    rescues = [(branch["name"], branch["commit"]["sha"]) for branch in listed
               if branch.get("name", "").startswith(RESCUE_PREFIX)]
    return rescues[:MAX_RESCUE_BRANCHES], len(rescues) > MAX_RESCUE_BRANCHES


def pending_rescues(client, head_sha, own_shas, rescues):
    """The rescue branches whose work sits on one of the pull request's own
    commits and is not on its head: the merge base of the rescue tip and the
    head is a commit of the pull request, and the rescue tip has commits the
    head lacks."""
    pending = []
    for name, sha in rescues:
        compare = _read("compare %s" % name, lambda sha=sha: client.get(
            "compare/%s...%s" % (head_sha, sha)))
        if compare is None:
            continue
        base = (compare.get("merge_base_commit") or {}).get("sha")
        if base in own_shas and compare.get("status") in ("ahead", "diverged"):
            pending.append(name)
    return pending


def gather(client, pr, rescues, sleep=time.sleep):
    """Every fact the digest reports about ``pr``. ``rescues`` is what
    :func:`rescue_branches` returned, read once for the whole run."""
    number = pr["number"]
    detail = labels.read_detail(client, number, sleep)
    head_sha = (detail.get("head") or pr["head"])["sha"]
    facts = {
        "number": number,
        "head_sha": head_sha,
        "mergeable_state": detail.get("mergeable_state"),
        "draft": bool(detail.get("draft")),
        "labels": [label.get("name") for label in (detail.get("labels") or [])],
    }
    check_runs = _read("check runs", lambda: client.get_all(
        "commits/%s/check-runs" % head_sha, "check_runs"))
    facts["failing_checks"] = None if check_runs is None else failing_checks(check_runs)
    facts["unanswered_threads"] = _read("review threads", lambda: review_threads.read_unanswered(
        client.graphql, client.repo, number,
        review_threads.accepts_any_reply(
            os.environ.get(review_threads.ACCEPT_ANY_REPLY_VARIABLE, ""))))
    statuses = _read("statuses", lambda: client.get_all("commits/%s/statuses" % head_sha))
    facts["statuses_unreadable"] = statuses is None
    statuses = statuses or []
    config = labels.DEFAULTS
    dependent = labels.newest_status(statuses, config.dependent_status)
    facts["companion"] = bool(dependent) and dependent.get("state") == "success"
    facts["capped"] = labels.capped_at(statuses, config) is not None
    facts["conflict_resolving"] = labels.conflict_resolving(statuses, config)
    outcome = labels.newest_status(statuses, config.outcome_status)
    facts["verdict"] = (outcome.get("description") or "no reason recorded") \
        if outcome and outcome.get("state") == "failure" else None
    commits = _read("commits", lambda: client.get_all("pulls/%d/commits" % number))
    facts["commits"] = commits or []
    if commits is None:
        facts["recent_changes"] = None
    else:
        files = {}
        for commit in commits[-RECENT_COMMITS:]:
            if len(commit.get("parents") or []) > 1:
                continue
            read = _read("commit %s" % commit["sha"], lambda sha=commit["sha"]: client.get(
                "commits/%s" % sha))
            files[commit["sha"]] = None if read is None else [
                item.get("filename", "") for item in read.get("files", [])]
        facts["recent_changes"] = recent_changes(commits, files)
    if rescues is None:
        facts["rescues"] = None
    else:
        listed, truncated = rescues
        own = {commit.get("sha") for commit in facts["commits"]}
        facts["rescues"] = pending_rescues(client, head_sha, own, listed) if own else []
        facts["rescues_truncated"] = truncated
    return facts


def render(entries, skipped_unchanged, over_cap, limit=MAX_PULL_REQUESTS):
    """The leads section: one block per pull request, then what was left out.
    Empty when no pull request needs a comment, which the round reads as
    nothing to do. ``limit`` is the per-run cap that left ``over_cap`` out."""
    if not entries:
        return ""
    out = ["Pull requests that need a stalled-pull-request comment: %d." % len(entries)]
    if skipped_unchanged:
        out.append("Left out because their last comment already describes their "
                   "current state: %s." % ", ".join("#%d" % n for n in skipped_unchanged))
    if over_cap:
        out.append("Left for the next run, over the limit of %d a run: %s."
                   % (limit, ", ".join("#%d" % n for n in over_cap)))
    for entry in entries:
        out.extend(["", "## #%d %s" % (entry["number"], entry["title"]),
                    "URL: %s" % entry["url"],
                    "Branch: %s" % entry["branch"],
                    "Selected because: %s" % entry["reason"],
                    "Fingerprint: %s" % entry["fingerprint"],
                    "", "Draft comment:", "", entry["comment"]])
    # A title or commit subject is free text; one holding "${" would read as an
    # unsubstituted placeholder to the prompt builder, which refuses the prompt.
    return "\n".join(out).replace("${", "$ {") + "\n"


def collect(client, now, stalled_hours=STALLED_HOURS, open_days=OPEN_DAYS,
            limit=MAX_PULL_REQUESTS, sleep=time.sleep):
    """The leads section for the repository ``client`` reads."""
    candidates = []
    for pr in labels.open_pulls(client):
        events = _read("events of #%d" % pr["number"],
                       lambda pr=pr: client.get_all("issues/%d/events" % pr["number"]))
        reason = selection_reason(pr, stalled_since(events or []), now,
                                  stalled_hours, open_days)
        if reason:
            candidates.append((pr, reason))
    if not candidates:
        return ""
    candidates.sort(key=lambda item: item[0].get("created_at") or "")
    rescues = rescue_branches(client)
    entries, unchanged, over_cap = [], [], []
    for pr, reason in candidates:
        if len(entries) >= limit:
            over_cap.append(pr["number"])
            continue
        facts = gather(client, pr, rescues, sleep)
        mark = fingerprint(facts)
        comments = _read("comments of #%d" % pr["number"],
                         lambda: client.get_all("issues/%d/comments" % pr["number"]))
        if comments and already_posted(comments, mark):
            unchanged.append(pr["number"])
            continue
        entries.append({"number": pr["number"], "title": pr.get("title", ""),
                        "url": pr.get("html_url", ""), "branch": pr["head"]["ref"],
                        "reason": reason, "fingerprint": mark,
                        "comment": draft_comment(facts, mark, now)})
    return render(entries, unchanged, over_cap, limit)


def main():
    """Print the leads section for ``GITHUB_REPOSITORY``; exit non-zero only
    when the open pull requests themselves cannot be listed."""
    client = labels.StatusClient(os.environ["GITHUB_REPOSITORY"],
                                 os.environ.get("GITHUB_TOKEN", ""))
    now = datetime.datetime.now(datetime.timezone.utc)
    sys.stdout.write(collect(
        client, now,
        stalled_hours=int(os.environ.get("STALLED_HOURS", STALLED_HOURS)),
        open_days=int(os.environ.get("OPEN_DAYS", OPEN_DAYS)),
        limit=int(os.environ.get("MAX_PULL_REQUESTS", MAX_PULL_REQUESTS))))
    return 0


if __name__ == "__main__":
    sys.exit(main())
