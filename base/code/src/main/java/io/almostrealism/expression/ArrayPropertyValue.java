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

package io.almostrealism.expression;

import io.almostrealism.code.ExpressionAssignment;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.scope.ArrayVariable;

import java.util.OptionalLong;

/**
 * A non-negative integer property of an {@link ArrayVariable} that the runtime supplies
 * alongside the array itself, such as its {@link SizeValue size} or its {@link OffsetValue offset}.
 *
 * <p>The referent of the expression is the array it describes, available through
 * {@link #getArray()}, so a backend that does not render source can resolve the value by
 * type rather than by the name a renderer would give it. The value is never negative and
 * cannot be assigned, since it is provided by the runtime.</p>
 */
public abstract class ArrayPropertyValue extends StaticReference<Integer> {

	/**
	 * Constructs a property expression for the given array variable.
	 *
	 * @param expression the rendered name of the property, or {@code null} when the
	 *                   subclass renders it through {@link #getExpression}
	 * @param referent   the array variable the property belongs to
	 */
	protected ArrayPropertyValue(String expression, ArrayVariable<?> referent) {
		super(Integer.class, expression, referent);
	}

	/**
	 * Returns the array variable this property belongs to.
	 *
	 * @return the array variable
	 */
	public ArrayVariable<?> getArray() {
		return (ArrayVariable<?>) getReferent();
	}

	@Override
	protected OptionalLong computeLowerBound(KernelStructureContext context) {
		return OptionalLong.of(0);
	}

	@Override
	public ExpressionAssignment<Integer> assign(Expression exp) {
		throw new UnsupportedOperationException();
	}
}
