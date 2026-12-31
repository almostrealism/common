/*
 * Copyright 2021 Michael Murray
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

package org.almostrealism.primitives;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.Light;
import org.almostrealism.color.PointLight;
import org.almostrealism.color.RGB;
import org.almostrealism.color.SurfaceLight;
import org.almostrealism.geometry.TransformMatrix;

import java.util.Random;

/**
 * A SphericalLight object provides PointLight samples that are randomly distributed
 * across the surface of a sphere.
 * 
 * @author  Michael Murray
 */
public class SphericalLight extends Sphere implements SurfaceLight {
  /** Total light intensity shared across all samples. */
  private double intensity;

  /** Constant attenuation coefficient for generated {@link org.almostrealism.color.PointLight} samples. */
  private double atta;

  /** Linear attenuation coefficient for generated {@link org.almostrealism.color.PointLight} samples. */
  private double attb;

  /** Quadratic attenuation coefficient for generated {@link org.almostrealism.color.PointLight} samples. */
  private double attc;

  /** Default number of {@link org.almostrealism.color.PointLight} samples generated per call. */
  private int samples;

  /** The source of the random sample positions, or null for the default source. */
  private Random sampleSource;

	/** Constructs a new {@link SphericalLight}. */
	public SphericalLight() {
		super(new Vector(0.0, 0.0, 0.0), 0.0);
		
		this.intensity = 1.0;
		this.samples = 1;
		
		this.setAttenuationCoefficients(0.0, 0.0, 1.0);
	}
	
	/**
	 * Constructs a new {@link SphericalLight}.
	 * 
	 * @param location  Location for sphere.
	 * @param radius  Radius of sphere.
	 */
	public SphericalLight(Vector location, double radius) {
		super(location, radius);
		
		this.intensity = 1.0;
		this.samples = 1;
		
		this.setAttenuationCoefficients(0.0, 0.0, 1.0);
	}

	/**
	 * Delegates to {@link #getValueAt(Producer)}.
	 */
	@Override
	public Producer<PackedCollection> getColorAt(Producer<PackedCollection> point) { return getValueAt(point); }

	/**
	 * Sets the number of samples to use for this SphericalLight object.
	 * 
	 * @param samples
	 */
	public void setSampleCount(int samples) { this.samples = samples; }
	
	/**
	 * Returns the number of samples to use for this SphericalLight object.
	 *
	 * @return  The number of samples to use for this SphericalLight object.
	 */
	public int getSampleCount() { return this.samples; }
	
	/**
	 * Sets the source of the random values from which sample positions are drawn, so that
	 * the samples of this light can be reproduced.
	 *
	 * @param sampleSource  the source of the random values, or null for the default source
	 */
	public void setSampleSource(Random sampleSource) { this.sampleSource = sampleSource; }

	/**
	 * Returns the source of the random values from which sample positions are drawn.
	 *
	 * @return  the source of the random values, or null for the default source
	 */
	public Random getSampleSource() { return this.sampleSource; }

	/**
	 * Returns {@code total} {@link PointLight} samples distributed uniformly over the surface
	 * of this sphere, sharing its intensity equally. The positions are drawn from
	 * {@link #getSampleSource()}.
	 *
	 * @param total  the number of samples
	 * @return the samples
	 * @see SurfaceLight#getSamples(int)
	 * @see #samplePositions(int)
	 */
	@Override
	public Light[] getSamples(int total) {
		PackedCollection positions = samplePositions(total).evaluate();
		PointLight[] l = new PointLight[total];

		double in = this.intensity / total;

		for (int i = 0; i < total; i++) {
			Vector location = new Vector(positions, 3 * i);

			// TODO  This should pass along the ColorProucer directly rather than evaluating it
			PackedCollection colorResult = getColorAt(v(location)).get().evaluate();
			RGB color = RGB.of(colorResult);
			l[i] = new PointLight(location, in, color);
			l[i].setAttenuationCoefficients(this.atta, this.attb, this.attc);
		}

		return l;
	}

	/**
	 * Returns the computation of {@code total} points distributed uniformly over the surface
	 * of this sphere, as a collection of shape {@code (total, 3)}, drawn from
	 * {@link #getSampleSource()}. The points of {@link #uniformSpherePoints(int, Random)} on
	 * the unit sphere are transformed as locations by the transform of this sphere, which
	 * places them at distance {@link #getSize()} from {@link #getLocation()}; the unit sphere
	 * is not scaled by the size beforehand, since the transform already does that.
	 *
	 * @param total  the number of points
	 * @return the computation of the points
	 */
	public Producer<PackedCollection> samplePositions(int total) {
		return getTransform(true).transform(uniformSpherePoints(total, sampleSource),
				TransformMatrix.TRANSFORM_AS_LOCATION);
	}
	
	/** @see SurfaceLight#getSamples() */
	@Override
	public Light[] getSamples() { return this.getSamples(this.samples); }

	/** @see org.almostrealism.color.Light#setIntensity(double) */
	@Override
	public void setIntensity(double intensity) { this.intensity = intensity; }

	/** @see org.almostrealism.color.Light#getIntensity() */
	@Override
	public double getIntensity() { return this.intensity; }
	
	/** Sets the attenuation coefficients to be used when light samples are created. */
	public void setAttenuationCoefficients(double a, double b, double c) {
		this.atta = a;
		this.attb = b;
		this.attc = c;
	}
	
	/**
	 * Returns an array containing the attenuation coefficients used when light samples are created.
	 *
	 * @return  An array containing the attenuation coefficients used when light samples are created.
	 */
	public double[] getAttenuationCoefficients() { return new double[] { this.atta, this.attb, this.attc }; }

	/**
	 * Returns an empty vertex array as this spherical light has no particle representation.
	 *
	 * @see org.almostrealism.algebra.ParticleGroup#getParticleVertices()
	 */
	public double[][] getParticleVertices() { return new double[0][0]; }
	
	/** @return  "Spherical Light". */
	@Override
	public String toString() { return "Spherical Light"; }
}
