/*
 * Copyright 2026 Michael Murray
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

package org.almostrealism.studio.routing;

import org.almostrealism.dsl.PdslLoader;
import org.almostrealism.dsl.PdslNode;

import java.util.Objects;

/**
 * The outcome of resolving a {@link MixdownRouting}: the parsed program a mixdown should be
 * built from, and — when the requested routing could not be used — which
 * {@link MixdownRoutingCheck} rejected it and why.
 *
 * <p>A resolution never carries an unusable program: when the requested routing fails a
 * check the program is the bundled default's, so a caller can always build from
 * {@link #getProgram()} without further checks.</p>
 */
public final class MixdownRoutingResolution {
	/** The routing that was asked for. */
	private final MixdownRouting requested;

	/** The program to build the mixdown from. */
	private final PdslNode.Program program;

	/** The check that rejected the requested routing, or {@code null} when it is in use. */
	private final MixdownRoutingCheck failedCheck;

	/** A description of the failure for logs, or {@code null} when the routing is in use. */
	private final String detail;

	/**
	 * Creates a resolution.
	 *
	 * @param requested   the routing that was asked for
	 * @param program     the program to build from
	 * @param failedCheck the rejecting check, or {@code null}
	 * @param detail      the failure description, or {@code null}
	 */
	private MixdownRoutingResolution(MixdownRouting requested, PdslNode.Program program,
									 MixdownRoutingCheck failedCheck, String detail) {
		this.requested = Objects.requireNonNull(requested);
		this.program = Objects.requireNonNull(program);
		this.failedCheck = failedCheck;
		this.detail = detail;
	}

	/**
	 * Returns a resolution that uses the requested routing.
	 *
	 * @param requested the routing in use
	 * @param program   its parsed program
	 * @return the resolution
	 */
	static MixdownRoutingResolution accepted(MixdownRouting requested, PdslNode.Program program) {
		return new MixdownRoutingResolution(requested, program, null, null);
	}

	/**
	 * Returns a resolution that fell back to the bundled default.
	 *
	 * @param requested      the routing that was asked for and rejected
	 * @param defaultProgram the bundled default's parsed program
	 * @param failedCheck    the rejecting check
	 * @param detail         a description of the failure
	 * @return the resolution
	 */
	static MixdownRoutingResolution fallback(MixdownRouting requested, PdslNode.Program defaultProgram,
											 MixdownRoutingCheck failedCheck, String detail) {
		return new MixdownRoutingResolution(requested, defaultProgram,
				Objects.requireNonNull(failedCheck), detail);
	}

	/**
	 * Returns the routing that was asked for.
	 *
	 * @return the requested routing
	 */
	public MixdownRouting getRequested() { return requested; }

	/**
	 * Returns the program to build the mixdown from — the requested routing's when it is in
	 * use, the bundled default's otherwise.
	 *
	 * @return the parsed program
	 */
	public PdslNode.Program getProgram() { return program; }

	/**
	 * Parses the document {@link #getProgram()} came from — the requested routing's when it is
	 * in use, the bundled default's otherwise — again with {@code loader}. Used to build the same
	 * program through a loader that records a {@link org.almostrealism.dsl.PdslTrace}, whose
	 * source, token and parse stages are recorded only when the loader itself parses.
	 *
	 * @param loader the loader to parse with
	 * @return the parsed program
	 * @throws org.almostrealism.dsl.PdslParseException if the document does not parse
	 */
	public PdslNode.Program parseWith(PdslLoader loader) {
		return (isFallback() ? MixdownRouting.bundledDefault() : requested).parse(loader);
	}

	/**
	 * Returns whether the requested routing was rejected and the bundled default is used.
	 *
	 * @return true after a fallback
	 */
	public boolean isFallback() { return failedCheck != null; }

	/**
	 * Returns whether a caller-supplied routing is in use (requested and accepted).
	 *
	 * @return true when a custom routing drives the mixdown
	 */
	public boolean isCustom() { return !requested.isDefault() && !isFallback(); }

	/**
	 * Returns the check that rejected the requested routing.
	 *
	 * @return the failed check, or {@code null} when the routing is in use
	 */
	public MixdownRoutingCheck getFailedCheck() { return failedCheck; }

	/**
	 * Returns a description of the failure, intended for logs.
	 *
	 * @return the failure description, or {@code null} when the routing is in use
	 */
	public String getDetail() { return detail; }

	/**
	 * Returns whether this resolution has the same outcome as another: the same requested
	 * routing and the same failed check (or both in use). Used to tell listeners only when the
	 * outcome actually changes.
	 *
	 * @param other the other resolution, may be {@code null}
	 * @return true when the outcomes match
	 */
	public boolean sameOutcome(MixdownRoutingResolution other) {
		return other != null && requested.equals(other.requested) && failedCheck == other.failedCheck;
	}

	/**
	 * Describes the outcome.
	 *
	 * @return a short description
	 */
	@Override
	public String toString() {
		return isFallback()
				? "MixdownRoutingResolution[fallback, failed " + failedCheck + ": " + detail + "]"
				: "MixdownRoutingResolution[" + (isCustom() ? "custom" : "default") + "]";
	}
}
