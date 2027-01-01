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

package org.almostrealism.studio.persistence.test;

import org.apache.commons.codec.digest.DigestUtils;
import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.WavFile;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.FileWaveDataProvider;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.audio.midi.MidiNotes;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.persistence.test.support.LogSpectrumFeatureProvider;
import org.almostrealism.studio.persistence.AudioLayerGroupLibrary;
import org.almostrealism.studio.persistence.AudioLayerPitch;
import org.almostrealism.studio.persistence.ProtobufLayerGroupStore;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Round-trip tests for {@link AudioLayerGroupLibrary}: saving a staged
 * {@link Audio.AudioLayerGroup} into the library, the semantic-index invariant,
 * the WAV-copy collision policy, and all-or-nothing rollback.
 *
 * <p>The save algorithm must (a) route every audio member into the main details
 * store so it is searchable in the semantic index, (b) rewrite each saved
 * layer's inline {@code audio} payload to a slim {@code audio_ref}, and (c)
 * write the slim group; reloading the stores (simulating a restart) must return
 * the same group with the same layers, members still present in the index.</p>
 *
 * @see AudioLayerGroupLibrary
 * @see ProtobufLayerGroupStore
 */
public class AudioLayerGroupLibraryTest extends TestSuiteBase {

	/** Sample rate for generated audio in Hz (matches {@link DiskStoreAudioLibraryTest.SimpleFeatureProvider}). */
	private static final int SAMPLE_RATE = 44100;

	/** Duration of each generated sample in seconds. */
	private static final double SAMPLE_DURATION = 0.25;

	/** Root temporary directory for the test, removed during teardown. */
	private Path tempDir;
	/** The user-selected library folder into which member WAVs are copied. */
	private Path libraryRoot;
	/** Directory backing the {@link ProtobufWaveDetailsStore}. */
	private Path storeDir;
	/** Directory backing the {@link ProtobufLayerGroupStore}. */
	private Path groupDir;
	/** Source directory holding the staged WAV files. */
	private Path stagingDir;

	/**
	 * Creates the temporary directory layout used by each test.
	 *
	 * @throws IOException if directory creation fails
	 */
	@Before
	public void setUp() throws IOException {
		tempDir = Files.createTempDirectory("layer-group-library-test");
		libraryRoot = tempDir.resolve("library");
		storeDir = tempDir.resolve("library-store");
		groupDir = tempDir.resolve("library-store").resolve("groups");
		stagingDir = tempDir.resolve("staging");
		Files.createDirectories(libraryRoot);
		Files.createDirectories(stagingDir);
	}

	/**
	 * Recursively deletes the test's temporary directory.
	 *
	 * @throws IOException if directory traversal fails
	 */
	@After
	public void tearDown() throws IOException {
		if (tempDir != null && Files.exists(tempDir)) {
			try (Stream<Path> walk = Files.walk(tempDir)) {
				walk.sorted(Comparator.reverseOrder())
						.map(Path::toFile)
						.forEach(File::delete);
			}
		}
	}

	/**
	 * Full round-trip: a staged group with three audio layers and one MIDI
	 * layer saves so that (a) every audio member is retrievable and searchable
	 * by identifier in the semantic index, (b) each saved layer is rewritten to
	 * {@code audio_ref}, the MIDI layer untouched, and (c) the slim group is
	 * stored. Reloading the stores returns the same group with the same layers
	 * and members still indexed.
	 */
	@Test(timeout = 180000)
	public void roundTripSaveGroup() throws Exception {
		File w0 = stagingWav("layerA", 220.0);
		File w1 = stagingWav("layerB", 440.0);
		File w2 = stagingWav("layerC", 880.0);
		Map<String, File> sources = new HashMap<>();
		sources.put("layerA", w0);
		sources.put("layerB", w1);
		sources.put("layerC", w2);

		String idA = identifier(w0);
		String idB = identifier(w1);
		String idC = identifier(w2);

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("20260613-100000_Alchemy_abcd1234")
				.addLayers(audioLayer("layerA", idA))
				.addLayers(audioLayer("layerB", idB))
				.addLayers(midiLayer("layerMidi"))
				.addLayers(audioLayer("layerC", idC))
				.build();

		Ctx ctx = open();
		try {
			Optional<String> key = ctx.coordinator.includeGroup(group, byLayerId(sources));
			Assert.assertTrue("Group save should succeed", key.isPresent());
			Assert.assertEquals(group.getKey(), key.get());

			// (a) Each audio member is in the semantic index, searchable by id.
			for (String id : List.of(idA, idB, idC)) {
				assertIndexed(ctx, id);
			}

			// (b)/(c) The stored slim group rewrites audio layers to audio_ref
			// and leaves the MIDI layer untouched.
			Audio.AudioLayerGroup stored = ctx.groupStore.get(group.getKey());
			Assert.assertNotNull("Group should be in the group store", stored);
			assertSlimLayers(stored, Map.of("layerA", idA, "layerB", idB, "layerC", idC));
			Audio.AudioLayer midi = layerById(stored, "layerMidi");
			Assert.assertTrue("MIDI layer must be untouched", midi.hasMidi());
		} finally {
			ctx.close();
		}

		// Simulate restart: reopen the stores and verify persistence.
		Ctx reopened = open();
		try {
			Audio.AudioLayerGroup stored = reopened.groupStore.get(group.getKey());
			Assert.assertNotNull("Group should survive reload", stored);
			assertSlimLayers(stored, Map.of("layerA", idA, "layerB", idB, "layerC", idC));
			Assert.assertEquals(4, stored.getLayersCount());

			for (String id : List.of(idA, idB, idC)) {
				Assert.assertTrue("Member " + id + " should survive reload",
						reopened.store.containsKey(id));
				Assert.assertNotNull("Member " + id + " should resolve to a library file",
						reopened.library.find(id));
			}
		} finally {
			reopened.close();
		}
	}

	/**
	 * Collision policy — same MD5: saving a group whose member WAV already
	 * occupies {@code <md5>.wav} is a no-op copy and still succeeds, without
	 * duplicating the index entry.
	 */
	@Test(timeout = 180000)
	public void collisionSameMd5IsNoOp() throws Exception {
		File w0 = stagingWav("only", 330.0);
		String id = identifier(w0);
		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("same-md5-group")
				.addLayers(audioLayer("only", id))
				.build();

		Ctx ctx = open();
		try {
			Assert.assertTrue(ctx.coordinator.includeGroup(group, byLayerId(Map.of("only", w0))).isPresent());
			Assert.assertTrue("Target WAV should exist", new File(libraryRoot.toFile(), id + ".wav").isFile());

			// Saving the same group again: target already present with same MD5.
			Assert.assertTrue("Re-save with identical MD5 should succeed",
					ctx.coordinator.includeGroup(group, byLayerId(Map.of("only", w0))).isPresent());
			Assert.assertTrue(ctx.store.containsKey(id));
		} finally {
			ctx.close();
		}
	}

	/**
	 * Collision policy — different MD5 at the same target name: the save fails
	 * rather than overwriting a user-curated file, the existing file is left
	 * untouched, and nothing is added to the index or the group store.
	 */
	@Test(timeout = 180000)
	public void collisionDifferentMd5IsError() throws Exception {
		File source = stagingWav("src", 200.0);
		String id = identifier(source);

		// Pre-place a DIFFERENT file at <md5>.wav (its real content hashes to
		// something other than id).
		File occupant = new File(libraryRoot.toFile(), id + ".wav");
		File other = stagingWav("other", 7000.0);
		Files.copy(other.toPath(), occupant.toPath());
		String occupantContentHash = identifier(occupant);
		Assert.assertNotEquals("Occupant must hash differently from the target name",
				id, occupantContentHash);
		byte[] before = Files.readAllBytes(occupant.toPath());

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("collision-group")
				.addLayers(audioLayer("src", id))
				.build();

		Ctx ctx = open();
		try {
			Optional<String> key = ctx.coordinator.includeGroup(group, byLayerId(Map.of("src", source)));
			Assert.assertTrue("Save must fail on a different-MD5 collision", key.isEmpty());

			Assert.assertArrayEquals("Existing file must be left untouched",
					before, Files.readAllBytes(occupant.toPath()));
			Assert.assertFalse("No index entry should be added", ctx.store.containsKey(id));
			Assert.assertNull("No group should be stored", ctx.groupStore.get(group.getKey()));
		} finally {
			ctx.close();
		}
	}

	/**
	 * All-or-nothing rollback: when a later member cannot be written, every WAV
	 * and index entry added earlier in the call is undone and no group is stored.
	 */
	@Test(timeout = 180000)
	public void allOrNothingRollback() throws Exception {
		File good = stagingWav("good", 261.0);
		String goodId = identifier(good);

		Map<String, File> sources = new HashMap<>();
		sources.put("good", good);
		// "bad" resolves to a non-existent WAV, forcing a mid-group failure.
		sources.put("bad", new File(stagingDir.toFile(), "missing.wav"));

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("rollback-group")
				.addLayers(audioLayer("good", goodId))
				.addLayers(audioLayer("bad", "deadbeef"))
				.build();

		Ctx ctx = open();
		try {
			Optional<String> key = ctx.coordinator.includeGroup(group, byLayerId(sources));
			Assert.assertTrue("Save must fail when a member WAV is missing", key.isEmpty());

			Assert.assertFalse("First member's index entry must be rolled back",
					ctx.store.containsKey(goodId));
			Assert.assertFalse("First member's WAV must be rolled back",
					new File(libraryRoot.toFile(), goodId + ".wav").exists());
			Assert.assertNull("No group should be stored", ctx.groupStore.get(group.getKey()));
		} finally {
			ctx.close();
		}
	}

	/**
	 * A rolled-back save also undoes the file-index entries it made: each member
	 * it wrote is indexed as it is stored, and once rollback deletes that file the
	 * index must forget it, so repeated failed saves under different names do not
	 * accumulate paths to files that are gone.
	 */
	@Test(timeout = 180000)
	public void rollbackForgetsTheFilesItIndexed() throws Exception {
		File good = stagingWav("good", 261.0);
		String goodId = identifier(good);

		Map<String, File> sources = new HashMap<>();
		sources.put("good", good);
		sources.put("bad", new File(stagingDir.toFile(), "missing.wav"));

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("rollback-index-group")
				.addLayers(audioLayer("good", goodId))
				.addLayers(audioLayer("bad", "deadbeef"))
				.build();

		Ctx ctx = open();
		try {
			Assert.assertEquals("The library starts empty", 0, ctx.library.indexFiles());

			for (String name : List.of("first-try.wav", "second-try.wav")) {
				File target = new File(libraryRoot.toFile(), name);
				Optional<String> key = ctx.coordinator.includeGroup(group,
						byLayerId(sources), layer -> target);
				Assert.assertTrue("Save must fail when a member WAV is missing", key.isEmpty());
				Assert.assertFalse("The written member must be deleted by rollback", target.exists());
			}

			Assert.assertEquals("Rolled-back saves must leave nothing in the file index",
					0, ctx.library.getIndexedFileCount());
			Assert.assertTrue("No path may stay recorded for the rolled-back content",
					ctx.library.getContentGroups().duplicateGroups().isEmpty());
			Assert.assertNull("The rolled-back content must not resolve",
					ctx.library.indexedFileFor(goodId));
		} finally {
			ctx.close();
		}
	}

	/**
	 * A save that fails after its members are indexed takes back exactly the
	 * index entries it added, and no others.
	 *
	 * <p>The library already holds a claimed member, and the group store already
	 * holds a group whose member's file was lost. That file is then put back into
	 * the library folder without the library indexing it. A save is made of a
	 * group reusing the claimed member, naming the put-back file as the target of
	 * its own copy of that content, and adding one new member; the group store
	 * refuses to write it, so the save fails only after all three members have
	 * been indexed. Indexing the put-back file was this save's doing, so once it
	 * fails the file must not stay claimed by the older group; the claimed member
	 * was indexed before, so it must stay claimed.</p>
	 */
	@Test(timeout = 180000)
	public void failedSaveForgetsOnlyTheFilesItFirstIndexed() throws Exception {
		File kept = stagingWav("kept", 220.0);
		String keptId = identifier(kept);
		File returned = stagingWav("returned", 330.0);
		String returnedId = identifier(returned);
		File fresh = stagingWav("fresh", 550.0);
		String freshId = identifier(fresh);

		Audio.AudioLayerGroup lost = Audio.AudioLayerGroup.newBuilder()
				.setKey("lost-member")
				.addLayers(Audio.AudioLayer.newBuilder()
						.setLayerId("returned")
						.setAudioRef(returnedId))
				.build();

		Audio.AudioLayerGroup failing = Audio.AudioLayerGroup.newBuilder()
				.setKey("refused")
				.addLayers(audioLayer("kept", keptId))
				.addLayers(audioLayer("returned", returnedId))
				.addLayers(audioLayer("fresh", freshId))
				.build();

		File keptFile = new File(libraryRoot.toFile(), "kept.wav");
		File returnedFile = new File(libraryRoot.toFile(), "returned.wav");
		File freshFile = new File(libraryRoot.toFile(), "fresh.wav");

		Ctx ctx = new Ctx(true, failing.getKey());

		try {
			Optional<String> keptKey = ctx.coordinator.includeGroup(
					Audio.AudioLayerGroup.newBuilder()
							.setKey("kept-group")
							.addLayers(audioLayer("kept", keptId))
							.build(),
					byLayerId(Map.of("kept", kept)), layer -> keptFile);
			Assert.assertTrue("The first group should save", keptKey.isPresent());
			ctx.groupStore.put(lost);
			ctx.rescan();

			// Put back after the rescan, so the library has not indexed it
			Files.copy(returned.toPath(), returnedFile.toPath());
			Assert.assertNull("The put-back file starts unindexed",
					ctx.library.indexedFileFor(returnedId));

			Set<String> claimedBefore = ctx.coordinator.claimedPaths();
			Assert.assertEquals("Only the saved member is claimed before the failed save",
					Set.of(keptFile.getCanonicalPath()), claimedBefore);

			Map<String, File> targets = Map.of("kept", keptFile,
					"returned", returnedFile, "fresh", freshFile);
			Optional<String> key = ctx.coordinator.includeGroup(failing,
					byLayerId(Map.of("kept", kept, "returned", returned, "fresh", fresh)),
					layer -> targets.get(layer.getLayerId()));
			Assert.assertTrue("The save must fail when the group store refuses it", key.isEmpty());
			Assert.assertNull("No group should be stored", ctx.groupStore.get(failing.getKey()));

			Set<String> claimed = ctx.coordinator.claimedPaths();
			Assert.assertEquals("A failed save must leave exactly the claims there were before it",
					claimedBefore, claimed);
			Assert.assertFalse("The file the failed save first indexed must not stay claimed",
					claimed.contains(returnedFile.getCanonicalPath()));
			Assert.assertNull("The file the failed save first indexed must be forgotten",
					ctx.library.indexedFileFor(returnedId));
			Assert.assertTrue("The put-back file was not written by the save and must remain",
					returnedFile.isFile());

			Assert.assertFalse("The member the failed save wrote must be deleted", freshFile.exists());
			Assert.assertNull("The member the failed save wrote must be forgotten",
					ctx.library.indexedFileFor(freshId));
			Assert.assertFalse("The member the failed save analysed must leave the store",
					ctx.store.containsKey(freshId));

			File keptResolved = ctx.library.indexedFileFor(keptId);
			Assert.assertNotNull("The member indexed before the save must stay indexed", keptResolved);
			Assert.assertEquals("The member indexed before the save must resolve as before",
					keptFile.getCanonicalFile(), keptResolved.getCanonicalFile());
			Assert.assertTrue("The member indexed before the save must stay claimed",
					claimed.contains(keptFile.getCanonicalPath()));
			Assert.assertTrue("The member analysed before the save must stay in the store",
					ctx.store.containsKey(keptId));
		} finally {
			ctx.close();
		}
	}

	/**
	 * A path a rolled-back save wrote, indexed and analysed, then deleted, can be
	 * written again by a later save with different audio. The content identity
	 * cached for that path must not outlive the file it described: the later
	 * save has to index and analyse the new bytes under their own identifier,
	 * so the group's {@code audio_ref} resolves to the file that holds them.
	 */
	@Test(timeout = 180000)
	public void reusedTargetPathIsIdentifiedByItsNewContent() throws Exception {
		File first = stagingWav("first", 261.0);
		String firstId = identifier(first);
		File second = stagingWav("second", 392.0);
		String secondId = identifier(second);
		Assert.assertNotEquals("The two takes must differ", firstId, secondId);

		File target = new File(libraryRoot.toFile(), "take.wav");

		Map<String, File> failing = new HashMap<>();
		failing.put("take", first);
		failing.put("bad", new File(stagingDir.toFile(), "missing.wav"));

		Audio.AudioLayerGroup failed = Audio.AudioLayerGroup.newBuilder()
				.setKey("failed-take")
				.addLayers(audioLayer("take", firstId))
				.addLayers(audioLayer("bad", "deadbeef"))
				.build();

		Audio.AudioLayerGroup kept = Audio.AudioLayerGroup.newBuilder()
				.setKey("kept-take")
				.addLayers(audioLayer("take", secondId))
				.build();

		Ctx ctx = open();
		try {
			Assert.assertEquals("The library starts empty", 0, ctx.library.indexFiles());

			Assert.assertTrue("The first save must fail when a member WAV is missing",
					ctx.coordinator.includeGroup(failed, byLayerId(failing), layer -> target).isEmpty());
			Assert.assertFalse("Rollback must delete the written member", target.exists());

			Optional<String> key = ctx.coordinator.includeGroup(kept,
					byLayerId(Map.of("take", second)), layer -> target);
			Assert.assertTrue("The second save should succeed", key.isPresent());
			Assert.assertEquals("The second save must write its own audio to the reused path",
					secondId, DigestUtils.md5Hex(
							Files.readAllBytes(target.toPath())));

			assertSlimLayers(ctx.groupStore.get(key.get()), Map.of("take", secondId));
			File resolved = ctx.library.indexedFileFor(secondId);
			Assert.assertNotNull("The new content must be indexed under its own identifier", resolved);
			Assert.assertEquals("The new content must resolve to the reused path",
					target.getCanonicalFile(), resolved.getCanonicalFile());
			Assert.assertNull("The rolled-back content must not resolve to the reused path",
					ctx.library.indexedFileFor(firstId));
			Assert.assertNotNull("The new content must be analysed under its own identifier",
					ctx.library.get(secondId));
		} finally {
			ctx.close();
		}
	}

	/**
	 * A source WAV rewritten in place with different audio, at a path whose
	 * identity was read before the rewrite, is identified by the bytes it holds
	 * when the group is saved. The member's {@code audio_ref}, the file written
	 * to the library and the record analysed all name the new content, rather
	 * than recording the new bytes under the identity cached for the old ones.
	 */
	@Test(timeout = 180000)
	public void rewrittenSourceIsIdentifiedByItsCurrentContent() throws Exception {
		File source = stagingWav("rewritten", 261.0);
		String oldId = identifier(source);
		stagingWav("rewritten", 392.0);
		String newId = DigestUtils.md5Hex(Files.readAllBytes(source.toPath()));
		Assert.assertNotEquals("The rewrite must change the content", oldId, newId);

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("rewritten-source")
				.addLayers(audioLayer("take", newId))
				.build();

		Ctx ctx = open();
		try {
			Optional<String> key = ctx.coordinator.includeGroup(group,
					byLayerId(Map.of("take", source)), null);
			Assert.assertTrue("The save should succeed", key.isPresent());

			assertSlimLayers(ctx.groupStore.get(key.get()), Map.of("take", newId));
			File resolved = ctx.library.indexedFileFor(newId);
			Assert.assertNotNull("The new content must be indexed under its own identifier", resolved);
			Assert.assertEquals("The indexed file must hold the new content",
					newId, DigestUtils.md5Hex(Files.readAllBytes(resolved.toPath())));
			Assert.assertNull("The old content must not be recorded", ctx.library.indexedFileFor(oldId));
		} finally {
			ctx.close();
		}
	}

	/**
	 * A target path that already exists is identified by the bytes it holds now,
	 * not by an identity cached for an earlier file at that path. The path held
	 * take A (and its identity was read), was then overwritten with take B, and
	 * this save wants A at the same path: the collision check must see B, refuse
	 * the save and leave B untouched, rather than accepting the stale A and
	 * recording B's audio under A's reference.
	 */
	@Test(timeout = 180000)
	public void overwrittenTargetIsCheckedByItsCurrentContent() throws Exception {
		File takeA = stagingWav("take-a", 261.0);
		String idA = identifier(takeA);
		File takeB = stagingWav("take-b", 392.0);
		String idB = identifier(takeB);
		Assert.assertNotEquals("The two takes must differ", idA, idB);

		File target = new File(stagingDir.toFile(), "placed/take.wav");
		Files.createDirectories(target.getParentFile().toPath());

		Files.copy(takeA.toPath(), target.toPath());
		Assert.assertEquals("The path first holds take A", idA, identifier(target));
		Files.copy(takeB.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
		byte[] before = Files.readAllBytes(target.toPath());
		Assert.assertEquals("The path now holds take B", idB, DigestUtils.md5Hex(before));

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("overwritten-take")
				.addLayers(audioLayer("take", idA))
				.build();

		Ctx ctx = open();
		try {
			Optional<String> key = ctx.coordinator.includeGroup(group,
					byLayerId(Map.of("take", takeA)), layer -> target);
			Assert.assertTrue("The save must fail: the path holds take B, not take A", key.isEmpty());
			Assert.assertArrayEquals("Take B must be left untouched",
					before, Files.readAllBytes(target.toPath()));
			Assert.assertFalse("Take A must not be recorded", ctx.store.containsKey(idA));
			Assert.assertNull("No group should be stored", ctx.groupStore.get(group.getKey()));
		} finally {
			ctx.close();
		}
	}

	/**
	 * A member the library already indexes is reused only while the indexed file
	 * still holds its content. Take A is indexed at a library path, that path is
	 * then overwritten with take B, and a group needing A is saved: the indexed
	 * path must not be reused (that would record B's bytes under A's reference).
	 * A is placed at a fresh target instead, B is left untouched, and the index
	 * names each take by the file that actually holds it.
	 */
	@Test(timeout = 180000)
	public void overwrittenIndexedFileIsNotReused() throws Exception {
		File takeA = stagingWav("indexed-a", 261.0);
		String idA = identifier(takeA);
		File takeB = stagingWav("indexed-b", 392.0);
		String idB = identifier(takeB);
		Assert.assertNotEquals("The two takes must differ", idA, idB);

		File indexed = new File(libraryRoot.toFile(), "take.wav");

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("overwritten-indexed-take")
				.addLayers(audioLayer("take", idA))
				.build();

		Ctx ctx = open();
		try {
			Files.copy(takeA.toPath(), indexed.toPath());
			Assert.assertEquals("The path is indexed as take A", idA, ctx.library.indexFile(indexed));

			Files.copy(takeB.toPath(), indexed.toPath(), StandardCopyOption.REPLACE_EXISTING);
			byte[] before = Files.readAllBytes(indexed.toPath());
			Assert.assertEquals("The path now holds take B", idB, DigestUtils.md5Hex(before));

			Optional<String> key = ctx.coordinator.includeGroup(group, byLayerId(Map.of("take", takeA)));
			Assert.assertTrue("The save should place take A afresh", key.isPresent());
			assertSlimLayers(ctx.groupStore.get(key.get()), Map.of("take", idA));

			Assert.assertArrayEquals("Take B must be left untouched",
					before, Files.readAllBytes(indexed.toPath()));

			File resolvedA = ctx.library.indexedFileFor(idA);
			Assert.assertNotNull("Take A must be indexed", resolvedA);
			Assert.assertNotEquals("Take A must not resolve to the overwritten path",
					indexed.getCanonicalFile(), resolvedA.getCanonicalFile());
			Assert.assertEquals("Take A must resolve to a file holding take A",
					idA, DigestUtils.md5Hex(Files.readAllBytes(resolvedA.toPath())));

			File resolvedB = ctx.library.indexedFileFor(idB);
			Assert.assertNotNull("The overwritten path must be indexed under take B", resolvedB);
			Assert.assertEquals("Take B must resolve to the overwritten path",
					indexed.getCanonicalFile(), resolvedB.getCanonicalFile());

			Assert.assertNotNull("Take A must be analysed under its own identifier", ctx.library.get(idA));
		} finally {
			ctx.close();
		}
	}

	// ── Assertions ────────────────────────────────────────────────────────

	/** Asserts a member is retrievable and searchable by identifier in the semantic index. */
	private void assertIndexed(Ctx ctx, String id) {
		Assert.assertTrue("Member " + id + " should be in the details store", ctx.store.containsKey(id));
		WaveDetails details = ctx.library.get(id);
		Assert.assertNotNull("Member " + id + " should be retrievable", details);
		Assert.assertNotNull("Member " + id + " should resolve to a library file", ctx.library.find(id));

		PackedCollection embedding = AudioLibrary.computeEmbeddingVector(details);
		Assert.assertNotNull("Member " + id + " should have a similarity embedding", embedding);
		List<WaveDetailsStore.NeighborResult> neighbors = ctx.store.searchNeighbors(embedding, 10);
		boolean found = neighbors.stream().anyMatch(n -> id.equals(n.identifier()));
		Assert.assertTrue("Member " + id + " should be findable by HNSW similarity search", found);
	}

	/**
	 * A group read back from the store claims nothing until the library it reads
	 * through is indexed.
	 *
	 * <p>Claims are resolved through the identifier index, which is what lets
	 * them be asked for while a tree is being built without that question
	 * re-entering the build. The cost is that the answer is empty until the
	 * index exists, and a caller that asks too early is told — accurately — that
	 * nothing is claimed. (A group saved in this session is different: the save
	 * indexes its members as it writes them.)</p>
	 *
	 * <p>This is a live ordering hazard rather than a theoretical one, because
	 * the walk that builds the index is the walk that builds the tree: anything
	 * asking during it asks an empty index. A caller that then keeps the answer
	 * shows every claimed member as a loose file, and shows every group at the
	 * root, since a group with no findable members has nowhere else to go. What
	 * makes it recoverable is that indexing is a change in generation, so the
	 * claims are worked out again rather than staying empty — but only for
	 * whoever asks again afterwards.</p>
	 */
	@Test(timeout = 180000)
	public void nothingIsClaimedUntilTheLibraryIsIndexed() throws Exception {
		File wav = stagingWav("layerA", 220.0);
		String id = identifier(wav);

		Audio.AudioLayerGroup group = Audio.AudioLayerGroup.newBuilder()
				.setKey("20260613-100000_Alchemy_abcd1234")
				.addLayers(audioLayer("layerA", id))
				.build();

		Ctx saving = open();

		try {
			Assert.assertTrue("Group save should succeed",
					saving.coordinator.includeGroup(group, byLayerId(Map.of("layerA", wav)))
							.isPresent());
		} finally {
			saving.close();
		}

		Ctx ctx = open();

		try {
			Assert.assertTrue("An unindexed library claims nothing",
					ctx.coordinator.claimedPaths().isEmpty());

			ctx.library.indexFiles();

			Assert.assertFalse("Indexing must make the claim visible",
					ctx.coordinator.claimedPaths().isEmpty());
		} finally {
			ctx.close();
		}
	}

	/**
	 * Every file a saved capture writes is claimed once the library has been
	 * refreshed, even when the claims were worked out (and cached) before the
	 * save.
	 *
	 * <p>Mirrors what a client application does when a capture is added to the library: each
	 * member is written to a readable name chosen the way a client application chooses it
	 * ({@link #availableFile}), and the library is then refreshed. A member
	 * that is not claimed gets a loose row of its own in the library tree as
	 * well as its row under the group.</p>
	 */
	@Test(timeout = 180000)
	public void captureMembersAreClaimedAfterRefresh() throws Exception {
		Ctx ctx = new Ctx(true);

		try {
			ctx.rescan();
			Assert.assertTrue("Nothing is claimed before any group is saved",
					ctx.coordinator.claimedPaths().isEmpty());

			saveCapture(ctx, captureSources("Synth", "C3", 130.8, "D#3", 155.6,
					"G3", 196.0, "A#3", 233.1));
			ctx.rescan();

			assertEveryLibraryFileClaimed(ctx, 4);
		} finally {
			ctx.close();
		}
	}

	/**
	 * Every file a saved capture writes is claimed as soon as the save returns,
	 * without waiting for the library to be refreshed.
	 *
	 * <p>A library tree can be filtered again at any moment — a search does
	 * exactly that — and the refresh that would re-index the library runs
	 * later, on another thread. Anything shown in that window must already
	 * know which files the new group claims.</p>
	 */
	@Test(timeout = 180000)
	public void captureMembersAreClaimedWhenTheSaveReturns() throws Exception {
		Ctx ctx = new Ctx(true);

		try {
			ctx.rescan();
			Assert.assertTrue("Nothing is claimed before any group is saved",
					ctx.coordinator.claimedPaths().isEmpty());

			saveCapture(ctx, captureSources("Synth", "C3", 130.8, "A#3", 233.1));

			assertEveryLibraryFileClaimed(ctx, 2);
		} finally {
			ctx.close();
		}
	}

	/**
	 * A captured sample's pitch is found by its file however the file is named, since the
	 * lookup goes by canonical path; a file nothing was captured to, and no file, have none.
	 */
	@Test(timeout = 180000)
	public void capturedPitchIsFoundHoweverTheFileIsNamed() throws Exception {
		Ctx ctx = new Ctx(true);

		try {
			ctx.rescan();
			saveCapture(ctx, captureSources("Synth", "C3", 130.8, "A#3", 233.1));

			File low = libraryRoot.resolve("Synth C3.wav").toFile();
			File high = libraryRoot.resolve("Synth A#3.wav").toFile();
			KeyPosition<?> c3 = AudioLayerPitch.midiToKeyPosition(MidiNotes.parseNoteName("C3").getAsInt());
			KeyPosition<?> aSharp3 = AudioLayerPitch.midiToKeyPosition(MidiNotes.parseNoteName("A#3").getAsInt());

			Assert.assertEquals(c3, ctx.coordinator.capturedPitch(low));
			Assert.assertEquals(aSharp3, ctx.coordinator.capturedPitch(high));

			File indirect = new File(new File(libraryRoot.toFile(), "."), "Synth C3.wav");
			Assert.assertNotEquals("The two names must differ for this to test anything", low, indirect);
			Assert.assertEquals(c3, ctx.coordinator.capturedPitch(indirect));

			Path link = Files.createSymbolicLink(stagingDir.resolve("link.wav"), low.toPath());
			Assert.assertEquals(c3, ctx.coordinator.capturedPitch(link.toFile()));

			Assert.assertNull(ctx.coordinator.capturedPitch(libraryRoot.resolve("Other C3.wav").toFile()));
			Assert.assertNull(ctx.coordinator.capturedPitch(null));
		} finally {
			ctx.close();
		}
	}

	/**
	 * Members whose content is already in the library are referenced where they
	 * lie, so the save leaves no second copy of them to show as loose rows; and
	 * the copies they reference are claimed as soon as the save returns,
	 * although reusing them changes nothing in the library's index.
	 */
	@Test(timeout = 180000)
	public void captureMembersAlreadyInTheLibraryAreNotCopiedAgain() throws Exception {
		Map<String, File> sources = captureSources("Synth", "C3", 130.8, "A#3", 233.1);
		Path imported = Files.createDirectories(libraryRoot.resolve("Imports"));
		Files.copy(sources.get("Synth C3").toPath(), imported.resolve("take 6.wav"));
		Files.copy(sources.get("Synth A#3").toPath(), imported.resolve("take 7.wav"));

		Ctx ctx = new Ctx(true);

		try {
			ctx.rescan();
			ctx.coordinator.claimedPaths();

			saveCapture(ctx, sources);
			assertEveryLibraryFileClaimed(ctx, 2);

			ctx.rescan();
			assertEveryLibraryFileClaimed(ctx, 2);
		} finally {
			ctx.close();
		}
	}

	/**
	 * Two members of one capture that rendered identical audio are one sound,
	 * so the save writes it once and leaves no unclaimed copy behind.
	 */
	@Test(timeout = 180000)
	public void identicalCaptureMembersLeaveNoUnclaimedCopy() throws Exception {
		Map<String, File> sources = captureSources("Synth", "C3", 130.8, "A#3", 233.1);
		File repeat = stagingDir.resolve("Synth A3.wav").toFile();
		Files.copy(sources.get("Synth A#3").toPath(), repeat.toPath());
		sources.put("Synth A3", repeat);

		Ctx ctx = new Ctx(true);

		try {
			ctx.rescan();
			ctx.coordinator.claimedPaths();

			saveCapture(ctx, sources);
			assertEveryLibraryFileClaimed(ctx, 2);

			ctx.rescan();

			assertEveryLibraryFileClaimed(ctx, 2);
		} finally {
			ctx.close();
		}
	}

	/**
	 * When the file a claimed member resolves to is deleted on disk without the
	 * library being told, the claims follow the member to the copy of its content
	 * that remains, rather than going on naming the deleted file. The claims were
	 * worked out (and cached) while the deleted file was still there, and nothing
	 * re-indexes the library in between.
	 */
	@Test(timeout = 180000)
	public void claimsFollowAMemberWhoseFileIsDeleted() throws Exception {
		Ctx ctx = open();

		try {
			ctx.rescan();
			saveCapture(ctx, captureSources("Synth", "C3", 130.8));
			File member = libraryRoot.resolve("Synth C3.wav").toFile();
			Assert.assertTrue("The capture member is written to the library", member.isFile());

			File copy = libraryRoot.resolve("Synth C3 copy.wav").toFile();
			Files.copy(member.toPath(), copy.toPath());
			Assert.assertEquals(identifier(member), ctx.library.indexFile(copy));

			Assert.assertEquals("The member resolves to the file the capture wrote",
					Set.of(member.getCanonicalPath()), ctx.coordinator.claimedPaths());

			String copyPath = copy.getCanonicalPath();
			Assert.assertTrue(member.delete());

			Assert.assertEquals("The claims follow the member to its remaining copy",
					Set.of(copyPath), ctx.coordinator.claimedPaths());
		} finally {
			ctx.close();
		}
	}

	/**
	 * Writes one staged WAV per note of a capture and returns them by member
	 * name ({@code "<instrument> <note>"}), the way a client application names capture members.
	 *
	 * @param instrument     the capture's name
	 * @param notesAndPitches alternating note names and frequencies in Hz
	 * @return the staged WAVs, by member name, in note order
	 * @throws IOException if a WAV cannot be written
	 */
	private Map<String, File> captureSources(String instrument, Object... notesAndPitches)
			throws IOException {
		Map<String, File> sources = new LinkedHashMap<>();
		for (int i = 0; i < notesAndPitches.length; i += 2) {
			String member = instrument + " " + notesAndPitches[i];
			sources.put(member, stagingWav(member, (Double) notesAndPitches[i + 1]));
		}
		return sources;
	}

	/**
	 * Saves a capture as a client application does: one audio layer per member, keyed by the
	 * member's name, each written to the library file {@link #availableFile}
	 * picks for that name.
	 *
	 * @param ctx     the open library
	 * @param sources the staged WAVs, by member name
	 */
	private void saveCapture(Ctx ctx, Map<String, File> sources) {
		Audio.AudioLayerGroup.Builder group = Audio.AudioLayerGroup.newBuilder().setKey("Synth");
		sources.forEach((member, wav) -> group.addLayers(audioLayer(member, identifier(wav))));

		Optional<String> key = ctx.coordinator.includeGroup(group.build(), byLayerId(sources),
				layer -> availableFile(layer.getLayerId() + ".wav"));
		Assert.assertTrue("Capture save should succeed", key.isPresent());
	}

	/**
	 * Returns the first unused file in the library root for a name, adding
	 * {@code _0}, {@code _1}, ... before the extension while the name is taken
	 * — the policy of a client application's library UI.
	 *
	 * @param fileName the requested file name, with extension
	 * @return a file in the library root that does not yet exist
	 */
	private File availableFile(String fileName) {
		int dot = fileName.lastIndexOf('.');
		String stem = dot < 0 ? fileName : fileName.substring(0, dot);
		String suffix = dot < 0 ? "" : fileName.substring(dot);

		Path target = libraryRoot.resolve(fileName);
		for (int j = 0; Files.exists(target); j++) {
			target = libraryRoot.resolve(stem + "_" + j + suffix);
		}

		return target.toFile();
	}

	/**
	 * Asserts the library root holds the expected number of audio files and
	 * that the saved groups claim every one of them, comparing canonical paths
	 * of the files a directory listing finds — the form a library tree asks
	 * about.
	 *
	 * @param ctx      the open library
	 * @param expected how many audio files the library root should hold
	 * @throws IOException if the library root cannot be listed
	 */
	private void assertEveryLibraryFileClaimed(Ctx ctx, int expected) throws IOException {
		List<String> listed;
		try (Stream<Path> walk = Files.walk(libraryRoot)) {
			listed = walk.filter(Files::isRegularFile)
					.filter(p -> p.toString().endsWith(".wav"))
					.map(p -> {
						try {
							return p.toFile().getCanonicalPath();
						} catch (IOException e) {
							throw new UncheckedIOException(e);
						}
					})
					.sorted().toList();
		}

		Set<String> claimed = ctx.coordinator.claimedPaths();
		log("Library files: " + listed);
		log("Claimed: " + claimed);

		Assert.assertEquals("Library files " + listed, expected, listed.size());
		for (String path : listed) {
			Assert.assertTrue(path + " is not claimed by any group, so it would also show"
					+ " as a loose row; claimed: " + claimed, claimed.contains(path));
		}
	}

	/** Asserts each named layer was rewritten to {@code audio_ref} with the expected MD5. */
	private void assertSlimLayers(Audio.AudioLayerGroup group, Map<String, String> expectedRefs) {
		for (Map.Entry<String, String> e : expectedRefs.entrySet()) {
			Audio.AudioLayer layer = layerById(group, e.getKey());
			Assert.assertEquals("Layer " + e.getKey() + " should carry an audio_ref",
					Audio.AudioLayer.ContentCase.AUDIO_REF, layer.getContentCase());
			Assert.assertEquals(e.getValue(), layer.getAudioRef());
			Assert.assertFalse("Inline audio must be stripped", layer.hasAudio());
		}
	}

	/**
	 * Returns the layer with the given id, failing the test if absent.
	 *
	 * @param group   the group to search
	 * @param layerId the layer id to find
	 * @return the matching layer
	 */
	private static Audio.AudioLayer layerById(Audio.AudioLayerGroup group, String layerId) {
		for (Audio.AudioLayer layer : group.getLayersList()) {
			if (layerId.equals(layer.getLayerId())) return layer;
		}
		throw new AssertionError("No layer " + layerId);
	}

	// ── Fixtures ──────────────────────────────────────────────────────────

	/** Holds an open library + details store + group store + coordinator. */
	private final class Ctx {
		/** The details store. */
		final ProtobufWaveDetailsStore store;
		/** The audio library backed by {@link #store}. */
		final AudioLibrary library;
		/** The slim group store. */
		final ProtobufLayerGroupStore groupStore;
		/** The group-save coordinator under test. */
		final AudioLayerGroupLibrary coordinator;

		/** The library's file tree, when it is one that keeps its listing; otherwise {@code null}. */
		final ListedRoot listedRoot;

		/**
		 * Opens fresh store, library, group store, and coordinator instances over
		 * a file tree that lists the library root afresh on every walk.
		 */
		Ctx() {
			this(false);
		}

		/**
		 * Opens fresh store, library, group store, and coordinator instances.
		 *
		 * @param keepListing whether the library's file tree keeps its listing of
		 *                    the root until {@link #rescan() rescanned}, as the
		 *                    library tree in a client application does
		 */
		Ctx(boolean keepListing) {
			this(keepListing, null);
		}

		/**
		 * Opens fresh store, library, group store, and coordinator instances,
		 * with a group store that refuses to write the group with the given key.
		 *
		 * @param keepListing whether the library's file tree keeps its listing of
		 *                    the root until {@link #rescan() rescanned}
		 * @param refusedKey  the key of a group whose write fails, so a save of it
		 *                    fails after every member has been stored and indexed;
		 *                    {@code null} refuses nothing
		 */
		Ctx(boolean keepListing, String refusedKey) {
			this.store = new ProtobufWaveDetailsStore(storeDir.toFile());
			this.listedRoot = keepListing ? new ListedRoot(libraryRoot.toFile()) : null;
			this.library = new AudioLibrary(keepListing ? listedRoot
					: new FileWaveDataProviderNode(libraryRoot.toFile()), SAMPLE_RATE, store);
			this.library.getWaveDetailsFactory()
					.setFeatureProvider(new LogSpectrumFeatureProvider(
						DiskStoreAudioLibraryTest.FEATURE_FRAMES,
						DiskStoreAudioLibraryTest.FEATURE_BINS, SAMPLE_RATE, SAMPLE_DURATION));
			this.groupStore = new ProtobufLayerGroupStore(groupDir.toFile()) {
				@Override
				public void put(Audio.AudioLayerGroup group) {
					if (group.getKey().equals(refusedKey)) {
						throw new IllegalStateException("Refusing to write " + refusedKey);
					}

					super.put(group);
				}
			};
			this.coordinator = new AudioLayerGroupLibrary(library, groupStore, libraryRoot.toFile());
		}

		/**
		 * Lists the library again and refreshes it, which re-indexes it — what
		 * a client application does once a capture has been added to the library.
		 */
		void rescan() {
			if (listedRoot != null) listedRoot.reset();
			library.refresh();
		}

		/** Stops the library and closes both stores. */
		void close() {
			library.stop();
			store.close();
			groupStore.close();
		}
	}

	/**
	 * A library root that keeps its listing until {@link #reset() reset}, so a
	 * walk of the library does not see files written since, as with the library
	 * tree in a client application. Only the root's own listing is kept; that is where a
	 * capture's members are written.
	 */
	private static final class ListedRoot extends FileWaveDataProviderNode {
		/** The listing of the root, or {@code null} until it is next asked for. */
		private Collection<FileWaveDataProviderNode> listing;

		/**
		 * Creates a root over the given directory.
		 *
		 * @param root the library directory
		 */
		ListedRoot(File root) {
			super(root);
		}

		@Override
		public synchronized Collection<FileWaveDataProviderNode> getChildren() {
			if (listing == null) listing = super.getChildren();
			return listing;
		}

		/** Discards the listing, so the next walk lists the directory again. */
		synchronized void reset() {
			listing = null;
		}
	}

	/**
	 * Opens a fresh {@link Ctx} over the shared temp directories.
	 *
	 * @return the open context
	 */
	private Ctx open() {
		return new Ctx();
	}

	/**
	 * Builds a per-layer WAV resolver backed by a {@code layer_id -> file} map.
	 *
	 * @param sources mapping from layer id to source WAV file
	 * @return a resolver for use as the {@code wavSource} argument
	 */
	private static Function<Audio.AudioLayer, File> byLayerId(Map<String, File> sources) {
		return layer -> sources.get(layer.getLayerId());
	}

	/** Builds an inline-audio layer carrying only identifier + shape metadata. */
	private static Audio.AudioLayer audioLayer(String layerId, String identifier) {
		Audio.WaveDetailData audio = Audio.WaveDetailData.newBuilder()
				.setIdentifier(identifier)
				.setSampleRate(SAMPLE_RATE)
				.setChannelCount(1)
				.setFrameCount((int) (SAMPLE_RATE * SAMPLE_DURATION))
				.build();
		return Audio.AudioLayer.newBuilder()
				.setLayerId(layerId)
				.setAudio(audio)
				.setDeviceType(Audio.DeviceType.SOFTWARE)
				.setCreatedAtMillis(1700000000000L)
				.build();
	}

	/** Builds a MIDI layer with a single note, to confirm it is left untouched. */
	private static Audio.AudioLayer midiLayer(String layerId) {
		return Audio.AudioLayer.newBuilder()
				.setLayerId(layerId)
				.setMidi(Audio.MidiPattern.newBuilder()
						.setTicksPerQuarter(480)
						.addEvents(Audio.MidiEvent.newBuilder()
								.setTick(0)
								.setNote(Audio.NoteEvent.newBuilder()
										.setPitch(60).setVelocity(100).setDurationTicks(480))))
				.build();
	}

	/** Writes a mono sine WAV into the staging directory and returns it. */
	private File stagingWav(String name, double frequency) throws IOException {
		int frames = (int) (SAMPLE_RATE * SAMPLE_DURATION);
		File wavFile = stagingDir.resolve(name + ".wav").toFile();
		try (WavFile wav = WavFile.newWavFile(wavFile, 1, frames, 16, SAMPLE_RATE)) {
			double[][] buffer = new double[1][frames];
			for (int i = 0; i < frames; i++) {
				buffer[0][i] = 0.8 * Math.sin(2.0 * Math.PI * frequency * i / SAMPLE_RATE);
			}
			wav.writeFrames(buffer, frames);
		}
		return wavFile;
	}

	/** Computes the library content identifier (MD5 hex) for a WAV file. */
	private static String identifier(File f) {
		return new FileWaveDataProvider(f.getAbsolutePath()).getIdentifier();
	}
}
