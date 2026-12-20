---
status: in-progress
created: 2026-12-20
closed:
tracker: [d72d9000-7e69-4f6b-812b-475a203f4590]
---

# Gap-fill: full review bodies

| PR | Comment | Date | File:line | Class | Objected by | Confidence | Quote / paraphrase |
|----|---------|------|-----------|-------|-------------|------------|--------------------|
| #1101 | [c4712817930](https://github.com/almostrealism/common/pull/1101#discussion_r4712817930) | 2026-11-26 | docs/plans (benchmark plan) | false-claim | Copilot | low | Review body: PR "adds planning documentation ... but does not include the benchmark implementation, profiling output, measurements" that the PR metadata describes |
| #1103 | [c4712815890](https://github.com/almostrealism/common/pull/1103#discussion_r4712815890) | 2026-11-26 | docs/plans (sparse transpose plan) | false-claim | Copilot | low | "PR claims feature implementation, but changes only propose a plan" (review body: diff lacks the production implementation or tests the PR metadata describes) |
| #1104 | [c4712816677](https://github.com/almostrealism/common/pull/1104#discussion_r4712816677) | 2026-11-26 | docs/plans (sparse reduced deltas plan) | false-claim | Copilot | low | "PR description promises implementation and tests missing from the diff" (round one, plan-only diff) |
| #1133 | [r6095932109](https://github.com/almostrealism/common/pull/1133#pullrequestreview-6095932109) | 2026-11-28 | docs/plans (SSH guard plan) | false-claim | Copilot | low | Review body: plan "does not include the implementation or tests claimed by the PR description" |
| #1152 | [c4734691233](https://github.com/almostrealism/common/pull/1152#discussion_r4734691233) | 2026-11-30 | studio/compose/src/main/java/org/almostrealism/studio/arrange/MixdownManagerPdslAdapter.java | false-claim | Copilot | medium | "Correct the one-kernel compilation claim or implement a fused path": PR description claims single-kernel compilation, implementation compiles assignments separately |
| #1350 | [r6347201938](https://github.com/almostrealism/common/pull/1350#pullrequestreview-6347201938) | 2026-12-15 | tools (merge-readiness CI reader) | subset-check | Copilot | low | Shared CI reader "checks only the first page of check runs"; a later failing check can be omitted and the PR reported ready to merge |
| #1360 | [c4926126826](https://github.com/almostrealism/common/pull/1360#discussion_r4926126826) | 2026-12-15 | domain/heredity/src/main/java/org/almostrealism/heredity/ProbabilisticFactory.java:66 | features-instance | Copilot | high | "implementing this broad mixin exposes its entire computation API on ProbabilisticFactory and therefore on Alloy" (corrected) |
| #1360 | [c4928066794](https://github.com/almostrealism/common/pull/1360#discussion_r4928066794) | 2026-12-15 | domain/heredity/src/main/java/org/almostrealism/heredity/ProbabilisticFactory.java:66 | features-instance | agent self-admission | high | Agent reply "Agreed and fixed" resolved it by calling CollectionFeatures.getInstance().c(1.0), i.e. the getInstance pattern itself (corrected) |
| #1360 | [c4928169833](https://github.com/almostrealism/common/pull/1360#discussion_r4928169833) | 2026-12-15 | domain/space/src/main/java/org/almostrealism/space/SpacePartition.java:525 | other (loaded-tree path always misses) | Copilot | high | "loadTree() makes every intersection miss ... keep using super.intersectAt(ray) until the BSP path is functional instead of enshrining this behavior" (corrected) |
| #1360 | [c4928169927](https://github.com/almostrealism/common/pull/1360#discussion_r4928169927) | 2026-12-15 | engine/utils/src/test/java/org/almostrealism/space/test/SpacePartitionTest.java:79 | other (test enshrines defective loaded-tree intersections) | Copilot | high | "This test locks in a correctness failure ... the regression should assert the intended hit rather than null" (corrected) |
| #1360 | [c4928471415](https://github.com/almostrealism/common/pull/1360#discussion_r4928471415) | 2026-12-15 | domain/space/src/main/java/org/almostrealism/space/SpacePartition.java:525 | other (known defect deferred) | agent self-admission | medium | Agent reply agrees the loaded-tree path never finds an intersection and defers the real search to a follow-up task (corrected) |
| #1360 | [c4928471735](https://github.com/almostrealism/common/pull/1360#discussion_r4928471735) | 2026-12-15 | engine/utils/src/test/java/org/almostrealism/space/test/SpacePartitionTest.java:79 | other (known defect deferred) | agent self-admission | medium | Agent reply keeps the null expectation, saying loaded meshes "currently lose every intersection" and a follow-up will assert the hit (corrected) |

## Gap-fill log
* #1092: all 14 reviews read in full; new findings: 0
* #1093: all 3 reviews read in full; new findings: 0
* #1094: all 7 reviews read in full; new findings: 0
* #1095: all 127 reviews read via jq extraction of the saved file (no non-empty ashesfall body; every Copilot summary and previously-missed section read); new findings: 0
* #1096: all 9 reviews read in full; new findings: 0
* #1097: all 9 reviews read in full; new findings: 0
* #1098: all 16 reviews read in full; new findings: 0
* #1099: all 13 reviews read in full; new findings: 0
* #1100: all 18 reviews read in full; new findings: 0
* #1101: all 9 reviews read in full; new findings: 1
* #1102: all 5 reviews read in full; new findings: 0
* #1103: all 31 reviews read in full; new findings: 1
* #1104: all 57 reviews read in full; new findings: 1
* #1105: all 4 reviews read in full; new findings: 0
* #1106: all 4 reviews read in full; new findings: 0
* #1107: all 1 reviews read in full; new findings: 0
* #1108: all 4 reviews read in full; new findings: 0
* #1109: all 11 reviews read in full; new findings: 0
* #1110: all 5 reviews read in full; new findings: 0
* #1111: all 7 reviews read in full; new findings: 0
* #1112: all 4 reviews read in full; new findings: 0
* #1113: all 10 reviews read in full; new findings: 0
* #1114: all 8 reviews read in full; new findings: 0
* #1115: all 30 reviews read in full; new findings: 0
* #1116: all 1 reviews read in full; new findings: 0
* #1117: all 3 reviews read in full; new findings: 0
* #1118: all 3 reviews read in full; new findings: 0
* #1119: all 9 reviews read in full; new findings: 0
* #1133: all 125 reviews read via jq extraction of the saved file (no non-empty ashesfall body; every Copilot summary read); new findings: 1
* #1138: all 30 reviews read in full; new findings: 0
* #1139: all 1 reviews read in full; new findings: 0
* #1140: all 3 reviews read in full; new findings: 0
* #1141: all 1 reviews read in full; new findings: 0
* #1142: all 6 reviews read in full; new findings: 0
* #1143: all 4 reviews read in full; new findings: 0
* #1144: all 1 reviews read in full; new findings: 0
* #1145: all 6 reviews read in full; new findings: 0
* #1146: all 5 reviews read in full; new findings: 0
* #1147: all 5 reviews read in full; new findings: 0
* #1148: all 12 reviews read in full; new findings: 0
* #1149: all 27 reviews read in full; new findings: 0
* #1150: all 14 reviews read in full; new findings: 0
* #1151: all 3 reviews read in full; new findings: 0
* #1152: all 49 reviews read in full; new findings: 1
* #1153: all 11 reviews read in full; new findings: 0
* #1154: all 17 reviews read in full; new findings: 0
* #1334: all 25 reviews read via jq extraction of the saved file (no non-empty ashesfall body); new findings: 0
* #1350: all 81 reviews read via jq extraction of the saved file (no non-empty ashesfall body); new findings: 1
* #1360: re-read review comments with include_resolved=true (12 comments, all threads resolved); corrected rows: 8 (2 prior findings corrected, 6 added)
