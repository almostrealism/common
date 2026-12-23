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

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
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
 * <p>Two counts describe the expression trees of the compiled scopes. {@link #getTreeNodes()}
 * walks every tree and counts a node at every position it occupies, so a node shared by several
 * parents is counted once per parent and sharing cannot show in it.
 * {@link #getDistinctExpressions()} counts the distinct expression objects, by identity, across
 * every compiled scope of the build: a shared node is counted once.</p>
 *
 * <p>When the measurement was taken with
 * {@link CompilationMeasurementFeatures#measureCompilationMemory}, it also carries what the build
 * left on the heap, from {@link HeapHistogram class histograms} taken before the build, after it,
 * and after the instruction cache was emptied, and the heap {@link HeapHighWaterMark high-water
 * marks} of the build itself (see {@link #isMemoryMeasured()}).</p>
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
	/** Distinct expression objects, by identity, across every expression tree of every compiled scope. */
	private final long distinctExpressions;
	/** Digest of the sorted signatures of the compiled scopes. */
	private final String fingerprint;
	/** Output of the workload. */
	private final PackedCollection output;

	/** Whether the memory figures below were measured. */
	private boolean memoryMeasured;
	/** Reachable expression objects after the build, less those reachable before it. */
	private long retainedExpressions;
	/** Shallow bytes of the reachable expression objects after the build, less those before it. */
	private long retainedExpressionBytes;
	/** Shallow bytes of every reachable object after the build, less those before it. */
	private long retainedBytes;
	/** Reachable expression objects once the instruction cache was emptied, less those before the build. */
	private long evictedExpressions;
	/** Shallow bytes of those expression objects. */
	private long evictedExpressionBytes;
	/** Shallow bytes of every reachable object once the instruction cache was emptied, less those before the build. */
	private long evictedBytes;
	/** Sum of the peak usage of the heap pools during the build. */
	private long peakUsedBytes;
	/** Largest heap occupancy a collection left during the build. */
	private long peakLiveBytes;
	/** Garbage collections during the build. */
	private long collections;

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
		this.distinctExpressions = countDistinct(roots);
	}

	/**
	 * Counts the distinct expression objects, by identity, reachable from the given roots.
	 *
	 * @param roots the expression roots
	 * @return the number of distinct objects
	 */
	private static long countDistinct(List<Expression<?>> roots) {
		Set<Expression<?>> seen = Collections.newSetFromMap(new IdentityHashMap<>());
		Deque<Expression<?>> pending = new ArrayDeque<>(roots);

		while (!pending.isEmpty()) {
			Expression<?> e = pending.pop();
			if (e == null || !seen.add(e)) continue;
			pending.addAll(e.getChildren());
		}

		return seen.size();
	}

	/**
	 * Records what the build left on the heap and its heap high-water marks.
	 *
	 * @param before  the live heap before the build
	 * @param after   the live heap after the build, with the compiled kernels still cached
	 * @param evicted the live heap after the instruction cache was emptied
	 * @param peak    the high-water marks of the build
	 */
	public void setMemory(HeapHistogram before, HeapHistogram after, HeapHistogram evicted,
						  HeapHighWaterMark peak) {
		this.memoryMeasured = true;
		this.retainedExpressions = after.getExpressionInstances() - before.getExpressionInstances();
		this.retainedExpressionBytes = after.getExpressionBytes() - before.getExpressionBytes();
		this.retainedBytes = after.getTotalBytes() - before.getTotalBytes();
		this.evictedExpressions = evicted.getExpressionInstances() - before.getExpressionInstances();
		this.evictedExpressionBytes = evicted.getExpressionBytes() - before.getExpressionBytes();
		this.evictedBytes = evicted.getTotalBytes() - before.getTotalBytes();
		this.peakUsedBytes = peak.getPeakUsedBytes();
		this.peakLiveBytes = peak.getPeakLiveBytes();
		this.collections = peak.getCollections();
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
	 * Returns the number of distinct expression objects, by identity, across every expression
	 * tree of every compiled scope.
	 *
	 * @return the distinct expression objects
	 */
	public long getDistinctExpressions() { return distinctExpressions; }

	/**
	 * Returns whether the memory figures of this measurement were measured; when they were not,
	 * every one of them is zero.
	 *
	 * @return {@code true} if the memory figures were measured
	 */
	public boolean isMemoryMeasured() { return memoryMeasured; }

	/**
	 * Returns the number of expression objects reachable after the build, with its kernels in the
	 * instruction cache, less the number reachable before it.
	 *
	 * @return the retained expression objects
	 */
	public long getRetainedExpressions() { return retainedExpressions; }

	/**
	 * Returns the shallow bytes of the expression objects counted by {@link #getRetainedExpressions()}.
	 *
	 * @return bytes
	 */
	public long getRetainedExpressionBytes() { return retainedExpressionBytes; }

	/**
	 * Returns the shallow bytes of every object reachable after the build less those reachable
	 * before it.
	 *
	 * @return bytes
	 */
	public long getRetainedBytes() { return retainedBytes; }

	/**
	 * Returns the number of expression objects still reachable once the instruction cache was
	 * emptied after the build, less the number reachable before it.
	 *
	 * @return the expression objects that outlive the cache
	 */
	public long getEvictedExpressions() { return evictedExpressions; }

	/**
	 * Returns the shallow bytes of the expression objects counted by {@link #getEvictedExpressions()}.
	 *
	 * @return bytes
	 */
	public long getEvictedExpressionBytes() { return evictedExpressionBytes; }

	/**
	 * Returns the shallow bytes of every object still reachable once the instruction cache was
	 * emptied after the build, less those reachable before it.
	 *
	 * @return bytes
	 */
	public long getEvictedBytes() { return evictedBytes; }

	/**
	 * Returns the sum of the peak usage of the heap pools during the build (see
	 * {@link HeapHighWaterMark#getPeakUsedBytes()}).
	 *
	 * @return bytes
	 */
	public long getPeakUsedBytes() { return peakUsedBytes; }

	/**
	 * Returns the largest heap occupancy a collection left during the build, or zero if none ran
	 * (see {@link HeapHighWaterMark#getPeakLiveBytes()}).
	 *
	 * @return bytes
	 */
	public long getPeakLiveBytes() { return peakLiveBytes; }

	/**
	 * Returns the number of garbage collections during the build.
	 *
	 * @return the count
	 */
	public long getCollections() { return collections; }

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
				+ " distinctExpressions=" + distinctExpressions
				+ " fingerprint=" + fingerprint
				+ (memoryMeasured ? memorySummary() : "");
	}

	/**
	 * The memory figures of this measurement, with stable {@code name=value} fields.
	 *
	 * @return the fields, each preceded by a space
	 */
	public String memorySummary() {
		return " retainedExpressions=" + retainedExpressions
				+ " retainedExpressionBytes=" + retainedExpressionBytes
				+ " retainedBytes=" + retainedBytes
				+ " evictedExpressions=" + evictedExpressions
				+ " evictedExpressionBytes=" + evictedExpressionBytes
				+ " evictedBytes=" + evictedBytes
				+ " peakUsedBytes=" + peakUsedBytes
				+ " peakLiveBytes=" + peakLiveBytes
				+ " collections=" + collections;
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
