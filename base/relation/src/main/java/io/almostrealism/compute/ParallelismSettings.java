/*
 * Copyright 2024 Michael Murray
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

package io.almostrealism.compute;

import java.util.stream.DoubleStream;
import java.util.stream.Stream;

/**
 * Provides scoring functions for evaluating process parallelism and memory trade-offs.
 *
 * <p>{@code ParallelismSettings} contains utility methods used by optimization strategies
 * to evaluate whether isolating a process would be beneficial. The scoring functions
 * balance the value of parallelism against the cost of memory usage.</p>
 *
 * <h2>Scoring Model</h2>
 * <p>The scoring model uses two components:</p>
 * <ul>
 *   <li><b>Parallelism Value</b> - A logarithmic function that values higher parallelism
 *       with diminishing returns. Doubling parallelism adds a constant value increment.</li>
 *   <li><b>Memory Cost</b> - A super-linear function that penalizes large memory footprints
 *       increasingly as they grow, reflecting cache pressure and memory bandwidth limits.</li>
 * </ul>
 *
 * <p>The overall score is {@code parallelismValue - memoryCost}, where higher scores
 * indicate more favorable configurations. Processes with high parallelism and low memory
 * usage score well; those with low parallelism or high memory usage score poorly.</p>
 *
 * <h2>Usage in Optimization</h2>
 * <p>Optimization strategies like {@link ParallelismTargetOptimization} use these scores
 * to compare the current process configuration against alternative configurations (such
 * as isolating children). If isolation would result in worse scores, it may be skipped.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Calculate score for a single process
 * long parallelism = process.getParallelism();
 * long outputSize = process.getOutputSize();
 * double score = ParallelismSettings.score(parallelism, outputSize);
 *
 * // Calculate scores for multiple processes
 * DoubleStream scores = ParallelismSettings.scores(children.stream());
 * double maxScore = scores.max().orElse(0);
 * }</pre>
 *
 * @see ParallelismTargetOptimization
 * @see ParallelProcess
 * @see Process#getOutputSize()
 *
 * @author Michael Murray
 */
public class ParallelismSettings {
	/**
	 * Upper bound on the total work, in element operations, of a fused kernel for which
	 * fusion is favored over isolation (1048576 = 2^20).
	 *
	 * <p>Isolating a process into its own kernel costs a separate dispatch and an
	 * intermediate allocation, which on every accelerator backend is worth more than about
	 * a million arithmetic operations. When the work of keeping a process fused with its
	 * consumer stays below this bound, the redundant arithmetic that fusion may introduce is
	 * cheaper than the extra kernel, so the optimizer keeps the process inline. Above it, the
	 * existing parallelism and reduction rules decide.</p>
	 *
	 * <p>The bound decides the kernel structure, and a fused reduction rounds differently
	 * from an isolated one, so it is set high enough that a small per-item graph and the
	 * batched form of the same graph over a few hundred items (for example a 40-element
	 * reduction broadcast over 300 frames of 40 bins, 480,000 operations) are both fused
	 * and agree.</p>
	 *
	 * @see #isFusionFavored(long, long)
	 */
	public static long fusionWorkLimit = 1L << 20;

	/**
	 * Upper bound on the work performed serially by one thread of a fused kernel for
	 * which fusion is favored over isolation (256 = 2^8).
	 *
	 * <p>Fusing a reduction into its consumer turns each thread of the consumer into a loop
	 * over the reduced elements. This bound keeps that loop short, so that a graph with a
	 * small total but little parallelism (for example a sum of a few thousand elements to a
	 * single value) is not executed by one thread.</p>
	 *
	 * @see #isFusionFavored(long, long)
	 */
	public static long fusionSerialWorkLimit = 1L << 8;

	/**
	 * The largest aggregation count for which a parent's children are isolated as they were
	 * before the small-work fusion rule existed, decided by the parallelism scores (16).
	 *
	 * <p>A reduction over at most this many elements is embedded in its consumer regardless
	 * of its size, so the kernel boundaries around it are already the ones the scores pick,
	 * and graphs built from many such reductions (small matrix products, pooling windows)
	 * depend on those boundaries. The fusion rule of {@link ParallelismTargetOptimization}
	 * therefore applies only to an aggregation over more elements than this, which is a
	 * reduction that would otherwise be placed in a kernel of its own and whose input is
	 * kept with it when the reduction itself is kept fused.</p>
	 *
	 * @see #isFusionFavored(long, long)
	 */
	public static int fusionMinAggregationCount = 16;

	/**
	 * Determines whether a fused kernel is small enough that keeping its parts together is
	 * cheaper than isolating any of them into a kernel of its own.
	 *
	 * <p>The fused kernel is described by the number of threads it runs and the work each of
	 * those threads performs serially. Fusion is favored when the serial work is at most
	 * {@link #fusionSerialWorkLimit} and the total, {@code parallelism * serialWork}, is at
	 * most {@link #fusionWorkLimit}. Both limits are deliberately small: they only keep tiny
	 * graphs, such as a reduction over a few dozen elements for each of a few thousand
	 * outputs, in one kernel, and never change the decision for a graph whose work is large
	 * enough that a separate kernel pays for itself.</p>
	 *
	 * @param parallelism the number of threads of the fused kernel
	 * @param serialWork  the number of element operations each thread performs serially
	 * @return {@code true} if fusion is favored over isolation
	 */
	public static boolean isFusionFavored(long parallelism, long serialWork) {
		if (parallelism <= 0 || serialWork <= 0) return false;
		if (serialWork > fusionSerialWorkLimit) return false;
		return parallelism <= fusionWorkLimit / serialWork;
	}

	/**
	 * Calculates the value of a given parallelism count.
	 *
	 * <p>The function uses a logarithmic scale where each doubling of parallelism
	 * adds approximately 4096 to the value. This reflects the diminishing returns
	 * of increasing parallelism - going from 2 to 4 threads is as valuable as
	 * going from 1024 to 2048.</p>
	 *
	 * <p>Formula: {@code 1 + 4096 * log2(count)}</p>
	 *
	 * @param count the parallelism count (number of parallel work items)
	 * @return the computed value representing the benefit of this parallelism level
	 */
	public static double parallelismValue(long count) {
		return 1 + (4096 * Math.log(count) / Math.log(2));
	}

	/**
	 * Calculates the memory cost for a given output size.
	 *
	 * <p>The function uses a super-linear scale where larger memory footprints
	 * are penalized increasingly. The exponent of 1.5 means that doubling
	 * memory usage more than doubles the cost.</p>
	 *
	 * <p>This reflects real-world performance characteristics where larger
	 * memory footprints cause cache misses, increased memory bandwidth pressure,
	 * and potential memory allocation overhead.</p>
	 *
	 * <p>Formula: {@code size^1.5 / 4096}</p>
	 *
	 * @param size the output size (memory footprint) in elements
	 * @return the computed cost representing the performance penalty of this memory usage
	 */
	public static double memoryCost(long size) {
		return Math.pow(size, 1.5) / 4096;
	}

	/**
	 * Calculates the overall score for a process with given parallelism and memory usage.
	 *
	 * <p>The score is the parallelism value minus the memory cost. Higher scores
	 * indicate more favorable configurations:</p>
	 * <ul>
	 *   <li>Positive scores: Parallelism benefits outweigh memory costs</li>
	 *   <li>Near-zero scores: Parallelism and memory costs are balanced</li>
	 *   <li>Negative scores: Memory costs dominate, suggesting potential issues</li>
	 * </ul>
	 *
	 * @param parallelism the parallelism count
	 * @param size        the output size (memory footprint)
	 * @return the overall score for this configuration
	 */
	public static double score(long parallelism, long size) {
		return parallelismValue(parallelism) - memoryCost(size);
	}

	/**
	 * Calculates scores for a stream of processes.
	 *
	 * <p>This utility method extracts parallelism and output size from each
	 * process and computes their scores. It's commonly used to find the
	 * maximum or average score among child processes during optimization.</p>
	 *
	 * @param <T>       the type of elements in the stream
	 * @param processes a stream of processes (or objects that may be processes)
	 * @return a stream of scores for each input element
	 */
	public static <T> DoubleStream scores(Stream<T> processes) {
		return processes.mapToDouble(c -> score(ParallelProcess.parallelism(c), Process.outputSize(c)));
	}
}
