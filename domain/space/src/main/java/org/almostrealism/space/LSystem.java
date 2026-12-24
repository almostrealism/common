/*
 * Copyright 2020 Michael Murray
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

package org.almostrealism.space;

import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.ArrayDeque;

/**
 * An L-System (Lindenmayer System) that generates fractal 3D surface arrangements
 * by iteratively applying rewriting rules to a symbol sequence.
 *
 * <p>Rules map symbol objects to arrays (or {@link Statement} lambdas) that replace
 * each symbol during each generation step.  Once the desired number of generations
 * is reached, the symbol sequence can be interpreted as a series of movement and
 * rotation commands that build a list of {@link AbstractSurface} objects placed
 * in 3D space.</p>
 *
 * @author Michael Murray
 */
public class LSystem implements CodeFeatures, ConsoleFeatures {
	/** Symbol that advances the cursor one step in the current direction and places a surface. */
	public static final String STEP = "step";

	/** Symbol that rotates the cursor forward (positive X rotation). */
	public static final String FORWARD = "forward";

	/** Symbol that rotates the cursor backward (negative X rotation). */
	public static final String BACKWARD = "backward";

	/** Symbol that rotates the cursor to the left (negative Z rotation). */
	public static final String LEFT = "left";

	/** Symbol that rotates the cursor to the right (positive Z rotation). */
	public static final String RIGHT = "right";

	/** Symbol that saves the current cursor position and direction onto a stack. */
	public static final String PUSH = "push";

	/** Symbol that restores the cursor position and direction from the stack. */
	public static final String POP = "pop";

	/** Factory interface for producing the next {@link AbstractSurface} in the L-System sequence. */
	public interface SurfaceFactory { AbstractSurface next(AbstractSurface current); }

	/** Interface for dynamic rule evaluation: maps an input object to a replacement symbol array. */
	public interface Statement { String[] evaluate(Object o); }

	/** The rewriting rules that map symbols to replacement sequences. */
	private final Map rules;

	/** Factory that creates the {@link AbstractSurface} objects placed at each STEP. */
	private SurfaceFactory factory;

	/** Rotation applied when the LEFT symbol is encountered. */
	private Vector left;

	/** Rotation applied when the RIGHT symbol is encountered. */
	private Vector right;

	/** Rotation applied when the FORWARD symbol is encountered. */
	private Vector forward;

	/** Rotation applied when the BACKWARD symbol is encountered. */
	private Vector backward;
	
	/**
	 * Constructs an {@link LSystem} with the given rewriting rules and a default rotation angle of 30 degrees.
	 *
	 * @param rules the rewriting rules mapping symbols to replacement sequences
	 */
	public LSystem(Map rules) {
		this.rules = rules;
		this.setAngle(Math.toRadians(30));
	}
	
	/**
	 * Sets the rotation angle used for the LEFT, RIGHT, FORWARD, and BACKWARD directions.
	 *
	 * @param angle the rotation angle in radians
	 */
	public void setAngle(double angle) {
		this.left = new Vector(0.0, 0.0, -angle);
		this.right = new Vector(0.0, 0.0, angle);
		this.forward = new Vector(angle, 0.0, 0.0);
		this.backward = new Vector(-angle, 0.0, 0.0);
	}
	
	/** Sets the rotation vector applied for the LEFT symbol. */
	public void setLeft(Vector left) { this.left = left; }

	/** Sets the rotation vector applied for the RIGHT symbol. */
	public void setRight(Vector right) { this.right = right; }

	/** Sets the rotation vector applied for the FORWARD symbol. */
	public void setForward(Vector forward) { this.forward = forward; }

	/** Sets the rotation vector applied for the BACKWARD symbol. */
	public void setBackward(Vector backward) { this.backward = backward; }

	/** Returns the rotation vector applied for the LEFT symbol. */
	public Vector getLeft() { return this.left; }

	/** Returns the rotation vector applied for the RIGHT symbol. */
	public Vector getRight() { return this.right; }

	/** Returns the rotation vector applied for the FORWARD symbol. */
	public Vector getForward() { return this.forward; }

	/** Returns the rotation vector applied for the BACKWARD symbol. */
	public Vector getBackward() { return this.backward; }

	/** Sets the factory used to create {@link AbstractSurface} objects at each STEP. */
	public void setSurfaceFactory(SurfaceFactory f) { this.factory = f; }

	/** Returns the factory used to create {@link AbstractSurface} objects at each STEP. */
	public SurfaceFactory getSurfaceFactory() { return this.factory; }

	/**
	 * Generates the symbol sequence after the given number of rewriting iterations.
	 *
	 * @param init the initial symbol list
	 * @param itr  the number of iterations to apply
	 * @return the rewritten symbol list
	 */
	public List generate(List init, int itr) {
		if (itr == 0) return init;
		
		List l = new ArrayList();
		
		for (int i = 0; i < init.size(); i++) {
			Object o = init.get(i);
			
			if (this.rules.containsKey(o)) {
				Object[] r;
				
				if (this.rules.get(o) instanceof Statement) {
					r = ((Statement) this.rules.get(o)).evaluate(o);
				} else {
					r = (Object[]) this.rules.get(o);
				}

				Collections.addAll(l, r);
			} else {
				l.add(o);
			}
		}
		
		return this.generate(l, --itr);
	}
	
	/**
	 * Interprets a symbol sequence as a turtle-graphics program and builds
	 * an array of {@link ShadableSurface} objects placed in 3D space.
	 *
	 * <p>The symbols are read on the host only to decide the shape of the turtle's path: each
	 * STEP extends the position graph by the current direction, each turning symbol extends the
	 * direction graph by a rotation, and PUSH/POP save and restore the position and direction
	 * graphs. No arithmetic is done while the sequence is read. The locations of every placed
	 * surface are then computed together by evaluating one graph, so a sequence costs a single
	 * evaluation however many symbols it has.</p>
	 *
	 * <p>A turn is a composition of rotations, which preserve length, so the direction always
	 * has the length of {@code d} and a step needs no rescaling. Rescaling it anyway would put
	 * a length reduction into the path at every step, and each reduction becomes a separate
	 * argument of the kernel that gathers the locations.</p>
	 *
	 * <p>Each turn still contributes computations that {@code Process.optimize} isolates, and
	 * the concatenation that gathers the locations takes one kernel argument per isolated
	 * computation. On a backend with a small argument limit (Metal) a long sequence therefore
	 * exceeds the limit. Concatenation grouping is chosen when the graph is built,
	 * in {@code CollectionConcatenateComputation.create}, rather than by the optimizer with the
	 * compile context, and that framework defect is what this needs fixed; the graph here must
	 * not be split by hand to work around it.</p>
	 *
	 * @param data the symbol sequence to interpret
	 * @param d    the initial movement direction vector, whose length is the step length
	 * @return the array of surfaces placed during interpretation
	 */
	public ShadableSurface[] generate(Object[] data, Vector d) {
		List<AbstractSurface> s = new ArrayList<>();
		List<Producer<PackedCollection>> locations = new ArrayList<>();

		AbstractSurface base = this.factory.next(null);
		Producer<PackedCollection> p = cp(base.getLocation());
		Producer<PackedCollection> dir = cp(d);
		ArrayDeque<Producer<PackedCollection>> pstack = new ArrayDeque<>();
		ArrayDeque<Producer<PackedCollection>> dstack = new ArrayDeque<>();

		Map<String, TransformMatrix[]> turns = Map.of(
				LSystem.FORWARD, turn(this.forward),
				LSystem.BACKWARD, turn(this.backward),
				LSystem.LEFT, turn(this.left),
				LSystem.RIGHT, turn(this.right));

		for (Object symbol : data) {
			if (symbol.equals(LSystem.STEP)) {
				p = add(p, dir);

				AbstractSurface next = this.factory.next(base);
				s.add(next);
				locations.add(reshape(shape(1, 3), p));
				base = next;
			} else if (turns.containsKey(symbol)) {
				dir = rotate(turns.get(symbol), dir);
			} else if (symbol.equals(LSystem.PUSH)) {
				pstack.addFirst(p);
				dstack.addFirst(dir);
			} else if (symbol.equals(LSystem.POP)) {
				p = pstack.removeFirst();
				dir = dstack.removeFirst();
			} else {
				log("Encountered non-terminal: " + symbol);
			}
		}

		if (!s.isEmpty()) {
			PackedCollection placed = concat(shape(s.size(), 3),
					locations.toArray(new Producer[0])).evaluate();

			for (int i = 0; i < s.size(); i++) {
				s.get(i).setLocation(new Vector(placed, i * 3));
			}
		}

		return s.toArray(new ShadableSurface[0]);
	}

	/**
	 * Extends a direction graph by a turn, applying each of the given rotation matrices in order
	 * as an offset transform.
	 *
	 * @param matrices  the rotations of the turn, as {@link #turn(Vector)} builds them
	 * @param direction the direction before the turn
	 * @return the direction after the turn
	 */
	protected Producer<PackedCollection> rotate(TransformMatrix[] matrices, Producer<PackedCollection> direction) {
		Producer<PackedCollection> result = direction;
		for (TransformMatrix matrix : matrices) {
			result = matrix.transform(result, TransformMatrix.TRANSFORM_AS_OFFSET);
		}

		return result;
	}

	/**
	 * Returns the rotations of a turn by the given angles: about the X axis by the X component,
	 * then about the Y axis by the Y component, then about the Z axis by the Z component. The
	 * matrices of a turn are built once per {@link #generate(Object[], Vector) interpretation},
	 * so every occurrence of the same turning symbol reads the same three collections.
	 *
	 * @param rotation the rotation angles about each axis, in radians
	 * @return the three rotation matrices
	 */
	protected TransformMatrix[] turn(Vector rotation) {
		return new TransformMatrix[] {
				TransformMatrix.createRotateXMatrix(rotation.getX()),
				TransformMatrix.createRotateYMatrix(rotation.getY()),
				TransformMatrix.createRotateZMatrix(rotation.getZ())
		};
	}
	
	/**
	 * Returns a single-character string representation of a symbol sequence for debugging.
	 *
	 * @param data the symbol sequence to print
	 * @return a compact string with one character per symbol
	 */
	public static String print(Object[] data) {
		StringBuilder b = new StringBuilder();
		
		for (int i = 0; i < data.length; i++) {
			if (data[i].equals(LSystem.STEP)) {
				b.append("S");
			} else if (data[i].equals(LSystem.FORWARD)) {
				b.append("F");
			} else if (data[i].equals(LSystem.BACKWARD)) {
				b.append("B");
			} else if (data[i].equals(LSystem.LEFT)) {
				b.append("L");
			} else if (data[i].equals(LSystem.RIGHT)) {
				b.append("R");
			} else if (data[i].equals(LSystem.PUSH)) {
				b.append("[");
			} else if (data[i].equals(LSystem.POP)) {
				b.append("]");
			} else {
				b.append(data[i]);
			}
		}
		
		return b.toString();
	}
}
