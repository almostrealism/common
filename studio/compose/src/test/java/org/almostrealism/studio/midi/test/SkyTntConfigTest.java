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

import org.almostrealism.studio.midi.SkyTntConfig;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for {@link SkyTntConfig}: the default tv2o-medium hyperparameters and
 * the derivation of attention head dimensions from the explicit constructor.
 */
public class SkyTntConfigTest extends TestSuiteBase {

    /**
     * Verify the default no-arg constructor produces the documented
     * tv2o-medium hyperparameters, including the shared special-token IDs.
     */
    @Test(timeout = 60000)
    public void defaultConfigMatchesMediumSpec() {
        SkyTntConfig config = new SkyTntConfig();

        assertEquals("vocabSize", 3406, config.vocabSize);
        assertEquals("hiddenSize", 1024, config.hiddenSize);
        assertEquals("netLayers", 12, config.netLayers);
        assertEquals("netHeads", 16, config.netHeads);
        assertEquals("netIntermediateSize", 4096, config.netIntermediateSize);
        assertEquals("maxEventSeqLen", 4096, config.maxEventSeqLen);
        assertEquals("netTokenLayers", 3, config.netTokenLayers);
        assertEquals("netTokenHeads", 4, config.netTokenHeads);
        assertEquals("netTokenIntermediateSize", 1024, config.netTokenIntermediateSize);

        assertEquals("padId", 0, config.padId);
        assertEquals("bosId", 1, config.bosId);
        assertEquals("eosId", 2, config.eosId);
        assertEquals("maxTokenSeq", 8, config.maxTokenSeq);

        Assert.assertEquals("rmsNormEps", 1e-5, config.rmsNormEps, 1e-12);
        Assert.assertEquals("ropeTheta", 10000.0, config.ropeTheta, 1e-9);
    }

    /**
     * Verify the default configuration derives head dimensions as
     * {@code hiddenSize / heads} for both transformers (1024/16 = 64,
     * 1024/4 = 256).
     */
    @Test(timeout = 60000)
    public void defaultConfigDerivesHeadSizes() {
        SkyTntConfig config = new SkyTntConfig();

        assertEquals("netHeadSize = hiddenSize / netHeads",
                1024 / 16, config.netHeadSize);
        assertEquals("netTokenHeadSize = hiddenSize / netTokenHeads",
                1024 / 4, config.netTokenHeadSize);
    }

    /**
     * Verify the explicit constructor stores every supplied dimension verbatim
     * and derives both head sizes from the hidden size and head counts. Uses a
     * small synthetic configuration with distinct head counts so the two derived
     * head sizes differ and cannot be confused.
     */
    @Test(timeout = 60000)
    public void explicitConstructorDerivesHeadSizes() {
        SkyTntConfig config = new SkyTntConfig(
                256, 64, 1e-6, 5000.0,
                4, 8, 128, 512,
                2, 4, 96);

        assertEquals("vocabSize", 256, config.vocabSize);
        assertEquals("hiddenSize", 64, config.hiddenSize);
        assertEquals("netLayers", 4, config.netLayers);
        assertEquals("netHeads", 8, config.netHeads);
        assertEquals("netIntermediateSize", 128, config.netIntermediateSize);
        assertEquals("maxEventSeqLen", 512, config.maxEventSeqLen);
        assertEquals("netTokenLayers", 2, config.netTokenLayers);
        assertEquals("netTokenHeads", 4, config.netTokenHeads);
        assertEquals("netTokenIntermediateSize", 96, config.netTokenIntermediateSize);

        Assert.assertEquals("rmsNormEps", 1e-6, config.rmsNormEps, 1e-12);
        Assert.assertEquals("ropeTheta", 5000.0, config.ropeTheta, 1e-9);

        assertEquals("netHeadSize = 64 / 8", 8, config.netHeadSize);
        assertEquals("netTokenHeadSize = 64 / 4", 16, config.netTokenHeadSize);
    }
}
