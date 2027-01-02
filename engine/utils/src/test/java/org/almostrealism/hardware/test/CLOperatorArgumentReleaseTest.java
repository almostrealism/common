/*
 * Copyright 2027 Michael Murray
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

package org.almostrealism.hardware.test;

import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.Execution;
import io.almostrealism.code.InstructionSet;
import io.almostrealism.code.Precision;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.DriverSelection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.cl.CLComputeContext;
import org.almostrealism.hardware.cl.CLDataContext;
import org.almostrealism.hardware.cl.CLInstructionsManager;
import org.almostrealism.hardware.cl.CLMemoryProvider;
import org.almostrealism.hardware.cl.CLOperator;
import org.almostrealism.hardware.cl.CLOperatorMap;
import org.almostrealism.hardware.cl.CLOperatorSources;
import org.almostrealism.hardware.cl.CLProgram;
import org.almostrealism.hardware.instructions.DefaultExecutionKey;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.profile.RunData;
import org.almostrealism.io.SystemUtils;
import org.almostrealism.util.TestSuiteBase;
import org.jocl.CL;
import org.jocl.CLException;
import org.jocl.Pointer;
import org.jocl.Sizeof;
import org.jocl.cl_command_queue;
import org.jocl.cl_device_id;
import org.jocl.cl_program;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/**
 * Tests that a {@link CLOperator} does not keep the memory it was last dispatched with allocated.
 * Compiled operators are cached and outlive most of the memory they are used on, so one that
 * refers to its last arguments holds their device memory until its program is destroyed.
 * Also tests that a {@link CLComputeContext} does not keep an instruction set that has been
 * destroyed, and does not hand out one that it will never destroy.
 */
public class CLOperatorArgumentReleaseTest extends TestSuiteBase {
	/** Elements per block of memory passed to an operator. */
	private static final int BLOCK_ELEMENTS = 1024 * 1024;

	/** Number of blocks that fit under the ceiling of the data context under test. */
	private static final int BLOCKS_PER_CEILING = 4;

	/** Number of operators, each dispatched once with a block of its own. */
	private static final int OPERATORS = 3 * BLOCKS_PER_CEILING;

	/** A kernel that writes its work item index, in the argument layout operators use. */
	private static final String SOURCE =
			"__kernel void fillIndex(__global float *out, const int outOffset, const int outSize) {\n" +
			"\tout[outOffset + get_global_id(0)] = (float) get_global_id(0);\n" +
			"}\n";

	/**
	 * Dispatches many operators, all kept, each with a block of its own that is then dropped. The
	 * blocks together exceed the memory ceiling several times over, so the later allocations
	 * succeed only if the provider can reclaim the blocks of operators that are still in use.
	 */
	@Test(timeout = 120000)
	public void retainedOperatorsReleaseArguments() {
		CLDataContext context = startContext();

		try {
			long ceiling = (long) BLOCKS_PER_CEILING * BLOCK_ELEMENTS * Precision.FP32.bytes();
			Assert.assertEquals(ceiling, ((CLMemoryProvider) context.getMemoryProvider()).getMemoryMax());

			CLComputeContext compute = (CLComputeContext) context.getComputeContexts().get(0);
			CLProgram program = CLProgram.create(compute,
					new OperationMetadata("fillIndex", "Writes the work item index"), SOURCE);
			List<CLOperator> operators = new ArrayList<>();

			try {
				program.compile();

				for (int i = 0; i < OPERATORS; i++) {
					CLOperator operator = new CLOperator(compute, program, "fillIndex", 1, null, null);
					operators.add(operator);
					dispatchToNewBlock(context, operator);
				}
			} finally {
				operators.forEach(CLOperator::destroy);
				program.destroy();
			}
		} finally {
			context.destroy();
		}
	}

	/**
	 * A compute context does not hold an instruction set that was destroyed before it, so the
	 * instruction set becomes unreachable while the context is still in use, and destroying the
	 * context afterwards does not release the same program again.
	 */
	@Test(timeout = 120000)
	public void contextForgetsDestroyedInstructionSet() throws InterruptedException {
		CLDataContext context = startContext();

		try {
			CLComputeContext compute = (CLComputeContext) context.getComputeContexts().get(0);
			InstructionSet retained = compute.deliver(emptyScope("retained"));
			WeakReference<InstructionSet> destroyed = deliverAndDestroy(compute);

			for (int i = 0; i < 100 && destroyed.get() != null; i++) {
				System.gc();
				Thread.sleep(20);
			}

			Assert.assertNull("The context holds a destroyed instruction set", destroyed.get());
			Assert.assertFalse(retained.isDestroyed());

			compute.destroy();
			Assert.assertTrue(retained.isDestroyed());
		} finally {
			context.destroy();
		}
	}

	/**
	 * A compute context that was destroyed refuses to compile, before it creates a program. This
	 * needs no OpenCL device, because the refusal comes before any use of one: the context has no
	 * OpenCL context to create a program with.
	 */
	@Test(timeout = 30000)
	public void destroyedContextRefusesDelivery() {
		CLComputeContext compute = new CLComputeContext(dataContext(), null);
		compute.destroy();

		IllegalStateException refused = Assert.assertThrows(IllegalStateException.class,
				() -> compute.deliver(emptyScope("refused")));
		Assert.assertEquals("Cannot compile refused because the compute context has been destroyed",
				refused.getMessage());
	}

	/**
	 * When a compute context is destroyed while a delivery is compiling, after the delivery found
	 * it alive and before its program exists, the program the delivery then creates is released
	 * and the delivery fails, since the destroyed context would never release the program.
	 */
	@Test(timeout = 120000)
	public void destructionDuringDeliveryReleasesProgram() {
		CLDataContext context = startContext();

		try {
			InterruptedDelivery compute = new InterruptedDelivery(context);
			IllegalStateException refused = Assert.assertThrows(IllegalStateException.class,
					() -> compute.deliver(emptyScope("interrupted")));

			Assert.assertEquals("Cannot compile interrupted because the compute context has been destroyed",
					refused.getMessage());
			Assert.assertEquals(1, compute.released.size());
			Assert.assertTrue(compute.released.get(0).isDestroyed());
		} finally {
			context.destroy();
		}
	}

	/**
	 * A data context destroyed while a delivery is under way waits for the delivery to finish
	 * before it releases its OpenCL context, so the program is compiled against a live context
	 * and the delivery succeeds.
	 */
	@Test(timeout = 120000)
	public void dataContextDestructionWaitsForDelivery() throws InterruptedException {
		CLDataContext context = startContext();
		DestroyingDelivery compute = new DestroyingDelivery(context);

		try {
			InstructionSet instructions = compute.deliver(emptyScope("outlived"));

			Assert.assertEquals("The data context was destroyed during a delivery",
					Thread.State.WAITING, compute.destroyerState);
			Assert.assertFalse("The data context was marked destroyed during a delivery",
					compute.destroyedDuringDelivery);
			Assert.assertFalse(instructions.isDestroyed());

			compute.destroyer.join(60000);
			Assert.assertFalse("The data context destruction did not finish", compute.destroyer.isAlive());
			Assert.assertTrue(context.isDestroyed());
		} finally {
			compute.destroy();
			if (!context.isDestroyed()) context.destroy();
		}
	}

	/**
	 * A thread loading kernels while a data context destruction is pending holds no lock that a
	 * compute-context scope needs to finish. Were it to wait for the destruction while holding the
	 * compute context's monitor, the scope, which the destruction waits for, would wait for it too.
	 */
	@Test(timeout = 120000)
	public void waitingLoaderDoesNotBlockScope() throws InterruptedException {
		CLDataContext context = startContext();
		CLComputeContext shared = new CLComputeContext(context, context.getClContext());
		DefaultExecutionKey key = new DefaultExecutionKey("waitingLoaderDoesNotBlockScope", 1);
		List<Thread> threads = new ArrayList<>();
		Queue<IllegalStateException> refusals = new ConcurrentLinkedQueue<>();

		try {
			context.computeContext(() -> {
				threads.add(startAndAwait("pending destruction", context::destroy));
				threads.add(startAndAwait("waiting loader", () -> refusals.add(
						Assert.assertThrows(IllegalStateException.class, shared::getFunctions))));
				threads.add(startAndAwait("waiting manager", () -> refusals.add(
						Assert.assertThrows(IllegalStateException.class,
								() -> new CLInstructionsManager(shared, getClass()).getOperator(key)))));

				for (Thread thread : threads) {
					Assert.assertEquals(thread.getName(), Thread.State.WAITING, thread.getState());
				}

				Execution operator = new CLInstructionsManager(shared, getClass()).getOperator(key);
				Assert.assertFalse(operator.isDestroyed());
				return null;
			});

			for (Thread thread : threads) {
				thread.join(60000);
				Assert.assertFalse(thread.getName() + " did not finish", thread.isAlive());
			}

			Assert.assertEquals("A waiting thread was not refused", 2, refusals.size());
			Assert.assertTrue(context.isDestroyed());
		} finally {
			shared.destroy();
			if (!context.isDestroyed()) context.destroy();
		}
	}

	/**
	 * The programs a context loads from kernel source files are released with the context, as the
	 * programs it compiles from scopes are, and the destroyed context neither keeps the loader
	 * reachable nor loads them again.
	 */
	@Test(timeout = 120000)
	public void contextReleasesLoadedPrograms() throws InterruptedException {
		CLDataContext context = startContext();

		try {
			CLComputeContext compute = (CLComputeContext) context.getComputeContexts().get(0);
			WeakReference<CLOperatorSources> sources = loadAndDestroy(compute);

			for (int i = 0; i < 100 && sources.get() != null; i++) {
				System.gc();
				Thread.sleep(20);
			}

			Assert.assertNull("The destroyed context holds its kernel source loader", sources.get());

			IllegalStateException refused =
					Assert.assertThrows(IllegalStateException.class, compute::getFunctions);
			Assert.assertEquals("Cannot compile AcceleratedFunctions because the compute context has been destroyed",
					refused.getMessage());
		} finally {
			context.destroy();
		}
	}

	/**
	 * A context that is being destroyed does not hand out its kernel source loader, even while the
	 * loader is still published: a request made after the context is marked destroyed, while its
	 * programs are being released, fails instead of returning a loader whose programs are gone.
	 */
	@Test(timeout = 120000)
	public void destroyingContextRefusesLoader() {
		CLDataContext context = startContext();

		try {
			LoaderDuringDestruction compute = new LoaderDuringDestruction(context);
			CLOperatorMap base = compute.getFunctions().getOperators(getClass());
			Assert.assertFalse(base.isDestroyed());

			compute.destroy();

			Assert.assertTrue(base.isDestroyed());
			Assert.assertNotNull("A destroyed context handed out its kernel source loader", compute.refusal);
			Assert.assertEquals("Cannot load kernel sources because the compute context has been destroyed",
					compute.refusal.getMessage());
		} finally {
			context.destroy();
		}
	}

	/**
	 * The cache of operators for loaded kernels does not hand out an operator whose program was
	 * released with the compute context that loaded it, but loads it again in a live context.
	 */
	@Test(timeout = 120000)
	public void destroyedOperatorIsNotReused() {
		CLDataContext context = startContext();

		try {
			DefaultExecutionKey key = new DefaultExecutionKey("destroyedOperatorIsNotReused", 1);
			CLComputeContext first = new CLComputeContext(context, context.getClContext());
			Execution released = new CLInstructionsManager(first, getClass()).getOperator(key);
			Assert.assertSame(released, new CLInstructionsManager(first, getClass()).getOperator(key));

			first.destroy();
			Assert.assertTrue(released.isDestroyed());

			CLComputeContext second = (CLComputeContext) context.getComputeContexts().get(0);
			Execution reloaded = new CLInstructionsManager(second, getClass()).getOperator(key);
			Assert.assertNotSame(released, reloaded);
			Assert.assertFalse(reloaded.isDestroyed());
		} finally {
			context.destroy();
		}
	}

	/**
	 * Managers of two live compute contexts, asked on one thread for the same function, each
	 * provide the operator of their own context, so a kernel is dispatched on the command queues
	 * of the context that was requested rather than those of the context that was used first.
	 */
	@Test(timeout = 120000)
	public void operatorBelongsToRequestedContext() {
		CLDataContext context = startContext();

		try {
			DefaultExecutionKey key = new DefaultExecutionKey("operatorBelongsToRequestedContext", 1);
			CLComputeContext first = new CLComputeContext(context, context.getClContext());

			try {
				CLComputeContext second = (CLComputeContext) context.getComputeContexts().get(0);
				Execution fromFirst = new CLInstructionsManager(first, getClass()).getOperator(key);
				Execution fromSecond = new CLInstructionsManager(second, getClass()).getOperator(key);
				Assert.assertNotSame(fromFirst, fromSecond);

				first.destroy();
				Assert.assertTrue(fromFirst.isDestroyed());
				Assert.assertFalse(fromSecond.isDestroyed());
			} finally {
				first.destroy();
			}
		} finally {
			context.destroy();
		}
	}

	/**
	 * Once a compute context starts its destruction, its operators report that they are destroyed
	 * even while their programs have not been released yet, and the cache of operators for loaded
	 * kernels refuses its cached operator instead of handing it out for a dispatch on queues that
	 * are being released. Both are checked while the first instruction set is being released,
	 * before the second instruction set and the loaded kernels are.
	 */
	@Test(timeout = 120000)
	public void destroyingContextRetiresOperators() {
		CLDataContext context = startContext();

		try {
			OperatorsDuringDestruction compute = new OperatorsDuringDestruction(context);
			InstructionSet first = compute.deliver(emptyScope("retiredFirst"));
			InstructionSet second = compute.deliver(emptyScope("retiredSecond"));
			compute.pendingInstructions = second;
			compute.pending = second.get("retiredSecond", 0);
			Assert.assertFalse(compute.pending.isDestroyed());

			Execution cached = new CLInstructionsManager(compute, getClass()).getOperator(compute.key);
			Assert.assertFalse(cached.isDestroyed());

			compute.destroy();

			Assert.assertTrue(first.isDestroyed());
			Assert.assertTrue(second.isDestroyed());
			Assert.assertFalse("The second program was released before the first",
					compute.pendingProgramDestroyed);
			Assert.assertTrue("An operator of a context being destroyed was reported alive",
					compute.pendingReportedDestroyed);
			Assert.assertNotNull("A context being destroyed handed out its cached operator", compute.refusal);
			Assert.assertEquals("Cannot load kernel sources because the compute context has been destroyed",
					compute.refusal.getMessage());
		} finally {
			context.destroy();
		}
	}

	/**
	 * Destroying a program from several threads at once releases its native program exactly once.
	 * The test holds a reference of its own to the native program, so that the references
	 * remaining can be counted once every thread has finished.
	 */
	@Test(timeout = 120000)
	public void concurrentDestructionReleasesProgramOnce() throws InterruptedException {
		CLDataContext context = startContext();

		try {
			CLProgram program = CLProgram.create((CLComputeContext) context.getComputeContexts().get(0),
					new OperationMetadata("fillIndex", "Writes the work item index"), SOURCE);
			cl_program handle = program.getProgram();
			CL.clRetainProgram(handle);

			try {
				int references = referenceCount(handle);
				CountDownLatch start = new CountDownLatch(1);
				List<Thread> destroyers = new ArrayList<>();

				for (int i = 0; i < 8; i++) {
					Thread destroyer = new Thread(() -> {
						try {
							start.await();
							program.destroy();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
						}
					}, "destroy program " + i);
					destroyer.start();
					destroyers.add(destroyer);
				}

				start.countDown();
				for (Thread destroyer : destroyers) destroyer.join(60000);

				Assert.assertTrue(program.isDestroyed());
				Assert.assertEquals(references - 1, referenceCount(handle));
			} finally {
				CL.clReleaseProgram(handle);
			}
		} finally {
			context.destroy();
		}
	}

	/**
	 * Destroying a compute context that another thread is already destroying, or that has been
	 * destroyed, releases none of its command queues again. The second destruction runs while the
	 * first is releasing instruction sets, before the first reaches the queue. The test holds a
	 * reference of its own to the queue, so that the references remaining can be counted.
	 */
	@Test(timeout = 120000)
	public void overlappingDestructionReleasesQueueOnce() {
		CLDataContext context = startContext();

		try {
			OverlappingDestruction compute = new OverlappingDestruction(context);
			InstructionSet instructions = compute.deliver(emptyScope("overlapping"));
			cl_command_queue queue = compute.getClQueue();
			CL.clRetainCommandQueue(queue);

			try {
				int references = referenceCount(queue);

				compute.destroy();

				Assert.assertTrue(instructions.isDestroyed());
				Assert.assertEquals("The overlapping destruction did not finish",
						Thread.State.TERMINATED, compute.overlappingState);
				Assert.assertEquals("The overlapping destruction released the queue",
						references, compute.overlappingReferences);
				Assert.assertEquals(references - 1, referenceCount(queue));
				Assert.assertNull(compute.getClQueue());

				compute.destroy();
				Assert.assertEquals(references - 1, referenceCount(queue));
			} finally {
				CL.clReleaseCommandQueue(queue);
			}
		} finally {
			context.destroy();
		}
	}

	/**
	 * When releasing an instruction set fails while its compute context is being destroyed, the
	 * context still releases the other instruction sets and its command queues, and then reports
	 * the first failure with the later one suppressed. A destroyed context is never destroyed
	 * again, so anything it skipped would not be released.
	 */
	@Test(timeout = 120000)
	public void failedReleaseDoesNotSkipOthers() {
		CLDataContext context = startContext();

		try {
			FailingRelease compute = new FailingRelease(context);
			InstructionSet first = compute.deliver(emptyScope("failsFirst"));
			InstructionSet second = compute.deliver(emptyScope("failsSecond"));
			cl_command_queue queue = compute.getClQueue();
			cl_command_queue kernelQueue = compute.getKernelClQueue();
			Assert.assertNotEquals(queue, kernelQueue);
			CL.clRetainCommandQueue(queue);
			CL.clRetainCommandQueue(kernelQueue);

			try {
				int references = referenceCount(queue);
				int kernelReferences = referenceCount(kernelQueue);

				IllegalStateException failure =
						Assert.assertThrows(IllegalStateException.class, compute::destroy);
				Assert.assertEquals("release failed: failsFirst", failure.getMessage());
				Assert.assertEquals(1, failure.getSuppressed().length);
				Assert.assertEquals("release failed: failsSecond", failure.getSuppressed()[0].getMessage());

				Assert.assertTrue(first.isDestroyed());
				Assert.assertTrue(second.isDestroyed());
				Assert.assertEquals(references - 1, referenceCount(queue));
				Assert.assertEquals(kernelReferences - 1, referenceCount(kernelQueue));
				Assert.assertNull(compute.getClQueue());
				Assert.assertNull(compute.getKernelClQueue());
			} finally {
				CL.clReleaseCommandQueue(queue);
				CL.clReleaseCommandQueue(kernelQueue);
			}
		} finally {
			context.destroy();
		}
	}

	/**
	 * When destroying a compute context fails while its data context is being destroyed, the data
	 * context still destroys the others, here one created by each of two threads, and then reports
	 * one failure with the other suppressed. Needs no OpenCL device, because the data context is
	 * never initialized.
	 */
	@Test(timeout = 30000)
	public void failedContextDestructionDoesNotSkipOthers() throws InterruptedException {
		Queue<CLComputeContext> created = new ConcurrentLinkedQueue<>();
		CLDataContext context = failingContext(created);

		context.getComputeContexts();
		Thread other = new Thread(context::getComputeContexts, "second compute context");
		other.start();
		other.join(20000);
		int contexts = created.size();
		Assert.assertTrue("Each thread should have created a compute context", contexts >= 2);

		IllegalStateException failure =
				Assert.assertThrows(IllegalStateException.class, context::destroy);
		Assert.assertEquals("context failed", failure.getMessage());
		Assert.assertEquals(contexts - 1, failure.getSuppressed().length);
		Assert.assertTrue(created.stream().allMatch(CLComputeContext::isDestroyed));
		Assert.assertTrue(context.isDestroyed());

		// The failed contexts are forgotten, so destroying the data context again does not fail
		context.destroy();
		Assert.assertEquals("Cannot create a compute context for test-cl-failing because the data context has been destroyed",
				Assert.assertThrows(IllegalStateException.class, context::getComputeContexts).getMessage());
	}

	/**
	 * When destroying the temporary compute context of a scope fails, the thread gets back the
	 * compute contexts it had before the scope, here those of an enclosing scope, and the failure
	 * is reported. When the work of the scope fails too, that failure is the one reported, with
	 * the other suppressed. Needs no OpenCL device, because the data context is never initialized.
	 */
	@Test(timeout = 30000)
	public void failedScopeDestructionRestoresContexts() {
		CLDataContext context = failingContext(new ConcurrentLinkedQueue<>());
		ComputeContext<MemoryData> outermost = context.getComputeContexts().get(0);
		IOException cause = new IOException("work failed");

		RuntimeException failure = Assert.assertThrows(RuntimeException.class, () -> context.computeContext(() -> {
			ComputeContext<MemoryData> enclosing = context.getComputeContexts().get(0);
			Assert.assertNotSame(outermost, enclosing);

			IllegalStateException nested = Assert.assertThrows(IllegalStateException.class,
					() -> context.computeContext(() -> null));
			Assert.assertEquals("context failed", nested.getMessage());
			Assert.assertSame(enclosing, context.getComputeContexts().get(0));
			throw cause;
		}));

		Assert.assertSame(cause, failure.getCause());
		Assert.assertEquals(1, failure.getSuppressed().length);
		Assert.assertEquals("context failed", failure.getSuppressed()[0].getMessage());
		Assert.assertSame(outermost, context.getComputeContexts().get(0));

		// Only the outermost context is still recorded, so it is the only one destroyed here
		IllegalStateException remaining =
				Assert.assertThrows(IllegalStateException.class, context::destroy);
		Assert.assertEquals(0, remaining.getSuppressed().length);
	}

	/**
	 * An OpenCL failure reported to an instruction set names the destruction as the reason once the
	 * instruction set has been destroyed, and carries the program source while it has not.
	 */
	@Test(timeout = 120000)
	public void failureAfterDestructionNamesIt() {
		CLDataContext context = startContext();

		try {
			CLComputeContext compute = (CLComputeContext) context.getComputeContexts().get(0);
			CLOperatorMap instructions = (CLOperatorMap) compute.deliver(emptyScope("reported"));
			CLException cause = new CLException("CL_INVALID_KERNEL_NAME");

			HardwareException alive = instructions.apply("reported", cause);
			Assert.assertTrue(alive.getMessage(),
					alive.getMessage().contains("\"reported\" is not a valid kernel name"));
			Assert.assertTrue("The failure does not carry the program source",
					alive.getProgram().contains("reported"));

			instructions.destroy();
			HardwareException destroyed = instructions.apply("reported", cause);
			Assert.assertTrue(destroyed.getMessage(),
					destroyed.getMessage().contains("\"reported\" belongs to a destroyed instruction set"));
			Assert.assertSame(cause, destroyed.getCause());
			Assert.assertNull(destroyed.getProgram());
		} finally {
			context.destroy();
		}
	}

	/**
	 * Loads the kernels of this class, destroys the context and checks that the loaded kernels
	 * were released. Nothing here refers to the loader once this method returns.
	 *
	 * @param compute the compute context to load with, which is destroyed
	 * @return a weak reference to the loader
	 */
	private WeakReference<CLOperatorSources> loadAndDestroy(CLComputeContext compute) {
		CLOperatorSources sources = compute.getFunctions();
		CLOperatorMap loaded = sources.getOperators(getClass());
		Assert.assertFalse(loaded.isDestroyed());

		compute.destroy();
		Assert.assertTrue(loaded.isDestroyed());
		return new WeakReference<>(sources);
	}

	/**
	 * Destroying a program releases its native program once, and destroying it again does not.
	 * The test holds a reference of its own to the native program, so that the references
	 * remaining can be counted after each call.
	 */
	@Test(timeout = 120000)
	public void programIsReleasedOnce() {
		CLDataContext context = startContext();

		try {
			CLProgram program = CLProgram.create((CLComputeContext) context.getComputeContexts().get(0),
					new OperationMetadata("fillIndex", "Writes the work item index"), SOURCE);
			cl_program handle = program.getProgram();
			Assert.assertFalse(program.isDestroyed());

			CL.clRetainProgram(handle);

			try {
				int references = referenceCount(handle);

				program.destroy();
				Assert.assertTrue(program.isDestroyed());
				Assert.assertEquals(references - 1, referenceCount(handle));

				program.destroy();
				Assert.assertTrue(program.isDestroyed());
				Assert.assertEquals(references - 1, referenceCount(handle));
			} finally {
				CL.clReleaseProgram(handle);
			}
		} finally {
			context.destroy();
		}
	}

	/**
	 * Starts a daemon thread, and waits up to 30 seconds until it waits for something or ends.
	 *
	 * @param name the name of the thread
	 * @param work what the thread does
	 * @return the started thread
	 */
	private static Thread startAndAwait(String name, Runnable work) {
		Thread thread = new Thread(work, name);
		thread.setDaemon(true);
		thread.start();

		long deadline = System.currentTimeMillis() + 30000;

		while (thread.getState() != Thread.State.WAITING && thread.getState() != Thread.State.TERMINATED
				&& System.currentTimeMillis() < deadline) {
			Thread.onSpinWait();
		}

		return thread;
	}

	/** Returns the number of references held to a native program. */
	private static int referenceCount(cl_program program) {
		int[] count = new int[1];
		CL.clGetProgramInfo(program, CL.CL_PROGRAM_REFERENCE_COUNT, Sizeof.cl_uint,
				Pointer.to(count), null);
		return count[0];
	}

	/** Returns the device of the command queue that the data context's own compute context uses. */
	private static cl_device_id queueDevice(CLDataContext context) {
		cl_device_id[] device = new cl_device_id[1];
		CL.clGetCommandQueueInfo(((CLComputeContext) context.getComputeContexts().get(0)).getClQueue(),
				CL.CL_QUEUE_DEVICE, Sizeof.cl_device_id, Pointer.to(device), null);
		return device[0];
	}

	/** Returns the number of references held to a command queue. */
	private static int referenceCount(cl_command_queue queue) {
		int[] count = new int[1];
		CL.clGetCommandQueueInfo(queue, CL.CL_QUEUE_REFERENCE_COUNT, Sizeof.cl_uint,
				Pointer.to(count), null);
		return count[0];
	}

	/**
	 * Compiles an instruction set and destroys it twice, checking that its operator reports the
	 * destruction. Nothing here refers to the instruction set once this method returns.
	 *
	 * @param compute the compute context to compile with
	 * @return a weak reference to the destroyed instruction set
	 */
	private WeakReference<InstructionSet> deliverAndDestroy(CLComputeContext compute) {
		InstructionSet instructions = compute.deliver(emptyScope("destroyed"));
		Execution operator = instructions.get("destroyed", 0);
		Assert.assertFalse(operator.isDestroyed());

		instructions.destroy();
		instructions.destroy();
		Assert.assertTrue(instructions.isDestroyed());
		Assert.assertTrue(operator.isDestroyed());
		return new WeakReference<>(instructions);
	}

	/**
	 * Returns a scope without arguments or statements.
	 *
	 * @param name the name of the scope
	 * @return the scope
	 */
	private Scope<?> emptyScope(String name) {
		return new Scope<>(name, new OperationMetadata(name, "Does nothing"));
	}

	/**
	 * Starts an OpenCL data context whose memory ceiling is {@link #BLOCKS_PER_CEILING} blocks.
	 * The test is skipped only in a run whose {@code AR_HARDWARE_DRIVER} does not select OpenCL.
	 * Where it does, by name or through the {@code *} wildcard, a host that could not start
	 * OpenCL fails the test.
	 *
	 * @return the data context, which the caller destroys
	 */
	private CLDataContext startContext() {
		DriverSelection selection = DriverSelection.parse(
				SystemUtils.getProperty("AR_HARDWARE_DRIVER", "*"),
				SystemUtils.isMacOS(), SystemUtils.isAarch64());
		Assume.assumeTrue("this run does not select the OpenCL backend",
				selection.getRequirements().stream()
						.map(ComputeRequirement::resolve).anyMatch(ComputeRequirement.CL::equals));
		Assert.assertTrue("This run selects the OpenCL backend, but it could not be started",
				Hardware.getLocalHardware().isAvailable(ComputeRequirement.CL));

		CLDataContext context = dataContext();
		context.init();
		return context;
	}

	/** Returns a data context with the ceiling under test, which has not been initialized. */
	private CLDataContext dataContext() {
		return new CLDataContext("test-cl-arguments", Precision.FP32,
				(long) BLOCKS_PER_CEILING * BLOCK_ELEMENTS, 1, CLMemoryProvider.Location.DEVICE);
	}

	/**
	 * Returns a data context, never initialized, whose compute contexts are all destroyed
	 * completely and then report a failure.
	 *
	 * @param created receives each compute context when it is created
	 * @return the data context
	 */
	private CLDataContext failingContext(Queue<CLComputeContext> created) {
		return new CLDataContext("test-cl-failing", Precision.FP32,
				BLOCK_ELEMENTS, 1, CLMemoryProvider.Location.DEVICE) {
			@Override
			protected ComputeContext<MemoryData> newContext(ComputeRequirement... expectations) {
				CLComputeContext compute = new CLComputeContext(this, null) {
					@Override
					public void destroy() {
						super.destroy();
						throw new IllegalStateException("context failed");
					}
				};
				created.add(compute);
				return compute;
			}
		};
	}

	/**
	 * Allocates a block, runs the operator on it and checks the result. The block is not released
	 * explicitly, and nothing here refers to it once this method returns.
	 *
	 * @param context  the data context to allocate from
	 * @param operator the operator to run
	 */
	private void dispatchToNewBlock(CLDataContext context, CLOperator operator) {
		Bytes block = Bytes.of(context.getMemoryProvider().allocate(BLOCK_ELEMENTS), BLOCK_ELEMENTS);
		operator.setGlobalWorkSize(BLOCK_ELEMENTS);
		operator.accept(new Object[] { block }, null).waitFor();
		assertEquals(BLOCK_ELEMENTS - 1.0, block.toDouble(BLOCK_ELEMENTS - 1));
	}

	/**
	 * A compute context that is destroyed in the middle of each delivery, after the compilation
	 * found it alive and before its program exists, and records the instruction sets released.
	 */
	private static class InterruptedDelivery extends CLComputeContext {
		/** The instruction sets that reported their release to this context. */
		private final List<CLOperatorMap> released = new ArrayList<>();

		/**
		 * Creates the context.
		 *
		 * @param context the data context, which has an OpenCL device
		 */
		InterruptedDelivery(CLDataContext context) { super(context, context.getClContext()); }

		/** Destroys this context. Called by a compilation just before it creates its program. */
		@Override
		protected Consumer<RunData> profileFor(String name) {
			destroy();
			return super.profileFor(name);
		}

		/** Records the released instruction set. */
		@Override
		protected void destroyed(CLOperatorMap instructions) {
			super.destroyed(instructions);
			released.add(instructions);
		}
	}

	/**
	 * A compute context that, when its first instruction set is released during its destruction,
	 * asks itself for its kernel source loader and records the refusal.
	 */
	private static class LoaderDuringDestruction extends CLComputeContext {
		/** The failure of the request for the loader, or null if the loader was handed out. */
		private IllegalStateException refusal;

		/** Whether the loader has been requested during the destruction. */
		private boolean requested;

		/**
		 * Creates the context.
		 *
		 * @param context the data context, which has an OpenCL device
		 */
		LoaderDuringDestruction(CLDataContext context) { super(context, context.getClContext()); }

		/** Requests the loader once, while this context is releasing its instruction sets. */
		@Override
		protected void destroyed(CLOperatorMap instructions) {
			super.destroyed(instructions);
			if (requested) return;

			requested = true;

			try {
				getFunctions();
			} catch (IllegalStateException e) {
				refusal = e;
			}
		}
	}

	/**
	 * A compute context that, when its first instruction set is released during its destruction,
	 * records what an operator of a later instruction set reports and asks the cache of operators
	 * for loaded kernels for the operator it cached earlier on this thread.
	 */
	private static class OperatorsDuringDestruction extends CLComputeContext {
		/** The key of the loaded kernel whose operator is cached. */
		private final DefaultExecutionKey key = new DefaultExecutionKey("destroyingContextRetiresOperators", 1);

		/** An instruction set that is released after the first. */
		private InstructionSet pendingInstructions;

		/** An operator of {@link #pendingInstructions}. */
		private Execution pending;

		/** Whether {@link #pendingInstructions} had been released when the first one was. */
		private boolean pendingProgramDestroyed;

		/** Whether {@link #pending} reported that it is destroyed when the first was released. */
		private boolean pendingReportedDestroyed;

		/** The failure of the request for the cached operator, or null if it was handed out. */
		private IllegalStateException refusal;

		/** Whether the first instruction set has been released. */
		private boolean observed;

		/**
		 * Creates the context.
		 *
		 * @param context the data context, which has an OpenCL device
		 */
		OperatorsDuringDestruction(CLDataContext context) { super(context, context.getClContext()); }

		/** Records the state of the pending operator and of the cache, once. */
		@Override
		protected void destroyed(CLOperatorMap instructions) {
			super.destroyed(instructions);
			if (observed) return;

			observed = true;
			pendingProgramDestroyed = pendingInstructions.isDestroyed();
			pendingReportedDestroyed = pending.isDestroyed();

			try {
				new CLInstructionsManager(this, CLOperatorArgumentReleaseTest.class).getOperator(key);
			} catch (IllegalStateException e) {
				refusal = e;
			}
		}
	}

	/** A compute context with two command queues, which fails whenever an instruction set is released. */
	private static class FailingRelease extends CLComputeContext {
		/**
		 * Creates the context, with a main queue and a kernel queue on the device the data
		 * context's own context uses.
		 *
		 * @param context the data context, which has an OpenCL device
		 */
		FailingRelease(CLDataContext context) {
			super(context, context.getClContext());
			init(queueDevice(context), queueDevice(context), false);
		}

		/** Reports a failure that names the released instruction set. */
		@Override
		protected void destroyed(CLOperatorMap instructions) {
			super.destroyed(instructions);
			throw new IllegalStateException("release failed: " + instructions.getName());
		}
	}

	/**
	 * A compute context with a command queue that, when an instruction set is released during its
	 * destruction, is destroyed by another thread as well, and records what that thread did.
	 */
	private static class OverlappingDestruction extends CLComputeContext {
		/** The queue of this context, which stays known here after the context drops it. */
		private final cl_command_queue queue;

		/** The state of the overlapping destruction's thread when this context stopped waiting. */
		private Thread.State overlappingState;

		/** The references held to the queue after the overlapping destruction. */
		private int overlappingReferences;

		/**
		 * Creates the context, with a queue on the device the data context's own context uses.
		 *
		 * @param context the data context, which has an OpenCL device
		 */
		OverlappingDestruction(CLDataContext context) {
			super(context, context.getClContext());
			init(queueDevice(context), null, false);
			this.queue = getClQueue();
		}

		/** Destroys this context on another thread, and waits for that destruction to end. */
		@Override
		protected void destroyed(CLOperatorMap instructions) {
			super.destroyed(instructions);

			Thread overlapping = new Thread(this::destroy, "overlapping destruction");
			overlapping.setDaemon(true);
			overlapping.start();

			try {
				overlapping.join(30000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
			}

			overlappingState = overlapping.getState();
			overlappingReferences = referenceCount(queue);
		}
	}

	/**
	 * A compute context that, in the middle of its first compilation and before the program exists,
	 * starts destroying its data context on another thread and records the state that thread
	 * reached: {@link Thread.State#WAITING} while it waits for the delivery, or
	 * {@link Thread.State#TERMINATED} if the destruction did not wait.
	 */
	private static class DestroyingDelivery extends CLComputeContext {
		/** The data context that is destroyed. */
		private final CLDataContext context;

		/** The thread destroying the data context, once started. */
		private Thread destroyer;

		/** The state the destroying thread reached during the delivery. */
		private Thread.State destroyerState;

		/**
		 * Whether the data context was marked destroyed when that state was observed. It is marked
		 * as soon as the destruction holds the lifecycle lock, so a wait that starts while it is
		 * unmarked can only be for that lock.
		 */
		private boolean destroyedDuringDelivery;

		/**
		 * Creates the context.
		 *
		 * @param context the data context, which has an OpenCL device
		 */
		DestroyingDelivery(CLDataContext context) {
			super(context, context.getClContext());
			this.context = context;
		}

		/** Starts destroying the data context, and waits until the destruction waits or ends. */
		@Override
		protected Consumer<RunData> profileFor(String name) {
			if (destroyer == null) {
				destroyer = startAndAwait("destroy " + context.getName(), context::destroy);
				destroyerState = destroyer.getState();
				destroyedDuringDelivery = context.isDestroyed();
			}

			return super.profileFor(name);
		}
	}
}
