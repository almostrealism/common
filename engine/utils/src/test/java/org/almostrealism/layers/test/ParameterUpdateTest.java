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

package org.almostrealism.layers.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.DefaultGradientPropagation;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * Pins {@link ParameterUpdate#isAppliedTo}: every update is applied to writable memory unless it
 * is {@link ParameterUpdate#disabled()}, whose application is an empty operation list that leaves
 * the weights as they were, and stays so when it is made to exclude something else.
 */
public class ParameterUpdateTest extends TestSuiteBase {

	/** The factory updates and a caller-written lambda are all applied to writable memory. */
	@Test(timeout = 30000)
	public void updatesAreAppliedByDefault() {
		PackedCollection weights = PackedCollection.of(1.0, 2.0, 3.0);
		Assert.assertTrue(ParameterUpdate.scaled(0.1).isAppliedTo(weights));
		Assert.assertTrue(ParameterUpdate.scaled(cp(PackedCollection.of(0.5))).isAppliedTo(weights));
		Assert.assertTrue(ParameterUpdate.of(gradient -> gradient).isAppliedTo(weights));

		ParameterUpdate<PackedCollection> custom = (name, w, gradient) -> new OperationList();
		Assert.assertTrue(custom.isAppliedTo(weights));
	}

	/** A disabled update is applied to nothing, also when it excludes some other data. */
	@Test(timeout = 30000)
	public void disabledIsAppliedToNothing() {
		PackedCollection weights = PackedCollection.of(1.0, 2.0, 3.0);
		PackedCollection other = PackedCollection.of(4.0);
		Assert.assertFalse(ParameterUpdate.disabled().isAppliedTo(weights));
		Assert.assertFalse(ParameterUpdate.disabled().excluding(List.of(other)).isAppliedTo(weights));
	}

	/**
	 * {@link ParameterUpdate#isFrozen} freezes read-only memory whatever the update answers,
	 * including an update that claims to be applied to everything, and freezes writable memory
	 * only when the update is not applied to it; with no update only read-only memory is frozen.
	 */
	@Test(timeout = 30000)
	public void readOnlyMemoryIsFrozenWhateverTheUpdate() {
		PackedCollection writable = PackedCollection.of(1.0, 2.0);
		PackedCollection readOnly = new PackedCollection(2) {
			@Override
			public boolean isReadOnly() { return true; }
		};

		ParameterUpdate<PackedCollection> everything = new ParameterUpdate<>() {
			@Override
			public Supplier<Runnable> apply(String name, Producer<PackedCollection> w,
											Producer<PackedCollection> gradient) {
				return new OperationList();
			}

			@Override
			public boolean isAppliedTo(MemoryData data) { return true; }
		};

		Assert.assertTrue(ParameterUpdate.isFrozen(everything, readOnly));
		Assert.assertFalse(ParameterUpdate.isFrozen(everything, writable));
		Assert.assertTrue(ParameterUpdate.isFrozen(ParameterUpdate.disabled(), writable));
		Assert.assertTrue(ParameterUpdate.isFrozen(null, readOnly));
		Assert.assertFalse(ParameterUpdate.isFrozen(null, writable));
	}

	/** A layer whose update is disabled treats its weight as frozen, and so forms no gradient for it. */
	@Test(timeout = 30000)
	public void disabledFreezesLayerWeights() {
		Producer<PackedCollection> weights = cp(PackedCollection.of(1.0, 2.0, 3.0));
		DefaultGradientPropagation propagation = DefaultGradientPropagation.create("scale",
				in -> c(in).multiply(weights), Stream.of(weights));
		propagation.setParameterUpdate(ParameterUpdate.scaled(0.1));
		Assert.assertFalse(propagation.isFrozen(0));
		propagation.setParameterUpdate(ParameterUpdate.disabled());
		Assert.assertTrue(propagation.isFrozen(0));
	}

	/**
	 * Running a disabled update leaves the weights unchanged, while a scaled update applied to
	 * the same weights changes them.
	 */
	@Test(timeout = 60000)
	public void disabledLeavesWeightsUnchanged() {
		PackedCollection weights = PackedCollection.of(1.0, 2.0, 3.0);
		PackedCollection gradient = PackedCollection.of(10.0, 20.0, 30.0);

		Supplier<Runnable> noop = ParameterUpdate.disabled().apply("w", cp(weights), cp(gradient));
		noop.get().run();
		Assert.assertArrayEquals(new double[] { 1.0, 2.0, 3.0 }, weights.toArray(), 0.0);

		ParameterUpdate.scaled(0.1).apply("w", cp(weights), cp(gradient)).get().run();
		Assert.assertArrayEquals(new double[] { 0.0, 0.0, 0.0 }, weights.toArray(), 1e-5);
	}
}
