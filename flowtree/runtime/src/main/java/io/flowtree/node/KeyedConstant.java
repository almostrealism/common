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

package io.flowtree.node;

import java.util.Locale;

/**
 * An enum constant that a {@code nodes.<i>.<attribute>} configuration value selects by
 * its {@link #key() key}, such as a {@link NodeKind} or a {@link ContainerEngine}. Every
 * such value is resolved by {@link #forKey(String, Class, String)}, so all of them are
 * matched the same way.
 *
 * @author  Michael Murray
 * @see NodeConfig
 */
interface KeyedConstant {

	/**
	 * Returns the configuration value that selects this constant.
	 *
	 * @return  The configuration key, in lower case; never {@code null}.
	 */
	String key();

	/**
	 * Resolves a configuration value to the constant whose {@link #key() key} it names,
	 * ignoring case and surrounding whitespace. A setting that has a default applies it
	 * where the setting is read, not here.
	 *
	 * @param description  What the constants are, as an operator would name them
	 *                     ({@code "node kind"}), for the message of a value none uses.
	 * @param type         The enum the value selects a constant of.
	 * @param key          The configuration value.
	 * @param <E>          The enum type.
	 * @return  The matching constant.
	 * @throws IllegalArgumentException  If no constant uses the given value, or it is
	 *         {@code null}.
	 */
	static <E extends Enum<E> & KeyedConstant> E forKey(String description, Class<E> type, String key) {
		String normalized = key == null ? "" : key.trim().toLowerCase(Locale.ROOT);
		for (E constant : type.getEnumConstants()) {
			if (constant.key().equals(normalized)) return constant;
		}
		throw new IllegalArgumentException("Unknown " + description + ": " + key);
	}
}
