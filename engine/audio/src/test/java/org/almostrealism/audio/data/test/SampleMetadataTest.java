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

import org.almostrealism.audio.data.InstrumentClassification;
import org.almostrealism.audio.data.MusicalKey;
import org.almostrealism.audio.data.OverridableValue;
import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Verifies the in-memory contract of the instrument/type, key, tempo and origin
 * metadata on {@link WaveDetails}: a user override takes precedence over the
 * computed value, and writing the computed slot (as re-analysis does) never
 * disturbs the override.
 */
public class SampleMetadataTest extends TestSuiteBase {

	/** A new record carries none of the metadata. */
	@Test(timeout = 10000)
	public void absentByDefault() {
		WaveDetails details = new WaveDetails("id");
		Assert.assertNull(details.getInstrument());
		Assert.assertNull(details.getKey());
		Assert.assertNull(details.getTempo());
		Assert.assertFalse(details.hasOrigin());
		Assert.assertNull(details.getOrigin());
		Assert.assertFalse(details.isInstrumentUserSet());
		Assert.assertFalse(details.isKeyUserSet());
		Assert.assertFalse(details.isTempoUserSet());
		Assert.assertTrue(details.getKeyValue().isEmpty());
	}

	/** With only a computed value, the resolved accessors return it and report it as not user-set. */
	@Test(timeout = 10000)
	public void computedOnlyResolvesToComputed() {
		WaveDetails details = new WaveDetails("id");
		MusicalKey key = new MusicalKey(MusicalKey.Tonic.A, MusicalKey.Mode.MINOR, 0.8);
		Tempo tempo = new Tempo(120.5, 0.6);
		InstrumentClassification instrument = new InstrumentClassification("kick", 0.9, "classifier-a");
		details.setComputedKey(key);
		details.setComputedTempo(tempo);
		details.setComputedInstrument(instrument);

		Assert.assertEquals(key, details.getKey());
		Assert.assertEquals(tempo, details.getTempo());
		Assert.assertEquals(instrument, details.getInstrument());
		Assert.assertFalse(details.isKeyUserSet());
		Assert.assertFalse(details.isTempoUserSet());
		Assert.assertFalse(details.isInstrumentUserSet());
	}

	/** With both slots set, the override wins and is reported as user-set. */
	@Test(timeout = 10000)
	public void overrideTakesPrecedence() {
		WaveDetails details = new WaveDetails("id");
		details.setComputedKey(new MusicalKey(MusicalKey.Tonic.A, MusicalKey.Mode.MINOR, 0.8));
		details.setComputedTempo(new Tempo(120.0, 0.6));
		details.setComputedInstrument(new InstrumentClassification("kick", 0.9, "classifier-a"));

		MusicalKey userKey = MusicalKey.userSet(MusicalKey.Tonic.C, MusicalKey.Mode.MAJOR);
		Tempo userTempo = Tempo.userSet(60.0);
		InstrumentClassification userInstrument = InstrumentClassification.userSet("snare");
		details.setKeyOverride(userKey);
		details.setTempoOverride(userTempo);
		details.setInstrumentOverride(userInstrument);

		Assert.assertEquals(userKey, details.getKey());
		Assert.assertEquals(userTempo, details.getTempo());
		Assert.assertEquals(userInstrument, details.getInstrument());
		Assert.assertTrue(details.isKeyUserSet());
		Assert.assertTrue(details.isTempoUserSet());
		Assert.assertTrue(details.isInstrumentUserSet());
		Assert.assertNull("a user correction carries no confidence", details.getKey().confidence());
		Assert.assertNull(details.getInstrument().classifierIdentifier());

		details.setKeyOverride(null);
		Assert.assertEquals("clearing the override falls back to the computed key",
				MusicalKey.Tonic.A, details.getKey().tonic());
		Assert.assertFalse(details.isKeyUserSet());
	}

	/**
	 * Re-analysis writes only the computed slot: the user override survives
	 * unchanged and still resolves, while the new estimate is retained beside it.
	 */
	@Test(timeout = 10000)
	public void reanalysisNeverOverwritesOverride() {
		WaveDetails details = new WaveDetails("id");
		MusicalKey userKey = MusicalKey.userSet(MusicalKey.Tonic.D, MusicalKey.Mode.MINOR);
		Tempo userTempo = Tempo.userSet(90.0);
		InstrumentClassification userInstrument = InstrumentClassification.userSet("pad");
		details.setKeyOverride(userKey);
		details.setTempoOverride(userTempo);
		details.setInstrumentOverride(userInstrument);

		MusicalKey estimate = new MusicalKey(MusicalKey.Tonic.F, MusicalKey.Mode.MAJOR, 0.4);
		details.setComputedKey(estimate);
		details.setComputedTempo(new Tempo(180.0, 0.3));
		details.setComputedInstrument(new InstrumentClassification("lead", 0.2, "classifier-b"));

		Assert.assertEquals(userKey, details.getKeyOverride());
		Assert.assertEquals(userKey, details.getKey());
		Assert.assertEquals(userTempo, details.getTempo());
		Assert.assertEquals(userInstrument, details.getInstrument());
		Assert.assertEquals("the machine estimate is retained", estimate, details.getComputedKey());
		Assert.assertEquals(180.0, details.getComputedTempo().bpm(), 0.0);
		Assert.assertEquals("lead", details.getComputedInstrument().label());
	}

	/** The holder applies the precedence rule and its updates leave the other slot alone. */
	@Test(timeout = 10000)
	public void overridableValueSlotsAreIndependent() {
		OverridableValue<String> value = OverridableValue.<String>empty().withComputed("a");
		Assert.assertEquals("a", value.resolved());
		Assert.assertFalse(value.isUserSet());

		OverridableValue<String> corrected = value.withOverride("b");
		Assert.assertEquals("b", corrected.resolved());
		Assert.assertTrue(corrected.isUserSet());
		Assert.assertEquals("a", corrected.computed());
		Assert.assertEquals("the original is immutable", null, value.override());

		OverridableValue<String> reanalysed = corrected.withComputed("c");
		Assert.assertEquals("b", reanalysed.override());
		Assert.assertEquals("b", reanalysed.resolved());
		Assert.assertFalse(reanalysed.isEmpty());
		Assert.assertTrue(reanalysed.withComputed(null).withOverride(null).isEmpty());
	}

	/** The origin is held exactly as given. */
	@Test(timeout = 10000)
	public void originRecordedAsGiven() {
		WaveDetails details = new WaveDetails("id");
		SampleOrigin origin = new SampleOrigin("", "Pack é", null);
		details.setOrigin(origin);
		Assert.assertTrue(details.hasOrigin());
		Assert.assertEquals("", details.getOrigin().sourceName());
		Assert.assertEquals("Pack é", details.getOrigin().packName());
		Assert.assertNull(details.getOrigin().sourceUrl());
	}

	/**
	 * Each tonic and mode carries a stable persisted number that is round-tripped by
	 * {@code forNumber}, independent of declaration order, and an unrecognised number
	 * decodes to {@code UNKNOWN} rather than throwing or returning the wrong constant.
	 */
	@Test(timeout = 10000)
	public void enumNumbersAreStableAndRoundTrip() {
		Assert.assertEquals(0, MusicalKey.Tonic.UNKNOWN.getNumber());
		Assert.assertEquals(1, MusicalKey.Tonic.C.getNumber());
		Assert.assertEquals(12, MusicalKey.Tonic.B.getNumber());
		Assert.assertEquals(0, MusicalKey.Mode.UNKNOWN.getNumber());
		Assert.assertEquals(1, MusicalKey.Mode.MAJOR.getNumber());
		Assert.assertEquals(2, MusicalKey.Mode.MINOR.getNumber());

		for (MusicalKey.Tonic tonic : MusicalKey.Tonic.values()) {
			Assert.assertEquals(tonic, MusicalKey.Tonic.forNumber(tonic.getNumber()));
		}
		for (MusicalKey.Mode mode : MusicalKey.Mode.values()) {
			Assert.assertEquals(mode, MusicalKey.Mode.forNumber(mode.getNumber()));
		}

		Assert.assertEquals(MusicalKey.Tonic.UNKNOWN, MusicalKey.Tonic.forNumber(13));
		Assert.assertEquals(MusicalKey.Tonic.UNKNOWN, MusicalKey.Tonic.forNumber(-1));
		Assert.assertEquals(MusicalKey.Mode.UNKNOWN, MusicalKey.Mode.forNumber(99));
	}

	/**
	 * A key requires a tonic and a mode ("unknown" is an explicit constant), and an
	 * instrument classification requires a label.
	 */
	@Test(timeout = 10000)
	public void valueTypesRejectMissingComponents() {
		assertRejected(() -> new MusicalKey(null, MusicalKey.Mode.MAJOR, null));
		assertRejected(() -> new MusicalKey(MusicalKey.Tonic.C, null, null));
		assertRejected(() -> new InstrumentClassification(null, null, null));
	}

	/**
	 * Asserts that constructing a value throws {@link NullPointerException}.
	 *
	 * @param construction the construction expected to be rejected
	 */
	private void assertRejected(Runnable construction) {
		try {
			construction.run();
		} catch (NullPointerException expected) {
			return;
		}
		Assert.fail("expected the construction to be rejected");
	}
}
