/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.audio.midi;

import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.audio.synth.ModulationSource;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * A {@link ModulationSource} that receives values from MIDI CC messages.
 * <p>
 * MidiCCSource converts MIDI CC values (0-127) to a normalized range
 * suitable for modulation. It supports:
 * <ul>
 *   <li>Configurable output range (min/max)</li>
 *   <li>Various curve types (linear, exponential, S-curve)</li>
 *   <li>Optional value smoothing for noisy controllers</li>
 *   <li>Bipolar mode for center-detent controls</li>
 * </ul>
 * <p>
 * The source is thread-safe, using atomic operations for value updates.
 *
 * @see ModulationSource
 * @see CCMappingManager
 */
public class MidiCCSource implements ModulationSource, CodeFeatures {

	/**
	 * Curve types for CC value scaling.
	 */
	public enum CurveType {
		/** Output scales linearly with the MIDI CC value. */
		LINEAR,
		/** Output scales exponentially, emphasizing changes at low CC values. */
		EXPONENTIAL,
		/** Output scales logarithmically, emphasizing changes at high CC values. */
		LOGARITHMIC,
		/** Output follows an S-shaped curve for smooth transitions near center and extremes. */
		S_CURVE
	}

	/** The MIDI CC controller number (0–127) this source responds to. */
	private final int ccNumber;

	/** Thread-safe holder for the most recently received raw MIDI CC value (0–127). */
	private final AtomicInteger rawValue;

	/** Single-element PackedCollection holding the current scaled and smoothed output value. */
	private final PackedCollection output;

	/** The current smoothed output value in the [minValue, maxValue] range. */
	private volatile double smoothedValue;

	/** Minimum output value produced when the CC is at 0. */
	private double minValue;

	/** Maximum output value produced when the CC is at 127. */
	private double maxValue;

	/** Curve applied to the normalized CC value before output scaling. */
	private CurveType curve;

	/** Smoothing coefficient in [0, 1]; 0 = no smoothing, values approaching 1 = heavy smoothing. */
	private double smoothing;

	/** When true, the center CC value (64) maps to 0.0 output with negative range below center. */
	private boolean bipolar;

	/**
	 * Creates a CC source for the specified controller number.
	 *
	 * @param ccNumber the MIDI CC number (0-127)
	 */
	public MidiCCSource(int ccNumber) {
		this.ccNumber = ccNumber;
		this.rawValue = new AtomicInteger(0);
		this.output = new PackedCollection(1);
		this.smoothedValue = 0.0;
		this.minValue = 0.0;
		this.maxValue = 1.0;
		this.curve = CurveType.LINEAR;
		this.smoothing = 0.0;
		this.bipolar = false;
	}

	/**
	 * Returns the CC number this source responds to.
	 */
	public int getCCNumber() {
		return ccNumber;
	}

	/**
	 * Sets the raw MIDI CC value (0-127).
	 * Called by {@link CCMappingManager} when a CC message is received.
	 *
	 * @param midiValue the CC value (0-127)
	 */
	public void setValue(int midiValue) {
		rawValue.set(Math.max(0, Math.min(127, midiValue)));
	}

	/**
	 * Returns the raw MIDI CC value.
	 */
	public int getRawValue() {
		return rawValue.get();
	}

	/**
	 * Sets the output value range.
	 *
	 * @param min minimum output value
	 * @param max maximum output value
	 */
	public void setRange(double min, double max) {
		this.minValue = min;
		this.maxValue = max;
	}

	/**
	 * Returns the minimum output value.
	 */
	public double getMinValue() {
		return minValue;
	}

	/**
	 * Returns the maximum output value.
	 */
	public double getMaxValue() {
		return maxValue;
	}

	/**
	 * Sets the curve type for value scaling.
	 *
	 * @param curve the curve type
	 */
	public void setCurve(CurveType curve) {
		this.curve = curve != null ? curve : CurveType.LINEAR;
	}

	/**
	 * Returns the current curve type.
	 */
	public CurveType getCurve() {
		return curve;
	}

	/**
	 * Sets the smoothing factor.
	 * Higher values mean slower response to changes.
	 *
	 * @param smoothing smoothing factor (0.0 = no smoothing, 0.99 = very smooth)
	 */
	public void setSmoothing(double smoothing) {
		this.smoothing = Math.max(0.0, Math.min(0.99, smoothing));
	}

	/**
	 * Returns the smoothing factor.
	 */
	public double getSmoothing() {
		return smoothing;
	}

	/**
	 * Enables bipolar mode where 64 is center (outputs 0), and
	 * values below/above map to negative/positive.
	 *
	 * @param bipolar true for bipolar mode
	 */
	public void setBipolar(boolean bipolar) {
		this.bipolar = bipolar;
	}

	/**
	 * Returns true if in bipolar mode.
	 */
	@Override
	public boolean isBipolar() {
		return bipolar;
	}

	// ========== ModulationSource Implementation ==========

	@Override
	public double getValue() {
		double normalized = normalizeValue(rawValue.get());
		double curved = applyCurve(normalized);
		double ranged = applyRange(curved);

		// Apply smoothing
		if (smoothing > 0) {
			smoothedValue = smoothedValue * smoothing + ranged * (1.0 - smoothing);
			output.fill(smoothedValue);
			return smoothedValue;
		}

		output.fill(ranged);
		return ranged;
	}

	@Override
	public Producer<PackedCollection> getOutput() {
		return p(output);
	}

	@Override
	public Supplier<Runnable> tick() {
		// No per-tick processing needed - values update on CC receipt
		return new OperationList("MidiCCSource Tick");
	}

	// ========== Internal Methods ==========

	/**
	 * Normalizes MIDI value (0-127) to 0.0-1.0 range.
	 * For bipolar mode, maps 0-127 to -1.0 to +1.0 with the anchors 0 = -1.0,
	 * 64 = 0.0 and 127 = +1.0.
	 *
	 * <p>The CC range is asymmetric about the center: 64 steps lie below it and 63
	 * above, so the two sides require different divisors. A single shared divisor
	 * cannot place both 0 at -1.0 and 127 at +1.0; dividing throughout by 63 keeps
	 * the positive anchor but sends 0 to -1.0159, below the documented -1.0 and
	 * outside the configured output range. The halves are therefore scaled
	 * independently so that each anchor is exact and the result stays within
	 * [-1.0, +1.0].</p>
	 */
	private double normalizeValue(int midiValue) {
		if (bipolar) {
			if (midiValue >= 64) {
				return (midiValue - 64) / 63.0;
			} else {
				return (midiValue - 64) / 64.0;
			}
		} else {
			return midiValue / 127.0;
		}
	}

	/**
	 * Applies the selected curve to the normalized value.
	 *
	 * <p>Each curve is defined on the unipolar range {@code [0, 1]}. In bipolar mode the
	 * normalized value lies in {@code [-1, 1]}, so the curve is applied to its magnitude
	 * and the sign is restored, keeping {@code -1}, {@code 0} and {@code +1} fixed and the
	 * output monotonic across the whole controller travel.</p>
	 */
	private double applyCurve(double value) {
		switch (curve) {
			case EXPONENTIAL:
				if (bipolar) {
					double sign = Math.signum(value);
					return sign * value * value;
				}
				return value * value;

			case LOGARITHMIC:
				if (bipolar) {
					double sign = Math.signum(value);
					return sign * Math.sqrt(Math.abs(value));
				}
				return Math.sqrt(value);

			case S_CURVE:
				// Sine S-curve on [0, 1]; a bipolar value is shaped by magnitude
				double magnitude = bipolar ? Math.abs(value) : value;
				double shaped = 0.5 * (1.0 + Math.sin(Math.PI * (magnitude - 0.5)));
				return bipolar ? Math.signum(value) * shaped : shaped;

			case LINEAR:
			default:
				return value;
		}
	}

	/**
	 * Maps the curved value to the output range.
	 */
	private double applyRange(double value) {
		if (bipolar) {
			// Map -1 to +1 onto minValue to maxValue
			double center = (minValue + maxValue) / 2.0;
			double halfRange = (maxValue - minValue) / 2.0;
			return center + value * halfRange;
		} else {
			return minValue + value * (maxValue - minValue);
		}
	}
}
