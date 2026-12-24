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

package org.almostrealism.time.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.time.CosineModulatedFilterBank;
import org.almostrealism.time.SpectralFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests {@link CosineModulatedFilterBank} on its own: a signal split into sub-bands and reassembled
 * is the signal, a tone appears in the band that covers it, and the polyphase weights are the
 * filters. Also tests the filter design matrix of
 * {@link SpectralFeatures#zeroPhaseFilterBasis(int, int)}.
 */
public class CosineModulatedFilterBankTest extends TestSuiteBase implements SpectralFeatures {

	/** Splitting noise into 16 bands and reassembling it leaves an error 65 dB below it. */
	@Test(timeout = 240000)
	public void sixteenBandsReconstruct() {
		assertReconstruction(new CosineModulatedFilterBank(16, 32), 65);
	}

	/** Fewer taps reconstruct less exactly, by the amounts the class documents. */
	@Test(timeout = 240000)
	public void shorterFiltersReconstruct() {
		assertReconstruction(new CosineModulatedFilterBank(16, 16), 55);
		assertReconstruction(new CosineModulatedFilterBank(4, 8), 42);
	}

	/** A bank built from the filters of another has the same weights. */
	@Test(timeout = 120000)
	public void suppliedFiltersGiveTheSameBank() {
		CosineModulatedFilterBank designed = new CosineModulatedFilterBank(4, 8);
		CosineModulatedFilterBank supplied =
				new CosineModulatedFilterBank(cp(designed.getFilters().evaluate()));

		Assert.assertEquals(4, supplied.getBands());
		Assert.assertEquals(8, supplied.getTapsPerBand());
		Assert.assertEquals(0.0, largestDifference(designed.analysis(), supplied.analysis()), 1e-6);
		Assert.assertEquals(0.0, largestDifference(designed.synthesis(), supplied.synthesis()), 1e-6);
	}

	/** Filters of consecutive integers show which filter tap each polyphase weight is. */
	@Test(timeout = 120000)
	public void polyphaseWeightsFollowTheDocumentedOrder() {
		CosineModulatedFilterBank bank = new CosineModulatedFilterBank(integers(0, 8).reshape(shape(2, 4)));
		Assert.assertArrayEquals(new double[] {0, 2, 1, 3, 4, 6, 5, 7},
				bank.analysis().evaluate().toArray(), 1e-5);
		Assert.assertArrayEquals(new double[] {4, 0, 12, 8, 6, 2, 14, 10},
				bank.synthesis().evaluate().toArray(), 1e-5);
	}

	/** Nearly all the energy of a tone in the middle of a band is in that band. */
	@Test(timeout = 240000)
	public void toneFallsInItsBand() {
		int bands = 8;
		int band = 3;
		int frames = 64;
		CollectionProducer tone = sin(integers(0, bands * frames).multiply(Math.PI * (band + 0.5) / bands));
		PackedCollection subbands = subbands(new CosineModulatedFilterBank(bands, 16), tone.evaluate(), frames);

		CollectionProducer energy = sq(cp(subbands).reshape(shape(bands, frames)));
		double total = energy.reshape(shape(bands * frames)).sum().evaluate().toDouble(0);
		double inBand = subset(shape(1, frames), energy, band, 0)
				.reshape(shape(frames)).sum().evaluate().toDouble(0);
		Assert.assertTrue("energy in band " + inBand + " of " + total, inBand > 0.98 * total);
	}

	/** A bank needs bands, and an even number of taps for each of them. */
	@Test(timeout = 60000)
	public void rejectsSizesThatAreNotABank() {
		Assert.assertThrows(IllegalArgumentException.class, () -> new CosineModulatedFilterBank(0, 8));
		Assert.assertThrows(IllegalArgumentException.class, () -> new CosineModulatedFilterBank(4, 7));
		Assert.assertThrows(IllegalArgumentException.class,
				() -> new CosineModulatedFilterBank(integers(0, 20).reshape(shape(2, 10))));
	}

	/** The matrix is the windowed inverse transform, with negative times at the end. */
	@Test(timeout = 60000)
	public void filterBasisIsTheWindowedInverseTransform() {
		Assert.assertArrayEquals(new double[] {
				0.25, 0.5, 0.25,
				0.125, 0, -0.125,
				0, 0, 0,
				0, 0, 0,
				0, 0, 0,
				0.125, 0, -0.125
		}, zeroPhaseFilterBasis(3, 6).evaluate().toArray(), 1e-6);
		Assert.assertThrows(IllegalArgumentException.class, () -> zeroPhaseFilterBasis(1, 8));
		Assert.assertThrows(IllegalArgumentException.class, () -> zeroPhaseFilterBasis(5, 7));
	}

	/** A filter that passes every frequency alike is a unit impulse at time zero. */
	@Test(timeout = 60000)
	public void flatResponseIsAnImpulse() {
		int taps = 16;
		int bins = 5;
		PackedCollection ones = c(1.0).repeat(bins).reshape(shape(bins, 1)).evaluate();
		CollectionProducer response = matmul(zeroPhaseFilterBasis(bins, taps), cp(ones)).reshape(shape(taps));
		CollectionProducer impulse = integers(0, taps).lessThan(c(1.0)).reshape(shape(taps));
		Assert.assertEquals(0.0, largestDifference(impulse, response), 1e-6);
	}

	/**
	 * Splits noise into sub-bands, reassembles it, and asserts the ratio of the noise to the error,
	 * leaving out the ends of the signal, where the filters reach past it.
	 *
	 * @param bank     the bank
	 * @param decibels the smallest accepted ratio
	 */
	private void assertReconstruction(CosineModulatedFilterBank bank, double decibels) {
		int bands = bank.getBands();
		int frames = 4 * bank.getTapsPerBand();
		int samples = bands * frames;
		PackedCollection signal = rand(shape(samples)).multiply(2.0).subtract(1.0).evaluate();
		PackedCollection subbands = subbands(bank, signal, frames);

		Model synthesis = new Model(shape(1, bands, frames));
		synthesis.add(convolution1d(shape(1, bands, frames), bank.synthesis().evaluate(), null, 1,
				bank.getSynthesisPadding(), bank.getAnalysisPadding(), 1, 1));

		try (CompiledModel compiled = synthesis.compile(false)) {
			PackedCollection folded = compiled.forward(subbands);
			CollectionProducer result = permute(cp(folded).reshape(shape(bands, frames)), 1, 0)
					.reshape(shape(samples));

			TraversalPolicy interior = shape(samples - 2 * bands * bank.getTapsPerBand());
			int start = bands * bank.getTapsPerBand();
			CollectionProducer error = subset(interior, result.subtract(cp(signal)), start);
			double noise = sq(error).sum().evaluate().toDouble(0);
			double power = sq(subset(interior, cp(signal), start)).sum().evaluate().toDouble(0);
			double ratio = 10 * Math.log10(power / noise);
			log("reconstruction bands=" + bands + " tapsPerBand=" + bank.getTapsPerBand() + " decibels=" + ratio);
			Assert.assertTrue("reconstruction " + ratio + " dB, expected " + decibels, ratio > decibels);
		}
	}

	/**
	 * Splits a signal into sub-bands.
	 *
	 * @param bank   the bank
	 * @param signal the signal, of {@code frames} times the number of bands
	 * @param frames the length of each sub-band
	 * @return the sub-bands, shape {@code [1, bands, frames]}
	 */
	private PackedCollection subbands(CosineModulatedFilterBank bank, PackedCollection signal, int frames) {
		int bands = bank.getBands();
		TraversalPolicy shape = shape(1, bands, frames);
		PackedCollection folded = permute(cp(signal).reshape(shape(frames, bands)), 1, 0).evaluate();

		Model analysis = new Model(shape);
		analysis.add(convolution1d(shape, bank.analysis().evaluate(), null, 1,
				bank.getAnalysisPadding(), bank.getSynthesisPadding(), 1, 1));
		try (CompiledModel compiled = analysis.compile(false)) {
			PackedCollection result = new PackedCollection(shape);
			result.setFrom(0, compiled.forward(folded.reshape(shape)));
			return result;
		}
	}

	/**
	 * Returns the largest absolute difference between two results of the same size.
	 *
	 * @param expected one result
	 * @param actual   the other
	 * @return the largest difference
	 */
	private double largestDifference(CollectionProducer expected, CollectionProducer actual) {
		int size = shape(expected).getTotalSize();
		return cp(expected.evaluate()).reshape(shape(size))
				.subtract(cp(actual.evaluate()).reshape(shape(size)))
				.abs().max().evaluate().toDouble(0);
	}
}
