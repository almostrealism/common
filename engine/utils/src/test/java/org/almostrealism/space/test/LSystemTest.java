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
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.space.AbstractSurface;
import org.almostrealism.space.LSystem;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests the turtle interpretation of {@link LSystem#generate(Object[], Vector)}: the locations
 * of the surfaces it places for symbol sequences that step, turn about every axis, save and
 * restore the turtle, and skip a non-terminal.
 *
 * <p>Every expected value was recorded from the host implementation that interpreted the
 * sequence with {@link Vector} arithmetic, one rotation evaluation per turning symbol, before
 * the interpreter was rewritten to build the turtle's path as one graph.</p>
 */
public class LSystemTest extends TestSuiteBase {
	/** The tolerance for comparing coordinates. */
	private static final double TOLERANCE = 1e-6;

	/** The short symbol sequence. */
	private static final Object[] SEQUENCE = {
			LSystem.STEP, LSystem.LEFT, LSystem.STEP, LSystem.PUSH, LSystem.FORWARD,
			LSystem.STEP, LSystem.STEP, LSystem.POP, LSystem.RIGHT, LSystem.STEP,
			"x", LSystem.BACKWARD, LSystem.STEP
	};

	/** The surface locations the host implementation placed for {@link #SEQUENCE}. */
	private static final double[][] EXPECTED = {
			{ 1.0, 4.0, 3.0 },
			{ 2.0, 5.732050807568878, 3.0 },
			{ 3.0, 7.232050807568878, 3.8660254037844384 },
			{ 4.0, 8.732050807568879, 4.732050807568877 },
			{ 2.0, 7.732050807568878, 3.0 },
			{ 2.0, 9.464101615137755, 2.0 }
	};

	/**
	 * Creates an {@link LSystem} whose surfaces are spheres, the first of which (the turtle's
	 * starting point, which is not itself returned) is at (1, 2, 3).
	 *
	 * @param rules the rewriting rules
	 * @return the configured system
	 */
	private LSystem system(Map rules) {
		LSystem l = new LSystem(rules);
		l.setSurfaceFactory(current -> current == null
				? new Sphere(new Vector(1.0, 2.0, 3.0), 0.1) : new Sphere());
		return l;
	}

	/**
	 * Asserts that a generated surface is at the expected location.
	 *
	 * @param expected the expected {x, y, z}
	 * @param surface  the generated surface
	 */
	private void assertLocation(double[] expected, ShadableSurface surface) {
		Vector v = ((AbstractSurface) surface).getLocation();
		assertEquals(expected[0], v.getX(), TOLERANCE);
		assertEquals(expected[1], v.getY(), TOLERANCE);
		assertEquals(expected[2], v.getZ(), TOLERANCE);
	}

	/**
	 * A short sequence places one surface per step, at the locations the host implementation
	 * computed, with the turtle restored after the bracketed branch.
	 */
	@Test(timeout = 120000)
	public void shortSequenceLocations() {
		ShadableSurface[] s = system(new HashMap()).generate(SEQUENCE, new Vector(0.0, 2.0, 0.0));

		assertEquals(EXPECTED.length, s.length);
		for (int i = 0; i < EXPECTED.length; i++) {
			assertLocation(EXPECTED[i], s[i]);
		}
	}

	/**
	 * The factory is given each surface after it has been placed: the locations it reads from the
	 * current surface are the starting point followed by those of all but the last placed surface.
	 */
	@Test(timeout = 120000)
	public void factorySeesPlacedSurfaces() {
		List<Vector> seen = new ArrayList<>();
		LSystem l = new LSystem(new HashMap());
		l.setSurfaceFactory(current -> {
			if (current == null) return new Sphere(new Vector(1.0, 2.0, 3.0), 0.1);
			seen.add(current.getLocation());
			return new Sphere();
		});

		ShadableSurface[] s = l.generate(SEQUENCE, new Vector(0.0, 2.0, 0.0));
		assertEquals(EXPECTED.length, s.length);
		assertEquals(EXPECTED.length, seen.size());

		assertEquals(1.0, seen.get(0).getX(), TOLERANCE);
		assertEquals(2.0, seen.get(0).getY(), TOLERANCE);
		assertEquals(3.0, seen.get(0).getZ(), TOLERANCE);

		for (int i = 1; i < seen.size(); i++) {
			assertEquals(EXPECTED[i - 1][0], seen.get(i).getX(), TOLERANCE);
			assertEquals(EXPECTED[i - 1][1], seen.get(i).getY(), TOLERANCE);
			assertEquals(EXPECTED[i - 1][2], seen.get(i).getZ(), TOLERANCE);
		}
	}

	/**
	 * A sequence with no step places no surface.
	 */
	@Test(timeout = 60000)
	public void noStepPlacesNothing() {
		Object[] seq = { LSystem.LEFT, LSystem.PUSH, LSystem.FORWARD, LSystem.POP };
		assertEquals(0, system(new HashMap()).generate(seq, new Vector(0.0, 1.0, 0.0)).length);
	}

	/**
	 * Three generations of a branching rule (211 symbols, 64 steps) place surfaces at the
	 * locations the host implementation computed.
	 */
	@Test(timeout = 300000)
	public void rewrittenSequenceLocations() {
		Map rules = new HashMap();
		rules.put(LSystem.STEP, new Object[] {
				LSystem.STEP, LSystem.PUSH, LSystem.LEFT, LSystem.STEP, LSystem.POP,
				LSystem.PUSH, LSystem.FORWARD, LSystem.STEP, LSystem.POP, LSystem.RIGHT, LSystem.STEP });
		LSystem l = system(rules);

		List init = new ArrayList();
		init.add(LSystem.STEP);
		Object[] seq = l.generate(init, 3).toArray();
		assertEquals(211, seq.length);

		ShadableSurface[] s = l.generate(seq, new Vector(0.5, 1.0, -0.25));
		assertEquals(64, s.length);

		assertLocation(new double[] { 1.5, 3.0, 2.75 }, s[0]);
		assertLocation(new double[] { 2.433012701892219, 3.616025403784439, 2.5 }, s[1]);
		assertLocation(new double[] { -1.1830127018922187, 6.107050807568878, 2.03349364905389 }, s[32]);
		assertLocation(new double[] { -2.6650635094610977, 2.750000000000001, 1.0 }, s[63]);

		double sx = 0, sy = 0, sz = 0;
		for (ShadableSurface surface : s) {
			Vector v = ((AbstractSurface) surface).getLocation();
			sx += v.getX();
			sy += v.getY();
			sz += v.getZ();
		}

		assertEquals(-130.1802626615577, sx, 64 * TOLERANCE);
		assertEquals(375.59352261916257, sy, 64 * TOLERANCE);
		assertEquals(113.82868880364063, sz, 64 * TOLERANCE);
	}
}
