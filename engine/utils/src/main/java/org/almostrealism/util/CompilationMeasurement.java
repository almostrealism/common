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

import io.almostrealism.expression.Expression;
import io.almostrealism.scope.Scope;
import io.almostrealism.scope.ScopeExpressionCollector;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.PackedCollection;

import java.util.List;
import java.util.function.ToLongFunction;
import java.util.stream.Collectors;

/**
 * What one cold compilation of a workload cost and produced: the wall time from building the
 * graph to receiving its output, the kernels the compute context compiled, the size of their
 * generated source and expression trees, and a fingerprint of their signatures.
 *
 * <p>The fingerprint is a digest of the sorted {@link Scope#signature() signatures} of the
 * compiled scopes, which are the keys the instruction cache stores kernels under, so two
 * measurements whose fingerprints agree would be served the same cached kernels. Comparing
 * fingerprints across repeated runs, and across separate JVMs, shows whether a compilation
 * setting keeps kernel signatures stable. The generated source itself is not fingerprinted: it
 * carries per-process generated names, so it differs from run to run whatever the setting.</p>
 *
 * <p>Instances are produced by {@link CompilationMeasurementFeatures#measureCompilation}.</p>
 */
public class CompilationMeasurement {
	/** Name of the workload and configuration this measurement describes. */
	private final String label;
	/** Wall time from building the graph to receiving its output, in nanoseconds. */
	private final long wallNanos;
	/** Native compilation time summed over every compiled kernel, in nanoseconds. */
	private final long compileNanos;
	/** Number of kernels the compute context compiled. */
	private final int kernels;
	/** Characters of generated source summed over every compiled kernel. */
	private final long sourceChars;
	/** Characters of generated source of the largest compiled kernel. */
	private final long maxSourceChars;
	/** Expression tree nodes summed over every expression root of every compiled scope. */
	private final long treeNodes;
	/** Digest of the sorted signatures of the compiled scopes. */
	private final String fingerprint;
	/** Output of the workload. */
	private final PackedCollection output;

	/**
	 * Summarizes the scopes and sources a compute context reported while a workload ran.
	 *
	 * @param label        name of the workload and configuration
	 * @param wallNanos    wall time of the workload, in nanoseconds
	 * @param compileNanos native compilation time summed over the kernels, in nanoseconds
	 * @param scopes       every scope the compute context compiled
	 * @param sources      the generated source of every compiled kernel
	 * @param output       output of the workload
	 */
	public CompilationMeasurement(String label, long wallNanos, long compileNanos,
								  List<Scope<?>> scopes, List<String> sources,
								  PackedCollection output) {
		this.label = label;
		this.wallNanos = wallNanos;
		this.compileNanos = compileNanos;
		this.kernels = sources.size();
		this.sourceChars = sources.stream().mapToLong(String::length).sum();
		this.maxSourceChars = sources.stream().mapToLong(String::length).max().orElse(0);
		this.fingerprint = Signature.sha256(scopes.stream().map(Scope::signature).map(String::valueOf)
				.sorted().collect(Collectors.joining("\n"))).substring(0, 16);
		this.output = output;

		List<Expression<?>> roots = scopes.stream()
				.flatMap(s -> ScopeExpressionCollector.collect(s).stream())
				.collect(Collectors.toList());
		this.treeNodes = roots.stream().mapToLong(Expression::countNodes).sum();
	}

	/**
	 * Returns name of the workload and configuration.
	 *
	 * @return name of the workload and configuration
	 */
	public String getLabel() { return label; }

	/**
	 * Returns wall time from building the graph to receiving its output, in nanoseconds.
	 *
	 * @return wall time from building the graph to receiving its output, in nanoseconds
	 */
	public long getWallNanos() { return wallNanos; }

	/**
	 * Returns native compilation time summed over every compiled kernel, in nanoseconds.
	 *
	 * @return native compilation time summed over every compiled kernel, in nanoseconds
	 */
	public long getCompileNanos() { return compileNanos; }

	/**
	 * Returns number of kernels the compute context compiled.
	 *
	 * @return number of kernels the compute context compiled
	 */
	public int getKernels() { return kernels; }

	/**
	 * Returns characters of generated source summed over every compiled kernel.
	 *
	 * @return characters of generated source summed over every compiled kernel
	 */
	public long getSourceChars() { return sourceChars; }

	/**
	 * Returns characters of generated source of the largest compiled kernel.
	 *
	 * @return characters of generated source of the largest compiled kernel
	 */
	public long getMaxSourceChars() { return maxSourceChars; }

	/**
	 * Returns expression tree nodes summed over every expression root of every compiled scope.
	 *
	 * @return expression tree nodes summed over every expression root of every compiled scope
	 */
	public long getTreeNodes() { return treeNodes; }

	/**
	 * Returns digest of the sorted signatures of the compiled scopes.
	 *
	 * @return digest of the sorted signatures of the compiled scopes
	 */
	public String getFingerprint() { return fingerprint; }

	/**
	 * Returns output of the workload.
	 *
	 * @return output of the workload
	 */
	public PackedCollection getOutput() { return output; }

	/**
	 * One line describing this measurement, with stable {@code name=value} fields so that the
	 * line can be found and compared in test output.
	 *
	 * @return the summary line
	 */
	public String summary() {
		return "measurement=" + label
				+ " wallMs=" + String.format("%.1f", wallNanos / 1e6)
				+ " compileMs=" + String.format("%.1f", compileNanos / 1e6)
				+ " kernels=" + kernels
				+ " sourceChars=" + sourceChars
				+ " maxSourceChars=" + maxSourceChars
				+ " treeNodes=" + treeNodes
				+ " fingerprint=" + fingerprint;
	}

	/**
	 * The median of one quantity over several measurements.
	 *
	 * @param measurements the measurements
	 * @param quantity     the quantity to take from each
	 * @return the median value, the lower of the two middle values for an even count
	 */
	public static long median(List<CompilationMeasurement> measurements,
							  ToLongFunction<CompilationMeasurement> quantity) {
		List<Long> values = measurements.stream().map(quantity::applyAsLong).sorted()
				.collect(Collectors.toList());
		return values.get((values.size() - 1) / 2);
	}
}
