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

import com.google.protobuf.InvalidProtocolBufferException;
import org.almostrealism.audio.api.Audio;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.tone.KeyNaming;
import org.almostrealism.audio.tone.KeyNumbering;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.audio.tone.KeyboardTuning;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.PitchSystem;
import org.almostrealism.audio.tone.Scale;
import org.almostrealism.audio.tone.ScaleShape;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.studio.persistence.AudioLayerPitch;
import org.almostrealism.studio.persistence.ProtobufWaveDetailsStore;
import org.almostrealism.time.Frequency;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;

/**
 * Proves the key model is not Western-only along the second axis the design
 * separates — one pitch system versus another. A test-scope 24-tone (quarter-tone)
 * {@link PitchSystem} fixture, registered under an otherwise-unassigned proto
 * number, carries a key whose tonic and interval pattern are meaningful only in
 * 24-TET, and that key round-trips through the proto encode/decode and the Java
 * mapping unchanged. A separate test exploits proto3 open-enum semantics to show
 * the <em>wire</em> carries any system's data even when no Java {@code PitchSystem}
 * for it exists.
 *
 * <p>The fixture deliberately does <strong>not</strong> add a value to the
 * production {@code Audio.PitchSystem} enum — shipping an enum value no production
 * code supports is exactly the half-built second system this proof must avoid. It
 * registers in the Java {@link PitchSystem} registry under an unassigned number
 * and travels on the wire via {@code setSystemValue(...)}.</p>
 */
public class KeyPitchSystemGeneralityTest extends TestSuiteBase {

	/** An unassigned proto PitchSystem number for the quarter-tone fixture. */
	private static final int QUARTER_TONE_NUMBER = 90;

	/** An unassigned, unregistered proto number for the open-enum wire test. */
	private static final int UNREGISTERED_NUMBER = 123;

	static {
		PitchSystem.register(QuarterToneSystem.INSTANCE);
	}

	/** A trivial position in the 24-tone fixture system. */
	private static final class QuarterTone implements KeyPosition<QuarterTone> {
		/** The zero-based absolute position of this quarter-tone. */
		private final int position;

		/**
		 * Creates a quarter-tone at the given absolute position.
		 *
		 * @param position the absolute position
		 */
		private QuarterTone(int position) {
			this.position = position;
		}

		@Override
		public int position() {
			return position;
		}

		@Override
		public QuarterTone next() {
			return new QuarterTone(position + 1);
		}

		@Override
		public PitchSystem<QuarterTone> system() {
			return QuarterToneSystem.INSTANCE;
		}
	}

	/** A 24-pitch-class fixture system with its own trivial tuning and naming. */
	private static final class QuarterToneSystem implements PitchSystem<QuarterTone> {
		/** The single instance of the fixture system. */
		private static final QuarterToneSystem INSTANCE = new QuarterToneSystem();
		/** The number of representable positions in the fixture range. */
		private static final int RANGE = 240;

		@Override
		public int period() {
			return 24;
		}

		@Override
		public int protoNumber() {
			return QUARTER_TONE_NUMBER;
		}

		@Override
		public Scale<QuarterTone> chromatic() {
			return new Scale<>() {
				@Override
				public QuarterTone valueAt(int position) {
					return new QuarterTone(position);
				}

				@Override
				public int length() {
					return RANGE;
				}
			};
		}

		@Override
		public KeyboardTuning defaultTuning() {
			return (key, numbering) -> new Frequency(100.0 + key);
		}

		@Override
		public KeyNaming defaultNaming() {
			return new KeyNaming() {
				@Override
				public String noteName(PitchSystem<?> system, int pitchClass) {
					return "q" + pitchClass;
				}

				@Override
				public String name(MusicalKey key) {
					return noteName(key.system(), key.tonicClass());
				}
			};
		}

		@Override
		public QuarterTone keyPosition(int absolutePosition) {
			return new QuarterTone(absolutePosition);
		}

		@Override
		public QuarterTone tonic(int pitchClass, int octave) {
			return new QuarterTone(octave * period() + pitchClass);
		}

		@Override
		public int pitchClass(int absolutePosition) {
			return Math.floorMod(absolutePosition, period());
		}
	}

	/**
	 * Creates a minimal complete record so the key survives encode/decode.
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
	 * A 24-tone key — a tonic and intervals meaningful only in 24-TET — round-trips
	 * through the proto and the Java mapping with no change to the model.
	 */
	@Test(timeout = 10000)
	public void quarterToneKeyRoundTripsThroughProtoAndJava() {
		ScaleShape shape = new ScaleShape(new int[] {4, 4, 2, 4, 4, 4, 2}, "quarter-major");
		MusicalKey key = new MusicalKey(QuarterToneSystem.INSTANCE, 17, shape, 0.6);

		WaveDetails details = completeDetails("qt");
		details.setComputedKey(key);

		Audio.WaveDetailData encoded = ProtobufWaveDetailsStore.encode(details, null);
		Audio.MusicalKey proto = encoded.getKey().getComputed();
		Assert.assertEquals(QUARTER_TONE_NUMBER, proto.getSystemValue());
		Assert.assertEquals(17, proto.getTonic());
		Assert.assertEquals(List.of(4, 4, 2, 4, 4, 4, 2), proto.getScale().getIntervalsList());
		Assert.assertEquals("quarter-major", proto.getScale().getName());

		MusicalKey decoded = ProtobufWaveDetailsStore.decode(encoded, true).getComputedKey();
		Assert.assertEquals(key, decoded);
		Assert.assertSame(QuarterToneSystem.INSTANCE, decoded.system());
		Assert.assertEquals(17, decoded.tonicClass());
		Assert.assertEquals(shape, decoded.scaleShape());

		// The Java mapping resolves the tonic and scale within the fixture system.
		Assert.assertEquals(2 * 24 + 17, key.tonicKeyPosition(2).position());
		Assert.assertEquals(7, key.scale(0).length());
	}

	/**
	 * A captured pitch of a registered non-Western system is written and read back through
	 * {@link AudioLayerPitch} without any change to persistence: the write half derives the
	 * system's number from the position itself, as the read half resolves it through the
	 * {@link PitchSystem} registry.
	 */
	@Test(timeout = 10000)
	public void quarterTonePositionRoundTripsThroughCapturedPitch() throws InvalidProtocolBufferException {
		QuarterTone position = QuarterToneSystem.INSTANCE.keyPosition(53);

		Audio.KeyPositionData data = AudioLayerPitch.toKeyPositionData(position);
		Assert.assertEquals(QUARTER_TONE_NUMBER, data.getSystemValue());
		Assert.assertEquals(53, data.getPosition());

		KeyPosition<?> decoded = AudioLayerPitch.fromKeyPositionData(
				Audio.KeyPositionData.parseFrom(data.toByteArray()));
		Assert.assertNotNull("A registered system's captured pitch was not read back", decoded);
		Assert.assertSame(QuarterToneSystem.INSTANCE, decoded.system());
		Assert.assertEquals(53, decoded.position());
	}

	/**
	 * Proto3 open enums carry a system no release defines: a key written with an
	 * unassigned, unregistered {@code systemValue} and an arbitrary tonic/interval
	 * pattern survives serialisation byte-for-byte, so persistence itself is
	 * system-agnostic even before a Java {@link PitchSystem} for the value exists.
	 */
	@Test(timeout = 10000)
	public void openEnumWireCarriesUnregisteredSystem() throws InvalidProtocolBufferException {
		Assert.assertNull("the number must be unregistered for this test",
				PitchSystem.forNumber(UNREGISTERED_NUMBER));

		Audio.MusicalKey original = Audio.MusicalKey.newBuilder()
				.setSystemValue(UNREGISTERED_NUMBER)
				.setTonic(19)
				.setScale(Audio.ScaleReference.newBuilder()
						.addIntervals(3).addIntervals(3).addIntervals(3).setName("exotic"))
				.setConfidence(0.42)
				.build();

		Audio.MusicalKey parsed = Audio.MusicalKey.parseFrom(original.toByteArray());
		Assert.assertEquals(UNREGISTERED_NUMBER, parsed.getSystemValue());
		Assert.assertEquals(19, parsed.getTonic());
		Assert.assertEquals(List.of(3, 3, 3), parsed.getScale().getIntervalsList());
		Assert.assertEquals("exotic", parsed.getScale().getName());
		Assert.assertEquals(0.42, parsed.getConfidence(), 0.0);
	}
}
