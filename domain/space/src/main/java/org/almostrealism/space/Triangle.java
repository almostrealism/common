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

package org.almostrealism.space;

import io.almostrealism.code.AdaptEvaluable;
import io.almostrealism.code.Constant;
import io.almostrealism.code.Operator;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.Provider;
import org.almostrealism.algebra.ParticleGroup;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.geometry.BoundingSolid;
import org.almostrealism.geometry.ContinuousField;
import org.almostrealism.geometry.Intersection;
import org.almostrealism.geometry.Ray;
import org.almostrealism.geometry.ShadableIntersection;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.graph.mesh.TriangleFeatures;
import org.almostrealism.graph.mesh.TriangleIntersectAt;
import org.almostrealism.hardware.Input;

/**
 * A {@link Triangle} represents a triangle in 3D space, serving as the fundamental
 * polygon primitive for mesh-based geometry in ray tracing and rendering.
 *
 * <p>Triangles can be constructed in two ways:
 * <ul>
 *   <li>Directly from three {@link Vector} vertices (standalone triangle)</li>
 *   <li>From vertex indices referencing a {@link Mesh.VertexData} provider (mesh triangle)</li>
 * </ul>
 *
 * <p>The class supports several rendering features:
 * <ul>
 *   <li><b>Smooth shading</b>: Interpolates vertex normals for Phong-style smooth surfaces</li>
 *   <li><b>Vertex color interpolation</b>: Blends colors across the triangle face</li>
 *   <li><b>Texture coordinates</b>: UV mapping for texture sampling</li>
 *   <li><b>Hardware acceleration</b>: Precomputed data structures for efficient ray intersection</li>
 * </ul>
 *
 * <p>The triangle stores precomputed data in a packed format for efficient ray-triangle
 * intersection using the Moller-Trumbore algorithm variant.
 *
 * @author Michael Murray
 * @see Mesh
 * @see Vertex
 * @see AbstractSurface
 */
public class Triangle extends AbstractSurface implements ParticleGroup, TriangleFeatures {

	/** Shared instance of {@link TriangleFeatures} for constructing triangle computation producers. */
	private static final TriangleFeatures triangleFeat = TriangleFeatures.getInstance();

	/** Shared vertex data provider when this triangle is part of a mesh. */
	private Mesh.VertexData vertexData;

	/** Index of the first vertex in the vertex data provider. */
	private int ind1;

	/** Index of the second vertex in the vertex data provider. */
	private int ind2;

	/** Index of the third vertex in the vertex data provider. */
	private int ind3;

	/** First vertex of the triangle. */
	private Vector p1;

	/** Second vertex of the triangle. */
	private Vector p2;

	/** Third vertex of the triangle. */
	private Vector p3;

	/** Smooth shading flag - when true, normals are interpolated across the triangle. */
	private boolean smooth;

	/** Vertex color interpolation flag - when true, colors are interpolated across the triangle. */
	private boolean intcolor;

	/** Transform usage flag - when true, transformations are applied during intersection. */
	private boolean useT = true;

	/** The vertex positions given to {@link #setVertices}, or null once {@link #data} is computed from them. */
	private PackedCollection corners;

	/** Precomputed triangle data for hardware-accelerated intersection, or null until it is used. */
	private PackedCollection data;

	/**
	 * Evaluable that computes precomputed triangle data from vertex positions.
	 * The output format is a 4x3 matrix containing edge vectors and face normal.
	 */
	public static final Evaluable<PackedCollection> dataProducer;

	/**
	 * Evaluable for computing ray-triangle intersections.
	 * Takes ray data and triangle data as inputs, returns intersection distance.
	 */
	public static final Evaluable<PackedCollection> intersectAt;

	static {
		// Note: Input shape is (3, 3) for a single triangle - 3 vertices with 3 components each
		// For batch processing with shape (N, 3, 3), use TriangleFeatures.triangle(Producer) directly
		CollectionProducer triangle =
				triangleFeat.triangle(Input.value(new TraversalPolicy(false, false, 3, 3), 0));
		dataProducer = triangle.get();

		intersectAt = TriangleIntersectAt.construct(Input.value(new TraversalPolicy(4, 3), 1),
				Input.value(new TraversalPolicy(false, false, 6), 0)).get();
	}

	/**
	 * Constructs a new {@link Triangle} with all vertices at the origin that is black.
	 */	
	public Triangle() {
		super(null, 1.0, new RGB(0.0, 0.0, 0.0), false);
		this.setVertices(new Vector(0.0, 0.0, 0.0), new Vector(0.0, 0.0, 0.0), new Vector(0.0, 0.0, 0.0));
	}
	
	/**
	 * Constructs a new {@link Triangle} with the specified vertices and black color.
	 *
	 * @param p1 the first vertex position
	 * @param p2 the second vertex position
	 * @param p3 the third vertex position
	 */
	public Triangle(Vector p1, Vector p2, Vector p3) {
		this.setVertices(p1, p2, p3);
	}
	
	/**
	 * Constructs a new {@link Triangle} with the specified vertices and color.
	 *
	 * @param p1    the first vertex position
	 * @param p2    the second vertex position
	 * @param p3    the third vertex position
	 * @param color the surface color of the triangle
	 */
	public Triangle(Vector p1, Vector p2, Vector p3, RGB color) {
		super(null, 1.0, color, false);
		this.setVertices(p1, p2, p3);
	}

	/**
	 * Constructs a new {@link Triangle} using vertex indices from a {@link Mesh.VertexData} provider.
	 *
	 * <p>This constructor is used when the triangle is part of a mesh and shares vertex data
	 * with other triangles. The actual vertex positions are looked up from the data provider.
	 *
	 * @param p1    the index of the first vertex in the data provider
	 * @param p2    the index of the second vertex in the data provider
	 * @param p3    the index of the third vertex in the data provider
	 * @param color the surface color of the triangle
	 * @param data  the vertex data provider containing position, color, and normal information
	 */
	public Triangle(int p1, int p2, int p3, RGB color, Mesh.VertexData data) {
		super(color, false);

		this.ind1 = p1;
		this.ind2 = p2;
		this.ind3 = p3;
		this.vertexData = data;

		this.loadVertexData();
	}
	
	/**
	 * Loads vertex positions from the vertex data provider.
	 */
	private void loadVertexData() {
		setVertices(vertexData.getPosition(ind1), vertexData.getPosition(ind2), vertexData.getPosition(ind3));
	}

	/**
	 * Returns the raw vertex positions as a packed collection.
	 *
	 * @return a bank of three vectors containing the vertex positions
	 */
	public PackedCollection getPointData() {
		PackedCollection points = Vector.bank(3);
		points.set(0, p1);
		points.set(1, p2);
		points.set(2, p3);
		return points;
	}

	/**
	 * Returns the precomputed triangle data used for hardware-accelerated intersection.
	 *
	 * <p>The data is a 4x3 matrix containing:
	 * <ul>
	 *   <li>Row 0: Edge vector (p2 - p1)</li>
	 *   <li>Row 1: Edge vector (p3 - p1)</li>
	 *   <li>Row 2: Origin offset data</li>
	 *   <li>Row 3: Face normal vector</li>
	 * </ul>
	 *
	 * <p>The data is computed the first time it is used after the vertices are set, so a
	 * triangle that is only traversed, bounded or read for its vertices runs no kernel.</p>
	 *
	 * @return the precomputed triangle data
	 */
	public synchronized PackedCollection getData() {
		if (data == null) {
			data = dataProducer.evaluate(corners.traverse(0)).reshape(shape(4, 3)).traverse(1);
			corners = null;
		}

		return data;
	}
	
	/**
	 * Sets the vertices of this triangle to the specified positions.
	 *
	 * <p>The Vector objects passed to this method are stored by the triangle,
	 * but subsequent changes to those Vector objects will NOT be reflected in
	 * intersection calculations. To update vertex positions, call this method again.
	 *
	 * <p>This method also discards the precomputed triangle data used for
	 * hardware-accelerated intersection, which {@link #getData()} computes again from the
	 * positions the vertices have now.
	 *
	 * @param p1 the first vertex position
	 * @param p2 the second vertex position
	 * @param p3 the third vertex position
	 */
	public synchronized void setVertices(Vector p1, Vector p2, Vector p3) {
		this.p1 = p1;
		this.p2 = p2;
		this.p3 = p3;

		this.corners = getPointData();
		this.data = null;
	}

	/**
	 * Sets the vertices of this triangle from an array.
	 *
	 * @param v an array of exactly three vectors
	 */
	public void setVertices(Vector[] v) {
		setVertices(v[0], v[1], v[2]);
	}

	/**
	 * Returns a {@link Mesh} holding this triangle, with the transform, color and
	 * porosity of this surface.
	 *
	 * @return a one-triangle mesh
	 */
	@Override
	public Mesh triangulate() {
		Mesh m = super.triangulate();
		Vector[] v = getVertices();
		m.addTriangle(m.addVector(v[0]), m.addVector(v[1]), m.addVector(v[2]));
		return m;
	}

	/**
	 * Returns the vertices of this triangle as an array of three vectors.
	 *
	 * <p>If this triangle uses a {@link Mesh.VertexData} provider, the positions
	 * are retrieved from the provider. Otherwise, the stored vertex positions are returned.
	 *
	 * @return an array containing the three vertex positions
	 */
	public Vector[] getVertices() {
		if (this.vertexData == null) {
			return new Vector[] {this.p1, this.p2, this.p3};
		} else {
			return new Vector[] {new Vector(this.vertexData.getX(ind1),
									this.vertexData.getY(ind1),
									this.vertexData.getZ(ind1)),
								new Vector(this.vertexData.getX(ind2),
									this.vertexData.getY(ind2),
									this.vertexData.getZ(ind2)),
								new Vector(this.vertexData.getX(ind3),
									this.vertexData.getY(ind3),
									this.vertexData.getZ(ind3))};
		}
	}
	
	/**
	 * Returns the texture coordinates for all three vertices.
	 *
	 * <p>If no vertex data provider is configured, returns zero coordinates for all vertices.
	 *
	 * @return a 3x2 array of texture coordinates (u, v) for each vertex
	 */
	public float[][] getTextureCoordinates() {
		if (vertexData == null) {
			return new float[][] {
					{0f, 0f},
					{0f, 0f},
					{0f, 0f}
			};
		}

		return new float[][] {
				{(float) vertexData.getTextureU(ind1), (float) vertexData.getTextureV(ind1)},
				{(float) vertexData.getTextureU(ind2), (float) vertexData.getTextureV(ind2)},
				{(float) vertexData.getTextureU(ind3), (float) vertexData.getTextureV(ind3)}
		};
	}
	
	/**
	 * Sets whether the intersection methods will apply the transformations stored by this Triangle.
	 *
	 * @param use  If set to true, the intersection methods will apply the transformations stored by this
	 *             Triangle object. Otherwise, transformation will not be used. Setting to false is useful
	 *             if the Triangle vertices are absolute coordinates and/or if the Triangle is part of a Mesh
	 *             and the Mesh will apply all needed transformation.
	 */
	public void setUseTransform(boolean use) { this.useT = use; }

	/**
	 * Returns {@code true} if the intersection methods will apply the transformations stored by this Triangle.
	 *
	 * @return  True if the intersection methods will apply the transformations stored by this
	 *          Triangle object, false otherwise.
	 */
	public boolean getUseTransform() { return this.useT; }
	
	/**
	 * Controls if vertex colors will be used and color will be interpolated across the triangle.
	 * 
	 * @param vcolor  If true, color will be interpolated across the triangle based on vertex colors
	 *                and then mixed with the color of the triangle. If false, the color of the triangle
	 *                will be used all across the surface.
	 */
	public void setInterpolateVertexColor(boolean vcolor) { this.intcolor = vcolor; }
	
	/**
	 * Returns {@code true} if color will be interpolated across the triangle based on vertex colors.
	 *
	 * @return  True if color will be interpolated across the triangle based on vertex colors
	 *          and then mixed with the color of the triangle. False if the color of the triangle
	 *          will be used all across the surface.
	 */
	public boolean getInterpolateVertexColor() { return this.intcolor; }
	
	/**
	 * Sets the smooth flag which indicates if normal vectors should be interpolated.
	 * 
	 * @param s  Value to use.
	 */
	public void setSmooth(boolean s) { this.smooth = s; }
	
	/**
	 * Returns the smooth flag which indicates if normal vectors should be interpolated.
	 *
	 * @return  The smooth flag which indicates if normal vectors should be interpolated.
	 */
	public boolean getSmooth() { return this.smooth; }
	
	/**
	 * @see  ParticleGroup#getParticleVertices()
	 */
	@Override
	public double[][] getParticleVertices() {
		if (this.vertexData == null) {
		    return new double[][] {{this.p1.getX(), this.p1.getY(), this.p1.getZ()},
		            				{this.p2.getX(), this.p2.getY(), this.p2.getZ()},
		            				{this.p3.getX(), this.p3.getY(), this.p3.getZ()}};
		} else {
			return new double[][] {{this.vertexData.getX(ind1),
									this.vertexData.getY(ind1),
									this.vertexData.getZ(ind1)},
								{this.vertexData.getX(ind2),
									this.vertexData.getY(ind2),
									this.vertexData.getZ(ind2)},
								{this.vertexData.getX(ind3),
									this.vertexData.getY(ind3),
									this.vertexData.getZ(ind3)}};
		}
	}

	/**
	 * Returns a producer of the barycentric weights of a point with respect to this triangle,
	 * computed by {@link TriangleFeatures#barycentricWeights(Producer, Producer)} over the
	 * precomputed triangle data. The weights compile into the kernel of whatever consumes them.
	 *
	 * @param point  a {@code (3)} point in the local space of this triangle
	 * @return a {@code (3)} producer of the weights of the first, second and third vertex
	 */
	public CollectionProducer barycentricWeights(Producer<PackedCollection> point) {
		return barycentricWeights(cp(getData()), point);
	}

	/**
	 * Returns the distance from a point to the nearest point of this triangle, computed by
	 * {@link TriangleFeatures#distanceToTriangle(Producer, Producer)} over the precomputed
	 * triangle data.
	 *
	 * @param point  the point, in world space when the transform of this triangle is in use
	 *               and otherwise in the space of its vertices
	 * @return a producer for the distance
	 */
	@Override
	public Producer<PackedCollection> distanceTo(Producer<PackedCollection> point) {
		CollectionProducer distance = distanceToTriangle(cp(getData()), toLocal(point, useT));
		return useT ? toWorldDistance(distance) : distance;
	}

	/**
	 * Returns the surface color at the given point, which is expected in world space and is
	 * inverse-transformed to the triangle's local space before the barycentric weights are
	 * computed. When vertex-color interpolation is enabled the three vertex colors are blended by
	 * those weights and modulated by the base color; otherwise the base color is returned. A base
	 * color whose length is below {@code 100 * Intersection.e} yields black.
	 *
	 * <p>The whole computation, including the blend and the threshold, is a single
	 * {@link CollectionProducer} graph. The graph reads the vertex colors from their storage
	 * ({@link Vertex#getColor()} or {@link Mesh.VertexData#getColor(int)}), so a color changed
	 * after the producer is built is reflected when it is evaluated. Replacing the vertices with
	 * {@link #setVertices(Vector, Vector, Vector)} replaces the triangle data and the vertex
	 * objects themselves, so, as with {@link #intersectAt}, producers must be rebuilt after it.</p>
	 */
	@Override
	public Producer<PackedCollection> getValueAt(Producer<PackedCollection> point) {
		Producer<PackedCollection> base = getColorAt(point, useT);
		Producer<PackedCollection> color = base;

		if (intcolor) {
			CollectionProducer weights = barycentricWeights(toLocal(point, useT));
			CollectionProducer blend;

			if (vertexData == null) {
				blend = barycentricBlend(weights, cp(((Vertex) p1).getColor()),
						cp(((Vertex) p2).getColor()), cp(((Vertex) p3).getColor()));
			} else {
				blend = barycentricBlend(weights, cp(vertexData.getColor(ind1)),
						cp(vertexData.getColor(ind2)), cp(vertexData.getColor(ind3)));
			}

			color = multiply(blend, base);
		}

		return greaterThan(length(base), c(Intersection.e * 100), color,
				vector(0.0, 0.0, 0.0), true);
	}

	/**
	 * Returns a producer of the unit vector normal to this triangle at the given world-space
	 * point. For a smooth triangle the vertex normals are blended by the barycentric weights of
	 * the point in local space; otherwise the face normal is used. Either way the normal is
	 * mapped back to world space by the transform when it is in use.
	 *
	 * <p>The vertex normals are read from each {@link Vertex}'s own storage, so a normal changed
	 * with {@link Vertex#setNormal(Vector)} after the producer is built is reflected when it is
	 * evaluated. Producers must be rebuilt after {@link #setVertices(Vector, Vector, Vector)}.</p>
	 */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> p) {
		if (smooth && vertexData == null) {
			Producer<PackedCollection> n = barycentricBlend(barycentricWeights(toLocal(p, useT)),
					cp(((Vertex) p1).getNormal()), cp(((Vertex) p2).getNormal()),
					cp(((Vertex) p3).getNormal()));

			if (useT && getTransform(true) != null) {
				n = getTransform(true).transform(n, TransformMatrix.TRANSFORM_AS_NORMAL);
			}

			return normalize(n);
		} else {
			if (useT && getTransform(true) != null) {
				return normalize(getTransform(true).transform(
						v(new Vector(getData().get(3), 0)),
						TransformMatrix.TRANSFORM_AS_NORMAL));
			} else {
				return vector(c(getData().get(3).clone()));
			}
		}
	}
	
	/**
	 * Returns a {@link ShadableIntersection} representing the points along the specified
	 * {@link Ray} that intersection between the ray and the triangle represented by this
	 * {@link Triangle} occurs.
	 *
	 * <p>When the transform is in use the ray is inverse-transformed into the triangle's local
	 * space to compute the intersection distance against the local vertex data, but the original
	 * world-space ray is handed to the {@link ShadableIntersection}. The resulting hit point is
	 * therefore in world space, matching the contract of {@link AbstractSurface#getColorAt} and
	 * {@link #getValueAt} (which inverse-transform the incoming point themselves) rather than
	 * being left in local space and transformed a second time during shading.</p>
	 */
	@Override
	public ContinuousField intersectAt(Producer ray) {
		TransformMatrix t = getTransform(true);
		boolean ut = useT && t != null;
		Producer<Ray> local = ray;
		if (ut) local = (Producer) t.getInverse().transform(ray);

		Evaluable<Ray> er = local.get();
		PackedCollection triangle = getData().traverse(0);
		return new ShadableIntersection(this, ray, func(shape(1),
				args ->
						new AdaptEvaluable<>(intersectAt, er, new Provider<>(triangle)).evaluate(args)));
	}

	@Override
	public Operator<PackedCollection> get() {
		return null;
	}

	@Override
	public Operator<PackedCollection> expect() {
		return new Constant<>(pack(0.0));
	}

	/**
	 * Returns a string representation of this triangle, showing the three vertex positions.
	 *
	 * @return a string in the form "Triangle: p1 p2 p3"
	 */
	@Override
	public String toString() {
		return "Triangle: " + this.p1 + " " + this.p2 + " " + this.p3;
	}

	@Override
	public BoundingSolid calculateBoundingSolid() {
		Vector[] v = getVertices();
		return BoundingSolid.of(v[0], v[1], v[2]);
	}
}
