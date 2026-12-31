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

import io.almostrealism.collect.TraversalPolicy;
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
 * @author  Michael Murray
 * @author  Dan Chivers
 */
public class Mesh extends SpacePartition<Triangle> implements Graph<Vector>, TriangleFeatures, ConsoleFeatures {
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
		 * Returns the mesh vertex data as a packed collection suitable for hardware-accelerated processing.
		 * @return packed collection of vertex position data organized by triangle
		 */
		PackedCollection getMeshPointData();
	}
	
  /** The list of vertex positions (as {@link Vertex} objects) for this mesh. */
  private List<Vertex> points;

  /** The list of triangle connectivity data (as {@code int[3]} index arrays). */
  private List triangles;

  /** Cache of preconstructed {@link Triangle} objects indexed by triangle number. */
  private Triangle[] tcache;

  /**
   * One flag per triangle, 1 for a triangle to skip during intersection tests and 0 otherwise,
   * or {@code null} until {@link #downsample(double, double)} first flags any.
   */
  private PackedCollection ignore;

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
  		this.triangles = new ArrayList();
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
  		this();
  		addTriangles(points, triangles);
  	}
  	
	/**
	 * Constructs a new {@link Mesh} whose vertices are the rows of a position tensor.
	 *
	 * <p>Each row of {@code points} is copied into a {@link Vertex}, so the mesh does not
	 * retain {@code points}: later changes to it do not move the mesh, and the caller may
	 * release it once the mesh is constructed.</p>
	 *
	 * @param points    the vertex positions, shaped {@code (N, 3)}
	 * @param triangles the node indices of each triangle, three per triangle, into the rows
	 *                  of {@code points}
	 */
	public Mesh(PackedCollection points, int[][] triangles) {
		this(rows(points), triangles);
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
	 * Returns the rows of a position tensor as vectors that share its memory.
	 *
	 * @param points the positions, shaped {@code (N, 3)}
	 * @return one vector for each row
	 */
	private static Vector[] rows(PackedCollection points) {
		return IntStream.range(0, points.getShape().length(0))
				.mapToObj(i -> new Vector(points, i * 3)).toArray(Vector[]::new);
	}

	/**
	 * Adds points to this mesh, which must have none yet, and triangles between them.
	 *
	 * @param points    the points
	 * @param triangles the indices of each triangle's corners in {@code points}
	 */
	private void addTriangles(Vector[] points, int[][] triangles) {
		for (Vector point : points) this.addVector(point);
		for (int[] t : triangles) this.addTriangle(t[0], t[1], t[2]);
	}

  	/**
  	 * Adds the point defined by the specified Vector object to the mesh
  	 * represented by this Mesh object.
  	 * 
  	 * @param p  Vector object to add.
  	 * @return  The unique index of the point to be used when adding triangles.
  	 */
  	public int addVector(Vector p) {
  		if (this.points.add(new Vertex(p)))
  			return (this.points.size() - 1);
  		else
  			return -1;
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
		Vector tn = new Vector(tnp.get().evaluate(), 0);

		if (this.triangles.add(new int[] {p1, p2, p3})) {
			v1.addNormal(tn);
			v2.addNormal(tn);
			v3.addNormal(tn);

			if (clearcache) {
				this.clearIgnoreCache();
				this.clearTriangleCache();
			}

			return (this.triangles.size() - 1);
		} else {
			return -1;
		}
	}
	
	/**
	 * Clears the ignore cache, releasing the flags that track which triangles
	 * should be skipped during intersection tests (e.g., for downsampling or back-face culling),
	 * so that no triangle is flagged until {@link #downsample(double, double)} is called again.
	 */
	public void clearIgnoreCache() {
		if (this.ignore != null) this.ignore.destroy();
		this.ignore = null;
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

		for (int i = 0; i < tcache.length; i++)
			this.tcache[i] = this.getTriangle(i);
	}

	/**
	 * Clears the triangle cache, resetting it to hold the current number of triangles.
	 * The cache will be repopulated on demand as triangles are accessed.
	 */
	public void clearTriangleCache() {
		if (this.vertexData == null)
			this.tcache = new Triangle[this.triangles.size()];
		else
			this.tcache = new Triangle[this.vertexData.getTriangleCount()];
	}
  	
  	/**
  	 * Removes all points stored by this Mesh and adds those stored in the specified array.
  	 * 
  	 * @param p  Array of Vertex objects to add.
  	 */
  	public void setVectors(Vertex[] p) {
  		this.points.clear();
		Collections.addAll(this.points, p);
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
	public Iterator iterateVectors() { return this.points.iterator(); }

	/**
	 * Replaces the triangle connectivity data of this mesh with the specified array.
	 * Each entry is an array of three vertex indices defining one triangle.
	 *
	 * @param data the triangle connectivity data (array of {@code int[3]} index triplets)
	 */
  	public void setTriangleData(int[][] data) {
  		this.triangles.clear();
  		for (int i = 0; i < data.length; i++) this.triangles.add(data[i]);
  		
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
		PackedCollection points = getMeshPointData();
		triangle(cp(points)).into(tdata.traverse(1)).evaluate();
  		return tdata;
	}

	/**
	 * Returns the mesh point data as a packed collection for hardware-accelerated processing.
	 *
	 * <p>When a {@link VertexData} provider is configured the data comes from it; otherwise the
	 * positions of the three vertices of every triangle are copied from the vertex list into a
	 * new collection.</p>
	 *
	 * @return packed collection of vertex positions organized by triangle, shaped
	 *         {@code (N, 3, 3)} for {@code N} triangles
	 */
	public PackedCollection getMeshPointData() {
		if (vertexData != null) {
			return vertexData.getMeshPointData();
		}

		int[][] t = getTriangleData(true);
		Vertex[] v = getVectors(true);
		PackedCollection corners = Vector.table(3, t.length);

		// Host copy loop; tracked as "Kernelize Mesh/DefaultVertexData getMeshPointData triangle-corner gather"
		for (int i = 0; i < t.length; i++) {
			for (int j = 0; j < 3; j++) {
				corners.setFrom(9 * i + 3 * j, v[t[i][j]], 0, 3);
			}
		}

		return corners;
	}

	/**
	 * Returns the triangle connectivity data for this mesh.
	 *
	 * @return the triangle index array, or null if a mesh source is set
	 */
  	public int[][] getTriangleData() {
  		return this.getTriangleData(this.source == null);
  	}

	/**
	 * Returns the triangle connectivity data for this mesh, or null if {@code b} is false.
	 *
	 * @param b true to return the data, false to return null
	 * @return the triangle index array, or null
	 */
  	public int[][] getTriangleData(boolean b) {
  		if (b)
  			return (int[][]) this.triangles.toArray(new int[0][0]);
  		else
  			return null;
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
		Triangle[] t = new Triangle[this.triangles.size()];
		for (int i = 0; i < t.length; i++) t[i] = getTriangle(i);

		return t;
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
		Triangle t = null;
		
		if (this.tcache[face] != null) return this.tcache[face];
		
		if (this.vertexData == null) {
			int[] v = (int[]) this.triangles.get(face);
			
			Vertex v1 = this.points.get(v[0]);
			Vertex v2 = this.points.get(v[1]);
			Vertex v3 = this.points.get(v[2]);
			
			t = new Triangle(v1, v2, v3, Mesh.white.clone());
		} else {
			int[] d = this.vertexData.getTriangle(face);
			t = new Triangle(d[0], d[1], d[2], Mesh.white.clone(), this.vertexData);
		}
		
		t.setParent(this);
		t.setColor(Mesh.white.clone());
		t.setSmooth(this.smooth);
		t.setUseTransform(false);
		t.setInterpolateVertexColor(this.intcolor);
		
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
	 * with the specified probability. The flags are allocated on first use and
	 * accumulate across calls; {@link #clearIgnoreCache()} releases them.
	 * 
	 * @param l  Threshold perimeter value.
	 * @param p  Probability of elimination (0.0 - 1.0).
	 * @return  The number of ignored triangles.
	 */
	public int downsample(double l, double p) {
		int count = this.vertexData == null ? this.triangles.size() : this.vertexData.getTriangleCount();
		if (count == 0) return 0;
		if (this.ignore == null) this.ignore = new PackedCollection(count);

		TraversalPolicy flags = shape(count).traverseEach();
		CollectionProducer small = lessThan(perimeter(cp(getMeshPointData())).reshape(flags),
				c(l), c(1.0), c(0.0));
		CollectionProducer drawn = lessThan(rand(flags), c(p), c(1.0), c(0.0));

		try (PackedCollection eliminated = small.multiply(drawn).evaluate()) {
			greaterThan(cp(this.ignore).add(cp(eliminated)), c(0.0), c(1.0), c(0.0))
					.into(this.ignore).evaluate();
			return (int) Math.round(cp(eliminated).reshape(shape(count)).sum().evaluate().toDouble(0));
		}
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
		return this.extrudeFace(face, new Vector(scale(normal, cp(pack(l))).evaluate(), 0));
	}

	/**
	 * Extrudes the specified face with an offset of the specified vector.
	 *
	 * @param face  Index of triangle to extrude.
	 * @param n  Normal to offset by.
	 * @return  The index of the triangle at the opposite end of the prism that is created by extrusion.
	 */
	public int extrudeFace(int face, Vector n) {
		Vector[] v = this.getTriangle(face).getVertices();
		return this.extrudeFace(this.indexOf(v[0]), this.indexOf(v[1]), this.indexOf(v[2]), n);
	}

	/**
	 * Extrudes the specified face with an offset of the specified vector.
	 *
	 * <p>The three offset vertices are computed together by a single evaluation.
	 * Each edge {@code (pi, pj)} of the face and its offset copy {@code (ai, aj)}
	 * bound a side quad, which is split into {@code (pi, pj, ai)} and
	 * {@code (pj, aj, ai)}.</p>
	 *
	 * @param p1  Index of first point of triangle to extrude.
	 * @param p2  Index of second point of triangle to extrude.
	 * @param p3  Index of third point of triangle to extrude.
	 * @param n  Normal to offset by.
	 * @return  The index of the triangle at the opposite end of the prism that is created by extrusion.
	 */
	public int extrudeFace(int p1, int p2, int p3, Vector n) {
		CollectionProducer corners = points(vertex(p1), vertex(p2), vertex(p3));
		CollectionProducer shift = cp(n).reshape(shape(1, 3));
		PackedCollection offset = corners.add(points(shift, shift, shift)).evaluate();

		int a = this.addVector(new Vector(offset, 0));
		int b = this.addVector(new Vector(offset, 3));
		int c = this.addVector(new Vector(offset, 6));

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

		Mesh mesh = new Mesh();
		try (PackedCollection nodes = mesh.regularGridSurfaceNodes(mesh.cp(heights), nx, ny,
				origin.getX(), origin.getY(), origin.getZ(), spacingX, spacingZ).evaluate()) {
			mesh.addTriangles(rows(nodes), mesh.regularGridSurfaceTriangles(nx, ny));
		}

		return mesh;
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
