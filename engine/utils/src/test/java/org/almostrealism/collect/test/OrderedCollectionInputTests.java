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
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.collect.CollectionVariable;
import io.almostrealism.collect.DefaultTraversalOrdering;
import io.almostrealism.collect.DelegatedTraversalOrdering;
import io.almostrealism.collect.IndexSet;
import io.almostrealism.collect.RepeatTraversalOrdering;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CompressedRowTraversalOrdering;
import org.almostrealism.collect.DelegatedCollectionProducer;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.IndexMaskTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.SplitIndexTraversalOrdering;
import org.almostrealism.collect.computations.CollectionProviderProducer;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalInt;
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
	 * Asserts the single contract of a {@link PackedCollection}'s memory ordering: every element
	 * {@code i} the host reads is stored at {@code getOffset() + getMemOrdering().indexOf(i)}, or is
	 * absent and reads as zero where that position is negative.
	 *
	 * @param expected the logical values of the collection
	 * @param data     the collection, which must read its memory through an ordering
	 */
	protected void assertReadsThroughMemOrdering(double[] expected, PackedCollection data) {
		TraversalOrdering order = data.getMemOrdering();
		assertNotNull("the collection should read its memory through an ordering", order);

		for (int i = 0; i < expected.length; i++) {
			int position = order.indexOf(i);
			double stored = position < 0 ? 0.0 : data.getMem().toDouble(data.getOffset() + position);
			assertEquals("element " + i + " in memory", expected[i], stored);
			assertEquals("element " + i + " on the host", expected[i], data.toDouble(i));
			assertEquals("element " + i + " as an expression", expected[i],
					data.getValueAt(new IntegerConstant(i)).doubleValue().orElseThrow());
		}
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
		assertTrue("the view's own shape should be regular", compact.getShape().getOrder() == null);
		assertReadsThroughMemOrdering(new double[] { 2.0, 0.0, 0.0, 3.0 }, compact);
		assertReadsThroughMemOrdering(new double[] { 2.0, 0.0, 0.0, 3.0 }, mask);
		assertReadsThroughMemOrdering(new double[] { 30.0, 10.0, 40.0, 20.0 }, permutation);

		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(compact)));
		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(mask)));
		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(permutation)));
	}

	/**
	 * A view created directly over an ordered collection, with a regular shape and no ordering of
	 * its own, inherits the ordering of its delegate. When the view starts part way into the
	 * ordered collection, that start counts the collection's logical elements, so it is part of the
	 * view's memory ordering rather than a position in memory, and the view's offset is the
	 * collection's. A kernel reading the view must give the values the host reads.
	 */
	@Test(timeout = 60000)
	public void rawOrderedViewInput() {
		PackedCollection compact = compact();
		PackedCollection permutation = permutation();
		PackedCollection whole = new PackedCollection(shape(4), 0, compact, 0);
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation, 2);
		assertTrue("the view's own shape should be regular", whole.getShape().getOrder() == null);
		assertEquals("the offset into the permutation is not a memory position",
				permutation.getOffset(), tail.getOffset());
		assertReadsThroughMemOrdering(new double[] { 2.0, 0.0, 0.0, 3.0 }, whole);
		assertReadsThroughMemOrdering(new double[] { 40.0, 20.0 }, tail);

		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(whole)));
		assertEvaluatesTo(new double[] { 80.0, 40.0 }, () -> c(2).multiply(cp(tail)));
	}

	/**
	 * A {@link DelegatedCollectionProducer} of a provider delivers the provided collection whether
	 * its delegation is direct or not, so in both modes it reports the ordering the provided view
	 * inherits, a kernel reads the values the host reads, and its signature carries the provider's
	 * (none when that ordering reads an index table). The direct delegate is folded into the
	 * kernel's aggregate argument and the forwarded one is not, so their signatures differ and
	 * neither reuses the other's kernel. A delegate of a computed value reports the ordering of
	 * its shape.
	 */
	@Test(timeout = 60000)
	public void delegatedProviderReadsInheritedOrdering() {
		PackedCollection whole = new PackedCollection(shape(4), 0, compact(), 0);
		PackedCollection root = pack(2.0, 3.0, 1.0);
		PackedCollection repeated = new PackedCollection(shape(2, 3), 1,
				new PackedCollection(shape(4, 3), 1, root, 0, new RepeatTraversalOrdering(3)), 3);
		assertTrue("the view's own shape should be regular", repeated.getShape().getOrder() == null);

		for (boolean direct : new boolean[] { true, false }) {
			DelegatedCollectionProducer delegate = new DelegatedCollectionProducer(cp(whole), direct);
			assertNotNull("direct=" + direct, delegate.getOrdering());
			assertEquals("direct=" + direct, whole.getMemOrdering().indexOf(3), delegate.getOrdering().indexOf(3));
			assertTrue("an index table ordering should leave no signature", Signature.of(delegate) == null);
			assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 },
					() -> c(2).multiply(new DelegatedCollectionProducer(cp(whole), direct)));

			String signature = Signature.of(new DelegatedCollectionProducer(cp(repeated), direct));
			assertNotNull("direct=" + direct, signature);
			assertTrue(signature, signature.contains("repeat:3"));
			assertEvaluatesTo(new double[] { 4.0, 6.0, 2.0, 4.0, 6.0, 2.0 },
					() -> c(2).multiply(new DelegatedCollectionProducer(cp(repeated), direct)));

			DelegatedCollectionProducer computed = new DelegatedCollectionProducer(c(2).multiply(cp(whole)), direct);
			assertTrue("a computed value should be read through its shape", computed.getOrdering() == null);
			assertFalse(Signature.of(computed).contains("provider="));
		}

		assertFalse("a forwarded provider is bound differently from a direct one",
				Signature.of(new DelegatedCollectionProducer(cp(repeated), true))
						.equals(Signature.of(new DelegatedCollectionProducer(cp(repeated), false))));
	}

	/**
	 * {@link Shape#readOrdering(TraversalOrdering)} resolves a recorded order in each of its three
	 * cases: a shape with no ordering of its own reads the order alone, even when its memory
	 * inherits one; the shape's own order reads through the shape's ordering, for a collection
	 * and for a provider of it; any other order replaces the shape's own ordering and is composed
	 * with where the shape stores its elements, here a permutation beneath a view.
	 */
	@Test(timeout = 60000)
	public void readOrderingResolvesRecordedOrder() {
		TraversalOrdering reverse = new ExplicitIndexTraversalOrdering(pack(3, 2, 1, 0));

		PackedCollection plain = pack(1.0, 2.0, 3.0, 4.0);
		assertTrue("a plain collection reads the order alone", plain.readOrdering(reverse) == reverse);
		PackedCollection whole = new PackedCollection(shape(4), 0, compact(), 0);
		assertTrue("a view with no ordering of its own reads the order alone", whole.readOrdering(reverse) == reverse);

		PackedCollection compact = compact();
		TraversalOrdering own = compact.getShape().getOrder();
		int[] expectedOwn = { 0, -1, -1, 1 };
		TraversalOrdering read = compact.readOrdering(own);
		TraversalOrdering provided = ((Shape<?>) cp(compact)).readOrdering(own);
		for (int i = 0; i < expectedOwn.length; i++) {
			assertEquals("own order, element " + i, expectedOwn[i], read.indexOf(i));
			assertEquals("provided own order, element " + i, expectedOwn[i], provided.indexOf(i));
		}

		TraversalOrdering swap = new ExplicitIndexTraversalOrdering(pack(1, 0, 3, 2));
		PackedCollection view = new PackedCollection(shape(4), 0, permutation(), 0, swap);
		int[] expectedOther = { 1, 3, 0, 2 };
		TraversalOrdering composed = view.readOrdering(reverse);
		for (int i = 0; i < expectedOther.length; i++) {
			assertEquals("other order, element " + i, expectedOther[i], composed.indexOf(i));
		}
	}

	/**
	 * A view whose own shape carries an ordering, over a collection that is itself read through an
	 * ordering, reads through both: its memory ordering applies its own ordering, then its start in
	 * the delegate, then the delegate's ordering. A kernel reads the values the host reads.
	 */
	@Test(timeout = 60000)
	public void orderedViewOfOrderedCollection() {
		TraversalOrdering reverse = new ExplicitIndexTraversalOrdering(pack(3, 2, 1, 0));
		PackedCollection view = new PackedCollection(shape(4), 0, permutation(), 0, reverse);
		assertTrue("the view should carry its own ordering", view.getShape().getOrder() == reverse);
		assertReadsThroughMemOrdering(new double[] { 20.0, 40.0, 10.0, 30.0 }, view);
		assertEvaluatesTo(new double[] { 40.0, 80.0, 20.0, 60.0 }, () -> c(2).multiply(cp(view)));

		TraversalOrdering swap = new ExplicitIndexTraversalOrdering(pack(1, 0));
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation(), 2, swap);
		assertReadsThroughMemOrdering(new double[] { 20.0, 40.0 }, tail);
		assertEvaluatesTo(new double[] { 40.0, 80.0 }, () -> c(2).multiply(cp(tail)));
	}

	/**
	 * An expression read of a view over an ordered collection, by {@link PackedCollection#getValueAt},
	 * gives the value the view's memory ordering maps the position to, as {@link PackedCollection#toDouble}
	 * and kernels do, rather than the backing element at that position. Absent elements read as zero.
	 */
	@Test(timeout = 10000)
	public void valueAtReadsThroughMemOrdering() {
		PackedCollection whole = new PackedCollection(shape(4), 0, permutation(), 0);
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation(), 2);
		PackedCollection reversed = new PackedCollection(shape(4), 0, permutation(), 0,
				new ExplicitIndexTraversalOrdering(pack(3, 2, 1, 0)));
		PackedCollection sparse = new PackedCollection(shape(4), 0, compact(), 0);

		assertReadsThroughMemOrdering(new double[] { 30.0, 10.0, 40.0, 20.0 }, whole);
		assertReadsThroughMemOrdering(new double[] { 40.0, 20.0 }, tail);
		assertReadsThroughMemOrdering(new double[] { 20.0, 40.0, 10.0, 30.0 }, reversed);
		assertReadsThroughMemOrdering(new double[] { 2.0, 0.0, 0.0, 3.0 }, sparse);

		PackedCollection plain = new PackedCollection(shape(2), 0, pack(10.0, 20.0, 30.0, 40.0), 2);
		assertEquals(30.0, plain.getValueAt(new IntegerConstant(0)).doubleValue().orElseThrow());
		assertEquals(40.0, plain.getValueAt(new IntegerConstant(1)).doubleValue().orElseThrow());
	}

	/**
	 * {@link PackedCollection#getValueAt} rejects the position one past the end of a view, whether
	 * or not the view reads its memory through an ordering. The ordering of a view that covers
	 * only the head of an ordered collection maps that position to a real backing element, so the
	 * bound must be checked before the read rather than left to the ordering.
	 */
	@Test(timeout = 10000)
	public void valueAtRejectsPositionPastEndOfView() {
		PackedCollection head = new PackedCollection(shape(2), 0, permutation(), 0);
		assertNotNull("the head view should read through an ordering", head.getMemOrdering());
		assertEquals(30.0, head.getValueAt(new IntegerConstant(0)).doubleValue().orElseThrow());
		assertEquals(10.0, head.getValueAt(new IntegerConstant(1)).doubleValue().orElseThrow());

		PackedCollection plain = new PackedCollection(shape(2), 0, pack(10.0, 20.0, 30.0, 40.0), 0);
		assertTrue("the plain view should read its memory in order", plain.getMemOrdering() == null);

		for (PackedCollection view : List.of(head, plain)) {
			try {
				view.getValueAt(new IntegerConstant(2));
				Assert.fail("position 2 should be out of bounds for a view of length 2");
			} catch (IllegalArgumentException expected) {
				assertTrue(expected.getMessage(), expected.getMessage().contains("out of bounds"));
			}
		}
	}

	/**
	 * A collection asked, as a {@link Shape}, for the ordering through which its elements are read
	 * in a given order composes that order with the ordering of the memory it inherits from its
	 * delegate, so the reads give the values the collection holds, visited in that order. A
	 * collection that reads its memory in order returns the given order itself.
	 */
	@Test(timeout = 10000)
	public void shapeOrderingComposesInheritedOrdering() {
		TraversalOrdering swap = new ExplicitIndexTraversalOrdering(pack(1, 0));
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation(), 2);
		assertReadsThroughMemOrdering(new double[] { 40.0, 20.0 }, tail);

		TraversalOrdering ordering = ((Shape<?>) tail).getOrdering(swap);
		assertNotNull(ordering);
		double[] expected = { 20.0, 40.0 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals(tail.getMemOrdering(swap).indexOf(i), ordering.indexOf(i));
			assertEquals(expected[i], tail.getMem().toDouble(tail.getOffset() + ordering.indexOf(i)));
		}

		PackedCollection plain = new PackedCollection(shape(2), 0, pack(10.0, 20.0, 30.0, 40.0), 2);
		assertTrue("an unordered collection reads the given order alone",
				((Shape<?>) plain).getOrdering(swap) == swap);
	}

	/**
	 * A {@link DefaultTraversalOrdering} with an offset shifts every index by it and is identified
	 * by it; the identity is the ordering with no offset.
	 */
	@Test(timeout = 10000)
	public void shiftedDefaultOrdering() {
		DefaultTraversalOrdering two = new DefaultTraversalOrdering(2, OptionalInt.empty());
		assertEquals(2, two.indexOf(0));
		assertEquals(7, two.indexOf(5));
		assertEquals(5, new DefaultTraversalOrdering().indexOf(5));
		assertFalse("a shifted ordering should differ in signature from the identity",
				two.signature().equals(new DefaultTraversalOrdering().signature()));
		assertTrue("an offset alone does not bound the memory it addresses", two.getLength().isEmpty());

		TraversalOrdering repeated = two.compose(new RepeatTraversalOrdering(3));
		assertEquals("element 2 shifted by 2 repeats to position 1", 1, repeated.indexOf(2));
		assertEquals(3, repeated.getLength().getAsInt());
	}

	/**
	 * The {@link TraversalOrdering#getExtent(long) extent} of an unbounded shift includes its
	 * offset: four elements shifted by two reach position five, so they address six positions.
	 * A collection that owns its memory allocates only the size of its shape for an unbounded
	 * ordering, so it refuses to store its elements through such a shift rather than address
	 * memory it never allocated. A bounded shift, which reports its extent as its length, and a
	 * view of a larger collection through the same unbounded shift remain valid.
	 */
	@Test(timeout = 10000)
	public void ownedStorageRefusesUnboundedShift() {
		DefaultTraversalOrdering two = new DefaultTraversalOrdering(2, OptionalInt.empty());
		assertEquals(5, two.indexOf(3));
		assertEquals(6, two.getExtent(4));
		assertEquals(4, new DefaultTraversalOrdering().getExtent(4));
		assertEquals(6, new DefaultTraversalOrdering(2, OptionalInt.of(3)).getExtent(4));
		assertEquals(4, new DefaultTraversalOrdering(2, OptionalInt.of(3)).getExtent(2));

		TraversalOrdering shifts = new DefaultTraversalOrdering(1, OptionalInt.empty()).compose(two);
		assertEquals(6, shifts.indexOf(3));
		assertEquals(7, shifts.getExtent(4));
		assertEquals("a bounded second ordering decides the extent", 3,
				two.compose(new RepeatTraversalOrdering(3)).getExtent(4));

		try {
			new PackedCollection(new TraversalPolicy(two, 4));
			Assert.fail("an owned collection should not store its elements beyond its memory");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("beyond the 4 elements"));
		}

		PackedCollection bounded = new PackedCollection(
				new TraversalPolicy(new DefaultTraversalOrdering(2, OptionalInt.of(4)), 4));
		assertEquals("a bounded shift allocates every position", 6, bounded.getDelegatedLength());

		PackedCollection view = new PackedCollection(shape(4), 0,
				pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0), 0, two);
		assertReadsThroughMemOrdering(new double[] { 3.0, 4.0, 5.0, 6.0 }, view);
	}

	/**
	 * A bounded shift still maps every index past its length, so a collection with more elements
	 * than the shift's length cannot own memory sized for that length: element three of a shift
	 * by two over three indices is at position five, past the five positions allocated. A view
	 * must likewise fit its delegate from its offset on, including the shift, while a view
	 * through the same shift into a delegate long enough to hold it remains valid.
	 */
	@Test(timeout = 10000)
	public void orderingExtentMustFitStorage() {
		DefaultTraversalOrdering bounded = new DefaultTraversalOrdering(2, OptionalInt.of(3));
		assertEquals(5, bounded.indexOf(3));

		try {
			new PackedCollection(new TraversalPolicy(bounded, 4));
			Assert.fail("an owned collection should not store an element past its bounded shift");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("addresses 6 positions, beyond the 5 elements"));
		}

		PackedCollection fits = new PackedCollection(new TraversalPolicy(bounded, 3));
		assertEquals("a bounded shift allocates its offset and length", 5, fits.getDelegatedLength());

		DefaultTraversalOrdering two = new DefaultTraversalOrdering(2, OptionalInt.empty());
		try {
			new PackedCollection(shape(4), 0, pack(1.0, 2.0, 3.0, 4.0), 0, two);
			Assert.fail("a view should not address past the end of its delegate");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("beyond the 4 elements"));
		}

		PackedCollection root = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0);
		try {
			new PackedCollection(shape(4), 0, root, 2, two);
			Assert.fail("the delegate offset and the shift together should not pass the delegate");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("beyond the 5 elements"));
		}

		assertReadsThroughMemOrdering(new double[] { 4.0, 5.0, 6.0, 7.0 },
				new PackedCollection(shape(4), 0, root, 1, two));
	}

	/**
	 * An ordered view of a gather addresses the gather's logical elements through the gather's
	 * own ordering, so it is bounded by where those elements are stored, not by the length of the
	 * gather's backing memory. A root storing 3 elements at positions 2 to 4 has 5 positions of
	 * memory, but a view that shifts all 3 of its elements by 2 reaches element 4, position 6.
	 */
	@Test(timeout = 10000)
	public void orderedViewOfGatherIsBoundedByItsMemory() {
		PackedCollection gather = new PackedCollection(
				new TraversalPolicy(new DefaultTraversalOrdering(2, OptionalInt.of(3)), 3));
		assertEquals(3, gather.getMemLength());
		assertEquals(5, gather.getDelegatedLength());
		gather.setMem(2, 1.0);
		gather.setMem(3, 2.0);
		gather.setMem(4, 3.0);

		try {
			new PackedCollection(shape(3), 0, gather, 0, new DefaultTraversalOrdering(2, OptionalInt.empty()));
			Assert.fail("an ordered view should not address past the elements its gather stores");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("addresses 7 positions, beyond the 5 elements"));
		}

		assertReadsThroughMemOrdering(new double[] { 2.0, 3.0 },
				new PackedCollection(shape(2), 0, gather, 0, new DefaultTraversalOrdering(1, OptionalInt.empty())));
	}

	/**
	 * A view without an ordering of its own still reads through the ordering it inherits from an
	 * ordered root, so it is bounded by where that root stores its elements. A root storing 3
	 * elements at positions 2 to 4 has 5 positions of memory, so a view of 3 elements at offset 1
	 * would read its last element from position 5, past the memory allocated, while a view of 2
	 * elements at the same offset fits.
	 */
	@Test(timeout = 10000)
	public void unorderedViewOfGatherIsBoundedByItsMemory() {
		PackedCollection gather = new PackedCollection(
				new TraversalPolicy(new DefaultTraversalOrdering(2, OptionalInt.of(3)), 3));
		assertEquals(5, gather.getDelegatedLength());
		gather.setMem(2, 1.0);
		gather.setMem(3, 2.0);
		gather.setMem(4, 3.0);

		try {
			new PackedCollection(shape(3), 0, gather, 1);
			Assert.fail("a view should not read past the elements its ordered root stores");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("addresses 6 positions, beyond the 5 elements"));
		}

		assertReadsThroughMemOrdering(new double[] { 2.0, 3.0 }, new PackedCollection(shape(2), 0, gather, 1));
	}

	/**
	 * A view of a view composes its ordering with the ordering of the view it reads, so it may
	 * reach past that view into the rest of the root, but never past the end of the root.
	 */
	@Test(timeout = 10000)
	public void orderedViewOfViewIsBoundedByTheRoot() {
		PackedCollection root = pack(1.0, 2.0, 3.0, 4.0);
		DefaultTraversalOrdering two = new DefaultTraversalOrdering(2, OptionalInt.empty());
		PackedCollection shifted = new PackedCollection(shape(2), 0, root, 0, two);
		assertReadsThroughMemOrdering(new double[] { 3.0, 4.0 }, shifted);

		try {
			new PackedCollection(shape(2), 0, shifted, 0, two);
			Assert.fail("a view of a view should not address past the end of the root");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("addresses 6 positions, beyond the 4 elements"));
		}

		DefaultTraversalOrdering one = new DefaultTraversalOrdering(1, OptionalInt.empty());
		assertReadsThroughMemOrdering(new double[] { 4.0 }, new PackedCollection(shape(1), 0, shifted, 0, one));

		PackedCollection fromStart = new PackedCollection(shape(1), 0, root, 0, one);
		assertReadsThroughMemOrdering(new double[] { 4.0 }, new PackedCollection(shape(1), 0, fromStart, 0, two));
	}

	/**
	 * An ordering that looks each logical index up in a table maps only as many indices as the
	 * table has entries, however far its positions reach. A collection of more elements than that
	 * would read past the table, so its extent is refused rather than reported as the table's
	 * largest position. Orderings that compute a position for every index have no such limit.
	 */
	@Test(timeout = 10000)
	public void lookupOrderingMapsOnlyItsEntries() {
		ExplicitIndexTraversalOrdering explicit = new ExplicitIndexTraversalOrdering(pack(0, 1));
		assertEquals(2, explicit.getMappedIndexCount().getAsInt());
		assertEquals(2, explicit.getExtent(2));
		assertRefusesExtent(explicit, 3, "maps 2 logical indices, fewer than the 3");

		try {
			new PackedCollection(new TraversalPolicy(explicit, 4));
			Assert.fail("a collection should not store more elements than its index table maps");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("fewer than the 4"));
		}

		assertEquals(2, new PackedCollection(new TraversalPolicy(explicit, 2)).getDelegatedLength());

		ExplicitIndexTraversalOrdering ofView = new ExplicitIndexTraversalOrdering(pack(5, 1, 0).range(shape(2), 1));
		assertEquals("a view of an index table maps only its own entries", 2, ofView.getMappedIndexCount().getAsInt());

		SplitIndexTraversalOrdering split = SplitIndexTraversalOrdering.of(4, 0, 2);
		assertEquals(3, split.getMappedIndexCount().getAsInt());
		assertEquals(5, split.getExtent(3));
		assertRefusesExtent(split, 4, "maps 3 logical indices, fewer than the 4");

		CompressedRowTraversalOrdering rows = CompressedRowTraversalOrdering.of(3, new int[] { 0, 1, 2 }, new int[] { 0, 2 });
		assertEquals("a sparse matrix maps each of its rows * cols elements", 6, rows.getMappedIndexCount().getAsInt());
		assertEquals(2, rows.getExtent(6));
		assertRefusesExtent(rows, 7, "maps 6 logical indices, fewer than the 7");

		assertFalse(new IndexMaskTraversalOrdering(pack(0, 3)).getMappedIndexCount().isPresent());
		assertFalse(new DefaultTraversalOrdering(2, OptionalInt.of(3)).getMappedIndexCount().isPresent());
		assertEquals(9, new DefaultTraversalOrdering(2, OptionalInt.of(3)).getExtent(7));
	}

	/**
	 * A lookup reads its table only below the table's memory length, which for a table whose shape
	 * has a rate is fewer entries than its shape counts. Such a table maps only that many indices,
	 * so an extent that would ask the lookup about a further index is refused, as the lookup itself
	 * refuses it, rather than accepted and later read past the table.
	 */
	@Test(timeout = 10000)
	public void lookupOrderingMapsOnlyStoredEntries() {
		PackedCollection table = new PackedCollection(shape(4).withRate(0, 1, 2));
		table.setMem(0, 1.0);
		table.setMem(1, 0.0);
		assertEquals("the table's shape counts more entries than it stores", 4, table.getShape().getTotalSize());
		assertEquals(2, table.getMemLength());

		ExplicitIndexTraversalOrdering explicit = new ExplicitIndexTraversalOrdering(table);
		assertEquals(2, explicit.getMappedIndexCount().getAsInt());
		assertEquals(2, explicit.getExtent(2));
		assertRefusesExtent(explicit, 3, "maps 2 logical indices, fewer than the 3");
		assertEquals(1, explicit.indexOf(0));

		try {
			explicit.indexOf(2);
			Assert.fail("the lookup should not read an entry beyond those the table stores");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("out of bounds"));
		}

		PackedCollection lanes = new PackedCollection(shape(4, 2).withRate(0, 1, 2));
		lanes.setMem(0, 0.0);
		lanes.setMem(1, 4.0);
		lanes.setMem(2, 0.0);
		lanes.setMem(3, 1.0);
		assertEquals(4, lanes.getMemLength());

		SplitIndexTraversalOrdering split = new SplitIndexTraversalOrdering(lanes);
		assertEquals(2, split.getMappedIndexCount().getAsInt());
		assertEquals(5, split.getExtent(2));
		assertRefusesExtent(split, 3, "maps 2 logical indices, fewer than the 3");
	}

	/**
	 * A view with an ordering of its own asks an inherited lookup about the positions its ordering
	 * gives, so those must be among the logical indices the lookup maps even when the lookup's
	 * positions all lie within the root. Over a permutation of 4 elements, a 2-element view
	 * shifted by 3 asks about logical index 4, which the permutation's table has no entry for.
	 */
	@Test(timeout = 10000)
	public void ownOrderingOfViewStaysWithinInheritedLookup() {
		PackedCollection permutation = permutation();

		try {
			new PackedCollection(shape(2), 0, permutation, 0, new DefaultTraversalOrdering(3, OptionalInt.empty()));
			Assert.fail("a view should not ask an inherited lookup about an index it has no entry for");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("maps 4 logical indices, fewer than the 5"));
		}

		assertReadsThroughMemOrdering(new double[] { 40.0, 20.0 },
				new PackedCollection(shape(2), 0, permutation, 0, new DefaultTraversalOrdering(2, OptionalInt.empty())));
	}

	/**
	 * Asserts that the given ordering refuses to report the extent of {@code count} indices.
	 *
	 * @param order   the ordering
	 * @param count   the number of logical indices beyond those it maps
	 * @param message text the refusal must contain
	 */
	protected void assertRefusesExtent(TraversalOrdering order, long count, String message) {
		try {
			order.getExtent(count);
			Assert.fail(order + " should not report the extent of " + count + " indices");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains(message));
		}
	}

	/**
	 * A shifted ordering of a fixed number of indices reports the extent of the positions it maps
	 * to, which includes its offset, so every position it gives is below its length.
	 */
	@Test(timeout = 10000)
	public void shiftedDefaultOrderingLengthCoversEveryPosition() {
		DefaultTraversalOrdering shifted = new DefaultTraversalOrdering(2, OptionalInt.of(3));
		assertEquals(4, shifted.indexOf(2));
		assertEquals(5, shifted.getLength().getAsInt());
		assertTrue("the last position should be below the length", shifted.indexOf(2) < shifted.getLength().getAsInt());

		assertEquals(3, new DefaultTraversalOrdering(3).getLength().getAsInt());
		assertEquals(3, new DefaultTraversalOrdering(0, OptionalInt.of(3)).getLength().getAsInt());

		try {
			new DefaultTraversalOrdering(-1, OptionalInt.of(3));
			Assert.fail("a negative offset should be rejected");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage().contains("-1"));
		}

		try {
			new DefaultTraversalOrdering(2, OptionalInt.of(-1));
			Assert.fail("a negative length should be rejected");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage().contains("-1"));
		}

		assertEquals(0, new DefaultTraversalOrdering(0, OptionalInt.of(0)).getLength().getAsInt());
	}

	/**
	 * A view at an offset into a collection read through a bounded shift composes the view offset
	 * with that shift, and the composition reports the shift's extent. Every position the view can
	 * map stays below that extent, because a view that would reach past the end of the collection
	 * it delegates to is rejected when it is created.
	 */
	@Test(timeout = 10000)
	public void offsetViewOfBoundedShiftStaysWithinItsLength() {
		PackedCollection backing = pack(10.0, 20.0, 30.0, 40.0, 50.0);
		PackedCollection shifted = new PackedCollection(shape(3), 0, backing, 0,
				new DefaultTraversalOrdering(2, OptionalInt.of(3)));
		assertReadsThroughMemOrdering(new double[] { 30.0, 40.0, 50.0 }, shifted);

		PackedCollection tail = new PackedCollection(shape(2), 0, shifted, 1);
		TraversalOrdering order = tail.getMemOrdering();
		assertReadsThroughMemOrdering(new double[] { 40.0, 50.0 }, tail);
		assertEquals(5, order.getLength().getAsInt());
		assertEquals(3, order.indexOf(0));
		assertEquals(4, order.indexOf(1));
		assertTrue("the last position should be below the length", order.indexOf(1) < order.getLength().getAsInt());

		try {
			new PackedCollection(shape(3), 0, shifted, 1);
			Assert.fail("a view of 3 at offset 1 should not fit within a collection of 3");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("beyond the length"));
		}
	}

	/**
	 * Two shifted orderings with the same offset but different fixed lengths address positions up
	 * to different extents, so their signatures differ and no kernel compiled for the layout of one
	 * is reused for the other; equal orderings, and the unbounded and bounded identity, keep
	 * signatures that agree exactly when the orderings do.
	 */
	@Test(timeout = 10000)
	public void shiftedOrderingSignatureIncludesLength() {
		DefaultTraversalOrdering three = new DefaultTraversalOrdering(2, OptionalInt.of(3));
		DefaultTraversalOrdering four = new DefaultTraversalOrdering(2, OptionalInt.of(4));
		DefaultTraversalOrdering unbounded = new DefaultTraversalOrdering(2, OptionalInt.empty());

		assertEquals(5, three.getLength().getAsInt());
		assertEquals(6, four.getLength().getAsInt());
		assertFalse("different extents should differ in signature", three.signature().equals(four.signature()));
		assertFalse("a bounded ordering should differ from an unbounded one",
				three.signature().equals(unbounded.signature()));
		assertEquals(three.signature(), new DefaultTraversalOrdering(2, OptionalInt.of(3)).signature());
		assertFalse("a bounded identity should differ from the unbounded identity",
				new DefaultTraversalOrdering(3).signature().equals(new DefaultTraversalOrdering().signature()));
		assertEquals(new DefaultTraversalOrdering(3).signature(),
				new DefaultTraversalOrdering(0, OptionalInt.of(3)).signature());
		assertFalse("the same length at another offset should differ in signature",
				three.signature().equals(new DefaultTraversalOrdering(1, OptionalInt.of(3)).signature()));
	}

	/**
	 * Shifted orderings, and compositions of them, are equal when they map every index to the same
	 * position, even when they were created separately, and differ when their offsets, lengths or
	 * composed parts do.
	 */
	@Test(timeout = 10000)
	public void shiftedOrderingsAreEqualByValue() {
		DefaultTraversalOrdering two = new DefaultTraversalOrdering(2, OptionalInt.empty());
		assertEquals(two, new DefaultTraversalOrdering(2, OptionalInt.empty()));
		assertEquals(two.hashCode(), new DefaultTraversalOrdering(2, OptionalInt.empty()).hashCode());
		assertEquals(new DefaultTraversalOrdering(), new DefaultTraversalOrdering(0, OptionalInt.empty()));
		assertFalse(two.equals(new DefaultTraversalOrdering(3, OptionalInt.empty())));
		assertFalse(two.equals(new DefaultTraversalOrdering(2, OptionalInt.of(4))));
		assertFalse(two.equals(null));

		TraversalOrdering permutation = new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1));
		TraversalOrdering composed = two.compose(permutation);
		assertEquals(composed, new DefaultTraversalOrdering(2, OptionalInt.empty()).compose(permutation));
		assertEquals(composed.hashCode(),
				new DefaultTraversalOrdering(2, OptionalInt.empty()).compose(permutation).hashCode());
		assertFalse("the order of composition matters", composed.equals(permutation.compose(two)));
		assertFalse(composed.equals(new DefaultTraversalOrdering(1, OptionalInt.empty()).compose(permutation)));
	}

	/**
	 * A view starting part way into an ordered collection composes its memory ordering afresh on
	 * every query, yet it, a reshape of it and another view at the same start are recognized as
	 * presenting the same elements, while a view at another start, which has the same memory
	 * offset and length, is not.
	 */
	@Test(timeout = 10000)
	public void offsetViewsOfOrderedCollectionHaveSameElements() {
		PackedCollection permutation = permutation();
		PackedCollection fromOne = new PackedCollection(shape(2), 0, permutation, 1);
		PackedCollection fromOneAgain = new PackedCollection(shape(2), 0, permutation, 1);
		PackedCollection fromTwo = new PackedCollection(shape(2), 0, permutation, 2);
		TraversalOrdering first = fromOne.getMemOrdering();
		assertTrue("the ordering is composed afresh on each query", first != fromOne.getMemOrdering());
		assertEquals(first, fromOne.getMemOrdering());

		assertTrue(fromOne.hasSameElements(fromOne));
		assertTrue(fromOne.hasSameElements(fromOneAgain));
		assertTrue(fromOne.hasSameElements(fromOne.reshape(shape(2, 1))));
		assertEquals("the views share a memory offset", fromOne.getOffset(), fromTwo.getOffset());
		assertFalse("views at different starts present different elements", fromOne.hasSameElements(fromTwo));
	}

	/**
	 * Ranges at different starts of a collection read through a closed-form ordering have the same
	 * shape, memory, offset and length, and differ only in their memory ordering. Their providers
	 * must have different signatures, and each must evaluate to its own values, so that a kernel
	 * compiled for one is never reused for the other.
	 */
	@Test(timeout = 60000)
	public void rangesOfRepeatedCollectionAtDifferentOffsets() {
		PackedCollection root = pack(2.0, 3.0, 1.0);
		PackedCollection repeated = new PackedCollection(shape(6), 0, root, 0, new RepeatTraversalOrdering(3));
		PackedCollection fromOne = new PackedCollection(shape(3), 0, repeated, 1);
		PackedCollection fromTwo = new PackedCollection(shape(3), 0, repeated, 2);
		assertReadsThroughMemOrdering(new double[] { 3.0, 1.0, 2.0 }, fromOne);
		assertReadsThroughMemOrdering(new double[] { 1.0, 2.0, 3.0 }, fromTwo);

		String one = Signature.of(cp(fromOne));
		String two = Signature.of(cp(fromTwo));
		assertNotNull(one);
		assertNotNull(two);
		assertFalse("ranges at different starts must not share a signature", one.equals(two));

		assertEvaluatesTo(new double[] { 6.0, 2.0, 4.0 }, () -> c(2).multiply(cp(fromOne)));
		assertEvaluatesTo(new double[] { 2.0, 4.0, 6.0 }, () -> c(2).multiply(cp(fromTwo)));
		assertEvaluatesTo(new double[] { 6.0, 2.0, 4.0 }, () -> c(2).multiply(cp(fromOne)));
	}

	/**
	 * A view inheriting a shift from its delegate and a collection whose own shape carries the
	 * same shift are read through the same ordering, but a reshape with an ordering of its own
	 * re-addresses only the second one's members: the first one's members stay where its delegate
	 * stores them. Their providers must therefore have different signatures, so that a kernel
	 * compiled for a reshape of one is never reused for a reshape of the other, and each reshape
	 * must evaluate to its own values.
	 */
	@Test(timeout = 60000)
	public void inheritedAndOwnShiftsHaveDifferentSignatures() {
		PackedCollection root = pack(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0);
		DefaultTraversalOrdering two = new DefaultTraversalOrdering(2, OptionalInt.empty());
		PackedCollection shifted = new PackedCollection(shape(4), 0, root, 0, two);
		PackedCollection inherited = new PackedCollection(shape(4), 0, shifted, 0);
		PackedCollection own = new PackedCollection(shape(4), 0, root, 0, two);
		assertTrue("the view should not carry an ordering of its own", inherited.getShape().getOrder() == null);
		assertTrue("both are read through the same ordering",
				inherited.getOrdering().signature().equals(own.getOrdering().signature()));
		assertReadsThroughMemOrdering(new double[] { 3.0, 4.0, 5.0, 6.0 }, inherited);
		assertReadsThroughMemOrdering(new double[] { 3.0, 4.0, 5.0, 6.0 }, own);

		String inheritedSignature = Signature.of(cp(inherited));
		String ownSignature = Signature.of(cp(own));
		assertNotNull(inheritedSignature);
		assertNotNull(ownSignature);
		assertFalse("an inherited and an own shift must not share a signature",
				inheritedSignature.equals(ownSignature));

		TraversalPolicy reshaped = new TraversalPolicy(new DefaultTraversalOrdering(1, OptionalInt.empty()), 4);
		assertEvaluatesTo(new double[] { 8.0, 10.0, 12.0, 14.0 },
				() -> c(2).multiply(new ReshapeProducer(reshaped, cp(inherited))));
		assertEvaluatesTo(new double[] { 4.0, 6.0, 8.0, 10.0 },
				() -> c(2).multiply(new ReshapeProducer(reshaped, cp(own))));
		assertEvaluatesTo(new double[] { 8.0, 10.0, 12.0, 14.0 },
				() -> c(2).multiply(new ReshapeProducer(reshaped, cp(inherited))));
	}

	/**
	 * The provider of a view with a regular shape over an ordered collection keeps the view's
	 * regular shape and reads it through the view's memory ordering. A traversal or a reshape of
	 * the provider adds no ordering of its own, so it is read through the same ordering and gives
	 * the values the host reads.
	 */
	@Test(timeout = 60000)
	public void reshapeOfProvidedOrderedView() {
		PackedCollection permutation = permutation().reshape(shape(2, 2));

		CollectionProducer input = cp(permutation);
		assertTrue("the provider should keep the view's regular shape", input.getShape().getOrder() == null);
		assertTrue("the provider should read through the view's memory ordering",
				((Shape<?>) input).getOrdering() != null);

		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(permutation).traverse(1)));
		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(reshape(shape(4), cp(permutation))));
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
	 * A composed ordering keeps an element absent when its first ordering gives it a negative
	 * position only at run time: the position the composition gives it stays negative rather
	 * than being shifted into a valid one by the second ordering, and the second ordering is
	 * only ever asked about a position that exists, so a lookup in its place never reads its
	 * index table out of bounds. Present elements are mapped through both orderings.
	 */
	@Test(timeout = 10000)
	public void composedOrderingKeepsRuntimeAbsentElementsAbsent() {
		DefaultIndex index = new DefaultIndex("element", 3);
		List<Expression<Integer>> asked = new ArrayList<>();
		TraversalOrdering dropFirst = idx -> (Expression<Integer>) idx.subtract(1);
		TraversalOrdering shift = new DefaultTraversalOrdering(2, OptionalInt.empty());
		TraversalOrdering recordingShift = position -> {
			asked.add(position);
			return shift.indexOf(position);
		};

		DelegatedTraversalOrdering composed = new DelegatedTraversalOrdering(dropFirst, shift);
		Expression<Integer> position = composed.indexOf(index);
		Expression<Boolean> member = composed.containsIndex(index);
		int[] expectedPosition = { -1, 2, 3 };
		boolean[] expectedMember = { false, true, true };
		for (int i = 0; i < expectedPosition.length; i++) {
			assertEquals("position of element " + i, expectedPosition[i],
					position.withIndex(index, i).simplify().intValue().getAsInt());
			assertEquals("membership of element " + i, expectedMember[i],
					member.withIndex(index, i).simplify().booleanValue().orElseThrow());
		}

		DelegatedTraversalOrdering recorded = new DelegatedTraversalOrdering(dropFirst, recordingShift);
		recorded.indexOf(index);
		recorded.containsIndex(index);
		assertFalse("the second ordering should be asked about the position", asked.isEmpty());
		for (Expression<Integer> p : asked) {
			for (int i = 0; i < 3; i++) {
				assertTrue("the second ordering was asked about a negative position for element " + i,
						p.withIndex(index, i).simplify().intValue().getAsInt() >= 0);
			}
		}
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

	/**
	 * A provider reads an order of its own through the provided value's
	 * {@link Shape#getOrdering(TraversalOrdering)} contract whatever the value is: a shape that is
	 * not memory, but stores its elements through a mapping of its own, has that mapping composed
	 * after the order rather than dropped. A collection still composes the ordering of its memory.
	 */
	@Test(timeout = 10000)
	public void providerReadsOrderAsTheValueReadsIt() {
		TraversalOrdering storage = new ExplicitIndexTraversalOrdering(pack(3, 2, 1, 0));
		Shape<Shape<?>> value = new Shape<>() {
			@Override
			public TraversalPolicy getShape() { return shape(4); }

			@Override
			public Shape<?> reshape(TraversalPolicy shape) { throw new UnsupportedOperationException(); }

			@Override
			public Shape<?> traverse(int axis) { throw new UnsupportedOperationException(); }

			@Override
			public TraversalOrdering getOrdering(TraversalOrdering order) { return order.compose(storage); }
		};

		TraversalOrdering swap = new ExplicitIndexTraversalOrdering(pack(1, 0, 3, 2));
		TraversalOrdering read = new CollectionProviderProducer<>(value).getOrdering(swap);
		int[] expected = { 2, 3, 0, 1 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals("member " + i, expected[i], read.indexOf(i));
		}

		PackedCollection permuted = permutation();
		PackedCollection view = new PackedCollection(shape(4), 0, permuted, 0);
		TraversalOrdering viewRead = new CollectionProviderProducer<>(view).getOrdering(swap);
		Assert.assertEquals(view.getMemOrdering(swap), viewRead);
	}

	/**
	 * An ordering that looks positions up in a table reads the table back to the host once to find
	 * its length, rather than every time a view of a collection stored through it is bounded. A
	 * change to the table after the length was read is therefore not seen, by the ordering or by
	 * an ordering bound to a kernel's arguments. A plain view of a collection stored through such
	 * an ordering is still bounded by it and reads through it.
	 */
	@Test(timeout = 10000)
	public void lookupOrderingsReadTheirLengthOnce() {
		PackedCollection indices = pack(2, 0, 3, 1);
		ExplicitIndexTraversalOrdering explicit = new ExplicitIndexTraversalOrdering(indices);
		assertEquals(4, explicit.getLength().getAsInt());
		indices.setMem(0, 9.0);
		assertEquals("the length should be read once", 4, explicit.getLength().getAsInt());

		TraversalOrdering bound = explicit.bind(recordingProvider(pack(2, 0, 3, 1), new ArrayList<>()));
		assertFalse(bound == explicit);
		assertEquals("a bound ordering should keep the length", 4, bound.getLength().getAsInt());

		PackedCollection lanes = pack(0, 4, 0, 1, 0, 0).reshape(shape(3, 2));
		assertEquals(4, new SplitIndexTraversalOrdering(lanes).getPosition(0));
		SplitIndexTraversalOrdering split = new SplitIndexTraversalOrdering(lanes);
		assertEquals(5, split.getLength().getAsInt());
		lanes.setMem(1, 7.0);
		assertEquals("the length should be read once", 5, split.getLength().getAsInt());
		assertEquals("a bound ordering should keep the length", 5,
				split.bind(recordingProvider(lanes, new ArrayList<>())).getLength().getAsInt());

		PackedCollection permuted = permutation();
		PackedCollection tail = new PackedCollection(shape(2), 0, permuted, 2);
		assertEquals(40.0, tail.toDouble(0), 0.0);
		assertEquals(20.0, tail.toDouble(1), 0.0);
	}
}
