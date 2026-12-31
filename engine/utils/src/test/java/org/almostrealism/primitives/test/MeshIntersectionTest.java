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

package org.almostrealism.primitives.test;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.Intersection;
import org.almostrealism.geometry.Ray;
import org.almostrealism.geometry.computations.RankedChoiceEvaluable;
import org.almostrealism.graph.mesh.TriangleIntersectAt;
import org.almostrealism.hardware.Input;
import org.almostrealism.projection.ThinLensCamera;
import org.almostrealism.space.CachedMeshIntersectionKernel;
import org.almostrealism.space.DefaultVertexData;
import org.almostrealism.space.Mesh;
import org.almostrealism.space.MeshData;
import org.almostrealism.space.Triangle;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests for mesh intersection operations.
 */
public class MeshIntersectionTest extends TestSuiteBase {
	/** Mesh data under test. */
	private MeshData data;

	/** Ray producer for intersection tests. */
	private Producer<Ray> ray;

	/** Width of the test viewport. */
	private int width, height;

	/**
	 * Creates a test mesh with sample triangles.
	 *
	 * @return Mesh with sample triangle data
	 */
	protected Mesh mesh() {
		DefaultVertexData data = new DefaultVertexData(5, 3);
		data.getVertices().set(0, new Vector(0.0, 1.0, 0.0));
		data.getVertices().set(1, new Vector(-1.0, -1.0, 0.0));
		data.getVertices().set(2, new Vector(1.0, -1.0, 0.0));
		data.getVertices().set(3, new Vector(-1.0, 1.0, -1.0));
		data.getVertices().set(4, new Vector(1.0, 1.0, -1.0));
		data.setTriangle(0, 0, 1, 2);
		data.setTriangle(1, 3, 1, 0);
		data.setTriangle(2, 0, 2, 4);

		return new Mesh(data);
	}

	/**
	 * Creates a camera for ray generation.
	 *
	 * @return Camera producer for ray generation
	 */
	protected Producer<Ray> camera() {
		ThinLensCamera c = new ThinLensCamera();
		c.setLocation(new Vector(0.0, 0.0, 10.0));
		c.setViewDirection(new Vector(0.0, 0.0, -1.0));
		c.setProjectionDimensions(c.getProjectionWidth(), c.getProjectionWidth() * 1.6);
		c.setFocalLength(0.05);
		c.setFocus(10.0);
		c.setLensRadius(0.2);

		width = 100;
		height = (int) (c.getProjectionHeight() * (width / c.getProjectionWidth()));
		return (Producer) c.rayAt(v(Pair.shape(), 0), pair(width, height));
	}

	/**
	 * Initializes test fixtures.
	 */
	@Before
	public void init() {
		data = mesh().getMeshData();
		ray = camera();
	}

	/**
	 * Tests mesh intersection at origin.
	 */
	@Test(timeout = 10000)
	@TestProperties(knownIssue = true)
	public void intersectAt() {

		CachedMeshIntersectionKernel kernel = new CachedMeshIntersectionKernel(data, ray);

		PackedCollection input = Pair.bank(width * height);
		pixelPositions(0, 0, width, height, height).get().into(input).evaluate();
		PackedCollection distances = new PackedCollection(shape(input.getCount(), 2));
		kernel.setDimensions(width, height, 1, 1);
		kernel.into(distances).evaluate(input);

		Evaluable<Vector> closestNormal = kernel.getClosestNormal();

		int pos = 0;
		log("distance(" + pos + ") = " + distances.valueAt(pos, 0));
		Assert.assertEquals(-1.0, distances.valueAt(pos, 0), Math.pow(10, -10));

		pos = (height / 2) * width + width / 2;
		log("distance(" + pos + ") = " + distances.valueAt(pos, 0));
		Assert.assertEquals(1.0, distances.valueAt(pos, 0), Math.pow(10, -10));

		Vector n = closestNormal.evaluate(input.get(pos));
		log("normal(" + pos + ") = " + n);
		Assert.assertEquals(0.0, n.toDouble(0), Math.pow(10, -10));
		Assert.assertEquals(0.0, n.toDouble(1), Math.pow(10, -10));
		Assert.assertEquals(1.0, n.toDouble(2), Math.pow(10, -10));

		pos = (height / 2) * width + 3 * width / 8;
		log("distance(" + pos + ") = " + distances.valueAt(pos, 0));
		Assert.assertEquals(1.042412281036377, distances.valueAt(pos, 0), Math.pow(10, -10));

		n = closestNormal.evaluate(input.get(pos));
		log("normal(" + pos + ") = " + n);
		Assert.assertEquals(-0.6666666865348816, n.toDouble(0), Math.pow(10, -10));
		Assert.assertEquals(0.3333333432674408, n.toDouble(1), Math.pow(10, -10));
		Assert.assertEquals(0.6666666865348816, n.toDouble(2), Math.pow(10, -10));
	}

	/**
	 * Tests triangle intersect at kernel.
	 */
	@Test(timeout = 10000)
	public void triangleIntersectAtKernel() {
		PackedCollection in = Ray.bank(1);
		PackedCollection distances = new PackedCollection(shape(1, 2));

		in.set(0, 0.0, 0.0, 1.0, 0.0, 0.0, -1.0);
		TriangleIntersectAt.construct(Input.value(new TraversalPolicy(4, 3), 1),
				(Producer) Input.value(new TraversalPolicy(false, false, 6), 0)).get()
				.into(distances).evaluate(in, data);
		log("distance = " + distances.valueAt(0, 0));
		Assert.assertEquals(1.0, distances.valueAt(0, 0), Math.pow(10, -10));

		PackedCollection out = Pair.bank(1);
		PackedCollection conf = Pair.bank(1);
		conf.set(0, new Pair(1, Intersection.e));
		RankedChoiceEvaluable.highestRank.into(out).evaluate(distances, conf);
		log("highest rank: " + out.get(0));
		Assert.assertEquals(1.0, out.get(0).toDouble(0), Math.pow(10, -10));
		Assert.assertEquals(0.0, out.get(0).toDouble(1), Math.pow(10, -10));
	}
}
