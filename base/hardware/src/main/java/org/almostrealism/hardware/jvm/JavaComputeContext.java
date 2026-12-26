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

import io.almostrealism.code.InstructionSet;
import io.almostrealism.kernel.KernelPreferences;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.scope.Scope;
import org.almostrealism.hardware.ctx.AbstractComputeContext;

/**
 * A compute context that executes scopes by interpreting their scope and expression trees in
 * Java, with no native compiler, library or device. It is a peer of the native, OpenCL and
 * Metal contexts: {@link #deliver(Scope)} turns a scope into an {@link InstructionSet}, and the
 * executions of that instruction set are dispatched by the framework like those of any other
 * backend.
 *
 * <p>Delivery builds the executable form of the scope with a {@link JavaScopeCompiler}; no
 * source code is generated. A scope containing anything the interpreter does not execute is
 * rejected at delivery with an {@link UnsupportedConstructException} naming the construct.</p>
 *
 * <p>The design is described in the README of this package.</p>
 */
public class JavaComputeContext extends AbstractComputeContext<JavaDataContext> {
	/**
	 * The start of the description recorded for each delivered scope in place of generated
	 * source, by which a compilation listener can recognize a delivery to this context.
	 */
	public static final String DESCRIPTION = "Java interpretation of ";

	/**
	 * Creates the compute context of a {@link JavaDataContext}.
	 *
	 * @param dc the data context
	 */
	public JavaComputeContext(JavaDataContext dc) {
		super(dc);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Nothing is rendered for this context, so the language only reports the precision.</p>
	 */
	@Override
	public LanguageOperations getLanguage() {
		return new LanguageOperationsStub(getDataContext().getPrecision());
	}

	@Override
	public InstructionSet deliver(Scope scope) {
		long start = System.nanoTime();
		String description = DESCRIPTION + scope.getName();

		try {
			JavaFunction function = new JavaScopeCompiler(getDataContext().getPrecision(), scope).compile();
			return new JavaInstructionSet(this, function,
					scope.getMetadata().withContextName(getDataContext().getName()),
					KernelPreferences.getCpuParallelism());
		} finally {
			recordCompilation(scope, () -> description, System.nanoTime() - start);
		}
	}

	/** Returns {@code true}; kernels run on the host. */
	@Override
	public boolean isCPU() { return true; }
}
