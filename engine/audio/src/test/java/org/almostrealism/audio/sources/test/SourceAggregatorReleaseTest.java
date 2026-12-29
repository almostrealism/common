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
import io.almostrealism.relation.Producer;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.notes.NoteAudioSourceAggregator;
import org.almostrealism.audio.sources.BufferDetails;
import org.almostrealism.audio.sources.SummingSourceAggregator;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DynamicCollectionProducer;
import org.almostrealism.util.ReleaseCountingEvaluable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Tests that aggregators which combine their sources on the host both compute the expected
 * audio and forward a release to the evaluables of the sources, which nothing else refers to.
 */
public class SourceAggregatorReleaseTest extends TestSuiteBase {
	/** The number of frames aggregated. */
	private static final int FRAMES = 4;

	/**
	 * Creates a source with a known shape.
	 *
	 * @param audio evaluates to the audio of the source, and counts the releases that reach it
	 * @return the source
	 */
	private Producer<PackedCollection> source(ReleaseCountingEvaluable<PackedCollection> audio) {
		TraversalPolicy shape = shape(audio.evaluate().getMemLength());
		Producer<PackedCollection> input = () -> audio;
		Function<PackedCollection[], Function<Object[], PackedCollection>> first = in -> args -> in[0];
		return new DynamicCollectionProducer(shape, first, false, true, input);
	}

	/** Summed sources, one shorter than the buffer, are added frame by frame and each released once. */
	@Test(timeout = 60000)
	public void summedSourcesAreReleased() {
		ReleaseCountingEvaluable<PackedCollection> a = new ReleaseCountingEvaluable<>(pack(1.0, 2.0, 3.0, 4.0));
		ReleaseCountingEvaluable<PackedCollection> b = new ReleaseCountingEvaluable<>(pack(10.0, 20.0));

		PackedCollection result = new SummingSourceAggregator().aggregate(
				new BufferDetails(OutputLine.sampleRate, FRAMES), null, null,
				source(a), source(b)).evaluate();

		assertFrames(result, 11.0, 22.0, 3.0, 4.0);
		Assert.assertEquals(1, a.getReleaseCount());
		Assert.assertEquals(1, b.getReleaseCount());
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
		ReleaseCountingEvaluable<PackedCollection> choice = new ReleaseCountingEvaluable<>(pack(0.0));
		List<ReleaseCountingEvaluable<PackedCollection>> sources = Stream.of(
				pack(1.0, 1.0, 1.0, 1.0), pack(2.0, 2.0, 2.0, 2.0), pack(3.0, 3.0, 3.0, 3.0))
				.map(audio -> new ReleaseCountingEvaluable<PackedCollection>(audio)).toList();

		PackedCollection result = new NoteAudioSourceAggregator()
				.getAggregator(source(choice))
				.aggregate(new BufferDetails(OutputLine.sampleRate, FRAMES), null, null,
						source(sources.get(0)), source(sources.get(1)), source(sources.get(2))).evaluate();

		assertFrames(result, 6.0, 6.0, 6.0, 6.0);
		Assert.assertEquals(1, choice.getReleaseCount());
		sources.forEach(audio ->
				Assert.assertTrue("every source must be released", audio.getReleaseCount() >= 1));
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
