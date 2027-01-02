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
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.model.ModelFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests of {@link Model#addSetup}: the setup of something a model's blocks read but do not own
 * runs when the model is compiled, before the blocks' own setup, and is not destroyed with the
 * model.
 */
public class ModelSetupDependencyTest extends TestSuiteBase implements ModelFeatures {

	/**
	 * A dense layer is built over weights that are all zero; the dependency added to the model
	 * fills them with an identity scaled by three. Compiling the model, with nothing run by the
	 * caller, fills the weights, so the forward pass reads the filled values.
	 */
	@Test(timeout = 120000)
	public void compilingRunsTheAddedSetup() {
		TraversalPolicy row = shape(1, 4);
		PackedCollection weights = new PackedCollection(shape(4, 4));
		PackedCollection filled = identity(4).multiply(3.0).evaluate();

		Model model = new Model(row);
		model.add(dense(row, weights, null, false));
		Assert.assertSame(model, model.addSetup(() -> {
			OperationList fill = new OperationList("fill weights");
			fill.add(a(cp(weights.each()), cp(filled.each())));
			return fill;
		}));

		Assert.assertEquals("weights are zero before the model is compiled",
				0.0, weights.toDouble(0), 0.0);

		CompiledModel compiled = model.compile(false);
		try {
			double[] output = compiled.forward(pack(1.0, -2.0, 0.5, 4.0).reshape(row)).toArray();
			Assert.assertArrayEquals(new double[] {3.0, -6.0, 1.5, 12.0}, output, 1e-6);
			Assert.assertArrayEquals(filled.toArray(), weights.toArray(), 0.0);
		} finally {
			compiled.destroy();
		}

		Assert.assertArrayEquals("the weights outlive the model", filled.toArray(), weights.toArray(), 0.0);
		weights.destroy();
		filled.destroy();
	}

	/**
	 * Dependencies run in the order they were added, and ahead of the blocks' setup: two
	 * dependencies that each write the same weight leave the value of the later one.
	 */
	@Test(timeout = 120000)
	public void dependenciesRunInOrderBeforeTheBlocks() {
		TraversalPolicy row = shape(1, 2);
		PackedCollection weights = new PackedCollection(shape(2, 2));
		PackedCollection first = identity(2).multiply(2.0).evaluate();
		PackedCollection second = identity(2).multiply(-5.0).evaluate();

		Model model = new Model(row);
		model.add(dense(row, weights, null, false));
		model.addSetup(() -> a(cp(weights.each()), cp(first.each())));
		model.addSetup(() -> a(cp(weights.each()), cp(second.each())));

		CompiledModel compiled = model.compile(false);
		try {
			double[] output = compiled.forward(pack(1.0, 3.0).reshape(row)).toArray();
			Assert.assertArrayEquals(new double[] {-5.0, -15.0}, output, 1e-6);
		} finally {
			compiled.destroy();
		}

		weights.destroy();
		first.destroy();
		second.destroy();
	}
}
