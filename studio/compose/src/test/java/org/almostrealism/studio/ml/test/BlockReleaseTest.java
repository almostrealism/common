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

package org.almostrealism.studio.ml.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.Cell;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.model.Block;
import org.almostrealism.model.DefaultBlock;
import org.almostrealism.model.ForwardOnlyBlock;
import org.almostrealism.studio.dsl.audio.MultiChannelDspFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Supplier;

/**
 * Tests that the block adapters the audio mixdown builds release the blocks they own when they
 * are destroyed: a {@link ForwardOnlyBlock} destroys the block it wraps, and the per-channel
 * dispatch block of {@link MultiChannelDspFeatures#perChannelBlock} destroys every channel block.
 * Without these, releasing a built mixdown left the wrapped layers' buffers allocated.
 */
public class BlockReleaseTest extends TestSuiteBase implements MultiChannelDspFeatures {

	/** Samples per channel of the blocks under test. */
	private static final int SIGNAL_SIZE = 8;

	/**
	 * A pass-through block that counts how many times it is destroyed.
	 */
	private static final class CountingBlock extends DefaultBlock {
		/** How many times {@link #destroy()} ran. */
		private int destroyed;

		/**
		 * Creates a pass-through block of the given shape.
		 *
		 * @param shape the input and output shape
		 */
		CountingBlock(TraversalPolicy shape) {
			super(shape, shape, null, Cell.of(
					(BiFunction<Producer<PackedCollection>, Receptor<PackedCollection>,
							Supplier<Runnable>>) (in, next) -> new OperationList()));
		}

		/** Counts the call, then runs the inherited release. */
		@Override
		public void destroy() {
			destroyed++;
			super.destroy();
		}
	}

	/** Destroying a {@link ForwardOnlyBlock} destroys the block it wraps, exactly once per call. */
	@Test(timeout = 60000)
	public void forwardOnlyBlockDestroysWrappedBlock() {
		CountingBlock wrapped = new CountingBlock(shape(1, SIGNAL_SIZE));
		ForwardOnlyBlock block = new ForwardOnlyBlock(wrapped);
		Assert.assertEquals("nothing is destroyed before destroy()", 0, wrapped.destroyed);

		block.destroy();
		Assert.assertEquals("the wrapped block is destroyed", 1, wrapped.destroyed);
	}

	/**
	 * Destroying the per-channel dispatch block destroys every channel block, and the block keeps
	 * its own copy of the channel list, so a caller clearing its list afterwards does not stop the
	 * release.
	 */
	@Test(timeout = 60000)
	public void perChannelBlockDestroysChannelBlocks() {
		int channels = 3;
		List<CountingBlock> counted = new ArrayList<>();
		List<Block> channelBlocks = new ArrayList<>();
		for (int c = 0; c < channels; c++) {
			CountingBlock b = new CountingBlock(shape(1, SIGNAL_SIZE));
			counted.add(b);
			channelBlocks.add(b);
		}

		Block dispatch = perChannelBlock(channelBlocks, channels, SIGNAL_SIZE);
		channelBlocks.clear();
		Assert.assertEquals("the dispatch block keeps the multi-channel shape",
				channels, dispatch.getInputShape().length(0));

		dispatch.destroy();
		for (int c = 0; c < channels; c++) {
			Assert.assertEquals("channel block " + c + " is destroyed", 1, counted.get(c).destroyed);
		}
	}

	/** A per-channel block over a single channel releases that channel's block. */
	@Test(timeout = 60000)
	public void perChannelBlockSingleChannel() {
		CountingBlock only = new CountingBlock(shape(1, SIGNAL_SIZE));
		Block dispatch = perChannelBlock(List.of(only), 1, SIGNAL_SIZE);

		dispatch.destroy();
		Assert.assertEquals("the single channel block is destroyed", 1, only.destroyed);
	}
}
