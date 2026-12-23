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
	// TODO(review): also renames numbered builtins (exp2, log2, float4), so programs differing only in one compare equal
	/** An identifier that carries a number, which the code generator assigns per compilation. */
	private static final Pattern NUMBERED_IDENTIFIER =
			Pattern.compile("\\b[A-Za-z_][A-Za-z_]*[0-9][A-Za-z0-9_]*\\b");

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
	 * {@link #getSource() source}, with every identifier that carries a number replaced by
	 * {@code id<n>}, where {@code n} is the order of its first appearance. The code generator
	 * numbers variables, functions and producers afresh for every compilation, so two
	 * compilations of one program differ only in those numbers; any other difference is a
	 * difference of program. The {@link #getArgumentKeys() argument keys} identify nodes of one
	 * profile and are not part of the program.
	 *
	 * @return the canonical form of this program
	 */
	public String canonicalForm() {
		String arguments = argumentNames == null ? "" : String.join(", ", argumentNames);
		Matcher matcher = NUMBERED_IDENTIFIER.matcher("arguments: " + arguments + "\n" + source);
		Map<String, String> names = new HashMap<>();
		StringBuilder canonical = new StringBuilder();

		while (matcher.find()) {
			String name = names.computeIfAbsent(matcher.group(), n -> "id" + names.size());
			matcher.appendReplacement(canonical, name);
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
