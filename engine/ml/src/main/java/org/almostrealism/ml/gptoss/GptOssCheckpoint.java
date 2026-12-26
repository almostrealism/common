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

package org.almostrealism.ml.gptoss;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.WeightGroup;
import org.almostrealism.persist.assets.GgmlType;
import org.almostrealism.persist.assets.Mxfp4Tensor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * A gpt-oss checkpoint, read with its published tensor names and presented in the layout
 * {@code /pdsl/gpt_oss.pdsl} reads.
 *
 * <p>Every published name is kept except the six that hold a layer's experts as stacked tensors,
 * {@code model.layers.<i>.mlp.experts.gate_up_proj_blocks}, {@code _scales} and {@code _bias} and
 * the same three of {@code down_proj}. The blocks and scales are MXFP4 ({@link Mxfp4Tensor}); they
 * are decoded on the device, once per layer, into tensors this checkpoint owns,
 * {@code [experts, 2 * hidden, dim]} and {@code [experts, dim, hidden]}. Each expert {@code e} is
 * then a group of four views, in place, of its rows of those tensors and of the stacked biases:</p>
 * <ul>
 *   <li>{@code mlp.experts.<e>.gate_up_proj.weight}, {@code [2 * hidden, dim]}, whose rows
 *       interleave the gate (even rows) and up (odd rows) projections as published;</li>
 *   <li>{@code mlp.experts.<e>.gate_up_proj.bias}, {@code [2 * hidden]}, interleaved alike;</li>
 *   <li>{@code mlp.experts.<e>.down_proj.weight}, {@code [dim, hidden]};</li>
 *   <li>{@code mlp.experts.<e>.down_proj.bias}, {@code [dim]}.</li>
 * </ul>
 * <p>Because the members of a layer are consecutive views of one tensor, a mixture reads the
 * stacked tensor in place rather than copying it ({@link WeightGroup#stacked}).</p>
 *
 * <p>The published dictionary keeps owning its tensors and must outlive this checkpoint;
 * {@link #destroy()} releases only the decoded expert weights.</p>
 */
public class GptOssCheckpoint implements WeightGroup, Destroyable {
	/** The published name of a layer's experts, under {@code model.layers.<i>}. */
	public static final String EXPERTS = "mlp.experts";

	/** The published names of the two expert projections. */
	private static final String[] PROJECTIONS = {GptOssConfig.GATE_UP_PROJ, GptOssConfig.DOWN_PROJ};

	/** The configuration whose layers and experts this checkpoint holds. */
	private final GptOssConfig config;

	/** The checkpoint in the layout the model reads. */
	private final StateDictionary weights;

	/** The decoded expert weights, two per layer, which this checkpoint owns. */
	private final List<PackedCollection> decoded;

	/**
	 * Presents a checkpoint with the published names in the layout the model reads. The expert
	 * weights are allocated but not yet decoded: each expert member's weight carries the operation
	 * that decodes it, so the {@link #setup()} of this checkpoint, and of every {@link #group} of
	 * it, decodes the experts it holds, and a model built over either does so when it is compiled.
	 *
	 * @param published the checkpoint as published
	 * @param config    the configuration whose layers and experts the checkpoint holds
	 * @throws IllegalArgumentException if an expert tensor of a layer is missing, or its shape is
	 *                                  not the published one for {@code config}, or the published
	 *                                  checkpoint already holds a name of an expert member; the
	 *                                  decoded tensors allocated so far are released first
	 */
	public GptOssCheckpoint(StateDictionary published, GptOssConfig config) {
		this.config = config;
		this.decoded = new ArrayList<>();
		Set<String> removed = new HashSet<>();
		Map<String, PackedCollection> added = new HashMap<>();
		Map<String, Supplier<Runnable>> fills = new HashMap<>();

		try {
			for (int layer = 0; layer < config.layerCount; layer++) {
				String prefix = "model.layers." + layer + "." + EXPERTS + ".";
				for (String projection : PROJECTIONS) {
					String name = prefix + projection;
					TraversalPolicy shape = config.expertProjectionShape(projection);
					PackedCollection weight = new PackedCollection(shape);
					decoded.add(weight);
					Supplier<Runnable> decode = decode(published, name, weight);
					PackedCollection bias = published.require(name + "_bias",
							shape(config.experts, shape.length(1)));

					for (int e = 0; e < config.experts; e++) {
						String member = prefix + e + "." + projection;
						added.put(member + ".weight", weight.range(shape(shape.length(1), shape.length(2)),
								e * shape.length(1) * shape.length(2)));
						fills.put(member + ".weight", decode);
						added.put(member + ".bias", bias.range(shape(shape.length(1)),
								e * shape.length(1)));
					}

					removed.add(name + "_blocks");
					removed.add(name + "_scales");
					removed.add(name + "_bias");
				}
			}

			this.weights = published.restructured(removed, added, fills);
		} catch (RuntimeException | Error e) {
			destroy();
			throw e;
		}
	}

	/**
	 * Returns the operation that decodes one MXFP4 expert projection, on the device, into the
	 * tensor this checkpoint owns for it.
	 *
	 * @param published   the checkpoint as published
	 * @param name        the projection's name, without the {@code _blocks}/{@code _scales} suffix
	 * @param destination the decoded tensor, of the shape the configuration expects
	 * @return the decoding operation
	 */
	private Supplier<Runnable> decode(StateDictionary published, String name, PackedCollection destination) {
		TraversalPolicy shape = destination.getShape();
		int groups = shape.length(2) / GgmlType.MXFP4.getBlockSize();
		PackedCollection blocks = published.require(name + "_blocks",
				shape(shape.length(0), shape.length(1), groups, Mxfp4Tensor.BLOCK_BYTES));
		PackedCollection scales = published.require(name + "_scales",
				shape(shape.length(0), shape.length(1), groups));
		return a("decode " + name, p(destination), new Mxfp4Tensor(blocks, scales).dequantize());
	}

	/**
	 * Returns the configuration whose layers and experts this checkpoint holds, which a decoder
	 * built over it computes.
	 *
	 * @return the configuration
	 */
	public GptOssConfig getConfig() { return config; }

	/**
	 * Returns the operations that decode every layer's MXFP4 experts on the device into the
	 * tensors this checkpoint presents. A model built over this checkpoint, or over one of its
	 * {@link #group groups} (whose setup decodes the experts that group holds), runs them as part
	 * of its own setup when it is compiled.
	 *
	 * @return the decoding operations
	 */
	@Override
	public Supplier<Runnable> setup() {
		return weights.setup();
	}

	@Override
	public PackedCollection get(String key) { return weights.get(key); }

	@Override
	public PackedCollection require(String key) { return weights.require(key); }

	@Override
	public CollectionProducer producer(String key) { return weights.producer(key); }

	@Override
	public WeightGroup group(String name) { return weights.group(name); }

	@Override
	public List<String> members() { return weights.members(); }

	@Override
	public boolean containsKey(String key) { return weights.containsKey(key); }

	@Override
	public int size() { return weights.size(); }

	/** Releases the decoded expert weights; the published checkpoint is left intact. */
	@Override
	public void destroy() {
		decoded.forEach(PackedCollection::destroy);
		decoded.clear();
	}
}
