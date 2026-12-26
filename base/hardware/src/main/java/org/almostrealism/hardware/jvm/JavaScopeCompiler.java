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

package org.almostrealism.hardware.jvm;

import io.almostrealism.code.AtomicAccumulation;
import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.code.Precision;
import io.almostrealism.code.Statement;
import io.almostrealism.code.Termination;
import io.almostrealism.expression.ArrayDeclaration;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.kernel.KernelIndexChild;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Cases;
import io.almostrealism.scope.Method;
import io.almostrealism.scope.Repeated;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.Variable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.ToLongFunction;

/**
 * Builds the executable form of a {@link Scope} and of every scope it calls, by walking the
 * scope tree in the order in which {@link Scope#write} emits it for the generating backends:
 * kernel index aliases, method calls, statements, variables, then child scopes. The rendered
 * source of the other backends is never produced or read; {@link Cases} and {@link Repeated}
 * are executed from their conditions, children and loop index.
 *
 * <p>A child {@link Scope} is written without braces, so its declarations remain visible in the
 * enclosing block; the branches of {@link Cases} and the body of a {@link Repeated} loop are
 * blocks of their own. Calls between scopes follow the calling convention of the generated
 * code: each array is passed as its root storage with an offset and a size, and every other
 * argument by value, converted to the type of the parameter.</p>
 *
 * <p>Any statement or scope of a type not handled here is rejected with an
 * {@link UnsupportedConstructException} naming it, when the kernel is delivered.</p>
 */
final class JavaScopeCompiler {
	/** The precision of floating point values. */
	private final Precision precision;

	/** The scope the kernel enters. */
	private final Scope<?> root;

	/** Every scope of the program, by name. */
	private final Map<String, Scope<?>> scopes;

	/** The functions built so far, by name. */
	private final Map<String, JavaFunction> functions;

	/**
	 * Creates a compiler for a kernel scope and the scopes it requires.
	 *
	 * @param precision the precision of floating point values
	 * @param root      the scope the kernel enters
	 */
	JavaScopeCompiler(Precision precision, Scope<?> root) {
		this.precision = precision;
		this.root = root;
		this.scopes = new HashMap<>();
		this.functions = new HashMap<>();

		for (Scope<?> required : root.getAllRequiredScopes()) {
			scopes.put(required.getName(), required);
		}

		scopes.put(root.getName(), root);
	}

	/**
	 * Builds the function the kernel enters, and every function it calls.
	 *
	 * @return the entry function
	 * @throws UnsupportedConstructException if any part of the program is a construct this
	 *                                       backend does not execute
	 */
	JavaFunction compile() {
		if (root.getLaneCount() > 1) {
			throw new UnsupportedConstructException("lane kernel",
					root.getName() + " has " + root.getLaneCount() + " lanes");
		} else if (!root.getParameters().isEmpty()) {
			throw new UnsupportedConstructException("kernel parameters",
					root.getName() + " declares parameters other than its arguments");
		}

		return function(root.getName());
	}

	/**
	 * Returns the function of a scope of this program, building it the first time it is needed.
	 *
	 * @param name the name of the scope
	 * @return its function
	 */
	private JavaFunction function(String name) {
		JavaFunction existing = functions.get(name);
		if (existing != null) return existing;

		Scope<?> scope = scopes.get(name);
		if (scope == null) {
			throw new UnsupportedConstructException("call to " + name,
					"it is not a scope of this program");
		}

		JavaFunction function = new JavaFunction(name);
		functions.put(name, function);

		JavaExpressionCompiler expressions = new JavaExpressionCompiler(precision);

		List<ArrayVariable<?>> arrays = new ArrayList<>(scope.getArgumentVariables());
		List<Variable<?, ?>> scalars = new ArrayList<>();
		for (Variable<?, ?> parameter : scope.getParameters()) {
			if (parameter instanceof ArrayVariable) {
				arrays.add((ArrayVariable<?>) parameter);
			} else {
				scalars.add(parameter);
			}
		}

		for (ArrayVariable<?> array : arrays) {
			expressions.declareArray(array.getName());
		}

		List<Class<?>> scalarTypes = new ArrayList<>();
		List<Integer> scalarSlots = new ArrayList<>();
		for (Variable<?, ?> scalar : scalars) {
			scalarTypes.add(scalar.getType());
			scalarSlots.add(expressions.declareScalar(scalar.getName(), scalar.getType()));
		}

		function.declare(arrays.size(), scalarTypes, scalarSlots);

		Consumer<JavaFrame> body = body(scope, expressions);
		function.define(expressions.getFpSlots(), expressions.getIntegerSlots(),
				expressions.getArraySlots(), body);
		return function;
	}

	/**
	 * Builds the contents of a scope, in the block that is current when this is called.
	 *
	 * @param scope       the scope
	 * @param expressions the compiler of the enclosing function
	 * @return the steps of the scope
	 */
	private Consumer<JavaFrame> body(Scope<?> scope, JavaExpressionCompiler expressions) {
		if (!scope.getMetrics().isEmpty()) {
			throw new UnsupportedConstructException("metric", scope.getName() + " records metrics");
		}

		List<Consumer<JavaFrame>> steps = new ArrayList<>();

		if (scope.getKernelChildren() != null) {
			for (KernelIndexChild child : scope.getKernelChildren()) {
				JavaValue value = expressions.compile(child);
				expressions.declareScalar(child.getName(), child.getAliasType());
				steps.add(expressions.storeScalar(child.getName(), value));
			}
		}

		for (Method<?> method : scope.getMethods()) {
			steps.add(call(method, expressions));
		}

		for (Statement<?> statement : scope.getStatements()) {
			steps.add(statement(statement, expressions));
		}

		for (ExpressionAssignment<?> variable : scope.getVariables()) {
			steps.add(statement(variable, expressions));
		}

		if (scope instanceof Repeated) {
			steps.add(loop((Repeated<?>) scope, expressions));
		} else if (scope instanceof Cases) {
			steps.add(cases((Cases<?>) scope, expressions));
		} else if (scope.getClass() != Scope.class) {
			throw new UnsupportedConstructException("scope " + scope.getClass().getSimpleName(),
					"no Java interpretation is defined for this kind of scope");
		} else {
			for (Scope<?> child : scope.getChildren()) {
				steps.add(body(child, expressions));
			}
		}

		return sequence(steps);
	}

	/**
	 * Builds a {@link Repeated} loop: its index starts at zero and advances by the interval
	 * after each pass for as long as the condition holds.
	 *
	 * @param loop        the loop
	 * @param expressions the compiler of the enclosing function
	 * @return the loop
	 */
	private Consumer<JavaFrame> loop(Repeated<?> loop, JavaExpressionCompiler expressions) {
		String index = loop.getIndex().getName();

		expressions.enterBlock();
		int slot = expressions.declareScalar(index, Integer.class);
		JavaValue condition = expressions.compile(loop.getCondition());
		JavaValue interval = expressions.compile(loop.getInterval());

		expressions.enterBlock();
		List<Consumer<JavaFrame>> children = new ArrayList<>();
		for (Scope<?> child : loop.getChildren()) {
			children.add(body(child, expressions));
		}

		Consumer<JavaFrame> body = sequence(children);
		expressions.exitBlock();
		expressions.exitBlock();

		ToLongFunction<JavaFrame> next = interval.getKind() == JavaValue.Kind.FP ?
				f -> (int) (f.getInteger(slot) + interval.fp(f)) :
				f -> (int) (f.getInteger(slot) + interval.integer(f));

		return f -> {
			f.setInteger(slot, 0);

			while (!f.isTerminated() && condition.bool(f)) {
				body.accept(f);
				if (f.isTerminated()) return;
				f.setInteger(slot, next.applyAsLong(f));
			}
		};
	}

	/**
	 * Builds the branches of {@link Cases}: the first branch whose condition holds runs, and a
	 * child beyond the last condition runs when none holds.
	 *
	 * @param cases       the branches
	 * @param expressions the compiler of the enclosing function
	 * @return the selection
	 */
	private Consumer<JavaFrame> cases(Cases<?> cases, JavaExpressionCompiler expressions) {
		List<JavaValue> conditions = new ArrayList<>();
		List<Consumer<JavaFrame>> branches = new ArrayList<>();

		for (int i = 0; i < cases.getChildren().size(); i++) {
			if (i < cases.getConditions().size()) {
				conditions.add(expressions.compile(cases.getConditions().get(i)));
			}

			expressions.enterBlock();
			branches.add(body(cases.getChildren().get(i), expressions));
			expressions.exitBlock();
		}

		return f -> {
			for (int i = 0; i < branches.size(); i++) {
				if (i >= conditions.size() || conditions.get(i).bool(f)) {
					branches.get(i).accept(f);
					return;
				}
			}
		};
	}

	/**
	 * Builds one statement.
	 *
	 * @param statement   the statement
	 * @param expressions the compiler of the enclosing function
	 * @return the statement
	 */
	private Consumer<JavaFrame> statement(Statement<?> statement, JavaExpressionCompiler expressions) {
		if (statement instanceof ExpressionAssignment) {
			return assignment((ExpressionAssignment<?>) statement, expressions);
		} else if (statement instanceof ArrayDeclaration) {
			ArrayDeclaration<?> declaration = (ArrayDeclaration<?>) statement;
			JavaValue size = expressions.compile(declaration.getSize());
			int slot = expressions.declareArray(declaration.getName());
			return f -> f.allocate(slot, size.integer(f));
		} else if (statement instanceof Method) {
			return call((Method<?>) statement, expressions);
		} else if (statement instanceof AtomicAccumulation) {
			return accumulation((AtomicAccumulation<?>) statement, expressions);
		} else if (statement instanceof Termination) {
			return JavaFrame::terminate;
		}

		throw new UnsupportedConstructException("statement " + statement.getClass().getSimpleName(),
				"no Java interpretation is defined for this statement");
	}

	/**
	 * Builds an assignment: a declaration of a scalar variable, a store to one, or a store to an
	 * array element.
	 *
	 * @param assignment  the assignment
	 * @param expressions the compiler of the enclosing function
	 * @return the assignment
	 */
	private Consumer<JavaFrame> assignment(ExpressionAssignment<?> assignment,
										   JavaExpressionCompiler expressions) {
		Expression<?> destination = assignment.getDestination();
		JavaValue value = expressions.compile(assignment.getExpression());

		if (assignment.isDeclaration()) {
			if (!(destination instanceof StaticReference)) {
				throw new UnsupportedConstructException("declaration of " +
						destination.getClass().getSimpleName(), "only named variables are declared");
			}

			String name = ((StaticReference<?>) destination).getName();
			expressions.declareScalar(name, destination.getType());
			return expressions.storeScalar(name, value);
		} else if (destination instanceof InstanceReference) {
			JavaExpressionCompiler.ElementPosition element =
					expressions.position((InstanceReference<?, ?>) destination);
			int slot = element.getSlot();
			JavaValue position = element.getPosition();
			JavaValue stored = expressions.convert(value, destination.getType());

			if (stored.getKind() == JavaValue.Kind.FP) {
				return f -> f.write(slot, position.integer(f), stored.fp(f));
			} else if (stored.getKind() == JavaValue.Kind.BOOL) {
				return f -> f.write(slot, position.integer(f), stored.bool(f) ? 1.0 : 0.0);
			} else {
				return f -> f.write(slot, position.integer(f), stored.integer(f));
			}
		} else if (destination instanceof StaticReference) {
			return expressions.storeScalar(((StaticReference<?>) destination).getName(), value);
		}

		throw new UnsupportedConstructException("assignment to " + destination.getClass().getSimpleName(),
				"only variables and array elements are assigned");
	}

	/**
	 * Builds an atomic accumulation into an array element.
	 *
	 * @param accumulation the accumulation
	 * @param expressions  the compiler of the enclosing function
	 * @return the accumulation
	 */
	private Consumer<JavaFrame> accumulation(AtomicAccumulation<?> accumulation,
											 JavaExpressionCompiler expressions) {
		if (!(accumulation.getDestination() instanceof InstanceReference)) {
			throw new UnsupportedConstructException("accumulation into " +
					accumulation.getDestination().getClass().getSimpleName(),
					"only array elements are accumulated into");
		}

		JavaExpressionCompiler.ElementPosition element =
				expressions.position((InstanceReference<?, ?>) accumulation.getDestination());
		int slot = element.getSlot();
		JavaValue position = element.getPosition();
		JavaValue value = expressions.convert(expressions.compile(accumulation.getValue()), Double.class);
		boolean single = expressions.isSingle();
		return f -> f.accumulate(slot, position.integer(f), value.fp(f), single);
	}

	/**
	 * Builds a call to another scope of the program. Each array argument is passed as its root
	 * storage, with the offset and size the generated code passes, and each other argument is
	 * converted to the type of the parameter it is passed to.
	 *
	 * @param method      the call
	 * @param expressions the compiler of the calling function
	 * @return the call
	 */
	private Consumer<JavaFrame> call(Method<?> method, JavaExpressionCompiler expressions) {
		JavaFunction callee = function(method.getName());

		List<ArrayVariable<?>> arrays = new ArrayList<>();
		List<Expression<?>> explicit = new ArrayList<>();
		for (Expression<?> argument : method.getArguments()) {
			if (argument instanceof InstanceReference &&
					((InstanceReference<?, ?>) argument).getReferent() instanceof ArrayVariable) {
				arrays.add((ArrayVariable<?>) ((InstanceReference<?, ?>) argument).getReferent());
			} else {
				explicit.add(argument);
			}
		}

		if (arrays.size() != callee.getArrayParameters() ||
				explicit.size() != callee.getScalarTypes().size()) {
			throw new UnsupportedConstructException("call to " + method.getName(),
					"it passes " + arrays.size() + " arrays and " + explicit.size() +
							" values to a scope that receives " + callee.getArrayParameters() +
							" arrays and " + callee.getScalarTypes().size() + " values");
		}

		int[] sources = new int[arrays.size()];
		List<ToLongFunction<JavaFrame>> offsets = new ArrayList<>();
		List<ToLongFunction<JavaFrame>> sizes = new ArrayList<>();

		for (int i = 0; i < arrays.size(); i++) {
			ArrayVariable<?> array = arrays.get(i);
			int source = expressions.arraySlot(array.getRootDelegate().getName());
			sources[i] = source;

			if (array.isDisableOffset()) {
				JavaValue size = expressions.compile(array.getArraySize());
				offsets.add(f -> 0);
				sizes.add(size::integer);
			} else {
				offsets.add(expressions.arrayOffset(array, source));
				sizes.add(f -> f.getArraySize(source));
			}
		}

		List<Consumer<JavaFrame[]>> values = new ArrayList<>();
		for (int i = 0; i < explicit.size(); i++) {
			Class<?> type = callee.getScalarTypes().get(i);
			int slot = callee.getScalarSlots().get(i);
			JavaValue value = expressions.convert(expressions.compile(explicit.get(i)), type);

			if (value.getKind() == JavaValue.Kind.FP) {
				values.add(frames -> frames[1].setFp(slot, value.fp(frames[0])));
			} else if (value.getKind() == JavaValue.Kind.BOOL) {
				values.add(frames -> frames[1].setInteger(slot, value.bool(frames[0]) ? 1 : 0));
			} else {
				values.add(frames -> frames[1].setInteger(slot, value.integer(frames[0])));
			}
		}

		return f -> {
			JavaFrame frame = callee.newFrame();
			frame.start(f.getKernelIndex());

			for (int i = 0; i < sources.length; i++) {
				frame.bindView(i, f, sources[i], offsets.get(i).applyAsLong(f), sizes.get(i).applyAsLong(f));
			}

			JavaFrame[] frames = { f, frame };
			for (Consumer<JavaFrame[]> value : values) {
				value.accept(frames);
			}

			callee.run(frame);
		};
	}

	/**
	 * Combines steps into one that runs them in order, stopping once the function terminates.
	 *
	 * @param steps the steps
	 * @return the combined step
	 */
	private static Consumer<JavaFrame> sequence(List<Consumer<JavaFrame>> steps) {
		Consumer<JavaFrame>[] all = steps.toArray(new Consumer[0]);
		return f -> {
			for (Consumer<JavaFrame> step : all) {
				if (f.isTerminated()) return;
				step.accept(f);
			}
		};
	}
}
