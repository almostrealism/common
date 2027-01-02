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

package org.almostrealism.render.test;

import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.mem.NativeRef;
import org.almostrealism.render.SuperSampler;
import org.almostrealism.util.AllocationTestFeatures;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.ref.Reference;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests that {@link SuperSampler} averages its samples and forwards a release to the
 * evaluables it created from them, which nothing else refers to.
 */
public class SuperSamplerReleaseTest extends TestSuiteBase implements AllocationTestFeatures {

	/**
	 * Creates a sample of a single brightness.
	 *
	 * @param releases   counts the releases that reach the sample
	 * @param brightness the value of every channel
	 * @return the sample
	 */
	private Producer<PackedCollection> sample(AtomicInteger releases, double brightness) {
		return () -> new ReleaseCountingEvaluable<>(args -> new RGB(brightness, brightness, brightness), releases);
	}

	/** Evaluating at a pixel averages the samples and releases each of them once. */
	@Test(timeout = 60000)
	public void samplesAreReleased() {
		AtomicInteger releases = new AtomicInteger();
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ sample(releases, 0.2), sample(releases, 0.4) },
				{ sample(releases, 0.6), sample(releases, 0.8) }
		};

		PackedCollection result = new SuperSampler(samples).evaluate(new Pair(0.0, 0.0));

		for (int i = 0; i < 3; i++) {
			assertEquals(0.5, result.toDouble(i), 1e-5);
		}

		Assert.assertEquals(4, releases.get());
	}

	/**
	 * Releasing the evaluable that writes a batch into a bank of colors releases each sample once,
	 * as releasing the sampler's own evaluable does.
	 */
	@Test(timeout = 60000)
	public void batchEvaluableReleasesSamples() {
		AtomicInteger releases = new AtomicInteger();
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ sample(releases, 0.2), sample(releases, 0.4) },
				{ sample(releases, 0.6), sample(releases, 0.8) }
		};

		Evaluable<PackedCollection> batch = new SuperSampler(samples).get().into(RGB.bank(2));
		Memoizing.releaseMemoized(batch);
		Assert.assertEquals(4, releases.get());
	}

	/**
	 * A sample that produces no color contributes black to the average, and one evaluable of
	 * the sampler averages correctly at several pixels in turn.
	 */
	@Test(timeout = 60000)
	public void missingSampleContributesBlack() {
		AtomicInteger releases = new AtomicInteger();
		Producer<PackedCollection> missing = () -> new ReleaseCountingEvaluable<PackedCollection>(args -> null, releases);
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ sample(releases, 0.4), missing },
				{ sample(releases, 0.8), missing }
		};

		Evaluable<PackedCollection> sampler = new SuperSampler(samples).get();

		for (int pixel = 0; pixel < 3; pixel++) {
			PackedCollection result = sampler.evaluate(new Pair(pixel, pixel));

			for (int i = 0; i < 3; i++) {
				assertEquals(0.3, result.toDouble(i), 1e-5);
			}
		}
	}

	/**
	 * Each sample is evaluated at the position of the pixel offset by its place in the grid,
	 * the first index being horizontal, for a grid that differs in width and height.
	 */
	@Test(timeout = 60000)
	public void samplesAreEvaluatedAtSubPixelPositions() {
		int w = 2;
		int h = 4;
		double[][][] positions = new double[w][h][];
		Producer<PackedCollection>[][] samples = new Producer[w][h];

		for (int i = 0; i < w; i++) {
			for (int j = 0; j < h; j++) {
				int x = i;
				int y = j;
				samples[i][j] = () -> args -> {
					Pair position = (Pair) args[0];
					positions[x][y] = new double[] { position.getX(), position.getY() };
					return new RGB(1.0, 1.0, 1.0);
				};
			}
		}

		Evaluable<PackedCollection> sampler = new SuperSampler(samples).get();

		for (int pixel = 0; pixel < 2; pixel++) {
			sampler.evaluate(new Pair(pixel + 3.0, pixel + 7.0));

			for (int i = 0; i < w; i++) {
				for (int j = 0; j < h; j++) {
					assertEquals(pixel + 3.0 + i / 2.0, positions[i][j][0], 1e-5);
					assertEquals(pixel + 7.0 + j / 4.0, positions[i][j][1], 1e-5);
				}
			}
		}
	}

	/**
	 * Creates a sample of a single brightness that can also be evaluated into a bank of colors,
	 * filling every color of the bank with that brightness.
	 *
	 * @param brightness the value of every channel
	 * @return the sample
	 */
	private Producer<PackedCollection> batchSample(double brightness) {
		return () -> new Evaluable<PackedCollection>() {
			@Override
			public PackedCollection evaluate(Object... args) {
				return new RGB(brightness, brightness, brightness);
			}

			@Override
			public Evaluable<PackedCollection> into(Object destination) {
				return args -> ((PackedCollection) destination).fill(brightness);
			}
		};
	}

	/**
	 * Evaluating into a bank of colors writes the average of the samples to every color of the
	 * bank, for every pixel of the batch, replacing what the bank held; evaluating again with the
	 * same evaluable writes the same average rather than accumulating.
	 */
	@Test(timeout = 60000)
	public void batchWritesAverageToEveryPixel() {
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ batchSample(0.2), batchSample(0.4) },
				{ batchSample(0.6), batchSample(0.8) }
		};

		int pixels = 4;
		PackedCollection positions = Pair.bank(pixels);
		PackedCollection colors = RGB.bank(pixels).fill(1.0);

		Evaluable<PackedCollection> batch = new SuperSampler(samples).get().into(colors);

		for (int r = 0; r < 2; r++) {
			batch.evaluate(positions);

			for (int i = 0; i < pixels * 3; i++) {
				assertEquals(0.5, colors.toDouble(i), 1e-5);
			}
		}
	}

	/**
	 * A sampler with a single sample writes that sample's color to every pixel of a batch. With
	 * one sample the average is only a reshape of its color, which must keep the count of the batch.
	 */
	@Test(timeout = 60000)
	public void singleSampleBatchWritesEveryPixel() {
		Producer<PackedCollection>[][] samples = new Producer[][] { { batchSample(0.7) } };

		int pixels = 5;
		PackedCollection colors = RGB.bank(pixels);
		new SuperSampler(samples).get().into(colors).evaluate(Pair.bank(pixels));

		for (int i = 0; i < pixels * 3; i++) {
			assertEquals(0.7, colors.toDouble(i), 1e-5);
		}
	}

	/**
	 * Creates a sample whose color at position {@code (x, y)} is {@code (x, y, x + y)}, which can
	 * also be evaluated into a bank of colors at a bank of positions.
	 *
	 * @return the sample
	 */
	private Producer<PackedCollection> positionSample() {
		return () -> new Evaluable<PackedCollection>() {
			@Override
			public PackedCollection evaluate(Object... args) {
				double[] position = ((PackedCollection) args[0]).toArray(0, 2);
				return new RGB(position[0], position[1], position[0] + position[1]);
			}

			@Override
			public Evaluable<PackedCollection> into(Object destination) {
				return args -> {
					PackedCollection colors = (PackedCollection) destination;

					for (int k = 0; k < colors.getCount(); k++) {
						colors.set(k, evaluate(((PackedCollection) args[0]).get(k)));
					}

					return colors;
				};
			}
		};
	}

	/**
	 * Evaluating a pixel on its own and as part of a batch give the same average, for samples
	 * whose color depends on the position they are evaluated at.
	 */
	@Test(timeout = 60000)
	public void batchMatchesSinglePixels() {
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ positionSample(), positionSample(), positionSample() },
				{ positionSample(), positionSample(), positionSample() }
		};

		PackedCollection positions = Pair.bank(3).fill(3.0, 7.0, 5.0, 11.0, 13.0, 17.0);
		PackedCollection colors = RGB.bank(3);
		Evaluable<PackedCollection> sampler = new SuperSampler(samples).get();
		sampler.into(colors).evaluate(positions);

		for (int k = 0; k < 3; k++) {
			double px = positions.toDouble(2 * k);
			double py = positions.toDouble(2 * k + 1);
			double x = px + 1.0 / 4.0;
			double y = py + 1.0 / 3.0;
			double[] expected = { x, y, x + y };
			PackedCollection color = sampler.evaluate(new Pair(px, py));

			for (int i = 0; i < 3; i++) {
				assertEquals(expected[i], color.toDouble(i), 1e-5);
				assertEquals(expected[i], colors.toDouble(3 * k + i), 1e-5);
			}
		}
	}

	/**
	 * Evaluating into a bank of colors evaluates each sample at every pixel position of the
	 * batch offset by the sample's place in the grid, the first index being horizontal, for a
	 * grid that differs in width and height.
	 */
	@Test(timeout = 60000)
	public void batchSamplesAreEvaluatedAtSubPixelPositions() {
		int w = 2;
		int h = 4;
		int pixels = 3;
		double[][][] positions = new double[w][h][];
		Producer<PackedCollection>[][] samples = new Producer[w][h];

		for (int i = 0; i < w; i++) {
			for (int j = 0; j < h; j++) {
				int x = i;
				int y = j;
				samples[i][j] = () -> new Evaluable<PackedCollection>() {
					@Override
					public PackedCollection evaluate(Object... args) {
						return new RGB(0.0, 0.0, 0.0);
					}

					@Override
					public Evaluable<PackedCollection> into(Object destination) {
						return args -> {
							positions[x][y] = ((PackedCollection) args[0]).toArray(0, 2 * pixels);
							return (PackedCollection) destination;
						};
					}
				};
			}
		}

		PackedCollection pixelPositions = Pair.bank(pixels).fill(3.0, 7.0, 5.0, 11.0, 13.0, 17.0);
		new SuperSampler(samples).get().into(RGB.bank(pixels)).evaluate(pixelPositions);

		double[] pixelX = { 3.0, 5.0, 13.0 };
		double[] pixelY = { 7.0, 11.0, 17.0 };

		for (int i = 0; i < w; i++) {
			for (int j = 0; j < h; j++) {
				for (int k = 0; k < pixels; k++) {
					assertEquals(pixelX[k] + i / 2.0, positions[i][j][2 * k], 1e-5);
					assertEquals(pixelY[k] + j / 4.0, positions[i][j][2 * k + 1], 1e-5);
				}
			}
		}
	}

	/**
	 * An evaluable of the sampler holds no memory for the offsets of its samples, or for the
	 * positions it evaluates them at, once an evaluation has finished: evaluating at one pixel and
	 * into a bank of colors, twice each, leaves no block of the size of a position allocated,
	 * although the evaluable is still reachable and usable.
	 */
	@Test(timeout = 60000)
	public void evaluationsLeaveNoPositionMemory() {
		Producer<PackedCollection>[][] samples = new Producer[][] {
				{ batchSample(0.2), batchSample(0.4) },
				{ batchSample(0.6), batchSample(0.8) }
		};

		long bytes = 2L * Hardware.getLocalHardware().getPrecision().bytes();
		Pair pixel = new Pair(3.0, 7.0);
		PackedCollection positions = Pair.bank(4);
		PackedCollection colors = RGB.bank(4);
		Set<NativeRef<?>> baseline = allocatedBlocks();

		Evaluable<PackedCollection> sampler = new SuperSampler(samples).get();

		for (int r = 0; r < 2; r++) {
			PackedCollection color = sampler.evaluate(pixel);
			assertEquals(0.5, color.toDouble(0), 1e-5);
			sampler.into(colors).evaluate(positions);
			assertEquals(0.5, colors.toDouble(0), 1e-5);
		}

		Assert.assertEquals("position memory was kept after evaluation", 0,
				settledBlocksSince(baseline, size -> size == bytes, 0, 2000));
		Reference.reachabilityFence(sampler);
	}
}
