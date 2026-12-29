# AR-IO Module

**Core I/O, logging, and monitoring infrastructure for the Almost Realism framework.**

## Overview

The `ar-io` module provides essential infrastructure used throughout all Almost Realism modules:

- **Hierarchical Logging System** - Console-based logging with timestamps, listeners, and filters
- **Performance Metrics** - Built-in timing and distribution tracking
- **Alert System** - Pluggable alert delivery for notifications
- **Lifecycle Management** - Lazy initialization and resource cleanup
- **Output Utilities** - File redirection and output formatting

## Core Components

### Logging

#### Console

The `Console` class is the foundation of the logging system:

```java
Console console = Console.root();
console.println("Hello, world!");
console.warn("Something might be wrong");
```

**Key Features:**
- Automatic timestamping (format: `[HH:mm.ss]`)
- Hierarchical console structure (parent/child relationships)
- Extensible listeners for capturing output
- Output filtering and transformation
- Built-in metrics support

**File Output:**
```java
Console.root().addListener(OutputFeatures.fileOutput("/path/to/log.txt"));
Console.root().println("This goes to both console and file");
```

**Child Consoles:**
```java
Console parent = Console.root();
Console child = parent.child();
child.println("This propagates to parent");
```

#### ConsoleFeatures

Interface providing convenient logging methods with automatic class name prefixes:

```java
public class MyProcessor implements ConsoleFeatures {
    public void process() {
        log("Starting processing");
        // Output: "[HH:mm.ss] MyProcessor: Starting processing"

        warn("Low memory");
        // Output: "[HH:mm.ss] WARN: MyProcessor: Low memory"
    }
}
```

**Custom Console:**
```java
public class MyClass implements ConsoleFeatures {
    private final Console myConsole = Console.root().child();

    @Override
    public Console console() {
        return myConsole;
    }
}
```

#### OutputFeatures

Utilities for directing console output to files:

```java
// Common pattern in tests
@Test
public void myTest() {
    Console.root().addListener(
        OutputFeatures.fileOutput("/workspace/project/test_output/results.txt"));

    log("Test starting...");
    // Output goes to both console and file
}
```

### Performance Metrics

#### TimingMetric

Measure and track execution times:

```java
TimingMetric timing = Console.root().timing("myOperation");

timing.measure("database", () -> queryDatabase());
timing.measure("processing", () -> processData());
timing.measure("io", () -> writeResults());

Console.root().println(timing.summary());
```

**Output:**
```
myOperation - 5.2 seconds:
  database: 12 [3.1s tot | 258ms avg] 60%
  processing: 5 [1.5s tot | 300ms avg] 29%
  io: 3 [0.6s tot | 200ms avg] 11%
```

#### DistributionMetric

Track distributions of numeric values:

```java
DistributionMetric metric = Console.root().distribution("sizes");
metric.addEntry("small", 10.5);
metric.addEntry("medium", 25.3);
metric.addEntry("large", 100.7);

Console.root().println(metric.summary());
```

### Alert System

#### Alert

Alerts provide structured notifications with severity levels:

```java
Console console = Console.root();

// Simple alerts
console.alert("Operation completed");  // INFO severity
console.alert(Alert.Severity.WARNING, "Low memory");

// Alert from exception
try {
    riskyOperation();
} catch (Exception ex) {
    console.alert("Operation failed", ex);  // ERROR severity
}
```

#### Custom Alert Delivery

```java
console.addAlertDeliveryProvider(alert -> {
    if (alert.getSeverity() == Alert.Severity.ERROR) {
        sendEmailAlert(alert.getMessage());
        notifySlack(alert.getMessage());
    }
});
```

### Lifecycle Management

#### SuppliedValue

Lazy initialization with validation and cleanup:

```java
SuppliedValue<ExpensiveResource> resource =
    new SuppliedValue<>(() -> new ExpensiveResource());

// Resource created only when first accessed
ExpensiveResource r = resource.getValue();

// Clean up when done
resource.destroy();
```

**With Validation:**
```java
SuppliedValue<Connection> conn = new SuppliedValue<>(() -> openConnection());
conn.setValid(c -> c.isConnected());  // Recreate if connection drops

// If connection becomes invalid, getValue() will create a new one
Connection c = conn.getValue();
```

**Custom Cleanup:**
```java
SuppliedValue<FileHandle> handle = new SuppliedValue<>(() -> openFile());
handle.setClear(h -> h.close());  // Custom cleanup logic

handle.clear();  // Calls custom cleanup
```

#### SuppliedRunnable and RepeatedRunnable

A `SuppliedRunnable` is a `SuppliedValue` that can be run directly, for an operation that is
expensive to create and may never be needed. A `RepeatedRunnable` runs another operation a fixed
number of times. Both are `Memoizing`, and releasing them reaches the operation they run:

```java
Runnable lazy = new SuppliedRunnable(() -> compileOperation());
new RepeatedRunnable(lazy, 10).run();   // Compiled once, run ten times
```

#### ThreadLocalSuppliedValue

Thread-local version for concurrent access:

```java
ThreadLocalSuppliedValue<ThreadContext> context =
    new ThreadLocalSuppliedValue<>(() -> new ThreadContext());

// Each thread gets its own instance
ThreadContext ctx = context.getValue();
```

### Utilities

#### Describable

Interface for self-describing objects:

```java
public class MyOperation implements Describable {
    @Override
    public String describe() {
        return "MyOperation[input=" + input + ", output=" + output + "]";
    }
}

// Safe description even for null objects
String desc = Describable.describe(myObject);
```

#### SystemUtils

System property and environment variable utilities:

```java
Optional<Boolean> enabled = SystemUtils.isEnabled("AR_FEATURE_FLAG");
```

It also downloads files with digest verification. `download(url, dest, algorithm, expectedDigest)`
streams to a temporary file beside `dest` and moves it onto `dest` only after the whole stream
has been read and its digest matches. A mismatched, failed or truncated download is deleted,
`dest` is left as it was, and `null` is returned. `SystemUtils.SHA_256` is the preferred
algorithm; `SystemUtils.MD5` (and the older `download(url, dest, md5)` overload) remains only
for legacy checksums. `digest(algorithm, file)` computes a file's digest as lowercase hex.

```java
File model = SystemUtils.download(url, "/path/to/model.bin", SystemUtils.SHA_256, expectedSha256);
if (model == null) throw new IOException("Download failed or did not match its digest");
```

#### CallOrigin

Identifies the call that led into a reporting class, so a warning can name its call site.
`getOrigin()` returns the first stack frame outside the reporting class (put it in the message
itself, since repeated warnings are suppressed by message), and `getCallers()` returns up to the
requested number of frames above it, one per line, ready to append to the report:

```java
CallOrigin origin = new CallOrigin(PackedCollection.class, 12);
warn(message + " (from " + origin.getOrigin() + ")" + origin.getCallers());
```

### Resources

The `io.almostrealism.resource` package holds the resource abstraction, so that code which
reads or writes resources does not need `ar-graphpersist`:

- `Resource` — a named, permissioned unit of data that can be loaded from streams, bytes or
  its URI, sent over streams, or saved locally
- `ResourceAdapter` — skeletal implementation for resources backed by a byte array
- `UnicodeResource` — text resource read from a file, stream or URL
- `IOStreams` — paired data input/output streams; a load or send may be a request/response
  exchange that uses both
- `Permissions` — owner/group/others permission settings
- `ResourceTranscoder` — converts one resource type to another, such as a file format into
  the data it describes (the mesh and scene formats in `ar-space`'s
  `org.almostrealism.space.format` are built on it)

`ar-graphpersist` adds `ResourceVariable` to the same package.

### Archives

The `org.almostrealism.io.archive` package reads and safely extracts ZIP archives without
knowing anything about what they contain:

- `Archive` — a ZIP file on disk. `entries()` reads its central directory; `extractInto(destination, limits)`
  streams accepted entries into a directory, keeping the archive's folder structure and identifying
  each extracted file by the content hash computed while streaming
- `ArchiveEntry` — one central-directory entry, with `resolveWithin(destination)` rejecting
  zip-slip and absolute names
- `ArchiveLimits` — bounds on entry count, expanded size, per-entry size and compression ratio
  (`ArchiveLimits.DEFAULT`, adjusted with the `with...` methods)
- `ArchiveReport` — what was extracted, skipped and rejected, with a reason for each rejection

Symbolic-link, encrypted and duplicate-name entries are rejected. Each entry is read from its own
data region rather than through a whole-archive reader, so an entry that cannot be read (encrypted,
an unknown compression method, a corrupt stream or a size or CRC that disagrees with the central
directory) is rejected on its own. An archive that declares more entries than the limit allows is
refused from that count, before any central-directory record is parsed. An entry-level problem
rejects that entry and extraction continues; an archive-level problem (such as exceeding a limit)
rolls the whole extraction back. A particular kind of archive is supported by subclassing
`Archive.Extraction` — overriding `accepts`, `isValidContent` and `locateExisting` — and returning
it from `Archive.extraction(...)`; `SamplePackArchive` in `ar-audio` is built this way.

```java
ArchiveReport report = new Archive(Path.of("pack.zip")).extractInto(destination, ArchiveLimits.DEFAULT);
```

## Environment Variables

- `AR_IO_SYSOUT=false` - Disable System.out output (only listeners receive output)

## Common Patterns

### Test Output Logging

**Recommended pattern for tests:**

```java
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.OutputFeatures;

public class MyTest implements ConsoleFeatures {
    @Test
    public void myTest() throws Exception {
        // Set up file logging BEFORE any output
        String logFile = "/workspace/project/common/io/test_output/my_test_results.txt";
        Console.root().addListener(OutputFeatures.fileOutput(logFile));

        log("=== My Test ===");
        log("Result: " + someValue);

        // Output goes to BOTH console AND file
    }
}
```

**Benefits:**
- Test output saved to files for later review
- No need to capture stdout/stderr with bash redirects
- Output available even if test crashes
- Easy to compare outputs across multiple test runs

### Performance Monitoring

```java
public class DataProcessor implements ConsoleFeatures {
    private final TimingMetric timing = Console.root().timing("DataProcessor");

    public void process(List<Data> data) {
        timing.measure("loading", () -> loadData(data));
        timing.measure("validation", () -> validateData(data));
        timing.measure("transformation", () -> transformData(data));
        timing.measure("saving", () -> saveData(data));

        log(timing.summary());
    }
}
```

### Duplicate Filtering

Prevent log spam from repeated messages:

```java
Console console = Console.root();
console.addFilter(ConsoleFeatures.duplicateFilter(1000));  // 1 second interval

// Only logged once within 1 second window
for (int i = 0; i < 100; i++) {
    console.println("Status: Processing");
    Thread.sleep(10);
}
```

## Dependencies

The io module has minimal dependencies:
- Java 11+ standard library
- `io.almostrealism.lifecycle.Destroyable` (from lifecycle package)

## Usage in Other Modules

The io module is used extensively throughout the Almost Realism framework:

- **ML Module**: Test output logging, timing metrics for model inference
- **Hardware Module**: Performance metrics, operation compilation logging
- **Graph Module**: Computation graph debugging, execution timing
- **All Modules**: General logging via `ConsoleFeatures`

## Maven Dependency

```xml
<dependency>
    <groupId>org.almostrealism</groupId>
    <artifactId>ar-io</artifactId>
    <!-- Check pom.xml for current version -->
</dependency>
```

## License

Licensed under the Apache License, Version 2.0.
