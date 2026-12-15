/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.dsl;

/**
 * Exception thrown during PDSL parsing or interpretation.
 */
public class PdslParseException extends RuntimeException {

	/** One-based source line of the offending token, or {@code 0} when no position is known. */
	private final int line;

	/** One-based source column of the offending token, or {@code 0} when no position is known. */
	private final int column;

	/**
	 * Create a parse exception with the given message and no structured position.
	 *
	 * @param message description of the parse error
	 */
	public PdslParseException(String message) {
		this(message, 0, 0);
	}

	/**
	 * Create a parse exception with message and cause and no structured position.
	 *
	 * @param message description of the parse error
	 * @param cause   the underlying cause
	 */
	public PdslParseException(String message, Throwable cause) {
		super(message, cause);
		this.line = 0;
		this.column = 0;
	}

	/**
	 * Create a parse exception carrying the source position of the offending token. The position is
	 * exposed structurally so a trace can mark the error at its source location; the message is left
	 * exactly as the caller composed it (it already carries the position in prose).
	 *
	 * @param message description of the parse error
	 * @param line    one-based source line, or {@code 0} when unknown
	 * @param column  one-based source column, or {@code 0} when unknown
	 */
	public PdslParseException(String message, int line, int column) {
		super(message);
		this.line = line;
		this.column = column;
	}

	/** One-based source line of the offending token, or {@code 0} when no position is known. */
	public int getLine() { return line; }

	/** One-based source column of the offending token, or {@code 0} when no position is known. */
	public int getColumn() { return column; }

	/** Whether this exception carries a structured source position (a non-zero line). */
	public boolean hasPosition() { return line > 0; }
}
