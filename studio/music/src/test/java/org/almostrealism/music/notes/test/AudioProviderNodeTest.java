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

package org.almostrealism.music.notes.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.almostrealism.audio.data.DelegateWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.music.notes.AudioProviderNode;
import org.almostrealism.music.notes.NoteAudioNode;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

/** Checks the file an {@link AudioProviderNode} reports its audio comes from. */
public class AudioProviderNodeTest extends TestSuiteBase {
	/** Holds the file the nodes refer to. */
	@Rule
	public TemporaryFolder folder = new TemporaryFolder();

	/** A node for a whole file and a node for a slice of it both report that file. */
	@Test(timeout = 30000)
	public void nodeReportsItsFile() throws IOException {
		File file = folder.newFile("kick.wav");
		Files.write(file.toPath(), new byte[] { 1, 2, 3 });
		FileWaveDataProvider provider = new FileWaveDataProvider(file);

		AudioProviderNode whole = AudioProviderNode.create(provider);
		Assert.assertFalse(whole.isDelegate());
		Assert.assertEquals(file.getPath(), whole.getResourcePath());
		Assert.assertEquals("kick.wav", whole.getResourceName());

		AudioProviderNode slice = AudioProviderNode.create(new DelegateWaveDataProvider(provider, 40, 10));
		Assert.assertTrue(slice.isDelegate());
		Assert.assertEquals(file.getPath(), slice.getResourcePath());
		Assert.assertEquals("kick.wav", slice.getResourceName());
	}

	/**
	 * What a node derives from its name is not written to its JSON form, so a mapper
	 * that rejects unknown properties reads back what it wrote.
	 */
	@Test(timeout = 30000)
	public void derivedPathIsNotPartOfTheJson() throws IOException {
		AudioProviderNode node = new AudioProviderNode();
		node.setName("/samples/kick.wav");
		node.setIdentifier("kick");

		ObjectMapper mapper = new ObjectMapper();
		String json = mapper.writeValueAsString(node);
		Assert.assertFalse(json, json.contains("resource"));
		Assert.assertFalse(json, json.contains("realPath"));

		NoteAudioNode read = mapper.readValue(json, NoteAudioNode.class);
		Assert.assertEquals("/samples/kick.wav", read.getName());
		Assert.assertEquals("kick", read.getIdentifier());
	}

	/** A node that has not been given a name reports no file. */
	@Test(timeout = 30000)
	public void uninitializedNodeHasNoFile() {
		AudioProviderNode node = new AudioProviderNode();
		Assert.assertNull(node.getResourcePath());
		Assert.assertNull(node.getResourceName());
	}
}
