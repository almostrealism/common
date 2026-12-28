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

import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.BoundingSolid;
import org.almostrealism.geometry.ContinuousField;
import org.almostrealism.space.DefaultVertexData;
import org.almostrealism.space.Mesh;
import org.almostrealism.space.Triangle;
import org.almostrealism.space.Vertex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Iterator;

/**
 * Behavioral tests for {@link Mesh}, covering vertex/triangle management, caching,
 * flag accessors, unsupported operations, and vertex-data backed iteration.
 */
public class MeshTest extends TestSuiteBase {

	/**
	 * Builds a single-triangle mesh from three vertices.
	 *
	 * @return the populated mesh
	 */
	private Mesh singleTriangle() {
		Mesh m = new Mesh();
		int a = m.addVector(new Vector(0.0, 0.0, 0.0));
		int b = m.addVector(new Vector(1.0, 0.0, 0.0));
		int c = m.addVector(new Vector(0.0, 1.0, 0.0));
		m.addTriangle(a, b, c);
		return m;
	}

	/** Adding vectors returns sequential indices and increases the node count. */
	@Test(timeout = 30000)
	public void addVectorReturnsSequentialIndices() {
		Mesh m = new Mesh();
		Assert.assertEquals(0, m.addVector(new Vector(0.0, 0.0, 0.0)));
		Assert.assertEquals(1, m.addVector(new Vector(1.0, 0.0, 0.0)));
		Assert.assertEquals(2, m.addVector(new Vector(0.0, 1.0, 0.0)));
		Assert.assertEquals(3, m.countNodes());
	}

	/** A valid triangle is added at index 0; a degenerate one (repeated index) is rejected. */
	@Test(timeout = 30000)
	public void addTriangleRejectsDegenerate() {
		Mesh m = new Mesh();
		m.addVector(new Vector(0.0, 0.0, 0.0));
		m.addVector(new Vector(1.0, 0.0, 0.0));
		m.addVector(new Vector(0.0, 1.0, 0.0));

		Assert.assertEquals(0, m.addTriangle(0, 1, 2));
		Assert.assertEquals(-1, m.addTriangle(1, 1, 2));
		Assert.assertEquals(-1, m.addTriangle(0, 2, 2));
		Assert.assertEquals(-1, m.addTriangle(2, 1, 2));
	}

	/**
	 * A mesh built from a position tensor takes one vertex per row and copies the positions,
	 * so changing or releasing the tensor afterwards does not move the mesh.
	 */
	@Test(timeout = 30000)
	public void positionTensorConstructorCopiesRows() {
		PackedCollection points = pack(0.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.0, 3.0, 1.0).reshape(3, 3);

		Mesh m = new Mesh(points, new int[][] {{0, 1, 2}});
		points.setMem(4, 9.0);
		points.setMem(7, 9.0);
		points.destroy();

		Vector[] v = m.getVectors();
		Assert.assertEquals(3, v.length);
		Assert.assertEquals(2.0, v[1].getX(), 1e-9);
		Assert.assertEquals(0.0, v[1].getY(), 1e-9);
		Assert.assertEquals(3.0, v[2].getY(), 1e-9);
		Assert.assertEquals(1.0, v[2].getZ(), 1e-9);
		Assert.assertArrayEquals(new int[] {0, 1, 2}, m.getTriangleData()[0]);
	}

	/**
	 * A position tensor with more rows than the smallest vertex bank is copied whole: all
	 * forty rows land in order, and a vector added afterwards, which must move the full bank to
	 * a larger one, takes index forty while every earlier vertex keeps its position.
	 */
	@Test(timeout = 30000)
	public void positionTensorLargerThanBankThenGrows() {
		int rows = 40;
		CollectionProducer index = integers(0, rows).reshape(rows, 1);
		PackedCollection points = vector(index, index.multiply(2.0), index.minus())
				.evaluate().reshape(rows, 3);

		Mesh m = new Mesh(points, new int[][] {{0, 1, 2}, {37, 38, 39}});
		points.destroy();

		Assert.assertEquals(rows, m.countNodes());
		Assert.assertEquals(rows, m.addVector(new Vector(7.0, 8.0, 9.0)));

		Vector[] v = m.getVectors();
		Assert.assertEquals(rows + 1, v.length);
		for (int i = 0; i < rows; i++) {
			Assert.assertEquals(i, v[i].getX(), 0.0);
			Assert.assertEquals(2.0 * i, v[i].getY(), 0.0);
			Assert.assertEquals(-i, v[i].getZ(), 0.0);
		}

		Assert.assertEquals(7.0, v[rows].getX(), 0.0);
		Assert.assertEquals(8.0, v[rows].getY(), 0.0);
		Assert.assertEquals(9.0, v[rows].getZ(), 0.0);
		Assert.assertArrayEquals(new int[] {37, 38, 39}, m.getTriangleData()[1]);
	}

	/** Triangle connectivity is retrievable as index triples. */
	@Test(timeout = 30000)
	public void triangleDataRoundTrip() {
		Mesh m = singleTriangle();
		int[][] data = m.getTriangleData();
		Assert.assertEquals(1, data.length);
		Assert.assertArrayEquals(new int[] {0, 1, 2}, data[0]);
	}

	/** Vertices are stored as Vertex objects and located by value. */
	@Test(timeout = 30000)
	public void indexOfAndGetIndex() {
		Mesh m = singleTriangle();
		Vertex[] v = m.getVectors();
		Assert.assertEquals(3, v.length);

		Vector query = new Vector(1.0, 0.0, 0.0);
		Assert.assertEquals(1, m.indexOf(query));
		Assert.assertEquals(-1, m.indexOf(new Vector(9.0, 9.0, 9.0)));
	}

	/** getTriangles builds one Triangle per connectivity entry. */
	@Test(timeout = 30000)
	public void getTrianglesReflectsConnectivity() {
		Mesh m = singleTriangle();
		Triangle[] t = m.getTriangles();
		Assert.assertEquals(1, t.length);

		// getTriangle caches: repeated retrieval yields the same instance.
		Triangle first = m.getTriangle(0);
		Assert.assertSame(first, m.getTriangle(0));
	}

	/** The smooth, back-face, and interpolate-color flags round-trip. */
	@Test(timeout = 30000)
	public void flagAccessors() {
		Mesh m = new Mesh();

		Assert.assertFalse(m.getSmooth());
		m.setSmooth(true);
		Assert.assertTrue(m.getSmooth());

		Assert.assertFalse(m.getRemoveBackFaces());
		m.setRemoveBackFaces(true);
		Assert.assertTrue(m.getRemoveBackFaces());

		Assert.assertFalse(m.getInterpolateColor());
		m.setInterpolateColor(true);
		Assert.assertTrue(m.getInterpolateColor());
	}

	/** triangulate returns the mesh itself. */
	@Test(timeout = 30000)
	public void triangulateReturnsSelf() {
		Mesh m = new Mesh();
		Assert.assertSame(m, m.triangulate());
	}

	/** encode returns the mesh itself when no source is set. */
	@Test(timeout = 30000)
	public void encodeReturnsSelfWithoutSource() {
		Mesh m = new Mesh();
		Assert.assertSame(m, m.encode());
	}

	/** getNormalAt(Vector) is intentionally not implemented and returns null. */
	@Test(timeout = 30000)
	public void normalAtVectorIsNull() {
		Mesh m = new Mesh();
		Assert.assertNull(m.getNormalAt(new Vector(0.0, 0.0, 0.0)));
	}

	/** A fresh mesh has no spatial vertex tree until one is built. */
	@Test(timeout = 30000)
	public void spatialVertexTreeInitiallyNull() {
		Mesh m = new Mesh();
		Assert.assertNull(m.getSpatialVertexTree());
	}

	/** addSurface is unsupported; use addVector/addTriangle. */
	@Test(timeout = 30000, expected = RuntimeException.class)
	public void addSurfaceUnsupported() {
		new Mesh().addSurface(new Triangle());
	}

	/** removeSurface is unsupported. */
	@Test(timeout = 30000, expected = RuntimeException.class)
	public void removeSurfaceUnsupported() {
		new Mesh().removeSurface(0);
	}

	/** getSurfaces is unsupported; use getTriangles. */
	@Test(timeout = 30000, expected = RuntimeException.class)
	public void getSurfacesUnsupported() {
		new Mesh().getSurfaces();
	}

	/** buildSpatialVertexTree is not yet implemented. */
	@Test(timeout = 30000, expected = UnsupportedOperationException.class)
	public void buildSpatialVertexTreeUnsupported() {
		new Mesh().buildSpatialVertexTree();
	}

	/** neighbors is not yet implemented. */
	@Test(timeout = 30000, expected = UnsupportedOperationException.class)
	public void neighborsUnsupported() {
		new Mesh().neighbors(new Vector(0.0, 0.0, 0.0));
	}

	/** An empty mesh bounds to a zero-sized box at the origin rather than throwing. */
	@Test(timeout = 30000)
	public void boundingSolidEmptyMeshIsZeroBox() {
		BoundingSolid bounds = new Mesh().calculateBoundingSolid();

		Assert.assertEquals(0.0, bounds.minX, 1e-9);
		Assert.assertEquals(0.0, bounds.maxX, 1e-9);
		Assert.assertEquals(0.0, bounds.minY, 1e-9);
		Assert.assertEquals(0.0, bounds.maxY, 1e-9);
		Assert.assertEquals(0.0, bounds.minZ, 1e-9);
		Assert.assertEquals(0.0, bounds.maxZ, 1e-9);
	}

	/** A mesh bounds to the axis-aligned box over all of its triangle vertices. */
	@Test(timeout = 30000)
	public void boundingSolidCoversAllVertices() {
		BoundingSolid bounds = singleTriangle().calculateBoundingSolid();

		Assert.assertEquals(0.0, bounds.minX, 1e-9);
		Assert.assertEquals(1.0, bounds.maxX, 1e-9);
		Assert.assertEquals(0.0, bounds.minY, 1e-9);
		Assert.assertEquals(1.0, bounds.maxY, 1e-9);
		Assert.assertEquals(0.0, bounds.minZ, 1e-9);
		Assert.assertEquals(0.0, bounds.maxZ, 1e-9);
	}

	/** setSurfaces is a no-op and does not disturb existing state. */
	@Test(timeout = 30000)
	public void setSurfacesIsNoOp() {
		Mesh m = singleTriangle();
		m.setSurfaces(new Triangle[] {new Triangle()});
		// The connectivity is unchanged by the no-op setter.
		Assert.assertEquals(1, m.getTriangleData().length);
	}

	/** A mesh backed by VertexData iterates triangles from the provider. */
	@Test(timeout = 30000)
	public void vertexDataBackedIteration() {
		DefaultVertexData data = new DefaultVertexData(3, 1);
		data.getVertices().set(0, new Vector(0.0, 0.0, 0.0));
		data.getVertices().set(1, new Vector(1.0, 0.0, 0.0));
		data.getVertices().set(2, new Vector(0.0, 1.0, 0.0));
		data.setTriangle(0, 0, 1, 2);

		Mesh m = new Mesh(data);
		Assert.assertSame(data, m.getVertexData());

		int count = 0;
		for (Triangle t : m.triangles()) {
			Assert.assertNotNull(t);
			count++;
		}
		Assert.assertEquals(1, count);
	}

	/** loadTree builds the BSP acceleration structure and marks the mesh tree-loaded. */
	@Test(timeout = 30000)
	public void treeLoading() {
		Mesh m = singleTriangle();
		Assert.assertFalse(m.isTreeLoaded());
		m.loadTree();
		Assert.assertTrue(m.isTreeLoaded());
	}

	/**
	 * Once the tree is loaded, intersectAt goes through the {@link org.almostrealism.space.SpacePartition}
	 * tree, which reaches the mesh's triangles through {@link Mesh#getSurface(int)}; a ray
	 * straight down onto the triangle must report the hit point on it.
	 */
	@Test(timeout = 30000)
	public void loadedTreeIntersectionFindsTriangle() {
		Mesh m = singleTriangle();
		m.loadTree();

		ContinuousField field = m.intersectAt(ray(0.2, 0.3, 5.0, 0.0, 0.0, -1.0));
		Assert.assertNotNull(field);

		PackedCollection hit = field.get(0).get().evaluate();
		Assert.assertEquals(0.2, hit.toDouble(0), 1e-5);
		Assert.assertEquals(0.3, hit.toDouble(1), 1e-5);
		Assert.assertEquals(0.0, hit.toDouble(2), 1e-5);
	}

	/** getSurface returns the Triangle at the requested index. */
	@Test(timeout = 30000)
	public void getSurfaceReturnsTriangle() {
		Mesh m = singleTriangle();
		Assert.assertTrue(m.getSurface(0) instanceof Triangle);
		Assert.assertEquals(0, m.getIndex(new Vector(0.0, 0.0, 0.0)));
	}

	/**
	 * The vertices are iterated in index order, and cannot be removed through the iterator, which
	 * would leave them out of step with the packed positions.
	 */
	@Test(timeout = 30000)
	public void iterateVectorsIsOrderedAndReadOnly() {
		Iterator<?> vertices = singleTriangle().iterateVectors();
		Assert.assertEquals(0.0, ((Vertex) vertices.next()).length(), 0.0);
		Assert.assertEquals(1.0, ((Vertex) vertices.next()).getX(), 0.0);
		Assert.assertThrows(UnsupportedOperationException.class, vertices::remove);
		Assert.assertEquals(1.0, ((Vertex) vertices.next()).getY(), 0.0);
		Assert.assertFalse(vertices.hasNext());
	}

	/** setVectors and setTriangleData replace the mesh contents. */
	@Test(timeout = 30000)
	public void setVectorsAndTriangleData() {
		Mesh m = new Mesh();
		m.setVectors(new Vertex[] {
				new Vertex(new Vector(0.0, 0.0, 0.0)),
				new Vertex(new Vector(1.0, 0.0, 0.0)),
				new Vertex(new Vector(0.0, 1.0, 0.0))
		});
		Assert.assertEquals(3, m.countNodes());

		m.setTriangleData(new int[][] {{0, 1, 2}});
		Assert.assertEquals(1, m.getTriangleData().length);
		Assert.assertArrayEquals(new int[] {0, 1, 2}, m.getTriangleData()[0]);
	}

	/** downsample flags triangles below the perimeter threshold for the given probability. */
	@Test(timeout = 30000)
	public void downsampleFlagsSmallTriangles() {
		Mesh m = singleTriangle();
		// A huge threshold with probability 1.0 always eliminates the single small triangle.
		int removed = m.downsample(1.0e9, 1.0);
		Assert.assertEquals(1, removed);

		// A zero probability never eliminates anything.
		Mesh m2 = singleTriangle();
		Assert.assertEquals(0, m2.downsample(1.0e9, 0.0));
	}

	/**
	 * downsample compares each triangle's own perimeter with the threshold: with three triangles
	 * whose perimeters are 3.4142, 6.8284 and 10.2426, a threshold between consecutive perimeters
	 * eliminates exactly the triangles below it.
	 */
	@Test(timeout = 30000)
	public void downsamplePerimeterThreshold() {
		double[] thresholds = {3.40, 3.42, 6.82, 6.84, 10.23, 10.25};
		int[] expected = {0, 1, 1, 2, 2, 3};

		for (int i = 0; i < thresholds.length; i++) {
			Assert.assertEquals("threshold " + thresholds[i], expected[i],
					threeRightTriangles().downsample(thresholds[i], 1.0));
		}
	}

	/**
	 * The triangles read together have the vertices of the connectivity, the same instances that
	 * are returned one at a time, and a triangle that was already cached is kept.
	 */
	@Test(timeout = 30000)
	public void trianglesReadTogetherMatchSingleReads() {
		Mesh m = threeRightTriangles();
		m.clearTriangleCache();
		Triangle cached = m.getTriangle(1);

		Triangle[] all = m.getTriangles();
		Assert.assertEquals(3, all.length);
		Assert.assertSame(cached, all[1]);

		for (int i = 0; i < all.length; i++) {
			Assert.assertSame(all[i], m.getTriangle(i));
			for (int j = 0; j < 3; j++) {
				Assert.assertSame(m.getVectors()[3 * i + j], all[i].getVertices()[j]);
			}
		}
	}


	/** A mesh over a vertex data provider returns the triangles of the provider. */
	@Test(timeout = 30000)
	public void trianglesOfVertexData() {
		DefaultVertexData data = new DefaultVertexData(4, 2);
		data.getVertices().set(1, new Vector(1.0, 0.0, 0.0));
		data.getVertices().set(2, new Vector(0.0, 1.0, 0.0));
		data.getVertices().set(3, new Vector(0.0, 0.0, 1.0));
		data.setTriangle(0, 0, 1, 2);
		data.setTriangle(1, 3, 2, 1);
		Assert.assertArrayEquals(new int[][] {{0, 1, 2}, {3, 2, 1}}, data.getTriangles());

		Mesh m = new Mesh(data);
		Triangle[] all = m.getTriangles();
		Assert.assertEquals(2, all.length);
		Assert.assertSame(all[1], m.getTriangle(1));
		Assert.assertEquals(1.0, all[1].getVertices()[0].getZ(), 1e-6);
	}

	/**
	 * Builds a mesh of three right triangles in different planes, with legs of length 1, 2
	 * and 3 and therefore perimeters of {@code k * (2 + sqrt(2))} for {@code k = 1, 2, 3}.
	 *
	 * @return the populated mesh
	 */
	private Mesh threeRightTriangles() {
		Mesh m = new Mesh();
		int a = m.addVector(new Vector(0.0, 0.0, 0.0));
		int b = m.addVector(new Vector(1.0, 0.0, 0.0));
		int c = m.addVector(new Vector(0.0, 1.0, 0.0));
		int d = m.addVector(new Vector(5.0, 5.0, 5.0));
		int e = m.addVector(new Vector(5.0, 5.0, 7.0));
		int f = m.addVector(new Vector(5.0, 7.0, 5.0));
		int g = m.addVector(new Vector(-1.0, 2.0, 0.5));
		int h = m.addVector(new Vector(2.0, 2.0, 0.5));
		int k = m.addVector(new Vector(-1.0, 2.0, 3.5));
		m.addTriangle(a, b, c);
		m.addTriangle(d, e, f);
		m.addTriangle(g, h, k);
		return m;
	}

	/** Extruding a face by an offset adds the three offset vertices and seven new triangles. */
	@Test(timeout = 30000)
	public void extrudeFaceByOffset() {
		Mesh m = singleTriangle();
		int last = m.extrudeFace(0, new Vector(0.5, -0.25, 2.0));

		Assert.assertEquals(7, last);
		Assert.assertEquals(6, m.countNodes());
		Assert.assertArrayEquals(new int[] {3, 4, 5}, m.getTriangleData()[last]);

		Vertex[] v = m.getVectors();
		assertEquals(new Vector(0.5, -0.25, 2.0), v[3]);
		assertEquals(new Vector(1.5, -0.25, 2.0), v[4]);
		assertEquals(new Vector(0.5, 0.75, 2.0), v[5]);
	}

	/**
	 * Extruding the face (0, 1, 2) of the unit right triangle by (0, 0, 1) creates the offset
	 * vertices a = 3, b = 4, c = 5 and closes a triangular prism. Each face edge (pi, pj) and its
	 * offset copy (ai, aj) bound a side quad, split into (pi, pj, ai) and (pj, aj, ai):
	 * edge (0, 1) gives (0, 1, 3) and (1, 4, 3); edge (1, 2) gives (1, 2, 4) and (2, 5, 4);
	 * edge (2, 0) gives (2, 0, 5) and (0, 3, 5). The cap is (3, 4, 5). The closed, triangulated
	 * prism has twelve edges (three on each end, three vertical, one diagonal per side quad),
	 * each shared by exactly two triangles.
	 */
	@Test(timeout = 30000)
	public void extrudeFaceClosesPrism() {
		Mesh m = singleTriangle();
		m.extrudeFace(0, new Vector(0.0, 0.0, 1.0));

		int[][] expected = {
				{0, 1, 2},
				{0, 1, 3}, {1, 4, 3},
				{1, 2, 4}, {2, 5, 4},
				{2, 0, 5}, {0, 3, 5},
				{3, 4, 5}
		};

		int[][] data = m.getTriangleData();
		Assert.assertEquals(expected.length, data.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertArrayEquals("triangle " + i, expected[i], data[i]);
		}

		int[][] edgeUse = new int[6][6];
		for (int[] t : data) {
			for (int k = 0; k < 3; k++) {
				int p = t[k];
				int q = t[(k + 1) % 3];
				edgeUse[Math.min(p, q)][Math.max(p, q)]++;
			}
		}

		int edges = 0;
		for (int p = 0; p < 6; p++) {
			for (int q = p + 1; q < 6; q++) {
				if (edgeUse[p][q] == 0) continue;
				edges++;
				Assert.assertEquals("edge " + p + "-" + q, 2, edgeUse[p][q]);
			}
		}

		Assert.assertEquals(12, edges);
	}

	/** Extruding a face by a length offsets its vertices along the face normal by that length. */
	@Test(timeout = 30000)
	public void extrudeFaceAlongNormal() {
		Mesh m = singleTriangle();
		m.extrudeFace(0, 1.75);

		Vertex[] v = m.getVectors();
		assertEquals(new Vector(0.0, 0.0, 1.75), v[3]);
		assertEquals(new Vector(1.0, 0.0, 1.75), v[4]);
		assertEquals(new Vector(0.0, 1.0, 1.75), v[5]);
	}

	/** The Vector[]/int[][] constructor populates points and triangles. */
	@Test(timeout = 30000)
	public void arrayConstructor() {
		Vector[] points = {
				new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0),
				new Vector(0.0, 1.0, 0.0)
		};
		int[][] tris = {{0, 1, 2}};
		Mesh m = new Mesh(points, tris);

		Assert.assertEquals(3, m.countNodes());
		Assert.assertEquals(1, m.getTriangleData().length);
	}
}
