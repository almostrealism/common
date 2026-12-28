# QA Retrospectives

This directory holds the reports of the **QA retrospective** round of the
Master Agent Dispatch workflow. Where the other automated QA rounds each improve
the code against a problem we already know to care about, the retrospective
looks back at what those rounds — and the agent harness that runs them — have
actually been doing, and proposes, with evidence, how the process itself should
improve.

The retrospective is a **built-in template** of the reusable `qa-round.yaml`
workflow (`prompt: retrospective`), the same way `defect-hunt` and `doc-qa` are.
This repository runs it over itself; a repository that builds on this one runs
its own retrospective, scoped to its own repository and written into its own
tree, by adding a caller job (see the header of
`.github/workflows/qa-round.yaml`). The conventions below are this repository's —
the built-in defaults a public, framework-owned repository selects; a private
consumer overrides the visibility and finding-landing through its caller's
template variables. A retrospective never reads, quotes or counts another
repository, so each repository's history stays private to it.

Each run of the retrospective produces one docs-only branch and, on it, one new
report plus one appended row in the survey ledger. A person reviews each report
and decides whether to act on any of its proposals. Those decisions may be
recorded on the report's own branch as a closing `## Decisions (<date>)` section
with one row per proposal: the decision, the reason for it where the person gave
one (a proposal accepted as written may cite its finding instead), and the tracker
task or branch that carries it. That section is added after the run, by the person
triaging the report or by a job they dispatch for it; the run itself still edits
only its report and the ledger (see "Conventions" below). The ledger has no
decisions column, so its row is left unchanged.

## What a report is — and is not

A report in this directory is a **list of independent proposals**, each backed by
checkable evidence (a workstream id or branch, a job id, a PR number, a commit
SHA, or a memory id) and marked with where it would land if accepted:

- a `ci/qa-…` branch, for anything under `.github/workflows/`, `tools/ci/` or
  `.claude/hooks/`;
- an ordinary branch, for harness Java, MCP tools, or documentation;
- person-only, for secrets, the runner fleet, or controller configuration.

A report is **not an implementation plan**. Its proposals are deliberately
independent and must never be implemented as a unit. A proposal a person accepts
becomes its own unit of work — a tracker task, or a branch dispatched for exactly
that change. This is why the reports live here under `docs/qa/`, alongside the
documentation-QA output already there, rather than under the planning tree, where
an implementation pass would try to carry the whole file out at once.

Like the plans under `docs/plans/`, a report is **disposable**: it is a
point-in-time record that is cleaned up once its proposals have been triaged, and
the root `CLAUDE.md` classes `docs/qa/retrospectives/` with `docs/plans/` for
exactly that reason. A report may therefore cite temporary identifiers — job,
run, workstream and memory ids, short SHAs, timestamped branch names — as the
evidence behind a finding, just as a plan document may. `check-temporary-identifiers.py`
does not scan the plan directories for violations, so an identifier a report cites
there is never flagged. It reads these directories only the other way round — to
collect the handles it bans *elsewhere*: a report's own dated name (`RETRO-<date>`),
its numbered items in the family-prefixed form the checker matches (`RETRO F6`,
`RETRO-<date> P1` — a bare `F6` or `P1` is not), and the proposal slugs listed in
`ledger.tsv`.
Those are a narrower set than the evidentiary ids above; the generic shapes (a bare
hex job/run/workstream/memory id, a short SHA, a timestamped branch name) are not
derived or enforced by this check at all.

## Files

| File | Content |
|---|---|
| `RETRO-<YYYYMMDD>.md` | One run's findings report |
| `ledger.tsv` | One row per run: window, counts, newest activity seen, proposal slugs, report path |
| `ASSESSMENT-<YYYYMMDD>-<slug>.md` | A one-off investigation of a single automation incident, written outside the retrospective round; its open questions are tracked as tracker tasks, not carried out from the file |
| `autonomy/` | The reports and ledger of the agent-autonomy round, a separate recurring round that looks back over the same activity for compute-allocation work people still do by hand; see `autonomy/README.md` |

### The survey ledger

`ledger.tsv` is advisory input to the next run, not a gate: nothing validates it.
Each run appends one row and reads the previous rows to tell old activity from new
(`newest_job_seen`) and to track each proposal's status across runs
(`proposal_ids`). It lives here, outside `tools/ci/`, for the same reason
`tools/coverage-data/coverage-history.tsv` lives outside it: a round appends to it
on its own branch, which the CI-file lock would otherwise refuse.

The columns are, in order:

`run_utc`, `branch`, `window_since`, `workstreams_surveyed`, `jobs_surveyed`,
`prs_surveyed`, `newest_job_seen`, `proposal_ids`, `report_path`.

## Conventions

- **This repository only.** A report surveys only workstreams whose repository is
  this one, even though a job token can reach others in the same workspace.
- **Public repository.** A report names no private downstream product and quotes
  no private workstream, following the root `CLAUDE.md` rule.
- **Proposes, never implements.** A retrospective run edits nothing but its own
  report and this ledger.
