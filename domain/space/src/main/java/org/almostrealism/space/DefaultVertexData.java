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

import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.algebra.Pair;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.graph.mesh.TriangleFeatures;

/**
 * Default implementation of {@link Mesh.VertexData} that provides storage for
 * mesh vertex information using {@link PackedCollection} data structures.
 *
 * <p>This class stores mesh data in three packed collections:
 * <ul>
 *   <li><b>Vertices</b>: 3D position vectors for each vertex</li>
 *   <li><b>Colors</b>: RGB color values for per-vertex coloring</li>
 *   <li><b>Texture Coordinates</b>: UV pairs for texture mapping</li>
 * </ul>
 *
 * <p>Triangle connectivity is stored as a packed collection of index triplets, where each
 * row contains indices into the vertex collections defining a single triangle.
 *
 * <p>This implementation is designed to work efficiently with hardware-accelerated
 * rendering pipelines by keeping data in a format suitable for GPU operations.
 *
 * <h3>Usage Example:</h3>
 * <pre>{@code
 * DefaultVertexData data = new DefaultVertexData(vertexCount, triangleCount);
 *
 * // Set vertex positions
 * data.getVertices().set(0, new Vector(0, 0, 0));
 * data.getVertices().set(1, new Vector(1, 0, 0));
 * data.getVertices().set(2, new Vector(0, 1, 0));
 *
 * // Define triangle connectivity
 * data.setTriangle(0, 0, 1, 2);
 *
 * // Create mesh from vertex data
 * Mesh mesh = new Mesh(data);
 * }</pre>
 *
 * @author Michael Murray
 * @see Mesh
 * @see Mesh.VertexData
 */
public class DefaultVertexData implements Mesh.VertexData, CodeFeatures {
	/** Packed collection of 3D vertex positions (shape: {@code vertexCount × 3}). */
	private final PackedCollection vertices;

	/** Packed collection of per-vertex RGB colors (shape: {@code vertexCount × 3}). */
	private final PackedCollection colors;

	/** Packed collection of per-vertex texture coordinates UV pairs (shape: {@code vertexCount × 2}). */
	private final PackedCollection texCoords;

	/**
	 * Triangle connectivity (shape: {@code triangleCount × 3}): row {@code i} holds the indices
	 * of the three vertices of triangle {@code i}, so the corners can be gathered from
	 * {@link #vertices} by one kernel. {@code null} when there are no triangles (for example
	 * a point cloud), since a collection of zero rows cannot be allocated.
	 */
	private final PackedCollection triangles;

	/**
	 * Constructs a new {@link DefaultVertexData} with the specified capacity for
	 * vertices and triangles.
	 *
	 * <p>A triangle count of zero is accepted and describes vertex data without
	 * connectivity, such as a point cloud read from a PLY file with no faces.</p>
	 *
	 * @param points    the number of vertices to allocate space for
	 * @param triangles the number of triangles to allocate space for; may be zero
	 * @throws IllegalArgumentException if {@code triangles} is negative
	 */
	public DefaultVertexData(int points, int triangles) {
		if (triangles < 0) {
			throw new IllegalArgumentException("Triangle count must not be negative: " + triangles);
		}

		this.vertices = Vector.bank(points);
		this.colors = RGB.bank(points);
		this.texCoords = Pair.bank(points);
		this.triangles = triangles == 0 ? null : new PackedCollection(shape(triangles, 3));
	}

	/**
	 * Returns the packed collection containing all vertex positions.
	 *
	 * @return the vertex position collection
	 */
	public PackedCollection getVertices() { return vertices; }

	/**
	 * Returns the packed collection containing all vertex colors.
	 *
	 * @return the vertex color collection
	 */
	public PackedCollection getColors() { return colors; }

	/**
	 * Returns the packed collection containing all texture coordinates.
	 *
	 * @return the texture coordinate collection
	 */
	public PackedCollection getTextureCoordinates() { return texCoords; }

	/** {@inheritDoc} */
	@Override
	public RGB getColor(int index) {
		return new RGB(colors, index * 3);
	}

	/** {@inheritDoc} */
	@Override
	public Vector getPosition(int index) {
		return new Vector(vertices.toDouble(index * 3), vertices.toDouble(index * 3 + 1), vertices.toDouble(index * 3 + 2));
	}

	/** {@inheritDoc} */
	@Override
	public Pair getTexturePosition(int index) {
		return new Pair(texCoords.toDouble(index * 2), texCoords.toDouble(index * 2 + 1));
	}

	/** {@inheritDoc} */
	@Override
	public double getX(int index) { return vertices.toDouble(index * 3); }

	/** {@inheritDoc} */
	@Override
	public double getY(int index) { return vertices.toDouble(index * 3 + 1); }

	/** {@inheritDoc} */
	@Override
	public double getZ(int index) { return vertices.toDouble(index * 3 + 2); }

	/** {@inheritDoc} */
	@Override
	public double getRed(int index) { return colors.toDouble(index * 3); }

	/** {@inheritDoc} */
	@Override
	public double getGreen(int index) { return colors.toDouble(index * 3 + 1); }

	/** {@inheritDoc} */
	@Override
	public double getBlue(int index) { return colors.toDouble(index * 3 + 2); }

	/** {@inheritDoc} */
	@Override
	public double getTextureU(int index) { return texCoords.toDouble(index * 2); }

	/** {@inheritDoc} */
	@Override
	public double getTextureV(int index) { return texCoords.toDouble(index * 2 + 1); }

	/**
	 * Sets the vertex indices for the triangle at the specified index.
	 *
	 * @param index the triangle index
	 * @param p1    the index of the first vertex
	 * @param p2    the index of the second vertex
	 * @param p3    the index of the third vertex
	 */
	public void setTriangle(int index, int p1, int p2, int p3) {
		this.triangles.range(shape(3), index * 3).set(0, p1, p2, p3);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>The indices are read from the packed connectivity, so the returned array is a copy:
	 * changing it does not change the triangle; use {@link #setTriangle} for that.</p>
	 */
	@Override
	public int[] getTriangle(int index) {
		double[] t = triangles.toArray(index * 3, 3);
		return new int[] { (int) t[0], (int) t[1], (int) t[2] };
	}

	/** {@inheritDoc} */
	@Override
	public int getTriangleCount() { return triangles == null ? 0 : triangles.getShape().length(0); }

	/** {@inheritDoc} */
	@Override
	public int getVertexCount() { return vertices.getCount(); }

	/**
	 * {@inheritDoc}
	 *
	 * <p>The corners of every triangle are gathered from the vertex positions by the
	 * connectivity in a single kernel (see {@link TriangleFeatures#corners(Producer, Producer)}).</p>
	 *
	 * <p>Returns shape (N, 3, 3) where N is the triangle count - 3 vertices with 3 components each.
	 *
	 * @throws IllegalStateException if there are no triangles, since a collection of zero
	 *                               corners cannot be allocated
	 */
	@Override
	public PackedCollection getMeshPointData() {
		if (triangles == null) {
			throw new IllegalStateException("Vertex data has no triangles to gather corners for");
		}

		PackedCollection corners = TriangleFeatures.getInstance()
				.corners(cp(vertices), cp(triangles)).evaluate();
		return Vector.table(3, getTriangleCount(), corners, 0);
	}
}
