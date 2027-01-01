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

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Scoped variable environment with parent chain for PDSL layer interpretation. The outermost
 * scope of every chain is the {@link PdslProgramScope} of the build the scope belongs to.
 */
class PdslEnvironment {
	/** The name a program or its arguments give the number of channels of a multi-channel signal. */
	static final String CHANNELS = "channels";
	/** The name the body of a {@code for each channel} reads the channel it is applied to through. */
	static final String CHANNEL = PdslToken.ContextualWord.CHANNEL.getWord();
	/** The name a program or its arguments give the number of samples per channel of a signal. */
	static final String SIGNAL_SIZE = "signal_size";

	/** Variable bindings in the current scope. */
	private final Map<String, Object> bindings = new HashMap<>();
	/** Enclosing scope, or {@code null} for a {@link PdslProgramScope}, which has none. */
	private final PdslEnvironment parent;

	/** Creates a new scope with the given enclosing scope, belonging to the same build. */
	PdslEnvironment(PdslEnvironment parent) {
		this.parent = Objects.requireNonNull(parent);
	}

	/** Creates a scope with no enclosing scope, which only a {@link PdslProgramScope} is. */
	PdslEnvironment() {
		this.parent = null;
	}

	/** Returns the value bound to {@code name}, walking the parent chain. */
	Object get(String name) {
		if (bindings.containsKey(name)) return bindings.get(name);
		return parent != null ? parent.get(name) : null;
	}

	/** Returns whether {@code name} is bound in this scope or an enclosing one, even to {@code null}. */
	boolean has(String name) {
		if (bindings.containsKey(name)) return true;
		return parent != null && parent.has(name);
	}

	/** Returns the outermost enclosing scope: the program scope of the build this scope belongs to. */
	PdslProgramScope programScope() { return parent.programScope(); }

	/** Binds a name to a value in the current scope. */
	void set(String name, Object value) { bindings.put(name, value); }
}
