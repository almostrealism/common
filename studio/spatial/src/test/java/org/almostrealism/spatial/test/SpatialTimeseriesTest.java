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

package org.almostrealism.spatial.test;

import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.spatial.FrequencyTimeseries;
import org.almostrealism.spatial.FrequencyTimeseriesAdapter;
import org.almostrealism.spatial.PlaceholderTimeseries;
import org.almostrealism.spatial.SpatialValue;
import org.almostrealism.spatial.SpatialWaveDetails;
import org.almostrealism.spatial.TemporalSpatialContext;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Behavioral tests for the {@link org.almostrealism.spatial.SpatialTimeseries}
 * implementations that can run without audio assets: {@link PlaceholderTimeseries},
 * {@link FrequencyTimeseries} (via a minimal concrete subclass),
 * {@link FrequencyTimeseriesAdapter}, and {@link SpatialWaveDetails}.
 */
public class SpatialTimeseriesTest extends TestSuiteBase {

	/**
	 * A minimal concrete {@link FrequencyTimeseries} backed by fixed series data,
	 * exposing {@link #extractMax(List)} for direct testing.
	 */
	private static final class SimpleFreq extends FrequencyTimeseries {
		/** The frequency series returned for every layer, or null. */
		private final List<PackedCollection> series;
		/** The reported layer count. */
		private final int layers;
		/** The reported channel index for every layer. */
		private final int index;
		/** The reported element interval for every layer. */
		private final double interval;
		/** The reported frequency time scale for every layer. */
		private final double timeScale;

		/**
		 * Creates a fixed-data timeseries.
		 *
		 * @param series    the per-layer series, or null for an empty timeseries
		 * @param layers    the layer count
		 * @param index     the channel index for every layer
		 * @param interval  the element interval for every layer
		 * @param timeScale the frequency time scale for every layer
		 */
		private SimpleFreq(List<PackedCollection> series, int layers,
						   int index, double interval, double timeScale) {
			this.series = series;
			this.layers = layers;
			this.index = index;
			this.interval = interval;
			this.timeScale = timeScale;
		}

		@Override
		public String getKey() { return "simple"; }

		@Override
		public int getLayerCount() { return layers; }

		@Override
		public int getIndex(int layer) { return index; }

		@Override
		public double getElementInterval(int layer) { return interval; }

		@Override
		public double getFrequencyTimeScale(int layer) { return timeScale; }

		@Override
		public List<PackedCollection> getSeries(int layer) { return series; }

		@Override
		public boolean isEmpty() { return series == null; }

		private double[] exposeExtractMax(List<double[]> data) { return extractMax(data); }
	}

	/**
	 * An adapter that reports a delegate chosen at construction, so both the
	 * delegating path and the null-delegate path can be exercised.
	 */
	private static final class DelegatingAdapter extends FrequencyTimeseriesAdapter {
		/** The delegate returned for every layer, or null. */
		private final FrequencyTimeseries delegate;

		private DelegatingAdapter(FrequencyTimeseries delegate) { this.delegate = delegate; }

		@Override
		public String getKey() { return "adapter"; }

		@Override
		public int getLayerCount() { return 1; }

		@Override
		protected FrequencyTimeseries getDelegate(int layer) { return delegate; }
	}

	/**
	 * An adapter that never overrides {@code getDelegate}, so it inherits the
	 * unsupported default.
	 */
	private static final class UnbackedAdapter extends FrequencyTimeseriesAdapter {
		@Override
		public String getKey() { return "unbacked"; }

		@Override
		public int getLayerCount() { return 1; }
	}

	/**
	 * Builds a frequency series collection of shape {@code (frames, bins, 1)}
	 * filled with a constant value.
	 *
	 * @param frames the number of time frames
	 * @param bins   the number of frequency bins per frame
	 * @param value  the value written to every cell
	 * @return the filled collection
	 */
	private static PackedCollection filledSeries(int frames, int bins, double value) {
		PackedCollection c = new PackedCollection(new TraversalPolicy(frames, bins, 1));
		c.fill(value);
		return c;
	}

	/**
	 * {@link PlaceholderTimeseries} has no key, is never empty, and generates one
	 * point every 0.25 seconds with a fixed value of 1.5 and zero temperature.
	 */
	@Test(timeout = 30000)
	public void placeholderTimeseriesElements() {
		PlaceholderTimeseries placeholder = new PlaceholderTimeseries(1.0);
		Assert.assertNull(placeholder.getKey());
		Assert.assertFalse(placeholder.isEmpty());

		TemporalSpatialContext context = new TemporalSpatialContext();
		List<SpatialValue> elements = placeholder.elements(context);
		// t = 0, 0.25, 0.5, 0.75 => 4 points.
		Assert.assertEquals(4, elements.size());
		for (SpatialValue v : elements) {
			Assert.assertEquals(1.5, v.getValue(), 1e-9);
			Assert.assertEquals(0.0, v.getTemperature(), 1e-9);
			Assert.assertFalse(v.isDot());
			Assert.assertNotNull(v.getPosition());
		}
	}

	/**
	 * {@link PlaceholderTimeseries#getDuration} applies the context's seconds-to-time
	 * scale.
	 */
	@Test(timeout = 30000)
	public void placeholderTimeseriesDurationUsesTemporalScale() {
		PlaceholderTimeseries placeholder = new PlaceholderTimeseries(3.0);
		TemporalSpatialContext scaled = new TemporalSpatialContext(() -> 2.0, true);
		Assert.assertEquals(6.0, placeholder.getDuration(scaled), 1e-9);
	}

	/**
	 * {@link FrequencyTimeseries#extractMax} returns the per-position maximum
	 * across the supplied arrays.
	 */
	@Test(timeout = 30000)
	public void frequencyTimeseriesExtractMax() {
		SimpleFreq freq = new SimpleFreq(null, 1, 0, 1.0, 0.1);
		double[] max = freq.exposeExtractMax(List.of(
				new double[] {1.0, 2.0, 3.0},
				new double[] {3.0, 1.0, 0.0},
				new double[] {2.0, 2.5, 1.0}));
		Assert.assertArrayEquals(new double[] {3.0, 2.5, 3.0}, max, 1e-9);
	}

	/**
	 * {@link FrequencyTimeseries#getDuration} is the maximum across layers of
	 * {@code frames * frequencyTimeScale}, converted to context time units; a
	 * layer with no series contributes nothing, so an all-null timeseries reports
	 * zero duration.
	 */
	@Test(timeout = 30000)
	public void frequencyTimeseriesDuration() {
		TemporalSpatialContext context = new TemporalSpatialContext();
		SimpleFreq freq = new SimpleFreq(List.of(filledSeries(8, 4, 100.0)), 1, 0, 1.0, 0.1);
		Assert.assertEquals(0.8, freq.getDuration(context), 1e-9);

		SimpleFreq empty = new SimpleFreq(null, 1, 0, 1.0, 0.1);
		Assert.assertEquals(0.0, empty.getDuration(context), 1e-9);
	}

	/**
	 * When a layer has no series, {@link FrequencyTimeseries#elements} emits a
	 * single zero-valued placeholder for that layer and tags it with the
	 * generating timeseries.
	 */
	@Test(timeout = 30000)
	public void frequencyTimeseriesElementsForNullSeries() {
		TemporalSpatialContext context = new TemporalSpatialContext();
		SimpleFreq freq = new SimpleFreq(null, 2, 0, 1.0, 0.1);

		List<SpatialValue> elements = freq.elements(context);
		Assert.assertEquals(2, elements.size());
		for (SpatialValue v : elements) {
			Assert.assertEquals(0.0, v.getValue(), 1e-9);
			Assert.assertNotNull(v.getPosition());
			Assert.assertSame(freq, v.getReferent());
		}
	}

	/**
	 * With real series data above the threshold, {@link FrequencyTimeseries#elements}
	 * produces dot-rendered points referring back to the timeseries, and the
	 * result is cached (the same list is returned on a second call with an
	 * unchanged context).
	 */
	@Test(timeout = 60000)
	public void frequencyTimeseriesElementsFromDataAreCached() {
		TemporalSpatialContext context = new TemporalSpatialContext();
		context.setDuration(1.0);
		SimpleFreq freq = new SimpleFreq(List.of(filledSeries(8, 4, 100.0)), 1, 0, 1.0, 0.1);

		List<SpatialValue> elements = freq.elements(context);
		Assert.assertNotNull(elements);
		Assert.assertFalse(elements.isEmpty());
		for (SpatialValue v : elements) {
			Assert.assertNotNull(v.getPosition());
			Assert.assertSame(freq, v.getReferent());
		}

		Assert.assertSame("elements are cached for an unchanged context",
				elements, freq.elements(context));
	}

	/**
	 * {@link FrequencyTimeseriesAdapter} forwards per-layer queries to its delegate
	 * and reports it is not empty.
	 */
	@Test(timeout = 30000)
	public void adapterDelegatesToBackingTimeseries() {
		SimpleFreq delegate = new SimpleFreq(List.of(filledSeries(4, 2, 50.0)), 1, 5, 3.0, 0.2);
		DelegatingAdapter adapter = new DelegatingAdapter(delegate);

		Assert.assertEquals(5, adapter.getIndex(0));
		Assert.assertEquals(3.0, adapter.getElementInterval(0), 1e-9);
		Assert.assertEquals(0.2, adapter.getFrequencyTimeScale(0), 1e-9);
		Assert.assertSame(delegate.getSeries(0), adapter.getSeries(0));
		Assert.assertFalse(adapter.isEmpty());
	}

	/**
	 * A {@link FrequencyTimeseriesAdapter} whose delegate is null returns null
	 * series rather than failing.
	 */
	@Test(timeout = 30000)
	public void adapterWithNullDelegateReturnsNullSeries() {
		DelegatingAdapter adapter = new DelegatingAdapter(null);
		Assert.assertNull(adapter.getSeries(0));
	}

	/**
	 * The default {@link FrequencyTimeseriesAdapter#getDelegate(int)} is
	 * unsupported, so an adapter that does not override it rejects delegated calls.
	 */
	@Test(timeout = 30000)
	public void adapterWithoutDelegateIsUnsupported() {
		UnbackedAdapter adapter = new UnbackedAdapter();
		try {
			adapter.getIndex(0);
			Assert.fail("default getDelegate should be unsupported");
		} catch (UnsupportedOperationException expected) {
			// expected
		}
	}

	/**
	 * {@link SpatialWaveDetails} exposes the backing wave's identity and derived
	 * visualization parameters, and slices the frequency data into a per-channel
	 * series.
	 */
	@Test(timeout = 30000)
	public void spatialWaveDetailsAccessorsAndSeries() {
		int sampleRate = 44100;
		int freqSampleRate = 100;
		int bins = 4;
		int frames = 20;

		WaveDetails wave = new WaveDetails("wave-id", sampleRate);
		wave.setFreqSampleRate(freqSampleRate);
		wave.setFreqBinCount(bins);
		wave.setFreqChannelCount(1);
		wave.setFreqFrameCount(frames);
		wave.setFrameCount((int) (frames * (double) sampleRate / freqSampleRate));
		wave.setFreqData(filledSeries(frames, bins, 10.0));

		SpatialWaveDetails spatial = new SpatialWaveDetails(wave);
		Assert.assertEquals("wave-id", spatial.getKey());
		Assert.assertEquals(0, spatial.getOffset());
		Assert.assertEquals(wave.getFrameCount(), spatial.getLength());
		Assert.assertEquals(1, spatial.getLayerCount());
		Assert.assertEquals(0, spatial.getIndex(0));
		Assert.assertEquals(1.0 / freqSampleRate, spatial.getFrequencyTimeScale(0), 1e-9);
		// frames/40 = 0.5, capped at 1.0 -> 0.5
		Assert.assertEquals(0.5, spatial.getElementInterval(0), 1e-9);

		List<PackedCollection> series = spatial.getSeries(0);
		Assert.assertEquals(1, series.size());
		Assert.assertNotNull(series.get(0));
		Assert.assertEquals(frames, series.get(0).getShape().length(0));
	}

	/**
	 * {@link SpatialWaveDetails#getElementInterval} returns the minimum resolution
	 * of 1.0 when there are no frequency frames, and the per-channel series is
	 * null when the wave carries no frequency data.
	 */
	@Test(timeout = 30000)
	public void spatialWaveDetailsEmptyData() {
		WaveDetails wave = new WaveDetails("empty", 44100);
		wave.setFreqSampleRate(100);
		wave.setFreqBinCount(4);
		wave.setFreqChannelCount(1);
		wave.setFreqFrameCount(0);
		wave.setFrameCount(0);

		SpatialWaveDetails spatial = new SpatialWaveDetails(wave);
		Assert.assertEquals(1.0, spatial.getElementInterval(0), 1e-9);
		Assert.assertNull(spatial.getSeries(0, 0));
	}

	/**
	 * {@link SpatialWaveDetails#getSeries(int, int)} applies the construction-time
	 * frame offset and length, so the returned range begins at the requested frame
	 * and spans the requested number of frames rather than the whole wave.
	 */
	@Test(timeout = 30000)
	public void spatialWaveDetailsSlicesOffsetAndLength() {
		int sampleRate = 100;
		int freqSampleRate = 100;
		int bins = 1;
		int frames = 4;

		WaveDetails wave = new WaveDetails("sliced", sampleRate);
		wave.setFreqSampleRate(freqSampleRate);
		wave.setFreqBinCount(bins);
		wave.setFreqChannelCount(1);
		wave.setFreqFrameCount(frames);
		wave.setFrameCount(frames);
		// One bin per frame with a distinct value per frame, so the slice start is observable.
		wave.setFreqData(PackedCollection.of(10.0, 20.0, 30.0, 40.0)
				.reshape(new TraversalPolicy(frames, bins, 1)));

		// sampleRate == freqSampleRate, so offset/length are frequency-frame indices directly.
		SpatialWaveDetails spatial = new SpatialWaveDetails(wave, 1, 2);
		Assert.assertEquals(1, spatial.getOffset());
		Assert.assertEquals(2, spatial.getLength());

		PackedCollection slice = spatial.getSeries(0, 0);
		Assert.assertEquals(2, slice.getShape().length(0));
		Assert.assertEquals(20.0, slice.toDouble(0), 1e-9);
		Assert.assertEquals(30.0, slice.toDouble(1), 1e-9);
	}

	/**
	 * {@link SpatialWaveDetails#getSeries(int, int)} clamps a zero-length request
	 * to a single frame, stepping the offset back by one frame only when the
	 * single frame would otherwise read past the end of the frequency data.
	 */
	@Test(timeout = 30000)
	public void spatialWaveDetailsZeroLengthClampsToSingleFrame() {
		int sampleRate = 100;
		int freqSampleRate = 100;
		int bins = 1;
		int frames = 4;

		WaveDetails wave = new WaveDetails("zero-length", sampleRate);
		wave.setFreqSampleRate(freqSampleRate);
		wave.setFreqBinCount(bins);
		wave.setFreqChannelCount(1);
		wave.setFreqFrameCount(frames);
		wave.setFrameCount(frames);
		wave.setFreqData(PackedCollection.of(10.0, 20.0, 30.0, 40.0)
				.reshape(new TraversalPolicy(frames, bins, 1)));

		// Zero length within bounds -> a single frame read at the requested offset.
		PackedCollection single = new SpatialWaveDetails(wave, 2, 0).getSeries(0, 0);
		Assert.assertEquals(1, single.getShape().length(0));
		Assert.assertEquals(30.0, single.toDouble(0), 1e-9);

		// Zero length at the end -> offset steps back one frame to stay in bounds.
		PackedCollection last = new SpatialWaveDetails(wave, 4, 0).getSeries(0, 0);
		Assert.assertEquals(1, last.getShape().length(0));
		Assert.assertEquals(40.0, last.toDouble(0), 1e-9);
	}
}
