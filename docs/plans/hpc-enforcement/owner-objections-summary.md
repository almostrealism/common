---
status: in-progress
created: 2026-12-21
closed:
tracker: [d72d9000-7e69-4f6b-812b-475a203f4590]
---

# HPC enforcement: the owner's objections, counted by class and month

This file counts **the owner's objections only**, so that step 3 can rank the 20
regularly violated rules on them. It combines:

- [inventory-common-0300-0979.md](inventory-common-0300-0979.md) (batch 2, common
  #312 to #979);
- [inventory-common-0980-1401.md](inventory-common-0980-1401.md) (batch 1, common
  #980 to #1401);
- [inventory-reread-18.md](inventory-reread-18.md) (the full re-read of 18 PRs that
  batch 1 first read under a 50-comment cap; only its **New rows** are counted
  here, because its corrected rows are already merged into batch 1);
- the dependent-repository inventory kept as a private tracker artifact on the
  task. Those rows are given as **counts only**, in their own column.

## What counts

- A row counts when its "Objected by" cell is `owner`, or `Copilot
  (owner-endorsed)` (a Copilot comment the owner endorsed in the same thread).
  All other rows are excluded: `agent admission`, `Copilot`, `Copilot (not
  owner-endorsed)` and `copilot-pressure`. Copilot pressure is counted
  separately below, because it is part of the problem, not evidence of the
  owner's priorities.
- Attribution follows the root-author rule. The owner and the agents share a
  login, and the owner is the author of a thread's root comment. Every `low`
  or `medium` row in both batch inventories was re-attributed by that rule on
  2026-12-21; see the "Re-attribution" section of each inventory. Of the
  counted Common rows, 290 of 303 are `high` confidence.
- **Rows, not PRs.** A row is one owner comment, and the owner often raises the
  same objection on several lines of one PR. The "Common PRs" column gives the
  number of distinct PRs, which is the better measure of how *regularly* a
  rule is violated. Example: `host-roundtrip` has 36 rows but only 14 PRs, and
  #385, #382 and #361 alone account for 17 of those rows.
- **`other` is split into themes** by keywords in the row's class cell, so that
  design objections outside the HPC class list can still be ranked. The themes:
  placement / object-oriented design; memory lifecycle / ownership; defect
  concealed or worked around; weak typing (`Object` / untyped API); enforcement
  gap or circumvention; temporary identifiers; render-time / generated-code
  shortcut; unneeded compatibility shim; banned dependency; warning suppression.
  The assignment is mechanical and reproducible from the class cells. A reader
  who disagrees with one should change the class cell in the inventory, not
  this table.
- Months are the comment's date (UTC). The window runs from 2026-06-24 (the
  first counted comment) to 2026-12-20.

## Owner objections by class

Ranked by Common rows, then by distinct PRs. "Private-repo rows" counts the
dependent-repository artifact's owner rows; its PRs and comments are not named
here.

| Rank | Class | Common rows | Common PRs | high-confidence rows | Private-repo rows |
|---|---|---|---|---|---|
| 1 | `duplicate-type` | 71 | 41 | 69 | 0 |
| 2 | `other: placement / object-oriented design` | 49 | 36 | 45 | 0 |
| 3 | `host-roundtrip` | 36 | 14 | 36 | 0 |
| 4 | `device-placement` | 19 | 13 | 19 | 0 |
| 5 | `other: memory lifecycle / ownership` | 18 | 10 | 17 | 0 |
| 6 | `bypass-compile` | 16 | 11 | 16 | 0 |
| 7 | `host-compute` | 14 | 12 | 12 | 0 |
| 8 | `other: defect concealed or worked around` | 13 | 12 | 11 | 0 |
| 9 | `other: weak typing (Object / untyped API)` | 12 | 12 | 12 | 0 |
| 10 | `eager-eval` | 11 | 9 | 11 | 0 |
| 11 | `other: enforcement gap or circumvention` | 11 | 9 | 11 | 0 |
| 12 | `other: temporary identifiers` | 6 | 4 | 6 | 1 |
| 13 | `java-loop` | 5 | 4 | 5 | 0 |
| 14 | `other: render-time / generated-code shortcut` | 5 | 4 | 5 | 0 |
| 15 | `features-instance` | 4 | 4 | 4 | 0 |
| 16 | `other: unneeded compatibility shim` | 3 | 2 | 3 | 0 |
| 17 | `false-claim` | 2 | 2 | 1 | 0 |
| 18 | `kill-switch` | 2 | 1 | 2 | 0 |
| 19 | `exemption-list` | 1 | 1 | 1 | 0 |
| 20 | `mock-proof` | 1 | 1 | 1 | 0 |
| 21 | `other: banned dependency` | 1 | 1 | 1 | 0 |
| 22 | `test-only-enforcement` | 1 | 1 | 1 | 0 |
| 23 | `warn-not-fail` | 1 | 1 | 0 | 0 |
| 24 | `weakened-test` | 1 | 1 | 1 | 0 |
| 25 | `other: warning suppression` | 0 | 0 | 0 | 1 |

Totals: 303 Common owner rows on 104 distinct PRs (batch 2: 215, batch 1: 63,
re-read: 25), plus 2 private-repository owner rows.

## Owner objections by class and month

Common rows per month. A `(+n)` suffix adds the private-repository rows for that
class and month.

| Class | 2026-06 | 2026-07 | 2026-08 | 2026-09 | 2026-10 | 2026-11 | 2026-12 |
|---|---|---|---|---|---|---|---|
| `duplicate-type` | 0 | 11 | 11 | 6 | 20 | 10 | 13 |
| `other: placement / object-oriented design` | 0 | 4 | 0 | 4 | 13 | 15 | 13 |
| `host-roundtrip` | 0 | 14 | 21 | 0 | 0 | 1 | 0 |
| `device-placement` | 0 | 11 | 1 | 2 | 3 | 1 | 1 |
| `other: memory lifecycle / ownership` | 0 | 1 | 0 | 0 | 4 | 2 | 11 |
| `bypass-compile` | 0 | 5 | 0 | 1 | 1 | 5 | 4 |
| `host-compute` | 0 | 3 | 3 | 1 | 0 | 3 | 4 |
| `other: defect concealed or worked around` | 0 | 2 | 0 | 0 | 5 | 1 | 5 |
| `other: weak typing (Object / untyped API)` | 0 | 2 | 0 | 2 | 1 | 3 | 4 |
| `eager-eval` | 0 | 2 | 2 | 0 | 1 | 4 | 2 |
| `other: enforcement gap or circumvention` | 0 | 0 | 0 | 0 | 0 | 5 | 6 |
| `other: temporary identifiers` | 0 | 0 | 0 | 0 | 0 | 5 | 1 (+1) |
| `java-loop` | 0 | 0 | 4 | 0 | 0 | 1 | 0 |
| `other: render-time / generated-code shortcut` | 0 | 1 | 0 | 0 | 2 | 2 | 0 |
| `features-instance` | 0 | 1 | 0 | 0 | 1 | 1 | 1 |
| `other: unneeded compatibility shim` | 0 | 0 | 0 | 0 | 0 | 0 | 3 |
| `false-claim` | 0 | 0 | 0 | 0 | 0 | 2 | 0 |
| `kill-switch` | 0 | 0 | 0 | 0 | 2 | 0 | 0 |
| `exemption-list` | 0 | 0 | 1 | 0 | 0 | 0 | 0 |
| `mock-proof` | 0 | 1 | 0 | 0 | 0 | 0 | 0 |
| `other: banned dependency` | 0 | 0 | 0 | 0 | 0 | 0 | 1 |
| `test-only-enforcement` | 0 | 0 | 0 | 0 | 1 | 0 | 0 |
| `warn-not-fail` | 0 | 0 | 0 | 0 | 1 | 0 | 0 |
| `weakened-test` | 1 | 0 | 0 | 0 | 0 | 0 | 0 |
| `other: warning suppression` | 0 (+1) | 0 | 0 | 0 | 0 | 0 | 0 |

| | 2026-06 | 2026-07 | 2026-08 | 2026-09 | 2026-10 | 2026-11 | 2026-12 |
|---|---|---|---|---|---|---|---|
| Common owner rows | 1 | 58 | 43 | 16 | 55 | 61 | 69 |
| Common PRs with an owner objection | 1 | 14 | 6 | 8 | 25 | 29 | 24 |
| Private-repository owner rows | 1 | 0 | 0 | 0 | 0 | 0 | 1 |

## The private-repository artifact

The dependent-repository inventory covers 145 PRs opened since 2026-06-19, and
all 145 were read on all three surfaces. It records 28 findings. **2** are
attributed to the owner: one in 2026-06 (warning suppression) and one in
2026-12 (temporary identifiers in code). Neither is an HPC-design objection.
The artifact records no owner objection in any HPC class. Its other rows are
Copilot findings (about 17) and agent self-admissions (about 9). Most are
`false-claim` and `mock-proof`, and none counts here. Those rows have not been
re-attributed by the root-author rule; the counts are as the artifact records
them.

## Copilot pressure (not counted above)

Ten rows record a Copilot request that pushed an agent into a design violation,
or pressed to restore one the owner had rejected. Batch 1 has 7: #1152, #1293,
#1329, three on #1297 and one on #1369. The re-read adds 3: #1095 and two on
#1275. The themes are an ad-hoc kernel-boundary choice in application code, an
opt-out from `Process.optimize`, skips for missing checkpoints, host-side
read-modify-write in memory code, global retainer state, and an ad-hoc
ownership registry. [inventory-reread-18.md](inventory-reread-18.md) also lists
Copilot leads (review bodies and unendorsed review-thread comments), most not
traced to a change: pressure to restore
a compilation switch the owner removed, compatibility bridges for fields the
owner said were never deployed, and requests to delete vendor-promotion log
entries.

## Limits of these counts

- **21 capped PRs in batch 2 are not re-read.** #492, #508, #520, #532, #533,
  #535, #537, #548, #593, #594, #596, #601, #604, #609, #628, #632, #664, #674,
  #832, #881 and #882 were read through the same 50-comment listing. On the 18
  batch-1 PRs that listing hid 20 owner comments. The counts for July to
  November may therefore be low.
- Different readers classified the two batches, so borderline comments may be
  filed differently between them (duplication versus placement especially).
  Step 3 should read the rows behind the top-ranked classes before naming the
  rules.
- Several owner comments demand mechanical blocking in their own words: #1008
  ("a solution that literally would not have PERMITTED you to do this"),
  #1369 ("This should have been blocked", and how Gson leaked in), and #1297
  (hook prevention for the `IndexSet` duplication). Where the inventory records
  the demand as a separate row, it counts under `other: enforcement gap or
  circumvention`. Otherwise the comment counts once, in its topic class.
