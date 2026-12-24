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
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.space.DefaultVertexData;
import org.almostrealism.space.Mesh;
import org.almostrealism.space.Triangle;
import org.almostrealism.space.Vertex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the triangle-corner gather behind {@link Mesh#getMeshPointData()} and
 * {@link DefaultVertexData#getMeshPointData()}: the kernel result is compared, corner by
 * corner, with the host copy the gather replaced, which read the position of vertex
 * {@code t[i][j]} into corner {@code j} of triangle {@code i}.
 */
public class MeshCornerGatherTest extends TestSuiteBase {
	/** The tolerance for comparing coordinates. */
	private static final double TOLERANCE = 1e-6;

	/**
	 * Returns a distinct, irregular position for a vertex index.
	 *
	 * @param i the vertex index
	 * @return the position
	 */
	private Vector position(int i) {
		return new Vector(0.5 * i - 3.0, Math.sin(i) * 2.0, (i % 7) * 0.25 - i * 0.1);
	}

	/**
	 * Asserts that gathered corners hold, for every triangle, the positions the host copy read.
	 *
	 * @param triangles the connectivity
	 * @param positions the vertex positions, by index
	 * @param corners   the gathered corners
	 */
	private void assertCorners(int[][] triangles, Vector[] positions, PackedCollection corners) {
		Assert.assertEquals(triangles.length * 9, corners.getMemLength());
		double[] actual = corners.toArray();

		for (int i = 0; i < triangles.length; i++) {
			for (int j = 0; j < 3; j++) {
				Vector expected = positions[triangles[i][j]];
				int base = 9 * i + 3 * j;
				assertEquals(expected.getX(), actual[base], TOLERANCE);
				assertEquals(expected.getY(), actual[base + 1], TOLERANCE);
				assertEquals(expected.getZ(), actual[base + 2], TOLERANCE);
			}
		}
	}

	/** The vertex-data gather matches the host copy for triangles that share and reorder vertices. */
	@Test(timeout = 60000)
	public void vertexDataCornersMatchHostCopy() {
		int[][] triangles = {{0, 1, 2}, {2, 1, 3}, {5, 4, 0}, {3, 5, 1}};
		DefaultVertexData data = new DefaultVertexData(6, triangles.length);
		Vector[] positions = new Vector[6];

		for (int i = 0; i < positions.length; i++) {
			positions[i] = position(i);
			data.getVertices().set(i, positions[i]);
		}

		for (int i = 0; i < triangles.length; i++) {
			data.setTriangle(i, triangles[i][0], triangles[i][1], triangles[i][2]);
		}

		PackedCollection corners = data.getMeshPointData().evaluate();
		Assert.assertEquals(3, corners.getShape().getDimensions());
		Assert.assertEquals(triangles.length, corners.getShape().length(0));
		assertCorners(triangles, positions, corners);
	}

	/**
	 * A mesh whose vertices outgrow the packed positions twice, with triangles added (and their
	 * normals evaluated) between the moves, gathers the same corners as the host copy, and the
	 * vertices and triangles created before a move still read the moved positions.
	 */
	@Test(timeout = 120000)
	public void growingMeshCornersMatchHostCopy() {
		Mesh m = new Mesh();
		Vector[] positions = new Vector[40];

		for (int i = 0; i < 10; i++) {
			positions[i] = position(i);
			m.addVector(positions[i]);
		}

		m.addTriangle(0, 1, 2);
		Vertex early = m.getVectors()[1];
		Triangle cached = m.getTriangle(0);
		Vector normalBefore = new Vector(cached.getNormalAt(Vector.blank()).get().evaluate(), 0);

		for (int i = 10; i < positions.length; i++) {
			positions[i] = position(i);
			m.addVector(positions[i]);
			if (i % 3 == 0) m.addTriangle(i, i - 4, i - 9);
		}

		m.addTriangle(39, 0, 20);

		int[][] triangles = m.getTriangleData();
		Assert.assertTrue(triangles.length > 10);
		assertCorners(triangles, positions, m.getMeshPointData().evaluate());

		assertEquals(positions[1], early);
		assertEquals(normalBefore, new Vector(cached.getNormalAt(Vector.blank()).get().evaluate(), 0));

		Vertex[] v = m.getVectors();
		for (int i = 0; i < positions.length; i++) {
			assertEquals(positions[i], v[i]);
		}
	}

	/**
	 * setVectors gives the mesh its own copies of the given vertices, with their normals and
	 * colors, which the gather then reads.
	 */
	@Test(timeout = 60000)
	public void setVectorsCornersMatchHostCopy() {
		Vector[] positions = { position(3), position(8), position(11), position(1) };
		Vertex[] source = new Vertex[positions.length];
		for (int i = 0; i < source.length; i++) {
			source[i] = new Vertex(positions[i]);
			source[i].setNormal(new Vector(0.0, 0.0, i + 1.0));
		}

		Mesh m = new Mesh();
		m.setVectors(source);
		m.setTriangleData(new int[][] {{0, 1, 2}, {3, 2, 1}});

		source[0].setTo(new Vector(99.0, 99.0, 99.0));

		assertCorners(m.getTriangleData(), positions, m.getMeshPointData().evaluate());
		assertEquals(new Vector(0.0, 0.0, 4.0), m.getVectors()[3].getNormal());
	}

	/**
	 * A mesh with no triangles, whether it has never had vertices or has vertices but no
	 * connectivity, reports that there is nothing to gather rather than reading an
	 * unallocated bank or failing inside the allocation of an empty collection.
	 */
	@Test(timeout = 60000)
	public void meshWithoutTrianglesRejectsGather() {
		assertGatherRejected(new Mesh());

		Mesh pointsOnly = new Mesh();
		for (int i = 0; i < 5; i++) pointsOnly.addVector(position(i));
		assertGatherRejected(pointsOnly);
	}

	/**
	 * Vertex data with vertices but no triangles, as a PLY point cloud with no faces produces,
	 * can be constructed and read, reports zero triangles, and rejects the corner gather both
	 * directly and through a mesh that wraps it. A negative triangle count is rejected.
	 */
	@Test(timeout = 60000)
	public void vertexDataWithoutTrianglesHoldsPoints() {
		DefaultVertexData data = new DefaultVertexData(4, 0);
		for (int i = 0; i < 4; i++) data.getVertices().set(i, position(i));

		Assert.assertEquals(0, data.getTriangleCount());
		Assert.assertEquals(4, data.getVertexCount());
		assertEquals(position(3), data.getPosition(3));

		try {
			data.getMeshPointData().evaluate();
			Assert.fail("Expected IllegalStateException for vertex data without triangles");
		} catch (IllegalStateException expected) {
			Assert.assertTrue(expected.getMessage().contains("no triangles"));
		}

		assertGatherRejected(new Mesh(data));

		try {
			new DefaultVertexData(4, -1);
			Assert.fail("Expected IllegalArgumentException for a negative triangle count");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue(expected.getMessage().contains("-1"));
		}
	}

	/**
	 * Asserts that gathering the corners of a mesh fails with {@link IllegalStateException}.
	 *
	 * @param m the mesh, which has no triangles
	 */
	private void assertGatherRejected(Mesh m) {
		try {
			m.getMeshPointData().evaluate();
			Assert.fail("Expected IllegalStateException for a mesh without triangles");
		} catch (IllegalStateException expected) {
			Assert.assertTrue(expected.getMessage().contains("no triangles"));
		}
	}

	/**
	 * Replacing the connectivity with fewer triangles than before gathers only the new
	 * triangles: rows of the packed connectivity left over from the longer list are not read.
	 */
	@Test(timeout = 60000)
	public void shorterTriangleDataGathersOnlyNewTriangles() {
		Vector[] positions = new Vector[24];
		for (int i = 0; i < positions.length; i++) positions[i] = position(i);

		int[][] longer = new int[20][];
		for (int i = 0; i < longer.length; i++) longer[i] = new int[] {i, i + 1, i + 2};

		Mesh m = new Mesh(positions, longer);
		assertCorners(longer, positions, m.getMeshPointData().evaluate());

		int[][] shorter = {{23, 5, 0}, {7, 19, 2}};
		m.setTriangleData(shorter);
		assertCorners(shorter, positions, m.getMeshPointData().evaluate());
	}

	/**
	 * Destroying a mesh releases its packed vertex and triangle banks, and destroying a mesh
	 * that never allocated them (or destroying twice) does nothing.
	 */
	@Test(timeout = 60000)
	public void destroyReleasesBanksOnce() {
		new Mesh().destroy();

		Mesh m = new Mesh(new Vector[] { position(0), position(1), position(2) },
				new int[][] {{0, 1, 2}});
		Assert.assertEquals(9, m.getMeshPointData().evaluate().getMemLength());
		m.destroy();
		m.destroy();
	}
}
