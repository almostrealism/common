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

package org.almostrealism.audio.data;

import java.io.File;
import java.util.List;
import java.util.function.Predicate;

/**
 * A read-only view of which files share content, answered from an index of content
 * identifiers without hashing anything.
 *
 * <p>Two files belong to one group when the index recorded them under the same
 * identifier, the MD5 of the whole file. That makes a group a set of byte-identical
 * files <em>as of the moment each path was hashed</em>, with these limits:</p>
 * <ul>
 *   <li>Re-encoded, trimmed, normalised or metadata-edited copies hash differently and
 *       are never grouped; near-duplicate detection is not attempted.</li>
 *   <li>The identifier of a path is computed once per process and cached by path, so a
 *       file overwritten in place keeps the identifier of its old bytes, and stays in its
 *       old group, until the process restarts.</li>
 *   <li>Paths are compared in canonical form, so a symbolic link and its target are one
 *       path, not a group of two. Hard links are separate paths and do form a group.</li>
 *   <li>Members are checked to exist when the view is read, and a group with fewer than
 *       two existing members is not reported. A file can still vanish after the read.</li>
 * </ul>
 */
public interface ContentGroups {
	/**
	 * Returns every identifier held by two or more existing files, with all of their
	 * paths. Groups are ordered by identifier and members by path.
	 *
	 * @return the duplicate groups, empty when nothing has been indexed
	 */
	List<ContentGroup> duplicateGroups();

	/**
	 * Returns every existing file recorded for the identifier, starting with the
	 * file a lookup of the identifier resolves to.
	 *
	 * @param identifier the content identifier
	 * @return the files, empty if none
	 */
	List<File> filesFor(String identifier);

	/**
	 * Returns the existing files recorded for the identifier that a caller accepts, in
	 * the order of {@link #filesFor(String)}: the first is the file a lookup of the
	 * identifier resolves to when only the accepted files are considered.
	 *
	 * @param identifier the content identifier
	 * @param included   which files the caller accepts
	 * @return the accepted files, empty if none
	 */
	default List<File> filesFor(String identifier, Predicate<File> included) {
		return filesFor(identifier).stream().filter(included).toList();
	}
}
