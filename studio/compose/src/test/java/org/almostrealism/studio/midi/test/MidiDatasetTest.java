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

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.midi.MidiCompoundToken;
import org.almostrealism.ml.midi.MidiTrainingConfig;
import org.almostrealism.ml.midi.MoonbeamConfig;
import org.almostrealism.optimize.ValueTarget;
import org.almostrealism.studio.midi.MidiDataset;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Set;

/**
 * Tests for {@link MidiDataset}: synthetic dataset generation, sequence
 * accounting, packing behavior at the maximum-sequence-length boundary, and
 * the one-hot training-pair encoding produced by the iterator.
 */
public class MidiDatasetTest extends TestSuiteBase {

    /**
     * Builds a list of {@code count} distinct non-special compound tokens. Each
     * token differs only in its velocity attribute ({@code 64 + i}), so the
     * tokens are individually identifiable (their {@link MidiCompoundToken#equals}
     * values differ) while every attribute stays well within its
     * decode-vocabulary range. Distinct tokens let packing tests assert that
     * token identity and order survive at sequence joins, not merely the packed
     * length.
     *
     * @param count number of tokens to produce
     * @return a mutable list of {@code count} distinct normal tokens
     */
    private static List<MidiCompoundToken> normalTokens(int count) {
        return normalTokens(count, 64);
    }

    /**
     * Builds a list of {@code count} distinct non-special compound tokens whose
     * velocities start at {@code velocityBase}. Supplying a different base for
     * each sequence in a packing test makes the sequences disjoint, so the
     * equality assertions catch a swap, duplication, or loss of whole groups —
     * not only drops or reorders within a single group.
     *
     * @param count        number of tokens to produce
     * @param velocityBase velocity of the first token; each subsequent token
     *                     increments it by one
     * @return a mutable list of {@code count} distinct normal tokens
     */
    private static List<MidiCompoundToken> normalTokens(int count, int velocityBase) {
        List<MidiCompoundToken> tokens = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            tokens.add(new MidiCompoundToken(10, 20, 5, 0, 0, velocityBase + i));
        }
        return tokens;
    }

    /**
     * Asserts that {@code vector} is a strict one-hot (really multi-hot) encoding
     * that lights exactly the given positions with {@code 1.0} and holds
     * {@code 0.0} everywhere else. Every index is checked explicitly — expected
     * positions must equal {@code 1.0} and all others must equal {@code 0.0} —
     * so a malformed vector that set an extra nonzero entry and offset it with a
     * negative or fractional value elsewhere (which a sum-only check would miss)
     * is rejected.
     *
     * @param message           assertion message prefix
     * @param vector            the encoded vector to inspect
     * @param expectedPositions the indices that must equal {@code 1.0}
     */
    private static void assertOneHot(String message, PackedCollection vector,
                                     int... expectedPositions) {
        double[] values = vector.doubleStream().toArray();
        Set<Integer> expected = new HashSet<>();
        for (int pos : expectedPositions) {
            expected.add(pos);
        }

        for (int i = 0; i < values.length; i++) {
            double want = expected.contains(i) ? 1.0 : 0.0;
            Assert.assertEquals(message + " at position " + i, want, values[i], 1e-6);
        }
    }

    /**
     * Verify {@link MidiDataset#synthetic} produces the requested number of
     * sequences, each framed with SOS and EOS, and reports the correct total
     * token count ({@code numSequences * (seqLength + 2)}).
     */
    @Test(timeout = 60000)
    public void syntheticProducesExpectedCounts() {
        MoonbeamConfig config = MoonbeamConfig.testConfig();
        MidiDataset dataset = MidiDataset.synthetic(3, 4, config);

        assertEquals("sequence count", 3, dataset.getSequenceCount());
        assertEquals("total token count (3 * (4 notes + SOS + EOS))",
                3 * (4 + 2), dataset.getTotalTokenCount());

        List<List<MidiCompoundToken>> packed = dataset.packSequences();
        assertEquals("18 tokens fit under maxSeqLen, packing into one group",
                1, packed.size());
        List<MidiCompoundToken> combined = packed.get(0);
        assertEquals("packed token count", 18, combined.size());

        for (int s = 0; s < 3; s++) {
            int base = s * 6;
            Assert.assertTrue("sequence " + s + " is framed with a leading SOS",
                    combined.get(base).isSOS());
            Assert.assertTrue("sequence " + s + " is framed with a trailing EOS",
                    combined.get(base + 5).isEOS());
            for (int n = 1; n <= 4; n++) {
                Assert.assertFalse("sequence " + s + " note " + n + " is a normal token",
                        combined.get(base + n).isSpecial());
            }
        }
    }

    /**
     * Verify two short sequences that jointly fit under {@code maxSeqLen} are
     * concatenated into a single packed sequence.
     */
    @Test(timeout = 60000)
    public void packSequencesCombinesShortSequences() {
        List<MidiCompoundToken> first = normalTokens(3);
        List<MidiCompoundToken> second = normalTokens(3, 100);
        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(first);
        sequences.add(second);

        MidiDataset dataset = new MidiDataset(sequences, MoonbeamConfig.testConfig(), 10);
        List<List<MidiCompoundToken>> packed = dataset.packSequences();

        assertEquals("packed group count", 1, packed.size());
        assertEquals("combined token count", 6, packed.get(0).size());

        List<MidiCompoundToken> expected = new ArrayList<>(first);
        expected.addAll(second);
        Assert.assertEquals("combined tokens preserve identity and order at the join",
                expected, packed.get(0));
    }

    /**
     * Verify that when adding the next sequence would exceed {@code maxSeqLen},
     * the accumulated buffer is flushed first, yielding separate packed groups.
     */
    @Test(timeout = 60000)
    public void packSequencesFlushesWhenExceedingMax() {
        List<MidiCompoundToken> first = normalTokens(6);
        List<MidiCompoundToken> second = normalTokens(6, 100);
        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(first);
        sequences.add(second);

        MidiDataset dataset = new MidiDataset(sequences, MoonbeamConfig.testConfig(), 10);
        List<List<MidiCompoundToken>> packed = dataset.packSequences();

        assertEquals("packed group count", 2, packed.size());
        assertEquals("first group size", 6, packed.get(0).size());
        assertEquals("second group size", 6, packed.get(1).size());
        Assert.assertEquals("first group holds the first sequence unchanged",
                first, packed.get(0));
        Assert.assertEquals("second group holds the second sequence unchanged",
                second, packed.get(1));
    }

    /**
     * Verify a single sequence longer than {@code maxSeqLen} is truncated to
     * exactly {@code maxSeqLen} tokens and emitted as its own packed group.
     */
    @Test(timeout = 60000)
    public void packSequencesTruncatesOversizeSequence() {
        List<MidiCompoundToken> oversize = normalTokens(15);
        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(oversize);

        MidiDataset dataset = new MidiDataset(sequences, MoonbeamConfig.testConfig(), 10);
        List<List<MidiCompoundToken>> packed = dataset.packSequences();

        assertEquals("packed group count", 1, packed.size());
        assertEquals("truncated to maxSeqLen", 10, packed.get(0).size());
        Assert.assertEquals("truncation keeps the leading maxSeqLen tokens in order",
                oversize.subList(0, 10), packed.get(0));
    }

    /**
     * Verify that an oversize sequence following a partially-filled buffer both
     * flushes the buffer and emits the oversize sequence truncated to
     * {@code maxSeqLen}.
     */
    @Test(timeout = 60000)
    public void packSequencesFlushesBufferBeforeOversize() {
        List<MidiCompoundToken> buffered = normalTokens(5);
        List<MidiCompoundToken> oversize = normalTokens(15, 100);
        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(buffered);
        sequences.add(oversize);

        MidiDataset dataset = new MidiDataset(sequences, MoonbeamConfig.testConfig(), 10);
        List<List<MidiCompoundToken>> packed = dataset.packSequences();

        assertEquals("packed group count", 2, packed.size());
        assertEquals("flushed buffer size", 5, packed.get(0).size());
        assertEquals("truncated oversize size", 10, packed.get(1).size());
        Assert.assertEquals("flushed buffer holds the first sequence unchanged",
                buffered, packed.get(0));
        Assert.assertEquals("oversize sequence truncated to its leading maxSeqLen tokens",
                oversize.subList(0, 10), packed.get(1));
    }

    /**
     * Verify the iterator emits one training pair per adjacent token transition
     * within each packed sequence, that inputs/targets are shaped over the
     * decode vocabulary, and that the one-hot encoding lights the exact
     * vocabulary positions expected for each token with zeros everywhere else.
     *
     * <p>A special token (SOS/EOS) lights only position {@code 0} (the
     * {@code sos_out} step of the flat decode vocabulary). The normal token
     * {@code (onset=10, duration=20, octave=5, pitchClass=0, instrument=0,
     * velocity=64)} lights {@code offset[attr] + value} for each attribute,
     * which with the documented layout
     * {@code [sos_out(1), onset@1, duration@4100, octave@8199, pitchClass@8212,
     * instrument@8226, velocity@8357]} gives positions
     * {@code {11, 4120, 8204, 8212, 8226, 8421}}.</p>
     */
    @Test(timeout = 120000)
    public void iteratorEncodesOneHotTrainingPairs() {
        MoonbeamConfig config = MoonbeamConfig.testConfig();

        List<MidiCompoundToken> sequence = new ArrayList<>();
        sequence.add(MidiCompoundToken.sos());
        sequence.add(new MidiCompoundToken(10, 20, 5, 0, 0, 64));
        sequence.add(MidiCompoundToken.eos());

        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(sequence);

        MidiDataset dataset = new MidiDataset(sequences, config, 100);
        List<ValueTarget<PackedCollection>> pairs = new ArrayList<>();
        Iterator<ValueTarget<PackedCollection>> it = dataset.iterator();
        while (it.hasNext()) {
            pairs.add(it.next());
        }

        assertEquals("pair count = sequence length - 1", 2, pairs.size());

        PackedCollection sosInput = pairs.get(0).getInput();
        PackedCollection normalTarget = pairs.get(0).getExpectedOutput();
        PackedCollection normalInput = pairs.get(1).getInput();
        PackedCollection eosTarget = pairs.get(1).getExpectedOutput();

        assertEquals("input vocab size", config.decodeVocabSize,
                sosInput.getShape().getTotalSize());
        assertEquals("target vocab size", config.decodeVocabSize,
                normalTarget.getShape().getTotalSize());

        assertOneHot("SOS input", sosInput, 0);
        assertOneHot("EOS target", eosTarget, 0);

        int[] normalPositions = {11, 4120, 8204, 8212, 8226, 8421};
        assertOneHot("normal token (target)", normalTarget, normalPositions);
        assertOneHot("normal token (input)", normalInput, normalPositions);
    }

    /**
     * Verify loading from a directory that contains no MIDI files yields an
     * empty dataset rather than throwing.
     *
     * @throws Exception if the temporary directory cannot be created or read
     */
    @Test(timeout = 60000)
    public void emptyDirectoryYieldsNoSequences() throws Exception {
        File dir = Files.createTempDirectory("midi-dataset-empty").toFile();
        dir.deleteOnExit();

        MidiDataset dataset = new MidiDataset(dir, MoonbeamConfig.testConfig(),
                MidiTrainingConfig.testConfig());

        assertEquals("no sequences loaded", 0, dataset.getSequenceCount());
        assertEquals("no tokens loaded", 0, dataset.getTotalTokenCount());
    }
}
