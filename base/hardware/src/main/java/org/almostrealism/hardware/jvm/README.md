# The Java backend

The Java backend executes the framework's scope and expression trees directly in Java. It needs
no native compiler, no native library and no device, so that

- tests can run on a host that has no native toolchain, and
- there is a second, independent implementation of the semantics of a scope, against which the
  generating backends (native C, OpenCL, Metal, CUDA) can be compared. A computation that gives
  different values on two independent implementations points at a wrong-value defect in one of
  them.

It is a peer of the other backends, not a special path through the framework: a
`JavaDataContext` owns a memory provider and a `JavaComputeContext`; the compute context turns a
delivered `Scope` into an `InstructionSet`; the executions of that instruction set are prepared
and dispatched by `HardwareOperator` exactly as those of the JNI backend are.

## Classes

| Class | Role | Peer in the JNI backend |
|---|---|---|
| `JavaDataContext` | Data context: precision, memory provider, compute context | `NativeDataContext` |
| `JavaComputeContext` | `deliver(Scope)` builds the executable form of the scope | `NativeComputeContext` |
| `JavaInstructionSet` | The delivered program: entry function, metadata, parallelism | `NativeInstructionSet` |
| `JavaExecution` | One dispatchable use of the program; runs a worker's share of the kernel | `NativeExecution` |
| `HostKernelExecution` (in `org.almostrealism.hardware`) | Splits a dispatch across host workers; shared by both backends | (extracted from `NativeExecution`) |
| `JavaScopeCompiler` | Walks a scope tree and its required scopes into `JavaFunction`s | `ScopeEncoder` + `CJNIPrintWriter` |
| `JavaExpressionCompiler` | Turns each `Expression` node into a `JavaValue`; owns the names a function declares | `CLanguageOperations` and the expression renderers |
| `JavaFunction`, `JavaValue`, `JavaFrame` | A compiled scope, a compiled expression, and the variables and array bindings of one invocation | the generated C function, its expressions and its stack frame |
| `UnsupportedConstructException` | Raised, naming the construct, for anything not executed | (a C compiler error) |

## Selection

The backend is never a default. It is selected only by name:

- `AR_HARDWARE_DRIVER=java` (or a list containing `java`, such as `java,native`). The token is
  parsed by `DriverSelection`, which maps it to `ComputeRequirement.JAVA`; the wildcard `*` never
  contributes it.
- `Hardware.dataContext(Callable, ComputeRequirement.JAVA)` runs a callable in an isolated Java
  data context, whatever drivers were configured. Combined with
  `Hardware.computeContext(Callable, ComputeRequirement.JAVA)` inside it, every kernel the
  callable compiles is delivered to the Java backend. This is how the tests of the backend run on
  any host.

Whether a data context satisfies a requirement is now answered by the data context itself
(`DataContext.supports(ComputeRequirement)`), overridden by each backend, instead of a switch in
`Hardware` that tested the concrete class of each context. The answers for the existing backends
are unchanged.

## Interpretation, not generation

Three designs were considered:

1. **Render Java source** from the scope, as the other backends render C, OpenCL or Metal
   source, and compile it with the platform compiler at run time.
2. **Generate bytecode** directly from the scope.
3. **Interpret** the scope and expression trees.

The backend interprets. The tree is not walked afresh for every element: when a scope is
delivered it is compiled, once, into a tree of closures (`JavaValue` for expressions,
`Consumer<JavaFrame>` for statements), which are then run for every work item. Names are resolved
to slots at that point, so execution does no lookups.

The reasons, in order of weight:

- **Independence.** Option 1 would reuse the rendering path — `Expression.getExpression`,
  `LanguageOperations`, `CodePrintWriter`, `ScopeEncoder` — that the generating backends share. A
  defect in that path (a precedence or bracketing error, a wrong cast, an offset added twice, a
  name rendered for the wrong variable) would be reproduced faithfully, and the two
  implementations would agree on the wrong value. The interpreter never renders and never reads
  rendered source. It identifies each node by its type and reads its operands and attributes
  (`Greater.isOrEqual`, `Tangent.isHyperbolic`, `Cast.getTypeName`, `SizeValue.getArray`), so it
  shares only the tree itself with the other backends. It also does not use the nodes' own
  constant-folding evaluation (`Expression.evaluate`, `computeValue`), which the simplifier
  depends on.
- **Correctness is checkable.** Each node's meaning is one small, readable closure in
  `JavaExpressionCompiler`. A reviewer checks the semantics against the C contract one node at a
  time; there is no second language between the tree and the result.
- **Clear failure.** A node or statement that is not handled is rejected when the scope is
  delivered, with an `UnsupportedConstructException` naming it. Nothing reaches execution with a
  default value.
- **Speed is secondary.** Closure trees are far slower than compiled native code, but fast
  enough for test-sized inputs: the existing test classes listed below run in seconds. Bytecode
  generation would be faster and remains possible later without changing the semantics, which
  would stay defined by the interpreter.

## Memory

Memory is the heap memory of `JVMMemoryProvider`: each allocation is a `double[]`. The
`JavaDataContext` returns that provider for every request, and `JavaExecution` declares it as
the only memory it supports, so `HardwareOperator.prepareArguments` reallocates the reservation
of any argument held by another provider (native, OpenCL, Metal) into heap memory before the
kernel runs — the same mechanism that moves memory between the other backends. The move is
permanent: a collection created outside an isolated Java data context and used inside it ends
up in memory owned by that context, which is released when the context ends. The differential
harness therefore builds the inputs of each computation inside each context. No other provider
is changed. The provider exposes its storage to the
backend through `JVMMemoryProvider.getStorage(Memory)`.

Each array a function receives is bound in its `JavaFrame` as the storage, an offset and a size.
For a kernel argument these are `MemoryData.getMem()`, `getOffset()` and `getAtomicMemLength()`,
which are the offset and size the JNI backend passes to its kernels. An element reference
`x[pos]` reads storage position `(int) (pos + xOffset)`, or `(int) pos` for an array declared
with its offset disabled, as `ArrayVariable.referenceExpression` defines. Reading outside the
storage raises an exception; it never yields a value.

Local arrays (`ArrayDeclaration`) are allocated per invocation, zero-filled.

## Execution

**Parallel index.** `HostKernelExecution` divides a dispatch of `n` work items across up to `p`
workers (`KernelPreferences.getCpuParallelism()`); worker `w` runs the items `w, w + p, ...`
below `n`, as the loop the JNI backend generates does. Each worker has its own frame. The kernel
index (`KernelIndex` of axis 0) is the item being run.

**Statements.** A scope runs, in the order `Scope.write` emits them: its kernel-index aliases,
its statements (calls and declarations among them), then its child scopes. A plain child scope is
written without braces, so its declarations stay visible in the enclosing block; the branches of
`Cases` and the body of a `Repeated` loop are blocks of their own. Declarations follow C scoping.

**Conditionals.** `Cases` runs the first branch whose condition holds, or the extra branch when
none does. A `Conditional` (and `Mask`) evaluates only the selected operand, and `Conjunction`
stops at the first false operand.

**Loops.** `Repeated` declares its index, starting at zero, and runs its body while the
condition holds, adding the interval after each pass.

**Calls between scopes.** A `Method` naming a scope of the program (the delivered scope or any
of its required scopes) calls that scope's function with the calling convention of the generated
code: every argument that references an array variable passes that array's root storage, an
offset and a size — the offset of a delegated array is the root's offset plus each delegate
offset; an array with its offset disabled passes offset `0` and its declared size — and every
other argument is passed by value, converted to the parameter's type. The callee runs in a frame
of its own, so a `Termination` (`return`) inside it ends only the callee, as in C. Functions are
built lazily, once each, so calls between them may be mutual.

**Atomic accumulation** adds to an element under a lock on its storage.

## Arithmetic semantics

The interpreter follows the C contract the generating backends are meant to implement:

- **Types.** Operands are floating point, integral or boolean. Arithmetic promotes pairwise and
  from the left, as C does: two integral operands give an integral result, anything else a
  floating-point one. Integers are 64-bit (a C `int` overflow is undefined behaviour, so a
  difference caused by one is a defect to report, not to reproduce). A cast to `int` truncates
  to 32 bits.
- **Division** of integers truncates. **Modulus** is `fmod` when the node is floating point and
  the floor modulus otherwise — the meaning index arithmetic relies on, and what `Mod` emits
  whenever the dividend may be negative.
- **Minimum and maximum** of floating-point values ignore a NaN operand, as `fmin`/`fmax` do.
- **Comparisons** of floating-point values have IEEE semantics: everything but `!=` is false
  when an operand is NaN.

## Precision

| Precision | Handling |
|---|---|
| FP64 | Every operation in Java `double`; identical to IEEE double arithmetic. |
| FP32 | Values are held in `double`, and every floating-point result — of an operation, a constant, a conversion from an integer, a load and a store — is rounded to the nearest `float`. For `+ - * /` and `sqrt` this is exactly IEEE single-precision arithmetic, because double precision has more than twice the significand bits of single precision. The math functions (`exp`, `log`, `pow`, `sin`, ...) are computed in double and rounded once, which is at least as accurate as a native single-precision library; native backends may differ from it in the last unit, and GPU backends compiled with fast-math by more, so comparisons with them use a tolerance. |
| FP16 | Not reproduced. `JavaDataContext.init()` and the compiler reject it with `UnsupportedConstructException`. |

## Deliberately out of scope

- **Lane kernels** (`Scope.getLaneCount() > 1`, `LaneIndex`, `LaneSum`) and kernel axes other
  than the first: rejected by name.
- **Metrics** (`Scope.getMetrics()`): debug printing in the generated code; rejected by name.
- **Calls to anything but a scope of the program** (for example a library function named in a
  `Method`): rejected by name.
- **Half precision**: rejected, above.
- **Speed.** No vectorization or bytecode generation in this stage.
- **External execution**, shared memory between processes, and device-specific behaviour such
  as work-group sizes and local memory, which have no meaning on the host.

Any construct not listed in this document is also rejected when it is delivered, with an
`UnsupportedConstructException` whose construct names the node, statement or scope class.

## Module placement

The backend lives in `base/hardware`, beside the other backends and the heap memory provider it
uses. No new module and no new dependency were needed: the backend uses only the expression and
scope types of `base/code` and the dispatch and memory types of `base/hardware`. A separate
module is not warranted at this stage. The tests live in `engine/utils`, where `TestSuiteBase`
is.

## Verification

- `JavaComputeContextTest` (engine/utils): expected values derived by hand for arithmetic,
  comparisons and conditionals, math functions, indexing and traversal, assignment, a
  1000-item parallel kernel, and a loop (it checks a delivered scope contained a `Repeated`);
  and the rejection of an undeclared name, an unknown kind of scope and half precision. Each
  test checks that a kernel was delivered to the Java backend.
- `BackendComparison` (engine/utils tests) is the differential harness: it runs a computation on
  the Java backend and on the backend the framework selects by default, and reports the first
  element that differs beyond the rounding error of the precision, or the construct the Java
  backend rejected. `JavaBackendDifferentialTest` runs it over 48 computations taken from the
  algebra and collection tests and fails on any difference, error, or computation that
  delivered no kernel to the Java backend.
- Existing test classes can be run with `-DAR_HARDWARE_DRIVER=java`, which makes the Java
  backend the only one, so their own expected values check it.

### Coverage at the end of the first stage

Differential harness (48 computations, reference: the default backend at FP32): 48 match, 0
differ, 0 unsupported. Its first run found one difference — `tanh`, on which the interpreter
computed `tan` because it did not yet read `Tangent.isHyperbolic`. The value it gave, 1.34, is
outside the range of `tanh`, so the default backend was right and the defect was the
interpreter's; it is fixed, and `JavaComputeContextTest` checks `tanh(ln 2) = 0.6`.

Existing test classes run with the Java backend as the only backend (FP64): 30 classes, 315
tests — 307 passed, 8 skipped by the tests' own conditions, 0 failed, 0 used an unsupported
construct. The classes were `CollectionAddTests`, `PackedCollectionSubsetTests`,
`CollectionPermuteTests`, `PackedCollectionRepeatTests`, `MatrixCollectionTests`,
`StandardMathTests`, `VectorMathTest`, `ComplexMathTests`, `WeightedSumTests`, `TensorTest`,
`AggregatedComputationTests`, `CumulativeProductTests`, `IndicesOfMaxTest`,
`CollectionConcatenateTests`, `ShapeFeaturesPaddingTests`, `TraversableDeltaComputationTests`,
`PackedCollectionMapTests`, `RandomTest`, `DistributionSoftmaxTests`, `WeightedSumLoopTests`,
`SoftmaxTests`, `NormTests`, `Conv1dLayerTests`, `AccumulationBlockTests`,
`Convolution2dDeltaComputationTests`, `LayersTests`, `EmbeddingTests`, `LoRALinearTests`,
`ConcatenationBlockTests` and `DenseBatchedOutputTest`.

No construct was rejected in either selection, so the next stage is planned from the constructs
rejected by design (above) and from wider runs, rather than from failures seen here.

### Code policy

The backend does arithmetic on the host by design. The policy detectors
(`CodePolicyViolationDetector` and the checks it delegates to) raised no finding against it: they
concern `PackedCollection` access, `setMem`, and `evaluate()` inside computation code, none of
which the interpreter uses — it reads and writes the `double[]` storage of `JVMMemoryProvider`
through `JavaFrame`.

## Stages that follow

1. **Wider evidence.** Run the differential harness and the `java` driver over the remaining
   test modules (time, graph, ml, audio) in CI, recording rejected constructs by name, and file
   a task for each difference whose correct value, worked out by hand, shows an existing backend
   to be wrong.
2. **Lanes and multiple kernel axes**, executed sequentially per lane, so that scopes compiled
   for Metal's lane kernels can be compared too.
3. **A differential mode** in which every kernel delivered to a generating backend is also run
   by the Java backend and compared automatically, so that a whole test suite becomes a
   differential test without writing comparisons by hand.
4. **Speed**, if the backend is to run larger suites on hosts without a toolchain: bytecode
   generation from the same closure tree, keeping the interpreter as the definition of the
   semantics.
5. **Half precision**, by rounding to the nearest half-precision value after each operation, as
   is done for single precision.
