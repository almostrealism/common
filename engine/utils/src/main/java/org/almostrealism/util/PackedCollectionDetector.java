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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Detects PackedCollection GPU memory model violations.
 *
 * <p>This detector flags patterns that defeat GPU parallelism by performing
 * element-wise operations on {@code PackedCollection} from the Java (host) side:
 *
 * <ul>
 *   <li>{@code PACKED_COLLECTION_CPU_LOOP} — {@code setMem()} inside a {@code for}
 *       loop, or {@code setMem(index, expr.toDouble(index))} on a single line</li>
 *   <li>{@code PACKED_COLLECTION_ARRAYCOPY} — {@code System.arraycopy} or
 *       {@code Arrays.copyOf} near {@code PackedCollection} usage</li>
 *   <li>{@code PACKED_COLLECTION_CPU_ROUNDTRIP} — {@code toArray()} followed by
 *       {@code setMem()}, forcing a full GPU-CPU round trip</li>
 * </ul>
 *
 * <p>Literal {@code setMem} writes at a loop-derived index are now owned by
 * {@link SetMemLiteralsDetector} (its {@link SetMemLiteralsDetector#LOOP_RULE} rule), which
 * enforces them unconditionally and with its own grandfathered baseline; this detector keeps the
 * {@code setMem}-in-loop detection only for the non-literal CPU-manipulation shape it has always
 * reported. Loops inside {@link #INITIALIZATION_METHOD_PATTERNS initialization methods} remain
 * exempt (one-time setup does not defeat GPU parallelism), and {@link #LEGITIMATE_CPU_DOMAINS},
 * once a broad domain whitelist, is now reduced to the single site this detector still uniquely
 * reports and cannot yet migrate.
 *
 * @see PolicyViolationDetector
 * @see SetMemLiteralsDetector
 */
public class PackedCollectionDetector extends PolicyViolationDetector {

	/**
	 * Paths whose {@code PackedCollection} CPU loops cannot yet be migrated and are not caught by
	 * {@link SetMemLiteralsDetector}, so this detector must continue to let them pass.
	 *
	 * <p>This list was once a broad domain whitelist (genetic algorithms, audio format conversion,
	 * ray-tracing read-back, ML initialization). The host&rarr;device write policy and its
	 * {@link SetMemLiteralsDetector} — which now flags <em>every</em> {@code setMem} that is
	 * non-literal or written at a {@linkplain SetMemLiteralsDetector#LOOP_RULE loop-derived index},
	 * with its own grandfathered baseline and no domain exemptions — have since absorbed that
	 * coverage, and the one-time-initialization escape below covers genuine setup code regardless of
	 * domain. What remains is the single site this detector still uniquely reports: the
	 * mesh-intersection kernel read-back loop in {@code MeshData}, a non-literal CPU loop that the
	 * loop-index rule does not classify, that {@code SetMemLiteralsDetector} already acknowledges in
	 * its burn-down exclusions, and that cannot be rewritten as part of this change. It is kept here
	 * because this detector has no per-site baseline of its own.</p>
	 */
	private static final List<String> LEGITIMATE_CPU_DOMAINS = List.of(
			"MeshData.java"
	);

	/** Detects {@code setMem(index, expr.toDouble(index))} on a single line. */
	private static final Pattern SETMEM_WITH_INDEX = Pattern.compile(
			"\\.setMem\\s*\\(\\s*\\w+\\s*,.*\\.toDouble\\s*\\(\\s*\\w+\\s*\\)"
	);

	/** Detects calls to {@code System.arraycopy}. */
	private static final Pattern SYSTEM_ARRAYCOPY = Pattern.compile(
			"System\\.arraycopy\\s*\\("
	);

	/** Detects calls to {@code Arrays.copyOf}. */
	private static final Pattern ARRAYS_COPYOF = Pattern.compile(
			"Arrays\\.copyOf\\s*\\("
	);

	/** Detects a {@code toArray()} call followed by {@code setMem()} in a multi-line pattern. */
	private static final Pattern TOARRAY_SETMEM_PATTERN = Pattern.compile(
			"\\.toArray\\s*\\([^)]*\\)[^;]*;[^}]*\\.setMem\\s*\\(",
			Pattern.DOTALL
	);

	/** Detects {@code fill(0)} and its spellings, which {@link #FILL_ZERO_MESSAGE clear() does better}. */
	private static final Pattern FILL_ZERO = Pattern.compile(
			"\\.fill\\s*\\(\\s*-?0(?:\\.0*)?[dDfF]?\\s*\\)"
	);

	/** Explains why filling with zeros is never the operation the caller wants. */
	private static final String FILL_ZERO_MESSAGE =
			"fill(0) builds the whole content on the host and writes it across. "
					+ "clear() zeroes the same memory with a kernel — use it instead.";

	/**
	 * Creates a detector that will scan Java source files under the given directory.
	 *
	 * @param rootDir  the root directory to scan
	 */
	public PackedCollectionDetector(Path rootDir) {
		super(rootDir);
	}

	/**
	 * Scans a single file for PackedCollection GPU memory model violations.
	 *
	 * @param file  the file to scan
	 * @return this detector for chaining
	 */
	@Override
	public PackedCollectionDetector scanFile(Path file) {
		try {
			String content = Files.readString(file);

			// Only check PackedCollection rules if the file uses PackedCollection
			boolean usesPackedCollection = PACKED_COLLECTION_IMPORT.matcher(content).find()
					|| content.contains("PackedCollection");

			if (usesPackedCollection) {
				List<String> lines = Files.readAllLines(file);

				// Zeroing is wrong everywhere, so this rule holds for tests as well
				checkFillZero(file, lines);

				// The remaining rules exempt test sources: building host-side reference
				// data to validate device output is legitimate and expected in tests.
				if (!isTestSource(file)) {
					checkPackedCollectionViolations(file, content, lines);
				}
			}
		} catch (IOException e) {
			warn("Could not read file " + file, e);
		}

		return this;
	}

	/**
	 * Flags every {@code fill(0)} in the file, wherever it appears.
	 *
	 * @param file  the file being checked
	 * @param lines the file content split into lines
	 */
	private void checkFillZero(Path file, List<String> lines) {
		boolean inJavadoc = false;

		for (int i = 0; i < lines.size(); i++) {
			String trimmedLine = lines.get(i).trim();

			if (trimmedLine.startsWith("/**")) inJavadoc = true;
			if (trimmedLine.contains("*/")) inJavadoc = false;

			if (inJavadoc || trimmedLine.startsWith("*") || trimmedLine.startsWith("//")) {
				continue;
			}

			if (FILL_ZERO.matcher(trimmedLine).find()) {
				violations.add(new Violation(file, i + 1, trimmedLine,
						"PACKED_COLLECTION_FILL_ZERO", FILL_ZERO_MESSAGE));
			}
		}
	}

	/**
	 * Checks a single file for PackedCollection GPU memory model violations.
	 *
	 * @param file     the file being checked
	 * @param content  the full file content as a string
	 * @param lines    the file content split into lines
	 */
	private void checkPackedCollectionViolations(Path file, String content, List<String> lines) {
		// Skip files whose CPU loops cannot yet be migrated (see LEGITIMATE_CPU_DOMAINS)
		if (isLegitimeCpuDomain(file)) {
			return;
		}

		// Track whether we're inside a javadoc comment
		boolean inJavadoc = false;

		// Check for setMem in a loop pattern (line by line for better error reporting)
		for (int i = 0; i < lines.size(); i++) {
			String line = lines.get(i);
			String trimmedLine = line.trim();
			int lineNum = i + 1;

			// Track javadoc comment state
			if (trimmedLine.startsWith("/**")) inJavadoc = true;
			if (trimmedLine.contains("*/")) inJavadoc = false;

			// Skip javadoc comment lines - examples in documentation are not violations
			if (inJavadoc || trimmedLine.startsWith("*") || trimmedLine.startsWith("//")) {
				continue;
			}

			// Check enclosing method - initialization methods are allowed to have CPU loops
			String methodName = findEnclosingMethodName(lines, i);
			boolean inInitMethod = isInitializationMethod(methodName);

			// Check for direct setMem with toDouble pattern on same line
			if (SETMEM_WITH_INDEX.matcher(line).find() && !isBulkCopyPattern(line)) {
				if (!inInitMethod) {
					violations.add(new Violation(file, lineNum, line,
							"PACKED_COLLECTION_CPU_LOOP",
							"setMem() with toDouble() defeats GPU parallelism. Use Producer pattern: cp(x).multiply(...).evaluate()"));
				}
			}

			// Check for setMem with loop variable
			if (line.contains(".setMem(") && isInsideForLoop(lines, i)) {
				// Skip bulk copy patterns - they're efficient
				if (isBulkCopyPattern(line)) {
					continue;
				}

				// Skip if in initialization method
				if (inInitMethod) {
					continue;
				}

				// Check if this looks like a CPU manipulation loop
				if (looksLikeCpuManipulationLoop(lines, i)) {
					violations.add(new Violation(file, lineNum, line,
							"PACKED_COLLECTION_CPU_LOOP",
							"setMem() inside for loop defeats GPU parallelism. Use Producer pattern instead."));
				}
			}

			// Check for System.arraycopy - only flag if it appears to involve PackedCollection data
			if (SYSTEM_ARRAYCOPY.matcher(line).find() && !inInitMethod) {
				String context = getContext(lines, i, 10);
				String lineLower = line.toLowerCase();
				if (context.contains("PackedCollection") &&
						!lineLower.contains("producer") && !lineLower.contains("supplier") &&
						!lineLower.contains("string") && !line.contains("Object") &&
						!lineLower.contains("sources")) {
					violations.add(new Violation(file, lineNum, line,
							"PACKED_COLLECTION_ARRAYCOPY",
							"System.arraycopy cannot move GPU-resident data. Use framework methods."));
				}
			}

			// Check for Arrays.copyOf (same logic)
			if (ARRAYS_COPYOF.matcher(line).find() && !inInitMethod) {
				String context = getContext(lines, i, 10);
				String lineLower = line.toLowerCase();
				if (context.contains("PackedCollection") &&
						!lineLower.contains("producer") && !lineLower.contains("supplier") &&
						!lineLower.contains("sources")) {
					violations.add(new Violation(file, lineNum, line,
							"PACKED_COLLECTION_ARRAYCOPY",
							"Arrays.copyOf cannot copy GPU-resident data. Use framework methods."));
				}
			}
		}

		// Check for toArray() followed by setMem() pattern (multi-line)
		Matcher toArraySetMem = TOARRAY_SETMEM_PATTERN.matcher(content);
		while (toArraySetMem.find()) {
			int lineNum = countLines(content, toArraySetMem.start());
			int lineIdx = Math.min(lineNum - 1, lines.size() - 1);
			String line = lines.get(lineIdx);
			// Skip if in javadoc
			if (line.trim().startsWith("*") || line.trim().startsWith("//")) {
				continue;
			}
			// Skip if this is Java stream toArray(), not PackedCollection
			if (isJavaStreamToArray(lines, lineIdx)) {
				continue;
			}
			// Skip if in initialization method
			String methodName = findEnclosingMethodName(lines, lineIdx);
			if (isInitializationMethod(methodName)) {
				continue;
			}
			violations.add(new Violation(file, lineNum, line,
					"PACKED_COLLECTION_CPU_ROUNDTRIP",
					"toArray() followed by setMem() forces CPU round-trip. Use Producer pattern."));
		}
	}

	/**
	 * Checks if a file is in a domain where CPU loops with PackedCollection are legitimate.
	 *
	 * @param path  the file path to test
	 * @return      true if the file is in a legitimate CPU domain
	 */
	private boolean isLegitimeCpuDomain(Path path) {
		String pathStr = path.toString();
		for (String domain : LEGITIMATE_CPU_DOMAINS) {
			if (pathStr.contains(domain)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Returns {@code true} if the surrounding context of the given line suggests
	 * that a CPU-side manipulation loop is being used (e.g., combined with {@code toDouble()}).
	 *
	 * @param lines        all lines of the file
	 * @param currentLine  0-based index of the line to check
	 * @return             whether the context looks like a CPU manipulation loop
	 */
	private boolean looksLikeCpuManipulationLoop(List<String> lines, int currentLine) {
		String context = getContext(lines, currentLine, 5);
		return context.contains(".toDouble(") ||
				context.contains(".toFloat(") ||
				context.contains(".toArray(") ||
				(context.contains("for") && context.contains(".setMem("));
	}
}
