/*
 * Copyright 2025 Michael Murray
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

package io.almostrealism.profile;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Represents the compiled source code for a single operation, along with
 * metadata about its arguments.
 *
 * <p>{@code OperationSource} captures the generated code (e.g., C, OpenCL, or
 * Metal source) that was produced during compilation of an operation, together
 * with the metadata keys and display names of the operation's input arguments.
 * This information is recorded by
 * {@link OperationProfileNode#recordCompilation} and stored in the profile
 * tree for later inspection by profiling tools.</p>
 *
 * <p>Two {@code OperationSource} instances are considered equal if they have
 * the same source code, argument keys, and argument names. This equality is
 * used to detect recompilation of the same operation.</p>
 *
 * @see OperationProfileNode#recordCompilation
 * @see OperationProfileNode#getOperationSources()
 *
 * @author Michael Murray
 */
public class OperationSource {
	/** An identifier that carries a number, which may be one the code generator assigns per compilation. */
	private static final Pattern NUMBERED_IDENTIFIER =
			Pattern.compile("\\b[A-Za-z_][A-Za-z_]*[0-9][A-Za-z0-9_]*\\b");

	/**
	 * A numbered identifier of the language rather than of the code generator: letters followed
	 * by a single number and an optional {@code _t}, such as the builtins {@code exp2},
	 * {@code log10} and {@code atan2} and the types {@code float4} and {@code int64_t}. The names
	 * the code generator numbers ({@code _v12}, {@code _42_i}, {@code f_name_7}) always begin
	 * with or contain an underscore before their number, so they never take this shape.
	 */
	private static final Pattern LANGUAGE_IDENTIFIER = Pattern.compile("[A-Za-z]+[0-9]+(?:_t)?");

	/** The source code string for the operation. */
	private String source;

	/** Unique keys identifying each argument position. */
	private List<String> argumentKeys;

	/** Human-readable names for each argument. */
	private List<String> argumentNames;

	/** Default constructor for deserialization. */
	public OperationSource() { }

	/**
	 * Creates an operation source with the given code and argument information.
	 *
	 * @param source        the generated source code
	 * @param argumentKeys  the metadata keys of the operation's arguments (may be {@code null})
	 * @param argumentNames the display names of the operation's arguments (may be {@code null})
	 */
	public OperationSource(String source, List<String> argumentKeys, List<String> argumentNames) {
		this.source = source;
		this.argumentKeys = argumentKeys;
		this.argumentNames = argumentNames;
	}

	/**
	 * Returns the generated source code for this operation.
	 *
	 * @return the source code string
	 */
	public String getSource() {
		return source;
	}

	/**
	 * Sets the generated source code.
	 *
	 * @param source the source code string
	 */
	public void setSource(String source) {
		this.source = source;
	}

	/**
	 * Returns the metadata keys identifying each argument to the operation.
	 *
	 * @return the argument key list, or {@code null}
	 */
	public List<String> getArgumentKeys() {
		return argumentKeys;
	}

	/**
	 * Sets the argument keys.
	 *
	 * @param argumentKeys the argument key list
	 */
	public void setArgumentKeys(List<String> argumentKeys) {
		this.argumentKeys = argumentKeys;
	}

	/**
	 * Returns the display names of each argument to the operation.
	 *
	 * @return the argument name list, or {@code null}
	 */
	public List<String> getArgumentNames() {
		return argumentNames;
	}

	/**
	 * Sets the argument names.
	 *
	 * @param argumentNames the argument name list
	 */
	public void setArgumentNames(List<String> argumentNames) {
		this.argumentNames = argumentNames;
	}

	/**
	 * Returns this program in a form that two compilations of the same program share: a line
	 * listing the {@link #getArgumentNames() argument names} in binding order, followed by the
	 * {@link #getSource() source}, with every identifier the code generator numbered replaced by
	 * {@code id<n>}, where {@code n} is the order of its first appearance. The code generator
	 * numbers variables, functions and producers afresh for every compilation, so two
	 * compilations of one program differ only in those numbers; any other difference is a
	 * difference of program. Numbered identifiers of the language itself, such as {@code exp2}
	 * or {@code float4}, are kept as they are, so programs that differ in which of them they use
	 * remain different. The {@link #getArgumentKeys() argument keys} identify nodes of one
	 * profile and are not part of the program.
	 *
	 * @return the canonical form of this program
	 */
	public String canonicalForm() {
		String arguments = argumentNames == null ? "" : String.join(", ", argumentNames);
		return canonicalize("arguments: " + arguments + "\n" + source);
	}

	/**
	 * Returns the {@link #getSource() source} of this program alone in the form of
	 * {@link #canonicalForm()}: every identifier the code generator numbered is replaced by
	 * {@code id<n>}, in the order of its first appearance in the source. The
	 * {@link #getArgumentNames() argument names} are left out, since they describe the producers
	 * bound to the program rather than the program, so two compilations that bind differently
	 * named producers to the same program share this form.
	 *
	 * @return the canonical form of the source of this program
	 */
	public String canonicalSource() {
		return canonicalize(source);
	}

	/**
	 * Replaces every identifier of the given text that the code generator numbered by
	 * {@code id<n>}, where {@code n} is the order of its first appearance, keeping the numbered
	 * identifiers of the language itself.
	 *
	 * @param text the text to canonicalize
	 * @return the canonical text
	 */
	private static String canonicalize(String text) {
		Matcher matcher = NUMBERED_IDENTIFIER.matcher(text);
		Map<String, String> names = new HashMap<>();
		StringBuilder canonical = new StringBuilder();

		while (matcher.find()) {
			String identifier = matcher.group();
			String name = LANGUAGE_IDENTIFIER.matcher(identifier).matches() ? identifier
					: names.computeIfAbsent(identifier, n -> "id" + names.size());
			matcher.appendReplacement(canonical, Matcher.quoteReplacement(name));
		}

		matcher.appendTail(canonical);
		return canonical.toString();
	}

	@Override
	public boolean equals(Object o) {
		if (!(o instanceof OperationSource)) return false;
		OperationSource that = (OperationSource) o;
		return Objects.equals(getSource(), that.getSource()) &&
				Objects.equals(getArgumentKeys(), that.getArgumentKeys()) &&
				Objects.equals(getArgumentNames(), that.getArgumentNames());
	}

	@Override
	public int hashCode() {
		return Objects.hash(getSource(), getArgumentKeys(), getArgumentNames());
	}
}
