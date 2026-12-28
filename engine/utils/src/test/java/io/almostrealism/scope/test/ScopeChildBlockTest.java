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

package io.almostrealism.scope.test;

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.Precision;
import io.almostrealism.expression.ArrayDeclaration;
import io.almostrealism.expression.DoubleConstant;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.sequence.DefaultIndex;
import org.almostrealism.c.CPrintWriter;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.util.HashSet;
import java.util.Set;

/**
 * Tests that {@link Scope#write(io.almostrealism.lang.CodePrintWriter)} puts a child scope in a
 * block of its own exactly when the child declares a name that is already declared in the block
 * it would otherwise be written into, whether by the scope's own statements or by an earlier
 * child, since a block of generated source may declare a name only once.
 */
public class ScopeChildBlockTest extends TestSuiteBase {

	/**
	 * Returns a declaration of a local double variable.
	 *
	 * @param name  the name of the variable
	 * @param value the initial value
	 * @return a new declaration
	 */
	private static ExpressionAssignment<Double> declare(String name, double value) {
		return new ExpressionAssignment<>(true, new StaticReference<>(Double.class, name),
				new DoubleConstant(value));
	}

	/**
	 * Returns a scope holding one declaration of a local double variable.
	 *
	 * @param scopeName the name of the scope
	 * @param name      the name of the variable it declares
	 * @param value     the initial value
	 * @return a new scope
	 */
	private static Scope<Void> declaring(String scopeName, String name, double value) {
		Scope<Void> scope = new Scope<>(scopeName);
		scope.getStatements().add(declare(name, value));
		return scope;
	}

	/**
	 * Writes a scope as C source.
	 *
	 * @param scope the scope to write
	 * @return the generated source, with surrounding whitespace removed from each line
	 */
	private static String write(Scope<?> scope) {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		CPrintWriter writer = new CPrintWriter(out, "childBlockTest", Precision.FP64);
		scope.write(writer);
		writer.flush();

		StringBuilder source = new StringBuilder();
		for (String line : out.toString().split("\n")) {
			if (!line.trim().isEmpty()) source.append(line.trim()).append("\n");
		}

		return source.toString();
	}

	/**
	 * Returns the number of lines of {@code source} that are exactly {@code line}.
	 *
	 * @param source the generated source
	 * @param line   the line to count
	 * @return the number of occurrences
	 */
	private static long countLines(String source, String line) {
		return source.lines().filter(line::equals).count();
	}

	/** A child that redeclares a name declared by the scope's own statements is put in a block. */
	@Test(timeout = 30000)
	public void childRedeclaringStatementIsBlocked() {
		Scope<Void> scope = declaring("parent", "x", 1.0);
		scope.getChildren().add(declaring("child", "x", 2.0));

		String source = write(scope);
		log(source);
		Assert.assertEquals(1, countLines(source, "{"));
		Assert.assertEquals(1, countLines(source, "}"));
		Assert.assertTrue(source.indexOf("{") > source.indexOf("1.0"));
		Assert.assertTrue(source.indexOf("{") < source.indexOf("2.0"));
		Assert.assertTrue(source.indexOf("}") > source.indexOf("2.0"));
	}

	/** A child that redeclares an array declared by the scope's own statements is put in a block. */
	@Test(timeout = 30000)
	public void childRedeclaringArrayIsBlocked() {
		Scope<Void> scope = new Scope<>("parent");
		scope.getStatements().add(new ArrayDeclaration<>(Double.class, "buf", new IntegerConstant(4)));
		Scope<Void> child = new Scope<>("child");
		child.getStatements().add(new ArrayDeclaration<>(Double.class, "buf", new IntegerConstant(4)));
		scope.getChildren().add(child);

		String source = write(scope);
		Assert.assertEquals(1, countLines(source, "{"));
		Assert.assertEquals(1, countLines(source, "}"));
	}

	/** Children that declare names nobody else declares are written without blocks. */
	@Test(timeout = 30000)
	public void distinctNamesAreNotBlocked() {
		Scope<Void> scope = declaring("parent", "x", 1.0);
		scope.getChildren().add(declaring("first", "y", 2.0));
		scope.getChildren().add(declaring("second", "z", 3.0));

		String source = write(scope);
		Assert.assertEquals(0, countLines(source, "{"));
		Assert.assertEquals(0, countLines(source, "}"));
	}

	/** Of two children declaring the same name, only the second is put in a block. */
	@Test(timeout = 30000)
	public void secondOfTwoChildrenIsBlocked() {
		Scope<Void> scope = new Scope<>("parent");
		scope.getChildren().add(declaring("first", "y", 2.0));
		scope.getChildren().add(declaring("second", "y", 3.0));

		String source = write(scope);
		Assert.assertEquals(1, countLines(source, "{"));
		Assert.assertTrue(source.indexOf("{") > source.indexOf("2.0"));
		Assert.assertTrue(source.indexOf("{") < source.indexOf("3.0"));
	}

	/** A name declared by a grandchild collides with a statement of the scope too. */
	@Test(timeout = 30000)
	public void nestedRedeclarationIsBlocked() {
		Scope<Void> scope = declaring("parent", "x", 1.0);
		Scope<Void> child = new Scope<>("child");
		child.getChildren().add(declaring("grandchild", "x", 2.0));
		scope.getChildren().add(child);

		String source = write(scope);
		Assert.assertEquals(1, countLines(source, "{"));
	}

	/**
	 * The children of a loop are written inside the loop body, a block of its own, so a child that
	 * redeclares a name declared by the loop's statements, which are written ahead of the loop,
	 * needs no further block.
	 */
	@Test(timeout = 30000)
	public void loopBodyIsAlreadyABlock() {
		Repeated<Void> loop = new Repeated<>("loop", new OperationMetadata("loop", "Loop"),
				new DefaultIndex("i", 4));
		loop.getStatements().add(declare("x", 1.0));
		loop.getChildren().add(declaring("child", "x", 2.0));

		String source = write(loop);
		log(source);
		Assert.assertEquals(1, countLines(source, "}"));
		Assert.assertTrue(source.indexOf("for (") < source.indexOf("2.0"));
	}

	/** Every kind of declaration contributes its name, and other statements contribute none. */
	@Test(timeout = 30000)
	public void declaredNamesOfScopeTree() {
		Scope<Void> scope = declaring("parent", "x", 1.0);
		scope.getStatements().add(new ExpressionAssignment<>(
				new StaticReference<>(Double.class, "assigned"), new DoubleConstant(0.0)));
		Scope<Void> child = new Scope<>("child");
		child.getStatements().add(new ArrayDeclaration<>(Double.class, "buf", new IntegerConstant(4)));
		child.getChildren().add(declaring("grandchild", "y", 2.0));
		scope.getChildren().add(child);

		Set<String> names = new HashSet<>();
		scope.appendDeclaredNames(names);
		Assert.assertEquals(Set.of("x", "buf", "y"), names);
	}
}
