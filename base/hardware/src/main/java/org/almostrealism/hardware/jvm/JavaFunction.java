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

import org.almostrealism.hardware.MemoryData;

import java.util.List;
import java.util.function.Consumer;

/**
 * The executable form of one {@link io.almostrealism.scope.Scope}: the scope a kernel enters, or a
 * scope it calls. A function is built once, when the kernel is delivered, and then runs for any
 * number of work items, each in a {@link JavaFrame} of its own.
 *
 * <p>Its signature follows the generated code of the other backends: first its arrays (the
 * scope's argument variables, then any array parameters), each bound with an offset and a size,
 * then its scalar parameters. The kernel index of the work item is passed implicitly.</p>
 */
final class JavaFunction {
	/** The name of the scope, which is the name it is called by. */
	private final String name;

	/** The number of floating point variable slots. */
	private int fpSlots;

	/** The number of integer and boolean variable slots. */
	private int integerSlots;

	/** The number of array slots, the first {@link #arrayParameters} of which are parameters. */
	private int arraySlots;

	/** The number of arrays the function receives, bound to array slots 0, 1, ... */
	private int arrayParameters;

	/** The declared type of each scalar parameter, in order. */
	private List<Class<?>> scalarTypes;

	/** The variable slot of each scalar parameter, in order. */
	private List<Integer> scalarSlots;

	/** The statements of the function. */
	private Consumer<JavaFrame> body;

	/**
	 * Creates a function whose signature and body are defined later, so that a call to it can be
	 * compiled while the function itself is still being compiled.
	 *
	 * @param name the name of the scope
	 */
	JavaFunction(String name) {
		this.name = name;
	}

	/**
	 * Fixes the signature of the function, before its body is compiled.
	 *
	 * @param arrayParameters the number of arrays the function receives
	 * @param scalarTypes     the declared type of each scalar parameter
	 * @param scalarSlots     the variable slot of each scalar parameter
	 */
	void declare(int arrayParameters, List<Class<?>> scalarTypes, List<Integer> scalarSlots) {
		this.arrayParameters = arrayParameters;
		this.scalarTypes = scalarTypes;
		this.scalarSlots = scalarSlots;
	}

	/**
	 * Completes the function once its body has been compiled.
	 *
	 * @param fpSlots      the number of floating point variable slots
	 * @param integerSlots the number of integer and boolean variable slots
	 * @param arraySlots   the number of array slots
	 * @param body         the statements of the function
	 */
	void define(int fpSlots, int integerSlots, int arraySlots, Consumer<JavaFrame> body) {
		this.fpSlots = fpSlots;
		this.integerSlots = integerSlots;
		this.arraySlots = arraySlots;
		this.body = body;
	}

	/**
	 * Returns the name of the scope this function was compiled from.
	 *
	 * @return the name
	 */
	String getName() { return name; }

	/**
	 * Returns the number of arrays the function receives.
	 *
	 * @return the number of array parameters
	 */
	int getArrayParameters() { return arrayParameters; }

	/**
	 * Returns the declared types of the scalar parameters, in order.
	 *
	 * @return the scalar parameter types
	 */
	List<Class<?>> getScalarTypes() { return scalarTypes; }

	/**
	 * Returns the variable slots of the scalar parameters, in order.
	 *
	 * @return the scalar parameter slots
	 */
	List<Integer> getScalarSlots() { return scalarSlots; }

	/**
	 * Creates a frame with the slots this function needs.
	 *
	 * @return a new frame
	 * @throws IllegalStateException if the function has not been defined
	 */
	JavaFrame newFrame() {
		if (body == null) {
			throw new IllegalStateException(name + " has not been compiled");
		}

		return new JavaFrame(fpSlots, integerSlots, arraySlots);
	}

	/**
	 * Creates a frame with the slots this function needs and binds the kernel arguments, in
	 * order, to the arrays the function receives, each at its offset and with its size.
	 *
	 * @param arguments the prepared kernel arguments
	 * @param provider  the provider that allocated the arguments' memory
	 * @return a new frame with its arrays bound
	 * @throws IllegalArgumentException if the number of arguments differs from the number of
	 *                                  arrays the function receives
	 */
	JavaFrame newFrame(MemoryData[] arguments, JVMMemoryProvider provider) {
		if (arguments.length != arrayParameters) {
			throw new IllegalArgumentException(name + " receives " + arrayParameters +
					" arrays, but " + arguments.length + " arguments were given");
		}

		JavaFrame frame = newFrame();
		for (int i = 0; i < arguments.length; i++) {
			frame.bindArgument(i, arguments[i], provider);
		}

		return frame;
	}

	/**
	 * Runs the function in a frame whose parameters are already bound.
	 *
	 * @param frame the frame, started for the work item to run
	 */
	void run(JavaFrame frame) {
		body.accept(frame);
	}
}
