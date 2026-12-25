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
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.geometry.BoundingSolid;
import org.almostrealism.geometry.ContinuousField;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.space.SpacePartition;
import org.almostrealism.space.Triangle;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Behavioral tests for {@link SpacePartition}, verifying the tree-loaded state
 * transition and BSP construction over triangle surfaces.
 */
public class SpacePartitionTest extends TestSuiteBase {

	/**
	 * Builds a partition containing two non-degenerate triangles.
	 *
	 * @return the populated partition
	 */
	private SpacePartition<Triangle> twoTriangles() {
		SpacePartition<Triangle> partition = new SpacePartition<>();
		partition.addSurface(new Triangle(new Vector(0.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(0.0, 1.0, 0.0)));
		partition.addSurface(new Triangle(new Vector(2.0, 0.0, 0.0),
				new Vector(3.0, 0.0, 0.0), new Vector(2.0, 1.0, 0.0)));
		return partition;
	}

	/** A partition reports no tree until one is explicitly built. */
	@Test(timeout = 30000)
	public void treeNotLoadedInitially() {
		SpacePartition<Triangle> partition = twoTriangles();
		Assert.assertFalse(partition.isTreeLoaded());
	}

	/** loadTree builds the BSP tree, flipping the loaded state to true. */
	@Test(timeout = 30000)
	public void loadTreeMarksLoaded() {
		SpacePartition<Triangle> partition = twoTriangles();
		partition.loadTree();
		Assert.assertTrue(partition.isTreeLoaded());
	}

	/** loadTree(count) builds a tree using an explicit surface count. */
	@Test(timeout = 30000)
	public void loadTreeWithExplicitCount() {
		SpacePartition<Triangle> partition = twoTriangles();
		partition.loadTree(2);
		Assert.assertTrue(partition.isTreeLoaded());
	}

	/**
	 * loadTree asks each surface for its extent once, however deep in the tree the surface is
	 * stored: a small sphere far from every splitting plane descends to the deepest level.
	 */
	@Test(timeout = 30000)
	public void loadTreeReadsEachExtentOnce() {
		int[] calls = new int[1];
		SpacePartition<ShadableSurface> partition = new SpacePartition<>();
		partition.addSurface(new Sphere(new Vector(10.0, 10.0, 10.0), 0.5) {
			@Override
			public BoundingSolid calculateBoundingSolid() {
				calls[0]++;
				return super.calculateBoundingSolid();
			}
		});

		partition.loadTree();
		Assert.assertEquals(1, calls[0]);
		Assert.assertEquals(0, partition.getRootSurfaceIndices().length);
	}

	/**
	 * After the tree is loaded, a ray that hits the triangle stored at the root
	 * (it touches the root YZ plane) and a ray that hits the triangle routed to a
	 * child node both report the hit point on that triangle.
	 */
	@Test(timeout = 30000)
	public void intersectAtAfterLoadFindsHit() {
		SpacePartition<Triangle> partition = twoTriangles();
		partition.loadTree();

		assertHit(partition, 0.2, 0.2);
		assertHit(partition, 2.2, 0.2);
	}

	/**
	 * A triangle that straddles the root YZ plane is stored at the root; once the
	 * tree is loaded it must be found by rays on the negative side of the plane
	 * and by rays on the positive side.
	 */
	@Test(timeout = 30000)
	public void spanningTriangleFoundFromBothSides() {
		SpacePartition<Triangle> partition = new SpacePartition<>();
		partition.addSurface(new Triangle(new Vector(-1.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(1.0, 1.0, 0.0)));
		partition.addSurface(new Triangle(new Vector(2.0, 0.0, 0.0),
				new Vector(3.0, 0.0, 0.0), new Vector(2.0, 1.0, 0.0)));
		partition.loadTree();
		Assert.assertArrayEquals(new int[] {0}, partition.getRootSurfaceIndices());

		assertHit(partition, -0.5, 0.1);
		assertHit(partition, 0.5, 0.1);
	}

	/**
	 * Surfaces other than triangles are partitioned by the extent they report. The root
	 * splits on the YZ plane x = 0: the unit sphere at x = 3 spans [2, 4] and the unit
	 * sphere at x = -3 spans [-4, -2], so both go to children, while the unit sphere at the
	 * origin spans [-1, 1], crosses the plane, and is the only surface held at the root.
	 */
	@Test(timeout = 30000)
	public void spheresArePartitionedByExtent() {
		SpacePartition<ShadableSurface> partition = new SpacePartition<>();
		partition.addSurface(new Sphere(new Vector(3.0, 0.0, 0.0), 1.0));
		partition.addSurface(new Sphere(new Vector(-3.0, 0.0, 0.0), 1.0));
		partition.addSurface(new Sphere(new Vector(0.0, 0.0, 0.0), 1.0));
		partition.loadTree();

		Assert.assertArrayEquals(new int[] {2}, partition.getRootSurfaceIndices());
	}

	/**
	 * A partition moved away from the origin intersects a loaded tree in its local space,
	 * exactly as the linear search does: for a ray over the moved triangle, the loaded
	 * tree and the unloaded partition must report the same hit point.
	 */
	@Test(timeout = 30000)
	public void translatedLoadedTreeMatchesLinearSearch() {
		SpacePartition<Triangle> linear = twoTriangles();
		linear.setLocation(new Vector(10.0, 0.0, 0.0));

		SpacePartition<Triangle> loaded = twoTriangles();
		loaded.setLocation(new Vector(10.0, 0.0, 0.0));
		loaded.loadTree();
		Assert.assertNotNull(loaded.getTransform(true));

		PackedCollection expected = linear.intersectAt(ray(10.2, 0.2, 5.0, 0.0, 0.0, -1.0))
				.get(0).get().evaluate();
		PackedCollection actual = loaded.intersectAt(ray(10.2, 0.2, 5.0, 0.0, 0.0, -1.0))
				.get(0).get().evaluate();

		Assert.assertNotNull(expected);
		Assert.assertNotNull(actual);
		for (int i = 0; i < 3; i++) {
			Assert.assertEquals(expected.toDouble(i), actual.toDouble(i), 1e-5);
		}
	}

	/**
	 * Casts a ray straight down the Z axis from {@code (x, y, 5)} and asserts that
	 * the partition reports the hit at {@code (x, y, 0)}, the plane of every test triangle.
	 *
	 * @param partition the partition to intersect
	 * @param x         the X coordinate of the ray
	 * @param y         the Y coordinate of the ray
	 */
	private void assertHit(SpacePartition<Triangle> partition, double x, double y) {
		ContinuousField field = partition.intersectAt(ray(x, y, 5.0, 0.0, 0.0, -1.0));
		Assert.assertNotNull(field);

		PackedCollection hit = field.get(0).get().evaluate();
		Assert.assertNotNull(hit);
		Assert.assertEquals(x, hit.toDouble(0), 1e-5);
		Assert.assertEquals(y, hit.toDouble(1), 1e-5);
		Assert.assertEquals(0.0, hit.toDouble(2), 1e-5);
	}

	/**
	 * A triangle whose first vertex is on the negative side of the root YZ plane
	 * and whose other vertices are on the positive side spans the plane, so
	 * loadTree must store it at the root. A triangle entirely on the positive
	 * side must be routed to a child instead.
	 */
	@Test(timeout = 30000)
	public void spanningTriangleStoredAtRoot() {
		SpacePartition<Triangle> partition = new SpacePartition<>();
		partition.addSurface(new Triangle(new Vector(-1.0, 0.0, 0.0),
				new Vector(1.0, 0.0, 0.0), new Vector(1.0, 1.0, 0.0)));
		partition.addSurface(new Triangle(new Vector(2.0, 0.0, 0.0),
				new Vector(3.0, 0.0, 0.0), new Vector(2.0, 1.0, 0.0)));
		partition.loadTree();

		Assert.assertArrayEquals(new int[] {0}, partition.getRootSurfaceIndices());
	}

	/** Before a tree is loaded, no root surface indices are reported. */
	@Test(timeout = 30000)
	public void rootSurfaceIndicesNullBeforeLoad() {
		Assert.assertNull(twoTriangles().getRootSurfaceIndices());
	}

	/**
	 * Without a loaded tree, intersectAt falls back to the linear search of
	 * {@link org.almostrealism.space.SurfaceGroup} rather than failing.
	 */
	@Test(timeout = 30000)
	public void intersectAtWithoutTreeFallsBackToLinearSearch() {
		SpacePartition<Triangle> partition = twoTriangles();
		ContinuousField field = partition.intersectAt(ray(0.0, 0.0, 5.0, 0.0, 0.0, -1.0));
		Assert.assertNotNull(field);
		Assert.assertFalse(partition.isTreeLoaded());
	}
}
