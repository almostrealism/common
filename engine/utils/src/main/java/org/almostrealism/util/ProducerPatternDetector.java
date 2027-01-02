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
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Detects Producer pattern violations in computation source trees.
 *
 * <p>In the Almost Realism framework, Java is the orchestration language — it builds
 * computation graphs that the framework compiles to native GPU/CPU kernels. Calling
 * {@code .evaluate()} or {@code .toDouble()} inside model layers breaks the computation
 * graph, disabling hardware acceleration and automatic differentiation.
 *
 * <p>This detector flags:
 * <ul>
 *   <li>{@code PRODUCER_EVALUATE_IN_COMPUTATION} — {@code .evaluate()} calls inside
 *       computation source trees (the main sources of every {@code compute/} and
 *       {@code domain/} module, {@code engine/ml/} and {@code studio/})</li>
 *   <li>{@code PRODUCER_TODOUBLE_IN_COMPUTATION} — {@code .toDouble()} calls inside
 *       computation source trees</li>
 *   <li>{@code HOST_COMPUTATION_IN_FUNC_LAMBDA} — {@code .evaluate(}, {@code .toDouble(},
 *       {@code .doubleStream(} or {@code .toArray(} inside the arguments of a {@code func(}
 *       call, in every main source tree. A {@code func} lambda is never a pipeline boundary,
 *       so no allow-list below applies to it; a call it judges is not judged again under
 *       the two rules above, while any other call on the same line still is.</li>
 *   <li>{@code HIDDEN_OPERATION_LAMBDA} — a compiled operation ({@code .get().run()})
 *       wrapped in a lambda so it masquerades as a plain Java atom, hiding it from
 *       {@code Process} optimization (checked in all sources, including tests)</li>
 * </ul>
 *
 * <p>Files listed in {@link #EVALUATE_ALLOWED_FILES} and {@link #TODOUBLE_ALLOWED_FILES}
 * are pipeline boundaries where these calls are legitimate (data loading, sampling loop
 * boundaries, monitoring code), and the methods in {@link #HOST_BUILD_BOUNDARIES} are
 * the boundaries at which the compute and domain layers build a host structure from
 * device data. Every other {@code .evaluate()}/{@code .toDouble()} site that existed when
 * the scope was widened is grandfathered in {@link HostMathDetector#BASELINE_RESOURCE}, a
 * ledger that may only shrink; it is never a reason to add to these allow-lists.
 *
 * <p>The {@code base/} layer is not a computation tree: it implements evaluation itself
 * ({@code Producer.evaluate}, kernel argument evaluation, {@code MemoryData.toDouble}) and
 * its {@code Expression.toDouble()} is a type conversion of an expression tree, so a textual
 * {@code .evaluate(}/{@code .toDouble(} there is the execution machinery, not a break in a
 * computation graph, and could never be burned down from a ledger.</p>
 *
 * @see PolicyViolationDetector
 */
public class ProducerPatternDetector extends PolicyViolationDetector {

	/** Rule code for a compiled operation hidden inside a lambda. */
	public static final String HIDDEN_OPERATION_RULE = "HIDDEN_OPERATION_LAMBDA";

	/** Rule code for {@code .evaluate()} in computation code. */
	public static final String EVALUATE_RULE = "PRODUCER_EVALUATE_IN_COMPUTATION";

	/** Rule code for {@code .toDouble()} in computation code. */
	public static final String TODOUBLE_RULE = "PRODUCER_TODOUBLE_IN_COMPUTATION";

	/** Rule code for host computation inside a {@code func(...)} lambda. */
	public static final String FUNC_RULE = "HOST_COMPUTATION_IN_FUNC_LAMBDA";

	/** Path fragment identifying a main Java source tree, where {@link #FUNC_RULE} applies. */
	private static final String MAIN_SOURCE_FRAGMENT = "/src/main/java/";

	/**
	 * Source trees where {@code .evaluate()} and {@code .toDouble()} in computation code
	 * are flagged as Producer pattern violations, matched against the file's path with
	 * {@code /} separators: the main sources of every module of the compute and domain
	 * layers (each module sits at {@code <layer>/<module>/}), {@code engine/ml} and every
	 * {@code studio} module.
	 */
	private static final List<Pattern> COMPUTATION_SOURCE_TREES = List.of(
			Pattern.compile("/ml/src/main/java/"),
			Pattern.compile("/studio/"),
			Pattern.compile("(?:^|/)compute/[^/]+/src/main/java/"),
			Pattern.compile("(?:^|/)domain/[^/]+/src/main/java/")
	);

	/**
	 * Host-build boundaries of the compute and domain layers, keyed by repository-relative
	 * path so that an unrelated file sharing a basename is not exempted: the
	 * methods whose purpose is to materialize device-computed data on the host as a host
	 * structure, where {@code .evaluate()} and {@code .toDouble()} are the point of the
	 * method rather than a break in a computation graph. Each entry must name a method
	 * that returns a host structure; a method that computes on the host does not qualify.
	 * <ul>
	 *   <li>{@code Mesh.gridSurface} builds a host vertex-list {@code Mesh} from a height
	 *       field; the per-frame intersection path uses the device tessellation in
	 *       {@code MeshFeatures.gridSurface} instead.</li>
	 *   <li>{@code MeshData.getBoundingVolumeHierarchy} builds the host bounding volume
	 *       hierarchy from triangle bounds computed on the device.</li>
	 * </ul>
	 */
	private static final Map<String, Set<String>> HOST_BUILD_BOUNDARIES = Map.of(
			"domain/space/src/main/java/org/almostrealism/space/Mesh.java", Set.of("gridSurface"),
			"domain/space/src/main/java/org/almostrealism/space/MeshData.java", Set.of("getBoundingVolumeHierarchy")
	);

	/**
	 * Files in computation source trees where {@code .evaluate()} is legitimate.
	 * These are pipeline boundaries, data loading, or sampling loops.
	 */
	private static final List<String> EVALUATE_ALLOWED_FILES = List.of(
			"DiffusionSampler.java",            // Step boundary in sampling loop
			"DiffusionFeatures.java",           // Diffusion setup
			"DiffusionTrainingDataset.java",    // Data loading boundary
			"AudioScene.java",                  // Pipeline boundary
			"AudioDiffusionGenerator.java",     // Step boundaries
			"AudioGenerator.java",              // Pipeline boundary
			"AudioModulator.java",              // Pipeline boundary
			"AudioTrainingDataCollector.java",  // Data loading boundary
			"AudioLatentDataset.java",          // Data loading boundary
			"AutoEncoderFeatureProvider.java",  // Pipeline boundary
			"DefaultChannelSectionFactory.java", // Configuration
			"ChordProgressionManager.java",     // Heredity domain
			"ParameterSet.java",                // Heredity domain
			"PatternFeatures.java",             // Pattern setup
			"LegacyAudioGenerator.java",        // Legacy code
			// TODO Temporary exemptions pending AudioScene rendering redesign.
			// These classes participate in the current AudioScene render flow
			// and their Producer-pattern violations are tracked for rework on
			// the rendering-redesign branch.
			"ParameterizedFilterEnvelope.java",
			"ParameterizedLayerEnvelope.java",
			"ParameterizedVolumeEnvelope.java",
			"PatternLayerManager.java",
			"GridSequencer.java"
	);

	/**
	 * Files in computation source trees where {@code .toDouble()} is legitimate.
	 */
	private static final List<String> TODOUBLE_ALLOWED_FILES = List.of(
			"AudioMeter.java",                  // Monitoring/metrics
			"ConditionalAudioScoring.java",     // Loss/metric at pipeline boundary
			"ChordProgressionManager.java",     // Heredity domain
			"ParameterSet.java",                // Heredity domain
			"PatternLayerManager.java",         // Automation parameter
			// TODO Temporary exemptions pending AudioScene rendering redesign.
			"ParameterizedFilterEnvelope.java",
			"ParameterizedVolumeEnvelope.java",
			"ScaleTraversalStrategy.java",
			"GridSequencer.java"
	);

	/**
	 * Per-method exemptions for {@code .evaluate()}, keyed by file name. This is
	 * preferred over whole-file exemptions in {@link #EVALUATE_ALLOWED_FILES} when
	 * only specific methods of a class act as pipeline boundaries. The set value
	 * is the method names exempted within that file.
	 */
	private static final Map<String, Set<String>> EVALUATE_ALLOWED_FILE_METHODS = Map.of(
			"PatternSystemManager.java", Set.of(
					"warmNoteCache"             // Warmup pipeline boundary — pre-evaluates kernels before real-time loop
			),
			"CompiledModelAutoEncoder.java", Set.of(
					"encode",                   // Producer / CompiledModel.forward boundary
					"decode"                    // Producer / CompiledModel.forward boundary
			),
			"ConditionalAudioScoring.java", Set.of(
					"computeDenoisingScore",    // Scoring method returning double; boundary
					"computeReconstructionScore", // Scoring method returning double; boundary
					"computeScore"              // Scoring method returning double; boundary
			),
			"AutoregressiveModel.java", Set.of(
					"sampleToken",              // Token-selection at autoregressive step boundary
					"of"                        // Step-sampler lambda in static factory
			),
			"CompoundMidiEmbedding.java", Set.of(
					"embed",                    // Materializes Java MidiCompoundToken for type dispatch
					"embedSequence"             // Materializes Java token list for Producer construction
			),
			"GRUDecoder.java", Set.of(
					"runGruDecode"              // Autoregressive GRU decode loop (step boundaries)
			),
			"SkyTntMidi.java", Set.of(
					"embedAndSumNet"            // Step-boundary: materializes the summed token
					                            // embedding fed into netCompiledModel.forward
			),
			"HnswIndex.java", Set.of(
					"insert",                   // Step boundary: one dispatch normalizes the
					                            // vector into the store, one scores it against
					                            // every stored vector
					"search"                    // Step boundary: same two dispatches for the query
			),
			"SimilarityMetric.java", Set.of(
					"similarity",               // Immediate-result overload, boundary by design
					"normalize"                 // Immediate-result overload, boundary by design
			)
	);

	/**
	 * Per-method exemptions for {@code .toDouble()}, keyed by file name. Mirrors
	 * {@link #EVALUATE_ALLOWED_FILE_METHODS} for {@code .toDouble()} calls.
	 */
	private static final Map<String, Set<String>> TODOUBLE_ALLOWED_FILE_METHODS = Map.of(
			"AutoregressiveModel.java", Set.of(
					"getTemperature",           // Accessor for temperature scalar
					"sampleToken",              // Token-selection at autoregressive step boundary
					"of"                        // Step-sampler lambda in static factory
			),
			"DiffusionNoiseScheduler.java", Set.of(
					"addNoise",                 // Schedule-table scalar lookup at step boundary
					"step",                     // DDPM step-boundary scalar lookups
					"stepDDIM",                 // DDIM step-boundary scalar lookups
					"getAlphaCumprod",          // Single-scalar schedule accessor
					"getAlpha"                  // Single-scalar schedule accessor
			),
			"SkyTntMidi.java", Set.of(
					"applyMask",                // Token-selection orchestration (post-model)
					"sampleWithTopK"            // Token-selection orchestration (post-model)
			),
			"AudioSceneOptimizer.java", Set.of(
					"defaultBreeder"            // Heredity-domain genome perturbation
			),
			"SampleBrush.java", Set.of(
					"addFrameValues"            // Spatial visualization data iteration
			),
			"EditableSpatialWaveDetails.java", Set.of(
					"applyValues"               // Spatial visualization edit application
			),
			"BufferedAudioPlayer.java", Set.of(
					"setLoopDuration"           // Single-scalar previous-value read on a 1-element
					                            // PackedCollection at a control-plane boundary, used
					                            // to detect a change in loop length and rephase the
					                            // per-channel clock; not a hot-loop GPU concern.
			),
			"SimilarityMetric.java", Set.of(
					"similarity"                // Immediate-result overload, boundary by design
			)
	);

	/** Detects {@code .evaluate()} calls in source code. */
	private static final Pattern EVALUATE_CALL = Pattern.compile(
			"\\.evaluate\\s*\\("
	);

	/** Detects {@code .toDouble()} calls in source code. */
	private static final Pattern TODOUBLE_CALL = Pattern.compile(
			"\\.toDouble\\s*\\("
	);

	/** The start of a {@code func(} call that is not a member of another object. */
	private static final Pattern FUNC_CALL = HostMathDetector.pattern("FUNC_CALL");

	/** A call that computes or reads collection contents on the host. */
	private static final Pattern HOST_CALL = HostMathDetector.pattern("HOST_CALL");

	/**
	 * Detects a compiled operation hidden inside a lambda: a lambda that yields
	 * another lambda whose body runs a compiled operation ({@code .get().run()}).
	 * Wrapping an operation this way makes a {@code Supplier<Runnable>} that looks
	 * like a plain Java atom, so the operation inside is invisible to
	 * {@code Process} optimization while still executing a kernel.
	 */
	private static final Pattern HIDDEN_OPERATION_LAMBDA = Pattern.compile(
			"->\\s*\\(\\s*\\)\\s*->.*\\.get\\s*\\(\\s*\\)\\s*\\.run\\s*\\("
	);

	/** The grandfathered violations still tolerated; spent as the scan finds them. */
	private final ViolationBaseline baseline;

	/**
	 * Creates a detector that will scan Java source files under the given directory,
	 * tolerating the violations grandfathered in {@link HostMathDetector#BASELINE_RESOURCE}.
	 *
	 * @param rootDir  the root directory to scan
	 */
	public ProducerPatternDetector(Path rootDir) {
		this(rootDir, ViolationBaseline.load(HostMathDetector.BASELINE_RESOURCE));
	}

	/**
	 * Creates a detector that tolerates the {@code .evaluate()}/{@code .toDouble()}
	 * violations in the given ledger.
	 *
	 * @param rootDir   the root directory to scan
	 * @param baseline  the grandfathered violations; {@link ViolationBaseline#empty()} to
	 *                  report every violation, as when generating a fresh ledger
	 */
	public ProducerPatternDetector(Path rootDir, ViolationBaseline baseline) {
		super(rootDir);
		this.baseline = baseline;
	}

	/**
	 * Scans a single file for Producer pattern violations.
	 *
	 * @param file  the file to scan
	 * @return this detector for chaining
	 */
	@Override
	public ProducerPatternDetector scanFile(Path file) {
		try {
			String content = Files.readString(file);
			List<String> lines = content.lines().collect(Collectors.toList());

			checkHiddenOperationLambdas(file, lines);

			// Test sources are exempt from the boundary rules: .evaluate() and
			// .toDouble() at the test-method boundary (top of the call stack)
			// are legitimate per the project policy.
			if (!isTestSource(file)) {
				String unjudged = checkHostCallsInFuncLambdas(file, content);
				checkProducerPatternViolations(file, lines, unjudged.lines().collect(Collectors.toList()));
			}
		} catch (IOException e) {
			warn("Could not read file " + file, e);
		}

		return this;
	}

	/**
	 * Flags compiled operations hidden inside lambdas in every source file,
	 * including tests. There is no boundary at which this pattern is legitimate:
	 * an operation belongs in the surrounding {@code OperationList} (or other
	 * {@code Supplier<Runnable>} consumer) directly, where {@code Process}
	 * optimization can see it.
	 *
	 * @param file     the file being checked
	 * @param lines    the file content split into lines
	 */
	private void checkHiddenOperationLambdas(Path file, List<String> lines) {
		boolean inJavadoc = false;

		for (int i = 0; i < lines.size(); i++) {
			String trimmedLine = lines.get(i).trim();

			if (trimmedLine.startsWith("/**")) inJavadoc = true;
			if (trimmedLine.contains("*/")) { inJavadoc = false; continue; }
			if (inJavadoc || trimmedLine.startsWith("*") || trimmedLine.startsWith("//")) {
				continue;
			}

			if (HIDDEN_OPERATION_LAMBDA.matcher(lines.get(i)).find()) {
				violations.add(new Violation(file, i + 1, lines.get(i),
						HIDDEN_OPERATION_RULE,
						"A compiled operation (.get().run()) wrapped in a lambda hides it from " +
								"Process optimization. Add the operation itself to the OperationList " +
								"(or other Supplier<Runnable> consumer) so optimization can see it."));
			}
		}
	}

	/**
	 * Reports each call inside the arguments of a {@code func(} call, in a main source tree,
	 * that computes or reads collection contents on the host. Offsets, not lines, decide
	 * containment, so a call after the closing parenthesis on the same line is not judged.
	 * No allow-list applies: a {@code func} lambda is never a pipeline boundary.
	 *
	 * @param file     the file being checked
	 * @param content  the file content
	 * @return the content with the method name of each call this rule judged, reported or
	 *         grandfathered, replaced by spaces, so that the {@code .evaluate()}/{@code .toDouble()}
	 *         rules leave those calls alone and still judge the others on the same line
	 */
	private String checkHostCallsInFuncLambdas(Path file, String content) {
		if (!file.toString().replace('\\', '/').contains(MAIN_SOURCE_FRAGMENT)) return content;

		Set<Integer> found = new TreeSet<>();
		StringBuilder unjudged = new StringBuilder(content);
		String masked = maskCommentsAndStrings(content);
		Matcher func = FUNC_CALL.matcher(masked);
		while (func.find()) {
			int close = matchingParen(masked, func.end());
			Matcher call = HOST_CALL.matcher(masked).region(func.end(), close < 0 ? masked.length() : close);
			while (call.find()) {
				found.add(countLines(masked, call.start(1)));
				unjudged.replace(call.start(1), call.end(1), " ".repeat(call.end(1) - call.start(1)));
			}
		}

		for (int lineNum : found) {
			String line = lineText(content, lineNum);
			if (baseline.consume(FUNC_RULE, file, line)) continue;
			violations.add(new Violation(file, lineNum, line, FUNC_RULE,
					"A host read or .evaluate() inside a func(...) lambda computes on the host inside " +
							"a Producer. Compose the Producers and return the graph; evaluate only at " +
							"the top of the call stack."));
		}

		return unjudged.toString();
	}

	/**
	 * Returns the host-build boundary methods of the file at {@code pathStr}, matching a
	 * {@link #HOST_BUILD_BOUNDARIES} key only as a whole trailing path, so a file elsewhere
	 * that merely shares the basename receives no exemption.
	 *
	 * @param pathStr  the scanned file's path, with {@code /} separators
	 * @return the exempt method names, or an empty set
	 */
	private static Set<String> hostBuildBoundaryMethods(String pathStr) {
		for (Map.Entry<String, Set<String>> entry : HOST_BUILD_BOUNDARIES.entrySet()) {
			String key = entry.getKey();
			if (pathStr.equals(key) || pathStr.endsWith("/" + key)) {
				return entry.getValue();
			}
		}
		return Set.of();
	}

	/**
	 * Checks for {@code .evaluate()} and {@code .toDouble()} calls in computation source trees.
	 *
	 * <p>These calls break the computation graph when used inside model layers.
	 * They are only acceptable at pipeline boundaries (test methods, main methods,
	 * autoregressive loop boundaries, data loading).</p>
	 *
	 * @param file      the file being checked
	 * @param lines     the file content split into lines
	 * @param unjudged  the same lines without the calls {@link #FUNC_RULE} already judged
	 */
	private void checkProducerPatternViolations(Path file, List<String> lines, List<String> unjudged) {
		String pathStr = file.toString().replace('\\', '/');

		boolean inComputationTree = false;
		for (Pattern tree : COMPUTATION_SOURCE_TREES) {
			if (tree.matcher(pathStr).find()) {
				inComputationTree = true;
				break;
			}
		}
		if (!inComputationTree) return;

		String fileName = file.getFileName().toString();

		// Determine if .evaluate() calls are allowed in this file
		boolean evaluateAllowed = false;
		for (String allowed : EVALUATE_ALLOWED_FILES) {
			if (fileName.equals(allowed)) {
				evaluateAllowed = true;
				break;
			}
		}

		// Determine if .toDouble() calls are allowed in this file
		boolean toDoubleAllowed = false;
		for (String allowed : TODOUBLE_ALLOWED_FILES) {
			if (fileName.equals(allowed)) {
				toDoubleAllowed = true;
				break;
			}
		}

		// Per-method exemptions scoped to this file (finer-grained than whole-file).
		Set<String> fileEvaluateMethods = EVALUATE_ALLOWED_FILE_METHODS.getOrDefault(fileName, Set.of());
		Set<String> fileToDoubleMethods = TODOUBLE_ALLOWED_FILE_METHODS.getOrDefault(fileName, Set.of());
		Set<String> boundaryMethods = hostBuildBoundaryMethods(pathStr);

		boolean inJavadoc = false;

		for (int i = 0; i < lines.size(); i++) {
			String line = lines.get(i);
			String trimmedLine = line.trim();
			int lineNum = i + 1;

			if (trimmedLine.startsWith("/**")) inJavadoc = true;
			if (trimmedLine.contains("*/")) { inJavadoc = false; continue; }
			if (inJavadoc || trimmedLine.startsWith("*") || trimmedLine.startsWith("//")) {
				continue;
			}

			// Check enclosing method — main methods and constructors are exempt
			String methodName = findEnclosingMethodName(lines, i);
			if (methodName.equals("main") || methodName.equals("<constructor>")) {
				continue;
			}

			boolean boundary = boundaryMethods.contains(methodName);
			boolean evaluateMethodExempt = boundary || fileEvaluateMethods.contains(methodName);
			boolean toDoubleMethodExempt = boundary || fileToDoubleMethods.contains(methodName);

			if (!evaluateAllowed && !evaluateMethodExempt
					&& EVALUATE_CALL.matcher(unjudged.get(i)).find()
					&& !baseline.consume(EVALUATE_RULE, file, trimmedLine)) {
				violations.add(new Violation(file, lineNum, line,
						EVALUATE_RULE,
						".evaluate() inside computation code breaks the computation graph. " +
								"Return a CollectionProducer instead and let the caller evaluate at the pipeline boundary."));
			}

			if (!toDoubleAllowed && !toDoubleMethodExempt && TODOUBLE_CALL.matcher(unjudged.get(i)).find()
					&& !baseline.consume(TODOUBLE_RULE, file, trimmedLine)) {
				violations.add(new Violation(file, lineNum, line,
						TODOUBLE_RULE,
						".toDouble() in computation code pulls data to host via JNI. " +
								"Use Producer operations (.multiply(), .add(), etc.) to keep computation on the device."));
			}
		}
	}
}
