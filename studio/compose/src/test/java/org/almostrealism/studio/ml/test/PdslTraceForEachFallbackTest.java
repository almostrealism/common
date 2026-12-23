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

package org.almostrealism.studio.ml.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslInterpreter;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslTrace;
import org.almostrealism.model.Block;
import org.almostrealism.studio.routing.MixdownRoutingResolver;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Tests that a traced build of a vectorized {@code for each channel} body the interpreter
 * rejects part way, and rebuilds per channel, records only the per-channel build: the
 * records of the abandoned whole-bank attempt are discarded from the trace.
 */
public class PdslTraceForEachFallbackTest extends TestSuiteBase {
	/** The channel count of the traced layer. */
	private static final int CHANNELS = 2;

	/** Samples per channel of the traced layer. */
	private static final int SIGNAL = 16;

	/**
	 * A layer whose {@code for each channel} body starts with a bank-aware {@code scale} and
	 * continues with a {@code highpass} whose subscripted cutoff cannot take the bank form, so the
	 * vectorized attempt is rejected after the {@code scale} stage was built.
	 */
	private static final String SOURCE =
			"layer rejected_bank(channels: int, gains: weight, cutoffs: weight) {\n"
					+ "    for each channel {\n"
					+ "        scale(gains[channel])\n"
					+ "        highpass(cutoffs[channel], 44100.0, 4)\n"
					+ "    }\n"
					+ "}\n";

	/**
	 * With vectorization on, the rejected whole-bank {@code scale} leaves no record: every record
	 * under the {@code for each channel} statement reads a single channel's row, and the
	 * per-channel build records each body stage once per channel.
	 */
	@Test(timeout = 120000)
	public void rejectedBankAttemptLeavesNoRecords() {
		boolean previous = PdslInterpreter.enableVectorizedForEach;
		PdslInterpreter.enableVectorizedForEach = true;
		try {
			PdslTrace trace = traceBuild();
			List<PdslTrace.BlockRecord> descendants = trace.getBuilt().stream()
					.flatMap(record -> record.children(false)).collect(Collectors.toList());

			Assert.assertNull("the traced build must complete", trace.getError());
			Assert.assertEquals("the layer body is one for-each statement", 1, trace.getBuilt().size());
			Assert.assertFalse("the per-channel build must be recorded", descendants.isEmpty());
			for (PdslTrace.BlockRecord record : descendants) {
				TraversalPolicy input = record.getInputShape();
				if (input == null) continue;
				Assert.assertEquals("record " + record.getLabel()
								+ " must read one channel, not the abandoned bank attempt",
						1, input.length(0));
			}
			long scales = descendants.stream().filter(r -> r.getLabel().contains("scale")).count();
			Assert.assertEquals("one scale stage per channel, none from the abandoned attempt",
					CHANNELS, scales);
		} finally {
			PdslInterpreter.enableVectorizedForEach = previous;
		}
	}

	/**
	 * Builds {@link #SOURCE} through a traced audio loader and releases the built block and its
	 * arguments; the trace keeps the shapes and structure it recorded.
	 *
	 * @return the trace
	 */
	private PdslTrace traceBuild() {
		PdslTrace trace = new PdslTrace();
		PdslLoader loader = MixdownRoutingResolver.newLoader(trace);
		Map<String, Object> args = new HashMap<>();
		args.put("channels", CHANNELS);
		args.put("gains", new PackedCollection(CHANNELS).fill(0.5));
		args.put("cutoffs", new PackedCollection(CHANNELS).fill(200.0));
		try {
			Block block = loader.buildLayer(loader.parse(SOURCE), "rejected_bank",
					new TraversalPolicy(CHANNELS, SIGNAL), args);
			Destroyable.destroy(block);
		} finally {
			MixdownRoutingResolver.releaseArguments(args);
		}
		return trace;
	}
}
