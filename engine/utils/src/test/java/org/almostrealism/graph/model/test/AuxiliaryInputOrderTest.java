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

package org.almostrealism.graph.model.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.CellularLayer;
import org.almostrealism.layers.LayerFeatures;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Pins the execution order of auxiliary inputs documented on {@link Model#addInput}: a compiled
 * forward pass runs the auxiliary inputs in reverse order of addition, and all of them before the
 * main chain.
 *
 * <p>The model has two auxiliary inputs. The second one added copies its input {@code v} into a
 * collection {@code b}; the first one added computes {@code u + b} into a collection {@code a};
 * the main chain computes {@code x + a}. Only when the order holds does the first pass, on fresh
 * zero-filled collections, produce {@code x + u + v}: in any other order {@code a} or {@code b}
 * would still be zero when read.</p>
 */
public class AuxiliaryInputOrderTest extends TestSuiteBase implements LayerFeatures {
	/** Size of every input and intermediate collection. */
	private static final int SIZE = 4;

	/** The main chain reads what both auxiliary inputs write, on the very first pass. */
	@Test(timeout = 120000)
	public void auxiliaryInputsRunInReverseOrderBeforeMainChain() {
		TraversalPolicy shape = shape(SIZE);
		PackedCollection a = new PackedCollection(shape);
		PackedCollection b = new PackedCollection(shape);

		Model model = new Model(shape);

		CellularLayer first = layer("readsB", shape, shape, in -> c(in).add(cp(b)));
		first.andThen(into(a));
		model.addInput(first);

		CellularLayer second = layer("writesB", shape, shape, in -> c(in));
		second.andThen(into(b));
		model.addInput(second);

		model.add(layer("readsA", shape, shape, in -> c(in).add(cp(a))));

		PackedCollection x = pack(1, 2, 3, 4);
		PackedCollection u = pack(10, 20, 30, 40);
		PackedCollection v = pack(100, 200, 300, 400);

		CompiledModel compiled = model.compile(false);
		try {
			PackedCollection out = compiled.forward(x, u, v);
			Assert.assertArrayEquals(new double[] {100, 200, 300, 400}, b.doubleStream().toArray(), 0.0);
			Assert.assertArrayEquals(new double[] {110, 220, 330, 440}, a.doubleStream().toArray(), 0.0);
			Assert.assertArrayEquals(new double[] {111, 222, 333, 444}, out.doubleStream().toArray(), 0.0);
		} finally {
			compiled.destroy();
			a.destroy();
			b.destroy();
		}
	}
}
