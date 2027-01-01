# AR-Utils Module

**Testing framework, model training utilities, and helper classes for the Almost Realism framework.**

## Overview

The `ar-utils` module provides cross-cutting infrastructure for:
- **Testing** - Core test infrastructure used across all modules
- **Model Training** - ML model training and optimization support  
- **Hardware Testing** - Kernel testing and performance profiling
- **Utilities** - Charts, authentication, imagery, and misc helpers

## Core Components

### TestSuiteBase

Base class for all Almost Realism tests. Extend this to get automatic test depth filtering and parallel test execution support.

```java
public class MyTest extends TestSuiteBase {
    @Test
    public void basicTest() {
        // Runs at any depth
        assertEquals(expected, actual);
    }

    @Test
    @TestDepth(2)
    public void expensiveTest() {
        // Only runs if AR_TEST_DEPTH >= 2
    }
}
```

#### Reproducible random inputs

Before every test method, `TestSuiteBase` seeds the one process-wide `DefaultRandomSource`, so
`rand`/`randn` inputs and layer weights that are given no explicit source are identical from run
to run and independent of the order tests run in. An `@After` returns the source to unseeded so a
test's state does not leak to other code in the same JVM fork.

The seed is controlled by the `AR_TEST_SEED` setting:

| `AR_TEST_SEED` | Effect |
|----------------|--------|
| unset | Uses `TestSuiteBase.DEFAULT_TEST_SEED` (a fixed constant), logged once per test class |
| a number | Pins that seed for the whole run |
| `random` | A fresh seed for every test, logged each time, to hunt order- or seed-dependent flakes |

Every run logs `randomSeed=<seed>`; replay a failing run with `-DAR_TEST_SEED=<seed>`. A subclass
whose assertions were characterized against a particular draw may override `protected long
testSeed()`, though passing an explicit `java.util.Random` to `rand`/`randn` is usually clearer.
The reset is an `@Before`, so a subclass field initializer that calls `rand`/`randn` (which runs
before `@Before`) is not covered and should take an explicit source.

### TestDepth Annotation

Control which tests run based on depth level:

| Depth | Usage |
|-------|-------|
| No annotation | Basic smoke tests (always run) |
| `@TestDepth(1)` | Medium complexity tests |
| `@TestDepth(2)` | Comprehensive tests |
| `@TestDepth(3)` | Heavy/expensive tests |
| `@TestDepth(10)` | Very expensive tests |

### TestFeatures

Interface providing comprehensive test utilities. Implemented by TestSuiteBase.

```java
// Assertions
assertEquals(expected, actual);
assertTrue(condition);
assertSimilar(collection1, collection2, tolerance);

// Non-finite values (NaN, infinities) are compared for exact equality rather than
// within tolerance: a NaN actual fails against a finite expected (and vice versa), while
// an identical non-finite pair (NaN vs NaN, +Infinity vs +Infinity) is equal

// Kernel testing
kernelTest(operation);

// Hardware metrics
initKernelMetrics();
logKernelMetrics();
```

#### Resources a test needs

A test that needs a resource from outside the repository (a sample library, model weights, a
dataset) calls one of the `require...` methods instead of checking for it and returning, which
would report a test that did nothing as passed. A missing resource fails the test on a host that
declares its location property, and on a host where one of the named `ComputeRequirement`s is
available; anywhere else the test is skipped, never passed.

```java
// Default: mandatory on any GPU host (tolerated on CPU-only hosts)
requireResource("sample library " + dir, "AR_RINGS_LIBRARY", dir.isDirectory());

// Stricter: mandatory on every host, since every host has a GPU or a CPU context
File data = requireResourceIn("AR_MY_DATASET", "/data/my-dataset", "tensors.safetensors",
        ComputeRequirement.GPU, ComputeRequirement.CPU);

// Looser: mandatory only where its location is declared (no requirements)
requireLocalResource("model weights " + weights, "AR_MY_WEIGHTS", Files.exists(weights));
```

`requireResourceDirectory` does the same for a directory and also fails, on every host, when the
directory exists but is empty.

### TestSettings

Global test configuration via environment variables:

```bash
# Test depth and filtering
export AR_TEST_DEPTH=2          # Test thoroughness level (default: 9)
export AR_TEST_PROFILE=pipeline # Test profile (enables all tests)

# Test behavior
export AR_LONG_TESTS=enabled    # Enable long-running tests (enabled/disabled)
export AR_TRAIN_TESTS=true      # Enable training tests
export AR_KNOWN_ISSUES=enabled  # Include tests for known issues (enabled/disabled)

# Parallel execution (CI)
export AR_TEST_GROUP=0          # Which group to run (0-3)
export AR_TEST_GROUPS=4         # Total number of groups
```

### ModelTestFeatures

ML-specific testing utilities:

```java
public class ModelTest implements ModelTestFeatures {
    @Test
    public void trainModel() {
        // Generate dataset
        PackedCollection<?> data = generateDataset(...);
        
        // Train model
        Model model = createModel();
        trainModel(model, data, epochs, learningRate);
        
        // Profile performance
        logOptimizationMetrics(model);
    }
}
```

### GradientRecorder

A `ParameterUpdate` that records each weight's gradient instead of applying it, so a backward pass
can be checked against `TestFeatures.centralDifferences` with `assertGradientMatches`:

```java
GradientRecorder recorder = new GradientRecorder();
Model model = new Model(shape, recorder);
model.add(layer);
try (CompiledModel compiled = model.compile(true, true)) {
    compiled.forward(input);
    compiled.backward(outputGradient);
    assertGradientMatches("weight", centralDifferences(weight, 1e-2, objective),
            recorder.gradientOfSize(weight.getShape().getTotalSize()), 0.01, 1e-3);
}
```

`gradientOfSize` identifies a weight by its number of values and fails unless exactly one recorded
gradient has that size. `gradientOf(name)` identifies it by the name the model wired it with, for a
trainer such as `TrajectoryModel` that names every parameter.

### Utilities

**Chart** - ASCII visualization:
```java
Chart chart = new Chart();
chart.addValue(metric);
chart.display();  // ASCII chart
```

**KeyUtils** - Cryptographic utilities:
```java
String uuid = KeyUtils.generateKey();   // random UUID string
String hash = KeyUtils.hash(data);      // SHA-256 hex, delegates to Signature.sha256
```

**ProcessFeatures** - Execute external processes (mixin; output is inherited by the console):
```java
int exitCode = run("command", "arg1", "arg2");
```

**CrashAttributionRunListener** - A JUnit `RunListener` registered as a Surefire `listener`
in this module's `pom.xml`. It logs flushed `testStarted=`/`testFinished=`/`testFailure=`/
`testIgnored=` breadcrumbs, so when a forked test JVM dies (for example a native fault in a
detached worker thread after its test reported finished) the console log still names the
test in flight. It is diagnostics only and needs console output to be enabled (the default;
`AR_IO_SYSOUT=false` suppresses it).

## Parallel Test Execution

Tests can be split across multiple VMs for faster CI execution using hash-based grouping:

```bash
# Run tests in parallel across 4 VMs
VM1: mvn test -DAR_TEST_GROUP=0 -DAR_TEST_GROUPS=4
VM2: mvn test -DAR_TEST_GROUP=1 -DAR_TEST_GROUPS=4
VM3: mvn test -DAR_TEST_GROUP=2 -DAR_TEST_GROUPS=4
VM4: mvn test -DAR_TEST_GROUP=3 -DAR_TEST_GROUPS=4
```

Each test class is deterministically assigned to a group based on its class name hash.
Tests not extending `TestSuiteBase` will run in all groups.

## Testing Patterns

### Kernel Testing

```java
@Test
public void testOperation() implements TestFeatures {
    // Define operation
    Producer<?> op = createOperation();
    
    // Test kernel execution
    kernelTest(op);
    
    // Verify results
    assertEquals(expected, op.get().evaluate());
}
```

### Hardware Metrics

```java
@Test
public void profilePerformance() implements TestFeatures {
    initKernelMetrics();
    
    // Run operation
    operation.get().evaluate();
    
    logKernelMetrics();  // Logs timing, memory usage
}
```

## Dependencies

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-utils</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## License

Licensed under the Apache License, Version 2.0.
