/*
 * Copyright 2025 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.hardware;

import io.almostrealism.code.Computation;
import io.almostrealism.relation.Producer;
import org.almostrealism.hardware.computations.Loop;
import org.almostrealism.hardware.computations.Periodic;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A feature interface providing convenient factory methods and utilities for hardware-accelerated
 * computation operations.
 *
 * <p>{@link HardwareFeatures} serves as the primary entry point for creating and composing
 * hardware-accelerated operations in the Almost Realism framework. It extends multiple feature
 * interfaces to provide a unified API for:
 * <ul>
 *   <li>Memory operations ({@link MemoryDataFeatures})</li>
 *   <li>Logging and debugging ({@link ConsoleFeatures})</li>
 *   <li>Hardware-specific optimizations and delegation</li>
 * </ul>
 *
 * <h2>Feature Interface Pattern</h2>
 *
 * <p>{@link HardwareFeatures} follows the "feature interface" pattern used throughout Almost
 * Realism. Classes implement this interface to gain access to all its methods via mixins:</p>
 * <pre>{@code
 * public class MyProcessor implements HardwareFeatures {
 *     public void processData() {
 *         // All HardwareFeatures methods available directly
 *         Producer<PackedCollection> data = cp(myCollection);
 *         Producer<PackedCollection> result = multiply(data, c(2.0));
 *         result.get().evaluate();
 *     }
 * }
 * }</pre>
 *
 * <h2>Core Capabilities</h2>
 *
 * <h3>Instruction Caching and Reuse</h3>
 * <p>Kernel reuse is automatic: every compiled operation carries a structural signature,
 * and operations that share both signature and {@link io.almostrealism.code.ComputeContext}
 * reuse the same compiled kernel with their own argument bindings. No explicit caching API
 * is required; simply building the same computation structure again reuses the kernel.
 * See {@link DefaultComputer#getScopeInstructionsManager} for the caching mechanism.</p>
 *
 * <h3>Hardware-Accelerated Looping</h3>
 * <p>The {@link #loop(Computation, int)} method (aliased as {@link #lp(Computation, int)})
 * creates efficient iteration constructs that execute on hardware accelerators:</p>
 * <pre>{@code
 * // Execute computation 1000 times on GPU
 * Computation<Void> step = ...;
 * Supplier<Runnable> loop = loop(step, 1000);
 * loop.get().run();  // Entire loop executes as single kernel dispatch
 * }</pre>
 *
 * <p>The implementation automatically selects between:
 * <ul>
 *   <li><strong>{@link Loop}:</strong> For true {@link Computation}s, executes as hardware kernel</li>
 *   <li><strong>Java Loop:</strong> For {@link OperationList}s that cannot be kernelized,
 *       falls back to CPU iteration</li>
 * </ul>
 *
 * <h2>Integration with Other Features</h2>
 *
 * <h3>MemoryDataFeatures</h3>
 * <p>Provides memory-related operations:</p>
 * <ul>
 *   <li>{@code a(memLength, result, value)} - Assignment computations</li>
 *   <li>{@code copy(source, target, length)} - Memory copy operations</li>
 * </ul>
 *
 * <h3>ConsoleFeatures</h3>
 * <p>Provides logging utilities:</p>
 * <ul>
 *   <li>{@code log(String)} - Log messages</li>
 *   <li>{@code warn(String)} - Warning messages</li>
 *   <li>{@code verboseLog(Runnable)} - Conditional verbose logging</li>
 * </ul>
 *
 * <h2>Output Monitoring</h2>
 *
 * <p>When the {@code AR_HARDWARE_OUTPUT_MONITORING} environment variable is enabled,
 * the framework tracks and logs output values for debugging:</p>
 * <pre>
 * export AR_HARDWARE_OUTPUT_MONITORING=true
 * </pre>
 *
 * <p>This can help diagnose issues with hardware computations producing unexpected results.</p>
 *
 * <h2>Singleton Access</h2>
 *
 * <p>For cases where interface implementation is not desired, use {@link #getInstance()}:</p>
 * <pre>{@code
 * HardwareFeatures hw = HardwareFeatures.getInstance();
 * Producer<?> result = hw.multiply(hw.c(2.0), hw.c(3.0));
 * }</pre>
 *
 * <p>However, the mixin pattern (implementing the interface) is generally preferred for cleaner code.</p>
 *
 * <h2>Common Usage Patterns</h2>
 *
 * <h3>Building Computation Graphs</h3>
 * <pre>{@code
 * public class DataProcessor implements HardwareFeatures {
 *     public Producer<PackedCollection> process(Producer<PackedCollection> input) {
 *         // Chain operations using feature methods
 *         Producer<?> scaled = multiply(input, c(2.0));
 *         Producer<?> offset = add(scaled, c(10.0));
 *         Producer<?> clamped = max(offset, c(0.0));
 *         return clamped;
 *     }
 * }
 * }</pre>
 *
 * <h3>Iterative Algorithms</h3>
 * <pre>{@code
 * public class GradientDescent implements HardwareFeatures {
 *     public void optimize(int iterations) {
 *         Computation<Void> step = createGradientStep();
 *
 *         // Execute gradient descent steps on GPU
 *         Supplier<Runnable> training = loop(step, iterations);
 *         training.get().run();
 *     }
 * }
 * }</pre>
 *
 * <h2>Performance Considerations</h2>
 *
 * <ul>
 *   <li><strong>Instruction Caching:</strong> Structurally-identical operations in the same
 *       compute context automatically share compiled kernels - repeated structures cost one
 *       compilation</li>
 *   <li><strong>Loop Optimization:</strong> {@link #loop} is much more efficient than Java
 *       loops when the computation can be kernelized</li>
 * </ul>
 *
 * <h2>Thread Safety</h2>
 *
 * <p>{@link HardwareFeatures} methods are generally thread-safe for creating operations,
 * but the underlying {@link Hardware} context and computations themselves may have
 * thread-specific state. Consult individual operation documentation for thread safety details.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @see MemoryDataFeatures
 * @see ConsoleFeatures
 * @see Hardware
 * @see DefaultComputer
 */
public interface HardwareFeatures extends MemoryDataFeatures, ConsoleFeatures {
	/** True if hardware output monitoring is enabled via the {@code AR_HARDWARE_OUTPUT_MONITORING} environment variable. */
	boolean outputMonitoring = SystemUtils.isEnabled("AR_HARDWARE_OUTPUT_MONITORING").orElse(false);

	/**
	 * Creates a looping operation that executes the given computation the specified number of times.
	 *
	 * <p>If the computation cannot be compiled into a loop kernel ({@link Loop#isCompilable(Object)}),
	 * the supplier given is not a computation, and the {@link Loop} it runs repeats the
	 * computation from Java ({@link Loop#get()}). Otherwise creates a compiled {@link Loop}.</p>
	 *
	 * @param c          The computation to execute repeatedly
	 * @param iterations Number of times to execute the computation
	 * @return A supplier that produces the looping runnable
	 */
	default Supplier<Runnable> loop(Computation<Void> c, int iterations) {
		if (Loop.isCompilable(c)) return new Loop(c, iterations);

		// Not a computation, so that a list holding it is not compiled into one kernel either
		Loop loop = new Loop(c, iterations);
		return loop::get;
	}

	default Supplier<Runnable> lp(Computation<Void> c, int iterations) { return loop(c, iterations); }

	/**
	 * Creates a periodic operation that executes the given computation once
	 * every {@code period} invocations.
	 *
	 * <p>If the computation is a compilable {@link Computation}, a
	 * {@link Periodic} is created that generates counter-based conditional
	 * execution in compiled code. Otherwise, a Java-based fallback is used.
	 * Either way the tick count is held in a newly allocated {@link Bytes}
	 * counter; see {@link #periodic(Computation, int, Bytes)} to supply one.</p>
	 *
	 * @param c      the computation to execute periodically
	 * @param period the number of invocations between executions
	 * @return a supplier that produces the periodic runnable
	 *
	 * @see Periodic
	 */
	default Supplier<Runnable> periodic(Computation<Void> c, int period) {
		return periodic(c, period, new Bytes(1));
	}

	/**
	 * Creates a periodic operation that executes the given computation once
	 * every {@code period} invocations, using the supplied {@code counter}
	 * as its persistent tick count rather than allocating a fresh one.
	 *
	 * <p>Callers that need to reset the periodic cycle (e.g. on a
	 * {@code setup()}/{@code reset()} lifecycle boundary) should own the
	 * {@code counter} themselves and zero it directly, rather than
	 * discarding the returned {@link Supplier} and building a new one.
	 * Any {@link Runnable} already obtained by calling {@code get()} on the
	 * returned supplier shares this same {@code counter}, so zeroing it in
	 * place also corrects the behavior of previously materialized
	 * runnables, whereas replacing the whole periodic operation would not.</p>
	 *
	 * @param c       the computation to execute periodically
	 * @param period  the number of invocations between executions
	 * @param counter the persistent counter memory (size 1) tracking ticks
	 *                since the last execution
	 * @return a supplier that produces the periodic runnable
	 *
	 * @see Periodic
	 */
	default Supplier<Runnable> periodic(Computation<Void> c, int period, Bytes counter) {
		if (c instanceof OperationList && !((OperationList) c).isComputation()) {
			return () -> {
				Runnable r = ((OperationList) c).get();
				return () -> {
					double count = counter.toDouble(0) + 1;
					if (count >= period) {
						r.run();
						count = 0;
					}
					counter.setMem(0, count);
				};
			};
		} else {
			return new Periodic(c, period, counter);
		}
	}

	/**
	 * Returns a default {@link HardwareFeatures} instance with no additional state.
	 *
	 * @return Anonymous implementation of {@link HardwareFeatures}
	 */
	static HardwareFeatures getInstance() {
		return new HardwareFeatures() { };
	}
}
