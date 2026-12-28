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

package org.almostrealism.collect;

import org.almostrealism.hardware.MemoryData;

/**
 * Describes the delegate memory and offset used when constructing a sub-collection.
 * Passed to supply functions so they can create appropriately backed sub-collections.
 */
public class DelegateSpec {
	/** The backing memory data object to delegate to. */
	private final MemoryData data;

	/** The element offset within the backing memory data. */
	private int offset;

	/**
	 * Creates a new delegate specification.
	 *
	 * @param data the backing memory data
	 * @param offset the element offset within the data
	 */
	public DelegateSpec(MemoryData data, int offset) {
		this.data = data;
		setOffset(offset);
	}

	/**
	 * Returns the backing memory data.
	 *
	 * @return the delegate memory data
	 */
	public MemoryData getDelegate() { return data; }

	/**
	 * Returns the element offset within the backing memory data.
	 *
	 * @return the delegate offset
	 */
	public int getOffset() { return offset; }

	/**
	 * Sets the element offset within the backing memory data.
	 *
	 * @param offset the new delegate offset
	 */
	public void setOffset(int offset) { this.offset = offset; }
}
