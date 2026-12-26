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

package org.almostrealism.hardware.test;

import io.almostrealism.code.Precision;
import io.almostrealism.compute.ComputeRequirement;
import io.almostrealism.profile.CompilationTimingListener;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Producer;
import io.almostrealism.scope.ArrayVariable;
import io.almostrealism.scope.Scope;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.Hardware;
import org.almostrealism.hardware.ctx.AbstractComputeContext;
import org.almostrealism.hardware.jvm.JavaComputeContext;
import org.almostrealism.hardware.jvm.UnsupportedConstructException;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Callable;

/**
 * A differential harness: it runs the same computation on the Java backend and on the backend
 * the framework selects by default, compares the results element by element, and records the
 * outcome of every comparison so that a set of computations can be summarized by outcome and,
 * for those the Java backend cannot yet run, by the construct it reported.
 *
 * <p>The computation is supplied as a {@link Callable} that builds its inputs and its producer
 * from scratch, so that each backend evaluates it with memory of its own. A comparison only
 * counts as a match if the Java backend actually received a kernel: a computation the framework
 * resolves without any kernel is recorded separately.</p>
 *
 * <p>Neither result is presumed correct. A difference reports the first differing element with
 * both values, from which the correct value is then worked out by hand.</p>
 */
public class BackendComparison {
	/** The outcome of one comparison. */
	public enum Outcome {
		/** Both backends produced the same values, and the Java backend ran a kernel. */
		MATCH,
		/** The backends produced different values. */
		DIFFER,
		/** The Java backend rejected a construct it does not execute yet. */
		UNSUPPORTED,
		/** Both backends agreed, but no kernel was delivered to the Java backend. */
		NO_KERNEL,
		/** Either backend failed for a reason other than an unsupported construct. */
		ERROR
	}

	/** The recorded comparisons, in order. */
	private final List<Comparison> comparisons = new ArrayList<>();

	/**
	 * Compares a computation on the Java backend and on the default backend, and records the
	 * outcome.
	 *
	 * @param name        the name of the comparison, which says where the computation comes from
	 * @param computation builds the inputs and the producer of the computation
	 * @return the outcome
	 */
	public Comparison compare(String name, Callable<Producer<PackedCollection>> computation) {
		Comparison comparison = run(name, computation);
		comparisons.add(comparison);
		return comparison;
	}

	/**
	 * Returns the comparisons recorded so far.
	 *
	 * @return the comparisons, in order
	 */
	public List<Comparison> getComparisons() { return comparisons; }

	/**
	 * Returns the number of recorded comparisons with an outcome.
	 *
	 * @param outcome the outcome
	 * @return the count
	 */
	public long count(Outcome outcome) {
		return comparisons.stream().filter(c -> c.getOutcome() == outcome).count();
	}

	/**
	 * Returns, for each construct the Java backend reported as unsupported, the comparisons
	 * that reported it.
	 *
	 * @return the comparison names, by construct
	 */
	public Map<String, List<String>> unsupportedByFeature() {
		Map<String, List<String>> features = new TreeMap<>();
		for (Comparison c : comparisons) {
			if (c.getOutcome() == Outcome.UNSUPPORTED) {
				features.computeIfAbsent(c.getDetail(), k -> new ArrayList<>()).add(c.getName());
			}
		}

		return features;
	}

	/**
	 * Describes the recorded comparisons: the count of each outcome, the unsupported constructs
	 * by feature, and the detail of every difference and error.
	 *
	 * @return the summary
	 */
	public String summary() {
		StringBuilder out = new StringBuilder();
		out.append(comparisons.size()).append(" comparisons:");
		for (Outcome outcome : Outcome.values()) {
			out.append(' ').append(outcome).append('=').append(count(outcome));
		}

		out.append('\n');
		unsupportedByFeature().forEach((feature, names) ->
				out.append("unsupported ").append(feature).append(": ").append(names).append('\n'));

		for (Comparison c : comparisons) {
			if (c.getOutcome() == Outcome.DIFFER || c.getOutcome() == Outcome.ERROR) {
				out.append(c).append('\n');
			}
		}

		return out.toString();
	}

	/**
	 * Runs one comparison.
	 *
	 * @param name        the name of the comparison
	 * @param computation builds the inputs and the producer of the computation
	 * @return the comparison
	 */
	protected Comparison run(String name, Callable<Producer<PackedCollection>> computation) {
		Hardware hardware = Hardware.getLocalHardware();

		double[] reference;
		try {
			reference = computation.call().evaluate().toArray();
		} catch (Exception | Error e) {
			return new Comparison(name, Outcome.ERROR, "default backend failed: " + e);
		}

		List<Scope<?>> delivered = new ArrayList<>();
		double[] java;
		Precision precision = hardware.getDataContext().getPrecision();
		try {
			java = java(() -> computation.call().evaluate().toArray(), delivered);
		} catch (Exception | Error e) {
			UnsupportedConstructException unsupported = unsupportedCause(e);
			if (unsupported != null) {
				return new Comparison(name, Outcome.UNSUPPORTED, unsupported.getConstruct());
			}

			return new Comparison(name, Outcome.ERROR, "Java backend failed: " + e);
		}

		String difference = firstDifference(java, reference, precision);
		if (difference != null) {
			return new Comparison(name, Outcome.DIFFER, difference);
		} else if (delivered.isEmpty()) {
			return new Comparison(name, Outcome.NO_KERNEL, reference.length + " elements");
		}

		return new Comparison(name, Outcome.MATCH, reference.length + " elements, " + delivered.size() + " kernels");
	}

	/**
	 * Runs a computation in an isolated Java data and compute context, collecting every scope
	 * delivered to the Java backend while it runs.
	 *
	 * @param computation the computation, returning its result
	 * @param delivered   receives the scopes delivered to the Java backend
	 * @return the result
	 * @throws Exception if the computation fails
	 */
	public double[] java(Callable<double[]> computation, List<Scope<?>> delivered) throws Exception {
		Hardware hardware = Hardware.getLocalHardware();
		CompilationTimingListener previous = AbstractComputeContext.compilationTimingListener;
		AbstractComputeContext.compilationTimingListener = new CompilationTimingListener() {
			@Override
			public void recordCompilation(Scope<?> scope, String source, long nanos) {
				if (source.startsWith(JavaComputeContext.DESCRIPTION)) {
					synchronized (delivered) {
						delivered.add(scope);
					}
				}

				if (previous != null) previous.recordCompilation(scope, source, nanos);
			}

			@Override
			public void recordCompilation(OperationMetadata metadata, List<ArrayVariable<?>> arguments,
										  String code, long nanos) {
				if (previous != null) previous.recordCompilation(metadata, arguments, code, nanos);
			}
		};

		try {
			return hardware.dataContext(() -> hardware.computeContext(computation, ComputeRequirement.JAVA),
					ComputeRequirement.JAVA);
		} finally {
			AbstractComputeContext.compilationTimingListener = previous;
		}
	}

	/**
	 * Returns the first difference between two results beyond the rounding error of the
	 * precision, or null if there is none. Two NaN values are equal.
	 *
	 * @param java      the result of the Java backend
	 * @param reference the result of the default backend
	 * @param precision the precision both computed at
	 * @return a description of the first difference, or null
	 */
	protected String firstDifference(double[] java, double[] reference, Precision precision) {
		if (java.length != reference.length) {
			return "length: java=" + java.length + ", default=" + reference.length;
		}

		double tolerance = precision == Precision.FP64 ? 1e-9 : 1e-4;
		for (int i = 0; i < java.length; i++) {
			if (Double.isNaN(java[i]) && Double.isNaN(reference[i])) continue;

			double scale = Math.max(1.0, Math.max(Math.abs(java[i]), Math.abs(reference[i])));
			if (!(Math.abs(java[i] - reference[i]) <= tolerance * scale)) {
				return "element " + i + ": java=" + java[i] + ", default=" + reference[i];
			}
		}

		return null;
	}

	/**
	 * Returns the {@link UnsupportedConstructException} that caused a failure, if any.
	 *
	 * @param failure the failure
	 * @return the unsupported construct, or null
	 */
	protected UnsupportedConstructException unsupportedCause(Throwable failure) {
		for (Throwable t = failure; t != null; t = t.getCause()) {
			if (t instanceof UnsupportedConstructException) return (UnsupportedConstructException) t;
			if (t.getCause() == t) break;
		}

		return null;
	}

	/** The outcome of comparing one computation. */
	public static class Comparison {
		/** The name of the comparison. */
		private final String name;

		/** The outcome. */
		private final Outcome outcome;

		/** The detail: the difference, the unsupported construct, or the failure. */
		private final String detail;

		/**
		 * Creates a comparison.
		 *
		 * @param name    the name of the comparison
		 * @param outcome the outcome
		 * @param detail  the detail of the outcome
		 */
		public Comparison(String name, Outcome outcome, String detail) {
			this.name = name;
			this.outcome = outcome;
			this.detail = detail;
		}

		/**
		 * Returns the name of the comparison.
		 *
		 * @return the name
		 */
		public String getName() { return name; }

		/**
		 * Returns the outcome.
		 *
		 * @return the outcome
		 */
		public Outcome getOutcome() { return outcome; }

		/**
		 * Returns the detail of the outcome.
		 *
		 * @return the detail
		 */
		public String getDetail() { return detail; }

		@Override
		public String toString() { return outcome + " " + name + ": " + detail; }
	}
}
