/*
 * Copyright 2024 Michael Murray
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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationOperation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests for reusable instruction sets and hardware operations.
 */
public class ReusableInstructionSetTests extends TestSuiteBase {
	/**
	 * Tests reusable instruction set with add operation.
	 */
	@Test(timeout = 10000)
	public void add() {
		int n = 6;

		PackedCollection a = new PackedCollection(shape(n))
				.randFill().traverseEach();
		PackedCollection b = new PackedCollection(shape(n))
				.randFill().traverseEach();

		Producer<PackedCollection> sum = add(cp(a), cp(b));
		PackedCollection out = sum.get().evaluate();

		for (int i = 0; i < n; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), out.toDouble(i));
		}

		PackedCollection alt = new PackedCollection(shape(n))
				.randFill().traverseEach();

		sum = add(cp(alt), cp(b));
		out = sum.get().evaluate();

		for (int i = 0; i < n; i++) {
			assertEquals(alt.toDouble(i) + b.toDouble(i), out.toDouble(i));
		}
	}

	/**
	 * Destroys the instruction set of a compiled operation directly and then compiles the same
	 * structure again. A compute context must release the destroyed instruction set from its cache
	 * by identity, whatever {@link ScopeSettings#enableInstructionSetReuse} the JVM runs with;
	 * a context that refused the destroy would fail it here, and one that kept the destroyed entry
	 * would hand it to the recompilation, which would then evaluate incorrectly.
	 *
	 * <p>The instruction set manager of the compiled operation is destroyed directly before the
	 * {@link HardwareEvaluable}, because the evaluable releases its kernel through a
	 * {@link org.almostrealism.hardware.ctx.ContextSpecific} that logs and discards a failure, which
	 * would let a refused destroy pass unnoticed. The shared instruction cache is evicted between
	 * the two compilations so the second compiles a new instruction set. The CUDA and Metal compute
	 * contexts keep the cache this exercises, so the test reaches it only when one of them compiles
	 * the kernel (for example with {@code AR_HARDWARE_DRIVER=mtl}).</p>
	 */
	@Test(timeout = 30000)
	public void destroyThenRecompileSameStructure() {
		int n = 6;

		PackedCollection a = new PackedCollection(shape(n)).randFill().traverseEach();
		PackedCollection b = new PackedCollection(shape(n)).randFill().traverseEach();

		Evaluable<PackedCollection> ev = add(cp(a), cp(b)).get();
		PackedCollection out = ev.evaluate();

		for (int i = 0; i < n; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), out.toDouble(i));
		}

		AcceleratedComputationOperation<?> operation = (AcceleratedComputationOperation<?>)
				((HardwareEvaluable<PackedCollection>) ev).getKernel().getValue();
		operation.getInstructionSetManager().destroy();
		((Destroyable) ev).destroy();

		Hardware.getLocalHardware().getComputer().evictAllInstructions();

		PackedCollection alt = new PackedCollection(shape(n)).randFill().traverseEach();
		out = add(cp(alt), cp(b)).get().evaluate();

		for (int i = 0; i < n; i++) {
			assertEquals(alt.toDouble(i) + b.toDouble(i), out.toDouble(i));
		}
	}
}
