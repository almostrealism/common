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

import org.almostrealism.algebra.Vector;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.spatial.FrequencyBandBrush;
import org.almostrealism.spatial.GaussianBrush;
import org.almostrealism.spatial.HarmonicBrush;
import org.almostrealism.spatial.SampleBrush;
import org.almostrealism.spatial.SphericalBrush;
import org.almostrealism.spatial.SpatialValue;
import org.almostrealism.spatial.TemporalSpatialContext;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Behavioral tests for the procedural {@link org.almostrealism.spatial.SpatialBrush}
 * implementations {@link GaussianBrush}, {@link FrequencyBandBrush}, and
 * {@link HarmonicBrush}.
 *
 * <p>The brushes use unseeded randomness for point placement, so these tests
 * assert only on the deterministic contract: the point count derived from
 * density/duration/pressure, bounded coordinate and temperature ranges, the
 * dot rendering flag, and the parameter accessors with their clamping rules.</p>
 */
public class SpatialBrushTest extends TestSuiteBase {

	/** A reusable stroke center away from the origin. */
	private static final Vector CENTER = new Vector(100, 50, 0);

	/**
	 * {@link GaussianBrush#stroke} generates {@code ceil(density*duration*pressure)}
	 * points, each marked as a dot with a non-negative log-scaled value and a
	 * temperature within [0, 1].
	 */
	@Test(timeout = 30000)
	public void gaussianBrushStrokeContract() {
		GaussianBrush brush = new GaussianBrush(10.0, 100.0);

		List<SpatialValue<?>> values = brush.stroke(CENTER, 1.0, 1.0);
		Assert.assertEquals(100, values.size());

		for (SpatialValue<?> v : values) {
			Assert.assertTrue(v.isDot());
			Assert.assertTrue("value should be non-negative: " + v.getValue(),
					v.getValue() >= 0.0);
			Assert.assertTrue("temperature out of range: " + v.getTemperature(),
					v.getTemperature() >= 0.0 && v.getTemperature() <= 1.0);
		}

		// Zero pressure yields ceil(0) = 0 points.
		Assert.assertTrue(brush.stroke(CENTER, 0.0, 1.0).isEmpty());
	}

	/**
	 * {@link GaussianBrush} parameter accessors round-trip.
	 */
	@Test(timeout = 30000)
	public void gaussianBrushAccessors() {
		GaussianBrush brush = new GaussianBrush();
		Assert.assertEquals(10.0, brush.getRadius(), 1e-9);
		Assert.assertEquals(100.0, brush.getDensity(), 1e-9);
		Assert.assertEquals(1.0, brush.getBaseIntensity(), 1e-9);

		brush.setRadius(5.0);
		brush.setDensity(200.0);
		brush.setBaseIntensity(0.5);
		Assert.assertEquals(5.0, brush.getRadius(), 1e-9);
		Assert.assertEquals(200.0, brush.getDensity(), 1e-9);
		Assert.assertEquals(0.5, brush.getBaseIntensity(), 1e-9);
	}

	/**
	 * {@link FrequencyBandBrush#stroke} spreads points horizontally no further
	 * than its radius and keeps the temperature within [0, 1].
	 */
	@Test(timeout = 30000)
	public void frequencyBandBrushStrokeContract() {
		double radius = 20.0;
		FrequencyBandBrush brush = new FrequencyBandBrush(radius, 100.0, 2.0);

		List<SpatialValue<?>> values = brush.stroke(CENTER, 1.0, 1.0);
		Assert.assertEquals(100, values.size());

		for (SpatialValue<?> v : values) {
			Assert.assertTrue(v.isDot());
			double dx = Math.abs(v.getPosition().getX() - CENTER.getX());
			Assert.assertTrue("horizontal spread exceeds radius: " + dx,
					dx <= radius + 1e-6);
			Assert.assertTrue("temperature out of range: " + v.getTemperature(),
					v.getTemperature() >= 0.0 && v.getTemperature() <= 1.0);
		}
	}

	/**
	 * {@link FrequencyBandBrush} parameter accessors round-trip.
	 */
	@Test(timeout = 30000)
	public void frequencyBandBrushAccessors() {
		FrequencyBandBrush brush = new FrequencyBandBrush();
		Assert.assertEquals(20.0, brush.getRadius(), 1e-9);
		Assert.assertEquals(100.0, brush.getDensity(), 1e-9);
		Assert.assertEquals(2.0, brush.getBandwidth(), 1e-9);
		Assert.assertEquals(1.0, brush.getBaseIntensity(), 1e-9);

		brush.setRadius(40.0);
		brush.setBandwidth(4.0);
		brush.setBaseIntensity(0.25);
		Assert.assertEquals(40.0, brush.getRadius(), 1e-9);
		Assert.assertEquals(4.0, brush.getBandwidth(), 1e-9);
		Assert.assertEquals(0.25, brush.getBaseIntensity(), 1e-9);
	}

	/**
	 * {@link HarmonicBrush#stroke} emits {@code harmonicCount} clusters of
	 * {@code max(1, total/harmonicCount)} points each, with the temperature of
	 * every point equal to its harmonic fraction in (0, 1].
	 */
	@Test(timeout = 30000)
	public void harmonicBrushStrokeContract() {
		HarmonicBrush brush = new HarmonicBrush(10.0, 100.0, 6, 0.7);

		List<SpatialValue<?>> values = brush.stroke(new Vector(10, 20, 0), 1.0, 1.0);
		// total = ceil(100) = 100; perHarmonic = max(1, 100/6) = 16; 6 * 16 = 96.
		Assert.assertEquals(96, values.size());

		for (SpatialValue<?> v : values) {
			Assert.assertTrue(v.isDot());
			Assert.assertTrue("temperature out of range: " + v.getTemperature(),
					v.getTemperature() > 0.0 && v.getTemperature() <= 1.0);
		}
	}

	/**
	 * Even with zero pressure, {@link HarmonicBrush} still paints one point per
	 * harmonic (the per-harmonic count floors at 1), and those points carry a
	 * zero intensity value.
	 */
	@Test(timeout = 30000)
	public void harmonicBrushFloorsPointsPerHarmonic() {
		HarmonicBrush brush = new HarmonicBrush(10.0, 100.0, 4, 0.5);

		List<SpatialValue<?>> values = brush.stroke(new Vector(10, 20, 0), 0.0, 1.0);
		Assert.assertEquals(4, values.size());
		for (SpatialValue<?> v : values) {
			Assert.assertEquals(0.0, v.getValue(), 1e-9);
		}
	}

	/**
	 * {@link HarmonicBrush} clamps harmonic count to at least 1 and rolloff to
	 * the [0, 1] range, and round-trips the remaining accessors.
	 */
	@Test(timeout = 30000)
	public void harmonicBrushAccessorsClamp() {
		HarmonicBrush brush = new HarmonicBrush();
		Assert.assertEquals(6, brush.getHarmonicCount());
		Assert.assertEquals(0.7, brush.getRolloff(), 1e-9);
		Assert.assertEquals(1.0, brush.getBaseIntensity(), 1e-9);

		brush.setHarmonicCount(0);
		Assert.assertEquals("harmonic count floors at 1", 1, brush.getHarmonicCount());
		brush.setHarmonicCount(-5);
		Assert.assertEquals(1, brush.getHarmonicCount());
		brush.setHarmonicCount(8);
		Assert.assertEquals(8, brush.getHarmonicCount());

		brush.setRolloff(2.0);
		Assert.assertEquals("rolloff clamps to 1", 1.0, brush.getRolloff(), 1e-9);
		brush.setRolloff(-1.0);
		Assert.assertEquals("rolloff clamps to 0", 0.0, brush.getRolloff(), 1e-9);
		brush.setRolloff(0.3);
		Assert.assertEquals(0.3, brush.getRolloff(), 1e-9);

		brush.setRadius(15.0);
		brush.setDensity(50.0);
		brush.setBaseIntensity(0.2);
		Assert.assertEquals(15.0, brush.getRadius(), 1e-9);
		Assert.assertEquals(50.0, brush.getDensity(), 1e-9);
		Assert.assertEquals(0.2, brush.getBaseIntensity(), 1e-9);
	}

	/**
	 * The {@link org.almostrealism.spatial.SphericalBrush} two-argument constructor
	 * sets radius and density, keeps the generated points inside the sphere, and
	 * exposes a base-intensity accessor; its default {@code reset()} is a no-op.
	 */
	@Test(timeout = 30000)
	public void sphericalBrushConstructorAndBounds() {
		SphericalBrush brush = new SphericalBrush(5.0, 50.0);
		Assert.assertEquals(5.0, brush.getRadius(), 1e-9);
		Assert.assertEquals(50.0, brush.getDensity(), 1e-9);
		Assert.assertEquals(1.0, brush.getBaseIntensity(), 1e-9);

		brush.setBaseIntensity(0.4);
		Assert.assertEquals(0.4, brush.getBaseIntensity(), 1e-9);

		// Default reset() is a no-op and must not disturb stroke generation.
		brush.reset();

		List<SpatialValue<?>> values = brush.stroke(CENTER, 1.0, 1.0);
		Assert.assertEquals(50, values.size());
		for (SpatialValue<?> v : values) {
			Assert.assertTrue(v.isDot());
			double distance = Math.sqrt(
					Math.pow(v.getPosition().getX() - CENTER.getX(), 2)
							+ Math.pow(v.getPosition().getY() - CENTER.getY(), 2)
							+ Math.pow(v.getPosition().getZ() - CENTER.getZ(), 2));
			Assert.assertTrue("point outside sphere: " + distance, distance <= 5.0 + 1e-6);
		}
	}

	/**
	 * {@link SampleBrush} rejects a null source, has no valid source until one is
	 * set, and stroking without a source or context yields nothing.
	 */
	@Test(timeout = 30000)
	public void sampleBrushSourceGuards() {
		SampleBrush brush = new SampleBrush();
		Assert.assertFalse(brush.hasValidSource());
		Assert.assertNull(brush.getSource());

		// No source and no context -> empty.
		Assert.assertTrue(brush.stroke(new Vector(0, 0, 0), 1.0, 0.1).isEmpty());

		Assert.assertFalse("a null source is rejected", brush.setSource(null));

		WaveDetails wave = blankSource();
		Assert.assertTrue("a source with frequency data is accepted", brush.setSource(wave));
		Assert.assertTrue(brush.hasValidSource());
		Assert.assertSame(wave, brush.getSource());

		// Valid source but still no context -> empty.
		Assert.assertTrue(brush.stroke(new Vector(0, 0, 0), 1.0, 0.1).isEmpty());
	}

	/**
	 * With a blank (all-below-threshold) source, {@link SampleBrush} advances its
	 * painted frame but emits no values, and it skips strokes that do not advance
	 * or that move backward in canvas time.
	 */
	@Test(timeout = 30000)
	public void sampleBrushFrameProgressGuards() {
		TemporalSpatialContext context = new TemporalSpatialContext();
		context.setDuration(1.0);

		SampleBrush brush = new SampleBrush();
		brush.setSource(blankSource());
		brush.setContext(context);
		brush.reset();

		Vector start = context.position(context.getSecondsToTime().applyAsDouble(0.05), 0, 0, 0);
		// First stroke establishes the start and paints frame 0 (all below threshold).
		Assert.assertTrue(brush.stroke(start, 1.0, 0.0).isEmpty());
		// Same position again: target frame does not advance -> empty.
		Assert.assertTrue(brush.stroke(start, 1.0, 0.0).isEmpty());

		Vector earlier = context.position(context.getSecondsToTime().applyAsDouble(0.0), 0, 0, 0);
		// Moving backward in canvas time -> empty.
		Assert.assertTrue(brush.stroke(earlier, 1.0, 0.0).isEmpty());
	}

	/**
	 * Builds a blank source wave with frequency data whose magnitudes are all
	 * below the visualization threshold.
	 *
	 * @return a source {@link WaveDetails} with ten zeroed frequency frames
	 */
	private static WaveDetails blankSource() {
		WaveDetails wave = new WaveDetails("brush-source", 44100);
		wave.setFreqSampleRate(100);
		wave.setFreqBinCount(4);
		wave.setFreqChannelCount(1);
		wave.setFreqFrameCount(10);
		wave.setFrameCount(10 * 44100 / 100);
		wave.setFreqData(new PackedCollection(10 * 4));
		return wave;
	}
}
