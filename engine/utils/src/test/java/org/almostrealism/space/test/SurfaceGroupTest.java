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
import org.almostrealism.color.RGB;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.geometry.BoundingSolid;
import org.almostrealism.primitives.CSG;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.space.Mesh;
import org.almostrealism.space.Plane;
import org.almostrealism.space.SurfaceGroup;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Behavioral tests for {@link SurfaceGroup}: child management, parent wiring,
 * iteration, and the operator accessors.
 */
public class SurfaceGroupTest extends TestSuiteBase {

	/** Adding a surface wires its parent back to the group. */
	@Test(timeout = 10000)
	public void addSurfaceSetsParent() {
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		Plane p = new Plane(Plane.XY);
		group.addSurface(p);
		Assert.assertSame(group, p.getParent());
	}

	/**
	 * The color of an untextured surface is its own color, multiplied channel by channel by the
	 * color of its group once it belongs to one: (0.5, 0.8, 1.0) in a group colored
	 * (0.5, 0.25, 1.0) is (0.25, 0.2, 1.0).
	 */
	@Test(timeout = 30000)
	public void groupColorMultipliesChildColor() {
		Sphere child = new Sphere(new Vector(1.0, 0.0, 0.0), 2.0, new RGB(0.5, 0.8, 1.0));
		assertColor(0.5, 0.8, 1.0, child);

		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		group.setColor(new RGB(0.5, 0.25, 1.0));
		group.addSurface(child);
		assertColor(0.25, 0.2, 1.0, child);
	}

	/**
	 * Asserts the color of the given surface at a point on it.
	 *
	 * @param r        the expected red channel
	 * @param g        the expected green channel
	 * @param b        the expected blue channel
	 * @param surface  the surface
	 */
	private void assertColor(double r, double g, double b, Sphere surface) {
		PackedCollection color = surface.getValueAt(vector(3.0, 0.0, 0.0)).evaluate();
		Assert.assertEquals(r, color.toDouble(0), 1e-6);
		Assert.assertEquals(g, color.toDouble(1), 1e-6);
		Assert.assertEquals(b, color.toDouble(2), 1e-6);
	}

	/**
	 * A child of size zero, whose transform is singular, still has a color inside a group: its
	 * own (0.5, 0.8, 1.0) multiplied by the group's (0.5, 0.25, 1.0).
	 */
	@Test(timeout = 30000)
	public void sizeZeroChildHasColor() {
		Sphere child = new Sphere(new Vector(1.0, 0.0, 0.0), 0.0, new RGB(0.5, 0.8, 1.0));
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		group.setColor(new RGB(0.5, 0.25, 1.0));
		group.addSurface(child);
		assertColor(0.25, 0.2, 1.0, child);
	}

	/**
	 * The vertices of every child are moved into the space of the group by the transform of the
	 * child: an octahedron of radius 2 around (5, 0, 0) and one of radius 1 around (0, -4, 0)
	 * together span [-1, 7] by [-5, 2] by [-2, 2].
	 */
	@Test(timeout = 60000)
	public void triangulateMovesChildVertices() {
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		group.addSurface(new Sphere(new Vector(5.0, 0.0, 0.0), 2.0));
		group.addSurface(new Sphere(new Vector(0.0, -4.0, 0.0), 1.0));

		Mesh mesh = group.triangulate();
		Assert.assertEquals(16, mesh.getSurfaceCount());

		BoundingSolid bounds = mesh.calculateBoundingSolid();
		Assert.assertEquals(-1.0, bounds.minX, 1e-5);
		Assert.assertEquals(7.0, bounds.maxX, 1e-5);
		Assert.assertEquals(-5.0, bounds.minY, 1e-5);
		Assert.assertEquals(2.0, bounds.maxY, 1e-5);
		Assert.assertEquals(-2.0, bounds.minZ, 1e-5);
		Assert.assertEquals(2.0, bounds.maxZ, 1e-5);
	}

	/**
	 * The distance to a group is the distance to its nearest child, measured in the space the
	 * group is in: a unit sphere at (2, 0, 0) in a group scaled by 2 and moved to (10, 0, 0) is
	 * a sphere of radius 2 around (14, 0, 0), which is 3 from (14, 5, 0). A group holding a
	 * surface of unknown distance does not know its own.
	 */
	@Test(timeout = 60000)
	public void distanceToNearestChild() {
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		Assert.assertNull(group.distanceTo(vector(0.0, 0.0, 0.0)));

		group.addSurface(new Sphere(new Vector(-20.0, 0.0, 0.0), 1.0));
		group.addSurface(new Sphere(new Vector(2.0, 0.0, 0.0), 1.0));
		group.setLocation(new Vector(10.0, 0.0, 0.0));
		group.setSize(2.0);
		Assert.assertEquals(3.0,
				group.distanceTo(vector(14.0, 5.0, 0.0)).evaluate().toDouble(0), 1e-4);

		group.addSurface(new CSG(new Sphere(), new Sphere(), CSG.UNION));
		Assert.assertNull(group.distanceTo(vector(14.0, 5.0, 0.0)));
	}

	/** The distance to a plane is measured along its normal, from the location it is moved to. */
	@Test(timeout = 60000)
	public void distanceToPlane() {
		int[] types = { Plane.YZ, Plane.XZ, Plane.XY };
		double[] expected = { 1.0, 3.0, 5.0 };

		for (int i = 0; i < types.length; i++) {
			Plane p = new Plane(types[i]);
			p.setLocation(new Vector(2.0, 2.0, 2.0));
			Assert.assertEquals(expected[i],
					p.distanceTo(vector(3.0, 5.0, -3.0)).evaluate().toDouble(0), 1e-5);
		}
	}

	/** Removing a surface clears its parent and shrinks the group. */
	@Test(timeout = 10000)
	public void removeSurfaceClearsParent() {
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		Plane p = new Plane(Plane.XY);
		group.addSurface(p);
		Assert.assertEquals(1L, group.children().count());
		group.removeSurface(0);
		Assert.assertNull(p.getParent());
		Assert.assertEquals(0L, group.children().count());
	}

	/** The group is iterable and exposes its children as a stream. */
	@Test(timeout = 10000)
	public void iterationAndChildren() {
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		group.addSurface(new Plane(Plane.XY));
		group.addSurface(new Plane(Plane.XZ));

		int viaIterator = 0;
		for (ShadableSurface s : group) {
			Assert.assertNotNull(s);
			viaIterator++;
		}
		Assert.assertEquals(2, viaIterator);
		Assert.assertEquals(2L, group.children().count());

		int[] viaForEach = {0};
		group.forEach(s -> viaForEach[0]++);
		Assert.assertEquals(2, viaForEach[0]);
	}

	/** The deprecated array/index accessors reflect the group contents. */
	@Test(timeout = 10000)
	public void deprecatedAccessors() {
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		Plane p = new Plane(Plane.YZ);
		group.addSurface(p);

		Assert.assertEquals(1, group.getSurfaces().length);
		Assert.assertSame(p, group.getSurface(0));
	}

	/** triangulate on an empty group yields a mesh carrying the group's color/porosity. */
	@Test(timeout = 10000)
	public void triangulateEmptyGroup() {
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		Mesh mesh = group.triangulate();
		Assert.assertNotNull(mesh);
		Assert.assertEquals(0, mesh.getTriangleData().length);
	}

	/** get() is unimplemented and returns null; expect() evaluates to zero. */
	@Test(timeout = 10000)
	public void operatorAccessors() {
		SurfaceGroup<ShadableSurface> group = new SurfaceGroup<>();
		Assert.assertNull(group.get());

		PackedCollection expected = group.expect().get().evaluate();
		Assert.assertEquals(0.0, expected.toDouble(0), 1e-9);
	}
}
