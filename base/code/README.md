# Code Module (ar-code)

The `ar-code` module provides core code generation, expression building, and traversal abstractions for the Almost Realism computational framework. It is the foundation for dynamic code generation and computation graph construction across all backend targets (OpenCL, Metal, JNI).

## Overview

This module provides:
- **Expression System** - Typed expression trees for mathematical and logical operations
- **Scope Management** - Hierarchical code organization for generated programs
- **Traversal Policies** - Multi-dimensional collection shape and traversal definitions
- **Kernel Abstractions** - Index sequence and kernel structure management
- **Code Generation** - Language-agnostic code printing and generation

## Package Structure

| Package | Purpose |
|---------|---------|
| `io.almostrealism.code` | Core computation, code generation, and expression management abstractions |
| `io.almostrealism.expression` | Mathematical expressions and operators (arithmetic, trigonometric, logical) |
| `io.almostrealism.collect` | Collection traversal policies and collection expressions |
| `io.almostrealism.scope` | Code scope management, variables, and statement organization |
| `io.almostrealism.kernel` | Kernel structure, indexing, and matrix operations |
| `io.almostrealism.lang` | Language operations abstractions for code generation backends |
| `io.almostrealism.compute` | Computation requirements and optimization strategies |
| `io.almostrealism.profile` | Performance profiling and operation metadata tracking |
| `io.almostrealism.sequence` | Integer sequence algebra (12 types) |
| `io.almostrealism.util` | Utility classes (caching, formatting); Sequence and ArrayItem moved to io.almostrealism.sequence |
| `io.almostrealism.concurrent` | Concurrency primitives (semaphores, `Submittable`, `CompletionConsumer`, `Delivery` for requesting an evaluation without waiting; see [Asynchronous Submission](../../docs/internals/asynchronous-submission.md)) |

## Key Concepts

### Expression System

The expression system represents computations as typed expression trees that can be simplified, analyzed, and compiled into executable code.

```java
// Building expressions
Expression<Double> a = new DoubleConstant(3.14);
Expression<Double> b = new DoubleConstant(2.0);
Expression<Double> result = a.multiply(b).add(new DoubleConstant(1.0));

// Expressions can be simplified
Expression<Double> simplified = result.getSimplified();

// Generate code for target language
String code = result.getExpression(languageOps);
```

**Key Expression Classes:**
- `Expression<T>` - Abstract base class for all expressions
- `Sum`, `Product`, `Quotient`, `Difference` - Arithmetic operations
- `Sine`, `Cosine`, `Tangent`, `Exp`, `Logarithm` - Mathematical functions
- `Conditional`, `Equals`, `Greater`, `Less` - Comparisons and conditionals
- `And`, `Xor`, `ShiftRight` (subclasses of `BitwiseExpression`) - Bitwise operations on `int` or `long` operands, built with `bitwiseAnd()`, `xor()` and `shiftRight()` (`and()` is the boolean conjunction)
- `IntegerConstant`, `DoubleConstant`, `BooleanConstant` - Constant values
- `Cast` - Type conversions

### Scope System

`Scope` is the container for executable code elements including statements, variables, methods, and nested scopes.

```java
// Create a scope
Scope<Double> scope = new Scope<>("myFunction", metadata);

// Add variables and statements
scope.declareDouble("x");
scope.assign(new ExpressionAssignment<>("x", expression));

// Generate code
CodePrintWriter writer = new CPrintWriter(...);
scope.write(writer);
```

**Key Scope Classes:**
- `Scope<T>` - Primary container for code elements
- `Variable<T, V>` - Named variable with optional expression
- `ArrayVariable<T>` - Array-typed variable with indexing
- `Argument<T>` - Scope argument with usage expectations
- `Cases` - Conditional branching (if-else chains)
- `Statement<T>` - Executable code statement
- `AtomicAccumulation` (`io.almostrealism.code`) - Statement adding a value into an array element as one indivisible update (`destination += value` under concurrent writers), rendered by `LanguageOperations.atomicAccumulation`; backends that cannot express it refuse to render it

**Statements that simplify into scopes.** `Statement.simplify` returns what the statement
simplifies into, which is a statement or a `Scope` that does the same thing; the type parameter of
`Statement` says which a statement can become. `Scope.simplify` runs such a scope where the
statement ran, for every kind of statement: the statements before it stay statements of the
scope, and the scope it became, followed by the statements after it gathered into scopes of their
own, run before the children (`StatementSimplification`). A `Repeated` or `Cases` scope runs its
children repeatedly or selectively, so those statements are not placed in it: `Scope.simplify`
always returns a scope of the type being simplified, so that a subclass overrides `simplify`, calls
`super.simplify` and builds on the result, and the statements are then placed ahead of it by
`Scope.placeSimplifiedStatements`, in a plain stand-in scope that runs the statements, then those
scopes, then the loop or the choice (`Scope.createStandIn`). The caller of `simplify` places them:
the parent scope for its children and required scopes, and `simplify(context)` at the root. A scope
whose statements were left unplaced is refused when it is written, so a caller that skips the
placement fails rather than rendering a kernel without them. Every scope and
variable a statement introduces this way is named from `OperationAdapter.functionName`, the counter
that names functions, so that its names are unique in the kernel.

The first statements that use this are the kinds of `WriteStatement`, `ExpressionAssignment` and
`AtomicAccumulation`: a write whose value contains a floating-point sum of more than
`ScopeSettings.maxSumTerms` terms becomes a scope that accumulates the sum in a local variable and
then performs the write. If the terms repeat a group whose integer constants advance evenly
(`RepeatingTerms`), a `Repeated` loop over the groups does, so the kernel does not grow with the
number of terms; otherwise several statements of at most that many terms do. Either adds the terms
in the order the sum lists them. A sum in a branch of a `Conditional` stays where it is, because the
condition may be all that keeps its terms from reading outside an array.

### TraversalPolicy

`TraversalPolicy` defines how a sequence of elements should be traversed to form a multidimensional collection. It specifies dimensions and traversal rates for transforming between output space (collection indices) and input space (natural element order).

#### Fixed vs Variable Count

`TraversalPolicy` supports two modes of operation:

**Fixed-Count (default)**:
```java
// Always processes exactly 100 elements
TraversalPolicy fixed = new TraversalPolicy(100);

// Multi-dimensional: 10x20 matrix, always 200 elements
TraversalPolicy matrix = new TraversalPolicy(10, 20);
```
- Dimensions are predetermined
- Size cannot change at runtime
- Most efficient for known-size data structures

**Variable-Count**:
```java
// Processes N elements where N is determined at runtime
TraversalPolicy variable = new TraversalPolicy(false, false, 1);

// Multi-dimensional with variable size
TraversalPolicy variableMatrix = new TraversalPolicy(false, false, 10, 20);
```
- Dimensions can adapt to runtime input sizes
- Enables flexible operations on varying-sized collections
- Created with: `new TraversalPolicy(false, false, dims...)`

### Kernel and Index Sequences

The kernel package provides abstractions for parallel computation patterns.

```java
// Create an arithmetic sequence
IndexSequence seq = new ArithmeticIndexSequence(1, 1, 100); // 0, 1, 2, ..., 99

// Generate expression for the sequence
Expression<Integer> expr = seq.getExpression(index);

// Create index sequences from expressions
IndexSequence evaluated = ArrayIndexSequence.of(expression, indexValues, length);

// Evaluate an expression over a block of index values at once
double[] block = expression.values(new IndexRange(index, 0, 2048));

// Derive the progression an integer expression follows, without evaluating it
ArithmeticIndexSequence derived = expression.arithmeticSequence(index, length);

// Recognise the closed form of a sequence, stopping as soon as none is possible
Expression<?> series = expression.matchSeries(index, length, limit).getExpression(index, true);
```

Kernel series detection, which replaces index arithmetic with constants, masks and
arithmetic progressions during simplification, uses these in order: structural
derivation first, then block-wise recognition with early abort, and only for
expressions a `KernelSeriesProvider` can store as a lookup table a full enumeration.

**Key Kernel Classes:**
- `IndexSequence` - Sequence of numeric index values
- `ArithmeticIndexSequence` - Efficient arithmetic progression with exact symbolic algebra
- `ArrayIndexSequence` - General-purpose array-backed sequence
- `IndexRange` - Block of consecutive index values for evaluating expressions in bulk
- `KernelSeriesMatcher` - Streaming recogniser of constant, mask and progression forms
- `KernelStructureContext` - Context for kernel simplification

### Code Generation

The `lang` package provides abstractions for generating code in different target languages.

```java
// Create a language-specific writer
PrintWriter output = new PrintWriter(...);
CodePrintWriter writer = new CPrintWriter(output, "myFunction", Precision.FP32, true, false);

// Write scope to output
scope.write(writer);
writer.flush();
```

**Key Code Generation Classes:**
- `CodePrintWriter` - Interface for code output
- `CodePrintWriterAdapter` - Base implementation for C-like languages
- `LanguageOperations` - Language-specific expression rendering
- `ScopeEncoder` - Scope-to-code encoding

### Computation Framework

The computation framework provides the structure for building hardware-accelerated operations.

```java
// Implement a computation
public class MyComputation extends ComputationBase<Double> {
    @Override
    public Scope<Double> getScope(KernelStructureContext context) {
        // createScope names the scope and applies the compute requirements and
        // intermediate variables; pass Repeated::new for a loop kernel
        Scope<Double> scope = createScope(Scope::new);
        // Build scope...
        return scope;
    }
}
```

A kernel scope is always created through `ComputationBase.createScope` (or
`super.getScope`), never by calling a `Scope` constructor directly: a scope built by hand
loses the computation's compute requirements, which `Scope.convertArgumentsToRequiredScopes`
consults when deciding whether one kernel may absorb another.

**Key Computation Classes:**
- `Computation<T>` - Interface for computations that produce scopes
- `ComputationBase<T>` - Abstract base with lifecycle support
- `ComputableBase<T>` - Foundation for computable operations
- `ScopeLifecycle` - Lifecycle hooks for scope preparation

## Collection Expressions

Collection expressions represent multi-dimensional data that can be accessed by index.

```java
// Create a collection expression
CollectionExpression collection = CollectionExpression.create(
    shape(10, 20),
    index -> someExpression.getValueAt(index)
);

// Access values
Expression<Double> value = collection.getValueAt(flatIndex);

// Stream all values
collection.stream().forEach(expr -> ...);
```

**Key Collection Classes:**
- `CollectionExpression` - Index-accessible value collection
- `TraversableExpression<T>` - Functional interface for value access
- `Shape<T>` - Multi-dimensional shape interface
- `GroupExpression` - Grouped/batched operations

## Dependencies

- `ar-relation` (v0.72) - Provides core relation and computation abstractions
- `ar-io` (v0.72) - Provides I/O and console utilities

## Common Patterns

### Creating Collection Shapes

```java
// 1D vector (100 elements, fixed)
shape(100)

// 2D matrix (10 rows x 20 columns, fixed)
shape(10, 20)

// Variable-size 1D collection
new TraversalPolicy(false, false, 1)

// Variable-size 2D collection
new TraversalPolicy(false, false, new long[]{10, 20})
```

### Reshape Operations

```java
TraversalPolicy original = shape(100);
TraversalPolicy reshaped = original.reshape(10, 10);  // 100 elements as 10x10 matrix
```

### Traversal

```java
TraversalPolicy matrix = shape(10, 20);  // 10 rows x 20 columns
TraversalPolicy row = matrix.traverse(0);  // Traverse along first axis (rows)
```

### Expression Simplification

```java
Expression<Double> complex = a.multiply(b).add(a.multiply(c));
Expression<Double> simplified = complex.getSimplified();
// May simplify to: a * (b + c)
```

## Expression Caching

`ExpressionCache` provides thread-local deduplication of expressions during compilation to prevent expression tree explosion and improve performance.

### Why Expression Caching Matters

During compilation, the same sub-expressions often appear multiple times. Without caching:
- Expression trees grow exponentially
- Generated code contains redundant computations
- Compilation times increase significantly
- Larger kernels are produced

### Usage

```java
import io.almostrealism.scope.ExpressionCache;

// Create and activate a cache for a compilation scope
ExpressionCache cache = new ExpressionCache();

cache.use(() -> {
    // All expression matching within this scope uses this cache
    // Equivalent expressions return the same cached instance
    Expression<?> result = buildComplexExpression();
    return result;
});

// Static lookup using the current thread's cache
Expression<?> deduped = ExpressionCache.match(expression);
```

Work that builds many throwaway expressions which never reach generated code should
run inside `ExpressionCache.bypass(...)`, which suspends the active cache and restores
it afterwards (a `Supplier` form returns the task's value). `ExplicitExpressionMatrix`
does this for the per-entry substitutions of `uniqueNonZeroOffset` analysis:
deduplicating those entries saves nothing, while inserting them floods the per-depth
caches whose frequency data feeds common sub-expression extraction, and costs a lookup,
an insertion and (once full) an eviction per node.

```java
// Analysis-only expressions are built without touching the compilation cache
ExpressionCache.bypass(() -> populateCandidates());
```

`ExplicitExpressionMatrix` also substitutes its entries only when they are read, rather
than all `rowCount * colCount` of them at construction. The analyses that build one
mostly consult its dimensions and a few entries (`allColumnsMatch()` stops at the first
column that differs), and eager population of the large index matrices produced by
gradient graphs used to dominate their compilation. The full array, with its
row-duplicate map, is populated only when `getRowDuplicates()` is requested.

### Architecture

- **Thread-local**: Each thread has its own cache via `ThreadLocal`
- **Depth-organized**: Expressions grouped by tree depth for efficient lookup
- **Frequency-based eviction**: `FrequencyCache` tracks usage for cache management
- **Configurable**: `ScopeSettings.isExpressionCacheTarget()` controls which expressions are cached
- **Structural hashing**: lookups rely on `Expression.hashCode()`, which each node computes once
  from its `nodeHash()` (the hash of its class, or of its value for a constant) combined in order
  with the hashes of its children. Expressions that differ only in their operation, the order of
  their operands or a constant therefore rarely collide, and a lookup compares few candidates. A
  class whose `compare()` accepts nodes of other classes overrides `nodeHash()` so that equal
  expressions always hash alike.

### Analysis

```java
// Get frequently occurring expressions (useful for optimization analysis)
List<Expression<?>> frequent = cache.getFrequentExpressions();
```

The ranking is kept until the next lookup changes the cache, so asking for it again does
not rank the expressions again. Common sub-expression extraction asks for it for every scope
of a kernel and after every round of replacements, mostly with no lookup in between, and
ends a scope's replacement as soon as it is handed the same list again. The list returned is
shared and cannot be modified.

### Common Sub-expression Replacement

When a `Scope` is simplified, `Scope.processReplacements` hands its simplified statements to
`CommonSubexpressions`, offering `ExpressionCache.getCurrentFrequentExpressions()` (the ranking
of the active cache) as candidates. Each candidate that a statement computes, and that no
statement declares already, is declared once as a variable of the scope ahead of the
statements, which then obtain its value from that variable. A candidate that reads a local
variable is left alone if a statement replaces that variable
(`VariableReferenceSupport.appendReplacedNames(names)`) before another computes the candidate.
The statements answer for themselves through `Statement.computes(e)`,
`Statement.isDeclarationOf(e)` and
`Statement.replaceComputed(target, replacement)`: an `ExpressionAssignment` computes its
expression and keeps its destination, and a statement of any other kind is left as it is.

### Values Built Once per Compilation

A computation reads each of its inputs through `getValueAt(index)`, which builds the whole
expression of the input's value, including everything that input reads in turn. A graph often
reads a shared input many times (a dot product, a length, a normalized vector or a ray read by
every term that uses it). If each read rebuilt that input, the cost of building a kernel's
expression would grow with the number of paths through the graph rather than with its size,
which for deep geometric graphs, such as the closest-hit shading of a ray tracer, is many
orders of magnitude more.

`ExpressionCache.getValueAt(source, index, value)` builds the value of a `TraversableExpression`
at an index once while the cache is active and returns the same expression for every later read;
`ExpressionCache.valueAt(...)` does the same through the cache of the current thread, building
the value directly when no cache is active. `TraversableExpressionComputation` and
`AggregatedProducerComputation` obtain their values this way. The arguments of a computation do
not change while its kernel is compiled, so neither does its value at an index.

Building a value also looks up every expression it creates, and those lookups are what the
frequencies of common sub-expression replacement count. The cache therefore records the lookups
made while each value is built, a nested value counting as one record that stands for all of its
own, and makes them again in the same order whenever the value is returned again. The cache ends
up holding what it would have held had every read rebuilt the value, so the generated code does
not change; only the time spent building it does.

## See Also

- `ar-relation` module - Provides `Computable`, `Evaluable`, `Producer` abstractions
- `ar-io` module - Provides `Console`, `ConsoleFeatures`, I/O utilities
- `ar-hardware` module - Hardware acceleration using this code generation system
