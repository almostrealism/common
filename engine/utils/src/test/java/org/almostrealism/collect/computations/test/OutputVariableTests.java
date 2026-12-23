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

package org.almostrealism.collect.computations.test;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.kernel.DefaultKernelStructureContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.scope.ArrayVariable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionProducerComputationBase;
import org.almostrealism.collect.computations.CollectionSumComputation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Tests the output variable of a computation, which is typed as an {@link ArrayVariable} so that
 * the code reading it in a kernel needs no cast: the output of a
 * {@link CollectionProducerComputationBase} is its first argument, it exists only once the
 * arguments of the computation have been prepared, and an argument produced by the computation
 * delegates to it.
 */
public class OutputVariableTests extends TestSuiteBase {

	/**
	 * Returns a sum of the rows of a fixed matrix.
	 *
	 * @return the sum computation
	 */
	private CollectionSumComputation rowSum() {
		PackedCollection matrix = pack(1.0, 2.0, 3.0, 4.0).reshape(shape(2, 2));
		return new CollectionSumComputation(cp(matrix).traverse(1));
	}

	/**
	 * Prepares the scope of the given computation, as compiling it into a kernel does.
	 *
	 * @param computation the computation to prepare
	 */
	private static void prepare(CollectionProducerComputationBase computation) {
		MemoryDataArgumentMap arguments = MemoryDataArgumentMap.create(
				Hardware.getLocalHardware().getComputeContext(), null);
		computation.prepareScope(arguments, new DefaultKernelStructureContext());
	}

	/**
	 * Once its scope is prepared, the output variable of a collection computation is the
	 * argument for its first input, and it can be addressed as an array of {@link Double}
	 * elements.
	 */
	@Test(timeout = 60000)
	public void outputVariableIsFirstArgument() {
		CollectionSumComputation sum = rowSum();
		prepare(sum);

		ArrayVariable<Double> output = sum.getOutputVariable();
		Assert.assertNotNull(output);
		Assert.assertSame(sum.getArgument(0), output);
		Assert.assertNotSame(sum.getArgument(1), output);
		Assert.assertNotNull(output.reference(e(1)));
	}

	/**
	 * Before its arguments are prepared a computation has no argument for its output, so the
	 * output variable is not silently reported as absent: asking for it fails.
	 */
	@Test(timeout = 60000)
	public void unpreparedComputationHasNoOutputVariable() {
		CollectionSumComputation sum = rowSum();
		try {
			sum.getOutputVariable();
			Assert.fail("an unprepared computation reported an output variable");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}

	/**
	 * An argument whose producer is a prepared computation delegates to the root of that
	 * computation's output variable, at the output's offset, rather than introducing a new
	 * variable the result would have to be copied into.
	 */
	@Test(timeout = 60000)
	public void argumentDelegatesToProducerOutput() {
		CollectionSumComputation sum = rowSum();
		prepare(sum);

		ArrayVariable<Double> output = sum.getOutputVariable();
		ArrayVariable<Double> arg = new ArrayVariable<>("consumerInput",
				(Supplier) sum);
		ArgumentProvider.processOutputVariableDelegation(arg);

		Assert.assertSame(output.getRootDelegate(), arg.getDelegate());
		Assert.assertEquals(output.getOffset(),
				arg.getDelegateOffset().intValue().orElseThrow());
		Assert.assertEquals("consumerInput", arg.getName());
	}

	/**
	 * An argument whose producer is not a computation has no output variable to delegate to,
	 * so it is left as it was.
	 */
	@Test(timeout = 60000)
	public void argumentOfNonComputationIsUnchanged() {
		PackedCollection value = pack(1.0, 2.0);
		ArrayVariable<Double> arg = new ArrayVariable<>("plainInput",
				(Supplier) () -> (Evaluable) args -> value);
		ArgumentProvider.processOutputVariableDelegation(arg);

		Assert.assertNull(arg.getDelegate());
		Assert.assertNull(arg.getDelegateOffset());
		Assert.assertEquals("plainInput", arg.getName());
	}
}
