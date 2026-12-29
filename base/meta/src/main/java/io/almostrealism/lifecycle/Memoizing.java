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

package io.almostrealism.lifecycle;

import io.almostrealism.error.Try;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * An object that memoizes: it keeps the results of work it has already done so that later
 * requests can skip that work, and it can be asked to let those results go.
 *
 * <p>This is a weaker relative of {@link Destroyable}. Destroying an object ends its useful
 * life; releasing what it memoized does not. After {@link #releaseMemoized()} the object behaves
 * exactly as it did before, except that the next request that needs one of the released results
 * computes it again. Memoization is therefore purely an optimization the object makes on its own
 * behalf, and the release is how a holder that knows the object will not be asked again soon (or
 * at all) reclaims what that optimization costs, without taking on responsibility for ending the
 * object's life.</p>
 *
 * <p>The idea is independent of what is being remembered or why it is expensive. A parser can
 * memoize the syntax trees of the sources it has seen, a resolver the addresses it has looked up,
 * a renderer the glyphs it has rasterized, and a compiled operation the constant arguments it
 * evaluated once. In each case what is memoized is owned by the object that computed it, nothing
 * the object handed to a caller is part of it, and releasing it never invalidates anything a
 * caller holds.</p>
 *
 * <p>An object that memoizes nothing itself but does its work through others that may, such as a
 * wrapper, is {@link Memoizing} too: whoever holds the wrapper has no other way to reach them, so
 * its release is the release of each of them.</p>
 *
 * <p>Whether to memoize at all is the implementation's decision, so the capability is
 * discovered at run time: a holder of an object of some broader type that may or may not
 * memoize calls {@link #releaseMemoized(Object)}, which does nothing for an object that does
 * not.</p>
 *
 * @see Destroyable
 */
public interface Memoizing {
	/**
	 * Releases everything this object kept only so that later requests could skip work. This
	 * object remains fully usable: a later request computes again whatever it needs. Nothing
	 * this object returned to a caller is released.
	 *
	 * <p>This may be called while another request to this object is in progress, on any thread.
	 * An implementation must keep every result that request is reading until it has finished,
	 * and should make repeated calls harmless.</p>
	 */
	void releaseMemoized();

	/**
	 * Releases what the given object has memoized if it is {@link Memoizing}, and does nothing
	 * otherwise.
	 *
	 * @param target the object whose memoized results to release, which may be {@code null}
	 * @param <T>    the type of the object
	 * @return {@code target}
	 */
	static <T> T releaseMemoized(T target) {
		if (target instanceof Memoizing) {
			((Memoizing) target).releaseMemoized();
		}

		return target;
	}

	/**
	 * Releases what every {@link Memoizing} element of the given iterable has memoized, and
	 * ignores the other elements.
	 *
	 * <p>Every element is released even when releasing an earlier one fails. Failures are
	 * aggregated as by {@link Try#runAll(Iterable)}, exactly as {@link Destroyable#destroy(Iterable)}
	 * does for a group of objects to destroy.</p>
	 *
	 * @param targets the objects whose memoized results to release, any of which may be
	 *                {@code null}; a {@code null} iterable is treated as empty
	 * @param <T>     the element type
	 * @return the number of elements that were released
	 */
	static <T> int releaseMemoized(Iterable<T> targets) {
		if (targets == null) return 0;

		List<Runnable> releases = new ArrayList<>();

		for (T target : targets) {
			if (target instanceof Memoizing) {
				releases.add(((Memoizing) target)::releaseMemoized);
			}
		}

		Try.runAll(releases);
		return releases.size();
	}

	/**
	 * Makes a single request of an object and then releases what the object has memoized, whether
	 * or not the request succeeds. This is for a caller that will not ask again, for whom
	 * anything the object kept for a later request would only occupy memory.
	 *
	 * <p>The failure of the request is always the one thrown; a failure of the release is attached
	 * to it as suppressed (see {@link Try#runAfterFailure(Throwable, Runnable...)}). A release
	 * that fails after the request succeeded is thrown itself.</p>
	 *
	 * @param target  the object to make the request of, which need not be {@link Memoizing}
	 * @param request the request, whose result must not depend on what is released
	 * @param <T>     the type of the object
	 * @param <R>     the type of the result
	 * @return the result of the request
	 * @see Destroyable#runOnce(Runnable)
	 */
	static <T, R> R applyOnce(T target, Function<? super T, ? extends R> request) {
		R result;

		try {
			result = request.apply(target);
		} catch (RuntimeException | Error e) {
			Try.runAfterFailure(e, () -> releaseMemoized(target));
			throw e;
		}

		releaseMemoized(target);
		return result;
	}
}
