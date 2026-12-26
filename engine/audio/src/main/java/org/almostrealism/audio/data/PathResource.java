/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.audio.data;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * A resource with an associated file system path.
 *
 * <p>PathResource provides access to the file system location of a resource,
 * useful for resources backed by files that need to expose their location
 * for display, logging, or further file operations.</p>
 *
 * @see FileWaveDataProvider
 * @see FileWaveDataProviderTree
 */
public interface PathResource {
	/**
	 * Returns the file system path of this resource.
	 *
	 * @return the absolute or relative path to the resource file
	 */
	String getResourcePath();

	/**
	 * Returns the name of this resource: the last segment of its
	 * {@link #getResourcePath() path}, which is the whole path when it has
	 * no separator.
	 *
	 * @return the resource's name, or {@code null} if it has no path
	 */
	default String getResourceName() {
		String path = getResourcePath();
		return path == null ? null : path.substring(path.lastIndexOf('/') + 1);
	}

	/**
	 * Returns the real location of this resource, with every symbolic link on its
	 * path resolved, as it is at the time of the call.
	 *
	 * @return the real path, or {@code null} when the resource has no path, does
	 *         not exist, or its path cannot be resolved
	 */
	default Path getRealPath() {
		String path = getResourcePath();
		if (path == null) return null;

		try {
			return Paths.get(path).toRealPath();
		} catch (IOException | InvalidPathException e) {
			return null;
		}
	}

	/**
	 * Returns whether the real location of this resource lies at or under the given
	 * real path, so a resource reached through a link that leads elsewhere is not
	 * taken to be within it.
	 *
	 * @param realRoot a real path, as {@link #getRealPath()} returns
	 * @return true if this resource exists and its real location is under {@code realRoot}
	 */
	default boolean isWithin(Path realRoot) {
		Path real = getRealPath();
		return realRoot != null && real != null && real.startsWith(realRoot);
	}
}
