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
import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ScopeSettings;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.AcceleratedComputationOperation;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.computations.HardwareEvaluable;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;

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
	 * Compiles two distinct operations with the same structure and counts how many times a compute
	 * context compiles a kernel for them. With {@link ScopeSettings#enableInstructionSetReuse} on, the
	 * second operation must share the instruction set of the first, so exactly one kernel is compiled;
	 * with it off, each operation compiles its own. Reuse is decided by the shared instruction cache of
	 * {@link org.almostrealism.hardware.DefaultComputer}, keyed by signature, before any compute
	 * context is asked to compile, so the key under which a context stores its compiled instruction
	 * sets cannot change this count.
	 *
	 * <p>The first operation is evaluated again after the second has been compiled, so a context
	 * that replaced or destroyed the first instruction set when compiling the second would fail
	 * here as well.</p>
	 */
	@Test(timeout = 30000)
	public void structurallyIdenticalOperationsCompileOnce() {
		int n = 6;

		PackedCollection a = new PackedCollection(shape(n)).randFill().traverseEach();
		PackedCollection b = new PackedCollection(shape(n)).randFill().traverseEach();
		PackedCollection c = new PackedCollection(shape(n)).randFill().traverseEach();

		AtomicInteger compilations = new AtomicInteger();
		CompilationTimingListener previous = AbstractComputeContext.compilationTimingListener;
		AbstractComputeContext.compilationTimingListener =
				(metadata, arguments, code, nanos) -> compilations.incrementAndGet();

		Hardware.getLocalHardware().getComputer().evictAllInstructions();

		try {
			Evaluable<PackedCollection> first = add(cp(a), cp(b)).get();
			assertSum(a, b, first.evaluate());

			Evaluable<PackedCollection> second = add(cp(c), cp(b)).get();
			assertSum(c, b, second.evaluate());

			assertSum(a, b, first.evaluate());
		} finally {
			AbstractComputeContext.compilationTimingListener = previous;
		}

		int expected = ScopeSettings.enableInstructionSetReuse ? 1 : 2;
		assertEquals(expected, compilations.get());
	}

	/**
	 * Two element-wise roundings of different collections share one kernel, so a graph that rounds,
	 * such as a table lookup by a rounded index, is not compiled again each time it is built.
	 */
	@Test(timeout = 30000)
	public void roundingCompilesOnce() {
		PackedCollection a = PackedCollection.of(-1.5, -0.2, 0.5, 2.4);
		PackedCollection b = PackedCollection.of(3.7, -2.6, 0.1, 1.5);
		AtomicInteger compilations = new AtomicInteger();

		Hardware.getLocalHardware().getComputer().evictAllInstructions();
		AbstractComputeContext.observeCompilations(
				(metadata, arguments, code, nanos) -> compilations.incrementAndGet(), () -> {
					Assert.assertArrayEquals(new double[] { -1.0, 0.0, 1.0, 2.0 },
							round(cp(a)).evaluate().toArray(), 0.0);
					Assert.assertArrayEquals(new double[] { 4.0, -3.0, 0.0, 2.0 },
							round(cp(b)).evaluate().toArray(), 0.0);
					return null;
				});

		assertEquals(ScopeSettings.enableInstructionSetReuse ? 1 : 2, compilations.get());
	}

	/** Asserts that {@code out} holds the element-wise sum of {@code x} and {@code y}. */
	private void assertSum(PackedCollection x, PackedCollection y, PackedCollection out) {
		for (int i = 0; i < x.getMemLength(); i++) {
			assertEquals(x.toDouble(i) + y.toDouble(i), out.toDouble(i));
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
