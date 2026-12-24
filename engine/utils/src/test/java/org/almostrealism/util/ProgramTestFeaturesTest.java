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

package org.almostrealism.util;

import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests what {@link ProgramTestFeatures} accepts as evidence that two producers do or do not
 * compile to the same program, and that comparing programs leaves the caller's profile in place.
 */
public class ProgramTestFeaturesTest extends TestSuiteBase {

	/** Producers that compile to programs with different source are different programs. */
	@Test(timeout = 60000)
	public void differentSourceIsADifferentProgram() {
		PackedCollection x = new PackedCollection(shape(8)).randnFill();
		log("difference=" + assertDifferentProgram(cp(x).add(cp(x)), cp(x).multiply(cp(x)).add(cp(x))));
	}

	/**
	 * A producer that only wraps another is a different class with a different signature, but it
	 * compiles to the same program, so it is not evidence of two programs.
	 */
	@Test(timeout = 60000)
	public void wrapperIsNotADifferentProgram() {
		PackedCollection x = new PackedCollection(shape(8)).randnFill();
		CollectionProducer sum = cp(x).add(cp(x));
		CollectionProducer wrapped = new ReshapeProducer(shape(2, 4), cp(x).add(cp(x)));
		Assert.assertNotEquals(sum.getClass(), wrapped.getClass());
		assertNotShownDifferent(sum, wrapped);
	}

	/** A producer that compiles nothing leaves no program to compare, which is not a difference. */
	@Test(timeout = 60000)
	public void nothingCompiledIsNotADifferentProgram() {
		PackedCollection x = new PackedCollection(shape(8)).randnFill();
		assertNotShownDifferent(cp(x), cp(x).add(cp(x)));
	}

	/** A profile the caller assigned is still recording compilations after programs are compared. */
	@Test(timeout = 60000)
	public void keepsTheProfileOfTheCaller() {
		PackedCollection x = new PackedCollection(shape(8)).randnFill();
		Hardware.getLocalHardware().assignProfile(new OperationProfileNode("caller"));

		try {
			CompilationTimingListener assigned = AbstractComputeContext.compilationTimingListener;
			assertSameProgram(cp(x).add(cp(x)), cp(x).add(cp(x)));
			Assert.assertSame(assigned, AbstractComputeContext.compilationTimingListener);
			Assert.assertTrue(Hardware.getLocalHardware().isProfileAssigned());
		} finally {
			Hardware.getLocalHardware().clearProfile();
		}
	}

	/**
	 * Asserts that {@link #assertDifferentProgram} fails for the given producers.
	 *
	 * @param expected the producer of one path
	 * @param actual   the producer of the other path
	 */
	private void assertNotShownDifferent(Producer<PackedCollection> expected, Producer<PackedCollection> actual) {
		String difference;

		try {
			difference = assertDifferentProgram(expected, actual);
		} catch (AssertionError rejected) {
			log("rejected: " + rejected.getMessage());
			return;
		}

		Assert.fail("accepted as different programs: " + difference);
	}
}
