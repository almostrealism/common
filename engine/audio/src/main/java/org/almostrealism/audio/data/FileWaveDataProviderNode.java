/*
 * Copyright 2024 Michael Murray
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

package org.almostrealism.audio.data;

import io.almostrealism.uml.Named;
import org.almostrealism.audio.format.AudioFileType;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collection;
import java.util.Collections;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * A file system node in an audio file tree structure.
 *
 * <p>FileWaveDataProviderNode represents either a directory or a WAV file in the
 * file system. For directories, it provides child nodes; for WAV files, it supplies
 * a {@link FileWaveDataProvider} for accessing the audio data.</p>
 *
 * <p>A walk of the tree follows symbolic links, so a library may gather files kept
 * elsewhere, but it never enters a directory it is already inside of (see
 * {@link #getChildren()}), so a link cycle cannot make it loop.</p>
 *
 * <h2>Usage</h2>
 * <pre>{@code
 * // Create tree from directory
 * FileWaveDataProviderNode root = new FileWaveDataProviderNode(new File("/samples"));
 *
 * // Iterate through WAV files
 * root.children().forEach(child -> {
 *     FileWaveDataProvider provider = child.get();
 *     if (provider != null) {
 *         System.out.println("Found: " + provider.getResourcePath());
 *     }
 * });
 * }</pre>
 *
 * @see FileWaveDataProviderTree
 * @see FileWaveDataProvider
 */
public class FileWaveDataProviderNode implements FileWaveDataProviderTree<FileWaveDataProviderNode>, Supplier<FileWaveDataProvider>, Named, ConsoleFeatures {
	/** The underlying file or directory this node represents. */
	private final File file;

	/** The directory node whose children include this one, or null for the root of a walk. */
	private final FileWaveDataProviderNode parent;

	/**
	 * Creates a FileWaveDataProviderNode for the given file or directory.
	 *
	 * @param f the file or directory to represent
	 */
	public FileWaveDataProviderNode(File f) {
		this(f, null);
	}

	/**
	 * Creates a node for an entry of the directory represented by {@code parent}.
	 *
	 * @param f      the file or directory to represent
	 * @param parent the node of the directory listing {@code f}, or null for a root
	 */
	private FileWaveDataProviderNode(File f, FileWaveDataProviderNode parent) {
		this.file = f;
		this.parent = parent;
	}

	@Override
	public String getName() { return file.getName(); }

	@Override
	public String getResourcePath() {
		try {
			return file.getCanonicalPath();
		} catch (IOException e) {
			throw new RuntimeException(e);
		}
	}

	@Override
	public String getRelativePath(String path) {
		return FileWaveDataProviderTree.getRelativePath(file, path);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Symbolic links (and junctions) are followed, wherever they lead, so a
	 * library may gather files kept elsewhere; whoever trusts a file the walk found
	 * must check where it actually lies. A directory the walk is already inside of,
	 * reached again through a link, is left out, so a link cycle of any length
	 * cannot make the walk loop. An entry that is neither a file nor a directory
	 * once links are followed (a named pipe, a device, a link whose target is gone)
	 * is left out, as is an entry whose attributes cannot be read or whose name the
	 * platform cannot express as a path, so one such entry does not end the walk of
	 * the rest. A directory that cannot be listed has no children. Nothing found is
	 * changed: an entry is only examined.</p>
	 */
	@Override
	public Collection<FileWaveDataProviderNode> getChildren() {
		if (isLeaf()) return Collections.emptyList();

		File[] entries = file.listFiles();
		if (entries == null) return Collections.emptyList();

		return Stream.of(entries)
				.map(entry -> new FileWaveDataProviderNode(entry, this))
				.filter(FileWaveDataProviderNode::isVisitable)
				.collect(Collectors.toList());
	}

	/**
	 * Returns whether a walk of the tree may visit this node: the entry, with links
	 * followed, is a regular file, or is a directory that is not the same directory
	 * as this node's parent or any directory above it in the walk.
	 *
	 * @return {@code true} if a walk of the tree may visit this node
	 */
	private boolean isVisitable() {
		try {
			Path path = file.toPath();
			BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
			if (attributes.isRegularFile()) return true;
			if (!attributes.isDirectory()) return false;

			for (FileWaveDataProviderNode above = parent; above != null; above = above.parent) {
				if (Files.isSameFile(path, above.file.toPath())) return false;
			}

			return true;
		} catch (IOException | InvalidPathException e) {
			return false;
		}
	}

	@Override
	public FileWaveDataProvider get() {
		if (!isLeaf()) return null;
		if (!file.exists()) return null;
		if (file.getName().equals(".DS_Store")) return null;
		if (!isSupported(file.getName())) return null;

		try {
			return new FileWaveDataProvider(file.getCanonicalPath());
		} catch (IOException e) {
			warn(e.getMessage(), e);
			return null;
		}
	}

	/**
	 * Returns whether a file with this name is an audio file the library tree
	 * reads. This is the single gate shared by {@link #get()} and by sample-pack
	 * import, so the tree and an importer cannot disagree about which entries
	 * become library samples. The list of supported extensions itself lives in
	 * {@link AudioFileType}, which the decoder dispatch also reads.
	 *
	 * <p>The test is a case-insensitive match of the name's extension against
	 * {@link AudioFileType#supportedExtensions()} ({@code .wav}, {@code .aif},
	 * {@code .aiff}, {@code .aifc}, {@code .flac}, {@code .mp3}). It is safe for
	 * any name, including names shorter than an extension.</p>
	 *
	 * @param fileName the file name (not a path) to test; may be null
	 * @return true if the name ends with a supported extension ignoring case
	 */
	public static boolean isSupported(String fileName) {
		return AudioFileType.forFileName(fileName) != null;
	}

	/**
	 * Returns true if this node represents a file (leaf), false if it represents a directory.
	 *
	 * @return true for leaf nodes (files), false for branch nodes (directories)
	 */
	public boolean isLeaf() {
		return !file.isDirectory();
	}

	@Override
	public String signature() { return file.getPath(); }
}
