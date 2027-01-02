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

import io.almostrealism.code.Execution;
import io.almostrealism.code.InstructionSet;
import io.almostrealism.code.Precision;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.cl.CLComputeContext;
import org.almostrealism.hardware.cl.CLDataContext;
import org.almostrealism.hardware.cl.CLMemoryProvider;
import org.almostrealism.hardware.cl.CLOperator;
import org.almostrealism.hardware.cl.CLProgram;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * Tests that a {@link CLOperator} does not keep the memory it was last dispatched with allocated.
 * Compiled operators are cached and outlive most of the memory they are used on, so one that
 * refers to its last arguments holds their device memory until its program is destroyed.
 * Also tests that a {@link CLComputeContext} does not keep an instruction set that has been
 * destroyed.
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
	 * The test is skipped only where this run started no OpenCL backend; a run that names
	 * OpenCL as its driver and cannot start it fails when {@link Hardware} is initialized.
	 *
	 * @return the data context, which the caller destroys
	 */
	private CLDataContext startContext() {
		Assume.assumeTrue("requires the OpenCL backend",
				Hardware.getLocalHardware().isAvailable(ComputeRequirement.CL));

		CLDataContext context = new CLDataContext("test-cl-arguments", Precision.FP32,
				(long) BLOCKS_PER_CEILING * BLOCK_ELEMENTS, 1, CLMemoryProvider.Location.DEVICE);
		context.init();
		return context;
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
}
