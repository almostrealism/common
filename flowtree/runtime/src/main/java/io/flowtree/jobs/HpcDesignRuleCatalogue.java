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

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The project's HPC design rules, each with the owner's quoted objections, as the
 * {@link HpcDesignReviewRule} hands them to its sessions.
 *
 * <p>The rules are text, not code: they live in the resource {@value #RESOURCE} beside this class,
 * where they can be read and revised as prose. A rule's section starts at a
 * {@code ## <slug>: <title>} heading and runs to the next one; the slug is the rule's stable name,
 * which {@link HpcRiskGate.Signal#rules()} uses to say which rules a signal touches.</p>
 */
final class HpcDesignRuleCatalogue {

    /** The resource, relative to this class, that holds the rules. */
    static final String RESOURCE = "hpc-design-rules.md";

    /** The prefix of a rule section's heading. */
    private static final String HEADING = "## ";

    /** Each rule's full section text, heading included, keyed by slug in catalogue order. */
    private final Map<String, String> sections;

    /**
     * Parses a catalogue from its text.
     *
     * @param text the catalogue in its resource form
     */
    HpcDesignRuleCatalogue(String text) {
        Map<String, String> parsed = new LinkedHashMap<>();
        String slug = null;
        StringBuilder section = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            if (line.startsWith(HEADING) && line.indexOf(':') > HEADING.length()) {
                if (slug != null) parsed.put(slug, section.toString().trim());
                slug = line.substring(HEADING.length(), line.indexOf(':')).trim();
                section.setLength(0);
            }
            if (slug != null) section.append(line).append('\n');
        }
        if (slug != null) parsed.put(slug, section.toString().trim());
        this.sections = Collections.unmodifiableMap(parsed);
    }

    /**
     * Loads the catalogue from {@link #RESOURCE}.
     *
     * @return the catalogue
     * @throws UncheckedIOException when the resource is missing or cannot be read; the review cannot
     *                              run without its rules, and must not run with none
     */
    static HpcDesignRuleCatalogue load() {
        try (InputStream in = HpcDesignRuleCatalogue.class.getResourceAsStream(RESOURCE)) {
            if (in == null) throw new IOException("resource " + RESOURCE + " not found");
            return new HpcDesignRuleCatalogue(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot load the HPC design rules", e);
        }
    }

    /**
     * Returns the slugs of every rule in the catalogue.
     *
     * @return slugs, in catalogue order
     */
    Set<String> slugs() { return sections.keySet(); }

    /**
     * Returns the sections of the named rules, in catalogue order, separated by blank lines. A slug
     * the catalogue does not hold is skipped.
     *
     * @param slugs the rules to render
     * @return the rules' sections, each with its heading, text and the owner's quoted objections
     */
    String render(Collection<String> slugs) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> entry : sections.entrySet()) {
            if (!slugs.contains(entry.getKey())) continue;
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(entry.getValue());
        }
        return sb.toString();
    }
}
