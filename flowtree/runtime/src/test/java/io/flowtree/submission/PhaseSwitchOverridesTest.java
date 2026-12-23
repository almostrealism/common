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

package io.flowtree.submission;

import io.flowtree.jobs.CodingAgentJobFactory;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.assertEquals;

/**
 * Tests for {@link PhaseSwitchOverrides}: a switch the submission names
 * replaces the factory's value, {@code false} included, and a switch it does
 * not name leaves the factory's value alone.
 */
public class PhaseSwitchOverridesTest extends TestSuiteBase {

    /** Every switch, by field name, in the order {@link #state} reports them. */
    private static final String[] SWITCHES = {
            "enforceOrganizationalPlacement", "objectOrientedReviewEnabled", "hpcDesignReviewEnabled",
            "retrospectiveEnabled", "falsificationEnabled", "collaborative", "useTmux", "reviewEnabled"
    };

    /** A body that names no switch leaves every factory value as it was. */
    @Test(timeout = 10000)
    public void absentSwitchesLeaveDefaults() {
        CodingAgentJobFactory factory = new CodingAgentJobFactory("prompt");
        String before = state(factory);
        new PhaseSwitchOverrides("{\"prompt\":\"p\"}").applyTo(factory);
        assertEquals(before, state(factory));
    }

    /** A body that names every switch as {@code true} turns each one on. */
    @Test(timeout = 10000)
    public void namedTrueTurnsEachSwitchOn() {
        CodingAgentJobFactory factory = new CodingAgentJobFactory("prompt");
        new PhaseSwitchOverrides(body(true)).applyTo(factory);
        assertEquals("true,true,true,true,true,true,true,true", state(factory));
    }

    /** A body that names every switch as {@code false} turns each one off, defaults included. */
    @Test(timeout = 10000)
    public void namedFalseTurnsEachSwitchOff() {
        CodingAgentJobFactory factory = new CodingAgentJobFactory("prompt");
        new PhaseSwitchOverrides(body(true)).applyTo(factory);
        new PhaseSwitchOverrides(body(false)).applyTo(factory);
        assertEquals("false,false,false,false,false,false,false,false", state(factory));
    }

    /**
     * A body that names one switch changes only that switch: the factory
     * starts with every switch on, and turning {@code useTmux} off leaves the
     * other seven on.
     */
    @Test(timeout = 10000)
    public void namedSwitchChangesOnlyItself() {
        CodingAgentJobFactory factory = new CodingAgentJobFactory("prompt");
        new PhaseSwitchOverrides(body(true)).applyTo(factory);
        new PhaseSwitchOverrides("{\"prompt\":\"p\",\"useTmux\":false}").applyTo(factory);
        assertEquals("true,true,true,true,true,true,false,true", state(factory));
    }

    /**
     * Builds a submission body naming every switch with the same value.
     *
     * @param value the value every switch carries
     * @return the JSON body
     */
    private static String body(boolean value) {
        StringBuilder json = new StringBuilder("{\"prompt\":\"p\"");
        for (String field : SWITCHES) {
            json.append(",\"").append(field).append("\":").append(value);
        }
        return json.append("}").toString();
    }

    /**
     * Reports the factory's switches in {@link #SWITCHES} order.
     *
     * @param factory the factory to read
     * @return the comma-separated switch values
     */
    private static String state(CodingAgentJobFactory factory) {
        return factory.isEnforceOrganizationalPlacement() + "," + factory.isObjectOrientedReviewEnabled()
                + "," + factory.isHpcDesignReviewEnabled() + "," + factory.isRetrospectiveEnabled()
                + "," + factory.isFalsificationEnabled() + "," + factory.isCollaborative()
                + "," + factory.isUseTmux() + "," + factory.isReviewEnabled();
    }
}
