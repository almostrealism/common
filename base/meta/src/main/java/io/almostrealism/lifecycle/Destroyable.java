/*
 * Copyright 2025 Michael Murray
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

package io.almostrealism.lifecycle;

import io.almostrealism.error.Try;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntFunction;

/**
 * A lifecycle interface for objects that require explicit cleanup of resources.
 *
 * <p>This interface extends {@link AutoCloseable} to provide resource cleanup semantics
 * compatible with try-with-resources statements, while offering a more semantically
 * meaningful {@link #destroy()} method name for resource deallocation.</p>
 *
 * <h2>Purpose</h2>
 * <p>{@code Destroyable} is designed for objects that manage:</p>
 * <ul>
 *   <li><strong>Native Resources:</strong> GPU memory, OpenCL buffers, native handles</li>
 *   <li><strong>Hardware Acceleration:</strong> Compiled kernels, device contexts</li>
 *   <li><strong>Off-Heap Memory:</strong> Direct buffers, memory-mapped files</li>
 *   <li><strong>External Connections:</strong> Device handles, system resources</li>
 * </ul>
 *
 * <h2>Relationship with AutoCloseable</h2>
 * <p>The {@link #close()} method delegates to {@link #destroy()}, allowing instances
 * to be used in try-with-resources statements while providing a more descriptive
 * method name for manual cleanup:</p>
 * <pre>{@code
 * // Try-with-resources (calls close(), which calls destroy())
 * try (MyDestroyableResource resource = new MyDestroyableResource()) {
 *     resource.doWork();
 * } // destroy() called automatically
 *
 * // Manual cleanup (more explicit)
 * MyDestroyableResource resource = new MyDestroyableResource();
 * try {
 *     resource.doWork();
 * } finally {
 *     resource.destroy();
 * }
 * }</pre>
 *
 * <h2>Default Implementation</h2>
 * <p>The default {@link #destroy()} implementation releases the object's {@link Owned}
 * fields and does nothing else, so for a class without owned fields it is a no-op. The
 * contract is that <strong>every override of {@code destroy()} calls the {@code destroy()} it
 * overrides</strong> — {@code super.destroy()} when a superclass declares one, or
 * {@code Destroyable.super.destroy()} (through whichever interface supplies it) when the class
 * implements the interface directly — so the call chain always reaches this default and the
 * owned fields of every class in the hierarchy are released. A class whose only cleanup is
 * releasing what it created declares those fields {@link Owned} and needs no
 * {@code destroy()} of its own.</p>
 *
 * <h2>Static Helper Method</h2>
 * <p>The {@link #destroy(Object)} static method provides a convenient way to
 * conditionally destroy objects that may or may not implement {@code Destroyable}:</p>
 * <pre>{@code
 * // Safe cleanup regardless of type
 * Object resource = getResource();
 * Destroyable.destroy(resource);  // Only destroys if it's Destroyable
 * }</pre>
 *
 * <h2>Usage Examples</h2>
 *
 * <p><strong>Basic implementation:</strong></p>
 * <pre>{@code
 * public class GPUBuffer implements Destroyable {
 *     @Owned private PackedCollection staging;   // released by the default destroy()
 * }
 * }</pre>
 *
 * <p><strong>Implementation with further cleanup:</strong></p>
 * <pre>{@code
 * public class KernelRunner implements Destroyable {
 *     @Owned private PackedCollection workspace;
 *     private CLKernel kernel;
 *
 *     @Override
 *     public void destroy() {
 *         if (kernel != null) {
 *             kernel.release();
 *             kernel = null;
 *         }
 *
 *         Destroyable.super.destroy();
 *     }
 * }
 * }</pre>
 *
 * <p><strong>Try-with-resources usage:</strong></p>
 * <pre>{@code
 * try (GPUBuffer buffer = new GPUBuffer(size)) {
 *     buffer.write(data);
 *     kernel.execute(buffer);
 * } // buffer.destroy() called automatically
 * }</pre>
 *
 * <p><strong>Conditional destruction:</strong></p>
 * <pre>{@code
 * List<Object> resources = Arrays.asList(buffer1, object2, buffer3);
 * resources.forEach(Destroyable::destroy);  // Only destroys Destroyable objects
 * }</pre>
 *
 * @see AutoCloseable
 * @see Lifecycle
 */
public interface Destroyable extends AutoCloseable {
	/**
	 * Releases resources associated with this object.
	 *
	 * <p>Implementations should release all external resources such as native memory,
	 * GPU buffers, device handles, or file descriptors. This method should be
	 * idempotent - calling it multiple times should be safe and have no effect
	 * after the first call.</p>
	 *
	 * <p>The default implementation destroys the value of every {@link Owned} field of this
	 * object, in the order {@link Owned} defines, clears those fields, and does nothing else; for
	 * a class that declares no owned fields it does nothing at all. An override with further
	 * cleanup must call the {@code destroy()} it overrides ({@code super.destroy()}, or
	 * {@code Destroyable.super.destroy()} when the class implements this interface directly),
	 * so that this default always runs. That call is not checked: an override anywhere in the
	 * hierarchy that does not make it leaves the owned fields of every class unreleased, without
	 * any error.</p>
	 *
	 * <p>Each owned field is read and cleared to {@code null} while holding this object's
	 * monitor, and the values are destroyed afterwards with the failure aggregation of
	 * {@link Try#runAll(Iterable)}: every value is attempted, the first failure is rethrown
	 * once all have run, and later failures are attached to it as suppressed. Because the
	 * fields are cleared first, destroying the object twice releases nothing further, and a
	 * {@code null} field is skipped. Fields that are not annotated are never touched, which is
	 * what keeps borrowed values (see {@link Owned}) alive. The owned fields of a class are
	 * found by reflection once and cached, so this costs a read and a write per owned field.</p>
	 *
	 * <p><strong>Implementation Guidelines:</strong></p>
	 * <ul>
	 *   <li>Always call the overridden {@code destroy()}</li>
	 *   <li>Make this method idempotent (safe to call multiple times)</li>
	 *   <li>Declare what the object creates and owns with {@link Owned} rather than
	 *       releasing it by hand, and never release a value a caller supplied</li>
	 *   <li>Set resource references to null after cleanup</li>
	 *   <li>Handle cleanup failures gracefully</li>
	 *   <li>Don't throw checked exceptions (use runtime exceptions if needed)</li>
	 * </ul>
	 *
	 * @throws IllegalStateException if an {@link Owned} field of this class is static, final,
	 *                               or neither {@link Destroyable} nor {@link Iterable}
	 */
	default void destroy() {
		OwnedFields.of(getClass()).release(this);
	}

	/**
	 * Closes this resource by delegating to {@link #destroy()}.
	 *
	 * <p>This method enables {@code Destroyable} instances to be used in
	 * try-with-resources statements. It simply calls {@link #destroy()},
	 * allowing the more semantically meaningful method name to be used
	 * for manual cleanup.</p>
	 *
	 * <p>Note: Unlike {@link AutoCloseable#close()}, this method does not
	 * throw checked exceptions.</p>
	 */
	@Override
	default void close() { destroy(); }

	/**
	 * Conditionally destroys an object if it implements {@link Destroyable}.
	 *
	 * <p>This static helper method provides a safe way to destroy objects that
	 * may or may not implement the {@code Destroyable} interface. If the object
	 * is {@code Destroyable}, its {@link #destroy()} method is called. Otherwise,
	 * the object is simply returned unchanged.</p>
	 *
	 * <p>This pattern is useful when working with collections of mixed types or
	 * when the destroyability of an object is determined at runtime:</p>
	 * <pre>{@code
	 * // Clean up a list that may contain both Destroyable and non-Destroyable objects
	 * resources.forEach(Destroyable::destroy);
	 * }</pre>
	 *
	 * @param <T> The type of the object
	 * @param target The object to conditionally destroy
	 * @return The same object that was passed in (for chaining)
	 */
	static <T> T destroy(T target) {
		if (target instanceof Destroyable) {
			((Destroyable) target).destroy();
		}

		return target;
	}

	/**
	 * Runs a one-shot operation and then destroys it if it is {@link Destroyable}, whether or
	 * not running it succeeds.
	 *
	 * <p>Failures are aggregated as by {@link Try#runAll(Iterable)}: if both running and
	 * destroying fail, the run failure is rethrown with the destroy failure attached as
	 * suppressed, so the reason the operation failed is never replaced by a cleanup failure.</p>
	 *
	 * <p>A compiled operation that is run exactly once — initializing a weight, for example —
	 * otherwise keeps its argument and native resources until it is garbage collected:</p>
	 * <pre>{@code
	 * Destroyable.runOnce(a(cp(weight.each()), values.each()).get());
	 * }</pre>
	 *
	 * @param operation the operation to run and then destroy
	 */
	static void runOnce(Runnable operation) {
		Try.runAll(List.of(operation), () -> destroy(operation));
	}

	/**
	 * Completes a newly created object by running {@code initialization} on it, and returns it.
	 * If the initialization fails, nobody will ever hold the incomplete object, so it is destroyed
	 * before the failure propagates; a failure to destroy it is attached as suppressed, as by
	 * {@link Try#runAfterFailure(Throwable, Runnable...)}.
	 *
	 * @param target         the newly created object
	 * @param initialization completes the object
	 * @param <T>            the type of the object
	 * @return {@code target}, complete
	 */
	static <T extends Destroyable> T initialize(T target, Consumer<? super T> initialization) {
		initialize(1, index -> target, parts -> initialization.accept(target));
		return target;
	}

	/**
	 * Creates {@code count} parts and hands them, in order, to {@code placement}, which gives
	 * them their owner. Until placement completes nobody holds the parts, so if creating one or
	 * placing them fails, every part created so far is destroyed before the failure propagates;
	 * a failure to destroy one is attached as suppressed, as by
	 * {@link Try#runAfterFailure(Throwable, Runnable...)}.
	 *
	 * @param count     the number of parts
	 * @param part      creates the part at an index
	 * @param placement places all the parts, in order
	 * @param <T>       the type of the parts
	 */
	static <T extends Destroyable> void initialize(int count, IntFunction<? extends T> part,
												   Consumer<? super List<T>> placement) {
		List<T> parts = new ArrayList<>();

		try {
			for (int i = 0; i < count; i++) {
				parts.add(part.apply(i));
			}

			placement.accept(parts);
		} catch (RuntimeException | Error e) {
			parts.forEach(created -> Try.runAfterFailure(e, created::destroy));
			throw e;
		}
	}

	/**
	 * Destroys all {@link Destroyable} elements in the given iterable.
	 *
	 * @param targets the iterable of objects to destroy
	 * @param <T>     the element type
	 * @return the number of elements that were destroyed
	 */
	static <T> int destroy(Iterable<T> targets) {
		if (targets == null) return 0;

		int destroyed = 0;

		for (T target : targets) {
			if (target instanceof Destroyable) {
				destroy(target);
				destroyed++;
			}
		}

		return destroyed;
	}
}
