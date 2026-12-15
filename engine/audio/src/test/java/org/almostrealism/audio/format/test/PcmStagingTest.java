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

package org.almostrealism.audio.format.test;

import io.almostrealism.code.MemoryProvider;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.format.PcmStaging;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.RAM;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;

import java.io.IOException;
import java.nio.DoubleBuffer;
import java.nio.FloatBuffer;

/**
 * {@link PcmStaging} returns a staging allocation to its provider when filling
 * it fails, and refuses a provider whose element width it cannot write into
 * before allocating anything. The staging is driven through a provider that
 * delegates to the real native-buffer provider and records what it is asked
 * to do.
 */
public class PcmStagingTest extends TestSuiteBase {

	/**
	 * A fill that fails (as reading a truncated file does) propagates its
	 * failure, and the allocation it was writing into is deallocated exactly once.
	 */
	@Test(timeout = 60000)
	public void failedFillReleasesStaging() {
		Tracking<?> provider = nativeProvider(0);
		IOException failure = new IOException("truncated");

		try {
			PcmStaging.stage(provider, 2, 16, 44100, new Fill() {
				@Override
				void write() throws IOException {
					throw failure;
				}
			});
			Assert.fail("The fill failure should propagate");
		} catch (IOException e) {
			Assert.assertSame(failure, e);
		}

		Assert.assertEquals(1, provider.allocations);
		Assert.assertEquals(1, provider.deallocations);
		Assert.assertSame(provider.allocated, provider.deallocated);
	}

	/**
	 * A fill that succeeds keeps its allocation, which backs the returned audio.
	 *
	 * @throws IOException if staging fails
	 */
	@Test(timeout = 60000)
	public void successfulFillKeepsStaging() throws IOException {
		Tracking<?> provider = nativeProvider(0);
		WaveData data = PcmStaging.stage(provider, 1, 4, 44100, new Fill() {
			@Override
			void write() { }
		});

		Assert.assertEquals(1, provider.allocations);
		Assert.assertEquals(0, provider.deallocations);
		Assert.assertEquals(4, data.getFrameCount());
	}

	/**
	 * A provider with an element width other than single or double precision
	 * (for example half precision) is reported as an {@link IOException} naming
	 * the width, and nothing is allocated from it.
	 */
	@Test(timeout = 60000)
	public void unsupportedWidthIsRejectedBeforeAllocating() {
		Tracking<?> provider = nativeProvider(2);

		try {
			PcmStaging.stage(provider, 2, 16, 44100, new Fill() {
				@Override
				void write() { }
			});
			Assert.fail("A 2-byte provider should be rejected");
		} catch (IOException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("2 bytes"));
		}

		Assert.assertEquals(0, provider.allocations);
	}

	/**
	 * Returns a tracking wrapper around the native-buffer provider, skipping the
	 * calling test on a configuration whose native buffers are neither single nor
	 * double precision.
	 *
	 * @param numberSize the element width to report, or 0 for the provider's own
	 * @return the tracking provider
	 */
	private static Tracking<?> nativeProvider(int numberSize) {
		return track(Hardware.getLocalHardware().getNativeBufferMemoryProvider(), numberSize);
	}

	/**
	 * Wraps a provider in a tracking provider, skipping the calling test when the
	 * provider is neither single nor double precision.
	 *
	 * @param provider   the provider to wrap
	 * @param numberSize the element width to report, or 0 for the provider's own
	 * @param <T>        the provider's memory type
	 * @return the tracking provider
	 */
	private static <T extends RAM> Tracking<T> track(MemoryProvider<T> provider, int numberSize) {
		Assume.assumeTrue(provider.getNumberSize() == Float.BYTES
				|| provider.getNumberSize() == Double.BYTES);
		return new Tracking<>(provider, numberSize);
	}

	/** A fill that runs the same action for either precision. */
	private abstract static class Fill implements PcmStaging.Fill {
		/**
		 * Writes, or fails to write, the samples.
		 *
		 * @throws IOException if the write fails
		 */
		abstract void write() throws IOException;

		@Override
		public void floats(FloatBuffer staging) throws IOException { write(); }

		@Override
		public void doubles(DoubleBuffer staging) throws IOException { write(); }
	}

	/**
	 * A provider that delegates to another and records allocations and
	 * deallocations, optionally reporting a different element width.
	 */
	private static final class Tracking<T extends RAM> implements MemoryProvider<T> {
		/** The provider that owns the memory. */
		private final MemoryProvider<T> delegate;

		/** The element width to report, or 0 for the delegate's. */
		private final int numberSize;

		/** Number of allocations requested. */
		private int allocations;

		/** Number of deallocations requested. */
		private int deallocations;

		/** The most recent allocation. */
		private T allocated;

		/** The most recently deallocated memory. */
		private T deallocated;

		/**
		 * Creates a tracking provider.
		 *
		 * @param delegate   the provider that owns the memory
		 * @param numberSize the element width to report, or 0 for the delegate's
		 */
		private Tracking(MemoryProvider<T> delegate, int numberSize) {
			this.delegate = delegate;
			this.numberSize = numberSize;
		}

		@Override
		public String getName() { return "Tracking(" + delegate.getName() + ")"; }

		@Override
		public int getNumberSize() {
			return numberSize > 0 ? numberSize : delegate.getNumberSize();
		}

		@Override
		public T allocate(int size) {
			allocations++;
			allocated = delegate.allocate(size);
			return allocated;
		}

		@Override
		public void deallocate(int size, T mem) {
			deallocations++;
			deallocated = mem;
			delegate.deallocate(size, mem);
		}

		@Override
		public void getMem(T mem, int sOffset, double[] out, int oOffset, int length) {
			delegate.getMem(mem, sOffset, out, oOffset, length);
		}
	}
}
