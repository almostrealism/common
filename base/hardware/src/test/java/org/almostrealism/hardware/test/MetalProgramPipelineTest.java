/*
 * Copyright 2026 Michael Murray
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

import io.almostrealism.profile.OperationMetadata;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.metal.MTLComputePipelineState;
import org.almostrealism.hardware.metal.MTLDevice;
import org.almostrealism.hardware.metal.MTLFunction;
import org.almostrealism.hardware.metal.MetalComputeContext;
import org.almostrealism.hardware.metal.MetalDataContext;
import org.almostrealism.hardware.metal.MetalProgram;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests that a {@link MetalProgram} reports a compiler failure at either of the two stages at which
 * Metal compiles a kernel: the function made from the source, and the pipeline made from the
 * function. A device that answers the way the native calls do after a failure, with no object,
 * stands in for Metal, so the test runs on every host.
 *
 * <p>This does not extend {@code TestSuiteBase}, which lives in the engine layer above this
 * module.</p>
 */
public class MetalProgramPipelineTest {
	/** The pointer of the stand-in objects, which no native call ever receives. */
	private static final long POINTER = 1L;

	/**
	 * Returns a program for a device whose compiler produces the given pointers.
	 *
	 * @param function the pointer to the function, zero for a failure
	 * @param pipeline the pointer to the pipeline, zero for a failure
	 * @return the program, not yet compiled
	 */
	private MetalProgram program(long function, long pipeline) {
		MTLDevice device = new MTLDevice(POINTER) {
			@Override
			public MTLFunction newFunction(String func, String src) { return new MTLFunction(function); }

			@Override
			public MTLComputePipelineState newComputePipelineState(MTLFunction function) {
				return new MTLComputePipelineState(pipeline);
			}
		};

		MetalDataContext data = new MetalDataContext("test-metal", 1024L * 1024, 1024);
		MetalComputeContext context = new MetalComputeContext(data) {
			@Override
			public MTLDevice getMtlDevice() { return device; }
		};

		return new MetalProgram(context,
				new OperationMetadata("kernelName", "Kernel that is never run"), "kernelName", "");
	}

	/** A pipeline the compiler could not create is reported, naming the kernel, rather than returned. */
	@Test(timeout = 30000)
	public void failedPipelineIsReported() {
		MetalProgram program = program(POINTER, 0);
		program.compile();

		HardwareException failure =
				Assert.assertThrows(HardwareException.class, program::newComputePipelineState);
		Assert.assertTrue(failure.getMessage().contains("kernelName"));
	}

	/** A function the compiler could not create is reported, naming the kernel. */
	@Test(timeout = 30000)
	public void failedFunctionIsReported() {
		HardwareException failure =
				Assert.assertThrows(HardwareException.class, () -> program(0, POINTER).compile());
		Assert.assertTrue(failure.getMessage().contains("kernelName"));
	}

	/** A pipeline the compiler did create is returned. */
	@Test(timeout = 30000)
	public void createdPipelineIsReturned() {
		MetalProgram program = program(POINTER, POINTER);
		program.compile();
		Assert.assertEquals(POINTER, program.newComputePipelineState().getNativePointer());
	}
}
