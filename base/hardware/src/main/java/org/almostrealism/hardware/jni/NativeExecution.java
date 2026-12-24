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

package org.almostrealism.hardware.jni;

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.concurrent.DefaultLatchSemaphore;
import io.almostrealism.concurrent.OperationSemaphore;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.kernel.KernelPreferences;
import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareOperator;
import org.almostrealism.hardware.HostKernelExecution;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.io.TimingMetric;

import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * Execution wrapper for {@link NativeInstructionSet} that manages parallel dispatch and synchronization.
 *
 * <p>{@link NativeExecution} extends {@link HostKernelExecution}, which owns the host-thread dispatch
 * shared with the other CPU backends, to provide execution orchestration for compiled native code.
 * Together they handle:</p>
 * <ul>
 *   <li><strong>Parallel dispatch:</strong> Splits work across multiple CPU threads</li>
 *   <li><strong>Argument preparation:</strong> Marshals arguments via {@link #prepareArguments}</li>
 *   <li><strong>Semaphore coordination:</strong> Manages dependencies and completion signaling</li>
 *   <li><strong>Performance tracking:</strong> Records execution duration</li>
 * </ul>
 *
 * <h2>Execution Flow</h2>
 *
 * <p>When {@link #accept(Object[], Semaphore)} is called:</p>
 * <pre>
 * 1. Order after dependency  started by dependsOn.onSettled() if present
 * 2. Prepare arguments       MemoryData[] from Object[]
 * 3. Calculate parallelism   min(workSize, configured parallelism)
 * 4. Submit tasks           p tasks to executor, each runs inst.apply()
 *                           (a single task runs on the coordinating thread instead)
 * 5. Await workers          the coordinator (not the caller) awaits the latch count-down
 * 6. Return semaphore       returned at once, for downstream dependencies
 * </pre>
 *
 * <h2>Usage Pattern</h2>
 *
 * <pre>{@code
 * // Created internally by NativeInstructionSet.get()
 * Execution execution = instructionSet.get("function", 2);
 *
 * // Configure work size
 * execution.setGlobalWorkSize(1000);
 * execution.setGlobalWorkOffset(0);
 *
 * // Execute with arguments
 * PackedCollection input = ...;
 * PackedCollection output = ...;
 * Semaphore result = execution.accept(new Object[] { input, output }, null);
 *
 * // Wait for completion at a host boundary (or pass result to the next operation instead)
 * result.waitFor();
 * }</pre>
 *
 * <h2>Parallel Dispatch</h2>
 *
 * <p>Work is split across multiple threads based on {@link NativeInstructionSet#setParallelism(int)}:</p>
 * <pre>{@code
 * // Parallelism = 8, work size = 1000
 * // -> Submits 8 tasks, each processes portion of 1000 items
 *
 * // Task 0: globalId = 0 + 0, kernelSize = 1000
 * // Task 1: globalId = 0 + 1, kernelSize = 1000
 * // ...
 * // Task 7: globalId = 0 + 7, kernelSize = 1000
 *
 * // Native code uses globalId to determine which subset to process
 * }</pre>
 *
 * <h2>Executor Configuration</h2>
 *
 * <p>Workers run on a shared pool that keeps {@link KernelPreferences#getCpuParallelism()} warm
 * threads &mdash; the number a single dispatch is split across &mdash; but grows past that when
 * every thread is busy, so an independent dispatch is never queued behind a long-running one (see
 * {@link HostKernelExecution} for why that distinction matters):</p>
 * <pre>{@code
 * // Resting size = KernelPreferences.getCpuParallelism(), grows on demand
 * ExecutorService executor = newWorkerPool();
 *
 * // Disable executor (tasks run sequentially)
 * NativeExecution.enableExecutor = false;
 * }</pre>
 *
 * <h2>Semaphore Coordination</h2>
 *
 * <p>{@link DefaultLatchSemaphore} manages task completion:</p>
 * <pre>{@code
 * // Create latch with count = parallelism
 * DefaultLatchSemaphore latch = new DefaultLatchSemaphore(dependsOn, 8);
 *
 * // Each task calls latch.countDown() when done
 * // After 8 countdowns, latch.waitFor() returns
 * }</pre>
 *
 * <h2>Argument Preparation</h2>
 *
 * <p>{@link #prepareArguments(int, Object[])} marshals Java objects to {@link MemoryData}:</p>
 * <pre>{@code
 * Object[] args = { packedCollection, vector, scalar };
 * MemoryData[] prepared = prepareArguments(3, args);
 *
 * // prepared[0] = PackedCollection (MemoryData)
 * // prepared[1] = Vector (MemoryData)
 * // prepared[2] = PackedCollection wrapped as MemoryData
 * }</pre>
 *
 * <h2>Supported Memory</h2>
 *
 * <p>Reports memory providers from the compute context, excluding {@link JVMMemoryProvider}:</p>
 * <pre>{@code
 * List<MemoryProvider> supported = execution.getSupportedMemory();
 * // Returns: [NativeMemoryProvider, MetalMemoryProvider, ...]
 * // Excludes: JVMMemoryProvider (not hardware-accelerated)
 * }</pre>
 *
 * <h2>Error Handling</h2>
 *
 * <p>Exceptions during native execution, and a failure of the dependency, are logged and
 * recorded on the dispatch's latch, whose {@code waitFor()} then rethrows the first of them:</p>
 * <pre>{@code
 * try {
 *     inst.apply(globalId, kernelSize, data);
 * } catch (Exception | Error e) {
 *     latch.fail(e);
 *     warn("Operation " + id + " of " + workSize + " failed", e);
 * } finally {
 *     latch.countDown();  // Ensure latch progresses
 * }
 * }</pre>
 *
 * <h2>Performance Tracking</h2>
 *
 * <p>Execution duration is recorded via {@link HardwareOperator#recordDuration(OperationSemaphore, Runnable)}:</p>
 * <pre>{@code
 * recordDuration(latch, () -> {
 *     // Submit tasks...
 *     latch.awaitCountDown();
 * });
 * // Duration includes submission + execution + wait
 * }</pre>
 *
 * <h2>Limitations</h2>
 *
 * <ul>
 *   <li><strong>Work size:</strong> Must be &lt;= Integer.MAX_VALUE</li>
 *   <li><strong>Work offset:</strong> Must be 0 if parallelism > 1</li>
 *   <li><strong>Blocking:</strong> Only when {@link HostKernelExecution#enableExecutor} is false; otherwise
 *       {@link #accept(Object[], Semaphore)} returns without waiting for the dispatch</li>
 * </ul>
 *
 * @see HostKernelExecution
 * @see NativeInstructionSet
 * @see DefaultLatchSemaphore
 */
public class NativeExecution extends HostKernelExecution {
	/** Metric tracking dimension mask computation time for JNI kernel invocations. */
	public static TimingMetric dimMaskMetric = Hardware.console.timing("dimMask");

	/** The native instruction set providing access to the compiled JNI function. */
	private NativeInstructionSet inst;
	/** Number of {@link io.almostrealism.code.MemoryData} arguments expected by the native function. */
	private int argCount;

	/**
	 * Memoized result of {@link #getSupportedMemory()}. The compute context's memory providers are
	 * fixed for the life of this operator, so the filtered list is computed once and reused rather
	 * than reallocated on every dispatch (this operator is reused across many dispatches, and the
	 * list is resolved on each one during argument preparation).
	 */
	private volatile List<MemoryProvider<? extends Memory>> supportedMemory;

	/**
	 * Creates a native execution operator backed by a compiled JNI instruction set.
	 *
	 * @param inst The {@link NativeInstructionSet} providing the compiled native function
	 * @param argCount Number of memory arguments expected by the native function
	 */
	protected NativeExecution(NativeInstructionSet inst, int argCount) {
		this.inst = inst;
		this.argCount = argCount;
	}

	@Override
	protected String getHardwareName() { return "JNI"; }

	@Override
	public String getName() { return inst.getFunctionName() + "(execution " + getId() + ")"; }

	@Override
	public OperationMetadata getMetadata() { return inst.getMetadata(); }

	@Override
	public boolean isGPU() {
		return !inst.getComputeContext().isCPU();
	}

	@Override
	protected int getArgCount() { return argCount; }

	/** {@inheritDoc} The parallelism the native function was compiled for. */
	@Override
	protected int getParallelism() { return inst.getParallelism(); }

	/** {@inheritDoc} Calls the compiled native function once, which loops over its indices. */
	@Override
	protected void apply(long globalId, long workSize, MemoryData[] data) {
		inst.apply(globalId, workSize, data);
	}

	@Override
	public List<MemoryProvider<? extends Memory>> getSupportedMemory() {
		List<MemoryProvider<? extends Memory>> supported = supportedMemory;
		if (supported != null) return supported;

		supported = inst.getComputeContext().getDataContext().getMemoryProviders()
				.stream().filter(Predicate.not(JVMMemoryProvider.class::isInstance))
				.collect(Collectors.toUnmodifiableList());
		supportedMemory = supported;
		return supported;
	}
}
