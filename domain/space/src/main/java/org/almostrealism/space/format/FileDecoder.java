/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.space.format;

import org.almostrealism.color.ShadableSurface;
import org.almostrealism.space.SurfaceGroup;

import java.beans.ExceptionListener;
import java.beans.XMLDecoder;
import java.io.IOException;
import java.io.InputStream;

/**
 * Decodes a single surface from a stream, in addition to the whole scenes {@link ModelData}
 * decodes from a stream.
 */
public class FileDecoder extends ModelData {
	/**
	 * Decodes the surface stored in the given stream using the given encoding.
	 *
	 * <p>XML data holds the surface itself; RAW triangles are returned together as one
	 * {@link SurfaceGroup}; a mesh format's mesh is returned as it is. A file, a URL or any
	 * other source is read through this one method, so every source gives the same surface
	 * for the same data.</p>
	 *
	 * @param in       the stream to read
	 * @param encoding the encoding code of the data
	 * @param listener notified of exceptions while decoding XML; may be {@code null}
	 * @param s        for GTS, a mesh to add the data to in place of a new one; may be {@code null}
	 * @return the surface
	 * @throws IOException if the data cannot be read or decoded
	 * @throws IllegalArgumentException if the encoding is not supported or no surface is decoded
	 */
	public static ShadableSurface decodeSurface(InputStream in, int encoding,
												ExceptionListener listener, ShadableSurface s) throws IOException {
		if (encoding == XMLEncoding) {
			XMLDecoder decoder = new XMLDecoder(in);
			decoder.setExceptionListener(listener);
			return (ShadableSurface) decoder.readObject();
		}

		ShadableSurface[] surfaces = decodeScene(in, encoding, listener, s).getSurfaces();
		if (surfaces.length == 0) {
			throw new IllegalArgumentException("No surface was decoded from the data");
		}

		return encoding == RAWEncoding ? new SurfaceGroup<>(surfaces) : surfaces[0];
	}
}
