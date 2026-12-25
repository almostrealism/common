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

package org.almostrealism.layers;

/**
 * The trainable forms of the LoRA family beyond plain LoRA (which {@link LoRALinear} trains),
 * each known by which of three optional factors it holds: a LoRA-XS core, a magnitude per row of
 * the weight and a magnitude per column.
 *
 * <ul>
 *   <li>DoRA (Liu et al., "Weight-Decomposed Low-Rank Adaptation") decomposes the adapted weight
 *       into a direction and a trained magnitude, per row ({@link #DORA_ROWS}) or per column
 *       ({@link #DORA_COLUMNS}).</li>
 *   <li>BoRA ("Bi-dimensional Weight-Decomposed Low-Rank Adaptation") trains a magnitude per row
 *       and then per column ({@link #BORA}).</li>
 *   <li>LoRA-XS (Bałazy et al.) trains only a small square core between two fixed bases
 *       ({@link #LORA_XS}); it combines with the magnitudes as well.</li>
 * </ul>
 *
 * @see LoRAVariantLinear
 * @see LoRAVariantProjectionFactory
 */
public enum LoRAVariant {
	/** A low-rank delta, then a magnitude per row. */
	DORA_ROWS(false, true, false),

	/** A low-rank delta, then a magnitude per column. */
	DORA_COLUMNS(false, false, true),

	/** A low-rank delta, then a magnitude per row and per column. */
	BORA(false, true, true),

	/** A delta {@code U M V^T} with a trained core {@code M} between fixed bases. */
	LORA_XS(true, false, false),

	/** A LoRA-XS delta, then a magnitude per row. */
	DORA_ROWS_XS(true, true, false),

	/** A LoRA-XS delta, then a magnitude per column. */
	DORA_COLUMNS_XS(true, false, true),

	/** A LoRA-XS delta, then a magnitude per row and per column. */
	BORA_XS(true, true, true);

	/** Whether the form trains a core between fixed bases. */
	private final boolean core;

	/** Whether the form trains a magnitude per row. */
	private final boolean rowMagnitude;

	/** Whether the form trains a magnitude per column. */
	private final boolean columnMagnitude;

	/**
	 * Creates a form from the optional factors it holds.
	 *
	 * @param core whether it trains a core between fixed bases
	 * @param rowMagnitude whether it trains a magnitude per row
	 * @param columnMagnitude whether it trains a magnitude per column
	 */
	LoRAVariant(boolean core, boolean rowMagnitude, boolean columnMagnitude) {
		this.core = core;
		this.rowMagnitude = rowMagnitude;
		this.columnMagnitude = columnMagnitude;
	}

	/**
	 * Returns whether the form trains a LoRA-XS core between fixed bases, rather than both
	 * low-rank projections.
	 *
	 * @return whether it has a core
	 */
	public boolean hasCore() { return core; }

	/**
	 * Returns whether the form rescales every row of the adapted weight to a trained magnitude.
	 *
	 * @return whether it has a row magnitude
	 */
	public boolean hasRowMagnitude() { return rowMagnitude; }

	/**
	 * Returns whether the form rescales every column of the adapted weight to a trained magnitude.
	 *
	 * @return whether it has a column magnitude
	 */
	public boolean hasColumnMagnitude() { return columnMagnitude; }
}
