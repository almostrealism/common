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

package org.almostrealism.dsl;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.DiffusionFeatures;
import org.almostrealism.model.Block;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;

/**
 * Checks {@link PdslLoader#buildLayer(String, String, TraversalPolicy, Map,
 * io.almostrealism.code.ComputeRequirement...)}, which builds a layer of a classpath asset by
 * naming the asset: the layer it builds computes exactly what the layer built from the parsed
 * program does, an asset that does not exist is rejected, and an asset with imports is merged
 * once and shared.
 */
public class PdslLoaderResourceLayerTest extends TestSuiteBase {

	/** Input width of the MLP. */
	private static final int IN = 4;

	/** Hidden width of the MLP. */
	private static final int HIDDEN = 6;

	/** Output width of the MLP. */
	private static final int OUT = 3;

	/**
	 * Compiles a block over a {@code [1, IN]} input and runs it once.
	 *
	 * @param block the block
	 * @param input the input
	 * @return a copy of the output
	 */
	private PackedCollection run(Block block, PackedCollection input) {
		Model model = new Model(shape(1, IN));
		model.add(block);
		CompiledModel compiled = model.compile(false);
		try {
			return new PackedCollection(compiled.forward(input)).clone();
		} finally {
			compiled.destroy();
		}
	}

	/** The layer built by naming the asset computes what the layer built from its parsed program does. */
	@Test(timeout = 120000)
	public void resourceLayerMatchesParsedProgramLayer() {
		Random random = new Random(17);
		Map<String, Object> args = new HashMap<>();
		args.put("w_in", new PackedCollection(shape(HIDDEN, IN)).randnFill(random));
		args.put("b_in", new PackedCollection(shape(HIDDEN)).randnFill(random));
		args.put("w_out", new PackedCollection(shape(OUT, HIDDEN)).randnFill(random));
		args.put("b_out", new PackedCollection(shape(OUT)).randnFill(random));
		PackedCollection input = new PackedCollection(shape(1, IN)).randnFill(random);

		PdslLoader loader = new PdslLoader();
		double[] named = run(loader.buildLayer(DiffusionFeatures.SILU_MLP_ASSET, "silu_mlp", shape(1, IN), args), input).toArray();
		double[] parsed = run(loader.buildLayer(loader.parseResource(DiffusionFeatures.SILU_MLP_ASSET), "silu_mlp",
				shape(1, IN), args), input).toArray();

		assertEquals(OUT, named.length);
		for (int i = 0; i < OUT; i++) {
			assertEquals(parsed[i], named[i], 0.0);
		}
	}

	/** Naming an asset that is not on the classpath is rejected. */
	@Test(timeout = 30000)
	public void missingResourceIsRejected() {
		try {
			new PdslLoader().buildLayer("/pdsl/no_such_asset.pdsl", "layer", shape(1, IN), new HashMap<>());
			throw new AssertionError("a missing asset must be rejected");
		} catch (IllegalStateException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("no_such_asset"));
		}
	}

	/**
	 * An asset that imports another is merged with its imports once: every loader parsing it is
	 * given the same merged program, holding the imported definitions, so building one layer of the
	 * asset per block does not merge it again for every block.
	 */
	@Test(timeout = 30000)
	public void mergedAssetIsSharedByEveryLoader() {
		String asset = "/pdsl/audio/oobleck_codec.pdsl";
		PdslNode.Program first = new PdslLoader().parseResource(asset);
		PdslNode.Program second = new PdslLoader().parseResource("/pdsl/audio/../audio/oobleck_codec.pdsl");
		assertTrue("the merged program must be shared", first == second);
		assertTrue("the merged program must hold the imported residual block",
				first.getDefinitions().stream().anyMatch(d -> d.getName().equals("oobleck_residual_block")));
	}

	/**
	 * A traced load of an asset with imports is given a program of its own, whose nodes are the ones
	 * its trace recorded, and leaves the shared merged program in place for untraced loads.
	 */
	@Test(timeout = 30000)
	public void tracedLoadBypassesTheMergedProgram() {
		String asset = "/pdsl/audio/oobleck_codec.pdsl";
		PdslNode.Program shared = new PdslLoader().parseResource(asset);
		PdslNode.Program traced = new PdslLoader(interpreter -> { }, new PdslTrace()).parseResource(asset);
		assertTrue("a traced load must not be given the shared program", traced != shared);
		assertEquals(shared.getDefinitions().size(), traced.getDefinitions().size());
		assertTrue("a traced load must not replace the shared program",
				new PdslLoader().parseResource(asset) == shared);
	}
}
