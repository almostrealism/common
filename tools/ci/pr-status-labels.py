#!/usr/bin/env python3
"""Keep one CI status label on every open pull request.

A pull request moves through several stages that the checks list alone does not
tell apart: a validate run, an agent's review loop, the full test run with its
flaky-test retries, an agent fixing what the test run found, and finally a head
commit that has passed both runs. This script works out which stage each open
pull request of this repository is in and gives it exactly one ``ci: ...``
label for it, plus ``ci: stalled`` when it has been in that stage longer than
the stage should take.

The state is derived from scratch from the GitHub API on every call, never
from the labels already on the pull request or from the event that started the
call, so events that arrive late, out of order or not at all cannot leave a
wrong label behind: the next call corrects it.

What decides each state (``derive``), for the pull request's head commit:

- a test run (a ``deployment`` run of Build and Test) exists:
    - not finished: ``ci: full tests``
    - it succeeded, and the newest ``Test Checks`` and the validate run's
      ``All Checks`` passed:
      ``ci: ready for review`` (a merge conflict instead reads ``ci: auto-fix``
      when a conflict-resolution job is in flight for the head commit — the
      ``conflict-resolution`` commit status — and ``ci: needs attention``
      otherwise)
    - failed, and an agent was sent (``auto-resolve-python-submit`` succeeded,
      or ``auto-resolve`` staged a request in the latest attempt):
      ``ci: auto-fix``, or ``ci: review limit`` when the controller refused it
      because the pull request reached the per-PR remediation cap
    - failed on an attempt before the last, within a few minutes of finishing:
      ``ci: full tests``, since the retry gate may be about to re-run it
    - otherwise: ``ci: needs attention``
- otherwise a validate run (a ``pull_request`` run) exists:
    - not finished: ``ci: validating``
    - an agent was sent (``auto-review-submit`` or
      ``auto-resolve-python-submit`` succeeded, in any attempt):
      ``ci: auto-review``. The agent either pushes, which starts a new validate
      run, or finds nothing left to change, which starts the test run. When
      the controller refused it because the pull request reached the per-PR
      remediation cap: ``ci: review limit``. When the controller dispatched no
      review but started the test run itself (the ``settled-ci`` status, see
      "No review coming" below): ``ci: full tests``.
    - no agent, but the run succeeded and the ``review-settled`` marker is
      present: the review loop settled on ignored-only changes (every change
      since the previous validate run is under a ``.ftignore``-marked
      directory), so the controller starts the test run — ``ci: auto-review``,
      not ``ci: needs attention``.
    - no agent, and ``expect_test_run`` is off (a repository with no separate
      test-run stage): a passing validate run is ``ci: ready for review``
      itself, subject to the same merge-conflict check as above.
    - otherwise: ``ci: needs attention``
- no run yet: ``ci: validating``

Pull request pairs. A workstream owned by one repository can list others as
dependent repositories; its agents may commit to the same-named branch of each,
and each repository then has its own pull request, merged together. The owning
repository's pipeline drives the pair: its review loop covers both branches, and
when that loop settles the controller starts the test run of every pull request
in the pair. Two readings follow from that:

- the **companion** (the dependent repository's pull request) gets no review
  agent of its own — the controller skips its auto-review submission with
  ``matchedAsDependentRepo`` and ``submit-agent-job.sh`` marks its head commit
  with the ``dependent-repo`` status (``Config.dependent_status``). Such a
  validate run reads ``ci: companion`` (waiting on the owning pull request), not
  ``ci: auto-review``; the companion's own test run, once the owner starts it,
  is read as usual. ``ci: companion`` stalls only after longer than the owning
  pull request's own stages take together, so ``ci: stalled`` beside it means
  the pair as a whole is stuck.
- on the **owning** pull request, a run that started before the companion
  branch's newest commit tested old companion code. ``companion-sync.py`` marks
  the head commit with the ``companion-sync`` status (``Config.companion_status``)
  when it finds a companion commit newer than the one the last run built
  against, and restarts the validate run. A validate or test run that started
  before that status is ignored as stale, so the pull request cannot keep
  ``ci: ready for review`` earned against older companion code: it reads
  ``ci: validating`` until the restarted run moves it on.

A draft plan pull request can also carry ``ci: ready to launch``: a marker that
an approver marking it ready for review now would launch an implementation
agent. It mirrors the conditions of the ready-for-review chain
(``pr-target-ready-plan.yaml`` -> ``plan-ready.yaml`` -> ``verify-completion.yaml`` ->
``implement-plan.yaml``) that the ready-for-review transition runs — see
``ready_to_launch``. The chain's in-flight-workstream guard is not among them:
the labeller holds no controller credentials, so the marker can show while a
job is already in flight (in which case the switch would be refused).

Where the marker sits depends on the stage. On ``ci: ready for review`` — the
settled stage that means the work is done and only a person's review and merge
remain — the marker takes that label's *place*: a settled draft plan that is
ready to launch is not waiting for a reviewer to merge it, it is waiting for the
owner to approve it off draft, so it shows ``ci: ready to launch`` alone and
never ``ci: ready for review`` beside it. The two are never both on a pull
request. Beside the other settled stages (``ci: needs attention``,
``ci: owner action``, ``ci: review limit``) the marker is added the way
``ci: stalled`` sits beside a stage, without replacing them.

The marker is only valid beside a settled stage. A plan an agent is still
validating, reviewing, testing or fixing is not ready to launch, so the marker
is never added while the stage label is an in-progress one (``IN_PROGRESS``):
``ci: ready to launch`` and ``ci: auto-review`` (or ``ci: validating`` /
``ci: full tests`` / ``ci: auto-fix``) can never both be on a pull request.
Both rules — the replacement of ``ci: ready for review`` and the suppression
beside an in-progress stage — live in ``wanted_labels`` (through
``label_changes``), the one place that composes the wanted set, decided from
the stage label derived on the same pass, so a review starting on a later push
removes the marker on the next call and the stateless recompute cannot leave a
forbidden pair behind.

A plan is not reviewable work, so a plan-only pull request — one whose changed
files are all under the docs directory and include at least one newly added
plan document under the plans directory, the manager log excluded (``plan_only``,
the same docs-only-with-an-added-plan shape the launch chain dispatches on) —
never reads ``ci: ready for review``. While it is a draft an approver could launch it is
``ci: ready to launch`` as above; once approved and launched it is
``ci: implementing`` (below); and in the settled stage otherwise it is
``ci: needs attention`` rather than ready for review. ``ci: ready for review``
returns only once the branch carries a change beyond the docs directory — an
implementation — and both runs have passed on that commit.

A draft is never ``ci: ready for review`` either, whatever it changes. The
planning jobs open their pull requests as drafts, so a draft is a plan awaiting
the owner's approval, and its implementation is launched only when the owner
marks it ready for review; green runs on it say nothing about work that does not
exist yet, and a reader must not take them for "ready to merge". On the settled
stage a draft shows ``ci: ready to launch`` when approving it would launch an
implementation here (above), and ``ci: awaiting approval`` otherwise: a draft
whose approval happens elsewhere (a companion of an owning plan pull request), a
repository with no plan-approval workflow, or a draft that is not plan-only.
Both name the next human action, and both clear when the draft is marked ready
for review, after which the normal ``ci: ready for review`` path applies. A
pull request whose detail does not report its draft flag as a boolean cannot be
confirmed off draft, so its settled stage reads ``ci: needs attention``. The
rule lives in ``wanted_labels`` beside the plan-only one.

``ci: implementing`` is the state of an approved plan whose implementation has
been launched and has not yet pushed a commit. Approval dispatches the
implementation workflow (``verify-completion.yaml``) on the branch, and a run
of it on the branch's current head is the GitHub-visible record of that launch,
the analogue of ``ci: auto-review`` reading an ``auto-review-submit`` job — see
``implementation_launched``. It is essentially the auto-review state, one more
``IN_PROGRESS`` stage, and it clears into the normal validate / full-tests /
auto-review flow the moment the agent's first commit moves the head off the
plan commit (the branch is then no longer plan-only and the launch run no
longer matches the head). ``main`` substitutes it for whatever the plan
commit's own pipeline would otherwise show; ``derive`` never returns it.

The cap is read from the ``remediation-cap`` commit status that
``submit-agent-job.sh`` sets on the head commit when the controller refuses a
remediation pass for that reason. The submit step itself stays green, and the
Auto-Resolve Submit runs belong to the default branch rather than the pull
request, so the status is the record on the pull request that the loop
stopped. A new commit from a person resets the controller's count and carries
no such status, so the label clears by itself.

What an agent was sent. A submit job that succeeded does not prove a job
exists: ``submit-agent-job.sh`` exits 0 when the controller skips the
submission or refuses it because automated jobs are off, and a staged
``auto-resolve-request`` artifact only says a request was prepared, not that
Auto-Resolve Submit ever sent it. ``ci: auto-review`` and ``ci: auto-fix``
therefore also read three commit statuses on the head commit
(``Config.remediation_statuses``):

- ``remediation-submitted`` — set by ``submit-agent-job.sh`` when a
  remediation submission reaches the controller: ``success`` when the
  controller created a job, ``failure`` (with the reason) when it refused it
  (automated jobs off) or created none, or skipped it for a reason that sends
  nobody (the pass already ran on this commit, its state could not be read).
  The cap and dependent-repo skips have their own statuses, and a skip because
  a newer job is in flight records nothing: an agent is working.
- ``remediation-outcome`` — set ``failure`` by the controller when the
  dispatched remediation job ended BLOCKED or FAILED without a commit, with the
  agent's reason; the same reason is posted as a pull request comment.
- ``remediation-rejected`` — set ``failure`` by ``submit-staged-request.sh``
  and Auto-Resolve Submit when a staged request could not be submitted.
- ``owner-action`` — set ``failure`` by ``submit-agent-job.sh`` when the
  controller did not dispatch the pass because an owner-action verdict still
  holds for that gate (an earlier agent stopped on a gate only the owner can
  clear, and nothing the verdict named has changed since). It reads
  ``ci: owner action``; every new head that would have dispatched the same pass
  is marked again, so the label survives new heads while the hold stands.

The newest of them created since the run in question started decides: a
failing one reads ``ci: needs attention`` with its description as the reason;
a successful submission, or none at all when the submit job itself confirmed
the hand-off, keeps ``ci: auto-review``/``ci: auto-fix``. A staged fix request
with no record at all is given ``Config.submit_grace_minutes`` for Auto-Resolve
Submit to run and then reads ``ci: needs attention``. A companion pull request
(``Config.dependent_status``) reads ``ci: companion`` on either run: its owning
pull request's agents do its work. A new run on the same commit starts after
every one of these statuses, and a new commit carries none, so each clears by
itself. The labeller still holds no controller credentials: everything it reads
was written to GitHub by a component that does.

The controller's outcome comment. The ``remediation-outcome`` status is written
with the controller's token, which may not be allowed to set commit statuses;
the pull request comment it posts beside it is. Each such comment ends with a
hidden ``MARKER_PATTERN`` line naming the head and the outcome, and
``outcome_comment_state`` reads it whenever the statuses still say an agent is
at work: ``owner-action`` reads ``ci: owner action`` (the agent stopped on a
gate only the owner can clear), ``stopped`` reads ``ci: needs attention``, and
``rerun`` (CI was re-run because the base already carries the fix) changes
nothing. A marker for another head, or older than the run or than that run's
newest remediation record, does not count.

No review coming. A review that will never be dispatched must not read as
``ci: auto-review``. When a validate run's gates passed, ``auto-review-submit``
asks the controller to start the test run should it dispatch no review: it
refuses the pass because automated jobs are off, or skips it because the same
pass already ran on the head commit and no review thread has opened since (the
pair's companion branch moved, the primary head did not). The controller then
starts the test run of every repository in the pair and ``submit-agent-job.sh``
marks the head commit with a successful ``settled-ci`` status
(``Config.settled_status``), read as ``ci: full tests`` until the test run
itself appears and decides the state as usual. The status's target URL names
the validate run that settled, and only that run reads it (``settled_status``,
``settled_for``): two
runs of one head commit can overlap, and an earlier run's settlement must not
hide a review the later run dispatched. A test run that then fails while
automated jobs are off has its fix refused like any other submission, so it
reads ``ci: needs attention``, never ``ci: auto-fix``.

Unanswered review threads. A pull request is never ``ci: ready for review``
while one of its unresolved review threads is waiting for an answer — no
thread is answered until an agent reply ending with the reply marker follows it,
whoever wrote the thread, since agents post under the owner's own login
(``review_thread_state.py``). ``hold_for_review_threads`` reads them only for a
pull request about to be reported ready and reports it ``ci: needs attention``
with the threads as the reason instead (and when they cannot be read, says
so). Before this, an owner's comment could sit unaddressed for days beside
``ci: ready for review``. ``Config.review_threads`` turns the check off.
The temporary ``REVIEW_THREADS_ACCEPT_ANY_REPLY`` switch
(``Config.review_threads_accept_any_reply``, on only when exactly ``true``)
lets any reply answer a thread until agent replies carry the marker; while it
is on, every pull request's reason and the step summary say so
(:data:`ACCEPT_ANY_REPLY_NOTE`), so it is never on silently.

An unknown mergeability (``mergeability_unknown``) is never reported as
``ci: ready for review``: ``gather`` re-reads the pull request a few times while
GitHub computes it, and if it is still unknown, ``derive`` keeps an earlier
``ci: needs attention`` verdict or reports ``ci: validating`` until it settles.

Every value that is specific to this repository's own pipeline — the CI
workflow file name, the FlowTree remediation job and artifact names, the
commit-status context, whether a separate test-run stage is even expected, and
the plan-approval directory layout — is read through ``Config``. ``DEFAULTS``
reproduces this repository's own behaviour exactly, so a direct call with no
``config`` argument (and every call the existing tests make) is unaffected.
``Config.from_env`` builds one from the environment the reusable workflow
(``pr-status-labels-run.yaml``) sets, so another repository adopting it through
a short caller workflow gets labels that fit its own pipeline rather than one
that assumes this repository's FlowTree jobs exist. See that workflow's header
for the adoption example.

Usage:
    pr-status-labels.py [--branch BRANCH] [--dry-run]

Environment:
    GH_TOKEN  a token with pull-requests and issues write, actions, checks and
              statuses read
    REPO      owner/name
    GITHUB_STEP_SUMMARY  when set, a table of every pull request's state is
              appended to it
    See ``Config.from_env`` for the variables that adapt the script to a
    repository other than this one.
"""

import argparse
import dataclasses
import datetime
import importlib.util
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

_HERE = os.path.dirname(os.path.abspath(__file__))
_spec = importlib.util.spec_from_file_location(
    "collect_observed_flakes", os.path.join(_HERE, "collect-observed-flakes.py"))
flakes = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(flakes)
_threads_spec = importlib.util.spec_from_file_location(
    "review_thread_state", os.path.join(_HERE, "review_thread_state.py"))
review_threads = importlib.util.module_from_spec(_threads_spec)
_threads_spec.loader.exec_module(review_threads)

WORKFLOW_FILE = "analysis.yaml"
VALIDATE_EVENT = "pull_request"
TEST_EVENT = "deployment"
ALL_CHECKS = "All Checks"
TEST_CHECKS = "Test Checks"

# The workflow a plan's approval dispatches to implement it (this repository's
# Verify Completion), and the event that dispatch fires. A run of it on a plan
# branch's head is the GitHub-visible record that implementation was launched,
# the signal the ci: implementing state is derived from — see implementation_launched.
IMPLEMENT_WORKFLOW = "verify-completion.yaml"
IMPLEMENT_EVENT = "workflow_dispatch"

# The retry gate in auto-resolve-submit.yaml re-runs a failed test run until
# this attempt; keep it equal to that workflow's MAX_ATTEMPTS.
MAX_ATTEMPTS = 3

# How long after a failed test run finishes the retry gate is given to re-run
# it before the failure is reported as needing attention.
RETRY_DECISION_MINUTES = 15

VALIDATING = "ci: validating"
AUTO_REVIEW = "ci: auto-review"
FULL_TESTS = "ci: full tests"
AUTO_FIX = "ci: auto-fix"
READY = "ci: ready for review"
NEEDS_ATTENTION = "ci: needs attention"
REVIEW_LIMIT = "ci: review limit"
STALLED = "ci: stalled"
READY_TO_LAUNCH = "ci: ready to launch"
IMPLEMENTING = "ci: implementing"
COMPANION = "ci: companion"
AWAITING_APPROVAL = "ci: awaiting approval"
OWNER_ACTION = "ci: owner action"

# The commit status submit-agent-job.sh sets on the head commit when the
# controller refuses a remediation pass because the per-PR cap is reached.
CAP_STATUS = "remediation-cap"

# The commit status dispatch-conflict-resolution.py sets on a head commit when
# it dispatches a conflict-resolution job for a dirty pull request. While it is
# in flight the pull request is a fix in progress (ci: auto-fix), not one that
# needs attention. The status is on the conflicted head commit, so a push that
# resolves the conflict moves the head off it and the label clears by itself.
CONFLICT_STATUS = "conflict-resolution"

# The commit status submit-agent-job.sh sets on a companion pull request's head
# commit when the controller skips its review because another repository's
# workstream owns the branch (matchedAsDependentRepo). See "Pull request pairs".
DEPENDENT_STATUS = "dependent-repo"

# The commit status companion-sync.py sets on an owning pull request's head
# commit when a companion branch has a commit newer than the one the last run
# built against. Runs that started before it are stale. This repository owns no
# companions, so its own default is off; an owning repository's caller sets it.
COMPANION_STATUS = ""

# The commit statuses that say whether a remediation agent is really working.
# See "What an agent was sent" in the module docstring.
SUBMITTED_STATUS = "remediation-submitted"

# The commit status submit-agent-job.sh sets when the controller dispatched no
# review and started the test run instead (see "No review coming").
SETTLED_STATUS = "settled-ci"
OUTCOME_STATUS = "remediation-outcome"
REJECTED_STATUS = "remediation-rejected"

# The commit status submit-agent-job.sh sets on a head whose remediation the
# controller did not dispatch because an owner-action verdict still holds.
OWNER_ACTION_STATUS = "owner-action"

# The hidden marker the controller appends to its remediation-outcome comment
# (RemediationOutcomeReporter.marker), read by outcome_comment_state.
MARKER_PATTERN = re.compile(
    r"<!-- remediation-outcome head=([0-9a-f]+) outcome=([a-z-]+)"
    r"(?: gate=([A-Za-z0-9_.-]+))? -->")

# The author associations whose comments may carry that marker: the controller
# posts through the owner's account, and nobody else's marker is believed.
MARKER_AUTHORS = ("OWNER", "MEMBER", "COLLABORATOR")

# How long a staged fix request may wait for Auto-Resolve Submit to record its
# submission before the pull request is reported as needing attention.
SUBMIT_GRACE_MINUTES = 30

# GitHub computes mergeability lazily; how often, and how far apart, gather
# re-reads a pull request whose mergeable state is still unknown.
MERGEABILITY_POLLS = 3
MERGEABILITY_POLL_SECONDS = 2

# How long a companion may wait on its owning pull request before it is
# reported stalled: longer than the owner's validate, review and full test
# stages together (1 + 4 + 10 hours), so the stall means the pair is stuck.
COMPANION_STALL_HOURS = 24

# label -> (colour, description, hours in the state before it is stalled;
# None never stalls). Each description says what is true and what to do next,
# within GitHub's 100-character limit on a label description.
LABELS = {
    VALIDATING: ("c5def5", "Validate run (build, static checks) in progress. "
                           "Next: wait for it", 1),
    AUTO_REVIEW: ("d4c5f9", "An agent is reviewing the branch; full tests start "
                            "after. Next: wait, nothing to do", 4),
    FULL_TESTS: ("fbca04", "The full test run (with flaky-test retries) is in "
                           "progress. Next: wait for it", 10),
    AUTO_FIX: ("f9a03f", "Full tests failed and an agent is fixing them. Next: "
                         "wait for its commit", 4),
    READY: ("0e8a16", "Not a draft; validate and full tests passed on head. "
                      "Next: resolve review threads, then merge", None),
    NEEDS_ATTENTION: ("d93f0b", "CI stopped with no agent working on it. Next: "
                                "a person reads the runs and acts", None),
    REVIEW_LIMIT: ("5319e7", "The auto-review/auto-fix pass limit was reached. "
                             "Next: a person reviews the branch", None),
    STALLED: ("b60205", "In this CI state longer than it should take. Next: "
                        "check why the stage is stuck", None),
    READY_TO_LAUNCH: ("0e8a16", "Draft plan, CI passed; not ready to merge. "
                                "Next: approve it (mark ready) to launch it",
                      None),
    AWAITING_APPROVAL: ("bfd4f2", "Draft, CI passed; not ready to merge. Next: "
                                  "the owner approves the plan or marks it ready",
                        None),
    IMPLEMENTING: ("d4c5f9", "An agent is implementing the approved plan. Next: "
                             "wait for its first commit", None),
    COMPANION: ("c2e0c6", "Covered by the owning repository's pull request. "
                          "Next: follow that pull request", COMPANION_STALL_HOURS),
    OWNER_ACTION: ("b60205", "An owner-only gate stopped the agents (see PR "
                             "comment). Next: the owner overrides it or edits paths",
                   None),
}

# The jobs whose success means a remediation agent was submitted.
VALIDATE_SUBMITTERS = ("auto-review-submit", "auto-resolve-python-submit")
TEST_SUBMITTERS = ("auto-resolve-python-submit",)

# The job of the implementation workflow whose success means the agent was
# actually submitted. implement-plan.yaml's submit job is ``verify``, reported
# by GitHub under this repository's caller job (verify-completion.yaml's
# ``implement``) as ``implement / verify``. A completed implementation run
# concludes success even when that job was skipped — the in-flight-job guard —
# so ci: implementing is read from this job, not from the run's own conclusion.
IMPLEMENT_SUBMITTERS = ("implement / verify",)
STAGED_REQUEST = "auto-resolve-request"

# The artifact auto-review uploads when a push settled the review loop because
# the diff since the previous validate run touched only .ftignore-marked
# directories. A completed validate run that carries it and sent no review agent
# is the loop ending — the controller starts the test run — not a run that
# finished without sending an agent, so it must not read as ci: needs attention.
SETTLE_MARKER = "review-settled"

# A repository with no plan-approval workflow at all (no draft-plan convention,
# no "docs/plans" directory) disables the ready-to-launch marker entirely by
# leaving Config.plans_dir empty; see ready_to_launch.
PLANS_DIR = "docs/plans"
DOCS_DIR = "docs/"
PLAN_EXCLUDE_PATTERN = "MANAGER_LOG.md"

# The stage labels that mean an automated pass is in progress or about to run:
# a validate run, a review agent's loop, the full test run, a fix agent, or an
# agent implementing an approved plan (``ci: implementing``, which ``derive``
# never returns — ``main`` substitutes it; see ``implementation_launched``).
# A plan in one of these is by definition not ready to launch — an agent is
# still validating, reviewing, testing, fixing or implementing it — so the
# ready-to-launch marker is never shown beside one of them. All but
# ``ci: implementing`` also carry a non-None ``LABELS`` time budget and so can
# stall; ``ci: implementing`` is in progress but never stalls, like the
# ready-to-launch marker it supersedes. The settled stages
# (``ci: ready for review``, ``ci: needs attention``, ``ci: owner action``,
# ``ci: review limit``) never stall and are where the marker is allowed: on
# ``ci: needs attention``, ``ci: owner action`` and ``ci: review limit`` it
# sits beside the stage; on ``ci: ready for review``
# it takes that label's place (see ``wanted_labels``). ``ci: awaiting approval``
# is the settled stage a draft shows in place of ``ci: ready for review``.
IN_PROGRESS = frozenset({VALIDATING, AUTO_REVIEW, FULL_TESTS, AUTO_FIX,
                         IMPLEMENTING, COMPANION})


@dataclasses.dataclass(frozen=True)
class Config:
    """Everything about this script's behaviour that is specific to one
    repository's pipeline, rather than to the ``ci: `` label taxonomy itself
    (which is universal — see ``LABELS``).

    ``DEFAULTS`` reproduces this repository's own pipeline exactly, so every
    function below defaults to it and a caller that never mentions ``Config``
    (every existing call, including the whole test suite) is unaffected.
    ``from_env`` is what ``main`` uses, reading the environment the reusable
    workflow (``pr-status-labels-run.yaml``) sets from its inputs, so another
    repository's caller can turn off the parts of this pipeline it does not
    have rather than inherit a false reading of its own CI."""

    workflow_file: str = WORKFLOW_FILE
    validate_event: str = VALIDATE_EVENT
    test_event: str = TEST_EVENT
    all_checks: str = ALL_CHECKS
    test_checks: str = TEST_CHECKS
    validate_submitters: tuple = VALIDATE_SUBMITTERS
    test_submitters: tuple = TEST_SUBMITTERS
    staged_request: str = STAGED_REQUEST
    settle_marker: str = SETTLE_MARKER
    cap_status: str = CAP_STATUS
    # The commit-status context a dispatched conflict-resolution job is marked
    # with (dispatch-conflict-resolution.py). Empty disables the in-progress
    # reading, for a repository with no conflict dispatcher — a dirty pull
    # request there stays ci: needs attention.
    conflict_status: str = CONFLICT_STATUS
    # The commit-status context marking a companion pull request whose review
    # the owning repository's pull request runs (ci: companion). Empty disables
    # that reading. See "Pull request pairs" in the module docstring.
    dependent_status: str = DEPENDENT_STATUS
    # The commit-status context marking an owning pull request whose companion
    # branch moved past what its runs built against; runs older than it are
    # stale. Empty (this repository's own default) disables the check.
    companion_status: str = COMPANION_STATUS
    max_attempts: int = MAX_ATTEMPTS
    retry_decision_minutes: int = RETRY_DECISION_MINUTES
    # Whether the pipeline runs a separate, later test-run stage after the
    # validate run (this repository's deployment-triggered run). False means a
    # validate run that passes is the whole pipeline, so it is reported READY
    # on its own rather than held at NEEDS_ATTENTION awaiting a run that never
    # starts.
    expect_test_run: bool = True
    plans_dir: str = PLANS_DIR
    docs_dir: str = DOCS_DIR
    plan_exclude_pattern: str = PLAN_EXCLUDE_PATTERN
    # The workflow whose run on a plan branch's head means implementation was
    # launched (the ci: implementing state). Empty disables that state, for a
    # repository with no such plan-implementation workflow.
    implement_workflow: str = IMPLEMENT_WORKFLOW
    # The job of implement_workflow whose success means the implementation agent
    # was submitted (not merely that the run finished). Empty disables the
    # ci: implementing state, like an empty implement_workflow.
    implement_submitters: tuple = IMPLEMENT_SUBMITTERS
    # The submit-outcome, job-outcome and not-submitted contexts. They are read
    # only with cap_status, which the same FlowTree scripts write.
    submitted_status: str = SUBMITTED_STATUS
    outcome_status: str = OUTCOME_STATUS
    rejected_status: str = REJECTED_STATUS
    # The context marking a head whose remediation an owner-action hold kept
    # from being dispatched (ci: owner action). Read with cap_status as well.
    owner_action_status: str = OWNER_ACTION_STATUS
    # The context marking a head commit whose test run the controller started
    # because no review was coming. Read with cap_status, like the three above.
    settled_status: str = SETTLED_STATUS
    submit_grace_minutes: int = SUBMIT_GRACE_MINUTES
    # Whether a pull request that would read ci: ready for review is first
    # checked for unanswered review threads (see "Unanswered review threads"
    # in the module docstring). It needs only pull-requests read.
    review_threads: bool = True
    # The temporary REVIEW_THREADS_ACCEPT_ANY_REPLY switch: any reply after a
    # thread's root answers it (review_thread_state.accepts_any_reply). Off
    # unless the variable is exactly "true"; deleted after the marker deploy.
    review_threads_accept_any_reply: bool = False

    def remediation_statuses(self):
        """The commit-status contexts that record what became of a remediation
        submission (see "What an agent was sent" in the module docstring).

        They ride on ``cap_status``: ``submit-agent-job.sh``, the controller and
        the staged-request submitters that write them are the same FlowTree
        machinery that writes the cap, so a repository that reads the cap reads
        these as well — including one calling the reusable workflow — and a
        repository with no cap (``cap_status`` empty) reads none of them.
        An individual context left empty is skipped."""
        if not self.cap_status:
            return ()
        return tuple(context for context in (
            self.submitted_status, self.outcome_status, self.rejected_status,
            self.owner_action_status) if context)

    def records_submissions(self):
        """Whether a successful submission is recorded on the head commit, so
        that a staged request with no record means nothing was submitted."""
        return self.submitted_status in self.remediation_statuses()

    @classmethod
    def from_env(cls, env=None):
        """Build a ``Config`` from the environment, falling back to this
        repository's own defaults for every variable that is unset.

        ``VALIDATE_SUBMITTERS``/``TEST_SUBMITTERS`` are comma-separated job
        names; set but empty means "no such job exists in this pipeline",
        which disables the auto-review/auto-fix/review-limit states derived
        from them — distinct from leaving the variable unset, which keeps this
        repository's own FlowTree job names. ``MAX_ATTEMPTS`` and
        ``RETRY_DECISION_MINUTES`` are integers; ``EXPECT_TEST_RUN`` is a
        boolean (``true``/``false``, case-insensitive; anything else but empty
        is an error). An empty ``PLANS_DIR`` disables the ready-to-launch
        marker entirely, for a repository with no plan-approval workflow.
        ``REVIEW_THREADS_ACCEPT_ANY_REPLY`` is on only when it is exactly
        ``true`` and off for any other value, never an error."""
        env = os.environ if env is None else env
        fields = dataclasses.fields(cls)
        kwargs = {}
        for field in fields:
            name = field.name.upper()
            if name not in env:
                continue
            value = env[name]
            if name == review_threads.ACCEPT_ANY_REPLY_VARIABLE:
                kwargs[field.name] = review_threads.accepts_any_reply(value)
            elif field.type is tuple:
                kwargs[field.name] = tuple(
                    item for item in (v.strip() for v in value.split(",")) if item)
            elif field.type is int:
                kwargs[field.name] = int(value)
            elif field.type is bool:
                normalised = value.strip().lower()
                if normalised not in ("true", "false"):
                    raise ValueError("%s must be true or false, not %r"
                                     % (name, value))
                kwargs[field.name] = normalised == "true"
            else:
                kwargs[field.name] = value
        return cls(**kwargs)


DEFAULTS = Config()


def parse_time(value):
    """A GitHub timestamp as an aware datetime, or None."""
    if not value:
        return None
    return datetime.datetime.fromisoformat(value.replace("Z", "+00:00"))


def newest(items, key="created_at"):
    """The item with the latest ``key`` timestamp, or None."""
    dated = [item for item in items if item.get(key)]
    return max(dated, key=lambda item: parse_time(item[key])) if dated else None


def submitted(jobs, names):
    """True when one of the named jobs succeeded."""
    return any(job.get("name") in names and job.get("conclusion") == "success"
               for job in jobs)


def check_conclusion(check_runs, name):
    """The conclusion of the newest check run with this name, or None.

    Newest is the highest id: check run ids increase with creation, and a
    queued check run has no ``started_at`` yet, so ordering by start time would
    pass over the queued gate and report an older run's result instead."""
    named = [run for run in check_runs
             if run.get("name") == name and run.get("id") is not None]
    latest = max(named, key=lambda run: run["id"]) if named else None
    return latest.get("conclusion") if latest else None


def gate_passed(check_runs, name):
    """Whether a named check-run gate has passed, or there is no such gate to
    check: a repository whose pipeline has no equivalent of this repository's
    ``All Checks``/``Test Checks`` aggregator leaves the ``Config`` field
    empty, and every PR of that repository then passes the gate trivially."""
    return not name or check_conclusion(check_runs, name) == "success"


def mergeability_unknown(pr):
    """Whether GitHub has not yet computed if the pull request merges cleanly.

    GitHub computes mergeability lazily: right after a push, or a change to
    the base branch, the detail answers ``mergeable: null`` and
    ``mergeable_state: "unknown"``. A pull request in that state may well be
    conflicted, so it must never be reported ready for review."""
    return pr.get("mergeable_state") == "unknown" or (
        "mergeable" in pr and pr["mergeable"] is None)


def unsettled_mergeability(facts, now):
    """The state of a pull request whose runs passed while GitHub has not yet
    computed its mergeability: the earlier conflict verdict when the pull
    request already carries one (``ci: needs attention``), otherwise
    ``ci: validating`` until the next call reads a settled answer. Never
    ``ci: ready for review``, which a conflicted pull request would otherwise
    flap to and back."""
    since = now.strftime("%Y-%m-%dT%H:%M:%SZ")
    if NEEDS_ATTENTION in facts.get("current_labels", ()):
        return NEEDS_ATTENTION, since, \
            "mergeability not yet computed by GitHub; keeping the earlier verdict"
    return VALIDATING, since, "mergeability not yet computed by GitHub"


def remediation_record(facts, since):
    """The newest remediation-status record (see ``Config.remediation_statuses``)
    created at or after ``since`` — the start of the run whose remediation is
    in question — or None. A record from before the run belongs to an earlier
    run's agent and says nothing about this one's."""
    start = parse_time(since)
    records = [status for status in facts.get("remediation", [])
               if start is None or (parse_time(status.get("created_at")) or start)
               >= start]
    return newest(records)


def settled_for(facts, run, record):
    """The time the controller started the test run because no review was
    coming for ``run`` (the ``settled-ci`` status), or None when the status
    belongs to another run. The status names the validate run that posted it
    (``settled_ci_run``); when both that and the run's id are known they must
    match, since a status on the shared head commit may come from an earlier
    run of the same commit that overlapped this one. A status naming no run is
    judged by time: it must be no older than the run's start. Either way a
    remediation ``record`` of this run newer than the status means a review
    was dispatched after all, and wins."""
    settled = facts.get("settled_ci")
    if not settled:
        return None
    settled_run = facts.get("settled_ci_run")
    if settled_run is not None and run.get("id") is not None:
        if str(settled_run) != str(run["id"]):
            return None
    else:
        started = run.get("run_started_at") or run.get("created_at")
        if started and parse_time(settled) < parse_time(started):
            return None
    if record and parse_time(record.get("created_at")) \
            and parse_time(record["created_at"]) > parse_time(settled):
        return None
    return settled


def stop_reason(record, config=DEFAULTS):
    """Why no remediation agent is working, read from ``record`` (from
    ``remediation_record``), or None when the record does not say so — no
    record at all, or a successful submission."""
    if record is None or record.get("state") != "failure":
        return None
    description = record.get("description") or "no reason recorded"
    context = record.get("context")
    if context == config.outcome_status:
        return "the agent stopped without a commit: " + description
    if context == config.rejected_status:
        return "the request was not submitted: " + description
    if context == config.submitted_status:
        return "no agent was sent: " + description
    if context == config.owner_action_status:
        return "no agent was sent: " + description
    return None


def stop_label(record, config=DEFAULTS):
    """The label a stopped ``record`` (one ``stop_reason`` explains) reads:
    ``ci: owner action`` for the hold that kept a remediation from being
    dispatched, ``ci: needs attention`` for every other stop."""
    if record.get("context") == config.owner_action_status:
        return OWNER_ACTION
    return NEEDS_ATTENTION


def derive(facts, now, config=DEFAULTS):
    """The state of one pull request: ``(label, since, reason)``.

    ``facts`` is what ``gather`` collects: the pull request, its head commit's
    newest validate and test runs, those runs' jobs, whether a request was
    staged, and the head commit's check runs. ``since`` is when the state
    began, which decides whether it has stalled.

    A conflicted pull request gets no ``pull_request`` run at all — GitHub
    builds no trial-merge commit for a dirty head — so such a head reaches none
    of the run-based branches below. When a conflict-resolution job is in flight
    for it, that is reported first, ahead of the run-dependent logic; a dirty
    head that does carry a run is still handled within those branches."""
    pr = facts["pr"]
    test = facts.get("test_run")
    validate = facts.get("validate_run")
    checks = facts.get("check_runs", [])
    # A run that started before a companion branch moved tested old companion
    # code (see "Pull request pairs"): a stale test run is ignored, and a stale
    # validate run reads as validating until the restarted run replaces it.
    moved = facts.get("companion_moved_at")
    if test and started_before(test, moved):
        test = None
    if not test and validate and started_before(validate, moved):
        return VALIDATING, moved, \
            "a companion branch has a newer commit; the pipeline is restarting"
    if pr.get("mergeable_state") == "dirty" and not test and not validate \
            and facts.get("conflict_resolving"):
        return AUTO_FIX, pr.get("updated_at"), \
            "merge conflict; a conflict-resolution agent is resolving it"
    if test:
        started = test.get("run_started_at") or test.get("created_at")
        if test.get("status") != "completed":
            return FULL_TESTS, started, "test run attempt %s in progress" % (
                test.get("run_attempt", 1))
        finished = test.get("updated_at")
        # Check runs belong to the commit, not to a run, so an earlier test
        # run's passing Test Checks must not make a failed run look ready.
        if test.get("conclusion") == "success" and \
                gate_passed(checks, config.test_checks):
            if not gate_passed(checks, config.all_checks):
                return NEEDS_ATTENTION, finished, \
                    "Test Checks passed but All Checks has not"
            if pr.get("mergeable_state") == "dirty":
                if facts.get("conflict_resolving"):
                    return AUTO_FIX, finished, \
                        "merge conflict; a conflict-resolution agent is resolving it"
                return NEEDS_ATTENTION, finished, "merge conflict with the base"
            if mergeability_unknown(pr):
                return unsettled_mergeability(facts, now)
            return READY, finished, "both runs passed"
        if test.get("conclusion") == "cancelled":
            return NEEDS_ATTENTION, finished, "test run cancelled"
        sent = submitted(facts.get("test_jobs", []), config.test_submitters)
        # A companion's fix belongs to its owning pull request whether or not
        # this run staged a request, so the dependent status alone suffices.
        if facts.get("staged") or sent or facts.get("dependent"):
            if facts.get("dependent"):
                return COMPANION, finished, \
                    "companion pull request; the owning repository's pull " \
                    "request owns the fix"
            if facts.get("capped"):
                return REVIEW_LIMIT, facts["capped"], \
                    "the controller refused the fix: per-PR pass limit reached"
            record = remediation_record(facts, started)
            stop = stop_reason(record, config)
            if stop:
                return stop_label(record, config), record.get("created_at"), stop
            if not sent and record is None and config.records_submissions() \
                    and finished and now - parse_time(finished) > \
                    datetime.timedelta(minutes=config.submit_grace_minutes):
                return NEEDS_ATTENTION, finished, \
                    "a fix request was staged but no submission was recorded"
            return AUTO_FIX, finished, "agent sent after attempt %s" % (
                test.get("run_attempt", 1))
        if (test.get("run_attempt", 1) < config.max_attempts and finished and
                now - parse_time(finished) <
                datetime.timedelta(minutes=config.retry_decision_minutes)):
            return FULL_TESTS, started, "waiting for the retry decision"
        return NEEDS_ATTENTION, finished, \
            "test run failed and no agent was sent"
    if validate:
        if validate.get("status") != "completed":
            return VALIDATING, validate.get("created_at"), \
                "validate run in progress"
        finished = validate.get("updated_at")
        if submitted(facts.get("validate_jobs", []), config.validate_submitters):
            if facts.get("dependent"):
                return COMPANION, finished, \
                    "companion pull request; the owning repository's pull " \
                    "request runs the review and tests"
            if facts.get("capped"):
                return REVIEW_LIMIT, facts["capped"], \
                    "the controller refused the review: per-PR pass limit reached"
            started = validate.get("run_started_at") or validate.get("created_at")
            record = remediation_record(facts, started)
            settled = settled_for(facts, validate, record)
            if settled:
                return FULL_TESTS, settled, \
                    "no review was dispatched; the controller started the test run"
            stop = stop_reason(record, config)
            if stop:
                return stop_label(record, config), record.get("created_at"), stop
            return AUTO_REVIEW, finished, "review agent sent"
        if facts.get("settled") and validate.get("conclusion") == "success":
            return AUTO_REVIEW, finished, \
                "settled on ignored-only changes; the test run is starting"
        if validate.get("conclusion") == "cancelled":
            return NEEDS_ATTENTION, finished, "validate run cancelled"
        if not config.expect_test_run and validate.get("conclusion") == "success" \
                and gate_passed(checks, config.all_checks):
            if pr.get("mergeable_state") == "dirty":
                if facts.get("conflict_resolving"):
                    return AUTO_FIX, finished, \
                        "merge conflict; a conflict-resolution agent is resolving it"
                return NEEDS_ATTENTION, finished, "merge conflict with the base"
            if mergeability_unknown(pr):
                return unsettled_mergeability(facts, now)
            return READY, finished, "validate run passed"
        return NEEDS_ATTENTION, finished, \
            "validate run finished without sending an agent"
    # A dirty head gets no run at all — GitHub builds no trial-merge commit for
    # it — so a conflict that no agent is resolving (the in-flight case returned
    # AUTO_FIX at the top) reaches here, not ci: validating, which would wait on
    # a run that can never start.
    if pr.get("mergeable_state") == "dirty":
        return NEEDS_ATTENTION, pr.get("updated_at"), "merge conflict with the base"
    return VALIDATING, pr.get("updated_at"), "no run for the head commit yet"


def started_before(run, moment):
    """Whether ``run`` started before ``moment`` (a GitHub timestamp). A run's
    ``run_started_at`` is its latest attempt's start, so a re-run attempt counts
    from when it was re-run. False when ``moment`` is unset."""
    when = parse_time(moment)
    if when is None:
        return False
    start = parse_time(run.get("run_started_at") or run.get("created_at"))
    return start is not None and start < when


def is_stalled(label, since, now):
    """True when the pull request has been in ``label`` longer than allowed."""
    hours = LABELS[label][2]
    when = parse_time(since)
    if hours is None or when is None:
        return False
    return now - when > datetime.timedelta(hours=hours)


def plan_candidate_pr(pr, repo):
    """An open pull request shaped like a plan branch's: head a branch in this
    repository (not a fork) and base the repository's default branch — draft or
    not.

    A plan branch's pull request is a draft while it awaits approval and off
    draft once approved, so the two plan states (``ready_to_launch`` while draft,
    ``implementation_launched`` once approved) share this shape and differ only
    in the draft flag. ``gather`` reads it to decide whether the changed files
    are worth fetching."""
    base = pr.get("base") or {}
    head = pr.get("head") or {}
    default_branch = (base.get("repo") or {}).get("default_branch")
    return default_branch is not None \
        and base.get("ref") == default_branch \
        and (head.get("repo") or {}).get("full_name") == repo


def draft_plan_pr(pr, repo):
    """Condition 1 of ``ready_to_launch``: a ``plan_candidate_pr`` that is still
    a draft — the state a plan branch's pull request is in while it awaits
    approval.

    This is ``pr-target-ready-plan.yaml``'s trigger (``pull_request_target`` of a draft
    marked ready, base the default branch) together with ``plan-ready.yaml``'s
    fork guard (the head is a branch in this repository); ``ready_to_launch``
    rechecks it.

    Only ``draft is True`` confirms a draft. A missing flag or a value of the
    wrong type (``"false"``, ``1``) confirms nothing, so it is not a draft plan
    and ``ready_to_launch`` stays false: the marker never claims an approval
    could launch a pull request whose draft status GitHub did not report."""
    return pr.get("draft") is True and plan_candidate_pr(pr, repo)


def plan_only(files, config=DEFAULTS):
    """Whether the changed file set is a plan an approval would launch an
    implementation for, with none of that implementation landed yet: every
    changed file under ``config.docs_dir`` and at least one newly added ``.md``
    under ``config.plans_dir`` whose path does not match
    ``config.plan_exclude_pattern`` (the manager log).

    This is exactly the shape the launch chain acts on — ``plan-ready.yaml``
    dispatches on any docs-only pull request, and ``implement-plan.yaml``'s
    ``detect-plan`` then needs a real added plan — so it describes the same set
    of branches as that chain, which ``ready_to_launch`` mirrors. Keeping the
    two aligned is the point: a plan-only pull request is the one held back from
    ``ci: ready for review`` (a plan is not reviewable work) and the only shape
    that can carry ``ci: implementing``, and both must cover every branch an
    approval would launch. A branch that only edits docs, adds only the manager
    log, or carries any file outside ``config.docs_dir`` is not plan-only.

    A repository with no plan-approval workflow leaves ``config.plans_dir``
    empty, which makes nothing plan-only. An empty diff is not plan-only."""
    if not config.plans_dir:
        return False
    files = files or []
    names = [item.get("filename", "") for item in files]
    docs_prefix = config.docs_dir.rstrip("/") + "/"
    if not names or not all(name.startswith(docs_prefix) for name in names):
        return False
    plans_prefix = config.plans_dir.rstrip("/") + "/"
    exclude = re.compile(config.plan_exclude_pattern) \
        if config.plan_exclude_pattern else None
    return any(item.get("status") == "added"
               and item.get("filename", "").startswith(plans_prefix)
               and item.get("filename", "").endswith(".md")
               and not (exclude and exclude.search(item.get("filename", "")))
               for item in files)


def ready_to_launch(facts, repo, config=DEFAULTS):
    """Whether, if an approver switched this draft pull request to ready for
    review now, that switch would launch an implementation agent.

    It mirrors the conditions of the ``pr-target-ready-plan.yaml`` -> ``plan-ready.yaml``
    -> ``verify-completion.yaml`` -> ``implement-plan.yaml`` chain a
    ready-for-review transition runs: the pull request is an open draft of this
    repository, targeting its default branch, with a head branch here and not a
    fork (``pr-target-ready-plan.yaml``'s trigger and ``plan-ready.yaml``'s fork guard,
    ``draft_plan_pr``), and its changed files are a launchable plan — docs-only
    with a new plan document (``plan-ready.yaml``'s docs-only gate and
    ``implement-plan.yaml``'s added-plan ``detect-plan``, ``plan_only``). A plan
    branch keeps that file shape from its first plan commit until implementation
    lands, so ``ready_to_launch`` is ``draft_plan_pr`` and ``plan_only``
    together, and the marker is defined over the same branches as the
    ``ci: implementing`` signal a launch produces.

    A repository with no plan-approval workflow leaves ``config.plans_dir``
    empty, which disables the marker outright: ``plan_only`` is never true.

    Two conditions the chain enforces are NOT checked, because the labeller
    cannot see them: that the branch's FlowTree workstream has no job pending
    or running (``implement-plan.yaml``'s in-flight guard, ``workstream-idle.sh``),
    and that the person who switches it is in ``PLAN_APPROVERS``
    (``plan-ready.yaml``'s allowlist). The marker can therefore show while
    either would refuse the switch."""
    if not draft_plan_pr(facts["pr"], repo):
        return False
    return plan_only(facts.get("files"), config)


def implementation_launched(facts, repo, config=DEFAULTS):
    """Whether an implementation of an approved plan has been launched on this
    branch and has not yet pushed a commit — the ``ci: implementing`` state.

    Approving a plan (``plan-ready.yaml``, or a manual dispatch /
    ``project_verify_branch``) dispatches ``config.implement_workflow`` on the
    branch, which registers the workstream and submits the implementation agent.
    That dispatch is the GitHub-visible record of "the branch's latest job is
    the implementation job", the analogue of ``ci: auto-review`` reading an
    ``auto-review-submit`` job: ``gather`` finds the newest such run whose head
    is this branch's current head commit. Because the branch is still
    ``plan_only`` — the agent has not committed — that run's head is the plan
    commit, so its presence means launched-but-not-yet-committed. As soon as the
    agent pushes, the head moves, the branch is no longer plan-only and this run
    no longer matches the head, so the state clears into the normal flow.

    A completed run counts as a launch only when its submit job
    (``config.implement_submitters`` — ``implement-plan.yaml``'s ``verify`` job)
    succeeded. The run's own top-level conclusion is success even when that job
    was *skipped*, which ``implement-plan.yaml`` does when ``register-workstream``
    finds the branch's workstream already has a job in flight: the dispatch then
    submitted nothing, so it is not a launch. A run that failed outright (an
    invalid dispatch) has no successful submit job either. An in-progress
    dispatch is a launch still under way, so it counts before its jobs exist.
    Disabled when ``config.plans_dir``, ``config.implement_workflow`` or
    ``config.implement_submitters`` is empty."""
    if not config.plans_dir or not config.implement_workflow \
            or not config.implement_submitters:
        return False
    if not plan_candidate_pr(facts["pr"], repo):
        return False
    if not plan_only(facts.get("files"), config):
        return False
    run = facts.get("implement_run")
    if run is None:
        return False
    # A completed run concludes success even when its submit job was skipped,
    # so confirm the launch from that job; an in-progress dispatch counts.
    if run.get("status") != "completed":
        return True
    return submitted(facts.get("implement_jobs", []), config.implement_submitters)


def wanted_labels(label, stalled, ready, plan=False, draft=False):
    """The exact set of ``ci: `` labels a pull request in stage ``label`` should
    carry. ``label_changes`` and the step-summary reporting both read it, so the
    rule that composes the wanted set lives in one place and the freshly derived
    ``label`` decides it each time.

    ``stalled`` adds ``ci: stalled`` beside the stage. ``ready`` requests the
    ready-to-launch marker, honoured only beside a settled stage (not one of
    ``IN_PROGRESS``): a plan an agent is still validating, reviewing, testing or
    fixing is not ready to launch, so ``ci: ready to launch`` and
    ``ci: auto-review`` (or ``ci: validating`` / ``ci: full tests`` /
    ``ci: auto-fix`` / ``ci: implementing``) can never both be present. On the
    settled stage ``ci: ready for review`` the marker takes that label's place
    rather than joining it — a settled draft plan that is ready to launch is
    waiting for the owner to approve it off draft, not for a reviewer to merge
    it — so the two are never both wanted. Beside the other settled stages
    (``ci: needs attention``, ``ci: owner action``, ``ci: review limit``) the
    marker is added without replacing them.

    ``plan`` marks a plan-only branch (``plan_only``): it carries no
    implementation, so it is never ready for review. A plan-only draft follows
    the draft rule below; a plan-only pull request that is no longer a draft
    shows ``ci: needs attention`` on the settled ``ci: ready for review`` stage
    (``ci: ready to launch`` if ``ready`` is somehow requested) — never
    ``ci: ready for review``.

    ``draft`` marks a draft pull request, which is never ready for review
    whatever it changes: a draft is a plan awaiting the owner's approval (the
    planning jobs open their pull requests as drafts), so its passing runs say
    nothing about work that has not been launched. On the settled
    ``ci: ready for review`` stage a draft shows ``ci: ready to launch`` when an
    approver could launch it (``ready``) and ``ci: awaiting approval`` otherwise
    — a draft whose approval happens elsewhere (a companion of an owning plan
    pull request, a repository with no plan-approval workflow) or that is not
    plan-only. Once the draft is marked ready for review the flag clears and
    the normal ``ci: ready for review`` path applies.

    Only ``draft=False`` confirms a pull request is off draft. Any other value
    that is not ``True`` (``None`` when GitHub's answer omitted the flag, or a
    value of the wrong type) cannot confirm it, so the settled
    ``ci: ready for review`` stage reads ``ci: needs attention`` instead: the
    labeller fails closed rather than calling an unconfirmed draft ready."""
    wanted = {label}
    if stalled:
        wanted.add(STALLED)
    if draft is not False and label == READY:
        wanted.discard(READY)
        if draft is True:
            wanted.add(READY_TO_LAUNCH if ready else AWAITING_APPROVAL)
        else:
            wanted.add(NEEDS_ATTENTION)
        return wanted
    if plan and label == READY:
        wanted.discard(READY)
        wanted.add(READY_TO_LAUNCH if ready else NEEDS_ATTENTION)
        return wanted
    if ready and label not in IN_PROGRESS:
        wanted.add(READY_TO_LAUNCH)
        if label == READY:
            wanted.discard(READY)
    return wanted


def label_changes(current, label, stalled, ready=False, plan=False,
                  draft=False):
    """The ``ci: `` labels to add and to remove, as two sorted lists.

    The wanted set is ``wanted_labels(label, stalled, ready, plan, draft)``, the
    single place that composes it, so every caller inherits the rules: the
    ready-to-launch marker is suppressed beside an in-progress stage and
    replaces ``ci: ready for review`` on a settled draft plan rather than joining
    it, and neither a plan-only branch nor a draft ever carries
    ``ci: ready for review``. Every ``ci: `` label this script manages other
    than the wanted ones is removed; labels outside that set are left alone."""
    wanted = wanted_labels(label, stalled, ready, plan, draft)
    present = set(current) & set(LABELS)
    return sorted(wanted - present), sorted(present - wanted)


class StatusClient(flakes.GitHubClient):
    """The REST calls this script makes, isolated so ``gather`` and ``apply``
    can be driven by a fake in the unit tests."""

    def get(self, path):
        """GET a repository-relative path."""
        return self._request("/repos/%s/%s" % (self.repo, path))

    def get_all(self, path, key=None):
        """Every item of a repository-relative list endpoint, following its
        pages 100 at a time.

        ``key`` names the field holding the list for an endpoint that wraps
        each page in an object (``check_runs``, ``jobs``); without it the
        endpoint must answer with a bare JSON array."""
        separator = "&" if "?" in path else "?"
        items = []
        page = 1
        while True:
            payload = self.get("%s%sper_page=100&page=%d"
                               % (path, separator, page))
            batch = payload.get(key, []) if key else payload
            items.extend(batch)
            if len(batch) < 100:
                return items
            page += 1

    def graphql(self, query, variables):
        """Post one GraphQL query and return its parsed answer."""
        request = urllib.request.Request(
            "%s/graphql" % self.api, method="POST",
            data=json.dumps({"query": query, "variables": variables}).encode("utf-8"))
        request.add_header("Authorization", "Bearer %s" % self.token)
        request.add_header("Content-Type", "application/json")
        return json.loads(flakes.read_with_retry(request).decode("utf-8"))

    def send(self, method, path, body=None):
        """A write request to a repository-relative path."""
        url = "%s/repos/%s/%s" % (self.api, self.repo, path)
        data = json.dumps(body).encode("utf-8") if body is not None else None
        request = urllib.request.Request(url, data=data, method=method)
        request.add_header("Accept", "application/vnd.github+json")
        request.add_header("X-GitHub-Api-Version", "2022-11-28")
        request.add_header("Authorization", "Bearer %s" % self.token)
        if data is not None:
            request.add_header("Content-Type", "application/json")
        # Retry a transient 5xx/429/connection failure the same way reads do
        # (StatusClient.get goes through the inherited _request), so a blip while
        # applying a label does not fail the whole labelling run.
        flakes.read_with_retry(request)


def open_pulls(client, branch=None):
    """The repository's open pull requests from its own branches."""
    pulls = client.get_all("pulls?state=open")
    own = [pr for pr in pulls
           if (pr.get("head", {}).get("repo") or {}).get("full_name")
           == client.repo]
    if branch:
        own = [pr for pr in own if pr["head"]["ref"] == branch]
    return own


def capped_at(statuses, config=DEFAULTS):
    """When the head commit was marked with the remediation-cap status, or None.

    Statuses are listed newest first, and only the newest of a context counts,
    so a status later reset to success no longer marks the commit. A repository
    with no such commit-status convention leaves ``config.cap_status`` empty,
    which this never matches, so the cap is always None for it."""
    for status in statuses:
        if config.cap_status and status.get("context") == config.cap_status:
            return status.get("created_at") if status.get("state") == "failure" \
                else None
    return None


def conflict_resolving(statuses, config=DEFAULTS):
    """Whether a conflict-resolution job is in flight for the head commit.

    True when the newest status of ``config.conflict_status`` is present and not
    failed — ``dispatch-conflict-resolution.py`` sets it ``pending`` on dispatch,
    and a push that resolves the conflict moves the head off the commit, so the
    status is only ever read for a head that is still conflicted. Statuses are
    newest first and only the newest of a context counts. A repository with no
    conflict dispatcher leaves ``config.conflict_status`` empty, which this never
    matches.

    A conflict-resolution job is a remediation pass, so the controller marks
    the head commit with ``config.outcome_status`` when it ends BLOCKED or
    FAILED without a commit. A failing outcome no older than the dispatch means
    the job is over and nobody is resolving the conflict."""
    if not config.conflict_status:
        return False
    conflict = newest_status(statuses, config.conflict_status)
    if conflict is None or conflict.get("state") == "failure":
        return False
    if config.outcome_status in config.remediation_statuses():
        outcome = newest_status(statuses, config.outcome_status)
        if outcome is not None and outcome.get("state") == "failure":
            dispatched = parse_time(conflict.get("created_at"))
            ended = parse_time(outcome.get("created_at"))
            if dispatched is None or ended is None or ended >= dispatched:
                return False
    return True


def newest_status(statuses, context):
    """The newest status of ``context`` (statuses are listed newest first), or
    None; an empty ``context`` never matches."""
    for status in statuses:
        if context and status.get("context") == context:
            return status
    return None


def status_run_id(status):
    """The id of the workflow run a status's target URL names, as a string, or
    None when the status is None or its target names no run."""
    if not status:
        return None
    match = re.search(r"/actions/runs/(\d+)", status.get("target_url") or "")
    return match.group(1) if match else None


def settled_status(statuses, run, config=DEFAULTS):
    """The ``settled-ci`` status (``config.settled_status``) that belongs to the
    validate ``run``, or None. Two runs of one head commit can overlap, so the
    newest status overall may be an earlier run's settlement posted after this
    run's own: the newest status whose target names ``run`` is taken, and only
    when none does, the newest status naming no run at all (``settled_for``
    then judges that one by time). A status naming another run is never
    taken."""
    run_id = str(run["id"]) if run and run.get("id") is not None else None
    unnamed = None
    for status in statuses:
        if not config.settled_status or status.get("context") != config.settled_status:
            continue
        named = status_run_id(status)
        if named is None:
            unnamed = unnamed or status
        elif named == run_id:
            return status
    return unnamed


def read_detail(client, number, sleep=time.sleep):
    """The pull request's detail, re-read up to ``MERGEABILITY_POLLS`` times
    while GitHub is still computing its mergeability (``mergeability_unknown``).
    A detail still unknown after the polls is returned as it is; ``derive``
    then never reports it ready for review."""
    detail = client.get("pulls/%d" % number)
    for _ in range(MERGEABILITY_POLLS):
        if not mergeability_unknown(detail):
            break
        sleep(MERGEABILITY_POLL_SECONDS)
        detail = client.get("pulls/%d" % number)
    return detail


def gather(client, pr, config=DEFAULTS, sleep=time.sleep):
    """Everything ``derive`` reads about one pull request. ``sleep`` paces the
    mergeability re-reads (``read_detail``). The head commit is taken from the
    final detail read, so a push during those re-reads cannot pair the new
    head's mergeability with the old head's runs and statuses."""
    detail = read_detail(client, pr["number"], sleep)
    head = detail.get("head") or pr["head"]
    sha = head["sha"]
    branch = head["ref"]
    if config.workflow_file:
        runs = client.get("actions/workflows/%s/runs?head_sha=%s&per_page=50"
                          % (config.workflow_file, sha)).get("workflow_runs", [])
    else:
        runs = client.get("actions/runs?head_sha=%s&per_page=50"
                          % sha).get("workflow_runs", [])
    runs = [run for run in runs if run.get("head_branch") == branch]
    facts = {
        "pr": detail,
        "validate_run": newest(
            [r for r in runs if r["event"] == config.validate_event]),
        "test_run": newest([r for r in runs if r["event"] == config.test_event]),
        # Every page: matrix shards over several attempts can put a commit
        # past 100 check runs, and the newest gate may be on a later page.
        "check_runs": client.get_all(
            "commits/%s/check-runs" % sha, "check_runs"),
        "capped": None,
        "conflict_resolving": False,
        "remediation": [],
        "current_labels": [label.get("name") for label in
                           (pr.get("labels") or detail.get("labels") or [])],
    }
    # One statuses read feeds the cap, conflict-in-flight and pull request pair
    # readings; a pipeline that configures none of them skips it, so a consumer
    # needs statuses:read only when it sets one of them.
    if config.cap_status or config.conflict_status or config.dependent_status \
            or config.companion_status:
        statuses = client.get_all("commits/%s/statuses" % sha)
        if config.cap_status:
            facts["capped"] = capped_at(statuses, config)
        facts["conflict_resolving"] = conflict_resolving(statuses, config)
        facts["remediation"] = [
            status for status in (newest_status(statuses, context)
                                  for context in config.remediation_statuses())
            if status]
        if config.cap_status:
            settled = settled_status(statuses, facts["validate_run"], config)
            success = bool(settled) and settled.get("state") == "success"
            facts["settled_ci"] = settled.get("created_at") if success else None
            facts["settled_ci_run"] = status_run_id(settled) if success else None
        dependent = newest_status(statuses, config.dependent_status)
        facts["dependent"] = bool(dependent) and dependent.get("state") == "success"
        moved = newest_status(statuses, config.companion_status)
        facts["companion_moved_at"] = moved.get("created_at") if moved else None
    validate = facts["validate_run"]
    if validate and validate.get("status") == "completed":
        facts["validate_jobs"] = client.get_all(
            "actions/runs/%d/jobs?filter=all" % validate["id"], "jobs")
        # An auto-review that settled on ignored-only changes sends no agent, so
        # confirm the settle from its marker artifact rather than reading the run
        # as finishing without one. Only a successful run with no submitter can
        # settle this way, so the marker is only looked for then.
        if config.settle_marker and validate.get("conclusion") == "success" \
                and not submitted(facts["validate_jobs"], config.validate_submitters):
            # Count only a live marker. The artifact is retained for a day, but
            # GitHub keeps listing it after it expires; an expired marker is from
            # an older run and must not settle this one, or a successful validate
            # run with no submitter would read as ci: auto-review when it did not
            # settle. (The earlier-attempt auto-review-request check in
            # analysis.yaml filters expired artifacts the same way.)
            facts["settled"] = any(
                not artifact.get("expired")
                for artifact in client.get(
                    "actions/runs/%d/artifacts?name=%s"
                    % (validate["id"], config.settle_marker)).get("artifacts", []))
    test = facts["test_run"]
    if test and test.get("status") == "completed" \
            and test.get("conclusion") != "success":
        facts["test_jobs"] = client.get_all(
            "actions/runs/%d/attempts/%d/jobs"
            % (test["id"], test.get("run_attempt", 1)), "jobs")
        if config.staged_request:
            artifacts = client.get(
                "actions/runs/%d/artifacts?name=%s"
                % (test["id"], config.staged_request)).get("artifacts", [])
        else:
            artifacts = []
        attempt_start = parse_time(test.get("run_started_at"))
        facts["staged"] = any(
            attempt_start is None or parse_time(a["created_at"]) >= attempt_start
            for a in artifacts)
    # Only a plan branch's pull request can carry the plan states, and only
    # then are its changed files worth a request: ready_to_launch's docs-only
    # and new-plan conditions, and plan_only (which decides both the
    # ready-for-review suppression and, with the implement run below,
    # ci: implementing). A plan-only branch additionally gets the newest run of
    # the implementation workflow on its head, the launched signal.
    if config.plans_dir and plan_candidate_pr(detail, client.repo):
        facts["files"] = client.get_all("pulls/%d/files" % pr["number"])
        if config.implement_workflow and plan_only(facts["files"], config):
            implement_runs = client.get(
                "actions/workflows/%s/runs?head_sha=%s&per_page=50"
                % (config.implement_workflow, sha)).get("workflow_runs", [])
            run = newest(
                [r for r in implement_runs
                 if r.get("head_branch") == branch
                 and r.get("event") == IMPLEMENT_EVENT])
            facts["implement_run"] = run
            # A completed run concludes success even when its submit job was
            # skipped, so confirm the launch from that job, as validate/test do.
            if run is not None and run.get("status") == "completed":
                facts["implement_jobs"] = client.get_all(
                    "actions/runs/%d/jobs?filter=all" % run["id"], "jobs")
    return facts


def hold_for_review_threads(client, pr, state, config=DEFAULTS):
    """``state`` (``(label, since, reason)`` from ``derive``), unless it is
    ``ci: ready for review`` and the pull request has a review thread still
    waiting for an answer, which reads ``ci: needs attention`` naming the
    threads. Threads that cannot be read are not taken for "none waiting":
    that reads ``ci: needs attention`` too, until a later call reads them."""
    label, since, _ = state
    if label != READY or not config.review_threads:
        return state
    waiting = review_threads.read_unanswered(
        client.graphql, client.repo, pr["number"],
        config.review_threads_accept_any_reply)
    if waiting is None:
        return NEEDS_ATTENTION, since, \
            "both runs passed, but the review threads could not be read"
    if waiting:
        newest_at = max((t.get("latest_at") or "" for t in waiting), default="")
        return NEEDS_ATTENTION, newest_at or since, \
            "both runs passed, but " + review_threads.describe(waiting)
    return state


def outcome_comment_state(client, facts, state, config=DEFAULTS):
    """``state``, unless it reads an agent at work (``ci: auto-review`` or
    ``ci: auto-fix``) and the controller has since said in a pull request
    comment that the agent stopped on the current head.

    The controller marks every remediation-outcome comment with a hidden
    ``MARKER_PATTERN`` line naming the head and the outcome. The comment is the
    record that reaches GitHub even when the controller's commit status does
    not, so it is read alongside the ``remediation-outcome`` status: an
    ``owner-action`` outcome reads ``ci: owner action``, a ``stopped`` one
    ``ci: needs attention``, and a ``rerun`` one (CI was re-run on the head)
    changes nothing. Only a comment for the current head, from an author in
    ``MARKER_AUTHORS``, created after the run in question started and after the
    newest remediation record of that run counts, so a later dispatch on the
    same head wins and a new head starts clean."""
    label = state[0]
    if label not in (AUTO_REVIEW, AUTO_FIX) \
            or config.outcome_status not in config.remediation_statuses():
        return state
    pr = facts["pr"]
    run = facts.get("test_run") if label == AUTO_FIX else facts.get("validate_run")
    head = (pr.get("head") or {}).get("sha")
    started = run and (run.get("run_started_at") or run.get("created_at"))
    if not head or not started:
        return state
    record = remediation_record(facts, started)
    after = parse_time(started)
    recorded = parse_time((record or {}).get("created_at"))
    if recorded is not None and recorded > after:
        after = recorded
    found = None
    for comment in client.get_all("issues/%d/comments?since=%s"
                                  % (pr["number"], started)):
        created = parse_time(comment.get("created_at"))
        if created is None or created < after \
                or comment.get("author_association") not in MARKER_AUTHORS:
            continue
        match = MARKER_PATTERN.search(comment.get("body") or "")
        if match and match.group(1) == head \
                and (found is None or created >= found[0]):
            found = (created, comment["created_at"], match)
    if found is None:
        return state
    _, at, match = found
    if match.group(2) == "owner-action":
        return OWNER_ACTION, at, "owner action required for %s; see the " \
            "pull request comment" % (match.group(3) or "a gate")
    if match.group(2) == "stopped":
        return NEEDS_ATTENTION, at, \
            "the agent stopped without a commit; see the pull request comment"
    return state


ACCEPT_ANY_REPLY_NOTE = ("(review-thread marker check disabled by %s)"
                         % review_threads.ACCEPT_ANY_REPLY_VARIABLE)


def note_accept_any_reply(reason, config=DEFAULTS):
    """``reason`` followed by :data:`ACCEPT_ANY_REPLY_NOTE` while the temporary
    any-reply switch is on, so no pull request's state is reported without
    saying that the review-thread marker check is off; ``reason`` unchanged
    otherwise."""
    if not config.review_threads_accept_any_reply:
        return reason
    return ("%s %s" % (reason, ACCEPT_ANY_REPLY_NOTE)).strip()


def ensure_labels(client):
    """Create any ``ci: `` label the repository does not have yet, and bring
    the colour and description of an existing one back to ``LABELS``.

    The descriptions are what a reader of the pull request sees for each state,
    so a change to one in ``LABELS`` must reach every repository's existing
    label, not only a newly created one. A field the listing does not carry is
    left as it is."""
    existing = {label["name"]: label for label in client.get_all("labels")}
    for name, (colour, description, _) in LABELS.items():
        current = existing.get(name)
        if current is None:
            client.send("POST", "labels", {
                "name": name, "color": colour, "description": description})
        elif any(key in current and current[key] != value for key, value in
                 (("color", colour), ("description", description))):
            client.send("PATCH", "labels/%s" % urllib.parse.quote(name), {
                "color": colour, "description": description})


def apply(client, pr, add, remove):
    """Add and remove labels on one pull request."""
    if add:
        client.send("POST", "issues/%d/labels" % pr["number"], {"labels": add})
    for name in remove:
        client.send("DELETE", "issues/%d/labels/%s"
                    % (pr["number"], urllib.parse.quote(name)))


def summary_row(pr, label, since, reason, stalled, ready):
    """One markdown table row for the step summary."""
    markers = "".join(mark for mark, on in (
        (" (stalled)", stalled), (" (ready to launch)", ready)) if on)
    return "| #%d | %s | %s%s | %s | %s |" % (
        pr["number"], pr.get("title", "").replace("|", "\\|"), label,
        markers, since or "", reason)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    parser.add_argument("--branch", help="only the pull request of this branch")
    parser.add_argument("--dry-run", action="store_true",
                        help="report the states without changing labels")
    args = parser.parse_args(argv)
    config = Config.from_env()
    client = StatusClient(os.environ["REPO"], os.environ.get("GH_TOKEN", ""))
    now = datetime.datetime.now(datetime.timezone.utc)
    if not args.dry_run:
        ensure_labels(client)
    rows = []
    failures = 0
    if config.review_threads_accept_any_reply:
        print("::warning::" + ACCEPT_ANY_REPLY_NOTE)
    for pr in open_pulls(client, args.branch):
        try:
            facts = gather(client, pr, config)
            label, since, reason = hold_for_review_threads(
                client, pr, outcome_comment_state(
                    client, facts, derive(facts, now, config), config), config)
            ready = ready_to_launch(facts, client.repo, config)
            plan = plan_only(facts.get("files"), config)
            draft = facts.get("pr", pr).get("draft")
            if not isinstance(draft, bool) and label == READY:
                reason = "GitHub did not report whether the PR is a draft"
            # An implementation launched on an approved plan replaces the plan
            # commit's own pipeline state: the branch is being implemented, so
            # it shows ci: implementing until the first commit lands (derive
            # never returns it). It is dated from the launch run, like a stage.
            if implementation_launched(facts, client.repo, config):
                run = facts["implement_run"]
                label, ready, plan = IMPLEMENTING, False, False
                since = run.get("run_started_at") or run.get("created_at")
                reason = "an agent is implementing the approved plan"
            reason = note_accept_any_reply(reason, config)
            stalled = is_stalled(label, since, now)
            wanted = wanted_labels(label, stalled, ready, plan, draft)
            add, remove = label_changes(
                [item["name"] for item in pr.get("labels", [])], label, stalled,
                ready, plan, draft)
            if not args.dry_run:
                apply(client, pr, add, remove)
            # Report the labels actually applied: the stage shown is the one
            # non-marker label in the wanted set, so a settled ready-to-launch
            # draft plan shows the marker in place of ci: ready for review, and
            # a plan-only pull request its substituted stage — never both.
            stage = next((name for name in wanted
                          if name not in (STALLED, READY_TO_LAUNCH)),
                         READY_TO_LAUNCH)
            launch = READY_TO_LAUNCH in wanted and stage != READY_TO_LAUNCH
            rows.append(summary_row(pr, stage, since, reason, stalled, launch))
            print("#%d %s%s%s: %s (add %s, remove %s)" % (
                pr["number"], stage, " stalled" if stalled else "",
                " ready-to-launch" if launch else "", reason, add, remove))
        except (urllib.error.URLError, KeyError, ValueError) as error:
            failures += 1
            print("::warning::#%d: could not update its status label: %s"
                  % (pr["number"], error))
    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary and (rows or config.review_threads_accept_any_reply):
        with open(summary, "a") as handle:
            if config.review_threads_accept_any_reply:
                handle.write("**Any reply answers a review thread** %s\n\n"
                             % ACCEPT_ANY_REPLY_NOTE)
            if rows:
                handle.write("| PR | Title | State | Since | Why |\n"
                             "|----|-------|-------|-------|-----|\n")
                handle.write("\n".join(rows) + "\n")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
