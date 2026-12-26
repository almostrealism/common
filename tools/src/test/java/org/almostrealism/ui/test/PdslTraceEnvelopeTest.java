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

package org.almostrealism.ui.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;
import org.almostrealism.dsl.PdslTrace;
import org.almostrealism.model.Block;
import org.almostrealism.ui.PdslTraceCommand;
import org.almostrealism.ui.PdslTraceEnvelope;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Checks {@link PdslTraceEnvelope#wrap}, the public factory an in-process caller uses to put a
 * trace it made itself into the shared visualisation envelope: for the same trace it produces
 * exactly what {@link PdslTraceCommand} writes.
 */
public class PdslTraceEnvelopeTest extends TestSuiteBase {

	/** Shared JSON mapper. */
	private static final ObjectMapper MAPPER = new ObjectMapper();

	/** The bundled feed-forward document. */
	private static final String DOCUMENT = "/pdsl/feed_forward.pdsl";

	/** The traced layer. */
	private static final String ENTRY = "swiglu_ffn";

	/**
	 * Tracing {@code swiglu_ffn} in-process and wrapping the trace with the factory yields the
	 * envelope the command produces for the same layer, field for field, except the wall-clock
	 * {@code generated.at} stamp, which is checked to be present on both and then set aside.
	 */
	@Test(timeout = 120000)
	public void factoryMatchesCommandForSwigluFfn() {
		TraversalPolicy input = new TraversalPolicy(1, 4);

		Map<String, Object> fromCommand = PdslTraceCommand.trace(DOCUMENT, ENTRY, "layer", input, swigluArgs());

		PdslTrace trace = new PdslTrace();
		PdslLoader loader = new PdslLoader(interpreter -> { }, trace);
		PdslNode.Program program = loader.parseResource(DOCUMENT);
		Block block = loader.buildLayer(program, ENTRY, input, swigluArgs());
		block.destroy();
		Map<String, Object> fromFactory = PdslTraceEnvelope.wrap(trace, null, null,
				PdslTraceCommand.class.getSimpleName());

		ObjectNode expected = withoutTimestamp(fromCommand);
		ObjectNode actual = withoutTimestamp(fromFactory);
		Assert.assertEquals(PdslTraceEnvelope.SCHEMA, actual.path("schema").asText());
		Assert.assertEquals(PdslTraceEnvelope.KIND, actual.path("kind").asText());
		Assert.assertTrue("the trace must hold built nodes", actual.path("nodes").size() > 0);
		Assert.assertEquals(expected, actual);
	}

	/**
	 * Converts an envelope to JSON and removes {@code generated.at}, asserting it was present.
	 *
	 * @param envelope the envelope
	 * @return the JSON tree without the timestamp
	 */
	private static ObjectNode withoutTimestamp(Map<String, Object> envelope) {
		ObjectNode root = MAPPER.valueToTree(envelope);
		ObjectNode generated = (ObjectNode) root.path("generated");
		Assert.assertTrue("generated.at must be stamped", generated.hasNonNull("at"));
		generated.remove("at");
		return root;
	}

	/** A zero-filled collection of the given shape. */
	private static PackedCollection zeros(int... dims) {
		return new PackedCollection(new TraversalPolicy(dims));
	}

	/** The {@code swiglu_ffn} argument bindings with zero-filled weights of the right shapes. */
	private static Map<String, Object> swigluArgs() {
		Map<String, Object> args = new HashMap<>();
		args.put("norm_weights", zeros(4));
		args.put("w1", zeros(8, 4));
		args.put("w2", zeros(4, 8));
		args.put("w3", zeros(8, 4));
		args.put("epsilon", 1e-5);
		return args;
	}
}
