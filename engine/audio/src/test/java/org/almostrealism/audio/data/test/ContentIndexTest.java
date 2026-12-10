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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.ContentIndex;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Map;

/**
 * Verifies that {@link ContentIndex#put(String, File)} indexes a single file as
 * it is added, so a content lookup finds it before the whole index is rebuilt,
 * while keeping the generation counter meaningful — it advances only when an
 * entry is actually added.
 */
public class ContentIndexTest extends TestSuiteBase {

	/**
	 * Indexing one file makes it resolvable immediately, even when nothing was
	 * indexed before, and advances the generation so a derivation can tell the
	 * index moved on.
	 */
	@Test(timeout = 60000)
	public void putIndexesASingleFileAndAdvancesGeneration() throws IOException {
		ContentIndex index = new ContentIndex();
		Assert.assertFalse(index.isPresent());

		File file = newFile();
		long before = index.getGeneration();
		index.put("id-a", file);

		Assert.assertTrue(index.isPresent());
		Assert.assertEquals(file, index.fileFor("id-a"));
		Assert.assertEquals(before + 1, index.getGeneration());
		Assert.assertEquals(1, index.size());
	}

	/**
	 * Indexing an identifier that is already present keeps the file it already
	 * names and does not advance the generation, so a derivation is not told the
	 * index moved on when it did not.
	 */
	@Test(timeout = 60000)
	public void putDoesNotReplaceOrAdvanceForAnIndexedIdentifier() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		File second = newFile();

		index.put("id-a", first);
		long after = index.getGeneration();

		index.put("id-a", second);

		Assert.assertEquals(first, index.fileFor("id-a"));
		Assert.assertEquals(after, index.getGeneration());
	}

	/**
	 * A blank identifier, an absent file, or a null argument indexes nothing and
	 * leaves the generation untouched.
	 */
	@Test(timeout = 60000)
	public void putIgnoresUnindexableInput() throws IOException {
		ContentIndex index = new ContentIndex();
		long before = index.getGeneration();

		index.put("   ", newFile());
		index.put("id-missing", new File("/does/not/exist.wav"));
		index.put(null, newFile());
		index.put("id-null-file", null);

		Assert.assertFalse(index.isPresent());
		Assert.assertEquals(before, index.getGeneration());
	}

	/**
	 * When the file an identifier already names has gone — deleted, or the same
	 * content moved to a new path — a later {@link ContentIndex#put} replaces the
	 * stale mapping with the current file and advances the generation, so the
	 * promised immediate lookup keeps working instead of resolving to nothing.
	 */
	@Test(timeout = 60000)
	public void putReplacesAStaleEntryWhoseFileIsGone() throws IOException {
		ContentIndex index = new ContentIndex();
		File first = newFile();
		index.put("id-a", first);
		long after = index.getGeneration();

		Assert.assertTrue(first.delete());
		Assert.assertNull(index.fileFor("id-a"));

		File second = newFile();
		index.put("id-a", second);

		Assert.assertEquals(second, index.fileFor("id-a"));
		Assert.assertEquals(after + 1, index.getGeneration());
		Assert.assertEquals(1, index.size());
	}

	/**
	 * When a file is re-indexed under a new identifier — its content changed, so it
	 * now names different content — the prior identifier that still pointed at that
	 * same path is dropped, so a content lookup never resolves to a file whose
	 * content no longer matches. The generation advances and only the current
	 * mapping survives.
	 */
	@Test(timeout = 60000)
	public void putDropsAPriorIdentifierForTheSameFile() throws IOException {
		ContentIndex index = new ContentIndex();
		File file = newFile();

		index.put("id-old", file);
		long after = index.getGeneration();

		index.put("id-new", file);

		Assert.assertNull(index.fileFor("id-old"));
		Assert.assertEquals(file, index.fileFor("id-new"));
		Assert.assertEquals(1, index.size());
		Assert.assertEquals(after + 1, index.getGeneration());
	}

	/**
	 * A file added after a wholesale {@link ContentIndex#replace} joins the
	 * existing entries rather than discarding them.
	 */
	@Test(timeout = 60000)
	public void putAddsToAnExistingIndex() throws IOException {
		ContentIndex index = new ContentIndex();
		File existing = newFile();
		index.replace(Map.of("id-a", existing));

		File added = newFile();
		index.put("id-b", added);

		Assert.assertEquals(existing, index.fileFor("id-a"));
		Assert.assertEquals(added, index.fileFor("id-b"));
		Assert.assertEquals(2, index.size());
	}

	/** Creates a temporary file that exists, so it can be indexed. */
	private static File newFile() throws IOException {
		File file = File.createTempFile("content-index-test", ".wav");
		file.deleteOnExit();
		return file;
	}
}
