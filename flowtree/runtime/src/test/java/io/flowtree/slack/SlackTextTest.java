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

    /** The string form is the text as given, unescaped. */
    @Test(timeout = 10000)
    public void toStringIsRawText() {
        assertEquals("a < b", new SlackText("a < b").toString());
    }
}
