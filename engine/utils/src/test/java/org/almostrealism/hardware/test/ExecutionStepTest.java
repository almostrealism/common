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

package org.almostrealism.hardware.test;

import io.almostrealism.code.Computation;
import io.almostrealism.code.Operator;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessCollection;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.profile.OperationWithInfo;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Operation;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.computations.GeneratedColorProducer;
import org.almostrealism.collect.computations.DynamicCollectionProducer;
import org.almostrealism.collect.computations.ReshapeProducer;
import org.almostrealism.graph.CollectionReceptor;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.hardware.computations.Assignment;
import org.almostrealism.hardware.computations.DelegatedProducer;
import org.almostrealism.hardware.computations.Loop;
import org.almostrealism.hardware.computations.Periodic;
import org.almostrealism.hardware.mem.ExecutionStep;
import org.almostrealism.hardware.mem.MemoryRegionList;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collection;
import java.util.List;
import java.util.function.Supplier;

/**
 * Tests {@link OperationList#getExecutionSteps()}: the units a list runs one after another,
 * with the memory each touches and writes, following the rule {@link OperationList#get()}
 * uses to decide whether a list compiles into one kernel.
 */
public class ExecutionStepTest extends TestSuiteBase {
	/**
	 * A list that compiles into one kernel is one step, which touches every collection any
	 * member reads or writes and writes every destination.
	 */
	@Test(timeout = 60000)
	public void fusedListIsOneStep() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(8);
		PackedCollection c = new PackedCollection(8);

		OperationList list = new OperationList("fused");
		list.add(a(p(b), cp(a).multiply(2.0)));
		list.add(a(p(c), cp(b).add(1.0)));
		Assert.assertTrue(list.isUniformComputation());

		List<ExecutionStep> steps = list.getExecutionSteps();
		Assert.assertEquals(1, steps.size());
		ExecutionStep step = steps.get(0);
		Assert.assertTrue(step.isResolvable());
		assertContains(step.getTouched().getRegions(), a, b, c);
		assertContains(step.getWritten().getRegions(), b, c);
		Assert.assertFalse(step.getWritten().getRegions().contains(a));
		assertContains(step.getRead().getRegions(), a, b);
		Assert.assertFalse(step.getRead().getRegions().contains(c));
		Assert.assertTrue(step.isOverwrittenBeforeRead(b));
		Assert.assertFalse(step.isOverwrittenBeforeRead(a));
	}

	/**
	 * The regions an operation declares it overwrites are incomplete when the operation's own
	 * destinations are incomplete, even though every node beneath its destinations is complete,
	 * and complete when the same operation declares complete destinations; the regions found are
	 * the same either way. An operation that is not a {@link Process} has incomplete destinations.
	 */
	@Test(timeout = 60000)
	public void destinationsCarryTheOperationsOwnCompleteness() {
		PackedCollection a = new PackedCollection(8);

		MemoryRegionList complete = MemoryRegionList.destinations(new ChildOperation(p(a), true));
		Assert.assertTrue(complete.isComplete());
		Assert.assertEquals(1, complete.getRegions().size());
		assertContains(complete.getRegions(), a);

		MemoryRegionList incomplete = MemoryRegionList.destinations(new ChildOperation(p(a), false));
		Assert.assertFalse(incomplete.isComplete());
		Assert.assertEquals(1, incomplete.getRegions().size());
		assertContains(incomplete.getRegions(), a);

		MemoryRegionList opaque = MemoryRegionList.destinations(() -> () -> { });
		Assert.assertFalse(opaque.isComplete());
		Assert.assertTrue(opaque.getRegions().isEmpty());
	}

	/**
	 * A list with a member that is not a computation runs its members one by one, so each
	 * member is a step of its own, in order; a member that exposes no process tree is not
	 * resolvable, while the others are.
	 */
	@Test(timeout = 60000)
	public void listWithOpaqueMemberHasOneStepPerMember() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(8);

		OperationList list = new OperationList("sequence");
		list.add(a(p(b), cp(a).multiply(2.0)));
		list.add(() -> () -> { });
		list.add(a(p(a), cp(b).add(1.0)));
		Assert.assertFalse(list.isUniformComputation());

		List<ExecutionStep> steps = list.getExecutionSteps();
		Assert.assertEquals(3, steps.size());
		Assert.assertTrue(steps.get(0).isResolvable());
		Assert.assertFalse(steps.get(1).isResolvable());
		Assert.assertTrue(steps.get(2).isResolvable());

		assertContains(steps.get(0).getWritten().getRegions(), b);
		assertContains(steps.get(2).getWritten().getRegions(), a);
		Assert.assertTrue(steps.get(1).getTouched().getRegions().isEmpty());
	}

	/**
	 * A computation whose argument is produced by a closure over a collection hides that
	 * collection from the walk of its tree, so the step is not resolvable, even though the
	 * operation itself is a computation; the same computation over a provider is resolvable.
	 */
	@Test(timeout = 60000)
	public void computationWithOpaqueArgumentIsNotResolvable() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(8);
		PackedCollection hidden = new PackedCollection(8);

		OperationList visible = new OperationList("visible");
		visible.add(a(p(b), cp(a).add(cp(hidden))));
		Assert.assertTrue(visible.getExecutionSteps().get(0).isResolvable());

		OperationList opaque = new OperationList("opaque");
		opaque.add(a(p(b), cp(a).add(new DynamicCollectionProducer(shape(8), args -> hidden))));

		List<ExecutionStep> steps = opaque.getExecutionSteps();
		Assert.assertEquals(1, steps.size());
		Assert.assertFalse(steps.get(0).isResolvable());
		assertContains(steps.get(0).getTouched().getRegions(), a, b);
		Assert.assertTrue(steps.get(0).getTouched().getRegions().stream()
				.noneMatch(r -> r.getRootDelegate() == hidden.getRootDelegate()));
	}

	/**
	 * The destination of an assignment counts as written even when it is a reshape of a
	 * collection rather than the collection's own provider.
	 */
	@Test(timeout = 60000)
	public void reshapedDestinationIsWritten() {
		PackedCollection a = new PackedCollection(2, 4);
		PackedCollection b = new PackedCollection(8);

		OperationList list = new OperationList("reshaped");
		list.add(a(traverseEach(p(a)), cp(b).reshape(2, 4).multiply(3.0)));

		List<ExecutionStep> steps = list.getExecutionSteps();
		Assert.assertEquals(1, steps.size());
		assertContains(steps.get(0).getWritten().getRegions(), a);
		assertContains(steps.get(0).getTouched().getRegions(), a, b);
	}

	/**
	 * An assignment to part of a collection does not overwrite it, so the collection is not
	 * reported as written, and counts as read, since the rest of its values survive.
	 */
	@Test(timeout = 60000)
	public void partialDestinationIsNotOverwritten() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(4);

		OperationList list = new OperationList("partial");
		list.add(a(subset(shape(4), p(a), 0), cp(b).multiply(2.0)));

		List<ExecutionStep> steps = list.getExecutionSteps();
		Assert.assertEquals(1, steps.size());
		Assert.assertTrue(steps.get(0).getWritten().getRegions().isEmpty());
		Assert.assertFalse(steps.get(0).isOverwrittenBeforeRead(a));
		assertContains(steps.get(0).getRead().getRegions(), a, b);
	}

	/**
	 * An assignment whose destination selects the elements it writes through an index, here a
	 * repeat of the first half of a collection, does not overwrite the collection even though it
	 * writes as many elements as the collection holds: it writes the first half twice and the
	 * second half never.
	 */
	@Test(timeout = 60000)
	public void repeatedDestinationIsNotOverwritten() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(2, 4);

		OperationList list = new OperationList("repeated");
		list.add(a(repeat(2, subset(shape(4), p(a), 0)), cp(b).multiply(2.0)));

		List<ExecutionStep> steps = list.getExecutionSteps();
		Assert.assertEquals(1, steps.size());
		Assert.assertTrue(steps.get(0).getWritten().getRegions().isEmpty());
		Assert.assertFalse(steps.get(0).isOverwrittenBeforeRead(a));
		assertContains(steps.get(0).getRead().getRegions(), a, b);
	}

	/**
	 * An assignment of a collection to itself reads the collection through the same process it
	 * writes, so the collection counts as read and is not overwritten before it is read.
	 */
	@Test(timeout = 60000)
	public void selfAssignmentReadsItsDestination() {
		PackedCollection a = new PackedCollection(8);
		Producer<PackedCollection> pa = p(a);

		OperationList list = new OperationList("self");
		list.add(a(pa, pa));

		List<ExecutionStep> steps = list.getExecutionSteps();
		Assert.assertEquals(1, steps.size());
		assertContains(steps.get(0).getWritten().getRegions(), a);
		assertContains(steps.get(0).getRead().getRegions(), a);
		Assert.assertFalse(steps.get(0).isOverwrittenBeforeRead(a));
	}

	/**
	 * A copy reports its target as overwritten only when the target is a provider, or a reshape
	 * of one with no ordering, and the copy covers all of its memory. A computed target exposes
	 * the provider beneath it but evaluates to other memory, a repeated view writes some elements
	 * twice and others never, and a copy into the leading part of the target leaves the tail
	 * untouched, so none of them is reported.
	 */
	@Test(timeout = 60000)
	public void copyOverwritesOnlyAWholeProvider() {
		PackedCollection src = new PackedCollection(8);
		PackedCollection dst = new PackedCollection(8);

		Assert.assertEquals(1, destinationsOf(copy("direct", p(src), p(dst), 8)).size());
		Assert.assertEquals(1, destinationsOf(copy("reshaped", p(src),
				reshape(shape(2, 4), p(dst)), 8)).size());
		Assert.assertTrue(destinationsOf(copy("computed", p(src),
				cp(dst).add(1.0), 8)).isEmpty());
		Assert.assertTrue(destinationsOf(copy("repeated", p(src),
				repeat(2, subset(shape(4), p(dst), 0)), 8)).isEmpty());
		Assert.assertTrue(destinationsOf(copy("short", subset(shape(4), p(src), 0),
				subset(shape(4), p(dst), 0), 4)).isEmpty());

		ExecutionStep computed = new ExecutionStep(copy("computed", p(src), cp(dst).add(1.0), 8));
		Assert.assertTrue(computed.getWritten().getRegions().isEmpty());
		Assert.assertFalse(computed.isOverwrittenBeforeRead(dst));
	}

	/**
	 * {@link MemoryRegionList#overwritten(Process, long)} returns the one region a write of the
	 * given extent replaces in full: the provider's memory for the provider itself or an unordered
	 * reshape of it, when the extent reaches the end of that memory. A write one element short,
	 * a computed destination and a repeated view replace nothing, and the result is then empty.
	 */
	@Test(timeout = 60000)
	public void overwrittenReturnsTheWholeProviderRegion() {
		PackedCollection dst = new PackedCollection(8);

		MemoryRegionList direct = MemoryRegionList.overwritten((Process<?, ?>) p(dst), 8);
		Assert.assertEquals(1, direct.getRegions().size());
		assertContains(direct.getRegions(), dst);

		MemoryRegionList longer = MemoryRegionList.overwritten((Process<?, ?>) p(dst), 16);
		Assert.assertEquals(1, longer.getRegions().size());
		assertContains(longer.getRegions(), dst);

		MemoryRegionList reshaped = MemoryRegionList.overwritten(
				(Process<?, ?>) reshape(shape(2, 4), p(dst)), 8);
		Assert.assertEquals(1, reshaped.getRegions().size());
		assertContains(reshaped.getRegions(), dst);

		Assert.assertTrue(MemoryRegionList.overwritten((Process<?, ?>) p(dst), 7).getRegions().isEmpty());
		Assert.assertTrue(MemoryRegionList.overwritten((Process<?, ?>) p(dst), 0).getRegions().isEmpty());
		Assert.assertTrue(MemoryRegionList.overwritten((Process<?, ?>) cp(dst).add(1.0), 8).getRegions().isEmpty());
		Assert.assertTrue(MemoryRegionList.overwritten(
				(Process<?, ?>) repeat(2, subset(shape(4), p(dst), 0)), 8).getRegions().isEmpty());
	}

	/**
	 * {@link MemoryRegionList#mayTouch(MemoryRegionList)} is false only when both walks are complete
	 * and name disjoint memory: memory that overlaps, that names no region, or that either walk
	 * could not find may be touched.
	 */
	@Test(timeout = 60000)
	public void mayTouchUnlessKnownDisjoint() {
		PackedCollection root = new PackedCollection(8);
		PackedCollection other = new PackedCollection(8);
		MemoryRegionList first = MemoryRegionList.providers((Process<?, ?>) p(root.range(shape(4))));
		MemoryRegionList second = MemoryRegionList.providers((Process<?, ?>) p(root.range(shape(4), 4)));
		MemoryRegionList opaque = MemoryRegionList.destinations(() -> () -> { });

		Assert.assertFalse(first.mayTouch(second));
		Assert.assertFalse(first.mayTouch(MemoryRegionList.providers((Process<?, ?>) p(other))));
		Assert.assertTrue(first.mayTouch(MemoryRegionList.providers((Process<?, ?>) p(root))));
		Assert.assertTrue(first.mayTouch(new MemoryRegionList()));
		Assert.assertFalse(new MemoryRegionList().mayTouch(first));
		Assert.assertTrue(first.mayTouch(opaque));
		Assert.assertTrue(opaque.mayTouch(first));
	}

	/**
	 * A destination that exposes exactly one provider region, but whose tree also reports
	 * incomplete destinations, may touch memory the walk cannot see, so it replaces nothing. The
	 * reshape evaluates to an opaque evaluable, so the walk descends to the provider beneath it.
	 */
	@Test(timeout = 60000)
	public void overwrittenRequiresCompleteWalk() {
		PackedCollection dst = new PackedCollection(8);

		ReshapeProducer hiding = new ReshapeProducer(shape(2, 4), p(dst)) {
			@Override
			public Evaluable<PackedCollection> get() {
				return args -> super.get().evaluate(args);
			}

			@Override
			public ProcessCollection getDestinations() {
				return new ProcessCollection(super.getDestinations(), false);
			}
		};

		Assert.assertTrue(hiding.isProvider());
		Assert.assertFalse(MemoryRegionList.providers(hiding).isComplete());
		Assert.assertEquals(1, MemoryRegionList.providers(hiding).getRegions().size());
		Assert.assertTrue(MemoryRegionList.overwritten(hiding, 8).getRegions().isEmpty());
	}

	/**
	 * The copy a {@link CollectionReceptor} performs on the host exposes the collection it writes
	 * as well as the one it reads, and does not declare the destination overwritten, since it may
	 * write a single row of it. With a callback, which may touch any memory, it exposes nothing.
	 */
	@Test(timeout = 60000)
	public void receptorCopyExposesItsDestination() {
		PackedCollection in = new PackedCollection(8);
		PackedCollection dest = new PackedCollection(8);

		ExecutionStep step = new ExecutionStep(new CollectionReceptor(dest).push(p(in)));
		Assert.assertTrue(step.isResolvable());
		assertContains(step.getTouched().getRegions(), in, dest);
		Assert.assertTrue(step.getWritten().getRegions().isEmpty());
		Assert.assertFalse(step.isOverwrittenBeforeRead(dest));

		ExecutionStep withCallback = new ExecutionStep(new CollectionReceptor(dest, null, () -> { }).push(p(in)));
		Assert.assertFalse(withCallback.isResolvable());
	}

	/**
	 * A wrapper that isolates an operation, or attaches profiling metadata to it, reports the
	 * completeness of the destinations of the operation it wraps, so a step over the wrapper is not resolvable
	 * when the wrapped operation is not, even though the wrapper exposes the wrapped children.
	 */
	@Test(timeout = 60000)
	public void wrappersReportCompletenessOfWrappedOperation() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(8);

		Assignment<PackedCollection> visible = a(p(b), cp(a).multiply(2.0));
		Assignment<PackedCollection> hidden =
				new Assignment<>(8, p(b), cp(a).multiply(2.0)) {
					@Override
					public ProcessCollection getDestinations() {
						return new ProcessCollection(super.getDestinations(), false);
					}
				};
		Assert.assertFalse(hidden.getChildren().isEmpty());

		OperationMetadata metadata = new OperationMetadata("wrapped", "wrapped operation");
		List<Process<Process<?, ?>, Runnable>> visibleWrappers =
				List.of(visible.isolate(), OperationWithInfo.of(metadata, visible));
		List<Process<Process<?, ?>, Runnable>> hiddenWrappers =
				List.of(hidden.isolate(), OperationWithInfo.of(metadata, hidden));

		for (Process<Process<?, ?>, Runnable> wrapper : visibleWrappers) {
			Assert.assertTrue(wrapper.getDestinations().isComplete());
			Assert.assertTrue(new ExecutionStep(wrapper).isResolvable());
		}

		for (Process<Process<?, ?>, Runnable> wrapper : hiddenWrappers) {
			Assert.assertFalse(wrapper.getDestinations().isComplete());
			Assert.assertFalse(new ExecutionStep(wrapper).isResolvable());
		}
	}

	/**
	 * The isolation wrapper of a plain {@link Operation} reports the destinations, and
	 * whether they are complete, of the operation it wraps, since it exposes the wrapped operation's children
	 * in place of the operation itself.
	 */
	@Test(timeout = 60000)
	public void isolatedOperationReportsWrappedDestinations() {
		PackedCollection a = new PackedCollection(8);

		Process<Process<?, ?>, Runnable> visible = new ChildOperation(p(a), true).isolate();
		Process<Process<?, ?>, Runnable> hidden = new ChildOperation(p(a), false).isolate();
		Assert.assertFalse(hidden.getChildren().isEmpty());

		Assert.assertTrue(visible.getDestinations().isComplete());
		Assert.assertEquals(1, visible.getDestinations().size());
		Assert.assertTrue(new ExecutionStep(visible).isResolvable());

		Assert.assertFalse(hidden.getDestinations().isComplete());
		Assert.assertFalse(new ExecutionStep(hidden).isResolvable());
	}

	/**
	 * The wrappers that present a producer as an {@link Operator}, isolate an operator, or pair a
	 * color producer with its generator expose the wrapped producer's children in place of the
	 * producer, so each reports the wrapped producer's destinations: a producer with children that
	 * touches memory they do not expose makes the wrapper's destinations incomplete too.
	 */
	@Test(timeout = 60000)
	public void producerWrappersReportCompletenessOfWrappedProducer() {
		PackedCollection a = new PackedCollection(8);

		ChildProducer visible = new ChildProducer(p(a), true);
		ChildProducer hidden = new ChildProducer(p(a), false);

		List<Process<?, ?>> visibleWrappers = List.of(Operator.of(visible),
				Operator.of(visible).isolate(), GeneratedColorProducer.fromProducer(this, visible));
		List<Process<?, ?>> hiddenWrappers = List.of(Operator.of(hidden),
				Operator.of(hidden).isolate(), GeneratedColorProducer.fromProducer(this, hidden));

		for (Process<?, ?> wrapper : visibleWrappers) {
			Assert.assertFalse(wrapper.getChildren().isEmpty());
			Assert.assertTrue(wrapper.getDestinations().isComplete());
		}

		for (Process<?, ?> wrapper : hiddenWrappers) {
			Assert.assertFalse(wrapper.getChildren().isEmpty());
			Assert.assertFalse(wrapper.getDestinations().isComplete());
		}
	}

	/**
	 * A copy reads its source and writes its target, so it exposes what it touches only when both
	 * are processes. A source or target produced by a producer that is not a process is a child of
	 * the copy that reports incomplete destinations, so a step over the copy is not resolvable,
	 * even though the other operand is visible. The same holds for a copy between suppliers, whose
	 * operands are opaque too.
	 */
	@Test(timeout = 60000)
	public void copyWithOpaqueOperandIsIncomplete() {
		PackedCollection src = new PackedCollection(8);
		PackedCollection dst = new PackedCollection(8);

		Assignment<?> visible = (Assignment<?>) copy("visible", p(src), p(dst), 8);
		Assert.assertTrue(visible.getDestinations().isComplete());
		Assert.assertTrue(new ExecutionStep(visible).isResolvable());

		Producer<PackedCollection> closure = () -> args -> src;
		Assignment<?> opaqueSource = (Assignment<?>) copy("opaqueSource", closure, p(dst), 8);
		Assert.assertEquals(2, opaqueSource.getChildren().size());
		Assert.assertTrue(hasIncompleteChild(opaqueSource));
		Assert.assertFalse(new ExecutionStep(opaqueSource).isResolvable());

		Assignment<?> opaqueTarget = (Assignment<?>) copy("opaqueTarget", p(src), closure, 8);
		Assert.assertTrue(hasIncompleteChild(opaqueTarget));
		Assert.assertFalse(new ExecutionStep(opaqueTarget).isResolvable());

		Assert.assertFalse(new ExecutionStep(copy("fixed", () -> src, () -> dst, 8)).isResolvable());
	}

	/**
	 * Returns the destinations of the given copy, which is a {@link Process}.
	 *
	 * @param copy a copy made by {@code copy(...)}
	 * @return the destinations the copy reports
	 */
	private static ProcessCollection destinationsOf(Supplier<Runnable> copy) {
		return ((Process<?, ?>) copy).getDestinations();
	}

	/**
	 * Returns whether a child of the given process reports incomplete destinations.
	 *
	 * @param process the process whose children are inspected
	 * @return true when a child hides memory a walk of the tree cannot find
	 */
	private static boolean hasIncompleteChild(Process<?, ?> process) {
		return process.getChildren().stream().anyMatch(c -> !c.getDestinations().isComplete());
	}

	/**
	 * A loop over a {@link Process} atom exposes that atom as its child and is complete, while a
	 * loop over an atom that is not a process has no children, so it reports incomplete destinations and a
	 * step over it is not resolvable.
	 */
	@Test(timeout = 60000)
	public void loopReportsNonProcessAtomAsIncomplete() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(8);

		Assignment<PackedCollection> atom = a(p(b), cp(a).multiply(2.0));
		Loop visible = new Loop(atom, 3);
		Assert.assertEquals(List.of(atom), List.copyOf(visible.getChildren()));
		Assert.assertTrue(visible.getDestinations().isComplete());
		Assert.assertTrue(new ExecutionStep(visible).isResolvable());

		Computation<Void> opaqueAtom = atom::getScope;
		Assert.assertFalse(opaqueAtom instanceof Process);
		Loop hidden = new Loop(opaqueAtom, 3);
		Assert.assertTrue(hidden.getChildren().isEmpty());
		Assert.assertFalse(hidden.getDestinations().isComplete());
		Assert.assertFalse(new ExecutionStep(hidden).isResolvable());
	}

	/**
	 * A periodic operation reads and writes its counter, which is not among its children, so it
	 * reports incomplete destinations and a step over it is not resolvable, while a step over the operation
	 * it repeats is.
	 */
	@Test(timeout = 60000)
	public void periodicReportsItsCounterAsIncomplete() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(8);

		Assignment<PackedCollection> atom = a(p(b), cp(a).multiply(2.0));
		Periodic periodic = new Periodic(atom, 4);

		Assert.assertTrue(atom.getDestinations().isComplete());
		Assert.assertTrue(new ExecutionStep(atom).isResolvable());
		Assert.assertEquals(List.of(atom), List.copyOf(periodic.getChildren()));
		Assert.assertFalse(periodic.getDestinations().isComplete());
		Assert.assertFalse(new ExecutionStep(periodic).isResolvable());
	}

	/**
	 * A list deeper than the abortable depth reads the abort flag in its kernel, which is not a
	 * position of its tree, so it reports incomplete destinations; the same list at the default depth limit
	 * does not, and nor does its shallower nested list.
	 */
	@Test(timeout = 60000)
	public void listBeyondAbortableDepthIsIncomplete() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(8);

		OperationList inner = new OperationList("inner");
		inner.add(a(p(b), cp(a).multiply(2.0)));
		OperationList outer = new OperationList("outer");
		outer.add(inner);
		Assert.assertEquals(2, outer.getDepth());

		Assert.assertTrue(outer.getDestinations().isComplete());
		Assert.assertTrue(new ExecutionStep(outer).isResolvable());

		int previous = AbortableDepth.current();
		AbortableDepth.set(1);
		try {
			Assert.assertFalse(outer.getDestinations().isComplete());
			Assert.assertTrue(inner.getDestinations().isComplete());
			Assert.assertFalse(new ExecutionStep(outer).isResolvable());
			Assert.assertTrue(new ExecutionStep(inner).isResolvable());
		} finally {
			AbortableDepth.set(previous);
		}
		Assert.assertEquals(previous, AbortableDepth.current());

		Assert.assertTrue(outer.getDestinations().isComplete());
	}

	/**
	 * A delegated producer exposes the producer it wraps as its only child, rather than that
	 * producer's children, so a step over it sees the wrapped producer's incomplete destinations through
	 * the walk of its tree; a delegate of a producer that is not a process has no children and
	 * reports incomplete destinations itself.
	 */
	@Test(timeout = 60000)
	public void delegatedProducerExposesCompletenessOfWrappedProducer() {
		PackedCollection a = new PackedCollection(8);
		PackedCollection b = new PackedCollection(8);

		ChildProducer visible = new ChildProducer(p(a), true);
		ChildProducer hidden = new ChildProducer(p(a), false);

		DelegatedProducer<PackedCollection> visibleDelegate = new DelegatedProducer<>(visible);
		DelegatedProducer<PackedCollection> hiddenDelegate = new DelegatedProducer<>(hidden);
		Assert.assertEquals(List.of(hidden), List.copyOf(hiddenDelegate.getChildren()));

		Assert.assertTrue(new ExecutionStep(new Assignment<>(8, p(b), visibleDelegate)).isResolvable());
		Assert.assertFalse(new ExecutionStep(new Assignment<>(8, p(b), hiddenDelegate)).isResolvable());

		Producer<PackedCollection> closure = () -> args -> a;
		DelegatedProducer<PackedCollection> opaque = new DelegatedProducer<>(closure);
		Assert.assertTrue(opaque.getChildren().isEmpty());
		Assert.assertFalse(opaque.getDestinations().isComplete());
	}

	/** Gives the tests access to the abortable depth of {@link OperationList}. */
	private static final class AbortableDepth extends OperationList {
		/**
		 * Returns the abortable depth of every operation list.
		 *
		 * @return the depth beyond which a list is abortable
		 */
		static int current() { return getAbortableDepth(); }

		/**
		 * Sets the abortable depth of every operation list.
		 *
		 * @param depth the depth beyond which a list is abortable
		 */
		static void set(int depth) { setAbortableDepth(depth); }
	}

	/**
	 * An {@link Operation} with one child, which it reports as its destination, and which declares
	 * whether it touches memory beyond that child.
	 */
	private static class ChildOperation implements Operation {
		/** The only child of this operation. */
		private final Process<?, ?> child;
		/** Whether this operation touches no memory beyond what its child exposes. */
		private final boolean complete;

		/**
		 * Creates an operation over the given child.
		 *
		 * @param child  the child, which must be a {@link Process}
		 * @param complete whether the operation touches no memory beyond what the child exposes
		 */
		ChildOperation(Producer<?> child, boolean complete) {
			this.child = (Process<?, ?>) child;
			this.complete = complete;
		}

		@Override
		public Collection<Process<?, ?>> getChildren() { return List.of(child); }

		@Override
		public ProcessCollection getDestinations() { return new ProcessCollection(List.of(child), complete); }

		@Override
		public Runnable get() { return () -> { }; }
	}

	/**
	 * A {@link Producer} with one child which declares whether it touches memory beyond that child.
	 */
	private static class ChildProducer implements Producer<PackedCollection>,
			Process<Process<?, ?>, Evaluable<? extends PackedCollection>> {
		/** The only child of this producer. */
		private final Process<?, ?> child;
		/** Whether this producer touches no memory beyond what its child exposes. */
		private final boolean complete;

		/**
		 * Creates a producer over the given child.
		 *
		 * @param child  the child, which must be a {@link Process}
		 * @param complete whether the producer touches no memory beyond what the child exposes
		 */
		ChildProducer(Producer<?> child, boolean complete) {
			this.child = (Process<?, ?>) child;
			this.complete = complete;
		}

		@Override
		public Collection<Process<?, ?>> getChildren() { return List.of(child); }

		@Override
		public ProcessCollection getDestinations() { return ProcessCollection.empty(complete); }

		@Override
		public Evaluable<PackedCollection> get() { return args -> new PackedCollection(8); }
	}

	/**
	 * Asserts that the given regions include each expected collection, compared by identity.
	 *
	 * @param regions  the regions reported by a step
	 * @param expected the collections that must be among them
	 */
	private void assertContains(List<MemoryData> regions, PackedCollection... expected) {
		for (PackedCollection e : expected) {
			Assert.assertTrue("missing " + e.getShape() + " from " + regions.size() + " regions",
					regions.stream().anyMatch(r -> r == e || r.getRootDelegate() == e.getRootDelegate()));
		}
	}
}
