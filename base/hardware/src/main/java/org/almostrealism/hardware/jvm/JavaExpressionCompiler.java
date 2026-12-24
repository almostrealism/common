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

import io.almostrealism.code.Precision;
import io.almostrealism.expression.Absolute;
import io.almostrealism.expression.And;
import io.almostrealism.expression.ArcCosine;
import io.almostrealism.expression.Atan2;
import io.almostrealism.expression.BooleanConstant;
import io.almostrealism.expression.Cast;
import io.almostrealism.expression.Ceiling;
import io.almostrealism.expression.Conditional;
import io.almostrealism.expression.Conjunction;
import io.almostrealism.expression.Constant;
import io.almostrealism.expression.Cosine;
import io.almostrealism.expression.Difference;
import io.almostrealism.expression.Epsilon;
import io.almostrealism.expression.Equals;
import io.almostrealism.expression.Exp;
import io.almostrealism.expression.Exponent;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.Floor;
import io.almostrealism.expression.Greater;
import io.almostrealism.expression.InstanceReference;
import io.almostrealism.expression.Less;
import io.almostrealism.expression.Logarithm;
import io.almostrealism.expression.Max;
import io.almostrealism.expression.MaximumValue;
import io.almostrealism.expression.Min;
import io.almostrealism.expression.MinimumValue;
import io.almostrealism.expression.Minus;
import io.almostrealism.expression.Mod;
import io.almostrealism.expression.Negation;
import io.almostrealism.expression.NotEquals;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.Quotient;
import io.almostrealism.expression.ShiftRight;
import io.almostrealism.expression.Sine;
import io.almostrealism.expression.SizeValue;
import io.almostrealism.expression.StaticReference;
import io.almostrealism.expression.Sum;
import io.almostrealism.expression.Tangent;
import io.almostrealism.expression.Xor;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.LaneIndex;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Variable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.DoubleBinaryOperator;
import java.util.function.DoubleUnaryOperator;
import java.util.function.LongBinaryOperator;
import java.util.function.ToLongFunction;

/**
 * Builds the executable form of the expressions of one function, and owns the names that
 * function declares. Each {@link Expression} node becomes a {@link JavaValue} whose evaluation
 * follows the semantics the generated code of the other backends is meant to have, without using
 * any of their renderers: the node is identified by its type and its operands are compiled in
 * turn.
 *
 * <p>Arithmetic follows the promotion rules of C, pairwise and left to right: two integral
 * operands give an integral result, anything else a floating point one. Integers are 64-bit.
 * Integer division truncates, and an integer modulus is the floor modulus that index arithmetic
 * relies on. Floating point results are rounded to the {@link Precision} of the function, so
 * that single precision is reproduced exactly for the arithmetic operations; the standard math
 * functions are computed in double precision and then rounded.</p>
 *
 * <p>Names are resolved in nested blocks, as in the generated code: a declaration is visible
 * from the statement after it to the end of the block it appears in. An expression that refers
 * to a name nothing declares, or that is of a type this compiler does not know, is rejected with
 * an {@link UnsupportedConstructException} when the kernel is delivered, never evaluated to a
 * default.</p>
 */
final class JavaExpressionCompiler {
	/** The precision of floating point values. */
	private final Precision precision;

	/** Whether floating point results are rounded to single precision. */
	private final boolean single;

	/** The blocks of declarations in scope, innermost first. */
	private final Deque<Map<String, Symbol>> blocks;

	/** The number of floating point variable slots allocated so far. */
	private int fpSlots;

	/** The number of integer and boolean variable slots allocated so far. */
	private int integerSlots;

	/** The number of array slots allocated so far. */
	private int arraySlots;

	/**
	 * Creates a compiler for one function.
	 *
	 * @param precision the precision of floating point values
	 * @throws UnsupportedConstructException for a precision this backend does not reproduce
	 */
	JavaExpressionCompiler(Precision precision) {
		if (precision != Precision.FP64 && precision != Precision.FP32) {
			throw new UnsupportedConstructException("precision " + precision,
					"only FP64 and FP32 arithmetic is reproduced");
		}

		this.precision = precision;
		this.single = precision == Precision.FP32;
		this.blocks = new ArrayDeque<>();
		this.blocks.push(new HashMap<>());
	}

	/**
	 * Returns whether floating point results are rounded to single precision.
	 *
	 * @return true at {@link Precision#FP32}
	 */
	boolean isSingle() { return single; }

	/** Opens a nested block of declarations. */
	void enterBlock() { blocks.push(new HashMap<>()); }

	/** Closes the innermost block; the names it declared are no longer visible. */
	void exitBlock() { blocks.pop(); }

	/**
	 * Returns the number of floating point slots the function needs.
	 *
	 * @return the slot count
	 */
	int getFpSlots() { return fpSlots; }

	/**
	 * Returns the number of integer and boolean slots the function needs.
	 *
	 * @return the slot count
	 */
	int getIntegerSlots() { return integerSlots; }

	/**
	 * Returns the number of array slots the function needs.
	 *
	 * @return the slot count
	 */
	int getArraySlots() { return arraySlots; }

	/**
	 * Declares a scalar variable in the innermost block.
	 *
	 * @param name the name of the variable
	 * @param type the declared type: {@link Double}, {@link Integer}, {@link Long} or {@link Boolean}
	 * @return the slot of the variable
	 */
	int declareScalar(String name, Class<?> type) {
		JavaValue.Kind kind = JavaValue.Kind.of(name, type);
		int slot = kind == JavaValue.Kind.FP ? fpSlots++ : integerSlots++;
		blocks.peek().put(name, new Symbol(kind, type, slot, false));
		return slot;
	}

	/**
	 * Declares an array variable in the innermost block.
	 *
	 * @param name the name of the array
	 * @return the array slot
	 */
	int declareArray(String name) {
		int slot = arraySlots++;
		blocks.peek().put(name, new Symbol(null, Double.class, slot, true));
		return slot;
	}

	/**
	 * Returns the slot of a declared array.
	 *
	 * @param name the name of the array
	 * @return the array slot
	 * @throws UnsupportedConstructException if no array of that name is visible
	 */
	int arraySlot(String name) {
		Symbol symbol = lookup(name);
		if (symbol == null || !symbol.array) {
			throw new UnsupportedConstructException("reference to an undeclared array", String.valueOf(name));
		}

		return symbol.slot;
	}

	/**
	 * Builds a store to a declared scalar variable: the value is converted to the variable's
	 * declared type, as an assignment in the generated code converts it.
	 *
	 * @param name  the name of the variable
	 * @param value the value to store
	 * @return the store, to run once per execution of the assignment
	 * @throws UnsupportedConstructException if no scalar of that name is visible
	 */
	Consumer<JavaFrame> storeScalar(String name, JavaValue value) {
		Symbol symbol = lookup(name);
		if (symbol == null || symbol.array) {
			throw new UnsupportedConstructException("assignment to an undeclared variable", String.valueOf(name));
		}

		JavaValue converted = convert(value, symbol.type);
		int slot = symbol.slot;

		if (symbol.kind == JavaValue.Kind.FP) {
			return f -> f.setFp(slot, converted.fp(f));
		} else if (symbol.kind == JavaValue.Kind.BOOL) {
			return f -> f.setInteger(slot, converted.bool(f) ? 1 : 0);
		} else {
			return f -> f.setInteger(slot, converted.integer(f));
		}
	}

	/**
	 * Rounds a floating point result to the precision of the function.
	 *
	 * @param value the result
	 * @return the value representable at this precision nearest to it
	 */
	double round(double value) {
		return single ? (double) (float) value : value;
	}

	/**
	 * Converts a value to a declared type, as the generated code converts the value of an
	 * assignment: to the function's floating point precision, a truncated 32-bit or 64-bit
	 * integer, or a boolean.
	 *
	 * @param value the value
	 * @param type  the declared type
	 * @return the converted value
	 */
	JavaValue convert(JavaValue value, Class<?> type) {
		if (type == Double.class) {
			return asFp(value);
		} else if (type == Integer.class) {
			return JavaValue.integer(f -> (int) value.integer(f));
		} else if (type == Long.class) {
			return value.getKind() == JavaValue.Kind.INT ? value : JavaValue.integer(value::integer);
		} else if (type == Boolean.class) {
			return value.getKind() == JavaValue.Kind.BOOL ? value : JavaValue.bool(value::bool);
		}

		throw new UnsupportedConstructException("values of type " + type, "no conversion is defined");
	}

	/**
	 * Builds the position, within the storage, of an element of an array: its position in the
	 * array, plus the offset of the array unless the array addresses its storage directly, cast
	 * to an integer as the generated code casts it.
	 *
	 * @param reference the element
	 * @return the slot of the array, and the position
	 */
	ElementPosition position(InstanceReference<?, ?> reference) {
		Variable<?, ?> referent = reference.getReferent();
		if (!(referent instanceof ArrayVariable)) {
			throw new UnsupportedConstructException("reference to a variable that is not an array",
					String.valueOf(referent.getName()));
		}

		ArrayVariable<?> array = (ArrayVariable<?>) referent;
		if (array.getDelegate() != null) {
			throw new UnsupportedConstructException("element reference through a delegated array",
					String.valueOf(array.getName()));
		} else if (reference.getChildren().isEmpty()) {
			throw new UnsupportedConstructException("reference to a whole array outside a call",
					array.getName());
		}

		int slot = arraySlot(array.getName());
		boolean offset = !array.isDisableOffset();
		JavaValue pos = compile(reference.getChildren().get(0));

		if (pos.getKind() == JavaValue.Kind.FP) {
			return new ElementPosition(slot, JavaValue.integer(f ->
					(int) (pos.fp(f) + (offset ? f.getArrayOffset(slot) : 0))));
		}

		return new ElementPosition(slot, JavaValue.integer(f ->
				(int) (pos.integer(f) + (offset ? f.getArrayOffset(slot) : 0))));
	}

	/**
	 * Builds the offset, within its root storage, of an array passed to a call: the offset of the
	 * root storage plus the offset of each delegation between the root and the array.
	 *
	 * @param array the array argument
	 * @param root  the slot of its root storage
	 * @return the offset
	 */
	ToLongFunction<JavaFrame> arrayOffset(ArrayVariable<?> array, int root) {
		if (array.getDelegate() == null) {
			return f -> f.getArrayOffset(root);
		}

		ToLongFunction<JavaFrame> base = arrayOffset(array.getDelegate(), root);
		JavaValue delegateOffset = compile(array.getDelegateOffset());
		return f -> base.applyAsLong(f) + delegateOffset.integer(f);
	}

	/**
	 * Builds the executable form of an expression.
	 *
	 * @param e the expression
	 * @return its executable form
	 * @throws UnsupportedConstructException if the expression, or any part of it, is a construct
	 *                                       this backend does not execute
	 */
	JavaValue compile(Expression<?> e) {
		if (e instanceof Constant) return constant(e);
		if (e instanceof InstanceReference) return element((InstanceReference<?, ?>) e);
		if (e instanceof Conditional) return conditional(e);
		if (e instanceof StaticReference) return reference((StaticReference<?>) e);
		if (e instanceof Sum) return fold(e, Double::sum, Long::sum);
		if (e instanceof Difference) return fold(e, (a, b) -> a - b, (a, b) -> a - b);
		if (e instanceof Product) return fold(e, (a, b) -> a * b, (a, b) -> a * b);
		if (e instanceof Quotient) return fold(e, (a, b) -> a / b, (a, b) -> a / b);
		if (e instanceof Mod) return modulus(e);
		if (e instanceof Minus) return compile(e.getChildren().get(0)).negate();
		if (e instanceof Negation) return compile(e.getChildren().get(0)).not();
		if (e instanceof Cast) return cast((Cast<?>) e);
		if (e instanceof Equals) return compare(e, Relation.EQUAL);
		if (e instanceof NotEquals) return compare(e, Relation.NOT_EQUAL);
		if (e instanceof Greater) {
			return compare(e, ((Greater) e).isOrEqual() ? Relation.GREATER_OR_EQUAL : Relation.GREATER);
		}

		if (e instanceof Less) {
			return compare(e, ((Less) e).isOrEqual() ? Relation.LESS_OR_EQUAL : Relation.LESS);
		}

		if (e instanceof Conjunction) return conjunction(e);
		if (e instanceof And) return bitwise(e, (a, b) -> a & b);
		if (e instanceof Xor) return bitwise(e, (a, b) -> a ^ b);
		if (e instanceof ShiftRight) return bitwise(e, (a, b) -> a >> b);
		if (e instanceof Exponent) return math(e, Math::pow);
		if (e instanceof Atan2) return math(e, Math::atan2);
		if (e instanceof Min) return extremum(e, JavaExpressionCompiler::fmin, Math::min);
		if (e instanceof Max) return extremum(e, JavaExpressionCompiler::fmax, Math::max);
		if (e instanceof Absolute) return compile(e.getChildren().get(0)).abs();
		if (e instanceof Floor) return math(e, Math::floor);
		if (e instanceof Ceiling) return math(e, Math::ceil);
		if (e instanceof Sine) return math(e, Math::sin);
		if (e instanceof Cosine) return math(e, Math::cos);
		if (e instanceof Tangent) {
			DoubleUnaryOperator tangent = ((Tangent) e).isHyperbolic() ? Math::tanh : Math::tan;
			return math(e, tangent);
		}

		if (e instanceof ArcCosine) return math(e, Math::acos);
		if (e instanceof Exp) return math(e, Math::exp);
		if (e instanceof Logarithm) return math(e, Math::log);

		throw new UnsupportedConstructException("expression " + e.getClass().getSimpleName(),
				"no Java interpretation is defined for this node");
	}

	/**
	 * Builds a constant.
	 *
	 * @param e a {@link Constant}
	 * @return the constant value
	 */
	private JavaValue constant(Expression<?> e) {
		if (e instanceof BooleanConstant) {
			boolean value = e.booleanValue().orElseThrow();
			return JavaValue.bool(f -> value);
		} else if (e.isFP()) {
			double value = round(e.doubleValue().orElseThrow(() ->
					new UnsupportedConstructException("constant " + e.getClass().getSimpleName(),
							"it has no numeric value")));
			return JavaValue.fp(f -> value);
		} else if (e.isInt() || e.isLong()) {
			long value = e.longValue().orElseThrow(() ->
					new UnsupportedConstructException("constant " + e.getClass().getSimpleName(),
							"it has no integral value"));
			return JavaValue.integer(f -> value);
		} else if (e.getType() == Boolean.class) {
			boolean value = e.booleanValue().orElseThrow();
			return JavaValue.bool(f -> value);
		}

		throw new UnsupportedConstructException("constant of type " + e.getType(),
				"only numeric and boolean constants are defined");
	}

	/**
	 * Builds a read of an array element, converted from the stored value to the element type.
	 *
	 * @param reference the element
	 * @return the element value
	 */
	private JavaValue element(InstanceReference<?, ?> reference) {
		ElementPosition element = position(reference);
		int slot = element.slot;
		JavaValue position = element.position;
		JavaValue.Kind kind = JavaValue.Kind.of(reference.getReferent().getName(), reference.getType());

		if (kind == JavaValue.Kind.FP) {
			return JavaValue.fp(f -> round(f.read(slot, position.integer(f))));
		} else if (kind == JavaValue.Kind.BOOL) {
			return JavaValue.bool(f -> f.read(slot, position.integer(f)) != 0.0);
		} else {
			return JavaValue.integer(f -> (long) f.read(slot, position.integer(f)));
		}
	}

	/**
	 * Builds a conditional: only the selected branch is evaluated, and the result has the type
	 * C gives a conditional expression whose branches have these types.
	 *
	 * @param e a {@link Conditional}, including a mask
	 * @return the selected value
	 */
	private JavaValue conditional(Expression<?> e) {
		JavaValue condition = compile(e.getChildren().get(0));
		JavaValue positive = compile(e.getChildren().get(1));
		JavaValue negative = compile(e.getChildren().get(2));

		if (positive.getKind() == JavaValue.Kind.BOOL && negative.getKind() == JavaValue.Kind.BOOL) {
			return JavaValue.bool(f -> condition.bool(f) ? positive.bool(f) : negative.bool(f));
		} else if (positive.getKind() != JavaValue.Kind.FP && negative.getKind() != JavaValue.Kind.FP) {
			return JavaValue.integer(f -> condition.bool(f) ? positive.integer(f) : negative.integer(f));
		}

		JavaValue p = asFp(positive);
		JavaValue n = asFp(negative);
		return JavaValue.fp(f -> condition.bool(f) ? p.fp(f) : n.fp(f));
	}

	/**
	 * Builds a reference to a named value: a declared variable, the offset or size of an array,
	 * the kernel index, or one of the precision constants.
	 *
	 * @param e the reference
	 * @return the referenced value
	 */
	private JavaValue reference(StaticReference<?> e) {
		if (e instanceof Epsilon) {
			double value = round(precision.epsilon(true));
			return JavaValue.fp(f -> value);
		} else if (e instanceof MinimumValue) {
			double value = round(precision.minValue());
			return JavaValue.fp(f -> value);
		} else if (e instanceof MaximumValue) {
			double value = round(-precision.minValue());
			return JavaValue.fp(f -> value);
		} else if (e instanceof SizeValue) {
			int slot = arraySlot(((SizeValue) e).getArray().getName());
			return JavaValue.integer(f -> f.getArraySize(slot));
		} else if (e instanceof LaneIndex) {
			throw new UnsupportedConstructException("lane index", "lane kernels are not executed");
		} else if (e instanceof KernelIndex) {
			if (!"kernel0".equals(e.getName())) {
				throw new UnsupportedConstructException("kernel index " + e.getName(),
						"only the first kernel axis is executed");
			}

			return JavaValue.integer(JavaFrame::getKernelIndex);
		}

		String name = e.getName();
		Symbol symbol = lookup(name);
		if (symbol != null && !symbol.array) {
			return symbol.read();
		}

		// TODO(review): offset/size found by parsing "<name>Offset"/"<name>Size"; prefer a typed node like SizeValue
		if (name != null && name.endsWith("Offset")) {
			Symbol array = lookup(name.substring(0, name.length() - "Offset".length()));
			if (array != null && array.array) {
				int slot = array.slot;
				return JavaValue.integer(f -> f.getArrayOffset(slot));
			}
		} else if (name != null && name.endsWith("Size")) {
			Symbol array = lookup(name.substring(0, name.length() - "Size".length()));
			if (array != null && array.array) {
				int slot = array.slot;
				return JavaValue.integer(f -> f.getArraySize(slot));
			}
		}

		throw new UnsupportedConstructException("reference to an undeclared name", String.valueOf(name));
	}

	/**
	 * Builds an n-ary arithmetic operation, combining the operands pairwise from the left with
	 * the promotion rules of C.
	 *
	 * @param e        the operation
	 * @param fp       the floating point form of the operation
	 * @param integral the integral form of the operation
	 * @return the result
	 */
	private JavaValue fold(Expression<?> e, DoubleBinaryOperator fp, LongBinaryOperator integral) {
		List<JavaValue> operands = compileChildren(e);
		if (operands.isEmpty()) {
			throw new UnsupportedConstructException(e.getClass().getSimpleName() + " without operands",
					"an arithmetic operation needs at least one operand");
		}

		JavaValue result = operands.get(0);
		for (int i = 1; i < operands.size(); i++) {
			result = binary(result, operands.get(i), fp, integral);
		}

		return result;
	}

	/**
	 * Builds one binary arithmetic operation with the promotion rules of C.
	 *
	 * @param left     the left operand
	 * @param right    the right operand
	 * @param fp       the floating point form of the operation
	 * @param integral the integral form of the operation
	 * @return the result
	 */
	private JavaValue binary(JavaValue left, JavaValue right,
							 DoubleBinaryOperator fp, LongBinaryOperator integral) {
		if (left.getKind() == JavaValue.Kind.FP || right.getKind() == JavaValue.Kind.FP) {
			JavaValue a = asFp(left);
			JavaValue b = asFp(right);
			return JavaValue.fp(f -> round(fp.applyAsDouble(a.fp(f), b.fp(f))));
		}

		return JavaValue.integer(f -> integral.applyAsLong(left.integer(f), right.integer(f)));
	}

	/**
	 * Builds a modulus: {@code fmod} when either operand, or the node itself, is floating point,
	 * and otherwise the floor modulus.
	 *
	 * @param e a {@link Mod}
	 * @return the result
	 */
	private JavaValue modulus(Expression<?> e) {
		JavaValue left = compile(e.getChildren().get(0));
		JavaValue right = compile(e.getChildren().get(1));

		if (e.isFP() || left.getKind() == JavaValue.Kind.FP || right.getKind() == JavaValue.Kind.FP) {
			JavaValue a = asFp(left);
			JavaValue b = asFp(right);
			return JavaValue.fp(f -> round(a.fp(f) % b.fp(f)));
		}

		return JavaValue.integer(f -> Math.floorMod(left.integer(f), right.integer(f)));
	}

	/**
	 * Builds a cast to one of the type names the expression tree uses.
	 *
	 * @param e the cast
	 * @return the converted value
	 */
	private JavaValue cast(Cast<?> e) {
		JavaValue value = compile(e.getChildren().get(0));

		switch (e.getTypeName()) {
			case "double":
				return asFp(value);
			case "int":
				return JavaValue.integer(f -> (int) value.integer(f));
			case "long":
				return JavaValue.integer(value::integer);
			default:
				throw new UnsupportedConstructException("cast to " + e.getTypeName(),
						"only casts to double, int and long are defined");
		}
	}

	/**
	 * Builds a comparison: of integers when both operands are integral, and otherwise of
	 * floating point values, with the IEEE semantics of the comparison operators of C.
	 *
	 * @param e        the comparison
	 * @param relation the relation tested
	 * @return the outcome
	 */
	private JavaValue compare(Expression<?> e, Relation relation) {
		JavaValue left = compile(e.getChildren().get(0));
		JavaValue right = compile(e.getChildren().get(1));

		if (left.getKind() == JavaValue.Kind.FP || right.getKind() == JavaValue.Kind.FP) {
			JavaValue a = asFp(left);
			JavaValue b = asFp(right);
			return JavaValue.bool(f -> relation.test(a.fp(f), b.fp(f)));
		}

		return JavaValue.bool(f -> relation.test(left.integer(f), right.integer(f)));
	}

	/**
	 * Builds a conjunction whose operands are evaluated from the left until one is false.
	 *
	 * @param e a {@link Conjunction}
	 * @return the outcome
	 */
	private JavaValue conjunction(Expression<?> e) {
		List<JavaValue> operands = compileChildren(e);
		return JavaValue.bool(f -> {
			for (JavaValue operand : operands) {
				if (!operand.bool(f)) return false;
			}

			return true;
		});
	}

	/**
	 * Builds a bitwise operation, which is defined for integral operands only.
	 *
	 * @param e         the operation
	 * @param operation the operation on two integers
	 * @return the result
	 */
	private JavaValue bitwise(Expression<?> e, LongBinaryOperator operation) {
		JavaValue left = compile(e.getChildren().get(0));
		JavaValue right = compile(e.getChildren().get(1));

		if (left.getKind() == JavaValue.Kind.FP || right.getKind() == JavaValue.Kind.FP) {
			throw new UnsupportedConstructException(e.getClass().getSimpleName() + " of floating point operands",
					"bitwise operations are defined for integers only");
		}

		return JavaValue.integer(f -> operation.applyAsLong(left.integer(f), right.integer(f)));
	}

	/**
	 * Builds a math function of one operand, computed in double precision and rounded.
	 *
	 * @param e        the function
	 * @param function the function
	 * @return the result
	 */
	private JavaValue math(Expression<?> e, DoubleUnaryOperator function) {
		JavaValue operand = asFp(compile(e.getChildren().get(0)));
		return JavaValue.fp(f -> round(function.applyAsDouble(operand.fp(f))));
	}

	/**
	 * Builds a math function of two operands, computed in double precision and rounded.
	 *
	 * @param e        the function
	 * @param function the function
	 * @return the result
	 */
	private JavaValue math(Expression<?> e, DoubleBinaryOperator function) {
		JavaValue a = asFp(compile(e.getChildren().get(0)));
		JavaValue b = asFp(compile(e.getChildren().get(1)));
		return JavaValue.fp(f -> round(function.applyAsDouble(a.fp(f), b.fp(f))));
	}

	/**
	 * Builds a minimum or maximum: of integers when both operands are integral, and otherwise
	 * with the semantics of {@code fmin} and {@code fmax}, which ignore a NaN operand.
	 *
	 * @param e        the operation
	 * @param fp       the floating point form
	 * @param integral the integral form
	 * @return the result
	 */
	private JavaValue extremum(Expression<?> e, DoubleBinaryOperator fp, LongBinaryOperator integral) {
		return binary(compile(e.getChildren().get(0)), compile(e.getChildren().get(1)), fp, integral);
	}

	/**
	 * Compiles every operand of an expression, in order.
	 *
	 * @param e the expression
	 * @return the executable forms of its operands
	 */
	private List<JavaValue> compileChildren(Expression<?> e) {
		List<JavaValue> operands = new ArrayList<>();
		for (Expression<?> child : e.getChildren()) {
			operands.add(compile(child));
		}

		return operands;
	}

	/**
	 * Returns a value as a floating point value, converting an integer as C converts it to the
	 * floating point type of the function.
	 *
	 * @param value the value
	 * @return the floating point value
	 */
	private JavaValue asFp(JavaValue value) {
		if (value.getKind() == JavaValue.Kind.FP) return value;
		return JavaValue.fp(f -> round(value.fp(f)));
	}

	/**
	 * Returns the innermost visible declaration of a name.
	 *
	 * @param name the name
	 * @return the declaration, or null if none is visible
	 */
	private Symbol lookup(String name) {
		if (name == null) return null;

		for (Map<String, Symbol> block : blocks) {
			Symbol symbol = block.get(name);
			if (symbol != null) return symbol;
		}

		return null;
	}

	/**
	 * Returns the smaller of two values with the semantics of C's {@code fmin}.
	 *
	 * @param a a value
	 * @param b another value
	 * @return the smaller value, or the other value if one is NaN
	 */
	private static double fmin(double a, double b) {
		if (Double.isNaN(a)) return b;
		if (Double.isNaN(b)) return a;
		return Math.min(a, b);
	}

	/**
	 * Returns the larger of two values with the semantics of C's {@code fmax}.
	 *
	 * @param a a value
	 * @param b another value
	 * @return the larger value, or the other value if one is NaN
	 */
	private static double fmax(double a, double b) {
		if (Double.isNaN(a)) return b;
		if (Double.isNaN(b)) return a;
		return Math.max(a, b);
	}

	/** A declared name: a scalar variable of some type, or an array. */
	private static final class Symbol {
		/** The kind of value of a scalar, or null for an array. */
		private final JavaValue.Kind kind;

		/** The declared type of a scalar. */
		private final Class<?> type;

		/** The slot the value or array occupies in a frame. */
		private final int slot;

		/** Whether the name is an array. */
		private final boolean array;

		/**
		 * Creates a declaration.
		 *
		 * @param kind  the kind of value of a scalar, or null for an array
		 * @param type  the declared type
		 * @param slot  the slot
		 * @param array whether the name is an array
		 */
		private Symbol(JavaValue.Kind kind, Class<?> type, int slot, boolean array) {
			this.kind = kind;
			this.type = type;
			this.slot = slot;
			this.array = array;
		}

		/**
		 * Builds a read of this scalar variable.
		 *
		 * @return its value
		 */
		private JavaValue read() {
			if (kind == JavaValue.Kind.FP) {
				return JavaValue.fp(f -> f.getFp(slot));
			} else if (kind == JavaValue.Kind.BOOL) {
				return JavaValue.bool(f -> f.getInteger(slot) != 0);
			} else {
				return JavaValue.integer(f -> f.getInteger(slot));
			}
		}
	}

	/** The array an element belongs to and the position of the element in its storage. */
	static final class ElementPosition {
		/** The array slot. */
		private final int slot;

		/** The position in the storage, including any offset. */
		private final JavaValue position;

		/**
		 * Creates an element position.
		 *
		 * @param slot     the array slot
		 * @param position the position in the storage
		 */
		private ElementPosition(int slot, JavaValue position) {
			this.slot = slot;
			this.position = position;
		}

		/**
		 * Returns the array slot.
		 *
		 * @return the slot
		 */
		int getSlot() { return slot; }

		/**
		 * Returns the position in the storage, including any offset.
		 *
		 * @return the position
		 */
		JavaValue getPosition() { return position; }
	}

	/** The relations the comparison operators test. */
	private enum Relation {
		/** {@code ==}. */
		EQUAL,
		/** {@code !=}. */
		NOT_EQUAL,
		/** {@code >}. */
		GREATER,
		/** {@code >=}. */
		GREATER_OR_EQUAL,
		/** {@code <}. */
		LESS,
		/** {@code <=}. */
		LESS_OR_EQUAL;

		/**
		 * Tests the relation between two floating point values; every relation but
		 * {@link #NOT_EQUAL} is false when either value is NaN.
		 *
		 * @param a the left value
		 * @param b the right value
		 * @return whether the relation holds
		 */
		boolean test(double a, double b) {
			switch (this) {
				case EQUAL: return a == b;
				case NOT_EQUAL: return a != b;
				case GREATER: return a > b;
				case GREATER_OR_EQUAL: return a >= b;
				case LESS: return a < b;
				default: return a <= b;
			}
		}

		/**
		 * Tests the relation between two integers.
		 *
		 * @param a the left value
		 * @param b the right value
		 * @return whether the relation holds
		 */
		boolean test(long a, long b) {
			switch (this) {
				case EQUAL: return a == b;
				case NOT_EQUAL: return a != b;
				case GREATER: return a > b;
				case GREATER_OR_EQUAL: return a >= b;
				case LESS: return a < b;
				default: return a <= b;
			}
		}
	}
}
