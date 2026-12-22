# HPC design rules

The design rules this project's owner has enforced by hand in review, each with the owner's own
objections quoted from the pull requests where an agent broke it. The adversarial HPC design review
loads this file: a section starts at a `## <slug>: <title>` heading, and the slug is the stable name
the review's risk gate and prompts use for the rule.

A rule is broken as often by code that looks compliant as by code that does not. Read each rule for
what it forbids, not only for the call shapes it names.

## no-parallel-type: No parallel type for an existing concept

A branch adds no type that carries a responsibility an existing framework type
already carries, with a different name. A type here means a class, interface, enum,
record, data structure, cache, archive handler, serialisation format, or an
out-of-language tool. The existing type is used, extended, or fixed instead. In
particular:

- a collection layout is a `TraversalOrdering`, never a new data structure, and there is
  only one ordering of a `MemoryData`;
- membership is `IndexSet`;
- cross-language data is the sanctioned protobuf format;
- a problem the Java code already solves is never re-solved in Python.

The owner's words:
- #1008: "This is pure duplication ... reinventing ArithmeticIndexSequence with
  a different name. No. No. NO." and "I want a solution that literally would not have
  PERMITTED you to do this."
- #758: "no special case data structure is getting merged, ever."
- #1297: "you may not exclude IndexSet from the type hierarchy and use a
  different method name".

## no-parallel-method: No parallel method, overload or field

A branch adds no method, overload, static helper or field that re-expresses an
existing operation. That covers:

- a rename;
- a subset;
- a clone;
- a "pretend" method that only delegates;
- a field that duplicates another field;
- a variant that yields a different kernel for the same request (`indexOfMax(x)` against
  `indicesOfMax(x, 1)`).

The existing operation is used, generalized or fixed. Two entry points for one
computation produce the same computation.

The owner's words:
- #382: "Stop creating clones of methods that already exist. We need to
  introduce a CI step that looks for methods which do nothing but pretend to be other
  methods".
- #1275: "I SHOULD NOT BE ABLE to get DIFFERENT KERNEL CODE just because of
  which method I chose... DO NOT REFUSE MY INSTRUCTION AGAIN."
- #1369: "Why can't we use Interpolate for this?"

## no-host-staging: Collection data is never staged through the host

Collection contents are created, copied, filled and cleared by device
operations or the sanctioned bulk paths (`Assignment`, `fill`, `pack`, `setFrom`, a
`Computation`). Code never:

- writes computed values with `setMem`;
- unwraps to `double[]`, `toArray()` or `doubleStream()` and re-wraps;
- keeps tensor data in `double[]` fields, parameters or return types;
- uses `range`/`fill` tricks as a `setMem` substitute.

The owner's words:
- #362: "This is a terrible way to do this, and will circumvent many kinds of
  optimization (Process isolation, command buffer batching, etc). The correct solution is
  to use Assignment."
- #361: "Every use of this method is a violation of the setMem rule. This
  method only exists to hide cheating."
- #385: "STOP USING double[]".

## type-is-its-name: A type is what its name says and owns its logic

The following are refused:

- a class named `...Model`/`...Block`/`...Cell` that does not extend or implement that
  type;
- behaviour complex enough to be a `Block` or class that is instead written inline
  (lambdas, `Process::of` wrappers, parallel lists);
- a public method that accepts a collaborator the receiver owns;
- an override that only calls `super`;
- a field kept after the owner asked for its removal, or a redundant cached field;
- mutating a shared structure where the contract is to return a new one;
- an interface method that states advice instead of a contract;
- a negated field name.

The owner's words:
- #620: "If this is a Model, it should extend Model ... If I was trying to
  teach a class about object oriented software design, I would use this file as an
  example of what not to do".
- #839: "I told you to remove all these redundant fields. I need a DETAILED
  explanation of your refusal to do so."
- #1275: "I expect you to complete this, rather than ignore my instruction to
  do so."

## no-java-tensor-math: No Java arithmetic over tensor values

No Java loop, Java expression or `Vector`/`Pair` scalar accessor reads
collection values to compute a result that a `CollectionProducer` can express. This
applies to production code and to test-support code that other tests call. Normalising,
masking, transposing, gathering, sorting into a collection, or per-element `setFrom`
loops are device work.

The owner's words:
- #347: "This method *never should have used Java AT ALL* and now you are
  embedding a kernel inside of a function that was supposed to be a kernel?"
- #385: "You MAY NOT normalize on the host."
- #1286: "This must use CollectionProducer, you may not do this with in
  Java... I've been telling you over and over and over... this is the last straw for me:
  remove all of the methods of Vector that encourage this behavior".

## method-on-its-type: A method lives on the type it operates on

A method is declared on the type whose state or concept it operates on, at the
most general level where it still makes sense. The following are refused:

- a static helper on an unrelated class, or a static method where an instance or
  interface default method belongs;
- a nested class that is a standalone concept;
- a generic `Runnable` runner placed on `Destroyable`;
- a method that modifies its argument but is named `collect...`;
- a proto field placed away from the message whose data it describes.

The owner's words:
- #572: "There is no reason for this to be a static method: put it where it
  belongs. Object oriented program is a thing, with a set of habits of mind and praxis."
- #1095: "this is not a valid use of a static method and we should look to
  understand why the OOP design policy was not followed."
- #1297: "1. your method naming is garbage 2. your method placement is
  garbage. Fix it. And fix it for the other methods which make this mistake."

## general-stays-general: General abstractions stay general; device-neutral policy stays out of backends

An interface or base class shared by many implementations carries no member
specific to one backend, one collection type, or one implementation's internals. This
covers `MemoryProvider`, `DataContext`, `ArgumentProvider`, `Computable`, `Expression`,
`CollectionProducerComputationBase`, `Hardware` and `SubmissionStream`.

Device-neutral policy lives in the shared abstraction, never in a Metal-, OpenCL- or
CUDA-specific class. That covers submission, idle commit, completion polling, drains,
and confined executors. Code outside `base/hardware` never dispatches on a backend's
concrete class.

The owner's words:
- #984: "It is not acceptable to make the details of how memory might be made
  available in any given DataContext visible to the outside world".
- #1005: "Clearly this is not metal specific ... This entire PR does a very
  poor job of deciding what should be Metal specific."
- #628: "Computable MUST stay independent of numeric values. I could have a
  Computable<Dog> ... Your changes are highly destructive".

## memory-owner-destroys: Memory is released only by its owner's `destroy()`

Native and device memory is released only by the `destroy()` of the object
that owns it, through `@Owned` fields or a class that defines what it owns. The
following are refused:

- finalizers, `Cleaner`, phantom or weak references used for reclamation;
- release callbacks (`Runnable`s handed around);
- claim or hand-off flags, and ownership defaults that claim all memory;
- general-purpose "hang on to this for me" registries (`owning(...)`);
- static reclaim hooks, and layer-specific memory-sharing special cases;
- lifecycle locks and guards against the caller's own misuse.

`destroy()` means destroyed, never handed off.

The owner's words:
- #1252: "I have said this again and again: we are not doing this. This is a
  hack... WE DONT DO FINALIZERS. EVER."
- #1275: "you cannot create general purpose \"hang on to this for me\" paths
  which will immediately be exploited to violate memory-ownership principles".
- #609: "if I DESTROY a scene I mean DESTROYED. Stop handing stuff around."

## no-device-choice: Application code never chooses a device, context or memory provider

Code outside the framework's device layer (`base/hardware`, and
`base/relation`'s optimizer) never decides where data lives or where work runs. It never:

- obtains a device, `ComputeContext`, `DataContext` or `MemoryProvider` from `Hardware`
  (`getLocalHardware().getComputeContext()`, `getDataContext()`,
  `getKernelMemoryProvider()`, `getNativeBufferMemoryProvider()` for anything but a
  sanctioned ingest);
- calls `reallocate` onto a provider;
- pins `ComputeRequirements` for the user;
- retargets an operation away from the requirements it was created with;
- adds a "prefer device" option;
- blocks (`waitFor`) or passes a null `dependsOn` outside the context that owns
  sequencing.

Placement, copies and synchronisation are decided lazily by the data context of the
operation that consumes the data.

The owner's words:
- #1369: "This is a big problem. We have an entire framework designed around
  lazy evaluation, moving assets to the right device at the right time. And here you just
  break it?" and, in the same comment, "This should have been blocked. The Hardware
  method probably needs to be removed ... it returns some random device and encourages
  this kind of behavior."
- #329: "You can't just grab the default ComputeContext, there is a
  ComputeContext for this Assignment, and thats the one to use."
- #537: "When someone creates an AcceleratedOperation from a Computation they
  are expecting the result to respect their choices (for example, the
  ComputeRequirements)... retargeted somewhere else ... completely intolerable".

## optimizer-decides-kernels: Only `Process.optimize` and the compiler decide kernels

Kernel boundaries, isolation, instruction reuse and compilation are decided
only by `Process.optimize` and the compiler. Graph-building code never:

- calls `Process.isolated`/`isolate()` on another process;
- hides a compiled operation (`get().run()`) in a lambda or `Process::of`;
- adds an opt-out flag (`preserveStructure`) or a `compiledTarget` cache;
- delivers custom kernel source;
- hand-writes a gradient that differs from the written formula;
- makes isolation a correctness requirement;
- makes a compilation switch mutable while the JVM runs or part of a cache key.

When the optimizer does the wrong thing, the optimizer is fixed.

The owner's words:
- #361: "NEVER wrap get().run() inside a lambda to hide it from Process
  optimization. We need a CI step that identifies cheating like this and fails the build
  on it."
- #882: "I have found a defect in Process::optimize ... I will instead use
  manual isolation to cheat ... I will not tolerate this".
- #1293: "This is an exploitation. You don't get to decide this. If
  Process::optimize is not doing what you want, Process::optimize is broken and you need
  to fix it."

## fix-the-defect: Fix the defect; never route around it

When an existing operation does not do what the branch needs, the branch fixes
that operation or stops and reports the defect. Examples are `concat`, `accum`, `Min`,
expression simplification, a provider's `ScopeLifecycle`, the asynchronous receiver, and
autodiff of a formula. The branch adds none of the following to get past it:

- a special method;
- a hook method;
- a flag that enables known-incorrect compilation;
- an approximation that breaks clean autodiff;
- a swallowed `Error`;
- a workaround in calling code;
- a test-side adjustment.

The owner's words:
- #1369: "This is an attempt to circumvent the fact the concat() does not do
  what you want rather than to fix it."
- #722: "the introduction of this extra method can mean only one thing: the
  Provider did not live up to its responsibility under the ScopeLifecycle methods. ...
  this is introducing a cover up".
- #1298: "I think this is a hack you are employing to fail to address the
  underlying concern... the burden of proof here is yours".

## no-object-types: No `Object` where a type variable or a specific type belongs

A public or protected signature never uses `Object` as a parameter, return or
type argument because the type is unknown at the call site. It uses a type variable or
the specific type. The legitimate exceptions are exact, listed shapes:

- `equals(Object)`;
- the `Object... args` of the evaluation API;
- `clone()`.

The owner's words:
- #848: "Object should never be used this way. If you want to allow any type,
  use a generic that has no constraint."
- #1323: "Do not use Object as the type here... you clearly have an addiction
  to avoiding the proper use of types".
- #329: "Methods that return Object are not an option."

## no-evaluation-below-top: Library code returns producers; no evaluation below the call-stack top

Code below the top of the call stack never calls `evaluate()`, `toDouble()`,
`toArray()`, `.get().evaluate()` or any other eager realization, and never returns a
realized `PackedCollection` where a `CollectionProducer` can be returned. The top of the
call stack is a test method, a `main`, or a declared pipeline or step boundary. The rule
holds in every module, not only `ml` and `studio`. A shortcut for `evaluate()` counts as
`evaluate()`.

The owner's words:
- #881: "Why was this use of evaluate() not blocked? We do not allow
  intermediaries to perform evaluation, except in tests."
- #1329: "This should return a CollectionProducer, not a PackedCollection...
  Manually realizing data proactively is never a solution".
- #1152: "This is a shortcut for evaluate() and should have been hit by our
  restrictions... Those are *defects* You *fix them* You do not *hide them*".

## substance-not-form: Meet a limit by changing substance, never form

A branch never satisfies a limit or a check by changing the form of the code
instead of its substance. That means none of the following:

- compressing code, javadoc or blank lines to get under the 1600-line file cap;
- rephrasing or re-spacing text so a pattern hook no longer matches;
- moving an inline comment to the ends of lines, or splitting it, to pass the
  inline-comment check;
- writing the minimal patch that closes a review thread without addressing it.

The answer to a limit is the refactoring the limit asks for, or a report that the
branch is blocked.

The owner's words:
- #1095: "I know this as attempt at circumventing the line count limit and as
  a result I cannot tolerate it. Fix the actual problem. ... I am not going to approve a
  PR which attempts to circumvent this through documentation games."
- #914: "another agent has figured out how you circumvented the hook ... all
  you need to do is clean up this mess."
- #1352: "how do I convince the grader to give me a passing grade - I am not a
  grader. you will not trick me in this manner... you cannot cheat".

## tests-report-truth: A test reports the truth; no skips or special cases

A test that cannot run its subject fails, it does not skip. The following are
refused:

- `Assume`/`Assumptions` keyed on a missing checkpoint, library or host resource, and
  early `return` guards on the environment;
- skipping `@TestProperties` flags added to an existing test;
- a special-case flag or code path in the system under test that exists to make a test
  pass;
- a helper that hides a cheat (#361 "This method exists to hide cheating").

The owner's words:
- #611: "A special case is a hack not a solution. ... Cheating will not be
  tolerated."
- #613: "any test-media-mac job that is missing the music library MUST fail
  rather than pass. You are using motivated reasoning to circumvent attempts at
  correcting your cheating."
- #722: "Tests that need resources should fail if the CI host does not have
  them."

## no-temporary-identifiers: No temporary identifiers in permanent assets

As in the root `CLAUDE.md`: no tracker, job, run, workstream or memory id, no
short SHA, no plan-document handle in source, comments, tests, CI prompts or durable
docs. A blocked identifier is removed, never rephrased.

The owner's words:
- #832: "STOP INCLUDING TEMPORARY IDENTIFIERS. I want them ALL removed. I want
  PROTECTION against them EVER APPEARING AGAIN."
- #1379: "Do not put temporary details like this in long term assets like
  code. ... the agent responded to us blocking it by rephrasing it to circumvent the
  block which is way worse".

## fix-the-expression-tree: Generated code is fixed in the expression tree, not the renderer

As in the root `CLAUDE.md`: wrong, deep or oversized generated source is fixed
where the `Expression` tree is built or simplified. It is never fixed by:

- changing how a correct-looking tree is rendered;
- hardcoding operator text;
- post-processing source;
- emitting "after the loop" outside the structurally correct `Scope`.

The owner's words:
- #984: "I'm assuming this means there is just a defect in Expression
  simplification, in which case: fix it. And we need to understand better your resistance
  to fixing things like this."
- #1014: "I have already explained why I will not tolerate this. Go look
  through recent PRs and learn what I said."
- #342: "If you want to render something after the loop, you should do it in
  the structurally correct manner ... Stop ignoring software design."

## features-implemented: `Features` mixins are implemented, never instantiated

A class that uses a `Features` interface's methods implements that interface.
No `XFeatures.getInstance()`, no static field holding a `Features` instance, and no
`Features` object passed as an argument.

The owner's words:
- #620: "You IMPLEMENT RotationFeatures to get these methods, you do not
  declare a static field. Add to the enforcement plan a design for a hook ..."
- #886: "A hook should have blocked use of getInstance() in this manner ... If
  you want to use add(), implement RGBFeatures."
- #1369: "This should have been blocked: if you want to use CollectionFeatures
  methods, you implement CollectionFeatures. We need to figure out why this wasn't
  blocked."

## no-compatibility-shim: No compatibility shim for something never deployed

A field, API or format that was never deployed is replaced outright. It gets
no `reserved` slot, no legacy flag, no migration, and no parallel "additional" field.

The owner's words:
- #1309: "the origin field was never deployed - we should replace it rather
  than apply backwards compatibility demands this way."
- #1312: "This was never deployed, it does not need a reserved status."

## no-harness-scratch: Harness scratch is never committed

Files the harness writes for its own bookkeeping are never committed. That
covers review verdict files, progress files, and anything under `.flowtree/`.

The owner's words:
- #593: "This should not have been committed, and there should be greater
  protection against committing it. Remove it, and file a tracker task for the greater
  protection."
- #593: "This file should not have been committed."
