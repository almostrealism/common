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

import org.almostrealism.io.Truncation;

/**
 * A piece of text bound for a Slack message, written in Slack's mrkdwn.
 *
 * <p>The text is held as it was given. {@link #escaped()} renders it safe to
 * embed in a message when it came from outside the controller (a pull request
 * or task title), and {@link #truncated(int)} shortens it in the ellipsis style
 * every Slack-facing message shares.</p>
 *
 * @author Michael Murray
 */
public final class SlackText {

    /** The text as it was given; may be {@code null}. */
    private final String text;

    /**
     * Wraps text bound for a Slack message.
     *
     * @param text the raw text, or {@code null}
     */
    public SlackText(String text) {
        this.text = text;
    }

    /**
     * Returns the text with the three characters Slack reserves in message
     * text replaced by their HTML entities, so it cannot be read as a mention
     * or as link markup. The ampersand is replaced first so the entities the
     * others introduce are not re-escaped.
     *
     * @return the text with {@code &}, {@code <} and {@code >} replaced by
     *         their Slack HTML entities; empty, never {@code null}, for
     *         {@code null} text
     */
    public String escaped() {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /**
     * Returns the text cut to at most {@code maxLength} characters, ending with
     * {@link Truncation#ELLIPSIS} when it was cut.
     *
     * @param maxLength maximum number of characters to retain (including the ellipsis)
     * @return the (possibly truncated) text; empty, never {@code null}, for {@code null} text
     */
    public String truncated(int maxLength) {
        return Truncation.ELLIPSIS.apply(text, maxLength);
    }

    /**
     * Returns the text as it was given.
     *
     * @return the raw text, or {@code null}
     */
    @Override
    public String toString() {
        return text;
    }
}
