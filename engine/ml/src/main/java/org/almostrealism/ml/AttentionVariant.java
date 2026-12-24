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

package org.almostrealism.ml;

/**
 * Selects the attention sub-computation used when assembling a transformer block.
 *
 * <p>The variant is threaded through the shared {@code transformerBlock} builder so that
 * alternative attention implementations can be chosen without forking the block-assembly
 * code. {@link #STANDARD} is the default and preserves the existing scaled-dot-product
 * self-attention exactly; additional variants are supplied by sub-interfaces of
 * {@link AttentionFeatures} (for example {@link DifferentialAttentionFeatures}).</p>
 *
 * @author  Michael Murray
 * @see AttentionFeatures#selfAttention
 * @see DifferentialAttentionFeatures
 */
public enum AttentionVariant {
	/**
	 * Standard multi-head scaled-dot-product self-attention: a single fused {@code to_qkv}
	 * projection of width {@code dim * 3} and one softmax attention map.
	 */
	STANDARD(3, 1, 2, null),

	/**
	 * Differential attention: a doubled query/key projection (width {@code dim * 5}) producing
	 * two softmax attention maps whose difference, scaled by a learned per-head lambda, forms
	 * the attention weights. Cross-attention stays standard. The fused projection holds the sections
	 * {@code [Q1, K1, K2, V, Q2]}.
	 */
	DIFFERENTIAL(5, 1, 2, new int[] {0, 1, 3, 4, 2}),

	/**
	 * Differential attention in both the self- and the cross-attention, each with its own pair of
	 * query and key sections and a lambda of one, as the Stable Audio 3 Medium diffusion transformer
	 * uses it: {@code out = softmax(Q1 K1ᵀ/√d) V − softmax(Q2 K2ᵀ/√d) V}. The self-attention projection
	 * (width {@code dim * 5}) holds the sections {@code [Q1, K1, V, Q2, K2]}; the cross-attention query
	 * projection (width {@code dim * 2}) holds {@code [Q1, Q2]} and its context projection (width
	 * {@code dim * 3}) holds {@code [K1, K2, V]}.
	 */
	PAIRED_DIFFERENTIAL(5, 2, 3, new int[] {0, 1, 2, 3, 4});

	/** Sections of the fused self-attention projection. */
	private final int selfAttentionSections;

	/** Sections of the cross-attention query projection. */
	private final int crossQuerySections;

	/** Sections of the cross-attention context projection. */
	private final int crossContextSections;

	/**
	 * Indices of {@code Q1, K1, V, Q2, K2} among the sections of the fused self-attention projection,
	 * or {@code null} for a variant with a single attention map.
	 */
	private final int[] differentialSections;

	/**
	 * Creates a variant from the widths of its projections, each in sections of the model width.
	 *
	 * @param selfAttentionSections sections of the fused self-attention projection
	 * @param crossQuerySections    sections of the cross-attention query projection
	 * @param crossContextSections  sections of the cross-attention context projection
	 * @param differentialSections  indices of {@code Q1, K1, V, Q2, K2} in the self-attention projection,
	 *                              or {@code null} for a single attention map
	 */
	AttentionVariant(int selfAttentionSections, int crossQuerySections, int crossContextSections,
					 int[] differentialSections) {
		this.selfAttentionSections = selfAttentionSections;
		this.crossQuerySections = crossQuerySections;
		this.crossContextSections = crossContextSections;
		this.differentialSections = differentialSections;
	}

	/**
	 * Whether this variant forms the difference of two attention maps.
	 *
	 * @return {@code true} for the differential variants
	 */
	public boolean isDifferential() { return differentialSections != null; }

	/**
	 * The layout of this differential variant's fused self-attention projection: the indices of the
	 * sections {@code Q1, K1, V, Q2, K2} among its five sections. A layout is a property of the
	 * checkpoint, so it is bound to the attention rather than applied by permuting the checkpoint's rows.
	 *
	 * @return a new array of the five section indices
	 * @throws UnsupportedOperationException if this variant is not {@link #isDifferential() differential}
	 */
	public int[] getDifferentialSections() {
		if (differentialSections == null) {
			throw new UnsupportedOperationException(this + " has a single attention map");
		}

		return differentialSections.clone();
	}

	/**
	 * Width of the fused self-attention projection ({@code to_qkv}), as a multiple of the model width.
	 *
	 * @return the number of sections
	 */
	public int getSelfAttentionSections() { return selfAttentionSections; }

	/**
	 * Width of the cross-attention query projection ({@code to_q}), as a multiple of the model width.
	 *
	 * @return the number of sections
	 */
	public int getCrossQuerySections() { return crossQuerySections; }

	/**
	 * Width of the cross-attention context projection ({@code to_kv}), as a multiple of the model width.
	 *
	 * @return the number of sections
	 */
	public int getCrossContextSections() { return crossContextSections; }
}
