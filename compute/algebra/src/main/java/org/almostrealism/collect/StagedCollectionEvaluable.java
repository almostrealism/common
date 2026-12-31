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

package org.almostrealism.collect;

import io.almostrealism.concurrent.CompletionConsumer;
import io.almostrealism.concurrent.Submittable;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Memoizing;
import io.almostrealism.relation.CompositeEvaluable;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.streams.Semaphore;
import io.almostrealism.streams.StreamingEvaluable;
import io.almostrealism.streams.StreamingEvaluableBase;

import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * An {@link Evaluable} whose result is a fixed {@link PackedCollection} written by a compiled
 * sequence of stages, such as the {@link Runnable} of an {@code OperationList} that keeps its
 * stages as separate dispatches because a later stage reads buffers an earlier stage writes.
 *
 * <p>Evaluating it runs the stages and returns the output buffer. Evaluating it
 * {@link #into(Object) into} a destination runs the stages and then copies the output buffer into
 * that destination, so the evaluable still honors the destination contract even though its last
 * stage writes a buffer the caller cannot redirect. The destination-bound form is asynchronous:
 * its {@link Evaluable#async(Executor) streaming form} {@link Submittable#submit(Semaphore)
 * submits} the stages and the copy, ordered after the request's dependency, and delivers the
 * destination together with the completion of that work to a {@link CompletionConsumer}, rather
 * than running the stages on the requesting thread before delivering. The submission itself is
 * issued on the requesting thread, before the request returns, so that {@link #destroy()} called
 * after a request always awaits that request's work; only the delivery is left to the executor.</p>
 *
 * <p>The stages and the output buffer belong to the caller, which releases them; this evaluable
 * releases only the copy it compiles, in {@link #destroy()}. The copy is compiled once per
 * destination and reused while the destination is unchanged.</p>
 */
public class StagedCollectionEvaluable implements Evaluable<PackedCollection>, CollectionFeatures, Destroyable, Memoizing {
	/**
	 * The compiled stages, the last of which writes {@link #output}, held as their own
	 * {@link Submittable} so that every run of them is submitted through it. A compiled
	 * {@code OperationList} is its own submission, which issues its members without waiting for
	 * them; it is never reduced to {@link Runnable#run()}, which waits for every stage.
	 */
	private final Submittable stages;

	/** The buffer the last stage writes. */
	private final PackedCollection output;

	/** Compiled copy of {@link #output} into {@link #copyTarget}; built on first use. */
	private Runnable copy;

	/** The destination {@link #copy} was compiled for. */
	private PackedCollection copyTarget;

	/**
	 * Completion of the last {@link #copy} submission. It serves two purposes: it is awaited before
	 * {@link #copy} is destroyed so that its working memory is not released while an asynchronous
	 * submission of it is still in flight, and it is folded into the next submission's dependency so
	 * that the next run of the stages does not overwrite {@link #output} until the prior copy has
	 * finished reading it. {@code null} once that submission has been awaited or none is outstanding.
	 */
	private Semaphore copyPending;

	/**
	 * Creates an evaluable over compiled stages whose last stage writes {@code output}.
	 *
	 * <p>The stages are resolved to their {@link Submittable} form once, here, by
	 * {@link Submittable#of(Runnable)}: stages that are {@link Submittable}, such as the runner of a
	 * compiled {@code OperationList}, are kept as they are and submitted directly.</p>
	 *
	 * @param stages the compiled stages, run in order on every evaluation
	 * @param output the buffer the last stage writes, returned by {@link #evaluate(Object...)}
	 */
	public StagedCollectionEvaluable(Runnable stages, PackedCollection output) {
		this.stages = Submittable.of(stages);
		this.output = output;
	}

	/**
	 * Runs the stages and returns the output buffer they write.
	 *
	 * <p>Like {@link #submit(PackedCollection, Semaphore)}, this is serialized by {@code synchronized}
	 * and awaits the prior copy before running the stages: the stages overwrite the shared
	 * {@link #output} buffer, so a direct evaluation must not run them while a previous asynchronous
	 * copy is still reading that buffer.</p>
	 *
	 * @param args ignored; the stages read only the buffers they were compiled against
	 * @return the output buffer
	 */
	@Override
	public synchronized PackedCollection evaluate(Object... args) {
		awaitCopyPending();
		Semaphore written = stages.submit(null);
		if (written != null) written.waitFor();
		return output;
	}

	/**
	 * Returns the evaluation of the stages followed by a copy of the output buffer into
	 * {@code destination}. Its streaming form submits that work without waiting for it.
	 * Releasing it {@link #releaseMemoized() releases} this evaluable, whose stages and copy it runs.
	 *
	 * @param destination the {@link PackedCollection} to copy the output buffer into
	 * @return the destination-bound evaluable
	 */
	@Override
	public Evaluable<PackedCollection> into(Object destination) {
		PackedCollection target = (PackedCollection) destination;

		return new CompositeEvaluable<>(args -> {
			Semaphore written = submit(target, null);
			if (written != null) written.waitFor();
			return target;
		}, this) {
			@Override
			public StreamingEvaluable<PackedCollection> async(Executor executor) {
				return new StreamingEvaluableBase<>() {
					/**
					 * Submits the stages and the copy on the requesting thread, so the submission is
					 * recorded before this returns and a later
					 * {@link StagedCollectionEvaluable#destroy()} awaits it, and hands
					 * only the delivery of the destination and its completion to the executor.
					 */
					@Override
					public void request(Object[] args, Semaphore dependsOn) {
						CompletionConsumer<PackedCollection> downstream = CompletionConsumer.of(getDownstream());
						Semaphore written = submit(target, dependsOn);
						executor.execute(() -> downstream.accept(target, written));
					}

					@Override
					public boolean isDispatchBacked() { return true; }
				};
			}
		};
	}

	/**
	 * Submits the stages and then the copy of the output buffer into {@code target}, ordered
	 * after {@code dependsOn}, without waiting for either.
	 *
	 * <p>The stages write the shared {@link #output} buffer and the copy reads it, so consecutive
	 * submissions (the renderer reuses a single evaluable tick after tick) must not let one run of
	 * the stages overwrite {@code output} while the prior copy is still reading it. The host
	 * issuance is serialized by {@code synchronized}; the device ordering is enforced by folding
	 * the prior submission's completion into this one's dependency, so the stages run only after
	 * both {@code dependsOn} and the previous copy have completed. The returned completion is
	 * therefore ordered after every prior submission, which is also what lets {@link #destroy()}
	 * await only the latest one.</p>
	 *
	 * <p>The stages and the copy are submitted as one {@link Submittable#chain(List, Semaphore)
	 * chain}, so if the copy fails to submit after the stages have been, the stages are waited for
	 * before the failure propagates and are never left running untracked against buffers the
	 * caller may release on seeing the failure.</p>
	 *
	 * @param target    the destination of the copy
	 * @param dependsOn completion of the work the stages must follow, or {@code null}
	 * @return the completion of the copy, or {@code null} if it has already finished
	 */
	public synchronized Semaphore submit(PackedCollection target, Semaphore dependsOn) {
		if (copy == null || copyTarget != target) {
			awaitCopyPending();
			Destroyable.destroy(copy);
			copyTarget = target;
			copy = a(traverseEach(cp(target)), cp(output)).get();
		}

		Semaphore ready = Semaphore.all(Arrays.asList(dependsOn, copyPending));
		copyPending = Submittable.chain(List.of(stages, Submittable.of(copy)), ready);
		return copyPending;
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Applies to the stages and to the compiled copy, even when releasing the stages fails.
	 * Neither is destroyed, and the output buffer, which holds a result, is left alone.</p>
	 */
	@Override
	public synchronized void releaseMemoized() {
		Memoizing.releaseMemoized(Arrays.asList(stages, copy));
	}

	/** Releases the compiled copy; the stages and the output buffer belong to the caller. */
	@Override
	public synchronized void destroy() {
		awaitCopyPending();
		Destroyable.destroy(copy);
		copy = null;
		copyTarget = null;
	}

	/**
	 * Waits for the last {@link #copy} submission, if one may still be running, and clears it. This is
	 * a true host boundary, awaited before the output buffer is overwritten by a direct
	 * {@link #evaluate(Object...)} and before {@link #copy} is destroyed or recompiled: in both cases
	 * the device must be done reading the output buffer (and, when destroying, writing the old target
	 * through the copy) first, so that neither the output buffer is torn under an in-flight copy nor
	 * the copy's working memory released while a submission of it is still in flight.
	 */
	private void awaitCopyPending() {
		Semaphore pending = copyPending;
		copyPending = null;
		if (pending != null) pending.waitForUninterruptibly();
	}
}
