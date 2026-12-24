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

// TODO(review): getArray/lower bound/assign duplicate SizeValue; consider a shared array-property base type
/**
 * An expression that yields the runtime offset of an {@link ArrayVariable} within the memory
 * it is bound to, the counterpart of {@link SizeValue} for the array's position.
 *
 * <p>Rendered source names the offset {@code <array name>Offset}, the parameter the C-family
 * backends receive for each array argument. A backend that does not render source resolves
 * the offset through {@link #getArray()} instead of parsing that name. Assignment is not
 * supported since the offset is provided by the runtime.</p>
 */
public class OffsetValue extends StaticReference<Integer> {

	/**
	 * Constructs an offset-value expression for the given array variable.
	 *
	 * @param referent the array variable whose offset this expression represents
	 */
	public OffsetValue(ArrayVariable<?> referent) {
		super(Integer.class, referent.getName() + "Offset", referent);
	}

	/**
	 * Returns the array variable whose offset this expression represents.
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
