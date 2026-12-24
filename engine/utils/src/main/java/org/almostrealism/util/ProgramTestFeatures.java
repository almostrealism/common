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
import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.profile.OperationSource;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Signature;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.junit.Assert;

import java.util.Arrays;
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
	 * <p>The signature remains the framework's only definition of program identity. Comparing the
	 * programs checks that definition: two producers that share a signature but compile to
	 * different programs would be served one another's kernels from the cache.</p>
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

		Assert.assertEquals("compiled programs",
				canonicalForms(compiledPrograms(expected)), canonicalForms(compiledPrograms(actual)));
	}

	/**
	 * Asserts that two producers do not compile to the same kernel program, which is how a test
	 * records that two paths for one request still build different programs. The evidence is the
	 * generated source of the programs, in its {@link OperationSource#canonicalForm() canonical
	 * form}. A difference of computation class, {@link Signature} or argument names alone is not
	 * accepted, since a producer that only wraps another compiles to the program of the other,
	 * and neither is a producer for which there is nothing to compare: one that has no signature
	 * or compiles no program fails the assertion. Two producers with different signatures that
	 * compile to the same program therefore satisfy neither assertion.
	 *
	 * @param <T>      the type the producers produce
	 * @param expected the producer of one path
	 * @param actual   the producer of the other path
	 * @return the description of the first difference between the programs, for the caller to log
	 * @throws AssertionError if the producers compile to the same program, or if either has no
	 *                        signature or no program to compare
	 */
	default <T> String assertDifferentProgram(Producer<T> expected, Producer<T> actual) {
		Assert.assertNotNull("no signature for " + expected.getClass().getSimpleName(), Signature.of(expected));
		Assert.assertNotNull("no signature for " + actual.getClass().getSimpleName(), Signature.of(actual));

		String[] expectedLines = sourceLines(compiledPrograms(expected));
		String[] actualLines = sourceLines(compiledPrograms(actual));
		int line = Arrays.mismatch(expectedLines, actualLines);
		Assert.assertTrue("both producers compile to the same program", line >= 0);

		return "line " + line + " expected:<" + (line < expectedLines.length ? expectedLines[line].trim() : "") +
				"> but was:<" + (line < actualLines.length ? actualLines[line].trim() : "") + ">";
	}

	/**
	 * Compiles and evaluates a producer through the normal optimized path, with the instruction
	 * cache evicted first, and returns every program compiled for it, in no particular order. The
	 * producer is evaluated because a kernel is compiled the first time it runs; its output is
	 * not destroyed, since it may be a collection the caller owns.
	 *
	 * <p>The compilations are recorded by an operation profile of their own, which takes the place
	 * of the compilation listener only while the producer runs: a profile the caller has assigned
	 * is still assigned afterwards.</p>
	 *
	 * @param <T>      the type the producer produces
	 * @param producer the producer to compile
	 * @return every program compiled for the producer, at least one
	 * @throws AssertionError if no program was compiled
	 */
	default <T> List<OperationSource> compiledPrograms(Producer<T> producer) {
		OperationProfileNode profile = new OperationProfileNode("compiledPrograms");
		Hardware.getLocalHardware().getComputer().evictAllInstructions();

		CompilationTimingListener previous = AbstractComputeContext.compilationTimingListener;
		AbstractComputeContext.compilationTimingListener = profile.getCompilationListener();

		try {
			Process.optimized(producer).get().evaluate();
		} finally {
			AbstractComputeContext.compilationTimingListener = previous;
		}

		Map<String, List<OperationSource>> sources = profile.getOperationSources();
		Assert.assertNotNull("compiling " + producer.getClass().getSimpleName() + " produced no program", sources);

		return sources.values().stream().flatMap(List::stream).collect(Collectors.toList());
	}

	/**
	 * Returns the canonical form of each program, sorted so that the result does not depend on
	 * the order in which the programs were recorded.
	 *
	 * @param programs the programs
	 * @return their canonical forms, in order
	 */
	private List<String> canonicalForms(List<OperationSource> programs) {
		return programs.stream().map(OperationSource::canonicalForm).sorted().collect(Collectors.toList());
	}

	/**
	 * Returns the lines of the {@link OperationSource#canonicalSource() canonical source} of the
	 * programs, sorted by program so that the result does not depend on the order in which the
	 * programs were recorded.
	 *
	 * @param programs the programs
	 * @return the lines of their canonical source
	 */
	private String[] sourceLines(List<OperationSource> programs) {
		List<String> sources = programs.stream().map(OperationSource::canonicalSource)
				.sorted().collect(Collectors.toList());
		return String.join("\n", sources).split("\n");
	}
}
