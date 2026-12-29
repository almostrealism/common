# Isolation Patterns

## Overview

Process isolation is the mechanism by which the optimization system breaks up large
expression trees into independently compiled units. This prevents exponential expression
growth, stack overflows, and excessive compilation times.

## The Expression Embedding Problem

### Without Isolation

When processes are not isolated, their expressions get embedded in parent expressions:

```
add(multiply(a, b), multiply(c, d))
    ├── multiply expression (embedded in add)
    │   ├── a.getValueAt(i) (embedded)
    │   └── b.getValueAt(i) (embedded)
    └── multiply expression (embedded in add)
        ├── c.getValueAt(i) (embedded)
        └── d.getValueAt(i) (embedded)
```

This creates a single large expression tree that:
- Takes exponentially longer to compile with depth
- May overflow the call stack during compilation
- Cannot be partially cached or reused

### With Isolation

When processes are isolated, they compile as separate kernels:

```
add(isolate(multiply(a, b)), isolate(multiply(c, d)))
    ├── [Kernel 1: multiply(a, b)] → temp1
    ├── [Kernel 2: multiply(c, d)] → temp2
    └── [Kernel 3: add(temp1, temp2)]
```

Each kernel compiles independently, enabling:
- Bounded compilation time per kernel
- Kernel caching and reuse
- Parallel compilation (future optimization)

## How Isolation Works

### The IsolatedProcess Pattern

```java
// Process.isolate() creates a wrapper
public default Process<P, T> isolate() {
    return Process.of(this);
}

// Process.of() creates a Process wrapper
public static <P extends Process<?, ?>, T> Process<P, T> of(Supplier<T> supplier) {
    return new Process<>() {
        @Override
        public T get() {
            return supplier.get();
        }
    };
}
```

### Breaking TraversableExpression

The key to isolation is that the wrapper returned by `Process.of(...)` does **NOT** implement `TraversableExpression`:

```java
// In parent's getExpression():
protected CollectionExpression getExpression(TraversableExpression... args) {
    // For each child argument:
    if (child instanceof TraversableExpression) {
        // EMBEDDED: calls child.getValueAt(index)
        return ((TraversableExpression) child).getValueAt(index);
    } else {
        // ISOLATED: returns null, forces separate kernel
        return null;
    }
}
```

When `getValueAt()` returns `null`:
1. The parent expression cannot embed the child
2. A destination must be allocated for the child's output
3. The child compiles as a separate kernel
4. The parent reads from the child's output memory

## When Isolation Happens

### 1. Explicit Isolation Targets

```java
// Add a predicate to force isolation for specific process types
Process.explicitIsolationTargets.add(process ->
    process instanceof ExpensiveComputation);

// Check in optimization:
if (Process.isExplicitIsolation()) {
    if (Process.isolationPermitted(process)) {
        return process.isolate();
    }
}
```

**Use Case:** Force isolation for known-problematic operations regardless of optimization strategy.

### 2. Hardware Mismatch

```java
// In ComputableParallelProcess:
@Override
public boolean isIsolationTarget(ProcessContext ctx) {
    if (ctx instanceof ComputableProcessContext) {
        List<ComputeRequirement> contextReqs = ...;
        List<ComputeRequirement> processReqs = ...;

        // Isolation if requirements don't match
        if (!contextReqs.containsAll(processReqs)) {
            return true;
        }
    }
    return super.isIsolationTarget(ctx);
}
```

**Use Case:** GPU operations in a CPU context, or vice versa.

### 3. Optimization Strategy Decision

```java
// In ParallelismTargetOptimization:
if (isolatedScore > currentScore && !suspicious) {
    return generate(parent, children, true);  // Isolate
}
```

**Use Case:** Performance analysis determines isolation is beneficial.

### 4. Expression Depth Limit

```java
// In TraversableDepthTargetOptimization:
int depth = calculateExpressionDepth(child);
if (depth > limit) {
    return generate(parent, children, true);  // Isolate
}
```

**Use Case:** Prevent stack overflow from deep expression trees.

### 5. Large Constant Expressions

```java
// In TraversableExpressionComputation:
@Override
public boolean isIsolationTarget(ProcessContext context) {
    if (super.isIsolationTarget(context)) return true;
    return isMaterializableConstant() && isIsolationPermitted()
            && getShape().getTotalSizeLong() > isolationConstantSizeThreshold;
}
```

A constant computation (no runtime inputs) larger than
`TraversableExpressionComputation.isolationConstantSizeThreshold` elements is isolated, so the
optimizer evaluates it once into a buffer that every consumer reads. Without this, a consumer that
reads the constant by a runtime index (an indexed gather `c(shape, collection, index)`) inlines the
whole closed-form expression once per gathered element.

`isConstant()` and `isMaterializableConstant()` answer different questions. `isConstant()` is a fact
about the value: it depends on no runtime input and never changes. `isMaterializableConstant()` is a
judgement of cost about a value that is already constant: whether a stored copy is better than the
formula. It is never `true` for a producer that is not constant. When a producer is constant but not
materializable, such as `integers(0, n)` or `zeros(shape)`, only this size rule is affected: the
producer stays inline however large it is, and is still folded and cached as any other constant.

Computations that are cheap to inline everywhere opt out by overriding
`isMaterializableConstant()` to return `false`: a uniform fill (`CollectionConstantComputation`,
including zeros) and a bare arithmetic sequence (`ArithmeticSequenceComputation`, so its integer values are never rounded by a buffer's precision).
A projection of one of these that reads nothing else (a repeat, permute or subset, see
`IndexProjectionProducerComputation`) is as cheap to inline as its input, so it opts out as well,
and so does a reshape of one (`ReshapeProducer`). A comparison (`CollectionComparisonComputation`)
opts out when all of its inputs do: a large grid that compares the positions of a sequence stays an
expression of the index instead of becoming a buffer the size of the grid.
A computation that is zero, such as a repeat of zeros, is never materializable.

**Use Case:** Large precomputed tables (for example a filter response table) read by index.

## Isolation Patterns by Scenario

### Pattern 1: Chain Breaking

**Problem:** Long chains of operations create deep expression trees.

```java
// Deep chain without isolation
result = op1(op2(op3(op4(op5(input)))));
// Expression depth: 5, grows exponentially with nesting
```

**Solution:** Insert isolation points in the chain.

```java
// With strategic isolation
temp1 = op1(op2(input)).optimize().get().evaluate();
temp2 = op3(op4(op5(p(temp1)))).optimize().get().evaluate();
// Each segment has bounded depth
```

**Automatic:** Use `TraversableDepthTargetOptimization(4)` to auto-isolate.

### Pattern 2: Multi-Input Aggregation

**Problem:** Operations with many inputs embed all input expressions.

```java
// Concatenation of many tensors
result = concat(t1, t2, t3, t4, t5, t6, t7, t8);
// All 8 tensors' expressions get embedded
```

**Solution:** Ensure inputs are isolated or pre-computed.

```java
// Compute heavy inputs first
List<PackedCollection> precomputed = heavyOps.stream()
    .map(op -> op.optimize().get().evaluate())
    .collect(toList());

// Concat from memory references
result = concat(precomputed.stream().map(this::p).toArray(Producer[]::new));
```

**Automatic:** Use `AggregationDepthTargetOptimization(12)` for high-aggregation scenarios.

### Pattern 3: Gradient Computation

**Problem:** Automatic differentiation creates expression trees that grow exponentially.

```java
// Forward: y = f(x)
// Backward: dy/dx = chain rule across all operations
CollectionProducer gradient = output.delta(input);
// Expression tree includes all intermediate derivatives
```

**Solution:** Use `TransitiveDeltaExpressionComputation` for isolated gradients.

```java
public class MyComputation extends TransitiveDeltaExpressionComputation {
    @Override
    protected CollectionProducer deltaMatrix(Producer<?> target) {
        // Create isolated delta computation
        List<Process<?, ?>> deltas = computeInputDeltas(target);
        return generate(deltas).reshape(outputShape.append(targetShape));
    }
}
```

**Key Insight:** Each transitive delta computation creates an isolated boundary.

### Pattern 4: Conditional Isolation

**Problem:** Some operations only need isolation under specific conditions.

```java
// Only isolate large operations
@Override
public boolean isIsolationTarget(ProcessContext ctx) {
    if (getParallelism() < 1000) {
        return false;  // Small, keep embedded
    }
    return super.isIsolationTarget(ctx);
}
```

**Solution:** Override `isIsolationTarget()` with custom logic.

### Pattern 5: Forced Isolation for Debugging

**Problem:** Need to understand where time is spent in computation.

```java
// Force all matching operations to isolate
Process.explicitIsolationTargets.add(p -> {
    if (p instanceof SuspectedSlowOperation) {
        System.out.println("Isolating: " + p);
        return true;
    }
    return false;
});
```

**Benefit:** Each isolated operation appears separately in profiles.

## Rules Every Process Tree Node Follows

Any graph may be evaluated through the optimizer, so every node type that can sit in a
`Process` tree must take part in `Process.optimize` correctly. Two rules make that hold.

### A constant leaf is never bulk-isolated

A strategy that decides to isolate a parent's children does so in bulk, through
`ProcessOptimizationStrategy.generate(parent, children, true)`, which passes each child to
`Process.isolate(Process)`. That method consults `Process.isolationPermitted`, and the gate
refuses any process whose `Process.isConstantLeaf()` is `true`: a value fully known when the
graph is built, with no children, which can never usefully be a kernel of its own. Every
`CollectionConstantComputation` (a zeros, a single value) is a constant leaf, so it stays
inline while its siblings are isolated, whichever strategy asked and even when explicit
isolation targets match it.

This is what lets a selection such as the ranked choice's
`greaterThan(key, bestKey, candidate, zeros(...))` be optimized: the `zeros` default stays
inline. A direct call to `CollectionZerosComputation.isolate()` still throws, because reaching
it means some operation failed to collapse a zero; `SingleConstantComputation.isolate()`
returns itself, a harmless no-op. Neither is reached by the optimizer.

### An adapter is a transparent process

A type that wraps a producer and sits in a process tree must be a well-behaved `Process`, never
something its parent sees through the child-less `Process.of(...)` wrapper (which is not a
`Producer`, so a parent that reads its children back as producers fails). `generate` and
`isolate()` return a `Producer` with the same wrapper semantics, and the wrapped producer is
never hidden from `optimize`.

- `GeneratedColorProducer` presents its wrapped computation's children through
  `getChildren()` and rebuilds the computation around replacements in `generate(children)`,
  keeping its generator.
- `ProducerWithRankAdapter` is a leaf: a parent never inlines it (it is not a
  `TraversableExpression`), so it is the argument whose value it supplies, and its wrapped
  producer runs in a kernel of its own. It has no children; its `optimize(context)` optimizes
  the wrapped producer directly and rebuilds the adapter with the same rank. Presenting such a
  producer as a positional child would expose its whole graph to every walk of the parent's
  tree (argument positions, kernel signatures), which enumerates a heavily shared graph path by
  path.

Neither wrapper is inlined by its parent, so `isolate()` returns the wrapper itself.

## Anti-Patterns

### Anti-Pattern 1: Over-Isolation

```java
// BAD: Isolating tiny operations
for (int i = 0; i < 1000; i++) {
    PackedCollection result = add(a, b).optimize().get().evaluate();
    // 1000 kernel launches instead of 1!
}
```

**Fix:** Batch operations or raise isolation thresholds.

### Anti-Pattern 2: Under-Isolation

```java
// BAD: No isolation on deep nested computation
OperationList ops = buildDeepComputationGraph();
Runnable r = ops.get();  // Missing optimize()!
// Potential stack overflow or timeout
```

**Fix:** Always call `optimize()` before `get()` for complex computations.

### Anti-Pattern 3: Isolation Without Context

```java
// BAD: Manual isolation without understanding impact
Process isolated = process.isolate();
// May create unnecessary memory allocation and kernel overhead
```

**Fix:** Let strategies decide. Only `Process.optimize` decides kernel boundaries; a computation
that needs its own kernel says so through `isIsolationTarget`.

## Debugging Isolation Issues

### Check If Isolation Is Happening

```java
ParallelProcess.isolationFlags.add(p -> {
    System.out.println("[CHECK] " + p.getClass().getSimpleName() +
        " isIsolated=" + (p instanceof IsolatedProcess));
    return true;
});
```

### Trace Optimization Decisions

```java
ProcessOptimizationStrategy.listeners.add(parent -> {
    System.out.println("[OPT] Processing: " + parent);
});

ComputableParallelProcess.enableOptimizationLog = true;
```

### Verify Expression Depth

```java
// In your process:
@Override
public boolean isIsolationTarget(ProcessContext ctx) {
    int depth = calculateDepth(this);
    System.out.println("Depth of " + this + ": " + depth);
    return depth > 8 || super.isIsolationTarget(ctx);
}
```

### Profile Kernel Compilation

```java
// Enable profiling to see where time is spent
long start = System.nanoTime();
OperationList optimized = (OperationList) ops.optimize();
long optimizeTime = System.nanoTime() - start;

start = System.nanoTime();
Runnable r = optimized.get();
long compileTime = System.nanoTime() - start;

System.out.println("Optimize: " + (optimizeTime / 1e6) + "ms");
System.out.println("Compile: " + (compileTime / 1e6) + "ms");
```

## Performance Implications

### Memory Trade-offs

| Scenario | Memory Impact |
|----------|--------------|
| No isolation | Single output buffer |
| Full isolation | Buffer per isolated operation |
| Strategic isolation | Minimal intermediate buffers |

### Compilation Trade-offs

| Scenario | Compilation Impact |
|----------|-------------------|
| No isolation | One large, slow compilation |
| Full isolation | Many small, fast compilations |
| Strategic isolation | Balanced compilation time |

### Execution Trade-offs

| Scenario | Execution Impact |
|----------|-----------------|
| No isolation | One kernel launch (if it compiles) |
| Full isolation | Many kernel launches |
| Strategic isolation | Optimal kernel granularity |

## Best Practices

1. **Always call `optimize()` before `get()`** for non-trivial computations
2. **Use cascading strategies** for complex workloads
3. **Monitor compilation times** to detect isolation issues
4. **Profile first, optimize second** - don't guess where isolation is needed
5. **Use `TransitiveDeltaExpressionComputation`** for gradient-aware operations
6. **Test with varying thresholds** to find optimal configuration

## See Also

- [Process Optimization](process-optimization.md) - Overall architecture
- [Optimization Strategies](optimization-strategies.md) - Available strategies
- [Expression Evaluation](expression-evaluation.md) - Expression tree compilation
- [Profiling](profiling.md) - Performance analysis tools
