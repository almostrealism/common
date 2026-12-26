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

package org.almostrealism.ml;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.LowRankAdapter;
import org.almostrealism.persist.assets.SafetensorsReference;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * A checkpoint of LoRA-family adapters in the layout of weight parametrizations, as the
 * reference Stable Audio 3 training code saves them: every tensor is named
 * {@code <module>.parametrizations.weight.0.<part>}, where the module is the adapted layer and the
 * part one of {@code lora_A}, {@code lora_B}, {@code M_xs}, {@code magnitude},
 * {@code magnitude_r} and {@code magnitude_c}, and the adapter type and scaling numerator are
 * stored in the JSON {@value #CONFIGURATION} entry of the file's metadata. Each module's tensors
 * become one {@link LowRankAdapter}, and {@link #applyTo(StateDictionary, String)} maps every module
 * onto the weight it adapts in a base {@link StateDictionary} and returns a producer of each adapted
 * weight, which the caller evaluates and {@link StateDictionary#overlay overlays} on the base.
 *
 * <p>The adapter types are {@code lora}, {@code dora-rows} (and its legacy name {@code dora}),
 * {@code dora-cols}, {@code bora}, and {@code lora-xs}, {@code dora-rows-xs},
 * {@code dora-cols-xs} and {@code bora-xs}. The {@code -xs} types store only the trained core
 * {@code M_xs}; their fixed bases {@code U} and {@code V}, the leading singular vectors of the base
 * weight, are not part of the checkpoint and are supplied as a separate dictionary holding
 * {@code <module>.weight.U} ({@code [out, n]}) and {@code <module>.weight.V} ({@code [in, n]}) for
 * {@code n} of at least the rank; the leading {@code rank} columns of each are used.</p>
 *
 * <p>The tensors are owned by the dictionary they were read from: the caller's for
 * {@link #AdapterCheckpoint(StateDictionary, String, double, StateDictionary)} and this
 * checkpoint's for {@link #load(File, StateDictionary)}. The truncated bases are owned
 * by this checkpoint and released by {@link #destroy()}. The adapted weights belong to the caller
 * that evaluates them: once they are evaluated this checkpoint is no longer needed.</p>
 */
public class AdapterCheckpoint implements Destroyable, CodeFeatures {

	/** The metadata entry holding the adapter configuration. */
	public static final String CONFIGURATION = "lora_config";

	/** What separates a module name from a part name. */
	private static final String PARAMETRIZATION = ".parametrizations.weight.0.";

	/** The parts a module may store. */
	private static final List<String> PARTS = List.of("lora_A", "lora_B", "M_xs", "magnitude",
			"magnitude_r", "magnitude_c");

	/**
	 * The legacy name of a DoRA adapter, whose magnitude is per row unless it is stored as a single
	 * row {@code [1, in]}, in which case it is per column.
	 */
	private static final String LEGACY_DORA = "dora";

	/** The adapters, by module name. */
	private final Map<String, LowRankAdapter> adapters;

	/** The dictionary of the checkpoint's tensors, when this checkpoint read it; otherwise {@code null}. */
	private final StateDictionary owned;

	/** The truncated bases made by this checkpoint. */
	private final List<Destroyable> made;

	/**
	 * Reads the adapters of a checkpoint's tensors.
	 *
	 * @param weights     the checkpoint's tensors, which keep belonging to the caller
	 * @param adapterType the adapter type, as the checkpoint's configuration names it
	 * @param alpha       the scaling numerator, or {@code NaN} for the reference default of the
	 *                    rank, a scale of one; the delta is scaled by {@code alpha / rank}
	 * @param bases       the {@code U} and {@code V} bases of every module of an {@code -xs} type, or
	 *                    {@code null} for the other types; they keep belonging to the caller
	 * @throws IllegalArgumentException if the type is unknown, a tensor is not a recognized part, a
	 *                                  module lacks a part its type needs or holds one it does not
	 *                                  use, a basis is missing, or the factors' shapes disagree
	 */
	public AdapterCheckpoint(StateDictionary weights, String adapterType, double alpha, StateDictionary bases) {
		this(weights, adapterType, alpha, bases, null);
	}

	/**
	 * Reads the adapters of a checkpoint's tensors, taking ownership of the dictionary when it is
	 * given as {@code owned}.
	 *
	 * @param weights     the checkpoint's tensors
	 * @param adapterType the adapter type
	 * @param alpha       the scaling numerator, or {@code NaN} for the rank
	 * @param bases       the bases of an {@code -xs} type, or {@code null}
	 * @param owned       {@code weights} when this checkpoint releases it, otherwise {@code null}
	 */
	private AdapterCheckpoint(StateDictionary weights, String adapterType, double alpha,
							  StateDictionary bases, StateDictionary owned) {
		boolean legacy = LEGACY_DORA.equals(adapterType);
		LowRankAdapter.Type declared = legacy ? LowRankAdapter.Type.DORA_ROWS
				: LowRankAdapter.Type.forName(adapterType);

		this.owned = owned;
		this.made = new ArrayList<>();

		Map<String, Map<String, PackedCollection>> modules = new TreeMap<>();
		for (String key : weights.keySet()) {
			int separator = key.lastIndexOf(PARAMETRIZATION);
			String part = separator < 0 ? null : key.substring(separator + PARAMETRIZATION.length());
			if (part == null || !PARTS.contains(part)) {
				throw new IllegalArgumentException("Unrecognized adapter tensor " + key);
			}

			modules.computeIfAbsent(key.substring(0, separator), m -> new HashMap<>()).put(part, weights.get(key));
		}

		Map<String, LowRankAdapter> read = new TreeMap<>();
		for (Map.Entry<String, Map<String, PackedCollection>> module : modules.entrySet()) {
			Map<String, PackedCollection> parts = module.getValue();
			try {
				requireParts(declared, parts);
				LowRankAdapter.Type type = legacy && isColumnMagnitude(parts.get("magnitude"))
						? LowRankAdapter.Type.DORA_COLS : declared;

				PackedCollection down;
				PackedCollection up;
				if (type.hasCore()) {
					int rank = parts.get("M_xs").getShape().length(0);
					PackedCollection u = basis(bases, module.getKey(), "U", rank);
					PackedCollection v = basis(bases, module.getKey(), "V", rank);
					int in = v.getShape().length(0);
					up = cp(u).subset(shape(u.getShape().length(0), rank), 0, 0).evaluate();
					made.add(up);
					down = cp(v).subset(shape(in, rank), 0, 0).transpose().reshape(shape(rank, in)).evaluate();
					made.add(down);
				} else {
					down = parts.get("lora_A");
					up = parts.get("lora_B");
				}

				int out = up.getShape().length(0);
				int in = down.getShape().length(1);
				boolean both = type.hasRowMagnitude() && type.hasColumnMagnitude();
				PackedCollection rows = type.hasRowMagnitude()
						? vector(parts.get(both ? "magnitude_r" : "magnitude"), out) : null;
				PackedCollection columns = type.hasColumnMagnitude()
						? vector(parts.get(both ? "magnitude_c" : "magnitude"), in) : null;

				int rank = down.getShape().length(0);
				read.put(module.getKey(), new LowRankAdapter(down, up, type.hasCore() ? parts.get("M_xs") : null,
						rows, columns, Double.isNaN(alpha) ? rank : alpha));
			} catch (IllegalArgumentException e) {
				made.forEach(m -> m.destroy());
				made.clear();
				throw new IllegalArgumentException("Adapter module " + module.getKey() + ": " + e.getMessage(), e);
			}
		}

		this.adapters = Collections.unmodifiableMap(read);
	}

	/**
	 * Reads the adapter checkpoint in a directory: its one {@code .safetensors} file, with the
	 * adapter type and scaling numerator taken from the file's {@value #CONFIGURATION} metadata
	 * (type {@code lora} and alpha equal to the rank when absent, as the reference loader assumes).
	 * The tensors are owned by the returned checkpoint.
	 *
	 * @param directory the directory holding the checkpoint
	 * @param bases     the bases of an {@code -xs} type, or {@code null}
	 * @return the checkpoint
	 * @throws IOException if the checkpoint cannot be read
	 * @throws IllegalArgumentException if the directory does not hold exactly one safetensors file,
	 *                                  or the checkpoint is not well formed
	 */
	public static AdapterCheckpoint load(File directory, StateDictionary bases) throws IOException {
		File[] files = directory.listFiles((dir, name) -> name.endsWith(StateDictionary.SAFETENSORS_EXTENSION));
		if (files == null || files.length != 1) {
			throw new IllegalArgumentException(directory + " must hold exactly one adapter checkpoint "
					+ StateDictionary.SAFETENSORS_EXTENSION + " file");
		}

		String type = "lora";
		double alpha = Double.NaN;
		String configuration = SafetensorsReference.metadata(files[0]).get(CONFIGURATION);
		if (configuration != null) {
			JsonNode json = new ObjectMapper().readTree(configuration);
			if (json.hasNonNull("adapter_type")) type = json.get("adapter_type").asText();
			if (json.hasNonNull("alpha")) alpha = json.get("alpha").asDouble();
		}

		StateDictionary weights = new StateDictionary(directory.getPath());
		try {
			return new AdapterCheckpoint(weights, type, alpha, bases, weights);
		} catch (RuntimeException e) {
			weights.destroy();
			throw e;
		}
	}

	/**
	 * Returns the adapters, by module name.
	 *
	 * @return the adapters, in module name order
	 */
	public Map<String, LowRankAdapter> getAdapters() { return adapters; }

	/**
	 * Adapts the weights of a base dictionary: every module whose weight the base holds as
	 * {@code <modulePrefix><module>.weight} has that weight adapted. As in the reference loader,
	 * which applies one checkpoint to the diffusion model and to the conditioner, a module the base
	 * does not hold is left for another base. The base is not modified.
	 *
	 * <p>Nothing is computed here. The caller evaluates each producer while this checkpoint and the
	 * base are valid, and {@link StateDictionary#overlay overlays} the results on the base to
	 * build a model from.</p>
	 *
	 * @param base         the base weights
	 * @param modulePrefix the prefix of the base's names in front of a module name
	 * @return a producer of every adapted weight, by the base's name for it, in name order
	 * @throws IllegalArgumentException if no module names a weight of the base, or a weight's shape
	 *                                  does not match its module's factors
	 */
	public Map<String, CollectionProducer> applyTo(StateDictionary base, String modulePrefix) {
		Map<String, CollectionProducer> adapted = new TreeMap<>();
		for (Map.Entry<String, LowRankAdapter> adapter : adapters.entrySet()) {
			String key = modulePrefix + adapter.getKey() + ".weight";
			if (base.containsKey(key)) {
				adapted.put(key, adapter.getValue().adapt(cp(base.get(key))));
			}
		}

		if (adapted.isEmpty()) {
			throw new IllegalArgumentException("No adapter module names a weight of the base under the prefix "
					+ modulePrefix);
		}

		return adapted;
	}

	/**
	 * Releases what this checkpoint made, and the checkpoint's tensors when it read them.
	 */
	@Override
	public void destroy() {
		made.forEach(m -> m.destroy());
		made.clear();
		if (owned != null) owned.destroy();
	}

	/**
	 * Checks that a module holds exactly the parts its adapter type uses.
	 *
	 * @param type  the adapter type
	 * @param parts the module's tensors, by part
	 * @throws IllegalArgumentException if a part is missing or unused
	 */
	private void requireParts(LowRankAdapter.Type type, Map<String, PackedCollection> parts) {
		List<String> expected = new ArrayList<>(type.hasCore() ? List.of("M_xs") : List.of("lora_A", "lora_B"));
		if (type.hasRowMagnitude() && type.hasColumnMagnitude()) {
			expected.addAll(List.of("magnitude_r", "magnitude_c"));
		} else if (type.hasRowMagnitude() || type.hasColumnMagnitude()) {
			expected.add("magnitude");
		}

		if (!parts.keySet().equals(new HashSet<>(expected))) {
			throw new IllegalArgumentException("a " + type.getName() + " adapter holds " + expected
					+ " but this module holds " + parts.keySet());
		}
	}

	/**
	 * Whether a legacy {@code dora} magnitude is per column, which the reference loader detects
	 * from a magnitude stored as a single row {@code [1, in]}.
	 *
	 * @param magnitude the magnitude
	 * @return whether the magnitude is per column
	 */
	private boolean isColumnMagnitude(PackedCollection magnitude) {
		return magnitude.getShape().getDimensions() == 2
				&& magnitude.getShape().length(0) == 1 && magnitude.getShape().length(1) > 1;
	}

	/**
	 * A magnitude as a vector of the given size; a magnitude stored as a single row or column is
	 * read in place.
	 *
	 * @param magnitude the magnitude
	 * @param size      the number of values it must have
	 * @return the vector
	 * @throws IllegalArgumentException if the magnitude has another number of values
	 */
	private PackedCollection vector(PackedCollection magnitude, int size) {
		if (magnitude.getShape().getTotalSize() != size) {
			throw new IllegalArgumentException("the magnitude " + magnitude.getShape() + " does not have "
					+ size + " values");
		}

		return magnitude.reshape(shape(size));
	}

	/**
	 * A basis of a LoRA-XS module.
	 *
	 * @param bases  the bases, or {@code null}
	 * @param module the module
	 * @param name   {@code U} or {@code V}
	 * @param rank   the module's rank, the fewest columns the basis may have
	 * @return the basis
	 * @throws IllegalArgumentException if the basis is not supplied or has too few columns
	 */
	private PackedCollection basis(StateDictionary bases, String module, String name, int rank) {
		String key = module + ".weight." + name;
		if (bases == null || !bases.containsKey(key)) {
			throw new IllegalArgumentException("the LoRA-XS basis " + key + " is not supplied; the bases are "
					+ "not stored in an adapter checkpoint and must be given separately");
		}

		PackedCollection basis = bases.get(key);
		if (basis.getShape().getDimensions() != 2 || basis.getShape().length(1) < rank) {
			throw new IllegalArgumentException("the basis " + key + " " + basis.getShape()
					+ " has fewer than " + rank + " columns");
		}

		return basis;
	}
}
