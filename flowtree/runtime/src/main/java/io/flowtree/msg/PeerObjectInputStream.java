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

package io.flowtree.msg;

import java.io.Externalizable;
import java.io.IOException;
import java.io.InputStream;
import java.io.InvalidClassException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.util.Set;

/**
 * The {@link ObjectInputStream} through which FlowTree reads what a peer sends:
 * a {@link NodeProxy} reading its peer node, and an
 * {@link io.flowtree.fs.OutputServer} reading its clients.
 *
 * <p>The node protocol carries a header written with {@code writeUTF}, followed
 * by a {@link Message} or an {@link io.almostrealism.db.Query} in externalized
 * form: primitive fields, modified UTF strings and, for a message, its data as a
 * {@link String} object or {@code null}. The output server protocol likewise
 * carries a class name followed by a query or a
 * {@link org.almostrealism.io.JobOutput} in externalized form, which writes
 * {@code null} where an object would go. No serialized class belongs to either
 * vocabulary, so this stream refuses every class descriptor a peer sends,
 * whether it describes an ordinary class, an array, an enum, a proxy or a class
 * literal. The refused class is resolved without being initialized and is never
 * instantiated, and the read fails with an {@link InvalidClassException}.
 * Strings, {@code null} and back references to earlier strings name no class,
 * so they are read as before.</p>
 *
 * <p>An object that a peer sends as the name of its class followed by its
 * externalized form, as the output server protocol does, is read with
 * {@link #readExternalizable(Set)}. That method constructs the object only when
 * the named class is one of the types the reader accepts.</p>
 *
 * <p>The filter is installed when the stream is constructed, before anything
 * other than the stream header has been read, and it cannot be replaced
 * afterwards.</p>
 *
 * @author Michael Murray
 * @see #NO_CLASSES
 */
public class PeerObjectInputStream extends ObjectInputStream {

	/**
	 * Rejects every filter check that names a class and leaves the checks that
	 * name none (strings, {@code null}, back references) to the stream's
	 * defaults.
	 */
	public static final ObjectInputFilter NO_CLASSES = info -> info.serialClass() == null
			? ObjectInputFilter.Status.UNDECIDED : ObjectInputFilter.Status.REJECTED;

	/**
	 * Reads the object stream header from {@code in} and installs
	 * {@link #NO_CLASSES} as this stream's filter.
	 *
	 * @param in the peer's input stream
	 * @throws IOException if the stream header cannot be read
	 */
	public PeerObjectInputStream(InputStream in) throws IOException {
		super(in);
		setObjectInputFilter(NO_CLASSES);
	}

	/**
	 * Reads an object that the peer sent as the name of its class, written with
	 * {@code writeUTF}, followed by its externalized form. The named class is
	 * resolved without being initialized. Unless it is assignable to one of
	 * {@code acceptedTypes}, it is refused before anything is constructed. The
	 * externalized form is read from this stream, so it cannot carry a serialized
	 * class either.
	 *
	 * @param acceptedTypes the types the reader accepts, each with its subtypes
	 * @return the object, constructed through its no-argument constructor and read
	 * @throws InvalidClassException        if the named class is not an accepted type
	 * @throws IOException                  if the object cannot be read
	 * @throws ReflectiveOperationException if the named class cannot be found or constructed
	 */
	public Externalizable readExternalizable(Set<Class<? extends Externalizable>> acceptedTypes)
			throws IOException, ReflectiveOperationException {
		String name = readUTF();
		Class<?> named = Class.forName(name, false, PeerObjectInputStream.class.getClassLoader());
		Class<? extends Externalizable> accepted = acceptedTypes.stream()
				.filter(type -> type.isAssignableFrom(named))
				.findFirst()
				.orElseThrow(() -> new InvalidClassException(name, "not an accepted type"));

		Externalizable object = named.asSubclass(accepted).getDeclaredConstructor().newInstance();
		object.readExternal(this);
		return object;
	}
}
