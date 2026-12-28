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

import javax.management.JMException;
import javax.management.ObjectName;
import java.lang.management.ManagementFactory;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The live objects of this JVM's heap, by class: the instance count and the shallow size in bytes
 * of every class with at least one reachable instance, as the HotSpot {@code GC.class_histogram}
 * diagnostic command reports them.
 *
 * <p>{@link #capture()} runs that command in this JVM. The command performs a full collection
 * first, so the histogram counts only objects that are still reachable: comparing two histograms
 * taken around an action shows what the action left retained, independently of when the
 * collector would otherwise have run. Sizes are shallow: an object's own header and fields, not
 * the objects it refers to. An array an object owns (such as the backing array of an immutable
 * list of children) is a separate row of an array class and is not attributed to the owner.</p>
 */
public class HeapHistogram {
	/** One row of the diagnostic command's output: rank, instances, bytes and class name. */
	private static final Pattern ROW = Pattern.compile("^\\s*\\d+:\\s+(\\d+)\\s+(\\d+)\\s+(\\S+)");

	/** Whether each class name seen in a histogram names a subclass of {@link Expression}. */
	private static final Map<String, Boolean> expressionClasses = new ConcurrentHashMap<>();

	/** Instance count by class name. */
	private final Map<String, Long> instances;

	/** Shallow bytes by class name. */
	private final Map<String, Long> bytes;

	/**
	 * Creates a histogram from per-class counts.
	 *
	 * @param instances instance count by class name
	 * @param bytes     shallow bytes by class name
	 */
	public HeapHistogram(Map<String, Long> instances, Map<String, Long> bytes) {
		this.instances = Collections.unmodifiableMap(instances);
		this.bytes = Collections.unmodifiableMap(bytes);
	}

	/**
	 * Returns the number of reachable instances of the classes whose names the filter accepts.
	 *
	 * @param className accepts the class names to count
	 * @return the instance count
	 */
	public long getInstances(Predicate<String> className) {
		return instances.entrySet().stream().filter(e -> className.test(e.getKey()))
				.mapToLong(Map.Entry::getValue).sum();
	}

	/**
	 * Returns the shallow bytes of the reachable instances of the classes whose names the filter
	 * accepts.
	 *
	 * @param className accepts the class names to count
	 * @return the shallow size in bytes
	 */
	public long getBytes(Predicate<String> className) {
		return bytes.entrySet().stream().filter(e -> className.test(e.getKey()))
				.mapToLong(Map.Entry::getValue).sum();
	}

	/**
	 * Returns the number of reachable {@link Expression} objects, of every subclass.
	 *
	 * @return the instance count
	 */
	public long getExpressionInstances() {
		return getInstances(HeapHistogram::isExpressionClass);
	}

	/**
	 * Returns the shallow bytes of the reachable {@link Expression} objects, of every subclass.
	 *
	 * @return the shallow size in bytes
	 */
	public long getExpressionBytes() {
		return getBytes(HeapHistogram::isExpressionClass);
	}

	/**
	 * Returns the shallow bytes of every reachable object.
	 *
	 * @return the shallow size in bytes
	 */
	public long getTotalBytes() {
		return getBytes(name -> true);
	}

	/**
	 * Takes a histogram of this JVM's live heap. A full collection runs first.
	 *
	 * @return the histogram
	 * @throws IllegalStateException if the JVM does not provide the diagnostic command
	 */
	public static HeapHistogram capture() {
		String output;

		try {
			output = (String) ManagementFactory.getPlatformMBeanServer().invoke(
					new ObjectName("com.sun.management:type=DiagnosticCommand"),
					"gcClassHistogram", new Object[] { new String[0] },
					new String[] { String[].class.getName() });
		} catch (JMException e) {
			throw new IllegalStateException("GC.class_histogram is not available in this JVM", e);
		}

		return parse(output);
	}

	/**
	 * Reads the output of the {@code GC.class_histogram} diagnostic command. Lines that are not
	 * class rows (the header and the total) are ignored.
	 *
	 * @param output the command output
	 * @return the histogram
	 */
	public static HeapHistogram parse(String output) {
		Map<String, Long> instances = new HashMap<>();
		Map<String, Long> bytes = new HashMap<>();

		for (String line : output.split("\n")) {
			Matcher m = ROW.matcher(line);
			if (!m.find()) continue;

			instances.merge(m.group(3), Long.parseLong(m.group(1)), Long::sum);
			bytes.merge(m.group(3), Long.parseLong(m.group(2)), Long::sum);
		}

		return new HeapHistogram(instances, bytes);
	}

	/**
	 * Reports whether a class name in a histogram names a subclass of {@link Expression}. Array
	 * classes and classes that cannot be loaded by name (hidden classes) are not.
	 *
	 * @param className the binary class name
	 * @return {@code true} if the class is an {@link Expression}
	 */
	private static boolean isExpressionClass(String className) {
		return expressionClasses.computeIfAbsent(className, name -> {
			if (name.startsWith("[")) return false;

			try {
				return Expression.class.isAssignableFrom(
						Class.forName(name, false, Expression.class.getClassLoader()));
			} catch (ClassNotFoundException | LinkageError e) {
				return false;
			}
		});
	}
}
