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
	 * Destroys an operation compiled while {@link ScopeSettings#enableInstructionSetReuse} was off
	 * after the setting has been restored. A compute context caches the instruction set under a key
	 * that depends on that setting, so the destroy must find the entry it actually stored rather than
	 * recomputing the key; otherwise the GPU contexts refused the destroy and every later eviction of
	 * such an instruction set failed the compilation that triggered it.
	 *
	 * <p>The instruction set manager of the compiled operation is destroyed directly before the
	 * {@link HardwareEvaluable}, because the evaluable releases its kernel through a
	 * {@link org.almostrealism.hardware.ctx.ContextSpecific} that logs and discards a failure, which
	 * would let a refused destroy pass unnoticed. The defect lives
	 * in the CUDA and Metal compute contexts, so the test only detects it when one of them compiles the
	 * kernel (for example with {@code AR_HARDWARE_DRIVER=mtl}).</p>
	 */
	@Test(timeout = 30000)
	public void destroyAfterReuseSettingChanges() {
		int n = 6;

		PackedCollection a = new PackedCollection(shape(n)).randFill().traverseEach();
		PackedCollection b = new PackedCollection(shape(n)).randFill().traverseEach();

		boolean reuse = ScopeSettings.enableInstructionSetReuse;
		Evaluable<PackedCollection> ev;

		ScopeSettings.enableInstructionSetReuse = false;

		try {
			ev = add(cp(a), cp(b)).get();
			PackedCollection out = ev.evaluate();

			for (int i = 0; i < n; i++) {
				assertEquals(a.toDouble(i) + b.toDouble(i), out.toDouble(i));
			}
		} finally {
			ScopeSettings.enableInstructionSetReuse = reuse;
		}

		AcceleratedComputationOperation<?> operation = (AcceleratedComputationOperation<?>)
				((HardwareEvaluable<PackedCollection>) ev).getKernel().getValue();
		operation.getInstructionSetManager().destroy();
		((Destroyable) ev).destroy();

		PackedCollection out = add(cp(a), cp(b)).get().evaluate();

		for (int i = 0; i < n; i++) {
			assertEquals(a.toDouble(i) + b.toDouble(i), out.toDouble(i));
		}
	}
}
