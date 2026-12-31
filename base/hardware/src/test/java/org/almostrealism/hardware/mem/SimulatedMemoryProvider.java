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

package org.almostrealism.hardware.mem;

import io.almostrealism.code.MemoryProvider;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link HardwareMemoryProvider} of one-byte elements whose blocks have an address and a size
 * but no memory behind them, for tests of what the parent class does around its backend.
 */
class SimulatedMemoryProvider extends HardwareMemoryProvider<RAM> {
	/** Gives each block its own address. */
	private final AtomicLong nextAddress = new AtomicLong(0x7d00_0000_0000L);

	/** How many blocks the backend has freed. */
	final AtomicInteger freed = new AtomicInteger();

	/** Run by the backend before it creates a block, and may throw to fail the allocation. */
	volatile Runnable onCreate = () -> { };

	/** Run by the backend before it frees a block, and may throw to fail the release. */
	volatile Runnable onFree = () -> { };

	/** How many bytes larger than requested the created blocks report themselves to be. */
	volatile long excess;

	/**
	 * Creates a provider.
	 *
	 * @param memoryMax the most bytes that may be allocated at once
	 */
	SimulatedMemoryProvider(long memoryMax) {
		super(memoryMax);
	}

	/**
	 * Whether the block at each address has been freed, kept apart from the blocks themselves so
	 * that the collector can still find a block unreachable.
	 */
	private final Map<Long, AtomicBoolean> released = new ConcurrentHashMap<>();

	@Override
	protected RAM createMemory(int size, long bytes) {
		onCreate.run();
		long address = nextAddress.getAndAdd(0x1_0000_0000L);
		AtomicBoolean state = new AtomicBoolean();
		released.put(address, state);
		return new Block(this, address, bytes + excess, state);
	}

	@Override
	protected void deallocate(NativeRef<RAM> ref) {
		onFree.run();
		released.remove(ref.getAddress()).set(true);
		freed.incrementAndGet();
	}

	/** Reports that no kernel holds any block, without consulting the hardware's guard. */
	@Override
	protected ReservationState reservations(long address) { return ReservationState.NONE; }

	@Override
	public void getMem(RAM mem, int sOffset, double[] out, int oOffset, int length) {
		throw new UnsupportedOperationException("A simulated block has no contents");
	}

	@Override
	public int getNumberSize() { return 1; }

	@Override
	public String getName() { return "simulated"; }

	/**
	 * A block with no memory behind it. Like a block of a backend whose handle is invalid once
	 * freed, it cannot report its address after it has been freed.
	 */
	private static class Block extends RAM {
		/** The provider that created this block. */
		private final MemoryProvider<RAM> provider;

		/** The block's address. */
		private final long address;

		/** The block's size in bytes. */
		private final long size;

		/** Whether the backend has freed this block. */
		private final AtomicBoolean released;

		/**
		 * Creates a block.
		 *
		 * @param provider the owning provider
		 * @param address  the block's address
		 * @param size     the block's size in bytes
		 * @param released whether the backend has freed the block, set when it does
		 */
		Block(MemoryProvider<RAM> provider, long address, long size, AtomicBoolean released) {
			this.provider = provider;
			this.address = address;
			this.size = size;
			this.released = released;
		}

		@Override
		public boolean isActive() { return !released.get(); }

		@Override
		public long getContentPointer() {
			if (released.get()) throw new IllegalStateException("The block has been freed");
			return address;
		}

		@Override
		public long getSize() { return size; }

		@Override
		public MemoryProvider getProvider() { return provider; }
	}
}
