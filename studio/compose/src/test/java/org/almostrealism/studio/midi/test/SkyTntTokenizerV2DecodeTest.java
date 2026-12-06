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

package org.almostrealism.studio.midi.test;

import org.almostrealism.music.midi.MidiNoteEvent;
import org.almostrealism.studio.midi.SkyTntTokenizerV2;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Tests {@link SkyTntTokenizerV2#detokenize(int[][], int)}'s handling of
 * malformed token rows. Each decode helper validates every parameter slot
 * against its vocabulary range and returns {@code null} for an out-of-range
 * value; {@code detokenize} then drops that row rather than emitting a garbage
 * event. These guards exist because generated token rows are only as trustworthy
 * as the model that produced them, yet none of the round-trip tests reach the
 * rejection paths — a round trip only ever decodes rows the tokenizer itself
 * encoded, which are valid by construction.
 */
public class SkyTntTokenizerV2DecodeTest extends TestSuiteBase {

	/** Standard MIDI PPQ resolution. */
	private static final int TICKS_PER_BEAT = 480;

	/**
	 * Builds a well-formed NOTE row at tick 0 so it can be appended after a
	 * malformed row to prove the malformed row alone was dropped.
	 *
	 * @param pitch the MIDI pitch (0-127) encoded into the pitch slot
	 * @return an eight-slot NOTE token row
	 */
	private static int[] validNoteRow(int pitch) {
		return new int[] {
				SkyTntTokenizerV2.EVENT_NOTE,
				SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET,
				SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.CHANNEL_OFFSET,
				SkyTntTokenizerV2.PITCH_OFFSET + pitch,
				SkyTntTokenizerV2.VELOCITY_OFFSET + 80,
				SkyTntTokenizerV2.DURATION_OFFSET + 16
		};
	}

	/**
	 * Decodes a sequence whose first non-frame row is malformed and whose second
	 * is a valid note, and asserts only the valid note survives with the expected
	 * pitch.
	 *
	 * @param label        assertion label identifying the malformed scenario
	 * @param malformedRow the row expected to be rejected
	 */
	private void assertRowDropped(String label, int[] malformedRow) {
		SkyTntTokenizerV2 tokenizer = new SkyTntTokenizerV2();
		int[][] tokens = {
				{ SkyTntTokenizerV2.BOS_ID, 0, 0, 0, 0, 0, 0, 0 },
				malformedRow,
				validNoteRow(72),
				{ SkyTntTokenizerV2.EOS_ID, 0, 0, 0, 0, 0, 0, 0 }
		};

		List<MidiNoteEvent> decoded = tokenizer.detokenize(tokens, TICKS_PER_BEAT);

		assertEquals(label + ": only the valid note survives", 1, decoded.size());
		assertEquals(label + ": surviving pitch", 72, decoded.get(0).getPitch());
	}

	/** A row whose event token is none of PAD/BOS/EOS or the six event types is skipped. */
	@Test(timeout = 60000)
	public void unrecognizedEventTokenDropped() {
		assertRowDropped("unrecognized event token", new int[] {
				99, SkyTntTokenizerV2.TIME1_OFFSET, SkyTntTokenizerV2.TIME2_OFFSET,
				0, 0, 0, 0, 0 });
	}

	/** A row whose time1 slot is below its range is rejected before dispatch. */
	@Test(timeout = 60000)
	public void outOfRangeTime1Dropped() {
		assertRowDropped("time1 below range", new int[] {
				SkyTntTokenizerV2.EVENT_NOTE, 0, SkyTntTokenizerV2.TIME2_OFFSET,
				SkyTntTokenizerV2.TRACK_OFFSET, SkyTntTokenizerV2.CHANNEL_OFFSET,
				SkyTntTokenizerV2.PITCH_OFFSET, SkyTntTokenizerV2.VELOCITY_OFFSET,
				SkyTntTokenizerV2.DURATION_OFFSET });
	}

	/** A row whose time2 slot is above its range is rejected before dispatch. */
	@Test(timeout = 60000)
	public void outOfRangeTime2Dropped() {
		assertRowDropped("time2 above range", new int[] {
				SkyTntTokenizerV2.EVENT_NOTE, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET + 16,
				SkyTntTokenizerV2.TRACK_OFFSET, SkyTntTokenizerV2.CHANNEL_OFFSET,
				SkyTntTokenizerV2.PITCH_OFFSET, SkyTntTokenizerV2.VELOCITY_OFFSET,
				SkyTntTokenizerV2.DURATION_OFFSET });
	}

	/** A row whose time1 slot is above its range is rejected before dispatch. */
	@Test(timeout = 60000)
	public void outOfRangeTime1AboveDropped() {
		int[] row = validNoteRow(0);
		row[1] = SkyTntTokenizerV2.TIME1_OFFSET + 128;
		assertRowDropped("time1 above range", row);
	}

	/** A row whose time2 slot is below its range is rejected before dispatch. */
	@Test(timeout = 60000)
	public void outOfRangeTime2BelowDropped() {
		int[] row = validNoteRow(0);
		row[2] = SkyTntTokenizerV2.TIME2_OFFSET - 1;
		assertRowDropped("time2 below range", row);
	}

	/** A NOTE row whose pitch slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void noteWithOutOfRangePitchDropped() {
		int[] row = validNoteRow(0);
		row[5] = SkyTntTokenizerV2.PITCH_OFFSET + 128;
		assertRowDropped("note pitch above range", row);
	}

	/** A NOTE row whose track slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void noteWithOutOfRangeTrackDropped() {
		int[] row = validNoteRow(0);
		row[3] = SkyTntTokenizerV2.TRACK_OFFSET + 128;
		assertRowDropped("note track above range", row);
	}

	/** A NOTE row whose channel slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void noteWithOutOfRangeChannelDropped() {
		int[] row = validNoteRow(0);
		row[4] = SkyTntTokenizerV2.CHANNEL_OFFSET + 16;
		assertRowDropped("note channel above range", row);
	}

	/** A NOTE row whose velocity slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void noteWithOutOfRangeVelocityDropped() {
		int[] row = validNoteRow(0);
		row[6] = SkyTntTokenizerV2.VELOCITY_OFFSET + 128;
		assertRowDropped("note velocity above range", row);
	}

	/** A NOTE row whose duration slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void noteWithOutOfRangeDurationDropped() {
		int[] row = validNoteRow(0);
		row[7] = SkyTntTokenizerV2.DURATION_OFFSET + 2048;
		assertRowDropped("note duration above range", row);
	}

	/** A PATCH_CHANGE row whose patch slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void patchChangeWithOutOfRangePatchDropped() {
		assertRowDropped("patch above range", new int[] {
				SkyTntTokenizerV2.EVENT_PATCH_CHANGE, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET, SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.CHANNEL_OFFSET, SkyTntTokenizerV2.PATCH_OFFSET + 128,
				0, 0 });
	}

	/** A CONTROL_CHANGE row whose CC-value slot is below its range is rejected. */
	@Test(timeout = 60000)
	public void controlChangeWithOutOfRangeValueDropped() {
		assertRowDropped("cc value below range", new int[] {
				SkyTntTokenizerV2.EVENT_CONTROL_CHANGE, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET, SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.CHANNEL_OFFSET, SkyTntTokenizerV2.CONTROLLER_OFFSET,
				SkyTntTokenizerV2.VALUE_OFFSET - 1, 0 });
	}

	/** A CONTROL_CHANGE row whose controller slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void controlChangeWithOutOfRangeControllerDropped() {
		assertRowDropped("cc controller above range", new int[] {
				SkyTntTokenizerV2.EVENT_CONTROL_CHANGE, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET, SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.CHANNEL_OFFSET, SkyTntTokenizerV2.CONTROLLER_OFFSET + 128,
				SkyTntTokenizerV2.VALUE_OFFSET, 0 });
	}

	/** A SET_TEMPO row whose BPM slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void setTempoWithOutOfRangeBpmDropped() {
		assertRowDropped("bpm above range", new int[] {
				SkyTntTokenizerV2.EVENT_SET_TEMPO, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET, SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.BPM_OFFSET + 384, 0, 0, 0 });
	}

	/** A TIME_SIGNATURE row whose nn slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void timeSignatureWithOutOfRangeNnDropped() {
		assertRowDropped("nn above range", new int[] {
				SkyTntTokenizerV2.EVENT_TIME_SIGNATURE, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET, SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.NN_OFFSET + 16, SkyTntTokenizerV2.DD_OFFSET, 0, 0 });
	}

	/** A TIME_SIGNATURE row whose dd slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void timeSignatureWithOutOfRangeDdDropped() {
		assertRowDropped("dd above range", new int[] {
				SkyTntTokenizerV2.EVENT_TIME_SIGNATURE, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET, SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.NN_OFFSET, SkyTntTokenizerV2.DD_OFFSET + 4, 0, 0 });
	}

	/** A KEY_SIGNATURE row whose sf slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void keySignatureWithOutOfRangeSfDropped() {
		assertRowDropped("sf above range", new int[] {
				SkyTntTokenizerV2.EVENT_KEY_SIGNATURE, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET, SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.SF_OFFSET + 15, SkyTntTokenizerV2.MI_OFFSET, 0, 0 });
	}

	/** A KEY_SIGNATURE row whose mi slot is above its range is rejected. */
	@Test(timeout = 60000)
	public void keySignatureWithOutOfRangeMiDropped() {
		assertRowDropped("mi above range", new int[] {
				SkyTntTokenizerV2.EVENT_KEY_SIGNATURE, SkyTntTokenizerV2.TIME1_OFFSET,
				SkyTntTokenizerV2.TIME2_OFFSET, SkyTntTokenizerV2.TRACK_OFFSET,
				SkyTntTokenizerV2.SF_OFFSET, SkyTntTokenizerV2.MI_OFFSET + 2, 0, 0 });
	}

	/**
	 * A fully PAD row (event token PAD) between real events is skipped silently,
	 * exercising the frame-row continue branch for a non-BOS/EOS pad row.
	 */
	@Test(timeout = 60000)
	public void interiorPadRowSkipped() {
		SkyTntTokenizerV2 tokenizer = new SkyTntTokenizerV2();
		int[][] tokens = {
				{ SkyTntTokenizerV2.BOS_ID, 0, 0, 0, 0, 0, 0, 0 },
				validNoteRow(60),
				{ SkyTntTokenizerV2.PAD_ID, 0, 0, 0, 0, 0, 0, 0 },
				validNoteRow(64),
				{ SkyTntTokenizerV2.EOS_ID, 0, 0, 0, 0, 0, 0, 0 }
		};

		List<MidiNoteEvent> decoded = tokenizer.detokenize(tokens, TICKS_PER_BEAT);

		assertEquals("two notes survive, pad skipped", 2, decoded.size());
		assertEquals("first pitch", 60, decoded.get(0).getPitch());
		assertEquals("second pitch", 64, decoded.get(1).getPitch());
	}

	/**
	 * A valid note alongside an unrecognized row still decodes, confirming the
	 * reject path does not abort the whole sequence.
	 */
	@Test(timeout = 60000)
	public void validNoteDecodesDespiteNeighbouringReject() {
		SkyTntTokenizerV2 tokenizer = new SkyTntTokenizerV2();
		int[][] tokens = {
				validNoteRow(48),
				{ 7777, SkyTntTokenizerV2.TIME1_OFFSET, SkyTntTokenizerV2.TIME2_OFFSET,
						0, 0, 0, 0, 0 }
		};

		List<MidiNoteEvent> decoded = tokenizer.detokenize(tokens, TICKS_PER_BEAT);

		Assert.assertEquals("one event decoded", 1, decoded.size());
		Assert.assertEquals("event type", MidiNoteEvent.EventType.NOTE,
				decoded.get(0).getEventType());
		assertEquals("pitch", 48, decoded.get(0).getPitch());
	}
}
