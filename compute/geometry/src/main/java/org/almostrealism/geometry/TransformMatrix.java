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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.computations.TransformMatrixAdjoint;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.Heap;

import java.util.function.BiFunction;

/**
 * A {@link TransformMatrix} object represents a 4 X 4 matrix used for transforming vectors.
 * A {@link TransformMatrix} object stores 16 double values for the matrix data and provides
 * methods for transforming various types of vectors. The TransformMatrix class also provides
 * some static methods that generate certain useful matrices.
 */
public class TransformMatrix extends PackedCollection implements TransformMatrixFeatures, RayFeatures {
	/** Transform type flag indicating the vector represents a 3D location (includes translation). */
	public static final int TRANSFORM_AS_LOCATION = 1;

	/** Transform type flag indicating the vector represents an offset or direction (excludes translation). */
	public static final int TRANSFORM_AS_OFFSET = 2;

	/** Transform type flag indicating the vector represents a surface normal (uses inverse-transpose). */
	public static final int TRANSFORM_AS_NORMAL = 4;

  	/** The data for the identity matrix. */
	public static final double[][] identity = {{1.0, 0.0, 0.0, 0.0},
											{0.0, 1.0, 0.0, 0.0},
											{0.0, 0.0, 1.0, 0.0},
											{0.0, 0.0, 0.0, 1.0}};

	/** Cached inverse of this matrix, computed on demand by {@link #calculateInverse()}. */
	private TransformMatrix inverseMatrix;

	/** Cached inverse-transpose of this matrix, used for transforming surface normals. */
	private TransformMatrix inverseTranspose;

	/** Cached transpose of this matrix, computed on demand by {@link #transpose()}. */
	private TransformMatrix transposeMatrix;

	/** True if {@link #calculateInverse()} has been called since the last matrix modification. */
	private boolean inverted;

	/** True if this matrix contains the identity values. */
	private boolean isIdentity;

	/**
	 * Constructs a {@link TransformMatrix} that by default contains the data for a 4 X 4 identity matrix.
	 */
	public TransformMatrix() {
		this(true, null, 0);
	}

	/**
	 * Constructs a TransformMatrix that shares memory with the given delegate at the specified offset.
	 * Determines whether the delegated data represents an identity matrix.
	 *
	 * @param delegate       the backing memory data store
	 * @param delegateOffset the element offset into the delegate
	 */
	public TransformMatrix(MemoryData delegate, int delegateOffset) {
		this(false, delegate, delegateOffset);

		// Check if the delegate contains an identity matrix
		this.isIdentity = isIdentityMatrix();
		this.inverted = false;
	}

	/**
	 * Private constructor used by the public constructors to initialize memory layout.
	 *
	 * @param identity       if true, initializes the matrix to the 4x4 identity
	 * @param delegate       the backing memory data store, or null for a new allocation
	 * @param delegateOffset the element offset into the delegate
	 */
	private TransformMatrix(boolean identity, MemoryData delegate, int delegateOffset) {
		super(new TraversalPolicy(16), 0, delegate, delegateOffset);

		if (identity) {
			setMatrix(TransformMatrix.identity);
		}
	}

	/** Returns true if this matrix is the identity matrix. */
	public boolean isIdentity() { return this.isIdentity; }

	/**
	 * Returns true if the current matrix data equals the 4x4 identity matrix
	 * within a tolerance of 1e-10 per element.
	 *
	 * @return true if this matrix is effectively the identity
	 */
	private boolean isIdentityMatrix() {
		for (int i = 0; i < 4; i++) {
			for (int j = 0; j < 4; j++) {
				double expected = (i == j) ? 1.0 : 0.0;
				if (Math.abs(toDouble(i * 4 + j) - expected) > 1e-10) {
					return false;
				}
			}
		}
		return true;
	}

	/**
	 * Constructs a TransformMatrix object with the specified matrix data. Any extra array entries are removed
	 * and missing array entries are replaced with 0.0.
	 */
	public TransformMatrix(double[][] matrix) {
		super(new TraversalPolicy(16), 0);
		this.setMatrix(matrix);
	}

	/**
	 * Sets the 16 values stored by this TransformMatrix to those specified.
	 * Any extra array entries are removed, and missing array entries are
	 * replaced with 0.0.
	 */
	public void setMatrix(double[][] matrix) {
		double[] newMatrix = new double[16];

		boolean id = true;

		for(int i = 0; i < matrix.length && i < 4; i++) {
			if (matrix[i].length < 4) id = false;

			for(int j = 0; j < matrix[i].length && j < 4; j++) {
				int index = i * 4 + j;
				newMatrix[index] = matrix[i][j];
				if (newMatrix[index] != TransformMatrix.identity[i][j]) id = false;
			}
		}

		if (matrix.length < 4) id = false;

		this.setMem(newMatrix);

		this.inverted = false;
		this.isIdentity = id;
		this.transposeMatrix = null;
	}

	/**
	 * This method is slow.
	 *
	 * @return  The 16 values stored by this TransformMatrix as a 4 X 4 double array.
	 */
	@Deprecated
	public double[][] getMatrix() {
		double[] m = toArray();
		return new double[][] { { m[0],  m[1],  m[2],  m[3] },
								{ m[4],  m[5],  m[6],  m[7] },
								{ m[8],  m[9],  m[10], m[11] },
								{ m[12], m[13], m[14], m[15] } };
	}

	/**
	 * Retrieve a value from the matrix.
	 *
	 * @param r  Matrix row.
	 * @param c  Matrix column.
	 *
	 * @return  Value from matrix.
	 */
	@Deprecated
	public double getValue(int r, int c) { return toDouble(r * 4 + c); }

	/**
	 * Multiplies the matrix represented by this {@link TransformMatrix} with the specified
	 * double value and returns the result as a {@link TransformMatrix}.
	 */
	// TODO  Improve the performance of this method using CL
	public TransformMatrix multiply(double value) {
		double[] m = toArray();
		double[][] newMatrix = new double[4][4];

		for (int i = 0; i < 4; i++) {
			for (int j = 0; j < 4; j++) {
				newMatrix[i][j] = m[i * 4 + j] * value;
			}
		}

		return new TransformMatrix(newMatrix);
	}

	/**
	 * Multiplies the matrix represented by this {@link TransformMatrix} with the matrix
	 * represented by the specified {@link TransformMatrix} and returns the result as a
	 * {@link TransformMatrix}.
	 *
	 * @see  org.almostrealism.algebra.MatrixFeatures#matmul
	 */
	public TransformMatrix multiply(TransformMatrix matrix) {
		return new TransformMatrix(matmul(cp(this).reshape(4, 4),
				      cp(matrix).reshape(4, 4)).into(new TransformMatrix()).evaluate(), 0);
	}

	@Override
	public Heap getDefaultDelegate() { return Heap.getDefault(); }

	/**
	 * Applies this transform matrix to a vector producer using the specified transform type.
	 * If this matrix is the identity, the input vector is returned unchanged.
	 *
	 * @param vector the input 3D vector producer
	 * @param type   one of {@link #TRANSFORM_AS_LOCATION}, {@link #TRANSFORM_AS_OFFSET}, or {@link #TRANSFORM_AS_NORMAL}
	 * @return a producer for the transformed vector
	 * @throws IllegalArgumentException if {@code type} is not a recognized transform type
	 */
	public Producer<PackedCollection> transform(Producer<PackedCollection> vector, int type) {
		if (this.isIdentity) return vector;

		if (type == TransformMatrix.TRANSFORM_AS_LOCATION) {
			return transformAsLocation(this, vector);
		} else if (type == TransformMatrix.TRANSFORM_AS_OFFSET) {
			return transformAsOffset(this, vector);
		} else if (type == TransformMatrix.TRANSFORM_AS_NORMAL) {
			if (!this.inverted) this.calculateInverse();
			return this.inverseTranspose.transform(vector, TransformMatrix.TRANSFORM_AS_OFFSET);
		} else {
			throw new IllegalArgumentException("Illegal type: " + type);
		}
	}

	/**
	 * Applies this transform matrix to the given 3D coordinates using the specified transform type.
	 * This is a convenience overload that operates on raw coordinate values rather than producers.
	 *
	 * @param x    the x coordinate
	 * @param y    the y coordinate
	 * @param z    the z coordinate
	 * @param type one of {@link #TRANSFORM_AS_LOCATION}, {@link #TRANSFORM_AS_OFFSET}, or {@link #TRANSFORM_AS_NORMAL}
	 * @return the transformed coordinates as a 3-element double array
	 */
	public double[] transform(double x, double y, double z, int type) {
		if (this.isIdentity) return new double[] {x, y, z};

		return transform(vector(x, y, z), type).get().evaluate().toArray();
	}

	/**
	 * Computes and returns the result of the vector multiplication of the matrix represented by this
	 * {@link TransformMatrix} and the vector represented by the specified {@link Vector}, assuming that
	 * the specified vector describes a location in 3d space.
	 */
	public Vector transformAsLocation(Vector vector) {
		vector = vector.clone();
		if (this.isIdentity) return vector;

		return Vector.view(transform(v(vector), TRANSFORM_AS_LOCATION).get().evaluate());
	}

	/**
	 * Computes and returns the result of the vector multiplication of the matrix represented
	 * by this TransformMatrix object and the vector represented by the specified Vector object
	 * assuming that the specified vector describes an offset in 3d space.
	 */
	public Vector transformAsOffset(Vector vector) {
		vector = vector.clone();
		if (this.isIdentity) return vector;

		return Vector.view(transform(v(vector), TRANSFORM_AS_OFFSET).get().evaluate());
	}

	/**
	 * Computes and returns the result of the vector multiplication of the matrix represented
	 * by this TransformMatrix object and the vector represented by the specified Vector object
	 * assuming that the specified vector describes a surface normal in 3d space.
	 */
	public Vector transformAsNormal(Vector vector) {
		vector = vector.clone();
		if (this.isIdentity) return vector;

		return Vector.view(transform(v(vector), TRANSFORM_AS_NORMAL).get().evaluate());
	}

	/**
	 * Applies this transform matrix to the given ray producer, transforming both
	 * the origin (as a location) and the direction (as an offset).
	 *
	 * @param ray the ray producer to transform
	 * @return a producer for the transformed ray
	 */
	public CollectionProducer transform(Producer<?> ray) {
		return RayFeatures.getInstance().transform(this, ray);
	}

	/**
	 * Calculates the inverse of the matrix represented by this TransformMatrix
	 * object and stores it for later use.
	 *
	 * @throws IllegalStateException  If this matrix is singular, since it has no inverse
	 */
	public void calculateInverse() {
		double det = 0.0;

		if (this.isIdentity) {
			this.inverseMatrix = new TransformMatrix();
		} else {
			det = this.determinant();
		}

		if (det == 1.0) {
			this.inverseMatrix = this.adjoint();
		} else if (det != 0.0) {
			this.inverseMatrix = this.adjoint().multiply(1.0 / det);
		} else if (!isIdentity) {
			throw new IllegalStateException("Singular transform has no inverse:\n" + this);
		}

		this.inverseTranspose = this.inverseMatrix.transpose();

		this.inverted = true;
	}

	/**
	 * Returns the inverse of the matrix represented by this TransformMatrix object.
	 * If this method, or the calulateInverse() method,
	 * has been called after the last matrix modification this method will return
	 * a stored inverse.
	 *
	 * @return the inverse as a TransformMatrix object
	 */
	public TransformMatrix getInverse() {
		if (!this.inverted)
			this.calculateInverse();

		return this.inverseMatrix;
	}

	/**
	 * Computes the determinant of this {@link TransformMatrix}.
	 */
	public double determinant() {
		double[] m = this.toArray();

		// Using cofactor expansion along the first row
		// det = a00*M00 - a01*M01 + a02*M02 - a03*M03
		// where Mij is the minor (determinant of 3x3 submatrix)

		// Helper function to get 3x3 determinant
		// Minor M00 (exclude row 0, col 0)
		double m00 = det3x3(
			m[5], m[6], m[7],    // row 1, cols 1,2,3
			m[9], m[10], m[11],  // row 2, cols 1,2,3
			m[13], m[14], m[15]  // row 3, cols 1,2,3
		);

		// Minor M01 (exclude row 0, col 1)
		double m01 = det3x3(
			m[4], m[6], m[7],    // row 1, cols 0,2,3
			m[8], m[10], m[11],  // row 2, cols 0,2,3
			m[12], m[14], m[15]  // row 3, cols 0,2,3
		);

		// Minor M02 (exclude row 0, col 2)
		double m02 = det3x3(
			m[4], m[5], m[7],    // row 1, cols 0,1,3
			m[8], m[9], m[11],   // row 2, cols 0,1,3
			m[12], m[13], m[15]  // row 3, cols 0,1,3
		);

		// Minor M03 (exclude row 0, col 3)
		double m03 = det3x3(
			m[4], m[5], m[6],    // row 1, cols 0,1,2
			m[8], m[9], m[10],   // row 2, cols 0,1,2
			m[12], m[13], m[14]  // row 3, cols 0,1,2
		);

		// Compute determinant with alternating signs
		return m[0] * m00 - m[1] * m01 + m[2] * m02 - m[3] * m03;
	}

	/**
	 * Returns the factor by which this {@link TransformMatrix} scales lengths, the cube root of
	 * the magnitude of its {@link #determinant()}. This is exact for any combination of
	 * rotation, translation, reflection and uniform scale; for a transform that scales the axes
	 * differently it is the geometric mean of the factors.
	 *
	 * @return the scale factor
	 */
	public double scaleFactor() { return Math.cbrt(Math.abs(determinant())); }

	/**
	 * Helper method to compute 3x3 determinant.
	 */
	private double det3x3(double a00, double a01, double a02,
	                     double a10, double a11, double a12,
	                     double a20, double a21, double a22) {
		return a00 * (a11 * a22 - a12 * a21)
		     - a01 * (a10 * a22 - a12 * a20)
		     + a02 * (a10 * a21 - a11 * a20);
	}

	/**
	 * Computes the transpose of the matrix represented by this {@link TransformMatrix} and
	 * returns the result as a {@link TransformMatrix}. If this method is called after the
	 * last matrix modification, it will return a stored transposition.
	 */
	@Override
	public TransformMatrix transpose() {
		if (transposeMatrix == null) {
			transposeMatrix = new TransformMatrix(false, reshape(4, 4).transpose(), 0);
		}

		return transposeMatrix;
	}

	/**
	 * Computes the adjoint of the matrix represented by this {@link TransformMatrix},
	 * returning the result as a {@link TransformMatrix}.
	 */
	public TransformMatrix adjoint() {
		return (TransformMatrix) new TransformMatrixAdjoint((Producer) cp(this)).evaluate();
	}

	@Override
	public TransformMatrix clone() {
		// TODO  Improve performance, transfer inverse matrices, etc.
		return new TransformMatrix(getMatrix());
	}

	@Override
	public int getMemLength() { return 16; }

	/**
	 * Returns the 16 matrix values as a flat double array in row-major order.
	 *
	 * @return a 16-element array containing the matrix data
	 */
	@Override
	public double[] toArray() {
		return toArray(0, 16);
	}

	/**
	 * Returns a string representation of the data stored by this TransformMatrix object.
	 *
	 * @return a multi-line string with each row of the matrix on its own line
	 */
	@Override
	public String toString() {
		double[][] m = getMatrix();

		String data = "[ " + m[0][0] + ", " + m[0][1] + ", " + m[0][2] + ", " + m[0][3] + " ]\n" +
				"[ " + m[1][0] + ", " + m[1][1] + ", " + m[1][2] + ", " + m[1][3] + " ]\n" +
				"[ " + m[2][0] + ", " + m[2][1] + ", " + m[2][2] + ", " + m[2][3] + " ]\n" +
				"[ " + m[3][0] + ", " + m[3][1] + ", " + m[3][2] + ", " + m[3][3] + " ]";

		return data;
	}

	/**
	 * Creates a {@link PackedCollection} bank large enough to hold the specified number of
	 * TransformMatrix instances. Each element in the bank is a TransformMatrix view into
	 * the underlying flat storage.
	 *
	 * @param count the number of TransformMatrix slots to allocate
	 * @return a PackedCollection with shape (count, 16)
	 */
	public static PackedCollection bank(int count) {
		return new PackedCollection(new TraversalPolicy(count, 16), 1, delegateSpec ->
				new TransformMatrix(delegateSpec.getDelegate(), delegateSpec.getOffset()));
	}

	/**
	 * Returns a postprocessor function that wraps raw memory data as a TransformMatrix view.
	 * Used to convert output buffers into typed TransformMatrix instances after evaluation.
	 *
	 * @return a BiFunction mapping (MemoryData, offset) to a TransformMatrix
	 */
	public static BiFunction<MemoryData, Integer, TransformMatrix> postprocessor() {
		return (output, offset) -> new TransformMatrix(false, output, offset);
	}

	/**
	 * Generates a {@link TransformMatrix} that can be used to translate vectors using
	 * the specified translation coordinates.
	 *
	 * Use {@link TransformMatrixFeatures#translationMatrix(Producer)} instead.
	 */
	@Deprecated
	public static TransformMatrix createTranslationMatrix(double tx, double ty, double tz) {
		TransformMatrix translateTransform = new TransformMatrix();
		double[][] translate = translateTransform.getMatrix();
		
		translate[0][3] = tx;
		translate[1][3] = ty;
		translate[2][3] = tz;
		
		translateTransform.setMatrix(translate);
		return translateTransform;
	}

	/**
	 * Generates a {@link TransformMatrix} that can be used to translate vectors using the specified
	 * translation coordinates.
	 *
	 * @deprecated Use {@link TransformMatrixFeatures#translationMatrix(Producer)} instead.
	 */
	@Deprecated
	public static TransformMatrix createTranslationMatrix(Vector t) {
		return createTranslationMatrix(t.getX(), t.getY(), t.getZ());
	}

	/**
	 * Use {@link TransformMatrixFeatures#scaleMatrix(Producer)} instead.
	 */
	@Deprecated
	public static TransformMatrix createScaleMatrix(Vector s) {
		return createScaleMatrix(s.getX(), s.getY(), s.getZ());
	}

	/**
	 * Generates a {@link TransformMatrix} that can be used to scale vectors using the specified scaling
	 * coefficients.
	 *
	 * Use {@link TransformMatrixFeatures#scaleMatrix(Producer)} instead.
	 */
	@Deprecated
	public static TransformMatrix createScaleMatrix(double sx, double sy, double sz) {
		TransformMatrix scaleTransform = new TransformMatrix();
		
		double[][] scale = scaleTransform.getMatrix();
		
		scale[0][0] = sx;
		scale[1][1] = sy;
		scale[2][2] = sz;
		
		scaleTransform.setMatrix(scale);
		return scaleTransform;
	}
	
	/**
	 * Generates a TransformMatrix object that can be used to rotate vectors counterclockwise about
	 * the x axis. The angle measurement is in radians.
	 */
	public static TransformMatrix createRotateXMatrix(double angle) {
		TransformMatrix rotateTransform = new TransformMatrix();
		double[][] rotateX = rotateTransform.getMatrix();
		
		double cos = Math.cos(angle);
		double sin = Math.sin(angle);
		
		rotateX[1][1] = cos;
		rotateX[1][2] = -sin;
		rotateX[2][1] = sin;
		rotateX[2][2] = cos;
		
		rotateTransform.setMatrix(rotateX);
		return rotateTransform;
	}
	
	/**
	 * Generates a TransformMatrix object that can be used to rotate vectors counterclockwise about
	 * the y axis. The angle measurement is in radians.
	 */
	public static TransformMatrix createRotateYMatrix(double angle) {
		TransformMatrix rotateTransform = new TransformMatrix();
		double[][] rotateY = rotateTransform.getMatrix();
		
		double cos = Math.cos(angle);
		double sin = Math.sin(angle);
		
		rotateY[0][0] = cos;
		rotateY[0][2] = sin;
		rotateY[2][0] = -sin;
		rotateY[2][2] = cos;
		
		rotateTransform.setMatrix(rotateY);
		return rotateTransform;
	}
	
	/**
	 * Generates a TransformMatrix object that can be used to rotate vectors counterclockwise about
	 * the z axis. The angle measurement is in radians.
	 */
	public static TransformMatrix createRotateZMatrix(double angle) {
		TransformMatrix rotateTransform = new TransformMatrix();
		double[][] rotateZ = rotateTransform.getMatrix();
		
		double cos = Math.cos(angle);
		double sin = Math.sin(angle);
		
		rotateZ[0][0] = cos;
		rotateZ[0][1] = -sin;
		rotateZ[1][0] = sin;
		rotateZ[1][1] = cos;
		
		rotateTransform.setMatrix(rotateZ);
		return rotateTransform;
	}

	/**
	 * Generates a TransformMatrix that rotates vectors counterclockwise around the specified
	 * arbitrary axis by the given angle (in radians), using the Rodrigues rotation formula.
	 *
	 * @param angle the rotation angle in radians
	 * @param v     the rotation axis (will be normalized internally)
	 * @return a TransformMatrix representing the rotation
	 */
	public static TransformMatrix createRotateMatrix(double angle, Vector v) {
		v = v.clone();
		v.normalize();

		TransformMatrix rotateTransform = new TransformMatrix();
		double[][] rotate = rotateTransform.getMatrix();
		double c = Math.cos(angle);
		double ci = 1.0 - c;
		double s = Math.sin(angle);

		rotate[0][0] = v.getX() * v.getX() * ci + c;
		rotate[0][1] = v.getX() * v.getY() * ci - v.getZ() * s;
		rotate[0][2] = v.getX() * v.getZ() * ci + v.getY() * s;
		rotate[0][3] = 0.0;

		rotate[1][0] = v.getY() * v.getX() * ci + v.getZ() * s;
		rotate[1][1] = v.getY() * v.getY() * ci + c;
		rotate[1][2] = v.getY() * v.getZ() * ci - v.getX() * s;
		rotate[1][3] = 0.0;

		rotate[2][0] = v.getX() * v.getZ() * ci - v.getY() * s;
		rotate[2][1] = v.getY() * v.getZ() * ci + v.getX() * s;
		rotate[2][2] = v.getZ() * v.getZ() * ci + c;
		rotate[2][3] = 0.0;

		rotate[3][0] = 0.0;
		rotate[3][1] = 0.0;
		rotate[3][2] = 0.0;
		rotate[3][3] = 1.0;

		rotateTransform.setMatrix(rotate);
		return rotateTransform;
	}
}
