# Testing Guidelines - Detailed Examples

This document contains detailed testing examples and patterns.
See the main [CLAUDE.md](../../CLAUDE.md) for the rules.

## Test Class Structure

```java
// CORRECT: Extend TestSuiteBase
public class MyTest extends TestSuiteBase {
    @Test
    public void testSomething() {
        // Test automatically participates in grouping and depth filtering
    }

    @Test
    @TestDepth(2)
    public void expensiveTest() {
        // Automatically skipped if AR_TEST_DEPTH < 2
    }
}
```

```java
// WRONG: Implementing TestFeatures directly
public class MyTest implements TestFeatures {
    // This test will NOT participate in test grouping!
    // It will run in ALL CI groups, wasting resources
}
```

```java
// WRONG: Manually adding TestDepthRule
public class MyTest implements TestFeatures {
    @Rule public TestDepthRule depthRule = testDepthRule();  // NEVER DO THIS!
}
```

## Long-Running Tests

For tests taking 30+ minutes, use `skipLongTests` guard:

```java
public class MyTest extends TestSuiteBase {
    @Test
    @TestDepth(3)
    public void veryExpensiveTest() {
        if (skipLongTests) return;  // Respects AR_LONG_TESTS env var
        // ...
    }
}
```

## Testing That Two Paths Are One Program

When two API methods can express the same request, they must build one computation
(see "One Request, One Program" in `compute/CLAUDE.md`). **Agreement of their values is
not an equivalence test.** Two different kernel programs can produce the same output on
every sample vector and still differ in floating-point order, tie and NaN handling,
gradient, memory and speed, on any backend. A test that evaluates both paths and compares
the results cannot tell one program from two.

Test the structure with `assertSameProgram` from `ProgramTestFeatures` (every
`TestSuiteBase` test has it). It asserts that the two producers are the same computation
class, that they have the same non-null `Signature`, and that compiling each through the
normal optimized path (with the instruction cache evicted in between) produces the same
generated source and argument layout, as the operation profile read by the profile
analyzer records them. Identifiers the code generator numbers per compilation are
renumbered before the comparison (`OperationSource.canonicalForm()`).

```java
public class MyTest extends TestSuiteBase {
    @Test(timeout = 60000)
    public void singlePositionIsIndexOfMax() {
        PackedCollection values = new PackedCollection(shape(32)).randnFill();
        assertSameProgram(indexOfMax(cp(values)), indicesOfMax(cp(values), 1));
    }
}
```

`assertDifferentProgram` records that two paths still build different programs, as the
audit evidence in `CollectionRequestAuditTests` does. It compares generated source only:
a different class, signature or argument name is not enough, and a producer with no
signature or no compiled program fails the assertion. It is never a reason to keep two programs: a pair it accepts is a defect to fix by making one
path dispatch to the other, after which the test changes to `assertSameProgram`.

## Test Output Logging

Use `Console` and `OutputFeatures` for file logging:

```java
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.OutputFeatures;

public class MyTest implements ConsoleFeatures {
    @Test
    public void myTest() throws Exception {
        String logFile = "/workspace/project/common/<module>/test_output/my_test_results.txt";
        Console.root().addListener(OutputFeatures.fileOutput(logFile));

        log("=== My Test ===");
        log("Result: " + someValue);
    }
}
```

## MCP Test Runner Reference

**Available tools:**
| Tool | Purpose |
|------|---------|
| `mcp__ar-test-runner__start_test_run` | Start a test run |
| `mcp__ar-test-runner__get_run_status` | Check test run status |
| `mcp__ar-test-runner__get_run_output` | Get console output |
| `mcp__ar-test-runner__get_run_failures` | Get detailed failure info |
| `mcp__ar-test-runner__list_runs` | List recent test runs |
| `mcp__ar-test-runner__cancel_run` | Cancel a running test |

**Parameters for `start_test_run`:**
- `module`: Maven module to test (e.g., "ml", "utils")
- `test_classes`: List of specific test classes
- `test_methods`: List of specific test methods
- `profile`: Test profile name (sets AR_TEST_PROFILE)
- `depth`: AR_TEST_DEPTH value (0-10)
- `jvm_args`: Additional JVM arguments
- `timeout_minutes`: Max run time

**Example:**
```
mcp__ar-test-runner__start_test_run
  module: "ml"
  profile: "pipeline"
  timeout_minutes: 10
```
