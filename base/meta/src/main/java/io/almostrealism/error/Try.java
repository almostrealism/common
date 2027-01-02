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

package io.almostrealism.error;

import io.almostrealism.lifecycle.Destroyable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntFunction;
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
 *
 * <p>{@link #runAll(Iterable)} and {@link #runAfterFailure(Throwable, Runnable...)} run a group of
 * independent actions so that one failing action never prevents the rest from running: every
 * action is attempted, and the failures are accumulated onto one {@link Throwable} with
 * {@link Throwable#addSuppressed} instead of the first one discarding the others.</p>
 *
 * <p>{@link #initialize(Destroyable, Consumer)} and {@link #initialize(int, IntFunction, Consumer)}
 * complete objects that hold resources, destroying them if the attempt fails before anything else
 * holds them.</p>
 */
public final class Try {

	/** Not instantiable; the static methods are the entry points. */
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
	 * Runs every action in the given iterable, even when earlier ones fail.
	 *
	 * <p>Every action is attempted, in iteration order; the first unchecked failure
	 * ({@link RuntimeException} or {@link Error}) is rethrown once all have run, with any later
	 * ones attached to it as suppressed. A later failure that is the same instance as the first
	 * (the JVM may throw one preallocated {@link OutOfMemoryError} again) is not attached, since
	 * {@link Throwable#addSuppressed} rejects self-suppression. {@link Error}s are accumulated
	 * too, because an action's {@link AssertionError}, {@link LinkageError} or
	 * {@link OutOfMemoryError} must not skip the actions after it.</p>
	 *
	 * @param actions the actions to run, in iteration order; null is treated as empty
	 * @throws RuntimeException the first failure raised by any action, if it is a {@link RuntimeException}
	 * @throws Error the first failure raised by any action, if it is an {@link Error}
	 */
	public static void runAll(Iterable<? extends Runnable> actions) {
		runAll(actions, new Runnable[0]);
	}

	/**
	 * Runs every action in the given iterable and then each of the further actions, even when
	 * earlier ones fail, accumulating failures as {@link #runAll(Iterable)} does.
	 *
	 * <p>This replaces a {@code try}/{@code finally} around a group of actions followed by one
	 * more: {@code Try.runAll(callbacks, buffer::release)} runs the callbacks and then releases
	 * the buffer, whichever of them throws.</p>
	 *
	 * @param actions the actions to run first, in iteration order; null is treated as empty
	 * @param more    further actions to run after them, in order
	 * @throws RuntimeException the first failure raised by any action, if it is a {@link RuntimeException}
	 * @throws Error the first failure raised by any action, if it is an {@link Error}
	 */
	public static void runAll(Iterable<? extends Runnable> actions, Runnable... more) {
		List<Runnable> all = new ArrayList<>();
		if (actions != null) actions.forEach(all::add);
		all.addAll(Arrays.asList(more));

		Throwable failure = null;

		for (Runnable action : all) {
			try {
				action.run();
			} catch (RuntimeException | Error e) {
				if (failure == null) {
					failure = e;
				} else if (failure != e) {
					failure.addSuppressed(e);
				}
			}
		}

		if (failure instanceof RuntimeException) throw (RuntimeException) failure;
		if (failure instanceof Error) throw (Error) failure;
	}

	/**
	 * Applies {@code action} to every element of {@code targets} that is an instance of
	 * {@code type}, even when applying it to an earlier one fails; other elements, including
	 * {@code null}, are ignored. Failures are accumulated as by {@link #runAll(Iterable)}.
	 *
	 * <p>This is the single implementation of the group forms of optional capabilities, such as
	 * destroying every {@code Destroyable} of a group or releasing what every {@code Memoizing}
	 * element memoized, which differ only in the capability tested and the method applied.</p>
	 *
	 * @param targets the elements to apply the action to; null is treated as empty
	 * @param type    the capability an element must have for the action to apply
	 * @param action  the action to apply to each element that has it
	 * @param <C>     the capability type
	 * @return the number of elements the action was applied to
	 * @throws RuntimeException the first failure raised by the action, if it is a {@link RuntimeException}
	 * @throws Error the first failure raised by the action, if it is an {@link Error}
	 */
	public static <C> int runForEach(Iterable<?> targets, Class<C> type, Consumer<? super C> action) {
		if (targets == null) return 0;

		List<Runnable> actions = new ArrayList<>();

		for (Object target : targets) {
			if (type.isInstance(target)) {
				C element = type.cast(target);
				actions.add(() -> action.accept(element));
			}
		}

		runAll(actions);
		return actions.size();
	}

	/**
	 * Runs the given actions after an operation has failed, and returns that failure for the
	 * caller to rethrow, so a failing action can never replace the reason the operation failed.
	 *
	 * <p>Every action is attempted, as by {@link #runAll(Iterable)}. A failure of the actions is
	 * attached to {@code failure} as suppressed, unless it is that very same instance, which
	 * {@link Throwable#addSuppressed} would reject. A constructor or factory that must free what
	 * it allocated before failing writes the following, rethrowing {@code e} itself so a
	 * multi-catch keeps its precise rethrow types:</p>
	 * <pre>{@code
	 * try {
	 *     load();
	 * } catch (RuntimeException | Error e) {
	 *     Try.runAfterFailure(e, resource::destroy);
	 *     throw e;
	 * }
	 * }</pre>
	 *
	 * @param failure the failure of the operation, which is what the caller rethrows
	 * @param actions the actions to run, in order
	 * @param <T>     the type of the failure
	 * @return {@code failure}, carrying any failure of the actions as suppressed
	 */
	public static <T extends Throwable> T runAfterFailure(T failure, Runnable... actions) {
		try {
			runAll(Arrays.asList(actions));
		} catch (RuntimeException | Error e) {
			if (e != failure) failure.addSuppressed(e);
		}

		return failure;
	}

	/**
	 * Completes a newly created object by running {@code initialization} on it, and returns it.
	 * If the initialization fails, nobody will ever hold the incomplete object, so it is destroyed
	 * before the failure propagates; a failure to destroy it is attached as suppressed, as by
	 * {@link #runAfterFailure(Throwable, Runnable...)}.
	 *
	 * @param target         the newly created object
	 * @param initialization completes the object
	 * @param <T>            the type of the object
	 * @return {@code target}, complete
	 */
	public static <T extends Destroyable> T initialize(T target, Consumer<? super T> initialization) {
		initialize(1, index -> target, parts -> initialization.accept(target));
		return target;
	}

	/**
	 * Creates {@code count} parts and hands them, in order, to {@code placement}, which gives
	 * them their owner. Until placement completes nobody holds the parts, so if creating one or
	 * placing them fails, every part created so far is destroyed before the failure propagates;
	 * a failure to destroy one is attached as suppressed, as by
	 * {@link #runAfterFailure(Throwable, Runnable...)}.
	 *
	 * @param count     the number of parts
	 * @param part      creates the part at an index
	 * @param placement places all the parts, in order
	 * @param <T>       the type of the parts
	 */
	public static <T extends Destroyable> void initialize(int count, IntFunction<? extends T> part,
															  Consumer<? super List<T>> placement) {
		List<T> parts = new ArrayList<>();

		try {
			for (int i = 0; i < count; i++) {
				parts.add(part.apply(i));
			}

			placement.accept(parts);
		} catch (RuntimeException | Error e) {
			parts.forEach(created -> runAfterFailure(e, created::destroy));
			throw e;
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
