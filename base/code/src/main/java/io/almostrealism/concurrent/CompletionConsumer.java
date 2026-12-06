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

package io.almostrealism.concurrent;

import io.almostrealism.streams.Semaphore;

import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A {@link Consumer} that can additionally receive the {@link Semaphore} for the completion
 * of the work that produced the value it accepts.
 *
 * <p>A producer that dispatches work asynchronously (a kernel whose result buffer is known as
 * soon as the dispatch is issued, but whose contents arrive only when the device completes)
 * can deliver {@code (value, completion)} to a {@link CompletionConsumer} without blocking the
 * host for the completion first. The consumer takes responsibility for ordering: it must not
 * read the value's contents until {@code completion} has fired, but it may chain the
 * {@link Semaphore} into downstream work (for example, merging it into a dependent dispatch's
 * {@code dependsOn} via {@link OperationSemaphore#all(io.almostrealism.profile.OperationMetadata, java.util.List)})
 * so the ordering is enforced by the device rather than by a host wait.</p>
 *
 * <p>Delivery through the plain {@link Consumer#accept(Object)} contract implies the value is
 * already complete: the default implementation forwards to {@link #accept(Object, Semaphore)}
 * with a {@code null} completion, which every consumer must treat as "no outstanding work".</p>
 *
 * @param <T> the type of value consumed
 *
 * @author  Michael Murray
 */
@FunctionalInterface
public interface CompletionConsumer<T> extends Consumer<T> {
	/**
	 * Accepts a value along with the {@link Semaphore} that fires when the work producing
	 * the value's contents has completed.
	 *
	 * @param value      the produced value (its contents are valid only after {@code completion})
	 * @param completion the completion of the work that produced the value, or {@code null}
	 *                   when the value is already complete
	 */
	void accept(T value, Semaphore completion);

	@Override
	default void accept(T value) { accept(value, null); }

	/**
	 * Offers this consumer ownership of the storage behind the value about to be delivered.
	 *
	 * <p>A producer calls this, before {@link #accept(Object, Semaphore)}, only when that storage
	 * was allocated for this one delivery and nothing else refers to it &mdash; a computation
	 * requested without a destination allocates its result that way. A consumer that reads the
	 * value only transiently (the argument of a single dispatch, the source of a single copy)
	 * may take responsibility for running {@code release} once it has finished with the value,
	 * so the storage is freed deterministically instead of whenever the garbage collector
	 * reclaims it. The default declines, leaving the storage to whatever else manages it, which
	 * is correct for any consumer that may keep the value.</p>
	 *
	 * @param release frees the storage; run at most once, and only after the completion
	 *                delivered with the value, and every use of the value, has finished
	 */
	default void adopt(Runnable release) { }

	/**
	 * Returns a {@link CompletionConsumer} that applies {@code before} to each value it accepts
	 * and delivers the result to this consumer, passing the completion along untouched &mdash;
	 * the analog of {@link java.util.function.Function#compose(Function)} for a consumer that
	 * carries completions. Because the value arrives while its contents may still be
	 * outstanding, {@code before} must not depend on them (re-viewing a memory handle is fine;
	 * reading it is not). An {@link #adopt(Runnable) offer of ownership} is passed on to this
	 * consumer, since the transformed value is a view of the same storage.
	 *
	 * @param before the transformation to apply to each accepted value
	 * @param <S>    the type of value accepted by the returned consumer
	 * @return a consumer delivering transformed values, with their completions, to this one
	 */
	default <S> CompletionConsumer<S> compose(Function<? super S, ? extends T> before) {
		CompletionConsumer<T> next = this;

		return new CompletionConsumer<>() {
			@Override
			public void accept(S value, Semaphore completion) {
				next.accept(before.apply(value), completion);
			}

			@Override
			public void adopt(Runnable release) {
				next.adopt(release);
			}
		};
	}
}
