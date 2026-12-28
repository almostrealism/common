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

package org.almostrealism.heredity.test;

import io.almostrealism.relation.Factory;
import org.almostrealism.chem.Alloy;
import org.almostrealism.chem.Atom;
import org.almostrealism.chem.Atomic;
import org.almostrealism.chem.Element;
import org.almostrealism.heredity.HeredityFeatures;
import org.almostrealism.heredity.ProbabilisticFactory;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/**
 * Tests for {@link ProbabilisticFactory} built from a gene of probabilities, and for
 * {@link Alloy}, which inherits that construction.
 *
 * <p>The {@code (List, Gene)} constructor never created the random number generator
 * that {@link ProbabilisticFactory#construct()} samples from, so every factory and
 * alloy built from a list of components threw a {@link NullPointerException} on its
 * first {@code construct()}.</p>
 */
public class ProbabilisticFactoryTest extends TestSuiteBase {

	/** A factory whose probabilities sum to one always constructs, from each of its factories. */
	@Test(timeout = 60000)
	public void factoryFromGeneConstructs() {
		List<Factory<String>> factories = Arrays.asList(() -> "a", () -> "b");
		ProbabilisticFactory<String> factory = new ProbabilisticFactory<>(factories, HeredityFeatures.getInstance().g(0.5, 0.5));

		Assert.assertEquals(0.5, factory.get(factories.get(0)), 1e-6);
		Assert.assertEquals(0.5, factory.get(factories.get(1)), 1e-6);

		int a = 0;
		int b = 0;

		for (int i = 0; i < 200; i++) {
			String s = factory.construct();
			Assert.assertNotNull(s);
			if (s.equals("a")) a++;
			if (s.equals("b")) b++;
		}

		Assert.assertEquals(200, a + b);
		Assert.assertTrue("a was never constructed", a > 0);
		Assert.assertTrue("b was never constructed", b > 0);
	}

	/** An alloy built from composition ratios constructs atoms of its components. */
	@Test(timeout = 60000)
	public void alloyFromRatiosConstructs() {
		List<Atomic> components = Arrays.asList(Element.Copper, Element.Tin);
		Alloy bronze = new Alloy(components, 0.88, 0.12);

		for (int i = 0; i < 20; i++) {
			Atom atom = bronze.construct();
			Assert.assertNotNull(atom);
			Assert.assertTrue(atom.getProtons() == 29 || atom.getProtons() == 50);
		}
	}

	/** An alloy built from a composition gene constructs atoms of its components. */
	@Test(timeout = 60000)
	public void alloyFromGeneConstructs() {
		List<Atomic> components = Arrays.asList(Element.Copper, Element.Zinc);
		Alloy brass = new Alloy(components, HeredityFeatures.getInstance().g(1.0, 0.0));

		for (int i = 0; i < 20; i++) {
			Assert.assertEquals(29, brass.construct().getProtons());
		}
	}
}
