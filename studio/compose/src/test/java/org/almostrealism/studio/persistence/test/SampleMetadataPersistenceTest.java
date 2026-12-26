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
import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.TagModelVersion;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveTags;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.ScaleShape;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.persistence.AudioLayerGroupPersistence;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Verifies that the instrument/type, key, tempo, user-override and origin
 * metadata of {@link WaveDetails} round-trip through
 * {@link ProtobufWaveDetailsStore#encode}/{@link ProtobufWaveDetailsStore#decode},
 * persist through {@link ProtobufWaveDetailsStore} and {@link AudioLibrary},
 * survive a channel-subset copy, and that records written before these fields
 * existed load unchanged. The key is the general {@link MusicalKey}: a pitch
 * system, a tonic pitch class and a scale shape.
 */
public class SampleMetadataPersistenceTest extends TestSuiteBase {

	/** C-origin pitch class of F#. */
	private static final int F_SHARP = 6;
	/** C-origin pitch class of B. */
	private static final int B = 11;

	/** Computed key used by the populated fixture (F# minor, with confidence). */
	private static final MusicalKey COMPUTED_KEY =
			new MusicalKey(WesternChromaticSystem.INSTANCE, F_SHARP, WesternScales.minorShape(), 0.75);

	/** User key used by the populated fixture (B major, no confidence). */
	private static final MusicalKey USER_KEY =
			MusicalKey.userSet(WesternChromaticSystem.INSTANCE, B, WesternScales.majorShape());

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
		details.getOrigins().set(ORIGIN);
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
		Assert.assertEquals(ORIGIN, details.getOrigins().first());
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
		Assert.assertTrue(details.getOrigins().isEmpty());
	}

	/** Every new field, in both slots, survives an encode/decode round-trip. */
	@Test(timeout = 10000)
	public void populatedRoundTripsThroughProto() {
		Audio.WaveDetailData encoded = ProtobufWaveDetailsStore.encode(populatedDetails("id"), null);
		Assert.assertTrue(encoded.hasKey());

		Audio.MusicalKey computed = encoded.getKey().getComputed();
		Assert.assertEquals(Audio.PitchSystem.WESTERN_CHROMATIC, computed.getSystem());
		Assert.assertEquals(F_SHARP, computed.getTonic());
		Assert.assertEquals("minor", computed.getScale().getName());
		Assert.assertEquals(List.of(2, 1, 2, 2, 1, 2, 2), computed.getScale().getIntervalsList());

		Audio.MusicalKey user = encoded.getKey().getUser();
		Assert.assertEquals(Audio.PitchSystem.WESTERN_CHROMATIC, user.getSystem());
		Assert.assertEquals(B, user.getTonic());
		Assert.assertEquals("major", user.getScale().getName());
		Assert.assertFalse("a user key carries no confidence", user.hasConfidence());
		Assert.assertFalse(encoded.getInstrument().getUser().hasClassifierIdentifier());
		Assert.assertEquals(1, encoded.getOriginsCount());

		assertPopulated(ProtobufWaveDetailsStore.decode(encoded, true));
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

		Audio.WaveDetailData encoded = ProtobufWaveDetailsStore.encode(details, null);
		Assert.assertEquals("key1", encoded.getKeyEstimatorVersion());
		Assert.assertEquals("tempo1", encoded.getTempoEstimatorVersion());

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(encoded, true);
		Assert.assertEquals("key1", decoded.getKeyEstimatorVersion());
		Assert.assertEquals("tempo1", decoded.getTempoEstimatorVersion());
		Assert.assertEquals(COMPUTED_TEMPO, decoded.getComputedTempo());
		Assert.assertNull("a stored key version with no computed key is analysed-none",
				decoded.getComputedKey());

		Audio.WaveDetailData old = ProtobufWaveDetailsStore.encode(completeDetails("old"), null).toBuilder()
				.clearKeyEstimatorVersion().clearTempoEstimatorVersion().build();
		WaveDetails loadedOld = ProtobufWaveDetailsStore.decode(old, true);
		Assert.assertEquals("", loadedOld.getKeyEstimatorVersion());
		Assert.assertEquals("", loadedOld.getTempoEstimatorVersion());
	}

	/** Only the populated slot of an attribute is written, and the other decodes as absent. */
	@Test(timeout = 10000)
	public void singleSlotRoundTripsThroughProto() {
		WaveDetails details = completeDetails("id");
		details.setComputedTempo(COMPUTED_TEMPO);
		details.setKeyOverride(USER_KEY);

		Audio.WaveDetailData encoded = ProtobufWaveDetailsStore.encode(details, null);
		Assert.assertTrue(encoded.getTempo().hasComputed());
		Assert.assertFalse(encoded.getTempo().hasUser());
		Assert.assertFalse(encoded.getKey().hasComputed());
		Assert.assertTrue(encoded.getKey().hasUser());
		Assert.assertFalse(encoded.hasInstrument());

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(encoded, true);
		Assert.assertEquals(COMPUTED_TEMPO, decoded.getTempo());
		Assert.assertFalse(decoded.isTempoUserSet());
		Assert.assertNull(decoded.getComputedKey());
		Assert.assertEquals(USER_KEY, decoded.getKey());
		Assert.assertNull(decoded.getInstrument());
	}

	/** A record with none of the new fields encodes without them and decodes with them absent. */
	@Test(timeout = 10000)
	public void absentRoundTripsThroughProto() {
		Audio.WaveDetailData encoded = ProtobufWaveDetailsStore.encode(completeDetails("id"), null);
		Assert.assertFalse(encoded.hasInstrument());
		Assert.assertFalse(encoded.hasKey());
		Assert.assertFalse(encoded.hasTempo());
		Assert.assertEquals(0, encoded.getOriginsCount());

		assertAbsent(ProtobufWaveDetailsStore.decode(encoded, true));
	}

	/**
	 * A key whose pitch system was left unspecified (or is unknown to this build)
	 * decodes to "no key" — {@code null} — rather than to a guessed value, the same
	 * policy the narrow representation applied to an unspecified tonic.
	 */
	@Test(timeout = 10000)
	public void unspecifiedSystemDecodesToNoKey() {
		Audio.WaveDetailData data = ProtobufWaveDetailsStore.encode(completeDetails("id"), null).toBuilder()
				.setKey(Audio.KeyEstimate.newBuilder()
						.setComputed(Audio.MusicalKey.newBuilder()
								.setSystem(Audio.PitchSystem.PITCH_SYSTEM_UNSPECIFIED)
								.setTonic(5)
								.setConfidence(0.1)))
				.build();

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(data, true);
		Assert.assertNull("an unspecified system is no key", decoded.getComputedKey());
		Assert.assertTrue(decoded.getKeyValue().isEmpty());
	}

	/** Every pitch class and both modes map to the proto message and back unchanged. */
	@Test(timeout = 10000)
	public void everyTonicAndModeRoundTrips() {
		ScaleShape[] shapes = {WesternScales.majorShape(), WesternScales.minorShape()};
		for (int tonicClass = 0; tonicClass < 12; tonicClass++) {
			for (ScaleShape shape : shapes) {
				WaveDetails details = completeDetails("id");
				MusicalKey key = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, tonicClass, shape);
				details.setKeyOverride(key);

				Audio.MusicalKey encoded = ProtobufWaveDetailsStore.encode(details, null).getKey().getUser();
				Assert.assertEquals(Audio.PitchSystem.WESTERN_CHROMATIC, encoded.getSystem());
				Assert.assertEquals(tonicClass, encoded.getTonic());
				Assert.assertEquals(shape.name(), encoded.getScale().getName());

				MusicalKey decoded = ProtobufWaveDetailsStore.decode(
						ProtobufWaveDetailsStore.encode(details, null), true).getKey();
				Assert.assertEquals(key, decoded);
				Assert.assertEquals(tonicClass, decoded.tonicClass());
				Assert.assertEquals(shape, decoded.scaleShape());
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

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(older, true);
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

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(ProtobufWaveDetailsStore.encode(details, null), true);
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
		Audio.WaveDetailData source = ProtobufWaveDetailsStore.encode(details, null);

		Audio.WaveDetailData copy = AudioLayerGroupPersistence.extractChannels(source, List.of(1));
		Assert.assertEquals(1, copy.getChannelCount());
		Assert.assertEquals(source.getInstrument(), copy.getInstrument());
		Assert.assertEquals(source.getKey(), copy.getKey());
		Assert.assertEquals(source.getTempo(), copy.getTempo());
		Assert.assertEquals(source.getOriginsList(), copy.getOriginsList());
		assertPopulated(ProtobufWaveDetailsStore.decode(copy, true));
	}

	/**
	 * An origin is recorded verbatim: empty strings, a URL with query characters
	 * and non-ASCII text survive exactly, and absent components stay absent.
	 */
	@Test(timeout = 10000)
	public void originRecordedVerbatim() {
		WaveDetails details = completeDetails("id");
		details.getOrigins().set(new SampleOrigin("", null, ORIGIN.sourceUrl()));

		Audio.WaveDetailData encoded = ProtobufWaveDetailsStore.encode(details, null);
		Assert.assertTrue(encoded.getOrigins(0).hasSourceName());
		Assert.assertFalse(encoded.getOrigins(0).hasPackName());

		SampleOrigin decoded = ProtobufWaveDetailsStore.decode(encoded, true).getOrigins().first();
		Assert.assertEquals("", decoded.sourceName());
		Assert.assertNull(decoded.packName());
		Assert.assertEquals(ORIGIN.sourceUrl(), decoded.sourceUrl());

		details.getOrigins().set(ORIGIN);
		Assert.assertEquals(ORIGIN,
				ProtobufWaveDetailsStore.decode(ProtobufWaveDetailsStore.encode(details, null), true).getOrigins().first());
	}

	/**
	 * A person saying "none" for each attribute survives an encode/decode round-trip as a
	 * user correction with no value, beside the computed estimate it replaces.
	 */
	@Test(timeout = 10000)
	public void userNoneRoundTripsThroughProto() {
		WaveDetails details = completeDetails("none");
		details.setComputedKey(COMPUTED_KEY);
		details.setKeyOverrideNone();
		details.setComputedTempo(COMPUTED_TEMPO);
		details.setTempoOverrideNone();
		details.setInstrumentOverrideNone();

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(ProtobufWaveDetailsStore.encode(details, null), true);

		Assert.assertTrue(decoded.isKeyOverrideNone());
		Assert.assertTrue(decoded.isKeyUserSet());
		Assert.assertNull(decoded.getKey());
		Assert.assertEquals(COMPUTED_KEY, decoded.getComputedKey());
		Assert.assertTrue(decoded.isTempoOverrideNone());
		Assert.assertNull(decoded.getTempo());
		Assert.assertEquals(COMPUTED_TEMPO, decoded.getComputedTempo());
		Assert.assertTrue(decoded.isInstrumentOverrideNone());
		Assert.assertTrue(decoded.isInstrumentUserSet());
		Assert.assertNull(decoded.getInstrument());
	}

	/** A user-none correction persists through the protobuf store across a close and reopen. */
	@Test(timeout = 60000)
	public void userNonePersistsThroughProtobufStore() throws IOException {
		File dir = Files.createTempDirectory("sample-metadata-none").toFile();
		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(dir);
		try {
			WaveDetails details = completeDetails("n");
			details.setKeyOverrideNone();
			store.put("n", details);
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(dir);
		try {
			WaveDetails loaded = reopened.get("n");
			Assert.assertTrue(loaded.isKeyOverrideNone());
			Assert.assertFalse(loaded.isTempoUserSet());
		} finally {
			reopened.close();
		}
	}

	/** A record written before user-none existed loads with no correction on any attribute. */
	@Test(timeout = 10000)
	public void olderEstimateLoadsWithoutUserNone() {
		Audio.WaveDetailData older = Audio.WaveDetailData.newBuilder()
				.setIdentifier("old")
				.setSampleRate(44100)
				.setTempo(Audio.TempoEstimate.newBuilder()
						.setComputed(Audio.TempoValue.newBuilder().setBpm(120.0).setConfidence(0.8)))
				.build();

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(older, true);
		Assert.assertFalse(decoded.isTempoUserSet());
		Assert.assertFalse(decoded.isTempoOverrideNone());
		Assert.assertEquals(120.0, decoded.getTempo().bpm(), 0.0);
	}

	/**
	 * A none correction is written as the user slot itself: the {@code none} choice of the instrument
	 * and key {@code correction} oneof, and a user {@code TempoValue} whose measure is {@code none}. Nothing
	 * is written in the retired field beside the slot.
	 */
	@Test(timeout = 10000)
	public void noneIsWrittenAsTheUserSlot() {
		WaveDetails details = completeDetails("slot");
		details.setComputedKey(COMPUTED_KEY);
		details.setKeyOverrideNone();
		details.setTempoOverrideNone();
		details.setInstrumentOverrideNone();

		Audio.WaveDetailData data = ProtobufWaveDetailsStore.encode(details, null);
		Assert.assertEquals(Audio.KeyEstimate.CorrectionCase.NONE, data.getKey().getCorrectionCase());
		Assert.assertEquals(Audio.InstrumentEstimate.CorrectionCase.NONE, data.getInstrument().getCorrectionCase());
		Assert.assertTrue(data.getTempo().hasUser());
		Assert.assertEquals(Audio.TempoValue.MeasureCase.NONE, data.getTempo().getUser().getMeasureCase());
		Assert.assertEquals(0, data.getKey().getUnknownFields().asMap().size());

		details.setKeyOverride(USER_KEY);
		details.setTempoOverride(USER_TEMPO);
		details.setInstrumentOverride(USER_INSTRUMENT);
		data = ProtobufWaveDetailsStore.encode(details, null);
		Assert.assertEquals(Audio.KeyEstimate.CorrectionCase.USER, data.getKey().getCorrectionCase());
		Assert.assertEquals(Audio.InstrumentEstimate.CorrectionCase.USER, data.getInstrument().getCorrectionCase());
		Assert.assertEquals(Audio.TempoValue.MeasureCase.BPM, data.getTempo().getUser().getMeasureCase());
	}

	/**
	 * Setting a correction to none and then clearing it round-trips as no correction: the computed
	 * estimate resolves again, the cleared estimator version stays cleared, and the correction
	 * revision is kept.
	 */
	@Test(timeout = 10000)
	public void clearedNoneRoundTripsAsNoCorrection() {
		WaveDetails details = completeDetails("cleared");
		details.setComputedKey(COMPUTED_KEY);
		details.setKeyEstimatorVersion("key1");
		details.setComputedTempo(COMPUTED_TEMPO);
		details.setTempoEstimatorVersion("tempo1");
		details.setKeyOverrideNone();
		details.setTempoOverrideNone();
		details.setInstrumentOverrideNone();
		details.setKeyOverride(null);
		details.setTempoOverride(null);
		details.setInstrumentOverride(null);

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(ProtobufWaveDetailsStore.encode(details, null), true);
		Assert.assertFalse(decoded.isKeyUserSet());
		Assert.assertFalse(decoded.isTempoUserSet());
		Assert.assertFalse(decoded.isInstrumentUserSet());
		Assert.assertEquals(COMPUTED_KEY, decoded.getKey());
		Assert.assertEquals(COMPUTED_TEMPO, decoded.getTempo());
		Assert.assertEquals("", decoded.getKeyEstimatorVersion());
		Assert.assertEquals("", decoded.getTempoEstimatorVersion());
		Assert.assertEquals(2, decoded.getKeyCorrectionRevision());
		Assert.assertEquals(2, decoded.getTempoCorrectionRevision());
	}

	/**
	 * Each correction revision is written in its own attribute's estimate, beside the correction it
	 * counts, and a removed correction with no computed value still writes its estimate so the
	 * revision survives; an attribute whose correction never changed writes no estimate at all.
	 */
	@Test(timeout = 10000)
	public void correctionRevisionIsWrittenInItsEstimate() {
		WaveDetails details = completeDetails("revision");
		details.setKeyOverride(USER_KEY);
		details.setKeyOverride(null);
		details.setTempoOverride(USER_TEMPO);

		Audio.WaveDetailData data = ProtobufWaveDetailsStore.encode(details, null);
		Assert.assertTrue(data.hasKey());
		Assert.assertEquals(Audio.KeyEstimate.CorrectionCase.CORRECTION_NOT_SET, data.getKey().getCorrectionCase());
		Assert.assertFalse(data.getKey().hasComputed());
		Assert.assertEquals(2, data.getKey().getCorrectionRevision());
		Assert.assertEquals(1, data.getTempo().getCorrectionRevision());
		Assert.assertFalse(data.hasInstrument());

		WaveDetails decoded = ProtobufWaveDetailsStore.decode(data, true);
		Assert.assertFalse(decoded.isKeyUserSet());
		Assert.assertNull(decoded.getKey());
		Assert.assertEquals(2, decoded.getKeyCorrectionRevision());
		Assert.assertEquals(USER_TEMPO, decoded.getTempoOverride());
		Assert.assertEquals(1, decoded.getTempoCorrectionRevision());

		WaveDetails untouched = completeDetails("untouched");
		Audio.WaveDetailData empty = ProtobufWaveDetailsStore.encode(untouched, null);
		Assert.assertFalse(empty.hasKey());
		Assert.assertFalse(empty.hasTempo());
		Assert.assertEquals(0, ProtobufWaveDetailsStore.decode(empty, true).getKeyCorrectionRevision());
	}

	/**
	 * One, two and three origins round-trip in order, each written to the repeated
	 * {@code origins} field in the order it was recorded.
	 */
	@Test(timeout = 10000)
	public void severalOriginsRoundTrip() {
		List<SampleOrigin> all = List.of(ORIGIN,
				new SampleOrigin("other.example", "Pack 2", null),
				new SampleOrigin(null, "Loose pack", "https://other.example/loose"));

		for (int count = 1; count <= all.size(); count++) {
			WaveDetails details = completeDetails("id" + count);
			all.subList(0, count).forEach(details.getOrigins()::add);

			Audio.WaveDetailData encoded = ProtobufWaveDetailsStore.encode(details, null);
			Assert.assertEquals(ORIGIN.packName(), encoded.getOrigins(0).getPackName());
			Assert.assertEquals(count, encoded.getOriginsCount());

			WaveDetails decoded = ProtobufWaveDetailsStore.decode(encoded, true);
			Assert.assertEquals(all.subList(0, count), decoded.getOrigins().all());
		}
	}

	/** A record carrying a single origin reads back as exactly that one origin. */
	@Test(timeout = 10000)
	public void singleOriginRecordReadsAsOneOrigin() {
		Audio.WaveDetailData single = ProtobufWaveDetailsStore.encode(completeDetails("single"), null)
				.toBuilder()
				.addOrigins(Audio.SampleOrigin.newBuilder().setSourceName("s").setPackName("p"))
				.build();
		Assert.assertEquals(List.of(new SampleOrigin("s", "p", null)),
				ProtobufWaveDetailsStore.decode(single, true).getOrigins().all());
	}

	/**
	 * An origin recorded for content with no record yet is pending in the store, survives
	 * closing and reopening it, and is forgotten when removed.
	 */
	@Test(timeout = 60000)
	public void pendingOriginsSurviveReopen() throws IOException {
		File dir = Files.createTempDirectory("pending-origins-store").toFile();
		SampleOrigin other = new SampleOrigin("other.example", null, null);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(dir);
		try {
			Assert.assertTrue(store.persistsPendingOrigins());
			store.putPendingOrigin("a", ORIGIN);
			store.putPendingOrigin("a", ORIGIN);
			store.putPendingOrigin("a", other);
			store.putPendingOrigin("b", other);
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(dir);
		try {
			Assert.assertEquals(List.of(ORIGIN, other), reopened.pendingOrigins().get("a"));
			Assert.assertEquals(List.of(other), reopened.pendingOrigins().get("b"));
			reopened.removePendingOrigins("a");
		} finally {
			reopened.close();
		}

		ProtobufWaveDetailsStore again = new ProtobufWaveDetailsStore(dir);
		try {
			Assert.assertNull(again.pendingOrigins().get("a"));
			Assert.assertEquals(List.of(other), again.pendingOrigins().get("b"));
		} finally {
			again.close();
		}
	}

	/**
	 * The per-identifier lookup returns the same origins as the whole map, read from the
	 * sidecar after a reopen, an empty list for an identifier with none, and a copy the
	 * caller cannot use to change what the store holds.
	 */
	@Test(timeout = 60000)
	public void pendingOriginsOfOneIdentifier() throws IOException {
		File dir = Files.createTempDirectory("pending-origins-one").toFile();
		SampleOrigin other = new SampleOrigin("other.example", null, null);

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(dir);
		try {
			Assert.assertEquals(List.of(), store.pendingOrigins("a"));
			store.putPendingOrigin("a", ORIGIN);
			store.putPendingOrigin("a", other);
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(dir);
		try {
			List<SampleOrigin> origins = reopened.pendingOrigins("a");
			Assert.assertEquals(List.of(ORIGIN, other), origins);
			Assert.assertEquals(reopened.pendingOrigins().get("a"), origins);
			Assert.assertEquals(List.of(), reopened.pendingOrigins("missing"));
			try {
				origins.add(ORIGIN);
				Assert.fail("the returned origins must not be modifiable");
			} catch (UnsupportedOperationException expected) {
				// The store's origins cannot be changed through the returned list
			}

			reopened.removePendingOrigins("a");
			Assert.assertEquals(List.of(), reopened.pendingOrigins("a"));
			Assert.assertEquals(List.of(ORIGIN, other), origins);
		} finally {
			reopened.close();
		}
	}

	/**
	 * A pending origin whose sidecar write fails is not kept in memory, so retrying once
	 * the write can succeed writes it to the file instead of being skipped as present.
	 */
	@Test(timeout = 60000)
	public void failedPendingOriginWriteIsRetried() throws IOException {
		File dir = Files.createTempDirectory("pending-origins-failure").toFile();
		File blocker = new File(dir, "pending.origins.tmp");

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(dir);
		try {
			Assert.assertTrue(blocker.mkdirs());
			try {
				store.putPendingOrigin("a", ORIGIN);
				Assert.fail("the sidecar write should have failed");
			} catch (UncheckedIOException expected) {
				// the write is blocked by the directory at the temporary path
			}
			Assert.assertNull("a failed write leaves nothing pending in memory",
					store.pendingOrigins().get("a"));

			Assert.assertTrue(blocker.delete());
			store.putPendingOrigin("a", ORIGIN);
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(dir);
		try {
			Assert.assertEquals(List.of(ORIGIN), reopened.pendingOrigins().get("a"));
		} finally {
			reopened.close();
		}
	}

	/**
	 * A removal whose sidecar rewrite fails keeps the origins in memory, matching the
	 * file, so a retry once the write can succeed rewrites the file instead of being
	 * skipped as already removed.
	 */
	@Test(timeout = 60000)
	public void failedPendingOriginRemovalIsRetried() throws IOException {
		File dir = Files.createTempDirectory("pending-origins-removal-failure").toFile();
		File blocker = new File(dir, "pending.origins.tmp");

		ProtobufWaveDetailsStore store = new ProtobufWaveDetailsStore(dir);
		try {
			store.putPendingOrigin("a", ORIGIN);
			store.putPendingOrigin("b", ORIGIN);

			Assert.assertTrue(blocker.mkdirs());
			try {
				store.removePendingOrigins("a");
				Assert.fail("the sidecar rewrite should have failed");
			} catch (UncheckedIOException expected) {
				// the rewrite is blocked by the directory at the temporary path
			}
			Assert.assertEquals("a failed removal keeps the origin pending in memory",
					List.of(ORIGIN), store.pendingOrigins().get("a"));

			Assert.assertTrue(blocker.delete());
			store.removePendingOrigins("a");
			Assert.assertNull(store.pendingOrigins().get("a"));
		} finally {
			store.close();
		}

		ProtobufWaveDetailsStore reopened = new ProtobufWaveDetailsStore(dir);
		try {
			Assert.assertNull("the retried removal reached the file",
					reopened.pendingOrigins().get("a"));
			Assert.assertEquals(List.of(ORIGIN), reopened.pendingOrigins().get("b"));
		} finally {
			reopened.close();
		}
	}
}
