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

import io.almostrealism.code.Memory;
import io.almostrealism.code.MemoryProvider;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.cl.CLMemoryProvider;
import org.almostrealism.hardware.metal.MetalMemoryProvider;

/**
 * Test utilities for measuring the native memory the hardware backend holds, so that a
 * test can check that repeated work does not keep memory from one run to the next.
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a test that needs these
 * operations should <em>implement</em> this interface rather than hold an instance.</p>
 *
 * <p>This mixin is for tests only. It extends {@link TestFeatures}, and lives in main
 * sources solely so that tests in other modules and projects can reach it.</p>
 */
public interface AllocationTestFeatures extends TestFeatures {

	/**
	 * Returns the native memory the Metal and OpenCL memory providers of the local
	 * hardware account as allocated.
	 *
	 * @return the allocated bytes, or 0 on a backend that does not account for its allocations
	 */
	default long allocatedMemory() {
		long total = 0;
		for (MemoryProvider<? extends Memory> provider :
				Hardware.getLocalHardware().getDataContext().getMemoryProviders()) {
			if (provider instanceof MetalMemoryProvider) {
				total += ((MetalMemoryProvider) provider).getAllocatedMemory();
			} else if (provider instanceof CLMemoryProvider) {
				total += ((CLMemoryProvider) provider).getAllocatedMemory();
			}
		}
		return total;
	}
}
