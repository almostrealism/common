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

/**
 * A set of files that a {@link ContentGroups} index recorded under one content
 * identifier, which is to say files that held the same bytes when they were
 * indexed. A group is a snapshot: a member can be deleted or changed after the
 * group was read.
 *
 * @param identifier the content identifier the files share
 * @param files      the files, never modified after construction
 */
public record ContentGroup(String identifier, List<File> files) {
	/**
	 * Copies {@code files}, so the group cannot change after it is created.
	 *
	 * @param identifier the content identifier the files share
	 * @param files      the files
	 */
	public ContentGroup {
		files = List.copyOf(files);
	}
}
