/*
 * Copyright 2023 Michael Murray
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

import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Graph;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.geometry.BoundingSolid;
import org.almostrealism.geometry.ContinuousField;
import org.almostrealism.geometry.DimensionAwareKernel;
import org.almostrealism.geometry.Positioned;
import org.almostrealism.geometry.Ray;
import org.almostrealism.geometry.ShadableIntersection;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.graph.KdTree;
import org.almostrealism.graph.mesh.TriangleFeatures;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.stream.IntStream;

// TODO  Add bounding solid to make intersection calc faster.

/**
 * A {@link Mesh} object stores a set of points (Vector objects)
 * and allows triangles to be specified using those points.
 *
 * <p>The mesh owns the packed collections holding its vertex positions and triangle
 * connectivity, and {@link #destroy()} releases them; the {@link Vertex} objects of a
 * destroyed mesh are views of released memory and must not be used.</p>
 *
 * @author  Michael Murray
 * @author  Dan Chivers
 */
public class Mesh extends SpacePartition<Triangle> implements Graph<Vector>, TriangleFeatures, ConsoleFeatures, Destroyable {
	/**
	 * When {@code true}, {@link #intersectAt(Producer)} routes the mesh intersection
	 * through a {@link BoundingVolumeHierarchy} instead of the linear scan. Off by
	 * default so the linear scan remains the correctness reference.
	 */
	public static boolean enableAcceleratedIntersection = false;

	/** Default white color assigned to triangles that do not have an explicit color set. */
	private static final RGB white = new RGB(1.0, 1.0, 1.0);
	
	/**
	 * Interface for providing vertex and triangle data to a {@link Mesh}.
	 *
	 * <p>Implementations of this interface provide access to per-vertex attributes
	 * (position, color, texture coordinates) and triangle connectivity information.
	 * This abstraction allows meshes to work with various backing data stores,
	 * including packed collections optimized for hardware acceleration.
	 *
	 * @see DefaultVertexData
	 */
	public interface VertexData {
		/**
		 * Returns the red color component for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the red component (0.0-1.0)
		 */
		double getRed(int index);

		/**
		 * Returns the green color component for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the green component (0.0-1.0)
		 */
		double getGreen(int index);

		/**
		 * Returns the blue color component for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the blue component (0.0-1.0)
		 */
		double getBlue(int index);

		/**
		 * Returns the color for the vertex at the specified index, as a view of the stored color
		 * rather than a copy: a later change to the stored color is visible through the returned
		 * {@link RGB}, including to a producer built over it before the change.
		 * @param index the vertex index
		 * @return the vertex color as an RGB view of the vertex data
		 */
		RGB getColor(int index);

		/**
		 * Returns the X coordinate for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the X coordinate
		 */
		double getX(int index);

		/**
		 * Returns the Y coordinate for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the Y coordinate
		 */
		double getY(int index);

		/**
		 * Returns the Z coordinate for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the Z coordinate
		 */
		double getZ(int index);

		/**
		 * Returns the position vector for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the vertex position as a Vector
		 */
		Vector getPosition(int index);

		/**
		 * Returns the U texture coordinate for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the U texture coordinate
		 */
		double getTextureU(int index);

		/**
		 * Returns the V texture coordinate for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the V texture coordinate
		 */
		double getTextureV(int index);

		/**
		 * Returns the texture coordinates for the vertex at the specified index.
		 * @param index the vertex index
		 * @return the texture coordinates as a Pair (u, v)
		 */
		Pair getTexturePosition(int index);

		/**
		 * Returns the vertex indices that define the triangle at the specified index.
		 * @param index the triangle index
		 * @return an array of three vertex indices
		 */
		int[] getTriangle(int index);

		/**
		 * Returns the vertex indices that define every triangle, in order.
		 * @return an array of three vertex indices for each triangle
		 */
		int[][] getTriangles();

		/**
		 * Returns the vertex indices of consecutive triangles in packed connectivity: a collection
		 * of triangles shaped {@code (n, 3)}, one row of three vertex indices per triangle. The
		 * rows are read in one transfer. This is the only place packed connectivity is decoded
		 * into host indices, which select the host {@link Vertex} objects of a triangle.
		 *
		 * @param triangles the packed connectivity
		 * @param first     the index of the first triangle
		 * @param count     the number of triangles
		 * @return the indices of the three vertices of each triangle
		 */
		static int[][] triangles(PackedCollection triangles, int first, int count) {
			if (count == 0) return new int[0][];

			double[] t = triangles.toArray(first * 3, count * 3);
			return IntStream.range(0, count)
					.mapToObj(i -> new int[] { (int) t[3 * i], (int) t[3 * i + 1], (int) t[3 * i + 2] })
					.toArray(int[][]::new);
		}

		/**
		 * Returns the total number of triangles in the mesh.
		 * @return the triangle count
		 */
		int getTriangleCount();

		/**
		 * Returns the total number of vertices in the mesh.
		 * @return the vertex count
		 */
		int getVertexCount();

		/**
		 * Returns the computation of the positions of the vertices of every triangle, which composes
		 * with the operations over triangles in {@link TriangleFeatures}.
		 * @return the vertex positions organized by triangle, shaped {@code (N, 3, 3)} for
		 *         {@code N} triangles and traversed along the triangles, one item each
		 */
		CollectionProducer getMeshPointData();
	}
	
  /** The smallest number of rows {@link #vertexBank} and {@link #triangleBank} are allocated for. */
  private static final int MIN_BANK_CAPACITY = 16;

  /**
   * The vertices of this mesh, in index order. Vertex {@code i} is a view of row {@code i} of
   * {@link #vertexBank}, so the positions of the whole mesh are one collection.
   */
  private List<Vertex> points;

  /**
   * The positions of the vertices in {@link #points}, one row each, shaped
   * {@code (capacity, 3)}; rows past the vertex count are unused. Null until the first vertex
   * is added.
   */
  @Owned
  private PackedCollection vertexBank;

  /**
   * The connectivity of this mesh, one row of three vertex indices per triangle, shaped
   * {@code (capacity, 3)}; rows past {@link #triangleCount} are unused. Null until the first
   * triangle is added.
   */
  @Owned
  private PackedCollection triangleBank;

  /** The number of triangles in {@link #triangleBank}. */
  private int triangleCount;

  /** Cache of preconstructed {@link Triangle} objects indexed by triangle number. */
  private Triangle[] tcache;

  /** Flags indicating which triangles should be skipped during intersection tests. */
  private boolean[] ignore;

  /** When true, vertex normals are averaged across shared vertices for smooth shading. */
  private boolean smooth;

  /** When true, triangles whose normals face away from the ray origin are culled. */
  private boolean removeBackFaces;

  /** When true, vertex colors are interpolated across triangle surfaces. */
  private boolean intcolor;
  
  /** Source for loading mesh data from external files. */
  private MeshSource source;

  /** External vertex data provider, used as an alternative to internal storage. */
  private VertexData vertexData;

  /** KdTree for efficient spatial queries on vertices. */
  private KdTree<Positioned> spatialVertexTree;

  	/**
  	 * Constructs an empty {@link Mesh} with no vertices or triangles.
  	 */
  	public Mesh() {
  		this.points = new ArrayList<>();
  		this.clearIgnoreCache();
  		this.clearTriangleCache();
  	}
  	
  	/**
  	 * Constructs a new Mesh object.
  	 * 
  	 * @param points  Array of points to use.
  	 * @param triangles  {{x0, y0, z0}, {x1, y1, z1},...} Where the int values
  	 * 					are indices in the points array.
  	 */
  	public Mesh(Vector[] points, int[][] triangles) {
  		this.points = new ArrayList<>();
  		this.clearIgnoreCache();
  		this.clearTriangleCache();
  		
  		for (int i = 0; i < points.length; i++) this.addVector(points[i]);
  		
  		for (int i = 0; i < triangles.length; i++)
  			this.addTriangle(triangles[i][0], triangles[i][1], triangles[i][2]);
  	}
  	
	/**
	 * Constructs a new {@link Mesh} whose vertices are the rows of a position tensor.
	 *
	 * <p>The rows of {@code points} are copied, in one copy, into the positions of the mesh, so
	 * the mesh does not retain {@code points}: later changes to it do not move the mesh, and the
	 * caller may release it once the mesh is constructed.</p>
	 *
	 * @param points    the vertex positions, shaped {@code (N, 3)}
	 * @param triangles the node indices of each triangle, three per triangle, into the rows
	 *                  of {@code points}
	 */
	public Mesh(PackedCollection points, int[][] triangles) {
		this();

		int count = points.getShape().length(0);

		if (count > 0) {
			int first = appendVertices(count);
			vertexBank.setFrom(first * 3, points, 0, count * 3);
		}

		for (int[] t : triangles) this.addTriangle(t[0], t[1], t[2]);
	}

	/**
	 * Constructs a {@link Mesh} using the specified {@link VertexData} provider.
	 *
	 * <p>This constructor allows mesh data to be provided by an external implementation
	 * of {@link VertexData}, which is useful for integrating with different data sources
	 * or optimized storage formats.
	 *
	 * @param data the vertex data provider
	 */
  	public Mesh(VertexData data) {
  		this.vertexData = data;

	  	this.clearIgnoreCache();
	  	this.clearTriangleCache();
  	}

	/**
	 * Sets the mesh source used for loading mesh data from external files.
	 *
	 * @param f the mesh source to use
	 */
  	public void setMeshSource(MeshSource f) { this.source = f; }
  	
  	/**
  	 * Adds the point defined by the specified Vector object to the mesh
  	 * represented by this Mesh object.
  	 * 
  	 * @param p  Vector object to add.
  	 * @return  The unique index of the point to be used when adding triangles.
  	 */
  	public int addVector(Vector p) {
  		int index = appendVertices(1);
  		vertexBank.setFrom(index * 3, p, 0, 3);
  		return index;
  	}

	/**
	 * Adds the given number of vertices as views of the next rows of {@link #vertexBank}, first
	 * moving the bank to a larger collection if it does not have room for them. The existing
	 * vertices are re-pointed to the larger collection before the one it replaces is destroyed.
	 * The positions of the added vertices are for the caller to copy into those rows.
	 *
	 * @param count the number of vertices to add
	 * @return the index of the first added vertex
	 */
	private int appendVertices(int count) {
		int index = this.points.size();
		PackedCollection bank = withRoom(vertexBank, index, count);

		if (bank != vertexBank) {
			for (int i = 0; i < index; i++) {
				this.points.get(i).setDelegate(bank, i * 3);
			}

			PackedCollection replaced = vertexBank;
			vertexBank = bank;
			if (replaced != null) replaced.destroy();
		}

		for (int i = index; i < index + count; i++) {
			this.points.add(new Vertex(vertexBank, i * 3));
		}

		return index;
	}

	/**
	 * Adds the vertex indices of a triangle to the next row of {@link #triangleBank}, destroying
	 * the bank if it is replaced by a larger one.
	 *
	 * @param p1 the index of the first vertex
	 * @param p2 the index of the second vertex
	 * @param p3 the index of the third vertex
	 */
	private void appendTriangle(int p1, int p2, int p3) {
		PackedCollection bank = withRoom(triangleBank, triangleCount, 1);

		if (bank != triangleBank) {
			PackedCollection replaced = triangleBank;
			triangleBank = bank;
			if (replaced != null) replaced.destroy();
		}

		triangleBank.get(triangleCount++, shape(3)).set(0, p1, p2, p3);
	}

	/**
	 * Returns a collection of rows of three values with room for {@code count} rows after the
	 * first {@code used} rows: {@code bank} itself if it has that room, or otherwise a larger
	 * collection holding a copy of those rows.
	 *
	 * @param bank  the current collection, or null if there is none yet
	 * @param used  the number of rows of {@code bank} in use
	 * @param count the number of rows to make room for
	 * @return a collection with at least {@code used + count} rows whose first {@code used}
	 *         rows are those of {@code bank}
	 */
	private PackedCollection withRoom(PackedCollection bank, int used, int count) {
		int capacity = bank == null ? 0 : bank.getShape().length(0);
		if (used + count <= capacity) return bank;

		int rows = Math.max(MIN_BANK_CAPACITY, Math.max(2 * capacity, used + count));
		PackedCollection larger = new PackedCollection(shape(rows, 3));
		if (used > 0) larger.setFrom(0, bank, 0, used * 3);
		return larger;
	}
  	
  	/**
  	 * Adds the triangle described by the specified points to the mesh
  	 * represented by this Mesh object and clears the cache.
  	 * 
  	 * @param p1  Index of first point.
  	 * @param p2  Index of second point.
  	 * @param p3  Index of third point.
  	 * @throws IllegalArgumentException if any of the indicies specified are not valid.
  	 * @return  The unique index of the triangle added or -1 if it is not added (if any point indicies are the same).
  	 */
  	public int addTriangle(int p1, int p2, int p3) {
  		return addTriangle(p1, p2, p3, true);
  	}

	/**
	 * Adds the triangle described by the specified points to the mesh
	 * represented by this Mesh object. Allows manual control over whether the
	 * cache will be cleared after triangle addition.
	 * Cache clearance is expensive when a large mesh is concerned, so you may want
	 * to invalidate the cache only after adding multiple triangles.
	 *
	 * @param p1  Index of first point.
	 * @param p2  Index of second point.
	 * @param p3  Index of third point.
	 * @param clearcache Whether to clear the cache after triangle addition.
	 * @throws IllegalArgumentException if any of the indices specified are not valid.
	 * @return  The unique index of the triangle added or -1 if it is not added (if any point indicies are the same).
	 */
  	public int addTriangle(int p1, int p2, int p3, boolean clearcache) {
		if (p1 == p2 || p2 == p3 || p3 == p1) return -1;

		Vertex v1 = this.points.get(p1);
		Vertex v2 = this.points.get(p2);
		Vertex v3 = this.points.get(p3);

		Triangle t = new Triangle(v1, v2, v3);

		Producer<PackedCollection> tnp = t.getNormalAt(Vector.blank());
		Vector tn = new Vector(tnp.evaluate(), 0);

		appendTriangle(p1, p2, p3);
		v1.addNormal(tn);
		v2.addNormal(tn);
		v3.addNormal(tn);

		if (clearcache) {
			this.clearIgnoreCache();
			this.clearTriangleCache();
		}

		return triangleCount - 1;
	}
	
	/**
	 * Clears the ignore cache, resetting the array that tracks which triangles
	 * should be skipped during intersection tests (e.g., for downsampling or back-face culling).
	 */
	public void clearIgnoreCache() {
		if (this.vertexData == null)
			this.ignore = new boolean[this.triangleCount];
		else
			this.ignore = new boolean[this.vertexData.getTriangleCount()];
	}

	/**
	 * Instructs the Mesh to build and return spatial representation of the current vertex
	 * data. Will clear any existing built representation. Use getSpatialVertexTree() to
	 * retrieve a previously built tree.
	 *
	 * @return The newly built tree.
	 */
	public KdTree<Positioned> buildSpatialVertexTree() {
		throw new UnsupportedOperationException();
		// TODO
//		spatialVertexTree = new KdTree.SqrEuclid<>(3, points.size());
//		for (Object vector : points) {
//			Vertex v = (Vertex) vector;
//			spatialVertexTree.addPoint(v.getData(), v);
//		}
//		return spatialVertexTree;
	}

	/**
	 * Returns the currently built spatial representation of the mesh vertices. The
	 * representation is built on demand via {@link #buildSpatialVertexTree()}.
	 * Returns null if no representation has yet been built.
	 *
	 * @return The previously built tree.
	 */
	public KdTree<Positioned> getSpatialVertexTree() {
		return spatialVertexTree;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>This override first loads all triangles into the cache, then builds
	 * the BSP tree for accelerated ray intersection.
	 */
	@Override
	public void loadTree() {
		this.loadTriangles();
		super.loadTree(this.tcache.length);
	}

	/**
	 * Loads all triangles into the triangle cache for faster repeated access.
	 * This is called automatically by {@link #loadTree()}.
	 */
	public void loadTriangles() {
		this.clearTriangleCache();
		this.cacheTriangles();
	}

	/**
	 * Constructs every {@link Triangle} that is not already in the triangle cache, reading the
	 * connectivity of the whole mesh at once.
	 */
	private void cacheTriangles() {
		int[][] indices = vertexData == null ? getTriangleData(true) : vertexData.getTriangles();

		for (int i = 0; i < indices.length; i++) {
			if (this.tcache[i] == null) this.tcache[i] = createTriangle(indices[i]);
		}
	}

	/**
	 * Constructs a {@link Triangle} between three vertices, with the settings of this mesh.
	 *
	 * @param v the indices of the vertices, among those of the {@link VertexData} provider if
	 *          there is one and otherwise those of this mesh
	 * @return the triangle
	 */
	private Triangle createTriangle(int[] v) {
		Triangle t = vertexData == null ?
				new Triangle(this.points.get(v[0]), this.points.get(v[1]), this.points.get(v[2]),
						Mesh.white.clone()) :
				new Triangle(v[0], v[1], v[2], Mesh.white.clone(), this.vertexData);
		t.setParent(this);
		t.setColor(Mesh.white.clone());
		t.setSmooth(this.smooth);
		t.setUseTransform(false);
		t.setInterpolateVertexColor(this.intcolor);
		return t;
	}

	/**
	 * Clears the triangle cache, resetting it to hold the current number of triangles.
	 * The cache will be repopulated on demand as triangles are accessed.
	 */
	public void clearTriangleCache() {
		if (this.vertexData == null)
			this.tcache = new Triangle[this.triangleCount];
		else
			this.tcache = new Triangle[this.vertexData.getTriangleCount()];
	}
  	
  	/**
  	 * Removes all points stored by this Mesh and adds the positions, normals and colors of
  	 * those in the specified array. Like {@link #addVector(Vector)}, the mesh holds its own
  	 * vertices, so later changes to the given objects do not affect it. The collection that
  	 * held the replaced vertices is destroyed once the new ones are copied, so the given
  	 * array may be this mesh's own vertices, but replaced vertices, and the cached triangles
  	 * built from them (the cache is cleared), must not be used after.
  	 *
  	 * @param p  Array of Vertex objects to add.
  	 */
  	public void setVectors(Vertex[] p) {
  		PackedCollection replaced = this.vertexBank;
  		this.points.clear();
  		this.vertexBank = null;

  		for (Vertex source : p) {
  			Vertex v = this.points.get(addVector(source));
  			v.setNormal(source.getNormal());
  			v.setColor(source.getColor());
  		}

  		this.clearTriangleCache();
  		if (replaced != null) replaced.destroy();
  	}
  	
  	/**
  	 * Returns an array of {@link Mesh.Vertex} objects stored by this Mesh object.
  	 *
  	 * @return  An array of Mesh.Vertex objects stored by this Mesh object.
  	 */
  	public Vertex[] getVectors() { return this.getVectors(this.source == null); }
  	
	/**
	 * Returns the vertices of this mesh, or null if {@code b} is false.
	 *
	 * @param b true to return the vertex array, false to return null
	 * @return the array of vertices, or null
	 */
  	public Vertex[] getVectors(boolean b) {
		if (this.points == null) return null;

		if (b)
			return this.points.toArray(new Vertex[0]);
		else
			return null;
	}

	/** {@inheritDoc} */
	@Override
	public Collection<Vector> neighbors(Vector node) {
		throw new UnsupportedOperationException();
	}

	/** {@inheritDoc} */
	@Override
	public int countNodes() {
		return points.size();
	}

	/**
	 * Returns an iterator over the vertices of this mesh.
	 *
	 * @return an iterator of vertex objects
	 */
	public Iterator iterateVectors() { return Collections.unmodifiableList(this.points).iterator(); }

	/**
	 * Replaces the triangle connectivity data of this mesh with the specified array.
	 * Each entry is an array of three vertex indices defining one triangle.
	 *
	 * @param data the triangle connectivity data (array of {@code int[3]} index triplets)
	 */
  	public void setTriangleData(int[][] data) {
  		this.triangleCount = 0;
  		for (int[] t : data) appendTriangle(t[0], t[1], t[2]);
  		
  		this.clearIgnoreCache();
  		this.clearTriangleCache();
  	}

	/**
	 * Returns the mesh data in a format optimized for hardware-accelerated ray intersection.
	 *
	 * <p>This method converts the mesh triangles into a {@link MeshData} structure that
	 * stores precomputed triangle data suitable for GPU/hardware processing.
	 *
	 * @return a {@link MeshData} containing all triangle data
	 * @throws RuntimeException if vertex data is not available
	 */
  	public MeshData getMeshData() {
		MeshData tdata = new MeshData(tcache.length);
		Process.optimized(triangle(getMeshPointData())).get().into(tdata.traverse(1)).evaluate();
  		return tdata;
	}

	/**
	 * Returns the computation of the positions of the vertices of every triangle, which composes
	 * with the operations over triangles in {@link TriangleFeatures}.
	 *
	 * <p>When a {@link VertexData} provider is configured the data comes from it; otherwise the
	 * corners of every triangle are gathered from the packed vertex positions of this mesh
	 * through the triangle connectivity.</p>
	 *
	 * @return the vertex positions organized by triangle, shaped {@code (N, 3, 3)} for
	 *         {@code N} triangles
	 * @throws IllegalStateException if this mesh has no triangles, since a collection of
	 *                               zero corners cannot be allocated
	 */
	public CollectionProducer getMeshPointData() {
		if (vertexData != null) {
			return vertexData.getMeshPointData();
		}

		if (triangleCount == 0) {
			throw new IllegalStateException("Mesh has no triangles to gather corners for");
		}

		return corners(cp(vertexBank), cp(triangleBank.range(shape(triangleCount, 3))));
	}

	/**
	 * Returns a copy of the triangle connectivity data for this mesh; use
	 * {@link #setTriangleData(int[][])} to change it.
	 *
	 * @return the triangle index array, or null if a mesh source is set
	 */
  	public int[][] getTriangleData() {
  		return this.getTriangleData(this.source == null);
  	}

	/**
	 * Returns a copy of the triangle connectivity data for this mesh, or null if {@code b} is false.
	 *
	 * @param b true to return the data, false to return null
	 * @return the triangle index array, or null
	 */
  	public int[][] getTriangleData(boolean b) {
  		if (!b) return null;
  		return VertexData.triangles(triangleBank, 0, triangleCount);
  	}
  	
	/**
	 * Returns an iterable over all {@link Triangle} objects in this mesh.
	 * If a {@link VertexData} provider is configured, triangles are constructed on demand
	 * from the provider; otherwise the internal triangle list is used.
	 *
	 * @return an iterable of triangles
	 */
	public Iterable<Triangle> triangles() {
		return () -> {
			if (vertexData == null) {
				return Arrays.asList(getTriangles()).iterator();
			} else {
				return new Iterator<Triangle>() {
					int i = 0;
					
					@Override
					public boolean hasNext() {
						return i < vertexData.getTriangleCount();
					}
					
					@Override
					public Triangle next() {
						int[] t = vertexData.getTriangle(i);
						i++;
						return new Triangle(t[0], t[1], t[2],
								Mesh.white.clone(), vertexData);
					}
				};
			}
		};
	}
	
	/**
	 * Returns the {@link VertexData} which provides the mesh data,
	 * if this {@link Mesh} was initialized with a {@link VertexData}
	 * implementation.
	 */
	public VertexData getVertexData() { return vertexData; }
	
	/**
	 * Returns an array of Triangle objects stored by this {@link Mesh} object.
	 *
	 * @return  An array of Triangle objects stored by this {@link Mesh} object.
	 */
	public Triangle[] getTriangles() {
		this.cacheTriangles();
		return this.tcache.clone();
	}

	/**
	 * Checks triangle cache for the specified face index, and constructs a {@link Triangle}
	 * object if it is not present.
	 * 
	 * @param face  Index of face.
	 * @return  The Triangle requested.
	 */
	public Triangle getTriangle(int face) { return this.getTriangle(face, true); }
	
	/**
	 * Checks triangle cache for the specified face index, and constructs a Triangle
	 * object if it is not present. This Mesh object makes no guarantee that Triangle
	 * objects stored in the triangle cache will reflect changes to the state of the
	 * Mesh made after the cache is made. See the clearTriangleCache method...
	 * 
	 * 
	 * @param face  Index of face.
	 * @param cache  True if Triangle should be cached if it is created, false otherwise.
	 * @return  The Triangle object requested.
	 */
	public Triangle getTriangle(int face, boolean cache) {
		if (this.tcache[face] != null) return this.tcache[face];

		Triangle t = createTriangle(vertexData == null ?
				VertexData.triangles(triangleBank, face, 1)[0] : vertexData.getTriangle(face));
		if (cache) this.tcache[face] = t;
		
		return t;
	}
  	
  	/**
  	 * Returns the index of the specified Vector in this mesh's point list, or -1 if not found.
  	 *
  	 * @param v  Vector to return index of.
  	 * @return  The integer index of the specified Vector object stored by this mesh,
  	 *          -1 if the it is not found.
  	 */
  	public int indexOf(Vector v) {
  		Iterator itr = this.points.iterator();
  		for (int i = 0; itr.hasNext(); i++) if (itr.next().equals(v)) return i;
  		
  		return -1;
  	}
  	
	/**
	 * Returns {@code null}: normal computation at a point is not implemented for meshes.
	 *
	 * @return  null.
	 */
	public Evaluable<Vector> getNormalAt(Vector point) { return null; }
	
	/**
	 * Sets the smooth flag for this Mesh object. If the flag is true,
	 * the surface normals will be interpolated to produce a smoothing effect.
	 * 
	 * @param smooth  Boolean flag to use.
	 */
	public void setSmooth(boolean smooth) { this.smooth = smooth; }
	
	/**
	 * Returns {@code true} if this Mesh object will be smoothed when rendered.
	 *
	 * @return  True if this Mesh object will be smoothed when rendered, false otherwise.
	 */
	public boolean getSmooth() { return this.smooth; }

	/**
	 * Sets whether back faces should be removed (ignored) during rendering.
	 *
	 * @param b  True if back faces should be ignored, false if they should be included.
	 */
	public void setRemoveBackFaces(boolean b) { this.removeBackFaces = b; }

	/**
	 * Returns {@code true} if back faces will be ignored during rendering.
	 *
	 * @return  True if back faces will be ignored, false if they will be included.
	 */
	public boolean getRemoveBackFaces() { return this.removeBackFaces; }

	/**
	 * Sets whether vertex color interpolation is enabled.
	 *
	 * @param c  If set to true, color will be interpolated based on vertex colors.
	 */
	public void setInterpolateColor(boolean c) { this.intcolor = c; }

	/**
	 * Returns {@code true} if color will be interpolated based on vertex colors.
	 *
	 * @return  True if color will be interpolated based on vertex colors, false otherwise.
	 */
	public boolean getInterpolateColor() { return this.intcolor; }
	
	/**
	 * Returns the index of the specified vertex in this mesh's point list.
	 *
	 * @param v the vertex to search for
	 * @return the zero-based index, or -1 if not found
	 */
	public int getIndex(Vector v) { return this.points.indexOf(v); }
	
	/**
	 * Downsamples this mesh by setting the ignore flag for some triangles.
	 * Each triangle is given an 'l' value that is the sum of the side lengths.
	 * If this value is below the specified threshold, it is ignored with a
	 * with the specified probability. This can be undone by calling
	 * clearIgnoreCache. Also note that the cache must be loaded for this to work,
	 * so before using it you must call clearIgnoreCache.
	 * 
	 * @param l  Threshold perimeter value.
	 * @param p  Probability of elimination (0.0 - 1.0).
	 * @return  The number of ignored triangles.
	 */
	public int downsample(double l, double p) {
		if (this.ignore.length == 0) return 0;

		CollectionProducer perimeters = perimeter(getMeshPointData());
		int count = shape(perimeters).getTotalSize();
		double[] eliminated = lessThan(perimeters, c(l))
				.multiply(lessThan(rand(shape(count, 1).traverse(1)), c(p))).evaluate().toArray();

		int total = 0;

		for (int i = 0; i < count; i++) {
			if (eliminated[i] > 0.0) {
				this.ignore[i] = true;
				total++;
			}
		}

		return total;
	}
	
	/**
	 * Extrudes the specified face in the direction of its surface normal by the distance specified.
	 * 
	 * @param face  Index of triangle to extrude.
	 * @param l  Length to extrude.
	 * @return  The index of the triangle at the opposite end of the prism that is created by extrusion.
	 */
	public int extrudeFace(int face, double l) {
		Producer<PackedCollection> normal = getTriangle(face).getNormalAt(Vector.blank());
		return this.extrudeFace(face, scale(normal, c(l)));
	}

	/**
	 * Extrudes the specified face with an offset of the specified vector.
	 *
	 * @param face  Index of triangle to extrude.
	 * @param n  Normal to offset by.
	 * @return  The index of the triangle at the opposite end of the prism that is created by extrusion.
	 */
	public int extrudeFace(int face, Vector n) {
		return this.extrudeFace(face, cp(n));
	}

	/**
	 * Extrudes the specified face with an offset given as a computation, which is evaluated with
	 * the offset vertices rather than on its own.
	 *
	 * @param face   Index of triangle to extrude.
	 * @param offset The offset, shaped {@code (3)}.
	 * @return  The index of the triangle at the opposite end of the prism that is created by extrusion.
	 */
	private int extrudeFace(int face, Producer<PackedCollection> offset) {
		Vector[] v = this.getTriangle(face).getVertices();
		return this.extrudeFace(this.indexOf(v[0]), this.indexOf(v[1]), this.indexOf(v[2]), offset);
	}

	/**
	 * Extrudes the specified face with an offset of the specified vector.
	 *
	 * @param p1  Index of first point of triangle to extrude.
	 * @param p2  Index of second point of triangle to extrude.
	 * @param p3  Index of third point of triangle to extrude.
	 * @param n  Normal to offset by.
	 * @return  The index of the triangle at the opposite end of the prism that is created by extrusion.
	 */
	public int extrudeFace(int p1, int p2, int p3, Vector n) {
		return this.extrudeFace(p1, p2, p3, cp(n));
	}

	/**
	 * Extrudes the face with the given vertices by the given offset.
	 *
	 * <p>The three offset vertices are computed together, offset included, by a single evaluation
	 * directly into the positions of the mesh. Each edge {@code (pi, pj)} of the face and its
	 * offset copy {@code (ai, aj)} bound a side quad, which is split into {@code (pi, pj, ai)} and
	 * {@code (pj, aj, ai)}.</p>
	 *
	 * @param p1     Index of first point of triangle to extrude.
	 * @param p2     Index of second point of triangle to extrude.
	 * @param p3     Index of third point of triangle to extrude.
	 * @param offset The offset, shaped {@code (3)}.
	 * @return  The index of the triangle at the opposite end of the prism that is created by extrusion.
	 */
	private int extrudeFace(int p1, int p2, int p3, Producer<PackedCollection> offset) {
		// Appending may replace the vertex bank, so the corners are read from it afterwards
		int a = appendVertices(3);
		CollectionProducer corners = points(vertex(p1), vertex(p2), vertex(p3));
		CollectionProducer shifted = corners.add(repeat(3, offset).reshape(3, 3));
		Process.optimized(shifted).get().into(vertexBank.range(shape(3, 3), a * 3)).evaluate();

		int b = a + 1;
		int c = a + 2;

		this.addTriangle(p1, p2, a);
		this.addTriangle(p2, b, a);
		this.addTriangle(p2, p3, b);
		this.addTriangle(p3, c, b);
		this.addTriangle(p3, p1, c);
		this.addTriangle(p1, a, c);

		return this.addTriangle(a, b, c);
	}

	/**
	 * Returns a producer for the position of the vertex at the specified index, shaped
	 * {@code (1, 3)} so that it can be packed with others along the first axis.
	 *
	 * @param index the index of the vertex
	 * @return producer for the vertex position
	 */
	private CollectionProducer vertex(int index) {
		return cp(this.points.get(index)).reshape(shape(1, 3));
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Returns the axis-aligned box bounding every triangle vertex, or a zero-sized box
	 * for an empty mesh. Works whether the mesh is backed by a vertex list or a
	 * {@link VertexData} provider.</p>
	 */
	@Override
	public BoundingSolid calculateBoundingSolid() {
		BoundingSolid bounds = null;

		for (Triangle t : triangles()) {
			BoundingSolid b = t.calculateBoundingSolid();
			bounds = bounds == null ? b : bounds.combine(b);
		}

		return bounds == null ? new BoundingSolid(0, 0, 0, 0, 0, 0) : bounds;
	}

	/**
	 * Builds a regular grid surface mesh from a height field, for inspection, GTS export, and
	 * use as a test fixture.
	 *
	 * <p>The mesh has {@code nx*ny} vertices and {@code 2*(nx-1)*(ny-1)} triangles, with the
	 * same node layout and winding as the device tessellation {@link MeshFeatures#gridSurface}:
	 * node {@code (i, j)} is at
	 * {@code (origin.x + i*spacingX, origin.y + heights[i, j], origin.z + j*spacingZ)}, height
	 * is the Y axis, and the grid lies in the XZ plane. The node positions are computed by one
	 * kernel ({@link TriangleFeatures#regularGridSurfaceNodes}) into a single {@code (nx*ny, 3)}
	 * tensor whose rows are the mesh's vertices; only the triangle connectivity is built on the
	 * host. For the per-frame intersection path use {@link MeshFeatures#gridSurface} instead.</p>
	 *
	 * @param heights  the height field, shaped {@code (nx, ny)}
	 * @param origin   the position of node {@code (0, 0)}; its Y is added to every height
	 * @param spacingX the node spacing along X
	 * @param spacingZ the node spacing along Z
	 * @return the grid surface mesh
	 */
	public static Mesh gridSurface(PackedCollection heights, Vector origin, double spacingX, double spacingZ) {
		int nx = heights.getShape().length(0);
		int ny = heights.getShape().length(1);

		TriangleFeatures tf = TriangleFeatures.getInstance();
		try (PackedCollection nodes = tf.regularGridSurfaceNodes(tf.cp(heights), nx, ny,
				origin.getX(), origin.getY(), origin.getZ(), spacingX, spacingZ).evaluate()) {
			return new Mesh(nodes, tf.regularGridSurfaceTriangles(nx, ny));
		}
	}

	/**
	 * @return  this.
	 */
	@Override
	public Mesh triangulate() { return this; }

	/**
	 * @see ShadableSurface#intersectAt(Producer)
	 */
	@Override
	public ContinuousField intersectAt(Producer ray) {
		if (this.isTreeLoaded()) return super.intersectAt(ray);

		TransformMatrix t = getTransform(true);
		Producer<Ray> tray = (Producer<Ray>) ray;
		if (t != null) tray = (Producer) t.getInverse().transform(tray);

		CachedMeshIntersectionKernel kernel =
				new CachedMeshIntersectionKernel(getMeshData(), tray, enableAcceleratedIntersection);
		return new ShadableIntersection(ray,
				(Producer) () -> kernel.getClosestNormal(),
				new DimensionAwareKernel<>(kernel));
	}

	/**
	 * Does nothing.
	 */
	@Override
	public void setSurfaces(Triangle[] surfaces) { }
	
	/**
	 * Not supported for {@link Mesh}; use {@link #addVector} and {@link #addTriangle} instead.
	 *
	 * @param s the triangle to add (ignored)
	 * @throws RuntimeException always
	 */
	@Override
	public void addSurface(Triangle s) {
		throw new RuntimeException("Not implemented");
	}

	/**
	 * Not supported for {@link Mesh}; use the triangle connectivity data methods instead.
	 *
	 * @param index the index of the surface to remove (ignored)
	 * @throws RuntimeException always
	 */
	@Override
	public void removeSurface(int index) {
		throw new RuntimeException("Not implemented");
	}

	/**
	 * Not supported for {@link Mesh}; use {@link #getTriangles()} instead.
	 *
	 * @return never returns; always throws
	 * @throws RuntimeException always
	 */
	@Override
	public ShadableSurface[] getSurfaces() {
		throw new RuntimeException("Not implemented");
	}
	
	/**
	 * @return  The Triangle object stored by this Mesh object with the specified index.
	 */
	@Override
	public ShadableSurface getSurface(int index) { return this.getTriangle(index, false); }
	
	/**
	 * Returns an object that can be used to encode and serialize this mesh.
	 * If a mesh source is set, the source is returned; otherwise this mesh itself is returned.
	 *
	 * @return the mesh source or this mesh
	 */
	public Object encode() {
		if (this.source != null) {
			return this.source;
		} else {
			return this;
		}
	}
}
