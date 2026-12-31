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

package org.almostrealism.geometry.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.GeometryFeatures;
import org.almostrealism.geometry.Ray;
import org.almostrealism.geometry.ReflectedRay;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks the secondary-ray directions of {@link GeometryFeatures} against Snell's law and the
 * mirror law computed by hand: {@link GeometryFeatures#refract} entering a medium, leaving it,
 * under total internal reflection and with an index of 1, the glossy
 * {@link GeometryFeatures#reflect(Producer, Producer, double)}, and the offset
 * {@link org.almostrealism.geometry.RayFeatures#ray(Producer, Producer, double)}; and the pixel
 * screen positions of {@link GeometryFeatures#pixelPositions(int, int, int, int, int)}.
 *
 * <p>Every case uses the surface normal {@code (0, 0, 1)}; a viewer vector with a positive z
 * component is outside the medium, one with a negative z component is inside it.</p>
 */
public class GeometryFeaturesTest extends TestSuiteBase {
	/** The tolerance for comparing evaluated directions with their analytic values. */
	private static final double EPSILON = 1e-5;

	/**
	 * Evaluates a producer of a 3-component vector.
	 *
	 * @param producer the producer to evaluate
	 * @return the evaluated vector
	 */
	private Vector evaluateVector(Producer<PackedCollection> producer) {
		return new Vector(producer.get().evaluate(), 0);
	}

	/**
	 * Asserts that an evaluated vector equals the expected one, component by component.
	 *
	 * @param label    describes the case, for the failure message
	 * @param expected the expected vector
	 * @param actual   the evaluated vector
	 */
	private void assertVector(String label, Vector expected, Vector actual) {
		Assert.assertEquals(label + " x", expected.getX(), actual.getX(), EPSILON);
		Assert.assertEquals(label + " y", expected.getY(), actual.getY(), EPSILON);
		Assert.assertEquals(label + " z", expected.getZ(), actual.getZ(), EPSILON);
	}

	/**
	 * A ray entering glass (index 1.5) at sin(theta) = 0.6 bends toward the normal to
	 * sin(theta) = 0.4, so its direction of travel is (-0.4, 0, -sqrt(0.84)).
	 */
	@Test(timeout = 60000)
	public void refractEnteringBendsTowardNormal() {
		Vector t = evaluateVector(refract(vector(0.6, 0.0, 0.8), vector(0.0, 0.0, 1.0), 1.5));
		assertVector("entering", new Vector(-0.4, 0.0, -Math.sqrt(0.84)), t);
	}

	/**
	 * A ray leaving glass at sin(theta) = 0.4 bends away from the normal back to
	 * sin(theta) = 0.6: the exit interface undoes the entry, giving (-0.6, 0, 0.8).
	 */
	@Test(timeout = 60000)
	public void refractLeavingBendsAwayFromNormal() {
		Vector t = evaluateVector(refract(vector(0.4, 0.0, -Math.sqrt(0.84)), vector(0.0, 0.0, 1.0), 1.5));
		assertVector("leaving", new Vector(-0.6, 0.0, 0.8), t);
	}

	/**
	 * Inside glass at sin(theta) = 0.8, beyond the critical angle (sin = 1 / 1.5), the ray is
	 * totally internally reflected: it stays inside, mirrored about the boundary, travelling
	 * (-0.8, 0, -0.6).
	 */
	@Test(timeout = 60000)
	public void refractBeyondCriticalAngleReflectsInternally() {
		Vector t = evaluateVector(refract(vector(0.8, 0.0, -0.6), vector(0.0, 0.0, 1.0), 1.5));
		assertVector("total internal reflection", new Vector(-0.8, 0.0, -0.6), t);
	}

	/**
	 * Entering at sin(theta) = 0.8 is not total internal reflection, since a ray entering a
	 * denser medium always refracts: it bends to sin(theta) = 0.8 / 1.5.
	 */
	@Test(timeout = 60000)
	public void refractEnteringAtGrazingAngleStillTransmits() {
		double sin = 0.8 / 1.5;
		Vector t = evaluateVector(refract(vector(0.8, 0.0, 0.6), vector(0.0, 0.0, 1.0), 1.5));
		assertVector("entering steeply", new Vector(-sin, 0.0, -Math.sqrt(1.0 - sin * sin)), t);
	}

	/**
	 * With an index of 1 the ray passes straight through, and the inputs need not be unit
	 * length: the result is the unit incident direction of travel.
	 */
	@Test(timeout = 60000)
	public void refractIndexOneIsUndeflectedAndNormalized() {
		Vector t = evaluateVector(refract(vector(1.8, 0.0, 2.4), vector(0.0, 0.0, 2.0), 1.0));
		assertVector("index 1", new Vector(-0.6, 0.0, -0.8), t);
	}

	/**
	 * With no blur the glossy reflection is the mirror reflection: viewer (0.6, 0, 0.8) about
	 * the normal (0, 0, 1) leaves travelling (-0.6, 0, 0.8).
	 */
	@Test(timeout = 60000)
	public void reflectWithoutBlurIsMirror() {
		Vector r = evaluateVector(reflect(vector(0.6, 0.0, 0.8), vector(0.0, 0.0, 1.0), 0.0));
		assertVector("mirror", new Vector(-0.6, 0.0, 0.8), r);
	}

	/**
	 * A blurred reflection is a unit vector within the angle the blur allows of the mirror
	 * direction. Each tangent offset is at most blur / 2, so the perturbation before
	 * renormalization is at most blur / sqrt(2). Both tangent-frame branches are exercised:
	 * a normal mostly along z and one along x, where the frame is built from a different
	 * helper axis.
	 */
	@Test(timeout = 60000)
	public void reflectWithBlurStaysNearMirror() {
		double blur = 0.2;
		double minCos = Math.cos(Math.atan(blur / Math.sqrt(2.0))) - EPSILON;

		Vector[] viewers = { new Vector(0.6, 0.0, 0.8), new Vector(0.8, 0.6, 0.0) };
		Vector[] normals = { new Vector(0.0, 0.0, 1.0), new Vector(1.0, 0.0, 0.0) };
		Vector[] mirrors = { new Vector(-0.6, 0.0, 0.8), new Vector(0.8, -0.6, 0.0) };

		for (int c = 0; c < viewers.length; c++) {
			Vector r = evaluateVector(reflect(v(viewers[c]), v(normals[c]), blur));

			Assert.assertEquals("case " + c + " length", 1.0, Math.sqrt(r.dotProduct(r)), EPSILON);
			double cos = r.dotProduct(mirrors[c]);
			Assert.assertTrue("case " + c + " deviates too far from the mirror: cos=" + cos, cos >= minCos);
		}
	}

	/**
	 * An offset ray moves its origin the given multiple of its direction and keeps the
	 * direction itself unchanged.
	 */
	@Test(timeout = 60000)
	public void rayOffsetMovesOriginAlongDirection() {
		Ray r = new Ray(ray(vector(1.0, 2.0, 3.0), vector(0.0, 2.0, -4.0), 0.5).get().evaluate(), 0);
		assertVector("origin", new Vector(1.0, 3.0, 1.0), r.getOrigin());
		assertVector("direction", new Vector(0.0, 2.0, -4.0), r.getDirection());
	}

	/**
	 * A {@link ReflectedRay} evaluated over a batch assembles every ray from its own hit point
	 * and its own mirror direction: the second ray's origin is the second point and its
	 * direction is the reflection of the second viewer, not elements of the first ray's
	 * operands or of operands past the end of the batch.
	 */
	@Test(timeout = 60000)
	public void reflectedRayBatchAssemblesEachRay() {
		Producer<PackedCollection> points = v(shape(-1, 3), 0);
		Producer<PackedCollection> viewers = v(shape(-1, 3), 1);
		Producer<PackedCollection> normals = v(shape(-1, 3), 2);

		PackedCollection pointData = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0).reshape(shape(2, 3).traverse(1));
		PackedCollection viewerData = pack(0.6, 0.0, 0.8, 0.0, 0.8, 0.6).reshape(shape(2, 3).traverse(1));
		PackedCollection normalData = pack(0.0, 0.0, 1.0, 0.0, 0.0, 1.0).reshape(shape(2, 3).traverse(1));

		PackedCollection result = new PackedCollection(shape(2, 6).traverse(1));
		reflectedRay(points, viewers, normals, 0.0).into(result.each())
				.evaluate(pointData, viewerData, normalData);

		Ray first = new Ray(result, 0);
		Ray second = new Ray(result, 6);
		assertVector("first origin", new Vector(1.0, 2.0, 3.0), first.getOrigin());
		assertVector("first direction", new Vector(-0.6, 0.0, 0.8), first.getDirection());
		assertVector("second origin", new Vector(4.0, 5.0, 6.0), second.getOrigin());
		assertVector("second direction", new Vector(0.0, -0.8, 0.6), second.getDirection());
	}

	/**
	 * A blurred {@link ReflectedRay} evaluated over a batch perturbs every ray independently.
	 * All rays share the same viewer and normal, so any difference between their
	 * directions comes from the blur alone. Every direction must still be a unit vector within
	 * the angle the blur allows of the mirror direction, keep its own origin, and the batch must
	 * not collapse onto a single shared perturbation.
	 */
	@Test(timeout = 60000)
	public void blurredReflectedRayBatchPerturbsEachRay() {
		int count = 16;
		double blur = 0.2;
		double minCos = Math.cos(Math.atan(blur / Math.sqrt(2.0))) - EPSILON;
		Vector mirror = new Vector(-0.6, 0.0, 0.8);

		Producer<PackedCollection> points = v(shape(-1, 3), 0);
		Producer<PackedCollection> viewers = v(shape(-1, 3), 1);
		Producer<PackedCollection> normals = v(shape(-1, 3), 2);

		PackedCollection pointData = integers(0, count * 3).evaluate().reshape(shape(count, 3).traverse(1));
		PackedCollection viewerData = vector(0.6, 0.0, 0.8).repeat(count).evaluate().reshape(shape(count, 3).traverse(1));
		PackedCollection normalData = vector(0.0, 0.0, 1.0).repeat(count).evaluate().reshape(shape(count, 3).traverse(1));

		PackedCollection result = new PackedCollection(shape(count, 6).traverse(1));
		reflectedRay(points, viewers, normals, blur).into(result.each())
				.evaluate(pointData, viewerData, normalData);

		int distinct = 0;
		Vector first = new Ray(result, 0).getDirection();

		for (int i = 0; i < count; i++) {
			Ray r = new Ray(result, i * 6);
			assertVector("origin " + i, new Vector(3.0 * i, 3.0 * i + 1, 3.0 * i + 2), r.getOrigin());

			Vector d = r.getDirection();
			Assert.assertEquals("ray " + i + " length", 1.0, Math.sqrt(d.dotProduct(d)), EPSILON);
			double cos = d.dotProduct(mirror);
			Assert.assertTrue("ray " + i + " deviates too far from the mirror: cos=" + cos, cos >= minCos);

			if (i > 0 && d.subtract(first).length() > EPSILON) distinct++;
		}

		Assert.assertTrue("every ray in the batch received the same blur perturbation",
				distinct > count / 2);
	}

	/**
	 * The screen positions of a whole 4 by 3 image, the region {@code (0, 0, 4, 3, 3)}: element
	 * {@code k = j * 4 + i} is column {@code i} of row {@code j} counted from the top, so it
	 * holds {@code (i, 2 - j)}; the top row has screen {@code y} 2 and the bottom row 0.
	 */
	@Test(timeout = 60000)
	public void pixelPositionsOfWholeImage() {
		int width = 4;
		int height = 3;
		PackedCollection positions = pixelPositions(0, 0, width, height, height).evaluate();

		Assert.assertEquals(width * height, positions.getShape().length(0));
		Assert.assertEquals(2, positions.getShape().length(1));

		for (int j = 0; j < height; j++) {
			for (int i = 0; i < width; i++) {
				int k = j * width + i;
				Assert.assertEquals("x of " + k, i, positions.toDouble(2 * k), EPSILON);
				Assert.assertEquals("y of " + k, height - 1 - j, positions.toDouble(2 * k + 1), EPSILON);
			}
		}
	}

	/**
	 * A region whose last row is the bottom row of the image is accepted, and its pixels keep
	 * the positions they have in the whole image: the 2 by 2 region at {@code (5, 3)} of an
	 * image 5 rows high holds {@code (5, 1), (6, 1), (5, 0), (6, 0)}.
	 */
	@Test(timeout = 60000)
	public void pixelPositionsOfBottomRegion() {
		PackedCollection positions = pixelPositions(5, 3, 2, 2, 5).evaluate();
		double[] expected = {5, 1, 6, 1, 5, 0, 6, 0};

		for (int n = 0; n < expected.length; n++) {
			Assert.assertEquals("component " + n, expected[n], positions.toDouble(n), EPSILON);
		}
	}

	/**
	 * A region that starts above the top row, or ends below the bottom row, of the image is
	 * refused rather than given screen positions outside the image.
	 */
	@Test(timeout = 60000)
	public void pixelPositionsOutsideImageAreRefused() {
		Assert.assertThrows(IllegalArgumentException.class, () -> pixelPositions(0, -1, 2, 2, 5));
		Assert.assertThrows(IllegalArgumentException.class, () -> pixelPositions(0, 4, 2, 2, 5));
	}
}
