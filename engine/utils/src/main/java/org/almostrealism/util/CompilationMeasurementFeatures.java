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

import io.almostrealism.compute.Process;
import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Scope;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.junit.Assert;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.function.ToLongFunction;
import java.util.function.UnaryOperator;

/**
 * Test support for measuring what compiling a workload costs and produces, so that a compilation
 * setting (a process optimization strategy, an expression setting) can be compared against the
 * default by measurement rather than by expectation.
 *
 * <p>A workload is a {@link Supplier} that builds its producer graph afresh, compiles it and
 * returns its output. {@link #measureCompilation} first evicts every compiled kernel, so the
 * workload compiles cold, and records every scope the compute context compiles while it runs.
 * {@link #verifyCompilationSettings} measures one workload under several settings in alternating
 * rounds, so that warming of the JVM favours none of them, and logs one {@code comparison=}
 * line per setting.</p>
 */
public interface CompilationMeasurementFeatures extends TestFeatures {

	/**
	 * Runs a workload with an empty instruction cache and reports what its compilation cost and
	 * produced.
	 *
	 * @param label    name of the workload and configuration, carried into the measurement
	 * @param workload builds, compiles and runs the workload, returning its output
	 * @return the measurement
	 */
	default CompilationMeasurement measureCompilation(String label, Supplier<PackedCollection> workload) {
		Hardware.getLocalHardware().getComputer().evictAllInstructions();
		return measureWarmCompilation(label, workload);
	}

	/**
	 * Measures the program a producer compiles to: compiles and runs it once with an empty
	 * instruction cache (see {@link #measureCompilation}), then runs the compiled evaluable
	 * {@code runs} more times on the fixed inputs the producer reads, and logs the measurement
	 * with the median time of one of those runs. This is how two entry points for the same request
	 * are compared by the size of the kernels they generate and the time they take.
	 *
	 * <p>The timed runs all write to one destination allocated here, so a run's time does not
	 * include allocating its output, and the only memory released is that destination. What an
	 * evaluation returns is never released: a producer that presents an existing collection, such
	 * as {@code cp(x)} or a reshape of it, returns memory its caller owns.</p>
	 *
	 * <p>Evaluating into a destination can take another path than evaluating without one (it
	 * bypasses a short-circuit, for example), and the time would then describe a program other
	 * than the one whose kernels were recorded. The timed runs must therefore compile nothing
	 * and leave exactly the first run's output in the destination; otherwise this fails.</p>
	 *
	 * @param label    name of the program, carried into the measurement
	 * @param producer the producer whose program is measured; it is optimized before compiling
	 * @param runs     how many timed runs follow the first, at least one
	 * @return the measurement of the first run, whose output is the producer's value
	 * @throws IllegalArgumentException if {@code runs} is less than one
	 * @throws AssertionError if the timed runs are not runs of the program that was measured
	 */
	default CompilationMeasurement measureProgram(String label, Producer<PackedCollection> producer, int runs) {
		if (runs < 1) {
			throw new IllegalArgumentException("runs must be at least one, but was " + runs);
		}

		AtomicReference<Evaluable<? extends PackedCollection>> compiled = new AtomicReference<>();
		CompilationMeasurement measurement = measureCompilation(label, () -> {
			compiled.set(Process.optimized(producer).get());
			return compiled.get().evaluate();
		});

		List<Long> nanos = new ArrayList<>(runs);
		try (PackedCollection destination = new PackedCollection(measurement.getOutput().getShape())) {
			CompilationMeasurement timed = measureWarmCompilation(label + "/timed", () -> {
				Evaluable<? extends PackedCollection> program = compiled.get().into(destination);
				for (int i = 0; i < runs; i++) {
					long start = System.nanoTime();
					program.evaluate();
					nanos.add(System.nanoTime() - start);
				}
				return destination;
			});

			Assert.assertEquals("Timed runs of " + label + " compiled another program", 0, timed.getKernels());
			Assert.assertArrayEquals("Timed runs of " + label + " gave another output",
					measurement.getOutput().toArray(), destination.toArray(), 0.0);
		}

		log(measurement.summary() + " medianRunMicros="
				+ String.format("%.1f", CompilationMeasurement.median(nanos, Long::longValue) / 1e3));
		return measurement;
	}

	/**
	 * Runs a workload without clearing the instruction cache, so that the kernels it reports are
	 * only those the cache could not supply. Measured after {@link #measureCompilation} on the same
	 * workload, the number of kernels reported here shows how many of the first run's kernels
	 * the cache failed to reuse.
	 *
	 * @param label    name of the workload and configuration, carried into the measurement
	 * @param workload builds, compiles and runs the workload, returning its output
	 * @return the measurement
	 */
	default CompilationMeasurement measureWarmCompilation(String label, Supplier<PackedCollection> workload) {
		List<Scope<?>> scopes = Collections.synchronizedList(new ArrayList<>());
		List<String> sources = Collections.synchronizedList(new ArrayList<>());
		AtomicLong compileNanos = new AtomicLong();

		CompilationTimingListener listener = new CompilationTimingListener() {
			@Override
			public void recordCompilation(Scope<?> scope, String source, long nanos) {
				if (scope != null) scopes.add(scope);
				sources.add(source == null ? "" : source);
				compileNanos.addAndGet(nanos);
			}

			@Override
			public void recordCompilation(OperationMetadata metadata,
										  List<ArrayVariable<?>> arguments, String code, long nanos) {
				sources.add(code == null ? "" : code);
				compileNanos.addAndGet(nanos);
			}
		};

		long start = System.nanoTime();
		PackedCollection output = AbstractComputeContext.observeCompilations(listener, workload);
		long wall = System.nanoTime() - start;
		return new CompilationMeasurement(label, wall, compileNanos.get(),
				new ArrayList<>(scopes), new ArrayList<>(sources), output);
	}

	/**
	 * Runs a workload like {@link #measureCompilation}, and also measures what it leaves on the
	 * heap (see {@link CompilationMeasurement#setMemory}). Before the build the instruction cache
	 * is emptied and a {@link HeapHistogram} of the live heap is taken, so that what an earlier
	 * build left behind does not count against this one. The build runs inside a
	 * {@link HeapHighWaterMark} period. A second histogram is taken after the build, while the
	 * cache still holds its kernels and once the measurement's own references to the compiled
	 * scopes are gone; a third once the cache has been emptied again. Each histogram runs a full
	 * collection, so all three count only reachable objects. The workload's output is reachable
	 * in the second and third: it is a collection, not an expression.
	 *
	 * <p>The cache is left empty, so a {@link #measureWarmCompilation} that follows does not see
	 * the kernels of this build.</p>
	 *
	 * @param label    name of the workload and configuration, carried into the measurement
	 * @param workload builds, compiles and runs the workload, returning its output
	 * @return the measurement, with its memory figures
	 */
	default CompilationMeasurement measureCompilationMemory(String label, Supplier<PackedCollection> workload) {
		Hardware.getLocalHardware().getComputer().evictAllInstructions();
		HeapHistogram before = HeapHistogram.capture();

		CompilationMeasurement measurement;
		HeapHighWaterMark peak = new HeapHighWaterMark();
		try {
			measurement = measureWarmCompilation(label, workload);
		} finally {
			peak.close();
		}

		HeapHistogram after = HeapHistogram.capture();
		Hardware.getLocalHardware().getComputer().evictAllInstructions();
		HeapHistogram evicted = HeapHistogram.capture();
		measurement.setMemory(before, after, evicted, peak);
		return measurement;
	}

	/**
	 * The settings measured. Only the default remains: the two candidate settings this harness
	 * was written to decide, expression leaf interning and the expansion-width isolation strategy,
	 * were both removed on its measurements. A new candidate is added here as a further entry,
	 * a wrapper that applies the setting around a run and restores the previous state afterwards.
	 *
	 * @return each setting by name, as a wrapper that runs a workload under it, the default first
	 */
	default Map<String, UnaryOperator<Supplier<PackedCollection>>> compilationSettings() {
		Map<String, UnaryOperator<Supplier<PackedCollection>>> settings = new LinkedHashMap<>();
		settings.put("default", run -> run);
		return settings;
	}

	/**
	 * Measures one workload under each of several compilation settings and logs, per setting, the
	 * median wall and native compile time, the kernel count and size, how many distinct kernel
	 * signature fingerprints the rounds produced, how far the output departs from the first
	 * setting's output, and how many kernels a second build of the workload had to compile
	 * despite the instruction cache holding the kernels of a first build under the same setting.
	 * Fails if any setting changes the output: a compilation setting must not change what a
	 * workload computes.
	 *
	 * <p>Every setting is first run once and discarded, to load classes and warm the JIT; the
	 * measured rounds then visit the settings in turn, so a slow drift in JVM state affects all
	 * of them alike.</p>
	 *
	 * @param workload name of the workload
	 * @param run      builds, compiles and runs the workload, returning its output
	 * @param settings each setting by name, as a wrapper that runs a workload under it; the first
	 *                 is the baseline the outputs of the others are compared with
	 * @param rounds   number of measured rounds
	 * @return the measured rounds of each setting, by setting name
	 */
	default Map<String, List<CompilationMeasurement>> verifyCompilationSettings(
			String workload, Supplier<PackedCollection> run,
			Map<String, UnaryOperator<Supplier<PackedCollection>>> settings, int rounds) {
		Map<String, List<CompilationMeasurement>> results = new LinkedHashMap<>();
		settings.forEach((name, setting) -> {
			measureCompilation(workload + "/" + name + "/warmup", setting.apply(run));
			results.put(name, new ArrayList<>());
		});

		for (int r = 0; r < rounds; r++) {
			for (Map.Entry<String, UnaryOperator<Supplier<PackedCollection>>> s : settings.entrySet()) {
				CompilationMeasurement m = measureCompilationMemory(
						workload + "/" + s.getKey() + "/round" + r, s.getValue().apply(run));
				log(m.summary());
				results.get(s.getKey()).add(m);
			}
		}

		PackedCollection baseline = results.values().iterator().next().get(0).getOutput();
		settings.forEach((name, setting) -> {
			List<CompilationMeasurement> measured = results.get(name);
			CompilationMeasurement first = measured.get(0);
			measureCompilation(workload + "/" + name + "/cold", setting.apply(run));
			CompilationMeasurement warm = measureWarmCompilation(
					workload + "/" + name + "/warm", setting.apply(run));
			long fingerprints = measured.stream()
					.map(CompilationMeasurement::getFingerprint).distinct().count();
			double difference = compare(baseline, first.getOutput());

			log("comparison=" + workload + "/" + name
					+ " medianWallMs=" + String.format("%.1f", CompilationMeasurement.median(measured, CompilationMeasurement::getWallNanos) / 1e6)
					+ " medianCompileMs=" + String.format("%.1f", CompilationMeasurement.median(measured, CompilationMeasurement::getCompileNanos) / 1e6)
					+ " kernels=" + first.getKernels()
					+ " sourceChars=" + first.getSourceChars()
					+ " maxSourceChars=" + first.getMaxSourceChars()
					+ " treeNodes=" + first.getTreeNodes()
					+ " distinctExpressions=" + first.getDistinctExpressions()
					+ range(measured, "retainedExpressions", CompilationMeasurement::getRetainedExpressions)
					+ range(measured, "retainedExpressionBytes", CompilationMeasurement::getRetainedExpressionBytes)
					+ range(measured, "retainedBytes", CompilationMeasurement::getRetainedBytes)
					+ range(measured, "evictedExpressionBytes", CompilationMeasurement::getEvictedExpressionBytes)
					+ range(measured, "evictedBytes", CompilationMeasurement::getEvictedBytes)
					+ range(measured, "peakUsedBytes", CompilationMeasurement::getPeakUsedBytes)
					+ range(measured, "peakLiveBytes", CompilationMeasurement::getPeakLiveBytes)
					+ " fingerprint=" + first.getFingerprint()
					+ " distinctFingerprints=" + fingerprints
					+ " warmRecompiles=" + warm.getKernels()
					+ " meanAbsDiffVsBaseline=" + difference);
			Assert.assertTrue("Setting " + name + " changed the output of " + workload
					+ " (mean absolute difference " + difference + ")", difference <= 1e-5);
		});

		return results;
	}

	/**
	 * Formats one quantity over several measurements as its median and its range, for example
	 * {@code " retainedBytes=1200[1100..1300]"}.
	 *
	 * @param measurements the measurements
	 * @param name         the field name
	 * @param quantity     the quantity to take from each
	 * @return the field, preceded by a space
	 */
	default String range(List<CompilationMeasurement> measurements, String name,
						 ToLongFunction<CompilationMeasurement> quantity) {
		LongSummaryStatistics stats = measurements.stream().mapToLong(quantity).summaryStatistics();
		return " " + name + "=" + CompilationMeasurement.median(measurements, quantity)
				+ "[" + stats.getMin() + ".." + stats.getMax() + "]";
	}
}
