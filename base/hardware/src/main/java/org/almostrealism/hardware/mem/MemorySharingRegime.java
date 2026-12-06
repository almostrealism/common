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

import java.lang.ref.Cleaner;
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
 * <p>A retained operation with a step that does not expose the memory it touches may refer to
 * transient buffers no regime can find, and so cannot pin. While such an operation is retained,
 * {@link #establish()} shares nothing in any regime, since any buffer it would move could be one
 * that operation still refers to. The operation is retained until the regime is destroyed or,
 * when its owner abandons it without destroying it, until the regime is no longer reachable: an
 * owner that can no longer reach the regime can no longer reach the compiled operation it owns
 * alongside it either, so that operation can never run again. Without this, one compiled model
 * that is dropped rather than destroyed would stop memory sharing for every later model in the
 * JVM ({@link #isSharingBlockedByHiddenMemory()}).</p>
 *
 * @author Michael Murray
 */
public class MemorySharingRegime implements Destroyable, ConsoleFeatures {
	/**
	 * Guards {@link #hidingRetainers}, and is held by {@link #establish()} from the moment it reads
	 * that count until every buffer it moves has been moved, so that no operation hiding memory
	 * is retained between the check and the move.
	 */
	private static final Object hidingRetainersLock = new Object();

	/**
	 * The number of live regimes that retain an operation with a step that does not expose the
	 * memory it touches. While it is above zero, no regime moves any buffer.
	 *
	 * <p>The count spans the JVM, so one such operation stops sharing for every model. Limiting
	 * the exclusion to the buffers an opaque step can actually touch is a tracked follow-up
	 * ("Scope MemorySharingRegime's hidden-memory exclusion to the buffers an opaque step can
	 * touch").</p>
	 */
	private static int hidingRetainers;

	/**
	 * Stops counting a regime in {@link #hidingRetainers} once it is no longer reachable, for a
	 * regime whose owner dropped it without destroying it.
	 *
	 * <p>This is a backstop, not the contract: an owner must destroy what it compiles, and until it
	 * is collected a dropped regime still blocks sharing. Fixing the owners that drop a compiled
	 * model without destroying it is a tracked follow-up ("Find and fix owners that drop a
	 * CompiledModel without destroy()").</p>
	 */
	private static final Cleaner abandonedRetainers = Cleaner.create();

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
	 * The count this regime holds in {@link #hidingRetainers} while it retains an operation that
	 * hides memory, or {@code null} when it holds none. It is released when the regime is
	 * destroyed, or by {@link #abandonedRetainers} once the regime is no longer reachable.
	 */
	private HiddenMemoryRetention hiddenMemory;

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

		synchronized (hidingRetainersLock) {
			if (hidingRetainers > 0) {
				return fallBack("a retained operation does not expose all the memory it touches");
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
					t = new Tenant(buffer, i, !step.isOverwrittenBeforeRead(buffer));
					tenants.add(t);
					tenantsByBuffer.put(buffer, t);
				} else {
					t.extendTo(i);
				}
			}
		}

		List<Tenant> candidates = new ArrayList<>();
		for (Tenant t : tenants) {
			if (t.isMovable()) candidates.add(t);
		}

		candidates.sort(Comparator.comparingInt(Tenant::getStart));

		List<Block> assignment = new ArrayList<>();
		for (Tenant t : candidates) {
			t.place(assignment);
		}

		for (Block b : assignment) {
			if (b.isShared()) sharedCount += b.allocate(blocks);
		}

		for (Tenant t : tenants) {
			if (!t.isMoved()) pin(t.getBuffer());
		}

		long crossPass = tenants.stream().filter(Tenant::isCrossPass).count();
		long held = tenants.stream().filter(Tenant::isHeld).count();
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
	 * <p>When a step does not expose the memory it touches, the buffers it hides cannot be pinned,
	 * so until this regime is destroyed no regime {@link #establish() shares} any memory. This is
	 * recorded before any buffer is checked or pinned, and while no other regime is between
	 * checking for such an operation and moving its buffers: a regime that has already checked
	 * finishes its moves first, and no regime starts moving buffers once it is recorded. When
	 * retaining fails, the record is removed along with the pins.</p>
	 *
	 * @throws IllegalStateException if a transient buffer the operation touches already shares
	 *                               memory under another regime, or has no memory because one
	 *                               was released
	 */
	public void retain() {
		boolean registered = false;

		if (steps.stream().anyMatch(step -> !step.isResolvable())) {
			synchronized (hidingRetainersLock) {
				if (hiddenMemory == null) {
					hiddenMemory = new HiddenMemoryRetention();
					hidingRetainers++;
					abandonedRetainers.register(this, hiddenMemory);
					registered = true;
				}
			}
		}

		try {
			for (ExecutionStep step : steps) {
				step.getTouched().getTransientBuffers().forEach(this::requireOwnMemory);
			}

			for (ExecutionStep step : steps) {
				step.getTouched().getTransientBuffers().forEach(this::pin);
			}
		} catch (RuntimeException | Error e) {
			unpinAll();
			if (registered) releaseHiddenMemory();
			throw e;
		}
	}

	/**
	 * Stops counting this regime in {@link #hidingRetainers}, if it is counted, so that other
	 * regimes may share memory again once no other operation hiding memory is retained.
	 */
	private void releaseHiddenMemory() {
		synchronized (hidingRetainersLock) {
			if (hiddenMemory != null) {
				hiddenMemory.run();
				hiddenMemory = null;
			}
		}
	}

	/**
	 * Returns whether this regime retains an operation with a step that does not expose the
	 * memory it touches, which keeps every regime from sharing memory until this one is destroyed.
	 *
	 * @return true while this regime retains memory it cannot see
	 */
	public boolean isRetainingHiddenMemory() {
		synchronized (hidingRetainersLock) {
			return hiddenMemory != null;
		}
	}

	/**
	 * Returns whether {@link #establish()} would currently share nothing in any regime because a
	 * live regime retains an operation with a step that does not expose the memory it touches.
	 * A regime that was dropped without being destroyed stops counting once it has been
	 * garbage collected.
	 *
	 * @return true while some retained operation hides memory
	 */
	public static boolean isSharingBlockedByHiddenMemory() {
		synchronized (hidingRetainersLock) {
			return hidingRetainers > 0;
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
				if (t == null || !t.isMoved()) continue;

				Tenant other = seen.put(t.getBlock(), t);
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
		return t != null && t.isMoved();
	}

	/**
	 * Returns the memory the transient buffers would occupy with one buffer each.
	 *
	 * @return the total size of the buffers in bytes
	 */
	public long getTransientBytes() {
		long total = 0;
		for (Tenant t : tenants) total += t.getLength();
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
			if (!t.isMoved() && !t.getBuffer().isDestroyed()) total += t.getLength();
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
	 * Releases the device memory of the shared blocks this regime holds while keeping the
	 * assignment: every buffer moved onto a block stays a view of it, and the operation that
	 * refers to those buffers stays valid, because each block is {@link MemoryDataAdapter#evict()
	 * evicted} rather than destroyed. Until {@link #restore()} is called the shared buffers have
	 * no memory, so the operation must not run.
	 *
	 * <p>The contents of a shared block never outlive a pass, since every buffer on it is
	 * overwritten before it is read, so nothing is lost. This is for an operation that is idle
	 * for long periods, such as a model that generates on request, whose owner wants to hold only
	 * its parameters between passes. No pass may be in flight.</p>
	 */
	public void evict() {
		blocks.forEach(Bytes::evict);
	}

	/**
	 * Allocates again the shared blocks released by {@link #evict()}, if any, so that the
	 * operation may run. Blocks that were not evicted are left as they are.
	 */
	public void restore() {
		blocks.forEach(Bytes::restore);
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
		String description = "Transient " + buffer.describeMemory();

		if (buffer.getDelegate() != null) {
			throw new IllegalStateException(description + " already shares memory under " +
					"another memory sharing regime, so an operation that refers to it cannot be analysed");
		} else if (buffer.isDestroyed()) {
			throw new IllegalStateException(description + " has no memory; the memory " +
					"sharing regime it was shared under has been released");
		}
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
		releaseHiddenMemory();

		tenants.forEach(Tenant::release);

		blocks.forEach(Bytes::destroy);
		blocks.clear();
	}

	/**
	 * One count in {@link #hidingRetainers}, held by a regime that retains an operation hiding
	 * memory. Running it removes the count, once: either the regime is destroyed, or the regime
	 * became unreachable and {@link #abandonedRetainers} runs it. It refers to no regime, so it
	 * does not keep one reachable.
	 */
	private static final class HiddenMemoryRetention implements Runnable {
		/** Whether the count is still held. */
		private boolean counted = true;

		/** Removes the count from {@link #hidingRetainers}, if it is still held. */
		@Override
		public void run() {
			synchronized (hidingRetainersLock) {
				if (counted) {
					counted = false;
					hidingRetainers--;
				}
			}
		}
	}

	/** A transient buffer the steps touch, with the interval over which it is live. */
	private static final class Tenant {
		/** The buffer. */
		private final MemoryData buffer;
		/** The first step that touches the buffer. */
		private final int start;
		/** Whether the value of the buffer may cross from one pass to the next. */
		private final boolean crossPass;
		/** The last step that touches the buffer. */
		private int end;
		/** Whether another live operation pinned the buffer before it could be moved, so it stays in place. */
		private boolean held;
		/** The shared block the buffer was moved onto, or {@code null}. */
		private Bytes block;

		/**
		 * Creates a tenant whose interval is, so far, the single step that first touches it.
		 *
		 * @param buffer    the buffer
		 * @param start     the first step that touches the buffer
		 * @param crossPass whether the value of the buffer may cross from one pass to the next,
		 *                  because the first step that touches it does not overwrite it first
		 */
		private Tenant(MemoryData buffer, int start, boolean crossPass) {
			this.buffer = buffer;
			this.start = start;
			this.end = start;
			this.crossPass = crossPass;
			this.held = buffer.isPinned();
		}

		/**
		 * Returns the buffer this tenant describes.
		 *
		 * @return the buffer
		 */
		private MemoryData getBuffer() { return buffer; }

		/**
		 * Returns the length of the buffer.
		 *
		 * @return the number of elements of the buffer
		 */
		private int getLength() { return buffer.getDelegatedLength(); }

		/**
		 * Returns the first step that touches the buffer.
		 *
		 * @return the index of the step
		 */
		private int getStart() { return start; }

		/**
		 * Returns the last step that touches the buffer, so far.
		 *
		 * @return the index of the step
		 */
		private int getEnd() { return end; }

		/**
		 * Extends the interval of this tenant to the given step, a later step that touches it.
		 *
		 * @param step the index of the step
		 */
		private void extendTo(int step) { end = step; }

		/**
		 * Returns whether the value of the buffer may cross from one pass to the next.
		 *
		 * @return true when the first step that touches the buffer may read it first
		 */
		private boolean isCrossPass() { return crossPass; }

		/**
		 * Returns whether another live operation pinned the buffer, so it stays in place.
		 *
		 * @return true when the buffer is held in place
		 */
		private boolean isHeld() { return held; }

		/**
		 * Returns whether the buffer may be moved onto shared memory.
		 *
		 * @return true when its value does not cross passes and it is not held
		 */
		private boolean isMovable() { return !crossPass && !held; }

		/**
		 * Returns whether the buffer was moved onto a shared block.
		 *
		 * @return true when the buffer is on a block of this regime
		 */
		private boolean isMoved() { return block != null; }

		/**
		 * Returns the shared block the buffer was moved onto.
		 *
		 * @return the block, or {@code null}
		 */
		private Bytes getBlock() { return block; }

		/**
		 * Returns a description of the buffer, for messages.
		 *
		 * @return the type and length of the buffer
		 */
		private String describe() {
			return "Transient " + buffer.describeMemory();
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
		 * Leaves the buffer without memory if it is still on the block it was moved onto, so
		 * that it does not refer to that block once the block is released; a buffer moved again
		 * since, or destroyed, is left as it is. Afterwards this tenant is on no block.
		 */
		private void release() {
			if (block != null && buffer.getDelegate() == block) {
				buffer.relocate(null, 0);
			}

			block = null;
		}

		/**
		 * Places this tenant on a block that is free from its first step, growing or creating a
		 * block as required; see the class documentation for the rules.
		 *
		 * @param blocks the blocks placed so far, to which a new block is added
		 */
		private void place(List<Block> blocks) {
			int length = getLength();
			boolean small = length <= MemoryDataArgumentMap.maxAggregateLength;

			Block fit = null;
			Block largest = null;

			for (Block b : blocks) {
				if (!b.isFreeFor(start, small)) continue;

				if (small) {
					if (b.getLength() == length) {
						fit = b;
						break;
					}
				} else if (b.getLength() >= length) {
					if (fit == null || b.getLength() < fit.getLength()) fit = b;
				} else if (largest == null || b.getLength() > largest.getLength()) {
					largest = b;
				}
			}

			if (fit == null) fit = largest;

			if (fit == null) {
				fit = new Block(small);
				blocks.add(fit);
			}

			fit.add(this);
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
		 * Creates an empty block, which takes the length of the tenants added to it.
		 *
		 * @param small whether the block holds buffers small enough to be aggregated
		 */
		private Block(boolean small) {
			this.tenants = new ArrayList<>();
			this.small = small;
			this.end = -1;
		}

		/**
		 * Returns the length of the block.
		 *
		 * @return the length, at least that of every tenant placed on the block
		 */
		private int getLength() { return length; }

		/**
		 * Returns whether a tenant whose interval begins at the given step, of the given size
		 * class, may be placed on this block: the interval of every tenant on it ends earlier,
		 * and it holds buffers of the same size class.
		 *
		 * @param start the first step of the tenant's interval
		 * @param small whether the tenant is small enough to be aggregated
		 * @return true when the tenant may be placed here
		 */
		private boolean isFreeFor(int start, boolean small) {
			return end < start && this.small == small;
		}

		/**
		 * Places the given tenant on this block, growing the block to its length if needed.
		 *
		 * @param tenant a tenant for which this block {@link #isFreeFor(int, boolean) is free}
		 */
		private void add(Tenant tenant) {
			tenants.add(tenant);
			length = Math.max(length, tenant.getLength());
			end = tenant.getEnd();
		}

		/**
		 * Returns whether two or more tenants were placed on this block, so that allocating
		 * shared memory for it saves memory.
		 *
		 * @return true when the block has more than one tenant
		 */
		private boolean isShared() { return tenants.size() > 1; }

		/**
		 * Allocates the shared memory of this block and moves its tenants onto it. A tenant
		 * that is held in place is not moved; when none moves, the memory is released at once.
		 *
		 * @param allocated the shared memory the regime owns, to which the memory of this block
		 *                  is added before any tenant moves, so that a failure part way leaves
		 *                  it for the regime to release, and from which it is removed again
		 *                  when no tenant moved onto it
		 * @return the number of tenants moved
		 */
		private int allocate(List<Bytes> allocated) {
			Bytes shared = new Bytes(length);
			allocated.add(shared);
			int moved = 0;

			for (Tenant t : tenants) {
				if (t.relocate(shared)) moved++;
			}

			if (moved == 0) {
				allocated.remove(allocated.size() - 1);
				shared.destroy();
			}

			return moved;
		}
	}
}
