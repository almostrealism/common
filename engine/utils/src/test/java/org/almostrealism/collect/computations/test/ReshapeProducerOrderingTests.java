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

package org.almostrealism.collect.computations.test;

import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests how a {@link ReshapeProducer} with an explicit shape decides whether the ordering of
 * that shape is the ordering of the reshaped producer or an ordering of its own. The decision
 * is made by equality, so an ordering composed again for another view of the same region is
 * the producer's ordering, while an ordering of a different region is the reshape's own.
 */
public class ReshapeProducerOrderingTests extends TestSuiteBase {

	/**
	 * Returns {@code [30, 10, 40, 20]}, a full permutation of {@code [10, 20, 30, 40]} read
	 * through an explicit index table.
	 *
	 * @return the ordered collection
	 */
	protected PackedCollection permutation() {
		return new PackedCollection(shape(4), 0, pack(10.0, 20.0, 30.0, 40.0), 0,
				new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
	}

	/**
	 * A reshape whose explicit shape carries an ordering equal to, but not the same instance
	 * as, the reshaped producer's ordering reads the producer through the producer's ordering:
	 * it is not given an ordering of its own, so it remains readable as an expression and a
	 * kernel reads the producer's values.
	 */
	@Test(timeout = 60000)
	public void equalOrderingOfAnotherViewIsTheProducerOrdering() {
		PackedCollection ordered = permutation();
		PackedCollection view = ordered.range(shape(3), 1);
		PackedCollection sameRegion = ordered.range(shape(3), 1);

		TraversalOrdering order = view.getShape().getOrder();
		TraversalOrdering rebuilt = sameRegion.getShape().getOrder();
		assertNotNull("the view should carry an ordering", order);
		assertTrue("each view should compose its own ordering", order != rebuilt);
		Assert.assertEquals("orderings of the same region should be equal", order, rebuilt);

		CollectionProducer source = cp(view);
		ReshapeProducer reshape = new ReshapeProducer(sameRegion.getShape(), source);

		assertTrue("the reshape should read through the producer's ordering",
				reshape.getOrdering() == source.getOrdering());
		ReshapeProducer inherited = new ReshapeProducer(shape(3), source);
		assertTrue("a reshape with no ordering should inherit the producer's",
				inherited.getShape().getOrder() == order);
		Assert.assertEquals("the reshape should be as traversable as one inheriting the ordering",
				inherited.isTraversable(), reshape.isTraversable());

		// Reading an element defers to the producer instead of refusing as an own ordering would
		reshape.getValueAt(e(0));

		PackedCollection result = c(2).multiply(reshape).evaluate();
		assertEquals(3, result.getShape().getTotalSize());
		assertEquals(20.0, result.toDouble(0));
		assertEquals(80.0, result.toDouble(1));
		assertEquals(40.0, result.toDouble(2));
	}

	/**
	 * A reshape whose explicit shape carries an ordering that is not equal to the reshaped
	 * producer's ordering has an ordering of its own: it is read from memory through that
	 * ordering and refuses to be read as an expression.
	 */
	@Test(timeout = 60000)
	public void unequalOrderingIsAnOrderingOfItsOwn() {
		PackedCollection ordered = permutation();
		PackedCollection view = ordered.range(shape(3), 1);
		PackedCollection other = ordered.range(shape(3), 0);
		assertFalse("orderings of different regions should differ",
				view.getShape().getOrder().equals(other.getShape().getOrder()));

		Producer<PackedCollection> source = cp(view);
		ReshapeProducer reshape = new ReshapeProducer(other.getShape(), source);

		assertTrue("the reshape should read through its own ordering",
				reshape.getOrdering() == other.getShape().getOrder());
		assertFalse("a reshape with its own ordering is not traversable", reshape.isTraversable());

		try {
			reshape.getValueAt(e(0));
			Assert.fail("a reshape with its own ordering should not be read as an expression");
		} catch (UnsupportedOperationException expected) {
			// The reshape must be read from memory through its ordering
		}
	}
}
