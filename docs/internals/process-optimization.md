# Process Optimization System

## Overview

The Process optimization system is a hierarchical framework for transforming computational
work trees to improve execution efficiency. It operates on four key principles:

1. **Composability**: Processes form tree structures with parent-child dependencies
2. **Optimization**: Trees are recursively analyzed and restructured for efficiency
3. **Isolation**: Child processes can be wrapped to execute independently
4. **Context-Awareness**: Optimization decisions depend on parallelism, memory, and hardware requirements

## Core Architecture

```
Process<P, T>
├── optimize()                  - Entry point for optimization
├── isolate()                   - Wraps for independent execution
├── isIsolationTarget()         - Determines if isolation needed
└── getChildren()               - Returns child processes

ParallelProcess<P, T> extends Process
├── getParallelism()            - Returns parallelism count
├── optimize(context, child)    - Optimizes individual child
└── isUniform()                 - Checks child parallelism equality

ComputableParallelProcess<P, T> extends ParallelProcess
├── createContext()             - Returns ComputableProcessContext
└── isIsolationTarget()         - Checks compute requirements
```

## Process Hierarchy

### Process Interface

The fundamental abstraction for composable computational work.

**Key Methods:**
- `optimize()` / `optimize(ProcessContext)` - Entry point for optimization
- `isolate()` - Wraps process for independent execution via `Process.of(this)`
- `Process.asProcess(Supplier)` - Presents an input as a child: a process as itself, any other
  supplier wrapped by `Process.of`. A parent uses it, not `Process.of`, so that a child that is
  a process keeps its own children, parallelism and isolation visible to the strategies
- `isIsolationTarget(ProcessContext)` - Returns `true` if process needs isolation
- `getOutputSize()` - Returns memory footprint for cost analysis

**Static Configuration:**
```java
// Add explicit isolation targets
Process.explicitIsolationTargets.add(p -> p instanceof MyHeavyComputation);

// Check isolation permission
if (Process.isolationPermitted(process)) {
    process = process.isolate();
}
```

The targets are predicates over processes, so while any are configured a supplier that is not
a `Process` matches none of them and `isolationPermitted` is `false` for it.

### ParallelProcess

Extends Process with parallel execution semantics.

**Key Methods:**
- `getParallelism()` - Returns number of parallel work items (from `Countable`)
- `optimize(ProcessContext ctx, Process<P,T> process)` - Optimizes child, decides isolation
- `isUniform()` - Checks if all children have identical parallelism

**Isolation Decision Logic:**
```java
// In ParallelProcess.optimize(context, process)
if (Process.isExplicitIsolation()) {
    // Use explicit isolation targets
    if (Process.isolationPermitted(process)) {
        return process.isolate();
    }
} else {
    // Use process's own isolation target logic
    if (process.isIsolationTarget(ctx)) {
        return process.isolate();
    }
}
return process;
```

### ComputableParallelProcess

Adds compute requirement handling for hardware-specific operations.

**Isolation Based on Hardware Mismatch:**
```java
@Override
public boolean isIsolationTarget(ProcessContext ctx) {
    if (ctx instanceof ComputableProcessContext) {
        List<ComputeRequirement> contextReqs = ((ComputableProcessContext) ctx).getRequirements();
        List<ComputeRequirement> processReqs = getComputeRequirements();

        // Isolation needed if requirements don't match
        if (!contextReqs.containsAll(processReqs)) {
            return true;
        }
    }
    return super.isIsolationTarget(ctx);
}
```

## Context Hierarchy

Contexts encapsulate optimization state during tree traversal.

```
ProcessContext
├── getOptimizationStrategy()   - Returns current strategy
├── getDepth()                  - Returns nesting level (0 = root)
└── getArgumentLimit(process)   - Kernel argument limit of the process's compile target

ParallelProcessContext extends ProcessContext
├── parallelism                 - Work items at current level
├── aggregationCount            - Inputs per output
└── fixed                       - Compile-time determined

ComputableProcessContext extends ParallelProcessContext
└── requirements                - List<ComputeRequirement>
```

### Context Propagation

```java
// Creating root context
ProcessContext root = ProcessContext.base();

// Creating parallel context from process
ParallelProcessContext ctx = ParallelProcessContext.of(parent, childProcess, aggregationCount);

// For single-child: inherits parent unchanged
// For multi-child: uses max parallelism and aggregation
```

### Argument Limits of the Compile Target

`ProcessContext.getArgumentLimit(process)` reports the most arguments a kernel compiled for a
process may declare, under the compute context that process compiles for (Metal accepts 29).
Every context of a pass resolves it the way the root context does: `ProcessContext.base(root)`
uses the default that `DefaultComputer` installs (the limit of the context
`DefaultComputer.getContext` selects for the process), and `ProcessContext.base(root, limits)`
optimizes for a target given explicitly, as tests that exercise a limit on every backend do.

A computation whose kernel would read more inputs than the limit reorganizes itself in its
`optimize(context)`, because the limit is known only once the graph is optimized for a context:

- `CollectionConcatenateComputation` replaces itself by the concatenation of groups of its
  inputs, each an isolation target computed by a kernel of its own.
- `CollectionRowGatherComputation` (built by `rows(...)`) gathering from such a concatenation
  replaces itself by a selection per group, each copying only the rows the gather would read from
  that group, and a choice among the selections, so the concatenation is never materialized.

Both count the arguments each input takes with `MemoryDataArgumentMap.getArgumentCount`, which
applies the aggregate folding rule and counts an isolation target as one argument, and test the
total with `MemoryDataArgumentMap.fitsArgumentLimit`.

### Concatenations Read by Reductions

One element of a concatenation is a chain of conditionals that reads every input. A reduction that
is unrolled in its consumer's expression embeds that chain once per element it combines, so the
compile time grows with the number of inputs multiplied by the expansion width of the consumer.
`CollectionConcatenateComputation.isIsolationTarget` therefore isolates a concatenation of
several inputs once that product is large, provided the consumer reads at least as many
elements as the concatenation has. Joining a batch of collections as the input of a reduction
needs no buffer filled by hand: pass `concat(...)` and let `Process.optimize` place the boundary.

## Optimization Flow

```
1. User calls process.optimize() or process.optimize(context)
   ↓
2. ParallelProcess.optimize(context) is invoked
   ├── If no children: return this (unchanged)
   ├── Create ParallelProcessContext from parent context
   ├── For each child:
   │   ├── Recursively call child.optimize(context)
   │   ├── Call optimize(context, optimizedChild) to decide isolation
   │   └── Result is either child or child.isolate()
   └── Delegate to context.getOptimizationStrategy().optimize(...)
   ↓
3. Strategy analyzes parallelism, memory, and tree structure
   ├── Extract parallelism and output size from each child
   ├── Calculate current score vs. isolated score
   ├── Apply strategy-specific rules
   └── Return optimized process (children isolated or not)
   ↓
4. Result is recursively optimized up the tree
```

## Critical Usage Pattern

**Always call optimize() before get():**

```java
// WRONG: Expressions embedded, potential exponential growth
OperationList ops = model.getForward().push(input);
Runnable r = ops.get();  // May timeout or OOM

// CORRECT: Optimization breaks up expression trees
OperationList ops = model.getForward().push(input);
ops = (OperationList) ops.optimize();  // <-- Critical step
Runnable r = ops.get();  // Properly isolated
```

## Isolation Mechanics

### When Isolation Happens

A process becomes isolated when:

1. **Explicit Targets**: Process matches a predicate in `Process.explicitIsolationTargets`
2. **Hardware Mismatch**: Process has compute requirements not in current context
3. **Strategy Decision**: Optimization strategy determines isolation improves performance
4. **Depth Limit**: Expression tree depth exceeds configured threshold
5. **Parallelism Diversity**: Children have vastly different parallelism than parent

### How Isolation Works

```java
// Process.isolate() creates a Process wrapper
Process isolated = process.isolate();  // Returns Process.of(process)

// The Process wrapper does NOT implement TraversableExpression
// When parent calls getValueAt() on an isolated child:
if (child instanceof TraversableExpression) {
    return ((TraversableExpression) child).getValueAt(index);
} else {
    return null;  // Forces compilation boundary
}
```

### Breaking Expression Embedding

Without isolation, expressions get embedded:

```
Parent Expression
├── Child Expression (embedded)
│   ├── Grandchild (embedded)
│   └── Grandchild (embedded)
└── Child Expression (embedded)
    └── ... (keeps growing)
```

With isolation, trees are bounded:

```
Parent Expression
├── [Isolated: compiled separately]
└── [Isolated: compiled separately]
```

## Scoring System

The `ParallelismSettings` class provides scoring utilities:

```java
// Logarithmic value of parallelism (higher is better)
double parallelismValue(count) = 1 + 4096 * log2(count);

// Super-linear memory cost (lower is better)
double memoryCost(size) = size^1.5 / 4096;

// Combined score (higher is better)
double score(parallelism, size) = parallelismValue - memoryCost;
```

**Interpretation:**
- Positive score: Good (parallelism benefits outweigh memory costs)
- Negative score: Problematic (memory dominates)
- Strategies compare current vs. isolated scores to make decisions

### Small-Work Fusion

The scores value parallelism and penalize only a large output, so neither term bounds the
absolute work of a graph. On their own they isolate a reduction over a few dozen elements,
and the element-wise product it reads, into kernels of their own, even when the whole graph
is a few thousand operations. Each extra kernel costs a dispatch and an intermediate buffer,
which on every accelerator is worth far more than that arithmetic.

`ParallelismSettings.isFusionFavored(parallelism, serialWork)` describes a fused kernel by
the number of threads it runs and the work each thread performs serially, and favors fusion
when both are small:

```java
ParallelismSettings.fusionSerialWorkLimit = 256;  // serial work per thread (2^8)
ParallelismSettings.fusionWorkLimit = 1048576;    // total work, parallelism * serialWork (2^20)
ParallelismSettings.fusionMinAggregationCount = 16; // smallest aggregation the strategy rule fuses, exclusive
```

The total is high enough that a small per-item graph and its batched form over a few hundred
items take the same kernel structure. A fused reduction rounds differently from an isolated
one, so a limit between the two would make the batched results differ from the per-item
results.

Two decisions consult it:

- **A reduction's own isolation.** `TraversableRepeatedProducerComputation.isIsolationTarget`
  isolates a reduction whose iteration count exceeds `isolationCountThreshold` (16) unless
  `isEmbeddingFavored` holds: embedded, the consumer runs `context.getCountLong()` threads
  that each repeat the reduction's `count` iterations, multiplied by the expansion width of
  the context. Embedding is never favored when the consumer's context records an enclosing
  aggregation (aggregation count above one), so a chain of reductions is never embedded in
  one another, which is the exponential growth that isolating reductions exists to prevent.
  Embedding is also never favored for a reduction with more than one reader: each reader
  would repeat all of its iterations, so a shared reduction stays in a kernel of its own
  however small it is. `Process.optimize()` counts the readers of every process once per
  pass (`ProcessReaders`, the number of paths from the root to the process), and every
  context of the pass carries those counts (`ProcessContext.getReaders()`). Embedding is
  favored only for a reduction those counts cover with exactly one reader
  (`ProcessReaders.hasSingleReader`). A pass started with `optimize(ProcessContext.base())`,
  or with a context that does not track readers, covers no process, so its reductions keep the
  isolation they had before the small-work rule existed.
- **An aggregating parent's children.** `ParallelismTargetOptimization` keeps the children of
  a parent whose context records an aggregation inline, before comparing scores, when the
  fused kernel (the parent's parallelism, with the aggregation count times the expansion
  width, or the child work that falls to each thread, as its serial work) is favored. An
  aggregating parent reads each element of the child once, so this adds no redundant
  arithmetic. The rule applies only when the parent is that aggregation itself (its
  largest child has exactly the parent's parallelism times the aggregation count, since a
  context also passes an enclosing reduction's count down to processes that do not
  aggregate), and only to an aggregation over more than `fusionMinAggregationCount`
  elements. A smaller aggregation, such as a small matrix product or a pooling window, is
  already embedded in its consumer, and graphs built from such aggregations rely on the
  boundaries the scores choose for them. For any other parent, the scores decide as before.
- **Searches are excluded.** `IndexOfExtremumComputation` (`indexOfMax`, `indexOfMin`)
  never favors embedding by size. Its unrolled expression reads the input at the current
  index and also returns that index, so it doubles with every iteration rather than
  growing linearly.

The per-comparison cosine similarity that `SimilarityOverheadTest` evaluates,
`multiply(a, b).sum(1)` over `(100, 40, 1)` tensors divided by the product of their lengths,
was optimized into three kernels with two intermediate buffers: the sum (40 iterations) and
the product under it (parallelism 4000) were each isolated. Its fused kernel is 4000 threads
of 40 operations, so it is now one kernel. On one Apple silicon host with Metal, keeping it
fused took a cached evaluation of the graph from 0.775 ms to 0.231 ms, and building and
evaluating a new graph for each comparison from 0.996 ms to 0.474 ms, with every other
setting the same. Large reductions are unaffected: a sum of 512
elements for each output exceeds the serial limit, a sum of 40 elements read by a
consumer of parallelism 400,000 exceeds the total, and a sum of 40 elements read by two
consumers has more than one reader. `SmallReductionFusionTests` pins these
decisions.

## Cost of Optimization

`Producer.evaluate()` optimizes the graph it is given, so a graph built for a single
evaluation is optimized every time, and every strategy of the cascade runs at every node of
it. The pass is part of the cost of each such evaluation, so its questions about the tree
must not walk the tree again:

- `ComputationBase` determines `isFixedCount()` and `getChildren()` from its inputs once and
  keeps the answers until its inputs are set again. Both follow from the inputs alone, which
  are fixed at construction, while strategies ask each child for its count and parallelism
  repeatedly; without this, every such question walked the whole subtree below the node.
- A strategy reads parallelism, output sizes and scores only when they can change its
  decision. `ParallelismDiversityOptimization` returns at once for a process with no more
  children than its diversity threshold, and `ParallelismTargetOptimization` computes the
  two scores only when its count tests leave isolation open.
- `Tree.countDepth` walks the children directly rather than through a stream pipeline built
  for each node it visits.

For the 29-node graph that `SimilarityOverheadTest` evaluates once per comparison, these
reduced the pass from about 110 µs to about 53 µs per graph, on Metal and on the native
backend alike, without changing any isolation decision. A new strategy should keep to the
same rule: apply its cheap tests first, and ask each child for a metric at most once per
decision.

### Shared Intermediates

A producer read by two consumers is one node with two paths to it. When that repeats at each
level of a graph the number of paths doubles per level, so an operation that follows paths
rather than nodes takes exponential time. The operations below visit each node once instead, and
nodes are told apart by identity: two nodes that are merely equal are both visited, and are never
merged.

- `TraversalMemo` holds what one traversal has found, on the thread that performs it, and
  forgets it when the outermost call returns. Signatures (`Signature.of`) and input matching
  (`Producer.cannotMatch`) use it. A signature is not kept on the node, because
  the compute requirements and dependent lifecycles it reflects can change after construction.
- `ComputableBase.destroy()` does nothing for a computation that is already destroyed, so a shared
  input destroys its own inputs once. `ComputationBase.resetArguments(Set)` does not descend from
  a computation that has been destroyed, whose inputs were reset along with it, so destroying a
  graph resets each node a fixed number of times. Using the computation again, which sets its
  arguments or creates its evaluable, makes the next `destroy()` take effect.
- An answer that follows from the inputs alone (`isConstant()`, `isZero()`, `isDiagonal()`) is
  kept by the computation and dropped in `setInputs`. The answer depends on the whole graph
  beneath the computation, which is fixed when each computation is constructed, since inputs are
  set only by constructors.
- `ProcessArgumentMap` records one position for each node, and `Tree.countDepth`,
  `Tree.countNodes` and `Tree.sumByPosition` measure each node once per call.
- An evaluation dispatches each isolated kernel once. `EvaluationPass` finds the kernels beneath
  the one being evaluated, dispatches them in dependency order without recursion, and gives each
  result to every reader that needs it in the same form. It releases the result after the last of
  them, and keeps nothing for the next evaluation. The instructions of every kernel the pass reads
  stay retained until the pass ends, so an eviction cannot replace a kernel's argument bindings
  between the time its arguments are prepared and the time it is dispatched, and each kernel is
  given the arguments its snapshot captured even if its factory is reset meanwhile. An evaluation that
  begins on an executor thread of a `ComputeContext` performs the same pass on one thread of its
  own, since a pass waits for each kernel to be issued and an executor thread must not.

Some operations still repeat work for a node that is shared:

- While a graph is optimized, every node asks for the depth beneath it, and the answers are not
  kept. The depth is not measured past an isolated node, and `TraversableDepthTargetOptimization`
  isolates nodes wherever its limit is exceeded, so with the default strategy each answer visits a
  bounded part of a chain and the total is linear in its depth. A strategy that measured depth
  without isolating anything would make it quadratic.
- When a kernel is first loaded, `ComputationScopeCompiler.signature()` and `ProcessArgumentMap`
  visit every node beneath it, including those beneath the isolated kernels it reads. Each visit is
  linear, but every kernel makes its own, so loading a chain of kernels is quadratic in its length.
  Evaluating the kernels again does not repeat this.
- An argument that is evaluated on the host, rather than being the result of a compiled kernel, is
  evaluated once by each kernel that reads it, along with any kernels beneath it. When that is
  repeated at every level of a graph, the evaluations grow with the number of paths.

`SharedSubgraphScalingTest` pins the operations above as visits and dispatches per node. The traversals other
than the evaluation and the argument map are still recursive, so a chain of a thousand or more
nested operations can exhaust the call stack.

## Configuration Points

### Global Strategy

```java
// Set default strategy for all contexts
ProcessContextBase.setDefaultOptimizationStrategy(
    new CascadingOptimizationStrategy(
        new AggregationDepthTargetOptimization(12),
        new ParallelismDiversityOptimization(),
        new ParallelismTargetOptimization()
    )
);
```

### Parallelism Thresholds

```java
ParallelismTargetOptimization.minCount = 256;        // Minimum parallelism
ParallelismTargetOptimization.targetCount = 131072;  // Target threshold
ParallelismTargetOptimization.maxCount = 1048576;    // Maximum before skip
ParallelismTargetOptimization.enableNarrowMax = true;
ParallelismTargetOptimization.enableContextualCount = false;
```

### Debug Monitoring

```java
// Log optimization decisions
ProcessOptimizationStrategy.listeners.add(parent ->
    System.out.println("Optimizing: " + parent));

// Log isolation decisions
ParallelProcess.isolationFlags.add(p -> p instanceof DebugTarget);

// Enable verbose optimization logging
ComputableParallelProcess.enableOptimizationLog = true;
```

## File Locations

| File | Purpose |
|------|---------|
| `relation/.../Process.java` | Core interface, isolation control |
| `relation/.../ParallelProcess.java` | Parallel execution, recursive optimization |
| `relation/.../ProcessContext.java` | Base context interface |
| `relation/.../ProcessContextBase.java` | Default strategy holder |
| `relation/.../ParallelProcessContext.java` | Parallelism tracking |
| `code/.../ComputableProcessContext.java` | Hardware requirement tracking |
| `code/.../ComputableParallelProcess.java` | Compute-requirement isolation |
| `relation/.../ProcessOptimizationStrategy.java` | Strategy interface |
| `relation/.../ParallelismTargetOptimization.java` | Default strategy |
| `relation/.../ParallelismSettings.java` | Scoring utilities |

## See Also

- [Optimization Strategies](optimization-strategies.md) - Detailed strategy documentation
- [Isolation Patterns](isolation-patterns.md) - When and how to use isolation
- [Expression Evaluation](expression-evaluation.md) - How expressions are compiled
- [Kernel Count Propagation](kernel-count-propagation.md) - How counts flow through operations
