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

package io.flowtree.slack;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests {@link SlackText}: escaping of the characters Slack reserves in
 * message text, and the raw text it reports as its string form.
 */
public class SlackTextTest extends TestSuiteBase {

    /** Mentions and link markup are neutralised, and an ampersand is escaped exactly once. */
    @Test(timeout = 10000)
    public void escapesReservedCharacters() {
        assertEquals("&lt;!channel&gt; &amp; &lt;https://x|y&gt;",
                new SlackText("<!channel> & <https://x|y>").escaped());
        assertEquals("&amp;amp;", new SlackText("&amp;").escaped());
        assertEquals("plain text", new SlackText("plain text").escaped());
    }

    /** Null text, which the constructor accepts, renders as empty text rather than failing. */
    @Test(timeout = 10000)
    public void nullTextRendersEmpty() {
        assertEquals("", new SlackText(null).escaped());
        assertEquals("", new SlackText(null).truncated(10));
        assertNull(new SlackText(null).toString());
        assertEquals("", new SlackText("").escaped());
    }

    /** Text within the limit is kept whole; longer text is cut to exactly the limit, ellipsis included. */
    @Test(timeout = 10000)
    public void truncatesAtLimit() {
        assertEquals("abcde", new SlackText("abcde").truncated(5));
        String cut = new SlackText("abcdefghij").truncated(6);
        assertEquals(6, cut.length());
        assertTrue(cut.startsWith("abc"));
        assertTrue(cut.endsWith("..."));
    }

    /** Truncation does not escape: the two renderings are independent. */
    @Test(timeout = 10000)
    public void truncationLeavesReservedCharacters() {
        assertEquals("<a>", new SlackText("<a>").truncated(10));
    }

    /** The string form is the text as given, unescaped. */
    @Test(timeout = 10000)
    public void toStringIsRawText() {
        assertEquals("a < b", new SlackText("a < b").toString());
    }
}
