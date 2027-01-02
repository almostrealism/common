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

package org.almostrealism.util;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/**
 * A grandfathered-violation ledger: the inventory of policy violations that already
 * existed when a detector's enforcement was turned on, which migration work burns down.
 *
 * <p>Each line of a ledger is tab-delimited as {@code rule\tpath\tcount\tsource}, where
 * {@code path} is repository-relative and {@code source} is the trimmed offending line.
 * A scan tolerates at most {@code count} occurrences of each entry; any occurrence beyond
 * that, and any violation not in the ledger at all, is reported. Matching is exact on the
 * source text, so editing a grandfathered line re-triggers enforcement for it. A generated
 * ledger has one row per occurrence, so fixing any one of them is a row removed and never a
 * row altered.</p>
 *
 * <p>Once it is on the main branch a ledger only shrinks. CI lists every ledger file in the
 * enforcement-tampering check's burn-down list, which accepts a change that removes rows and
 * rejects one that adds or alters a row, so a new violation cannot be grandfathered after the
 * fact. The branch that introduces a ledger regenerates it as the main branch moves, and its
 * whole content is reviewed as new.</p>
 *
 * <p>An entry names a file and a line of source, not a place in the file, so a grandfathered
 * statement may move within its file; its count caps how many copies are tolerated. An
 * occurrence that matches no code is a defect of the ledger, because it would tolerate a new
 * violation of the same text: {@link #unspent()} lists those, and the build fails until their
 * rows are removed, so the tolerance goes with the fix.</p>
 *
 * <p>A ledger is mutable: {@link #consume} spends the tolerated occurrences as a scan
 * finds them, and {@link #unspent()} and {@link #summary()} then describe what is left.</p>
 *
 * @see SetMemLiteralsDetector
 * @see HostMathDetector
 * @see ProducerPatternDetector
 */
public class ViolationBaseline {

	/** Separator between the rule, path and source parts of an entry key. */
	private static final char KEY_SEPARATOR = '\0';

	/** Remaining tolerated occurrences of each entry, keyed by {@code rule\0path\0source}. */
	private final Map<String, Integer> remaining;

	/** The tolerated occurrences of each entry before any were consumed. */
	private final Map<String, Integer> initial;

	/**
	 * Creates a ledger from parsed entries.
	 *
	 * @param entries  tolerated occurrences keyed by {@code rule\0path\0source}
	 */
	private ViolationBaseline(Map<String, Integer> entries) {
		this.remaining = new LinkedHashMap<>(entries);
		this.initial = new LinkedHashMap<>(entries);
	}

	/**
	 * Returns an empty ledger, which tolerates nothing. Used when generating a fresh
	 * ledger, where every violation must be reported.
	 *
	 * @return an empty ledger
	 */
	public static ViolationBaseline empty() {
		return new ViolationBaseline(Map.of());
	}

	/**
	 * Parses a ledger from its tab-delimited text. Blank lines are skipped, and entries
	 * repeated on several lines have their counts summed.
	 *
	 * @param text  the ledger text
	 * @return the parsed ledger
	 * @throws IllegalArgumentException if a line is not a ledger row
	 */
	public static ViolationBaseline parse(String text) {
		Map<String, Integer> entries = new LinkedHashMap<>();

		for (String line : text.split("\n")) {
			if (line.isBlank()) continue;
			String[] parts = line.split("\t", 4);
			if (parts.length != 4) throw new IllegalArgumentException("Not a ledger row: " + line);
			entries.merge(key(parts[0], parts[1], parts[3]), Integer.parseInt(parts[2].trim()), Integer::sum);
		}

		return new ViolationBaseline(entries);
	}

	/**
	 * Loads a ledger from a classpath resource.
	 *
	 * @param resource  the classpath location of the ledger
	 * @return the parsed ledger
	 * @throws IllegalStateException if the resource is absent
	 */
	public static ViolationBaseline load(String resource) {
		try (InputStream in = ViolationBaseline.class.getResourceAsStream(resource)) {
			if (in == null) throw new IllegalStateException("Missing ledger " + resource);
			return parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
		} catch (IOException e) {
			throw new RuntimeException("Could not read " + resource, e);
		}
	}

	/**
	 * Builds the key of an entry.
	 *
	 * @param rule    the rule code
	 * @param path    the repository-relative path
	 * @param source  the trimmed source line
	 * @return the entry key
	 */
	private static String key(String rule, String path, String source) {
		return rule + KEY_SEPARATOR + path + KEY_SEPARATOR + source;
	}

	/**
	 * Consumes one tolerated occurrence of a violation, if the ledger has budget left
	 * for it.
	 *
	 * @param rule  the rule of the violation; an entry of another rule is not spent
	 * @param file  the file containing the violation
	 * @param line  the trimmed source line of the violation
	 * @return {@code true} if the occurrence was grandfathered and must not be reported
	 */
	public boolean consume(String rule, Path file, String line) {
		String path = file.toString().replace('\\', '/');

		for (Map.Entry<String, Integer> entry : remaining.entrySet()) {
			if (entry.getValue() <= 0) continue;

			String[] parts = entry.getKey().split(String.valueOf(KEY_SEPARATOR), 3);
			if (!rule.equals(parts[0])) continue;
			if (!line.equals(parts[2])) continue;

			if (path.endsWith("/" + parts[1]) || path.equals(parts[1])) {
				entry.setValue(entry.getValue() - 1);
				return true;
			}
		}

		return false;
	}

	/**
	 * Returns the number of entries in the ledger.
	 *
	 * @return the entry count
	 */
	public int size() {
		return initial.size();
	}

	/**
	 * Returns the tolerated occurrences no scan has consumed. After a scan of the whole
	 * repository these match no code, and their rows have to be removed.
	 *
	 * @return one ledger row, without its line break, per unspent occurrence
	 */
	public List<String> unspent() {
		return rows(remaining);
	}

	/**
	 * Summarizes the ledger after a scan: how many grandfathered occurrences are still
	 * present in source, and how many entries no longer match any code and can be
	 * removed. The goal of the migration is to drive both to zero.
	 *
	 * @return a multi-line summary of the remaining exemptions
	 */
	public String summary() {
		int initialOccurrences = 0;
		int remainingBudget = 0;
		int liveEntries = 0;
		int staleEntries = 0;

		for (Map.Entry<String, Integer> entry : remaining.entrySet()) {
			int start = initial.getOrDefault(entry.getKey(), 0);
			initialOccurrences += start;
			remainingBudget += entry.getValue();
			if (entry.getValue() < start) {
				liveEntries++;
			} else {
				staleEntries++;
			}
		}

		return "Exemptions remaining: " + (initialOccurrences - remainingBudget) +
				" grandfathered occurrences across " + liveEntries +
				" baseline entries still present in source\n" +
				"  (inventory holds " + size() + " entries tolerating " + initialOccurrences +
				" occurrences; " + staleEntries + " entries no longer match any code and can be removed)";
	}

	/**
	 * Builds a ledger that tolerates exactly the given violations, one entry per distinct
	 * rule, path and source line. This is how a fresh ledger is generated.
	 *
	 * @param root        the repository root the entry paths are made relative to
	 * @param violations  the violations to record
	 * @return the ledger
	 */
	public static ViolationBaseline of(Path root, List<PolicyViolationDetector.Violation> violations) {
		Map<String, Integer> entries = new LinkedHashMap<>();
		Path base = root.toAbsolutePath();

		for (PolicyViolationDetector.Violation v : violations) {
			String path = base.relativize(v.getFile().toAbsolutePath()).toString().replace('\\', '/');
			entries.merge(key(v.getRule(), path, v.getLine().trim()), 1, Integer::sum);
		}

		return new ViolationBaseline(entries);
	}

	/**
	 * Returns the ledger's text, sorted so that a regenerated ledger diffs cleanly
	 * against the previous one. It holds the occurrences the ledger started with, before
	 * any scan consumed them, one row each.
	 *
	 * @return the tab-delimited ledger text
	 */
	public String toText() {
		return rows(initial).stream().map(row -> row + '\n').collect(Collectors.joining());
	}

	/**
	 * Returns one ledger row per tolerated occurrence of the given entries, sorted by rule,
	 * path and source line.
	 *
	 * @param entries  tolerated occurrences keyed by {@code rule\0path\0source}
	 * @return the rows, without line breaks
	 */
	private static List<String> rows(Map<String, Integer> entries) {
		List<String> rows = new ArrayList<>();

		for (Map.Entry<String, Integer> entry : new TreeMap<>(entries).entrySet()) {
			String[] parts = entry.getKey().split(String.valueOf(KEY_SEPARATOR), 3);
			String row = parts[0] + '\t' + parts[1] + "\t1\t" + parts[2];
			rows.addAll(Collections.nCopies(entry.getValue(), row));
		}

		return rows;
	}
}
