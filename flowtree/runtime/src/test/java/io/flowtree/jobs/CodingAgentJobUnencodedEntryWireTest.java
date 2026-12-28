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

package io.flowtree.jobs;

import io.flowtree.job.Job;
import io.flowtree.job.JobFactory;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Verifies the values a coding-agent job writes on the wire unencoded, its
 * required labels and its deduplication mode, through the decoders a
 * receiving node actually uses ({@link JobFactory#decode(String)} and
 * {@link Job#decode(String)}): a value that leaves every entry boundary in
 * place decodes exactly as set, along with the entries after it, and a value
 * that would move a boundary is refused when it is set.
 *
 * @author Michael Murray
 */
public class CodingAgentJobUnencodedEntryWireTest extends TestSuiteBase {

    /** The prompt every factory in this test is built with. */
    private static final String PROMPT = "Fix the bug.";

    /** Values that would move an entry boundary if written unencoded. */
    private static final String[] REFUSED_VALUES = { "a::b", "trailing:", "trailing\\" };

    /** Label keys that would move an entry boundary, or the split between key and value. */
    private static final String[] REFUSED_LABEL_KEYS = { "a::b", "a:=b", "trailing:" };

    /**
     * Labels whose values contain separator characters, yet leave every entry
     * boundary in place, survive both the factory and the job decode, and the
     * entries written after them decode unchanged.
     */
    @Test(timeout = 30000)
    public void acceptedLabelsDecodeAsSet() {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("platform", "macos");
        labels.put("ratio", "1:2");
        labels.put("expression", "a:=b");
        labels.put("path", "a\\b");
        labels.put("blank", "");
        labels.put("trailing\\", "macos");
        CodingAgentJobFactory factory = new CodingAgentJobFactory(PROMPT);
        labels.forEach(factory::setRequiredLabel);
        factory.setDeduplicationMode(CodingAgentJob.DEDUP_LOCAL);

        CodingAgentJobFactory decodedFactory = (CodingAgentJobFactory) JobFactory.decode(factory.encode());
        assertNotNull("the factory must decode", decodedFactory);
        assertEquals(labels, decodedFactory.getRequiredLabels());
        assertEquals(CodingAgentJob.DEDUP_LOCAL, decodedFactory.getDeduplicationMode());

        CodingAgentJob job = (CodingAgentJob) factory.nextJob();
        CodingAgentJob decodedJob = (CodingAgentJob) Job.decode(job.encode());
        assertNotNull("the job must decode", decodedJob);
        assertEquals(labels, decodedJob.getRequiredLabels());
        assertEquals(PROMPT, decodedJob.getPrompt());
        assertEquals(CodingAgentJob.DEDUP_LOCAL, decodedJob.getDeduplicationMode());
    }

    /**
     * Label keys and values, and deduplication modes, that would move an entry
     * boundary are refused when set, so neither the factory nor the jobs it
     * produces ever carry them.
     */
    @Test(timeout = 30000)
    public void unencodableLabelsAndModesAreRefused() {
        CodingAgentJobFactory factory = new CodingAgentJobFactory(PROMPT);

        for (String value : REFUSED_VALUES) {
            assertRefused(() -> factory.setRequiredLabel("platform", value), value);
            assertRefused(() -> factory.setDeduplicationMode(value), value);
        }

        for (String key : REFUSED_LABEL_KEYS) {
            assertRefused(() -> factory.setRequiredLabel(key, "macos"), key);
        }

        assertTrue(factory.getRequiredLabels().isEmpty());
        assertEquals(CodingAgentJob.DEDUP_NONE, factory.getDeduplicationMode());

        CodingAgentJob decodedJob = (CodingAgentJob) Job.decode(factory.nextJob().encode());
        assertNotNull("the job must decode", decodedJob);
        assertTrue(decodedJob.getRequiredLabels().isEmpty());
        assertEquals(CodingAgentJob.DEDUP_NONE, decodedJob.getDeduplicationMode());
    }

    /**
     * A deduplication mode that would move an entry boundary is refused when it
     * is set directly on a job, and a job left unchanged still encodes the mode
     * it had.
     */
    @Test(timeout = 30000)
    public void unencodableModesAreRefusedOnTheJob() {
        CodingAgentJobFactory factory = new CodingAgentJobFactory(PROMPT);
        factory.setDeduplicationMode(CodingAgentJob.DEDUP_LOCAL);
        CodingAgentJob job = (CodingAgentJob) factory.nextJob();

        for (String value : REFUSED_VALUES) {
            assertRefused(() -> job.setDeduplicationMode(value), value);
        }

        assertEquals(CodingAgentJob.DEDUP_LOCAL, job.getDeduplicationMode());
        CodingAgentJob decodedJob = (CodingAgentJob) Job.decode(job.encode());
        assertNotNull("the job must decode", decodedJob);
        assertEquals(CodingAgentJob.DEDUP_LOCAL, decodedJob.getDeduplicationMode());
    }

    /**
     * A deduplication mode that would move an entry boundary is refused by the
     * generic {@link CodingAgentJobFactory#set(String, String)} before it is
     * stored, so the factory keeps the mode it had and {@code encode()} never
     * re-emits the refused value.
     */
    @Test(timeout = 30000)
    public void unencodableModesAreRefusedThroughGenericSet() {
        CodingAgentJobFactory factory = new CodingAgentJobFactory(PROMPT);
        factory.setDeduplicationMode(CodingAgentJob.DEDUP_LOCAL);
        String wire = factory.encode();

        for (String value : REFUSED_VALUES) {
            assertRefused(() -> factory.set("dedupMode", value), value);
            assertEquals(CodingAgentJob.DEDUP_LOCAL, factory.getDeduplicationMode());
            assertEquals(wire, factory.encode());
        }

        factory.set("dedupMode", CodingAgentJob.DEDUP_SPAWN);
        assertEquals(CodingAgentJob.DEDUP_SPAWN, factory.getDeduplicationMode());
        CodingAgentJobFactory decoded = (CodingAgentJobFactory) JobFactory.decode(factory.encode());
        assertNotNull("the factory must decode", decoded);
        assertEquals(CodingAgentJob.DEDUP_SPAWN, decoded.getDeduplicationMode());
    }

    /**
     * A received payload that carries a deduplication mode or a required label
     * that would not encode again as written is refused by both decoders, so it
     * can never be stored and re-emitted with a different entry boundary. The
     * factory decoder discards the whole factory; the job decoder stops at the
     * refused entry, so the job it returns does not carry the refused value.
     */
    @Test(timeout = 30000)
    public void decodersRefuseUnencodableEntries() {
        CodingAgentJobFactory factory = new CodingAgentJobFactory(PROMPT);
        String factoryWire = factory.encode();
        String jobWire = factory.nextJob().encode();
        assertNotNull("the unmodified factory must decode", JobFactory.decode(factoryWire));
        assertNotNull("the unmodified job must decode", Job.decode(jobWire));

        for (String entry : new String[] { "::dedupMode:=trailing:", "::dedupMode:=trailing\\",
                "::req.platform:=trailing:", "::req.platform:=a\\::b" }) {
            assertNull("factory entry " + entry + " must not decode", JobFactory.decode(factoryWire + entry));

            CodingAgentJob decodedJob = (CodingAgentJob) Job.decode(jobWire + entry);
            assertNotNull("the job decoder returns the entries before the refused one", decodedJob);
            assertEquals(PROMPT, decodedJob.getPrompt());
            assertEquals(CodingAgentJob.DEDUP_NONE, decodedJob.getDeduplicationMode());
            assertTrue(decodedJob.getRequiredLabels().isEmpty());
            assertEquals(jobWire, decodedJob.encode());
        }
    }

    /**
     * Asserts that {@code action} throws {@link IllegalArgumentException}.
     *
     * @param action the call expected to refuse its input
     * @param input  the refused input, named in the failure message
     */
    private static void assertRefused(Runnable action, String input) {
        try {
            action.run();
            fail("expected '" + input + "' to be refused");
        } catch (IllegalArgumentException expected) {
            // refused before anything was stored
        }
    }
}
