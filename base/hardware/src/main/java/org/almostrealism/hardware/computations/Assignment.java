/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.hardware.computations;

import io.almostrealism.code.ArgumentProvider;
import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.compute.Isolated;
import io.almostrealism.collect.Algebraic;
import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.compute.ProcessCollection;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.expression.Expression;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Computable;
import io.almostrealism.relation.Countable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.Provider;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeSettings;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.uml.Signature;
import org.almostrealism.hardware.AcceleratedOperation;
import org.almostrealism.hardware.Aggregatable;
import org.almostrealism.hardware.DestinationEvaluable;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.MemoryBank;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.OperationComputationAdapter;
import org.almostrealism.hardware.jvm.JVMMemory;
import org.almostrealism.hardware.mem.MemoryDataArgumentMap;
import org.almostrealism.hardware.mem.MemoryRegionList;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * {@link OperationComputationAdapter} that assigns computed values to a destination memory location.
 *
 * <p>{@link Assignment} generates code of the form {@code output[i] = value[i]} for each element.
 * It supports:</p>
 * <ul>
 *   <li><strong>Vectorized assignment:</strong> Multiple values per kernel invocation</li>
 *   <li><strong>Adaptive memory length:</strong> Adjusts to kernel parallelism</li>
 *   <li><strong>Short-circuit optimization:</strong> Direct evaluation when possible</li>
 *   <li><strong>Shape preservation:</strong> Maintains traversal policy from input</li>
 * </ul>
 *
 * <h2>Basic Usage</h2>
 *
 * <pre>{@code
 * // Create assignment: output = input * 2
 * Producer<PackedCollection> output = output();
 * Producer<PackedCollection> value = multiply(input(), c(2.0));
 *
 * Assignment<PackedCollection> assign =
 *     new Assignment<>(1, output, value);  // memLength = 1
 *
 * // Compile and execute
 * Runnable operation = assign.get();
 * operation.run();  // Writes to output
 * }</pre>
 *
 * <h2>Memory Length (Vectorization)</h2>
 *
 * <p>The {@code memLength} parameter controls how many values each kernel thread processes:</p>
 *
 * <pre>{@code
 * // memLength = 1: Each thread processes 1 value
 * Assignment<T> scalar = new Assignment<>(1, output, value);
 * // Generated code: output[global_id] = value[global_id];
 *
 * // memLength = 4: Each thread processes 4 values
 * Assignment<T> vectorized = new Assignment<>(4, output, value);
 * // Generated code:
 * // output[global_id * 4 + 0] = value[global_id * 4 + 0];
 * // output[global_id * 4 + 1] = value[global_id * 4 + 1];
 * // output[global_id * 4 + 2] = value[global_id * 4 + 2];
 * // output[global_id * 4 + 3] = value[global_id * 4 + 3];
 * }</pre>
 *
 * <p>When unrolling would repeat a large value many times (see {@link ScopeSettings#isUnrolled}),
 * as it does for a row of a matrix product assigned by the single thread of a compiled loop, the
 * elements are written by a single statement inside a loop over them instead, so that the value
 * expression is generated once rather than once per element:</p>
 *
 * <pre>{@code
 * // memLength = 128:
 * // for (int e = 0; e < 128; e++) {
 * //     output[global_id * 128 + e] = value[global_id * 128 + e];
 * // }
 * }</pre>
 *
 * <h2>Adaptive Memory Length</h2>
 *
 * <p>When {@code enableAdaptiveMemLength = true} (default), the memory length automatically
 * adjusts to match kernel parallelism:</p>
 *
 * <pre>{@code
 * // Total work: 1024 elements
 * // Kernel maximum: 256 threads
 * // memLength = 1 (specified)
 * // Adaptive memLength = 1024 / 256 = 4
 *
 * Assignment<T> assign = new Assignment<>(1, output, value);
 * // With 256 threads, automatically processes 4 elements per thread
 * }</pre>
 *
 * <h2>Short-Circuit Optimization</h2>
 *
 * <p>When the value is already an {@link AcceleratedOperation} or {@link io.almostrealism.relation.Provider},
 * assignment can bypass scope generation and use {@link DestinationEvaluable} directly:</p>
 *
 * <pre>{@code
 * // Value is an accelerated operation
 * Producer<T> value = acceleratedMultiply(a, b);
 *
 * Assignment<T> assign = new Assignment<>(1, output, value);
 *
 * // Short-circuit: Uses DestinationEvaluable instead of compiling new scope
 * Runnable operation = assign.get();  // Returns DestinationEvaluable
 * }</pre>
 *
 * <h2>Generated Scope Structure</h2>
 *
 * <pre>{@code
 * // For memLength = 2:
 * void assign(double *arg0, double *arg1) {
 *     int idx = global_id * 2;
 *
 *     // Assignment 0
 *     arg0[idx + 0] = arg1[idx + 0];
 *
 *     // Assignment 1
 *     arg0[idx + 1] = arg1[idx + 1];
 * }
 * }</pre>
 *
 * <h2>Traversable Expressions</h2>
 *
 * <p>Supports {@link TraversableExpression} for complex memory layouts:</p>
 *
 * <pre>{@code
 * // Multi-dimensional output
 * TraversableExpression out = output.getTraversableExpression();
 *
 * // Generated:
 * // out.getValueAt(global_id * memLength + i) = value[i];
 * }</pre>
 *
 * <h2>Shape Metadata</h2>
 *
 * <p>Preserves shape from input producer:</p>
 *
 * <pre>{@code
 * Producer<PackedCollection> shaped = shaped(3, 4);  // 3x4 shape
 * Assignment<T> assign = new Assignment<>(1, output, shaped);
 *
 * // Metadata contains shape (3, 4)
 * TraversalPolicy shape = assign.getMetadata().getShape();
 * }</pre>
 *
 * <h2>Signature Generation</h2>
 *
 * <pre>{@code
 * String signature = assign.signature();
 * // Example: "assign4->Multiply_f64_3_2"
 * //   - memLength = 4
 * //   - Value signature: Multiply_f64_3_2
 * }</pre>
 *
 * <h2>Configuration Options</h2>
 *
 * <ul>
 *   <li><strong>enableAdaptiveMemLength:</strong> Auto-adjust memLength to kernel parallelism (default: true)</li>
 * </ul>
 *
 * @param <T> The {@link MemoryData} type being assigned
 * @see OperationComputationAdapter
 * @see DestinationEvaluable
 * @see TraversableExpression
 */
public class Assignment<T extends MemoryData> extends OperationComputationAdapter<T> implements Aggregatable {
	/** Controls automatic adjustment of memory length to match kernel parallelism. */
	public static boolean enableAdaptiveMemLength = true;

	/** Number of values each kernel thread processes. */
	private final int memLength;

	/**
	 * Creates a new assignment operation.
	 *
	 * @param memLength the number of values each kernel thread processes
	 * @param result    the destination producer where values will be written
	 * @param value     the source producer providing values to assign
	 * @throws IllegalArgumentException if memLength exceeds {@link ScopeSettings#maxStatements}
	 */
	public Assignment(int memLength, Producer<T> result, Producer<T> value) {
		this(memLength, result, value, null);
	}

	/**
	 * Creates a new assignment operation compiled with the given {@link ComputeRequirement}s.
	 *
	 * <p>The requirements are applied before {@link #init()} builds the metadata, so they are folded
	 * into the {@link #signature() signature} at construction (see {@link ComputeContext#getAssignmentComputeRequirements})
	 * — this is what keeps a copy compiled for one backend distinct, in the signature-keyed instruction
	 * cache, from one another backend would use.</p>
	 *
	 * @param memLength    the number of values each kernel thread processes
	 * @param result       the destination producer where values will be written
	 * @param value        the source producer providing values to assign
	 * @param requirements the compute requirements to compile with, or null for none
	 * @throws IllegalArgumentException if memLength exceeds {@link ScopeSettings#maxStatements}
	 */
	public Assignment(int memLength, Producer<T> result, Producer<T> value,
					  List<ComputeRequirement> requirements) {
		super(result, value);
		this.memLength = memLength;
		if (requirements != null) {
			setComputeRequirements(requirements);
		}
		init();

		if (memLength > ScopeSettings.maxStatements) {
			throw new IllegalArgumentException();
		}
	}

	/**
	 * Prepares metadata for this assignment, including shape information from the destination.
	 *
	 * @param metadata the base metadata to augment
	 * @return metadata with shape information if the destination provides it
	 */
	@Override
	protected OperationMetadata prepareMetadata(OperationMetadata metadata) {
		metadata = super.prepareMetadata(metadata);

		if (getInputs().get(0) instanceof Shape<?>) {
			metadata = metadata.withShape(((Shape<?>) getInputs().get(0)).getShape());
		}

		return metadata;
	}

	/**
	 * Prepares the scope by setting up inputs and purging unused variables.
	 *
	 * @param manager the scope input manager
	 * @param context the kernel structure context
	 */
	@Override
	public void prepareScope(ArgumentProvider manager, KernelStructureContext context) {
		super.prepareScope(manager, context);

		purgeVariables();
	}

	/**
	 * Returns the count from the destination producer if it is countable, otherwise 1.
	 *
	 * @return the number of elements to process
	 */
	@Override
	public long getCountLong() {
		return getInputs().get(0) instanceof Countable ? ((Countable) getInputs().get(0)).getCountLong() : 1;
	}

	/**
	 * Generates the assignment scope with value-to-destination assignment statements.
	 *
	 * <p>Creates an assignment statement for each of the {@link #getMemLength(KernelStructureContext)
	 * elements} each kernel thread writes. The elements are each written by a statement of their
	 * own unless {@link ScopeSettings#isUnrolled} judges the values, measured by the first of them,
	 * too large to repeat that many times, in which case they are written by one statement in the
	 * loop {@link #getElementLoop} returns.</p>
	 *
	 * <p>A scope holding that loop does not {@link Scope#collectAssignments() collect} to a flat
	 * list of assignments, so a {@link Repeated} enclosing it does not
	 * {@link Repeated#promoteAccumulators() promote accumulators} for any of its children. That
	 * costs the elements written in the loop, which unrolled would each have been promoted to a
	 * local of their own, and the other statements of the enclosing loop as well.</p>
	 *
	 * @param context the kernel structure context for index generation
	 * @return a scope containing the assignment statements
	 * @throws IllegalStateException if {@code context.getKernelMaximum()} is
	 *         present but zero, indicating a broken producer of kernel context
	 * @throws UnsupportedOperationException if the kernel count does not evenly
	 *         divide this assignment's element count
	 * @see #getMemLength(KernelStructureContext)
	 */
	@Override
	public Scope<Void> getScope(KernelStructureContext context) {
		Scope<Void> scope = super.getScope(context);

		int len = getMemLength(context);
		for (int i = 0; i < len; i++) {
			Expression index = new KernelIndex(context);
			if (len > 1) index = index.multiply(len).add(i);

			ExpressionAssignment<?> statement = getElementAssignment(index);
			if (i == 0 && !ScopeSettings.isUnrolled(len, statement.getExpression())) {
				scope.add(getElementLoop(context));
				return scope;
			}

			scope.getStatements().add(statement);
		}

		return scope;
	}

	/**
	 * Returns the number of consecutive elements each thread of a kernel with the given structure
	 * assigns: the memory length this assignment was created with when the size of the kernel is
	 * unknown or equal to this assignment's {@link #getCountLong() count}, and otherwise, when
	 * {@link #enableAdaptiveMemLength} is set, that count divided by the number of threads.
	 *
	 * <p><strong>Contract on {@link KernelStructureContext#getKernelMaximum()}:</strong>
	 * if it returns {@code isPresent()}, the value MUST be a positive count of
	 * kernel iterations — it is the loop bound {@code N} in
	 * {@code for (long i = 0; i < N; i++)}. A value of {@code 0} is nonsense: a
	 * kernel with zero iterations does not exist and cannot compile. Callers that
	 * do not know the bound must return {@link OptionalLong#empty()}, not a
	 * fictitious zero. If this method sees a present zero, the caller that
	 * provided the {@link KernelStructureContext} lied about the kernel size and
	 * the whole compilation is invalid — there is no sane fallback, so we fail
	 * loudly.</p>
	 *
	 * @param context the kernel structure context the scope is generated for
	 * @return the number of elements each kernel thread assigns
	 * @throws IllegalStateException if {@code context.getKernelMaximum()} is
	 *         present but zero, indicating a broken producer of kernel context
	 * @throws UnsupportedOperationException if the kernel count does not evenly
	 *         divide this assignment's element count
	 */
	protected int getMemLength(KernelStructureContext context) {
		OptionalLong contextCount = context.getKernelMaximum();
		if (!contextCount.isPresent()) return memLength;

		long ctx = contextCount.getAsLong();
		if (ctx <= 0) {
			throw new IllegalStateException(
					"KernelStructureContext reported a kernel maximum of "
					+ ctx + " for " + context + ". A kernel with " + ctx
					+ " iterations cannot exist. If the caller does not know "
					+ "the kernel bound, it MUST return OptionalLong.empty() "
					+ "from getKernelMaximum() — NEVER a present zero. "
					+ "Fix the KernelStructureContext, not this call site.");
		}

		if (ctx == getCountLong()) return memLength;

		if (enableAdaptiveMemLength && getCountLong() % ctx == 0) {
			return Math.toIntExact(getCountLong() / ctx);
		}

		throw new UnsupportedOperationException();
	}

	/**
	 * Returns a loop that assigns the {@link #getMemLength(KernelStructureContext) consecutive
	 * elements} each thread of a kernel with the given structure covers, one per iteration, with
	 * a single statement whose index is {@code kernelIndex * memLength + iteration}. This is the
	 * form {@link #getScope} uses when {@link ScopeSettings#isUnrolled} judges the elements too
	 * many for the size of their values: the value expression is generated once rather than once
	 * per element, so the size of the kernel no longer grows with the number of elements each
	 * thread writes.
	 *
	 * <p>The elements are assigned in the same order as the unrolled statements would assign
	 * them, so a value that reads an element written earlier in the same assignment sees the same
	 * data either way.</p>
	 *
	 * @param context the kernel structure context for index generation
	 * @return the loop over the elements
	 * @throws IllegalStateException if {@code context.getKernelMaximum()} is
	 *         present but zero, indicating a broken producer of kernel context
	 * @throws UnsupportedOperationException if the kernel count does not evenly
	 *         divide this assignment's element count
	 */
	protected Repeated<Void> getElementLoop(KernelStructureContext context) {
		int len = getMemLength(context);
		DefaultIndex element = new DefaultIndex(getVariablePrefix() + "_e", len);

		Repeated<Void> loop = new Repeated<>(getFunctionName() + "_elements",
				new OperationMetadata(getFunctionName() + "_elements", "Assignment (Elements)"), element);

		Scope<Void> body = new Scope<>(getFunctionName() + "_element",
				new OperationMetadata(getFunctionName() + "_element", "Assignment (Element)"));
		body.getStatements().add(getElementAssignment(new KernelIndex(context).multiply(len).add(element)));
		loop.add(body);
		return loop;
	}

	/**
	 * Returns the statement that assigns the value of this assignment at the given index to the
	 * element of the destination at the same index.
	 *
	 * @param index the index of the element to assign
	 * @return the assignment statement
	 * @throws UnsupportedOperationException if the value cannot be expressed at {@code index}
	 */
	protected ExpressionAssignment<?> getElementAssignment(Expression<?> index) {
		ArrayVariable<Double> output = getArgument(0);

		TraversableExpression exp = getArgument(1).getTraversableExpression();
		Expression<Double> value = exp == null ? getArgument(1).reference(index) : exp.getValueAt(index);
		if (value == null) {
			throw new UnsupportedOperationException();
		}

		TraversableExpression out = output.getTraversableExpression();
		if (out == null) {
			return output.reference(index).assign(value);
		}

		Expression o = out.getValueAt(index);
		return o.assign(value);
	}

	/**
	 * Returns a runnable that performs the assignment operation.
	 *
	 * <p>The assignment is compiled into a kernel, which writes each element of the value
	 * through the destination's mapping and batches with the surrounding work on the backend.
	 * The exception is a destination that is a {@link Provider} of memory, which
	 * {@link #getDirect()} may write without compiling this assignment; see that method for
	 * when it does.</p>
	 *
	 * @return a runnable that executes the assignment
	 */
	@Override
	public Runnable get() {
		Runnable direct = Computable.provider(getInputs().get(0)) ? getDirect() : null;
		return direct == null ? super.get() : direct;
	}

	/**
	 * Returns a runnable that writes the value into the memory of a {@link Provider} destination
	 * without compiling this assignment, or null when the assignment must be compiled.
	 *
	 * <p>Uses {@link DestinationEvaluable} when the value is an {@link AcceleratedOperation},
	 * and a {@link Runner} copy when it is a {@link Provider}. Returns null, so that the
	 * assignment is compiled, when shapes don't match or no direct route applies.</p>
	 *
	 * <p>A value whose {@link Producer#getMatchRoot() match root} is {@link Isolated}, such as a
	 * reshape of an isolated computation, is evaluated as its own dispatch whatever the
	 * assignment does, so compiling the assignment would only add a kernel copying its result.
	 * Its {@link HardwareEvaluable} may wrap others, so the operation it evaluates is found
	 * through every level of wrapping ({@link HardwareEvaluable#getDestinationOperation()}).
	 * When that is an {@link AcceleratedOperation}, the value evaluates straight into the
	 * destination through {@link HardwareEvaluable#withDestination(MemoryBank)} instead of into
	 * memory of its own that a second kernel would then copy. Any other value wrapped more than
	 * once, such as a traversal of a computation, is compiled with the assignment into one
	 * operation, as it would be inlined anyway. The direct route is taken only when the kernel
	 * {@link HardwareEvaluable#acceptsDestination(Object, Object...) accepts} the destination as
	 * its own output: a wrapper whose result processor re-views a smaller kernel result as a
	 * larger one, as a repeat does, leaves elements of the destination that only the processed
	 * view holds, so such a value is compiled with the assignment instead.</p>
	 *
	 * <p>Every one of these direct routes writes element {@code i} of the value at backing
	 * position {@code i} of the destination. A destination that is not
	 * {@link MemoryData#isRegularLayout() laid out regularly} reads its logical elements from other
	 * backing positions, so it is always compiled with the assignment, which writes each element
	 * through the destination's mapping. Likewise a value whose shape is not
	 * {@link TraversalPolicy#isRegular() regular}, such as a reshape carrying an ordering of its
	 * own, presents its logical elements in an order other than the one its kernel or provider
	 * writes them in, so it is compiled with the assignment, which reads it through that
	 * ordering. A traversal is regular: it changes only the axis, never the layout.</p>
	 *
	 * <p>A destination that is not a provider, such as a dynamically indexed view, is never
	 * written this way: evaluating it would produce a temporary rather than the memory it views.
	 * {@link #get()} therefore consults this method only for a provider destination, whose memory
	 * is read with {@link Provider#valueOf(Supplier, Class)} without evaluating anything; a provider
	 * whose value is not a {@link MemoryBank} is compiled with the assignment.</p>
	 *
	 * <p>A constant assigned into a destination whose memory is {@link JVMMemory} is written with
	 * {@link JVMMemory#fill(MemoryData, int, double)}. This is a host write, and it is intended:
	 * the destination is JVM heap memory, so the data is on the host by definition and there is
	 * no copy between the host and an accelerator to avoid. Compiling the assignment instead adds
	 * kernel compilation and, on every run, staging of the heap destination through native
	 * memory; {@code AssignmentHeapDestinationTimingTest} measures the difference. Every other
	 * destination is written by a kernel or a device copy.</p>
	 *
	 * @return a runnable that writes the destination directly, or null to compile the assignment
	 */
	private Runnable getDirect() {
		Supplier<Evaluable<? extends T>> out = getInputs().get(0);
		Supplier<Evaluable<? extends T>> in = getInputs().get(1);

		if (out instanceof Shape && in instanceof Shape) {
			TraversalPolicy inShape = ((Shape<?>) in).getShape();
			TraversalPolicy outShape = ((Shape<?>) out).getShape();

			// A mismatch would need an Evaluable that, for example, repeats one value many times
			if (inShape.getTotalSizeLong() != outShape.getTotalSizeLong() ||
				inShape.getCountLong() != outShape.getCountLong()) {
				return null;
			}
		}

		if (in instanceof Shape && !((Shape<?>) in).getShape().isRegular()) {
			return null;
		}

		MemoryBank destination = Provider.valueOf(out, MemoryBank.class);

		if (destination == null || !destination.isRegularLayout()) {
			return null;
		}

		Evaluable<?> ev = in.get();

		if (in instanceof Producer && ((Producer<?>) in).getMatchRoot() instanceof Isolated &&
				ev instanceof HardwareEvaluable<?> &&
				((HardwareEvaluable<?>) ev).getDestinationOperation() instanceof AcceleratedOperation<?> &&
				((HardwareEvaluable<?>) ev).acceptsDestination(destination)) {
			Evaluable<?> target = ((HardwareEvaluable<?>) ev).withDestination(destination);
			return target instanceof Runnable ? (Runnable) target : target::evaluate;
		}

		if (ev instanceof HardwareEvaluable<?>) {
			ev = ((HardwareEvaluable<?>) ev).getKernel().getValue();
		}

		OptionalDouble s = Algebraic.getConstant(in);

		// A constant written into regular JVMMemory is a direct fill: the destination is host memory
		if (s.isPresent()) {
			MemoryData d = ((Provider<MemoryData>) out.get()).get();

			if (d.getMem() instanceof JVMMemory) {
				int len = getCount() * memLength;
				return JVMMemory.fill(d, len, s.getAsDouble());
			}
		}

		// Provider-to-provider assignment is a plain memory copy; see Runner
		if (ev instanceof Provider<?>) {
			return new Runner(getMetadata(), Hardware.getLocalHardware().getComputer().getContext(this),
					(Supplier) out, (Supplier) in);
		}

		// An AcceleratedOperation source still uses DestinationEvaluable.
		if (ev instanceof AcceleratedOperation<?>) {
			return new DestinationEvaluable(ev, destination);
		}

		return null;
	}

	/**
	 * Optimizes the given process within this assignment's context.
	 *
	 * <p>Skips optimization for the destination process to preserve its structure.</p>
	 *
	 * @param ctx     the process context
	 * @param process the process to optimize
	 * @return the optimized process, or unchanged if it's the destination
	 */
	@Override
	public Process<Process<?, ?>, Runnable> optimize(ProcessContext ctx, Process<Process<?, ?>, Runnable> process) {
		if (process == (Producer) getInputs().get(0))
			return process;

		return super.optimize(ctx, process);
	}

	/**
	 * Isolates the given process within this assignment's context.
	 *
	 * <p>Skips isolation for the destination process to preserve its structure, and for a value
	 * that is {@link Algebraic#isZero(Object) zero}: materialising a buffer of zeros only to copy
	 * it into the destination gains nothing over writing the constant inline, and a zeros
	 * computation refuses to be isolated.</p>
	 *
	 * @param process the process to isolate
	 * @return the isolated process, or unchanged if it's the destination or a zero value
	 */
	@Override
	public Process<Process<?, ?>, Runnable> isolate(Process<Process<?, ?>, Runnable> process) {
		if (process == (Producer) getInputs().get(0) || Algebraic.isZero(process))
			return process;

		return super.isolate(process);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>An assignment writes its destination, its first child, which is reported when the
	 * assignment {@link #overwrites(Process) overwrites all of it}.</p>
	 */
	@Override
	public ProcessCollection getDestinations() {
		Collection<Process<?, ?>> children = getChildren();
		if (children == null || children.isEmpty()) return ProcessCollection.empty(true);

		Process<?, ?> destination = children.iterator().next();
		return overwrites(destination) ?
				ProcessCollection.complete(List.of(destination)) : ProcessCollection.empty(true);
	}

	/**
	 * Returns whether this assignment writes every element of the memory beneath the given
	 * destination: the destination is the provider of that memory, or a reshape of it, read
	 * with no {@link Shape#getOrdering() ordering}, so that element {@code i} of the destination
	 * is element {@code i} of the memory; this assignment writes as many elements as the
	 * destination has; and those are at least as many as the provider's memory holds. Equal
	 * extent alone proves nothing for a destination whose elements are chosen by an index, such
	 * as a gather, a repeat or a permutation, which can write one element twice and another
	 * never, so such a destination does not qualify.
	 *
	 * @param destination the destination of this assignment
	 * @return true when every value the memory held before the assignment is replaced
	 */
	private boolean overwrites(Process<?, ?> destination) {
		if (!(destination instanceof Shape) || !isFixedCount()) return false;

		long extent = ((Shape<?>) destination).getShape().getTotalSizeLong();
		return extent == getCountLong() * memLength && !MemoryRegionList.overwritten(destination, extent).isEmpty();
	}

	/**
	 * Generates a new assignment with the given child processes.
	 *
	 * @param children list containing exactly 2 processes: destination and value
	 * @return a new Assignment with the given children, or this instance if children size is not 2
	 */
	@Override
	public Assignment<T> generate(List<Process<?, ?>> children) {
		if (children.size() != 2) return this;

		Assignment result = new Assignment<>(memLength,
				(Producer) children.get(0), (Producer) children.get(1), getComputeRequirements());

		if (getMetadata().getShortDescription() != null) {
			result.getMetadata().setShortDescription(getMetadata().getShortDescription());
		}

		return result;
	}

	/**
	 * Returns a unique signature for this assignment operation.
	 *
	 * <p>Format: {@code "assign{memLength}{requirements}{aggregation}->{valueSignature}"}. The
	 * {@link #getComputeRequirements() compute requirements} are folded in (as other
	 * {@link io.almostrealism.code.ProducerComputationBase#signature() computations} do) so that a copy
	 * compiled for one backend is never reused, via the signature-keyed instruction cache, to feed a
	 * kernel on another: a Metal copy ({@code [MTL]}) and a copy with no requirements have distinct
	 * signatures and therefore distinct compiled kernels.</p>
	 *
	 * <p>The destination's size is deliberately left out, so that one compiled kernel serves
	 * destinations of every size. Whether the destination is folded into the aggregate argument,
	 * however, is baked into the kernel, and that depends on the size of the destination's root
	 * memory ({@link MemoryDataArgumentMap#isAggregationTarget(Supplier)}). The {@code aggregation}
	 * part ({@code "&aggregateDestination"} when the destination is folded, empty otherwise)
	 * keeps a kernel that reads its destination from the aggregate distinct from one that
	 * receives it as its own argument; without it, clearing a destination on each side of the
	 * aggregation size limit matched both to one signature and failed as an instruction cache
	 * collision.</p>
	 *
	 * <p>The length of an aggregated destination's root is not needed. Aggregated roots are laid
	 * out in the order they are mapped, and a provider destination is mapped last: preparing the
	 * inputs maps the value's arguments (a provider maps nothing), and only then are this
	 * assignment's own arguments, the destination among them, assigned. So the destination's
	 * root length shifts no other argument's position, and the positions of the value's
	 * aggregated arguments are fixed by the value's signature. Reuse compares the aggregate
	 * positions regardless, and fails loudly if they ever differ.</p>
	 *
	 * @return the signature string, or null if destination or value lacks a signature
	 */
	@Override
	public String signature() {
		if (Signature.of(getInputs().get(0)) == null) {
			// If the destination does not provide a signature,
			// it is not possible to be certain about the signature
			// for the assignment operation
			return null;
		}

		String signature = Signature.of(getInputs().get(1));
		if (signature == null || memLength == 0) return null;

		String requirements = Optional.ofNullable(getComputeRequirements())
				.map(r -> r.stream().map(ComputeRequirement::name)
						.distinct().sorted().collect(Collectors.toList()).toString())
				.orElse("");

		String aggregation = isArgumentAggregationSupported()
				&& MemoryDataArgumentMap.isAggregationTarget(getInputs().get(0))
				? "&aggregateDestination" : "";

		return "assign" + memLength + requirements + aggregation + "->" + signature;
	}

	/**
	 * Returns a human-readable description of this assignment.
	 *
	 * @return description in format "{shortDescription} ({count}x{memLength})"
	 */
	@Override
	public String describe() {
		return getMetadata().getShortDescription() + " (" + getCount() + "x" + memLength + ")";
	}

	/**
	 * Returns whether this assignment's arguments may be folded into an aggregate kernel argument.
	 *
	 * <p>A pure memory-to-memory copy — both the destination and the source are {@link Provider}s,
	 * which is exactly the case {@link #get()} runs via {@link Runner} — has only two arguments and
	 * gains nothing from aggregation; aggregating it would instead fold its own operands into a
	 * nested aggregate and emit pointless copy kernels (and, for small operands, recurse). Such a
	 * copy therefore opts out. Every other assignment (whose source is a real computation) aggregates
	 * normally.</p>
	 *
	 * @return {@code false} for a pure Provider-to-Provider copy, {@code true} otherwise
	 */
	@Override
	public boolean isArgumentAggregationSupported() {
		return !(Computable.provider(getInputs().get(0)) && Computable.provider(getInputs().get(1)));
	}

	/**
	 * The {@link Runnable} (and {@link Submittable}) returned by {@link Assignment#get()} when both the
	 * destination and the source are {@link Provider}s. It performs a plain memory-to-memory copy via
	 * the {@link io.almostrealism.code.ComputeContext}'s
	 * {@link io.almostrealism.code.ComputeContext#copy(io.almostrealism.code.Memory, int, io.almostrealism.code.Memory, int, int) copy},
	 * which moves the memory however the context prefers (a direct {@code setMem} through the
	 * destination's {@link io.almostrealism.code.MemoryProvider} by default).
	 *
	 * <p>The destination/source {@link Provider}s are resolved to their current {@link MemoryData} at
	 * run time and their offsets are read then, so no compiled kernel — and therefore no signature-keyed
	 * instruction reuse — is involved, and a copy into one region is never confused with a copy into
	 * another.</p>
	 *
	 * <p>The runner reports the {@link OperationMetadata} of the {@link Assignment} it was created
	 * from, so a profile attributes each run to that assignment rather than to an anonymous entry
	 * created afresh for every call.</p>
	 */
	public static class Runner implements Runnable, Submittable, OperationInfo {
		/** Metadata of the {@link Assignment} this runner performs. */
		private final OperationMetadata metadata;
		/**
		 * Fallback context for the copy: the {@link io.almostrealism.code.Computer}'s
		 * selection for the {@link Assignment} this runner was created from, matching what
		 * compilation would have targeted. Used only when the destination's memory is not
		 * managed by any configured {@link io.almostrealism.code.DataContext} (see
		 * {@link #contextFor(MemoryData)}).
		 */
		private final ComputeContext<MemoryData> context;
		/** Producer of the destination; resolved to its current {@link MemoryData} at run time. */
		private final Supplier<Evaluable<? extends MemoryData>> destination;
		/** Producer of the source; resolved to its current {@link MemoryData} at run time. */
		private final Supplier<Evaluable<? extends MemoryData>> source;

		/**
		 * Creates a runner over the given context and the destination/source producers.
		 *
		 * @param metadata    metadata of the assignment this runner performs
		 * @param context     the context whose {@code copy} performs the assignment
		 * @param destination producer of the destination memory
		 * @param source      producer of the source memory
		 */
		protected Runner(OperationMetadata metadata, ComputeContext<MemoryData> context,
						 Supplier<Evaluable<? extends MemoryData>> destination,
						 Supplier<Evaluable<? extends MemoryData>> source) {
			this.metadata = metadata;
			this.context = context;
			this.destination = destination;
			this.source = source;
		}

		@Override
		public OperationMetadata getMetadata() { return metadata; }

		@Override
		public String describe() { return getMetadata().getShortDescription(); }

		@Override
		public void run() {
			Semaphore complete = submit(null);
			if (complete != null) complete.waitFor();
		}

		@Override
		public Semaphore submit(Semaphore dependsOn) {
			MemoryData dst = resolve(destination);
			MemoryData src = resolve(source);

			return contextFor(dst).copy(src, dst, dependsOn);
		}

		/**
		 * Returns the {@link ComputeContext} that should perform the copy into the given
		 * destination: the context of the {@link io.almostrealism.code.DataContext} that
		 * manages the destination's memory, since that backend is the one able to move
		 * memory it owns (for example, queuing the copy onto its own command buffer). The
		 * destination is not resolved until run time, so this decision cannot be made when
		 * the runner is created; when no configured context manages the memory, the
		 * {@link #context fallback} selected at creation is used.
		 *
		 * @param destination the resolved destination memory
		 * @return the context that should perform the copy
		 */
		private ComputeContext<MemoryData> contextFor(MemoryData destination) {
			ComputeContext<MemoryData> managing = destination == null ? null :
					Hardware.getLocalHardware().getComputeContext(destination.getMem());
			return managing == null ? context : managing;
		}

		/**
		 * Resolves the given producer to its current {@link MemoryData}, or null when it does not
		 * resolve to a {@link Provider} value.
		 *
		 * @param producer the producer to resolve
		 * @return the current {@link MemoryData}, or null
		 */
		private static MemoryData resolve(Supplier<Evaluable<? extends MemoryData>> producer) {
			Evaluable<? extends MemoryData> evaluable = producer.get();

			if (evaluable instanceof Provider) {
				Object value = ((Provider<?>) evaluable).get();
				if (value instanceof MemoryData) return (MemoryData) value;
			}

			return null;
		}
	}
}
