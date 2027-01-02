/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.hardware;

import io.almostrealism.collect.Shape;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.streams.Semaphore;
import org.almostrealism.hardware.instructions.InstructionSetManager;
import org.almostrealism.hardware.mem.AcceleratedProcessDetails;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.IntFunction;

/**
 * The kernels that are evaluated to provide the arguments of one kernel, each of them once.
 *
 * <p>A kernel whose arguments are the results of other kernels, whose arguments are results in
 * turn, is the root of a graph. A kernel that several others read is reached along several paths,
 * and the number of paths grows exponentially when that is repeated at every level. If every
 * reader evaluated its own arguments, a shared kernel would be dispatched once per path, and each
 * level of the graph would add to the call stack. Instead, the outermost
 * {@link ProcessDetailsFactory#construct(PreparedArguments, Semaphore) construction} performs one
 * pass over the graph, which issues each kernel after the kernels it reads. When a kernel is
 * issued, its arguments are therefore already available, and it evaluates nothing itself.</p>
 *
 * <h2>Identity</h2>
 * <p>A result is shared only by readers of the same {@link AcceleratedComputationEvaluable}
 * instance that ask for a destination of the same form (length, count, shape and memory ordering).
 * Two kernels that merely compute the same thing are both evaluated. Nothing is shared between passes, so an
 * evaluation always reads memory as it is when that evaluation is performed.</p>
 *
 * <h2>Memory</h2>
 * <p>The destination of a kernel is allocated when the pass reaches it, by the
 * {@link SharedResult} that owns it, and destroyed with that result when the last kernel that
 * reads it has completed. So that the last reader is known when it is reached, the readers of
 * every kernel are counted before anything is evaluated. A kernel for which
 * {@link Evaluable#createDestinationFor(Object...)} provides no destination runs at the size it
 * does when it is evaluated by itself, and its output is created as it is issued. That output is
 * shared all the same, and the {@link SharedResult} that creates it is its only owner: it is not
 * registered with an enclosing {@link org.almostrealism.hardware.mem.Heap} stage.</p>
 *
 * <h2>Instructions</h2>
 * <p>The factory of every kernel beneath the root is read while the readers are counted and used
 * again when the kernel is issued. The instructions each factory is bound from are therefore
 * {@link AcceleratedOperation#retainInstructions() retained} from the moment it is read until the
 * pass is {@link #close() closed}, so an eviction during the pass is deferred and every kernel is
 * constructed by the factory that prepared its arguments.</p>
 *
 * <p>The arguments of each kernel that is issued are those its {@link PreparedArguments snapshot}
 * captured. If a factory was reset after its readers were counted, they may include kernels that
 * were not counted. The factory of such a kernel is read when the kernel is reached, and its result
 * is kept until the pass is closed.</p>
 *
 * <h2>What is not part of a pass</h2>
 * <p>An argument that is not the result of a compiled kernel is left to the kernel that reads it,
 * as is one whose evaluable is replaced with a host evaluation. If such an argument evaluates
 * kernels, it does so in a pass of its own, once for each kernel that reads it: what it evaluates
 * is shared neither with this pass nor with its other readers. A graph in which such arguments are
 * themselves shared at every level is therefore still evaluated once per path.</p>
 *
 * @see ProcessDetailsFactory
 * @author Michael Murray
 */
class EvaluationPass implements AutoCloseable {
	/** The arguments prepared for the outermost kernel, whose positional arguments every kernel receives. */
	private final PreparedArguments root;
	/** The completion every kernel in the pass is ordered after, or null. */
	private final Semaphore dependsOn;

	/** The number of kernel arguments that read each kernel. */
	private final Map<Evaluable<?>, Integer> readers;
	/** The factory read for each kernel while its readers were counted, so it is read once. */
	private final Map<AcceleratedComputationEvaluable<?>, ProcessDetailsFactory<?>> factories;
	/** The instructions retained for the factories, which are released when the pass is closed. */
	private final List<InstructionSetManager<?>> retained;
	/** The results of each kernel, which differ in the form of their destination. */
	private final Map<Evaluable<?>, List<SharedResult>> results;
	/** The result last found for each evaluable a kernel is read through, by requested size. */
	private final Map<Evaluable<?>, Map<Integer, SharedResult>> found;
	/** Every use of a result by a kernel argument. */
	private final List<Argument> uses;

	/**
	 * Creates a pass that has evaluated nothing.
	 *
	 * @param root      the arguments prepared for the outermost kernel
	 * @param dependsOn the completion that must fire before any kernel reads memory, or null
	 */
	EvaluationPass(PreparedArguments root, Semaphore dependsOn) {
		this.root = root;
		this.dependsOn = dependsOn;
		this.readers = new IdentityHashMap<>();
		this.factories = new IdentityHashMap<>();
		this.retained = new ArrayList<>();
		this.results = new IdentityHashMap<>();
		this.found = new IdentityHashMap<>();
		this.uses = new ArrayList<>();
	}

	/**
	 * Issues every kernel beneath the outermost one, after the kernels it reads.
	 *
	 * <p>The readers are counted again for every evaluation, because nothing is shared between
	 * passes. Counting visits each kernel beneath the root once and reads its factory, which is
	 * then reused when the kernel is issued; a root with no kernel arguments ends the pass after
	 * its own arguments are examined.</p>
	 *
	 * @return the arguments that were evaluated, by position, with null for each of the others; or
	 *         null if there are none
	 */
	Argument[] evaluateArguments() {
		countReaders();
		if (readers.isEmpty()) return null;

		Deque<Kernel> pending = new ArrayDeque<>();
		Kernel outermost = new Kernel(root, null, null);
		pending.push(outermost);

		while (true) {
			Kernel kernel = pending.peek();

			if (kernel.hasUnresolved()) {
				Kernel unevaluated = kernel.resolveNext();
				if (unevaluated != null) pending.push(unevaluated);
				continue;
			}

			pending.pop();
			if (kernel == outermost) return kernel.getArguments();
			kernel.issue();
		}
	}

	/**
	 * Counts the arguments that read each kernel beneath the outermost one, visiting each once
	 * and recording its factory, whose instructions are retained until the pass is closed.
	 */
	private void countReaders() {
		Deque<ProcessDetailsFactory<?>> pending = new ArrayDeque<>();
		countReaders(root.getFactory(), root::getKernel, pending);

		while (!pending.isEmpty()) {
			ProcessDetailsFactory<?> factory = pending.pop();
			countReaders(factory, factory.getArgumentKernels(), pending);
		}
	}

	/**
	 * Counts the arguments of one kernel that read other kernels.
	 *
	 * @param factory the factory of the kernel
	 * @param kernels provides the kernel each argument reads, or null, by position
	 * @param pending receives the factory of each kernel that had not been reached before
	 */
	private void countReaders(ProcessDetailsFactory<?> factory,
							  IntFunction<AcceleratedComputationEvaluable<?>> kernels,
							  Deque<ProcessDetailsFactory<?>> pending) {
		for (int i = 0; i < factory.getArgumentCount(); i++) {
			AcceleratedComputationEvaluable<?> kernel = kernels.apply(i);
			if (kernel == null || readers.merge(kernel, 1, Integer::sum) > 1) continue;
			pending.push(getFactory(kernel));
		}
	}

	/**
	 * Returns the factory of a kernel, which is read once, when it is first needed, with its
	 * instructions retained until the pass is closed.
	 *
	 * @param kernel the kernel
	 * @return the factory for every invocation of the kernel in this pass
	 */
	private ProcessDetailsFactory<?> getFactory(AcceleratedComputationEvaluable<?> kernel) {
		ProcessDetailsFactory<?> factory = factories.get(kernel);

		if (factory == null) {
			kernel.confirmLoad();
			retained.add(kernel.retainInstructions());
			factory = kernel.getDetailsFactory();
			factories.put(kernel, factory);
		}

		return factory;
	}

	/**
	 * Ends the pass. A result that no kernel will read any more, because the pass or the
	 * construction it was performed for has failed, is destroyed once it is complete. The
	 * instructions retained for the pass are released; each kernel that was issued retains its own
	 * until it completes. Everything is released even if releasing some of it fails.
	 */
	@Override
	public void close() {
		List<Runnable> releases = new ArrayList<>();
		uses.forEach(use -> releases.add(use::abandon));
		results.values().forEach(forms -> forms.forEach(form -> releases.add(form::seal)));
		retained.forEach(manager -> releases.add(manager::releaseAfterDispatch));
		Try.runAll(releases, retained::clear);
	}

	/** A kernel whose arguments are being resolved. */
	private class Kernel {
		/** The factory for the invocation of the kernel. */
		private final ProcessDetailsFactory<?> factory;
		/** The arguments prepared for the invocation. */
		private final PreparedArguments prepared;
		/** The compiled kernel, or null for the outermost one, which the pass does not issue. */
		private final AcceleratedComputationEvaluable<?> operation;
		/** The result the kernel provides, or null for the outermost one. */
		private final SharedResult result;
		/** The arguments that are results of other kernels, by position. */
		private final Argument[] arguments;
		/** The position of the next argument to resolve. */
		private int next;

		/**
		 * Creates a kernel with no arguments resolved.
		 *
		 * @param prepared  the arguments prepared for the invocation
		 * @param operation the compiled kernel, or null for the outermost one
		 * @param result    the result the kernel provides, or null for the outermost one
		 */
		private Kernel(PreparedArguments prepared, AcceleratedComputationEvaluable<?> operation, SharedResult result) {
			this.factory = prepared.getFactory();
			this.prepared = prepared;
			this.operation = operation;
			this.result = result;
			this.arguments = new Argument[factory.getArgumentCount()];
		}

		/** Returns the arguments resolved so far, by position, with null for each that is not a result. */
		private Argument[] getArguments() { return arguments; }

		/** Returns whether there are arguments that have not been resolved. */
		private boolean hasUnresolved() { return next < arguments.length; }

		/**
		 * Resolves the next argument, if it is the result of a kernel.
		 *
		 * @return the kernel that must be issued to provide it, or null if there is none
		 */
		private Kernel resolveNext() {
			int index = next++;
			AcceleratedComputationEvaluable<?> source = prepared.getKernel(index);
			if (source == null) return null;

			Evaluable<?> evaluable = prepared.getEvaluable(index);
			int size = evaluable.isSizedByReader() ? prepared.getKernelSize() : -1;
			Map<Integer, SharedResult> sizes = found.computeIfAbsent(evaluable, e -> new HashMap<>());
			if (use(index, evaluable, sizes.get(size))) return null;

			List<SharedResult> forms = results.computeIfAbsent(source, e -> new ArrayList<>());

			if (size < 0) {
				for (SharedResult form : forms) {
					if (form.isFormOf(evaluable, root.getArguments()) && use(index, evaluable, form)) {
						sizes.put(size, form);
						return null;
					}
				}
			}

			SharedResult provided = new SharedResult(factory, index, evaluable, size, root.getArguments(),
					readers.getOrDefault(source, Integer.MAX_VALUE));

			for (SharedResult form : forms) {
				if (form.isSameForm(provided) && use(index, evaluable, form)) {
					provided.destroy();
					sizes.put(size, form);
					return null;
				}
			}

			forms.add(provided);
			sizes.put(size, provided);
			use(index, evaluable, provided);

			return new Kernel(provided.prepare(getFactory(source), root.getArguments()), source, provided);
		}

		/**
		 * Records that an argument is a result, provided that the result still exists.
		 *
		 * @param index     the position of the argument
		 * @param evaluable the evaluable of the argument
		 * @param result    the result, or null
		 * @return true if the argument is the result
		 */
		private boolean use(int index, Evaluable<?> evaluable, SharedResult result) {
			if (result == null || !result.retain()) return false;

			arguments[index] = new Argument(evaluable, result);
			uses.add(arguments[index]);
			return true;
		}

		/** Issues the kernel, whose arguments have all been resolved. */
		private void issue() {
			result.evaluate(operation, prepared.withResults(arguments), dependsOn);
		}
	}

	/** One argument of a kernel that is the result of another. */
	static class Argument {
		/** The evaluable of the argument, which may present the result in a form of its own. */
		private final Evaluable<?> evaluable;
		/** The result. */
		private final SharedResult result;
		/** True once an invocation has taken responsibility for releasing the result. */
		private boolean taken;

		/**
		 * Creates an argument that no invocation has received.
		 *
		 * @param evaluable the evaluable of the argument
		 * @param result    the result, already retained for this argument
		 */
		private Argument(Evaluable<?> evaluable, SharedResult result) {
			this.evaluable = evaluable;
			this.result = result;
		}

		/**
		 * Delivers this argument to the invocation that reads it, which then keeps the result until
		 * the invocation is destroyed. An invocation whose arguments can never become ready is not
		 * dispatched, so nothing destroys it; the result is then released once it is complete.
		 *
		 * @param index   the position of the argument
		 * @param details the invocation
		 */
		void deliver(int index, AcceleratedProcessDetails details) {
			taken = true;
			details.addDestinationLease(result::release);
			details.whenReadyFailed(failure -> result.releaseWhenSettled());
			result.deliverTo(details, index, evaluable);
		}

		/** Releases the result, once it is complete, if no invocation has received it. */
		private void abandon() {
			if (taken) return;
			taken = true;
			result.releaseWhenSettled();
		}
	}

	/**
	 * The result of one kernel, which owns the memory that holds it until its last reader is done.
	 * The memory is allocated by this object, either as a destination to give the kernel or, if
	 * there is none, as the output of its invocation. It is destroyed with this object, unless it
	 * belongs to the reuse slot of an argument, in which case it is returned to that slot instead.
	 */
	private static class SharedResult implements Destroyable {
		/** The memory allocated for the result, or null if there is none yet or it belongs to a slot. */
		@Owned
		private MemoryData memory;
		/** Returns the memory to the slot it was leased from, or null if it was not leased. */
		private Runnable lease;
		/** The memory in the form the kernel receives it, or null if its output is created as it is issued. */
		private final MemoryBank<?> destination;
		/** True if the evaluable of the argument determined the size of the memory, not its reader. */
		private final boolean selfSized;
		/** The number of arguments that may retain this result. */
		private final int expected;

		/** The result, once the kernel has been issued. */
		private Object value;
		/** The completion of the kernel, or null if it has not been issued. */
		private Semaphore completion;

		/** The number of arguments that have retained this result. */
		private int retained;
		/** The number of arguments that have released this result. */
		private int released;
		/** True once no further argument can retain this result. */
		private boolean sealed;
		/** True once the last reader is done and the memory is no longer available. */
		private boolean destroyed;

		/**
		 * Creates a result that has not been evaluated, along with the memory for it. The memory
		 * comes from the reuse slot of the argument when there is one and it is free.
		 *
		 * @param reader    the factory for the first kernel that reads the result
		 * @param index     the position of the result among the arguments of that kernel
		 * @param evaluable the evaluable of that argument
		 * @param size      the size of the memory, or a negative number to let the evaluable of the
		 *                  argument determine it
		 * @param args      the positional arguments of the evaluation
		 * @param expected  the number of arguments that may retain this result
		 */
		private SharedResult(ProcessDetailsFactory<?> reader, int index, Evaluable<?> evaluable,
							 int size, Object[] args, int expected) {
			MemoryData provided = size < 0 ? null :
					reader.leaseDestination(index, size, evaluable, release -> this.lease = release);

			if (provided == null) {
				this.memory = (MemoryData) (size < 0 ?
						evaluable.createDestinationFor(args) : evaluable.createDestination(size));
				provided = this.memory;
			}

			this.destination = provided == null ? null : (MemoryBank<?>) evaluable.viewDestination(provided);
			this.selfSized = size < 0;
			this.expected = expected;
		}

		/**
		 * Returns whether this result has the form that another evaluable of the same kernel would
		 * give it, for an evaluable that is not sized by its reader. Such an evaluable obtains its
		 * destination from the kernel, which provides the same one to all of them, so the memory of
		 * this result stands in for the memory it would allocate. A negative answer is not final:
		 * nothing is known about a result whose memory was sized by a reader or allocated by the
		 * kernel, and {@link #isSameForm(SharedResult)} compares those.
		 *
		 * @param evaluable the other evaluable
		 * @param args      the positional arguments of the evaluation
		 * @return true if the kernel would receive memory of the same form from the evaluable
		 */
		private synchronized boolean isFormOf(Evaluable<?> evaluable, Object[] args) {
			return !destroyed && selfSized && memory != null && destination != null
					&& evaluable.acceptsDestination(memory, args)
					&& isSameForm(destination, (MemoryBank<?>) evaluable.viewDestination(memory));
		}

		/**
		 * Returns whether a kernel evaluated into the memory of another result would do the same
		 * work, and present its result the same way, as when it is evaluated into the memory of
		 * this one.
		 *
		 * @param other the result to compare
		 * @return true if the memory of both has the same length, count, shape and ordering, or if
		 *         the kernel allocates its own output for both
		 */
		private boolean isSameForm(SharedResult other) {
			if (destination == null || other.destination == null) return destination == other.destination;
			return isSameForm(destination, other.destination);
		}

		/**
		 * Returns whether two destinations have the same length, count, shape and
		 * {@link MemoryData#getMemOrdering() memory ordering}. The ordering is compared by itself
		 * because shapes that differ in nothing else are equal.
		 *
		 * @param a a destination
		 * @param b the destination to compare it with
		 * @return true if a kernel does the same work for both
		 */
		private static boolean isSameForm(MemoryBank<?> a, MemoryBank<?> b) {
			return a.getMemLength() == b.getMemLength()
					&& a.getCountLong() == b.getCountLong()
					&& Objects.equals(a.getMemOrdering(), b.getMemOrdering())
					&& a instanceof Shape == b instanceof Shape
					&& (!(a instanceof Shape) || ((Shape<?>) a).getShape().equals(((Shape<?>) b).getShape()));
		}

		/**
		 * Prepares the invocation of the kernel that provides this result. If there is no destination
		 * to give it, this result {@link #createOutput creates} its output.
		 *
		 * @param provider the factory for the invocation
		 * @param args     the positional arguments of the evaluation
		 * @return the arguments prepared for the invocation
		 */
		private PreparedArguments prepare(ProcessDetailsFactory<?> provider, Object[] args) {
			return provider.prepare(destination, args).withOutputAllocator(this::createOutput);
		}

		/**
		 * Allocates the output of a kernel that was given no destination. This result owns it from
		 * then on, so it is destroyed with this result even if the kernel is never dispatched.
		 *
		 * @param evaluable the evaluable of the output
		 * @param size      the size of the output
		 * @return the output
		 */
		private MemoryData createOutput(Evaluable<?> evaluable, int size) {
			this.memory = (MemoryData) evaluable.createDestination(size);
			return memory;
		}

		/**
		 * Issues the kernel that provides this result, without waiting for it to complete. The
		 * readers, and the release of the memory, follow the validation of the output when it is
		 * monitored. If anything fails once work has been submitted, the release still follows that
		 * work, which may be writing the memory.
		 *
		 * @param kernel    the kernel
		 * @param prepared  the arguments {@link #prepare prepared} for the invocation
		 * @param dependsOn the completion the kernel is ordered after, or null
		 */
		private void evaluate(AcceleratedComputationEvaluable<?> kernel, PreparedArguments prepared,
							  Semaphore dependsOn) {
			AcceleratedProcessDetails details = kernel.apply(prepared, dependsOn);

			try {
				details.awaitReady();
			} finally {
				this.completion = details.getSemaphore();
			}

			this.value = destination != null ? destination :
					kernel.postProcessOutput(details.getOutputArgument(), details.getOutputOffset());
			this.completion = ((AcceleratedComputationEvaluable) kernel).monitorOutput(details, () -> value);
		}

		/**
		 * Provides this result to an invocation that reads it.
		 *
		 * @param details   the invocation
		 * @param index     the position of the argument that is this result
		 * @param evaluable the evaluable of that argument, which may present the result in a form
		 *                  of its own
		 */
		private void deliverTo(AcceleratedProcessDetails details, int index, Evaluable<?> evaluable) {
			details.result(index, ((Evaluable) evaluable).viewResult(value), completion);
		}

		/**
		 * Keeps the memory until a matching {@link #release()}.
		 *
		 * @return false if the memory is no longer available
		 */
		private synchronized boolean retain() {
			if (destroyed) return false;
			retained++;
			return true;
		}

		/** Allows this result to be destroyed, as far as one reader is concerned. */
		private void release() {
			synchronized (this) {
				released++;
			}

			destroyIfUnused();
		}

		/**
		 * Performs {@link #release()} once the kernel is no longer writing the result. This is done
		 * only after a failure, when no reader is left to drive the kernel to completion, so it is
		 * registered with {@link Semaphore#onSettled(Runnable)}, which does so.
		 */
		private void releaseWhenSettled() {
			if (completion == null) {
				release();
			} else {
				completion.onSettled(this::release);
			}
		}

		/** Records that no further argument can retain this result. */
		private void seal() {
			synchronized (this) {
				sealed = true;
			}

			destroyIfUnused();
		}

		/** Destroys this result, once, if every reader there will be has released it. */
		private void destroyIfUnused() {
			synchronized (this) {
				if (destroyed || released < retained || !(sealed || retained >= expected)) return;
				destroyed = true;
			}

			destroy();
		}

		/** Destroys the memory of this result, or returns it to the slot it was leased from. */
		@Override
		public void destroy() {
			Runnable release;

			synchronized (this) {
				release = lease;
				lease = null;
			}

			if (release != null) release.run();
			Destroyable.super.destroy();
		}
	}
}
