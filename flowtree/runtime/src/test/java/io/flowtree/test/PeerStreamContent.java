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

package io.flowtree.test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.ObjectOutputStream;

/**
 * What a test peer writes to an object stream after the stream header, so a
 * test can hand the bytes a peer would send to the code that reads them.
 *
 * @author Michael Murray
 * @see io.flowtree.msg.PeerObjectInputStream
 */
@FunctionalInterface
public interface PeerStreamContent {

	/** Content that writes nothing, leaving only the stream header. */
	PeerStreamContent EMPTY = out -> { };

	/**
	 * Writes this content.
	 *
	 * @param out the peer's object stream, positioned after its header
	 * @throws IOException if writing fails
	 */
	void writeTo(ObjectOutputStream out) throws IOException;

	/**
	 * Returns the bytes of an object stream holding the stream header followed
	 * by this content.
	 *
	 * @return the bytes a peer sending this content would send
	 * @throws IOException if writing fails
	 */
	default byte[] toBytes() throws IOException {
		ByteArrayOutputStream bytes = new ByteArrayOutputStream();
		try (ObjectOutputStream out = new ObjectOutputStream(bytes)) {
			writeTo(out);
		}
		return bytes.toByteArray();
	}
}
