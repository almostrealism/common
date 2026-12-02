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

import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * An assignment of the {@link MemoryData#isTransient() transient} memory an operation touches to
 * shared memory, under which buffers whose contents are never needed at the same time occupy the
 * same memory, the way a compiler assigns registers. It applies to any operation whose
 * {@link ExecutionStep}s expose the memory they touch, whatever produced it: the forward pass of a
 * model, a simulation step, or any other {@link io.almostrealism.compute.Process} tree.
 *
 * <h2>Use</h2>
 * <p>Create a regime for an optimized operation before it is compiled, call {@link #establish()},
 * and compile the operation. The regime owns the shared memory, so it lives as long as the
 * compiled operation; {@link #destroy() destroying} it releases that memory.</p>
 *
 * <h2>What is shared</h2>
 * <p>A buffer is a candidate when it is memory with no delegate that its allocator declared
 * transient. Whether a buffer is read outside the operation, by a caller after a pass or by
 * another operation, is not visible in the operation, which is why the allocator declares it;
 * everything else is established by analysis of the steps. Each candidate is live over the
 * interval of steps from the first that touches it to the last. It is shared only when the
 * first step that touches it {@link ExecutionStep#isOverwrittenBeforeRead(MemoryData) overwrites
 * all of it before reading it}: otherwise its value crosses from one pass to the next, and it
 * keeps its own memory. Two candidates share memory only when their intervals do not
 * overlap. When a step does not expose the memory it touches ({@link ExecutionStep#isResolvable()}),
 * or when {@link OperationList#enableAutomaticOptimization} lets compiling a list regroup it after
 * the analysis, nothing is shared and {@link #getFallbackReason()} says why.</p>
 *
 * <h2>Why the analysed operation stays valid</h2>
 * <p>Buffers are moved with {@link MemoryData#relocate(MemoryData, int)}, which re-points the
 * very objects the operation refers to, so the operation is not rebuilt. Two buffers share memory
 * only when no step touches both, and a step is the largest unit whose internal order cannot be
 * relied on (a fused kernel). Every hazard {@link OperationList#subdivide()} looks for is between
 * members of one list that would run in the same kernel, which is one step; so no hazard appears
 * after the move that was not present, and cut, when the operation was optimized. Steps that run
 * one after another keep their order, and a buffer's memory is reused only after the last step of
 * its interval.</p>
 *
 * <h2>Block sizes</h2>
 * <p>A block of shared memory is never smaller than a buffer on it. A buffer small enough to be
 * folded into an aggregate kernel argument ({@link MemoryDataArgumentMap#maxAggregateLength})
 * shares only blocks of exactly its own length, because aggregation eligibility and the aggregate
 * signature read the length of the root memory; a larger one takes the smallest free block that
 * fits, or grows the largest free one. Either way a buffer is placed at offset 0 with its own
 * length, so the signatures of the kernels that read it are those it would have without sharing.</p>
 *
 * <h2>Lifetime</h2>
 * <p>A buffer moved onto shared memory belongs to this regime until it is destroyed, which leaves
 * the buffer without memory ({@link MemoryData#isDestroyed()}); its allocator replaces it if it is
 * needed again. While it is shared its contents hold its values only between its own write and the
 * next write by a buffer sharing it, and another regime that finds it refuses to analyse the
 * operation, since a second assignment of the same memory could overlap the first.</p>
 *
 * <p>Every transient buffer the operation touches that is not moved keeps the memory the
 * compiled operation refers to, so the regime {@link MemoryData#pin() pins} it until the regime
 * is destroyed, and no other regime moves it in the meantime. An operation that is compiled
 * without sharing, such as a pass that computes gradients from the activations another pass
 * left, protects the buffers it touches the same way with {@link #retain()}. A pinned buffer is
 * still transient, so every regime whose operation touches it finds it: one that finds it
 * {@link MemoryData#isPinned() pinned} by another leaves it in place and pins it as well, and the
 * buffer stays in place until the last operation that refers to it is released.</p>
 *
 * @author Michael Murray
 */
public class MemorySharingRegime implements Destroyable, ConsoleFeatures {
	/** The steps of the operation, in the order they run. */
	private final List<ExecutionStep> steps;

	/** The transient buffers the steps touch, in the order they are first touched. */
	private final List<Tenant> tenants;

	/** The tenants by the buffer each describes, compared by identity. */
	private final Map<MemoryData, Tenant> tenantsByBuffer;

	/** The shared memory this regime owns and releases when it is destroyed. */
	private final List<Bytes> blocks;

	/** The transient buffers this regime {@link MemoryData#pin() pinned}, to be unpinned when it is destroyed. */
	private final Set<MemoryData> pinned;

	/** The number of tenants moved onto a block this regime owns. */
	private int sharedCount;

	/** Why {@link #establish()} shared nothing, or {@code null}. */
	private String fallbackReason;

	/**
	 * Creates a regime for the given operation, listing its steps without compiling or running
	 * anything. Nothing is shared until {@link #establish()} is called.
	 *
	 * @param operation the optimized operation whose transient memory is to be shared
	 */
	public MemorySharingRegime(Supplier<Runnable> operation) {
		this.steps = ExecutionStep.of(operation);
		this.tenants = new ArrayList<>();
		this.tenantsByBuffer = new IdentityHashMap<>();
		this.blocks = new ArrayList<>();
		this.pinned = Collections.newSetFromMap(new IdentityHashMap<>());
	}

	/**
	 * Works out the interval of steps over which each transient buffer is live and moves buffers
	 * whose intervals do not overlap onto shared blocks. The result is logged with
	 * {@code transientBytes=} (the memory the buffers would occupy with one each) and
	 * {@code occupiedBytes=} (the memory they occupy afterwards).
	 *
	 * <p>When it fails part way, for example because another regime moved a buffer after this
	 * one analysed it, the regime is {@link #destroy() released} before the failure is rethrown:
	 * no block stays allocated, no pin stays held, and each buffer already moved is left without
	 * memory, for its owner to reallocate, exactly as when a regime that succeeded is released.</p>
	 *
	 * @return true if any buffer was moved onto shared memory ({@link #getSharedCount()})
	 * @throws IllegalStateException if a transient buffer the operation touches already shares
	 *                               memory under another regime, or has no memory because one
	 *                               was released
	 */
	public boolean establish() {
		fallbackReason = null;

		if (OperationList.enableAutomaticOptimization) {
			return fallBack("automatic optimization may regroup lists after the analysis");
		}

		for (ExecutionStep step : steps) {
			if (!step.isResolvable()) {
				return fallBack("step " + step.describe() + " does not expose the memory it touches");
			}
		}

		try {
			return share();
		} catch (RuntimeException | Error e) {
			destroy();
			tenants.clear();
			tenantsByBuffer.clear();
			sharedCount = 0;
			throw e;
		}
	}

	/**
	 * Performs the analysis and relocation of {@link #establish()} once its preconditions hold.
	 * A failure part way leaves buffers moved and blocks allocated, which
	 * {@link #establish()} releases before rethrowing.
	 *
	 * @return true if any buffer was moved onto shared memory
	 */
	private boolean share() {
		for (int i = 0; i < steps.size(); i++) {
			ExecutionStep step = steps.get(i);
			for (MemoryData buffer : step.getTouched().getTransientBuffers()) {
				Tenant t = tenantsByBuffer.get(buffer);

				if (t == null) {
					requireOwnMemory(buffer);
					t = new Tenant(buffer);
					tenants.add(t);
					tenantsByBuffer.put(buffer, t);
					t.start = i;
					t.crossPass = !step.isOverwrittenBeforeRead(buffer);
					t.held = buffer.isPinned();
				}

				t.end = i;
			}
		}

		List<Tenant> candidates = new ArrayList<>();
		for (Tenant t : tenants) {
			if (!t.crossPass && !t.held) candidates.add(t);
		}

		candidates.sort(Comparator.comparingInt(t -> t.start));

		List<Block> assignment = new ArrayList<>();
		for (Tenant t : candidates) {
			t.place(assignment);
		}

		for (Block b : assignment) {
			if (b.tenants.size() < 2) {
				b.tenants.forEach(t -> pin(t.buffer));
				continue;
			}

			Bytes shared = new Bytes(b.length);
			blocks.add(shared);
			int moved = 0;

			for (Tenant t : b.tenants) {
				if (t.relocate(shared)) moved++;
			}

			sharedCount += moved;
			if (moved == 0) {
				blocks.remove(blocks.size() - 1);
				shared.destroy();
			}
		}

		for (Tenant t : tenants) {
			if (t.crossPass || t.held) pin(t.buffer);
		}

		long crossPass = tenants.stream().filter(t -> t.crossPass).count();
		long held = tenants.stream().filter(t -> t.held).count();
		log("steps=" + steps.size() + " transientBuffers=" + tenants.size() +
				" sharedBuffers=" + sharedCount + " crossPassBuffers=" + crossPass +
				" heldBuffers=" + held +
				" transientBytes=" + getTransientBytes() + " occupiedBytes=" + getOccupiedBytes());
		return sharedCount > 0;
	}

	/**
	 * Shares nothing, and {@link MemoryData#pin() pins} every transient buffer the steps touch
	 * until this regime is destroyed. This is for an operation that is compiled without sharing
	 * memory, such as the passes of a model compiled for training: the compiled operation refers
	 * to the memory those buffers hold, so no other regime may move them while it is in use.
	 *
	 * <p>Retaining is all or nothing. Another regime may move a buffer after it is checked and
	 * before it is pinned, and then pinning it fails; every pin this regime placed before the
	 * failure is removed before it is rethrown, so the regime holds no pin afterwards.</p>
	 *
	 * @throws IllegalStateException if a transient buffer the operation touches already shares
	 *                               memory under another regime, or has no memory because one
	 *                               was released
	 */
	public void retain() {
		for (ExecutionStep step : steps) {
			step.getTouched().getTransientBuffers().forEach(this::requireOwnMemory);
		}

		try {
			for (ExecutionStep step : steps) {
				step.getTouched().getTransientBuffers().forEach(this::pin);
			}
		} catch (RuntimeException e) {
			// TODO(review): consider RuntimeException | Error here, matching the rollback in establish()
			unpinAll();
			throw e;
		}
	}

	/** Removes every {@link MemoryData#pin() pin} this regime placed. */
	private void unpinAll() {
		pinned.forEach(MemoryData::unpin);
		pinned.clear();
	}

	/**
	 * Returns whether this regime holds a {@link MemoryData#pin() pin} on the given buffer.
	 *
	 * @param buffer a transient buffer
	 * @return true when this regime pinned the buffer and has not yet been destroyed
	 */
	public boolean isPinning(MemoryData buffer) {
		return pinned.contains(buffer);
	}

	/**
	 * Checks that none of the steps touches two buffers that share memory, which
	 * {@link #establish()} guarantees by construction; this is a diagnostic for that guarantee.
	 *
	 * @throws IllegalStateException if a step touches two buffers on the same block
	 */
	public void verify() {
		for (ExecutionStep step : steps) {
			Map<Bytes, Tenant> seen = new IdentityHashMap<>();

			for (MemoryData buffer : step.getTouched().getTransientBuffers()) {
				Tenant t = tenantsByBuffer.get(buffer);
				if (t == null || t.block == null) continue;

				Tenant other = seen.put(t.block, t);
				if (other != null && other != t) {
					throw new IllegalStateException("Step " + step.describe() + " touches " +
							other.describe() + " and " + t.describe() + ", which share memory");
				}
			}
		}
	}

	/**
	 * Returns the number of transient buffers the steps touch.
	 *
	 * @return the number of buffers
	 */
	public int getTransientCount() { return tenants.size(); }

	/**
	 * Returns the number of buffers moved onto shared memory this regime owns, which are the
	 * buffers {@link #isShared(MemoryData)} reports. A block is assigned to two or more buffers,
	 * but one of them may be held in place when another live operation pins it
	 * just before it is moved, so a buffer can occupy a block alone; it still belongs to this
	 * regime, and is counted, because its own memory was released when it was moved.
	 *
	 * @return the number of buffers on shared memory
	 */
	public int getSharedCount() { return sharedCount; }

	/**
	 * Returns why {@link #establish()} shared nothing, or {@code null} when it did not fall back.
	 *
	 * @return the reason, or {@code null}
	 */
	public String getFallbackReason() { return fallbackReason; }

	/**
	 * Returns whether the given memory is one of the buffers this regime moved onto shared memory,
	 * or a view of one.
	 *
	 * @param memory the memory in question
	 * @return true when the memory is shared under this regime
	 */
	public boolean isShared(MemoryData memory) {
		Tenant t = tenantsByBuffer.get(memory.getTransientBuffer());
		return t != null && t.block != null;
	}

	/**
	 * Returns the memory the transient buffers would occupy with one buffer each.
	 *
	 * @return the total size of the buffers in bytes
	 */
	public long getTransientBytes() {
		long total = 0;
		for (Tenant t : tenants) total += t.buffer.getDelegatedLength();
		return total * elementBytes();
	}

	/**
	 * Returns the memory the transient buffers occupy: the shared blocks this regime holds and
	 * the memory of each buffer that was not moved and still holds its own.
	 *
	 * @return the occupied size in bytes
	 */
	public long getOccupiedBytes() {
		long total = getSharedBytes() / elementBytes();
		for (Tenant t : tenants) {
			if (t.block == null && !t.buffer.isDestroyed()) total += t.buffer.getDelegatedLength();
		}

		return total * elementBytes();
	}

	/**
	 * Returns the memory of the shared blocks this regime holds, which is zero once it is
	 * destroyed.
	 *
	 * @return the shared size in bytes
	 */
	public long getSharedBytes() {
		long total = 0;
		for (Bytes b : blocks) total += b.getMemLength();
		return total * elementBytes();
	}

	/**
	 * Records why nothing is shared, logs it, and {@link #retain() pins} the transient buffers
	 * the steps touch, since the operation is compiled against the memory they hold.
	 *
	 * @param reason why nothing is shared
	 * @return false
	 */
	private boolean fallBack(String reason) {
		retain();
		fallbackReason = reason;
		warn("Memory sharing disabled: " + reason);
		return false;
	}

	/**
	 * {@link MemoryData#pin() Pins} the given transient buffer, once, until this regime is
	 * destroyed. The pin is placed before the buffer's memory is checked again, so that a
	 * relocation by another regime either happened before the pin, and is detected, or cannot
	 * happen while it is held.
	 *
	 * @param buffer a transient buffer the steps touch
	 * @throws IllegalStateException if the buffer no longer holds memory of its own
	 */
	private void pin(MemoryData buffer) {
		if (!buffer.isTransient() || isPinning(buffer)) return;

		buffer.pin();

		try {
			requireOwnMemory(buffer);
		} catch (IllegalStateException e) {
			buffer.unpin();
			throw e;
		}

		pinned.add(buffer);
	}

	/**
	 * Checks that the given transient buffer holds memory of its own, which an operation
	 * compiled now can refer to for as long as it is in use.
	 *
	 * @param buffer a transient buffer the steps touch
	 * @throws IllegalStateException if the buffer shares memory under another regime, or has no
	 *                               memory because the regime it was shared under was released
	 */
	private void requireOwnMemory(MemoryData buffer) {
		String description = describe(buffer);

		if (buffer.getDelegate() != null) {
			throw new IllegalStateException(description + " already shares memory under " +
					"another memory sharing regime, so an operation that refers to it cannot be analysed");
		} else if (buffer.isDestroyed()) {
			throw new IllegalStateException(description + " has no memory; the memory " +
					"sharing regime it was shared under has been released");
		}
	}

	/**
	 * Returns a description of a transient buffer, for messages.
	 *
	 * @param buffer the buffer
	 * @return the type and length of the buffer
	 */
	private static String describe(MemoryData buffer) {
		return "Transient " + buffer.getClass().getSimpleName() + "[" + buffer.getMemLength() + "]";
	}

	/**
	 * Returns the size of one element of device memory.
	 *
	 * @return the number of bytes per element
	 */
	private long elementBytes() {
		return Hardware.getLocalHardware().getPrecision().bytes();
	}

	/**
	 * Releases the shared memory this regime holds, first leaving every buffer it moved onto that
	 * memory without memory of its own ({@link MemoryData#relocate(MemoryData, int)} with no
	 * target), so that none of them refers to the released memory. A buffer that was moved again
	 * since, or destroyed, is left as it is. Buffers that were not moved keep their memory, and
	 * the pins this regime placed on them are removed.
	 */
	@Override
	public void destroy() {
		unpinAll();

		for (Tenant t : tenants) {
			if (t.block != null && t.buffer.getDelegate() == t.block) {
				t.buffer.relocate(null, 0);
			}

			t.block = null;
		}

		blocks.forEach(Bytes::destroy);
		blocks.clear();
	}

	/** A transient buffer the steps touch, with the interval over which it is live. */
	private static final class Tenant {
		/** The buffer. */
		private final MemoryData buffer;
		/** The shared block the buffer was moved onto, or {@code null}. */
		private Bytes block;
		/** The first step that touches the buffer. */
		private int start;
		/** The last step that touches the buffer. */
		private int end;
		/** Whether the value of the buffer may cross from one pass to the next. */
		private boolean crossPass;
		/** Whether another live operation pinned the buffer before it could be moved, so it stays in place. */
		private boolean held;

		/**
		 * Creates a tenant with no interval yet.
		 *
		 * @param buffer the buffer
		 */
		private Tenant(MemoryData buffer) {
			this.buffer = buffer;
			this.start = -1;
			this.end = -1;
		}

		/**
		 * Returns a description of the buffer, for messages.
		 *
		 * @return the type and length of the buffer
		 */
		private String describe() {
			return MemorySharingRegime.describe(buffer);
		}

		/**
		 * Moves the buffer onto the given shared block. Another live operation may have
		 * {@link MemoryData#pin() pinned} the buffer since it was analysed, in which case the
		 * buffer refuses the move and still holds its own memory; it is then {@link #held} like a
		 * buffer found pinned during the analysis, and the tenants it would have shared the block
		 * with are unaffected, since their intervals do not overlap one another. A tenant that is
		 * moved stays on the block even if every other tenant of it is held; a block onto which
		 * no tenant moved is released at once, so it is not counted in
		 * {@link MemorySharingRegime#getSharedBytes()}.
		 *
		 * @param shared the block to move the buffer onto
		 * @return true if the buffer was moved, false if it is held in place
		 * @throws IllegalStateException if the buffer no longer holds memory of its own
		 */
		private boolean relocate(Bytes shared) {
			try {
				buffer.relocate(shared, 0);
			} catch (IllegalStateException e) {
				if (buffer.getDelegate() != null || buffer.isDestroyed()) throw e;

				held = true;
				return false;
			}

			block = shared;
			return true;
		}

		/**
		 * Places this tenant on a block that is free from its first step, growing or creating a
		 * block as required; see the class documentation for the rules.
		 *
		 * @param blocks the blocks placed so far, to which a new block is added
		 */
		private void place(List<Block> blocks) {
			int length = buffer.getDelegatedLength();
			boolean small = length <= MemoryDataArgumentMap.maxAggregateLength;

			Block fit = null;
			Block largest = null;

			for (Block b : blocks) {
				if (b.end >= start || b.small != small) continue;

				if (small) {
					if (b.length == length) {
						fit = b;
						break;
					}
				} else if (b.length >= length) {
					if (fit == null || b.length < fit.length) fit = b;
				} else if (largest == null || b.length > largest.length) {
					largest = b;
				}
			}

			if (fit == null && largest != null) {
				largest.length = length;
				fit = largest;
			}

			if (fit == null) {
				fit = new Block(length, small);
				blocks.add(fit);
			}

			fit.tenants.add(this);
			fit.end = end;
		}
	}

	/** A block of memory being assigned to tenants whose intervals do not overlap. */
	private static final class Block {
		/** The tenants placed on this block, in order of their intervals. */
		private final List<Tenant> tenants;
		/** Whether this block holds buffers small enough to be aggregated. */
		private final boolean small;
		/** The length of the block, at least that of every tenant. */
		private int length;
		/** The last step of the interval of the most recent tenant. */
		private int end;

		/**
		 * Creates an empty block.
		 *
		 * @param length the length of the block
		 * @param small  whether the block holds buffers small enough to be aggregated
		 */
		private Block(int length, boolean small) {
			this.tenants = new ArrayList<>();
			this.length = length;
			this.small = small;
			this.end = -1;
		}
	}
}
