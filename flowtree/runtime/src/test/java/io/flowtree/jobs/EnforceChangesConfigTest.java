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

import io.flowtree.job.JobFactory;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pins the defaults, validation, publication and wire form of
 * {@link EnforceChangesConfig}, and through it the {@code ::key:=value}
 * rendering that {@link WireConfig} owns.
 */
public class EnforceChangesConfigTest extends TestSuiteBase {

    /** A fresh configuration is off, with the shared default re-run cap. */
    @Test(timeout = 10000)
    public void defaults() {
        EnforceChangesConfig config = new EnforceChangesConfig();
        assertFalse(config.isEnabled());
        assertEquals(CodingAgentJob.DEFAULT_MAX_RULE_RETRIES, config.getMaxRetries());
    }

    /** At its defaults only the flag is encoded; the cap is omitted. */
    @Test(timeout = 10000)
    public void encodesOnlyTheFlagAtDefaults() {
        StringBuilder sb = new StringBuilder();
        new EnforceChangesConfig().appendEncoded(sb);
        assertEquals(entry("enforceChanges", "false"), sb.toString());
    }

    /** A non-default cap, including zero, is encoded after the flag. */
    @Test(timeout = 10000)
    public void encodesNonDefaultCap() {
        EnforceChangesConfig config = new EnforceChangesConfig();
        config.setEnabled(true);
        config.setMaxRetries(0);

        StringBuilder sb = new StringBuilder("prefix");
        config.appendEncoded(sb);
        assertEquals("prefix" + entry("enforceChanges", "true") + entry("maxEnforceRetries", "0"),
                sb.toString());
    }

    /** Every mutation publishes the wire key it changed to the property sink. */
    @Test(timeout = 10000)
    public void mutationsPublishToTheSink() {
        List<String> published = new ArrayList<>();
        EnforceChangesConfig config = new EnforceChangesConfig((k, v) -> published.add(k + "=" + v));

        config.setEnabled(true);
        config.setMaxRetries(2);

        assertEquals(List.of("enforceChanges=true", "maxEnforceRetries=2"), published);
    }

    /** A negative cap is rejected and leaves the previous value in place, unpublished. */
    @Test(timeout = 10000)
    public void negativeCapIsRejected() {
        List<String> published = new ArrayList<>();
        EnforceChangesConfig config = new EnforceChangesConfig((k, v) -> published.add(k));
        config.setMaxRetries(3);
        published.clear();

        try {
            config.setMaxRetries(-1);
            fail("a negative cap must be rejected");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("-1"));
        }
        assertEquals(3, config.getMaxRetries());
        assertTrue(published.isEmpty());
    }

    /**
     * Decoding assigns without publishing, and an absent, invalid or negative
     * cap restores the default while zero is kept.
     */
    @Test(timeout = 10000)
    public void applySettingDecodesWithoutPublishing() {
        List<String> published = new ArrayList<>();
        EnforceChangesConfig config = new EnforceChangesConfig((k, v) -> published.add(k));

        assertTrue(config.applySetting("enforceChanges", "true"));
        assertTrue(config.isEnabled());
        assertTrue(config.applySetting("maxEnforceRetries", "0"));
        assertEquals(0, config.getMaxRetries());
        assertTrue(config.applySetting("maxEnforceRetries", "-4"));
        assertEquals(CodingAgentJob.DEFAULT_MAX_RULE_RETRIES, config.getMaxRetries());
        config.applySetting("maxEnforceRetries", "7");
        assertTrue(config.applySetting("maxEnforceRetries", "many"));
        assertEquals(CodingAgentJob.DEFAULT_MAX_RULE_RETRIES, config.getMaxRetries());
        config.applySetting("maxEnforceRetries", "7");
        assertTrue(config.applySetting("maxEnforceRetries", null));
        assertEquals(CodingAgentJob.DEFAULT_MAX_RULE_RETRIES, config.getMaxRetries());

        assertFalse(config.applySetting("somethingElse", "1"));
        assertTrue(published.isEmpty());
    }

    /** {@code applyTo} copies both settings and publishes them on the target. */
    @Test(timeout = 10000)
    public void applyToCopiesBothSettings() {
        EnforceChangesConfig source = new EnforceChangesConfig();
        source.setEnabled(true);
        source.setMaxRetries(1);

        List<String> published = new ArrayList<>();
        EnforceChangesConfig target = new EnforceChangesConfig((k, v) -> published.add(k + "=" + v));
        source.applyTo(target);

        assertTrue(target.isEnabled());
        assertEquals(1, target.getMaxRetries());
        assertEquals(List.of("enforceChanges=true", "maxEnforceRetries=1"), published);
    }

    /** The created rule carries this configuration's cap as its whole-job budget. */
    @Test(timeout = 10000)
    public void createRuleUsesTheCap() {
        EnforceChangesConfig config = new EnforceChangesConfig();
        config.setMaxRetries(4);
        assertEquals(4, config.createRule().getMaxRetries());
    }

    /**
     * Renders one wire entry with the job wire-format separators.
     *
     * @param key   the wire key
     * @param value the wire value
     * @return the encoded entry
     */
    private static String entry(String key, String value) {
        return JobFactory.ENTRY_SEPARATOR + key + JobFactory.KEY_VALUE_SEPARATOR + value;
    }
}
