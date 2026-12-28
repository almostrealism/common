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

package org.almostrealism.chem.test;

import org.almostrealism.chem.Orbital;
import org.almostrealism.chem.Spin;
import org.almostrealism.chem.SubShell;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for the natural ordering of {@link Orbital}.
 *
 * <p>The orbital registry is a sorted set ordered by {@link Orbital#compareTo(Orbital)}.
 * That ordering compared only the hydrogen energy, which depends only on the principal
 * quantum number, so every p, d and f orbital compared equal to the s orbital of the
 * same shell and was discarded from the registry: it held 7 of the 78 defined orbitals,
 * and every bound electron was built with a truncated excitation table.</p>
 */
public class OrbitalOrderingTest extends TestSuiteBase {

	/**
	 * Orbitals that differ in their angular or magnetic quantum number do not compare
	 * equal, and the ordering agrees with {@link Orbital#equals(Object)}.
	 */
	@Test(timeout = 10000)
	public void orderingIsConsistentWithEquals() {
		Assert.assertNotEquals(0, Orbital.p2x().compareTo(Orbital.s2()));
		Assert.assertNotEquals(0, Orbital.p2x().compareTo(Orbital.p2y()));
		Assert.assertNotEquals(0, Orbital.d3a().compareTo(Orbital.p3x()));
		Assert.assertEquals(0, Orbital.p2x().compareTo(Orbital.p2x()));

		Assert.assertEquals(-Integer.signum(Orbital.s2().compareTo(Orbital.p2x())),
				Integer.signum(Orbital.p2x().compareTo(Orbital.s2())));
		Assert.assertTrue(Orbital.s1().compareTo(Orbital.f7g()) < 0);
		Assert.assertTrue(Orbital.f4a().compareTo(Orbital.s5()) < 0);
	}

	/**
	 * An electron in the 1s orbital can be excited to every other one of the 78
	 * registered orbitals, since all of them lie in a higher shell. With the
	 * registry reduced to the seven s orbitals it saw only 6.
	 */
	@Test(timeout = 10000)
	public void groundStateElectronSeesEveryHigherOrbital() {
		int max = new SubShell(Orbital.s1(), 1).getElectron(Spin.Up, 1).getMaxExcitation();
		Assert.assertEquals(77, max);
	}
}
