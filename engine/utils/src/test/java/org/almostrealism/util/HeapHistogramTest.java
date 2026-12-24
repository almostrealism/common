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

package org.almostrealism.util;

import io.almostrealism.expression.IntegerConstant;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests for {@link HeapHistogram}: reading the output of the {@code GC.class_histogram}
 * diagnostic command, attributing rows to expression classes, and capturing the live heap of
 * this JVM.
 */
public class HeapHistogramTest extends TestSuiteBase {

	/** A histogram in the format the diagnostic command prints. */
	private static final String OUTPUT = String.join("\n",
			" num     #instances         #bytes  class name (module)",
			"-------------------------------------------------------",
			"   1:          1000          64000  [B (java.base@17)",
			"   2:            10            320  io.almostrealism.expression.IntegerConstant",
			"   3:             5            200  io.almostrealism.expression.Sum",
			"   4:             7            168  java.lang.String (java.base@17)",
			"   5:             3             96  [Lio.almostrealism.expression.Expression;",
			"Total          1025          64784");

	/** Rows are read by class name, and the header and total lines are ignored. */
	@Test(timeout = 10000)
	public void parsesRows() {
		HeapHistogram histogram = HeapHistogram.parse(OUTPUT);
		Assert.assertEquals(64784, histogram.getTotalBytes());
		Assert.assertEquals(7, histogram.getInstances("java.lang.String"::equals));
		Assert.assertEquals(64000, histogram.getBytes("[B"::equals));
	}

	/** Expression subclasses are attributed to expressions; arrays of expressions are not. */
	@Test(timeout = 10000)
	public void attributesExpressionClasses() {
		HeapHistogram histogram = HeapHistogram.parse(OUTPUT);
		Assert.assertEquals(15, histogram.getExpressionInstances());
		Assert.assertEquals(520, histogram.getExpressionBytes());
	}

	/** A live capture counts expression objects that are still reachable. */
	@Test(timeout = 60000)
	public void captureCountsReachableExpressions() {
		HeapHistogram before = HeapHistogram.capture();
		List<IntegerConstant> held = new ArrayList<>();
		for (int i = 0; i < 1000; i++) {
			held.add(new IntegerConstant(i));
		}

		HeapHistogram after = HeapHistogram.capture();
		Assert.assertEquals(1000, held.size());
		Assert.assertTrue("1000 reachable constants were not counted",
				after.getExpressionInstances() - before.getExpressionInstances() >= 1000);
	}
}
