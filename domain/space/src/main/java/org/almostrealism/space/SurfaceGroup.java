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

import io.almostrealism.code.Constant;
import io.almostrealism.code.Operator;
import io.almostrealism.relation.NodeGroup;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Gradient;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.color.ShaderContext;
import org.almostrealism.geometry.ClosestIntersection;
import org.almostrealism.geometry.ContinuousField;
import org.almostrealism.geometry.Intersectable;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.stream.Stream;
import java.util.stream.StreamSupport;

/**
 * A {@link SurfaceGroup} object allows {@link ShadableSurface} objects to be grouped together.
 * The properties of the {@link SurfaceGroup} object are applied to each of its children.
 * 
 * @author  Michael Murray
 */
public class SurfaceGroup<T extends ShadableSurface> extends AbstractSurface implements NodeGroup<T>, Iterable<T>, ConsoleFeatures {
	/** The ordered list of child surfaces belonging to this group. */
	private final ArrayList<T> surfaces;

	/** Constructs a {@link SurfaceGroup} object with no {@link Gradient} objects. */
	public SurfaceGroup() {
		surfaces = new ArrayList<T>();
		setColor(new RGB(1.0, 1.0, 1.0));
	}
	
	/** Constructs a {@link SurfaceGroup} using the {@link Gradient}s in the specified array. */
	public SurfaceGroup(T[] surfaces) {
		this();
		this.setSurfaces(surfaces);
	}
	
	/**
	 * Replaces all of the {@link Gradient} objects of this {@link SurfaceGroup} object with
	 * those represented by the specified {@link Gradient} array.
	 */
	public void setSurfaces(T[] surfaces) {
		this.surfaces.clear();
		
		for (int i = 0; i < surfaces.length; i++)
			this.addSurface(surfaces[i]);
	}
	
	/**
	 * Adds the specified {@link Gradient} object to this {@link SurfaceGroup} object and
	 * sets its parent to this {@link SurfaceGroup} object (if it is an instance of
	 * {@link AbstractSurface}).
	 */
	public void addSurface(T surface) {
		if (surface instanceof AbstractSurface)
			((AbstractSurface) surface).setParent(this);
//		else if (surface instanceof AbstractSurfaceUI)
//			((AbstractSurfaceUI)surface).setParent(this);
		
		this.surfaces.add(surface);
	}
	
	/**
	 * Removes the Surface object stored at the specified index from this SurfaceGroup object
	 * and sets the parent of the removed Surface object to null (if it is an instance of AbstractSurface).
	 */
	public void removeSurface(int index) {
		if (this.surfaces.get(index) instanceof AbstractSurface)
			((AbstractSurface) this.surfaces.get(index)).setParent(null);
		
		this.surfaces.remove(index);
	}
	
	/**
	 * Returns the {@link ShadableSurface} objects stored by this {@link SurfaceGroup} object as
	 * a {@link ShadableSurface} array.
	 */
	@Deprecated
	public ShadableSurface[] getSurfaces() {
		log("Call to deprecated getSurfaces method");
		return this.surfaces.toArray(new ShadableSurface[0]);
	}

	/**
	 * Returns the {@link ShadableSurface} object stored by this {@link SurfaceGroup} object at
	 * the specified index. Index-based access is how {@link SpacePartition} refers to the
	 * surfaces its tree nodes hold, and subclasses that do not store their surfaces in this
	 * group's list (such as {@link Mesh}) override it to supply them.
	 *
	 * @param index  the index of the surface
	 * @return  the surface at that index
	 */
	public ShadableSurface getSurface(int index) {
		return this.surfaces.get(index);
	}

	/**
	 * Returns the number of surfaces addressable through {@link #getSurface(int)}.
	 * Subclasses that override {@link #getSurface(int)} to supply surfaces stored
	 * elsewhere (such as {@link Mesh}) override this to count them.
	 *
	 * @return  the number of surfaces
	 */
	public int getSurfaceCount() {
		return this.surfaces.size();
	}

	/**
	 * Streams the surfaces of this group in the order of {@link #iterator()}, so a subclass
	 * that supplies its surfaces from elsewhere (such as {@link Mesh}) overrides only
	 * {@link #iterator()} and every form of traversal agrees with {@link #getSurfaceCount()}.
	 *
	 * @return  the surfaces of this group
	 */
	@Override
	public Stream<T> children() { return StreamSupport.stream(spliterator(), false); }

	/**
	 * Returns an iterator over the surfaces of this group, the same surfaces
	 * {@link #getSurface(int)} addresses and {@link #getSurfaceCount()} counts.
	 *
	 * @return  an iterator over the surfaces of this group
	 */
	@Override
	public Iterator<T> iterator() { return surfaces.iterator(); }
	
	/** {@link ShadableSurface#shade(ShaderContext)} */
	@Override
	public Producer<PackedCollection> shade(ShaderContext p) {
		Producer<PackedCollection> color = null;
		
		if (getShaderSet() != null) {
			color = getShaderSet().shade(p, p.getIntersection());
		}
		
		if (getParent() != null) {
			if (color == null) {
				color = getParent().shade(p);
			} else {
				final Producer<PackedCollection> fc = color;
				color = add(fc, getParent().shade(p));
			}
		}
		
		return color;
	}
	
	/**
	 * Computes the surface normal at the given point by identifying which child
	 * surface contains the point and delegating to that child's
	 * {@link #getNormalAt(Producer)} method.
	 *
	 * <p>The children are the surfaces of {@link #iterator()}, so a subclass that
	 * supplies its surfaces from elsewhere (such as {@link Mesh}) is covered too. The
	 * correct child is the one nearest to the point by
	 * {@link ShadableSurface#distanceTo(Producer)}, the earlier one on a tie. A group with a
	 * single child that has a normal uses that child without measuring it.</p>
	 *
	 * <p>The selection is a single computation, {@link #valueOfLeast(List, List)}, so the
	 * normal is chosen inside the kernel for every point evaluated. The children are asked for
	 * their normals in the space of this group, and the transform of this group maps the
	 * selected one to world space.</p>
	 *
	 * @param point a producer for the 3D point, in world space, at which to compute the normal
	 * @return a producer for the surface normal vector, or null if no child supplies a normal
	 * @throws UnsupportedOperationException if more than one child supplies a normal and one of
	 *                                       them does not supply its distance, since the nearest
	 *                                       child then cannot be chosen
	 */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> point) {
		Producer<PackedCollection> p = toLocal(point, true);
		List<T> children = new ArrayList<>();
		List<Producer<PackedCollection>> normals = new ArrayList<>();

		for (T child : this) {
			Producer<PackedCollection> normal = child.getNormalAt(p);
			if (normal == null) continue;
			children.add(child);
			normals.add(normal);
		}

		if (normals.isEmpty()) return null;

		Producer<PackedCollection> selected;

		if (normals.size() == 1) {
			selected = normals.get(0);
		} else {
			List<Producer<PackedCollection>> distances = new ArrayList<>();

			for (T child : children) {
				Producer<PackedCollection> distance = child.distanceTo(p);
				if (distance == null) {
					throw new UnsupportedOperationException(child.getClass().getName()
							+ " does not supply its distance, so the nearest surface cannot be chosen");
				}

				distances.add(distance);
			}

			selected = valueOfLeast(distances, normals);
		}

		TransformMatrix m = getTransform(true);
		return m == null ? selected : m.transform(selected, TransformMatrix.TRANSFORM_AS_NORMAL);
	}

	/**
	 * Returns the distance from a point to the nearest surface of this group.
	 *
	 * @param point  the point in world space
	 * @return a producer for the distance, or null if this group is empty or any of its
	 *         surfaces does not supply its distance
	 */
	@Override
	public Producer<PackedCollection> distanceTo(Producer<PackedCollection> point) {
		Producer<PackedCollection> p = toLocal(point, true);
		Producer<PackedCollection> least = null;

		for (T child : this) {
			Producer<PackedCollection> distance = child.distanceTo(p);
			if (distance == null) return null;
			least = least == null ? distance : min(distance, least);
		}

		return least == null ? null : toWorldDistance(least);
	}

	/**
	 * Returns a {@link Mesh} of the triangles of every surface of this group that can be
	 * triangulated, in the local space of this group. The vertices of each surface are moved
	 * into that space together, by one evaluation of the transform of the surface.
	 *
	 * @return  the mesh
	 */
	@Override
	public Mesh triangulate() {
		Mesh mesh = super.triangulate();

		i: for (Gradient s : this) {
			if (!(s instanceof TriangulatableGeometry)) continue i;

			Mesh m = ((TriangulatableGeometry) s).triangulate();

			Vector[] v = m.getVectors(true);
			int[][] t = m.getTriangleData(true);
			if (v.length == 0) continue i;

			TransformMatrix tm = m.getTransform(true);
			int[] index = new int[v.length];

			try (PackedCollection points = Vector.bank(v.length)) {
				for (int j = 0; j < v.length; j++) points.setFrom(3 * j, v[j], 0, 3);

				PackedCollection moved = tm == null ? points :
						tm.transform(cp(points), TransformMatrix.TRANSFORM_AS_LOCATION).evaluate();
				for (int j = 0; j < v.length; j++) index[j] = mesh.addVector(new Vector(moved, 3 * j));
				if (moved != points) moved.destroy();
			}

			for (int j = 0; j < t.length; j++) {
				mesh.addTriangle(index[t[j][0]], index[t[j][1]], index[t[j][2]]);
			}
		}
		
		return mesh;
	}

	/**
	 * Returns an {@link ContinuousField} that represents the ray-surface intersections
	 * for the AbstractSurface object which is intersected closest to the origin of the ray
	 * (>= 0). If there is no intersection >= 0 along the ray, the field reports a distance of -1.
	 * The candidates are the surfaces of {@link #iterator()}.
	 */
	@Override
	public ContinuousField intersectAt(Producer ray) {
		TransformMatrix m = getTransform(true);
		if (m != null) ray = m.getInverse().transform(ray);
		List<Intersectable> l = new ArrayList<>();
		forEach(l::add);
		return new ClosestIntersection(ray, l);
	}

	@Override
	public Operator<PackedCollection> get() {
		// TODO  Aggregate the operators for each surface some how?
		return null;
	}

	@Override
	public Operator<PackedCollection> expect() {
		// TODO  This isn't right
		return new Constant<>(pack(0.0));
	}
}
