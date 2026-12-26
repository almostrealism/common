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

import io.almostrealism.scope.ArrayVariable;

/**
 * An expression that yields the runtime offset of an {@link ArrayVariable} within the memory
 * it is bound to, the counterpart of {@link SizeValue} for the array's position.
 *
 * <p>Rendered source names the offset {@code <array name>Offset}, the parameter the C-family
 * backends receive for each array argument. A backend that does not render source resolves
 * the offset through {@link #getArray()} instead of parsing that name.</p>
 */
public class OffsetValue extends ArrayPropertyValue {

	/**
	 * Constructs an offset-value expression for the given array variable.
	 *
	 * @param referent the array variable whose offset this expression represents
	 */
	public OffsetValue(ArrayVariable<?> referent) {
		super(referent.getName() + "Offset", referent);
	}
}
