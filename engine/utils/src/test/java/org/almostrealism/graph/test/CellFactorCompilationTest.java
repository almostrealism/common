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

package org.almostrealism.graph.test;

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies when {@link Cell#toFactor()} compiles the cell's operation. Requesting the
 * evaluable of the resultant must not compile it, because a kernel that takes the
 * resultant as an argument requests that evaluable while it is still preparing its own
 * arguments. The operation is compiled on the first evaluation, exactly once, and run
 * on every evaluation.
 */
public class CellFactorCompilationTest extends TestSuiteBase {

	/**
	 * Builds a cell that forwards its input to its receptor and counts how often its
	 * operation is compiled ({@link java.util.function.Supplier#get()}) and run.
	 *
	 * @param compiles counter of compilations
	 * @param runs     counter of runs
	 * @return the counting cell
	 */
	private static Cell<PackedCollection> countingCell(AtomicInteger compiles, AtomicInteger runs) {
		return Cell.of((Producer<PackedCollection> in, Receptor<PackedCollection> r) -> {
			r.push(in);
			return () -> {
				compiles.incrementAndGet();
				return runs::incrementAndGet;
			};
		});
	}

	/**
	 * Obtaining the evaluable compiles nothing; the first evaluation compiles once and
	 * runs once, and later evaluations reuse the compiled operation.
	 */
	@Test(timeout = 30000)
	public void compilesOnFirstEvaluationOnly() {
		AtomicInteger compiles = new AtomicInteger();
		AtomicInteger runs = new AtomicInteger();

		try (PackedCollection value = pack(1.0, 2.0, 3.0)) {
			Producer<PackedCollection> resultant = countingCell(compiles, runs).apply(p(value));
			Evaluable<PackedCollection> ev = resultant.get();

			Assert.assertEquals(0, compiles.get());
			Assert.assertEquals(0, runs.get());

			PackedCollection first = ev.evaluate();
			Assert.assertEquals(1, compiles.get());
			Assert.assertEquals(1, runs.get());
			Assert.assertEquals(3, first.getMemLength());
			Assert.assertEquals(1.0, first.toDouble(0), 1e-9);
			Assert.assertEquals(3.0, first.toDouble(2), 1e-9);

			ev.evaluate();
			ev.evaluate();
			Assert.assertEquals(1, compiles.get());
			Assert.assertEquals(3, runs.get());
		}
	}

	/**
	 * Each evaluable obtained from the resultant compiles its own operation, so two
	 * evaluables never share a compilation, and one that is never evaluated never compiles.
	 */
	@Test(timeout = 30000)
	public void separateEvaluablesCompileIndependently() {
		AtomicInteger compiles = new AtomicInteger();
		AtomicInteger runs = new AtomicInteger();

		try (PackedCollection value = pack(4.0)) {
			Producer<PackedCollection> resultant = countingCell(compiles, runs).apply(p(value));
			Evaluable<PackedCollection> a = resultant.get();
			Evaluable<PackedCollection> b = resultant.get();
			resultant.get();

			Assert.assertEquals(0, compiles.get());

			Assert.assertEquals(4.0, a.evaluate().toDouble(0), 1e-9);
			Assert.assertEquals(1, compiles.get());

			Assert.assertEquals(4.0, b.evaluate().toDouble(0), 1e-9);
			Assert.assertEquals(2, compiles.get());
			Assert.assertEquals(2, runs.get());
		}
	}

	/**
	 * The output a cell pushes to its receptor is optimized before it is compiled, whether it is
	 * pushed when the operation is built or only when the operation is compiled, so that
	 * {@link Process#optimize()} decides its kernel boundaries. Either way it is optimized once,
	 * however often the evaluable is evaluated.
	 */
	@Test(timeout = 30000)
	public void outputIsOptimizedBeforeCompilation() {
		try (PackedCollection value = pack(5.0)) {
			AtomicInteger optimized = new AtomicInteger();

			Cell<PackedCollection> early = Cell.of((Producer<PackedCollection> in, Receptor<PackedCollection> r) -> {
				r.push(new OptimizationCountingProducer(in, optimized));
				return () -> () -> { };
			});
			Evaluable<PackedCollection> earlyOutput = early.apply(p(value)).get();
			for (int i = 0; i < 3; i++) {
				Assert.assertEquals(5.0, earlyOutput.evaluate().toDouble(0), 1e-9);
				Assert.assertEquals(1, optimized.get());
			}

			Cell<PackedCollection> late = Cell.of((Producer<PackedCollection> in, Receptor<PackedCollection> r) ->
				() -> r.push(new OptimizationCountingProducer(in, optimized)).get());
			Evaluable<PackedCollection> lateOutput = late.apply(p(value)).get();
			for (int i = 0; i < 3; i++) {
				Assert.assertEquals(5.0, lateOutput.evaluate().toDouble(0), 1e-9);
				Assert.assertEquals(2, optimized.get());
			}
		}
	}

	/** A producer that is a {@link Process} and counts how often it is optimized. */
	private static class OptimizationCountingProducer implements Producer<PackedCollection>,
			Process<Process<?, ?>, Evaluable<? extends PackedCollection>> {
		/** The producer that supplies the value. */
		private final Producer<PackedCollection> value;

		/** Counts the optimizations. */
		private final AtomicInteger optimized;

		/**
		 * Creates a producer of the given value.
		 *
		 * @param value     the producer that supplies the value
		 * @param optimized counts the optimizations
		 */
		OptimizationCountingProducer(Producer<PackedCollection> value, AtomicInteger optimized) {
			this.value = value;
			this.optimized = optimized;
		}

		@Override
		public Collection<Process<?, ?>> getChildren() { return List.of(); }

		@Override
		public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> optimize(ProcessContext ctx) {
			optimized.incrementAndGet();
			return this;
		}

		@Override
		public Evaluable<PackedCollection> get() { return (Evaluable<PackedCollection>) value.get(); }
	}
}
