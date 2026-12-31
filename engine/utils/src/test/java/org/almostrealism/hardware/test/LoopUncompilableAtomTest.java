/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.hardware.test;

import io.almostrealism.code.Computation;
import io.almostrealism.compute.Process;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.computations.Loop;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.function.Supplier;

/**
 * Verifies that a {@link Loop} whose atom is an {@link OperationList} that cannot be compiled
 * into one kernel (it holds operations that are not computations) still performs every
 * iteration, rather than failing to compile. Optimization leaves a loop with such an atom when
 * it isolates the operations of a deep atom.
 */
public class LoopUncompilableAtomTest extends TestSuiteBase {
	/** Number of iterations of each loop. */
	private static final int ITERATIONS = 5;

	/**
	 * Returns a list that adds one to the state and that cannot be compiled into a kernel,
	 * because its assignment is isolated, as optimization isolates the operations of a deep
	 * atom.
	 *
	 * @param state the state the list increments
	 * @return the list
	 */
	private OperationList isolatedIncrement(PackedCollection state) {
		Supplier<Runnable> increment = a(p(state), cp(state).add(1.0));
		OperationList atom = new OperationList("Isolated increment");
		atom.add((Supplier<Runnable>) ((Process<?, ?>) increment).isolate());
		return atom;
	}

	/** A loop whose atom cannot be compiled runs the atom once per iteration. */
	@Test(timeout = 60000)
	public void anAtomThatCannotBeCompiledIsRepeated() {
		try (PackedCollection state = pack(0.0)) {
			OperationList atom = isolatedIncrement(state);
			Assert.assertFalse("The atom cannot be compiled into a kernel", Loop.isCompilable(atom));

			new Loop(atom, ITERATIONS).get().run();
			Assert.assertEquals(ITERATIONS, state.toDouble(0), 1e-9);
		}
	}

	/**
	 * A loop requested over an atom that cannot be compiled is not a computation, so a list
	 * holding it is not compiled into one kernel, and it runs the atom once per iteration.
	 */
	@Test(timeout = 60000)
	public void aRequestedLoopOverAnAtomThatCannotBeCompiledIsRepeated() {
		try (PackedCollection state = pack(0.0)) {
			Supplier<Runnable> loop = lp(isolatedIncrement(state), ITERATIONS);
			Assert.assertFalse(loop instanceof Computation);

			loop.get().run();
			Assert.assertEquals(ITERATIONS, state.toDouble(0), 1e-9);
		}
	}

	/**
	 * When optimization gives a loop an atom that cannot be compiled, the loop it generates
	 * still runs every iteration.
	 */
	@Test(timeout = 60000)
	public void aLoopGeneratedOverAnAtomThatCannotBeCompiledIsRepeated() {
		try (PackedCollection state = pack(0.0)) {
			Loop loop = new Loop(a(p(state), cp(state).add(1.0)), ITERATIONS);
			Process<?, Runnable> generated = loop.generate(List.of(isolatedIncrement(state)));

			generated.get().run();
			Assert.assertEquals(ITERATIONS, state.toDouble(0), 1e-9);
		}
	}

	/** A loop whose atom can be compiled is still compiled and runs every iteration. */
	@Test(timeout = 60000)
	public void aCompilableAtomIsLooped() {
		try (PackedCollection state = pack(0.0)) {
			OperationList atom = new OperationList("Compilable increment");
			atom.add(a(p(state), cp(state).add(1.0)));
			Assert.assertTrue(Loop.isCompilable(atom));

			new Loop(atom, ITERATIONS).get().run();
			Assert.assertEquals(ITERATIONS, state.toDouble(0), 1e-9);
		}
	}
}
