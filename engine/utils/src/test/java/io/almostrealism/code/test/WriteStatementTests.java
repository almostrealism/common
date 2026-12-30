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

package io.almostrealism.code.test;

import io.almostrealism.code.AtomicAccumulation;
import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.WriteStatement;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.kernel.NoOpKernelStructureContext;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.ReadPositions;
import io.almostrealism.scope.Variable;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Verifies the behaviour {@link WriteStatement} gives both kinds of write,
 * {@link ExpressionAssignment} and {@link AtomicAccumulation}: rewriting and simplifying build a
 * statement of the same kind with every other property kept, the dependencies and assigned names
 * come from the destination and the value, and only the accumulation counts its destination as
 * read.
 */
public class WriteStatementTests extends TestSuiteBase {

	/** An array of sixteen elements that the statements write. */
	private final ArrayVariable<Double> out =
			new ArrayVariable<>(Double.class, "out", new IntegerConstant(16));

	/**
	 * Rewriting an expression that neither the destination nor the value contains returns the
	 * statement itself, for both kinds of write.
	 */
	@Test(timeout = 30000)
	public void replaceWithoutMatchReturnsTheSameStatement() {
		Expression<Double> value = new StaticReference<>(Double.class, "v");
		Expression<Double> absent = new StaticReference<>(Double.class, "absent");

		ExpressionAssignment<Double> assignment = new ExpressionAssignment<>(true,
				new StaticReference<>(Double.class, "x"), value);
		Assert.assertSame(assignment, assignment.replace(absent, new DoubleConstant(1.0)));

		AtomicAccumulation<Double> accumulation =
				new AtomicAccumulation<>(out.reference(new IntegerConstant(3)), value);
		Assert.assertSame(accumulation, accumulation.replace(absent, new DoubleConstant(1.0)));
	}

	/**
	 * Rewriting the value builds a new statement of the same kind, with the new value and the
	 * same destination, and an assignment stays a declaration when it was one.
	 */
	@Test(timeout = 30000)
	public void replaceKeepsKindAndDeclaration() {
		Expression<Double> value = new StaticReference<>(Double.class, "v");
		Expression<Double> replacement = new StaticReference<>(Double.class, "w");
		Expression<Double> x = new StaticReference<>(Double.class, "x");

		ExpressionAssignment<Double> declaration = new ExpressionAssignment<>(true, x, value);
		ExpressionAssignment<Double> replaced = declaration.replace(value, replacement);
		Assert.assertNotSame(declaration, replaced);
		Assert.assertTrue(replaced.isDeclaration());
		Assert.assertSame(x, replaced.getDestination());
		Assert.assertSame(replacement, replaced.getExpression());
		Assert.assertSame(replaced.getValue(), replaced.getExpression());

		ExpressionAssignment<Double> plain = new ExpressionAssignment<>(false, x, value);
		Assert.assertFalse(plain.replace(value, replacement).isDeclaration());

		Expression<Double> element = out.reference(new IntegerConstant(3));
		AtomicAccumulation<Double> accumulation = new AtomicAccumulation<>(element, value);
		AtomicAccumulation<Double> replacedAccumulation = accumulation.replace(value, replacement);
		Assert.assertNotSame(accumulation, replacedAccumulation);
		Assert.assertSame(element, replacedAccumulation.getDestination());
		Assert.assertSame(replacement, replacedAccumulation.getValue());
	}

	/**
	 * Replacing a computed value keeps the destination and whether the assignment declares it.
	 */
	@Test(timeout = 30000)
	public void replaceComputedKeepsDeclaration() {
		Expression<Double> v = new StaticReference<>(Double.class, "v");
		Expression<Double> x = new StaticReference<>(Double.class, "x");
		ExpressionAssignment<Double> declaration = new ExpressionAssignment<>(true, x, v);

		ExpressionAssignment<Double> replaced =
				declaration.replaceComputed(v, new DoubleConstant(2.0));
		Assert.assertTrue(replaced.isDeclaration());
		Assert.assertSame(x, replaced.getDestination());
		Assert.assertEquals(new DoubleConstant(2.0), replaced.getExpression());

		Expression<Double> absent = new StaticReference<>(Double.class, "absent");
		Assert.assertSame(declaration, declaration.replaceComputed(absent, new DoubleConstant(2.0)));
	}

	/**
	 * Simplifying builds a statement of the same kind, and an assignment keeps whether it is a
	 * declaration.
	 */
	@Test(timeout = 30000)
	public void simplifyKeepsKindAndDeclaration() {
		Expression<Double> sum = Sum.of(new DoubleConstant(1.0), new DoubleConstant(2.0));
		Expression<Double> x = new StaticReference<>(Double.class, "x");

		ExpressionAssignment<Double> declaration = new ExpressionAssignment<>(true, x, sum);
		ExpressionAssignment<Double> simplified = (ExpressionAssignment<Double>)
				declaration.simplify(new NoOpKernelStructureContext(), 0);
		Assert.assertTrue(simplified.isDeclaration());
		Assert.assertEquals(3.0, simplified.getExpression().doubleValue().orElseThrow(), 0.0);

		ExpressionAssignment<Double> plain = new ExpressionAssignment<>(false, x, sum);
		Assert.assertFalse(((ExpressionAssignment<Double>)
				plain.simplify(new NoOpKernelStructureContext(), 0)).isDeclaration());

		AtomicAccumulation<Double> accumulation =
				new AtomicAccumulation<>(out.reference(new IntegerConstant(3)), sum);
		AtomicAccumulation<Double> simplifiedAccumulation = (AtomicAccumulation<Double>)
				accumulation.simplify(new NoOpKernelStructureContext(), 0);
		Assert.assertNotSame(accumulation, simplifiedAccumulation);
		Assert.assertEquals(3.0, simplifiedAccumulation.getValue().doubleValue().orElseThrow(), 0.0);
		Assert.assertTrue(simplifiedAccumulation.getDestination().isVariableReference());
	}

	/**
	 * The dependencies of a write are those of its destination followed by those of its value,
	 * for both kinds of write.
	 */
	@Test(timeout = 30000)
	public void dependenciesAreThoseOfDestinationAndValue() {
		Variable<Double, ?> referent = new Variable<>("referent", Double.class);
		Expression<Double> value = new StaticReference<>(Double.class, "v", referent);
		Expression<Double> element = out.reference(new IntegerConstant(3));

		List<Variable<?, ?>> expected = new ArrayList<>(element.getDependencies());
		expected.addAll(value.getDependencies());
		Assert.assertFalse(expected.isEmpty());

		Assert.assertEquals(expected, new ExpressionAssignment<>(element, value).getDependencies());
		Assert.assertEquals(expected, new AtomicAccumulation<>(element, value).getDependencies());
	}

	/**
	 * A write assigns the array its destination names, and only in the elements its destination
	 * reaches, whichever kind of write it is; the names it assigns are added to those already
	 * collected.
	 */
	@Test(timeout = 30000)
	public void assignmentsGoThroughTheDestination() {
		Expression<Double> value = new DoubleConstant(1.0);
		Expression<Double> element = out.reference(new IntegerConstant(3));

		for (WriteStatement<Double, ?> write : Arrays.<WriteStatement<Double, ?>>asList(
				new ExpressionAssignment<>(element, value),
				new AtomicAccumulation<>(element, value))) {
			String kind = write.getClass().getSimpleName();
			Assert.assertTrue(kind, write.containsAssignment(out, 3, 4));
			Assert.assertFalse(kind, write.containsAssignment(out, 4, 16));

			Set<String> names = new HashSet<>(Arrays.asList("existing"));
			write.appendAssignedNames(names);
			Assert.assertEquals(kind, new HashSet<>(Arrays.asList("existing", "out")), names);
		}
	}

	/**
	 * An assignment does not read the element it writes, while an accumulation does, since it
	 * adds to the value already there; both read what their value reads.
	 */
	@Test(timeout = 30000)
	public void onlyAnAccumulationReadsItsDestination() {
		Expression<Double> element = out.reference(new IntegerConstant(3));
		Expression<Double> value = out.reference(new IntegerConstant(7));

		ReadPositions assignmentReads = new ReadPositions(out);
		new ExpressionAssignment<>(element, value).appendReadPositions(assignmentReads);
		Assert.assertFalse(assignmentReads.contains(3, 4));
		Assert.assertTrue(assignmentReads.contains(7, 8));

		ReadPositions accumulationReads = new ReadPositions(out);
		new AtomicAccumulation<>(element, value).appendReadPositions(accumulationReads);
		Assert.assertTrue(accumulationReads.contains(3, 4));
		Assert.assertTrue(accumulationReads.contains(7, 8));
		Assert.assertFalse(accumulationReads.contains(4, 7));
	}

	/**
	 * An accumulation refuses a missing destination or value, and a destination that is not an
	 * element of an array.
	 */
	@Test(timeout = 30000)
	public void accumulationRejectsInvalidOperands() {
		Expression<Double> value = new DoubleConstant(1.0);
		Expression<Double> element = out.reference(new IntegerConstant(3));

		assertRejected(() -> new AtomicAccumulation<>(null, value));
		assertRejected(() -> new AtomicAccumulation<>(element, null));
		assertRejected(() -> new AtomicAccumulation<>(new DoubleConstant(2.0), value));
	}

	/**
	 * Asserts that the given construction throws an {@link IllegalArgumentException}.
	 *
	 * @param construction the construction expected to fail
	 */
	private static void assertRejected(Runnable construction) {
		try {
			construction.run();
			Assert.fail("The construction was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertNotNull(expected.getMessage());
		}
	}
}
