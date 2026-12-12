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

package io.almostrealism.concurrent;

import io.almostrealism.relation.Evaluable;
import io.almostrealism.streams.LatchSemaphore;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.streams.StreamingEvaluable;

import java.util.concurrent.Executor;

/**
 * Receives the single result that one {@code StreamingEvaluable} request delivers, together with
 * the completion of the work producing its contents, for the requester that issued it.
 *
 * <p>This is how a requester submits an evaluation with arguments as it would submit an operation
 * with {@link Submittable#submit(Semaphore)}: it passes a {@link Delivery} as the request's
 * downstream, takes the result once it has been {@link #awaitValue() delivered}, and chains the
 * {@link #getCompletion() completion} into whatever reads the result next, rather than waiting
 * for the work itself.</p>
 *
 * <p>A dispatch-backed request delivers on the requesting thread as soon as its dispatch has been
 * issued, so the result is normally available when the request returns. A request that can only
 * deliver once its work has finished (for example while output monitoring must read the result)
 * delivers later, with no outstanding completion, and is waited for.</p>
 *
 * <p>Waiting for a late delivery cannot stall on work that only the waiting thread would flush:
 * such a request is delivered from {@link Semaphore#onComplete(Runnable)}, whose callback thread
 * calls {@link Semaphore#waitFor()} on the completion it follows, and a batching backend's
 * completion commits its open command buffer there.</p>
 *
 * <p>A delivery receives one result. A new one is used for every request.</p>
 *
 * @param <T> the type of the delivered result
 */
public class Delivery<T> implements CompletionConsumer<T> {
	/** Issues a request on the thread that makes it, so it returns once its work has been issued. */
	private static final Executor REQUESTING_THREAD = Runnable::run;

	/** Released once the result has been delivered. */
	private final LatchSemaphore delivered = new LatchSemaphore(1);

	/** The delivered result. */
	private T value;

	/** The completion of the work producing the result, or {@code null} if it has finished. */
	private Semaphore completion;

	@Override
	public void accept(T value, Semaphore completion) {
		this.value = value;
		this.completion = completion;
		delivered.countDown();
	}

	/**
	 * Waits until the result has been delivered, and returns it. Its contents are valid only
	 * once the {@link #getCompletion() completion} has fired.
	 *
	 * @return the delivered result
	 */
	public T awaitValue() {
		delivered.waitForUninterruptibly();
		return value;
	}

	/**
	 * Waits until the result has been delivered and the work producing its contents has
	 * completed, and returns it. This is the form of {@link #awaitValue()} for a reader on the
	 * host, which reads the contents rather than chaining on the {@link #getCompletion() completion}.
	 *
	 * @return the delivered result, its contents valid
	 */
	public T awaitCompletedValue() {
		T result = awaitValue();
		if (completion != null) completion.waitFor();
		return result;
	}

	/**
	 * Returns the completion delivered with the result. It is meaningful once
	 * {@link #awaitValue()} has returned.
	 *
	 * @return the completion of the work producing the result, or {@code null} if it has finished
	 */
	public Semaphore getCompletion() { return completion; }

	/**
	 * Evaluates {@code evaluable} into {@code destination} without waiting for the evaluation:
	 * the evaluation is requested on the calling thread, ordered after {@code dependsOn}, and the
	 * delivery is returned once its result has been delivered, which for a dispatch is as soon as
	 * the dispatch has been issued. The delivery's {@link #getCompletion() completion} is what
	 * the next reader of {@code destination} chains on, or waits for where the host reads it.
	 *
	 * <p>The request is made of the evaluable {@link Evaluable#into(Object) bound to the
	 * destination}, which reuses the evaluable's compiled work. That is why this takes the
	 * destination: the destination-bound form is requested, never {@code evaluable} itself.</p>
	 *
	 * <p>Failures are handled as {@link #from(StreamingEvaluable, Semaphore, Object...)}
	 * describes.</p>
	 *
	 * @param evaluable   the evaluation to request
	 * @param destination where the evaluation writes its result
	 * @param dependsOn   completion of the work the evaluation must follow, or {@code null}
	 * @param args        the arguments of the evaluation
	 * @param <T>         the type of the result
	 * @return the delivery of the result, already delivered
	 * @throws RuntimeException the failure of {@code dependsOn}, when the request could only
	 *                          deliver after it and it failed
	 */
	public static <T> Delivery<T> request(Evaluable<T> evaluable, Object destination,
										  Semaphore dependsOn, Object... args) {
		return from(evaluable.into(destination).async(REQUESTING_THREAD), dependsOn, args);
	}

	/**
	 * Requests {@code source}, ordered after {@code dependsOn}, and returns the delivery once its
	 * result has been delivered, which for a dispatch is as soon as the dispatch has been issued.
	 * This is the form for a requester that already holds the streaming evaluation to request.
	 *
	 * <p>A request that delivers late is ordered after {@code dependsOn} on the host; if
	 * {@code dependsOn} fails, its failure is rethrown here instead of the request never being
	 * delivered. A failure of the evaluation itself is the request's to report: a host evaluation
	 * that fails delivers a {@link #getCompletion() completion} that has failed with it, which
	 * reaches whatever is ordered after the result.</p>
	 *
	 * @param source    the streaming evaluation to request
	 * @param dependsOn completion of the work the evaluation must follow, or {@code null}
	 * @param args      the arguments of the evaluation
	 * @param <T>       the type of the result
	 * @return the delivery of the result, already delivered
	 * @throws RuntimeException the failure of {@code dependsOn}, when the request could only
	 *                          deliver after it and it failed
	 */
	public static <T> Delivery<T> from(StreamingEvaluable<T> source, Semaphore dependsOn,
									   Object... args) {
		Delivery<T> delivery = new Delivery<>();
		source.request(args, dependsOn, delivery);
		if (dependsOn != null && !delivery.delivered.isSettled()) {
			dependsOn.onSettled(() -> delivery.failIfFailed(dependsOn));
		}

		delivery.awaitValue();
		return delivery;
	}

	/**
	 * Ends the wait for a late delivery with the failure of {@code dependency}, if it failed.
	 *
	 * <p>A request that can only deliver once its work has finished starts that work from
	 * {@link Semaphore#onComplete(Runnable)} on its dependency, which does not run after the
	 * dependency fails. Nothing would then be delivered, and {@link #awaitValue()} would wait
	 * forever; recording the dependency's failure here makes it rethrow that failure instead.
	 * A dependency that completed normally leaves the delivery to the request.</p>
	 *
	 * @param dependency the settled completion the request was ordered after
	 */
	private void failIfFailed(Semaphore dependency) {
		try {
			dependency.waitFor();
		} catch (RuntimeException | Error e) {
			delivered.fail(e);
			delivered.countDown();
		}
	}
}
