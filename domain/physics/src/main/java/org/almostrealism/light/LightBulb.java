/*
 * Copyright 2020 Michael Murray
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


package org.almostrealism.light;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.algebra.ZeroVector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.ProbabilityDistribution;
import org.almostrealism.color.Transparent;
import org.almostrealism.geometry.GeometryFeatures;
import org.almostrealism.physics.Absorber;
import org.almostrealism.physics.Clock;
import org.almostrealism.physics.PhysicalConstants;
import org.almostrealism.physics.Volume;
import org.almostrealism.physics.VolumeFeatures;
import org.almostrealism.stats.SphericalProbabilityDistribution;

/**
 * A {@link LightBulb} emits photons with wavelengths between 380 nanometers
 * and 780 nanometers.
 * 
 * @author  Michael Murray
 */
public class LightBulb implements Volume<Object>, Absorber, Transparent, PhysicalConstants,
		VolumeFeatures, GeometryFeatures {
	/** The simulation clock used to determine photon emission timing. */
	protected Clock clock;

	/**
	 * Power of this bulb in eV/msec, time between emitted photons (microseconds),
	 * and the time of the last emission respectively.
	 */
	protected double power, delta, last;

	/** Optional spectral probability distribution governing emitted photon energies. */
	protected ProbabilityDistribution spectra;

	/** Optional bidirectional reflectance distribution function for emission direction. */
	protected SphericalProbabilityDistribution brdf;
	
	/** Upper bound of the visible spectrum energy range (violet end, in eV). */
	private final double specEnd = H * C / 0.380;

	/** Lower bound of the visible spectrum energy range (red end, in eV). */
	private final double specStart = H * C / 0.780;

	/** Mid-point energy value of the visible spectrum (average of red and violet bounds, in eV). */
	protected double specAvg = (specStart + specEnd) / 2.0;
	
	/**
	 * Sets the power rating of this light bulb in eV/msec.
	 *
	 * @param p  Power rating of this light bulb in eV/msec. Watts can be converted
	 *           to this measurement by multiplying by LightBulb.wattsToEvMsec.
	 */
	public void setPower(double p) {
		this.power = p;
		this.delta = this.specAvg / this.power;
	}
	
	/**
	 * Returns the power rating of this light bulb in eV/msec.
	 *
	 * @return  Power rating of this light bulb in eV/msec. This can be converted to watts
	 *          by multiplying by LightBulb.evMsecToWatts.
	 */
	public double getPower() { return this.power; }
	
	/**
	 * Returns false. A {@link LightBulb} does not absorb photons.
	 */
	@Override
	public boolean absorb(Vector x, Vector p, double energy) { return false; }
	
	/**
	 * Returns a direction uniform over the sphere, computed from new uniform values on each call
	 * (see {@link #randomDirection()}).
	 */
	@Override
	public Producer<PackedCollection> emit() {
		this.last += this.delta;
		return randomDirection();
	}

	/**
	 * Returns the computation of a direction uniform over the sphere from a pair of uniform values
	 * drawn from the default random source, which a configured seed makes reproducible.
	 *
	 * @return the direction, shaped {@code (3)}
	 */
	protected CollectionProducer randomDirection() {
		return sphericalDirection(rand(shape(2))).reshape(3);
	}

	/** Returns a random energy value in the visible spectrum. */
	@Override
	public double getEmitEnergy() {
		if (this.spectra == null)
			return this.specStart + Math.random() * (this.specEnd - this.specStart);
		else
			return this.spectra.getSample(Math.random());
	}
	
	/**
	 * Time in microseconds until the next photon should be emitted. The frequency
	 * of photon emission is related to the power of the {@link LightBulb}.
	 */
	@Override
	public double getNextEmit() {
		return this.last + this.delta - this.clock.getTime();
	}
	
	/** Returns the location of this {@link LightBulb}. */
	@Override
	public Producer<PackedCollection> getEmitPosition() { return ZeroVector.getInstance(); }
	
	public void setSpectra(ProbabilityDistribution spectra) { this.spectra = spectra; }
	public ProbabilityDistribution getSpectra() { return this.spectra; }
	
	public void setBRDF(SphericalProbabilityDistribution brdf) { this.brdf = brdf; }
	public SphericalProbabilityDistribution getBRDF() { return this.brdf; }

	@Override
	public void setClock(Clock c) { this.clock = c; }

	@Override
	public Clock getClock() { return this.clock; }

	@Override
	public Producer getValueAt(Producer point) { return null; }

	/** Returns a random direction: a bulb has no surface to orient a normal by. */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> x) { return randomDirection(); }

	/** A bulb contains no point. */
	@Override
	public CollectionProducer containment(Producer<PackedCollection> x) { return c(0.0); }

	/** No line meets a bulb. */
	@Override
	public CollectionProducer intersection(Producer<PackedCollection> p, Producer<PackedCollection> d) {
		return intersectionAt(c(0.0), c(0.0));
	}

	/** A bulb has no surface, so every surface coordinate is the origin. */
	@Override
	public CollectionProducer spatialCoordinates(Producer<PackedCollection> uv) { return zeros(shape(3)); }

	/** A bulb has no surface, so every point has surface coordinates zero. */
	@Override
	public CollectionProducer surfaceCoordinates(Producer<PackedCollection> xyz) { return zeros(shape(2)); }
}
