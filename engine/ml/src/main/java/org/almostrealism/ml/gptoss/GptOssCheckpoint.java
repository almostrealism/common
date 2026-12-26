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
import org.almostrealism.collect.CollectionFeatures;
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
 * <p>The checkpoint is a non-owning {@link StateDictionary#restructured restructured view} of the
 * published dictionary, which keeps owning its tensors and must outlive this checkpoint;
 * {@link #destroy()} releases only the decoded expert weights, which this checkpoint owns.</p>
 */
public class GptOssCheckpoint extends StateDictionary {
	/** The published name of a layer's experts, under {@code model.layers.<i>}. */
	public static final String EXPERTS = "mlp.experts";

	/** The published names of the two expert projections. */
	private static final String[] PROJECTIONS = {GptOssConfig.GATE_UP_PROJ, GptOssConfig.DOWN_PROJ};

	/** The configuration whose layers and experts this checkpoint holds. */
	private final GptOssConfig config;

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
		this(published, config, new ArrayList<>());
	}

	/**
	 * Presents the restructured view of a checkpoint, owning the decoded expert weights that
	 * {@link #restructure} allocates into {@code decoded}.
	 *
	 * @param published the checkpoint as published
	 * @param config    the configuration whose layers and experts the checkpoint holds
	 * @param decoded   the list the decoded expert weights are allocated into
	 */
	private GptOssCheckpoint(StateDictionary published, GptOssConfig config, List<PackedCollection> decoded) {
		super(restructure(published, config, decoded));
		this.config = config;
		this.decoded = decoded;
	}

	/**
	 * Returns the published checkpoint restructured into the layout the model reads, allocating
	 * each layer's decoded expert weights into {@code decoded}.
	 *
	 * @param published the checkpoint as published
	 * @param config    the configuration whose layers and experts the checkpoint holds
	 * @param decoded   the list the decoded expert weights are allocated into
	 * @return the restructured view
	 * @throws IllegalArgumentException if an expert tensor is missing or misshapen, or a member name
	 *                                  is already published; the tensors in {@code decoded} are
	 *                                  released first
	 */
	private static StateDictionary restructure(StateDictionary published, GptOssConfig config,
											   List<PackedCollection> decoded) {
		CollectionFeatures features = CollectionFeatures.getInstance();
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
					Supplier<Runnable> decode = decode(features, published, name, weight);
					PackedCollection bias = published.require(name + "_bias",
							features.shape(config.experts, shape.length(1)));

					for (int e = 0; e < config.experts; e++) {
						String member = prefix + e + "." + projection;
						added.put(member + ".weight", weight.range(features.shape(shape.length(1), shape.length(2)),
								e * shape.length(1) * shape.length(2)));
						fills.put(member + ".weight", decode);
						added.put(member + ".bias", bias.range(features.shape(shape.length(1)),
								e * shape.length(1)));
					}

					removed.add(name + "_blocks");
					removed.add(name + "_scales");
					removed.add(name + "_bias");
				}
			}

			return published.restructured(removed, added, fills);
		} catch (RuntimeException | Error e) {
			decoded.forEach(PackedCollection::destroy);
			decoded.clear();
			throw e;
		}
	}

	/**
	 * Returns the operation that decodes one MXFP4 expert projection, on the device, into the
	 * tensor this checkpoint owns for it.
	 *
	 * @param features    the features the operation is built with
	 * @param published   the checkpoint as published
	 * @param name        the projection's name, without the {@code _blocks}/{@code _scales} suffix
	 * @param destination the decoded tensor, of the shape the configuration expects
	 * @return the decoding operation
	 */
	private static Supplier<Runnable> decode(CollectionFeatures features, StateDictionary published,
											 String name, PackedCollection destination) {
		TraversalPolicy shape = destination.getShape();
		int groups = shape.length(2) / GgmlType.MXFP4.getBlockSize();
		PackedCollection blocks = published.require(name + "_blocks",
				features.shape(shape.length(0), shape.length(1), groups, Mxfp4Tensor.BLOCK_BYTES));
		PackedCollection scales = published.require(name + "_scales",
				features.shape(shape.length(0), shape.length(1), groups));
		return features.a("decode " + name, features.p(destination),
				new Mxfp4Tensor(blocks, scales).dequantize());
	}

	/**
	 * Returns the configuration whose layers and experts this checkpoint holds, which a decoder
	 * built over it computes.
	 *
	 * @return the configuration
	 */
	public GptOssConfig getConfig() { return config; }

	/**
	 * Releases the decoded expert weights and this view of the published checkpoint, which is
	 * left intact.
	 */
	@Override
	public void destroy() {
		super.destroy();
		decoded.forEach(PackedCollection::destroy);
		decoded.clear();
	}
}
