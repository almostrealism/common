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

package org.almostrealism.collect.test;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ComputationBase;
import io.almostrealism.code.Memory;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.collect.CollectionVariable;
import io.almostrealism.collect.DelegatedTraversalOrdering;
import io.almostrealism.collect.IndexSet;
import io.almostrealism.collect.OffsetTraversalOrdering;
import io.almostrealism.collect.RepeatTraversalOrdering;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.Provider;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.DelegatedCollectionProducer;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.IndexMaskTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.CollectionProviderProducer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Tests that a {@link PackedCollection} whose shape carries a {@link TraversalOrdering} is a
 * correct input to computations compiled into kernels: element-wise, reshape, subset, pad and
 * matrix multiplication. Each computation is evaluated on the CPU (native) backend and, where
 * the host provides one, on the GPU (Metal on macOS) backend.
 *
 * <p>The orderings covered are a compact {@link ExplicitIndexTraversalOrdering} (a lookup table
 * in which {@code -1} marks an absent element), an {@link IndexMaskTraversalOrdering} (a mask of
 * the logical indices that are present, searched for each lookup) and a full permutation by an
 * {@link ExplicitIndexTraversalOrdering}. Both of the first two represent the 2x2 matrix
 * {@code [[2, 0], [0, 3]]} holding only its two non-zero values. Every test asserts that the input
 * it builds still carries its ordering, because shape equality ignores the ordering and a lost
 * ordering would otherwise go unnoticed.</p>
 */
public class OrderedCollectionInputTests extends TestSuiteBase {

	/**
	 * Returns the backends to evaluate on: the CPU, and the GPU when one is available.
	 *
	 * @return the compute requirements selecting each backend
	 */
	protected List<ComputeRequirement> backends() {
		List<ComputeRequirement> backends = Stream.of(ComputeRequirement.CPU, ComputeRequirement.GPU)
				.filter(r -> Hardware.getLocalHardware().isAvailable(r))
				.collect(Collectors.toList());
		assertFalse("no backend is available", backends.isEmpty());
		return backends;
	}

	/**
	 * Builds the computation for each backend, evaluates it there, and compares the result with the
	 * expected values.
	 *
	 * @param expected    the expected values of the result, in logical order
	 * @param computation builds a fresh computation to evaluate
	 */
	protected void assertEvaluatesTo(double[] expected, Supplier<CollectionProducer> computation) {
		for (ComputeRequirement backend : backends()) {
			CollectionProducer producer = computation.get();
			((ComputationBase) producer).setComputeRequirements(List.of(backend));

			PackedCollection result = producer.evaluate();
			assertEquals("result size on " + backend, expected.length, result.getShape().getTotalSize());

			double[] actual = result.toArray(0, expected.length);
			for (int i = 0; i < expected.length; i++) {
				assertEquals("element " + i + " on " + backend, expected[i], actual[i]);
			}
		}
	}

	/**
	 * Wraps the given values in a collection read through the given ordering.
	 *
	 * @param shape  the logical shape of the ordered collection
	 * @param values the physical values
	 * @param order  the ordering mapping logical indices to physical positions
	 * @return the ordered collection, which is asserted to carry the ordering
	 */
	protected PackedCollection ordered(TraversalPolicy shape,
									   PackedCollection values, TraversalOrdering order) {
		PackedCollection ordered = new PackedCollection(shape, shape.getDimensions() - 1, values, 0, order);
		assertTrue("the input should carry its ordering", ordered.getShape().getOrder() == order);
		return ordered;
	}

	/** Returns {@code [[2, 0], [0, 3]]} stored compactly by an explicit index table. */
	protected PackedCollection compact() {
		return ordered(shape(2, 2), pack(2.0, 3.0), new ExplicitIndexTraversalOrdering(pack(0, -1, -1, 1)));
	}

	/** Returns {@code [[2, 0], [0, 3]]} stored compactly by a mask of the present indices. */
	protected PackedCollection mask() {
		return ordered(shape(2, 2), pack(2.0, 3.0), new IndexMaskTraversalOrdering(pack(0, 3)));
	}

	/** Returns {@code [30, 10, 40, 20]}, a full permutation of {@code [10, 20, 30, 40]}. */
	protected PackedCollection permutation() {
		return ordered(shape(4), pack(10.0, 20.0, 30.0, 40.0), new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
	}

	/**
	 * A compact explicit-index ordering is read correctly by an element-wise kernel, with the
	 * absent elements reading as zero. This failed to compile before the index table was delivered
	 * to the kernel as an argument.
	 */
	@Test(timeout = 60000)
	public void elementwiseCompactOrdering() {
		PackedCollection compact = compact();
		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(compact)));
	}

	/**
	 * A mask ordering is read correctly by an element-wise kernel: the mask is searched
	 * symbolically inside the kernel rather than on the host.
	 */
	@Test(timeout = 60000)
	public void elementwiseMaskOrdering() {
		PackedCollection mask = mask();
		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(mask)));
	}

	/**
	 * Evaluates element-wise kernels over the compact and mask orderings under an
	 * {@link OperationProfileNode}, saved to {@code results/ordered_collection_input.xml}, so
	 * that the generated source can be inspected: the index table and the mask are read from
	 * kernel arguments rather than folded in on the host.
	 *
	 * @throws IOException if the profile cannot be saved
	 */
	@Test(timeout = 60000)
	public void profiledOrderedInputKernels() throws IOException {
		PackedCollection compact = compact();
		PackedCollection mask = mask();
		OperationProfileNode profile = new OperationProfileNode("ordered_collection_input");
		Hardware.getLocalHardware().assignProfile(profile);

		try {
			assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(compact)));
			assertEvaluatesTo(new double[] { 6.0, 0.0, 0.0, 9.0 }, () -> c(3).multiply(cp(mask)));
		} finally {
			Hardware.getLocalHardware().assignProfile(null);
		}

		profile.save("results/ordered_collection_input.xml");
	}

	/** A full permutation by an explicit index table is read correctly by an element-wise kernel. */
	@Test(timeout = 60000)
	public void elementwisePermutation() {
		PackedCollection permutation = permutation();
		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(permutation)));
	}

	/**
	 * A composition of a compact ordering with a permutation is read correctly by an element-wise
	 * kernel: both index tables are delivered to the kernel, present elements are found through
	 * both of them, and an absent element reads as zero. The permutation table is a view preceded
	 * by the entry {@code 5}, so a kernel that asked the permutation to map the negative position
	 * of an absent element would read past the two stored values instead of producing zero.
	 */
	@Test(timeout = 60000)
	public void elementwiseComposedOrdering() {
		DelegatedTraversalOrdering order = new DelegatedTraversalOrdering(
				new ExplicitIndexTraversalOrdering(pack(0, -1, 1)),
				new ExplicitIndexTraversalOrdering(pack(5, 1, 0).range(shape(2), 1)));
		PackedCollection composed = ordered(shape(3), pack(2.0, 3.0), order);

		assertEvaluatesTo(new double[] { 6.0, 0.0, 4.0 }, () -> c(2).multiply(cp(composed)));
	}

	/** An ordered input combined element-wise with a plain input keeps its own ordering. */
	@Test(timeout = 60000)
	public void elementwiseOrderedAndPlainInputs() {
		PackedCollection compact = compact();
		PackedCollection plain = pack(1.0, 2.0, 3.0, 4.0).reshape(shape(2, 2));
		assertEvaluatesTo(new double[] { 3.0, 2.0, 3.0, 7.0 }, () -> add(cp(compact), cp(plain)));
	}

	/** A reshaped ordered input is read through its ordering. */
	@Test(timeout = 60000)
	public void reshapeOrderedInput() {
		PackedCollection compact = compact();
		PackedCollection mask = mask();
		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(reshape(shape(4), cp(compact))));
		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(reshape(shape(4, 1), cp(mask))));
	}

	/**
	 * A {@link PackedCollection#reshape(TraversalPolicy) reshape} of an ordered collection is a view
	 * whose own shape is regular but whose memory is read through the ordering it inherits from its
	 * delegate. A kernel reading that view must give the values the host reads, not the raw
	 * backing memory.
	 */
	@Test(timeout = 60000)
	public void reshapedOrderedViewInput() {
		PackedCollection compact = compact().reshape(shape(4));
		PackedCollection mask = mask().reshape(shape(4));
		PackedCollection permutation = permutation().reshape(shape(2, 2));
		assertEquals("the host should read the view through its ordering", 3.0, compact.toDouble(3));
		assertEquals(30.0, permutation.toDouble(0));

		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(compact)));
		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(mask)));
		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(permutation)));
	}

	/**
	 * A view created directly over an ordered collection, with a regular shape and no ordering of
	 * its own, inherits the ordering of its delegate. A kernel reading it must give the values the
	 * host reads, including when the view starts part way into the ordered collection.
	 */
	@Test(timeout = 60000)
	public void rawOrderedViewInput() {
		PackedCollection compact = compact();
		PackedCollection permutation = permutation();
		PackedCollection whole = new PackedCollection(shape(4), 0, compact, 0);
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation, 2);
		assertTrue("the view's own shape should be regular", whole.getShape().getOrder() == null);
		assertEquals("the host should read the view through its ordering", 3.0, whole.toDouble(3));
		assertEquals(40.0, tail.toDouble(0));

		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(whole)));
		assertEvaluatesTo(new double[] { 80.0, 40.0 }, () -> c(2).multiply(cp(tail)));
	}

	/**
	 * The view delivered for a range part way into a permutation reads backing positions beyond
	 * the range's own length (element 0 of a two-element range at offset 2 of {@code [2, 0, 3, 1]}
	 * reads position 3), so its delegated length must be the whole extent the permutation
	 * addresses, not the two elements of the range.
	 */
	@Test(timeout = 60000)
	public void offsetPermutationViewKeepsPhysicalLength() {
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation(), 2);
		assertEquals("the range itself covers two elements", 2, tail.getShape().getTotalSize());

		PackedCollection delivered = Provider.valueOf(cp(tail), PackedCollection.class);
		TraversalOrdering order = delivered.getShape().getOrder();
		assertTrue("the delivered view should carry the physical ordering", order != null);
		assertEquals("element 0 should read backing position 3", 3, order.indexOf(0));
		assertEquals("element 1 should read backing position 1", 1, order.indexOf(1));
		assertEquals("the ordering should report the permutation's extent", 4, order.getLength().getAsInt());
		assertEquals("the delegated length should cover every addressed position", 4, delivered.getDelegatedLength());
		assertEquals(40.0, delivered.toDouble(0));
		assertEquals(20.0, delivered.toDouble(1));
	}

	/**
	 * An {@link OffsetTraversalOrdering} shifts every index by its offset, and is identified by that
	 * offset: composed before a closed-form ordering, the composition has a signature that differs
	 * from one offset to another, while composed before an index table it has none.
	 */
	@Test(timeout = 10000)
	public void offsetOrderingShiftsAndIsIdentifiedByItsOffset() {
		OffsetTraversalOrdering two = new OffsetTraversalOrdering(2);
		assertEquals(2, two.getOffset());
		assertEquals(2, two.indexOf(0));
		assertEquals(7, two.indexOf(5));
		assertEquals("offset:2", two.signature());
		assertEquals("offset:0", new OffsetTraversalOrdering(0).signature());
		assertTrue("an offset alone does not bound the memory it addresses", two.getLength().isEmpty());

		TraversalOrdering repeatTwo = two.compose(new RepeatTraversalOrdering(3));
		TraversalOrdering repeatOne = new OffsetTraversalOrdering(1).compose(new RepeatTraversalOrdering(3));
		assertEquals("element 2 shifted by 2 repeats to position 1", 1, repeatTwo.indexOf(2));
		assertEquals(3, repeatTwo.getLength().getAsInt());
		assertNotNull(repeatTwo.signature());
		assertFalse("different offsets must not share a signature",
				repeatTwo.signature().equals(repeatOne.signature()));

		TraversalOrdering table = two.compose(new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		assertTrue("an index table has no signature, so neither does the composition", table.signature() == null);
	}

	/**
	 * Two ranges at different offsets of a collection read through a closed-form ordering have
	 * the same shape, memory and length, and differ only in the offset of their physical ordering.
	 * Their providers must have different signatures, and each must evaluate to its own values,
	 * so that a kernel compiled for one is never reused for the other.
	 */
	@Test(timeout = 60000)
	public void rangesOfRepeatedCollectionAtDifferentOffsets() {
		PackedCollection root = pack(2.0, 3.0, 1.0);
		PackedCollection repeated = new PackedCollection(shape(6), 0, root, 0, new RepeatTraversalOrdering(3));
		PackedCollection fromOne = new PackedCollection(shape(3), 0, repeated, 1);
		PackedCollection fromTwo = new PackedCollection(shape(3), 0, repeated, 2);
		assertEquals("the host should read the range through its ordering", 3.0, fromOne.toDouble(0));
		assertEquals(1.0, fromTwo.toDouble(0));

		String one = Signature.of(cp(fromOne));
		String two = Signature.of(cp(fromTwo));
		assertNotNull(one);
		assertNotNull(two);
		assertFalse("ranges at different offsets must not share a signature", one.equals(two));

		assertEvaluatesTo(new double[] { 6.0, 2.0, 4.0 }, () -> c(2).multiply(cp(fromOne)));
		assertEvaluatesTo(new double[] { 2.0, 4.0, 6.0 }, () -> c(2).multiply(cp(fromTwo)));
		assertEvaluatesTo(new double[] { 6.0, 2.0, 4.0 }, () -> c(2).multiply(cp(fromOne)));
	}

	/**
	 * A view whose own shape carries an ordering over a collection that is itself read through an
	 * ordering is read through both: its physical ordering applies the view's ordering and then the
	 * delegate's, and its provider describes it with that physical ordering, so a kernel reads the
	 * values the host reads, including when the view starts part way into the delegate.
	 */
	@Test(timeout = 60000)
	public void orderedViewOfOrderedCollection() {
		TraversalOrdering reverse = new ExplicitIndexTraversalOrdering(pack(3, 2, 1, 0));
		PackedCollection view = new PackedCollection(shape(4), 0, permutation(), 0, reverse);
		assertTrue("the view should carry its own ordering", view.getShape().getOrder() == reverse);
		assertTrue(view.hasInheritedOrdering());
		assertEquals("the host should read the view through both orderings", 20.0, view.toDouble(0));
		assertEquals(30.0, view.toDouble(3));

		TraversalOrdering physical = view.getPhysicalOrdering();
		assertEquals("element 0 reads logical element 3 of the permutation, stored at 1", 1, physical.indexOf(0));
		assertEquals(2, physical.indexOf(3));
		assertEquals(0, view.getPhysicalOffset());

		CollectionProducer input = cp(view);
		assertEquals("the provider should describe the view with its physical ordering",
				1, input.getShape().getOrder().indexOf(0));
		assertEvaluatesTo(new double[] { 40.0, 80.0, 20.0, 60.0 }, () -> c(2).multiply(cp(view)));

		TraversalOrdering swap = new ExplicitIndexTraversalOrdering(pack(1, 0));
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation(), 2, swap);
		assertEquals(20.0, tail.toDouble(0));
		assertEquals(40.0, tail.toDouble(1));
		assertEquals("element 0 reads logical element 3 of the permutation, stored at 1",
				1, tail.getPhysicalOrdering().indexOf(0));
		assertEvaluatesTo(new double[] { 40.0, 80.0 }, () -> c(2).multiply(cp(tail)));
	}

	/**
	 * The provider of a view with a regular shape over an ordered collection reports the view's own
	 * regular shape, and reads it through the ordering inherited from the collection. A traversal or
	 * a reshape of the provider adds no ordering of its own, so it is read through the same inherited
	 * ordering and gives the values the host reads.
	 */
	@Test(timeout = 60000)
	public void reshapeOfProvidedOrderedView() {
		PackedCollection permutation = permutation().reshape(shape(2, 2));
		assertTrue("the view's own shape should be regular", permutation.getShape().getOrder() == null);

		CollectionProducer input = cp(permutation);
		assertTrue("the provider should keep the view's regular shape", input.getShape().getOrder() == null);
		assertTrue("the provider should read through the inherited ordering",
				((Shape<?>) input).getOrdering() != null);

		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(permutation).traverse(1)));
		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(reshape(shape(4), cp(permutation))));
	}

	/**
	 * A view over a root that owns its memory and reads it through an ordering stays correct
	 * when the root is moved to other memory after the view is provided to a computation: the
	 * same provider reads the values written to the root's new memory, and moving the value the
	 * provider delivers moves the root itself.
	 */
	@Test(timeout = 60000)
	public void reallocatedOrderedRootInput() {
		JVMMemoryProvider jvm = new JVMMemoryProvider();
		TraversalOrdering order = new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1));

		try (PackedCollection root = new PackedCollection(new TraversalPolicy(order, 4))) {
			root.fill(10.0, 20.0, 30.0, 40.0);
			PackedCollection view = new PackedCollection(shape(4), 0, root, 0);
			assertEquals("the host should read the view through its ordering", 30.0, view.toDouble(0));

			Producer<PackedCollection> input = cp(view);
			assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(input));

			Memory before = root.getMem();
			root.reallocate(jvm);
			root.setMem(0, 50.0);
			Assert.assertNotSame(before, root.getMem());
			assertEvaluatesTo(new double[] { 60.0, 100.0, 80.0, 40.0 }, () -> c(2).multiply(input));

			PackedCollection delivered = Provider.valueOf(input, PackedCollection.class);
			delivered.getRootDelegate().reallocate(jvm);
			Assert.assertSame(jvm, root.getMem().getProvider());
			Assert.assertSame(root.getMem(), delivered.getMem());
			assertEquals(50.0, delivered.toDouble(1));
		}
	}

	/**
	 * A view over an ordered collection whose own shape also permutes its dimensions cannot carry
	 * both mappings as a single ordering, so providing it to a computation is refused with a clear
	 * error rather than read as raw backing memory.
	 */
	@Test(timeout = 10000)
	public void permutedOrderedViewIsRefused() {
		PackedCollection permuted = new PackedCollection(shape(2, 2).permute(1, 0), 0, compact(), 0);
		assertFalse("the view's own shape should map its dimensions", permuted.getShape().isRegular());

		try {
			cp(permuted);
			Assert.fail("a permuted view of an ordered collection should be refused");
		} catch (IllegalArgumentException e) {
			assertTrue(e.getMessage(), e.getMessage().contains("ordering"));
		}
	}

	/** A subset of an ordered input selects the logical elements, not the stored ones. */
	@Test(timeout = 60000)
	public void subsetOrderedInput() {
		PackedCollection compact = compact();
		PackedCollection mask = mask();
		PackedCollection permutation = permutation();
		assertEvaluatesTo(new double[] { 0.0, 3.0 }, () -> subset(shape(1, 2), cp(compact), 1, 0));
		assertEvaluatesTo(new double[] { 0.0, 3.0 }, () -> subset(shape(2, 1), cp(mask), 0, 1));
		assertEvaluatesTo(new double[] { 10.0, 40.0 }, () -> subset(shape(2), cp(permutation), 1));
	}

	/** Padding an ordered input surrounds its logical elements with zeros. */
	@Test(timeout = 60000)
	public void padOrderedInput() {
		double[] expected = {
				0.0, 0.0, 0.0, 0.0,
				0.0, 2.0, 0.0, 0.0,
				0.0, 0.0, 3.0, 0.0,
				0.0, 0.0, 0.0, 0.0
		};

		PackedCollection compact = compact();
		PackedCollection mask = mask();
		assertEvaluatesTo(expected, () -> pad(new int[] { 0, 1 }, 1, cp(compact)));
		assertEvaluatesTo(expected, () -> pad(new int[] { 0, 1 }, 1, cp(mask)));
	}

	/** A matrix stored through an ordering is multiplied by a vector correctly. */
	@Test(timeout = 60000)
	public void matmulOrderedInput() {
		PackedCollection antiDiagonal = ordered(shape(2, 2), pack(2.0, 3.0),
				new ExplicitIndexTraversalOrdering(pack(-1, 0, 1, -1)));
		PackedCollection permuted = ordered(shape(2, 2), pack(10.0, 20.0, 30.0, 40.0),
				new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		PackedCollection maskedAntiDiagonal = ordered(shape(2, 2), pack(2.0, 3.0),
				new IndexMaskTraversalOrdering(pack(1, 2)));
		PackedCollection vector = pack(5.0, 7.0);

		assertEvaluatesTo(new double[] { 14.0, 15.0 }, () -> matmul(cp(antiDiagonal), cp(vector)));
		assertEvaluatesTo(new double[] { 220.0, 340.0 }, () -> matmul(cp(permuted), cp(vector)));
		assertEvaluatesTo(new double[] { 14.0, 15.0 }, () -> matmul(cp(maskedAntiDiagonal), cp(vector)));
	}

	/**
	 * Two inputs of equal shape and equal storage, differing only in the index table of their
	 * orderings, give their own results. Shape equality ignores the ordering, so a compiled kernel
	 * reused between them would read the index table it was compiled for.
	 */
	@Test(timeout = 60000)
	public void distinctIndexTablesAreNotConfused() {
		PackedCollection diagonal = compact();
		PackedCollection antiDiagonal = ordered(shape(2, 2), pack(2.0, 3.0),
				new ExplicitIndexTraversalOrdering(pack(-1, 0, 1, -1)));

		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(diagonal)));
		assertEvaluatesTo(new double[] { 0.0, 4.0, 6.0, 0.0 }, () -> c(2).multiply(cp(antiDiagonal)));
		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(diagonal)));
	}

	/**
	 * One provider of an ordered collection, shared by two computations that are both compiled
	 * before either is evaluated, is read through each kernel's own index table argument. The
	 * provider binds its ordering to the arguments of whichever kernel prepared it last, so each
	 * argument variable must keep the ordering it was created with.
	 */
	@Test(timeout = 60000)
	public void sharedOrderedProviderAcrossKernels() {
		CollectionProducer input = cp(compact());

		Evaluable<PackedCollection> product = c(2).multiply(input).get();
		Evaluable<PackedCollection> sum = c(3).add(input).get();

		assertEquals(4.0, product.evaluate().toDouble(0));
		assertEquals(0.0, product.evaluate().toDouble(1));
		assertEquals(6.0, product.evaluate().toDouble(3));
		assertEquals(5.0, sum.evaluate().toDouble(0));
		assertEquals(3.0, sum.evaluate().toDouble(1));
		assertEquals(6.0, sum.evaluate().toDouble(3));
	}

	/**
	 * Returns an {@link ArgumentProvider} whose argument for every input is read through the
	 * given collection, recording each input it is asked for.
	 *
	 * @param argument  the collection through which every argument is read, or {@code null}
	 *                  for arguments that are not traversable
	 * @param requested the list each requested input is added to
	 * @return the provider
	 */
	protected static ArgumentProvider recordingProvider(PackedCollection argument, List<Supplier<?>> requested) {
		return new ArgumentProvider() {
			@Override
			public <T> ArrayVariable<T> getArgument(Supplier<Evaluable<? extends T>> input,
													ArrayVariable<T> delegate, int delegateOffset) {
				requested.add(input);
				return new ArrayVariable<T>(null, "arg", new IntegerConstant(1)) {
					@Override
					public TraversableExpression<?> getTraversableExpression() {
						return argument;
					}
				};
			}
		};
	}

	/**
	 * A provider of an ordered collection binds the ordering to the arguments of the scope that
	 * prepares it each time it is prepared, relying on binding being idempotent: the same manager
	 * yields an ordering that reads the same argument, and a different manager one that reads its
	 * own. The binding is discarded when its arguments are reset. A reshape of the provider reads
	 * through the provider's current binding, while an argument variable created for the provider
	 * keeps the binding it was created with in its shape. A provider of an unordered collection
	 * binds nothing.
	 */
	@Test(timeout = 10000)
	public void providerBindsOrderingForItsScope() {
		List<Supplier<?>> requested = new ArrayList<>();
		ArgumentProvider first = recordingProvider(pack(1, -1, -1, 0), requested);
		ArgumentProvider second = recordingProvider(pack(-1, 1, 0, -1), requested);

		PackedCollection compact = compact();
		TraversalOrdering original = compact.getShape().getOrder();
		CollectionProviderProducer<PackedCollection> input = new CollectionProviderProducer<>(compact);
		Shape<?> reshaped = (Shape<?>) reshape(shape(4), input);
		assertTrue(input.getOrdering() == original);
		assertTrue(reshaped.getOrdering() == original);

		input.prepareScope(first, null);
		TraversalOrdering bound = input.getOrdering();
		assertTrue(bound instanceof ExplicitIndexTraversalOrdering);
		assertFalse(bound == original);
		assertEquals(1, bound.indexOf(0));
		assertEquals(0, bound.indexOf(3));
		assertEquals(2, bound.getLength().getAsInt());
		assertTrue(reshaped.getOrdering() == bound);
		assertTrue("the host shape should keep the unbound ordering", input.getShape().getOrder() == original);

		input.prepareScope(first, null);
		assertEquals(2, requested.size());
		assertTrue("binding again should request the same collection", requested.get(0).equals(requested.get(1)));
		TraversalOrdering rebound = input.getOrdering();
		assertTrue(rebound instanceof ExplicitIndexTraversalOrdering);
		assertEquals("binding again to the same manager should be equivalent", 1, rebound.indexOf(0));
		assertEquals(0, rebound.indexOf(3));
		assertEquals(2, rebound.getLength().getAsInt());

		CollectionVariable variable = new CollectionVariable("v", input, input);
		assertTrue("the variable's shape should carry the bound ordering", variable.getShape().getOrder() == rebound);
		input.prepareScope(second, null);
		assertEquals(3, requested.size());
		assertEquals(-1, input.getOrdering().indexOf(0));
		assertEquals(1, input.getOrdering().indexOf(1));
		assertTrue("the variable should keep the ordering it was created with", variable.getShape().getOrder() == rebound);
		assertTrue(variable.getOrdering() == rebound);

		input.resetArguments();
		assertTrue(input.getOrdering() == original);
		assertTrue(reshaped.getOrdering() == original);

		CollectionProviderProducer<PackedCollection> plain = new CollectionProviderProducer<>(pack(1.0, 2.0));
		plain.prepareScope(first, null);
		assertTrue("an unordered value should have no ordering", plain.getOrdering() == null);
		assertEquals(3, requested.size());
	}

	/**
	 * A direct delegate of a provider delivers the provided value, so it reports the provider's
	 * ordering and preparing it binds that ordering in the provider itself. Any other delegate
	 * delivers a value computed by a kernel of its own, so it binds the ordering of its shape
	 * itself and leaves the wrapped producer unprepared. Resetting the arguments discards either
	 * binding, and a delegate of an unordered value binds nothing.
	 */
	@Test(timeout = 10000)
	public void delegatedProducerBindsOrderingOfDeliveredValue() {
		List<Supplier<?>> requested = new ArrayList<>();
		ArgumentProvider first = recordingProvider(pack(1, -1, -1, 0), requested);
		ArgumentProvider second = recordingProvider(pack(-1, 1, 0, -1), requested);

		PackedCollection compact = compact();
		TraversalOrdering original = compact.getShape().getOrder();

		CollectionProducer provider = cp(compact);
		assertTrue("the wrapped producer should be a provider", Computable.provider(provider));
		DelegatedCollectionProducer direct = new DelegatedCollectionProducer(provider);
		assertTrue(direct.getOrdering() == original);
		direct.prepareScope(first, null);
		assertEquals(1, requested.size());
		assertEquals("the direct delegate should read through the provider's binding", 1, direct.getOrdering().indexOf(0));
		assertTrue(direct.getOrdering() == ((Shape<?>) provider).getOrdering());
		direct.resetArguments();
		assertTrue("resetting should reset the prepared provider", ((Shape<?>) provider).getOrdering() == original);
		assertTrue(direct.getOrdering() == original);

		CollectionProducer wrapped = cp(compact);
		DelegatedCollectionProducer indirect = new DelegatedCollectionProducer(wrapped, false);
		assertTrue(indirect.getOrdering() == original);
		assertEquals(original.getArgumentCount(), indirect.getScopeArgumentCount(Integer.MAX_VALUE));
		indirect.prepareScope(second, null);
		assertEquals(2, requested.size());
		assertEquals(-1, indirect.getOrdering().indexOf(0));
		assertEquals(1, indirect.getOrdering().indexOf(1));
		assertTrue("the wrapped producer should not be prepared", ((Shape<?>) wrapped).getOrdering() == original);
		indirect.resetArguments();
		assertTrue(indirect.getOrdering() == original);

		DelegatedCollectionProducer plain = new DelegatedCollectionProducer(cp(pack(1.0, 2.0)), false);
		plain.prepareScope(first, null);
		assertTrue("an unordered value should have no ordering", plain.getOrdering() == null);
		assertEquals(0, plain.getScopeArgumentCount(Integer.MAX_VALUE));
		assertEquals(2, requested.size());
	}

	/**
	 * A provider of a collection whose ordering reads an index table has no signature, so no kernel
	 * that reads it is reused, while a closed-form ordering contributes its own signature.
	 */
	@Test(timeout = 10000)
	public void orderingSignatures() {
		PackedCollection root = pack(2.0, 3.0, 1.0);
		PackedCollection repeated = new PackedCollection(shape(4, 3), 1, root, 0, new RepeatTraversalOrdering(3));
		PackedCollection plain = new PackedCollection(shape(4, 3));

		assertTrue("an index table ordering should have no signature", Signature.of(cp(compact())) == null);
		assertTrue("a mask ordering should have no signature", Signature.of(cp(mask())) == null);

		String repeatedSignature = Signature.of(cp(repeated));
		assertNotNull(repeatedSignature);
		assertTrue(repeatedSignature, repeatedSignature.contains("repeat:3"));
		assertFalse(repeatedSignature.equals(Signature.of(cp(plain))));
	}

	/**
	 * Membership follows the ordering on the host and through a reshape: an absent element of a
	 * compact ordering is not a member, while a present element is a member even though shape
	 * equality cannot tell the ordered and plain shapes apart. A plain shape's members are the
	 * indices within its size.
	 */
	@Test(timeout = 10000)
	public void membershipFollowsOrdering() {
		PackedCollection compact = compact();
		Producer<PackedCollection> reshaped = reshape(shape(4), cp(compact));
		PackedCollection plain = new PackedCollection(shape(2, 2));

		assertTrue(compact.containsIndex(0).orElseThrow());
		assertFalse(compact.containsIndex(1).orElseThrow());
		assertFalse(compact.containsIndex(2).orElseThrow());
		assertTrue(compact.containsIndex(3).orElseThrow());

		assertTrue(((IndexSet) reshaped).containsIndex(3).orElseThrow());
		assertFalse(((IndexSet) reshaped).containsIndex(1).orElseThrow());

		assertTrue(plain.containsIndex(1).orElseThrow());
		assertFalse(plain.containsIndex(4).orElseThrow());
		assertTrue(cp(plain).containsIndex(3).orElseThrow());
		assertFalse(cp(plain).containsIndex(4).orElseThrow());
		assertFalse(cp(compact).containsIndex(2).orElseThrow());
	}

	/**
	 * A traversable expression that knows nothing of its extent defines a value at every
	 * non-negative index, so membership no longer throws: a negative index (the position of an
	 * absent element) is not a member, and every non-negative index is, however large.
	 */
	@Test(timeout = 10000)
	public void traversableExpressionMembershipIsNonNegative() {
		TraversableExpression<Double> unbounded = new TraversableExpression<>() {
			@Override
			public Expression<Double> getValueAt(Expression<?> index) {
				return new DoubleConstant(1.0);
			}
		};

		assertFalse(unbounded.containsIndex(-1).orElseThrow());
		assertTrue(unbounded.containsIndex(0).orElseThrow());
		assertTrue(unbounded.containsIndex(Integer.MAX_VALUE).orElseThrow());
	}
}
