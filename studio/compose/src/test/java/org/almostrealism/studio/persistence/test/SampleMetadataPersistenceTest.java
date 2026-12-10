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

import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.InstrumentClassification;
import org.almostrealism.audio.data.MusicalKey;
import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveTags;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.persistence.AudioLayerGroupPersistence;
import org.almostrealism.studio.persistence.AudioLibraryPersistence;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies that the instrument/type, key, tempo, user-override and origin
 * metadata of {@link WaveDetails} round-trip through
 * {@link AudioLibraryPersistence#encode}/{@link AudioLibraryPersistence#decode},
 * persist through {@link ProtobufWaveDetailsStore} and {@link AudioLibrary},
 * survive a channel-subset copy, and that records written before these fields
 * existed load unchanged.
 */
public class SampleMetadataPersistenceTest extends TestSuiteBase {

	/** Computed key used by the populated fixture. */
	private static final MusicalKey COMPUTED_KEY =
			new MusicalKey(MusicalKey.Tonic.F_SHARP, MusicalKey.Mode.MINOR, 0.75);

	/** User key used by the populated fixture. */
	private static final MusicalKey USER_KEY = MusicalKey.userSet(MusicalKey.Tonic.B, MusicalKey.Mode.MAJOR);

	/** Computed tempo used by the populated fixture. */
	private static final Tempo COMPUTED_TEMPO = new Tempo(127.25, 0.5);

	/** User tempo used by the populated fixture. */
	private static final Tempo USER_TEMPO = Tempo.userSet(63.5);

	/** Computed instrument used by the populated fixture. */
	private static final InstrumentClassification COMPUTED_INSTRUMENT =
			new InstrumentClassification("kick", 0.875, "classifier-v1");

	/** User instrument used by the populated fixture. */
	private static final InstrumentClassification USER_INSTRUMENT = InstrumentClassification.userSet("tom");

	/** Origin used by the populated fixture. */
	private static final SampleOrigin ORIGIN =
			new SampleOrigin("Some Store", "Drums é中 Vol. 1", "https://example.com/packs/1?a=b&c=d");

	/**
	 * Creates a minimal complete {@link WaveDetails} so it survives the
	 * encode/decode and library completeness checks.
	 *
	 * @param identifier the record identifier
	 * @return the record
	 */
	private WaveDetails completeDetails(String identifier) {
		WaveDetails details = new WaveDetails(identifier, 44100);
		details.setFreqData(new PackedCollection(1));
		details.setFeatureData(new PackedCollection(1));
		details.setSimilarities(new HashMap<>());
		return details;
	}

	/**
	 * Creates a complete record carrying every new field in both slots, and an origin.
	 *
	 * @param identifier the record identifier
	 * @return the record
	 */
	private WaveDetails populatedDetails(String identifier) {
		WaveDetails details = completeDetails(identifier);
		details.setComputedKey(COMPUTED_KEY);
		details.setKeyOverride(USER_KEY);
		details.setComputedTempo(COMPUTED_TEMPO);
		details.setTempoOverride(USER_TEMPO);
		details.setComputedInstrument(COMPUTED_INSTRUMENT);
		details.setInstrumentOverride(USER_INSTRUMENT);
		details.setOrigin(ORIGIN);
		return details;
	}

	/**
	 * Asserts that a record carries exactly the fixture values of
	 * {@link #populatedDetails(String)}.
	 *
	 * @param details the record to check
	 */
	private void assertPopulated(WaveDetails details) {
		Assert.assertEquals(COMPUTED_KEY, details.getComputedKey());
		Assert.assertEquals(USER_KEY, details.getKeyOverride());
		Assert.assertEquals(USER_KEY, details.getKey());
		Assert.assertTrue(details.isKeyUserSet());
		Assert.assertEquals(COMPUTED_TEMPO, details.getComputedTempo());
		Assert.assertEquals(USER_TEMPO, details.getTempoOverride());
		Assert.assertEquals(USER_TEMPO, details.getTempo());
		Assert.assertTrue(details.isTempoUserSet());
		Assert.assertEquals(COMPUTED_INSTRUMENT, details.getComputedInstrument());
		Assert.assertEquals(USER_INSTRUMENT, details.getInstrumentOverride());
		Assert.assertEquals(USER_INSTRUMENT, details.getInstrument());
		Assert.assertTrue(details.isInstrumentUserSet());
		Assert.assertEquals(ORIGIN, details.getOrigin());
	}

	/**
	 * Asserts that a record carries none of the new fields.
	 *
	 * @param details the record to check
	 */
	private void assertAbsent(WaveDetails details) {
		Assert.assertNull(details.getKey());
		Assert.assertNull(details.getTempo());
		Assert.assertNull(details.getInstrument());
		Assert.assertTrue(details.getKeyValue().isEmpty());
		Assert.assertTrue(details.getTempoValue().isEmpty());
		Assert.assertTrue(details.getInstrumentValue().isEmpty());
		Assert.assertFalse(details.hasOrigin());
	}

	/** Every new field, in both slots, survives an encode/decode round-trip. */
	@Test(timeout = 10000)
	public void populatedRoundTripsThroughProto() {
		Audio.WaveDetailData encoded = AudioLibraryPersistence.encode(populatedDetails("id"), null);
		Assert.assertTrue(encoded.hasKey());
		Assert.assertEquals(Audio.MusicalKey.Tonic.F_SHARP, encoded.getKey().getComputed().getTonic());
		Assert.assertEquals(Audio.MusicalKey.Mode.MAJOR, encoded.getKey().getUser().getMode());
		Assert.assertFalse("a user key carries no confidence", encoded.getKey().getUser().hasConfidence());
		Assert.assertFalse(encoded.getInstrument().getUser().hasClassifierIdentifier());
		Assert.assertTrue(encoded.hasOrigin());

		assertPopulated(AudioLibraryPersistence.decode(encoded));
	}

	/**
	 * The per-attribute estimator versions round-trip, including the "analysed, none found" case
	 * where a version is stored without a computed value. A record written before the version fields
	 * existed decodes with empty versions, so it is estimated once.
	 */
	@Test(timeout = 10000)
	public void estimatorVersionsRoundTripThroughProto() {
		WaveDetails details = completeDetails("id");
		details.setComputedTempo(COMPUTED_TEMPO);
		details.setTempoEstimatorVersion("tempo1");
		details.setKeyEstimatorVersion("key1");

		Audio.WaveDetailData encoded = AudioLibraryPersistence.encode(details, null);
		Assert.assertEquals("key1", encoded.getKeyEstimatorVersion());
		Assert.assertEquals("tempo1", encoded.getTempoEstimatorVersion());

		WaveDetails decoded = AudioLibraryPersistence.decode(encoded);
		Assert.assertEquals("key1", decoded.getKeyEstimatorVersion());
		Assert.assertEquals("tempo1", decoded.getTempoEstimatorVersion());
		Assert.assertEquals(COMPUTED_TEMPO, decoded.getComputedTempo());
		Assert.assertNull("a stored key version with no computed key is analysed-none",
				decoded.getComputedKey());

		Audio.WaveDetailData old = AudioLibraryPersistence.encode(completeDetails("old"), null).toBuilder()
				.clearKeyEstimatorVersion().clearTempoEstimatorVersion().build();
		WaveDetails loadedOld = AudioLibraryPersistence.decode(old);
		Assert.assertEquals("", loadedOld.getKeyEstimatorVersion());
		Assert.assertEquals("", loadedOld.getTempoEstimatorVersion());
	}

	/** Only the populated slot of an attribute is written, and the other decodes as absent. */
	@Test(timeout = 10000)
	public void singleSlotRoundTripsThroughProto() {
		WaveDetails details = completeDetails("id");
		details.setComputedTempo(COMPUTED_TEMPO);
		details.setKeyOverride(USER_KEY);

		Audio.WaveDetailData encoded = AudioLibraryPersistence.encode(details, null);
		Assert.assertTrue(encoded.getTempo().hasComputed());
		Assert.assertFalse(encoded.getTempo().hasUser());
		Assert.assertFalse(encoded.getKey().hasComputed());
		Assert.assertTrue(encoded.getKey().hasUser());
		Assert.assertFalse(encoded.hasInstrument());

		WaveDetails decoded = AudioLibraryPersistence.decode(encoded);
		Assert.assertEquals(COMPUTED_TEMPO, decoded.getTempo());
		Assert.assertFalse(decoded.isTempoUserSet());
		Assert.assertNull(decoded.getComputedKey());
		Assert.assertEquals(USER_KEY, decoded.getKey());
		Assert.assertNull(decoded.getInstrument());
	}

	/** A record with none of the new fields encodes without them and decodes with them absent. */
	@Test(timeout = 10000)
	public void absentRoundTripsThroughProto() {
		Audio.WaveDetailData encoded = AudioLibraryPersistence.encode(completeDetails("id"), null);
		Assert.assertFalse(encoded.hasInstrument());
		Assert.assertFalse(encoded.hasKey());
		Assert.assertFalse(encoded.hasTempo());
		Assert.assertFalse(encoded.hasOrigin());

		assertAbsent(AudioLibraryPersistence.decode(encoded));
	}

	/**
	 * A key whose tonic and mode were left unspecified decodes to {@code UNKNOWN},
	 * never to the first real pitch class or mode.
	 */
	@Test(timeout = 10000)
	public void unspecifiedKeyDecodesToUnknown() {
		Audio.WaveDetailData data = AudioLibraryPersistence.encode(completeDetails("id"), null).toBuilder()
				.setKey(Audio.KeyEstimate.newBuilder()
						.setComputed(Audio.MusicalKey.newBuilder().setConfidence(0.1)))
				.build();

		MusicalKey key = AudioLibraryPersistence.decode(data).getComputedKey();
		Assert.assertEquals(MusicalKey.Tonic.UNKNOWN, key.tonic());
		Assert.assertEquals(MusicalKey.Mode.UNKNOWN, key.mode());
		Assert.assertEquals(0.1, key.confidence(), 0.0);

		MusicalKey unknown = new MusicalKey(MusicalKey.Tonic.UNKNOWN, MusicalKey.Mode.UNKNOWN, null);
		WaveDetails details = completeDetails("id");
		details.setComputedKey(unknown);
		Audio.WaveDetailData encoded = AudioLibraryPersistence.encode(details, null);
		Assert.assertEquals(Audio.MusicalKey.Tonic.TONIC_UNSPECIFIED, encoded.getKey().getComputed().getTonic());
		Assert.assertEquals(Audio.MusicalKey.Mode.MODE_UNSPECIFIED, encoded.getKey().getComputed().getMode());
		Assert.assertEquals(unknown, AudioLibraryPersistence.decode(encoded).getComputedKey());
	}

	/** Every Java tonic and mode maps to the protobuf value of the same name and back. */
	@Test(timeout = 10000)
	public void everyTonicAndModeRoundTrips() {
		for (MusicalKey.Tonic tonic : MusicalKey.Tonic.values()) {
			for (MusicalKey.Mode mode : MusicalKey.Mode.values()) {
				WaveDetails details = completeDetails("id");
				details.setKeyOverride(MusicalKey.userSet(tonic, mode));
				Audio.MusicalKey encoded = AudioLibraryPersistence.encode(details, null).getKey().getUser();
				String expectedTonic = tonic == MusicalKey.Tonic.UNKNOWN ? "TONIC_UNSPECIFIED" : tonic.name();
				String expectedMode = mode == MusicalKey.Mode.UNKNOWN ? "MODE_UNSPECIFIED" : mode.name();
				Assert.assertEquals(expectedTonic, encoded.getTonic().name());
				Assert.assertEquals(expectedMode, encoded.getMode().name());

				MusicalKey decoded = AudioLibraryPersistence.decode(
						AudioLibraryPersistence.encode(details, null)).getKey();
				Assert.assertEquals(tonic, decoded.tonic());
				Assert.assertEquals(mode, decoded.mode());
			}
		}
	}

	/**
	 * A record as an earlier release wrote it, with only the pre-existing fields,
	 * decodes without error and with every new field absent.
	 */
	@Test(timeout = 10000)
	public void olderRecordLoadsWithNewFieldsAbsent() {
		Audio.WaveDetailData older = Audio.WaveDetailData.newBuilder()
				.setIdentifier("old")
				.setSampleRate(44100)
				.setChannelCount(1)
				.setFrameCount(10)
				.setRank(2.5)
				.addTagSets(Audio.TagSet.newBuilder()
						.setModelIdentifier("tagger").setVocabularyVersion("v1").putTags("drum", 1.0))
				.build();

		WaveDetails decoded = AudioLibraryPersistence.decode(older);
		assertAbsent(decoded);
		Assert.assertEquals(2.5, decoded.getRank(), 0.0);
		Assert.assertEquals(10, decoded.getFrameCount());
	}

	/** A record carrying the new fields still decodes the pre-existing ones unchanged. */
	@Test(timeout = 10000)
	public void newFieldsLeavePreExistingFieldsIntact() {
		WaveDetails details = populatedDetails("id");
		details.setRank(4.0);
		TagModelVersion version = new TagModelVersion("tagger", "v1");
		details.putTags(new WaveTags(version, Map.of("drum", 0.5)));

		WaveDetails decoded = AudioLibraryPersistence.decode(AudioLibraryPersistence.encode(details, null));
		Assert.assertEquals(4.0, decoded.getRank(), 0.0);
		Assert.assertEquals(0.5, decoded.getTags(version).getTags().get("drum"), 0.0);
		Assert.assertEquals(44100, decoded.getSampleRate());
		assertPopulated(decoded);
	}

	/** The new fields persist through the protobuf store, across a close and reopen. */
	@Test(timeout = 60000)
	public void persistsThroughProtobufStore() throws IOException {
		File dir = Files.createTempDirectory("sample-metadata-store").toFile();
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(dir);
		try {
			store.put("a", populatedDetails("a"));
			store.put("b", completeDetails("b"));
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(dir);
		try {
			assertPopulated(reopened.get("a"));
			assertAbsent(reopened.get("b"));
		} finally {
			reopened.close();
		}
	}

	/** The new fields persist through {@link AudioLibrary#include}/{@link AudioLibrary#get}. */
	@Test(timeout = 10000)
	public void persistsThroughAudioLibrary() throws IOException {
		AudioLibrary library = new AudioLibrary(
				Files.createTempDirectory("sample-metadata-library").toFile(), 44100);
		try {
			library.include(populatedDetails("lib"));
			assertPopulated(library.get("lib"));
		} finally {
			library.stop();
		}
	}

	/** A channel-subset copy of a record keeps its instrument, key, tempo and origin. */
	@Test(timeout = 10000)
	public void channelSubsetCopyPreservesMetadata() {
		WaveDetails details = populatedDetails("stereo");
		details.setChannelCount(2);
		Audio.WaveDetailData source = AudioLibraryPersistence.encode(details, null);

		Audio.WaveDetailData copy = AudioLayerGroupPersistence.extractChannels(source, List.of(1));
		Assert.assertEquals(1, copy.getChannelCount());
		Assert.assertEquals(source.getInstrument(), copy.getInstrument());
		Assert.assertEquals(source.getKey(), copy.getKey());
		Assert.assertEquals(source.getTempo(), copy.getTempo());
		Assert.assertEquals(source.getOrigin(), copy.getOrigin());
		assertPopulated(AudioLibraryPersistence.decode(copy));
	}

	/**
	 * An origin is recorded verbatim: empty strings, a URL with query characters
	 * and non-ASCII text survive exactly, and absent components stay absent.
	 */
	@Test(timeout = 10000)
	public void originRecordedVerbatim() {
		WaveDetails details = completeDetails("id");
		details.setOrigin(new SampleOrigin("", null, ORIGIN.sourceUrl()));

		Audio.WaveDetailData encoded = AudioLibraryPersistence.encode(details, null);
		Assert.assertTrue(encoded.getOrigin().hasSourceName());
		Assert.assertFalse(encoded.getOrigin().hasPackName());

		SampleOrigin decoded = AudioLibraryPersistence.decode(encoded).getOrigin();
		Assert.assertEquals("", decoded.sourceName());
		Assert.assertNull(decoded.packName());
		Assert.assertEquals(ORIGIN.sourceUrl(), decoded.sourceUrl());

		details.setOrigin(ORIGIN);
		Assert.assertEquals(ORIGIN,
				AudioLibraryPersistence.decode(AudioLibraryPersistence.encode(details, null)).getOrigin());
	}
}
