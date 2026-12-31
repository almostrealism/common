/*
 * Copyright 2023 Michael Murray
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

package io.almostrealism.uml;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.stream.Collectors;

/**
 * An interface for objects that have a string-based name identifier.
 *
 * <p>This interface provides a standardized way to access the name of an object,
 * along with utility methods for name-based operations such as duplicate removal
 * and name extraction. It is commonly used for objects that need to be identified,
 * logged, or organized by name.</p>
 *
 * <h2>Purpose</h2>
 * <p>{@code Named} is designed for objects that:</p>
 * <ul>
 *   <li><strong>Need Identification:</strong> Computations, processes, operations that require names</li>
 *   <li><strong>Support Logging/Debugging:</strong> Objects that appear in logs or error messages</li>
 *   <li><strong>Enable User Reference:</strong> Components referenced by users in configurations or UIs</li>
 *   <li><strong>Require Organization:</strong> Elements managed in named collections or registries</li>
 * </ul>
 *
 * <h2>Relationship with Nameable</h2>
 * <ul>
 *   <li><strong>{@link Named}:</strong> Read-only name access via {@link #getName()}</li>
 *   <li><strong>{@link Nameable}:</strong> Extends {@code Named} with {@code setName(String)} for mutable names</li>
 * </ul>
 *
 * <h2>Utility Methods</h2>
 * <p>This interface provides these static utility methods:</p>
 * <ul>
 *   <li>{@link #nameOf(Object)} - Safe name extraction from any object</li>
 *   <li>{@link #removeDuplicates(List)} - Deduplication based on names</li>
 *   <li>{@link #compareNames(Named, Named)} - Null-safe ordering by name that reads numbers as numbers</li>
 * </ul>
 *
 * <h2>Usage Examples</h2>
 *
 * <p><strong>Basic implementation:</strong></p>
 * <pre>{@code
 * public class Operation implements Named {
 *     private final String name;
 *
 *     public Operation(String name) {
 *         this.name = name;
 *     }
 *
 *     @Override
 *     public String getName() {
 *         return name;
 *     }
 * }
 * }</pre>
 *
 * <p><strong>Safe name extraction:</strong></p>
 * <pre>{@code
 * Object obj = getObject();
 * String name = Named.nameOf(obj);
 * // Returns: object's name if Named, class simple name otherwise, or "null"
 * }</pre>
 *
 * <p><strong>Removing duplicates by name:</strong></p>
 * <pre>{@code
 * List<Operation> operations = Arrays.asList(
 *     new Operation("add"),
 *     new Operation("multiply"),
 *     new Operation("add"),  // Duplicate name
 *     new Operation("subtract")
 * );
 *
 * List<Operation> unique = Named.removeDuplicates(operations);
 * // Result: [add, multiply, subtract] (first occurrence kept)
 * }</pre>
 *
 * <p><strong>Custom duplicate resolution:</strong></p>
 * <pre>{@code
 * List<VersionedOperation> ops = getOperations();
 *
 * // Keep the operation with highest version when names match
 * List<VersionedOperation> latest = Named.removeDuplicates(ops,
 *     (existing, duplicate) ->
 *         existing.getVersion() > duplicate.getVersion() ? existing : duplicate
 * );
 * }</pre>
 *
 * <p><strong>Logging and debugging:</strong></p>
 * <pre>{@code
 * public void execute(Named operation) {
 *     log.info("Executing: " + operation.getName());
 *     // ... execution logic
 * }
 * }</pre>
 *
 * @see Nameable
 */
public interface Named {
	/**
	 * Returns the name of this object.
	 *
	 * <p>Implementations should return a non-null, meaningful identifier for the object.
	 * The name is typically used for logging, debugging, user display, or organization
	 * purposes.</p>
	 *
	 * @return The name of this object, should not be null
	 */
	String getName();

	/**
	 * Returns the hash of the shape of the {@link #getName() name}: the name with every digit
	 * removed (see {@link #isAsciiDigit(char)}). Generated names are often numbered from a global counter ({@code _v12},
	 * {@code ci_3}), so their numbers depend on how many names were created before rather than
	 * on what is named. Anything that must not depend on that numbering, such as a canonical
	 * order of generated code, can compare this instead of the name. Names that differ in more
	 * than their digits, such as {@code k} and {@code j}, still have different shapes.
	 *
	 * @return the hash of the name without its digits, or {@code 0} if there is no name
	 */
	default int nameShapeHash() {
		String name = getName();
		if (name == null) return 0;

		int hash = 0;
		for (int i = 0; i < name.length(); i++) {
			char ch = name.charAt(i);
			if (!isAsciiDigit(ch)) hash = 31 * hash + ch;
		}

		return hash;
	}

	/**
	 * Orders the {@link #getName() name} of this object against the name of {@code other},
	 * reading every run of ASCII digits as a number, so {@code _v9} orders before {@code _v10}. Names
	 * numbered from one counter then keep the order in which they were numbered, whatever the
	 * counter had reached; a plain text comparison would reverse that order whenever the numbers
	 * cross into another digit count. A missing name orders as the empty name.
	 *
	 * @param other the object whose name to order this one against
	 * @return a negative, zero or positive value as the name of this object orders before, with
	 *         or after the name of {@code other}
	 */
	default int compareName(Named other) {
		String name = getName() == null ? "" : getName();
		String otherName = other == null || other.getName() == null ? "" : other.getName();

		int i = 0;
		int j = 0;
		while (i < name.length() && j < otherName.length()) {
			char a = name.charAt(i);
			char b = otherName.charAt(j);

			if (isAsciiDigit(a) && isAsciiDigit(b)) {
				int endA = i;
				while (endA < name.length() && isAsciiDigit(name.charAt(endA))) endA++;
				int endB = j;
				while (endB < otherName.length() && isAsciiDigit(otherName.charAt(endB))) endB++;

				int startA = i;
				while (startA < endA - 1 && name.charAt(startA) == '0') startA++;
				int startB = j;
				while (startB < endB - 1 && otherName.charAt(startB) == '0') startB++;

				int c = Integer.compare(endA - startA, endB - startB);
				if (c == 0) c = name.substring(startA, endA).compareTo(otherName.substring(startB, endB));
				if (c == 0) c = Integer.compare(endA - i, endB - j);
				if (c != 0) return c;

				i = endA;
				j = endB;
			} else if (a != b) {
				return Character.compare(a, b);
			} else {
				i++;
				j++;
			}
		}

		return Integer.compare(name.length() - i, otherName.length() - j);
	}

	/**
	 * Returns whether {@code ch} is one of the ASCII digits {@code '0'} to {@code '9'}, which are
	 * the only digits {@link #compareName(Named)} reads as numbers and {@link #nameShapeHash()}
	 * removes. Digits of other scripts are compared as ordinary characters, because reading them
	 * as numbers while a digit and a letter compare by character code would make the order of
	 * {@link #compareName(Named)} non-transitive.
	 *
	 * @param ch the character to test
	 * @return {@code true} if {@code ch} is an ASCII digit
	 */
	static boolean isAsciiDigit(char ch) {
		return ch >= '0' && ch <= '9';
	}

	/**
	 * Safely extracts a name from any object, handling null and non-Named types.
	 *
	 * <p>This utility method provides a robust way to get a string representation
	 * of any object's name:</p>
	 * <ul>
	 *   <li>If {@code named} is {@code null}, returns {@code "null"}</li>
	 *   <li>If {@code named} implements {@link Named} and has a non-null name, returns that name</li>
	 *   <li>Otherwise, returns the class simple name, or {@code "anonymous"} if unavailable</li>
	 * </ul>
	 *
	 * <p><strong>Examples:</strong></p>
	 * <pre>{@code
	 * Named.nameOf(null)                    // "null"
	 * Named.nameOf(new Operation("add"))    // "add"
	 * Named.nameOf(new ArrayList<>())       // "ArrayList"
	 * Named.nameOf(new Object())            // "Object"
	 * }</pre>
	 *
	 * @param <T> The type of the object
	 * @param named The object to extract a name from
	 * @return A non-null string representing the object's name
	 */
	static <T> String nameOf(T named) {
		if (named == null) return "null";

		if (named instanceof Named && ((Named) named).getName() != null) {
			return ((Named) named).getName();
		}

		String name = named.getClass().getSimpleName();
		if (name == null || name.trim().length() <= 0) name = "anonymous";
		return name;
	}

	/**
	 * Removes duplicate {@link Named} objects from a list based on their names,
	 * keeping the first occurrence of each unique name.
	 *
	 * <p>When multiple objects have the same name, the first one encountered is kept
	 * and subsequent duplicates are removed. This is equivalent to calling
	 * {@link #removeDuplicates(List, BiFunction)} with a chooser that always selects
	 * the first occurrence.</p>
	 *
	 * <p>Null elements are filtered out before processing.</p>
	 *
	 * <p><strong>Example:</strong></p>
	 * <pre>{@code
	 * List<Operation> ops = Arrays.asList(
	 *     new Operation("add"),      // Kept
	 *     new Operation("multiply"), // Kept
	 *     new Operation("add"),      // Removed (duplicate)
	 *     null,                      // Filtered out
	 *     new Operation("subtract")  // Kept
	 * );
	 * List<Operation> unique = Named.removeDuplicates(ops);
	 * // Result: [add, multiply, subtract]
	 * }</pre>
	 *
	 * @param <T> The type of {@link Named} objects in the list
	 * @param list The list potentially containing duplicate names
	 * @return A new list with duplicates removed, preserving first occurrences
	 */
	static <T extends Named> List<T> removeDuplicates(List<T> list) {
		return removeDuplicates(list, (a, b) -> a);
	}

	/**
	 * Removes duplicate {@link Named} objects from a list based on their names,
	 * using a custom chooser function to resolve conflicts.
	 *
	 * <p>When multiple objects have the same name, the provided chooser function
	 * is called to determine which object to keep. The chooser receives the currently
	 * selected object and the new duplicate, and returns which one should be retained.</p>
	 *
	 * <p>This method is useful when you need custom logic to decide which duplicate
	 * to keep (e.g., based on version numbers, timestamps, or other criteria).</p>
	 *
	 * <p>Null elements are filtered out before processing. The order of unique names
	 * in the result matches the order of first occurrence in the input list.</p>
	 *
	 * <p><strong>Example - Keep most recent by timestamp:</strong></p>
	 * <pre>{@code
	 * List<VersionedOperation> ops = getOperations();
	 * List<VersionedOperation> latest = Named.removeDuplicates(ops,
	 *     (existing, duplicate) ->
	 *         existing.getTimestamp() > duplicate.getTimestamp() ? existing : duplicate
	 * );
	 * }</pre>
	 *
	 * <p><strong>Example - Keep highest priority:</strong></p>
	 * <pre>{@code
	 * Named.removeDuplicates(tasks,
	 *     (current, newTask) ->
	 *         current.getPriority() > newTask.getPriority() ? current : newTask
	 * );
	 * }</pre>
	 *
	 * @param <T> The type of {@link Named} objects in the list
	 * @param list The list potentially containing duplicate names
	 * @param chooser A function that receives (existing, duplicate) and returns which to keep
	 * @return A new list with duplicates removed using the chooser logic
	 */
	static <T extends Named> List<T> removeDuplicates(List<T> list, BiFunction<T, T, T> chooser) {
		List<T> values = new ArrayList<>();
		list.stream().filter(Objects::nonNull).forEach(values::add);

		List<String> names = new ArrayList<>();
		Map<String, T> chosen = new HashMap<>();

		values.forEach(v -> {
			String name = v.getName();

			if (names.contains(name)) {
				chosen.put(name, chooser.apply(chosen.get(name), v));
			} else {
				names.add(name);
				chosen.put(name, v);
			}
		});

		return names.stream().map(chosen::get).collect(Collectors.toList());
	}

	/**
	 * Compares two {@link Named} objects, either of which may be null, in the order of
	 * {@link #compareName(Named)}, so {@code item9} is before {@code item10}. An object that is
	 * null or has no name orders as the empty name, before every object with a non-empty name.
	 * This is the form to use as a {@link java.util.Comparator} over a list that may hold nulls.
	 *
	 * @param a The first object, may be null
	 * @param b The second object, may be null
	 * @return A negative value, zero or a positive value as the name of the first object is
	 *         before, equal to or after the name of the second
	 */
	static int compareNames(Named a, Named b) {
		if (a != null) return a.compareName(b);
		return b == null ? 0 : -b.compareName(null);
	}
}

