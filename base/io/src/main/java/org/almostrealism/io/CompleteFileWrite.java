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

package org.almostrealism.io;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * A write of one file that appears under its name only once it is complete. The
 * content is written to a hidden partial file beside the target, which is then
 * published under the target's name in one step. A write that fails, or is cut short
 * because the process ends, leaves the target as it was (never a truncated file that a
 * reader or another application would take for the real one); at most a hidden partial
 * file ending in {@code .part} is left, which no longer has the target's extension and so
 * is not taken for a file of its format.
 *
 * <p>A write either {@link #newFile(Path) creates a new file}, and then never replaces
 * one (if the target exists by then, the write fails with
 * {@link FileAlreadyExistsException} and the existing file is untouched), or
 * {@link #replacing(Path) replaces} what is at the target, atomically where the file
 * system allows. For a new file, the check that the target is free and its creation are
 * one step on any file system with hard links. On one without them (some external drive
 * formats) they are one step only among the writes this process makes through this
 * class: a file another process creates at the target between the two is not seen.</p>
 */
public final class CompleteFileWrite {
	/** Writes the content of a file to the path it is given. */
	@FunctionalInterface
	public interface Writer {
		/**
		 * Writes the content to {@code partial}, which does not exist yet.
		 *
		 * @param partial the file to write
		 * @throws IOException if the content cannot be written
		 */
		void write(Path partial) throws IOException;
	}

	/** The start of a partial file's name, which hides it. */
	private static final String PARTIAL_PREFIX = ".";

	/** The end of a partial file's name. */
	private static final String PARTIAL_SUFFIX = ".part";

	/** Held while a new file is moved into place on a file system without hard links. */
	private static final Object MOVE_LOCK = new Object();

	/** Where the file appears once complete. */
	private final Path target;

	/** Whether publishing replaces a file already at the target, rather than failing. */
	private final boolean replace;

	/**
	 * Creates the write of a file.
	 *
	 * @param target  where the file appears once complete
	 * @param replace whether a file already at the target is replaced
	 */
	private CompleteFileWrite(Path target, boolean replace) {
		this.target = target;
		this.replace = replace;
	}

	/**
	 * Returns the write of a new file, which fails rather than replace a file at
	 * {@code target}.
	 *
	 * @param target where the file appears once complete; must not exist when it is published
	 * @return the write
	 */
	public static CompleteFileWrite newFile(Path target) {
		return new CompleteFileWrite(target, false);
	}

	/**
	 * Returns the write of a file that replaces whatever is at {@code target}.
	 *
	 * @param target where the file appears once complete
	 * @return the write
	 */
	public static CompleteFileWrite replacing(Path target) {
		return new CompleteFileWrite(target, true);
	}

	/**
	 * Returns the writer that fills a file with a copy of {@code source}.
	 *
	 * @param source the file to copy
	 * @return the writer
	 */
	public static Writer copyOf(Path source) {
		return partial -> Files.copy(source, partial, StandardCopyOption.REPLACE_EXISTING);
	}

	/**
	 * Returns the writer that fills a file with text, encoded as UTF-8.
	 *
	 * @param text the content
	 * @return the writer
	 */
	public static Writer text(CharSequence text) {
		return partial -> Files.writeString(partial, text, StandardCharsets.UTF_8);
	}

	/**
	 * Fills the target through {@code writer}, which writes a partial file beside it;
	 * the partial file is published as the target only after {@code writer} returns.
	 * If {@code writer} throws, the partial file is removed and the target is left
	 * as it was.
	 *
	 * @param writer writes the content
	 * @return the target
	 * @throws IOException if the content cannot be written or published, or (for a
	 *                     {@link #newFile new file}) the target exists
	 */
	public Path write(Writer writer) throws IOException {
		Path partial = partial();

		try {
			writer.write(partial);
			publish(partial);
			return target;
		} finally {
			Files.deleteIfExists(partial);
		}
	}

	/**
	 * Returns a fresh partial file name beside the target: hidden (it starts with a dot),
	 * unique, and ending in {@code .part}, so it is never mistaken for the file. It does not
	 * contain the target's name, so a target whose name is as long as the file system allows
	 * can still be written.
	 *
	 * @return the partial file's path
	 */
	Path partial() {
		return target.resolveSibling(PARTIAL_PREFIX + UUID.randomUUID() + PARTIAL_SUFFIX);
	}

	/**
	 * Returns whether a file is named as a partial file of this class: one that a
	 * process stopped mid-write may have left behind, which no reader ever uses and
	 * which can be deleted when no write to its folder is under way.
	 *
	 * @param file the file
	 * @return whether its name is that of a partial file
	 */
	public static boolean isPartial(Path file) {
		Path name = file.getFileName();
		if (name == null) return false;

		String text = name.toString();
		return text.startsWith(PARTIAL_PREFIX) && text.endsWith(PARTIAL_SUFFIX)
				&& text.length() > PARTIAL_PREFIX.length() + PARTIAL_SUFFIX.length();
	}

	/**
	 * Gives a complete partial file the target's name. A replacing write moves it into
	 * place, atomically where the file system allows. A new file never replaces anything:
	 * a hard link fails at once if the target exists. Where the link cannot be made (links
	 * are not supported on some external drive formats, which file systems report in
	 * different ways) a move without replacement is used instead. That move checks for the
	 * target and then renames, so it is made under a lock that every such move takes. When
	 * the move fails too, the link's failure is reported with it.
	 *
	 * @param partial the complete content
	 * @throws IOException if it cannot be published, or (for a new file) the target exists
	 */
	private void publish(Path partial) throws IOException {
		if (replace) {
			try {
				Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} catch (AtomicMoveNotSupportedException e) {
				Files.move(partial, target, StandardCopyOption.REPLACE_EXISTING);
			}

			return;
		}

		try {
			Files.createLink(target, partial);
		} catch (FileAlreadyExistsException e) {
			throw e;
		} catch (IOException | UnsupportedOperationException e) {
			try {
				synchronized (MOVE_LOCK) {
					Files.move(partial, target);
				}
			} catch (IOException moveFailure) {
				moveFailure.addSuppressed(e);
				throw moveFailure;
			}
		}
	}
}
