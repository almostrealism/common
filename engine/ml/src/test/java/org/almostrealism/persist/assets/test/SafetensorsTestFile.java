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

package org.almostrealism.persist.assets.test;

import io.almostrealism.code.NumberSystem;
import io.almostrealism.collect.TraversalPolicy;
import org.almostrealism.collect.PackedCollection;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * A well-formed safetensors file built in a test from collections, for tests only: an eight-byte
 * little-endian header length, a JSON header giving each tensor's dtype, shape and byte range, and
 * the tensors' little-endian values in the order they are added. It is the safetensors counterpart
 * of {@link GgufTestFile}; a test of a malformed header writes that header itself.
 */
public class SafetensorsTestFile {
	/** The header's entries so far, separated by commas. */
	private final StringBuilder entries = new StringBuilder();

	/** The tensors' values so far. */
	private final ByteArrayOutputStream data = new ByteArrayOutputStream();

	/**
	 * Adds a tensor.
	 *
	 * @param name     the tensor's name
	 * @param encoding how each value is stored: {@link NumberSystem#F32} or {@link NumberSystem#U8}
	 * @param shape    the shape to declare
	 * @param values   the values, as many as the shape holds
	 * @return this file
	 * @throws IllegalArgumentException if the encoding is not one this class writes
	 */
	public SafetensorsTestFile tensor(String name, NumberSystem encoding, TraversalPolicy shape,
									  PackedCollection values) {
		int begin = data.size();
		ByteBuffer bytes = GgufTestFile.le(encoding.bytes() * shape.getTotalSize());
		for (double value : values.toArray()) {
			switch (encoding) {
				case F32 -> bytes.putFloat((float) value);
				case U8 -> bytes.put((byte) (int) value);
				default -> throw new IllegalArgumentException(encoding + " tensors are not written");
			}
		}

		data.writeBytes(bytes.array());
		if (entries.length() > 0) entries.append(',');
		entries.append('"').append(name).append("\":{\"dtype\":\"").append(encoding.name())
				.append("\",\"shape\":").append(Arrays.toString(shape.extent()).replace(" ", ""))
				.append(",\"data_offsets\":[").append(begin).append(',').append(data.size()).append("]}");
		return this;
	}

	/**
	 * Returns the file's bytes.
	 *
	 * @return the bytes
	 */
	public byte[] toByteArray() {
		byte[] header = ("{" + entries + "}").getBytes(StandardCharsets.UTF_8);
		return GgufTestFile.le(8 + header.length + data.size())
				.putLong(header.length).put(header).put(data.toByteArray()).array();
	}

	/**
	 * Writes the file into a new directory.
	 *
	 * @param name the file's name
	 * @return the directory
	 * @throws IOException if the file cannot be written
	 */
	public Path writeDirectory(String name) throws IOException {
		Path directory = Files.createTempDirectory("safetensors");
		Files.write(directory.resolve(name), toByteArray());
		return directory;
	}
}
