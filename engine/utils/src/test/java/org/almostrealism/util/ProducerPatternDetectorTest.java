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
import java.nio.file.Path;

/**
 * Pins the detection contract of {@link ProducerPatternDetector}: within a
 * computation source tree (the main sources of the compute and domain
 * modules, {@code /ml/src/main/java/} or {@code /studio/}), {@code .evaluate()}
 * and {@code .toDouble()} calls in non-boundary methods are flagged; the same
 * calls outside a computation tree, in a documented host-build boundary, or
 * grandfathered in the ledger are not.
 */
public class ProducerPatternDetectorTest extends PolicyDetectorTestBase {

	/** {@code .evaluate()} inside an ml-tree computation method is flagged. */
	@Test(timeout = 10000)
	public void detectsEvaluateInComputationTree() throws IOException {
		Path file = writeSourceAt("ml/src/main/java/Sample.java",
				"public class Sample {\n" +
				"\tvoid forward() {\n" +
				"\t\tresult.evaluate();\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(file.getParent());
		detector.scanFile(file);

		Assert.assertEquals(1, detector.getViolations().size());
		Assert.assertEquals("PRODUCER_EVALUATE_IN_COMPUTATION",
				detector.getViolations().get(0).getRule());
		Assert.assertEquals(3, detector.getViolations().get(0).getLineNumber());
	}

	/** {@code .toDouble()} inside an ml-tree computation method is flagged. */
	@Test(timeout = 10000)
	public void detectsToDoubleInComputationTree() throws IOException {
		Path file = writeSourceAt("ml/src/main/java/Sample.java",
				"public class Sample {\n" +
				"\tvoid forward() {\n" +
				"\t\tdouble d = weights.toDouble(0);\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(file.getParent());
		detector.scanFile(file);

		Assert.assertEquals(1, detector.getViolations().size());
		Assert.assertEquals("PRODUCER_TODOUBLE_IN_COMPUTATION",
				detector.getViolations().get(0).getRule());
	}

	/** The same {@code .evaluate()} outside any computation tree is not flagged. */
	@Test(timeout = 10000)
	public void ignoresEvaluateOutsideComputationTree() throws IOException {
		Path file = writeSourceAt("app/src/main/java/Sample.java",
				"public class Sample {\n" +
				"\tvoid forward() {\n" +
				"\t\tresult.evaluate();\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(file.getParent());
		detector.scanFile(file);

		Assert.assertFalse(detector.hasViolations());
	}

	/** {@code .evaluate()} in {@code main} is a sanctioned call-stack boundary. */
	@Test(timeout = 10000)
	public void ignoresEvaluateInMain() throws IOException {
		Path file = writeSourceAt("ml/src/main/java/Sample.java",
				"public class Sample {\n" +
				"\tpublic static void main(String[] args) {\n" +
				"\t\tresult.evaluate();\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(file.getParent());
		detector.scanFile(file);

		Assert.assertFalse(detector.hasViolations());
	}

	/**
	 * A compiled operation hidden inside a nested lambda is flagged. The
	 * {@code get().run(} token is assembled from fragments so this test source
	 * is not itself flagged by the repository's hidden-operation enforcement.
	 */
	@Test(timeout = 10000)
	public void detectsHiddenOperationLambda() throws IOException {
		Path file = javaSource("public class Sample {\n" +
				"\tvoid wire() {\n" +
				"\t\tSupplier s = x -> () -> op.get()." + "run();\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(file.getParent());
		detector.scanFile(file);

		Assert.assertEquals(1, detector.getViolations().size());
		Assert.assertEquals("HIDDEN_OPERATION_LAMBDA",
				detector.getViolations().get(0).getRule());
	}

	/**
	 * Scans a {@code forward()} method that evaluates a Producer, written at
	 * {@code path}, with no ledger.
	 *
	 * @param path  the path beneath a temporary root
	 * @return the detector after the scan
	 * @throws IOException if the file cannot be written
	 */
	private ProducerPatternDetector scanEvaluate(String path) throws IOException {
		Path file = writeSourceAt(path,
				"public class Sample {\n" +
				"\tvoid forward() {\n" +
				"\t\tresult.evaluate();\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(file.getParent(), ViolationBaseline.empty());
		detector.scanFile(file);
		return detector;
	}

	/** The compute and domain layers' main sources are computation trees. */
	@Test(timeout = 10000)
	public void detectsEvaluateInComputeAndDomainTrees() throws IOException {
		for (String path : new String[] {
				"compute/geometry/src/main/java/org/almostrealism/geometry/Sample.java",
				"domain/space/src/main/java/org/almostrealism/space/Sample.java"}) {
			ProducerPatternDetector detector = scanEvaluate(path);
			Assert.assertEquals(path, 1, detector.getViolations().size());
			Assert.assertEquals(ProducerPatternDetector.EVALUATE_RULE, detector.getViolations().get(0).getRule());
		}
	}

	/**
	 * The base layer, which implements evaluation itself, a module named like a layer under
	 * another tree, and test sources, are not scanned.
	 */
	@Test(timeout = 10000)
	public void ignoresBaseLayerFlowtreeBaseAndLayerTests() throws IOException {
		Assert.assertFalse(scanEvaluate("base/hardware/src/main/java/org/almostrealism/hardware/Sample.java").hasViolations());
		Assert.assertFalse(scanEvaluate("flowtree/base/src/main/java/io/flowtree/Sample.java").hasViolations());
		Assert.assertFalse(scanEvaluate("domain/space/src/test/java/org/almostrealism/space/Sample.java").hasViolations());
	}

	/** The documented host-build boundaries may evaluate; other methods of the same files may not. */
	@Test(timeout = 10000)
	public void allowsHostBuildBoundaries() throws IOException {
		Path mesh = writeSourceAt("domain/space/src/main/java/org/almostrealism/space/Mesh.java",
				"public class Mesh {\n" +
				"\tpublic static Mesh gridSurface(PackedCollection heights) {\n" +
				"\t\tPackedCollection v = vertices.evaluate();\n" +
				"\t\tdouble h = heights.toDouble(0);\n" +
				"\t\treturn null;\n" +
				"\t}\n" +
				"\tpublic void intersect() {\n" +
				"\t\tPackedCollection v = vertices.evaluate();\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(mesh.getParent(), ViolationBaseline.empty());
		detector.scanFile(mesh);
		Assert.assertEquals(1, detector.getViolations().size());
		Assert.assertEquals(8, detector.getViolations().get(0).getLineNumber());

		Path data = writeSourceAt("domain/space/src/main/java/org/almostrealism/space/MeshData.java",
				"public class MeshData {\n" +
				"\tpublic synchronized BoundingVolumeHierarchy getBoundingVolumeHierarchy() {\n" +
				"\t\tPackedCollection bounds = triangleBounds.evaluate();\n" +
				"\t\treturn null;\n" +
				"\t}\n" +
				"}\n");
		detector = new ProducerPatternDetector(data.getParent(), ViolationBaseline.empty());
		detector.scanFile(data);
		Assert.assertFalse(detector.hasViolations());
	}

	/** A boundary method name in an unrelated file that shares a boundary basename is still flagged. */
	@Test(timeout = 10000)
	public void ignoresBoundaryNameInUnrelatedSameNamedFile() throws IOException {
		Path other = writeSourceAt("domain/physics/src/main/java/org/almostrealism/physics/Mesh.java",
				"public class Mesh {\n" +
				"\tpublic static Mesh gridSurface(PackedCollection heights) {\n" +
				"\t\tPackedCollection v = vertices.evaluate();\n" +
				"\t\treturn null;\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(other.getParent(), ViolationBaseline.empty());
		detector.scanFile(other);
		Assert.assertEquals(1, detector.getViolations().size());
		Assert.assertEquals(3, detector.getViolations().get(0).getLineNumber());
	}

	/** A grandfathered site passes; the same call on an edited line fails. */
	@Test(timeout = 10000)
	public void baselinedSitePassesAndEditedLineFails() throws IOException {
		String path = "domain/space/src/main/java/org/almostrealism/space/Sample.java";
		String row = ProducerPatternDetector.EVALUATE_RULE + "\t" + path + "\t1\tresult.evaluate();\n";
		Path file = writeSourceAt(path,
				"public class Sample {\n" +
				"\tvoid forward() {\n" +
				"\t\tresult.evaluate();\n" +
				"\t\tother.evaluate();\n" +
				"\t}\n" +
				"}\n");
		ProducerPatternDetector detector = new ProducerPatternDetector(file.getParent(), ViolationBaseline.parse(row));
		detector.scanFile(file);
		Assert.assertEquals(1, detector.getViolations().size());
		Assert.assertEquals(4, detector.getViolations().get(0).getLineNumber());
	}

	/**
	 * Scans {@code content}, written at {@code path}, with no ledger.
	 *
	 * @param path     the path beneath a temporary root
	 * @param content  the file content
	 * @return the detector after the scan
	 * @throws IOException if the file cannot be written
	 */
	private ProducerPatternDetector scanContent(String path, String content) throws IOException {
		Path file = writeSourceAt(path, content);
		ProducerPatternDetector detector = new ProducerPatternDetector(file.getParent(), ViolationBaseline.empty());
		detector.scanFile(file);
		return detector;
	}

	/**
	 * A host read inside a multi-line {@code func(...)} lambda in a computation tree is reported
	 * once, under the {@code func} rule, not again as {@code .evaluate()} in computation code.
	 */
	@Test(timeout = 10000)
	public void reportsEvaluateInsideFuncUnderOneRule() throws IOException {
		ProducerPatternDetector detector = scanContent("domain/space/src/main/java/org/almostrealism/space/Shape.java",
				"public class Shape {\n" +
				"\tObject forward() {\n" +
				"\t\treturn func(shape(3), args -> {\n" +
				"\t\t\tPackedCollection v = p.get().evaluate(args);\n" +
				"\t\t\treturn v;\n" +
				"\t\t});\n" +
				"\t}\n" +
				"}\n");
		Assert.assertEquals(1, detector.getViolations().size());
		Assert.assertEquals(ProducerPatternDetector.FUNC_RULE, detector.getViolations().get(0).getRule());
		Assert.assertEquals(4, detector.getViolations().get(0).getLineNumber());
	}

	/**
	 * A {@code func} lambda is never a pipeline boundary: it is judged in an allow-listed file
	 * and in a main tree outside the computation trees, while the same call after the
	 * {@code func(...)} call has closed is judged only as {@code .evaluate()} in computation code.
	 */
	@Test(timeout = 10000)
	public void judgesFuncLambdasEverywhereInMainSources() throws IOException {
		String content = "public class AudioScene {\n" +
				"\tObject forward() {\n" +
				"\t\treturn func(shape(3), args -> level.evaluate(args));\n" +
				"\t}\n" +
				"}\n";
		ProducerPatternDetector boundary = scanContent(
				"studio/compose/src/main/java/org/almostrealism/studio/AudioScene.java", content);
		Assert.assertEquals(1, boundary.getViolations().size());
		Assert.assertEquals(ProducerPatternDetector.FUNC_RULE, boundary.getViolations().get(0).getRule());

		ProducerPatternDetector render = scanContent(
				"engine/render/src/main/java/org/almostrealism/render/AudioScene.java", content);
		Assert.assertEquals(1, render.getViolations().size());
		Assert.assertEquals(ProducerPatternDetector.FUNC_RULE, render.getViolations().get(0).getRule());

		ProducerPatternDetector closed = scanContent("domain/space/src/main/java/org/almostrealism/space/Shape.java",
				"public class Shape {\n" +
				"\tObject forward() {\n" +
				"\t\treturn func(shape(3), args -> p).get().evaluate();\n" +
				"\t}\n" +
				"}\n");
		Assert.assertEquals(1, closed.getViolations().size());
		Assert.assertEquals(ProducerPatternDetector.EVALUATE_RULE, closed.getViolations().get(0).getRule());
	}

	/**
	 * A call judged inside {@code func(...)} arguments does not hide another call on the same
	 * line: the {@code .evaluate()} after the closing parenthesis is reported under its own rule.
	 */
	@Test(timeout = 10000)
	public void funcCallDoesNotHideOuterCallOnSameLine() throws IOException {
		ProducerPatternDetector detector = scanContent("domain/space/src/main/java/org/almostrealism/space/Shape.java",
				"public class Shape {\n" +
				"\tObject forward() {\n" +
				"\t\treturn func(shape(3), args -> p.get().evaluate(args)).get().evaluate();\n" +
				"\t}\n" +
				"}\n");
		Assert.assertEquals(2, detector.getViolations().size());
		Assert.assertEquals(ProducerPatternDetector.FUNC_RULE, detector.getViolations().get(0).getRule());
		Assert.assertEquals(ProducerPatternDetector.EVALUATE_RULE, detector.getViolations().get(1).getRule());
		Assert.assertEquals(3, detector.getViolations().get(1).getLineNumber());
	}
}
