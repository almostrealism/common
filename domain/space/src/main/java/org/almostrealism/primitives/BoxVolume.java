/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.primitives;

import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.physics.Volume;
import org.almostrealism.physics.VolumeFeatures;

import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * The six walls of a hollow box centred on the origin, each a {@link Plane} slab, for confining an
 * absorber. Only the walls are inside the volume, not the space they enclose.
 *
 * <p>The box is oriented by its {@link #setSurfaceNormal(double[]) surface normal}, the outward
 * normal of its bottom, and its {@link #setOrientation(double[]) orientation}, which points from its
 * back to its front and is made perpendicular to the normal. The height runs along the normal, the
 * depth along the orientation, and the width along their cross product. The walls are rebuilt
 * whenever a dimension or direction changes.</p>
 *
 * <p>Surface coordinates lay the walls side by side: {@code u} in {@code [i / 6, (i + 1) / 6)}
 * falls on wall {@code i}, in the order bottom, top, the two sides and the two ends, and within a
 * wall the coordinates are the wall's own {@link Plane#getSurfaceCoords(Producer)}.</p>
 *
 * <p>Every query is a computation over all six walls at once: containment is whether any wall
 * contains the point, an intersection the {@link #nearest(CollectionProducer...) nearest} of the
 * intersections with the faces of the walls, and the normal and surface coordinates are those of the
 * {@link #nearestWall(CollectionProducer) nearest wall}, selected by its index.</p>
 *
 * <p>The walls are described along the box's own axes, where their directions and offsets are
 * constants: axis 0 is the normal, axis 1 the cross product of the orientation and the normal and
 * axis 2 the orientation. A query turns its arguments onto those axes with the {@link #axes() axes
 * of the box}, which are part of its computation, and turns a resulting direction or point back.</p>
 *
 * @author Samuel Tepper
 */
public class BoxVolume implements Volume<Object>, VolumeFeatures, CodeFeatures {
	/** One wall: a slab facing along an axis of the box, and its distance from the centre. */
	private static class Wall implements CodeFeatures {
		/** The slab, centred on its own origin, with its directions along the axes of the box. */
		private final Plane plane;

		/** The distance of the middle of the slab from the centre of the box. */
		private final double reach;

		/**
		 * Creates a wall.
		 *
		 * @param axis      the axis of the box the wall faces along
		 * @param direction {@code 1} for the wall facing along the axis, {@code -1} against it
		 * @param upAxis    the axis of the box the height of the wall runs along
		 * @param w         the width of the wall
		 * @param h         the height of the wall
		 * @param thickness the thickness, as passed to {@link Plane#setThickness(double)}
		 * @param reach     the distance of the middle of the wall from the centre of the box
		 */
		Wall(int axis, double direction, int upAxis, double w, double h, double thickness, double reach) {
			this.reach = reach;
			this.plane = new Plane();
			this.plane.setWidth(w);
			this.plane.setHeight(h);
			this.plane.setThickness(thickness);
			this.plane.setSurfaceNormal(vector(i -> i == axis ? direction : 0.0));
			this.plane.setOrientation(vector(i -> i == upAxis ? 1.0 : 0.0));
		}

		/**
		 * Returns the outward unit normal of this wall.
		 *
		 * @return the normal along the axes of the box, shaped {@code (3)}
		 */
		CollectionProducer normal() { return c(plane.getSurfaceNormal()); }

		/**
		 * Returns the centre of this wall relative to the centre of the box.
		 *
		 * @return the centre along the axes of the box, shaped {@code (3)}
		 */
		CollectionProducer offset() { return normal().multiply(reach); }

		/**
		 * Returns the given point relative to the centre of this wall.
		 *
		 * @param x the point relative to the centre of the box
		 * @return the point relative to the wall
		 */
		CollectionProducer local(Producer<PackedCollection> x) { return subtract(x, offset()); }

		/**
		 * Returns whether this wall contains the given point.
		 *
		 * @param x the point relative to the centre of the box
		 * @return {@code 1} inside and {@code 0} outside
		 */
		CollectionProducer containment(Producer<PackedCollection> x) {
			return plane.containment(local(x));
		}

		/**
		 * Returns the unsigned distance from the given point to the middle plane of this wall.
		 *
		 * @param x the point relative to the centre of the box
		 * @return the distance, shaped {@code (1)}
		 */
		CollectionProducer distance(Producer<PackedCollection> x) {
			return abs(plane.elevation(local(x)));
		}

		/**
		 * Returns where the given line meets each face of this wall.
		 *
		 * @param p the position relative to the centre of the box
		 * @param d the direction
		 * @return the distances and the hit flags, each shaped {@code (2)}
		 */
		CollectionProducer[] faces(Producer<PackedCollection> p, Producer<PackedCollection> d) {
			return plane.faces(local(p), d);
		}

		/**
		 * Returns the coordinates on this wall of the given point.
		 *
		 * @param x the point relative to the centre of the box
		 * @return the surface coordinates of the wall, shaped {@code (2)}
		 */
		CollectionProducer surfaceCoordinates(Producer<PackedCollection> x) {
			return plane.surfaceCoordinates(local(x));
		}

		/**
		 * Returns the point at the given coordinates on this wall.
		 *
		 * @param uv the surface coordinates of the wall
		 * @return the point relative to the centre of the box, shaped {@code (3)}
		 */
		CollectionProducer spatialCoordinates(Producer<PackedCollection> uv) {
			return plane.spatialCoordinates(uv).add(offset());
		}
	}

	/** The extent along the cross product of the orientation and the normal. */
	private double width;

	/** The extent along the surface normal. */
	private double height;

	/** The extent along the orientation. */
	private double depth;

	/** The thickness of each wall. */
	private double wallThickness;

	/** The direction from the back of the box to its front. */
	private double[] orientation;

	/** The outward normal of the bottom of the box. */
	private double[] normal;

	/** The walls, built when first needed after a change. */
	private List<Wall> walls;

	/**
	 * Sets the width, the extent along the cross product of the orientation and the normal.
	 *
	 * @param x the width
	 */
	public void setWidth(double x) { this.width = x; this.walls = null; }

	/**
	 * Sets the height, the extent along the surface normal.
	 *
	 * @param x the height
	 */
	public void setHeight(double x) { this.height = x; this.walls = null; }

	/**
	 * Sets the depth, the extent along the orientation.
	 *
	 * @param x the depth
	 */
	public void setDepth(double x) { this.depth = x; this.walls = null; }

	/**
	 * Sets the direction from the back of the box to its front.
	 *
	 * @param x {x, y, z}, not parallel to the surface normal
	 */
	public void setOrientation(double[] x) { this.orientation = x; this.walls = null; }

	/**
	 * Sets the outward normal of the bottom of the box.
	 *
	 * @param x {x, y, z}
	 */
	public void setSurfaceNormal(double[] x) { this.normal = x; this.walls = null; }

	/**
	 * Sets the thickness of each wall, as passed to {@link Plane#setThickness(double)}.
	 *
	 * @param x the wall thickness
	 */
	public void setWallThickness(double x) { this.wallThickness = x; this.walls = null; }

	/**
	 * Returns the direction from the back of the box to its front.
	 *
	 * @return {x, y, z}
	 */
	public double[] getOrientation() { return this.orientation; }

	/**
	 * Returns the outward normal of the bottom of the box.
	 *
	 * @return {x, y, z}
	 */
	public double[] getSurfaceNormal() { return this.normal; }

	/**
	 * Returns the width.
	 *
	 * @return the width
	 */
	public double getWidth() { return this.width; }

	/**
	 * Returns the height.
	 *
	 * @return the height
	 */
	public double getHeight() { return this.height; }

	/**
	 * Returns the depth.
	 *
	 * @return the depth
	 */
	public double getDepth() { return this.depth; }

	/**
	 * Returns the thickness of each wall.
	 *
	 * @return the wall thickness
	 */
	public double getWallThickness() { return this.wallThickness; }

	/**
	 * Returns the walls, building them from the current dimensions if needed. The walls are, in
	 * order, the bottom and top (along the normal), the two sides (along the cross product of the
	 * orientation and the normal) and the two ends (along the orientation).
	 *
	 * @return the six walls
	 */
	private List<Wall> walls() {
		if (walls != null) return walls;

		walls = List.of(
				new Wall(0, 1.0, 2, width, depth, wallThickness, height / 2.0),
				new Wall(0, -1.0, 2, width, depth, wallThickness, height / 2.0),
				new Wall(1, 1.0, 2, height, depth, wallThickness, width / 2.0),
				new Wall(1, -1.0, 2, height, depth, wallThickness, width / 2.0),
				new Wall(2, 1.0, 0, width, height, wallThickness, depth / 2.0),
				new Wall(2, -1.0, 0, width, height, wallThickness, depth / 2.0));
		return walls;
	}

	/**
	 * Rejects directions that cannot orient the box: the two configured directions must both be
	 * present and must not be parallel, which they are when their components are proportional.
	 *
	 * @throws IllegalStateException if the normal or orientation is missing, or they are parallel
	 */
	private void requireDirections() {
		if (normal == null || orientation == null) {
			throw new IllegalStateException("The box needs a surface normal and an orientation");
		}

		if (normal[0] * orientation[1] == normal[1] * orientation[0]
				&& normal[1] * orientation[2] == normal[2] * orientation[1]
				&& normal[2] * orientation[0] == normal[0] * orientation[2]) {
			throw new IllegalStateException("The box orientation is parallel to its surface normal");
		}
	}

	/**
	 * Returns the computation of the axes of the box as the rows of a matrix: the surface normal,
	 * the cross product of the orientation and the normal, and the orientation made perpendicular
	 * to the normal, each of unit length. The product of this matrix and a point is the point along
	 * the axes of the box, and the product of a row of coordinates along those axes and this matrix
	 * is the point they describe.
	 *
	 * <p>The cross product of the orientation and the normal depends only on the part of the
	 * orientation that is perpendicular to the normal, and the cross product of the normal with it
	 * is that part, scaled, so the three rows only need to be brought to unit length together.</p>
	 *
	 * @return the axes, shaped {@code (3, 3)}
	 * @throws IllegalStateException if the normal or orientation is missing, or they are parallel
	 */
	private CollectionProducer axes() {
		requireDirections();

		CollectionProducer n = vector(normal);
		CollectionProducer side = crossProduct(vector(orientation), n);
		return normalize(concat(n, side, crossProduct(n, side)).reshape(3, 3));
	}

	/**
	 * Returns the given point or direction along the {@link #axes() axes of the box}.
	 *
	 * @param x the point or direction, shaped {@code (3)}
	 * @return its components along the axes, shaped {@code (3)}
	 */
	private CollectionProducer toAxes(Producer<PackedCollection> x) {
		return matmul(axes(), x).reshape(3);
	}

	/**
	 * Returns the point or direction with the given components along the {@link #axes() axes of
	 * the box}, the inverse of {@link #toAxes(Producer)}.
	 *
	 * @param components the components along the axes, shaped {@code (3)}
	 * @return the point or direction, shaped {@code (3)}
	 */
	private CollectionProducer fromAxes(CollectionProducer components) {
		return matmul(components.reshape(1, 3), axes()).reshape(3);
	}

	/**
	 * Returns the computation of which wall is nearest the given point: among the walls that
	 * contain the point if any does, otherwise among all of them, the one whose middle plane is
	 * nearest, the first of equally near ones.
	 *
	 * <p>The key of a wall is its distance, plus a penalty larger than the wall thickness when it
	 * does not contain the point. A wall that contains the point is no further than the thickness
	 * from it, so every containing wall has a smaller key than every other wall, and among walls
	 * that agree on containment the keys keep the order of the distances. The penalty is small, so
	 * single precision resolves the distances it is added to.</p>
	 *
	 * @param x the point along the axes of the box
	 * @return the index of the wall, shaped {@code (1)}
	 */
	private CollectionProducer nearestWall(CollectionProducer x) {
		double penalty = 2.0 * wallThickness + 1.0;
		return indexOfMin(perWall(wall ->
				wall.distance(x).add(wall.containment(x).multiply(-1.0).add(1.0).multiply(penalty))));
	}

	/**
	 * Returns one value for every wall, in the order of the walls.
	 *
	 * @param value the computation of the value of a wall, shaped {@code (n)}
	 * @return the values one after another, shaped {@code (6 n)}
	 */
	private CollectionProducer perWall(Function<Wall, CollectionProducer> value) {
		return concat(walls().stream().map(value).toArray(CollectionProducer[]::new));
	}

	/**
	 * The box carries no value field, so this returns null.
	 *
	 * @param point ignored
	 * @return null
	 */
	@Override
	public Producer getValueAt(Producer point) {
		return null;
	}

	/** Returns the outward normal of the {@link #nearestWall(CollectionProducer) nearest wall}. */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> x) {
		return fromAxes(rows(shape(3), perWall(Wall::normal), nearestWall(toAxes(x))));
	}

	/** A point is inside the box when it is inside any of its walls. */
	@Override
	public CollectionProducer containment(Producer<PackedCollection> x) {
		CollectionProducer point = toAxes(x);
		return max(perWall(wall -> wall.containment(point)));
	}

	/** A line meets the box where it meets the nearest of the faces of its walls. */
	@Override
	public CollectionProducer intersection(Producer<PackedCollection> p, Producer<PackedCollection> d) {
		CollectionProducer position = toAxes(p);
		CollectionProducer direction = toAxes(d);
		return nearest(walls().stream()
				.flatMap(wall -> Stream.of(wall.faces(position, direction)))
				.toArray(CollectionProducer[]::new));
	}

	/**
	 * Returns the point at the given surface coordinates: {@code u} selects the wall, as the class
	 * documentation describes, and the rest of {@code u} and {@code v} are the coordinates on it.
	 */
	@Override
	public CollectionProducer spatialCoordinates(Producer<PackedCollection> uv) {
		int count = walls().size();
		CollectionProducer scaled = c(uv, 0).multiply(count);
		CollectionProducer index = bound(floor(scaled), 0.0, count - 1.0);
		CollectionProducer onWall = concat(shape(2), scaled.subtract(index), c(uv, 1));
		return fromAxes(rows(shape(3), perWall(wall -> wall.spatialCoordinates(onWall)), index));
	}

	/**
	 * Returns the surface coordinates of the given point on the {@link
	 * #nearestWall(CollectionProducer) nearest wall}, laid side by side as the class documentation
	 * describes.
	 */
	@Override
	public CollectionProducer surfaceCoordinates(Producer<PackedCollection> xyz) {
		CollectionProducer point = toAxes(xyz);
		CollectionProducer index = nearestWall(point);
		CollectionProducer uv = rows(shape(2), perWall(wall -> wall.surfaceCoordinates(point)), index);
		return concat(shape(2), index.add(c(uv, 0)).divide(walls().size()), c(uv, 1));
	}
}
