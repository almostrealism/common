/*
 * Copyright 2026 Michael Murray
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.almostrealism.hardware;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ComputableParallelProcess;
import io.almostrealism.code.Computation;
import io.almostrealism.code.NamedFunction;
import io.almostrealism.code.OperationComputation;
import io.almostrealism.code.ScopeLifecycle;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.ParallelProcess;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessCollection;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationProfile;
import io.almostrealism.profile.OperationWithInfo;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.computations.Abort;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.mem.ExecutionStep;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;
import java.util.stream.Collector;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * A composable list of operations that can be executed sequentially as Java code or
 * compiled into a single hardware-accelerated kernel.
 *
 * <p>{@link OperationList} serves as the primary mechanism for composing multiple
 * operations into a unified execution unit in Almost Realism. It intelligently decides
 * whether to compile operations into a single GPU/CPU kernel (for maximum performance)
 * or execute them sequentially as Java code (when compilation is not possible).</p>
 *
 * <h2>Core Concept: Dual Execution Strategy</h2>
 *
 * <p>{@link OperationList} has a <strong>dual nature</strong>:</p>
 *
 * <h3>1. Compiled Execution (Fast)</h3>
 * <p>When all operations are {@link Computation}s, the list can be compiled into a single
 * hardware kernel:</p>
 * <pre>{@code
 * OperationList ops = new OperationList("Matrix Operations");
 * ops.add(multiply(a, b));      // Computation
 * ops.add(add(result, c));       // Computation
 * ops.add(scale(result, 2.0));   // Computation
 *
 * Runnable kernel = ops.get();
 * kernel.run();  // Single GPU kernel dispatch (very fast)
 * }</pre>
 *
 * <p><strong>Benefits:</strong></p>
 * <ul>
 *   <li>Single kernel launch overhead (vs multiple launches)</li>
 *   <li>Intermediate results stay in GPU memory (no host transfers)</li>
 *   <li>Kernel fusion optimizations automatically applied</li>
 *   <li>Significantly faster for GPU execution</li>
 * </ul>
 *
 * <h3>2. Sequential Execution (Flexible)</h3>
 * <p>When operations cannot be compiled (e.g., contain Java lambdas, I/O, or exceed depth limits),
 * the list executes them sequentially:</p>
 * <pre>{@code
 * OperationList ops = new OperationList("Mixed Operations");
 * ops.add(computation1);         // Computation
 * ops.add(() -> () -> {          // Plain Java Supplier<Runnable>
 *     System.out.println("Debug");
 * });
 * ops.add(computation2);         // Computation
 *
 * Runnable runner = ops.get();
 * runner.run();  // Sequential Java execution (slower but flexible)
 * }</pre>
 *
 * <p><strong>Use cases:</strong></p>
 * <ul>
 *   <li>Debugging and logging within operation sequences</li>
 *   <li>Mixing hardware operations with I/O or control flow</li>
 *   <li>Operations exceeding compilation depth limits</li>
 * </ul>
 *
 * <h2>Compilation Eligibility</h2>
 *
 * <p>An {@link OperationList} can be compiled to a kernel ({@link #isComputation()} returns true) if:</p>
 * <ol>
 *   <li><strong>All operations are Computations:</strong> Every element must implement
 *       {@link Computation} or be an {@link OperationList} that is itself compilable</li>
 *   <li><strong>Compilation is enabled:</strong> Constructor parameter {@code enableCompilation} is true</li>
 *   <li><strong>Depth is within limits:</strong> Nested {@link OperationList} depth &lt;= {@code maxDepth} (default: 500)</li>
 *   <li><strong>Structure is not preserved:</strong> The list is neither {@code sequential} nor
 *       {@link #preserveStructure() structure-preserving}; either marking keeps the members as
 *       separate, ordered dispatches through an {@link OperationListRunner}</li>
 * </ol>
 *
 * <p><strong>Example - Non-Compilable List:</strong></p>
 * <pre>{@code
 * OperationList ops = new OperationList();
 * ops.add(computation1);  // Computation check
 * ops.add(() -> {         // Not a Computation x
 *     return () -> System.out.println("Not compilable");
 * });
 *
 * ops.isComputation();  // Returns false
 * ops.get().run();      // Sequential execution via OperationListRunner
 * }</pre>
 *
 * <h2>Common Usage Patterns</h2>
 *
 * <h3>Model Setup Operations</h3>
 * <p>Compose initialization operations that run before training:</p>
 * <pre>{@code
 * public class Model {
 *     public Supplier<Runnable> setup() {
 *         OperationList setup = new OperationList("Model Setup");
 *         setup.add(initializeWeights());
 *         setup.add(resetOptimizer());
 *         setup.add(clearGradients());
 *         return setup;
 *     }
 * }
 * }</pre>
 *
 * <h3>Layer Composition</h3>
 * <p>Build multi-step layer operations:</p>
 * <pre>{@code
 * OperationList layer = new OperationList("Attention Layer");
 * layer.add(qkvProjection);      // Q, K, V projections
 * layer.add(attentionScores);     // Scaled dot-product
 * layer.add(softmax);             // Attention weights
 * layer.add(outputProjection);    // Final linear
 *
 * // Entire layer compiles to single kernel if all ops are Computations
 * Runnable forward = layer.get();
 * }</pre>
 *
 * <h3>Temporal Iteration</h3>
 * <p>Execute setup, iteration, and teardown:</p>
 * <pre>{@code
 * OperationList iter = new OperationList("Audio Processing");
 * iter.add(synthesizer.setup());
 * iter.add(loop(synthesizer.tick(), 1000));
 * iter.add(synthesizer.reset());
 * iter.get().run();
 * }</pre>
 *
 * <h3>Assignment Operations</h3>
 * <p>Assign producer results to destinations:</p>
 * <pre>{@code
 * OperationList assignments = new OperationList();
 * assignments.add(memLength, sourceProducer, destinationProducer);
 * // Equivalent to: destinationProducer <- sourceProducer
 * assignments.get().run();
 * }</pre>
 *
 * <h2>Nesting and Flattening</h2>
 *
 * <h3>Nested Lists</h3>
 * <p>{@link OperationList} supports nesting for hierarchical organization:</p>
 * <pre>{@code
 * OperationList outer = new OperationList("Training");
 *
 * OperationList forward = new OperationList("Forward Pass");
 * forward.add(layer1);
 * forward.add(layer2);
 * forward.add(layer3);
 *
 * OperationList backward = new OperationList("Backward Pass");
 * backward.add(layer3Grad);
 * backward.add(layer2Grad);
 * backward.add(layer1Grad);
 *
 * outer.add(forward);
 * outer.add(backward);
 * outer.add(updateWeights);
 *
 * // Depth = 2 (outer -> forward/backward -> layers)
 * int depth = outer.getDepth();  // Returns 2
 * }</pre>
 *
 * <h3>Flattening</h3>
 * <p>Use {@link #flatten()} to collapse nested lists into a single level:</p>
 * <pre>{@code
 * OperationList nested = ...;  // Depth = 3
 * OperationList flat = nested.flatten();  // Depth = 1
 *
 * // Flattening can improve compilation success for deep nests
 * if (nested.getDepth() > maxDepth) {
 *     flat = nested.flatten();
 * }
 * }</pre>
 *
 * <p><strong>Note:</strong> {@link OperationList}s with {@link ComputeRequirement}s set
 * are preserved during flattening to maintain execution context.</p>
 *
 * <h2>Depth Limits and Abort Mechanism</h2>
 *
 * <h3>Maximum Depth</h3>
 * <p>To prevent excessive compilation overhead and stack depth issues:</p>
 * <ul>
 *   <li><strong>{@code maxDepth = 500}:</strong> Lists exceeding this depth cannot compile</li>
 *   <li><strong>{@code abortableDepth = 1000}:</strong> Very deep lists get abort flag injection</li>
 * </ul>
 *
 * <h3>Abort Flag Mechanism</h3>
 * <p>For extremely deep operation lists (depth > 1000), the framework automatically injects
 * abort checks to prevent runaway execution:</p>
 * <pre>{@code
 * // Set abort flag before execution
 * MemoryData abortFlag = new PackedCollection(1).traverse(0);
 * OperationList.setAbortFlag(abortFlag);
 *
 * try {
 *     deepList.get().run();
 *
 *     // To abort mid-execution, set flag value to non-zero
 *     abortFlag.fill(1.0);  // Triggers abort on next check
 * } finally {
 *     OperationList.removeAbortFlag();
 * }
 * }</pre>
 *
 * <h2>ComputeRequirements Propagation</h2>
 *
 * <p>Attach {@link ComputeRequirement}s to control execution target:</p>
 * <pre>{@code
 * OperationList gpuOps = new OperationList("GPU Pipeline");
 * gpuOps.add(largeMatrixMultiply);
 * gpuOps.add(convolution);
 * gpuOps.setComputeRequirements(List.of(ComputeRequirement.GPU));
 *
 * // All operations execute on GPU
 * gpuOps.get().run();
 * }</pre>
 *
 * <p><strong>Requirement Stacking:</strong> Requirements are pushed/popped during execution,
 * allowing nested lists with different requirements:</p>
 * <pre>{@code
 * OperationList mixed = new OperationList();
 * mixed.setComputeRequirements(List.of(ComputeRequirement.CPU));
 *
 * OperationList gpuSection = new OperationList();
 * gpuSection.setComputeRequirements(List.of(ComputeRequirement.GPU));
 * gpuSection.add(gpuKernel);
 *
 * mixed.add(cpuPreprocess);
 * mixed.add(gpuSection);      // Temporarily switches to GPU
 * mixed.add(cpuPostprocess);  // Returns to CPU
 * }</pre>
 *
 * <h2>Optimization Flags</h2>
 *
 * <p>Three static boolean flags control how {@link OperationList} compiles and executes.
 * All three are global (process-wide) settings that affect every {@link OperationList}
 * in the JVM. See the detailed documentation at
 * {@code docs/internals/operationlist-optimization-flags.md} for full analysis.</p>
 *
 * <h3>{@code enableAutomaticOptimization} (default: {@code false})</h3>
 * <p>When {@code true}, {@link #get()} automatically calls {@link #optimize()} on any
 * non-uniform list before compiling or executing it. This triggers the
 * {@link io.almostrealism.compute.Process} optimization pipeline, which handles
 * process isolation (critical for computations like {@code LoopedWeightedSumComputation})
 * and delegates to optimization strategies like {@code ParallelismTargetOptimization}.</p>
 *
 * <p><strong>Risk of enabling:</strong> Every non-uniform {@code get()} call now pays
 * optimization overhead. Code that already calls {@code optimize()} explicitly will
 * optimize twice. Previously-compiled single kernels may be restructured.</p>
 *
 * <p><strong>Risk of disabling (when currently enabled):</strong> Computations requiring
 * isolation will be embedded into parent expression trees, potentially causing
 * compilation timeouts or stack overflows.</p>
 *
 * <h3>{@code enableSegmenting} (default: {@code false})</h3>
 * <p>When {@code true}, {@link #optimize(ProcessContext)} groups consecutive operations
 * with the same parallelism count into sub-lists. Each sub-list compiles as a single
 * kernel, reducing JNI transitions:</p>
 * <pre>{@code
 * // Input:  [scalar(1), scalar(1), vector(4096), vector(4096), scalar(1)]
 * // Output: [group(1,1), group(4096,4096), group(1)]
 * // Result: 3 kernel dispatches instead of 5
 * }</pre>
 *
 * <p><strong>Prerequisites:</strong> Segmentation only activates when the list has &gt;1
 * element, is non-uniform, and has at least two adjacent operations with the same count.
 * It only runs during {@code optimize()}, so it requires either
 * {@code enableAutomaticOptimization = true} or an explicit {@code optimize()} call.</p>
 *
 * <p><strong>Risk of enabling:</strong> The process tree is restructured (new sub-lists
 * created), which affects profiling node keys. Each segment compiles independently,
 * potentially increasing cold-start compilation time.</p>
 *
 * <p><strong>Risk of disabling (when currently enabled):</strong> Non-uniform lists
 * dispatch each operation individually, increasing JNI overhead. Performance regression
 * in pipelines relying on kernel fusion (e.g. AudioScene).</p>
 *
 * <h3>Flag Precedence in {@code get()}</h3>
 * <ol>
 *   <li>If {@code enableAutomaticOptimization && !isUniform()} and the list is not
 *       {@link #preserveStructure() structure-preserving} → call {@code optimize().get()}</li>
 *   <li>If {@link #isUniformComputation()} → compile to single kernel</li>
 *   <li>Otherwise → sequential {@link OperationListRunner} execution</li>
 * </ol>
 *
 * <h3>Uniform Lists</h3>
 * <p>A list is <strong>uniform</strong> if all operations have the same {@link Countable} count.
 * Uniform lists bypass both automatic optimization and segmentation, going directly to
 * single-kernel compilation when all operations are {@link Computation}s.</p>
 *
 * <h2>Metadata and Profiling</h2>
 *
 * <p>Every {@link OperationList} has associated metadata for profiling:</p>
 * <pre>{@code
 * OperationList ops = new OperationList("Forward Pass");
 * ops.add(...);
 *
 * OperationMetadata metadata = ops.getMetadata();
 * String name = metadata.getDisplayName();  // "Forward Pass"
 * String functionName = ops.getFunctionName();  // "operations_42"
 *
 * // Attach profiler
 * OperationProfile profile = new DefaultProfile();
 * Runnable profiled = ops.get(profile);
 * profiled.run();  // Timing data collected in profile
 * }</pre>
 *
 * <h2>Performance Considerations</h2>
 *
 * <h3>Compiled vs Sequential Execution</h3>
 * <table>
 *   <caption>Comparison of compiled versus sequential execution modes</caption>
 *   <tr>
 *     <th>Aspect</th>
 *     <th>Compiled (Computation)</th>
 *     <th>Sequential (OperationListRunner)</th>
 *   </tr>
 *   <tr>
 *     <td>Execution Speed</td>
 *     <td>Very fast (single kernel)</td>
 *     <td>Slower (multiple dispatches)</td>
 *   </tr>
 *   <tr>
 *     <td>Memory Transfers</td>
 *     <td>Minimal (results stay in GPU)</td>
 *     <td>More transfers (between operations)</td>
 *   </tr>
 *   <tr>
 *     <td>Flexibility</td>
 *     <td>Limited (only Computations)</td>
 *     <td>Full (any Supplier&lt;Runnable&gt;)</td>
 *   </tr>
 *   <tr>
 *     <td>Debugging</td>
 *     <td>Harder (kernel internals opaque)</td>
 *     <td>Easier (step through Java code)</td>
 *   </tr>
 *   <tr>
 *     <td>First Execution</td>
 *     <td>Slow (compilation overhead)</td>
 *     <td>Fast (no compilation)</td>
 *   </tr>
 *   <tr>
 *     <td>Subsequent Runs</td>
 *     <td>Very fast (kernel cached)</td>
 *     <td>Moderate (repeated dispatch)</td>
 *   </tr>
 * </table>
 *
 * <h3>When to Use OperationList</h3>
 * <ul>
 *   <li><strong>Model layers:</strong> Compose multi-step transformations that compile to single kernel</li>
 *   <li><strong>Setup/teardown:</strong> Sequence initialization operations before/after training</li>
 *   <li><strong>Mixed execution:</strong> Combine hardware operations with logging/debugging</li>
 *   <li><strong>Hierarchical organization:</strong> Nest lists for logical grouping (forward/backward passes)</li>
 * </ul>
 *
 * <h3>When NOT to Use OperationList</h3>
 * <ul>
 *   <li><strong>Single operation:</strong> No need for list wrapper - use operation directly</li>
 *   <li><strong>Dynamic operation count:</strong> Cannot add/remove during execution</li>
 *   <li><strong>Branching logic:</strong> Use conditional operations instead of runtime list modification</li>
 * </ul>
 *
 * <h2>Lifecycle Management</h2>
 *
 * <p>Implements {@link Destroyable} to clean up all contained operations:</p>
 * <pre>{@code
 * OperationList ops = new OperationList();
 * ops.add(computation1);
 * ops.add(computation2);
 *
 * try {
 *     ops.get().run();
 * } finally {
 *     ops.destroy();  // Destroys all contained operations
 * }
 * }</pre>
 *
 * <h2>Thread Safety</h2>
 *
 * <p>{@link OperationList} is <strong>not thread-safe</strong>. Concurrent modifications
 * require external synchronization. However, once {@link #get()} is called and the
 * {@link Runnable} is obtained, that runnable can be executed concurrently (though execution
 * of the same runnable from multiple threads may not be safe depending on the operations).</p>
 *
 * <h2>Debugging and Logging</h2>
 *
 * <p>Enable run logging to see operation execution order:</p>
 * <pre>
 * export AR_HARDWARE_RUN_LOGGING=true
 * </pre>
 *
 * <p>This logs each operation as it executes (only for sequential execution mode).</p>
 *
 * <h2>Common Pitfalls</h2>
 *
 * <h3>Mixing Computation and Non-Computation Operations</h3>
 * <pre>{@code
 * // BAD: Mixed list won't compile
 * OperationList ops = new OperationList();
 * ops.add(computation);  // Computation
 * ops.add(() -> () -> { System.out.println("Debug"); });  // Not Computation
 *
 * // GOOD: Separate concerns
 * OperationList compiled = new OperationList();
 * compiled.add(computation1);
 * compiled.add(computation2);
 *
 * OperationList withLogging = new OperationList(false);  // Disable compilation
 * withLogging.add(compiled);
 * withLogging.add(() -> () -> System.out.println("Done"));
 * }</pre>
 *
 * <h3>Exceeding Depth Limits</h3>
 * <pre>{@code
 * // BAD: Very deep nesting
 * OperationList outer = new OperationList();
 * for (int i = 0; i < 600; i++) {
 *     OperationList inner = new OperationList();
 *     inner.add(computation);
 *     outer = wrapInList(outer);  // Depth grows unbounded
 * }
 * outer.isComputation();  // false - exceeds maxDepth
 *
 * // GOOD: Flatten before compilation
 * OperationList deep = ...;
 * if (deep.getDepth() > maxDepth) {
 *     deep = deep.flatten();  // Reduces depth to 1
 * }
 * }</pre>
 *
 * <h3>Forgetting to Call get()</h3>
 * <pre>{@code
 * // BAD: OperationList is not directly executable
 * OperationList ops = new OperationList();
 * ops.add(computation);
 * ops.run();  // Convenience method, but prefer explicit get()
 *
 * // GOOD: Explicit compilation/preparation
 * OperationList ops = new OperationList();
 * ops.add(computation);
 * Runnable executable = ops.get();  // Compile or prepare
 * executable.run();  // Execute
 *
 * // BEST: Reuse compiled result
 * Runnable cached = ops.get();
 * for (int i = 0; i < 1000; i++) {
 *     cached.run();  // No recompilation overhead
 * }
 * }</pre>
 *
 * @see Computation
 * @see AcceleratedOperation
 * @see ComputeRequirement
 * @see OperationMetadata
 * @see OperationProfile
 *
 * @author  Michael Murray
 */
public class OperationList extends ArrayList<Supplier<Runnable>>
		implements OperationComputation<Void>,
					ComputableParallelProcess<Process<?, ?>, Runnable>,
					NamedFunction, Destroyable, ComputerFeatures {
	/**
	 * Enable automatic optimization of operation lists before execution.
	 *
	 * <p>When {@code true}, {@link #get()} automatically calls {@link #optimize()} on any
	 * non-uniform list before compiling or executing it. When {@code false} (the default),
	 * callers must invoke {@link #optimize()} explicitly.</p>
	 *
	 * <p><strong>Why this matters:</strong> The {@code optimize()} call triggers the
	 * {@link io.almostrealism.compute.Process} optimization pipeline, which recursively
	 * optimizes children and evaluates whether each child should be <em>isolated</em>
	 * (wrapped in an {@code IsolatedProcess} to prevent expression embedding). Without
	 * optimization, computations that return {@code true} from
	 * {@link io.almostrealism.compute.Process#isIsolationTarget} are embedded directly
	 * into the parent scope's expression tree, which can cause massive expression trees,
	 * compilation timeouts, or stack overflows.</p>
	 *
	 * <p><strong>Risks of enabling:</strong></p>
	 * <ul>
	 *   <li>Code that already calls {@code optimize()} explicitly will optimize twice,
	 *       wasting compilation time</li>
	 *   <li>Every non-uniform {@code get()} call now pays the optimization overhead</li>
	 *   <li>Operations that were previously compiled as one kernel may be restructured
	 *       into multiple kernels, or vice versa</li>
	 *   <li>Previously non-isolated computations may become isolated, changing memory
	 *       allocation patterns</li>
	 *   <li>This is a global (static) flag — it affects all {@link OperationList} instances
	 *       in the JVM, including framework internals</li>
	 * </ul>
	 *
	 * <p><strong>Risks of disabling (when currently enabled):</strong></p>
	 * <ul>
	 *   <li>Computations requiring isolation will be embedded into parent expressions,
	 *       potentially causing compilation timeouts</li>
	 *   <li>Non-uniform lists will no longer be automatically segmented (if
	 *       {@link #enableSegmenting} is also {@code true})</li>
	 * </ul>
	 *
	 * <p><strong>Interaction with {@link #enableSegmenting}:</strong> Automatic optimization
	 * is the entry point that triggers segmentation. If this flag is {@code false},
	 * segmentation only runs when {@code optimize()} is called explicitly by the caller.</p>
	 *
	 * @see #enableSegmenting
	 * @see #get()
	 * @see <a href="docs/internals/operationlist-optimization-flags.md">Detailed Documentation</a>
	 */
	public static boolean enableAutomaticOptimization = false;

	/**
	 * Enable segmenting of non-uniform operation lists into groups of same-count operations.
	 *
	 * <p>When {@code true}, {@link #optimize(ProcessContext)} groups consecutive operations
	 * with the same parallelism count into sub-lists before delegating to the standard
	 * optimization pipeline. Each sub-list can then compile as a single kernel, reducing
	 * the total number of JNI transitions.</p>
	 *
	 * <p><strong>Example:</strong> Given operations {@code [scalar(1), scalar(1), vector(4096),
	 * vector(4096), scalar(1)]}, segmentation produces three groups:</p>
	 * <ol>
	 *   <li>{@code [scalar(1), scalar(1)]} — compiles as 1 kernel</li>
	 *   <li>{@code [vector(4096), vector(4096)]} — compiles as 1 kernel</li>
	 *   <li>{@code [scalar(1)]} — compiles as 1 kernel</li>
	 * </ol>
	 * <p>This reduces 5 individual kernel dispatches to 3.</p>
	 *
	 * <p><strong>Prerequisites for activation:</strong> Segmentation only runs when all
	 * of the following are true:</p>
	 * <ul>
	 *   <li>{@code enableSegmenting == true}</li>
	 *   <li>The list has more than 1 element</li>
	 *   <li>The list is non-uniform (children have different counts)</li>
	 *   <li>At least two adjacent operations have the same count</li>
	 * </ul>
	 * <p>If any condition is not met, {@code optimize()} falls through to the standard
	 * {@link io.almostrealism.code.ComputableParallelProcess#optimize(ProcessContext)} path.</p>
	 *
	 * <p><strong>Risks of enabling:</strong></p>
	 * <ul>
	 *   <li>The process tree is restructured: sub-lists are created, changing the shape
	 *       visible to profiling and inspection tools</li>
	 *   <li>Each segment compiles independently, potentially increasing total cold-start
	 *       compilation time</li>
	 *   <li>This is a global (static) flag affecting all {@link OperationList} instances</li>
	 * </ul>
	 *
	 * <p><strong>Risks of disabling (when currently enabled):</strong></p>
	 * <ul>
	 *   <li>Non-uniform lists dispatch each operation as a separate kernel call, increasing
	 *       JNI transition overhead</li>
	 *   <li>Performance regression in pipelines that rely on kernel fusion (e.g. AudioScene)</li>
	 * </ul>
	 *
	 * <p><strong>Important:</strong> Segmentation only runs during {@code optimize()}. If
	 * {@link #enableAutomaticOptimization} is {@code false}, segmentation only takes effect
	 * when the caller invokes {@code optimize()} explicitly.</p>
	 *
	 * @see #enableAutomaticOptimization
	 * @see #optimize(ProcessContext)
	 * @see <a href="docs/internals/operationlist-optimization-flags.md">Detailed Documentation</a>
	 */
	public static boolean enableSegmenting = false;

	/**
	 * Enable logging when {@link #subdivide()} cuts a list at a read-after-write hazard
	 * boundary, naming the list and the member whose {@link Isolated} reads triggered the
	 * cut. Controlled by {@code AR_SUBDIVISION_LOGGING}.
	 */
	public static boolean enableSubdivisionLogging =
			SystemUtils.isEnabled("AR_SUBDIVISION_LOGGING").orElse(false);



	/**
	 * When {@code true}, {@link #flatten()} labels each inlined child operation with the
	 * provenance of its originating sub-list by wrapping it in an
	 * {@link io.almostrealism.profile.OperationWithInfo}. This aids profile diagnostics by
	 * carrying a "parent ==&gt; child" description through the flattened operation stream.
	 *
	 * <p><strong>Disabled by default, and do not flip it back on without addressing the
	 * problem below.</strong> Wrapping an operation in {@link io.almostrealism.profile.OperationWithInfo}
	 * does not merely attach a label &mdash; it inserts a decorator into the
	 * {@link io.almostrealism.compute.Process} tree, and that decorator <em>changes how the
	 * wrapped {@link io.almostrealism.compute.Process} is optimized and ultimately executed</em>.
	 * Optimization proceeds by calling {@code optimize(...)}, then {@code isolate()} /
	 * {@code generate(...)} on each node; a wrapper that does not faithfully delegate every
	 * one of these (and re-wrap the result) silently alters the optimization path. The
	 * concrete failure we hit: with the wrapper in place on the model-compilation path,
	 * expression embedding was no longer broken up where the optimizer intended, the emitted
	 * kernel exploded, and {@code Model.compile()} hung to the test timeout
	 * (see {@code LoRALinearTests.testModelCompilation}). Even when the wrapper's
	 * {@code optimize}/{@code isolate}/{@code generate} are made to delegate, the wrapper still
	 * participates in the process tree and can change which {@link Computation}s are fused,
	 * isolated, or inlined &mdash; i.e. it changes what is actually executed, not just what is
	 * reported. Re-enabling this requires proving (with a model-compilation regression test,
	 * not just provenance-string assertions) that the wrapping is transparent to optimization
	 * for every path that flows through {@link #flatten()}.</p>
	 *
	 * <p>The rest of the provenance infrastructure
	 * ({@link io.almostrealism.profile.OperationMetadata#withProvenance(String)} and the
	 * profile-analysis tooling) does not insert wrappers into the process tree and is
	 * unaffected by this flag &mdash; it remains available regardless of this setting.</p>
	 */
	public static boolean enableProvenance = false;

	/** Thread-local flag set when a kernel abort has been triggered; holds the offending MemoryData. */
	private static ThreadLocal<MemoryData> abortFlag;
	/** If true, the abort operation's scope has already been prepared. */
	private static boolean abortScope;
	/** Optional abort handler invoked when compilation or evaluation is aborted. */
	private static Abort abort;

	static {
		abortFlag = new ThreadLocal<>();
	}

	/** Maximum nesting depth of operation lists before compilation is forced. */
	private static int maxDepth = 500;
	/** Nesting depth at which an operation list is considered abortable. */
	private static int abortableDepth = 1000;
	/** Monotonically increasing counter used to generate unique function names. */
	private static long functionCount = 0;

	/** If true, this operation list may be compiled to a native kernel. */
	private boolean enableCompilation;
	/** Unique name used as the generated function name when this list is compiled. */
	private String functionName;
	/** Human-readable description for logging and profiling. */
	private String description;
	/** Optional fixed element count; when set, the kernel is sized to this value. */
	private Long count;

	/** Metadata describing the operation for profiling, naming, and context identification. */
	private OperationMetadata metadata;
	/** Optional profile for recording timing and invocation statistics per operation. */
	private OperationProfile profile;
	/** Compute requirements specifying which backend(s) this list should be executed on. */
	private List<ComputeRequirement> requirements;
	/**
	 * Marks an instance as already produced by the {@link #enableAutomaticOptimization}
	 * branch of {@link #get(OperationProfile)}. When set, {@code get(profile)} skips
	 * the {@code optimize().get()} call, preventing infinite recursion when the
	 * optimization strategy declines to isolate and returns a structurally equivalent
	 * non-uniform list.
	 */
	private boolean autoOptimized;

	/**
	 * Marks a list whose member grouping is intentional and final, so
	 * {@link #get(OperationProfile)} dispatches its members one by one, in order, and neither
	 * fuses them into one kernel ({@link #isComputation()} returns {@code false}) nor routes the
	 * list through {@link #optimize()}, regardless of the process-wide
	 * {@link #enableAutomaticOptimization} flag. Set by {@link #preserveStructure()}.
	 */
	private boolean preserveStructure;

	/**
	 * Marks an instance whose members must execute as separately-dispatched units, in
	 * order, rather than fusing into a single compiled kernel. Set by
	 * {@link #subdivide()} when a member's {@link Isolated} subtree reads memory that an
	 * earlier member writes: an isolated subtree is evaluated during argument
	 * preparation, before a fused kernel would run, so fusing across that boundary would
	 * let the read observe memory from before the write. When set,
	 * {@link #isComputation()} returns {@code false} so {@link #get(OperationProfile)}
	 * takes the {@link OperationListRunner} path; members that are themselves lists may
	 * still compile internally.
	 */
	private boolean sequential;

	/**
	 * Creates an empty operation list with no description.
	 */
	public OperationList() { this(null); }

	/**
	 * Creates an empty operation list with a description and compilation enabled.
	 *
	 * @param description Human-readable description of this operation list
	 */
	public OperationList(String description) { this(description, true); }

	/**
	 * Creates an empty operation list with a description, compilation enabled, and the
	 * {@link ComputeRequirement}s its operations are compiled and run under.
	 *
	 * @param description Human-readable description of this operation list
	 * @param requirements The compute requirements, or null to let each operation choose its own context
	 * @see #setComputeRequirements(List)
	 */
	public OperationList(String description, List<ComputeRequirement> requirements) {
		this(description);
		setComputeRequirements(requirements);
	}

	/**
	 * Creates an empty operation list with explicit compilation control.
	 *
	 * @param description Human-readable description of this operation list
	 * @param enableCompilation Whether to enable compilation to hardware kernels
	 */
	public OperationList(String description, boolean enableCompilation) {
		this.enableCompilation = enableCompilation;
		this.functionName = "operations_" + functionCount++;
		this.description = description;
	}

	/**
	 * Sets the function name for this operation list (used in compiled code).
	 *
	 * @param name The function name
	 */
	@Override
	public void setFunctionName(String name) { this.functionName = name; }

	/**
	 * Returns the function name for this operation list.
	 *
	 * @return The function name
	 */
	@Override
	public String getFunctionName() { return this.functionName; }

	/**
	 * Returns the description of this operation list.
	 *
	 * @return The description, or null if not set
	 */
	public String getDescription() { return this.description; }

	/**
	 * Returns the operation metadata for profiling and identification.
	 *
	 * @return The operation metadata
	 */
	@Override
	public OperationMetadata getMetadata() {
		if (metadata == null) {
			metadata = OperationInfo.metadataForProcess(this, new OperationMetadata(functionName, description));
		}

		return metadata;
	}

	/**
	 * Returns the operation profile for timing collection.
	 *
	 * @return The operation profile, or null if not set
	 */
	public OperationProfile getProfile() { return profile; }

	/**
	 * Sets the operation profile for timing collection.
	 *
	 * @param profile The operation profile to use
	 */
	public void setProfile(OperationProfile profile) { this.profile = profile; }

	/**
	 * Sets compute requirements for context selection.
	 *
	 * <p>These requirements are pushed onto the computer's requirement stack
	 * during execution to force specific backend selection (GPU, CPU, etc.).</p>
	 *
	 * @param requirements The compute requirements
	 */
	public void setComputeRequirements(List<ComputeRequirement> requirements) { this.requirements = requirements; }

	/**
	 * Returns the compute requirements for this operation list.
	 *
	 * @return The compute requirements, or null if none specified
	 */
	@Override
	public List<ComputeRequirement> getComputeRequirements() { return requirements; }

	/**
	 * Adds a compiled operation supplier to this list.
	 *
	 * <p>The supplier is resolved when the operation list is executed.</p>
	 *
	 * @param op Supplier of the compiled runnable
	 */
	public void addCompiled(Supplier<Runnable> op) {
		add(() -> op.get());
	}

	/**
	 * Returns the count for this operation list.
	 *
	 * <p>If the list is uniform (all operations have the same count), returns
	 * that count. Otherwise returns 1.</p>
	 *
	 * <p>Uniformity is decided by the operations that do work, which are the
	 * {@link #getChildren() children}: a nested list that is
	 * {@link #isFunctionallyEmpty() functionally empty} is not one of them. The count of a
	 * uniform list is therefore that of its first operation that does work, never that of an
	 * empty nested list ahead of it, which would report a count of zero for a list whose
	 * operations all share some other count.</p>
	 *
	 * @return The operation count
	 */
	@Override
	public long getCountLong() {
		if (count == null) {
			if (isEmpty()) {
				count = 0L;
			} else if (isUniform()) {
				count = functionalMembers().findFirst().map(Countable::countLong).orElse(1L);
			} else {
				count = 1L;
			}
		}

		return count;
	}

	/**
	 * Compiles and returns a runnable for this operation list.
	 *
	 * <p>Returns an executable using the configured execution strategy. Non-uniform lists are
	 * optimized automatically only when {@link #enableAutomaticOptimization} is enabled;
	 * otherwise the list is compiled when supported or executed sequentially.</p>
	 *
	 * @return Runnable that executes all operations in this list
	 */
	@Override
	public Runnable get() {
		return get(getProfile());
	}

	/**
	 * Compiles and returns a runnable with explicit profiling.
	 *
	 * @param profile The operation profile for timing collection, or null
	 * @return Runnable that executes all operations in this list
	 */
	public Runnable get(OperationProfile profile) {
		if (isFunctionallyEmpty()) return () -> { };

		try {
			if (getComputeRequirements() != null) {
				Hardware.getLocalHardware().getComputer().pushRequirements(getComputeRequirements());
			}

			if (profile != null) {
				profile.include(getMetadata());
			}

			if (!autoOptimized && !preserveStructure && enableAutomaticOptimization && !isUniform()) {
				Supplier<Runnable> opt = optimize();
				if (opt instanceof OperationList && opt != this) {
					((OperationList) opt).autoOptimized = true;
				}
				return opt.get();
			} else if (isUniformComputation()) {
				AcceleratedComputationOperation<Void> op = compileRunnable(this);
				op.load();
				return op;
			} else {
				if (isComputation()) {
					warn("OperationList was not compiled (uniform = " + isUniform() + ")");
				}

				List<Runnable> run = stream().map(Supplier::get).collect(Collectors.toList());
				if (run.size() == 1) {
					return run.get(0);
				}

				return new OperationListRunner(getMetadata(), run, getComputeRequirements(),
						profile == null ? null : profile.getTimingListener());
			}
		} finally {
			if (getComputeRequirements() != null) {
				Hardware.getLocalHardware().getComputer().popRequirements();
			}
		}
	}

	/**
	 * Returns whether this list is a uniform computation, which is the condition under which
	 * {@link #get(OperationProfile)} compiles it into one kernel rather than running its members
	 * one by one: every member is a computation ({@link #isComputation()}) and all of them have
	 * the same count ({@link #isUniform()}). A non-uniform list is never compiled into a single
	 * kernel, because one kernel has one dispatch count and its members expect different ones.
	 *
	 * <p>When {@link #enableAutomaticOptimization} is on, {@link #get(OperationProfile)}
	 * re-optimizes a non-uniform list before applying this test, so the grouping it finally
	 * runs is decided inside that call.</p>
	 *
	 * @return true when this list runs as a single kernel
	 */
	public boolean isUniformComputation() {
		return isComputation() && isUniform();
	}

	/**
	 * Declares that this list's member grouping is intentional and final, so {@link #get()}
	 * compiles it as structured — each member dispatched in order by an
	 * {@link OperationListRunner} — and never routes it through {@link #optimize()}, even when the
	 * process-wide {@link #enableAutomaticOptimization} flag is enabled. Use this when the kernel
	 * boundaries are a deliberate part of the design, such as stages that materialize into shared
	 * buffers a later stage reads, rather than a decision to leave to the optimizer.
	 *
	 * <p>The boundaries hold whatever the members' counts: a uniform list is not fused into one
	 * kernel either, since {@link #isComputation()} reports {@code false} for a preserved list.
	 * Fusing would run every member per kernel index, so a member reading an element another
	 * index of an earlier member writes could observe it before it is written. For the same
	 * reason, a list that contains a preserved list is not compiled as a single kernel. The
	 * boundaries also survive a containing list's restructuring: {@link #optimize(ProcessContext)}
	 * returns a preserved list unchanged, and {@link #flatten()} keeps it nested.</p>
	 *
	 * @return this list
	 */
	public OperationList preserveStructure() {
		this.preserveStructure = true;
		return this;
	}

	/**
	 * Returns whether this list was marked {@link #preserveStructure() structure-preserving}.
	 *
	 * @return true if this list's member grouping is intentional and final
	 */
	public boolean isStructurePreserved() { return preserveStructure; }

	/**
	 * Returns the {@link ExecutionStep}s of this list, in the order {@link #get()} runs them.
	 * A list that {@link #isUniformComputation() compiles into one kernel} is one step; any other
	 * list contributes the steps of each member in turn, with a nested list treated by the same
	 * rule and every other member as one step. Functionally empty lists contribute nothing.
	 * Nothing is compiled or run.
	 *
	 * <p>The steps describe the list as it stands. When {@link #enableAutomaticOptimization} is
	 * on, {@link #get()} may regroup a non-uniform list, so the result does not describe what
	 * runs and a caller that relies on it should not proceed.</p>
	 *
	 * @return the steps of this list
	 */
	public List<ExecutionStep> getExecutionSteps() {
		if (isFunctionallyEmpty()) return List.of();
		if (isUniformComputation()) return List.of(new ExecutionStep(this));

		List<ExecutionStep> steps = new ArrayList<>();
		for (Supplier<Runnable> member : this) {
			steps.addAll(ExecutionStep.of(member));
		}

		return steps;
	}

	/**
	 * Returns whether this list can be compiled as a single computation.
	 *
	 * <p>Returns true if compilation is enabled, depth is within limits, the list is neither
	 * sequential nor {@link #preserveStructure() structure-preserving}, and all operations
	 * (including nested OperationLists) implement {@link Computation}. Compiled operation
	 * lists execute as a single hardware kernel dispatch.</p>
	 *
	 * @return true if this list can be compiled to a hardware kernel
	 */
	public boolean isComputation() {
		if (sequential || preserveStructure) return false;
		if (!enableCompilation) return false;
		if (getDepth() > maxDepth) return false;

		int nonComputations = stream().mapToInt(o -> {
			if (o instanceof OperationList) {
				return ((OperationList) o).isComputation() ? 0 : 1;
			} else {
				return o instanceof Computation ? 0 : 1;
			}
		}).sum();

		return nonComputations == 0;
	}

	/**
	 * Prepares scope for all operations in this list.
	 *
	 * <p>Delegates to {@link ScopeLifecycle#prepareScope} for all operations.
	 * If an abort flag is set, also prepares the abort operation's scope.</p>
	 *
	 * @param manager The scope input manager
	 * @param context The kernel structure context
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		ScopeLifecycle.prepareScope(stream(), manager, context);
		if (!abortScope) {
			if (abort == null) abort = new Abort(abortFlag::get);
			abortScope = true;
			abort.prepareScope(manager, context);
		}
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A list deeper than the abortable depth places the abort operation's scope after each of
	 * its operations, and that scope reads the abort flag through an argument which is not a
	 * position of this list's process tree. Such a list reports that argument; any other list
	 * leaves the abort scope out of its kernel and reports nothing.</p>
	 */
	@Override
	public int getScopeArgumentCount(int cap) {
		return getDepth() > abortableDepth ? 1 : 0;
	}

	/**
	 * Returns the combined scope for all operations in this list.
	 *
	 * <p>Concatenates the scopes from all operations into a single scope
	 * for compilation into a single hardware kernel.</p>
	 *
	 * @param context The kernel structure context
	 * @return Combined scope containing all operations
	 * @throws IllegalArgumentException if not all operations are compilable
	 */
	@Override
	public Scope<Void> getScope(KernelStructureContext context) {
		if (!isComputation()) {
			throw new IllegalArgumentException(
					"OperationList cannot be compiled to a Scope " +
					"unless all embedded Operations are Computations");
		}

		Scope<Void> scope = new Scope<>(functionName, getMetadata());
		scope.setComputeRequirements(getComputeRequirements());

		if (getDepth() > abortableDepth) {
			stream().flatMap(c -> Stream.of(c, abort))
					.map(o -> ((Computation) o).getScope(context)).forEach(scope::add);
		} else {
			stream().map(o -> ((Computation) o).getScope(context)).forEach(scope::add);
		}

		return scope;
	}

	@Override
	public OperationList generate(List<Process<?, ?>> children) {
		OperationList list = new OperationList();
		list.enableCompilation = enableCompilation;
		list.setComputeRequirements(getComputeRequirements());
		children.forEach(c -> list.add((Supplier) c));
		return list;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The children are the {@link #functionalMembers() members that do work}, each
	 * presented as a {@link Process} by {@link Process#asProcess(Supplier)}: a member that is
	 * a process is its own child, and any other member is wrapped.</p>
	 */
	@Override
	public Collection<Process<?, ?>> getChildren() {
		return functionalMembers()
				.map(Process::asProcess)
				.collect(Collectors.toList());
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A list writes what each of its members writes.</p>
	 *
	 * <p>A list does nothing but run its members, so it touches no memory of its own beyond
	 * what its {@link #getChildren() children} expose, even when it has no members at all, and
	 * its destinations are complete. A member whose memory is incomplete reports that through
	 * its own destinations, including a member that is not a {@link Process}, whose wrapper
	 * reports incomplete destinations.</p>
	 *
	 * <p>The exception is a list deeper than the abortable depth: its {@link #getScope kernel}
	 * places the abort operation after each member, and that operation reads the thread-local
	 * abort flag, which is not a position of this list's process tree.</p>
	 */
	@Override
	public ProcessCollection getDestinations() {
		List<Process<?, ?>> destinations = new ArrayList<>();
		for (Process<?, ?> member : getChildren()) {
			destinations.addAll(member.getDestinations());
		}
		return new ProcessCollection(destinations, getDepth() <= abortableDepth);
	}

	/**
	 * Returns true if this operation list contains no operations, or contains only empty nested lists.
	 *
	 * <p>An operation list is functionally empty even when it has entries if all entries are
	 * themselves functionally empty {@link OperationList} instances, that is, when none of
	 * its {@link #functionalMembers() members does work}.</p>
	 *
	 * @return True if there is no executable work in this list or any nested lists
	 */
	public boolean isFunctionallyEmpty() {
		return functionalMembers().findAny().isEmpty();
	}

	/**
	 * Streams the members of this list that do work, in order: every member except a nested
	 * list that is {@link #isFunctionallyEmpty() functionally empty}. These are the members
	 * presented as {@link #getChildren() children}, the ones whose parallelism decides whether
	 * the list {@link #isUniform() is uniform}, and so the ones whose count is the
	 * {@link #getCountLong() count} of a uniform list.
	 *
	 * @return the members of this list that do work
	 */
	private Stream<Supplier<Runnable>> functionalMembers() {
		return stream().filter(o -> !(o instanceof OperationList) || !((OperationList) o).isFunctionallyEmpty());
	}

	/**
	 * Returns the maximum nesting depth of non-empty operation lists within this list.
	 *
	 * @return Nesting depth; 0 for a functionally empty list
	 */
	public int getDepth() {
		if (isFunctionallyEmpty()) return 0;

		return stream().map(c -> c instanceof OperationList ? (OperationList) c : null).filter(Objects::nonNull)
				.mapToInt(OperationList::getDepth).max().orElse(0) + 1;
	}

	/**
	 * Flattens nested operation lists into a single level where possible.
	 *
	 * <p>Nested lists that have no specific compute requirements are inlined into the parent.
	 * Lists with explicit requirements are kept as nested entries, and a
	 * {@link #preserveStructure() structure-preserving} list is kept as it is, since inlining
	 * its members would let them fuse with the parent's. A preserved list flattened directly
	 * is returned unchanged for the same reason, mirroring {@link #optimize(ProcessContext)};
	 * the mark is a public contract about intentional member grouping that flattening must
	 * not discard.</p>
	 *
	 * @return A new flattened {@link OperationList}, or this list unchanged when it is
	 *         {@link #preserveStructure() structure-preserving}
	 */
	public OperationList flatten() {
		if (preserveStructure) return this;

		OperationList flat = stream()
				.flatMap(o -> {
					if (o instanceof OperationList) {
						OperationList original = (OperationList) o;
						OperationList op = original.flatten();

						if (!op.isStructurePreserved() && op.getComputeRequirements() == null) {
							if (enableProvenance && original.getDescription() != null) {
								return op.stream().map(original::attribute);
							}
							return op.stream();
						} else {
							return Stream.of(op);
						}
					} else {
						return Stream.of(o);
					}
				})
				.collect(OperationList.collector());
		flat.enableCompilation = enableCompilation;
		flat.setComputeRequirements(getComputeRequirements());
		return flat;
	}

	/**
	 * Attributes an operation that {@link #flatten()} moved out of this list to this list:
	 * returns the operation labelled with this list's {@link #getDescription() description}
	 * as its provenance, without mutating the operation or any metadata it shares with other
	 * holders.
	 *
	 * <p>When {@code op} is a leaf {@link OperationInfo} with non-null metadata, this
	 * returns an {@link OperationWithInfo} wrapping {@code op} with a fresh
	 * {@link OperationMetadata#withProvenance(String)} copy, so the original metadata
	 * (which may still be referenced by the un-flattened nested lists, or read again on
	 * a subsequent {@link #flatten()}) is left untouched and provenance prefixes cannot
	 * accumulate across repeated flattens.</p>
	 *
	 * <p>A nested {@link OperationList} (which arises when a sub-list carried its
	 * own {@link #getComputeRequirements() compute requirements} and was therefore kept
	 * intact during the recursive flatten) is returned unchanged: wrapping it in an
	 * {@link OperationWithInfo} would discard its list structure and compute
	 * requirements, and its leaf operations already received provenance when that
	 * sub-list was flattened. Operations that are not {@link OperationInfo} or have no
	 * metadata are also returned unchanged.</p>
	 *
	 * @param op the operation moved out of this list by flattening
	 * @return a provenance-labelled wrapper, or {@code op} unchanged when it is a nested
	 *         list or carries no metadata
	 */
	private Supplier<Runnable> attribute(Supplier<Runnable> op) {
		if (op instanceof OperationInfo && !(op instanceof OperationList)) {
			OperationMetadata metadata = ((OperationInfo) op).getMetadata();
			if (metadata != null) {
				return OperationWithInfo.of(metadata.withProvenance(getDescription()), op);
			}
		}

		return op;
	}

	public void run() { get().run(); }

	/**
	 * Optimizes this operation list, optionally segmenting it by parallelism count.
	 *
	 * <p>When {@link #enableSegmenting} is {@code true} and the list is non-uniform with
	 * at least two adjacent same-count operations, this method groups consecutive operations
	 * with the same parallelism count into sub-{@link OperationList}s. Each sub-list is
	 * uniform and can compile as a single kernel, reducing JNI transition overhead.</p>
	 *
	 * <p><strong>Segmentation algorithm:</strong></p>
	 * <ol>
	 *   <li>If segmenting is disabled, list has &le;1 element, list is already uniform,
	 *       or no two adjacent operations have the same count, delegate to
	 *       {@link io.almostrealism.code.ComputableParallelProcess#optimize(ProcessContext)}</li>
	 *   <li>Otherwise, iterate through operations, grouping consecutive operations with
	 *       the same {@link Countable#countLong(Object)} value</li>
	 *   <li>Single-element groups are unwrapped (the operation is added directly)</li>
	 *   <li>Multi-element groups become new {@link OperationList} sub-lists</li>
	 *   <li>The resulting list is recursively optimized via {@code op.optimize(context)}.
	 *       Since each segment is now uniform, the recursion terminates immediately
	 *       (the {@code isUniform()} guard at the top returns {@code true}).</li>
	 * </ol>
	 *
	 * <p><strong>Note:</strong> This method only groups consecutive same-count operations.
	 * It does <em>not</em> reorder operations. Execution order is always preserved.</p>
	 *
	 * <p>A {@link #preserveStructure() structure-preserving} list is returned unchanged. A
	 * parent list's optimization optimizes each of its children, so without this a preserved
	 * list nested in an optimized parent would be segmented or regenerated into new lists that
	 * no longer preserve its member boundaries.</p>
	 *
	 * @param context The process context for optimization decisions
	 * @return The optimized process, potentially restructured with sub-lists
	 * @see #enableSegmenting
	 * @see #enableAutomaticOptimization
	 */
	@Override
	public ParallelProcess<Process<?, ?>, Runnable> optimize(ProcessContext context) {
		if (preserveStructure) return this;
		if (!enableSegmenting || size() <= 1 || isUniform()) return optimizeAndSubdivide(context);

		boolean match = IntStream.range(1, size()).anyMatch(i -> Countable.countLong(get(i - 1)) == Countable.countLong(get(i)));
		if (!match) return optimizeAndSubdivide(context);

		OperationList op = new OperationList(description, enableCompilation);
		OperationList current = new OperationList(null, enableCompilation);
		long currentCount = -1;

		for (int i = 0; i < size(); i++) {
			Supplier<Runnable> o = get(i);
			long count = Countable.countLong(o);

			if (currentCount == -1 || currentCount == count) {
				current.add(o);
			} else {
				op.add(current.size() == 1 ? current.get(0) : current);
				current = new OperationList(null, enableCompilation);
				current.add(o);
			}

			currentCount = count;
		}

		if (current.size() > 0) op.add(current.size() == 1 ? current.get(0) : current);

		return op.optimize(context);
	}

	/**
	 * Applies the standard optimization pipeline and then subdivides the result at
	 * read-after-write hazard boundaries.
	 *
	 * <p>Subdivision must follow optimization because the hazards it guards against are
	 * created by the optimization strategies: an {@link Isolated} subtree only exists
	 * once a strategy has decided to isolate it.</p>
	 *
	 * @param context The process context for optimization decisions
	 * @return The optimized process, subdivided where required
	 */
	private ParallelProcess<Process<?, ?>, Runnable> optimizeAndSubdivide(ProcessContext context) {
		ParallelProcess<Process<?, ?>, Runnable> optimized = ComputableParallelProcess.super.optimize(context);

		if (optimized instanceof OperationList) {
			return ((OperationList) optimized).subdivide();
		}

		return optimized;
	}

	/**
	 * Partitions this list into sequentially-executed segments wherever a member's
	 * {@link Isolated} subtree reads memory that an earlier member of the same segment
	 * writes.
	 *
	 * <p>When every member of a list is a computation, {@link #get(OperationProfile)}
	 * fuses the list into a single compiled operation. Fusion is correct for inline
	 * reads — an earlier member's write and a later member's read become ordered
	 * statements in one kernel — but an {@link Isolated} subtree is evaluated during
	 * argument preparation, <em>before</em> the fused kernel runs, so its read would
	 * observe memory from before the write. Only that read-after-write direction forces
	 * a cut: an isolated read followed by a later write observes the pre-kernel
	 * contents either way, which matches the inline statement order.</p>
	 *
	 * <p>Each resulting segment may still fuse internally; the partitioned outer list
	 * executes them in order through the {@link OperationListRunner}, whose chained
	 * submission carries each segment's completion into the next segment's argument
	 * preparation.</p>
	 *
	 * <p>Writes are recognized for members (including members of nested lists) whose
	 * destination is a provider — the only destination form whose memory can be
	 * resolved without running anything. A member whose destination is supplied by an
	 * opaque function is not treated as a writer.</p>
	 *
	 * <p>A {@link #preserveStructure() structure-preserving} list is returned unchanged: it
	 * never fuses, so every member already runs as its own dispatch and no hazard can arise,
	 * while new segment lists would not carry the mark and could fuse its members again.</p>
	 *
	 * @return this list when no hazard boundary exists or the list is
	 *         {@link #preserveStructure() structure-preserving}, otherwise a new sequential
	 *         list of segments
	 */
	public ParallelProcess<Process<?, ?>, Runnable> subdivide() {
		if (size() <= 1 || sequential || preserveStructure) return this;

		List<OperationList> segments = new ArrayList<>();
		OperationList current = new OperationList(null, enableCompilation);
		MemoryRegionList written = new MemoryRegionList();

		for (Supplier<Runnable> member : this) {
			if (!current.isEmpty() && written.overlaps(MemoryRegionList.dependentReads(member))) {
				if (enableSubdivisionLogging) {
					log("subdividing " + describe() + " before " + OperationInfo.display(member));
				}

				segments.add(current);
				current = new OperationList(null, enableCompilation);
				written.clear();
			}

			current.add(member);
			written.include(MemoryRegionList.writes(member));
		}

		segments.add(current);
		if (segments.size() == 1) return this;

		OperationList op = new OperationList(description, enableCompilation);
		op.sequential = true;
		for (OperationList segment : segments) {
			op.add(segment.size() == 1 ? segment.get(0) : segment);
		}

		return op;
	}

	@Override
	public void destroy() {
		forEach(Destroyable::destroy);
	}

	@Override
	public Supplier<Runnable> set(int index, Supplier<Runnable> element) {
		count = null;
		metadata = null;
		return super.set(index, element);
	}

	@Override
	public boolean add(Supplier<Runnable> runnableSupplier) {
		count = null;
		metadata = null;
		return super.add(runnableSupplier);
	}

	@Override
	public void add(int index, Supplier<Runnable> element) {
		count = null;
		metadata = null;
		super.add(index, element);
	}

	@Override
	public Supplier<Runnable> remove(int index) {
		count = null;
		metadata = null;
		return super.remove(index);
	}

	@Override
	public boolean remove(Object o) {
		count = null;
		metadata = null;
		return super.remove(o);
	}

	@Override
	public void clear() {
		count = null;
		metadata = null;
		super.clear();
	}

	@Override
	public boolean addAll(Collection<? extends Supplier<Runnable>> c) {
		count = null;
		metadata = null;
		return super.addAll(c);
	}

	@Override
	public boolean addAll(int index, Collection<? extends Supplier<Runnable>> c) {
		count = null;
		metadata = null;
		return super.addAll(index, c);
	}

	@Override
	protected void removeRange(int fromIndex, int toIndex) {
		count = null;
		metadata = null;
		super.removeRange(fromIndex, toIndex);
	}

	@Override
	public boolean removeAll(Collection<?> c) {
		if (super.removeAll(c)) {
			count = null;
			metadata = null;
			return true;
		} else {
			return false;
		}
	}

	@Override
	public boolean retainAll(Collection<?> c) {
		if (super.retainAll(c)) {
			count = null;
			metadata = null;
			return true;
		} else {
			return false;
		}
	}

	/**
	 * Returns a human-readable description of this operation list.
	 *
	 * @return Description including operation count and requirements
	 */
	@Override
	public String describe() {
		return Optional.ofNullable(getMetadata().getShortDescription()).orElse("") +
				" " + getCount() + "x " +
				(getComputeRequirements() == null ? "" : Arrays.toString(getComputeRequirements().toArray()));
	}

	/**
	 * Returns a collector that accumulates runnables into an {@link OperationList}.
	 *
	 * @return Stream collector for building operation lists
	 */
	public static Collector<Supplier<Runnable>, ?, OperationList> collector() {
		return Collectors.toCollection(OperationList::new);
	}

	/**
	 * Sets the thread-local abort flag for operation cancellation.
	 *
	 * @param flag Memory data flag for signaling abort
	 */
	public static void setAbortFlag(MemoryData flag) { abortFlag.set(flag); }

	/**
	 * Returns the current thread's abort flag.
	 *
	 * @return The abort flag, or null if not set
	 */
	public static MemoryData getAbortFlag() { return abortFlag.get(); }

	/**
	 * Removes the abort flag for the current thread.
	 */
	public static void removeAbortFlag() { abortFlag.remove(); }

	protected static void setMaxDepth(int depth) { maxDepth = depth; }

	protected static void setAbortableDepth(int depth) { abortableDepth = depth; }

	/**
	 * Returns the nesting depth beyond which an operation list is abortable.
	 *
	 * @return the current abortable depth
	 */
	protected static int getAbortableDepth() { return abortableDepth; }

}
