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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.layers.ParameterUpdate;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.function.Supplier;

/**
 * Pins {@link ParameterUpdate#isEnabled()}: every update reports that it changes the weights
 * unless it is {@link ParameterUpdate#disabled()}, whose application is an empty operation list
 * that leaves the weights as they were.
 */
public class ParameterUpdateTest extends TestSuiteBase {

	/** The factory updates and a caller-written lambda are all enabled. */
	@Test(timeout = 30000)
	public void updatesAreEnabledByDefault() {
		Assert.assertTrue(ParameterUpdate.scaled(0.1).isEnabled());
		Assert.assertTrue(ParameterUpdate.scaled(cp(PackedCollection.of(0.5))).isEnabled());
		Assert.assertTrue(ParameterUpdate.of(gradient -> gradient).isEnabled());

		ParameterUpdate<PackedCollection> custom = (name, weights, gradient) -> new OperationList();
		Assert.assertTrue(custom.isEnabled());
	}

	/** {@link ParameterUpdate#disabled()} is not enabled, and each call is independently so. */
	@Test(timeout = 30000)
	public void disabledIsNotEnabled() {
		Assert.assertFalse(ParameterUpdate.disabled().isEnabled());
		Assert.assertFalse(new ParameterUpdate.Disabled().isEnabled());
	}

	/**
	 * Running a disabled update leaves the weights unchanged, while an enabled update applied to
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
