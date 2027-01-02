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

package org.almostrealism.hardware;

import io.almostrealism.code.InstructionSet;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The {@link InstructionSet} for one compiled program of a hardware backend, handing each
 * thread its own {@link HardwareOperator} per key, since an operator carries per-dispatch
 * state such as its work size.
 *
 * <p>Destroying the map releases the program and its operators once, under the map's
 * monitor, and then reports the release through {@link #destroyed()} after leaving that
 * monitor. A compute context typically holds its own monitor while it destroys a cached map
 * and takes the same monitor when told a map was destroyed, so reporting outside the map's
 * monitor keeps the two locks from being taken in opposite orders.</p>
 *
 * @param <P> the type of the compiled program
 * @param <O> the type of the operators dispatching the program
 */
public abstract class HardwareOperatorMap<P extends Destroyable, O extends HardwareOperator>
		implements InstructionSet, ConsoleFeatures {
	/** The name of the kernel the program was compiled for. */
	private final String name;

	/** The compiled program, or {@code null} once released. */
	private P prog;

	/** The operators created by each thread, by key, or {@code null} once released. */
	private ThreadLocal<Map<String, O>> operators;

	/** Every operator created, for destruction, or {@code null} once released. */
	private List<O> allOperators;

	/**
	 * Creates the instruction set for the given program.
	 *
	 * @param name    the name of the kernel the program was compiled for
	 * @param program the program, which this map releases when it is destroyed
	 */
	protected HardwareOperatorMap(String name, P program) {
		this(name);
		this.prog = program;
	}

	/**
	 * Creates the instruction set for a program that the subclass creates during its own
	 * construction, and then provides through {@link #setProgram(Destroyable)}.
	 *
	 * @param name the name of the kernel the program is compiled for
	 */
	protected HardwareOperatorMap(String name) {
		this.name = name;
		this.operators = new ThreadLocal<>();
		this.allOperators = new ArrayList<>();
	}

	/** Returns the name of the kernel this instruction set was compiled for. */
	public String getName() { return name; }

	/** Returns the compiled program, or {@code null} once it has been released. */
	protected P getProgram() { return prog; }

	/**
	 * Provides the program, which this map releases when it is destroyed.
	 *
	 * @param program the program
	 * @throws IllegalStateException if this map already has a program or has been destroyed
	 */
	protected synchronized void setProgram(P program) {
		if (prog != null || isDestroyed()) {
			throw new IllegalStateException("The instruction set for " + name +
					" already has a program or has been destroyed");
		}

		this.prog = program;
	}

	/**
	 * Returns this thread's operator for the given key, creating it on first use.
	 *
	 * @param key      the operator key
	 * @param argCount the number of arguments the kernel expects
	 * @return this thread's operator for the key
	 */
	@Override
	public synchronized O get(String key, int argCount) {
		Map<String, O> ops = operators.get();
		if (ops == null) {
			ops = new HashMap<>();
			operators.set(ops);
		}

		O op = ops.get(key);
		if (op == null) {
			op = createOperator(key, argCount);
			ops.put(key, op);
			allOperators.add(op);
		}

		return op;
	}

	/**
	 * Creates an operator dispatching this map's {@link #getProgram() program}.
	 *
	 * @param key      the operator key
	 * @param argCount the number of arguments the kernel expects
	 * @return the new operator
	 */
	protected abstract O createOperator(String key, int argCount);

	/**
	 * Releases the resources of an operator when this map is destroyed. Does nothing by
	 * default, for operators that hold nothing beyond the program.
	 *
	 * @param operator the operator to release
	 */
	protected void destroyOperator(O operator) { }

	/**
	 * Reports that this map released its program. Called once, after the release, outside
	 * this map's monitor.
	 */
	protected abstract void destroyed();

	@Override
	public boolean isDestroyed() {
		return operators == null;
	}

	/**
	 * Releases the program and every operator, then reports the release through
	 * {@link #destroyed()}. Destroying a map a second time does nothing.
	 */
	@Override
	public void destroy() {
		if (release()) {
			destroyed();
		}
	}

	/**
	 * Releases the program and operators, if they have not been released already.
	 *
	 * @return true if this call released the program
	 */
	private synchronized boolean release() {
		boolean released = prog != null;

		if (released) {
			prog.destroy();
			prog = null;
		}

		if (operators != null) {
			operators.remove();
			operators = null;
		}

		if (allOperators != null) {
			allOperators.forEach(this::destroyOperator);
			allOperators = null;
		}

		return released;
	}
}
