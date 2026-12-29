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

	@Override
	protected RAM createMemory(int size) {
		onCreate.run();
		return new Block(this, nextAddress.getAndAdd(0x1_0000_0000L), size + excess);
	}

	@Override
	protected void deallocate(NativeRef<RAM> ref) {
		onFree.run();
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

	/** A block with no memory behind it. */
	private static class Block extends RAM {
		/** The provider that created this block. */
		private final MemoryProvider<RAM> provider;

		/** The block's address. */
		private final long address;

		/** The block's size in bytes. */
		private final long size;

		/**
		 * Creates a block.
		 *
		 * @param provider the owning provider
		 * @param address  the block's address
		 * @param size     the block's size in bytes
		 */
		Block(MemoryProvider<RAM> provider, long address, long size) {
			this.provider = provider;
			this.address = address;
			this.size = size;
		}

		@Override
		public long getContentPointer() { return address; }

		@Override
		public long getSize() { return size; }

		@Override
		public MemoryProvider getProvider() { return provider; }
	}
}
