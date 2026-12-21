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

package io.flowtree.channel;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

/**
 * Verifies the FlowTree memory channel name rule held by {@link ChannelName}.
 */
public class ChannelNameTest extends TestSuiteBase {

    /** Input is trimmed and case-folded, then accepted. */
    @Test(timeout = 5000)
    public void normalizesCaseAndWhitespace() {
        assertEquals("platform-news", ChannelName.of("  Platform-News ").value());
        assertEquals("a1", ChannelName.of("A1").value());
        assertEquals("9-lives", ChannelName.of("9-lives").toString());
    }

    /** The longest accepted name has 63 characters. */
    @Test(timeout = 5000)
    public void acceptsUpToSixtyThreeCharacters() {
        String longest = "a" + "b".repeat(62);
        assertEquals(longest, ChannelName.of(longest).value());
        assertRejected(longest + "c");
    }

    /** Malformed names are rejected rather than rewritten. */
    @Test(timeout = 5000)
    public void rejectsMalformedNames() {
        for (String bad : new String[] {null, "", "a", "-lead", "has space", "under_score",
                "dots.not.allowed", "slash/name", "émoji"}) {
            assertRejected(bad);
        }
    }

    /** The workstream and job prefixes are reserved. */
    @Test(timeout = 5000)
    public void rejectsReservedPrefixes() {
        assertRejected("ws-anything");
        assertRejected("JOB-anything");
        assertEquals("wsx-ok", ChannelName.of("wsx-ok").value());
    }

    /** Asserts a name is refused. */
    private static void assertRejected(String raw) {
        try {
            ChannelName.of(raw);
            fail("'" + raw + "' must be rejected");
        } catch (IllegalArgumentException expected) {
            // The rule refused the name, as required.
        }
    }
}
