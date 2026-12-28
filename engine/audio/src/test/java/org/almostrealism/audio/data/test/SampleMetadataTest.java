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
import org.almostrealism.audio.data.OverridableValue;
import org.almostrealism.audio.data.ValueOption;
import org.almostrealism.audio.data.SampleOrigin;
import org.almostrealism.audio.data.SampleOrigins;
import org.almostrealism.audio.data.Tempo;
import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.audio.tone.MusicalKey;
import org.almostrealism.audio.tone.Scale;
import org.almostrealism.audio.tone.ScaleShape;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.audio.tone.WesternChromaticSystem;
import org.almostrealism.audio.tone.WesternScales;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Verifies the in-memory contract of the instrument/type, key, tempo and origin
 * metadata on {@link WaveDetails} — a user override takes precedence over the
 * computed value, and writing the computed slot (as re-analysis does) never
 * disturbs the override — and the identity of the general {@link MusicalKey}:
 * octave-free, spelling-free, with mode carried as a {@link org.almostrealism.audio.tone.ScaleShape}.
 */
public class SampleMetadataTest extends TestSuiteBase {

	/** C-origin pitch class of C. */
	private static final int C = 0;
	/** C-origin pitch class of D. */
	private static final int D = 2;
	/** C-origin pitch class of F. */
	private static final int F = 5;
	/** C-origin pitch class of F#. */
	private static final int F_SHARP = 6;
	/** C-origin pitch class of A. */
	private static final int A = 9;

	/**
	 * Builds a key under the Western chromatic system.
	 *
	 * @param tonicClass the C-origin tonic pitch class
	 * @param confidence the confidence, or {@code null}
	 * @param minor      {@code true} for a minor scale, {@code false} for major
	 * @return the key
	 */
	private static MusicalKey key(int tonicClass, Double confidence, boolean minor) {
		return new MusicalKey(WesternChromaticSystem.INSTANCE, tonicClass,
				minor ? WesternScales.minorShape() : WesternScales.majorShape(), confidence);
	}

	/** A new record carries none of the metadata. */
	@Test(timeout = 10000)
	public void absentByDefault() {
		WaveDetails details = new WaveDetails("id");
		Assert.assertNull(details.getInstrument());
		Assert.assertNull(details.getKey());
		Assert.assertNull(details.getTempo());
		Assert.assertTrue(details.getOrigins().isEmpty());
		Assert.assertNull(details.getOrigins().first());
		Assert.assertFalse(details.isInstrumentUserSet());
		Assert.assertFalse(details.isKeyUserSet());
		Assert.assertFalse(details.isTempoUserSet());
		Assert.assertTrue(details.getKeyValue().isEmpty());
	}

	/** With only a computed value, the resolved accessors return it and report it as not user-set. */
	@Test(timeout = 10000)
	public void computedOnlyResolvesToComputed() {
		WaveDetails details = new WaveDetails("id");
		MusicalKey key = key(A, 0.8, true);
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
		details.setComputedKey(key(A, 0.8, true));
		details.setComputedTempo(new Tempo(120.0, 0.6));
		details.setComputedInstrument(new InstrumentClassification("kick", 0.9, "classifier-a"));

		MusicalKey userKey = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, C, WesternScales.majorShape());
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
				A, details.getKey().tonicClass());
		Assert.assertFalse(details.isKeyUserSet());
	}

	/**
	 * Re-analysis writes only the computed slot: the user override survives
	 * unchanged and still resolves, while the new estimate is retained beside it.
	 */
	@Test(timeout = 10000)
	public void reanalysisNeverOverwritesOverride() {
		WaveDetails details = new WaveDetails("id");
		MusicalKey userKey = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, D, WesternScales.minorShape());
		Tempo userTempo = Tempo.userSet(90.0);
		InstrumentClassification userInstrument = InstrumentClassification.userSet("pad");
		details.setKeyOverride(userKey);
		details.setTempoOverride(userTempo);
		details.setInstrumentOverride(userInstrument);

		MusicalKey estimate = key(F, 0.4, false);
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

	/**
	 * The record has one constructor, the canonical {@code (computed, user)} one, so a call with an
	 * explicit type argument and {@code null} arguments is not ambiguous: a {@code null} user slot
	 * means there is no correction, and a plain override is assigned as {@link ValueOption#of(Object)}.
	 */
	@Test(timeout = 10000)
	public void canonicalConstructorIsTheOnlyConstructor() {
		Assert.assertEquals(1, OverridableValue.class.getConstructors().length);

		OverridableValue<String> corrected = new OverridableValue<String>("a", ValueOption.of("b"));
		Assert.assertEquals("a", corrected.computed());
		Assert.assertEquals("b", corrected.override());
		Assert.assertEquals("b", corrected.resolved());

		OverridableValue<String> uncorrected = new OverridableValue<String>("a", null);
		Assert.assertFalse(uncorrected.isUserSet());
		Assert.assertEquals("a", uncorrected.resolved());
		Assert.assertEquals(OverridableValue.<String>empty(), new OverridableValue<String>(null, null));
		Assert.assertTrue(new OverridableValue<String>(null, null).isEmpty());
	}

	/**
	 * The user slot is assigned none directly: a correction with no value that hides the computed
	 * value, survives re-analysis, and is cleared by removing the correction or by setting a value.
	 */
	@Test(timeout = 10000)
	public void overrideNoneIsAUserCorrectionWithNoValue() {
		OverridableValue<String> none = OverridableValue.<String>empty().withComputed("a").withUser(ValueOption.none());
		Assert.assertTrue(none.isUserSet());
		Assert.assertTrue(none.isOverrideNone());
		Assert.assertTrue("the user slot itself holds none", none.user().isNone());
		Assert.assertNull(none.override());
		Assert.assertNull(none.resolved());
		Assert.assertEquals("the estimate is kept", "a", none.computed());
		Assert.assertFalse(none.isEmpty());
		Assert.assertFalse("a none with no estimate is still a correction",
				OverridableValue.<String>empty().withUser(ValueOption.none()).isEmpty());
		Assert.assertEquals("none maps to none", ValueOption.none(), none.map(String::length).user());

		OverridableValue<String> reanalysed = none.withComputed("c");
		Assert.assertTrue(reanalysed.isOverrideNone());
		Assert.assertNull(reanalysed.resolved());

		Assert.assertFalse(none.withOverride(null).isUserSet());
		Assert.assertEquals("a", none.withOverride(null).resolved());
		Assert.assertEquals("b", none.withOverride("b").resolved());
		Assert.assertFalse(none.withOverride("b").isOverrideNone());
	}

	/**
	 * A correction is assigned to the user slot directly as a value or none, and only a real change
	 * advances the correction revision: setting the correction already present, or clearing one that
	 * is not there, changes nothing (so a concurrent analysis write is not made stale for nothing).
	 */
	@Test(timeout = 10000)
	public void correctionsAreAssignedDirectlyAndOnlyChangesAdvanceTheRevision() {
		WaveDetails details = new WaveDetails("direct");
		details.setKeyEstimatorVersion("key1");
		details.setTempoEstimatorVersion("tempo1");

		Assert.assertFalse("clearing an absent key correction changed it", details.setKeyCorrection(null));
		Assert.assertFalse("clearing an absent tempo correction changed it", details.setTempoCorrection(null));
		details.setKeyOverride(null);
		details.setTempoOverride(null);
		Assert.assertEquals(0, details.getKeyCorrectionRevision());
		Assert.assertEquals(0, details.getTempoCorrectionRevision());
		Assert.assertEquals("an absent correction's removal cleared the version", "key1", details.getKeyEstimatorVersion());
		Assert.assertEquals("tempo1", details.getTempoEstimatorVersion());

		Assert.assertTrue(details.setTempoCorrection(ValueOption.none()));
		Assert.assertTrue(details.getTempoCorrection().isNone());
		Assert.assertNull(details.getTempo());
		Assert.assertFalse("setting none again changed it", details.setTempoCorrection(ValueOption.none()));
		Assert.assertEquals(1, details.getTempoCorrectionRevision());

		MusicalKey key = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, A, WesternScales.minorShape());
		Assert.assertTrue(details.setKeyCorrection(ValueOption.of(key)));
		Assert.assertFalse("setting the same key again changed it", details.setKeyCorrection(ValueOption.of(key)));
		Assert.assertEquals(key, details.getKeyCorrection().value());
		Assert.assertTrue("none replaces a value", details.setKeyCorrection(ValueOption.none()));
		Assert.assertEquals(2, details.getKeyCorrectionRevision());

		Assert.assertTrue(details.setKeyCorrection(null));
		Assert.assertNull(details.getKeyCorrection());
		Assert.assertEquals("", details.getKeyEstimatorVersion());
		Assert.assertEquals(3, details.getKeyCorrectionRevision());
	}

	/**
	 * An estimate is written only when the correction revision is still the one read before the
	 * estimator ran; a correction set and removed in between discards it, so the attribute stays
	 * owed an estimate as the removal asked.
	 */
	@Test(timeout = 10000)
	public void estimateIsDiscardedWhenTheCorrectionChangedMeanwhile() {
		WaveDetails details = new WaveDetails("estimate");
		Tempo estimate = new Tempo(120.0, 0.9);

		int before = details.getTempoCorrectionRevision();
		details.setTempoOverride(Tempo.userSet(90.0));
		details.setTempoOverride(null);
		Assert.assertFalse(details.setEstimatedTempo(estimate, "tempo1", before));
		Assert.assertNull("a stale estimate was written", details.getComputedTempo());
		Assert.assertEquals("a stale estimate marked the tempo current", "", details.getTempoEstimatorVersion());

		Assert.assertTrue(details.setEstimatedTempo(estimate, "tempo1", details.getTempoCorrectionRevision()));
		Assert.assertEquals(estimate, details.getComputedTempo());
		Assert.assertEquals("tempo1", details.getTempoEstimatorVersion());
	}

	/** Removing a user-none key or tempo clears its estimator version so it is estimated again. */
	@Test(timeout = 10000)
	public void removingANoneCorrectionClearsTheVersion() {
		WaveDetails details = new WaveDetails("none");
		details.setKeyEstimatorVersion("key1");
		details.setTempoEstimatorVersion("tempo1");
		details.setKeyOverrideNone();
		details.setTempoOverrideNone();
		Assert.assertTrue(details.isKeyUserSet());
		Assert.assertTrue(details.isTempoOverrideNone());

		details.setKeyOverride(null);
		details.setTempoOverride(null);
		Assert.assertFalse(details.isKeyUserSet());
		Assert.assertFalse(details.isTempoOverrideNone());
		Assert.assertEquals("", details.getKeyEstimatorVersion());
		Assert.assertEquals("", details.getTempoEstimatorVersion());
	}

	/**
	 * Carrying user fields keeps the job's computed values and takes the stored rank and
	 * corrections, including explicit none; when the stored and job copies disagree on whether a
	 * key or tempo is user-set, the stored estimator version wins, otherwise the job's is kept.
	 */
	@Test(timeout = 10000)
	public void copyUserFieldsFromTakesTheStoredCorrections() {
		WaveDetails stored = new WaveDetails("id");
		stored.setRank(3.0);
		stored.setKeyOverride(MusicalKey.userSet(WesternChromaticSystem.INSTANCE, A, WesternScales.minorShape()));
		stored.setTempoOverrideNone();
		stored.setInstrumentOverride(InstrumentClassification.userSet("pad"));
		stored.setKeyEstimatorVersion("");
		stored.setTempoEstimatorVersion("");

		WaveDetails job = new WaveDetails("id");
		job.setComputedKey(key(C, 0.8, false));
		job.setKeyEstimatorVersion("key1");
		job.setComputedTempo(new Tempo(120.0, 0.9));
		job.setTempoEstimatorVersion("tempo1");
		job.setComputedInstrument(new InstrumentClassification("lead", 0.5, "c"));

		job.copyUserFieldsFrom(stored, true);

		Assert.assertEquals(3.0, job.getRank(), 0.0);
		Assert.assertEquals(stored.getKeyOverride(), job.getKey());
		Assert.assertEquals(key(C, 0.8, false), job.getComputedKey());
		Assert.assertTrue(job.isTempoOverrideNone());
		Assert.assertEquals(120.0, job.getComputedTempo().bpm(), 0.0);
		Assert.assertEquals("pad", job.getInstrument().label());
		Assert.assertEquals("lead", job.getComputedInstrument().label());
		Assert.assertEquals("user-set state differs, so the stored version wins", "", job.getKeyEstimatorVersion());
		Assert.assertEquals("", job.getTempoEstimatorVersion());

		WaveDetails plain = new WaveDetails("id");
		WaveDetails estimated = new WaveDetails("id");
		estimated.setKeyEstimatorVersion("key2");
		estimated.copyUserFieldsFrom(plain, true);
		Assert.assertEquals("same user-set state keeps the job's version", "key2", estimated.getKeyEstimatorVersion());
		Assert.assertFalse(estimated.isKeyUserSet());

		WaveDetails withOverride = new WaveDetails("id");
		withOverride.setKeyOverride(key(D, null, true));
		withOverride.setKeyEstimatorVersion("key1");
		WaveDetails removed = new WaveDetails("id");
		removed.copyUserFieldsFrom(withOverride, true);
		withOverride.setKeyOverride(null);
		removed.copyUserFieldsFrom(withOverride, true);
		Assert.assertFalse("a removed correction is not resurrected", removed.isKeyUserSet());
		Assert.assertEquals("", removed.getKeyEstimatorVersion());
	}

	/** The origin is held exactly as given. */
	@Test(timeout = 10000)
	public void originRecordedAsGiven() {
		WaveDetails details = new WaveDetails("id");
		SampleOrigin origin = new SampleOrigin("", "Pack é", null);
		details.getOrigins().set(origin);
		Assert.assertFalse(details.getOrigins().isEmpty());
		Assert.assertEquals("", details.getOrigins().first().sourceName());
		Assert.assertEquals("Pack é", details.getOrigins().first().packName());
		Assert.assertNull(details.getOrigins().first().sourceUrl());
	}

	/**
	 * Several origins are held first-recorded first; adding an equal origin changes
	 * nothing; the first stays {@link SampleOrigins#first()}; clearing clears all.
	 */
	@Test(timeout = 10000)
	public void severalOriginsFirstRecordedFirst() {
		SampleOrigin first = new SampleOrigin("store-a.com", "Pack 1", "https://store-a.com/p1");
		SampleOrigin second = new SampleOrigin("store-a.com", "Pack 2", null);
		SampleOrigin third = new SampleOrigin(null, "Loose", null);

		WaveDetails details = new WaveDetails("id");
		Assert.assertTrue(details.getOrigins().isEmpty());
		Assert.assertTrue(details.getOrigins().add(first));
		Assert.assertTrue(details.getOrigins().add(second));
		Assert.assertFalse("an equal origin adds nothing",
				details.getOrigins().add(new SampleOrigin("store-a.com", "Pack 1", "https://store-a.com/p1")));
		Assert.assertFalse(details.getOrigins().add(second));
		Assert.assertFalse(details.getOrigins().add(null));
		Assert.assertTrue(details.getOrigins().add(third));

		Assert.assertEquals(List.of(first, second, third), details.getOrigins().all());
		Assert.assertEquals(first, details.getOrigins().first());
		try {
			details.getOrigins().all().add(third);
			Assert.fail("the origins list must be unmodifiable");
		} catch (UnsupportedOperationException expected) {
			// the list is read-only
		}

		details.getOrigins().set(null);
		Assert.assertNull(details.getOrigins().first());
		Assert.assertTrue(details.getOrigins().isEmpty());
	}

	/**
	 * {@link SampleOrigins#contains(SampleOrigin)} matches an origin equal in all three
	 * components and nothing else, never {@code null}; {@link SampleOrigins#isEmpty()}
	 * follows every add, replacement and clear.
	 */
	@Test(timeout = 10000)
	public void containsMatchesOnlyEqualOrigins() {
		SampleOrigin held = new SampleOrigin("store-a.com", "Pack 1", "https://store-a.com/p1");
		SampleOrigins origins = new WaveDetails("id").getOrigins();
		Assert.assertTrue(origins.isEmpty());
		Assert.assertFalse(origins.contains(held));
		Assert.assertFalse(origins.contains(null));

		Assert.assertTrue(origins.add(held));
		Assert.assertFalse(origins.isEmpty());
		Assert.assertTrue("an equal, distinct instance is held",
				origins.contains(new SampleOrigin("store-a.com", "Pack 1", "https://store-a.com/p1")));
		Assert.assertFalse("a different link is a different origin",
				origins.contains(new SampleOrigin("store-a.com", "Pack 1", null)));
		Assert.assertFalse(origins.contains(new SampleOrigin("store-a.com", "Pack 2", "https://store-a.com/p1")));
		Assert.assertFalse(origins.contains(null));

		SampleOrigin other = new SampleOrigin(null, "Loose", null);
		origins.set(other);
		Assert.assertFalse("replaced origins are no longer held", origins.contains(held));
		Assert.assertTrue(origins.contains(other));

		origins.set(null);
		Assert.assertTrue(origins.isEmpty());
		Assert.assertFalse(origins.contains(other));
	}

	/**
	 * Replacing a non-null origin with {@link SampleOrigins#set(SampleOrigin)} drops
	 * every additional origin, so no stale provenance survives the replacement;
	 * {@link SampleOrigins#add(SampleOrigin)} still appends afterwards.
	 */
	@Test(timeout = 10000)
	public void setOriginReplacesEveryOrigin() {
		SampleOrigin a = new SampleOrigin("a", null, null);
		SampleOrigin b = new SampleOrigin("b", null, null);
		SampleOrigin c = new SampleOrigin("c", null, null);

		WaveDetails details = new WaveDetails("id");
		details.getOrigins().add(a);
		details.getOrigins().add(b);
		Assert.assertEquals(List.of(a, b), details.getOrigins().all());

		details.getOrigins().set(c);
		Assert.assertEquals(c, details.getOrigins().first());
		Assert.assertEquals(List.of(c), details.getOrigins().all());

		Assert.assertTrue(details.getOrigins().add(a));
		Assert.assertEquals(List.of(c, a), details.getOrigins().all());
	}

	/**
	 * Key identity is {@code (system, tonicClass, scaleShape)}: it ignores the
	 * octave a tonic is rendered at and the spelling the scale is named with, but
	 * distinguishes tonic, mode and confidence.
	 */
	@Test(timeout = 10000)
	public void keyIdentityIsOctaveAndSpellingFree() {
		MusicalKey cMajor = key(C, 0.5, false);
		MusicalKey cMajorAgain = key(C, 0.5, false);
		Assert.assertEquals("identity is value-based", cMajor, cMajorAgain);
		Assert.assertEquals(cMajor.hashCode(), cMajorAgain.hashCode());

		// A different tonic, mode or confidence is a different key.
		Assert.assertNotEquals(cMajor, key(C, 0.5, true));
		Assert.assertNotEquals(cMajor, key(A, 0.5, false));
		Assert.assertNotEquals(cMajor, key(C, 0.6, false));

		// The scale shape's advisory name is not part of identity: the same
		// interval pattern under a different name is the same key.
		MusicalKey renamed = new MusicalKey(WesternChromaticSystem.INSTANCE, C,
				new ScaleShape(new int[] {2, 2, 1, 2, 2, 2, 1}, "ionian"), 0.5);
		Assert.assertEquals("an advisory name is not identity", cMajor, renamed);

		// Rendering at different octaves yields different positions for the same key.
		KeyPosition<?> low = cMajor.tonicKeyPosition(2);
		KeyPosition<?> high = cMajor.tonicKeyPosition(4);
		Assert.assertNotEquals(low.position(), high.position());
	}

	/**
	 * The tonic resolves through the system's C-origin to the expected
	 * {@link WesternChromatic} note, three semitones above A0 for pitch class 0.
	 */
	@Test(timeout = 10000)
	public void tonicResolvesWithCOrigin() {
		// C at scientific octave 4 is middle C (C4, position 39), proving 0 = C, not A.
		Assert.assertEquals(WesternChromatic.C4, key(C, null, false).tonicKeyPosition(4));
		// A at scientific octave 4 is concert A (A4, position 48).
		Assert.assertEquals(WesternChromatic.A4, key(A, null, true).tonicKeyPosition(4));
		Assert.assertEquals(39, key(C, null, false).tonicKeyPosition(4).position());
	}

	/** The scale reconstructs the mode's notes by walking its intervals from the tonic. */
	@Test(timeout = 10000)
	public void scaleReconstructsFromShape() {
		Scale<?> cMajor = key(C, null, false).scale(4);
		Assert.assertEquals(7, cMajor.length());
		Assert.assertEquals(WesternChromatic.C4, cMajor.valueAt(0));
		Assert.assertEquals(WesternChromatic.D4, cMajor.valueAt(1));
		Assert.assertEquals(WesternChromatic.E4, cMajor.valueAt(2));
		Assert.assertEquals(WesternChromatic.F4, cMajor.valueAt(3));
		Assert.assertEquals(WesternChromatic.G4, cMajor.valueAt(4));
		Assert.assertEquals(WesternChromatic.A4, cMajor.valueAt(5));
		Assert.assertEquals(WesternChromatic.B4, cMajor.valueAt(6));

		// Minor flattens the third, sixth and seventh relative to major.
		Scale<?> aMinor = key(A, null, true).scale(4);
		Assert.assertEquals(WesternChromatic.A4, aMinor.valueAt(0));
		Assert.assertEquals(WesternChromatic.C5, aMinor.valueAt(2));

		// A key with no scale shape has no scale.
		Assert.assertNull(MusicalKey.userSet(WesternChromaticSystem.INSTANCE, F_SHARP, null).scale(4));
	}

	/** A user-set key carries no confidence. */
	@Test(timeout = 10000)
	public void userSetCarriesNoConfidence() {
		MusicalKey userKey = MusicalKey.userSet(WesternChromaticSystem.INSTANCE, F_SHARP, WesternScales.minorShape());
		Assert.assertNull(userKey.confidence());
		Assert.assertEquals(F_SHARP, userKey.tonicClass());
		Assert.assertEquals(WesternScales.minorShape(), userKey.scaleShape());
	}

	/**
	 * A key requires a pitch system and a tonic within that system's period, and an
	 * instrument classification requires a label.
	 */
	@Test(timeout = 10000)
	public void valueTypesRejectMissingComponents() {
		assertRejected(() -> new MusicalKey(null, C, WesternScales.majorShape(), null), NullPointerException.class);
		// Tonic must be a pitch class in [0, 12) for the Western system.
		assertRejected(() -> new MusicalKey(WesternChromaticSystem.INSTANCE, 12, WesternScales.majorShape(), null),
				IllegalArgumentException.class);
		assertRejected(() -> new MusicalKey(WesternChromaticSystem.INSTANCE, -1, WesternScales.majorShape(), null),
				IllegalArgumentException.class);
		assertRejected(() -> new InstrumentClassification(null, null, null), NullPointerException.class);
	}

	/**
	 * Asserts that running the given construction throws the expected exception.
	 *
	 * @param construction the construction expected to be rejected
	 * @param expected     the exception type expected
	 */
	private void assertRejected(Runnable construction, Class<? extends RuntimeException> expected) {
		try {
			construction.run();
		} catch (RuntimeException e) {
			if (!expected.isInstance(e)) {
				Assert.fail("expected " + expected.getSimpleName() + " but got " + e.getClass().getSimpleName());
			}
			return;
		}
		Assert.fail("expected the construction to be rejected");
	}
}
