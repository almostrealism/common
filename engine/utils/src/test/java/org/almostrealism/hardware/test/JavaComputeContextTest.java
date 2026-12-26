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

import io.almostrealism.code.AtomicAccumulation;
import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.InstructionSet;
import io.almostrealism.code.Memory;
import io.almostrealism.code.Precision;
import io.almostrealism.code.Termination;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.Mod;
import io.almostrealism.expression.OffsetValue;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Cases;
import io.almostrealism.scope.Metric;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.Variable;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.jvm.JVMMemoryProvider;
import org.almostrealism.hardware.jvm.JavaDataContext;
import org.almostrealism.hardware.jvm.UnsupportedConstructException;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

/**
 * Tests of the Java backend against values derived by hand. Each computation runs in an
 * isolated {@link JavaDataContext}, and each test checks that the kernel was actually delivered
 * to the {@link org.almostrealism.hardware.jvm.JavaComputeContext}, so that a pass cannot come from another backend.
 */
public class JavaComputeContextTest extends TestSuiteBase {

	/**
	 * Element-wise arithmetic: {@code (a + b) * 2 - a / b}.
	 * With a = [1, 2, 3, 4] and b = [0.5, 4, -1, 2]: a + b = [1.5, 6, 2, 6], doubled
	 * [3, 12, 4, 12]; a / b = [2, 0.5, -3, 2]; the difference is [1, 11.5, 7, 10].
	 */
	@Test(timeout = 60000)
	public void arithmetic() {
		double[] result = java(() -> {
			PackedCollection a = pack(1, 2, 3, 4);
			PackedCollection b = pack(0.5, 4, -1, 2);
			return cp(a).add(cp(b)).multiply(2.0).subtract(cp(a).divide(cp(b))).evaluate().toArray();
		});

		assertValues(new double[] { 1, 11.5, 7, 10 }, result);
	}

	/**
	 * A comparison selecting between two values. With a = [1, 5, 3] and b = [2, 5, 1],
	 * {@code a > b} holds only for the last element, and {@code a >= b} for the last two.
	 */
	@Test(timeout = 60000)
	public void comparisonsAndConditionals() {
		double[] strict = java(() -> cp(pack(1, 5, 3))
				.greaterThan(cp(pack(2, 5, 1)), c(10.0), c(-10.0)).evaluate().toArray());
		double[] inclusive = java(() -> cp(pack(1, 5, 3))
				.greaterThan(cp(pack(2, 5, 1)), c(10.0), c(-10.0), true).evaluate().toArray());

		assertValues(new double[] { -10, -10, 10 }, strict);
		assertValues(new double[] { -10, 10, 10 }, inclusive);
	}

	/**
	 * Powers of a constant base that is a power of two, which carry a decomposition of the
	 * exponent for the languages that render source, have the value of the power here too:
	 * 2 to the [-3, 0, 5] is [0.125, 1, 32], 4 to the [0.5, -1] is [2, 0.25], and 2 to the
	 * infinities is infinity and 0.
	 */
	@Test(timeout = 60000)
	public void powersOfTwo() {
		assertValues(new double[] { 0.125, 1, 32 },
				java(() -> pow(c(2.0), cp(pack(-3, 0, 5))).evaluate().toArray()));
		assertValues(new double[] { 2, 0.25 },
				java(() -> pow(c(4.0), cp(pack(0.5, -1))).evaluate().toArray()));

		double[] unbounded = java(() -> pow(c(2.0),
				cp(pack(Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY))).evaluate().toArray());
		Assert.assertEquals(Double.POSITIVE_INFINITY, unbounded[0], 0.0);
		Assert.assertEquals(0.0, unbounded[1], 0.0);
	}

	/**
	 * Standard math functions at points where their values are exact: sqrt of [0, 1, 4] is
	 * [0, 1, 2]; [0, 1, 4] squared is [0, 1, 16]; exp(0) = 1 and log(1) = 0; sin(0) = 0 and
	 * cos(0) = 1; tan(pi / 4) = 1; tanh(ln 2) = (4 - 1) / (4 + 1) = 0.6, since
	 * exp(2 ln 2) = 4 (ln 2 is written as the literal 0.6931471805599453); floor of [1.5, -1.5] is [1, -2]; abs of [-3, 2] is [3, 2]; the element-wise
	 * maximum and minimum of [1, 5] and [2, 4] are [2, 5] and [1, 4].
	 */
	@Test(timeout = 60000)
	public void mathFunctions() {
		assertValues(new double[] { 0, 1, 2 }, java(() -> cp(pack(0, 1, 4)).sqrt().evaluate().toArray()));
		assertValues(new double[] { 0, 1, 16 }, java(() -> cp(pack(0, 1, 4)).pow(2.0).evaluate().toArray()));
		assertValues(new double[] { 1 }, java(() -> cp(pack(0.0)).exp().evaluate().toArray()));
		assertValues(new double[] { 0 }, java(() -> cp(pack(1.0)).log().evaluate().toArray()));
		assertValues(new double[] { 0 }, java(() -> sin(cp(pack(0.0))).evaluate().toArray()));
		assertValues(new double[] { 1 }, java(() -> cos(cp(pack(0.0))).evaluate().toArray()));
		assertValues(new double[] { 1 }, java(() -> tan(cp(pack(Math.PI / 4))).evaluate().toArray()));
		assertValues(new double[] { 0.6 }, java(() -> tanh(cp(pack(0.6931471805599453))).evaluate().toArray()));
		assertValues(new double[] { 1, -2 }, java(() -> floor(cp(pack(1.5, -1.5))).evaluate().toArray()));
		assertValues(new double[] { 3, 2 }, java(() -> cp(pack(-3, 2)).abs().evaluate().toArray()));
		assertValues(new double[] { 2, 5 }, java(() -> max(cp(pack(1, 5)), cp(pack(2, 4))).evaluate().toArray()));
		assertValues(new double[] { 1, 4 }, java(() -> min(cp(pack(1, 5)), cp(pack(2, 4))).evaluate().toArray()));
	}

	/**
	 * Indexing and traversal. The transpose of [[1, 2, 3], [4, 5, 6]] read row by row is
	 * [1, 4, 2, 5, 3, 6]; the sums of its two rows are [6, 15]; the 2-element subset of
	 * [10, 20, 30, 40] at position 1 is [20, 30]; repeating [7, 8] twice gives [7, 8, 7, 8].
	 */
	@Test(timeout = 60000)
	public void indexingAndTraversal() {
		assertValues(new double[] { 1, 4, 2, 5, 3, 6 }, java(() ->
				cp(pack(1, 2, 3, 4, 5, 6)).reshape(shape(2, 3)).transpose().evaluate().toArray()));
		assertValues(new double[] { 6, 15 }, java(() ->
				cp(pack(1, 2, 3, 4, 5, 6)).reshape(shape(2, 3)).sum(1).evaluate().toArray()));
		assertValues(new double[] { 20, 30 }, java(() ->
				subset(shape(2), cp(pack(10, 20, 30, 40)), 1).evaluate().toArray()));
		assertValues(new double[] { 7, 8, 7, 8 }, java(() ->
				cp(pack(7, 8)).repeat(2).evaluate().toArray()));
	}

	/**
	 * Assignment into an existing collection: [1, 2, 3] plus 1 is written into a destination
	 * that started at zero, which then holds [2, 3, 4].
	 */
	@Test(timeout = 60000)
	public void assignment() {
		double[] result = java(() -> {
			PackedCollection source = pack(1, 2, 3);
			PackedCollection destination = new PackedCollection(3);
			a(3, p(destination), cp(source).add(1.0)).get().run();
			return destination.toArray();
		});

		assertValues(new double[] { 2, 3, 4 }, result);
	}

	/**
	 * A kernel over a parallel index larger than the number of workers: element i of
	 * {@code 2 * i + 1} over the integers 0 to 999 is 2i + 1, for every i.
	 */
	@Test(timeout = 60000)
	public void parallelKernel() {
		int n = 1000;
		double[] result = java(() -> integers(0, n).multiply(2.0).add(1.0).evaluate().toArray());

		Assert.assertEquals(n, result.length);
		for (int i = 0; i < n; i++) {
			Assert.assertEquals("element " + i, 2.0 * i + 1.0, result[i], 0.0);
		}
	}

	/**
	 * A reduction executed as a loop: the sum of 1 to 1000 is 1000 * 1001 / 2 = 500500. The
	 * test also checks that a delivered scope contained a {@link Repeated} loop, so that the
	 * loop construct, and not only a reduction unrolled into one expression, was executed.
	 */
	@Test(timeout = 60000)
	public void loop() {
		List<Scope<?>> delivered = new ArrayList<>();
		double[] result = java(() -> integers(1, 1001).reshape(shape(1, 1000)).sum(1).evaluate().toArray(), delivered);

		assertValues(new double[] { 500500 }, result);
		Assert.assertTrue("no delivered scope contained a loop",
				delivered.stream().anyMatch(JavaComputeContextTest::containsLoop));
	}

	/**
	 * The offset and size of an argument are read from the typed {@link OffsetValue} and
	 * {@link io.almostrealism.expression.SizeValue} nodes of its array. The argument {@code x}
	 * is the 2-element view of a 5-element collection starting at position 3, so a kernel that
	 * writes {@code x}'s offset and size into {@code out} leaves [3, 2] there.
	 */
	@Test(timeout = 60000)
	public void argumentOffsetAndSize() {
		double[] result = java(() -> {
			ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(2));
			ArrayVariable<Double> x = new ArrayVariable<>(Double.class, "x", e(2));

			Scope<Void> scope = new Scope<>("offsetAndSize");
			scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(0)), x.getOffsetValue().toDouble()));
			scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(1)), x.length().toDouble()));

			PackedCollection destination = new PackedCollection(2);
			PackedCollection view = new PackedCollection(5).range(shape(2), 3);
			run(scope, Map.of("out", destination, "x", view));
			return destination.toArray();
		});

		assertValues(new double[] { 3, 2 }, result);
	}

	/**
	 * An integer modulus computes what the generated code computes, which depends on whether
	 * the dividend may be negative. The size of a 5-element argument {@code x} is never
	 * negative, so {@code size % -3} is C's truncated remainder 2, where the floor modulus would
	 * give -1; the negated size may be negative, so {@code -size % 3} is the floor modulus 1,
	 * where C's {@code %} alone would give -2.
	 */
	@Test(timeout = 60000)
	public void integerModulusFollowsTheGeneratedCode() {
		double[] result = java(() -> {
			ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(2));
			ArrayVariable<Double> x = new ArrayVariable<>(Double.class, "x", e(5));

			Expression<?> truncated = Mod.of(x.length(), e(-3), false);
			Expression<?> floored = Mod.of(x.length().minus(), e(3), false);
			Assert.assertTrue(truncated instanceof Mod);
			Assert.assertTrue(floored instanceof Mod);
			Assert.assertFalse(truncated.getChildren().get(0).isPossiblyNegative());
			Assert.assertTrue(floored.getChildren().get(0).isPossiblyNegative());

			Scope<Void> scope = new Scope<>("integerModulus");
			scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(0)), truncated.toDouble()));
			scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(1)), floored.toDouble()));

			PackedCollection destination = new PackedCollection(2);
			run(scope, Map.of("out", destination, "x", pack(1, 2, 3, 4, 5)));
			return destination.toArray();
		});

		assertValues(new double[] { 2, 1 }, result);
	}

	/**
	 * {@link Cases} runs the first branch whose condition holds, and the branch beyond the last
	 * condition when none holds: the sign of [5], [-2] and [0] is written as 1, -1 and 0. Each
	 * destination starts at 9, so a value of 9 would mean no branch ran.
	 */
	@Test(timeout = 60000)
	public void casesRunTheFirstBranchWhoseConditionHolds() {
		double[] result = java(() -> new double[] { sign(5), sign(-2), sign(0) });
		assertValues(new double[] { 1, -1, 0 }, result);
	}

	/**
	 * A {@link Termination} ends the kernel: the assignment before it is made and the one after
	 * it is not, so a destination of [0, 0] becomes [1, 0].
	 */
	@Test(timeout = 60000)
	public void terminationSkipsTheRemainingStatements() {
		double[] result = java(() -> {
			ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(2));

			Scope<Void> scope = new Scope<>("terminated");
			scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(0)), e(1.0)));
			scope.getStatements().add(new Termination());
			scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(1)), e(2.0)));

			PackedCollection destination = new PackedCollection(2);
			run(scope, Map.of("out", destination));
			return destination.toArray();
		});

		assertValues(new double[] { 1, 0 }, result);
	}

	/**
	 * A local array declared in the kernel holds values for the child scope that uses it, as the
	 * body of a loop uses the arrays its scope declares, and an {@link AtomicAccumulation} adds
	 * to an array element rather than replacing it: with x = [2, 3] copied into a local array and
	 * both elements accumulated into a destination that starts at 10, the destination is 15.
	 */
	@Test(timeout = 60000)
	public void localArrayAccumulatesIntoTheDestination() {
		double[] result = java(() -> {
			ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(1));
			ArrayVariable<Double> x = new ArrayVariable<>(Double.class, "x", e(2));

			Scope<Void> scope = new Scope<>("accumulate");
			ArrayVariable<Double> local = (ArrayVariable<Double>) scope.declareArray("local", e(2));

			Scope<Void> body = new Scope<>("accumulateBody");
			body.getStatements().add(new ExpressionAssignment<>(local.reference(e(0)), x.reference(e(0))));
			body.getStatements().add(new ExpressionAssignment<>(local.reference(e(1)), x.reference(e(1))));
			body.getStatements().add(new AtomicAccumulation<>(out.reference(e(0)), local.reference(e(0))));
			body.getStatements().add(new AtomicAccumulation<>(out.reference(e(0)), local.reference(e(1))));
			scope.add(body);

			PackedCollection destination = pack(10.0);
			run(scope, Map.of("out", destination, "x", pack(2, 3)));
			return destination.toArray();
		});

		assertValues(new double[] { 15 }, result);
	}

	/**
	 * A call to another scope passes each array by reference and each other argument by value,
	 * converted to the type of the parameter: the callee writes {@code x[0] * factor} into
	 * {@code out[0]}, so calling it with x = [4] and the integer 3 leaves [12] in the caller's
	 * destination.
	 */
	@Test(timeout = 60000)
	public void callPassesArraysAndValuesToTheCallee() {
		double[] result = java(() -> {
			ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(1));
			ArrayVariable<Double> x = new ArrayVariable<>(Double.class, "x", e(1));

			Scope<Void> callee = new Scope<>("scaled");
			callee.getParameters().add(new Variable<>("factor", Double.class));
			Expression<Double> factor = new StaticReference<>(Double.class, "factor");
			Expression<Double> scaled = (Expression<Double>) x.reference(e(0)).multiply(factor);
			callee.getStatements().add(new ExpressionAssignment<>(out.reference(e(0)), scaled));

			Scope<Void> caller = new Scope<>("caller");
			caller.getRequiredScopes().add(callee);
			caller.getStatements().add(callee.call(e(3)));

			PackedCollection destination = new PackedCollection(1);
			run(caller, Map.of("out", destination, "x", pack(4.0)));
			return destination.toArray();
		});

		assertValues(new double[] { 12 }, result);
	}

	/**
	 * A {@link Termination} inside the body of a {@link Repeated} loop ends the whole kernel, not
	 * only the loop: the loop writes 1 at index i for i = 0, 1, 2 and terminates once i is 2, so
	 * neither index 3 of the loop nor the scope that follows the loop, which writes 5 at index 4,
	 * runs. A destination of zeros becomes [1, 1, 1, 0, 0].
	 */
	@Test(timeout = 60000)
	public void terminationInsideALoopEndsTheKernel() {
		double[] result = java(() -> {
			ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(5));
			Variable<Integer, ?> index = new Variable<>("i", Integer.class);
			Expression<Integer> i = new StaticReference<>(Integer.class, "i");

			Scope<Void> stop = new Scope<>("stop");
			stop.getStatements().add(new Termination());

			Cases<Void> atTwo = new Cases<>("atTwo");
			atTwo.addCase(i.eq(2), stop, null);

			Scope<Void> body = new Scope<>("loopBody");
			body.getStatements().add(new ExpressionAssignment<>(out.reference(i), e(1.0)));
			body.add(atTwo);

			Repeated<Void> loop = new Repeated<>(index, i.lessThan(4));
			loop.add(body);

			Scope<Void> scope = new Scope<>("terminatedLoop");
			scope.add(loop);
			scope.add(branch("afterLoop", out, 4, 5.0));

			PackedCollection destination = new PackedCollection(5);
			run(scope, Map.of("out", destination));
			return destination.toArray();
		});

		assertValues(new double[] { 1, 1, 1, 0, 0 }, result);
	}

	/**
	 * A {@link Termination} in a called scope returns from that scope only, as {@code return}
	 * does in the generated code: the callee writes 1 at index 0 and terminates before writing 2
	 * at index 1, and the caller still writes 3 at index 2 after the call. A destination of zeros
	 * becomes [1, 0, 3].
	 */
	@Test(timeout = 60000)
	public void terminationInACalleeReturnsToTheCaller() {
		double[] result = java(() -> {
			ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(3));

			Scope<Void> callee = new Scope<>("returnsEarly");
			callee.getStatements().add(new ExpressionAssignment<>(out.reference(e(0)), e(1.0)));
			callee.getStatements().add(new Termination());
			callee.getStatements().add(new ExpressionAssignment<>(out.reference(e(1)), e(2.0)));

			Scope<Void> caller = new Scope<>("callsEarlyReturn");
			caller.getRequiredScopes().add(callee);
			caller.getStatements().add(callee.call());
			caller.getStatements().add(new ExpressionAssignment<>(out.reference(e(2)), e(3.0)));

			PackedCollection destination = new PackedCollection(3);
			run(caller, Map.of("out", destination));
			return destination.toArray();
		});

		assertValues(new double[] { 1, 0, 3 }, result);
	}

	/**
	 * A kernel whose work items have more than one lane is rejected when it is delivered, since
	 * the interpreter runs each work item on a single thread.
	 */
	@Test(timeout = 60000)
	public void laneKernelIsRejected() {
		Scope<Void> scope = new Scope<>("lanes");
		scope.getStatements().add(new Termination());
		scope.setLaneCount(4);

		UnsupportedConstructException e = rejected(scope);
		Assert.assertEquals("lane kernel", e.getConstruct());
		Assert.assertTrue(e.getMessage(), e.getMessage().contains("4 lanes"));
	}

	/**
	 * A kernel that declares a parameter other than its arguments is rejected when it is
	 * delivered: nothing would supply the parameter's value.
	 */
	@Test(timeout = 60000)
	public void kernelParameterIsRejected() {
		Scope<Void> scope = new Scope<>("parameterized");
		scope.getParameters().add(new Variable<>("factor", Double.class));
		scope.getStatements().add(new Termination());

		Assert.assertEquals("kernel parameters", rejected(scope).getConstruct());
	}

	/**
	 * A scope that records a {@link Metric} is rejected when it is delivered, naming the scope,
	 * rather than running with the metric silently dropped.
	 */
	@Test(timeout = 60000)
	public void metricIsRejected() {
		Scope<Void> scope = new Scope<>("measured");
		scope.getMetrics().add(new Metric(e(0), 1));

		UnsupportedConstructException e = rejected(scope);
		Assert.assertEquals("metric", e.getConstruct());
		Assert.assertTrue(e.getMessage(), e.getMessage().contains("measured"));
	}

	/**
	 * A call that passes a different number of values than the called scope receives is rejected
	 * when it is delivered: the callee {@code scaled} receives one value, and the call passes none.
	 */
	@Test(timeout = 60000)
	public void callWithTheWrongArgumentsIsRejected() {
		ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(1));

		Scope<Void> callee = new Scope<>("scaled");
		callee.getParameters().add(new Variable<>("factor", Double.class));
		callee.getStatements().add(new ExpressionAssignment<>(out.reference(e(0)),
				new StaticReference<>(Double.class, "factor")));

		Scope<Void> caller = new Scope<>("caller");
		caller.getRequiredScopes().add(callee);
		caller.getStatements().add(callee.call());

		UnsupportedConstructException e = rejected(caller);
		Assert.assertEquals("call to scaled", e.getConstruct());
		Assert.assertTrue(e.getMessage(), e.getMessage().contains("1 arrays and 0 values"));
	}

	/**
	 * Delivers a scope to an isolated Java context and returns the exception that rejects it.
	 *
	 * @param scope the scope
	 * @return the exception thrown by the delivery
	 */
	protected UnsupportedConstructException rejected(Scope<?> scope) {
		JavaDataContext context = new JavaDataContext("JAVA-test", Precision.FP64, 1024);
		context.init();

		try {
			return Assert.assertThrows(UnsupportedConstructException.class,
					() -> context.getComputeContext().deliver(scope));
		} finally {
			context.destroy();
		}
	}

	/**
	 * Delivers a scope that tests the sign of a single value with {@link Cases}, and runs it.
	 *
	 * @param value the value
	 * @return 1 for a positive value, -1 for a negative value and 0 for zero
	 */
	protected double sign(double value) {
		ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(1));
		ArrayVariable<Double> x = new ArrayVariable<>(Double.class, "x", e(1));

		Cases<Void> cases = new Cases<>("signCases");
		cases.addCase(x.reference(e(0)).greaterThan(e(0.0)), branch("positive", out, 1.0), null);
		cases.addCase(x.reference(e(0)).lessThan(e(0.0)), branch("negative", out, -1.0), null);
		cases.addCase(null, branch("zero", out, 0.0), null);

		Scope<Void> scope = new Scope<>("sign");
		scope.add(cases);

		PackedCollection destination = pack(9.0);
		run(scope, Map.of("out", destination, "x", pack(value)));
		return destination.toDouble(0);
	}

	/**
	 * Returns a scope that writes a constant into the first element of an array.
	 *
	 * @param name  the name of the scope
	 * @param out   the array
	 * @param value the constant
	 * @return the scope
	 */
	protected Scope<Void> branch(String name, ArrayVariable<Double> out, double value) {
		return branch(name, out, 0, value);
	}

	/**
	 * Returns a scope that writes a constant into one element of an array.
	 *
	 * @param name  the name of the scope
	 * @param out   the array
	 * @param index the position of the element
	 * @param value the constant
	 * @return the scope
	 */
	protected Scope<Void> branch(String name, ArrayVariable<Double> out, int index, double value) {
		Scope<Void> scope = new Scope<>(name);
		scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(index)), e(value)));
		return scope;
	}

	/**
	 * Delivers a hand-built scope to the current compute context and runs it once, binding each
	 * of its arguments to the collection given for that argument's name.
	 *
	 * @param scope    the scope
	 * @param bindings the collection for each argument, by name
	 */
	protected void run(Scope<?> scope, Map<String, PackedCollection> bindings) {
		List<ArrayVariable<? extends Object>> arguments = scope.getArgumentVariables();
		Object[] values = arguments.stream().map(a -> bindings.get(a.getName())).toArray();
		Assert.assertEquals("arguments of " + scope.getName(), bindings.size(), values.length);
		for (int i = 0; i < values.length; i++) {
			Assert.assertNotNull("binding for " + arguments.get(i).getName(), values[i]);
		}

		InstructionSet instructions = Hardware.getLocalHardware().getComputeContext().deliver(scope);
		instructions.get(scope.getName(), values.length).accept(values, null).waitFor();
	}

	/**
	 * A reference to a name ending in {@code Offset} is not taken for the offset of the array
	 * whose name precedes the suffix: offsets are read only from {@link OffsetValue} nodes, so
	 * an undeclared {@code xOffset} is rejected even though an array {@code x} is declared.
	 */
	@Test(timeout = 60000)
	public void offsetIsNotFoundByName() {
		JavaDataContext context = new JavaDataContext("JAVA-test", Precision.FP64, 1024);
		context.init();

		try {
			ArrayVariable<Double> out = new ArrayVariable<>(Double.class, "out", e(2));
			ArrayVariable<Double> x = new ArrayVariable<>(Double.class, "x", e(2));

			Scope<Void> scope = new Scope<>("offsetByName");
			scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(0)), x.reference(e(0))));
			scope.getStatements().add(new ExpressionAssignment<>(out.reference(e(1)),
					new StaticReference<>(Integer.class, "xOffset").toDouble()));

			UnsupportedConstructException e = Assert.assertThrows(UnsupportedConstructException.class,
					() -> context.getComputeContext().deliver(scope));
			Assert.assertEquals("reference to an undeclared name", e.getConstruct());
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("xOffset"));
		} finally {
			context.destroy();
		}
	}

	/**
	 * A scope that refers to a name nothing declares is rejected when it is delivered, with an
	 * exception that names the construct, instead of reading a default value.
	 */
	@Test(timeout = 60000)
	public void undeclaredNameIsRejected() {
		JavaDataContext context = new JavaDataContext("JAVA-test", Precision.FP64, 1024);
		context.init();

		try {
			Scope<?> scope = new Scope<>("undeclared");
			scope.getStatements().add(new ExpressionAssignment<>(true,
					new StaticReference<>(Double.class, "x"),
					new StaticReference<>(Double.class, "neverDeclared")));

			UnsupportedConstructException e = Assert.assertThrows(UnsupportedConstructException.class,
					() -> context.getComputeContext().deliver(scope));
			Assert.assertEquals("reference to an undeclared name", e.getConstruct());
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("neverDeclared"));
		} finally {
			context.destroy();
		}
	}

	/**
	 * A kind of scope the interpreter has no definition for is rejected with an exception
	 * naming its class.
	 */
	@Test(timeout = 60000)
	public void unknownScopeIsRejected() {
		JavaDataContext context = new JavaDataContext("JAVA-test", Precision.FP64, 1024);
		context.init();

		try {
			Scope<Object> scope = new Scope<>("outer");
			scope.add(new UnknownScope());

			UnsupportedConstructException e = Assert.assertThrows(UnsupportedConstructException.class,
					() -> context.getComputeContext().deliver(scope));
			Assert.assertTrue(e.getConstruct(), e.getConstruct().contains("UnknownScope"));
		} finally {
			context.destroy();
		}
	}

	/**
	 * The Java data context claims the {@link ComputeRequirement#JAVA} backend and, since it runs
	 * on the host, {@link ComputeRequirement#CPU}; it claims no other backend, not the GPU, and
	 * not profiling, so work that names another backend is never routed to it.
	 */
	@Test(timeout = 60000)
	public void supportsOnlyTheJavaBackendOnTheCpu() {
		JavaDataContext context = new JavaDataContext("JAVA-test", Precision.FP64, 1024);
		context.init();

		try {
			Assert.assertTrue(context.supports(ComputeRequirement.JAVA));
			Assert.assertTrue(context.supports(ComputeRequirement.CPU));

			for (ComputeRequirement r : ComputeRequirement.values()) {
				if (r == ComputeRequirement.JAVA || r == ComputeRequirement.CPU) continue;
				Assert.assertFalse("JAVA context claimed " + r, context.supports(r));
			}
		} finally {
			context.destroy();
		}
	}

	/**
	 * The storage a {@link JVMMemoryProvider} exposes is the memory it allocated, read and
	 * written in place: values set through the provider are seen in the array and values written
	 * to the array are read back through the provider. Memory allocated by a different provider is
	 * refused, even though both providers have the same name.
	 */
	@Test(timeout = 60000)
	public void storageIsHeldOnlyByItsOwnProvider() {
		JVMMemoryProvider provider = new JVMMemoryProvider();
		JVMMemoryProvider other = new JVMMemoryProvider();

		try {
			Memory mem = provider.allocate(3);
			provider.setMem(mem, 0, new double[] { 1, 2, 3 }, 0, 3);

			double[] storage = provider.getStorage(mem);
			Assert.assertEquals(3, storage.length);
			Assert.assertEquals(2.0, storage[1], 0.0);

			storage[2] = 7.0;
			double[] out = new double[3];
			provider.getMem(mem, 0, out, 0, 3);
			Assert.assertArrayEquals(new double[] { 1, 2, 7 }, out, 0.0);

			Memory foreign = other.allocate(3);
			Assert.assertThrows(IllegalArgumentException.class, () -> provider.getStorage(foreign));
		} finally {
			provider.destroy();
			other.destroy();
		}
	}

	/**
	 * The language of the Java compute context reports the precision of its data context, for
	 * both precisions the context reproduces, and the {@link ComputeRequirement#JAVA} backend
	 * offers at most {@link Precision#FP64}.
	 */
	@Test(timeout = 60000)
	public void languageReportsTheContextPrecision() {
		for (Precision precision : new Precision[] { Precision.FP64, Precision.FP32 }) {
			JavaDataContext context = new JavaDataContext("JAVA-test", precision, 1024);
			context.init();

			try {
				Assert.assertEquals(precision, context.getPrecision());
				Assert.assertEquals(precision, context.getComputeContext().getLanguage().getPrecision());
			} finally {
				context.destroy();
			}
		}

		Assert.assertEquals(Precision.FP64, ComputeRequirement.JAVA.getMaximumPrecision());
		Assert.assertEquals(ComputeRequirement.JAVA, ComputeRequirement.JAVA.resolve());
	}

	/** Half precision is not reproduced, and the context refuses it when initialized. */
	@Test(timeout = 60000)
	public void halfPrecisionIsRejected() {
		JavaDataContext context = new JavaDataContext("JAVA-test", Precision.FP16, 1024);
		Assert.assertThrows(UnsupportedConstructException.class, context::init);
	}

	/**
	 * Runs a computation in an isolated Java context and checks that it delivered at least one
	 * kernel to that context.
	 *
	 * @param computation the computation, returning its result
	 * @return the result
	 */
	protected double[] java(Callable<double[]> computation) {
		return java(computation, new ArrayList<>());
	}

	/**
	 * Runs a computation in an isolated Java context, collecting the scopes it delivered, and
	 * checks that there was at least one.
	 *
	 * @param computation the computation, returning its result
	 * @param delivered   receives the delivered scopes
	 * @return the result
	 */
	protected double[] java(Callable<double[]> computation, List<Scope<?>> delivered) {
		try {
			double[] result = new BackendComparison().java(() -> {
				Assert.assertTrue(Hardware.getLocalHardware().getDataContext() instanceof JavaDataContext);
				return computation.call();
			}, delivered);

			Assert.assertFalse("no kernel was delivered to the Java backend", delivered.isEmpty());
			return result;
		} catch (RuntimeException | Error e) {
			throw e;
		} catch (Exception e) {
			throw new RuntimeException(e);
		}
	}

	/**
	 * Asserts that values are equal to the expected values, element by element.
	 *
	 * @param expected the expected values
	 * @param actual   the values computed
	 */
	protected static void assertValues(double[] expected, double[] actual) {
		Assert.assertEquals("length", expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals("element " + i, expected[i], actual[i], 1e-6);
		}
	}

	/**
	 * Returns whether a scope, or any scope within it or required by it, is a loop.
	 *
	 * @param scope the scope
	 * @return whether a {@link Repeated} was found
	 */
	protected static boolean containsLoop(Scope<?> scope) {
		if (scope instanceof Repeated) return true;
		for (Scope<?> child : scope.getChildren()) {
			if (containsLoop(child)) return true;
		}

		for (Scope<?> required : scope.getRequiredScopes()) {
			if (containsLoop(required)) return true;
		}

		return false;
	}

	/** A kind of scope the Java backend has no interpretation for. */
	private static class UnknownScope extends Scope<Object> {
		/** Creates the scope. */
		UnknownScope() { super("unknown"); }
	}
}
