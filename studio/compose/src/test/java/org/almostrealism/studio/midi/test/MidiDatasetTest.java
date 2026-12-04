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
import java.util.Iterator;
import java.util.List;

/**
 * Tests for {@link MidiDataset}: synthetic dataset generation, sequence
 * accounting, packing behavior at the maximum-sequence-length boundary, and
 * the one-hot training-pair encoding produced by the iterator.
 */
public class MidiDatasetTest extends TestSuiteBase {

    /**
     * Builds a list of {@code count} identical non-special compound tokens.
     * The attribute values are small and well within every decode-vocabulary
     * range, so each token one-hot encodes to exactly six distinct positions.
     *
     * @param count number of tokens to produce
     * @return a mutable list of {@code count} normal tokens
     */
    private static List<MidiCompoundToken> normalTokens(int count) {
        List<MidiCompoundToken> tokens = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            tokens.add(new MidiCompoundToken(10, 20, 5, 0, 0, 64));
        }
        return tokens;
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
    }

    /**
     * Verify two short sequences that jointly fit under {@code maxSeqLen} are
     * concatenated into a single packed sequence.
     */
    @Test(timeout = 60000)
    public void packSequencesCombinesShortSequences() {
        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(normalTokens(3));
        sequences.add(normalTokens(3));

        MidiDataset dataset = new MidiDataset(sequences, MoonbeamConfig.testConfig(), 10);
        List<List<MidiCompoundToken>> packed = dataset.packSequences();

        assertEquals("packed group count", 1, packed.size());
        assertEquals("combined token count", 6, packed.get(0).size());
    }

    /**
     * Verify that when adding the next sequence would exceed {@code maxSeqLen},
     * the accumulated buffer is flushed first, yielding separate packed groups.
     */
    @Test(timeout = 60000)
    public void packSequencesFlushesWhenExceedingMax() {
        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(normalTokens(6));
        sequences.add(normalTokens(6));

        MidiDataset dataset = new MidiDataset(sequences, MoonbeamConfig.testConfig(), 10);
        List<List<MidiCompoundToken>> packed = dataset.packSequences();

        assertEquals("packed group count", 2, packed.size());
        assertEquals("first group size", 6, packed.get(0).size());
        assertEquals("second group size", 6, packed.get(1).size());
    }

    /**
     * Verify a single sequence longer than {@code maxSeqLen} is truncated to
     * exactly {@code maxSeqLen} tokens and emitted as its own packed group.
     */
    @Test(timeout = 60000)
    public void packSequencesTruncatesOversizeSequence() {
        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(normalTokens(15));

        MidiDataset dataset = new MidiDataset(sequences, MoonbeamConfig.testConfig(), 10);
        List<List<MidiCompoundToken>> packed = dataset.packSequences();

        assertEquals("packed group count", 1, packed.size());
        assertEquals("truncated to maxSeqLen", 10, packed.get(0).size());
    }

    /**
     * Verify that an oversize sequence following a partially-filled buffer both
     * flushes the buffer and emits the oversize sequence truncated to
     * {@code maxSeqLen}.
     */
    @Test(timeout = 60000)
    public void packSequencesFlushesBufferBeforeOversize() {
        List<List<MidiCompoundToken>> sequences = new ArrayList<>();
        sequences.add(normalTokens(5));
        sequences.add(normalTokens(15));

        MidiDataset dataset = new MidiDataset(sequences, MoonbeamConfig.testConfig(), 10);
        List<List<MidiCompoundToken>> packed = dataset.packSequences();

        assertEquals("packed group count", 2, packed.size());
        assertEquals("flushed buffer size", 5, packed.get(0).size());
        assertEquals("truncated oversize size", 10, packed.get(1).size());
    }

    /**
     * Verify the iterator emits one training pair per adjacent token transition
     * within each packed sequence, that inputs/targets are shaped over the
     * decode vocabulary, and that the one-hot encoding lights one position for a
     * special token and six positions for a normal token.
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

        Assert.assertEquals("SOS lights exactly one position",
                1.0, sosInput.doubleStream().sum(), 1e-6);
        Assert.assertEquals("EOS lights exactly one position",
                1.0, eosTarget.doubleStream().sum(), 1e-6);
        Assert.assertEquals("normal token (target) lights six attribute positions",
                6.0, normalTarget.doubleStream().sum(), 1e-6);
        Assert.assertEquals("normal token (input) lights six attribute positions",
                6.0, normalInput.doubleStream().sum(), 1e-6);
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
