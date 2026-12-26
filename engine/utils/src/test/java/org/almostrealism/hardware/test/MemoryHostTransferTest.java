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

package org.almostrealism.hardware.test;

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the host transfers {@link Memory} performs for a
 * {@link org.almostrealism.hardware.MemoryData}: writing a range of a host array, copying a range
 * of another memory region, and reading a range into a host array, each at the offset of the
 * data within its memory.
 */
public class MemoryHostTransferTest extends TestSuiteBase {

	/** {@code setFrom} copies a range of one collection into another, honouring both offsets. */
	@Test(timeout = 60000)
	public void setFromCopiesRangeBetweenMemories() {
		PackedCollection source = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
		PackedCollection view = source.range(shape(4), 2);
		PackedCollection destination = new PackedCollection(4);

		destination.setFrom(1, view, 1, 2);
		Assert.assertArrayEquals(new double[] { 0.0, 4.0, 5.0, 0.0 }, destination.toArray(), 0.0);
	}

	/** {@code getMem} reads a range of a view into float and double arrays at the view's offset. */
	@Test(timeout = 60000)
	public void getMemReadsRangeIntoHostArrays() {
		PackedCollection source = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0);
		PackedCollection view = source.range(shape(3), 3);

		float[] floats = new float[3];
		view.getMem(1, floats, 1, 2);
		Assert.assertArrayEquals(new float[] { 0.0f, 5.0f, 6.0f }, floats, 0.0f);

		double[] doubles = new double[2];
		view.getMem(0, doubles, 0, 2);
		Assert.assertArrayEquals(new double[] { 4.0, 5.0 }, doubles, 0.0);
	}

	/** Single-element and array writes through {@link Memory} land at the expected positions. */
	@Test(timeout = 60000)
	public void memoryWritesHostArraysAtOffset() {
		PackedCollection destination = new PackedCollection(5);
		destination.setMem(0, 1.5);
		destination.setMem(4, 2.5f);

		Memory memory = destination.getMem();
		memory.set(destination.getOffset() + 1, new float[] { 9.0f, 7.0f, 8.0f }, 1, 2);
		memory.set(destination.getOffset() + 3, new double[] { 3.0, 6.0 }, 1, 1);

		Assert.assertArrayEquals(new double[] { 1.5, 7.0, 8.0, 6.0, 2.5 }, destination.toArray(), 0.0);
	}

	/**
	 * The float transfers a {@link MemoryProvider} inherits honour the offset into the host array:
	 * a write converts only the requested range of the source, and a read fills the output array
	 * starting at its offset.
	 */
	@Test(timeout = 60000)
	public void providerFloatTransfersHonourHostOffsets() {
		HostMemory memory = new HostMemory(4);
		memory.set(1, new float[] { 9.0f, 7.0f, 8.0f }, 1, 2);
		Assert.assertArrayEquals(new double[] { 0.0, 7.0, 8.0, 0.0 }, memory.values, 0.0);

		float[] out = { -1.0f, -1.0f, -1.0f };
		memory.get(1, out, 1, 2);
		Assert.assertArrayEquals(new float[] { -1.0f, 7.0f, 8.0f }, out, 0.0f);
	}

	/** Memory held in a host array, whose provider implements only the double transfers. */
	private static class HostMemory implements Memory {
		/** The values of this memory. */
		private final double[] values;

		/**
		 * Creates host memory of the given length.
		 *
		 * @param length the number of values
		 */
		HostMemory(int length) {
			values = new double[length];
		}

		@Override
		public MemoryProvider getProvider() {
			return new HostProvider();
		}
	}

	/** A provider of {@link HostMemory} that inherits every float transfer from {@link MemoryProvider}. */
	private static class HostProvider implements MemoryProvider<HostMemory> {
		@Override
		public String getName() { return "host"; }

		@Override
		public int getNumberSize() { return 8; }

		@Override
		public void deallocate(int size, HostMemory mem) { }

		@Override
		public void setMem(HostMemory mem, int offset, double[] source, int srcOffset, int length) {
			System.arraycopy(source, srcOffset, mem.values, offset, length);
		}

		@Override
		public void getMem(HostMemory mem, int sOffset, double[] out, int oOffset, int length) {
			System.arraycopy(mem.values, sOffset, out, oOffset, length);
		}
	}
}
