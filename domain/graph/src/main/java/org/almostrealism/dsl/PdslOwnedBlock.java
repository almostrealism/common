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

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.model.Block;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * An argument that gives a {@link Block} to the program that places it, created by
 * {@link PdslLoader#owned(Block)}. The program places the block by applying this function once;
 * from then on the block belongs to whatever it was placed in. Until then it belongs to this
 * argument, whose {@link #destroy()} releases it.
 *
 * <p>A build runs through {@link #releasingUnplaced}, so the blocks given to a build that fails
 * are released whether or not the program had reached the stages that place them.</p>
 */
final class PdslOwnedBlock implements Function<TraversalPolicy, Block>, Destroyable {
	/** The block given away. */
	private final Block block;

	/** Whether the block has been placed or released, and so no longer belongs to this argument. */
	private final AtomicBoolean taken;

	/**
	 * Creates the argument that gives {@code block} away.
	 *
	 * @param block the block to give away
	 */
	PdslOwnedBlock(Block block) {
		this.block = block;
		this.taken = new AtomicBoolean();
	}

	/**
	 * Places the block.
	 *
	 * @param inputShape the shape of the signal where the block is placed, which the block must accept
	 * @return the block, which belongs to the caller from now on
	 * @throws IllegalStateException if the block was placed before, or released by a failed build
	 */
	@Override
	public Block apply(TraversalPolicy inputShape) {
		if (taken.getAndSet(true)) {
			throw new IllegalStateException("A block given to a program as an argument can be placed only once");
		}

		return block;
	}

	/** Releases the block unless it has been placed, when it belongs to what it was placed in. */
	@Override
	public void destroy() {
		if (!taken.getAndSet(true)) block.destroy();
	}

	/**
	 * Runs {@code build} and returns its result. If it fails, every block given away among
	 * {@code args} that was not placed is released before the failure propagates.
	 *
	 * @param args  the arguments of the build, including the entries of record arguments
	 * @param build builds a layer or a model from the arguments
	 * @param <T>   the type of the result
	 * @return the result of the build
	 */
	static <T> T releasingUnplaced(Map<String, Object> args, Supplier<T> build) {
		try {
			return build.get();
		} catch (RuntimeException | Error e) {
			releaseAfterFailure(e, args.values());
			throw e;
		}
	}

	/**
	 * Releases every block given away among {@code values} that was not placed.
	 *
	 * @param failure the failure of the build, which carries any failure to release a block
	 * @param values  the arguments, or the entries of a record argument
	 */
	private static void releaseAfterFailure(Throwable failure, Collection<?> values) {
		for (Object value : values) {
			if (value instanceof PdslOwnedBlock) {
				Try.runAfterFailure(failure, ((PdslOwnedBlock) value)::destroy);
			} else if (value instanceof Map) {
				releaseAfterFailure(failure, ((Map<?, ?>) value).values());
			}
		}
	}
}
