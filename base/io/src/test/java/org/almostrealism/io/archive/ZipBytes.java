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

package org.almostrealism.io.archive;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * The bytes of a ZIP archive under test, edited in place to build malformed or
 * hostile fixtures (an encrypted flag, a forged entry count) that no real
 * archiver writes. Each edit returns this object so edits chain before
 * {@link #write(Path)}.
 */
final class ZipBytes {
	/** The archive bytes being edited. */
	private final byte[] bytes;

	/** The little-endian view of {@link #bytes}. */
	private final ByteBuffer buffer;

	/**
	 * Wraps archive bytes for editing.
	 *
	 * @param bytes the archive bytes, edited in place
	 */
	private ZipBytes(byte[] bytes) {
		this.bytes = bytes;
		this.buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
	}

	/**
	 * Reads an archive for editing.
	 *
	 * @param archive the archive file
	 * @return the editable bytes
	 * @throws IOException if the file cannot be read
	 */
	static ZipBytes of(Path archive) throws IOException {
		return new ZipBytes(Files.readAllBytes(archive));
	}

	/**
	 * ORs a mask into the general-purpose flag of the named entry's
	 * central-directory record.
	 *
	 * @param name the entry name
	 * @param mask the flag bits to set
	 * @return this
	 */
	ZipBytes orCentralFlag(String name, int mask) {
		int header = centralHeader(name);
		buffer.putShort(header + 8, (short) ((buffer.getShort(header + 8) & 0xFFFF) | mask));
		return this;
	}

	/**
	 * Overwrites both entry counts of the end-of-central-directory record, leaving
	 * the directory itself unchanged.
	 *
	 * @param count the count to declare
	 * @return this
	 */
	ZipBytes declareEntryCount(int count) {
		int eocd = endOfCentralDirectory();
		buffer.putShort(eocd + 8, (short) count);
		buffer.putShort(eocd + 10, (short) count);
		return this;
	}

	/**
	 * Writes the edited bytes to a file.
	 *
	 * @param archive the file to write
	 * @throws IOException if the file cannot be written
	 */
	void write(Path archive) throws IOException {
		Files.write(archive, bytes);
	}

	/**
	 * Returns the offset of the named entry's central-directory record.
	 *
	 * @param name the entry name
	 * @return the record offset
	 */
	private int centralHeader(String name) {
		for (int i = 0; i + 46 <= bytes.length; i++) {
			if (buffer.getInt(i) != 0x02014b50) continue;
			int nameLength = buffer.getShort(i + 28) & 0xFFFF;
			if (i + 46 + nameLength <= bytes.length
					&& name.equals(new String(bytes, i + 46, nameLength, StandardCharsets.UTF_8))) {
				return i;
			}
		}
		throw new IllegalArgumentException("No central record for " + name);
	}

	/**
	 * Returns the offset of the end-of-central-directory record.
	 *
	 * @return the record offset
	 */
	private int endOfCentralDirectory() {
		for (int i = bytes.length - 22; i >= 0; i--) {
			if (buffer.getInt(i) == 0x06054b50) return i;
		}
		throw new IllegalArgumentException("No end-of-central-directory record");
	}
}
