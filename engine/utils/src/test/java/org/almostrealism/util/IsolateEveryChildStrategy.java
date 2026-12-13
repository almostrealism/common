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

package org.almostrealism.util;

import io.almostrealism.compute.Process;
import io.almostrealism.compute.ProcessContext;
import io.almostrealism.compute.ProcessOptimizationStrategy;

import java.util.Collection;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * A test {@link ProcessOptimizationStrategy} that always asks to isolate every child of the
 * parent, through {@link ProcessOptimizationStrategy#generate(Process, Collection, boolean)}.
 *
 * <p>Production strategies bulk isolate only when their own thresholds are met; this one does
 * so unconditionally, so that a test can drive the bulk isolation path over a small graph and
 * check how each kind of child responds to it.</p>
 */
public class IsolateEveryChildStrategy implements ProcessOptimizationStrategy {
	/**
	 * Regenerates the parent with every child passed through {@link Process#isolate(Process)}.
	 *
	 * @param ctx            the process context (unused)
	 * @param parent         the parent process
	 * @param children       the children of the parent
	 * @param childProcessor the child processor (unused)
	 * @return the parent regenerated with isolated children
	 */
	@Override
	public <P extends Process<?, ?>, T> Process<P, T> optimize(ProcessContext ctx, Process<P, T> parent,
																Collection<P> children,
																Function<Collection<P>, Stream<P>> childProcessor) {
		return generate(parent, children, true);
	}

	/**
	 * Regenerates the given parent with every one of its children isolated.
	 *
	 * @param <P>    the type of child processes
	 * @param <T>    the result type of the process
	 * @param parent the parent process
	 * @return the parent regenerated with isolated children
	 */
	public <P extends Process<?, ?>, T> Process<P, T> isolateChildren(Process<P, T> parent) {
		return optimize(ProcessContext.base(), parent, parent.getChildren(), Collection::stream);
	}
}
