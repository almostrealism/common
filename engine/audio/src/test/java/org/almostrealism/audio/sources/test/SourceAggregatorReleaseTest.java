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

package org.almostrealism.audio.sources.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.notes.NoteAudioSourceAggregator;
import org.almostrealism.audio.sources.BufferDetails;
import org.almostrealism.audio.sources.SummingSourceAggregator;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DynamicCollectionProducer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * Tests that aggregators which combine their sources on the host both compute the expected
 * audio and forward a release to the evaluables of the sources, which nothing else refers to.
 */
public class SourceAggregatorReleaseTest extends TestSuiteBase {
	/** The number of frames aggregated. */
	private static final int FRAMES = 4;

	/** Returns a fixed value and counts how often it is released. */
	private static class CountingEvaluable implements Evaluable<PackedCollection>, Memoizing {
		/** The value every evaluation returns. */
		private final PackedCollection value;

		/** The number of releases requested. */
		private final AtomicInteger releases;

		/**
		 * Creates the evaluable.
		 *
		 * @param value    the value every evaluation returns
		 * @param releases counts the releases requested
		 */
		private CountingEvaluable(PackedCollection value, AtomicInteger releases) {
			this.value = value;
			this.releases = releases;
		}

		@Override
		public PackedCollection evaluate(Object... args) { return value; }

		@Override
		public void releaseCachedValues() { releases.incrementAndGet(); }
	}

	/**
	 * Creates a source with a known shape and value.
	 *
	 * @param releases counts the releases that reach the source
	 * @param value    the audio of the source
	 * @return the source
	 */
	private Producer<PackedCollection> source(AtomicInteger releases, PackedCollection value) {
		TraversalPolicy shape = shape(value.getMemLength());
		Producer<PackedCollection> input = () -> new CountingEvaluable(value, releases);
		Function<PackedCollection[], Function<Object[], PackedCollection>> first = in -> args -> in[0];
		return new DynamicCollectionProducer(shape, first, false, true, input);
	}

	/** Summed sources, one shorter than the buffer, are added frame by frame and each released once. */
	@Test(timeout = 60000)
	public void summedSourcesAreReleased() {
		AtomicInteger a = new AtomicInteger();
		AtomicInteger b = new AtomicInteger();

		PackedCollection result = new SummingSourceAggregator().aggregate(
				new BufferDetails(OutputLine.sampleRate, FRAMES), null, null,
				source(a, pack(1.0, 2.0, 3.0, 4.0)), source(b, pack(10.0, 20.0))).evaluate();

		assertFrames(result, 11.0, 22.0, 3.0, 4.0);
		Assert.assertEquals(1, a.get());
		Assert.assertEquals(1, b.get());
	}

	/** A sum of no sources is silence. */
	@Test(timeout = 60000)
	public void sumOfNoSourcesIsSilent() {
		PackedCollection result = new SummingSourceAggregator().aggregate(
				new BufferDetails(OutputLine.sampleRate, FRAMES), null, null).evaluate();

		assertFrames(result, 0.0, 0.0, 0.0, 0.0);
	}

	/** The selecting aggregator releases the choice, and the sources of the candidates. */
	@Test(timeout = 120000)
	public void selectedAggregationIsReleased() {
		AtomicInteger choice = new AtomicInteger();
		AtomicInteger sources = new AtomicInteger();

		PackedCollection result = new NoteAudioSourceAggregator()
				.getAggregator(source(choice, pack(0.0)))
				.aggregate(new BufferDetails(OutputLine.sampleRate, FRAMES), null, null,
						source(sources, pack(1.0, 1.0, 1.0, 1.0)),
						source(sources, pack(2.0, 2.0, 2.0, 2.0)),
						source(sources, pack(3.0, 3.0, 3.0, 3.0))).evaluate();

		assertFrames(result, 6.0, 6.0, 6.0, 6.0);
		Assert.assertEquals(1, choice.get());
		Assert.assertTrue("the sources must be released", sources.get() >= 3);
	}

	/**
	 * Asserts the value of every frame.
	 *
	 * @param result   the aggregated audio
	 * @param expected the expected value of each frame
	 */
	private void assertFrames(PackedCollection result, double... expected) {
		Assert.assertEquals(expected.length, result.getMemLength());

		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], result.toDouble(i), 1e-5);
		}
	}
}
