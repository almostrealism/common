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

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD;
import org.almostrealism.io.ConsoleFeatures;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The private spool area an HTTP connection writes request bodies to: a NanoHTTPD
 * {@link NanoHTTPD.TempFileManager} whose files only the server's own user
 * can read.
 *
 * <p>NanoHTTPD writes any request body larger than its in-memory buffer, and
 * every multipart upload, to a temporary file. Its default manager creates
 * those files directly in {@code java.io.tmpdir} with the process umask, which
 * on a shared host leaves them readable by every local user
 * (CVE-2022-21230). No NanoHTTPD release fixes this, so the server installs
 * this spool through {@link NanoHTTPD#setTempFileManagerFactory}.</p>
 *
 * <p>NanoHTTPD creates one spool per connection and calls {@link #clear()}
 * after each request on it, so each request still gets its own directory. The
 * first file of a request creates a fresh directory
 * under the parent directory with mode {@code 0700}, and each file in it is
 * created with mode {@code 0600}. {@link #clear()} deletes the files and the
 * directory. On a file system without POSIX permissions the directory is still
 * private to the request, but its access is whatever that file system grants
 * by default.</p>
 */
public class RequestSpool implements NanoHTTPD.TempFileManager, ConsoleFeatures {

	/** Prefix of the per-request spool directory and of each file in it. */
	public static final String PREFIX = "NanoHTTPD-";

	/** Owner read, write and execute: the permissions of the spool directory. */
	private static final FileAttribute<Set<PosixFilePermission>> DIRECTORY_PERMISSIONS =
			PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));

	/** Owner read and write: the permissions of each spooled file. */
	private static final FileAttribute<Set<PosixFilePermission>> FILE_PERMISSIONS =
			PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));

	/** Directory under which the per-request spool directory is created. */
	private final Path parent;

	/** Files spooled for the current request, deleted by {@link #clear()}. */
	private final List<SpoolFile> files = new ArrayList<>();

	/** The spool directory of the current request, or {@code null} before the first file. */
	private Path directory;

	/**
	 * Creates a spool under {@code java.io.tmpdir}. This is the constructor
	 * NanoHTTPD's factory calls once per connection.
	 */
	public RequestSpool() {
		this(Path.of(System.getProperty("java.io.tmpdir")));
	}

	/**
	 * Creates a spool under the given parent directory.
	 *
	 * @param parent directory under which the owner-only spool directory is created
	 */
	public RequestSpool(Path parent) {
		this.parent = parent;
	}

	/**
	 * Returns the spool directory of the current request, or {@code null}
	 * when no file has been spooled since the last {@link #clear()}.
	 *
	 * @return the spool directory, or {@code null}
	 */
	public Path getDirectory() {
		return directory;
	}

	/**
	 * Returns whether the file system holding the parent directory supports
	 * POSIX permissions, and so whether the spool can restrict them.
	 *
	 * @return {@code true} when POSIX file attributes are available
	 */
	public boolean isPosix() {
		return parent.getFileSystem().supportedFileAttributeViews().contains("posix");
	}

	/**
	 * Creates a file, readable and writable only by the owner, in this
	 * request's owner-only spool directory.
	 *
	 * @param filenameHint ignored; NanoHTTPD passes the client's file name, which must not choose a path
	 * @return the spooled file
	 * @throws IOException if the directory or file cannot be created
	 */
	@Override
	public NanoHTTPD.TempFile createTempFile(String filenameHint) throws IOException {
		boolean posix = isPosix();
		if (directory == null) {
			directory = posix
					? Files.createTempDirectory(parent, PREFIX, DIRECTORY_PERMISSIONS)
					: Files.createTempDirectory(parent, PREFIX);
		}

		Path path = posix
				? Files.createTempFile(directory, PREFIX, "", FILE_PERMISSIONS)
				: Files.createTempFile(directory, PREFIX, "");
		SpoolFile file = new SpoolFile(path);
		files.add(file);
		return file;
	}

	/** Deletes every file spooled for the current request and the spool directory. */
	@Override
	public void clear() {
		for (SpoolFile file : files) {
			try {
				file.delete();
			} catch (IOException e) {
				warn("Could not delete spooled request file " + file.getName() + ": " + e.getMessage());
			}
		}

		files.clear();

		if (directory != null) {
			try {
				Files.deleteIfExists(directory);
			} catch (IOException e) {
				warn("Could not delete request spool directory " + directory + ": " + e.getMessage());
			}

			directory = null;
		}
	}

	/** One spooled file of a request, with the stream NanoHTTPD writes the body to. */
	private static final class SpoolFile implements NanoHTTPD.TempFile {

		/** Location of the file. */
		private final Path path;

		/** The stream opened by {@link #open()}, or {@code null} before it is opened. */
		private OutputStream stream;

		/**
		 * Wraps a file that has already been created with owner-only permissions.
		 *
		 * @param path location of the file
		 */
		SpoolFile(Path path) {
			this.path = path;
		}

		/**
		 * Closes the stream, if open, and deletes the file.
		 *
		 * @throws IOException if the stream cannot be closed or the file cannot be deleted
		 */
		@Override
		public void delete() throws IOException {
			if (stream != null) {
				stream.close();
				stream = null;
			}

			Files.deleteIfExists(path);
		}

		/** Returns the absolute path of the file, which NanoHTTPD hands to request handlers. */
		@Override
		public String getName() {
			return path.toAbsolutePath().toString();
		}

		/**
		 * Opens the file for writing, replacing any content.
		 *
		 * @return the stream to write to
		 * @throws IOException if the file cannot be opened
		 */
		@Override
		public OutputStream open() throws IOException {
			stream = Files.newOutputStream(path);
			return stream;
		}
	}
}
