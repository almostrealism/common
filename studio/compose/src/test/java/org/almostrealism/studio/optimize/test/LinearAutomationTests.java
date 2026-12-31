/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.studio.optimize.test;

import io.almostrealism.relation.Factor;
import io.almostrealism.relation.Producer;
import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.CellFeatures;
import org.almostrealism.audio.CellList;
import org.almostrealism.audio.SamplingFeatures;
import org.almostrealism.audio.data.WaveData;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.studio.optimize.OptimizeFactorFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.TimeCell;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;

/**
 * Tests for LinearAutomation audio processing.
 */
public class LinearAutomationTests extends TestSuiteBase implements CellFeatures, SamplingFeatures, OptimizeFactorFeatures, AudioTestFeatures {
	/**
	 * Test that rise/fall automation filter works correctly.
	 */
	@Test(timeout = 120_000)
	public void riseFall() {
		String testAudio = getTestWavPath();
		int sr = OutputLine.sampleRate;

		TimeCell clock = new TimeCell();

		double direction = 0.9;
		double magnitude = 0.05;
		double position = 0.0;
		double exponent = 1.0;

		Producer<PackedCollection> d = c(direction);
		Producer<PackedCollection> m = c(magnitude);
		Producer<PackedCollection> s = c(position);
		Producer<PackedCollection> e = c(exponent);

		int seconds = 30;

		Producer<PackedCollection> freq = riseFall(0, 18000, 0.0,
														d, m, s, e, clock.time(sr), c(seconds));

		CellList cells = w(0, c(0.0), c(1.0), testAudio)
				.addRequirements(clock)
				.map(fc(i -> sf(0.1)))
				.map(fc(i -> lp(freq, c(0.2))))
				.o(i -> new File("results/filter-rise-fall.wav"));

		cells.sec(seconds).get().run();
	}

	/**
	 * Test that rise/fall automation with clock works correctly.
	 */
	@Test(timeout = 120_000)
	public void riseFallAutomationClock() {
		String testAudio = getTestWavPath();
		int sr = OutputLine.sampleRate;

		TimeCell clock = new TimeCell();

		double direction = 0.9;
		double magnitude = 0.5;
		double position = 0.0;
		double exponent = 1.0;

		Producer<PackedCollection> d = c(direction);
		Producer<PackedCollection> m = c(magnitude);
		Producer<PackedCollection> p = c(position);
		Producer<PackedCollection> e = c(exponent);

		int seconds = 30;

		Producer<PackedCollection> freq = riseFall(0, 1.0, 0.0,
				d, m, p, e, clock.time(sr), c(seconds));

		CellList cells = w(0, c(0.0), c(1.0), testAudio)
				.addRequirements(clock)
				.map(fc(i -> sf(0.1)))
				.map(fc(i -> in -> freq))
				.o(i -> new File("results/clock-rise-fall.wav"));

		cells.sec(seconds).get().run();
	}

	/**
	 * Test that rise/fall automation produces correct audio output.
	 */
	@Test(timeout = 120_000)
	@TestProperties(knownIssue = true)
	public void riseFallAutomation() {
		int sr = OutputLine.sampleRate;

		double direction = 0.9;
		double magnitude = 0.5;
		double position = 0.0;
		double exponent = 1.0;

		Producer<PackedCollection> d = c(direction);
		Producer<PackedCollection> m = c(magnitude);
		Producer<PackedCollection> p = c(position);
		Producer<PackedCollection> e = c(exponent);

		int seconds = 30;

		Factor<PackedCollection> freq = in ->
				riseFall(0, 1.0, 0.0,
						d, m, p, e, time(), c(seconds));

		PackedCollection data = new PackedCollection(seconds * sr);
		PackedCollection samples = new WaveData(data.traverseEach(), sr).sample(0, () -> freq).evaluate();
		new WaveData(samples, sr).save(new File("results/rise-fall-test.wav"));
	}
}
