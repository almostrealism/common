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

package org.almostrealism.hardware.mem;

import io.almostrealism.compute.Process;
import io.almostrealism.profile.OperationInfo;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;

import java.util.List;
import java.util.function.Supplier;

/**
 * One unit of an operation's execution whose internal order cannot be relied upon, together
 * with the memory it touches: the steps of an {@link OperationList} are the units its
 * {@link OperationList#get()} runs one after another, as listed by
 * {@link OperationList#getExecutionSteps()}.
 *
 * <p>A list that compiles into one kernel is a single step, because within a fused kernel
 * a read by one thread and a write by another are not ordered. A list that runs its members
 * one by one contributes the steps of each member, in order. Any other operation, with the
 * {@link io.almostrealism.compute.Isolated} subtrees that are evaluated while its arguments
 * are prepared, is a single step.</p>
 *
 * <p>The regions a step {@link #getTouched() touches} are every provider region of its
 * process tree, read or written, inline or isolated. They are complete only when the step
 * is {@link #isResolvable() resolvable}: a member with no visible tree may touch memory the
 * walk cannot see. Of those, the step {@link #getWritten() overwrites} some in full and
 * {@link #getRead() reads} the rest.</p>
 *
 * @see MemoryRegionList#touches(Supplier)
 * @see MemoryRegionList#reads(Supplier)
 * @see MemoryRegionList#destinations(Supplier)
 */
public class ExecutionStep {
	/** The operation this step runs. */
	private final Supplier<Runnable> operation;
	/** Every provider region of the operation's process tree. */
	private final MemoryRegionList touched;
	/** The regions the operation is known to overwrite in full, once first requested. */
	private MemoryRegionList written;
	/** The regions whose values the operation may read, once first requested. */
	private MemoryRegionList read;

	/**
	 * Creates the step that runs the given operation, resolving the memory it touches and
	 * whether that is all of it. Nothing is compiled or run. What the step overwrites and
	 * reads each take another walk of the tree, and are worked out only when first requested:
	 * an analysis that needs only the touched regions does not pay for them.
	 *
	 * @param operation the operation the step runs
	 */
	public ExecutionStep(Supplier<Runnable> operation) {
		this.operation = operation;
		this.touched = MemoryRegionList.touches(operation);
	}

	/**
	 * Returns the steps the given operation runs, in order: those of
	 * {@link OperationList#getExecutionSteps()} when it is a list, and otherwise the operation
	 * as a single step. Nothing is compiled or run.
	 *
	 * @param operation the operation whose steps are needed
	 * @return the steps of the operation
	 */
	public static List<ExecutionStep> of(Supplier<Runnable> operation) {
		if (operation instanceof OperationList) {
			return ((OperationList) operation).getExecutionSteps();
		}

		return List.of(new ExecutionStep(operation));
	}

	/**
	 * Returns the operation this step runs.
	 *
	 * @return the operation
	 */
	public Supplier<Runnable> getOperation() { return operation; }

	/**
	 * Returns every provider region of this step's process tree.
	 *
	 * @return the regions the step may read or write
	 */
	public MemoryRegionList getTouched() { return touched; }

	/**
	 * Returns the regions this step is known to overwrite in full, as reported by
	 * {@link MemoryRegionList#destinations(Supplier)}.
	 *
	 * @return the regions the step overwrites
	 */
	public MemoryRegionList getWritten() {
		if (written == null) written = MemoryRegionList.destinations(operation);
		return written;
	}

	/**
	 * Returns the regions whose values this step may read: every region it
	 * {@link #getTouched() touches} except those it reaches only as a destination it
	 * overwrites, as reported by {@link MemoryRegionList#reads(Supplier)}. A region that is
	 * both read and overwritten in one step is included, since within the step the read may
	 * come first.
	 *
	 * @return the regions the step may read
	 */
	public MemoryRegionList getRead() {
		if (read == null) read = MemoryRegionList.reads(operation);
		return read;
	}

	/**
	 * Returns whether this step overwrites all of the given memory, which has no delegate, before
	 * anything in it reads that memory, so that no value the memory held before the step can be
	 * observed by it. Members of a list are examined in the order they run, which within a fused
	 * kernel is the order of each thread's statements: the first member that reads or overwrites
	 * the memory decides. A member that both reads and overwrites it reads first, since the read
	 * may come first within the member.
	 *
	 * @param root memory with no delegate
	 * @return true when the step replaces every value of the memory before reading any
	 */
	public boolean isOverwrittenBeforeRead(MemoryData root) {
		return isOverwrittenBeforeRead(operation, root) == Boolean.TRUE;
	}

	/**
	 * Returns whether the given operation overwrites all of the given memory before reading it:
	 * {@code true} when it does, {@code false} when it reads the memory first, and {@code null}
	 * when it neither reads nor overwrites it.
	 *
	 * @param op   the operation to inspect
	 * @param root memory with no delegate
	 * @return whether the memory is overwritten before it is read, or {@code null}
	 */
	private static Boolean isOverwrittenBeforeRead(Supplier<Runnable> op, MemoryData root) {
		if (op instanceof OperationList) {
			for (Supplier<Runnable> member : (OperationList) op) {
				Boolean result = isOverwrittenBeforeRead(member, root);
				if (result != null) return result;
			}

			return null;
		}

		for (MemoryData region : MemoryRegionList.reads(op).getRegions()) {
			if (region.getRootDelegate() == root) return false;
		}

		for (MemoryData region : MemoryRegionList.destinations(op).getRegions()) {
			if (region == root || (region.getRootDelegate() == root && region.getOffset() == 0 &&
					region.getMemOrdering() == null && region.getMemLength() >= root.getMemLength())) {
				return true;
			}
		}

		return null;
	}

	/**
	 * Returns whether {@link #getTouched()} is known to cover all the memory this step
	 * touches, which is when the walk that found those regions was
	 * {@link MemoryRegionList#isComplete() complete}. It is not when a member of the step is
	 * not a {@link Process}, or its tree has a node that hides memory, such as a
	 * copy between raw suppliers (whose operands are
	 * {@link org.almostrealism.hardware.DynamicProducerForMemoryData}) or a computation argument produced by
	 * a closure over a collection: such a member may read or write memory no walk of the tree
	 * can find.
	 *
	 * @return true when every member of the step exposes the memory it touches
	 */
	public boolean isResolvable() {
		return touched.isComplete();
	}

	/**
	 * Returns a description of the operation this step runs, for logging.
	 *
	 * @return the description
	 */
	public String describe() { return OperationInfo.display(operation); }
}
