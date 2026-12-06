/*
 * Copyright 2025 Michael Murray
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

import org.almostrealism.collect.PackedCollection;

import java.util.List;

/**
 * Interface for components whose forward-pass input recording can be toggled
 * at runtime. Implementations are responsible for propagating the setting to
 * any children (sub-layers, sub-blocks, branch members) that also implement
 * {@code Tracking}; the caller does not walk the tree.
 *
 * <p>This mirrors the {@link Learning} pattern: each composite block decides
 * how to fan the call out to its members.</p>
 *
 * @see Learning
 * @author Michael Murray
 */
public interface Tracking {

	/**
	 * Toggles whether this component (and any tracking-capable children) copies
	 * its forward-pass input into a dedicated buffer for later use during
	 * backpropagation. Disabling tracking eliminates the copy overhead for
	 * inference-only execution.
	 *
	 * <p>Must be called before the computation graph is optimized.</p>
	 *
	 * @param inputTracking whether to enable input tracking
	 */
	void setInputTracking(boolean inputTracking);

	/**
	 * Appends to {@code records} every buffer this component, and every tracking-capable
	 * child, records forward-pass values into: the inputs and outputs it captures for the next
	 * layer and for backpropagation. These are the working memory of a pass rather than
	 * parameters, as every pass rewrites them before reading them; a compiled model uses them
	 * to release that memory between passes (see
	 * {@link org.almostrealism.hardware.mem.MemoryDataAdapter#evict()}).
	 *
	 * @param records the list the buffers are appended to
	 */
	void appendRecords(List<PackedCollection> records);

	/**
	 * Fans out the tracking toggle to every element in {@code items} that
	 * implements {@link Tracking}. Composite blocks ({@code SequentialBlock},
	 * {@code BranchBlock}, {@code Model}) use this instead of duplicating the
	 * iterate-and-cast pattern.
	 *
	 * @param items    the child elements to receive the toggle
	 * @param enabled  whether to enable input tracking
	 */
	static void propagate(Iterable<?> items, boolean enabled) {
		for (Object item : items) {
			if (item instanceof Tracking) {
				((Tracking) item).setInputTracking(enabled);
			}
		}
	}

	/**
	 * Appends the records of every element in {@code items} that implements {@link Tracking},
	 * as {@link #appendRecords(List)} describes, for composite blocks to fan the request out
	 * to their members.
	 *
	 * @param items   the child elements whose records are appended
	 * @param records the list the buffers are appended to
	 */
	static void appendRecords(Iterable<?> items, List<PackedCollection> records) {
		for (Object item : items) {
			if (item instanceof Tracking) {
				((Tracking) item).appendRecords(records);
			}
		}
	}
}
