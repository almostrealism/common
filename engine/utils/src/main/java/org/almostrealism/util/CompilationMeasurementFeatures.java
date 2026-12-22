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

import io.almostrealism.compute.CascadingOptimizationStrategy;
import io.almostrealism.compute.ExpansionWidthTargetOptimization;
import io.almostrealism.compute.ProcessContextBase;
import io.almostrealism.compute.ProcessOptimizationStrategy;
import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Scope;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.junit.Assert;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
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

		CompilationTimingListener previous = AbstractComputeContext.compilationTimingListener;
		AbstractComputeContext.compilationTimingListener = new CompilationTimingListener() {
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
		PackedCollection output;

		try {
			output = workload.get();
		} finally {
			AbstractComputeContext.compilationTimingListener = previous;
		}

		long wall = System.nanoTime() - start;
		return new CompilationMeasurement(label, wall, compileNanos.get(),
				new ArrayList<>(scopes), new ArrayList<>(sources), output);
	}

	/**
	 * Runs an action with a different default {@link ProcessOptimizationStrategy}, restoring the
	 * previous default afterwards. The replacement is derived from the previous default, so a
	 * strategy can be measured in front of the cascade that is currently configured.
	 *
	 * @param strategy derives the strategy to use from the current default
	 * @param action   the action to run under that strategy
	 * @param <T>      the result type of the action
	 * @return the result of the action
	 */
	default <T> T withOptimizationStrategy(Function<ProcessOptimizationStrategy, ProcessOptimizationStrategy> strategy,
										   Supplier<T> action) {
		ProcessOptimizationStrategy previous = ProcessContextBase.getDefaultOptimizationStrategy();
		ProcessContextBase.setDefaultOptimizationStrategy(strategy.apply(previous));

		try {
			return action.get();
		} finally {
			ProcessContextBase.setDefaultOptimizationStrategy(previous);
		}
	}

	/**
	 * The settings measured: the default and the expansion-width strategy in
	 * front of the default cascade, both as it ships (width threshold 32, depth limit 12) and
	 * with no depth limit at width thresholds of 4, 32 and 256.
	 *
	 * @return each setting by name, as a wrapper that runs a workload under it, the default first
	 */
	default Map<String, UnaryOperator<Supplier<PackedCollection>>> compilationSettings() {
		Map<String, UnaryOperator<Supplier<PackedCollection>>> settings = new LinkedHashMap<>();
		settings.put("default", run -> run);

		long[][] calibrations = { { 32, 12 }, { 4, 0 }, { 32, 0 }, { 256, 0 } };
		for (long[] calibration : calibrations) {
			long threshold = calibration[0];
			int depthLimit = (int) calibration[1];
			settings.put("expansionWidth" + threshold + "depth" + depthLimit, run -> () -> {
				ExpansionWidthTargetOptimization strategy = new ExpansionWidthTargetOptimization(depthLimit);
				long previous = ExpansionWidthTargetOptimization.EXPANSION_THRESHOLD;
				boolean previousDiagnostics = ExpansionWidthTargetOptimization.enableDiagnostics;
				String previousFile = ExpansionWidthTargetOptimization.diagnosticsFile;
				Path diagnostics = null;
				ExpansionWidthTargetOptimization.EXPANSION_THRESHOLD = threshold;
				ExpansionWidthTargetOptimization.enableDiagnostics = true;
				try {
					diagnostics = Files.createTempFile("expansion-width", ".log");
					ExpansionWidthTargetOptimization.diagnosticsFile = diagnostics.toString();
					PackedCollection result = withOptimizationStrategy(cascade ->
							new CascadingOptimizationStrategy(strategy, cascade), run);
					log("expansionWidthDiagnostics " + strategy.diagnosticsSummary(Files.readAllLines(diagnostics)));
					return result;
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				} finally {
					ExpansionWidthTargetOptimization.EXPANSION_THRESHOLD = previous;
					ExpansionWidthTargetOptimization.enableDiagnostics = previousDiagnostics;
					ExpansionWidthTargetOptimization.diagnosticsFile = previousFile;
					if (diagnostics != null) diagnostics.toFile().delete();
				}
			});
		}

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
				CompilationMeasurement m = measureCompilation(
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
					+ " fingerprint=" + first.getFingerprint()
					+ " distinctFingerprints=" + fingerprints
					+ " warmRecompiles=" + warm.getKernels()
					+ " meanAbsDiffVsBaseline=" + difference);
			Assert.assertTrue("Setting " + name + " changed the output of " + workload
					+ " (mean absolute difference " + difference + ")", difference <= 1e-5);
		});

		return results;
	}
}
