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

package org.almostrealism.hardware.metal;

import io.almostrealism.code.Accessibility;
import io.almostrealism.code.InstructionSet;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.lang.ScopeEncoder;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * {@link io.almostrealism.code.ComputeContext} for Apple Metal shader compilation and execution.
 *
 * <p>Compiles {@link Scope} to Metal Shading Language (MSL), creates {@link MTLComputePipelineState},
 * and executes kernels on Metal GPU.</p>
 *
 * <h2>Metal Shading Language Generation</h2>
 *
 * <pre>{@code
 * MetalComputeContext context = ...;
 * Scope<Matrix> scope = operation.getScope(context);
 *
 * // Generates MSL code:
 * // #include <metal_stdlib>
 * // kernel void matmul(...) { ... }
 *
 * MetalOperatorMap instructions = (MetalOperatorMap) context.deliver(scope);
 * }</pre>
 *
 * <h2>Command Queue Management</h2>
 *
 * <pre>{@code
 * MTLCommandQueue queue = context.getQueue();         // Main queue
 * MTLCommandQueue fast = context.getFastQueue();      // Fast queue (if enabled)
 * }</pre>
 *
 * @see MetalDataContext
 * @see MetalOperator
 * @see MTLDevice
 */
public class MetalComputeContext extends AbstractComputeContext implements ConsoleFeatures {
	/**
	 * Enables creation of a second "fast" command queue for parallel execution.
	 */
	public static boolean enableFastQueue = false;

	/** Requester metadata identifying copies queued by {@link #copy(MemoryData, MemoryData, Semaphore)}. */
	private static final OperationMetadata COPY =
			new OperationMetadata("mtlCopy", "Metal buffer copy");

	/**
	 * Names of the copy kernels {@link #copy(MemoryData, MemoryData, Semaphore)} dispatches, indexed
	 * by the base-2 logarithm of the number of bytes each thread copies.
	 */
	private static final String[] COPY_KERNEL_NAMES = {"copy8", "copy16", "copy32"};

	/** Metal types of the units each copy kernel copies, indexed as {@link #COPY_KERNEL_NAMES}. */
	private static final String[] COPY_KERNEL_TYPES = {"uchar", "ushort", "uint"};

	/**
	 * Standard Metal Shading Language includes prepended to every compiled kernel.
	 *
	 * <p>Kernels are compiled with fast math (see {@code MTL.cpp}), under which the plain
	 * {@code metal::tanh} evaluates through an exponential that overflows for arguments beyond
	 * roughly 44 in magnitude, returning NaN where the true value is &plusmn;1. The precise variant
	 * is selected for {@code tanh} so that saturating activations stay finite for every input,
	 * matching the native backends.</p>
	 *
	 * <p>{@code atan2} is made precise for the same reason: the fast-math variant returns NaN for
	 * {@code atan2(0, 0)}, whose value is defined as zero in C and Java and on the native backends.
	 * That input is routine rather than exotic &mdash; the phase of an exactly-zero spectral bin, as
	 * in any silent STFT frame &mdash; and a single NaN phase poisons every computation that
	 * accumulates it.</p>
	 *
	 * <p>Only these two need this treatment. The other fast-math functions above overflow to
	 * &plusmn;infinity or NaN only where the true function itself diverges &mdash; {@code exp} of a
	 * large argument, {@code log} of zero, {@code pow}/{@code tan} at their singularities &mdash; so
	 * their fast-math edge results already agree with the mathematical limit and never turn a
	 * finite true value into NaN. {@code tanh} and {@code atan2} are the functions here whose true
	 * value is finite everywhere yet whose fast-math implementation can produce NaN, which is why
	 * they alone are made precise.</p>
	 *
	 * <p>Fast math also lets the compiler reassociate floating-point sums, which undoes the order of
	 * operations the expression tree chose. A finite-difference stencil such as
	 * {@code ((f[i+1] - f[i]) - (f[i] - f[i-1]))} subtracts neighbouring values first so that the
	 * small variation of a field offset by a large constant survives single precision; reassociated
	 * into {@code (f[i+1] + f[i-1]) - 2 f[i]} it rounds at the magnitude of the field instead, and
	 * which form a kernel gets then depends on incidental details of its source, such as the order in
	 * which its index variables are declared. {@code #pragma clang fp reassociate(off)} keeps the
	 * arithmetic in the order the expression tree wrote it, while the other fast-math relaxations
	 * stay in effect. It applies to every kernel, and its effect on the speed of reductions and matrix
	 * products, which the compiler may no longer reorder, has not been measured.</p>
	 *
	 * <p>Fast math also makes {@code pow} inexact where an exact result is expected: it returned
	 * {@code 0.49999994} for {@code pow(2, -1)}, and even the precise {@code pow} is specified only
	 * to within several units in the last place. A power whose base is a constant power of two is
	 * therefore never rendered through {@code pow}; it is an {@code ldexp} by the integer part of
	 * its exponent, which is exact, of an {@code exp2} of the fractional part (see
	 * {@link io.almostrealism.expression.PowerOfTwo}).</p>
	 */
	private static String includes = "#include <metal_stdlib>\n" +
									"using metal::min;\n" +
									"using metal::max;\n" +
									"using metal::fmod;\n" +
									"using metal::floor;\n" +
									"using metal::ceil;\n" +
									"using metal::abs;\n" +
									"using metal::pow;\n" +
									"using metal::exp;\n" +
									"using metal::exp2;\n" +
									"using metal::ldexp;\n" +
									"using metal::log;\n" +
									"using metal::sin;\n" +
									"using metal::cos;\n" +
									"using metal::acos;\n" +
									"using metal::tan;\n" +
									// Only atan2 and tanh; see the field javadoc for why the others stay fast-math.
									"using metal::precise::atan2;\n" +
									"using metal::precise::tanh;\n" +
									// Keeps the expression tree's order of operations; see the field javadoc.
									"#pragma clang fp reassociate(off)\n";

	/**
	 * Selects safe floating-point math for the rest of the source, overriding the fast math
	 * kernels are otherwise compiled with (see {@code MTL.cpp}).
	 *
	 * <p>Fast math lets the compiler assume every value is finite, so it folds an infinite or
	 * not-a-number literal into an arbitrary value (every element read {@code 0.0}), whatever
	 * spelling the literal has. A program that {@link Scope#containsNonFiniteLiteral() contains
	 * one} is therefore compiled with this pragma, so the literal keeps its IEEE-754 value.
	 * Every other kernel keeps fast math.</p>
	 *
	 * <p>The Metal compiler of the current macOS release honors this pragma:
	 * {@code NonFiniteKernelConstantTest} passes on the Metal backend with it, and its infinity
	 * and not-a-number cases read {@code 0.0} without it, so that test is the check that a
	 * compiler still honors it. The oldest compiler that does is not established. One that does
	 * not recognize the pragma may ignore it with only a warning, so disabling fast math through
	 * the compile options of the library-creation call in {@code MTL.cpp} would not depend on
	 * pragma support.</p>
	 */
	private static final String SAFE_MATH_PRAGMA = "#pragma METAL fp math_mode(safe)\n";

	/** The primary Metal device used for kernel compilation and execution. */
	private MTLDevice mainDevice;
	/** The main command queue for serialized GPU command submission. */
	private MTLCommandQueue queue;
	/** An optional second command queue for parallel ("fast") execution when {@link #enableFastQueue} is true. */
	private MTLCommandQueue fastQueue;

	/** Runner that serializes Metal command submission and manages pre-allocated argument buffers. */
	private MetalCommandRunner runner;

	/** Compiled instruction sets, keyed by scope name, so that a context destroy can release them. */
	private Map<String, MetalOperatorMap> instructionSets;

	/** Guards compilation of the copy kernels, separately from {@link #deliver(Scope)}. */
	private final Object copyKernelLock = new Object();

	/** Compiled programs of the copy kernels, indexed as {@link #COPY_KERNEL_NAMES}; null until first use. */
	private final MetalProgram[] copyPrograms = new MetalProgram[COPY_KERNEL_NAMES.length];

	/** Pipeline states of the copy kernels, indexed as {@link #COPY_KERNEL_NAMES}; null until first use. */
	private final MTLComputePipelineState[] copyKernels = new MTLComputePipelineState[COPY_KERNEL_NAMES.length];

	/**
	 * Creates a Metal compute context for the specified data context.
	 *
	 * @param dc The {@link MetalDataContext} providing device and memory access
	 */
	public MetalComputeContext(MetalDataContext dc) {
		super(dc);
		this.instructionSets = new HashMap<>();
	}

	/**
	 * Initializes the compute context with the Metal device and command queues.
	 *
	 * <p>Creates the main command queue and optionally a fast queue if
	 * {@link #enableFastQueue} is enabled. Initializes the {@link MetalCommandRunner}.</p>
	 *
	 * @param mainDevice The {@link MTLDevice} to use for computation
	 */
	protected void init(MTLDevice mainDevice) {
		if (queue != null) return;

		this.mainDevice = mainDevice;

		if (Hardware.enableVerbose) {
			log("Hardware[" + getDataContext().getName() + "]: Max Threadgroup Size (" +
					mainDevice.maxThreadgroupWidth() + ", " +
					mainDevice.maxThreadgroupHeight() + ", " +
					mainDevice.maxThreadgroupDepth() + ")");
		}

		queue = mainDevice.newCommandQueue();
		if (Hardware.enableVerbose) log("Hardware[" + getDataContext().getName() + "]: Metal command queue initialized");

		if (enableFastQueue) {
			fastQueue = mainDevice.newCommandQueue();
			if (Hardware.enableVerbose)
				log("Hardware[" + getDataContext().getName() + "]: Metal fast command queue initialized");
		}

		this.runner = new MetalCommandRunner(queue);
	}

	/**
	 * Returns the language operations for generating Metal Shading Language code.
	 *
	 * @return {@link MetalLanguageOperations} configured for the context's precision
	 */
	@Override
	public LanguageOperations getLanguage() {
		return new MetalLanguageOperations(getDataContext().getPrecision());
	}

	/**
	 * Compiles a {@link Scope} into Metal Shading Language and creates executable instruction set.
	 *
	 * <p>Generates MSL code with standard Metal includes, encodes the scope using
	 * {@link MetalPrintWriter}, and creates a {@link MetalOperatorMap} for execution.
	 * Caches compiled instruction sets by scope name.</p>
	 *
	 * @param scope The computation scope to compile
	 * @return {@link MetalOperatorMap} containing compiled Metal operators
	 */
	@Override
	public synchronized InstructionSet deliver(Scope scope) {
		String key = scope.getName();

		if (instructionSets.containsKey(key)) {
			warn("Recompiling instruction set " + key);
			instructionSets.get(key).destroy();
		}

		int lanes = scope.getLaneCount();
		if (lanes != 1 && lanes != getLaneCount()) {
			throw new IllegalArgumentException(scope.getName() + " assigns " + lanes +
					" lanes to each work item, but the SIMD groups of this device have " + getLaneCount());
		}

		long start = System.nanoTime();
		StringBuilder buf = new StringBuilder();

		try {
			if (scope.containsNonFiniteLiteral()) buf.append(SAFE_MATH_PRAGMA);
			buf.append(includes);
			buf.append("\n");

			ScopeEncoder enc = new ScopeEncoder(pw -> new MetalPrintWriter(pw, scope.getName(),
					getDataContext().getPrecision(), lanes), Accessibility.EXTERNAL);
			buf.append(enc.apply(scope));

			MetalOperatorMap instSet = new MetalOperatorMap(this, scope.getMetadata(), scope.getName(),
					buf.toString(), lanes);
			instructionSets.put(key, instSet);
			return instSet;
		} finally {
			recordCompilation(scope, buf::toString, System.nanoTime() - start);
		}
	}

	/**
	 * Checks if this context runs on CPU.
	 *
	 * @return Always false (Metal is GPU-only)
	 */
	@Override
	public boolean isCPU() { return false; }

	/**
	 * Returns the SIMD group width of the device: the threads that execute together and can sum
	 * a value across themselves, and therefore the lanes a kernel can assign to each work item.
	 * It is the {@link MTLComputePipelineState#threadExecutionWidth() execution width} of this
	 * context's copy kernel, which is compiled on first use; the execution width is a property
	 * of the device, the same for every kernel. A program compiled with this many lanes refuses a
	 * pipeline whose execution width differs (see {@link MetalProgram#newComputePipelineState()}).
	 *
	 * @return the SIMD group width of the device
	 */
	@Override
	public int getLaneCount() {
		return copyKernel(0).threadExecutionWidth();
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>A Metal kernel may declare at most {@link MetalOperator#MAX_ARGUMENTS} arguments, which is
	 * what remains of the buffer argument table once {@link MetalOperator} has bound the offsets and
	 * sizes of the arguments after the last of them.</p>
	 *
	 * @return {@link MetalOperator#MAX_ARGUMENTS}
	 */
	@Override
	public OptionalInt getArgumentLimit() {
		return OptionalInt.of(MetalOperator.MAX_ARGUMENTS);
	}

	/**
	 * Copies all of {@code source} into {@code destination} by queuing a copy onto the command buffer
	 * (via the {@link MetalCommandRunner}), so the copy batches with the surrounding kernel dispatches,
	 * and returns its completion semaphore.
	 *
	 * <p>The copy is encoded as a compute dispatch of a copy kernel (see {@link #copyCommand}), not as
	 * a blit. Copies are queued between kernel dispatches — argument preparation copies in before a
	 * kernel and copies out after it — and every switch between a compute and a blit encoder within a
	 * command buffer costs the GPU tens of microseconds, several times what a small kernel itself
	 * costs. A copy kernel keeps the whole command buffer on compute encoders.</p>
	 *
	 * <p>{@code dependsOn} is honored by the {@link MetalCommandRunner}: a dependency produced by
	 * this context's runner orders the copy after it on the GPU (Metal's in-buffer hazard tracking
	 * covers a dependency still in the open buffer), and a foreign dependency is bridged through a
	 * host-signaled event without blocking (see {@link MetalCommandRunner#submit}). When either
	 * side is not Metal memory there is nothing to queue, so the
	 * {@link AbstractComputeContext#copy(MemoryData, MemoryData, Semaphore) inherited} direct
	 * {@code setMem} copy is used.</p>
	 *
	 * @param source      the memory region to copy from
	 * @param destination the memory region to copy into, which must not overlap {@code source}
	 * @param dependsOn   the completion this copy must be ordered after, or {@code null}
	 * @return the copy's completion semaphore, or {@code null} for the direct-copy fallback
	 */
	@Override
	public Semaphore copy(MemoryData source, MemoryData destination, Semaphore dependsOn) {
		if (source.getMem() instanceof MetalMemory && destination.getMem() instanceof MetalMemory) {
			MetalMemory src = (MetalMemory) source.getMem();
			MetalMemory dst = (MetalMemory) destination.getMem();
			long elementSize = src.getProvider().getNumberSize();
			long sourceOffset = source.getOffset() * elementSize;
			long destinationOffset = destination.getOffset() * elementSize;
			long size = source.getMemLength() * elementSize;

			return runner.submit(COPY,
					copyCommand(src.getMem(), sourceOffset, dst.getMem(), destinationOffset, size),
					dependsOn, null);
		}

		return super.copy(source, destination, dependsOn);
	}

	/**
	 * Returns a command that copies {@code size} bytes from {@code source} to {@code destination}
	 * with a copy kernel, each thread copying the widest unit (four, two or one bytes) that both
	 * offsets and the size are multiples of. The regions must not overlap.
	 *
	 * <p>The kernel addresses units with 32-bit indices, so a copy reaching beyond what they can
	 * address is encoded as a blit instead. A copy of nothing encodes nothing.</p>
	 *
	 * @param source            the buffer to copy from
	 * @param sourceOffset      byte offset within {@code source}
	 * @param destination       the buffer to copy into
	 * @param destinationOffset byte offset within {@code destination}
	 * @param size              number of bytes to copy
	 * @return the command encoding the copy, to be submitted to this context's
	 *         {@link #getCommandRunner() command runner}
	 */
	public MetalCommand copyCommand(MTLBuffer source, long sourceOffset,
									MTLBuffer destination, long destinationOffset, long size) {
		int unitShift = Math.min(COPY_KERNEL_NAMES.length - 1,
				Long.numberOfTrailingZeros(sourceOffset | destinationOffset | size));
		long units = size >> unitShift;
		long sourceUnit = sourceOffset >> unitShift;
		long destinationUnit = destinationOffset >> unitShift;

		if (Math.max(sourceUnit, destinationUnit) + units > Integer.MAX_VALUE) {
			return cmdBuf -> cmdBuf.blitCopy(source, sourceOffset, destination, destinationOffset, size);
		}

		if (units == 0) {
			return cmdBuf -> { };
		}

		MTLComputePipelineState kernel = copyKernel(unitShift);
		int[] offsets = {(int) destinationUnit, (int) sourceUnit};
		int groupWidth = (int) Math.min(units, kernel.maxTotalThreadsPerThreadgroup());

		return cmdBuf -> {
			MTLComputeCommandEncoder encoder = cmdBuf.encoder();
			encoder.setComputePipelineState(kernel);
			encoder.setBuffer(0, destination);
			encoder.setBuffer(1, source);
			encoder.setBytes(2, offsets);
			encoder.dispatchThreads(groupWidth, 1, 1, (int) units, 1, 1);
			encoder.endEncoding();
		};
	}

	/**
	 * Returns the pipeline state of the copy kernel for the given unit width, compiling it on
	 * first use.
	 *
	 * @param unitShift base-2 logarithm of the number of bytes each thread copies
	 * @return the copy kernel's pipeline state
	 */
	private MTLComputePipelineState copyKernel(int unitShift) {
		synchronized (copyKernelLock) {
			if (copyKernels[unitShift] == null) {
				MetalProgram program = new MetalProgram(this, COPY,
						COPY_KERNEL_NAMES[unitShift], copyKernelSource(unitShift));
				program.compile();
				copyPrograms[unitShift] = program;
				copyKernels[unitShift] = program.newComputePipelineState();
			}

			return copyKernels[unitShift];
		}
	}

	/**
	 * Returns the Metal source of the copy kernel for the given unit width, containing only that
	 * kernel so each width compiles nothing else. Each thread copies one unit from the source buffer
	 * (index 1) to the destination buffer (index 0), at the destination and source unit offsets
	 * bound at index 2.
	 *
	 * @param unitShift base-2 logarithm of the number of bytes each thread copies
	 * @return the kernel source, whose entry point is {@code COPY_KERNEL_NAMES[unitShift]}
	 */
	private static String copyKernelSource(int unitShift) {
		String type = COPY_KERNEL_TYPES[unitShift];
		return "#include <metal_stdlib>\n" +
				"[[kernel]] void " + COPY_KERNEL_NAMES[unitShift] +
				"(device " + type + " *destination [[buffer(0)]], " +
				"device const " + type + " *source [[buffer(1)]], constant uint *offsets [[buffer(2)]], " +
				"uint index [[thread_position_in_grid]]) { " +
				"destination[offsets[0] + index] = source[offsets[1] + index]; }\n";
	}

	/**
	 * Returns the Metal device for this context.
	 *
	 * @return The {@link MTLDevice} instance
	 */
	public MTLDevice getMtlDevice() { return mainDevice; }

	/**
	 * Returns the main Metal command queue.
	 *
	 * @return The primary {@link MTLCommandQueue}
	 */
	public MTLCommandQueue getMtlQueue() { return queue; }

	/**
	 * Returns the command runner for submitting Metal operations.
	 *
	 * @return The {@link MetalCommandRunner} instance
	 */
	public MetalCommandRunner getCommandRunner() { return runner; }

	/**
	 * Removes a destroyed instruction set from the cache.
	 *
	 * <p>The entry is found by identity rather than by its scope name, so that destroying an
	 * instruction set that {@link #deliver(Scope)} has already replaced with a recompilation of the
	 * same scope cannot remove the replacement.</p>
	 *
	 * <p>An instruction set that is no longer cached is ignored. A map reports its release only
	 * after leaving its own monitor, so a concurrent {@link #deliver(Scope)} can find the map
	 * already released and replace its entry before the report arrives here.</p>
	 *
	 * @param instructions the destroyed instruction set
	 */
	protected synchronized void destroyed(MetalOperatorMap instructions) {
		if (instructionSets != null) {
			instructionSets.values().removeIf(cached -> cached == instructions);
		}
	}

	/**
	 * Destroys this compute context and releases all Metal resources.
	 *
	 * <p>The command runner is destroyed first, which commits and waits for every command buffer
	 * still in flight and runs their completion callbacks, so no instruction set is destroyed and
	 * no queue is released while work encoded against them is pending, and the runner's thread does
	 * not outlive the context. Then all cached instruction sets are destroyed, the command queues
	 * released, and internal state cleared &mdash; also when destroying the runner fails, whose
	 * failure is rethrown afterwards. After calling destroy, this context cannot be used.</p>
	 *
	 * <p>The superclass's teardown, which shuts this context's executor down, may run before the
	 * runner drains: shutting the executor down only refuses new tasks, so a task already submitted
	 * to it that settles the foreign work a bridged command buffer waits for still runs, signals the
	 * bridge, and lets the drain complete.</p>
	 *
	 * <p>Destroying a context that is already destroyed does nothing, so no instruction set, copy
	 * kernel or command queue is released twice.</p>
	 */
	@Override
	public synchronized void destroy() {
		if (isDestroyed()) return;

		super.destroy();

		try {
			if (runner != null) runner.destroy();
		} finally {
			releaseResources();
		}
	}

	/**
	 * Destroys the cached instruction sets and copy kernels and releases the command queues. Part of
	 * {@link #destroy()}, after the command runner has drained.
	 */
	private void releaseResources() {
		List<MetalOperatorMap> toDestroy = new ArrayList<>(instructionSets.values());
		this.instructionSets = null;
		toDestroy.forEach(MetalOperatorMap::destroy);

		if (queue != null) queue.release();
		if (fastQueue != null) fastQueue.release();

		queue = null;
		fastQueue = null;

		synchronized (copyKernelLock) {
			for (int i = 0; i < copyKernels.length; i++) {
				if (copyKernels[i] != null) copyKernels[i].release();
				if (copyPrograms[i] != null) copyPrograms[i].destroy();
				copyKernels[i] = null;
				copyPrograms[i] = null;
			}
		}
	}

	/**
	 * Returns the console for logging output.
	 *
	 * @return The {@link Console} instance for hardware logging
	 */
	@Override
	public Console console() { return Hardware.console; }
}
