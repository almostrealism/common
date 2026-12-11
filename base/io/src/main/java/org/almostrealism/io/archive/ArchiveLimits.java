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

package org.almostrealism.io.archive;

/**
 * The bounds an {@link Archive} extraction enforces against a potentially hostile
 * or malformed archive. Crossing any of these aborts the whole extraction (see
 * {@link Archive.Extraction}) rather than rejecting a single entry, because a
 * breach means the archive as a whole cannot be trusted.
 *
 * <p>Limits are part of the extraction call, so two callers cannot change each
 * other's bounds — there is no system property and no global. Start from
 * {@link #DEFAULT} and derive a variant with the {@code with…} copies. A caller
 * needing "unlimited" for a dimension passes {@link Long#MAX_VALUE} (or
 * {@link Integer#MAX_VALUE}).</p>
 *
 * @param maxEntries          the most entries the archive may declare and contain
 * @param maxExpandedBytes    the most bytes the extraction may write in total
 * @param maxEntryBytes       the most bytes a single entry may expand to
 * @param maxCompressionRatio the most an entry may expand relative to its
 *                            compressed size, checked once it passes 1 MiB written
 */
public record ArchiveLimits(int maxEntries, long maxExpandedBytes, long maxEntryBytes,
							int maxCompressionRatio) {
	/**
	 * The default bounds: 10 000 entries, 8 GiB expanded in total, 2 GiB per entry,
	 * and a 100:1 compression ratio. They sit well above large commercial archives
	 * and well below an archive sized to fill a disk.
	 */
	public static final ArchiveLimits DEFAULT =
			new ArchiveLimits(10_000, 8L << 30, 2L << 30, 100);

	/**
	 * Validates that every bound is positive.
	 *
	 * @throws IllegalArgumentException if any component is not strictly positive
	 */
	public ArchiveLimits {
		if (maxEntries <= 0) throw new IllegalArgumentException("maxEntries must be positive");
		if (maxExpandedBytes <= 0) throw new IllegalArgumentException("maxExpandedBytes must be positive");
		if (maxEntryBytes <= 0) throw new IllegalArgumentException("maxEntryBytes must be positive");
		if (maxCompressionRatio <= 0) throw new IllegalArgumentException("maxCompressionRatio must be positive");
	}

	/**
	 * Returns a copy with a different entry-count bound.
	 *
	 * @param n the new maximum entry count
	 * @return the derived limits
	 */
	public ArchiveLimits withMaxEntries(int n) {
		return new ArchiveLimits(n, maxExpandedBytes, maxEntryBytes, maxCompressionRatio);
	}

	/**
	 * Returns a copy with a different total expanded-size bound.
	 *
	 * @param bytes the new maximum total expanded size
	 * @return the derived limits
	 */
	public ArchiveLimits withMaxExpandedBytes(long bytes) {
		return new ArchiveLimits(maxEntries, bytes, maxEntryBytes, maxCompressionRatio);
	}

	/**
	 * Returns a copy with a different per-entry size bound.
	 *
	 * @param bytes the new maximum per-entry expanded size
	 * @return the derived limits
	 */
	public ArchiveLimits withMaxEntryBytes(long bytes) {
		return new ArchiveLimits(maxEntries, maxExpandedBytes, bytes, maxCompressionRatio);
	}

	/**
	 * Returns a copy with a different compression-ratio bound.
	 *
	 * @param ratio the new maximum compression ratio
	 * @return the derived limits
	 */
	public ArchiveLimits withMaxCompressionRatio(int ratio) {
		return new ArchiveLimits(maxEntries, maxExpandedBytes, maxEntryBytes, ratio);
	}
}
