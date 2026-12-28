---
status: proposed
created: 2026-12-28
closed:
tracker: []
---

# Proposal: should a sum of thousands of repeating terms be generated as a loop?

This is a design question for the owner to approve, change or reject. Nothing here is
implemented. It is written after a change that answered the question with a special path
was withdrawn, and it is built on the review of that change, not on its code.

## What this proposal is not about

It is not a fix for the failure of `ExpressionMemoryMeasurementTest#wideLeafHeavySum16384`
in the macOS test shard. Every test run of the build workflow from 2026-12-23 to
2026-12-28 was read: the test executed 141 times, failed 49 times, and every failure was on
the same one of the three macOS runners, which never once passed it. The other two passed
it every time (92 runs; wherever the kernel size was read it was about 1.04 million
characters of source, except one run of the withdrawn change), and 27 commits both failed on that
runner and passed on a rerun elsewhere. A failure that
follows one machine is a property of that machine's toolchain; it is an environment
question for the owner, and no change to the expression tree is the fix for it. The
diagnosis is recorded in the pull request that carries this document.

What remains is whether a sum like this ought to be generated differently on its own
merits.

## The evidence that there is a question at all

`ExpressionMemoryMeasurementTest` builds a sum of `n` shifted reads of one input, each
scaled by one of eight weights, through `add(List)`. Its `comparison=` lines (see
`docs/internals/compilation-setting-measurements.md` for how they are produced) report:

| workload | sourceChars | treeNodes | where measured |
|---|---|---|---|
| `wideLeafHeavySum4096`, master | 258,256 | 23,553 | CI macOS shard |
| `wideLeafHeavySum16384`, master | 1,007,549 | 94,209 | a developer Mac, this proposal's author |
| `wideLeafHeavySum16384`, master | 1,040,320 | not recorded here | CI macOS shard |
| `wideLeafHeavySum16384`, withdrawn loop change | 6,879 | 480 | CI macOS shard |

So the generated source and the expression tree do grow linearly with the number of
terms, and a loop removes that growth. Two further measurements argue the other way:

- On the CI shard the withdrawn change's median wall time for the 16384-term workload was
  about 45 s per round. The master kernel's rounds took between about 30 s and 46 s on the
  same shard in the passing runs that were read (not every run's timing was collected). The
  loop did not make the workload measurably faster: most of the time is spent building and
  simplifying the expression in Java before any division could happen. Locally the
  master kernel's `compileMs` (native compilation time, as `CompilationMeasurement` defines
  it) was about 24 ms of an 18.6 s round.
- The workload is synthetic. Its javadoc describes it as "a deliberately large, leaf-heavy
  synthetic expression", whose purpose is to measure how much expression memory
  compiling such a thing leaves behind. A transformation that turns it into a 480-node tree
  changes what the measurement measures. No production workload that produces a flat sum
  of thousands of repeating terms has been identified yet.

The question is therefore real but unproven: worth answering only if a real workload needs
it, and only in a form that is general.

## 1. Statement simplification that can yield a Scope

The review's point: if a statement can simplify into a scope, `Statement`'s implementation
of `KernelStructure` must say so, so that `simplify` itself can return a `Scope`. There is
no second method beside `simplify` for one kind of statement.

What exists today:

- `KernelStructure<T>` declares `T simplify(KernelStructureContext, int)`.
- `Statement<T extends KernelStructure>` already leaves the result type open: `Method`
  is a `Statement<Expression<?>>`, while `ExpressionAssignment`, `ArrayDeclaration`,
  `Termination` and the `WriteStatement` family return themselves.
- `Scope.simplify` maps each statement through its private `simplification` wrapper and
  casts the results back into a statement list, so every result is assumed to be a
  statement.

Proposed generalisation:

1. The result of simplifying a statement is a `KernelStructure` that is either a statement
   or a `Scope`. Every `Statement` implementation keeps returning a statement unless it has
   a reason not to; the type of `simplify` says that it may.
2. A `Scope` is what knows how its content is ordered, so placing a scope that a statement
   simplified into is a responsibility of `Scope`, decided once, for every statement type.
   Two shapes are possible, and the owner should choose:
   - **(a) An ordered body.** A scope's content becomes one ordered sequence in which
     statements and child scopes interleave. The result is placed where the statement was.
     This is the most general, and the most invasive: `write`, `Repeated`, `Cases`,
     `callAhead`, loop-invariant hoisting (`collectDeclarations`, which reads only the
     statement list), common-subexpression replacement (which declares ahead of all
     statements), `appendAssignedNames`/`appendReadPositions`, and the required-call
     analysis all assume "statements, then children".
   - **(b) Splitting at the point of change.** When a statement of a sequence scope
     (`isSequence()`) simplifies into a scope, the scope's own statements are divided at that
     point into consecutive child scopes (the statements before it, the scope it became, the
     statements after it), each placed by its identity, not by counting how many statements
     were converted. A scope that is not a sequence (`Repeated`, `Cases`) applies the same rule
     to the body it repeats or chooses. This keeps "statements, then children" true
     everywhere, at the cost of more, smaller scopes.
3. The context is where kernel-wide decisions live, so the threshold that decides when a sum is
   too wide, and the names (section 2), come from `KernelStructureContext`, not from static
   settings.

What else the generalisation touches: every `Statement` implementation (their declared
result types), `Scope.simplification` (timing and metadata are recorded per statement),
`Repeated.simplify` and `Cases.simplify` (they override `Scope.simplify`), the passes listed
under (a), and every caller that casts the result of `simplify` to a statement. Either shape
needs the instruction-set dumps of the existing compilation-measurement workloads to stay
byte-identical for kernels that contain no statement yielding a scope.

## 2. Unique names

The convention is that names are generated unique, not made safe after the fact:

- function names are globally unique (`NamedFunction`), and a computation's local
  variables are namespaced by them (`getVariablePrefix()`, `getVariableName(int)`);
- loops name their index from the same prefix (`getVariablePrefix() + "_i"` in `Loop`,
  `RepeatedProducerComputation` and `CollectionProducerComputationAdapter`);
- hoisted loop invariants are named from the loop index, which is unique by the same rule
  (`Repeated.getInvariantDeclarationName`).

The withdrawn change broke it. It named its accumulator, loop index and scopes from the
enclosing `Scope`'s name and the statement's position (`<scope>_s<i>_sum`, `<scope>_s<i>_i`).
A scope name is not unique within a kernel: an operation listed twice in one operation list
yields two scopes with the same name (`Scope.equals` compares names), so the same variable was
declared twice. Instead of fixing the names, the change wrapped a child in braces when its
names collided (`Scope.writeChildren`) and kept colliding names out of loop-invariant hoisting
(`Repeated.collectAmbiguousNames`). Both hid the duplicate instead of not generating it.

Proposal: a variable a simplification introduces is named by a deterministic, kernel-wide
allocator carried by `KernelStructureContext`, so two introductions anywhere in one kernel
never share a name and identical kernels still render identical source. This is the same
allocator that the open backlog task on allocating hoisted loop-invariant names uniquely per
kernel calls for; it should be one mechanism, designed with that task, and should leave no
braces-on-collision or ambiguous-name logic behind.

## 3. Order of work

1. Split `io.almostrealism.scope.Scope` into focused collaborators first. This is the open
   backlog task "Split io.almostrealism.scope.Scope into focused collaborators (file near
   length limit)" (an older task, "Refactor Scope.java — split to stay under the 1500-line
   advisory", covers the same split). `Scope.java` is at the 1600-line hard limit on master;
   nothing in this proposal is to be fitted into it by shortening comments or javadoc, and no
   part of the design is to be shaped by a line count.
2. The kernel-wide name allocator (section 2), with the loop-invariant naming task.
3. The `KernelStructure` generalisation (section 1), as a general capability with no
   statement type using it yet, verified by byte-identical instruction-set dumps.
4. Only then, and only if the measurements below justify it, a sum that `ExpressionAssignment`
   simplifies into a loop.

## 4. What is measured

To show the general change is right:

- `ExpressionMemoryMeasurementTest` (`rmsnorm`, `wideLeafHeavySum512`, `4096`, `16384`) and
  the workloads of `CompilationSettingMeasurementTest` and
  `FilterCompilationSettingMeasurementTest`, recorded in
  `docs/internals/compilation-setting-measurements.md`: `fingerprint`, `sourceChars`,
  `treeNodes`, `distinctExpressions`, `retainedExpressionBytes`, `peakLiveBytes`,
  `medianCompileMs`, `medianWallMs` and `meanAbsDiffVsBaseline`.
- Steps 2 and 3 must leave every fingerprint unchanged. Step 4 must change fingerprints only
  for workloads that contain a wide repeating sum, keep `meanAbsDiffVsBaseline` at the
  baseline, and reduce `retainedExpressionBytes` and `peakLiveBytes`, not only `sourceChars`.

What would show it is not worth doing:

- no workload other than the synthetic measurement produces a flat sum of more than a few
  thousand repeating terms;
- `medianWallMs` and `peakLiveBytes` do not fall, because the cost is in building the
  expression before simplification, which a later transformation into a loop cannot remove
  (the withdrawn change's 45 s per round, within master's 30 to 46 s, points this way);
- the change would turn the 16384-term measurement into a measurement of something else.
  If the owner wants that workload to keep measuring a large flat expression, it must keep
  producing one, and a different workload would be needed to measure the loop.

If those hold, the right answer is that very wide sums are generated as they are today, and
this proposal should be closed as abandoned.
