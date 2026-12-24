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

/**
 * The state of one invocation of an interpreted function: the values of its local variables, the
 * arrays its array variables are bound to, the kernel index of the work item it runs for, and
 * whether it has terminated.
 *
 * <p>Local variables occupy numbered slots, assigned when the function is compiled: floating point
 * variables in one bank, integer and boolean variables in another. Each array slot holds the
 * storage the array is bound to together with the offset and size the generated code of the other
 * backends receives as {@code <name>Offset} and {@code <name>Size}. An element is addressed by its
 * position in the whole storage, the offset having already been added by the program wherever the
 * variable asks for it; a position outside the storage is an error, never a read of unrelated
 * memory.</p>
 *
 * <p>A frame belongs to one thread. Arrays bound to kernel arguments share their storage with the
 * argument's {@link JVMMemory}, so writes are visible to the caller when the dispatch completes.</p>
 */
final class JavaFrame {
	/** The floating point local variables. */
	private final double[] fp;

	/** The integer and boolean local variables, booleans held as 0 or 1. */
	private final long[] integer;

	/** The storage each array slot is bound to. */
	private final double[][] arrays;

	/** The offset of each bound array within its storage. */
	private final long[] arrayOffsets;

	/** The number of elements of each bound array. */
	private final long[] arraySizes;

	/** The kernel index of the work item this frame runs for. */
	private long kernelIndex;

	/** Set by a termination statement: the function returns without running anything further. */
	private boolean terminated;

	/**
	 * Creates a frame with the given numbers of slots.
	 *
	 * @param fpSlots      the number of floating point variables
	 * @param integerSlots the number of integer and boolean variables
	 * @param arraySlots   the number of array variables
	 */
	JavaFrame(int fpSlots, int integerSlots, int arraySlots) {
		this.fp = new double[fpSlots];
		this.integer = new long[integerSlots];
		this.arrays = new double[arraySlots][];
		this.arrayOffsets = new long[arraySlots];
		this.arraySizes = new long[arraySlots];
	}

	/**
	 * Returns the kernel index of the work item this frame runs for.
	 *
	 * @return the kernel index
	 */
	long getKernelIndex() { return kernelIndex; }

	/**
	 * Starts a new work item in this frame: sets its kernel index and clears any termination.
	 *
	 * @param index the kernel index of the work item
	 */
	void start(long index) {
		this.kernelIndex = index;
		this.terminated = false;
	}

	/**
	 * Returns whether a termination statement has ended the running function.
	 *
	 * @return true once terminated
	 */
	boolean isTerminated() { return terminated; }

	/** Ends the running function: no further statement of it runs. */
	void terminate() { this.terminated = true; }

	/**
	 * Reads a floating point variable.
	 *
	 * @param slot the variable's slot
	 * @return its value
	 */
	double getFp(int slot) { return fp[slot]; }

	/**
	 * Assigns a floating point variable.
	 *
	 * @param slot  the variable's slot
	 * @param value its new value
	 */
	void setFp(int slot, double value) { fp[slot] = value; }

	/**
	 * Reads an integer or boolean variable.
	 *
	 * @param slot the variable's slot
	 * @return its value
	 */
	long getInteger(int slot) { return integer[slot]; }

	/**
	 * Assigns an integer or boolean variable.
	 *
	 * @param slot  the variable's slot
	 * @param value its new value
	 */
	void setInteger(int slot, long value) { integer[slot] = value; }

	/**
	 * Binds an array slot to a kernel argument: the storage of its memory, at the argument's
	 * offset and with its atomic length as size, which are what the JNI backend passes to its
	 * kernels as the offset and size of each argument.
	 *
	 * @param slot     the array slot
	 * @param argument the prepared kernel argument
	 * @param provider the provider that allocated the argument's memory
	 */
	void bindArgument(int slot, MemoryData argument, JVMMemoryProvider provider) {
		bind(slot, provider.getStorage(argument.getMem()),
				argument.getOffset(), argument.getAtomicMemLength());
	}

	/**
	 * Binds an array slot of this frame to a view of an array bound in another frame, as when one
	 * scope calls another and passes it an array.
	 *
	 * @param slot   the array slot of this frame
	 * @param source the frame the array is bound in
	 * @param from   the array slot of the source frame
	 * @param offset the offset of the view
	 * @param size   the size of the view
	 */
	void bindView(int slot, JavaFrame source, int from, long offset, long size) {
		bind(slot, source.arrays[from], offset, size);
	}

	/**
	 * Binds an array slot to a new local array whose elements start at zero.
	 *
	 * @param slot the array slot
	 * @param size the number of elements
	 */
	void allocate(int slot, long size) {
		bind(slot, new double[Math.toIntExact(size)], 0, size);
	}

	/**
	 * Binds an array slot to storage.
	 *
	 * @param slot   the array slot
	 * @param data   the storage
	 * @param offset the offset of the array within the storage
	 * @param size   the number of elements of the array
	 */
	private void bind(int slot, double[] data, long offset, long size) {
		arrays[slot] = data;
		arrayOffsets[slot] = offset;
		arraySizes[slot] = size;
	}

	/**
	 * Returns the offset of a bound array within its storage.
	 *
	 * @param slot the array slot
	 * @return the offset
	 */
	long getArrayOffset(int slot) { return arrayOffsets[slot]; }

	/**
	 * Returns the number of elements of a bound array.
	 *
	 * @param slot the array slot
	 * @return the size
	 */
	long getArraySize(int slot) { return arraySizes[slot]; }

	/**
	 * Reads an element of a bound array.
	 *
	 * @param slot     the array slot
	 * @param position the position in the storage, including any offset
	 * @return the element
	 */
	double read(int slot, long position) {
		return arrays[slot][Math.toIntExact(position)];
	}

	/**
	 * Writes an element of a bound array.
	 *
	 * @param slot     the array slot
	 * @param position the position in the storage, including any offset
	 * @param value    the value to store
	 */
	void write(int slot, long position, double value) {
		arrays[slot][Math.toIntExact(position)] = value;
	}

	/**
	 * Adds to an element of a bound array as one indivisible update, so that work items
	 * accumulating into the same element on different threads all contribute.
	 *
	 * @param slot     the array slot
	 * @param position the position in the storage, including any offset
	 * @param value    the value to add
	 * @param single   whether the sum is rounded to single precision before it is stored
	 */
	void accumulate(int slot, long position, double value, boolean single) {
		double[] data = arrays[slot];
		int i = Math.toIntExact(position);

		synchronized (data) {
			double sum = data[i] + value;
			data[i] = single ? (float) sum : sum;
		}
	}
}
