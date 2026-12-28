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

package org.almostrealism.util.test;

import org.almostrealism.util.CodePolicyViolationDetector;
import org.almostrealism.util.DuplicateCodeDetector;
import org.almostrealism.util.TestSuiteBase;
import org.almostrealism.util.TestTimeoutEnforcementScanner;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

/**
 * Build enforcement test that scans all source code for policy violations.
 *
 * <p><b>THIS TEST MUST PASS FOR THE BUILD TO SUCCEED.</b></p>
 *
 * <p>This test enforces the rules in CLAUDE.md by failing the build when
 * code violates the PackedCollection GPU memory model. Documentation alone
 * does not prevent violations - the build must fail.</p>
 *
 * <h2>What This Test Detects</h2>
 * <ul>
 *   <li>CPU loops with setMem() that defeat GPU parallelism</li>
 *   <li>toDouble()/toArray() patterns that force GPU-CPU round trips</li>
 *   <li>System.arraycopy near PackedCollection usage</li>
 *   <li>.evaluate() calls inside computation code (engine/ml/, studio/)</li>
 *   <li>.toDouble() calls inside computation code</li>
 *   <li>Classes named *Cell that don't implement org.almostrealism.graph.Cell</li>
 *   <li>Classes named *Block that don't implement org.almostrealism.model.Block</li>
 * </ul>
 *
 * <h2>How to Fix Violations</h2>
 * <p>Use the Producer pattern: {@code cp(x).multiply(...).add(...).evaluate()}
 * The general pattern is to replace CPU loops with the Producer pattern:</p>
 *
 * <pre>{@code
 * // WRONG - CPU loop
 * for (int i = 0; i < size; i++) {
 *     result.setMem(i, source.toDouble(i) * 2);
 * }
 *
 * // CORRECT - GPU accelerated
 * CollectionProducer result = cp(source).multiply(2.0);
 * return result.evaluate();
 * }</pre>
 *
 * @see CodePolicyViolationDetector
 */
public class CodePolicyEnforcementTest extends TestSuiteBase {

	/**
	 * Root directory of the project.
	 * Adjusted to find the common/ directory from the tools module.
	 */
	private static final Path PROJECT_ROOT = findProjectRoot();

	/**
	 * Source directories to scan for violations.
	 */
	private static final List<String> SOURCE_DIRS = List.of(
			"algebra/src/main/java",
			"audio/src/main/java",
			"chemistry/src/main/java",
			"code/src/main/java",
			"collect/src/main/java",
			"color/src/main/java",
			"compose/src/main/java",
			"geometry/src/main/java",
			"graph/src/main/java",
			"hardware/src/main/java",
			"heredity/src/main/java",
			"io/src/main/java",
			"ml/src/main/java",
			"music/src/main/java",
			"optimize/src/main/java",
			"physics/src/main/java",
			"relation/src/main/java",
			"render/src/main/java",
			"space/src/main/java",
			"stats/src/main/java",
			"time/src/main/java",
			"uml/src/main/java",
			"utils/src/main/java"
	);

	/**
	 * Walks up from the Surefire working directory until the project root is found,
	 * identified by the presence of both the base/ and engine/ directories alongside pom.xml.
	 *
	 * @return the resolved project root path, or the current directory if not found
	 */
	private static Path findProjectRoot() {
		Path current = Path.of("").toAbsolutePath();

		while (current != null) {
			if (Files.exists(current.resolve("pom.xml")) &&
					Files.exists(current.resolve("base")) &&
					Files.exists(current.resolve("engine"))) {
				return current;
			}
			current = current.getParent();
		}

		return Path.of("").toAbsolutePath();
	}

	/**
	 * Scans all source directories for code policy violations.
	 *
	 * <p>This test FAILS THE BUILD if any violations are detected.
	 * There is no way to skip or ignore violations - the code must be fixed.</p>
	 */
	@Test
	public void enforceCodePolicies() throws IOException {
		log("Code Policy Enforcement");
		log("Project root: " + PROJECT_ROOT);

		CodePolicyViolationDetector detector = new CodePolicyViolationDetector(PROJECT_ROOT);

		int filesScanned = 0;
		for (String sourceDir : SOURCE_DIRS) {
			Path dir = PROJECT_ROOT.resolve(sourceDir);
			if (Files.exists(dir)) {
				log("Scanning: " + sourceDir);
				detector.scan();
				filesScanned++;
			}
		}

		if (filesScanned == 0) {
			log("No source directories found. Project root may be incorrect.");
			log("Attempting to scan from: " + PROJECT_ROOT);
			detector.scan();
		}

		if (detector.hasViolations()) {
			String report = detector.generateReport();
			log("\n" + report);

			// Emit machine-readable violation records for the build validator to parse.
			log("\n" + detector.generateMachineReport());

			Assert.fail("BUILD FAILED: " + detector.getViolations().size() +
					" code policy violation(s) detected.\n\n" +
					"These violations MUST be fixed before the build can succeed.\n" +
					"Use the Producer pattern: cp(x).multiply(...).add(...).evaluate()\n\n" +
					report);
		}

		log("No code policy violations detected.");
		log("Code Policy Enforcement passed.");
	}

	/**
	 * Verifies that the detector correctly identifies known violation patterns.
	 *
	 * <p>This test ensures the detector itself is working correctly by
	 * testing it against synthetic examples.</p>
	 */
	@Test
	public void testDetectorAccuracy() throws IOException {
		// Create a temporary file with known violations
		Path tempDir = Files.createTempDirectory("policy-test");
		Path testFile = tempDir.resolve("TestViolation.java");

		String violatingCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				public class TestViolation {
				    public void badMethod(PackedCollection source, PackedCollection result) {
				        for (int i = 0; i < 10; i++) {
				            result.setMem(i, source.toDouble(i) * 2);
				        }
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			Assert.assertTrue("Detector should find violations in test code",
					detector.hasViolations());

			log("Detector correctly identified " + detector.getViolations().size() +
					" violation(s) in synthetic test code.");

		} finally {
			// Cleanup
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that clean code passes the detector.
	 */
	@Test
	public void testDetectorAllowsCleanCode() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-clean");
		Path testFile = tempDir.resolve("CleanCode.java");

		String cleanCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				import org.almostrealism.collect.CollectionProducer;
				import static org.almostrealism.collect.CollectionFeatures.cp;
				public class CleanCode {
				    public PackedCollection goodMethod(PackedCollection source) {
				        // This is the correct pattern - no CPU loop
				        CollectionProducer result = cp(source).multiply(2.0);
				        return result.evaluate();
				    }
				}
				""";

		Files.writeString(testFile, cleanCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			Assert.assertFalse("Detector should not flag clean Producer pattern code",
					detector.hasViolations());

			log("Detector correctly allowed clean code.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector flags {@code setMem} calls whose arguments are a host array
	 * or a computed scalar — the shapes that must instead use {@code setFrom}/{@code into} or a
	 * producer assignment.
	 */
	@Test
	public void testDetectorCatchesNonLiteralSetMem() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-setmem");
		Path testFile = tempDir.resolve("SetMemViolation.java");

		String violatingCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				public class SetMemViolation {
				    public void bad(PackedCollection dest, double[] host, double scalar, int i) {
				        dest.setMem(0, host, 0, host.length);
				        dest.setMem(0, scalar);
				        dest.setMem(0, new double[] { 1.0, 2.0 });
				        dest.setMem(i, 1.0, 2.0);
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			long count = detector.getViolations().stream()
					.filter(v -> "SETMEM_NON_LITERAL_ARGUMENT".equals(v.getRule()))
					.count();
			Assert.assertEquals("Should flag each non-literal setMem argument shape", 4, count);

			log("Detector correctly identified " + count + " non-literal setMem violation(s).");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector allows a single literal {@code setMem} write at a fixed or
	 * non-loop-derived offset, a whole-content literal array write, and a {@code setFrom} MemoryData
	 * copy. The {@code setMem(i, 0.0)} here is a single write at a method-parameter offset, not an
	 * index derived from an enclosing loop, so it must draw neither
	 * {@code SETMEM_NON_LITERAL_ARGUMENT} nor the loop-index rule {@code SETMEM_LOOP_INDEX}.
	 */
	@Test
	public void testDetectorAllowsLiteralSetMemAndSetFrom() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-setmem-clean");
		Path testFile = tempDir.resolve("SetMemClean.java");

		String cleanCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				public class SetMemClean {
				    public void ok(PackedCollection dest, PackedCollection src, int i) {
				        dest.setMem(new double[] { 1.0, 2.0, 3.0 });
				        dest.setMem(i, 0.0);
				        dest.setMem(new double[] { -0.25 });
				        dest.setFrom(0, src);
				    }
				}
				""";

		Files.writeString(testFile, cleanCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean flagged = detector.getViolations().stream()
					.anyMatch(v -> "SETMEM_NON_LITERAL_ARGUMENT".equals(v.getRule())
							|| "SETMEM_LOOP_INDEX".equals(v.getRule()));
			Assert.assertFalse("Should not flag a single literal setMem write or a setFrom copy",
					flagged);

			log("Detector correctly allowed a single literal setMem write and a setFrom copy.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector flags a literal {@code setMem} written at a loop-derived index —
	 * {@code setMem(i, 0.5)} inside a {@code for} loop over {@code i} — as {@code SETMEM_LOOP_INDEX}.
	 * A per-iteration host write fills the whole buffer from the host and is a bulk transfer spelled
	 * element by element, forbidden even though the value is a literal.
	 */
	@Test
	public void testDetectorCatchesLiteralSetMemInLoop() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-setmem-loop");
		Path testFile = tempDir.resolve("SetMemLoop.java");

		String violatingCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				public class SetMemLoop {
				    public void fill(PackedCollection dest, int n) {
				        for (int i = 0; i < n; i++) {
				            dest.setMem(i, 0.5);
				        }
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean flagged = detector.getViolations().stream()
					.anyMatch(v -> "SETMEM_LOOP_INDEX".equals(v.getRule()));
			Assert.assertTrue("Should flag a literal setMem at a loop-derived index", flagged);

			log("Detector correctly identified a literal setMem at a loop-derived index.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that a single literal {@code setMem} at a computed offset that is <em>not</em> a loop
	 * variable is allowed — it is one write, not a loop filling the whole buffer from the host.
	 */
	@Test
	public void testDetectorAllowsSingleLiteralSetMem() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-setmem-single");
		Path testFile = tempDir.resolve("SingleSetMem.java");

		String cleanCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				public class SingleSetMem {
				    public void write(PackedCollection dest, int offset) {
				        dest.setMem(offset, 1.0);
				    }
				}
				""";

		Files.writeString(testFile, cleanCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean flagged = detector.getViolations().stream()
					.anyMatch(v -> "SETMEM_LOOP_INDEX".equals(v.getRule())
							|| "SETMEM_NON_LITERAL_ARGUMENT".equals(v.getRule()));
			Assert.assertFalse("Should not flag a single literal setMem outside a loop", flagged);

			log("Detector correctly allowed a single literal setMem outside a loop.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that a loop variable whose name contains {@code $} — a legal Java identifier the
	 * loop-header patterns accept — is still recognized in the index, so the literal write is
	 * flagged as {@code SETMEM_LOOP_INDEX}.
	 */
	@Test(timeout = 60000)
	public void testDetectorCatchesLiteralSetMemAtDollarLoopIndex() throws IOException {
		String code = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				public class DollarLoop {
				    public void fill(PackedCollection dest, int n) {
				        for (int i$ = 0; i$ < n; i$++) dest.setMem(i$, 1.0);
				    }
				}
				""";

		Assert.assertTrue("Should flag a literal setMem at a $-named loop index",
				hasLoopIndexViolation("DollarLoop", code));
	}

	/**
	 * Verifies that an identifier compared with {@code ==} inside a {@code for} initializer is not
	 * taken for a loop variable: {@code limit} is not loop-controlled, so a literal write at
	 * {@code limit} is a single fixed-offset write and not a {@code SETMEM_LOOP_INDEX} violation.
	 */
	@Test(timeout = 60000)
	public void testDetectorIgnoresEqualityOperandInLoopInit() throws IOException {
		String code = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				public class EqualityInit {
				    public void write(PackedCollection dest, int limit, int n) {
				        for (int i = (limit == 0 ? 1 : 2); i < n; i++) {
				            dest.setMem(limit, 0.5);
				        }
				    }
				}
				""";

		Assert.assertFalse("Should not treat an equality operand in the init as a loop variable",
				hasLoopIndexViolation("EqualityInit", code));
	}

	/**
	 * Scans a single-file source tree holding {@code code} and reports whether the detector raised
	 * a {@code SETMEM_LOOP_INDEX} violation for it.
	 *
	 * @param className  the simple name of the class declared by {@code code}
	 * @param code       the Java source to scan
	 * @return           whether a {@code SETMEM_LOOP_INDEX} violation was reported
	 * @throws IOException if the temporary source tree cannot be written
	 */
	private boolean hasLoopIndexViolation(String className, String code) throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-setmem-loop-index");
		Path testFile = tempDir.resolve(className + ".java");
		Files.writeString(testFile, code);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();
			return detector.getViolations().stream()
					.anyMatch(v -> "SETMEM_LOOP_INDEX".equals(v.getRule()));
		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector flags a {@code read(ByteBuffer)} ingest call from a file that is
	 * not on the ingest allowlist — the host-to-device write policy's ingest surface may be used
	 * only by the enumerated genuine deserializers.
	 */
	@Test
	public void testDetectorCatchesIngestOutsideSanctionedSurface() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-ingest");
		Path testFile = tempDir.resolve("IngestViolation.java");

		String violatingCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				import java.nio.ByteBuffer;
				public class IngestViolation {
				    public void bad(PackedCollection dest, ByteBuffer buffer) {
				        dest.read(buffer);
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean flagged = detector.getViolations().stream()
					.anyMatch(v -> "INGEST_OUTSIDE_SANCTIONED_SURFACE".equals(v.getRule()));
			Assert.assertTrue("Should flag a read(ByteBuffer) ingest call outside the allowlist",
					flagged);

			log("Detector correctly identified an ingest call outside the sanctioned surface.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector flags a host-filled buffer — {@code ByteBuffer.allocate} then
	 * {@code putDouble} then {@code read} — as a computed value staged for ingest, the shape of
	 * the documented policy evasion.
	 */
	@Test
	public void testDetectorCatchesComputedValueStagedForIngest() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-staged");
		Path testFile = tempDir.resolve("StagedIngestViolation.java");

		String violatingCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				import java.nio.ByteBuffer;
				public class StagedIngestViolation {
				    public void bad(PackedCollection dest, double value) {
				        ByteBuffer buffer = ByteBuffer.allocate(8);
				        buffer.putDouble(value);
				        dest.read(buffer.flip());
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean flagged = detector.getViolations().stream()
					.anyMatch(v -> "COMPUTED_VALUE_STAGED_FOR_INGEST".equals(v.getRule()));
			Assert.assertTrue("Should flag an allocate/put/read host-filled buffer", flagged);

			log("Detector correctly identified a computed value staged for ingest.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Canonical repo-relative path of an allowlisted deserializer, used to place a fixture where
	 * the detector's anchored ingest-allowlist matching recognizes it.
	 */
	private static final String ALLOWLISTED_DESERIALIZER_PATH =
			"engine/ml/src/main/java/org/almostrealism/persist/assets/CollectionEncoder.java";

	/**
	 * Verifies that a file on the ingest allowlist — placed at the canonical repo-relative path
	 * the allowlist names, so anchored matching recognizes it — is not reported for calling the
	 * ingest surface, so the new rules cannot silently start reporting the genuine deserializers.
	 */
	@Test
	public void testDetectorAllowsAllowlistedDeserializer() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-ingest-allow");
		Path testFile = tempDir.resolve(ALLOWLISTED_DESERIALIZER_PATH);
		Files.createDirectories(testFile.getParent());

		String cleanCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				import java.nio.ByteBuffer;
				public class CollectionEncoder {
				    public void ingest(PackedCollection dest, byte[] external) {
				        dest.read(ByteBuffer.wrap(external));
				    }
				}
				""";

		Files.writeString(testFile, cleanCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean flagged = detector.getViolations().stream()
					.anyMatch(v -> "INGEST_OUTSIDE_SANCTIONED_SURFACE".equals(v.getRule())
							|| "COMPUTED_VALUE_STAGED_FOR_INGEST".equals(v.getRule()));
			Assert.assertFalse("Should not flag an allowlisted deserializer's ingest read", flagged);

			log("Detector correctly allowed an allowlisted deserializer.");

		} finally {
			deleteTree(tempDir);
		}
	}

	/**
	 * Verifies that {@code COMPUTED_VALUE_STAGED_FOR_INGEST} still fires inside an allowlisted
	 * deserializer. Allowlisting suppresses only {@code INGEST_OUTSIDE_SANCTIONED_SURFACE}; staging
	 * host-computed values in a buffer ({@code ByteBuffer.allocate} → {@code put*} → {@code read})
	 * is never ingest, so it must remain a violation even here — otherwise the documented evasion
	 * could simply be relocated into an allowlisted file. Without this fixture the negative test
	 * above (which stages nothing) does not exercise that guarantee.
	 */
	@Test
	public void testDetectorFlagsStagedBufferInsideAllowlistedDeserializer() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-ingest-staged-allow");
		Path testFile = tempDir.resolve(ALLOWLISTED_DESERIALIZER_PATH);
		Files.createDirectories(testFile.getParent());

		String stagedCode = """
				package test;
				import org.almostrealism.collect.PackedCollection;
				import java.nio.ByteBuffer;
				public class CollectionEncoder {
				    public void bad(PackedCollection dest, double value) {
				        ByteBuffer buffer = ByteBuffer.allocate(8);
				        buffer.putDouble(value);
				        dest.read(buffer.flip());
				    }
				}
				""";

		Files.writeString(testFile, stagedCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean staged = detector.getViolations().stream()
					.anyMatch(v -> "COMPUTED_VALUE_STAGED_FOR_INGEST".equals(v.getRule()));
			Assert.assertTrue("Staged buffer must be flagged even in an allowlisted deserializer",
					staged);

			boolean outside = detector.getViolations().stream()
					.anyMatch(v -> "INGEST_OUTSIDE_SANCTIONED_SURFACE".equals(v.getRule()));
			Assert.assertFalse("Allowlist must still suppress INGEST_OUTSIDE_SANCTIONED_SURFACE",
					outside);

			log("Detector correctly flagged a staged buffer inside an allowlisted deserializer.");

		} finally {
			deleteTree(tempDir);
		}
	}

	/**
	 * Recursively deletes a temporary directory tree, deepest paths first.
	 *
	 * @param root  the root of the tree to delete
	 * @throws IOException if the tree cannot be walked or an entry cannot be deleted
	 */
	private void deleteTree(Path root) throws IOException {
		if (!Files.exists(root)) return;

		try (Stream<Path> walk = Files.walk(root)) {
			walk.sorted(Comparator.reverseOrder()).forEach(path -> {
				try {
					Files.deleteIfExists(path);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				}
			});
		}
	}

	/**
	 * Verifies that the detector catches a source-line reference in a comment.
	 */
	@Test
	public void testDetectorCatchesLineNumberReference() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-linenum");
		Path testFile = tempDir.resolve("LineRefViolation.java");

		String violatingCode = """
				package test;
				public class LineRefViolation {
					// mirrors the original at MixdownManager.createEfx() line 660-664
					public void method() { }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			Assert.assertTrue("Detector should flag a line-number reference in a comment",
					detector.getViolations().stream()
							.anyMatch(v -> "LINE_NUMBER_REFERENCE_IN_COMMENT".equals(v.getRule())));

			log("Detector correctly identified a line-number reference.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector catches Features interfaces with abstract methods.
	 */
	@Test
	public void testDetectorCatchesFeaturesWithAbstractMethods() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-features");
		Path testFile = tempDir.resolve("BadFeatures.java");

		String violatingCode = """
				package test;
				public interface BadFeatures {
				    // This abstract method violates the Features convention
				    String getSomething();

				    // This default method is fine
				    default void doSomething() {
				        log("OK");
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			Assert.assertTrue("Detector should find Features interface with abstract methods",
					detector.hasViolations());

			boolean foundFeaturesViolation = detector.getViolations().stream()
					.anyMatch(v -> v.getRule().equals("FEATURES_INTERFACE_ABSTRACT_METHOD"));
			Assert.assertTrue("Should specifically detect FEATURES_INTERFACE_ABSTRACT_METHOD",
					foundFeaturesViolation);

			log("Detector correctly identified Features interface with abstract methods.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that Features interfaces with only default methods are allowed.
	 */
	@Test
	public void testDetectorAllowsFeaturesWithOnlyDefaultMethods() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-features-clean");
		Path testFile = tempDir.resolve("GoodFeatures.java");

		String cleanCode = """
				package test;
				public interface GoodFeatures {
				    // All methods are default - this is correct
				    default void doSomething() {
				        log("OK");
				    }

				    default String computeValue(int x) {
				        return String.valueOf(x * 2);
				    }

				    // Static methods are also allowed
				    static GoodFeatures create() {
				        return new GoodFeatures() {};
				    }
				}
				""";

		Files.writeString(testFile, cleanCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			Assert.assertFalse("Detector should not flag Features with only default methods",
					detector.hasViolations());

			log("Detector correctly allowed Features interface with only default methods.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector catches classes ending in "Cell" that don't implement Cell.
	 */
	@Test
	public void testDetectorCatchesCellNamingViolation() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-cell");
		Path testFile = tempDir.resolve("BadCell.java");

		String violatingCode = """
				package test;
				public class BadCell {
				    public void doSomething() {
				        log("I am not a real Cell");
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean foundCellViolation = detector.getViolations().stream()
					.anyMatch(v -> v.getRule().equals("CELL_NAMING_VIOLATION"));
			Assert.assertTrue("Should detect Cell naming violation",
					foundCellViolation);

			log("Detector correctly identified Cell naming violation.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector allows Cell classes that properly implement Cell.
	 */
	@Test
	public void testDetectorAllowsProperCellImplementation() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-cell-clean");
		Path testFile = tempDir.resolve("GoodCell.java");

		String cleanCode = """
				package test;
				import org.almostrealism.graph.CellAdapter;
				public class GoodCell extends CellAdapter {
				    public void doSomething() {
				        log("I implement Cell via CellAdapter");
				    }
				}
				""";

		Files.writeString(testFile, cleanCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean foundCellViolation = detector.getViolations().stream()
					.anyMatch(v -> v.getRule().equals("CELL_NAMING_VIOLATION"));
			Assert.assertFalse("Should not flag Cell class extending CellAdapter",
					foundCellViolation);

			log("Detector correctly allowed proper Cell implementation.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector catches classes ending in "Block" that don't implement Block.
	 */
	@Test
	public void testDetectorCatchesBlockNamingViolation() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-block");
		Path testFile = tempDir.resolve("BadBlock.java");

		String violatingCode = """
				package test;
				public class BadBlock {
				    public void doSomething() {
				        log("I am not a real Block");
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean foundBlockViolation = detector.getViolations().stream()
					.anyMatch(v -> v.getRule().equals("BLOCK_NAMING_VIOLATION"));
			Assert.assertTrue("Should detect Block naming violation",
					foundBlockViolation);

			log("Detector correctly identified Block naming violation.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector catches reflective method invocation
	 * ({@code getDeclaredMethod} + {@code Method.invoke}).
	 */
	@Test
	public void testDetectorCatchesReflectiveInvocation() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-reflection");
		Path testFile = tempDir.resolve("ReflectiveViolation.java");

		String violatingCode = """
				package test;
				import java.lang.reflect.Method;
				public class ReflectiveViolation {
				    public void badMethod(Object target) throws Exception {
				        Method m = target.getClass().getDeclaredMethod("secret");
				        m.setAccessible(true);
				        m.invoke(target);
				    }
				}
				""";

		Files.writeString(testFile, violatingCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean found = detector.getViolations().stream()
					.anyMatch(v -> "REFLECTIVE_METHOD_INVOCATION".equals(v.getRule()));
			Assert.assertTrue("Should detect reflective method invocation", found);

			log("Detector correctly identified reflective method invocation.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Verifies that the detector does not flag a {@code getMethod(...)} that merely
	 * returns a {@link java.lang.reflect.Method} descriptor without invoking it — the
	 * legitimate factory/plugin registration pattern.
	 */
	@Test
	public void testDetectorAllowsMethodDescriptorWithoutInvoke() throws IOException {
		Path tempDir = Files.createTempDirectory("policy-test-reflection-clean");
		Path testFile = tempDir.resolve("MethodDescriptor.java");

		String cleanCode = """
				package test;
				import java.lang.reflect.Method;
				public class MethodDescriptor {
				    public Method factoryMethod() throws Exception {
				        return MethodDescriptor.class.getMethod("factoryMethod");
				    }
				}
				""";

		Files.writeString(testFile, cleanCode);

		try {
			CodePolicyViolationDetector detector = new CodePolicyViolationDetector(tempDir);
			detector.scan();

			boolean found = detector.getViolations().stream()
					.anyMatch(v -> "REFLECTIVE_METHOD_INVOCATION".equals(v.getRule()));
			Assert.assertFalse("Should not flag a getMethod descriptor that is never invoked",
					found);

			log("Detector correctly allowed a non-invoking getMethod descriptor.");

		} finally {
			Files.deleteIfExists(testFile);
			Files.deleteIfExists(tempDir);
		}
	}

	/**
	 * Enforces that every {@code @Test} annotation includes a {@code timeout} parameter.
	 *
	 * <p>Tests without timeouts can hang indefinitely, blocking CI runners.
	 * This test scans all test source directories and fails if any
	 * {@code @Test} annotation omits the timeout value.</p>
	 */
	@Test
	public void enforceTestTimeouts() throws IOException {
		log("Test Timeout Enforcement");
		log("Project root: " + PROJECT_ROOT);

		TestTimeoutEnforcementScanner scanner = new TestTimeoutEnforcementScanner(PROJECT_ROOT);
		scanner.scan();

		if (scanner.hasViolations()) {
			String report = scanner.generateReport();
			log("\n" + report);

			Assert.fail("BUILD FAILED: " + scanner.getViolations().size() +
					" @Test annotation(s) missing timeout parameter.\n\n" +
					"Every @Test MUST specify a timeout, e.g.: @Test(timeout = 30000)\n\n" +
					report);
		}

		log("All @Test annotations include a timeout parameter.");
		log("Test Timeout Enforcement passed.");
	}

	/**
	 * Enforces that no block of 10 or more identical lines appears in
	 * multiple source files.
	 *
	 * <p>Duplicate code is a maintenance hazard. This test scans all main
	 * source directories and fails if any block of
	 * {@value DuplicateCodeDetector#DEFAULT_THRESHOLD}+ identical
	 * (non-trivial) lines is found across different files.</p>
	 */
	@Test
	public void enforceNoDuplicateCode() throws IOException {
		log("Duplicate Code Detection");
		log("Project root: " + PROJECT_ROOT);

		DuplicateCodeDetector detector = new DuplicateCodeDetector(PROJECT_ROOT);
		detector.scan();

		if (detector.hasViolations()) {
			String report = detector.generateReport();
			log("\n" + report);

			Assert.fail("BUILD FAILED: " + detector.getViolations().size() +
					" duplicate code block(s) detected.\n\n" +
					"Blocks of " + DuplicateCodeDetector.DEFAULT_THRESHOLD +
					"+ identical lines across different files must be refactored.\n\n" +
					report);
		}

		log("No duplicate code blocks detected.");
		log("Duplicate Code Detection passed.");
	}
}
