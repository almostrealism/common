# Agent-Autonomy Round Reports

This directory holds the reports of the **agent-autonomy round** (`autonomy-qa` in
`.github/workflows/master-agent-dispatch.yaml`, prompt `tools/ci/prompts/agent-autonomy.txt`).
Every 8 days the round looks for compute-allocation work people still do by hand, picks exactly
one improvement that lets an agent do it instead, implements it, and records what it did here.
The vision every round reads and extends is `docs/internals/flowtree-agent-autonomy.md`.

The directory sits inside `docs/qa/retrospectives/`, a plan directory, for the same reason the
retrospective's reports do: a report is a point-in-time record that cites temporary identifiers
(job, workstream, memory and task ids, branch names) as evidence, and
`scripts/check-temporary-identifiers.py` does not scan the plan directories. In the other
direction, a report's dated name (`AUTONOMY-<YYYYMMDD-HHMMSS>`) and the slugs in this ledger's
`proposal_ids` column are temporary identifiers themselves, and may not be cited anywhere
outside the plan directories, including the vision document.

## Files

| File | Content |
|---|---|
| `AUTONOMY-<YYYYMMDD-HHMMSS>.md` | One round's report, named by its branch's UTC timestamp: window and sources, the previous round's live demonstration, the manual interventions found, the ladder review, overlapping plans and pull requests, the improvement, how to demonstrate it, and the follow-ups filed |
| `ledger.tsv` | One row per round |

## The ledger

Each round appends one row and reads the earlier rows: to find the improvement whose live
demonstration is still pending, and to continue from the follow-ups earlier rounds filed. A round
never rewrites an earlier row or the header. The columns are, in order:

| Column | Content |
|---|---|
| `run_utc` | When the round ran |
| `branch` | The round's branch |
| `window_since` | The start of the activity window it reviewed |
| `jobs_surveyed` | How many jobs it studied |
| `interventions_found` | How many manual allocation interventions it found, with evidence |
| `proposal_ids` | One short slug for the improvement it implemented |
| `previous_demonstration` | The outcome of demonstrating the previous round's improvement against the live controller: `shown`, `failed`, `awaiting deploy`, `not merged` or `none` |
| `follow_up_tasks` | The tracker tasks it filed, comma-separated |
| `report_path` | Its report |

## Why a demonstration lags a round

An improvement reaches the controller the agents use only after its pull request merges and the
controller stack is redeployed, which happens after the round that wrote it has ended. So the
round that wrote an improvement records exactly how to demonstrate it (and files a tracker task
for that demonstration), and the next round, before choosing its own improvement, performs the
demonstration against the live controller and records the result in its own row.
