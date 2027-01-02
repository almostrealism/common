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
import io.almostrealism.error.Try;
import io.almostrealism.lifecycle.Destroyable;
import org.almostrealism.io.ConsoleFeatures;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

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
		this.name = name;
		this.prog = program;
		this.operators = new ThreadLocal<>();
		this.allOperators = new ArrayList<>();
	}

	/** Returns the name of the kernel this instruction set was compiled for. */
	public String getName() { return name; }

	/** Returns the compiled program, or {@code null} once it has been released. */
	protected P getProgram() { return prog; }

	/**
	 * Returns this thread's operator for the given key, creating it on first use.
	 *
	 * @param key      the operator key
	 * @param argCount the number of arguments the kernel expects
	 * @return this thread's operator for the key
	 * @throws IllegalStateException if this map has been destroyed
	 */
	@Override
	public synchronized O get(String key, int argCount) {
		if (isDestroyed()) {
			throw new IllegalStateException("Cannot get " + key +
					" because the instruction set " + name + " has been destroyed");
		}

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
	 * {@link #destroyed()}. Destroying a map a second time does nothing, so each of these is
	 * attempted even when an earlier one fails; the first failure is rethrown afterwards, with any
	 * later ones suppressed (see {@link Try#runAll(Iterable)}).
	 */
	@Override
	public void destroy() {
		AtomicBoolean released = new AtomicBoolean();

		Try.runAll(List.of(() -> release(released)), () -> {
			if (released.get()) destroyed();
		});
	}

	/**
	 * Releases the program and operators, if they have not been released already.
	 *
	 * @param released set to true if this call is the one that releases the program, also when
	 *                 the release fails
	 */
	private synchronized void release(AtomicBoolean released) {
		List<Runnable> releases = new ArrayList<>();

		if (prog != null) {
			released.set(true);
			releases.add(prog::destroy);
			prog = null;
		}

		if (operators != null) {
			operators.remove();
			operators = null;
		}

		if (allOperators != null) {
			allOperators.forEach(operator -> releases.add(() -> destroyOperator(operator)));
			allOperators = null;
		}

		Try.runAll(releases);
	}
}
