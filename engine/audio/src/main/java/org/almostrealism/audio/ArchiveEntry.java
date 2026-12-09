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

package org.almostrealism.audio;

import org.almostrealism.audio.data.FileWaveDataProviderNode;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.Deque;

/**
 * One entry of a {@link SamplePackArchive} as its central directory lists it. An
 * entry knows its own name, its declared sizes and its unix mode, and from those
 * it can classify itself (directory, metadata, symbolic link, supported audio)
 * and resolve itself to a safe destination path. These are the archive's own
 * state, which is why the rules live here rather than in a separate validator.
 *
 * @param name           the entry name as the archive spells it, separators and all
 * @param compressedSize the compressed size the central directory declares
 * @param size           the uncompressed size the central directory declares
 * @param unixMode       the unix {@code st_mode} from the external attributes, or
 *                       {@code 0} when the entry was not written by a unix host
 * @param encrypted      whether the entry's general-purpose flag marks it encrypted
 */
public record ArchiveEntry(String name, long compressedSize, long size, int unixMode,
						   boolean encrypted) {

	/** The unix file-type mask applied to {@link #unixMode()}. */
	private static final int S_IFMT = 0170000;

	/** The unix mode value, under {@link #S_IFMT}, that marks a symbolic link. */
	private static final int S_IFLNK = 0120000;

	/** The 32-bit sentinel a central-directory size field holds when the real value lives in a ZIP64 extra field. */
	private static final long ZIP64_SIZE_SENTINEL = 0xFFFFFFFFL;

	/**
	 * Returns whether this entry names a directory rather than a file. Directory
	 * entries are never materialised on their own; parents are created on demand
	 * as files are placed under them.
	 *
	 * @return true if the name ends with a separator
	 */
	public boolean isDirectory() {
		return name.endsWith("/") || name.endsWith("\\");
	}

	/**
	 * Returns whether this entry is a symbolic link, from the unix mode bits read
	 * out of the central directory. Links are rejected and never followed, so a
	 * link whose data is a path can never reach the file system or analysis.
	 *
	 * @return true if the unix mode marks a symbolic link
	 */
	public boolean isSymlink() {
		return (unixMode & S_IFMT) == S_IFLNK;
	}

	/**
	 * Returns whether either declared size is the ZIP64 sentinel, meaning the real
	 * compressed or uncompressed size lives in a ZIP64 extra field rather than in
	 * the central-directory record. The importer rejects such an entry because the
	 * declared sizes it reads then understate the entry and cannot be trusted for
	 * the up-front size and compression-ratio bounds.
	 *
	 * @return true if a declared size field holds the {@code 0xffffffff} sentinel
	 */
	public boolean requiresZip64() {
		return size == ZIP64_SIZE_SENTINEL || compressedSize == ZIP64_SIZE_SENTINEL;
	}

	/**
	 * Returns whether this entry is operating-system metadata the library has no
	 * use for: anything under a {@code __MACOSX} folder, a {@code .DS_Store}, an
	 * AppleDouble ({@code ._*}) sidecar, or a Windows {@code Thumbs.db} /
	 * {@code desktop.ini}.
	 *
	 * @return true if the entry is OS metadata
	 */
	public boolean isMetadata() {
		String[] segments = name.replace('\\', '/').split("/");
		for (String segment : segments) {
			if (segment.equals("__MACOSX")) return true;
		}

		String fileName = fileName();
		return fileName.equals(".DS_Store")
				|| fileName.startsWith("._")
				|| fileName.equalsIgnoreCase("Thumbs.db")
				|| fileName.equalsIgnoreCase("desktop.ini");
	}

	/**
	 * Returns whether this entry is an audio file the library reads, deferring to
	 * {@link FileWaveDataProviderNode#isSupported(String)} so the tree and the
	 * importer share one definition of "supported".
	 *
	 * @return true if the file name is a supported audio format
	 */
	public boolean isSupported() {
		return FileWaveDataProviderNode.isSupported(fileName());
	}

	/**
	 * Returns the final path segment of the entry name, treating both {@code /}
	 * and {@code \} as separators.
	 *
	 * @return the file name without any directory part
	 */
	public String fileName() {
		String normalised = name.replace('\\', '/');
		int slash = normalised.lastIndexOf('/');
		return slash < 0 ? normalised : normalised.substring(slash + 1);
	}

	/**
	 * Resolves this entry's name to a destination path, or reports the reason it is
	 * refused, applying the zip-slip defences in order: reject a NUL character,
	 * treat {@code \} as {@code /}, reject absolute names, normalise {@code .} and
	 * {@code ..} lexically (a {@code ..} that escapes is refused), and re-check
	 * containment on the resolved path.
	 *
	 * <p>This covers only what the name alone can prove. The containment check
	 * against the real path of the created parent — which a pre-existing symlink in
	 * the destination could otherwise defeat — is made by {@link SamplePackArchive}
	 * at placement, because it needs the directory to exist first.</p>
	 *
	 * @param destinationReal the real path of the destination directory
	 * @return an accepted resolution carrying the absolute target, or a rejected
	 *         one carrying the reason
	 */
	public Resolution resolveWithin(Path destinationReal) {
		if (name.indexOf('\0') >= 0) {
			return Resolution.rejected(PackImportReport.Reason.UNSAFE_PATH);
		}

		String normalised = name.replace('\\', '/');

		if (normalised.startsWith("/") || normalised.matches("^[A-Za-z]:.*")) {
			return Resolution.rejected(PackImportReport.Reason.ABSOLUTE_PATH);
		}

		Deque<String> stack = new ArrayDeque<>();
		for (String segment : normalised.split("/")) {
			if (segment.isEmpty() || segment.equals(".")) continue;

			if (segment.equals("..")) {
				if (stack.isEmpty()) {
					return Resolution.rejected(PackImportReport.Reason.UNSAFE_PATH);
				}
				stack.removeLast();
			} else {
				stack.addLast(segment);
			}
		}

		if (stack.isEmpty()) {
			return Resolution.rejected(PackImportReport.Reason.UNSAFE_PATH);
		}

		Path relative = Paths.get(String.join("/", stack));
		Path target = destinationReal.resolve(relative).normalize();
		if (!target.startsWith(destinationReal)) {
			return Resolution.rejected(PackImportReport.Reason.UNSAFE_PATH);
		}

		return Resolution.accepted(target);
	}

	/**
	 * The outcome of {@link #resolveWithin(Path)}: either an accepted target path,
	 * or a rejection reason. Exactly one of the two is set.
	 *
	 * @param target    the resolved absolute target, or {@code null} when rejected
	 * @param rejection the rejection reason, or {@code null} when accepted
	 */
	public record Resolution(Path target, PackImportReport.Reason rejection) {
		/**
		 * Returns an accepted resolution for the given target path.
		 *
		 * @param target the resolved absolute target
		 * @return the accepted resolution
		 */
		public static Resolution accepted(Path target) {
			return new Resolution(target, null);
		}

		/**
		 * Returns a rejected resolution for the given reason.
		 *
		 * @param reason why the entry is refused
		 * @return the rejected resolution
		 */
		public static Resolution rejected(PackImportReport.Reason reason) {
			return new Resolution(null, reason);
		}

		/**
		 * Returns whether this resolution is a rejection.
		 *
		 * @return true if a rejection reason is set
		 */
		public boolean isRejected() {
			return rejection != null;
		}
	}
}
