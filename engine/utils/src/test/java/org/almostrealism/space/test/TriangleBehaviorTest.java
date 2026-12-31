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

package org.almostrealism.space.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.geometry.BoundingSolid;
import org.almostrealism.geometry.Intersection;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.space.AbstractSurface;
import org.almostrealism.space.DefaultVertexData;
import org.almostrealism.space.SurfaceGroup;
import org.almostrealism.space.Triangle;
import org.almostrealism.space.Vertex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Behavioral tests for {@link Triangle}, covering vertex storage, flag accessors,
 * texture coordinates, particle vertices, and the vertex-data backed constructor.
 */
public class TriangleBehaviorTest extends TestSuiteBase {

	/** The vertices supplied to the constructor are returned in order. */
	@Test(timeout = 30000)
	public void verticesRoundTrip() {
		Vector a = new Vector(0.0, 0.0, 0.0);
		Vector b = new Vector(1.0, 0.0, 0.0);
		Vector c = new Vector(0.0, 1.0, 0.0);
		Triangle t = new Triangle(a, b, c);

		Vector[] v = t.getVertices();
		Assert.assertEquals(3, v.length);
		Assert.assertSame(a, v[0]);
		Assert.assertSame(b, v[1]);
		Assert.assertSame(c, v[2]);
	}

	/**
	 * The distance to a triangle is the one to its plane over its interior, and the one to the
	 * nearest edge or vertex elsewhere, for the triangle (0, 0, 0), (2, 0, 0), (0, 2, 0).
	 */
	@Test(timeout = 60000)
	public void distanceToNearestPoint() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(2.0, 0.0, 0.0), new Vector(0.0, 2.0, 0.0));

		assertDistance(0.0, t, 0.5, 0.5, 0.0);
		assertDistance(3.0, t, 0.5, 0.5, -3.0);
		assertDistance(5.0, t, 1.0, -3.0, 4.0);
		assertDistance(5.0, t, 5.0, 0.0, 4.0);
		assertDistance(Math.sqrt(2.0), t, 2.0, 2.0, 0.0);
	}

	/** The distance to a triangle is measured in the space its transform places it in. */
	@Test(timeout = 60000)
	public void distanceUsesTransform() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(0.0, 1.0, 0.0));
		t.setLocation(new Vector(0.0, 0.0, 5.0));
		t.setSize(2.0);
		assertDistance(4.0, t, 0.5, 0.5, 1.0);
	}

	/** The distance to a triangle whose vertices are on one line is the one to that line. */
	@Test(timeout = 60000)
	public void distanceToDegenerateTriangle() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(2.0, 0.0, 0.0));
		assertDistance(3.0, t, 1.5, 3.0, 0.0);
	}

	/**
	 * Asserts the distance from a point to a triangle.
	 *
	 * @param expected  the expected distance
	 * @param t         the triangle
	 * @param x         the X coordinate of the point
	 * @param y         the Y coordinate of the point
	 * @param z         the Z coordinate of the point
	 */
	private void assertDistance(double expected, Triangle t, double x, double y, double z) {
		Assert.assertEquals(expected, t.distanceTo(vector(x, y, z)).evaluate().toDouble(0), 1e-5);
	}

	/**
	 * The normal of a rotated and scaled triangle is perpendicular to the triangle where its
	 * transform places it, whether the triangle carries the transform itself, is smooth, or is
	 * in a group that carries it: the unit vector along the cross product of the moved edges.
	 */
	@Test(timeout = 60000)
	public void normalFollowsRotation() {
		Vertex[] v = { new Vertex(new Vector(0.0, 0.0, 0.0)),
				new Vertex(new Vector(1.0, 0.0, 0.5)), new Vertex(new Vector(0.0, 1.0, 0.0)) };
		Triangle flat = new Triangle(v[0], v[1], v[2]);
		Triangle smooth = new Triangle(v[0], v[1], v[2]);
		smooth.setSmooth(true);

		Vector n = new Vector(flat.triangleData().evaluate(), 9);
		for (Vertex vertex : v) vertex.setNormal(new Vector(n.getX(), n.getY(), n.getZ()));

		SurfaceGroup<Triangle> group = new SurfaceGroup<>();
		group.addSurface(new Triangle(v[0], v[1], v[2]));

		for (AbstractSurface s : new AbstractSurface[] { flat, smooth, group }) {
			s.setRotationCoefficients(0.4, -0.7, 1.1);
			s.setSize(2.0);
			s.calculateTransform();

			TransformMatrix m = s.getTransform(true);
			double[] a = m.transform(1.0, 0.0, 0.5, TransformMatrix.TRANSFORM_AS_OFFSET);
			double[] b = m.transform(0.0, 1.0, 0.0, TransformMatrix.TRANSFORM_AS_OFFSET);
			double[] expected = { a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2],
					a[0] * b[1] - a[1] * b[0] };
			double size = Math.sqrt(expected[0] * expected[0]
					+ expected[1] * expected[1] + expected[2] * expected[2]);

			double[] point = m.transform(0.2, 0.2, 0.1, TransformMatrix.TRANSFORM_AS_LOCATION);
			PackedCollection normal = normalize(s.getNormalAt(vector(point))).evaluate();
			for (int i = 0; i < 3; i++) {
				Assert.assertEquals(expected[i] / size, normal.toDouble(i), 1e-4);
			}
		}
	}

	/**
	 * The precomputed data describes the positions the vertices had when they were set, even
	 * when it is first read after a vertex has moved; its third row is the first vertex.
	 */
	@Test(timeout = 30000)
	public void dataKeepsPositionsGiven() {
		Vector a = new Vector(1.0, 2.0, 3.0);
		Triangle t = new Triangle(a, new Vector(2.0, 2.0, 3.0), new Vector(1.0, 3.0, 3.0));
		a.setX(9.0);
		Assert.assertEquals(1.0, t.triangleData().evaluate().toDouble(6), 1e-6);

		t.setVertices(a, new Vector(2.0, 2.0, 3.0), new Vector(1.0, 3.0, 3.0));
		Assert.assertEquals(9.0, t.triangleData().evaluate().toDouble(6), 1e-6);
	}

	/** getParticleVertices reports each vertex as an x/y/z triple. */
	@Test(timeout = 30000)
	public void particleVertices() {
		Triangle t = new Triangle(new Vector(1.0, 2.0, 3.0),
				new Vector(4.0, 5.0, 6.0), new Vector(7.0, 8.0, 9.0));

		double[][] pv = t.getParticleVertices();
		Assert.assertArrayEquals(new double[] {1.0, 2.0, 3.0}, pv[0], 1e-12);
		Assert.assertArrayEquals(new double[] {4.0, 5.0, 6.0}, pv[1], 1e-12);
		Assert.assertArrayEquals(new double[] {7.0, 8.0, 9.0}, pv[2], 1e-12);
	}

	/** Without a vertex-data provider, texture coordinates default to zero. */
	@Test(timeout = 30000)
	public void textureCoordinatesDefaultZero() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(0.0, 1.0, 0.0));

		float[][] tc = t.getTextureCoordinates();
		Assert.assertEquals(3, tc.length);
		for (float[] uv : tc) {
			Assert.assertEquals(0f, uv[0], 1e-6f);
			Assert.assertEquals(0f, uv[1], 1e-6f);
		}
	}

	/** The smooth, interpolate-color, and use-transform flags round-trip. */
	@Test(timeout = 30000)
	public void flagAccessors() {
		Triangle t = new Triangle();

		Assert.assertTrue(t.getUseTransform());
		t.setUseTransform(false);
		Assert.assertFalse(t.getUseTransform());

		Assert.assertFalse(t.getSmooth());
		t.setSmooth(true);
		Assert.assertTrue(t.getSmooth());

		Assert.assertFalse(t.getInterpolateVertexColor());
		t.setInterpolateVertexColor(true);
		Assert.assertTrue(t.getInterpolateVertexColor());
	}

	/** The point data bank contains the three vertex positions. */
	@Test(timeout = 30000)
	public void pointDataContainsVertices() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(2.0, 0.0, 0.0), new Vector(0.0, 3.0, 0.0));

		PackedCollection points = t.getPointData();
		Assert.assertEquals(9, points.getMemLength());
		Assert.assertEquals(2.0, points.toDouble(3), 1e-9);
		Assert.assertEquals(3.0, points.toDouble(7), 1e-9);
	}

	/** setVertices recomputes the precomputed 4x3 intersection data. */
	@Test(timeout = 30000)
	public void setVerticesUpdatesData() {
		Triangle t = new Triangle();
		PackedCollection before = t.triangleData().evaluate();
		Assert.assertNotNull(before);
		Assert.assertEquals(0.0, before.toDouble(0), 1e-9);

		t.setVertices(new Vector(0.0, 0.0, 0.0), new Vector(1.0, 0.0, 0.0), new Vector(0.0, 1.0, 0.0));
		PackedCollection after = t.triangleData().evaluate();
		Assert.assertNotNull(after);
		// setVertices replaces the data, producing a distinct backing collection.
		Assert.assertNotSame(before, after);
		Assert.assertEquals(1.0, after.toDouble(0), 1e-9);
		// 4 rows x 3 columns of precomputed triangle data.
		Assert.assertEquals(12, after.getMemLength());
	}

	/** toString reports the three vertices. */
	@Test(timeout = 30000)
	public void toStringReportsVertices() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(0.0, 1.0, 0.0));
		String s = t.toString();
		Assert.assertTrue(s.startsWith("Triangle:"));
	}

	/** A triangle backed by vertex data reads positions from the provider. */
	@Test(timeout = 30000)
	public void vertexDataConstructor() {
		DefaultVertexData data = new DefaultVertexData(3, 1);
		data.getVertices().set(0, new Vector(0.0, 0.0, 0.0));
		data.getVertices().set(1, new Vector(5.0, 0.0, 0.0));
		data.getVertices().set(2, new Vector(0.0, 7.0, 0.0));
		data.setTriangle(0, 0, 1, 2);

		Triangle t = new Triangle(0, 1, 2, new RGB(1.0, 1.0, 1.0), data);
		Vector[] v = t.getVertices();
		Assert.assertEquals(5.0, v[1].getX(), 1e-9);
		Assert.assertEquals(7.0, v[2].getY(), 1e-9);

		double[][] pv = t.getParticleVertices();
		Assert.assertEquals(5.0, pv[1][0], 1e-9);
		Assert.assertEquals(7.0, pv[2][1], 1e-9);
	}

	/** getValueAt returns the triangle's flat color when vertex-color interpolation is off. */
	@Test(timeout = 30000)
	public void valueAtReturnsFlatColor() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(0.0, 1.0, 0.0), new RGB(0.2, 0.4, 0.6));
		t.setUseTransform(false);

		PackedCollection c = t.getValueAt(vector(0.25, 0.25, 0.0)).get().evaluate();
		Assert.assertEquals(0.2, c.toDouble(0), 1e-6);
		Assert.assertEquals(0.4, c.toDouble(1), 1e-6);
		Assert.assertEquals(0.6, c.toDouble(2), 1e-6);
	}

	/**
	 * When vertex-color interpolation is on and all three vertices share the same color, the
	 * interpolated color must equal that shared color at every point of the triangle: the
	 * barycentric weights sum to one, so a convex combination of identical colors reproduces
	 * the color exactly. A mesh-backed triangle (one carrying {@link org.almostrealism.space.Mesh.VertexData})
	 * must behave identically to a {@link org.almostrealism.space.Vertex}-backed one here.
	 */
	@Test(timeout = 30000)
	public void valueAtInterpolatesVertexColorFromVertexData() {
		DefaultVertexData data = new DefaultVertexData(3, 1);
		data.getVertices().set(0, new Vector(0.0, 0.0, 1.0));
		data.getVertices().set(1, new Vector(1.0, 0.0, 1.0));
		data.getVertices().set(2, new Vector(0.0, 1.0, 1.0));
		data.getColors().set(0, new RGB(0.3, 0.3, 0.3));
		data.getColors().set(1, new RGB(0.3, 0.3, 0.3));
		data.getColors().set(2, new RGB(0.3, 0.3, 0.3));
		data.setTriangle(0, 0, 1, 2);

		Triangle t = new Triangle(0, 1, 2, new RGB(1.0, 1.0, 1.0), data);
		t.setInterpolateVertexColor(true);
		t.setUseTransform(false);

		PackedCollection c = t.getValueAt(vector(0.25, 0.25, 1.0)).get().evaluate();
		Assert.assertEquals(0.3, c.toDouble(0), 1e-6);
		Assert.assertEquals(0.3, c.toDouble(1), 1e-6);
		Assert.assertEquals(0.3, c.toDouble(2), 1e-6);
	}

	/**
	 * The barycentric weights of a vertex select that vertex alone, the weights of an interior
	 * point match its decomposition along the edges, and the result does not depend on where the
	 * triangle sits relative to the origin (here its plane passes through the origin).
	 */
	@Test(timeout = 30000)
	public void barycentricWeightsDecomposePointAlongEdges() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(2.0, 0.0, 0.0), new Vector(0.0, 2.0, 0.0));

		Assert.assertArrayEquals(new double[] {1.0, 0.0, 0.0},
				weightsAt(t, 0.0, 0.0, 0.0), 1e-9);
		Assert.assertArrayEquals(new double[] {0.0, 1.0, 0.0},
				weightsAt(t, 2.0, 0.0, 0.0), 1e-9);
		Assert.assertArrayEquals(new double[] {0.0, 0.0, 1.0},
				weightsAt(t, 0.0, 2.0, 0.0), 1e-9);
		Assert.assertArrayEquals(new double[] {0.5, 0.25, 0.25},
				weightsAt(t, 0.5, 0.5, 0.0), 1e-9);
		Assert.assertArrayEquals(new double[] {0.0, 0.5, 0.5},
				weightsAt(t, 1.0, 1.0, 0.0), 1e-9);

		Triangle shifted = new Triangle(new Vector(3.0, -1.0, 5.0),
				new Vector(3.0, 3.0, 5.0), new Vector(3.0, -1.0, 9.0));
		Assert.assertArrayEquals(new double[] {0.25, 0.5, 0.25},
				weightsAt(shifted, 3.0, 1.0, 6.0), 1e-9);
	}

	/**
	 * Evaluates the barycentric weights {@link Triangle#barycentricWeights(Producer)} reports
	 * for the given point.
	 *
	 * @param t  the triangle
	 * @param x  the x coordinate of the point
	 * @param y  the y coordinate of the point
	 * @param z  the z coordinate of the point
	 * @return the weights of the first, second and third vertex
	 */
	private double[] weightsAt(Triangle t, double x, double y, double z) {
		return t.barycentricWeights(vector(x, y, z)).evaluate().toArray();
	}

	/**
	 * A point off the plane of the triangle receives the weights of its projection onto the
	 * plane along the face normal, and a degenerate triangle whose vertices are collinear has
	 * no barycentric decomposition, so every weight is NaN.
	 */
	@Test(timeout = 30000)
	public void barycentricWeightsProjectOffPlanePointAndRejectDegenerateTriangle() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(2.0, 0.0, 0.0), new Vector(0.0, 2.0, 0.0));
		Assert.assertArrayEquals(new double[] {0.5, 0.25, 0.25},
				weightsAt(t, 0.5, 0.5, 3.0), 1e-9);
		Assert.assertArrayEquals(new double[] {0.0, 0.5, 0.5},
				weightsAt(t, 1.0, 1.0, -4.0), 1e-9);

		Triangle degenerate = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(2.0, 0.0, 0.0));
		double[] weights = weightsAt(degenerate, 0.5, 0.0, 0.0);
		Assert.assertEquals(3, weights.length);
		for (double weight : weights) {
			Assert.assertTrue("expected NaN but was " + weight, Double.isNaN(weight));
		}
	}

	/**
	 * Distinct vertex colors on a mesh-backed triangle blend by barycentric weight with the
	 * first, second and third mesh index weighted by the first, second and third barycentric
	 * coordinate: an interior point gets the matching blend and a vertex gets its own color.
	 */
	@Test(timeout = 30000)
	public void valueAtWeightsDistinctMeshVertexColors() {
		DefaultVertexData data = new DefaultVertexData(3, 1);
		data.getVertices().set(0, new Vector(0.0, 0.0, 0.0));
		data.getVertices().set(1, new Vector(2.0, 0.0, 0.0));
		data.getVertices().set(2, new Vector(0.0, 2.0, 0.0));
		data.getColors().set(0, new RGB(1.0, 0.0, 0.0));
		data.getColors().set(1, new RGB(0.0, 1.0, 0.0));
		data.getColors().set(2, new RGB(0.0, 0.0, 1.0));
		data.setTriangle(0, 0, 1, 2);

		Triangle t = new Triangle(0, 1, 2, new RGB(1.0, 1.0, 1.0), data);
		t.setInterpolateVertexColor(true);
		t.setUseTransform(false);

		assertColor(t, vector(0.5, 0.5, 0.0), 0.5, 0.25, 0.25);
		assertColor(t, vector(1.0, 0.0, 0.0), 0.5, 0.5, 0.0);
		assertColor(t, vector(2.0, 0.0, 0.0), 0.0, 1.0, 0.0);
	}

	/**
	 * Distinct colors on {@link Vertex}-backed vertices blend by the same barycentric weights as
	 * the mesh-backed case, for a triangle away from the origin.
	 */
	@Test(timeout = 30000)
	public void valueAtWeightsDistinctVertexColors() {
		Vertex a = new Vertex(new Vector(1.0, 1.0, 4.0));
		Vertex b = new Vertex(new Vector(3.0, 1.0, 4.0));
		Vertex c = new Vertex(new Vector(1.0, 3.0, 4.0));
		a.setColor(new RGB(1.0, 0.0, 0.0));
		b.setColor(new RGB(0.0, 1.0, 0.0));
		c.setColor(new RGB(0.0, 0.0, 1.0));

		Triangle t = new Triangle(a, b, c, new RGB(1.0, 1.0, 1.0));
		t.setInterpolateVertexColor(true);
		t.setUseTransform(false);

		assertColor(t, vector(1.5, 2.0, 4.0), 0.25, 0.25, 0.5);
	}

	/**
	 * A value producer built before a mesh vertex color changes reads the new color when it is
	 * evaluated, because the graph reads the vertex data storage rather than a copy taken at
	 * build time. {@link DefaultVertexData#getColor(int)} is likewise a view of that storage.
	 */
	@Test(timeout = 30000)
	public void valueAtReadsMeshVertexColorsAtEvaluation() {
		DefaultVertexData data = new DefaultVertexData(3, 1);
		data.getVertices().set(0, new Vector(0.0, 0.0, 0.0));
		data.getVertices().set(1, new Vector(2.0, 0.0, 0.0));
		data.getVertices().set(2, new Vector(0.0, 2.0, 0.0));
		data.getColors().set(0, new RGB(1.0, 0.0, 0.0));
		data.getColors().set(1, new RGB(0.0, 1.0, 0.0));
		data.getColors().set(2, new RGB(0.0, 0.0, 1.0));
		data.setTriangle(0, 0, 1, 2);

		Triangle t = new Triangle(0, 1, 2, new RGB(1.0, 1.0, 1.0), data);
		t.setInterpolateVertexColor(true);
		t.setUseTransform(false);

		RGB view = data.getColor(1);
		Producer<PackedCollection> value = t.getValueAt(vector(0.5, 0.5, 0.0));
		assertColor(value, 0.5, 0.25, 0.25);

		data.getColors().set(1, new RGB(0.0, 0.0, 1.0));
		Assert.assertEquals(0.0, view.getGreen(), 1e-6);
		Assert.assertEquals(1.0, view.getBlue(), 1e-6);
		assertColor(value, 0.5, 0.0, 0.5);
	}

	/**
	 * A value producer built before a {@link Vertex} color changes reads the new color when it
	 * is evaluated, and {@link Vertex#getColor()} returns the vertex's own storage.
	 */
	@Test(timeout = 30000)
	public void valueAtReadsVertexColorsAtEvaluation() {
		Vertex a = new Vertex(new Vector(1.0, 1.0, 4.0));
		Vertex b = new Vertex(new Vector(3.0, 1.0, 4.0));
		Vertex c = new Vertex(new Vector(1.0, 3.0, 4.0));
		a.setColor(new RGB(1.0, 0.0, 0.0));
		b.setColor(new RGB(0.0, 1.0, 0.0));
		c.setColor(new RGB(0.0, 0.0, 1.0));

		Triangle t = new Triangle(a, b, c, new RGB(1.0, 1.0, 1.0));
		t.setInterpolateVertexColor(true);
		t.setUseTransform(false);

		Assert.assertSame(c.getColor(), c.getColor());
		Producer<PackedCollection> value = t.getValueAt(vector(1.5, 2.0, 4.0));
		assertColor(value, 0.25, 0.25, 0.5);

		c.setColor(new RGB(1.0, 0.0, 0.0));
		assertColor(value, 0.75, 0.25, 0.0);
	}

	/**
	 * A smooth-normal producer built before a vertex normal changes reads the new normal when it
	 * is evaluated.
	 */
	@Test(timeout = 30000)
	public void smoothNormalReadsVertexNormalsAtEvaluation() {
		Vertex a = new Vertex(new Vector(0.0, 0.0, 0.0));
		Vertex b = new Vertex(new Vector(2.0, 0.0, 0.0));
		Vertex c = new Vertex(new Vector(0.0, 2.0, 0.0));
		a.setNormal(new Vector(0.0, 0.0, 1.0));
		b.setNormal(new Vector(1.0, 0.0, 0.0));
		c.setNormal(new Vector(0.0, 1.0, 0.0));

		Triangle t = new Triangle(a, b, c);
		t.setSmooth(true);
		t.setUseTransform(false);

		Producer<PackedCollection> normal = t.getNormalAt(vector(2.0, 0.0, 0.0));
		PackedCollection before = normal.get().evaluate();
		Assert.assertEquals(1.0, before.toDouble(0), 1e-6);
		Assert.assertEquals(0.0, before.toDouble(2), 1e-6);

		b.setNormal(new Vector(0.0, 0.0, 1.0));
		PackedCollection after = normal.get().evaluate();
		Assert.assertEquals(0.0, after.toDouble(0), 1e-6);
		Assert.assertEquals(0.0, after.toDouble(1), 1e-6);
		Assert.assertEquals(1.0, after.toDouble(2), 1e-6);
	}

	/**
	 * A smooth {@link Vertex}-backed triangle interpolates its vertex normals by barycentric
	 * weight and normalizes the result; at a vertex the normal is that vertex's normal.
	 */
	@Test(timeout = 30000)
	public void smoothNormalInterpolatesVertexNormals() {
		Vertex a = new Vertex(new Vector(0.0, 0.0, 0.0));
		Vertex b = new Vertex(new Vector(2.0, 0.0, 0.0));
		Vertex c = new Vertex(new Vector(0.0, 2.0, 0.0));
		a.setNormal(new Vector(0.0, 0.0, 1.0));
		b.setNormal(new Vector(1.0, 0.0, 0.0));
		c.setNormal(new Vector(0.0, 1.0, 0.0));

		Triangle t = new Triangle(a, b, c);
		t.setSmooth(true);
		t.setUseTransform(false);

		PackedCollection atB = t.getNormalAt(vector(2.0, 0.0, 0.0)).get().evaluate();
		Assert.assertEquals(1.0, atB.toDouble(0), 1e-6);
		Assert.assertEquals(0.0, atB.toDouble(1), 1e-6);
		Assert.assertEquals(0.0, atB.toDouble(2), 1e-6);

		double len = Math.sqrt(0.25 * 0.25 + 0.25 * 0.25 + 0.5 * 0.5);
		PackedCollection inside = t.getNormalAt(vector(0.5, 0.5, 0.0)).get().evaluate();
		Assert.assertEquals(0.25 / len, inside.toDouble(0), 1e-6);
		Assert.assertEquals(0.25 / len, inside.toDouble(1), 1e-6);
		Assert.assertEquals(0.5 / len, inside.toDouble(2), 1e-6);
	}

	/**
	 * With the transform in use, a world-space point is mapped into the local space of the
	 * vertices before the barycentric weights are computed, so a translated mesh-backed triangle
	 * blends its vertex colors exactly as the untranslated triangle does at the matching point.
	 */
	@Test(timeout = 30000)
	public void valueAtWeightsVertexColorsInLocalSpace() {
		DefaultVertexData data = new DefaultVertexData(3, 1);
		data.getVertices().set(0, new Vector(0.0, 0.0, 0.0));
		data.getVertices().set(1, new Vector(2.0, 0.0, 0.0));
		data.getVertices().set(2, new Vector(0.0, 2.0, 0.0));
		data.getColors().set(0, new RGB(1.0, 0.0, 0.0));
		data.getColors().set(1, new RGB(0.0, 1.0, 0.0));
		data.getColors().set(2, new RGB(0.0, 0.0, 1.0));
		data.setTriangle(0, 0, 1, 2);

		Triangle t = new Triangle(0, 1, 2, new RGB(1.0, 1.0, 1.0), data);
		t.setInterpolateVertexColor(true);
		t.setLocation(new Vector(10.0, 20.0, 30.0));
		Assert.assertTrue(t.getUseTransform());

		assertColor(t, vector(10.5, 20.5, 30.0), 0.5, 0.25, 0.25);
		assertColor(t, vector(12.0, 20.0, 30.0), 0.0, 1.0, 0.0);
	}

	/**
	 * With the transform in use, a scaled and translated mesh-backed triangle maps the world
	 * point through both the translation and the size before computing barycentric weights:
	 * with size two and location (10, 20, 30), the world point (11, 21, 30) is the local point
	 * (0.5, 0.5, 0) and the local vertex (2, 0, 0) appears at (14, 20, 30).
	 */
	@Test(timeout = 30000)
	public void valueAtWeightsVertexColorsInScaledLocalSpace() {
		DefaultVertexData data = new DefaultVertexData(3, 1);
		data.getVertices().set(0, new Vector(0.0, 0.0, 0.0));
		data.getVertices().set(1, new Vector(2.0, 0.0, 0.0));
		data.getVertices().set(2, new Vector(0.0, 2.0, 0.0));
		data.getColors().set(0, new RGB(1.0, 0.0, 0.0));
		data.getColors().set(1, new RGB(0.0, 1.0, 0.0));
		data.getColors().set(2, new RGB(0.0, 0.0, 1.0));
		data.setTriangle(0, 0, 1, 2);

		Triangle t = new Triangle(0, 1, 2, new RGB(1.0, 1.0, 1.0), data);
		t.setInterpolateVertexColor(true);
		t.setLocation(new Vector(10.0, 20.0, 30.0));
		t.setSize(2.0);
		Assert.assertTrue(t.getUseTransform());

		assertColor(t, vector(11.0, 21.0, 30.0), 0.5, 0.25, 0.25);
		assertColor(t, vector(14.0, 20.0, 30.0), 0.0, 1.0, 0.0);
		assertColor(t, vector(10.0, 24.0, 30.0), 0.0, 0.0, 1.0);
	}

	/**
	 * With the transform in use, a translated smooth triangle interpolates its vertex normals
	 * at the local position of the world-space point; translation leaves normals unchanged.
	 */
	@Test(timeout = 30000)
	public void smoothNormalInterpolatesInLocalSpace() {
		Vertex a = new Vertex(new Vector(0.0, 0.0, 0.0));
		Vertex b = new Vertex(new Vector(2.0, 0.0, 0.0));
		Vertex c = new Vertex(new Vector(0.0, 2.0, 0.0));
		a.setNormal(new Vector(0.0, 0.0, 1.0));
		b.setNormal(new Vector(1.0, 0.0, 0.0));
		c.setNormal(new Vector(0.0, 1.0, 0.0));

		Triangle t = new Triangle(a, b, c);
		t.setSmooth(true);
		t.setLocation(new Vector(-4.0, 7.0, 3.0));

		double len = Math.sqrt(0.25 * 0.25 + 0.25 * 0.25 + 0.5 * 0.5);
		PackedCollection inside = t.getNormalAt(vector(-3.5, 7.5, 3.0)).evaluate();
		Assert.assertEquals(0.25 / len, inside.toDouble(0), 1e-6);
		Assert.assertEquals(0.25 / len, inside.toDouble(1), 1e-6);
		Assert.assertEquals(0.5 / len, inside.toDouble(2), 1e-6);
	}

	/**
	 * The intersection point a transformed triangle reports is in world space. {@code intersectAt}
	 * inverse-transforms the ray only to compute the hit distance against the local vertex data, but
	 * the point it hands to the {@link Intersection} must come from the original world-space ray so
	 * that the shading path (which inverse-transforms the point itself in getColorAt/getValueAt) does
	 * not transform it a second time. A triangle translated to (10, 20, 30) struck by a downward ray
	 * at world (10.5, 20.5) is hit at world (10.5, 20.5, 30), not at the local point (0.5, 0.5, 0).
	 */
	@Test(timeout = 30000)
	public void intersectionPointIsWorldSpaceForTransformedTriangle() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(2.0, 0.0, 0.0), new Vector(0.0, 2.0, 0.0), new RGB(0.5, 0.5, 0.5));
		t.setLocation(new Vector(10.0, 20.0, 30.0));
		Assert.assertTrue(t.getUseTransform());

		Intersection hit = (Intersection) t.intersectAt(ray(10.5, 20.5, 40.0, 0.0, 0.0, -1.0));
		PackedCollection point = hit.getPoint().get().evaluate();
		Assert.assertEquals(10.5, point.toDouble(0), 1e-5);
		Assert.assertEquals(20.5, point.toDouble(1), 1e-5);
		Assert.assertEquals(30.0, point.toDouble(2), 1e-5);
	}

	/**
	 * Without the transform, the flat normal of a triangle is the unit normal stored in its
	 * data: for (0, 0, 0), (1, 0, 0.5), (0, 1, 0) that is the unit vector along (-0.5, 0, 1),
	 * the same at every point of the triangle.
	 */
	@Test(timeout = 30000)
	public void flatNormalWithoutTransformIsDataNormal() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.5), new Vector(0.0, 1.0, 0.0));
		t.setUseTransform(false);

		double len = Math.sqrt(0.25 + 1.0);
		for (Producer<PackedCollection> point : new Producer[] {
				vector(0.2, 0.2, 0.1), vector(0.0, 0.0, 0.0) }) {
			PackedCollection normal = t.getNormalAt(point).get().evaluate();
			Assert.assertEquals(-0.5 / len, normal.toDouble(0), 1e-5);
			Assert.assertEquals(0.0, normal.toDouble(1), 1e-5);
			Assert.assertEquals(1.0 / len, normal.toDouble(2), 1e-5);
		}
	}

	/**
	 * The distance of a ray's hit on a triangle is measured along the ray, in world space when
	 * the triangle is translated, and is -1 when the ray passes beside the triangle.
	 */
	@Test(timeout = 30000)
	public void intersectionDistance() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(2.0, 0.0, 0.0), new Vector(0.0, 2.0, 0.0), new RGB(0.5, 0.5, 0.5));
		t.setUseTransform(false);
		Assert.assertEquals(5.0, distance(t, ray(0.5, 0.5, 5.0, 0.0, 0.0, -1.0)), 1e-5);
		Assert.assertEquals(-1.0, distance(t, ray(1.5, 1.5, 5.0, 0.0, 0.0, -1.0)), 1e-5);

		Triangle moved = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(2.0, 0.0, 0.0), new Vector(0.0, 2.0, 0.0), new RGB(0.5, 0.5, 0.5));
		moved.setLocation(new Vector(10.0, 20.0, 30.0));
		Assert.assertEquals(10.0, distance(moved, ray(10.5, 20.5, 40.0, 0.0, 0.0, -1.0)), 1e-5);
		Assert.assertEquals(-1.0, distance(moved, ray(0.5, 0.5, 40.0, 0.0, 0.0, -1.0)), 1e-5);
	}

	/**
	 * Evaluates the distance at which a ray strikes a triangle.
	 *
	 * @param t    the triangle
	 * @param ray  the ray
	 * @return the distance along the ray, or -1 for a miss
	 */
	private double distance(Triangle t, Producer ray) {
		Intersection hit = (Intersection) t.intersectAt(ray);
		return hit.getDistance().get().evaluate().toDouble(0);
	}

	/**
	 * Asserts the color {@link Triangle#getValueAt} reports at the given point.
	 *
	 * @param t      the triangle to sample
	 * @param point  the point to sample at
	 * @param r      the expected red channel
	 * @param g      the expected green channel
	 * @param b      the expected blue channel
	 */
	private void assertColor(Triangle t, Producer<PackedCollection> point, double r, double g, double b) {
		assertColor(t.getValueAt(point), r, g, b);
	}

	/** Evaluates a color producer and asserts its three channels. */
	private void assertColor(Producer<PackedCollection> value, double r, double g, double b) {
		PackedCollection c = value.get().evaluate();
		Assert.assertEquals(r, c.toDouble(0), 1e-6);
		Assert.assertEquals(g, c.toDouble(1), 1e-6);
		Assert.assertEquals(b, c.toDouble(2), 1e-6);
	}

	/** A default triangle has all vertices at the origin and bounds to a zero-sized box. */
	@Test(timeout = 30000)
	public void boundingSolidDefaultTriangleIsZeroBox() {
		BoundingSolid bounds = new Triangle().calculateBoundingSolid();

		Assert.assertEquals(0.0, bounds.minX, 1e-9);
		Assert.assertEquals(0.0, bounds.maxX, 1e-9);
		Assert.assertEquals(0.0, bounds.minY, 1e-9);
		Assert.assertEquals(0.0, bounds.maxY, 1e-9);
		Assert.assertEquals(0.0, bounds.minZ, 1e-9);
		Assert.assertEquals(0.0, bounds.maxZ, 1e-9);
	}

	/** A triangle bounds to the axis-aligned box over its three vertices. */
	@Test(timeout = 30000)
	public void boundingSolidCoversVertices() {
		Triangle t = new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(2.0, 0.0, 0.0), new Vector(0.0, 3.0, 1.0));
		BoundingSolid bounds = t.calculateBoundingSolid();

		Assert.assertEquals(0.0, bounds.minX, 1e-9);
		Assert.assertEquals(2.0, bounds.maxX, 1e-9);
		Assert.assertEquals(0.0, bounds.minY, 1e-9);
		Assert.assertEquals(3.0, bounds.maxY, 1e-9);
		Assert.assertEquals(0.0, bounds.minZ, 1e-9);
		Assert.assertEquals(1.0, bounds.maxZ, 1e-9);
	}
}
