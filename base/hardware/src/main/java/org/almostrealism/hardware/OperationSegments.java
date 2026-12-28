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

package org.almostrealism.hardware;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The members of an {@link OperationList} divided, in order, into consecutive segments, each of
 * which runs as a list of its own. An {@link OperationList} builds one when it regroups its
 * members: {@link OperationList#optimize(io.almostrealism.compute.ProcessContext)} starts a new
 * segment wherever the parallelism count changes, and {@link OperationList#subdivide()} wherever
 * a member reads memory an earlier member of the same segment writes. The list decides where the
 * boundaries are; this type holds the segments and turns them back into members.
 *
 * <p>Members are never reordered. A segment of one member is represented by that member itself,
 * any longer segment by an {@link OperationList} of its members, which may compile when its own
 * members allow it.</p>
 */
class OperationSegments {
	/** Whether the lists created for the segments may be compiled. */
	private final boolean enableCompilation;

	/** The segments completed so far, in order. */
	private final List<OperationList> segments;

	/** The segment that members are currently appended to. */
	private OperationList current;

	/**
	 * Creates an empty division with one open segment.
	 *
	 * @param enableCompilation whether the lists created for the segments may be compiled,
	 *                          which is the setting of the list being divided
	 */
	OperationSegments(boolean enableCompilation) {
		this.enableCompilation = enableCompilation;
		this.segments = new ArrayList<>();
		this.current = new OperationList(null, enableCompilation);
	}

	/**
	 * Returns whether the open segment has no members yet.
	 *
	 * @return true if no member has been appended since the last segment was closed
	 */
	boolean isCurrentEmpty() { return current.isEmpty(); }

	/**
	 * Appends a member to the open segment.
	 *
	 * @param member the next member of the divided list
	 */
	void append(Supplier<Runnable> member) {
		current.add(member);
	}

	/**
	 * Closes the open segment and opens a new, empty one, so that the next member appended
	 * starts a new segment.
	 */
	void startSegment() {
		segments.add(current);
		current = new OperationList(null, enableCompilation);
	}

	/**
	 * Returns the number of segments, counting the open segment when it has members.
	 *
	 * @return the number of non-empty segments
	 */
	int size() {
		return segments.size() + (current.isEmpty() ? 0 : 1);
	}

	/**
	 * Returns the members of the regrouped list, one for each segment in order: the only member
	 * of a segment of one, or the {@link OperationList} of a longer segment.
	 *
	 * @return a new list of the members that represent the segments
	 */
	List<Supplier<Runnable>> members() {
		List<Supplier<Runnable>> members = new ArrayList<>();
		segments.forEach(segment -> members.add(segment.asMember()));
		if (!current.isEmpty()) members.add(current.asMember());
		return members;
	}
}
