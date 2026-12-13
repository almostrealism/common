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

// TODO(review): io.almostrealism.lang is also an ar-code package with its own package-info; consider a package ar-meta owns alone.
package io.almostrealism.lang;

import java.util.function.Supplier;

/**
 * Runs a step on behalf of a named operation, so that a rejection the step reports names the
 * operation that asked for it.
 *
 * <p>A general-purpose check, such as whether two shapes can be joined along an axis, does not know
 * which operation invoked it, and should not have to accept an operation name only to put it in its
 * error message. The check describes the problem in its own terms, and the caller attributes it:</p>
 *
 * <pre>{@code
 * TraversalPolicy joined = Try.forOperation("prepend()", () -> input.concat(axis, other));
 * }</pre>
 *
 * <p>A rejection the step reports is rethrown as an exception of the same kind whose message is the
 * operation name followed by the original message, with the original as its cause:</p>
 * <ul>
 *   <li>{@link IllegalArgumentException} — an argument the step cannot accept;</li>
 *   <li>{@link IllegalStateException} — a state in which the step cannot run.</li>
 * </ul>
 * <p>Every other exception propagates unchanged, since it does not describe a rejection the
 * caller's operation is responsible for.</p>
 */
public final class Try {

	/** Not instantiable; {@link #forOperation} is the entry point. */
	private Try() { }

	/**
	 * Runs {@code step} on behalf of {@code operation} and returns its result, prefixing the message
	 * of any rejection it reports with the name of the operation.
	 *
	 * @param operation the operation the step is performed for, such as {@code "concat_input()"}
	 * @param step      the step to run
	 * @param <T>       the type of the step's result
	 * @return the result of the step
	 * @throws IllegalArgumentException if the step rejects an argument; the message names
	 *                                  {@code operation}
	 * @throws IllegalStateException    if the step rejects the state it runs in; the message names
	 *                                  {@code operation}
	 */
	public static <T> T forOperation(String operation, Supplier<T> step) {
		try {
			return step.get();
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException(describe(operation, e), e);
		} catch (IllegalStateException e) {
			throw new IllegalStateException(describe(operation, e), e);
		}
	}

	/**
	 * Returns the message of {@code rejection} attributed to {@code operation}.
	 *
	 * @param operation the operation the rejected step was performed for
	 * @param rejection the rejection the step reported
	 * @return the operation name followed by the rejection's message, or the operation name alone
	 *         when the rejection carries no message
	 */
	private static String describe(String operation, RuntimeException rejection) {
		if (rejection.getMessage() == null) return operation;
		return operation + " " + rejection.getMessage();
	}
}
