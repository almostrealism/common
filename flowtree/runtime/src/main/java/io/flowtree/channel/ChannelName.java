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

import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The name of a FlowTree memory channel (not a Slack channel): lower-case
 * letters, digits and hyphens, 2 to 63 characters, beginning with a letter or
 * digit. Input is trimmed and case-folded before it is checked; anything else
 * is rejected, never rewritten into a different name. Names beginning
 * {@code ws-} or {@code job-} are reserved so a channel can never be mistaken
 * for a workstream or job handle in a mixed list.
 *
 * <p>This type owns the rule. ar-memory and ar-manager repeat it as a constant
 * so a malformed name is refused before it reaches the controller.</p>
 *
 * @param value the normalized name
 */
public record ChannelName(String value) {

    /** The pattern a normalized name must match. */
    public static final Pattern PATTERN = Pattern.compile("^[a-z0-9][a-z0-9-]{1,62}$");

    /** Prefixes reserved for workstream and job handles. */
    private static final String[] RESERVED_PREFIXES = {"ws-", "job-"};

    /**
     * Validates an already-normalized name.
     *
     * @param value the name
     * @throws IllegalArgumentException when the name breaks the rule
     */
    public ChannelName {
        if (value == null || !PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("Invalid channel name '" + value
                    + "': a FlowTree memory channel name must match " + PATTERN.pattern());
        }
        for (String prefix : RESERVED_PREFIXES) {
            if (value.startsWith(prefix)) {
                throw new IllegalArgumentException("Invalid channel name '" + value
                        + "': the prefix '" + prefix + "' is reserved");
            }
        }
    }

    /**
     * Trims and case-folds a name, then validates it.
     *
     * @param raw the name as a caller supplied it
     * @return the channel name
     * @throws IllegalArgumentException when the normalized name breaks the rule
     */
    public static ChannelName of(String raw) {
        return new ChannelName(raw == null ? null : raw.trim().toLowerCase(Locale.ROOT));
    }

    @Override
    public String toString() {
        return value;
    }
}
