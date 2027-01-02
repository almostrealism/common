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

package org.almostrealism.hardware.cl;

import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.DataContext;
import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.code.Precision;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.error.Try;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.jni.NativeCompiler;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.hardware.mem.HardwareMemoryProvider;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.SystemUtils;
import org.jocl.CL;
import org.jocl.cl_command_queue;
import org.jocl.cl_context;
import org.jocl.cl_context_properties;
import org.jocl.cl_device_id;
import org.jocl.cl_platform_id;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.Collections;
import java.util.Set;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * {@link DataContext} implementation for OpenCL backend providing CPU/GPU hardware acceleration.
 *
 * <p>{@link CLDataContext} manages the lifecycle of OpenCL devices, contexts, memory providers,
 * and compute contexts for hardware-accelerated computation. It supports:</p>
 * <ul>
 *   <li><strong>Device selection:</strong> CPU or GPU execution</li>
 *   <li><strong>Memory management:</strong> OpenCL device allocation via {@link CLMemoryProvider};
 *       the {@link CLMemoryProvider.Location} values other than {@link CLMemoryProvider.Location#DEVICE}
 *       are deprecated and behave as {@code DEVICE}</li>
 *   <li><strong>Compute contexts:</strong> Thread-local OpenCL or native C compilation</li>
 *   <li><strong>Lazy initialization:</strong> Resources allocated on first use</li>
 * </ul>
 *
 * <h2>Basic Usage</h2>
 *
 * <pre>{@code
 * // Create context for GPU execution
 * CLDataContext context = new CLDataContext(
 *     "GPU",                    // Name
 *     Precision.FP64,          // Ceiling on the precision that may be selected
 *     1024 * 1024 * 1024,      // 1GB max reservation
 *     1024 * 1024,             // off-heap threshold (element count)
 *     CLMemoryProvider.Location.DEVICE
 * );
 *
 * context.init();
 *
 * // Access memory provider
 * MemoryProvider<RAM> memory = context.getMemoryProvider();
 *
 * // Use for computation
 * ComputeContext<MemoryData> compute = context.getComputeContexts().get(0);
 * }</pre>
 *
 * <h2>Device Selection</h2>
 *
 * <p>Automatically selects OpenCL devices (CPU or GPU):</p>
 *
 * <pre>{@code
 * // identifyDevices() finds best available devices:
 * // 1. Main device: CPU (CL_DEVICE_TYPE_CPU) for memory operations
 * // 2. Kernel device: GPU (CL_DEVICE_TYPE_GPU) for compute kernels (optional)
 *
 * if (kernelDevice != null) {
 *     // Dual-queue mode: CPU for memory, GPU for kernels
 * } else {
 *     // Single-queue mode: CPU for both
 * }
 * }</pre>
 *
 * <h2>Memory Provider Strategies</h2>
 *
 * <p>{@link CLMemoryProvider} allocates OpenCL device memory for every buffer regardless of
 * which {@link CLMemoryProvider.Location} is requested. Only {@link CLMemoryProvider.Location#DEVICE}
 * selects device allocation; {@link CLMemoryProvider.Location#HOST},
 * {@link CLMemoryProvider.Location#HEAP}, and {@link CLMemoryProvider.Location#DELEGATE} are
 * retained for source compatibility and now behave as {@code DEVICE} (a warning is logged at
 * construction). See the {@link CLMemoryProvider.Location} javadoc for the full statement.</p>
 *
 * <pre>{@code
 * // DEVICE: Allocate on OpenCL device memory (the only honored value)
 * CLDataContext device = new CLDataContext(
 *     "GPU", Precision.FP64, maxMem, threshold, CLMemoryProvider.Location.DEVICE);
 * }</pre>
 *
 * <h2>Lazy Initialization</h2>
 *
 * <p>Resources are initialized on first access:</p>
 *
 * <pre>{@code
 * CLDataContext context = new CLDataContext(...);
 * context.init();  // Sets up start callback
 *
 * // First access triggers OpenCL initialization
 * Precision p = context.getPrecision();  // Calls start()
 * // -> Identifies devices
 * // -> Creates cl_context
 * // -> Creates command queues
 * // -> Initializes memory providers
 *
 * // Subsequent access reuses initialized resources
 * }</pre>
 *
 * <h2>Compute Context Management</h2>
 *
 * <p>Provides thread-local {@link ComputeContext} instances:</p>
 *
 * <pre>{@code
 * // Get default compute context for current thread
 * List<ComputeContext<MemoryData>> contexts = context.getComputeContexts();
 * ComputeContext<MemoryData> cc = contexts.get(0);
 *
 * // Compile and execute operation
 * Scope<Void> scope = myComputation.getScope(cc);
 * InstructionSet instructions = cc.deliver(scope);
 * }</pre>
 *
 * <h2>Temporary Compute Context</h2>
 *
 * <p>Execute code with specific {@link ComputeRequirement}:</p>
 *
 * <pre>{@code
 * // Temporarily use native C compilation
 * T result = context.computeContext(() -> {
 *     // Code here uses CLNativeComputeContext
 *     return compile(myOperation).evaluate();
 * }, ComputeRequirement.C);
 *
 * // Enable profiling
 * T result = context.computeContext(() -> {
 *     // Profiling enabled for this execution
 *     return operation.evaluate();
 * }, ComputeRequirement.PROFILING);
 * }</pre>
 *
 * <h2>Memory Provider Selection</h2>
 *
 * <p>Selects memory provider based on allocation size:</p>
 *
 * <pre>{@code
 * // Small allocations (< offHeapSize elements) use JVM heap
 * MemoryProvider<?> small = context.getMemoryProvider(1024);
 * // Returns JVMMemoryProvider
 *
 * // Large allocations use CLMemoryProvider
 * MemoryProvider<?> large = context.getMemoryProvider(10 * 1024 * 1024);
 * // Returns CLMemoryProvider
 * }</pre>
 *
 * <h2>Device Memory Scope</h2>
 *
 * <p>Force all allocations to use device memory:</p>
 *
 * <pre>{@code
 * T result = context.deviceMemory(() -> {
 *     // All memory allocations use CLMemoryProvider
 *     // regardless of size
 *     return operation.evaluate();
 * });
 * }</pre>
 *
 * <h2>Device Information</h2>
 *
 * <p>Access device capabilities:</p>
 *
 * <pre>{@code
 * DeviceInfo main = context.getMainDeviceInfo();
 * System.out.println("Cores: " + main.getCores());
 * System.out.println("Clock: " + main.getClockMhz() + " MHz");
 * System.out.println("Global Memory: " + main.getGlobalMem() + " bytes");
 *
 * DeviceInfo kernel = context.getKernelDeviceInfo();
 * // GPU device info (if available)
 * }</pre>
 *
 * <h2>Precision Selection</h2>
 *
 * <p>The device capability selects FP32 for GPU and FP64 for CPU, and the ceiling supplied
 * at construction lowers that further when the rest of the process requires it:</p>
 *
 * <pre>{@code
 * // With kernel device (GPU)
 * precision = Precision.FP32;  // 32-bit floats
 *
 * // Without kernel device (CPU only)
 * precision = Precision.FP64;  // 64-bit doubles
 *
 * // ... but never above the ceiling, so a context constructed with
 * // Precision.FP32 is FP32 even on a CPU-only device
 * }</pre>
 *
 * <p>Because the selected precision determines the element width of this context's
 * {@link CLMemoryProvider}, it must agree with the precision of any other context whose
 * memory is copied to or from this one. {@link org.almostrealism.hardware.Hardware} is
 * responsible for supplying a ceiling that keeps them in agreement.</p>
 *
 * <h2>Lifecycle Management</h2>
 *
 * <pre>{@code
 * CLDataContext context = new CLDataContext(...);
 * context.init();
 *
 * try {
 *     // Use context for computation
 * } finally {
 *     context.destroy();
 *     // -> Destroys all compute contexts
 *     // -> Releases memory providers
 *     // -> Releases OpenCL context
 * }
 * }</pre>
 *
 * @see CLComputeContext
 * @see CLMemoryProvider
 * @see CLMemory
 */
public class CLDataContext implements DataContext<MemoryData>, ConsoleFeatures {
	/**
	 * Enables native C compilation context in addition to OpenCL.
	 * When enabled, creates a {@link CLNativeComputeContext} alongside the standard
	 * OpenCL context. Controlled by the AR_HARDWARE_CL_NATIVE environment variable.
	 */
	public static boolean enableClNative = SystemUtils.isEnabled("AR_HARDWARE_CL_NATIVE").orElse(false);

	/** The name of this data context (e.g., "GPU", "CPU"). */
	private final String name;

	/** The maximum memory reservation in bytes. */
	private final long maxReservation;

	/** The threshold size, in allocation elements, below which allocations use JVM heap. */
	private final int offHeapSize;

	/** The memory allocation strategy; only {@link CLMemoryProvider.Location#DEVICE} is honored. */
	private final CLMemoryProvider.Location location;

	/** The highest floating-point precision this context is permitted to select. */
	private final Precision maximumPrecision;

	/** The floating-point precision (FP32 or FP64). */
	private Precision precision;

	/** The OpenCL platform handle. */
	private cl_platform_id platform;

	/** The OpenCL device type constant (CL_DEVICE_TYPE_CPU or CL_DEVICE_TYPE_GPU). */
	private long deviceType;

	/** The main OpenCL device handle for memory operations. */
	private cl_device_id mainDevice;

	/** Device information for the main CPU device. */
	private DeviceInfo mainDeviceInfo;

	/** Optional GPU device handle for kernel execution. */
	private cl_device_id kernelDevice;

	/** Device information for the kernel GPU device. */
	private DeviceInfo kernelDeviceInfo;

	/** The OpenCL context handle. */
	private cl_context ctx;

	/**
	 * The main OpenCL memory provider for RAM allocations. Typed as {@link HardwareMemoryProvider}
	 * (always a {@link CLMemoryProvider}), not the plain {@link MemoryProvider} interface, so
	 * {@link #destroy()} can register a completion callback via
	 * {@link HardwareMemoryProvider#onFullyReleased(Runnable)} to defer releasing the OpenCL
	 * context this provider's retained blocks point into.
	 */
	private HardwareMemoryProvider<CLMemory> mainRam;

	/** The alternate JVM heap-based memory provider for small allocations. */
	private MemoryProvider<Memory> altRam;

	/** Set once {@link #destroy()} has run; see {@link #isDestroyed()}. */
	private volatile boolean destroyed;

	/**
	 * Serializes context creation and use against {@link #destroy()}, so a compute-context
	 * scope in progress on any thread cannot have its context destroyed underneath it.
	 * {@link #createContext(ComputeRequirement...)} and {@link #computeContext(Callable, ComputeRequirement...)}
	 * hold the read lock for as long as a context they created may still be dispatched
	 * through (shared, so unrelated calls on other threads still run concurrently), and
	 * {@link #whileAlive(String, Supplier)} holds it while a {@link CLComputeContext} compiles;
	 * {@link #destroy()} takes the write lock, which cannot be granted until every such
	 * call has finished, so teardown never runs while a scope is still starting or running.
	 *
	 * <p>A monitor held by work that takes the read lock is acquired after it, never before: new
	 * readers wait behind a waiting {@link #destroy()}, which in turn waits for existing readers,
	 * one of which may be waiting for that monitor.</p>
	 */
	private final ReentrantReadWriteLock lifecycleLock = new ReentrantReadWriteLock();

	/** Optional delegate memory provider retained for source compatibility; {@link CLMemoryProvider.Location#DELEGATE} is no longer honored. */
	private MemoryProvider<? extends RAM> delegateMemory;

	/** Thread-local list of compute contexts for concurrent access. */
	private ThreadLocal<List<ComputeContext<MemoryData>>> computeContexts;

	/** Every compute context created for this data context, on any thread, so all are released with it. */
	private final Set<ComputeContext<MemoryData>> allComputeContexts =
			Collections.newSetFromMap(new ConcurrentHashMap<>());

	/** Thread-local memory provider function for size-based allocation. */
	private ThreadLocal<IntFunction<MemoryProvider<?>>> memoryProvider;

	/**
	 * Lazy initialization callback for OpenCL resources. Volatile so that a thread
	 * observing it become {@code null} (in {@link #ensureStarted()}, after acquiring
	 * {@link #startLock}) also observes every field this callback wrote before
	 * clearing it.
	 */
	private volatile Runnable start;

	/**
	 * Serializes the lazy {@link #start} callback itself, independent of
	 * {@link #lifecycleLock}. {@link #lifecycleLock}'s read side is shared, so without
	 * this, two threads racing in {@link #ensureStarted()} could both pass the
	 * {@code destroyed} check and both invoke {@link #start} concurrently,
	 * double-initializing OpenCL. Always acquired only after {@link #lifecycleLock}'s
	 * read lock (never the other way around), so it introduces no new lock-ordering
	 * cycle with {@link #destroy()}'s write lock.
	 */
	private final Object startLock = new Object();

	/**
	 * Constructs a new CLDataContext with the specified configuration.
	 *
	 * @param name             the name of this data context (e.g., "GPU", "CPU")
	 * @param maximumPrecision the highest precision this context may select; the device
	 *                         capability is used when it is lower, and it is never exceeded
	 * @param maxReservation   the maximum memory reservation in bytes
	 * @param offHeapSize      the threshold size, in allocation elements (the count passed to
	 *                         {@link #getMemoryProvider(int)}), below which allocations use JVM heap
	 * @param location         the memory allocation strategy; only {@link CLMemoryProvider.Location#DEVICE}
	 *                         is honored — the deprecated {@code HOST}, {@code HEAP}, and {@code DELEGATE}
	 *                         values behave as {@code DEVICE}
	 */
	public CLDataContext(String name, Precision maximumPrecision, long maxReservation,
						 int offHeapSize, CLMemoryProvider.Location location) {
		this.name = name;
		this.maximumPrecision = maximumPrecision;
		this.maxReservation = maxReservation;
		this.offHeapSize = offHeapSize;
		this.location = location;
		this.computeContexts = ThreadLocal.withInitial(ArrayList::new);
		this.memoryProvider = new ThreadLocal<>();
	}

	/**
	 * Initializes the data context by setting up the alternate memory provider
	 * and configuring the lazy initialization callback. Actual OpenCL resource
	 * initialization is deferred until first access.
	 */
	@Override
	public void init() {
		altRam = new JVMMemoryProvider();
		start = () -> start(!SystemUtils.isMacOS() || SystemUtils.isAarch64());
	}

	/**
	 * Identifies and selects OpenCL devices for this context. Selects a CPU device
	 * as the main device for memory operations, and optionally selects a GPU device
	 * for kernel execution if available and requested.
	 *
	 * @param kernelQueue if {@code true}, attempt to find a GPU device for kernel execution
	 */
	protected void identifyDevices(boolean kernelQueue) {
		if (platform != null && mainDevice != null) return;

		final int platformIndex = 0;
		final int deviceIndex = 0;
		deviceType = CL.CL_DEVICE_TYPE_CPU;

		int numPlatformsArray[] = new int[1];
		CL.clGetPlatformIDs(0, null, numPlatformsArray);
		int numPlatforms = numPlatformsArray[0];

		if (Hardware.enableVerbose) log("Hardware[" + name + "]: " + numPlatforms + " platforms available");

		cl_platform_id platforms[] = new cl_platform_id[numPlatforms];
		CL.clGetPlatformIDs(platforms.length, platforms, null);
		platform = platforms[platformIndex];

		if (Hardware.enableVerbose)
			log("Hardware[" + name + "]: Using platform " + platformIndex + " -- " + platform);

		/* Main Device Selection */

		int numDevicesArray[] = new int[1];
		int numDevices = 0;

		try {
			CL.clGetDeviceIDs(platform, deviceType, 0, null, numDevicesArray);
			numDevices = numDevicesArray[0];
		} catch (Exception e) { }

		if (Hardware.enableVerbose)
			log("Hardware[" + name + "]: " + numDevices + " " + deviceName(deviceType) + "(s) available");

		if (numDevices > 0) {
			cl_device_id devices[] = new cl_device_id[numDevices];
			CL.clGetDeviceIDs(platform, deviceType, numDevices, devices, null);
			mainDevice = devices[deviceIndex];

			log("Hardware[" + name + "]: Using " + deviceName(deviceType) + " " + deviceIndex);
		}

		/* Kernel Device Selection */

		if (kernelQueue) {
			CL.clGetDeviceIDs(platform, CL.CL_DEVICE_TYPE_GPU, 0, null, numDevicesArray);
			numDevices = numDevicesArray[0];
			cl_device_id devices[] = new cl_device_id[numDevices];

			if (Hardware.enableVerbose)
				log("Hardware[" + name + "]: " + numDevices + " " + deviceName(CL.CL_DEVICE_TYPE_GPU) + "(s) available for kernels");

			if (numDevices > 0) {
				CL.clGetDeviceIDs(platform, CL.CL_DEVICE_TYPE_GPU, numDevices, devices, null);
				kernelDevice = devices[deviceIndex];

				log("Hardware[" + name + "]: Using " + deviceName(CL.CL_DEVICE_TYPE_GPU) + " " + deviceIndex + " for kernels");
			}
		}

		precision = kernelDevice == null ? Precision.FP64 : Precision.FP32;

		if (maximumPrecision != null && maximumPrecision.bytes() < precision.bytes()) {
			precision = maximumPrecision;
		}
	}

	/**
	 * Performs the actual OpenCL initialization including device identification,
	 * context creation, command queue setup, and memory provider initialization.
	 * This method is called lazily on first resource access.
	 *
	 * @param kernelQueue if {@code true}, attempt to use a separate GPU device for kernels
	 */
	private void start(boolean kernelQueue) {
		if (ctx != null) return;

		CL.setExceptionsEnabled(true);

		identifyDevices(kernelQueue);

		this.mainDeviceInfo = mainDevice == null ? null : deviceInfo(mainDevice);
		this.kernelDeviceInfo = kernelDevice == null ? null : deviceInfo(kernelDevice);

		cl_context_properties contextProperties = new cl_context_properties();
		contextProperties.addProperty(CL.CL_CONTEXT_PLATFORM, platform);

		if (kernelDevice == null) {
			ctx = CL.clCreateContext(contextProperties, 1, new cl_device_id[]{mainDevice},
					null, null, null);
		} else if (mainDevice == null) {
			ctx = CL.clCreateContext(contextProperties, 1, new cl_device_id[]{kernelDevice},
					null, null, null);
			mainDevice = kernelDevice;
		} else {
			ctx = CL.clCreateContext(contextProperties, 2, new cl_device_id[]{mainDevice, kernelDevice},
					null, null, null);
		}

		if (Hardware.enableVerbose) log("Hardware[" + name + "]: OpenCL context initialized");

		cl_command_queue queue = CL.clCreateCommandQueue(ctx, mainDevice, 0, null);
		if (Hardware.enableVerbose)
			log("Hardware[" + getName() + "]: OpenCL read/write command queue initialized");

		mainRam = new CLMemoryProvider(this, queue, getPrecision().bytes(),
						maxReservation * getPrecision().bytes(), location);

		start = null;
	}

	/**
	 * Creates a new compute context based on the specified requirements.
	 * If {@link ComputeRequirement#C} is present, creates a native C compilation context;
	 * otherwise creates a standard OpenCL compute context.
	 *
	 * @param expectations the compute requirements influencing context creation
	 * @return a new {@link ComputeContext} configured for the specified requirements
	 */
	private ComputeContext createContext(ComputeRequirement... expectations) {
		return whileAlive("create a compute context for", () -> {
			ComputeContext<MemoryData> context = newContext(expectations);
			allComputeContexts.add(context);
			return context;
		});
	}

	/**
	 * Runs work that uses the OpenCL resources of this data context, holding the read side of
	 * {@link #lifecycleLock} throughout, so that {@link #destroy()} waits for the work to finish
	 * instead of releasing what it uses. The read side is shared and reentrant, so the work may
	 * call other methods that take it, and unrelated work on other threads runs concurrently.
	 *
	 * @param <T>    the type of the result
	 * @param action what the work does, as it reads in "Cannot <i>action</i> <i>name</i>"
	 * @param work   the work to run
	 * @return the result of the work
	 * @throws IllegalStateException if this data context has already been destroyed, in which
	 *                               case the work is not run
	 */
	<T> T whileAlive(String action, Supplier<T> work) {
		lifecycleLock.readLock().lock();

		try {
			if (destroyed) {
				throw new IllegalStateException("Cannot " + action + " " + name +
						" because the data context has been destroyed");
			}

			return work.get();
		} finally {
			lifecycleLock.readLock().unlock();
		}
	}

	/**
	 * Builds a compute context for the given requirements without recording it. The caller records
	 * it, so that {@link #destroy()} destroys it.
	 *
	 * @param expectations the compute requirements influencing context creation
	 * @return the new compute context
	 */
	protected ComputeContext<MemoryData> newContext(ComputeRequirement... expectations) {
		Optional<ComputeRequirement> cReq = Stream.of(expectations).filter(ComputeRequirement.C::equals).findAny();
		Optional<ComputeRequirement> pReq = Stream.of(expectations).filter(ComputeRequirement.PROFILING::equals).findAny();

		ComputeContext cc;

		if (cReq.isPresent()) {
			cc = new CLNativeComputeContext(this, NativeCompiler.factory(getPrecision(), true).construct());
		} else {
			ensureStarted();
			cc = new CLComputeContext(this, ctx);
			((CLComputeContext) cc).init(mainDevice, kernelDevice, pReq.isPresent());
		}

		return cc;
	}

	/** Returns the name of this data context. */
	@Override
	public String getName() { return name; }

	/**
	 * Triggers lazy OpenCL initialization if it has not yet run. Held under the read side of
	 * {@link #lifecycleLock} so {@link #destroy()} cannot be granted (and cannot have already
	 * completed) while this runs, and fails fast once this context has been destroyed instead
	 * of silently reinitializing OpenCL resources — including {@link #mainRam} — for a context
	 * {@link #destroy()} has already torn down.
	 *
	 * <p>{@link #lifecycleLock}'s read side is shared, so it does not by itself stop two
	 * threads from both observing {@link #start} as non-null and both running it. The nested
	 * {@link #startLock} monitor serializes the callback itself with a standard double-checked
	 * check: a thread that loses the race to {@link #startLock} re-checks {@link #start} once
	 * inside and finds it already cleared by the winner, so OpenCL is only initialized once.</p>
	 *
	 * @throws IllegalStateException if this data context has already been destroyed
	 */
	private void ensureStarted() {
		whileAlive("use", () -> {
			if (start != null) {
				synchronized (startLock) {
					if (start != null) start.run();
				}
			}

			return null;
		});
	}

	/**
	 * Returns the floating-point precision used by this context.
	 * Triggers lazy initialization if not already started.
	 * The device capability yields {@link Precision#FP32} when using a GPU kernel device
	 * and {@link Precision#FP64} when using CPU only, lowered to the maximum precision
	 * supplied at construction when that is more restrictive.
	 *
	 * @return the precision (FP32 or FP64) for this context
	 */
	@Override
	public Precision getPrecision() {
		ensureStarted();
		return precision;
	}

	/**
	 * Returns the underlying OpenCL context.
	 * Triggers lazy initialization if not already started.
	 *
	 * @return the OpenCL {@link cl_context} for this data context
	 */
	public cl_context getClContext() {
		ensureStarted();
		return ctx;
	}

	/**
	 * Returns {@code true} if this context is using CPU-only execution (no GPU kernel device).
	 *
	 * @return true if CPU-only, false if a GPU kernel device is available
	 */
	protected boolean isCPU() { return kernelDevice == null; }

	/**
	 * Returns device information for the main CPU device used for memory operations.
	 *
	 * @return the main device information
	 */
	public DeviceInfo getMainDeviceInfo() { return mainDeviceInfo; }

	/**
	 * Returns device information for the GPU kernel device, or {@code null} if CPU-only.
	 *
	 * @return the kernel device information, or null
	 */
	public DeviceInfo getKernelDeviceInfo() { return kernelDeviceInfo; }

	/**
	 * Returns the list of memory providers available in this context.
	 *
	 * @return an immutable list containing the main RAM memory provider
	 */
	@Override
	public List<MemoryProvider<? extends Memory>> getMemoryProviders() {
		return List.of(mainRam);
	}

	/**
	 * Returns the main OpenCL memory provider for RAM allocations.
	 * Triggers lazy initialization if not already started.
	 *
	 * @return the main {@link CLMemoryProvider} for this context
	 */
	public MemoryProvider<CLMemory> getMemoryProvider() {
		ensureStarted();
		return mainRam;
	}

	/**
	 * Returns the alternate JVM heap-based memory provider for small allocations.
	 *
	 * @return the alternate memory provider
	 */
	public MemoryProvider<Memory> getAltMemoryProvider() { return altRam; }

	/**
	 * Returns the memory provider used for kernel execution.
	 * In this implementation, delegates to {@link #getMemoryProvider()}.
	 *
	 * @return the memory provider for kernel memory allocations
	 */
	@Override
	public MemoryProvider<? extends Memory> getKernelMemoryProvider() { return getMemoryProvider(); }

	/** Returns {@link #getMemoryProvider()}, whose memory host kernels can address directly. */
	@Override
	public MemoryProvider<? extends Memory> getHostAccessibleMemoryProvider() { return getMemoryProvider(); }

	/**
	 * Returns an appropriate memory provider based on the allocation size.
	 * If a custom memory provider function has been set via thread-local,
	 * uses that; otherwise returns the alternate provider for small allocations
	 * (below {@code offHeapSize}) or the main provider for larger allocations.
	 *
	 * @param size the size of the allocation in elements
	 * @return the appropriate memory provider for the given size
	 */
	@Override
	public MemoryProvider<?> getMemoryProvider(int size) {
		IntFunction<MemoryProvider<?>> supply = memoryProvider.get();
		if (supply == null) {
			return size < offHeapSize ? getAltMemoryProvider() : getMemoryProvider();
		} else {
			return supply.apply(size);
		}
	}

	/**
	 * Retained for source compatibility; {@link CLMemoryProvider.Location#DELEGATE} is no longer
	 * honored, so the registered delegate has no effect on allocation.
	 *
	 * @param delegate the memory provider that was used when DELEGATE was honored
	 */
	public void setDelegateMemoryProvider(MemoryProvider<? extends RAM> delegate) {
		this.delegateMemory = delegate;
	}

	/**
	 * Returns the delegate memory provider, or {@code null} if not set. Retained for source
	 * compatibility; the value has no effect on allocation since
	 * {@link CLMemoryProvider.Location#DELEGATE} is no longer honored.
	 *
	 * @return the delegate memory provider, or null
	 */
	public MemoryProvider<? extends RAM> getDelegateMemoryProvider() {
		return delegateMemory;
	}

	/**
	 * Returns the list of compute contexts for the current thread. If no contexts
	 * exist for this thread, creates a default OpenCL context and optionally
	 * a native C compilation context if {@code enableClNative} is true.
	 *
	 * <p>Held under the read side of {@link #lifecycleLock} for the entire lookup, discard-if-stale,
	 * and creation sequence &mdash; not just around {@link #createContext(ComputeRequirement...)}'s
	 * own body &mdash; so {@link #destroy()} (which takes the write lock) cannot retire a context
	 * between its creation here and this method actually handing it back to the caller. A thread's
	 * cached list can also outlive the contexts it holds if this data context was destroyed on
	 * another thread; that stale list is discarded here so it is rebuilt (or destruction is
	 * surfaced immediately) rather than handed back.</p>
	 *
	 * @return the thread-local list of compute contexts
	 */
	@Override
	public List<ComputeContext<MemoryData>> getComputeContexts() {
		return whileAlive("create a compute context for", () -> {
			List<ComputeContext<MemoryData>> current = computeContexts.get();

			if (!current.isEmpty() && current.stream().anyMatch(ComputeContext::isDestroyed)) {
				current = new ArrayList<>();
				computeContexts.set(current);
			}

			if (current.isEmpty()) {
				if (Hardware.enableVerbose) log("No explicit ComputeContext for " + Thread.currentThread().getName());
				current.add(createContext());

				if (enableClNative) {
					current.add(createContext(ComputeRequirement.C));
				}
			}

			return current;
		});
	}

	/**
	 * Executes the given callable within a temporary compute context configured
	 * with the specified requirements. The temporary context is destroyed after
	 * execution, and the previous context is restored, whether or not destroying the temporary
	 * one fails. Such a failure is reported, but never in place of a failure of the callable, to
	 * which it is attached as suppressed.
	 *
	 * @param <T>          the return type of the callable
	 * @param exec         the callable to execute
	 * @param expectations the compute requirements for the temporary context
	 * @return the result of the callable execution
	 * @throws RuntimeException if the callable throws an exception
	 */
	@Override
	public <T> T computeContext(Callable<T> exec, ComputeRequirement... expectations) {
		// Held for the whole scope, not just creation, so destroy() (which takes the
		// write lock) cannot retire the context this scope is about to dispatch through
		// between its creation here and its use inside exec.call().
		return whileAlive("create a compute context for", () -> {
			List<ComputeContext<MemoryData>> current = computeContexts.get();
			List<ComputeContext<MemoryData>> next = List.of(createContext(expectations));

			T result;

			try {
				if (Hardware.enableVerbose) log("Hardware[" + getName() + "]: Start " + next.get(0));
				computeContexts.set(next);
				result = exec.call();
			} catch (RuntimeException | Error e) {
				Try.runAfterFailure(e, () -> endScope(next.get(0), current));
				throw e;
			} catch (Exception e) {
				throw Try.runAfterFailure(new RuntimeException(e), () -> endScope(next.get(0), current));
			}

			endScope(next.get(0), current);
			return result;
		});
	}

	/**
	 * Ends a {@link #computeContext(Callable, ComputeRequirement...)} scope on the current thread.
	 * The previous contexts are restored before the temporary one is destroyed, so a failure to
	 * destroy it does not leave the thread holding a destroyed context in place of the contexts an
	 * enclosing scope asked for.
	 *
	 * @param temporary the compute context created for the scope, which is destroyed
	 * @param previous  the compute contexts the thread had before the scope
	 */
	private void endScope(ComputeContext<MemoryData> temporary, List<ComputeContext<MemoryData>> previous) {
		if (Hardware.enableVerbose) log("Hardware[" + getName() + "]: End " + temporary);
		computeContexts.set(previous);
		allComputeContexts.remove(temporary);
		temporary.destroy();
		if (Hardware.enableVerbose) log("Hardware[" + getName() + "]: Destroyed " + temporary);
	}

	/**
	 * Executes the given callable with all memory allocations forced to use
	 * the main device memory provider, regardless of allocation size.
	 * Restores the previous memory provider behavior after execution.
	 *
	 * @param <T>  the return type of the callable
	 * @param exec the callable to execute
	 * @return the result of the callable execution
	 * @throws RuntimeException if the callable throws an exception
	 */
	@Override
	public <T> T deviceMemory(Callable<T> exec) {
		IntFunction<MemoryProvider<?>> current = memoryProvider.get();
		IntFunction<MemoryProvider<?>> next = s -> mainRam;

		try {
			memoryProvider.set(next);
			return exec.call();
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new RuntimeException(e);
		} finally {
			memoryProvider.set(current);
		}
	}

	/**
	 * Releases all resources held by this data context including compute contexts,
	 * memory providers, and the underlying OpenCL context.
	 *
	 * <p>{@link HardwareMemoryProvider#destroy()} retains blocks that are still referenced
	 * rather than freeing them, so that a caller still holding one keeps seeing valid memory.
	 * Releasing the OpenCL context immediately would break that promise, since a retained
	 * {@link CLMemory} points into it — so the context is released only once
	 * {@link HardwareMemoryProvider#onFullyReleased(Runnable)} reports every retained block
	 * actually gone (immediately, if none were retained).</p>
	 *
	 * <p>Every release is attempted even when an earlier one fails; the first failure is rethrown
	 * afterwards, with any later ones suppressed (see {@link Try#runAll(Iterable)}).</p>
	 *
	 * <p>A {@link ReentrantReadWriteLock} cannot upgrade a held read lock to the write lock, so a
	 * thread that calls this while inside {@link #getComputeContexts()} or
	 * {@link #computeContext(Callable, ComputeRequirement...)} (which hold the read lock across
	 * their whole scope) would block on the write lock forever. Such a call is rejected with
	 * {@link IllegalStateException} rather than deadlocking silently, since tearing a context
	 * down from within its own live scope is a caller mistake the caller must see.</p>
	 */
	@Override
	public void destroy() {
		if (lifecycleLock.getReadHoldCount() > 0) {
			throw new IllegalStateException("Cannot destroy " + getName() +
					" from within a compute-context scope on the same thread");
		}

		List<Runnable> releases = new ArrayList<>();
		releases.add(this::destroyComputeContexts);
		if (altRam != null) releases.add(altRam::destroy);

		// Read when it runs, since a scope the destruction waits for may still start OpenCL
		releases.add(() -> {
			if (mainRam != null) mainRam.destroy();
		});

		releases.add(() -> {
			if (mainRam != null) {
				mainRam.onFullyReleased(this::releaseClContext);
			} else {
				releaseClContext();
			}
		});

		Try.runAll(releases);
	}

	/**
	 * Marks this data context destroyed and destroys every compute context created for it, once no
	 * work holds the read side of {@link #lifecycleLock}. Part of {@link #destroy()}.
	 */
	private void destroyComputeContexts() {
		lifecycleLock.writeLock().lock();

		try {
			destroyed = true;
			start = null;

			computeContexts.remove();
			Try.runAll(allComputeContexts.stream().map(context -> (Runnable) context::destroy).toList());
		} finally {
			allComputeContexts.clear();
			lifecycleLock.writeLock().unlock();
		}
	}

	/** Releases the underlying OpenCL context, once, if it has not already been released. */
	private synchronized void releaseClContext() {
		if (ctx != null) {
			CL.clReleaseContext(ctx);
			ctx = null;
		}
	}

	@Override
	public boolean isDestroyed() { return destroyed; }

	/**
	 * {@inheritDoc}
	 *
	 * <p>Also claims {@link ComputeRequirement#CL}, the backend this context is.</p>
	 */
	@Override
	public boolean supports(ComputeRequirement requirement) {
		return requirement == ComputeRequirement.CL || DataContext.super.supports(requirement);
	}

	/** Returns the console for logging output. */
	@Override
	public Console console() { return Hardware.console; }

	/**
	 * Returns a human-readable name for the given OpenCL device type.
	 *
	 * @param type the OpenCL device type constant (CL_DEVICE_TYPE_CPU or CL_DEVICE_TYPE_GPU)
	 * @return "CPU" or "GPU" depending on the device type
	 * @throws IllegalArgumentException if the device type is unknown
	 */
	protected static String deviceName(long type) {
		if (type == CL.CL_DEVICE_TYPE_CPU) {
			return "CPU";
		} else if (type == CL.CL_DEVICE_TYPE_GPU) {
			return "GPU";
		} else {
			throw new IllegalArgumentException("Unknown device type " + type);
		}
	}

	/**
	 * Queries and returns detailed information about the specified OpenCL device.
	 * Also prints device capabilities (cores, clock speed, memory) to standard output.
	 *
	 * @param device the OpenCL device to query
	 * @return a {@link DeviceInfo} object containing the device's capabilities
	 */
	protected DeviceInfo deviceInfo(cl_device_id device) {
		DeviceInfo info = new DeviceInfo(device);

		double kb = 1024.0;
		double mb = kb * kb;
		double gb = mb * kb;

		long cores = info.getCores();
		String clock = info.getClockMhz() / 1000.0 + "GHz";
		String work = info.getMaxWorkItemDimensions() + "D work support and " +
				info.getWorkGroupSize() / kb + "kb work size";
		String memory = info.getLocalMem() / kb + "kb local / " +
				info.getGlobalMem() / gb + "gb global (" +
				info.getMaxAlloc() / gb + "gb allocation limit)";

		log("Hardware[" + getName() + "]: " + cores + " cores @ " + clock);
		log("Hardware[" + getName() + "]: " + work);
		log("Hardware[" + getName() + "]: " + memory);
		if (Hardware.enableVerbose) log("Hardware[" + getName() + "]: Max args " + info.getMaxConstantArgs());

		return info;
	}
}
