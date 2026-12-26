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

/**
 * An object that keeps the results of work it has already done so that later requests can
 * skip that work, and that can be asked to let those results go.
 *
 * <p>This is a weaker relative of {@link Destroyable}. Destroying an object ends its useful
 * life; releasing what a memoizing object kept does not. After {@link #releaseCachedValues()}
 * the object behaves exactly as it did before, except that the next request that needs one of
 * the released results computes it again. Memoization is therefore purely an optimization the
 * object makes on its own behalf, and the release is how a holder that knows the object will
 * not be asked again soon (or at all) reclaims what that optimization costs, without taking on
 * responsibility for ending the object's life.</p>
 *
 * <p>The idea is independent of what is being remembered or why it is expensive. A parser can
 * keep the syntax trees of the sources it has seen, a resolver the addresses it has looked up,
 * a renderer the glyphs it has rasterized, and a compiled operation the values of constant
 * arguments it evaluated once. In each case the cached results are owned by the object that
 * computed them, nothing it handed to a caller is a cached result, and releasing them never
 * invalidates anything a caller holds.</p>
 *
 * <p>Whether to memoize at all is the implementation's decision, so the capability is
 * discovered at run time: a holder of an object of some broader type that may or may not
 * memoize calls {@link #release(Object)}, which does nothing for an object that does not.</p>
 *
 * @see Destroyable
 */
public interface Memoizing {
	/**
	 * Releases the results this object kept only so that later requests could skip work. This
	 * object remains fully usable: a later request computes again whatever it needs. Nothing
	 * this object returned to a caller is released.
	 *
	 * <p>This may be called while another request to this object is in progress, on any thread.
	 * An implementation must keep every result that request is reading until it has finished,
	 * and should make repeated calls harmless.</p>
	 */
	void releaseCachedValues();

	/**
	 * Releases the cached results of the given object if it is {@link Memoizing}, and does
	 * nothing otherwise.
	 *
	 * @param target the object whose cached results to release, which may be {@code null}
	 * @param <T>    the type of the object
	 * @return {@code target}
	 */
	static <T> T release(T target) {
		if (target instanceof Memoizing) {
			((Memoizing) target).releaseCachedValues();
		}

		return target;
	}
}
