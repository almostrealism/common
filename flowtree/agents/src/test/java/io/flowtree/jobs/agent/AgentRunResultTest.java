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

package io.flowtree.jobs.agent;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Pins the {@code META_*_TOKENS} parsing that {@link AgentRunResult#inputTokens()}
 * and its siblings expose. This is the shared reading of the token channel that
 * {@link OpencodeRunner#applyOpenRouterCost} now reuses rather than
 * re-implementing, so these assertions fix the behavior both call sites depend on:
 * absent, empty, whitespace-padded and non-numeric values all read back as
 * {@code 0}, and a valid value is parsed after trimming.
 */
public class AgentRunResultTest extends TestSuiteBase {

    /**
     * Builds a result carrying only the given runner metadata; the other fields
     * are irrelevant to the token channel under test.
     */
    private static AgentRunResult withMetadata(Map<String, String> meta) {
        return new AgentRunResult(0, false, "", "ses", 100L, 0L, 3,
                0.0, "success", false, List.of(), meta);
    }

    /** A present, numeric value is parsed for each token accessor. */
    @Test(timeout = 5000)
    public void tokenAccessorsParsePresentValues() {
        Map<String, String> meta = new HashMap<>();
        meta.put(AgentRunResult.META_INPUT_TOKENS, "1000");
        meta.put(AgentRunResult.META_OUTPUT_TOKENS, "100");
        meta.put(AgentRunResult.META_CACHE_READ_TOKENS, "500");
        meta.put(AgentRunResult.META_CACHE_WRITE_TOKENS, "250");
        AgentRunResult result = withMetadata(meta);
        Assert.assertEquals(1000L, result.inputTokens());
        Assert.assertEquals(100L, result.outputTokens());
        Assert.assertEquals(500L, result.cacheReadTokens());
        Assert.assertEquals(250L, result.cacheWriteTokens());
    }

    /** An absent key reads back as {@code 0}. */
    @Test(timeout = 5000)
    public void absentTokenReadsAsZero() {
        AgentRunResult result = withMetadata(new HashMap<>());
        Assert.assertEquals(0L, result.inputTokens());
        Assert.assertEquals(0L, result.outputTokens());
        Assert.assertEquals(0L, result.cacheReadTokens());
        Assert.assertEquals(0L, result.cacheWriteTokens());
    }

    /** Empty and non-numeric values read back as {@code 0} rather than throwing. */
    @Test(timeout = 5000)
    public void emptyOrNonNumericTokenReadsAsZero() {
        Map<String, String> meta = new HashMap<>();
        meta.put(AgentRunResult.META_INPUT_TOKENS, "");
        meta.put(AgentRunResult.META_OUTPUT_TOKENS, "not-a-number");
        AgentRunResult result = withMetadata(meta);
        Assert.assertEquals(0L, result.inputTokens());
        Assert.assertEquals(0L, result.outputTokens());
    }

    /** A value padded with whitespace is trimmed before parsing. */
    @Test(timeout = 5000)
    public void whitespacePaddedTokenIsTrimmed() {
        Map<String, String> meta = new HashMap<>();
        meta.put(AgentRunResult.META_INPUT_TOKENS, "  42  ");
        AgentRunResult result = withMetadata(meta);
        Assert.assertEquals(42L, result.inputTokens());
    }
}
