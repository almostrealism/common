/*
 * Copyright 2024 Michael Murray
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

package org.almostrealism.time.computations.test;

import io.almostrealism.code.Accessibility;
import io.almostrealism.code.Precision;
import io.almostrealism.kernel.DefaultKernelStructureContext;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.lang.ScopeEncoder;
import io.almostrealism.scope.Scope;
import org.almostrealism.c.CPrintWriter;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.time.TemporalFeatures;
import org.almostrealism.time.computations.MultiOrderFilter;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

/**
 * Tests for multi-order filter operations.
 */
public class MultiOrderFilterTest extends TestSuiteBase implements TemporalFeatures {
	/**
	 * Tests multi-order filter compilation.
	 */
	@Test(timeout = 10000)
	public void compile() {
		int order = 30;

		PackedCollection series = new PackedCollection(10000);
		PackedCollection coefficients = new PackedCollection(order + 1);

		MultiOrderFilter filter = MultiOrderFilter.create(traverseEach(cp(series)), p(coefficients));
		filter.get().evaluate();
	}

	/**
	 * A per-sample (time-varying) filter reads, for each tap {@code i} of output sample {@code k},
	 * the coefficient at {@code k * taps + i} of its {@code [samples, taps]} bank, and the window
	 * entry of a bank built from a window of {@code taps} values at {@code i}. Because the tap loop
	 * counts {@code i} from zero up to, but excluding, {@code taps}, those positions resolve to the
	 * row {@code k} and the tap {@code i} themselves; the generated kernel must not divide or reduce
	 * by the tap count on every tap, which an unbounded loop index left it doing.
	 */
	@Test(timeout = 60000)
	public void perSampleTapIndicesNeedNoDivision() {
		int samples = 4096;
		int order = 40;
		int taps = order + 1;

		PackedCollection series = new PackedCollection(samples);
		PackedCollection cutoff = new PackedCollection(samples);
		MultiOrderFilter filter = lowPass(traverseEach(cp(series)), cp(cutoff), 44100, order);

		MemoryDataArgumentMap arguments = MemoryDataArgumentMap.create(
				Hardware.getLocalHardware().getComputeContext(), null);
		KernelStructureContext context = new DefaultKernelStructureContext(samples);
		filter.prepareScope(arguments, context);
		Scope<PackedCollection> scope = filter.getScope(context);

		String code = new ScopeEncoder(pw -> new CPrintWriter(pw, "apply", Precision.FP64, true),
				Accessibility.EXTERNAL).apply(scope);
		log(code);

		assertFalse("tap positions should not be divided by the tap count",
				code.contains("/ " + taps + ")"));
		assertFalse("tap positions should not be reduced modulo the tap count",
				code.contains("% " + taps + ")"));
	}
}
