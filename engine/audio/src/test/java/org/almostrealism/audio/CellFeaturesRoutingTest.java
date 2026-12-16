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

import org.almostrealism.audio.data.PolymorphicAudioData;
import org.almostrealism.audio.filter.AudioPassFilter;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.sources.SineWaveCell;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.ReceptorCell;
import org.almostrealism.graph.temporal.CollectionTemporalCellAdapter;
import org.almostrealism.time.Frequency;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.function.Function;

/**
 * Verifies the routing that the {@link CellFeatures} list builders wire up, by
 * driving each built {@link CellList} through its own setup and tick and reading
 * the values that reach collections attached as receptors.
 *
 * <p>Sources are {@link CollectionTemporalCellAdapter#from constant cells}: each
 * tick a {@link CellList} pushes every root, and every cell then forwards the
 * value it received. Values are therefore read after a few ticks, once they have
 * propagated through every stage of the list.</p>
 */
public class CellFeaturesRoutingTest extends TestSuiteBase implements CellFeatures {

	/** Number of ticks run before reading outputs, enough for every stage to fill. */
	private static final int TICKS = 3;

	/**
	 * Runs the list's setup followed by {@link #TICKS} ticks.
	 *
	 * @param cells the list to drive
	 */
	private void drive(CellList cells) {
		cells.setup().get().run();
		Runnable tick = cells.tick().get();
		for (int i = 0; i < TICKS; i++) tick.run();
	}

	/**
	 * Returns a cell that writes every value it receives into the given collection.
	 *
	 * @param out the collection to write into
	 * @return the capturing cell
	 */
	private ReceptorCell<PackedCollection> capture(PackedCollection out) {
		return new ReceptorCell<>(a(p(out)));
	}

	/**
	 * Each voice built by {@link CellFeatures#poly(int, java.util.function.IntFunction,
	 * java.util.function.IntFunction, Function[])} selects among the same choices
	 * with its own decision.
	 */
	@Test(timeout = 60000)
	public void polyVoicesFollowTheirOwnDecisions() {
		Function<PolymorphicAudioData, CollectionTemporalCellAdapter> low =
				d -> CollectionTemporalCellAdapter.from(c(10.0));
		Function<PolymorphicAudioData, CollectionTemporalCellAdapter> high =
				d -> CollectionTemporalCellAdapter.from(c(20.0));

		CellList voices = poly(2, i -> new PolymorphicAudioData(),
				i -> c(i == 0 ? 0.25 : 0.75), low, high);
		Assert.assertEquals(2, voices.size());
		Assert.assertTrue(voices.get(0) instanceof PolymorphicAudioCell);

		PackedCollection first = new PackedCollection(1);
		PackedCollection second = new PackedCollection(1);
		CellList captured = voices.map(i -> capture(i == 0 ? first : second));
		drive(captured);

		Assert.assertEquals("voice 0 selects the first choice", 10.0, first.toDouble(0), 0.0);
		Assert.assertEquals("voice 1 selects the second choice", 20.0, second.toDouble(0), 0.0);
	}

	/**
	 * {@link CellList#poly} collapses a list into one polymorphic cell that forwards
	 * only the cell its decision selects.
	 */
	@Test(timeout = 60000)
	public void cellListPolySelectsOneOfItsCells() {
		CellList sources = cells(CollectionTemporalCellAdapter.from(c(3.0)),
				CollectionTemporalCellAdapter.from(c(5.0)));

		CellList poly = sources.poly(i -> c(0.75));
		Assert.assertEquals(1, poly.size());

		PackedCollection out = new PackedCollection(1);
		drive(poly.map(i -> capture(out)));

		Assert.assertEquals(5.0, out.toDouble(0), 0.0);
	}

	/** {@link CellFeatures#sum(CellList)} delivers the sum of every source per frame. */
	@Test(timeout = 60000)
	public void sumAddsEverySource() {
		CellList sources = cells(CollectionTemporalCellAdapter.from(c(3.0)),
				CollectionTemporalCellAdapter.from(c(5.0)),
				CollectionTemporalCellAdapter.from(c(-1.0)));

		CellList summed = sources.sum();
		Assert.assertEquals("the sum is a single cell", 1, summed.size());

		PackedCollection out = new PackedCollection(1);
		drive(summed.map(i -> capture(out)));

		Assert.assertEquals(7.0, out.toDouble(0), 1e-9);
	}

	/** {@link CellFeatures#branch} sends each source to every branch. */
	@Test(timeout = 60000)
	public void branchFeedsEveryBranch() {
		CellList sources = cells(CollectionTemporalCellAdapter.from(c(4.0)),
				CollectionTemporalCellAdapter.from(c(6.0)));
		PackedCollection[] left = {new PackedCollection(1), new PackedCollection(1)};
		PackedCollection[] right = {new PackedCollection(1), new PackedCollection(1)};

		CellList[] branches = sources.branch(i -> capture(left[i]), i -> capture(right[i]));
		Assert.assertEquals(2, branches.length);
		Assert.assertEquals(2, branches[0].size());
		Assert.assertEquals(2, branches[1].size());

		drive(cells(branches));

		Assert.assertEquals(4.0, left[0].toDouble(0), 0.0);
		Assert.assertEquals(6.0, left[1].toDouble(0), 0.0);
		Assert.assertEquals(4.0, right[0].toDouble(0), 0.0);
		Assert.assertEquals(6.0, right[1].toDouble(0), 0.0);
	}

	/** {@link CellList#f} passes each source through its own filter. */
	@Test(timeout = 60000)
	public void filterScalesEachSource() {
		CellList sources = cells(CollectionTemporalCellAdapter.from(c(4.0)),
				CollectionTemporalCellAdapter.from(c(6.0)));
		PackedCollection[] out = {new PackedCollection(1), new PackedCollection(1)};

		CellList filtered = sources.f(i -> i == 0 ? sf(0.5) : i().apply(i));
		Assert.assertEquals(2, filtered.size());
		drive(filtered.map(i -> capture(out[i])));

		Assert.assertEquals("scaled by one half", 2.0, out[0].toDouble(0), 1e-9);
		Assert.assertEquals("identity leaves the value unchanged", 6.0, out[1].toDouble(0), 1e-9);
		Assert.assertEquals(3, fi(3).size());
	}

	/**
	 * {@link CellList#o} and {@link CellList#csv} attach file writers whose files
	 * are written when the list is reset, holding the frames the sources produced.
	 */
	@Test(timeout = 60000)
	public void fileOutputsAreWrittenOnReset() throws IOException {
		File dir = Files.createTempDirectory("cell-features-output").toFile();
		dir.deleteOnExit();
		File wavFile = new File(dir, "source.wav");
		File csvFile = new File(dir, "source.csv");

		CellList wav = cells(CollectionTemporalCellAdapter.from(c(0.25))).o(i -> wavFile);
		Assert.assertEquals("one writer cell per source", 1, wav.size());
		Assert.assertEquals(1, wav.getFinals().size());
		drive(wav);
		Assert.assertFalse("nothing is written before reset", wavFile.exists());
		wav.reset();

		try (WavFile read = WavFile.openWavFile(wavFile)) {
			int frames = (int) read.getNumFrames();
			Assert.assertTrue("frames were captured", frames > 0);
			double[][] samples = new double[2][frames];
			read.readFrames(samples, frames);
			Assert.assertEquals(0.25, samples[0][frames - 1], 1e-4);
		}

		CellList csv = csv(cells(CollectionTemporalCellAdapter.from(c(0.5))), i -> csvFile);
		drive(csv);
		csv.reset();

		List<String> lines = Files.readAllLines(csvFile.toPath()).stream()
				.filter(l -> !l.isEmpty()).toList();
		Assert.assertFalse(lines.isEmpty());
		Assert.assertEquals(0.5, Double.parseDouble(lines.get(lines.size() - 1).split(",")[1]), 1e-6);
	}

	/**
	 * {@link CellFeatures#w(Frequency...)} builds one sine source per frequency,
	 * tuned to it, and the sources produce sound once driven.
	 */
	@Test(timeout = 60000)
	public void frequenciesBecomeTunedSineSources() {
		CellList sines = w(new Frequency(440.0), new Frequency(220.0));
		Assert.assertEquals(2, sines.size());
		Assert.assertEquals(2, sines.getAllRoots().size());
		Assert.assertTrue(sines.get(0) instanceof SineWaveCell);

		PackedCollection out = new PackedCollection(1);
		CellList captured = cells(sines.get(0)).map(i -> capture(out));
		captured.setup().get().run();
		Runnable tick = captured.tick().get();

		double peak = 0.0;
		for (int i = 0; i < 200; i++) {
			tick.run();
			peak = Math.max(peak, Math.abs(out.toDouble(0)));
		}

		Assert.assertTrue("the 440 Hz source should produce sound, peak " + peak, peak > 1e-4);
		Assert.assertTrue("amplitude is limited to 0.5, peak " + peak, peak <= 0.5 + 1e-6);
	}

	/**
	 * The high- and low-pass builders configure the filter direction, sample rate,
	 * cutoff and resonance they are given.
	 */
	@Test(timeout = 60000)
	public void passFilterBuildersConfigureTheFilter() {
		AudioPassFilter high = hp(1000.0, 0.5);
		Assert.assertTrue(high.isHigh());
		Assert.assertEquals(OutputLine.sampleRate, high.getSampleRate());
		Assert.assertEquals(1000.0, high.getFrequency().evaluate().toDouble(0), 1e-6);
		Assert.assertEquals(0.5, high.getResonance().evaluate().toDouble(0), 1e-6);

		AudioPassFilter low = lp(22050, 300.0, 0.2);
		Assert.assertFalse(low.isHigh());
		Assert.assertEquals(22050, low.getSampleRate());
		Assert.assertEquals(300.0, low.getFrequency().evaluate().toDouble(0), 1e-6);

		AudioPassFilter highProducer = hp(c(2000.0), c(0.1));
		Assert.assertTrue(highProducer.isHigh());
		Assert.assertEquals(OutputLine.sampleRate, highProducer.getSampleRate());
		Assert.assertEquals(2000.0, highProducer.getFrequency().evaluate().toDouble(0), 1e-6);

		AudioPassFilter lowProducer = lp(c(150.0), c(0.3));
		Assert.assertFalse(lowProducer.isHigh());
		Assert.assertEquals(0.3, lowProducer.getResonance().evaluate().toDouble(0), 1e-6);

		Assert.assertEquals(3.0, CellFeatures.getInstance().c(3.0).evaluate().toDouble(0), 0.0);
	}

	/** {@link CellFeatures#silence()} delivers zeros, overwriting what was there. */
	@Test(timeout = 60000)
	public void silenceDeliversZero() {
		PackedCollection out = new PackedCollection(1);
		out.setMem(0, 9.0);

		CellList silence = silence();
		Assert.assertEquals(1, silence.size());
		Assert.assertEquals(1, silence.getAllRoots().size());

		drive(silence.map(i -> capture(out)));

		Assert.assertEquals(0.0, out.toDouble(0), 0.0);
	}

	/**
	 * {@link CellFeatures#all} and {@link CellFeatures#cells(CellList...)} combine
	 * lists, keeping every cell and every root of the combined lists.
	 */
	@Test(timeout = 60000)
	public void combinedListsKeepEveryCellAndRoot() {
		CellList a = cells(2, i -> CollectionTemporalCellAdapter.from(c(1.0)));
		CellList b = cells(3, i -> CollectionTemporalCellAdapter.from(c(2.0)));

		CellList combined = cells(a, b);
		Assert.assertEquals(5, combined.size());
		Assert.assertEquals(5, combined.getAllRoots().size());
		Assert.assertEquals(2, combined.getParents().size());

		CellList allOf = all(2, i -> i == 0 ? a : b);
		Assert.assertEquals(5, allOf.size());
		Assert.assertTrue(allOf.containsAll(a));
		Assert.assertTrue(allOf.containsAll(b));
	}
}
