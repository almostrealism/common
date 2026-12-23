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
- [inventory-reread-18.md](inventory-reread-18.md) and
  [inventory-reread-21.md](inventory-reread-21.md), the full re-reads of the 18
  batch-1 PRs and the 21 batch-2 PRs that were first read under a 50-comment
  cap. Only their **New rows** are counted here, because their corrected rows
  are already merged into the batch inventories;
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
  counted Common rows, 299 of 316 are `high` confidence.
- **Rows, not PRs.** A row is one owner comment, and the owner often raises the
  same objection on several lines of one PR. The "Common PRs" column gives the
  number of distinct PRs, which is the better measure of how *regularly* a
  rule is violated. Example: `host-roundtrip` has 37 rows but only 15 PRs, and
  #385, #382 and #361 alone account for 17 of those rows.
- **`other` is split into themes** by keywords in the row's class cell, so that
  design objections outside the HPC class list can still be ranked. The first
  rule that matches wins, in this order (case-sensitive regular expressions):
  1. temporary identifiers: `temporary.identif`;
  2. banned dependency: `banned`;
  3. unneeded compatibility shim: `compatib`;
  4. render-time / generated-code shortcut: `render-time`;
  5. memory lifecycle / ownership: `memory`, `ownership`, `destroy`,
     `lifecycle`, `finaliz`, `reclaim`, `weak-reference`, `strong Process
     reference`;
  6. defect concealed or worked around: `defect worked around`, `test-side`;
  7. enforcement gap or circumvention: `enforcement`, `circumvent`, `evasion`,
     `mechanical blocking`, `gaming the reviewer`, `file-length`;
  8. defect concealed or worked around: `defect`, `hack`, `conceal`,
     `cover-up`, `workaround`, `band-aid`, `hiding`, `hides`, `masking`,
     `shortcut`, `approximation`, `unexplained removal`, `known-incorrect`,
     `recurrence risk`;
  9. weak typing (`Object` / untyped API): `\bObject\b`, `weak typing`,
     `generic`, `should return`;
  10. everything else: placement / object-oriented design.

  The private-repository rows use two further themes, warning suppression and
  temporary identifiers, assigned in the artifact. A reader who disagrees with
  an assignment should change the class cell in the inventory, not this table.
- Months are the comment's date (UTC). The window runs from 2026-06-24 (the
  first counted comment) to 2026-12-20.

## Owner objections by class

Ranked by Common rows, then by distinct PRs. "Private-repo rows" counts the
dependent-repository artifact's owner rows; its PRs and comments are not named
here.

| Rank | Class | Common rows | Common PRs | high-confidence rows | Private-repo rows |
|---|---|---|---|---|---|
| 1 | `duplicate-type` | 70 | 41 | 67 | 0 |
| 2 | `other: placement / object-oriented design` | 58 | 38 | 53 | 0 |
| 3 | `host-roundtrip` | 37 | 15 | 37 | 0 |
| 4 | `other: memory lifecycle / ownership` | 21 | 12 | 20 | 0 |
| 5 | `device-placement` | 18 | 12 | 18 | 0 |
| 6 | `bypass-compile` | 16 | 11 | 16 | 0 |
| 7 | `host-compute` | 14 | 12 | 12 | 0 |
| 8 | `other: weak typing (Object / untyped API)` | 13 | 13 | 13 | 0 |
| 9 | `other: enforcement gap or circumvention` | 13 | 10 | 12 | 0 |
| 10 | `other: defect concealed or worked around` | 12 | 11 | 10 | 0 |
| 11 | `eager-eval` | 11 | 9 | 11 | 0 |
| 12 | `other: temporary identifiers` | 6 | 4 | 5 | 1 |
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

Totals: 316 Common owner rows on 104 distinct PRs (batch 2: 215, batch 1: 63,
re-read of 18: 25, re-read of 21: 13), plus 2 private-repository owner rows.

What the re-read of 21 changed, against the previous version of this table:
13 new owner rows (placement / object-oriented design 7, enforcement gap 2,
memory lifecycle 2, weak typing 1, `duplicate-type` 1), and four rows moved by
corrected classes: on #601 one `duplicate-type` row became placement and one
`device-placement` row became memory lifecycle, on #520 one `duplicate-type`
row became placement, and on #594 one row moved from `defect concealed` to
`host-roundtrip`. Two rows (#832, #882) dropped from `high` to `medium`.
Memory lifecycle / ownership now ranks above `device-placement`.

## Owner objections by class and month

Common rows per month. A `(+n)` suffix adds the private-repository rows for that
class and month.

| Class | 2026-06 | 2026-07 | 2026-08 | 2026-09 | 2026-10 | 2026-11 | 2026-12 |
|---|---|---|---|---|---|---|---|
| `duplicate-type` | 0 | 11 | 11 | 5 | 20 | 10 | 13 |
| `other: placement / object-oriented design` | 0 | 4 | 0 | 8 | 18 | 15 | 13 |
| `host-roundtrip` | 0 | 14 | 21 | 0 | 1 | 1 | 0 |
| `other: memory lifecycle / ownership` | 0 | 1 | 0 | 0 | 7 | 2 | 11 |
| `device-placement` | 0 | 11 | 1 | 2 | 2 | 1 | 1 |
| `bypass-compile` | 0 | 5 | 0 | 1 | 1 | 5 | 4 |
| `host-compute` | 0 | 3 | 3 | 1 | 0 | 3 | 4 |
| `other: weak typing (Object / untyped API)` | 0 | 2 | 0 | 3 | 1 | 3 | 4 |
| `other: enforcement gap or circumvention` | 0 | 0 | 0 | 0 | 2 | 5 | 6 |
| `other: defect concealed or worked around` | 0 | 2 | 0 | 0 | 4 | 1 | 5 |
| `eager-eval` | 0 | 2 | 2 | 0 | 1 | 4 | 2 |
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
| Common owner rows | 1 | 58 | 43 | 20 | 64 | 61 | 69 |
| Common PRs with an owner objection | 1 | 14 | 6 | 9 | 25 | 29 | 24 |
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

Twenty-nine rows record a Copilot request that pushed an agent into a design
violation, pressed to restore one the owner had rejected, or reinforced one the
agent had already made. Batch 1 has 7: #1152, #1293, #1329, three on #1297 and
one on #1369. The re-read of 18 adds 3: #1095 and two on #1275. The re-read of
21 adds 19: two on #520, two on #537, four on #593, one on #594, four on #601,
four on #609, one on #881 and one on #882.

The themes are an ad-hoc kernel-boundary choice in application code, an
opt-out from `Process.optimize` (including hardening a manual-isolation
helper), skips for missing checkpoints, host-side read-modify-write in memory
code, host-side computation the owner wanted on the accelerator, retargeting an
operation to a different compute context, global retainer state, and, most
often, ad-hoc memory-ownership state: ownership registries, claim and hand-off
flags, lifecycle locks and guards, and a default that claimed to own all
memory. On #593 one owner comment rolled back four Copilot-driven guards at
once, and on #609 the owner wrote "you may have let copilot trick you".

[inventory-reread-18.md](inventory-reread-18.md) and
[inventory-reread-21.md](inventory-reread-21.md) also list Copilot leads
(review bodies and unendorsed review-thread comments), most not traced to a
change: pressure to restore a compilation switch and a context retargeting the
owner removed, compatibility bridges for fields the owner said were never
deployed, size guards in place of fixes, fail-open enforcement that agents
deferred, and requests to delete vendor-promotion log entries.

## Limits of these counts

- **#532 is read to the end but not counted as fully covered.** All 18 capped
  batch-1 PRs and 20 of the 21 capped batch-2 PRs returned `complete: true` on
  every listing. #532's 286 review-thread comments exceed the tool's
  200-comment page, so no page can report `complete: true`. Both pages were
  read to `next_offset` null with one `listing_version`, all 135 roots are
  present, and no owner-authored comment was found; its reviews listing did
  return `complete: true`. See [inventory-reread-21.md](inventory-reread-21.md).
- No other PR in either batch was read through the capped listing: every other
  coverage line records fewer than 50 review-thread comments.
- Different readers classified the two batches and the two re-reads, so
  borderline comments may be filed differently between them (duplication
  versus placement especially). Step 3 should read the rows behind the
  top-ranked classes before naming the rules.
- The theme rules above were reconstructed on 2026-12-21 so that they
  reproduce the previous version of this table exactly. They are keyword rules,
  so a few borderline rows sit in a theme a reader would not choose.
- Several owner comments demand mechanical blocking in their own words: #1008
  ("a solution that literally would not have PERMITTED you to do this"),
  #1369 ("This should have been blocked", and how Gson leaked in), #1297
  (hook prevention for the `IndexSet` duplication), #832 (a build failure for
  temporary identifiers) and #593 ("greater protection against committing"
  harness scratch files). Where the inventory records the demand as a separate
  row, it counts under `other: enforcement gap or circumvention`. Otherwise the
  comment counts once, in its topic class.
