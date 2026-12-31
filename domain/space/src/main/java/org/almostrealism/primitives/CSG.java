/*
 * Copyright 2018 Michael Murray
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

import io.almostrealism.code.Operator;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.ClosestIntersection;
import org.almostrealism.geometry.ContinuousField;
import org.almostrealism.geometry.Ray;
import org.almostrealism.geometry.TransformMatrix;
import org.almostrealism.space.AbstractSurface;

import java.util.Arrays;

// TODO  Add bounding solid to make intersection calculations faster.

/**
 * A CSG object represents an object produced using a boolean
 * combination of two surfaces. 
 * 
 * @author Mike Murray
 */
public class CSG extends AbstractSurface {
  /** Integer code for boolean union (A + B). */
  public static final int UNION = 1;
  
  /** Integer code for boolean difference (A - B). */
  public static final int DIFFERENCE = 2;
  
  /** Integer code for boolean intersection (A & B). */
  public static final int INTERSECTION = 3;
  
  /** The boolean operation type ({@link #UNION}, {@link #DIFFERENCE}, or {@link #INTERSECTION}). */
  private final int type;

  /** The first (primary) operand surface. */
  private final AbstractSurface sa;

  /** The second (secondary) operand surface. */
  private final AbstractSurface sb;

  	/**
  	 * Constructs a new CSG object using the specified Surface objects.
  	 * 
  	 * @param a  Surface A.
  	 * @param b  Surface B.
  	 * @param type  The type of boolean operation to perform (UNION, DIFFERENCE, INTERSECTION).
  	 * @throws IllegalArgumentException  If the type code is not valid.
  	 */
	public CSG(AbstractSurface a, AbstractSurface b, int type) {
	    if (type < 1 || type > 3) throw new IllegalArgumentException("Illegal type: " + type);
	    
		this.sa = a;
		this.sb = b;
		
		this.type = type;
	}
	
    /** @return  null. */
    @Override
    public Producer<PackedCollection> getNormalAt(Producer<PackedCollection> point) { return null; }

    /**
     * Returns the intersection of the ray with this CSG object. A {@link #UNION} is the
     * {@link ClosestIntersection} of the two operands, composed in the computation graph.
     *
     * <p>{@link #DIFFERENCE} and {@link #INTERSECTION} are not implemented. Each needs the
     * entry and exit distances of both operands, combined by {@link #intervalDifference}
     * or {@link #intervalIntersection}; when implemented, those intervals must be composed
     * from the operands' intersection producers rather than evaluated inside this method.
     *
     * @param ray  the ray producer to intersect
     * @return  the intersection, or {@code null} for an unknown operation code
     * @throws UnsupportedOperationException  for {@link #DIFFERENCE} and {@link #INTERSECTION}
     * @see  org.almostrealism.geometry.Intersectable#intersectAt(Producer)
     */
    @Override
    public ContinuousField intersectAt(Producer ray) {
        TransformMatrix m  = getTransform(true);
        Producer<Ray> r = ray;
        if (m != null) r = (Producer) m.getInverse().transform(r);

        if (this.type == CSG.UNION) {
            return new ClosestIntersection(r, Arrays.asList(this.sa, this.sb));
        } else if (this.type == CSG.DIFFERENCE || this.type == CSG.INTERSECTION) {
            throw new UnsupportedOperationException("CSG type " + this.type + " is not implemented");
        } else {
            return null;
        }
    }

    @Override
    public Operator<PackedCollection> expect() {
        return null;
    }

	/**
	 * Computes the bounding interval {@code [min, max]} over the given intersection distances.
	 *
	 * @param intersect array of intersection distance values
	 * @return a two-element array {@code {min, max}}, or {@code {0.0, 0.0}} if the array is empty
	 */
    public double[] interval(double[] intersect) {
        if (intersect.length <= 0) return new double[] {0.0, 0.0};
        
        double[] o = {intersect[0], intersect[0]};
        
        for (int i = 1; i < intersect.length; i++) {
            if (intersect[i] < o[0])
                o[0] = intersect[i];
            else if (intersect[i] > o[1])
                o[1] = intersect[i];
        }
        
        return o;
    }
    
	/**
	 * Computes the set difference of two intervals ({@code ia} minus {@code ib}).
	 *
	 * <p>The difference is at most two pieces: the part of {@code ia} before {@code ib},
	 * {@code [ia[0], min(ib[0], ia[1])]}, and the part after it,
	 * {@code [max(ib[1], ia[0]), ia[1]]}. A piece that does not exist is reported as
	 * {@code {0, 0}}; a piece of zero length is not distinguished from a missing one, so
	 * callers must treat a {@code {0, 0}} piece as empty.</p>
	 *
	 * @param ia the interval to subtract from
	 * @param ib the interval to subtract
	 * @return a two-element array of two-element intervals representing the difference
	 */
    public double[][] intervalDifference(double[] ia, double[] ib) {
        double[][] o = new double[2][2];

        if (ia[0] >= ib[0]) {
            o[0] = new double[] {0.0, 0.0};
        } else {
            o[0][0] = ia[0];
            o[0][1] = Math.min(ib[0], ia[1]);
        }

        if (ia[1] <= ib[1]) {
            o[1] = new double[] {0.0, 0.0};
        } else {
            o[1][0] = Math.max(ib[1], ia[0]);
            o[1][1] = ia[1];
        }

        return o;
    }
    
	/**
	 * Computes the intersection of two intervals.
	 *
	 * @param ia the first interval
	 * @param ib the second interval
	 * @return a two-element array {@code {max(ia[0], ib[0]), min(ia[1], ib[1])}}
	 */
    public double[] intervalIntersection(double[] ia, double[] ib) {
        return new double[] {Math.max(ia[0], ib[0]), Math.min(ia[1], ib[1])};
    }

    @Override
    public Operator<PackedCollection> get() {
        return null;
    }
}
