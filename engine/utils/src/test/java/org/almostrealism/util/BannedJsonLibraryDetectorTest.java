/*
 * Copyright 2026 Michael Murray
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package org.almostrealism.util;

import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Pins what {@link BannedJsonLibraryDetector} refuses: each way a source can reach the banned
 * library, including the ways an author might use to get round a simpler check, and the
 * sources it must leave alone.
 *
 * <p>The detector has no list of files it ignores, so this test is scanned like any other
 * source. Every name of the banned library below is assembled from a variable, never written
 * out, so the fixtures carry the names and this file does not.</p>
 */
public class BannedJsonLibraryDetectorTest extends PolicyDetectorTestBase {

	/** The banned library's name, lower case. */
	private static final String LIB = "g" + "son";

	/** The banned package. */
	private static final String PACKAGE = String.join(".", "com", "google", LIB);

	/** The banned library's main class. */
	private static final String TYPE = "G" + "son";

	/**
	 * Scans one file and returns the rule of each violation, in line order.
	 *
	 * @param file the file
	 * @return the rules found
	 */
	private static List<String> rules(Path file) {
		BannedJsonLibraryDetector detector = new BannedJsonLibraryDetector(file.getParent());
		detector.scanFile(file);
		return detector.getViolations().stream()
				.map(PolicyViolationDetector.Violation::getRule).collect(Collectors.toList());
	}

	/**
	 * Asserts that a Java source is flagged under a rule on a line.
	 *
	 * @param source the source
	 * @param rule   the expected rule
	 * @param line   the expected 1-based line
	 * @throws IOException if the fixture cannot be written
	 */
	private void assertFlagged(String source, String rule, int line) throws IOException {
		Path file = javaSource(source);
		BannedJsonLibraryDetector detector = new BannedJsonLibraryDetector(file.getParent());
		detector.scanFile(file);
		Assert.assertTrue(source + " was not flagged", detector.hasViolations());
		Assert.assertEquals(rule, detector.getViolations().get(0).getRule());
		Assert.assertEquals(line, detector.getViolations().get(0).getLineNumber());
	}

	/** An ordinary import is a reference to the package. */
	@Test(timeout = 10000)
	public void detectsImport() throws IOException {
		assertFlagged("package a;\nimport " + PACKAGE + ".JsonObject;\nclass Sample { }\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 2);
	}

	/** A wildcard import names no class but is still a reference to the package. */
	@Test(timeout = 10000)
	public void detectsWildcardImport() throws IOException {
		assertFlagged("package a;\nimport " + PACKAGE + ".*;\nclass Sample { }\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 2);
	}

	/** A static import is a reference to the package. */
	@Test(timeout = 10000)
	public void detectsStaticImport() throws IOException {
		assertFlagged("import static " + PACKAGE + ".JsonParser.parseString;\nclass Sample { }\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 1);
	}

	/** A fully qualified name with no import is a reference to the package. */
	@Test(timeout = 10000)
	public void detectsQualifiedNameWithoutImport() throws IOException {
		assertFlagged("class Sample {\n\tObject o = new " + PACKAGE + ".JsonParser();\n}\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 2);
	}

	/** A qualified name split by whitespace, a line break and a comment still reads as one. */
	@Test(timeout = 10000)
	public void detectsQualifiedNameSplitAcrossTokens() throws IOException {
		assertFlagged("class Sample {\n\tObject o = new com . google /* x */\n\t\t. " + LIB
						+ ".JsonParser();\n}\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 2);
	}

	/** A Unicode escape is decoded as the compiler decodes it, so it does not hide a letter. */
	@Test(timeout = 10000)
	public void detectsUnicodeEscapedName() throws IOException {
		assertFlagged("import com.google.\\u0067" + "son.JsonObject;\nclass Sample { }\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 1);
	}

	/** A class loaded by its full name in a string is a reference to the package. */
	@Test(timeout = 10000)
	public void detectsClassForName() throws IOException {
		assertFlagged("class Sample {\n\tObject o() throws Exception {\n\t\treturn Class.forName(\""
						+ PACKAGE + "." + TYPE + "\");\n\t}\n}\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 3);
	}

	/** A name split into literals joined by {@code +} is merged before it is read. */
	@Test(timeout = 10000)
	public void detectsConcatenatedLiterals() throws IOException {
		assertFlagged("class Sample {\n\tObject o(ClassLoader l) throws Exception {\n"
						+ "\t\treturn l.loadClass(\"com.goo\" + \"gle.g\"\n\t\t\t+ \"son.Json\" + \"Parser\");\n\t}\n}\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 3);
	}

	/** A name assembled some other way is caught by the class-loading call in its file. */
	@Test(timeout = 10000)
	public void detectsAssembledNameLoadedByReflection() throws IOException {
		assertFlagged("class Sample {\n\tObject o() throws Exception {\n"
						+ "\t\tString p = String.join(\".\", \"com\", \"google\", \"g\" + \"son\");\n"
						+ "\t\treturn Class.forName(p + \".JsonParser\");\n\t}\n}\n",
				BannedJsonLibraryDetector.REFLECTION_RULE, 4);
	}

	/** A resource path into the package is a reference to it. */
	@Test(timeout = 10000)
	public void detectsResourcePath() throws IOException {
		assertFlagged("class Sample {\n\tString r = \"com/google/" + LIB + "/JsonParser.class\";\n}\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 2);
	}

	/** A copy of the library relocated under another package keeps its package as a suffix. */
	@Test(timeout = 10000)
	public void detectsShadedCopy() throws IOException {
		assertFlagged("import shaded." + PACKAGE + ".JsonObject;\nclass Sample { }\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 1);
	}

	/** A copy relocated to an unrelated package still uses the library's class names. */
	@Test(timeout = 10000)
	public void detectsRelocatedClassName() throws IOException {
		assertFlagged("import org.example.relocated." + TYPE + "Builder;\nclass Sample {\n\tObject o = new "
						+ TYPE + "Builder().create();\n}\n",
				BannedJsonLibraryDetector.TYPE_RULE, 1);
	}

	/** A name in a text block is a reference to the package. */
	@Test(timeout = 10000)
	public void detectsTextBlock() throws IOException {
		assertFlagged("class Sample {\n\tString s = \"\"\"\n\t\t" + PACKAGE + ".JsonParser\n\t\t\"\"\";\n}\n",
				BannedJsonLibraryDetector.REFERENCE_RULE, 3);
	}

	/** Kotlin sources are scanned as well as Java sources. */
	@Test(timeout = 10000)
	public void detectsKotlinImport() throws IOException {
		Path file = writeSource("Sample.kt", "import " + PACKAGE + ".JsonParser\nclass Sample\n");
		Assert.assertEquals(List.of(BannedJsonLibraryDetector.REFERENCE_RULE), rules(file));
	}

	/** Prose in comments and javadoc that names the library is not a use of it. */
	@Test(timeout = 10000)
	public void ignoresComments() throws IOException {
		Path file = javaSource("/** Replaces " + PACKAGE + "." + TYPE + " with Jackson. */\nclass Sample {\n"
				+ "\t// was " + PACKAGE + ".JsonParser\n}\n");
		Assert.assertEquals(List.of(), rules(file));
	}

	/** Jackson, and a class loaded by name in a file that does not spell the library, pass. */
	@Test(timeout = 10000)
	public void allowsJacksonAndUnrelatedReflection() throws IOException {
		Path file = javaSource("import com.fasterxml.jackson.databind.JsonNode;\n"
				+ "import com.fasterxml.jackson.core.JsonParser;\nclass Sample {\n"
				+ "\tObject o() throws Exception {\n\t\treturn Class.forName(\"java.util.List\");\n\t}\n}\n");
		Assert.assertEquals(List.of(), rules(file));
	}

	/**
	 * A tree scan reads test sources and a new module's sources alike, skipping only a module's
	 * build output: a {@code target} directory beside a {@code pom.xml}. A {@code target}
	 * directory with no {@code pom.xml} beside it is source like any other.
	 */
	@Test(timeout = 10000)
	public void scanSkipsOnlyBuildOutput() throws IOException {
		Path root = sourceDir();
		String use = "import " + PACKAGE + ".JsonParser;\nclass Sample { }\n";
		write(root, "newmodule/pom.xml", "<project/>\n");
		write(root, "newmodule/src/test/java/a/SampleTest.java", use);
		write(root, "newmodule/target/generated-sources/a/Generated.java", use);
		write(root, "other/target/a/Hidden.java", use);

		BannedJsonLibraryDetector detector = new BannedJsonLibraryDetector(root).scan();
		List<String> files = detector.getViolations().stream()
				.map(v -> root.relativize(v.getFile()).toString().replace('\\', '/'))
				.sorted().collect(Collectors.toList());
		Assert.assertEquals(List.of("newmodule/src/test/java/a/SampleTest.java", "other/target/a/Hidden.java"),
				files);
	}

	/**
	 * A source that cannot be read fails the scan instead of being skipped, since an unread
	 * file could hold a banned reference. Bytes that are not valid UTF-8 make the read fail.
	 *
	 * @throws IOException if the fixture cannot be written
	 */
	@Test(timeout = 10000)
	public void unreadableSourceFailsTheScan() throws IOException {
		Path root = sourceDir();
		Path file = root.resolve("Unreadable.java");
		Files.write(file, new byte[] { 'c', 'l', 'a', 's', 's', ' ', (byte) 0xC3, (byte) 0x28 });

		try {
			new BannedJsonLibraryDetector(root).scan();
			Assert.fail("an unreadable source was skipped");
		} catch (UncheckedIOException expected) {
			Assert.assertEquals("Could not read source file " + file, expected.getMessage());
			Assert.assertNotNull(expected.getCause());
		}
	}

	/** Unicode escapes are decoded only where the compiler decodes them. */
	@Test(timeout = 10000)
	public void decodesUnicodeEscapesAsTheCompilerDoes() {
		Assert.assertEquals("a", BannedJsonLibraryDetector.decodeUnicodeEscapes("\\u0061"));
		Assert.assertEquals("a", BannedJsonLibraryDetector.decodeUnicodeEscapes("\\uuu0061"));
		Assert.assertEquals("\\\\u0061", BannedJsonLibraryDetector.decodeUnicodeEscapes("\\\\u0061"));
	}
}
