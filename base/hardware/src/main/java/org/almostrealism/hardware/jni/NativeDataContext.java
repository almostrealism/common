/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.hardware.jni;

import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.DataContext;
import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.code.Precision;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.nio.NativeMemoryProvider;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.ctx.HardwareDataContext;
import org.almostrealism.hardware.external.ExternalComputeContext;
import org.almostrealism.io.SystemUtils;

import java.util.List;
import java.util.concurrent.Callable;

/**
 * {@link HardwareDataContext} implementation for native JNI-based hardware acceleration on the CPU.
 *
 * <p>{@link NativeDataContext} is the default data context for Almost Realism's native execution backend.
 * It provides memory management and compute context orchestration for operations that compile to native
 * C code and execute via JNI:</p>
 * <ul>
 *   <li><strong>Memory management:</strong> Creates and manages {@link NativeMemoryProvider} instances</li>
 *   <li><strong>Compute coordination:</strong> Provides {@link NativeComputeContext} for kernel compilation</li>
 *   <li><strong>Precision control:</strong> Configures float/double precision for all operations</li>
 *   <li><strong>Optional delegation:</strong> Can delegate to alternate data contexts (e.g., for CL memory)</li>
 * </ul>
 *
 * <h2>Initialization Pattern</h2>
 *
 * <p>The data context uses lazy initialization via {@link #init()}:</p>
 * <pre>{@code
 * // Create context (not yet initialized)
 * NativeDataContext dataContext = new NativeDataContext(
 *     "native-cpu",
 *     Precision.FP64,
 *     1024L * 1024 * 1024  // 1GB max reservation
 * );
 *
 * // Initialize (creates compiler and memory provider)
 * dataContext.init();
 *
 * // Now ready for use
 * ComputeContext computeContext = dataContext.getComputeContexts().get(0);
 * }</pre>
 *
 * <h2>Memory Management</h2>
 *
 * <p>By default, creates a {@link NativeMemoryProvider} with the specified max reservation:</p>
 * <pre>{@code
 * // Default: uses NativeMemoryProvider
 * NativeDataContext dc = new NativeDataContext("ctx", Precision.FP64, maxBytes);
 * dc.init();
 * MemoryProvider provider = dc.getMemoryProvider();  // NativeMemoryProvider
 *
 * // Custom: inject a different memory provider
 * MetalMemoryProvider metalProvider = new MetalMemoryProvider(...);
 * dc.setMemoryProvider(metalProvider);
 * dc.init();  // Will use metalProvider instead
 * }</pre>
 *
 * <h2>Execution Modes</h2>
 *
 * <p>Supports two execution modes, controlled by {@code AR_HARDWARE_NATIVE_EXECUTION}:</p>
 *
 * <h3>1. Native JNI Mode (default)</h3>
 * <pre>
 * AR_HARDWARE_NATIVE_EXECUTION=native (or unset)
 * Creates: NativeComputeContext
 * Execution: Compiled C code loaded via JNI and executed in-process
 * </pre>
 *
 * <h3>2. External Process Mode</h3>
 * <pre>
 * AR_HARDWARE_NATIVE_EXECUTION=external
 * Creates: ExternalComputeContext
 * Execution: Compiled C code launched as separate process, IPC via files
 * </pre>
 *
 * <p>Example:</p>
 * <pre>{@code
 * // Set environment variable before creating context
 * System.setProperty("AR_HARDWARE_NATIVE_EXECUTION", "external");
 *
 * NativeDataContext dc = new NativeDataContext("external-ctx", Precision.FP32, maxBytes);
 * dc.init();
 * // Uses ExternalComputeContext instead of NativeComputeContext
 * }</pre>
 *
 * <h2>OpenCL Memory Compatibility</h2>
 *
 * <p>The {@code clMemory} flag enables compatibility with OpenCL memory buffers:</p>
 * <pre>{@code
 * NativeDataContext dc = new NativeDataContext(
 *     "cl-compatible",
 *     Precision.FP32,
 *     maxBytes,
 *     true  // clMemory = true
 * );
 * // NativeCompiler will generate CL-compatible memory access patterns
 * }</pre>
 *
 * <h2>Delegation Pattern</h2>
 *
 * <p>Can delegate {@link #getMemoryProvider(int)} calls to another data context:</p>
 * <pre>{@code
 * NativeDataContext primary = new NativeDataContext(...);
 * OpenCLDataContext clContext = new OpenCLDataContext(...);
 *
 * // Delegate memory provider selection to CL context
 * primary.setDelegate(clContext);
 *
 * // Now getMemoryProvider(size) uses clContext's logic
 * MemoryProvider provider = primary.getMemoryProvider(1024);
 * }</pre>
 *
 * <h2>Integration with Hardware</h2>
 *
 * <p>When {@code AR_HARDWARE_DRIVER} includes {@code native} (or is left unset, since native
 * is included in the default backend selection), {@link Hardware} creates this data context:</p>
 * <pre>{@code
 * // In Hardware.init():
 * NativeDataContext dataContext = new NativeDataContext(
 *     "native",
 *     Precision.FP64,
 *     HardwareOperator.getMaximumReservation()
 * );
 * dataContext.init();
 * }</pre>
 *
 * <h2>Precision Configuration</h2>
 *
 * <p>The precision affects:</p>
 * <ul>
 *   <li><strong>Code generation:</strong> C types (float vs double)</li>
 *   <li><strong>Memory layout:</strong> Bytes per element (4 vs 8)</li>
 *   <li><strong>Max reservation:</strong> Total bytes = maxElements * precision.bytes()</li>
 * </ul>
 *
 * <h2>Lifecycle</h2>
 *
 * <p>{@link #destroy()} cleans up the memory provider (if not externally provided) and
 * should be called when shutting down:</p>
 * <pre>{@code
 * NativeDataContext dc = new NativeDataContext(...);
 * dc.init();
 * try {
 *     // Use data context
 * } finally {
 *     dc.destroy();  // Frees memory provider
 * }
 * }</pre>
 *
 * <h2>Thread Safety</h2>
 *
 * <p>Safe for concurrent use after initialization. Multiple threads can request compute contexts
 * and memory providers without additional synchronization.</p>
 *
 * @see HardwareDataContext
 * @see NativeComputeContext
 * @see NativeMemoryProvider
 * @see NativeCompiler
 */
public class NativeDataContext extends HardwareDataContext {
	/** If true, use the external execution backend instead of the JNI-based one. Controlled by {@code AR_HARDWARE_NATIVE_EXECUTION=external}. */
	private static boolean external = SystemUtils.getProperty("AR_HARDWARE_NATIVE_EXECUTION", "").equalsIgnoreCase("external");

	/** True if using the external execution backend; false for JNI-based execution. */
	private final boolean isExternal;
	/** True if CL (OpenCL) memory management is enabled; controls inclusion of the OpenCL header during compilation. */
	private final boolean isClMemory;

	/** The native compiler used to generate and compile C kernel code. */
	private NativeCompiler compiler;
	/** Optional delegate data context used to satisfy memory provider requests that this context cannot handle. */
	private DataContext<MemoryData> delegate;
	/** The primary memory provider for this context. */
	private MemoryProvider<? extends Memory> ram;
	/** True if a custom memory provider was set via {@link #setMemoryProvider}. */
	private boolean providedRam = false;
	/** If true, the default native provider allocates NIO direct buffers; if false, JNI malloc blocks. */
	private final boolean direct;

	/** Numeric precision for generated kernel code and memory allocation sizes. */
	private Precision precision;
	/** The compute context providing kernel compilation and execution for this data context. */
	private ComputeContext<MemoryData> context;

	/** Serializes context creation in {@link #getComputeContexts()} against {@link #destroy()}. */
	private final Object contextLock = new Object();

	/**
	 * Creates a native data context for JNI-based CPU execution.
	 *
	 * @param name Display name for this context
	 * @param precision Numeric precision for generated kernels
	 * @param maxReservation Maximum number of elements that may be allocated
	 */
	public NativeDataContext(String name, Precision precision, long maxReservation) {
		this(name, precision, maxReservation, false, true);
	}

	/**
	 * Creates a native data context with optional OpenCL memory support.
	 *
	 * @param name Display name for this context
	 * @param precision Numeric precision for generated kernels
	 * @param maxReservation Maximum number of elements that may be allocated
	 * @param clMemory If true, the OpenCL header is included in generated C source files
	 */
	public NativeDataContext(String name, Precision precision, long maxReservation, boolean clMemory) {
		this(name, precision, maxReservation, clMemory, true);
	}

	/**
	 * Creates a native data context with explicit OpenCL-memory and allocation-mode settings.
	 *
	 * <p>When {@code direct} is {@code false}, the context's memory provider copies between Java arrays
	 * and native memory through the per-class, precision-dependent JNI operations
	 * {@link org.almostrealism.nio.NativeRead}/{@link org.almostrealism.nio.NativeWrite}. Those bind once
	 * per JVM, so standing up a second calloc context at a different {@link Precision} in the same JVM
	 * cannot reuse the first precision's native code: the second precision's first array copy fails fast
	 * with a {@link org.almostrealism.hardware.HardwareException} rather than overrunning its buffers.</p>
	 *
	 * @param name Display name for this context
	 * @param precision Numeric precision for generated kernels
	 * @param maxReservation Maximum number of elements that may be allocated
	 * @param clMemory If true, the OpenCL header is included in generated C source files
	 * @param direct If true, the default native provider allocates NIO direct buffers rather than JNI malloc
	 */
	public NativeDataContext(String name, Precision precision, long maxReservation,
							 boolean clMemory, boolean direct) {
		super(name, maxReservation);
		this.precision = precision;
		this.isExternal = external;
		this.isClMemory = clMemory;
		this.direct = direct;
	}

	@Override
	public void init() {
		if (context != null) return;
		compiler = NativeCompiler.factory(getPrecision(), isClMemory).construct();

		context = isExternal ? new ExternalComputeContext(this, compiler) : new NativeComputeContext(this, compiler);
		log("Hardware[" + getName() + "]: Using the CPU for kernels");
	}

	@Override
	public Precision getPrecision() { return precision; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also claims {@link ComputeRequirement#JNI} and {@link ComputeRequirement#C}, the
	 * backend this context is, and {@link ComputeRequirement#EXTERNAL} when its compute context
	 * executes in an external process.</p>
	 */
	@Override
	public boolean supports(ComputeRequirement requirement) {
		if (requirement == ComputeRequirement.EXTERNAL) {
			return getComputeContext() instanceof ExternalComputeContext;
		}

		return requirement == ComputeRequirement.JNI || requirement == ComputeRequirement.C
				|| super.supports(requirement);
	}

	public NativeCompiler getNativeCompiler() { return compiler; }

	/**
	 * Sets an optional delegate data context used for memory provider lookups.
	 *
	 * <p>When set, {@link #getMemoryProvider(int)} delegates to the alternate context for
	 * allocations the native context cannot satisfy (e.g., CL memory).</p>
	 *
	 * @param ctx The delegate {@link DataContext} to use for delegated memory requests
	 */
	public void setDelegate(DataContext<MemoryData> ctx) {
		this.delegate = ctx;
	}

	/**
	 * Replaces the default memory provider with a custom one.
	 *
	 * <p>The replacement provider must use the same element size (byte width) as this context's precision.
	 * After calling this, memory allocation uses the provided {@code ram}.</p>
	 *
	 * @param ram Custom {@link MemoryProvider} to use for memory allocation
	 * @throws UnsupportedOperationException if the provider's element size does not match this context's precision
	 */
	public void setMemoryProvider(MemoryProvider<? extends Memory> ram) {
		if (getPrecision().bytes() != ram.getNumberSize()) {
			throw new UnsupportedOperationException();
		}

		this.ram = ram;
		providedRam = true;
	}

	@Override
	public List<MemoryProvider<? extends Memory>> getMemoryProviders() {
		return List.of(getMemoryProvider());
	}

	/**
	 * Returns this context's memory provider, creating the default native provider on first use.
	 *
	 * <p>The default is created lazily rather than in {@link #init()} so that a provider supplied by
	 * {@link #setMemoryProvider} (for example the shared-memory bridge, when NIO memory is enabled) is
	 * used without this context first building — and immediately discarding — a provider of its own.</p>
	 *
	 * <p>Synchronized on {@link #contextLock}, shared with {@link #getComputeContexts()} and
	 * {@link #destroy()}, and fails fast once this context has been destroyed instead of lazily
	 * constructing a provider against a compiler that teardown has already invalidated.</p>
	 *
	 * @return the memory provider for this context
	 * @throws IllegalStateException if this data context has already been destroyed
	 */
	public MemoryProvider<? extends Memory> getMemoryProvider() {
		synchronized (contextLock) {
			if (isDestroyed()) {
				throw new IllegalStateException("Cannot use " + getName() +
						" because the data context has been destroyed");
			}

			if (ram == null) {
				ram = new NativeMemoryProvider(getPrecision(),
						getMaxReservation() * getPrecision().bytes(), false, compiler, direct);
			}

			return ram;
		}
	}

	@Override
	public MemoryProvider<? extends Memory> getMemoryProvider(int size) {
		return delegate == null ? getMemoryProvider() : delegate.getMemoryProvider(size);
	}

	@Override
	public MemoryProvider<? extends Memory> getKernelMemoryProvider() { return getMemoryProvider(); }

	@Override
	public List<ComputeContext<MemoryData>> getComputeContexts() {
		synchronized (contextLock) {
			if (isDestroyed()) {
				throw new IllegalStateException("Cannot create a compute context for " +
						getName() + " because the data context has been destroyed");
			}

			if (context == null) {
				if (Hardware.enableVerbose) log("No explicit ComputeContext for " + Thread.currentThread().getName());
				context = new NativeComputeContext(this, getNativeCompiler());
			}

			return List.of(context);
		}
	}

	/**
	 * Returns the compute context through which work on the given memory should be performed.
	 *
	 * <p>When shared memory is enabled this context allocates from the
	 * {@link DataContext#getHostAccessibleMemoryProvider() host-accessible provider} of its
	 * {@link #setDelegate delegate}, so memory from that provider belongs to the delegate's device
	 * as much as to the host. The delegate's compute context is returned for it: it can order a
	 * copy after pending device work on its own queue, where this context could only wait for that
	 * work on the host. Any other memory is operated on by this context.</p>
	 *
	 * @param memory memory managed by this context
	 * @return the delegate's compute context for memory shared with it, otherwise this context's
	 */
	@Override
	public ComputeContext<MemoryData> getComputeContext(Memory memory) {
		if (delegate != null && memory != null && memory.getProvider() != null &&
				!delegate.getComputeContexts().isEmpty() &&
				memory.getProvider() == delegate.getHostAccessibleMemoryProvider()) {
			return delegate.getComputeContext(memory);
		}

		return getComputeContext();
	}

	@Override
	public <T> T deviceMemory(Callable<T> exec) {
		try {
			return exec.call();
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	/**
	 * Executes a callable within the compute context, re-throwing any exceptions as unchecked.
	 *
	 * @param <T> The return type of the callable
	 * @param exec The callable to execute
	 * @param expectations Compute requirements (currently unused)
	 * @return The value returned by {@code exec}
	 * @throws RuntimeException if execution fails
	 */
	@Override
	public <T> T computeContext(Callable<T> exec, ComputeRequirement... expectations) {
		try {
			return exec.call();
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public void destroy() {
		synchronized (contextLock) {
			super.destroy();

			if (context != null) {
				context.destroy();
				context = null;
			}
		}

		if (!providedRam && ram != null) ram.destroy();
	}
}
