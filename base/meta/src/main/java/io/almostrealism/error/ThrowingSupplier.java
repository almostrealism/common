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

package io.almostrealism.error;

import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * A {@link Supplier} whose work may throw one declared kind of checked exception.
 *
 * <p>A method that wraps other work in some context (with a resource held, a value bound to the
 * thread, or a lock taken) otherwise has to be written twice, since a {@link Supplier} may throw
 * no checked exception and a {@link Callable} may throw any {@link Exception}. Written once in
 * terms of this type, it throws exactly what the work it is given can throw: {@code E} is inferred
 * to be {@link RuntimeException} for {@code supplier::get} and {@link Exception} for
 * {@code callable::call}.</p>
 *
 * <pre>{@code
 * static <T, E extends Exception> T withLock(Lock lock, ThrowingSupplier<T, E> work) throws E {
 *     lock.lock();
 *
 *     try {
 *         return work.get();
 *     } finally {
 *         lock.unlock();
 *     }
 * }
 * }</pre>
 *
 * @param <T> the type of the result
 * @param <E> the checked exception the work may throw
 */
@FunctionalInterface
public interface ThrowingSupplier<T, E extends Exception> {
	/**
	 * Performs the work.
	 *
	 * @return the result
	 * @throws E if the work fails with it
	 */
	T get() throws E;
}
