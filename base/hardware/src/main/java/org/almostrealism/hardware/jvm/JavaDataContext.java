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

package org.almostrealism.hardware.jvm;

import io.almostrealism.code.ComputeContext;
import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import io.almostrealism.code.Precision;
import io.almostrealism.compute.ComputeRequirement;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.ctx.HardwareDataContext;

import java.util.List;
import java.util.concurrent.Callable;

/**
 * The data context of the Java backend, selected with the {@code java} driver token or the
 * {@link ComputeRequirement#JAVA} requirement and never chosen by default. Its memory is the
 * heap memory of a {@link JVMMemoryProvider}, which the {@link JavaComputeContext} reads and
 * writes directly; memory held by any other provider is moved into it by the framework before
 * a kernel of this context runs.
 *
 * <p>Floating point values are reproduced at {@link Precision#FP64} or {@link Precision#FP32};
 * any other precision is rejected when the context is initialized.</p>
 */
public class JavaDataContext extends HardwareDataContext {
	/** The precision of floating point values. */
	private final Precision precision;

	/** The memory of this context. */
	private JVMMemoryProvider ram;

	/** The compute context of this context. */
	private JavaComputeContext context;

	/** Guards creation and destruction of the memory provider and compute context. */
	private final Object lock = new Object();

	/**
	 * Creates the data context.
	 *
	 * @param name           the name of the context
	 * @param precision      the precision of floating point values
	 * @param maxReservation the maximum number of elements that may be reserved
	 */
	public JavaDataContext(String name, Precision precision, long maxReservation) {
		super(name, maxReservation);
		this.precision = precision;
	}

	/**
	 * {@inheritDoc}
	 *
	 * @throws UnsupportedConstructException if the precision is neither FP64 nor FP32
	 */
	@Override
	public void init() {
		if (precision != Precision.FP64 && precision != Precision.FP32) {
			throw new UnsupportedConstructException("precision " + precision,
					"only FP64 and FP32 arithmetic is reproduced");
		}

		synchronized (lock) {
			if (context == null) context = new JavaComputeContext(this);
		}

		log("Hardware[" + getName() + "]: Interpreting kernels in Java");
	}

	@Override
	public Precision getPrecision() { return precision; }

	@Override
	public boolean supports(ComputeRequirement requirement) {
		return requirement == ComputeRequirement.JAVA || super.supports(requirement);
	}

	/**
	 * Returns the memory provider of this context, creating it the first time it is needed.
	 *
	 * @return the memory provider
	 * @throws IllegalStateException if the context has been destroyed
	 */
	public JVMMemoryProvider getMemoryProvider() {
		synchronized (lock) {
			if (isDestroyed()) {
				throw new IllegalStateException("Cannot use " + getName() +
						" because the data context has been destroyed");
			}

			if (ram == null) ram = new JVMMemoryProvider();
			return ram;
		}
	}

	@Override
	public List<MemoryProvider<? extends Memory>> getMemoryProviders() {
		return List.of(getMemoryProvider());
	}

	@Override
	public MemoryProvider<? extends Memory> getMemoryProvider(int size) {
		return getMemoryProvider();
	}

	@Override
	public MemoryProvider<? extends Memory> getKernelMemoryProvider() {
		return getMemoryProvider();
	}

	@Override
	public List<ComputeContext<MemoryData>> getComputeContexts() {
		synchronized (lock) {
			if (isDestroyed()) {
				throw new IllegalStateException("Cannot create a compute context for " +
						getName() + " because the data context has been destroyed");
			}

			if (context == null) context = new JavaComputeContext(this);
			return List.of(context);
		}
	}

	@Override
	public <T> T deviceMemory(Callable<T> exec) {
		return call(exec);
	}

	@Override
	public <T> T computeContext(Callable<T> exec, ComputeRequirement... expectations) {
		return call(exec);
	}

	@Override
	public void destroy() {
		synchronized (lock) {
			super.destroy();

			if (context != null) {
				context.destroy();
				context = null;
			}

			if (ram != null) {
				ram.destroy();
				ram = null;
			}
		}
	}
}
