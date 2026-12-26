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

/**
 * Thrown when the pure-Java backend is delivered a {@link io.almostrealism.scope.Scope} containing a
 * construct it does not interpret. The backend never substitutes a default value for something it
 * cannot execute: the scope is refused when it is delivered, before anything runs, and this
 * exception names the construct so that support for it can be planned from evidence.
 *
 * <p>{@link #getConstruct()} is a short, stable name for the kind of construct (a class name such
 * as {@code LaneSum}, or a description such as {@code StaticReference 'x'}), suitable for grouping
 * failures by feature; the message adds where it was found.</p>
 *
 * @see JavaComputeContext
 */
public class UnsupportedConstructException extends UnsupportedOperationException {
	/** The name of the construct that could not be interpreted. */
	private final String construct;

	/**
	 * Creates an exception for a construct the backend does not interpret.
	 *
	 * @param construct the short name of the construct, used to group failures by feature
	 * @param detail    where and how the construct was found
	 */
	public UnsupportedConstructException(String construct, String detail) {
		super("The Java backend does not support " + construct + (detail == null ? "" : ": " + detail));
		this.construct = construct;
	}

	/**
	 * Returns the short name of the construct that could not be interpreted.
	 *
	 * @return the construct name
	 */
	public String getConstruct() { return construct; }
}
