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

import io.almostrealism.compute.Process;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.profile.OperationSource;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.hardware.Hardware;
import org.junit.Assert;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Assertions about the kernel programs that producers compile to.
 *
 * <p>Two API paths that can express the same request must build one computation, so that they
 * share one kernel program, one gradient rule and one cost. Agreement of their outputs on a few
 * sample inputs is not evidence of that: two different programs can agree on every sample and
 * still differ in floating-point order, tie and NaN handling, gradient, memory and speed on any
 * backend. {@link #assertSameProgram(Producer, Producer)} checks the structure instead.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a test that needs these assertions
 * implements it ({@link TestFeatures} does).</p>
 */
public interface ProgramTestFeatures {

	/**
	 * Asserts that two producers compile to the same kernel program: they are instances of the
	 * same computation class, they have the same non-null {@link Signature} (the key under which
	 * a compiled kernel is cached and shared), and compiling each of them through the normal
	 * optimized path produces the same programs, with the same generated source and the same
	 * argument layout, as the {@link OperationProfileNode operation profile} the profile analyzer
	 * reads records them. The instruction cache is evicted before each compilation, so the second
	 * producer is compiled rather than served from the cache of the first. Programs are compared
	 * in their {@link OperationSource#canonicalForm() canonical form}, which renumbers the
	 * identifiers the code generator numbers per compilation.
	 *
	 * @param <T>      the type the producers produce
	 * @param expected the producer of one path
	 * @param actual   the producer of the other path
	 * @throws AssertionError if the producers do not compile to the same program
	 */
	default <T> void assertSameProgram(Producer<T> expected, Producer<T> actual) {
		Assert.assertEquals("computation class", expected.getClass(), actual.getClass());

		String signature = Signature.of(expected);
		Assert.assertNotNull("no signature for " + expected.getClass().getSimpleName(), signature);
		Assert.assertEquals("signature", signature, Signature.of(actual));

		List<String> expectedPrograms = compiledPrograms(expected);
		Assert.assertFalse("compiling " + expected.getClass().getSimpleName() + " produced no program",
				expectedPrograms.isEmpty());
		Assert.assertEquals("compiled programs", expectedPrograms, compiledPrograms(actual));
	}

	/**
	 * Asserts that two producers do not compile to the same kernel program, which is how a test
	 * records that two paths for one request still build different programs: it fails exactly
	 * when {@link #assertSameProgram(Producer, Producer)} passes. The reason the programs differ
	 * (the first difference {@code assertSameProgram} found) is returned for the caller to log.
	 *
	 * @param <T>      the type the producers produce
	 * @param expected the producer of one path
	 * @param actual   the producer of the other path
	 * @return the description of the first difference between the two programs
	 * @throws AssertionError if the producers compile to the same program
	 */
	default <T> String assertDifferentProgram(Producer<T> expected, Producer<T> actual) {
		try {
			assertSameProgram(expected, actual);
		} catch (AssertionError difference) {
			return difference.getMessage();
		}

		throw new AssertionError("both producers compile to the same program");
	}

	/**
	 * Compiles and evaluates a producer through the normal optimized path, with the instruction
	 * cache evicted first and an operation profile recording the compilations, and returns the
	 * {@link OperationSource#canonicalForm() canonical form} of every program compiled for it,
	 * sorted so that the result does not depend on the order of the profile's nodes.
	 *
	 * @param <T>      the type the producer produces
	 * @param producer the producer to compile
	 * @return the canonical form of every program compiled for the producer
	 */
	default <T> List<String> compiledPrograms(Producer<T> producer) {
		OperationProfileNode profile = new OperationProfileNode("compiledPrograms");
		Hardware.getLocalHardware().getComputer().evictAllInstructions();
		Hardware.getLocalHardware().assignProfile(profile);

		try {
			Process.optimized(producer).get().evaluate();
		} finally {
			Hardware.getLocalHardware().clearProfile();
		}

		Map<String, List<OperationSource>> sources = profile.getOperationSources();
		if (sources == null) return List.of();

		return sources.values().stream()
				.flatMap(List::stream)
				.map(OperationSource::canonicalForm)
				.sorted()
				.collect(Collectors.toList());
	}
}
