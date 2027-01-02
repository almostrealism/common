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

package org.almostrealism.graph.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.PassThroughCell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.graph.TimeCell;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.layers.BackPropagationCell;
import org.almostrealism.layers.GradientAccumulationCell;
import org.almostrealism.model.SequentialBlock;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Pins the receptor-replacement warning behavior that every
 * {@link Cell#setReceptor(Receptor)} implementation in the graph shares, now
 * consolidated onto {@link Cell#warnReceptorReplacement(ConsoleFeatures, Receptor)}.
 *
 * <p>The idiom was previously copied across every cell and block. Two copies had
 * diverged — the {@code Cell.of(Function)} transformation cell (the most common cell
 * factory) and {@link BackPropagationCell} warned on every replacement, omitting the
 * {@link Cell#cellWarnings} guard that the other copies applied. These tests confirm
 * the consolidated method gates on the flag and that the two formerly-divergent call
 * sites now warn identically to a gated sibling, while still storing the new receptor.</p>
 */
public class ReceptorReplacementWarningTest extends TestSuiteBase {

	/** Creates a no-op receptor usable as a replacement target. */
	private static Receptor<PackedCollection> receptor() {
		return protein -> new OperationList();
	}

	/**
	 * Replaces the receptor on the given cell (setting it twice so the second call is a
	 * replacement) and counts the receptor-replacement warnings that reach the root console.
	 */
	private int warningsOnReplacement(Cell<PackedCollection> cell) {
		List<String> captured = new ArrayList<>();
		Consumer<String> listener = line -> {
			if (line.contains("Replacing receptor")) captured.add(line);
		};

		Console.root().addListener(listener);

		try {
			cell.setReceptor(receptor());
			cell.setReceptor(receptor());
		} finally {
			Console.root().removeListener(listener);
		}

		return captured.size();
	}

	/**
	 * The consolidated method warns only when a receptor is already attached and cell
	 * warnings are enabled; a null existing receptor never warns regardless of the flag.
	 *
	 * <p>Both flag configurations are asserted explicitly through the flag-injecting
	 * overload so the enabled and disabled paths are each exercised, independently of the
	 * process-wide {@link Cell#cellWarnings} default that the JVM happened to start with.
	 * The no-flag convenience is then confirmed to delegate to that default.</p>
	 */
	@Test(timeout = 30000)
	public void methodGatesOnFlagAndNullReceptor() {
		List<String> captured = new ArrayList<>();
		ConsoleFeatures sink = new ConsoleFeatures() {
			@Override
			public void warn(String message) { captured.add(message); }
		};

		Cell.warnReceptorReplacement(sink, null, true);
		assertEquals(0, captured.size());

		Cell.warnReceptorReplacement(sink, receptor(), true);
		assertEquals(1, captured.size());

		captured.clear();

		Cell.warnReceptorReplacement(sink, receptor(), false);
		assertEquals(0, captured.size());

		Cell.warnReceptorReplacement(sink, null, false);
		assertEquals(0, captured.size());

		captured.clear();

		Cell.warnReceptorReplacement(sink, receptor());
		assertEquals(Cell.cellWarnings ? 1 : 0, captured.size());
	}

	/**
	 * The {@code Cell.of(Function)} transformation cell, formerly warning unconditionally,
	 * now warns identically to its gated {@code Cell.of(Factor)} sibling and still stores
	 * the latest receptor.
	 */
	@Test(timeout = 30000)
	public void transformationCellWarnsLikeGatedSibling() {
		Cell<PackedCollection> gated = Cell.of((Factor<PackedCollection>) in -> in);
		Cell<PackedCollection> consolidated =
				Cell.of((Function<Producer<PackedCollection>, Producer<PackedCollection>>) in -> in);

		assertEquals(warningsOnReplacement(gated), warningsOnReplacement(consolidated));

		Receptor<PackedCollection> latest = receptor();
		consolidated.setReceptor(receptor());
		consolidated.setReceptor(latest);
		assertTrue(latest == consolidated.getReceptor());
	}

	/**
	 * The cell returned by {@link Cell#andThen(Cell)} sets and reads the receptor of the last cell of
	 * the chain, while the first cell keeps the second as its own receptor.
	 */
	@Test(timeout = 30000)
	public void chainedCellReadsTheReceptorOfItsLastCell() {
		Cell<PackedCollection> first = Cell.of((Factor<PackedCollection>) in -> in);
		Cell<PackedCollection> last = Cell.of((Factor<PackedCollection>) in -> in);
		Cell<PackedCollection> chain = first.andThen(last);
		assertTrue(chain.getReceptor() == null);

		Receptor<PackedCollection> receptor = receptor();
		chain.setReceptor(receptor);
		assertTrue(receptor == chain.getReceptor());
		assertTrue(receptor == last.getReceptor());
		assertTrue(last == first.getReceptor());
	}

	/**
	 * Every cell of the graph that keeps the receptor it is given returns it from
	 * {@link Cell#getReceptor()}: a caller that chains a receptor after the existing one, or puts the
	 * existing one back, as compiling a model does, would otherwise discard it.
	 */
	@Test(timeout = 60000)
	public void cellsReturnTheReceptorTheyKeep() {
		TraversalPolicy shape = shape(3);
		SequentialBlock filled = new SequentialBlock(shape);
		filled.add(dense(3));

		Map<String, Cell<PackedCollection>> cells = new LinkedHashMap<>();
		cells.put("pass through", new PassThroughCell<>());
		cells.put("time", new TimeCell());
		cells.put("gradient accumulation", new GradientAccumulationCell("test", shape));
		cells.put("back propagation", new BackPropagationCell("test",
				(gradient, input, next) -> new OperationList()));
		cells.put("backward of a layer", dense(3).apply(shape).getBackward());
		cells.put("backward of an empty chain", new SequentialBlock(shape).getBackward());
		cells.put("backward of a chain", filled.getBackward());
		cells.put("backward of a composed layer", compose("test", new SequentialBlock(shape),
				(in, other) -> multiply(in, other)).apply(shape).getBackward());

		cells.forEach((name, cell) -> {
			Receptor<PackedCollection> receptor = receptor();
			cell.setReceptor(receptor);
			Assert.assertSame(name, receptor, cell.getReceptor());
		});

		Assert.assertSame(filled.firstBlock().getBackward().getReceptor(), filled.getBackward().getReceptor());
	}

	/**
	 * {@link BackPropagationCell}, formerly warning unconditionally, now warns identically
	 * to a gated sibling cell.
	 */
	@Test(timeout = 30000)
	public void backPropagationCellWarnsLikeGatedSibling() {
		Cell<PackedCollection> gated = Cell.of((Factor<PackedCollection>) in -> in);
		BackPropagationCell backprop = new BackPropagationCell("test",
				(gradient, input, next) -> new OperationList());

		assertEquals(warningsOnReplacement(gated), warningsOnReplacement(backprop));
	}
}
