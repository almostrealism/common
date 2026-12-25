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

package org.almostrealism.hardware.test;

import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.ArrayVariable;
import org.almostrealism.collect.CollectionProducerComputation;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.ProcessDetailsFactory;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Verifies that {@code get()} compiles every kernel an operation runs, including the kernels
 * of arguments that are evaluated as dispatches of their own, so that the first run of the
 * operation compiles nothing ({@link ProcessDetailsFactory#prepareEvaluables()}). A realtime
 * caller compiles its operations ahead of time and cannot absorb a compilation on its first
 * run.
 */
public class ArgumentKernelsCompileAtGetTest extends TestSuiteBase {

	/**
	 * Compiles an assignment whose value multiplies by an isolated computation, which the
	 * compiled kernel receives as an argument evaluated by its own dispatch, and asserts that
	 * running it compiles nothing and computes the expected values.
	 */
	@Test(timeout = 60000)
	public void isolatedArgumentCompilesAtGet() {
		int n = 47;

		try (PackedCollection src = new PackedCollection(n);
			 PackedCollection scale = new PackedCollection(n);
			 PackedCollection dst = new PackedCollection(n)) {
			for (int i = 0; i < n; i++) {
				src.setMem(i, i + 1.0);
				scale.setMem(i, 0.5 * i);
			}

			// Marked isolated, as the optimizer marks a computation evaluated as its own dispatch
			CollectionProducerComputation.IsolatedProcess isolated =
					new CollectionProducerComputation.IsolatedProcess(cp(scale).add(0.1875).sqrt());
			Runnable op = a(p(dst), cp(src).add(1.0).multiply(isolated)).get();

			List<String> compiled = compilationsDuring(op);
			Assert.assertTrue("kernels compiled by the first run: " + compiled, compiled.isEmpty());

			for (int i = 0; i < n; i++) {
				assertEquals((src.toDouble(i) + 1.0) * Math.sqrt(scale.toDouble(i) + 0.1875), dst.toDouble(i));
			}
		}
	}

	/**
	 * Runs an operation once and lists the kernels compiled while it runs.
	 *
	 * @param op the operation
	 * @return the names of the kernels compiled during the run
	 */
	private List<String> compilationsDuring(Runnable op) {
		CompilationTimingListener previous = AbstractComputeContext.compilationTimingListener;
		List<String> compiled = new ArrayList<>();
		AbstractComputeContext.compilationTimingListener = new CompilationTimingListener() {
			@Override
			public void recordCompilation(OperationMetadata metadata, List<ArrayVariable<?>> arguments,
										  String code, long nanos) {
				compiled.add(metadata.getDisplayName());
				if (previous != null) previous.recordCompilation(metadata, arguments, code, nanos);
			}
		};

		try {
			op.run();
		} finally {
			AbstractComputeContext.compilationTimingListener = previous;
		}

		return compiled;
	}
}
