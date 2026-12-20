---
status: in-progress
created: 2026-12-20
closed:
tracker: [d72d9000-7e69-4f6b-812b-475a203f4590]
---

# Inventory sub-batch outputs

Raw per-range outputs for `../inventory-common-0980-1401.md`. Each
`common-<start>-<end>.md` holds the findings table rows and the per-PR coverage
lines for its range, written by the reviewer that read those PRs. The merged
inventory is authoritative; these files are kept so the coverage claim for each
range can be checked against what was actually read.

Where the two disagree, the merged inventory wins. The per-PR coverage counts in
these files are first-pass counts: the rows added by `gapfill-reviews.md`
(#1101, #1103, #1104, #1133, #1152, #1350) are not reflected in them, and the
#1360 rows were removed from `common-1330-1364.md` and replaced by the
gap-fill rows.

Two part-file coverage lines therefore disagree with the rows beside them:

- `common-1120-1154.md` gives #1152 `findings: 8` but holds 7 rows. The merged
  inventory has 8 #1152 rows: those 7 plus the gap-fill row.
- `common-1330-1364.md` gives #1360 `findings: 2` but holds no rows. The
  merged inventory has the 6 gap-fill rows.

Every other per-PR count in the parts and in the merged inventory matches its
table rows.
