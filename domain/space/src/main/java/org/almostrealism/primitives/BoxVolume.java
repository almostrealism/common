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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.physics.Volume;
import org.almostrealism.physics.VolumeFeatures;

import java.util.ArrayList;
import java.util.List;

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
 * walls' intersections, and the normal and surface coordinates are those of the
 * {@link #nearestWall(Producer) nearest wall}, selected inside the kernel by one flag per wall.
 * Only the layout of the walls (their directions and offsets) is worked out when the box is
 * configured.</p>
 *
 * @author Samuel Tepper
 */
public class BoxVolume implements Volume<Object>, VolumeFeatures, CodeFeatures, Destroyable {
	/** One wall: a slab and the position of its centre relative to the centre of the box. */
	private static class Wall implements CodeFeatures {
		/** The slab, centred on its own origin. */
		private final Plane plane;

		/** The outward unit normal of the wall, shaped {@code (3)}. */
		private final PackedCollection normal;

		/** The centre of the wall relative to the centre of the box, shaped {@code (3)}. */
		private final PackedCollection offset;

		/**
		 * Creates a wall.
		 *
		 * @param plane  the slab
		 * @param normal the outward unit normal
		 * @param offset the centre of the wall relative to the centre of the box
		 */
		Wall(Plane plane, PackedCollection normal, PackedCollection offset) {
			this.plane = plane;
			this.normal = normal;
			this.offset = offset;
		}

		/**
		 * Returns the given point relative to the centre of this wall.
		 *
		 * @param x the point relative to the centre of the box
		 * @return the point relative to the wall
		 */
		CollectionProducer local(Producer<PackedCollection> x) {
			return subtract(x, cp(offset));
		}

		/**
		 * Returns the outward unit normal of this wall.
		 *
		 * @return the normal, shaped {@code (3)}
		 */
		CollectionProducer normal() { return cp(normal); }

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
		 * Returns where the given line first meets this wall.
		 *
		 * @param p the position relative to the centre of the box
		 * @param d the direction
		 * @return the distance and the hit flag, shaped {@code (2)}
		 */
		CollectionProducer intersection(Producer<PackedCollection> p, Producer<PackedCollection> d) {
			return plane.intersection(local(p), d);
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
			return plane.spatialCoordinates(uv).add(cp(offset));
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
	 * The directions and offsets of the walls, of which the normals and offsets of
	 * {@link #walls} are views. It is replaced, and the one it replaces destroyed, when the walls
	 * are rebuilt, so a computation built before a change to the box must not be used after it.
	 */
	@Owned
	private PackedCollection layout;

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
	 * Returns the walls, building them from the current dimensions and directions if needed. The
	 * layout of the walls (the box's axes, each wall's normal and the offset of its centre) is one
	 * computation, evaluated once here when the box is configured. The walls are, in order, the
	 * bottom and top (along the normal), the two sides (along the cross product of the
	 * orientation and the normal) and the two ends (along the orientation).
	 *
	 * @return the six walls
	 * @throws IllegalStateException if the normal or orientation is missing, or they are parallel
	 */
	private List<Wall> walls() {
		if (walls != null) return walls;

		if (normal == null || orientation == null) {
			throw new IllegalStateException("The box needs a surface normal and an orientation");
		}

		CollectionProducer n = normalize(vector(normal));
		CollectionProducer facing = vector(orientation);
		CollectionProducer projected = facing.subtract(n.multiply(dotProduct(facing, n)));
		CollectionProducer o = normalize(projected);
		CollectionProducer side = crossProduct(o, n);

		CollectionProducer[] rows = {
				n, o,
				n, n.minus(), side, side.minus(), o, o.minus(),
				n.multiply(height / 2.0), n.multiply(-height / 2.0),
				side.multiply(width / 2.0), side.multiply(-width / 2.0),
				o.multiply(depth / 2.0), o.multiply(-depth / 2.0),
				concat(shape(3), length(projected), c(0.0), c(0.0)) };
		for (int i = 0; i < rows.length; i++) {
			rows[i] = rows[i].reshape(1, 3);
		}

		PackedCollection computed = concat(0, rows).evaluate();
		if (computed.toDouble(3 * (rows.length - 1)) == 0.0) {
			computed.destroy();
			throw new IllegalStateException("The box orientation is parallel to its surface normal");
		}

		if (layout != null) layout.destroy();
		layout = computed;

		double[][] extents = { {width, depth}, {width, depth}, {height, depth}, {height, depth},
				{width, height}, {width, height} };
		List<Wall> built = new ArrayList<>();
		for (int i = 0; i < extents.length; i++) {
			PackedCollection up = layout.range(shape(3), 3 * (i < 4 ? 1 : 0));
			built.add(wall(layout.range(shape(3), 3 * (2 + i)), up, extents[i][0], extents[i][1],
					layout.range(shape(3), 3 * (8 + i))));
		}

		walls = built;
		return walls;
	}

	/**
	 * Creates one wall.
	 *
	 * @param n      the outward unit normal
	 * @param up     the unit direction of the wall's height
	 * @param w      the width
	 * @param h      the height
	 * @param offset the centre of the wall relative to the centre of the box
	 * @return the wall
	 */
	private Wall wall(PackedCollection n, PackedCollection up, double w, double h, PackedCollection offset) {
		Plane plane = new Plane();
		plane.setWidth(w);
		plane.setHeight(h);
		plane.setThickness(wallThickness);
		plane.setOrientation(up.toArray());
		plane.setSurfaceNormal(cp(n));
		return new Wall(plane, n, offset);
	}

	/**
	 * Returns the computation of which wall is nearest the given point, as one flag per wall that
	 * is {@code 1} for that wall alone: among the walls that contain the point if any does,
	 * otherwise among all of them, the one whose middle plane is nearest, the first of equally
	 * near ones. Each flag is a product of comparisons between the walls' keys, so the selection
	 * is element-wise and needs no reduction.
	 *
	 * <p>The key of a wall is its distance, plus a penalty larger than the wall thickness when it
	 * does not contain the point. A wall that contains the point is no further than the thickness
	 * from it, so every containing wall has a smaller key than every other wall, and among walls
	 * that agree on containment the keys keep the order of the distances. The penalty is small, so
	 * single precision resolves the distances it is added to.</p>
	 *
	 * @param x the point relative to the centre of the box
	 * @return the flags, each shaped {@code (1)}
	 */
	protected CollectionProducer[] nearestWall(Producer<PackedCollection> x) {
		List<Wall> all = walls();
		CollectionProducer[] keys = new CollectionProducer[all.size()];
		double penalty = 2.0 * wallThickness + 1.0;

		for (int i = 0; i < all.size(); i++) {
			Wall wall = all.get(i);
			CollectionProducer outside = wall.containment(x).multiply(-1.0).add(1.0);
			CollectionProducer distance = wall.distance(x);
			keys[i] = distance.add(outside.multiply(penalty));
		}

		CollectionProducer[] flags = new CollectionProducer[all.size()];
		for (int i = 0; i < all.size(); i++) {
			CollectionProducer flag = c(1.0);

			for (int j = 0; j < all.size(); j++) {
				if (j == i) continue;
				flag = flag.multiply(greaterThan(keys[j], keys[i], c(1.0), c(0.0), j > i));
			}

			flags[i] = flag;
		}

		return flags;
	}

	/**
	 * Returns {@code 1} where any of the given flags is {@code 1} and {@code 0} where none is.
	 *
	 * @param flags the flags, each {@code 0} or {@code 1}
	 * @return the combined flag
	 */
	private CollectionProducer any(CollectionProducer... flags) {
		CollectionProducer none = c(1.0);
		for (CollectionProducer flag : flags) {
			none = none.multiply(flag.multiply(-1.0).add(1.0));
		}

		return none.multiply(-1.0).add(1.0);
	}

	/**
	 * Returns the value of the wall that the given flags select: the sum of each wall's value
	 * weighted by its flag, exactly one of which is {@code 1}.
	 *
	 * @param flags  one flag per wall
	 * @param values one value per wall
	 * @return the value of the selected wall
	 */
	private CollectionProducer select(CollectionProducer[] flags, CollectionProducer[] values) {
		CollectionProducer result = values[0].multiply(flags[0]);
		for (int i = 1; i < values.length; i++) {
			result = result.add(values[i].multiply(flags[i]));
		}

		return result;
	}

	@Override
	public Producer getValueAt(Producer point) {
		return null;
	}

	/** Returns the outward normal of the {@link #nearestWall(Producer) nearest wall}. */
	@Override
	public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> x) {
		return select(nearestWall(x), walls().stream().map(Wall::normal)
				.toArray(CollectionProducer[]::new));
	}

	/** A point is inside the box when it is inside any of its walls. */
	@Override
	public CollectionProducer containment(Producer<PackedCollection> x) {
		return any(walls().stream()
				.map(wall -> wall.containment(x))
				.toArray(CollectionProducer[]::new));
	}

	/** A line meets the box where it meets the nearest of its walls. */
	@Override
	public CollectionProducer intersection(Producer<PackedCollection> p, Producer<PackedCollection> d) {
		return nearest(walls().stream()
				.map(wall -> wall.intersection(p, d))
				.toArray(CollectionProducer[]::new));
	}

	/**
	 * Returns the point at the given surface coordinates: {@code u} selects the wall, as the class
	 * documentation describes, and the rest of {@code u} and {@code v} are the coordinates on it.
	 */
	@Override
	public CollectionProducer spatialCoordinates(Producer<PackedCollection> uv) {
		List<Wall> all = walls();
		CollectionProducer scaled = c(uv, 0).multiply(all.size());
		CollectionProducer index = bound(floor(scaled), 0.0, all.size() - 1.0);
		CollectionProducer onWall = concat(shape(2), scaled.subtract(index), c(uv, 1));

		CollectionProducer[] flags = new CollectionProducer[all.size()];
		CollectionProducer[] positions = new CollectionProducer[all.size()];
		for (int i = 0; i < all.size(); i++) {
			flags[i] = greaterThan(index, c(i - 0.5), c(1.0), c(0.0))
					.multiply(greaterThan(c(i + 0.5), index, c(1.0), c(0.0)));
			positions[i] = all.get(i).spatialCoordinates(onWall);
		}

		return select(flags, positions);
	}

	/**
	 * Returns the surface coordinates of the given point on the {@link #nearestWall(Producer)
	 * nearest wall}, laid side by side as the class documentation describes.
	 */
	@Override
	public CollectionProducer surfaceCoordinates(Producer<PackedCollection> xyz) {
		List<Wall> all = walls();
		CollectionProducer[] flags = nearestWall(xyz);
		CollectionProducer[] coordinates = new CollectionProducer[all.size()];
		CollectionProducer[] indices = new CollectionProducer[all.size()];
		for (int i = 0; i < all.size(); i++) {
			coordinates[i] = all.get(i).surfaceCoordinates(xyz);
			indices[i] = c((double) i);
		}

		CollectionProducer uv = select(flags, coordinates);
		return concat(shape(2), select(flags, indices).add(c(uv, 0)).divide(all.size()), c(uv, 1));
	}
}
