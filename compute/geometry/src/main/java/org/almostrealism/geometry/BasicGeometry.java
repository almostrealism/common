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

package org.almostrealism.geometry;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.UnityVector;
import org.almostrealism.algebra.Vector;
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.algebra.ZeroVector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.io.DecodePostProcessing;

/**
 * Provides a simple mechanism to keep track of transformation
 * parameters that are used with most types of geometry. This
 * type is convenient for extending or encapsulating.
 *
 * <p>A {@link BasicGeometry} is {@link Locatable}: its location is a {@link Vector}, set
 * through {@link #setLocation(Vector)}, and the float-based {@link Positioned} view
 * ({@link #setPosition(float, float, float)}, {@link #getPosition()}) delegates to it. Code that
 * places scene elements by {@link Vector} can therefore hold any geometry (and every surface
 * built on it) as a {@link Locatable}, alongside cameras and lights.</p>
 *
 * @author  Michael Murray
 */
public class BasicGeometry implements Locatable, Positioned, Oriented, Scaled, DecodePostProcessing, VectorFeatures, TransformMatrixFeatures, ConsoleFeatures {
	// TODO  Make these private
	/** The location of this geometry in 3D world space. */
	public Vector location;

	/** The uniform scaling factor applied to this geometry. */
	public double size;

	/** The per-axis scale vector, combining the individual axis scale factors. */
	public Vector scale = new Vector(UnityVector.getEvaluable().evaluate().clone(), 0);

	/** The rotation angle around the X axis, in radians. */
	public double rotateX;

	/** The rotation angle around the Y axis, in radians. */
	public double rotateY;

	/** The rotation angle around the Z axis, in radians. */
	public double rotateZ;

	/** Additional transform matrices applied after the built-in location/scale/rotation transforms. */
	private TransformMatrix[] transforms;

	/** The combined transform from the {@link #transforms} array (excluding scale/rotation). */
	private TransformMatrix transform;

	/** The complete transform including location, scale, rotation, and any additional transforms. */
	private TransformMatrix completeTransform;

	/** True if the cached transform matrices are up-to-date with the current parameters. */
	protected boolean transformCurrent;

	/**
	 * Constructs a {@link BasicGeometry} at the origin with identity scale and zero rotation.
	 */
	public BasicGeometry() {
		this(new Vector(ZeroVector.getEvaluable().evaluate(), 0));
		transformCurrent = true;
	}
	
	/**
	 * Constructs a {@link BasicGeometry} at the specified location with identity scale and zero rotation.
	 *
	 * @param location the initial position in 3D world space
	 */
	public BasicGeometry(Vector location) {
		this.setTransforms(new TransformMatrix[0]);
		
		this.setLocation(location);
		this.setSize(1.0);

		this.setRotationCoefficients(0.0, 0.0, 0.0);
	}
	
	/**
	 * Sets the location of this {@link BasicGeometry} to the specified
	 * {@link Vector} object. This method flags the transform as no
	 * longer current.
	 */
	@Override
	public void setLocation(Vector location) {
		this.location = location;
		this.transformCurrent = false;
	}
	
	/**
	 * Sets the size of this BasicGeometry to the specified double value.
	 */
	public void setSize(double size) {
		this.size = size;
		this.transformCurrent = false;
	}
	
	/**
	 * Sets the values used to scale this BasicGeometry on the x, y, and z axes when it is rendered to the specified double values.
	 * This method calls calculateTransform() after it is completed.
	 */
	public void setScaleCoefficients(double x, double y, double z) {
		this.scale.setTo(new Vector(x, y, z));
		
		this.transformCurrent = false;
	}
	
	/**
	 * Sets the angle measurements (in radians) used to rotate this BasicGeometry about the x, y, and z axes when it is rendered
	 * to the specified double values. This method calls calculateTransform() after it is completed.
	 */
	public void setRotationCoefficients(double x, double y, double z) {
		this.rotateX = x;
		this.rotateY = y;
		this.rotateZ = z;
		
		this.transformCurrent = false;
		// this.calculateTransform();
	}
	
	
	/** Returns the location of this {@link BasicGeometry} as a {@link Vector} object. */
	public Vector getLocation() { return this.location; }
	
	/** Returns the size of this {@link BasicGeometry} as a double value. */
	public double getSize() { return this.size; }
	
	/**
	 * Returns an array of double values containing the values used to scale this
	 * {@link BasicGeometry} on the x, y, and z axes when it is rendered.
	 */
	public double[] getScaleCoefficients() {
		return scale.toArray();
	}
	
	/**
	 * Returns an array of double values containing the angle measurements
	 * (in radians) used to rotate this {@link BasicGeometry} about the x,
	 * y, and z axes when it is rendered as an array of double values.
	 */
	public double[] getRotationCoefficients() {
		double[] rotation = {this.rotateX, this.rotateY, this.rotateZ};
		
		return rotation;
	}
	
	/**
	 * Returns the {@link TransformMatrix} object used to transform this {@link BasicGeometry}
	 * when it is rendered. This {@link TransformMatrix} does not represents the transformations
	 * due to fixed scaling and rotation.
	 */
	public TransformMatrix getTransform() { return this.getTransform(false); }
	
	/**
	 * Returns the {@link TransformMatrix} object used to transform this {@link BasicGeometry}
	 * when it is rendered. If the specified boolean value is true, this {@link TransformMatrix}
	 * includes the transformations due to fixed scaling and rotation.
	 */
	public TransformMatrix getTransform(boolean include) {
		this.calculateTransform();
		
		if (include) {
			return this.completeTransform;
		} else {
			return this.transform;
		}
	}
	
	/**
	 * Returns the TransformMatrix objects used to transform this Surface object when it is rendered
	 * as an array of TransformMatrix objects. This array does not include the TransformMatrix objects
	 * that account for fixed scaling and rotation.
	 */
	public TransformMatrix[] getTransforms() { return this.transforms; }

	/** Delegates to {@link #setLocation(Vector)} */
	@Override
	public void setPosition(float x, float y, float z) {
		setLocation(new Vector(x, y, z));
	}
	
	@Override
	public float[] getPosition() { return getLocation().toFloat(); }
	
	@Override
	public void setOrientation(float angle, float x, float y, float z) {
		throw new RuntimeException("Conversion from angle + xyx to anglex, angley, anglez not implemented");
	}
	
	@Override
	public float[] getOrientation() {
		throw new RuntimeException("Conversion from anglex, angley, anglez to angle + xyx not implemented");
	}
	
	/** Delegates to {@link #setScaleCoefficients(double, double, double)} */
	@Override
	public void setScale(float x, float y, float z) {
		setScaleCoefficients(x, y, z);
	}
	
	@Override
	public float[] getScale() { return scale.toFloat(); }
	
	/**
	 * Sets the TransformMatrix object at the specified index used to transform this Surface object when it is rendered
	 * to the TransformMatrix object specified. This method calls calculateTransform() after it is completed.
	 */
	public void setTransform(int index, TransformMatrix transform) {
		this.transforms[index] = transform;
		
		this.transformCurrent = false;
		// this.calculateTransform();
	}
	
	/**
	 * Sets the TransformMatrix objects used to transform this BasicGeometry when it is rendered
	 * to those stored in the specified TransformMatrix object array. If the specified array is null,
	 * an IllegalArgumentException will be thrown. This method calls calculateTransform() after it
	 * is completed.
	 */
	public void setTransforms(TransformMatrix[] transforms) throws IllegalArgumentException {
		if (transforms == null)
			throw new IllegalArgumentException();
		
		this.transforms = transforms;
		this.transformCurrent = false;
		// this.calculateTransform();
	}
	
	/**
	 * Applies the transformation represented by the specified TransformMatrix to this BasicGeometry when it is rendered.
	 * This method calls calculateTransform() after it is completed.
	 */
	public void addTransform(TransformMatrix transform) {
		TransformMatrix[] newTransforms = new TransformMatrix[this.transforms.length + 1];
		
		System.arraycopy(this.transforms, 0, newTransforms, 0, this.transforms.length);
		newTransforms[newTransforms.length - 1] = transform;
		
		this.transforms = newTransforms;
		this.transformCurrent = false;
		// this.calculateTransform();
	}
	
	/**
	 * Removes the TransformMatrix object at the specified index from this Surface object.
	 * This method calls calculateTransform() after it is completed.
	 */
	public void removeTransform(int index) {
		TransformMatrix[] newTransforms = new TransformMatrix[this.transforms.length - 1];
		
		System.arraycopy(this.transforms, 0, newTransforms, 0, index);
		
		if (index != this.transforms.length - 1) {
			System.arraycopy(this.transforms, index + 1, newTransforms, index, this.transforms.length - (index + 1));
		}
		
		this.transforms = newTransforms;
		this.transformCurrent = false;
		// this.calculateTransform();
	}
	
	/**
	 * Calculates the complete transformation that will be applied to this BasicGeometry when it is rendered
	 * and stores it for later use. The transformations are applied in the following order: translate (location),
	 * scale (size), rotate x, rotate y, rotate z. Other transforms are applied last and in the order they were added.
	 */
	public void calculateTransform() {
		if (this.transformCurrent) return;

		try {
			this.transform = new TransformMatrix();

			for (int i = 0; i < this.transforms.length; i++) {
				this.transform = this.transform.multiply(this.transforms[i]);
			}

			completeTransform = new TransformMatrix();

			if (getLocation() != null) {
				completeTransform = completeTransform.multiply(
						new TransformMatrix(translationMatrix(v(getLocation())).get().evaluate(), 0));
			}

			CollectionProducer sm;

			if (size == 1.0) {
				sm = scaleMatrix(v(scale));
			} else {
				sm = scaleMatrix(v(scale.multiply(size)));
			}

			this.completeTransform = this.completeTransform.multiply(
					new TransformMatrix(sm.get().evaluate(), 0));

			if (this.rotateX != 0.0) {
				this.completeTransform = this.completeTransform.multiply(TransformMatrix.createRotateXMatrix(this.rotateX));
			}

			if (this.rotateY != 0.0) {
				this.completeTransform = this.completeTransform.multiply(TransformMatrix.createRotateYMatrix(this.rotateY));
			}

			if (this.rotateZ != 0.0) {
				this.completeTransform = this.completeTransform.multiply(TransformMatrix.createRotateZMatrix(this.rotateZ));
			}

			if (this.transform != null) {
				this.completeTransform = this.completeTransform.multiply(this.transform);
			}

			this.transformCurrent = true;
		} catch (Exception e) {
			// TODO  There is probably a better way to handle this exceptional case
			warn(e.getMessage(), e);
			log("Transformation will be invalid");
			this.transformCurrent = true;
		}
	}

	@Override
	public void afterDecoding() { calculateTransform(); }
}
