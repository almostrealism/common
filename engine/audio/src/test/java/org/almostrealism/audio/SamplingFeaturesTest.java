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

package org.almostrealism.audio;

import io.almostrealism.relation.Producer;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the scoping and unit-conversion contract of {@link SamplingFeatures}:
 * the sample rate and frame series are thread-local scopes that are restored when a
 * scope ends (normally or by an exception), frame-based time is derived from the
 * scoped rate, and second/millisecond conversions use the scoped rate.
 */
public class SamplingFeaturesTest extends TestSuiteBase implements SamplingFeatures {

	/** Outside any {@code frames} scope there is no frame series to read. */
	@Test(timeout = 30000)
	public void frameOutsideAScopeIsUnsupported() {
		try {
			frame();
			Assert.fail("frame() must be unsupported outside a frames scope");
		} catch (UnsupportedOperationException expected) {
			Assert.assertNull(frames.get());
		}
	}

	/** Without a sample-rate scope the output line's default rate applies. */
	@Test(timeout = 30000)
	public void sampleRateDefaultsToTheOutputLineRate() {
		Assert.assertEquals(OutputLine.sampleRate, sampleRate());
	}

	/** Nested sample-rate scopes shadow and then restore the enclosing rate. */
	@Test(timeout = 30000)
	public void nestedSampleRateScopesRestoreTheEnclosingRate() {
		int[] seen = new int[3];

		int result = sampleRate(8000, () -> {
			seen[0] = sampleRate();
			sampleRate(16000, () -> {
				seen[1] = sampleRate();
				return null;
			});
			seen[2] = sampleRate();
			return 42;
		});

		Assert.assertEquals("the supplier's value is returned", 42, result);
		Assert.assertEquals(8000, seen[0]);
		Assert.assertEquals(16000, seen[1]);
		Assert.assertEquals("inner scope restores the outer rate", 8000, seen[2]);
		Assert.assertEquals("outer scope restores the default", OutputLine.sampleRate, sampleRate());
	}

	/** A scope ended by an exception still restores the enclosing sample rate. */
	@Test(timeout = 30000)
	public void sampleRateIsRestoredAfterAnException() {
		try {
			sampleRate(1234, () -> {
				throw new IllegalStateException("boom");
			});
			Assert.fail("the supplier's exception must propagate");
		} catch (IllegalStateException e) {
			Assert.assertEquals("boom", e.getMessage());
		}

		Assert.assertEquals(OutputLine.sampleRate, sampleRate());
	}

	/** A frames scope exposes its series and removes it again when it ends. */
	@Test(timeout = 30000)
	public void framesScopeExposesAndRestoresTheSeries() {
		Producer<PackedCollection> outer = c(1.0);
		Producer<PackedCollection> inner = c(2.0);

		frames(outer, () -> {
			Assert.assertSame(outer, frame());
			frames(inner, () -> {
				Assert.assertSame(inner, frame());
				return null;
			});
			Assert.assertSame("inner scope restores the outer series", outer, frame());
			return null;
		});

		try {
			frame();
			Assert.fail("the series must be cleared once the outer scope ends");
		} catch (UnsupportedOperationException expected) {
			// the series is gone, as required
		}
	}

	/** Both sampling forms set the requested rate and provide a frame series. */
	@Test(timeout = 30000)
	public void samplingScopesSetTheRateAndAFrameSeries() {
		int rate = sampling(22050, () -> {
			Assert.assertNotNull(frame());
			return sampleRate();
		});
		Assert.assertEquals(22050, rate);

		int rateWithDuration = sampling(11025, 2.0, () -> {
			Assert.assertNotNull(frame());
			return sampleRate();
		});
		Assert.assertEquals(11025, rateWithDuration);
		Assert.assertEquals(OutputLine.sampleRate, sampleRate());
	}

	/**
	 * Within an offset sampling scope, {@link #time()} is the frame index (counted
	 * from the offset) divided by the scoped sample rate.
	 */
	@Test(timeout = 30000)
	public void timeIsTheOffsetFrameDividedByTheRate() {
		PackedCollection offset = new PackedCollection(1);
		offset.setMem(0, 8.0);

		CollectionProducer time = sampling(4, offset, 4, this::time);
		PackedCollection result = time.evaluate();

		Assert.assertEquals(4, result.getShape().getTotalSize());
		double[] expected = {2.0, 2.25, 2.5, 2.75};
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals("time at frame " + i, expected[i], result.toDouble(i), 1e-9);
		}
	}

	/** Second and millisecond conversions to frames use the scoped rate and truncate. */
	@Test(timeout = 30000)
	public void scalarFrameConversionsUseTheScopedRate() {
		sampleRate(1000, () -> {
			Assert.assertEquals(2500, toFrames(2.5));
			Assert.assertEquals("fractional frames are truncated", 0, toFrames(0.0009));
			Assert.assertEquals(250, toFramesMilli(250));
			return null;
		});

		sampleRate(44100, () -> {
			Assert.assertEquals(44100, toFrames(1.0));
			Assert.assertEquals("441 frames per 10ms at 44.1kHz", 441, toFramesMilli(10));
			Assert.assertEquals("22.05 frames truncate to 22", 22, toFrames(0.0005));
			Assert.assertEquals(0, toFramesMilli(0));
			return null;
		});
	}

	/** Producer frame conversions multiply by the rate captured when they are built. */
	@Test(timeout = 30000)
	public void producerFrameConversionsUseTheScopedRate() {
		Producer<PackedCollection> frames = sampleRate(8000, () -> toFrames(c(0.5)));
		Producer<PackedCollection> framesMilli = sampleRate(8000, () -> toFramesMilli(c(250.0)));

		Assert.assertEquals(4000.0, frames.evaluate().toDouble(0), 1e-9);
		Assert.assertEquals(2000.0, framesMilli.evaluate().toDouble(0), 1e-9);
	}
}
