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

package org.almostrealism.ml;

import io.almostrealism.compute.Process;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.layers.ConvolutionWeights;
import org.almostrealism.model.WeightedBlock;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.Reference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests of {@link ConvolutionWeights} read from a weight group: stored filters, filters computed
 * from a weight-normalised magnitude and direction, the optional bias, and rejection of groups
 * and shapes that do not describe a convolution.
 */
public class ConvolutionWeightsTest extends TestSuiteBase implements AllocationTestFeatures {

	/** Stored filters are used as they are, and a flat bias is viewed as one value per output channel. */
	@Test(timeout = 60000)
	public void storedFiltersAndBias() {
		Map<String, PackedCollection> map = new HashMap<>();
		map.put("conv.weight", pack(1, 2, 3, 4, 5, 6).reshape(2, 1, 3));
		map.put("conv.bias", pack(7, 8).reshape(1, 2));
		StateDictionary dict = new StateDictionary(map);

		WeightedBlock block = new WeightedBlock(shape(1));
		ConvolutionWeights conv = new ConvolutionWeights(block, dict, "conv");
		Assert.assertEquals(2, conv.getOutputChannels());
		Assert.assertEquals(1, conv.getInputChannels());
		Assert.assertEquals(3, conv.getKernelSize());
		Assert.assertArrayEquals(new double[] {1, 2, 3, 4, 5, 6},
				conv.getWeight().doubleStream().toArray(), 0.0);
		Assert.assertEquals(1, conv.getBias().getShape().getDimensions());
		Assert.assertArrayEquals(new double[] {7, 8}, conv.getBias().doubleStream().toArray(), 0.0);

		block.destroy();
		Assert.assertArrayEquals("borrowed filters survive destroy", new double[] {1, 2, 3, 4, 5, 6},
				dict.require("conv.weight").doubleStream().toArray(), 0.0);
	}

	/**
	 * Weight-normalised filters are {@code g * v / ||v||} per output channel: with directions
	 * {@code (3, 4)} and {@code (0, 5)}, both of norm 5, and magnitudes 2 and 3, the filters are
	 * {@code (1.2, 1.6)} and {@code (0, 3)}. They are a weight of the {@link WeightedBlock}: computed
	 * by its setup, zero before it, and released when it is destroyed. Without a bias entry the
	 * bias is null.
	 */
	@Test(timeout = 60000)
	public void weightNormalisedFilters() {
		Map<String, PackedCollection> map = new HashMap<>();
		map.put("conv.weight_g", pack(2, 3).reshape(2, 1, 1));
		map.put("conv.weight_v", pack(3, 4, 0, 5).reshape(2, 1, 2));
		StateDictionary dict = new StateDictionary(map);

		WeightedBlock block = new WeightedBlock(shape(1));
		ConvolutionWeights conv = new ConvolutionWeights(block, dict, "conv");
		Assert.assertEquals(2, conv.getKernelSize());
		Assert.assertNull(conv.getBias());
		Assert.assertArrayEquals("the filters were computed before setup", new double[4],
				conv.getWeight().doubleStream().toArray(), 0.0);

		Process.optimized(block.setup()).get().run();
		Assert.assertArrayEquals(new double[] {1.2, 1.6, 0.0, 3.0},
				conv.getWeight().doubleStream().toArray(), 1e-6);

		block.destroy();
		Assert.assertNull("the computed filters outlived their owner", conv.getWeight().getMem());
		Assert.assertArrayEquals("the stored direction survives destroy", new double[] {3, 4, 0, 5},
				dict.require("conv.weight_v").doubleStream().toArray(), 0.0);
	}

	/**
	 * The filters of a transposed convolution are {@code [in, out, kernel]}: they are normalised per
	 * input channel, the leading axis, exactly as a convolution's are, and the bias holds one value
	 * per output channel, the second axis, so a bias with one value per input channel is rejected.
	 */
	@Test(timeout = 60000)
	public void transposedFilters() {
		Map<String, PackedCollection> map = new HashMap<>();
		map.put("up.weight_g", pack(2, 3).reshape(2, 1, 1));
		map.put("up.weight_v", pack(3, 4, 0, 5).reshape(2, 1, 2));
		map.put("up.bias", pack(9));
		StateDictionary dict = new StateDictionary(map);

		WeightedBlock block = new WeightedBlock(shape(1));
		ConvolutionWeights conv = ConvolutionWeights.transposed(block, dict, "up");
		Assert.assertEquals(1, conv.getOutputChannels());
		Assert.assertEquals(2, conv.getInputChannels());
		Assert.assertEquals(2, conv.getKernelSize());
		Assert.assertArrayEquals(new double[] {9}, conv.getBias().doubleStream().toArray(), 0.0);

		Process.optimized(block.setup()).get().run();
		Assert.assertArrayEquals(new double[] {1.2, 1.6, 0.0, 3.0},
				conv.getWeight().doubleStream().toArray(), 1e-6);
		block.destroy();
		Assert.assertNull("the computed filters outlived their owner", conv.getWeight().getMem());

		map.put("up.bias", pack(7, 8));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> ConvolutionWeights.transposed(new WeightedBlock(shape(1)), new StateDictionary(map), "up"));
	}

	/**
	 * The filters of a transposed convolution are refused where a convolution is applied, even when
	 * its channel counts are equal and nothing in their shape shows that the axes are exchanged.
	 */
	@Test(timeout = 60000)
	public void transposedFiltersAreNotAConvolution() {
		StateDictionary dict = new StateDictionary(new HashMap<>(
				Map.of("conv.weight", pack(1, 2, 3, 4).reshape(2, 2, 1))));
		WeightedBlock block = new WeightedBlock(shape(1));
		PackedCollection input = pack(1, 10).reshape(1, 2, 1);

		ConvolutionWeights conv = new ConvolutionWeights(block, dict, "conv");
		Assert.assertFalse(conv.isTransposed());
		Assert.assertArrayEquals(new double[] {21, 43},
				sameConvolution1d(cp(input), conv, 1).evaluate().toArray(), 1e-6);

		ConvolutionWeights transposed = ConvolutionWeights.transposed(block, dict, "conv");
		Assert.assertTrue(transposed.isTransposed());
		Assert.assertThrows(IllegalArgumentException.class,
				() -> sameConvolution1d(cp(input), transposed, 1));
		block.destroy();
	}

	/**
	 * When weight-normalised parameters do not fit together, because the magnitude does not hold
	 * one value per channel or the bias does not match, the filters already allocated for them
	 * belong to the block all the same, and are released with it.
	 */
	@Test(timeout = 60000)
	public void rejectedNormalisedGroupsReleaseTheirFilters() {
		Map<String, PackedCollection> wrongMagnitude = new HashMap<>();
		wrongMagnitude.put("conv.weight_g", pack(2, 3, 4));
		wrongMagnitude.put("conv.weight_v", pack(3, 4, 0, 5).reshape(2, 1, 2));

		Map<String, PackedCollection> wrongBias = new HashMap<>();
		wrongBias.put("conv.weight_g", pack(2, 3).reshape(2, 1, 1));
		wrongBias.put("conv.weight_v", pack(3, 4, 0, 5).reshape(2, 1, 2));
		wrongBias.put("conv.bias", pack(1, 2, 3));

		for (Map<String, PackedCollection> map : List.of(wrongMagnitude, wrongBias)) {
			StateDictionary dict = new StateDictionary(map);
			Set<NativeRef<?>> baseline = allocatedBlocks();
			WeightedBlock block = new WeightedBlock(shape(1));
			Assert.assertThrows(IllegalArgumentException.class, () -> new ConvolutionWeights(block, dict, "conv"));
			block.destroy();
			Assert.assertEquals(map.keySet() + " left memory allocated", 0, allocatedSince(baseline));
			Reference.reachabilityFence(block);
		}
	}

	/**
	 * A group with neither form of the filters, filters that are not three-dimensional, and a
	 * bias whose size differs from the output channel count are all rejected.
	 */
	@Test(timeout = 60000)
	public void rejectsInvalidGroups() {
		Map<String, PackedCollection> missing = new HashMap<>();
		missing.put("other.weight", pack(1, 2).reshape(1, 1, 2));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> new ConvolutionWeights(new WeightedBlock(shape(1)), new StateDictionary(missing), "conv"));

		Map<String, PackedCollection> flat = new HashMap<>();
		flat.put("conv.weight", pack(1, 2, 3, 4).reshape(2, 2));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> new ConvolutionWeights(new WeightedBlock(shape(1)), new StateDictionary(flat), "conv"));

		Map<String, PackedCollection> wrongBias = new HashMap<>();
		wrongBias.put("conv.weight", pack(1, 2, 3, 4).reshape(2, 1, 2));
		wrongBias.put("conv.bias", pack(1, 2, 3));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> new ConvolutionWeights(new WeightedBlock(shape(1)), new StateDictionary(wrongBias), "conv"));
	}
}
