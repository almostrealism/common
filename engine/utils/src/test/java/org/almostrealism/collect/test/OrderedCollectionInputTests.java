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
import io.almostrealism.code.MemoryProvider;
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
import io.almostrealism.expression.BooleanConstant;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.profile.OperationProfileNode;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.uml.Signature;
import org.almostrealism.algebra.Pair;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.CompressedRowTraversalOrdering;
import org.almostrealism.collect.ExplicitIndexTraversalOrdering;
import org.almostrealism.collect.IndexMaskTraversalOrdering;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.SplitIndexTraversalOrdering;
import org.almostrealism.collect.computations.CollectionProviderProducer;
import org.almostrealism.color.RGB;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.HardwareException;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.mem.AbstractMemoryProvider;
import org.almostrealism.hardware.mem.Bytes;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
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
	 * A gather of one value reads the element at a logical position, as a gather of several values
	 * does, rather than the backing memory at that position: every position of a permutation, and
	 * of a compact ordering in which absent elements read as zero.
	 */
	@Test(timeout = 120000)
	public void singleValueGatherFollowsTheOrdering() {
		PackedCollection permutation = permutation();
		PackedCollection compact = compact();

		for (int i = 0; i < 4; i++) {
			PackedCollection position = pack(i);
			assertEvaluatesTo(new double[] { permutation.toDouble(i) },
					() -> c(shape(1), p(permutation), p(position)));
			assertEvaluatesTo(new double[] { compact.toDouble(i) },
					() -> c(shape(1), p(compact), p(position)));
		}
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
	 * Asserts that the given collection is laid out by the ordering of its shape alone: that
	 * ordering is its memory ordering, element {@code i} is stored in memory at
	 * {@code getOffset() + order.indexOf(i)} (or is absent and zero), and the host reads it there.
	 *
	 * @param expected the expected logical values
	 * @param data     the collection
	 */
	protected void assertLaidOutByShape(double[] expected, PackedCollection data) {
		TraversalOrdering order = data.getShape().getOrder();
		assertNotNull("the shape should carry the layout", order);
		assertTrue("the memory ordering should be the shape's ordering", data.getMemOrdering() == order);

		for (int i = 0; i < expected.length; i++) {
			int position = order.indexOf(i);
			double stored = position < 0 ? 0.0 : data.getMem().toDouble(data.getOffset() + position);
			assertEquals("element " + i + " in memory", expected[i], stored);
			assertEquals("element " + i + " on the host", expected[i], data.toDouble(i));
		}
	}

	/**
	 * A reshape of an ordered collection, with no ordering of its own, is laid out as the
	 * collection is: its shape carries the collection's ordering, and a kernel reading it gives
	 * the values the host reads.
	 */
	@Test(timeout = 60000)
	public void reshapedOrderedViewCarriesTheLayout() {
		PackedCollection compact = compact();
		PackedCollection view = compact.reshape(shape(4));
		PackedCollection mask = mask().reshape(shape(4));
		PackedCollection permutation = permutation().reshape(shape(2, 2));

		assertTrue("the view should carry the collection's ordering",
				view.getShape().getOrder() == compact.getShape().getOrder());
		assertLaidOutByShape(new double[] { 2.0, 0.0, 0.0, 3.0 }, view);
		assertLaidOutByShape(new double[] { 2.0, 0.0, 0.0, 3.0 }, mask);
		assertLaidOutByShape(new double[] { 30.0, 10.0, 40.0, 20.0 }, permutation);

		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(view)));
		assertEvaluatesTo(new double[] { 4.0, 0.0, 0.0, 6.0 }, () -> c(2).multiply(cp(mask)));
		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(permutation)));
	}

	/**
	 * A view starting part way into an ordered collection counts its start in the collection's
	 * logical elements: the start is part of the view's ordering, and the view reads memory from
	 * where the collection does. A view of such a view counts its start in the first view's
	 * elements. The host and a kernel read the same values.
	 */
	@Test(timeout = 60000)
	public void offsetViewCountsLogicalElements() {
		PackedCollection permutation = permutation();
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation, 2);
		PackedCollection middle = permutation.range(shape(3), 1);
		PackedCollection nested = middle.range(shape(2), 1);

		assertEquals("the start is not a memory position", permutation.getOffset(), tail.getOffset());
		assertLaidOutByShape(new double[] { 40.0, 20.0 }, tail);
		assertLaidOutByShape(new double[] { 10.0, 40.0, 20.0 }, middle);
		assertLaidOutByShape(new double[] { 40.0, 20.0 }, nested);

		assertEvaluatesTo(new double[] { 80.0, 40.0 }, () -> c(2).multiply(cp(tail)));
		assertEvaluatesTo(new double[] { 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(middle)));
		assertEvaluatesTo(new double[] { 80.0, 40.0 }, () -> c(2).multiply(cp(nested)));
	}

	/**
	 * Views at different starts into a repeated collection read their own elements, in kernels
	 * that are not reused for each other: the start is part of each view's ordering and of its
	 * signature.
	 */
	@Test(timeout = 60000)
	public void viewsOfRepeatedCollectionAtDifferentStarts() {
		PackedCollection root = pack(2.0, 3.0, 1.0);
		PackedCollection repeated = new PackedCollection(shape(4, 3), 1, root, 0, new RepeatTraversalOrdering(3));
		PackedCollection aligned = new PackedCollection(shape(2, 3), 1, repeated, 3);
		PackedCollection shifted = new PackedCollection(shape(2, 3), 1, repeated, 4);

		assertLaidOutByShape(new double[] { 2.0, 3.0, 1.0, 2.0, 3.0, 1.0 }, aligned);
		assertLaidOutByShape(new double[] { 3.0, 1.0, 2.0, 3.0, 1.0, 2.0 }, shifted);
		assertNotNull(Signature.of(cp(aligned)));
		assertFalse("views at different starts should not share a kernel",
				Signature.of(cp(aligned)).equals(Signature.of(cp(shifted))));

		assertEvaluatesTo(new double[] { 4.0, 6.0, 2.0, 4.0, 6.0, 2.0 }, () -> c(2).multiply(cp(aligned)));
		assertEvaluatesTo(new double[] { 6.0, 2.0, 4.0, 6.0, 2.0, 4.0 }, () -> c(2).multiply(cp(shifted)));
	}

	/**
	 * A write goes where the host reads: through the layout of the collection written to. Writing
	 * an element that the layout leaves absent is refused, since no memory holds it.
	 */
	@Test(timeout = 60000)
	public void writesGoThroughTheLayout() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		PackedCollection permutation = ordered(shape(4), values, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		PackedCollection tail = new PackedCollection(shape(2), 0, permutation, 2);

		tail.setMem(0, 99.0);
		assertEquals(99.0, tail.toDouble(0));
		assertEquals(99.0, permutation.toDouble(2));
		assertEquals("logical element 2 is stored at position 3", 99.0, values.toDouble(3));

		permutation.set(0, 1.0, 2.0, 3.0, 4.0);
		assertEquals(3.0, permutation.toDouble(2));
		assertEquals(2.0, values.toDouble(0));
		assertEquals(4.0, values.toDouble(1));
		assertEquals(1.0, values.toDouble(2));
		assertEquals(3.0, values.toDouble(3));

		PackedCollection compact = compact();
		PackedCollection whole = new PackedCollection(shape(4), 0, compact, 0);
		whole.setMem(3, 7.0);
		assertEquals(7.0, compact.toDouble(3));

		try {
			whole.setMem(1, 5.0);
			Assert.fail("an absent element has no memory to write");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("absent"));
		}
	}

	/**
	 * A view of an ordered collection may not reach beyond its logical elements, and a collection
	 * whose layout was fixed when it was created cannot later be moved onto an ordered collection.
	 */
	@Test(timeout = 60000)
	public void orderedViewsAreBoundedAndFixed() {
		PackedCollection permutation = permutation();

		try {
			new PackedCollection(shape(3), 0, permutation, 2);
			Assert.fail("a view of three elements at 2 reaches beyond the four elements of its delegate");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("beyond the 4 elements"));
		}

		PackedCollection plain = new PackedCollection(shape(2));
		try {
			plain.setDelegate(permutation, 0);
			Assert.fail("the layout of a collection is fixed when it is created");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("fixed"));
		}
	}

	/**
	 * A view of an ordered collection whose own lookup table has fewer entries than the view has
	 * elements is refused, even when the positions the table does name lie within the collection:
	 * the view's later elements would be looked up past the end of its table.
	 */
	@Test(timeout = 60000)
	public void orderedViewLongerThanItsIndexTableIsRefused() {
		PackedCollection permutation = permutation();

		try {
			new PackedCollection(shape(3), 0, permutation, 3, new ExplicitIndexTraversalOrdering(pack(0)));
			Assert.fail("a view of three elements cannot be read through a table of one entry");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("1 of its 3 elements"));
		}

		try {
			new PackedCollection(shape(3), 0, permutation, 0, SplitIndexTraversalOrdering.of(1, 0));
			Assert.fail("a view of three elements cannot be read through two split positions");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("2 of its 3 elements"));
		}

		PackedCollection last = new PackedCollection(shape(1), 0, permutation, 3,
				new ExplicitIndexTraversalOrdering(pack(0)));
		assertEquals(20.0, last.toDouble(0));
	}

	/**
	 * Each lookup ordering is defined over as many indices as its table has entries, its
	 * {@link IndexSet#getIndexCount() index count}, independent of the extent of the positions it
	 * names. An ordering that computes its positions is defined over every index unless it has a
	 * length, as a fixed-length identity is defined only over the indices below it. A composition
	 * counts only the leading indices of its first ordering whose positions the second ordering is
	 * defined over: a first ordering whose positions reach past the second's table counts none,
	 * since its first index would already be looked up past the end of that table.
	 */
	@Test(timeout = 60000)
	public void lookupOrderingsAreDefinedOverTheirEntries() {
		ExplicitIndexTraversalOrdering explicit = new ExplicitIndexTraversalOrdering(pack(5, -1, 0));
		assertEquals(3, explicit.getIndexCount().getAsInt());
		assertEquals(6, explicit.getLength().getAsInt());

		SplitIndexTraversalOrdering split = SplitIndexTraversalOrdering.of(7, 6, 5, 4);
		assertEquals(4, split.getIndexCount().getAsInt());

		CompressedRowTraversalOrdering sparse = CompressedRowTraversalOrdering.of(6,
				new int[] { 0, 2, 2, 7, 8 }, new int[] { 3, 0, 0, 1, 2, 3, 4, 2 });
		assertEquals(24, sparse.getIndexCount().getAsInt());
		assertEquals(8, sparse.getLength().getAsInt());

		assertEquals(0, explicit.compose(split).getIndexCount().getAsInt());
		assertEquals(0, split.compose(explicit).getIndexCount().getAsInt());
		assertFalse(new DefaultTraversalOrdering().getIndexCount().isPresent());
		assertEquals(4, new DefaultTraversalOrdering(4).getIndexCount().getAsInt());
	}

	/**
	 * A composition counts the indices the second ordering is defined over: those of the first
	 * ordering whose positions lie within the second's limit, which is the number of entries of
	 * a lookup table or the fixed length of an identity. A shift over a lookup is defined over the
	 * table's entries from the shift on, a first ordering that cannot bound its positions is
	 * vouched for by none, and with no limit in the second ordering the composition is defined
	 * over what the first is.
	 */
	@Test(timeout = 60000)
	public void composedOrderingsCountWithinTheSecondOrdering() {
		ExplicitIndexTraversalOrdering table = new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1));
		SplitIndexTraversalOrdering split = SplitIndexTraversalOrdering.of(7, 6, 5, 4);

		assertEquals(3, new ExplicitIndexTraversalOrdering(pack(2, -1, 0)).compose(split)
				.getIndexCount().getAsInt());
		assertEquals(0, new ExplicitIndexTraversalOrdering(pack(4, 0)).compose(split)
				.getIndexCount().getAsInt());

		assertEquals(3, table.from(1).getIndexCount().getAsInt());
		assertEquals(1, table.from(3).getIndexCount().getAsInt());
		assertEquals(0, table.from(4).getIndexCount().getAsInt());
		assertEquals(2, new DefaultTraversalOrdering(4).from(2).getIndexCount().getAsInt());

		assertEquals(0, new ExplicitIndexTraversalOrdering(pack(5, 0))
				.compose(new DefaultTraversalOrdering(2)).getIndexCount().getAsInt());
		assertEquals(2, new ExplicitIndexTraversalOrdering(pack(1, 0))
				.compose(new DefaultTraversalOrdering(2)).getIndexCount().getAsInt());

		TraversalOrdering unbounded = idx -> idx;
		assertEquals(0, unbounded.compose(table).getIndexCount().getAsInt());
		assertFalse(unbounded.compose(new DefaultTraversalOrdering()).getIndexCount().isPresent());
		assertEquals(4, table.compose(new DefaultTraversalOrdering()).getIndexCount().getAsInt());
		assertEquals(4, table.compose(new RepeatTraversalOrdering(2)).getIndexCount().getAsInt());

		assertEquals(3, new DefaultTraversalOrdering(4).getIndexCountWithin(3).getAsInt());
		assertEquals(4, new DefaultTraversalOrdering(4).getIndexCountWithin(6).getAsInt());
		assertEquals(0, table.getIndexCountWithin(3).getAsInt());
		assertEquals(4, table.getIndexCountWithin(4).getAsInt());
		assertEquals(3, table.from(1).getIndexCountWithin(4).getAsInt());
		assertEquals(0, table.from(1).getIndexCountWithin(3).getAsInt());
	}

	/**
	 * A mask decides membership by searching its own entries, never by reading an entry at the
	 * index it is asked about, so it is defined over every index however few entries it has: an
	 * index that is not among the entries is simply absent. A view with more elements than the
	 * mask has entries is therefore accepted, on plain memory and over ordered data alike, and
	 * reads the indices beyond the entries as zero on the host and in a kernel.
	 */
	@Test(timeout = 60000)
	public void maskIsDefinedOverEveryIndex() {
		IndexMaskTraversalOrdering order = new IndexMaskTraversalOrdering(pack(0, 3));
		assertFalse(order.getIndexCount().isPresent());
		assertEquals(2, order.getLength().getAsInt());
		assertEquals(1, order.indexOf(3));
		assertEquals(-1, order.indexOf(2));
		assertEquals(-1, order.indexOf(7));
		assertEquals(Boolean.FALSE, order.containsIndex(7).orElseThrow());

		PackedCollection values = pack(10.0, 20.0);
		PackedCollection wide = new PackedCollection(shape(6), 0, values, 0, order);
		assertEquals(order, values.getViewOrdering(order, 0, 6));
		double[] expected = { 10.0, 0.0, 0.0, 20.0, 0.0, 0.0 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals(expected[i], wide.toDouble(i));
		}
		assertEvaluatesTo(new double[] { 20.0, 0.0, 0.0, 40.0, 0.0, 0.0 }, () -> c(2).multiply(cp(wide)));

		PackedCollection permutation = permutation();
		PackedCollection maskedView = new PackedCollection(shape(5), 0, permutation, 0, order);
		assertEquals(30.0, maskedView.toDouble(0));
		assertEquals(10.0, maskedView.toDouble(3));
		assertEquals(0.0, maskedView.toDouble(4));
	}

	/**
	 * A view of plain memory is held to the indices its ordering is defined over just as a view of ordered
	 * data is: a three-element view read through a one-entry table is refused, whether it is
	 * created as a collection, delegated afterwards (which then leaves its layout unchanged), or
	 * asked for its view ordering. A view no longer than the table is accepted.
	 */
	@Test(timeout = 60000)
	public void plainViewLongerThanItsIndexTableIsRefused() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		TraversalOrdering one = new ExplicitIndexTraversalOrdering(pack(1));

		try {
			new PackedCollection(shape(3), 0, values, 0, one);
			Assert.fail("a view of three elements cannot be read through a table of one entry");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("defined over only 1"));
		}

		Bytes bytes = new Bytes(3);
		try {
			bytes.setDelegate(values, 0, one);
			Assert.fail("a three-element view cannot be delegated through a table of one entry");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("defined over only 1"));
		}
		Assert.assertNull(bytes.getMemOrdering());
		Assert.assertNull(bytes.getDelegate());

		try {
			values.getViewOrdering(one, 0, 3);
			Assert.fail("the ordering of a three-element view of plain data must map three indices");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("1 of its 3 elements"));
		}

		PackedCollection single = new PackedCollection(shape(1), 0, values, 0, one);
		assertEquals(20.0, single.toDouble(0));
		assertEquals(one, values.getViewOrdering(one, 0, 1));
	}

	/**
	 * A view of ordered data whose ordering passes its positions through an identity of fixed
	 * length is refused when the first positions reach beyond that length, even though the
	 * composition reports only the identity's length: the first element would otherwise be read
	 * from beyond the logical elements of the data it views.
	 */
	@Test(timeout = 60000)
	public void orderedViewThroughBoundedIdentityIsRefusedBeyondIt() {
		PackedCollection permutation = permutation();
		TraversalOrdering reaching = new ExplicitIndexTraversalOrdering(pack(5, 0))
				.compose(new DefaultTraversalOrdering(2));

		try {
			new PackedCollection(shape(2), 0, permutation, 0, reaching);
			Assert.fail("logical index 5 of a four-element collection does not exist");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("0 of its 2 elements"));
		}

		PackedCollection within = new PackedCollection(shape(2), 0, permutation, 0,
				new ExplicitIndexTraversalOrdering(pack(1, 0)).compose(new DefaultTraversalOrdering(2)));
		assertEquals(10.0, within.toDouble(0));
		assertEquals(30.0, within.toDouble(1));
	}

	/**
	 * Filling a view of an ordered collection writes only the view's own stored elements, through
	 * the layout: the other elements of the collection it views are left untouched, and an element
	 * the layout leaves absent stays absent.
	 */
	@Test(timeout = 60000)
	public void fillOfViewWritesOnlyItsOwnElements() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		PackedCollection permutation = ordered(shape(4), values, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		PackedCollection tail = permutation.range(shape(2), 2);

		tail.fill(1.0, 2.0);
		assertLaidOutByShape(new double[] { 1.0, 2.0 }, tail);
		assertLaidOutByShape(new double[] { 30.0, 10.0, 1.0, 2.0 }, permutation);
		assertEquals(10.0, values.toDouble(0));
		assertEquals("logical element 3 is stored at position 1", 2.0, values.toDouble(1));
		assertEquals(30.0, values.toDouble(2));
		assertEquals("logical element 2 is stored at position 3", 1.0, values.toDouble(3));

		PackedCollection compact = compact();
		PackedCollection whole = new PackedCollection(shape(4), 0, compact, 0);
		whole.fill(5.0);
		assertLaidOutByShape(new double[] { 5.0, 0.0, 0.0, 5.0 }, compact);
	}

	/**
	 * The bulk writers that compute a value for every logical element, a function of the position
	 * (through {@link PackedCollection#identityFill()}) and a replacement of the existing value,
	 * write each element the ordering stores where it is read, and leave an absent element absent
	 * rather than refusing to write it. On a view of ordered data they write only the view's own
	 * elements.
	 */
	@Test(timeout = 60000)
	public void bulkWritersOfCompactCollectionWriteOnlyStoredElements() {
		PackedCollection compact = compact();

		compact.identityFill();
		assertLaidOutByShape(new double[] { 1.0, 0.0, 0.0, 1.0 }, compact);

		compact.replace(v -> v * 2.0 + 1.0);
		assertLaidOutByShape(new double[] { 3.0, 0.0, 0.0, 3.0 }, compact);

		PackedCollection stored = pack(5.0, 6.0);
		PackedCollection skew = ordered(shape(2, 2), stored, new ExplicitIndexTraversalOrdering(pack(-1, 0, 1, -1)));
		skew.identityFill();
		assertLaidOutByShape(new double[] { 0.0, 0.0, 0.0, 0.0 }, skew);
		assertEquals("the stored off-diagonal entries are written", 0.0, stored.toDouble(0));
		assertEquals(0.0, stored.toDouble(1));

		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		PackedCollection permutation = ordered(shape(4), values, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		permutation.range(shape(2), 2).replace(v -> v + 1.0);
		assertLaidOutByShape(new double[] { 30.0, 10.0, 41.0, 21.0 }, permutation);
	}

	/**
	 * A bulk write through a view of a permutation touches only the view's stored positions, even
	 * though it is made as one transfer over the span between the first and last of them: the
	 * delegate's elements inside that span, and outside it, keep their values.
	 */
	@Test(timeout = 60000)
	public void bulkWriteThroughViewPreservesMemoryInsideItsSpan() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0, 50.0);
		PackedCollection permutation = ordered(shape(4), values, new ExplicitIndexTraversalOrdering(pack(3, 0, 4, 1)));
		permutation.range(shape(2), 1).identityFill();

		assertLaidOutByShape(new double[] { 40.0, 1.0, 1.0, 20.0 }, permutation);
		assertEquals("position 0 is stored and written", 1.0, values.toDouble(0));
		assertEquals("position 1 lies inside the span but outside the view", 20.0, values.toDouble(1));
		assertEquals("position 2 lies inside the span but outside the view", 30.0, values.toDouble(2));
		assertEquals("position 3 lies inside the span but outside the view", 40.0, values.toDouble(3));
		assertEquals("position 4 is stored and written", 1.0, values.toDouble(4));
	}

	/**
	 * An {@link RGB} over ordered memory has a shape that carries the same ordering it reads
	 * through, so a kernel that reads it through {@code cp} sees the channels the host sees.
	 */
	@Test(timeout = 60000)
	public void colorOverOrderedMemoryReadsTheSameChannelsInKernels() {
		PackedCollection permutation = permutation();
		RGB color = new RGB(permutation, 1);

		assertEquals(color.getMemOrdering(), color.getShape().getOrder());
		assertEquals(10.0, color.getRed());
		assertEquals(40.0, color.getGreen());
		assertEquals(20.0, color.getBlue());
		assertEvaluatesTo(new double[] { 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(color)));
	}

	/**
	 * Copying an ordered collection, or a view at an offset into one, gives a collection that reads
	 * the same elements and owns its own memory: the copy takes the layout's backing memory, not as
	 * many leading positions as there are logical elements.
	 */
	@Test(timeout = 60000)
	public void copyOfOrderedViewReadsTheSameElements() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		PackedCollection permutation = ordered(shape(4), values, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		PackedCollection tail = permutation.range(shape(2), 2);

		PackedCollection tailCopy = new PackedCollection(tail);
		assertLaidOutByShape(new double[] { 40.0, 20.0 }, tailCopy);
		assertLaidOutByShape(new double[] { 30.0, 10.0, 40.0, 20.0 }, new PackedCollection(permutation));

		tailCopy.setMem(0, 7.0);
		assertEquals(7.0, tailCopy.toDouble(0));
		assertLaidOutByShape(new double[] { 30.0, 10.0, 40.0, 20.0 }, permutation);
		assertEquals(40.0, values.toDouble(3));

		PackedCollection compactCopy = new PackedCollection(compact());
		assertLaidOutByShape(new double[] { 2.0, 0.0, 0.0, 3.0 }, compactCopy);
		assertEquals("only the stored entries are allocated", 2, compactCopy.getDelegatedLength());
	}

	/**
	 * A {@link PackedCollection#delegate(int, int) flat view} of an ordered collection reads and
	 * writes its backing memory in order, ignoring the ordering the collection reads that memory
	 * through, starting the requested number of elements into the backing memory.
	 */
	@Test(timeout = 60000)
	public void delegateOfOrderedCollectionIsFlatBackingMemory() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		PackedCollection permutation = ordered(shape(4), values, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		assertLaidOutByShape(new double[] { 30.0, 10.0, 40.0, 20.0 }, permutation);

		PackedCollection whole = permutation.delegate(0, 4);
		assertTrue("the flat view should be regular", whole.getShape().isRegular());
		Assert.assertNull("the flat view should not inherit the ordering", whole.getMemOrdering());
		Assert.assertArrayEquals(new double[] { 10.0, 20.0, 30.0, 40.0 }, whole.toArray(), 0.0);

		PackedCollection middle = permutation.delegate(1, 2);
		assertEquals(2, middle.getMemLength());
		Assert.assertArrayEquals(new double[] { 20.0, 30.0 }, middle.toArray(), 0.0);

		middle.setMem(0, 7.0);
		assertEquals(7.0, values.toDouble(1));
		assertLaidOutByShape(new double[] { 30.0, 10.0, 40.0, 7.0 }, permutation);
	}

	/**
	 * A flat view of a regular view at an offset counts its offset from the start of that view, and
	 * {@link PackedCollection#delegate(MemoryData, int, int)} gives the same flat view over memory
	 * data that is not a {@link PackedCollection}.
	 */
	@Test(timeout = 60000)
	public void delegateHonorsViewOffsetAndPlainMemoryData() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0, 50.0);
		PackedCollection tail = values.range(shape(3), 2);
		Assert.assertArrayEquals(new double[] { 40.0, 50.0 }, tail.delegate(1, 2).toArray(), 0.0);

		Bytes raw = new Bytes(4, values, 1);
		PackedCollection view = PackedCollection.delegate(raw, 1, 3);
		Assert.assertArrayEquals(new double[] { 30.0, 40.0, 50.0 }, view.toArray(), 0.0);

		view.setMem(2, 9.0);
		assertEquals(9.0, values.toDouble(4));
	}

	/**
	 * The entries extracted from an ordered collection are its logical entries, read and written
	 * through its layout, as {@link PackedCollection#get(int)} would give them.
	 */
	@Test(timeout = 60000)
	public void extractedEntriesOfOrderedCollection() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		PackedCollection matrix = ordered(shape(2, 2), values, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));

		List<PackedCollection> entries = matrix.extract(PackedCollection::new).collect(Collectors.toList());
		assertEquals(2, entries.size());
		assertEquals(30.0, entries.get(0).toDouble(0));
		assertEquals(10.0, entries.get(0).toDouble(1));
		assertEquals(40.0, entries.get(1).toDouble(0));
		assertEquals(20.0, entries.get(1).toDouble(1));
		assertTrue(entries.get(1).hasSameElements(matrix.get(1)));

		entries.get(1).setMem(1, 7.0);
		assertEquals(7.0, matrix.toDouble(3));
		assertEquals("logical element 3 is stored at position 1", 7.0, values.toDouble(1));
	}

	/**
	 * The members a supplied bank creates over a view of ordered data that starts past its first
	 * logical element are that view's logical members: {@link PackedCollection#get(int)} hands the
	 * bank itself to the supply, so each member inherits the bank's composed ordering rather than
	 * reading raw memory of the underlying delegate.
	 */
	@Test(timeout = 60000)
	public void suppliedMembersOfOffsetOrderedView() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0, 50.0, 60.0);
		PackedCollection reversed = ordered(shape(6), values,
				new ExplicitIndexTraversalOrdering(pack(5, 4, 3, 2, 1, 0)));

		PackedCollection bank = Pair.bank(2, reversed, 1);
		assertEquals(50.0, bank.get(0).toDouble(0));
		assertEquals(40.0, bank.get(0).toDouble(1));
		assertEquals(30.0, bank.get(1).toDouble(0));
		assertEquals(20.0, bank.get(1).toDouble(1));

		bank.get(1).setMem(0, 7.0);
		assertEquals(7.0, reversed.toDouble(3));
		assertEquals("logical element 3 is stored at position 2", 7.0, values.toDouble(2));
		assertEquals("neighbouring stored values are untouched", 40.0, values.toDouble(3));
	}

	/**
	 * A collection whose ordering stores fewer elements than it has, allocated on a heap (as the
	 * subclasses that take their memory from {@link Heap#getDefault()} are), is created with its
	 * stored memory zeroed rather than refused for writing absent elements.
	 */
	@Test(timeout = 60000)
	public void compactCollectionAllocatedOnHeap() {
		PackedCollection table = pack(0, -1, -1, 1);
		Heap heap = new Heap(1024);

		try {
			PackedCollection compact = heap.use(() ->
					new PackedCollection(shape(2, 2), 1, null, 0, new ExplicitIndexTraversalOrdering(table)) {
						@Override
						public Heap getDefaultDelegate() { return Heap.getDefault(); }
					});
			assertNotNull("the collection should be allocated on the heap", compact.getDelegate());
			assertLaidOutByShape(new double[] { 0.0, 0.0, 0.0, 0.0 }, compact);

			compact.setMem(3, 3.0);
			assertLaidOutByShape(new double[] { 0.0, 0.0, 0.0, 3.0 }, compact);
		} finally {
			heap.destroy();
		}
	}

	/**
	 * Moving a collection onto memory with an explicit layout gives it that layout, and a move
	 * that is refused (here, at an offset beyond the memory) leaves the collection exactly as it
	 * was: its layout, its backing length and its memory. The same holds for data that keeps its
	 * ordering outside a shape.
	 */
	@Test(timeout = 60000)
	public void refusedDelegationKeepsTheLayout() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		TraversalOrdering swap = new ExplicitIndexTraversalOrdering(pack(1, 0));

		PackedCollection moved = new PackedCollection(shape(2));
		moved.setDelegate(values, 1, swap);
		assertEquals(swap, moved.getMemOrdering());
		assertEquals("element 0 is stored at position 1 from offset 1", 30.0, moved.toDouble(0));
		assertEquals(20.0, moved.toDouble(1));

		PackedCollection refused = pack(1.0, 2.0);
		try {
			refused.setDelegate(values, 10, swap);
			Assert.fail("an offset beyond the memory of the delegate is refused");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("out of bounds"));
		}

		Assert.assertNull(refused.getMemOrdering());
		Assert.assertNull(refused.getShape().getOrder());
		Assert.assertNull(refused.getDelegate());
		assertEquals(2, refused.getDelegatedLength());
		assertTrue(Arrays.equals(new double[] { 1.0, 2.0 }, refused.toArray()));

		Bytes bytes = new Bytes(2);
		try {
			bytes.setDelegate(values, 10, swap);
			Assert.fail("an offset beyond the memory of the delegate is refused");
		} catch (HardwareException expected) {
			Assert.assertNull(bytes.getMemOrdering());
			Assert.assertNull(bytes.getDelegate());
		}
	}

	/**
	 * A view of ordered data is serialized as it reads, its logical elements in order, not as
	 * the memory it views is laid out; serialized values cannot be read back into ordered data,
	 * which is left unchanged.
	 */
	@Test(timeout = 60000)
	public void serializationOfOrderedViewIsLogical() throws IOException {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		PackedCollection permutation = ordered(shape(4), values, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		PackedCollection tail = permutation.range(shape(2), 2);

		double[] persisted = new double[2];
		ByteBuffer.wrap(tail.persist()).asDoubleBuffer().get(persisted);
		assertEquals(40.0, persisted[0]);
		assertEquals(20.0, persisted[1]);

		ByteArrayOutputStream out = new ByteArrayOutputStream();
		permutation.persist(out);
		double[] streamed = new double[4];
		ByteBuffer.wrap(out.toByteArray()).asDoubleBuffer().get(streamed);
		assertTrue(Arrays.toString(streamed), Arrays.equals(new double[] { 30.0, 10.0, 40.0, 20.0 }, streamed));

		PackedCollection plain = new PackedCollection(shape(2));
		plain.read(tail.persist());
		assertTrue(Arrays.equals(new double[] { 40.0, 20.0 }, plain.toArray()));

		try {
			tail.read(plain.persist());
			Assert.fail("serialized values cannot be read into ordered data");
		} catch (UnsupportedOperationException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("ordered"));
		}

		assertTrue(Arrays.equals(new double[] { 10.0, 20.0, 30.0, 40.0 }, values.toArray()));
	}

	/**
	 * A constant read of ordered data as a {@link TraversableExpression} gives the logical
	 * element the host reads, not the value at that position of its memory: through a
	 * permutation, through a view part way into it, and as zero for an element a compact
	 * layout leaves absent.
	 */
	@Test(timeout = 10000)
	public void constantValueOfOrderedDataFollowsTheLayout() {
		PackedCollection permutation = permutation();
		PackedCollection tail = permutation.range(shape(2), 2);
		PackedCollection compact = compact();
		PackedCollection plain = pack(10.0, 20.0, 30.0);

		double[] expected = { 30.0, 10.0, 40.0, 20.0 };
		for (int i = 0; i < expected.length; i++) {
			assertEquals("element " + i, expected[i],
					permutation.getValueAt(new IntegerConstant(i)).doubleValue().getAsDouble());
		}

		assertEquals(40.0, tail.getValueAt(new IntegerConstant(0)).doubleValue().getAsDouble());
		assertEquals(20.0, tail.getValueAt(new IntegerConstant(1)).doubleValue().getAsDouble());
		assertEquals(2.0, compact.getValueAt(new IntegerConstant(0)).doubleValue().getAsDouble());
		assertEquals("an absent element is zero", 0.0,
				compact.getValueAt(new IntegerConstant(1)).doubleValue().getAsDouble());
		assertEquals(3.0, compact.getValueAt(new IntegerConstant(3)).doubleValue().getAsDouble());
		assertEquals(20.0, plain.getValueAt(new IntegerConstant(1)).doubleValue().getAsDouble());
	}

	/**
	 * A constant read at the length of ordered data is past its last element and is refused,
	 * rather than read through the ordering, which may map that position to a stored element.
	 */
	@Test(timeout = 10000)
	public void constantValueAtLengthOfOrderedDataIsRefused() {
		PackedCollection root = pack(2.0, 3.0, 1.0);
		PackedCollection repeated = new PackedCollection(shape(6), 0, root, 0, new RepeatTraversalOrdering(3));
		assertEquals(1.0, repeated.getValueAt(new IntegerConstant(5)).doubleValue().getAsDouble());

		try {
			repeated.getValueAt(new IntegerConstant(6));
			Assert.fail("position 6 is past the six elements of the data");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("out of bounds"));
		}
	}

	/**
	 * Data read through an ordering that starts part way into ordered memory reads and contains
	 * only its own elements: the shift that starts its ordering would give the index before it
	 * and the index at its length stored elements outside it, so both are decided before the
	 * ordering is applied. This holds for memory read through such an ordering directly, and for
	 * the membership of a view of an ordered collection.
	 */
	@Test(timeout = 10000)
	public void readsOutsideAnOrderedViewAreBounded() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		Bytes shifted = new Bytes(2);
		shifted.setDelegate(values, 0, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)).from(2));

		assertEquals(2, shifted.getMemLength());
		assertEquals(40.0, shifted.toDouble(0));
		assertEquals(20.0, shifted.toDouble(1));
		assertEquals("the index before the data is not one of its elements", 0.0, shifted.toDouble(-1));

		try {
			shifted.toDouble(2);
			Assert.fail("index 2 is past the two elements of the data");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("beyond the length"));
		}

		assertFalse(shifted.containsIndex(-1).orElseThrow());
		assertTrue(shifted.containsIndex(1).orElseThrow());
		assertFalse(shifted.containsIndex(2).orElseThrow());

		PackedCollection permutation = permutation();
		PackedCollection tail = permutation.range(shape(2), 2);
		PackedCollection middle = permutation.range(shape(2), 1);

		assertFalse(tail.containsIndex(-1).orElseThrow());
		assertTrue(tail.containsIndex(0).orElseThrow());
		assertTrue(tail.containsIndex(1).orElseThrow());
		assertFalse(tail.containsIndex(2).orElseThrow());
		assertFalse(middle.containsIndex(2).orElseThrow());
		assertTrue("the collection itself still contains the element after the view",
				permutation.containsIndex(3).orElseThrow());
	}

	/**
	 * The ordering of the elements of an ordering from an offset on maps each index as the
	 * original maps the index that many places later, and addresses the same memory, so it has
	 * the same length; from offset zero it is the original ordering.
	 */
	@Test(timeout = 10000)
	public void orderingFromOffsetAddressesTheSameMemory() {
		TraversalOrdering table = new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1));
		TraversalOrdering tail = table.from(2);

		assertTrue(table.from(0) == table);
		assertEquals(table.getLength(), tail.getLength());
		assertEquals(3, tail.indexOf(0));
		assertEquals(1, tail.indexOf(1));
		assertEquals(tail, table.from(2));
		assertFalse(tail.equals(table.from(1)));

		try {
			table.from(-1);
			Assert.fail("a view cannot start before the first element");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("negative"));
		}
	}

	/**
	 * A collection that keeps the memory it was allocated with cannot be given a layout that
	 * addresses more elements than that memory holds, and the refusal leaves it unchanged; a
	 * layout within that memory is accepted.
	 */
	@Test(timeout = 10000)
	public void layoutBeyondOwnMemoryIsRefused() {
		PackedCollection owned = pack(1.0, 2.0);

		try {
			owned.setDelegate(null, 0, new DefaultTraversalOrdering(4));
			Assert.fail("a layout of four elements does not fit in memory of two");
		} catch (HardwareException expected) {
			assertTrue(expected.getMessage(), expected.getMessage().contains("exceeds the 2 elements"));
		}

		Assert.assertNull(owned.getMemOrdering());
		assertEquals(2, owned.getDelegatedLength());
		assertTrue(Arrays.equals(new double[] { 1.0, 2.0 }, owned.toArray()));

		TraversalOrdering swap = new ExplicitIndexTraversalOrdering(pack(1, 0));
		owned.setDelegate(null, 0, swap);
		assertEquals(swap, owned.getMemOrdering());
		assertEquals(2.0, owned.toDouble(0));
		assertEquals(1.0, owned.toDouble(1));
	}

	/**
	 * A layout of owned memory is bounded from the offset it starts at: a layout that fits the
	 * memory only from its start is refused at a later offset, as is a negative offset, and
	 * either refusal leaves the layout and offset as they were.
	 */
	@Test(timeout = 10000)
	public void layoutBeyondOwnMemoryAtOffsetIsRefused() {
		PackedCollection owned = pack(1.0, 2.0);

		for (int offset : new int[] { 1, -1 }) {
			try {
				owned.setDelegate(null, offset, new DefaultTraversalOrdering(2));
				Assert.fail("a layout of two elements at " + offset + " does not fit in memory of two");
			} catch (HardwareException expected) {
				assertTrue(expected.getMessage(), expected.getMessage().contains("exceeds the 2 elements"));
			}

			Assert.assertNull(owned.getMemOrdering());
			assertEquals(0, owned.getOffset());
			assertTrue(Arrays.equals(new double[] { 1.0, 2.0 }, owned.toArray()));
		}

		TraversalOrdering single = new ExplicitIndexTraversalOrdering(pack(0, -1));
		owned.setDelegate(null, 1, single);
		assertEquals(1, owned.getOffset());
		assertEquals(2.0, owned.toDouble(0));
		assertEquals(0.0, owned.toDouble(1));
	}

	/**
	 * A collection over ordered data that is itself a view at a non-zero offset of its memory
	 * reads that memory from where the data reads it, through the data's ordering, both on the
	 * host and in a kernel, and so does a view of it from a later logical element.
	 */
	@Test(timeout = 60000)
	public void collectionOverOffsetOrderedDataReadsFromItsOffset() {
		PackedCollection buffer = pack(1.0, 2.0, 3.0, 10.0, 20.0, 30.0, 40.0);
		Bytes data = new Bytes(4, 1, buffer, 3, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)));
		assertTrue(Arrays.equals(new double[] { 30.0, 10.0, 40.0, 20.0 }, data.toArray()));

		PackedCollection whole = new PackedCollection(shape(4), 0, data, 0);
		assertEquals(3, whole.getOffset());
		assertTrue(Arrays.equals(new double[] { 30.0, 10.0, 40.0, 20.0 }, whole.toArray()));
		assertEvaluatesTo(new double[] { 60.0, 20.0, 80.0, 40.0 }, () -> c(2).multiply(cp(whole)));

		PackedCollection tail = new PackedCollection(shape(2), 0, data, 2);
		assertEquals(3, tail.getOffset());
		assertTrue(Arrays.equals(new double[] { 40.0, 20.0 }, tail.toArray()));
		assertEvaluatesTo(new double[] { 80.0, 40.0 }, () -> c(2).multiply(cp(tail)));
	}

	/**
	 * Returns a layout of four elements that stores only the first and the last, at the two
	 * positions it addresses, which is shorter than memory holding all four.
	 *
	 * @return a mask of length two over four elements
	 */
	private TraversalOrdering storedPair() {
		return new IndexMaskTraversalOrdering(pack(0, 3));
	}

	/**
	 * Owned memory given a shorter layout is still deallocated with the length it was allocated
	 * with, by destruction and by reassignment, and so is each version of it cached on another
	 * provider; a layout up to that length remains acceptable after a shorter one.
	 */
	@Test(timeout = 10000)
	public void shorterLayoutDeallocatesTheAllocatedLength() {
		RecordingProvider first = new RecordingProvider();
		Bytes owned = new Bytes(first.allocate(4), 4, true) { };

		owned.setDelegate(null, 0, storedPair());
		assertEquals(2, owned.getDelegatedLength());
		owned.setDelegate(null, 0, new DefaultTraversalOrdering(4));
		assertEquals(4, owned.getDelegatedLength());
		owned.setDelegate(null, 0, storedPair());

		owned.destroy();
		Assert.assertEquals(List.of(4), first.deallocated);

		RecordingProvider original = new RecordingProvider();
		RecordingProvider other = new RecordingProvider();
		Bytes versioned = new Bytes(original.allocate(4), 4, true) { };
		versioned.setDelegate(null, 0, storedPair());

		versioned.reallocate(other);
		Assert.assertEquals(List.of(2), other.allocated);
		versioned.reallocate(original);
		Assert.assertEquals("the cached version is reused rather than allocated again",
				List.of(4), original.allocated);

		versioned.destroy();
		Assert.assertEquals(List.of(4), original.deallocated);
		Assert.assertEquals(List.of(2), other.deallocated);
	}

	/**
	 * A version cached on a provider while the layout was shorter is not reused once the layout
	 * has grown back beyond its length: it is deallocated with the length it was allocated with,
	 * and memory of the current length is allocated in its place and holds every element. A
	 * cached version long enough for the current layout is still reused.
	 */
	@Test(timeout = 10000)
	public void undersizedCachedVersionIsNotReused() {
		RecordingProvider original = new RecordingProvider();
		RecordingProvider other = new RecordingProvider();
		Memory initial = original.allocate(4);
		original.setMem(initial, 0, new double[] { 1.0, 2.0, 3.0, 4.0 }, 0, 4);
		Bytes data = new Bytes(initial, 4, true) { };

		data.setDelegate(null, 0, storedPair());
		data.reallocate(other);
		data.reallocate(original);
		Assert.assertEquals(List.of(2), other.allocated);
		Assert.assertEquals(List.of(4), original.allocated);

		data.setDelegate(null, 0, new DefaultTraversalOrdering(4));
		data.reallocate(other);
		Assert.assertEquals("the undersized version is released at its own length",
				List.of(2), other.deallocated);
		Assert.assertEquals("memory of the current length replaces it", List.of(2, 4), other.allocated);
		assertEquals(4, ((ArrayMemory) data.getMem()).data().length);
		assertTrue(Arrays.equals(new double[] { 1.0, 2.0, 3.0, 4.0 }, data.toArray()));

		data.reallocate(original);
		Assert.assertEquals("the cached version of four elements is reused", List.of(4), original.allocated);
		assertTrue(Arrays.equals(new double[] { 1.0, 2.0, 3.0, 4.0 }, data.toArray()));

		data.destroy();
		Assert.assertEquals(List.of(4), original.deallocated);
		Assert.assertEquals(List.of(2, 4), other.deallocated);
	}

	/**
	 * A detached view of ordered data keeps its ordering, so it reads the same logical elements
	 * as the data it was taken from, for the root and for a view part way into it; a detached
	 * view of unordered data has no ordering and reads the same region of memory.
	 */
	@Test(timeout = 10000)
	public void detachedViewKeepsTheOrdering() {
		PackedCollection permutation = permutation();
		MemoryData detachedRoot = permutation.detachedView();
		assertEquals(permutation.getMemOrdering(), detachedRoot.getMemOrdering());
		assertTrue(Arrays.equals(new double[] { 30.0, 10.0, 40.0, 20.0 }, detachedRoot.toArray()));

		PackedCollection view = permutation.range(shape(2), 2);
		MemoryData detachedView = view.detachedView();
		assertEquals(view.getMemOrdering(), detachedView.getMemOrdering());
		assertEquals(2, detachedView.getMemLength());
		assertTrue(Arrays.equals(new double[] { 40.0, 20.0 }, detachedView.toArray()));
		assertEquals(permutation.getMem(), detachedView.getMem());

		PackedCollection plain = pack(1.0, 2.0, 3.0, 4.0).range(shape(2), 1);
		MemoryData detachedPlain = plain.detachedView();
		Assert.assertNull(detachedPlain.getMemOrdering());
		assertEquals(plain.getOffset(), detachedPlain.getOffset());
		assertTrue(Arrays.equals(new double[] { 2.0, 3.0 }, detachedPlain.toArray()));
	}

	/**
	 * The membership of an ordered view at an index that is not a constant consults the
	 * ordering only when the index lies within the view, through a conditional rather than a
	 * conjunction, whose operands would all be evaluated; a constant index out of range is not
	 * looked up at all, and one within it is the membership the ordering gives.
	 */
	@Test(timeout = 10000)
	public void membershipOfOrderedViewGuardsTheLookup() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		Bytes view = new Bytes(2);
		view.setDelegate(values, 0, new DefaultTraversalOrdering(4).from(2));

		Expression<Boolean> member = view.containsIndex(new KernelIndex().withLimit(4));
		assertTrue(member.getClass().getSimpleName(), member instanceof Conditional);
		assertEquals(Boolean.class, member.getType());
		assertFalse(member.getChildren().get(2).booleanValue().orElseThrow());
		assertFalse("the range of a kernel index is not known", member.getChildren().get(0).booleanValue().isPresent());

		assertTrue(view.containsIndex(new IntegerConstant(5)) instanceof BooleanConstant);
		assertFalse(view.containsIndex(new IntegerConstant(5)).booleanValue().orElseThrow());
		assertTrue(view.containsIndex(new IntegerConstant(1)).booleanValue().orElseThrow());

		Bytes shifted = new Bytes(2);
		shifted.setDelegate(values, 0, new ExplicitIndexTraversalOrdering(pack(2, 0, 3, 1)).from(2));
		assertFalse("the lookup table is not read past the view",
				shifted.containsIndex(new IntegerConstant(2)).booleanValue().orElseThrow());
	}

	/**
	 * Memory backed by an array, allocated by a provider that records the length of every
	 * allocation and deallocation it is asked for.
	 */
	private static class RecordingProvider extends AbstractMemoryProvider<Memory> {
		/** The length of each allocation, in order. */
		private final List<Integer> allocated = new ArrayList<>();
		/** The length passed to each deallocation, in order. */
		private final List<Integer> deallocated = new ArrayList<>();

		@Override
		public String getName() { return "RECORDING"; }

		@Override
		public int getNumberSize() { return Double.BYTES; }

		@Override
		public Memory allocate(int size) {
			allocated.add(size);
			return new ArrayMemory(this, new double[size]);
		}

		@Override
		public void deallocate(int size, Memory mem) { deallocated.add(size); }

		@Override
		public void getMem(Memory mem, int sOffset, double[] out, int oOffset, int length) {
			System.arraycopy(((ArrayMemory) mem).data, sOffset, out, oOffset, length);
		}

		@Override
		public void setMem(Memory mem, int offset, double[] source, int srcOffset, int length) {
			System.arraycopy(source, srcOffset, ((ArrayMemory) mem).data, offset, length);
		}

		@Override
		public void setMem(Memory mem, int offset, Memory source, int srcOffset, int length) {
			setMem(mem, offset, source.toArray(srcOffset, length), 0, length);
		}
	}

	/**
	 * Memory held in a {@code double[]} by a {@link RecordingProvider}.
	 *
	 * @param provider the provider that allocated it
	 * @param data     the values
	 */
	private record ArrayMemory(MemoryProvider provider, double[] data) implements Memory {
		@Override
		public MemoryProvider getProvider() { return provider; }
	}

	/**
	 * Unordered data is serialized as its memory, big-endian, exactly as the bytes its memory
	 * gives, including for a view part way into other memory.
	 */
	@Test(timeout = 10000)
	public void serializationOfUnorderedDataIsItsMemory() {
		PackedCollection values = pack(10.0, 20.0, 30.0, 40.0);
		PackedCollection view = values.range(shape(2), 1);

		byte[] expected = values.getMem().getBytes(view.getOffset(), 2).array();
		assertTrue(Arrays.equals(expected, view.persist()));

		double[] persisted = new double[2];
		ByteBuffer.wrap(view.persist()).asDoubleBuffer().get(persisted);
		assertEquals(20.0, persisted[0]);
		assertEquals(30.0, persisted[1]);
	}

	/**
	 * Views of the same elements of an ordered collection, created separately, have the same
	 * elements, since their orderings are equal; a view at another start does not.
	 */
	@Test(timeout = 10000)
	public void separatelyCreatedViewsHaveTheSameElements() {
		PackedCollection permutation = permutation();
		PackedCollection first = new PackedCollection(shape(2), 0, permutation, 2);
		PackedCollection second = permutation.range(shape(2), 2);
		PackedCollection other = permutation.range(shape(2), 1);

		assertTrue(first.hasSameElements(second));
		assertFalse(first.hasSameElements(other));
	}

	/**
	 * A sparse matrix whose entries are themselves stored through an ordering (in reverse, read
	 * back through a permutation) has a single layout composing both, and it equals the same
	 * matrix stored directly: on the host, through its transpose, and in a product of its
	 * transpose. The transpose of the composed layout is the transpose of the sparse ordering
	 * followed by the ordering of the entries.
	 */
	@Test(timeout = 60000)
	public void sparseMatrixOverOrderedEntries() {
		int[] offsets = { 0, 2, 2, 7, 8 };
		int[] columns = { 3, 0, 0, 1, 2, 3, 4, 2 };
		PackedCollection direct = new PackedCollection(shape(4, 6), 0,
				pack(2.0, -1.0, 3.0, -4.0, 5.0, 6.0, -7.0, 8.0), 0,
				CompressedRowTraversalOrdering.of(6, offsets, columns));
		PackedCollection entries = new PackedCollection(shape(8), 0,
				pack(8.0, -7.0, 6.0, 5.0, -4.0, 3.0, -1.0, 2.0), 0,
				SplitIndexTraversalOrdering.of(7, 6, 5, 4, 3, 2, 1, 0));
		PackedCollection nested = new PackedCollection(shape(4, 6), 0, entries, 0,
				CompressedRowTraversalOrdering.of(6, offsets, columns));

		assertEquals(Arrays.toString(direct.toArray()), Arrays.toString(nested.toArray()));
		assertTrue("the transpose should be described structurally",
				nested.getShape().getOrder().transpose(4, 6).isPresent());

		PackedCollection directTranspose = cp(direct).transpose().evaluate();
		PackedCollection nestedTranspose = cp(nested).transpose().evaluate();
		assertEquals(Arrays.toString(directTranspose.toArray()), Arrays.toString(nestedTranspose.toArray()));

		PackedCollection x = pack(1.0, 2.0, 3.0, 4.0);
		double[] expected = matmul(cp(direct).transpose(), cp(x)).evaluate().toArray();
		assertEvaluatesTo(expected, () -> matmul(cp(nested).transpose(), cp(x)));
	}
}
