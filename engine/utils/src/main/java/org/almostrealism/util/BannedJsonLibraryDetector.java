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

import org.almostrealism.io.Console;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Refuses every use of the Gson JSON library in the project's sources. The project reads and
 * writes JSON with Jackson ({@code com.fasterxml.jackson}) only.
 *
 * <p>The root pom's enforcer rules keep Gson from being declared by a module and from arriving
 * through another library, except in the modules that skip the transitive ban because a library
 * they use needs Gson at runtime ({@code flowtree/runtime}, {@code extern/ml-djl} and
 * {@code studio/experiments}; see the root pom). A jar can also carry a copy of Gson under
 * another package, and a class can be loaded by name without being imported, so this detector
 * checks the sources themselves, in every module, main and test alike. It has no list of files
 * it ignores: its own source and its test build every pattern they need without writing it out,
 * so they pass the same check.</p>
 *
 * <h2>How a file is read</h2>
 * <p>Unicode escapes are decoded first, as the Java compiler decodes them, so an escaped letter
 * does not hide a name. Comments are then removed, so prose that names the library is not a
 * use of it. Two views remain: the code with its string literals, and the code with the
 * contents of its literals blanked. In the first, whitespace is removed and adjacent literals
 * joined by {@code +} are merged, so a package name split across tokens, lines or literals reads
 * as one.</p>
 *
 * <h2>What is flagged</h2>
 * <ul>
 *   <li>{@link #REFERENCE_RULE}: the Gson package, written with dots or slashes, anywhere in
 *       code or literals: an import, a wildcard or static import, a fully qualified name with no
 *       import, a class or resource name given as a string, or a relocated copy whose package
 *       ends in it.</li>
 *   <li>{@link #TYPE_RULE}: an identifier that begins with {@code Gson}, the library's own
 *       class names ({@code Gson}, {@code GsonBuilder}), which a copy relocated under another
 *       package keeps.</li>
 *   <li>{@link #REFLECTION_RULE}: a call that loads a class by name ({@code Class.forName},
 *       {@code loadClass}, {@code findClass}) in a file whose code or literals spell
 *       {@code gson} in any case, however the name is assembled.</li>
 * </ul>
 *
 * <h2>Scanned files</h2>
 * <p>Every {@code .java}, {@code .kt} and {@code .groovy} file under the root. Only a module's
 * build output is skipped: a {@code target} directory beside a {@code pom.xml}, which holds
 * nothing that is not derived from a scanned source or a dependency the enforcer checks.</p>
 *
 * <p>{@link #main(String[])} runs the scan during the build of {@code engine/utils} and fails it
 * when anything is found.</p>
 *
 * @see PolicyViolationDetector
 */
public class BannedJsonLibraryDetector extends PolicyViolationDetector {

	/** Rule code of a reference to the banned package. */
	public static final String REFERENCE_RULE = "BANNED_JSON_LIBRARY_REFERENCE";

	/** Rule code of an identifier naming one of the banned library's classes. */
	public static final String TYPE_RULE = "BANNED_JSON_LIBRARY_TYPE";

	/** Rule code of a class loaded by name in a file that spells the banned library's name. */
	public static final String REFLECTION_RULE = "BANNED_JSON_LIBRARY_REFLECTION";

	/** The banned library's name, lower case. */
	private static final String LIBRARY = "g" + "son";

	/** The banned package, dotted, assembled so this file does not contain it. */
	private static final String PACKAGE = String.join(".", "com", "google", LIBRARY);

	/** The banned package as a resource path, assembled so this file does not contain it. */
	private static final String PACKAGE_PATH = String.join("/", "com", "google", LIBRARY);

	/** An identifier beginning with the banned library's class name. */
	private static final Pattern TYPE = Pattern.compile("\\b" + "G" + "son" + "[A-Za-z0-9_$]*\\b");

	/** A call that loads a class by its name. */
	private static final Pattern CLASS_LOADING = Pattern.compile(
			"\\b(forName|loadClass|findClass|findSystemClass|findLoadedClass)\\s*\\(");

	/** Extensions of the source files scanned. */
	private static final List<String> SOURCE_EXTENSIONS = List.of(".java", ".kt", ".groovy");

	/** What every violation tells the author to do instead. */
	private static final String REMEDY = " The project uses only Jackson (com.fasterxml.jackson) for JSON:"
			+ " ObjectMapper.readTree for a tree, JsonNode for its values, ObjectNode/ArrayNode to build one.";

	/**
	 * Creates a detector that scans the source files under a directory.
	 *
	 * @param rootDir the root directory to scan
	 */
	public BannedJsonLibraryDetector(Path rootDir) {
		super(rootDir);
	}

	/**
	 * Scans every source file under the root, skipping only the build output of each module.
	 *
	 * @return this detector for chaining
	 * @throws IOException if the directory tree cannot be walked
	 */
	@Override
	public BannedJsonLibraryDetector scan() throws IOException {
		violations.clear();

		Files.walkFileTree(rootDir, new SimpleFileVisitor<>() {
			@Override
			public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
				return isBuildOutput(dir) ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
			}

			@Override
			public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
				if (isSource(file)) scanFile(file);
				return FileVisitResult.CONTINUE;
			}
		});

		return this;
	}

	/**
	 * Scans one source file for each of the three rules.
	 *
	 * <p>A file that cannot be read fails the scan rather than being skipped, since an
	 * unread file could hold a banned reference.</p>
	 *
	 * @param file the file to scan
	 * @return this detector for chaining
	 * @throws UncheckedIOException if the file cannot be read
	 */
	@Override
	public BannedJsonLibraryDetector scanFile(Path file) {
		String source;
		try {
			source = Files.readString(file);
		} catch (IOException e) {
			throw new UncheckedIOException("Could not read source file " + file, e);
		}

		List<String> lines = source.lines().toList();
		SourceViews views = new SourceViews(decodeUnicodeEscapes(source));

		Map<Integer, String> found = new TreeMap<>();
		for (int line : views.packageReferenceLines()) {
			found.putIfAbsent(line, REFERENCE_RULE);
		}

		for (int line : views.matchingLines(TYPE)) {
			found.putIfAbsent(line, TYPE_RULE);
		}

		if (views.spells(LIBRARY)) {
			for (int line : views.matchingLines(CLASS_LOADING)) {
				found.putIfAbsent(line, REFLECTION_RULE);
			}
		}

		found.forEach((line, rule) -> violations.add(new Violation(file, line,
				line <= lines.size() ? lines.get(line - 1) : "", rule, describe(rule))));
		return this;
	}

	/**
	 * Returns the description reported for a violation of a rule.
	 *
	 * @param rule one of the rule codes of this class
	 * @return what was found and what to use instead
	 */
	private static String describe(String rule) {
		if (REFERENCE_RULE.equals(rule)) {
			return "Reference to the Gson package (import, qualified name, or class name in a string)." + REMEDY;
		} else if (TYPE_RULE.equals(rule)) {
			return "Gson class name used as an identifier, possibly from a relocated copy." + REMEDY;
		}

		return "Class loaded by name in a file that spells the Gson library's name." + REMEDY;
	}

	/**
	 * Returns whether a directory is a module's build output: a {@code target} directory beside
	 * a {@code pom.xml}.
	 *
	 * @param dir the directory
	 * @return true if the directory holds build output
	 */
	private static boolean isBuildOutput(Path dir) {
		Path parent = dir.getParent();
		return dir.getFileName() != null && "target".equals(dir.getFileName().toString())
				&& parent != null && Files.isRegularFile(parent.resolve("pom.xml"));
	}

	/**
	 * Returns whether a file is a source file this detector scans.
	 *
	 * @param file the file
	 * @return true if its extension is one of {@link #SOURCE_EXTENSIONS}
	 */
	private static boolean isSource(Path file) {
		String name = file.getFileName().toString();
		return SOURCE_EXTENSIONS.stream().anyMatch(name::endsWith);
	}

	/**
	 * Decodes the Unicode escapes of a source file as the Java compiler does before it reads any
	 * token: a backslash preceded by an even number of backslashes, one or more {@code u}, and
	 * four hexadecimal digits.
	 *
	 * @param source the source text
	 * @return the text with every escape replaced by its character
	 */
	static String decodeUnicodeEscapes(String source) {
		StringBuilder decoded = new StringBuilder(source.length());
		int backslashes = 0;
		int i = 0;
		while (i < source.length()) {
			char c = source.charAt(i);
			if (c == '\\' && backslashes % 2 == 0 && i + 1 < source.length() && source.charAt(i + 1) == 'u') {
				int digits = i + 1;
				while (digits < source.length() && source.charAt(digits) == 'u') digits++;
				if (digits + 4 <= source.length() && isHex(source.substring(digits, digits + 4))) {
					decoded.append((char) Integer.parseInt(source.substring(digits, digits + 4), 16));
					i = digits + 4;
					backslashes = 0;
					continue;
				}
			}

			backslashes = c == '\\' ? backslashes + 1 : 0;
			decoded.append(c);
			i++;
		}

		return decoded.toString();
	}

	/**
	 * Returns whether every character of a string is a hexadecimal digit.
	 *
	 * @param text the string
	 * @return true if it is entirely hexadecimal digits
	 */
	private static boolean isHex(String text) {
		return text.chars().allMatch(ch -> Character.digit(ch, 16) >= 0);
	}

	/**
	 * Scans a decoded source file with Unicode escapes already decoded, keeping two views of it:
	 * the code without comments, and the same code with the contents of its string and
	 * character literals blanked. Both keep every line break, so an offset in either is on the
	 * same line as in the file.
	 *
	 * @see #packageReferenceLines()
	 * @see #matchingLines(Pattern)
	 */
	static final class SourceViews {

		/** The source without comments, literals kept. */
		private final StringBuilder code = new StringBuilder();

		/** The source without comments, the contents of literals blanked. */
		private final StringBuilder bare = new StringBuilder();

		/**
		 * Splits a source file into the two views.
		 *
		 * @param source the source with Unicode escapes decoded
		 */
		SourceViews(String source) {
			int i = 0;
			while (i < source.length()) {
				if (source.startsWith("//", i)) {
					i = skip(source, i, source.indexOf('\n', i), 0);
				} else if (source.startsWith("/*", i)) {
					i = skip(source, i, source.indexOf("*/", i + 2), 2);
				} else if (source.startsWith("\"\"\"", i)) {
					i = literal(source, i, "\"\"\"");
				} else if (source.charAt(i) == '"') {
					i = literal(source, i, "\"");
				} else if (source.charAt(i) == '\'') {
					i = literal(source, i, "'");
				} else {
					append(source.charAt(i), source.charAt(i));
					i++;
				}
			}
		}

		/**
		 * Blanks a comment in both views, keeping its line breaks.
		 *
		 * @param source the source
		 * @param start  offset of the comment's first character
		 * @param end    offset of its terminator, or -1 if it runs to the end of the source
		 * @param tail   length of the terminator, which is blanked with the comment
		 * @return the offset just past the comment
		 */
		private int skip(String source, int start, int end, int tail) {
			int stop = end < 0 ? source.length() : Math.min(source.length(), end + tail);
			for (int i = start; i < stop; i++) {
				char blank = source.charAt(i) == '\n' ? '\n' : ' ';
				append(blank, blank);
			}
			return stop;
		}

		/**
		 * Copies a string, text block or character literal into the code view, and only its
		 * delimiters and line breaks into the bare view. A literal left open ends at the end of
		 * its line, or at the end of the source for a text block.
		 *
		 * @param source    the source
		 * @param start     offset of the opening delimiter
		 * @param delimiter the delimiter that opens and closes the literal
		 * @return the offset just past the literal
		 */
		private int literal(String source, int start, String delimiter) {
			boolean block = delimiter.length() > 1;
			for (int k = 0; k < delimiter.length(); k++) append(source.charAt(start + k), source.charAt(start + k));

			int i = start + delimiter.length();
			while (i < source.length()) {
				char c = source.charAt(i);
				if (c == '\\' && i + 1 < source.length()) {
					append(c, ' ');
					append(source.charAt(i + 1), source.charAt(i + 1) == '\n' ? '\n' : ' ');
					i += 2;
				} else if (source.startsWith(delimiter, i)) {
					for (int k = 0; k < delimiter.length(); k++) append(source.charAt(i + k), source.charAt(i + k));
					return i + delimiter.length();
				} else if (c == '\n' && !block) {
					return i;
				} else {
					append(c, c == '\n' ? '\n' : ' ');
					i++;
				}
			}

			return i;
		}

		/**
		 * Appends one character to each view.
		 *
		 * @param codeChar the character for the code view
		 * @param bareChar the character for the bare view
		 */
		private void append(char codeChar, char bareChar) {
			code.append(codeChar);
			bare.append(bareChar);
		}

		/**
		 * Returns the lines on which the banned package appears in the code view, once
		 * whitespace is removed and adjacent string literals joined by {@code +} are merged.
		 *
		 * @return the 1-based line numbers, in order, without repeats
		 */
		List<Integer> packageReferenceLines() {
			StringBuilder joined = new StringBuilder();
			List<Integer> offsets = new ArrayList<>();
			for (int i = 0; i < code.length(); i++) {
				char c = code.charAt(i);
				if (Character.isWhitespace(c)) continue;
				joined.append(Character.toLowerCase(c));
				offsets.add(i);

				int n = joined.length();
				if (n >= 3 && joined.charAt(n - 3) == '"' && joined.charAt(n - 2) == '+' && joined.charAt(n - 1) == '"') {
					joined.setLength(n - 3);
					offsets.subList(n - 3, n).clear();
				}
			}

			List<Integer> lines = new ArrayList<>();
			for (String target : List.of(PACKAGE, PACKAGE_PATH)) {
				int at = joined.indexOf(target);
				while (at >= 0) {
					addLine(lines, lineOf(offsets.get(at)));
					at = joined.indexOf(target, at + 1);
				}
			}

			lines.sort(Integer::compare);
			return lines;
		}

		/**
		 * Returns the lines of the bare view on which a pattern matches.
		 *
		 * @param pattern the pattern
		 * @return the 1-based line numbers, in order, without repeats
		 */
		List<Integer> matchingLines(Pattern pattern) {
			List<Integer> lines = new ArrayList<>();
			Matcher matcher = pattern.matcher(bare);
			while (matcher.find()) {
				addLine(lines, lineOf(matcher.start()));
			}
			return lines;
		}

		/**
		 * Returns whether the code view, literals included, spells a word in any case once
		 * whitespace is removed and adjacent string literals are merged.
		 *
		 * @param word the word, lower case
		 * @return true if it appears
		 */
		boolean spells(String word) {
			String joined = code.toString().replaceAll("\\s+", "").replace("\"+\"", "");
			return joined.toLowerCase(Locale.ROOT).contains(word);
		}

		/**
		 * Returns the 1-based line of an offset in either view.
		 *
		 * @param offset the offset
		 * @return its line
		 */
		private int lineOf(int offset) {
			int line = 1;
			for (int i = 0; i < offset; i++) {
				if (code.charAt(i) == '\n') line++;
			}
			return line;
		}

		/**
		 * Adds a line number to a list unless it is already there.
		 *
		 * @param lines the list
		 * @param line  the line number
		 */
		private static void addLine(List<Integer> lines, int line) {
			if (!lines.contains(line)) lines.add(line);
		}
	}

	/**
	 * Scans a directory tree and fails if any source uses the banned library. The build of
	 * {@code engine/utils} runs this over the whole repository.
	 *
	 * @param args the root directory to scan; the current directory if none is given
	 * @throws IOException           if the tree cannot be walked
	 * @throws UncheckedIOException  if a source file cannot be read
	 * @throws IllegalStateException if any violation is found, which fails the build
	 */
	public static void main(String[] args) throws IOException {
		Path root = Path.of(args.length > 0 ? args[0] : ".").toAbsolutePath().normalize();
		BannedJsonLibraryDetector detector = new BannedJsonLibraryDetector(root).scan();
		if (detector.hasViolations()) {
			Console.root().println(detector.generateReport());
			throw new IllegalStateException(detector.getViolations().size()
					+ " use(s) of the Gson library under " + root + "; use Jackson instead");
		}

		Console.root().println("No use of the Gson library under " + root);
	}
}
