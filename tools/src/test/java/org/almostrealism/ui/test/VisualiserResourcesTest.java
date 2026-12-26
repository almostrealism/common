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

package org.almostrealism.ui.test;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Checks that this artifact carries the visualiser's {@code shared}, {@code pdsl} and
 * {@code schema} folders on its class path under {@code visualise/}, and that what it carries is
 * byte-for-byte the {@code docs/visualise} tree they are copied from: the same files, no more and
 * no fewer, with the same contents.
 */
public class VisualiserResourcesTest extends TestSuiteBase {

	/** The class-path folder the visualiser's files are packaged under. */
	private static final String ROOT = "visualise";

	/** The folders of {@code docs/visualise} that are packaged. */
	private static final List<String> FOLDERS = List.of("shared", "pdsl", "schema");

	/** The source tree, relative to this module's directory (Surefire's working directory). */
	private static final Path DOCS = Paths.get("..", "docs", "visualise");

	/**
	 * The entry pages, the modules an embedding host needs and the schemas resolve from the class
	 * path at their documented locations.
	 */
	@Test(timeout = 60000)
	public void entryFilesResolveFromTheClassPath() throws IOException {
		for (String name : List.of("pdsl/index.html", "pdsl/app.js", "pdsl/embed.html", "pdsl/embed.js",
				"pdsl/embed.css", "pdsl/trace.js", "pdsl/glyphs.js", "shared/envelope.js",
				"shared/viewer.js", "shared/chrome.css", "shared/vendor/three/three.module.min.js",
				"shared/vendor/three/OrbitControls.min.js", "schema/envelope.schema.json",
				"schema/pdsl-trace.schema.json")) {
			URL url = loader().getResource(ROOT + "/" + name);
			Assert.assertNotNull(ROOT + "/" + name + " is not on the class path", url);
			try (InputStream in = url.openStream()) {
				Assert.assertTrue(name + " is empty", in.readAllBytes().length > 0);
			}
		}
	}

	/**
	 * Every file under the three folders of {@code docs/visualise} is on the class path with the
	 * same bytes, and nothing else is packaged under {@code visualise/}. Dot-files are left out
	 * of the source listing because Maven's resource copy skips them by default.
	 */
	@Test(timeout = 60000)
	public void packagedFilesEqualTheDocsTree() throws IOException, URISyntaxException {
		requireDocsTree();
		Map<String, byte[]> docs = new TreeMap<>();
		for (String folder : FOLDERS) {
			Path base = DOCS.resolve(folder);
			for (Path file : files(base)) {
				if (file.getFileName().toString().startsWith(".")) continue;
				docs.put(folder + "/" + relative(base, file), Files.readAllBytes(file));
			}
		}
		Map<String, byte[]> packaged = packaged();

		Assert.assertEquals("the packaged file list differs from the docs tree",
				docs.keySet(), packaged.keySet());
		for (Map.Entry<String, byte[]> entry : docs.entrySet()) {
			Assert.assertArrayEquals(entry.getKey() + " differs from the docs tree",
					entry.getValue(), packaged.get(entry.getKey()));
		}
	}

	/** Fails, rather than skips, when the docs folders are missing: the copy has no source then. */
	private static void requireDocsTree() {
		for (String folder : FOLDERS) {
			Assert.assertTrue(DOCS.resolve(folder).toAbsolutePath() + " is missing",
					Files.isDirectory(DOCS.resolve(folder)));
		}
	}

	/** Every regular file under the class path's {@code visualise/}, keyed by its path below it. */
	private static Map<String, byte[]> packaged() throws IOException, URISyntaxException {
		URL url = loader().getResource(ROOT);
		Assert.assertNotNull(ROOT + "/ is not on the class path", url);
		URI uri = url.toURI();
		if ("jar".equals(uri.getScheme())) {
			try (FileSystem jar = FileSystems.newFileSystem(uri, Collections.emptyMap())) {
				return read(jar.provider().getPath(uri));
			}
		}
		return read(Paths.get(uri));
	}

	/** The contents of every regular file under a root, keyed by its slash-separated relative path. */
	private static Map<String, byte[]> read(Path root) throws IOException {
		Map<String, byte[]> found = new TreeMap<>();
		for (Path file : files(root)) {
			found.put(relative(root, file), Files.readAllBytes(file));
		}
		return found;
	}

	/** The regular files under a directory, recursively. */
	private static List<Path> files(Path root) throws IOException {
		try (Stream<Path> walk = Files.walk(root)) {
			return walk.filter(Files::isRegularFile).collect(Collectors.toList());
		}
	}

	/** A file's path below a root, with {@code /} separators. */
	private static String relative(Path root, Path file) {
		return root.relativize(file).toString().replace(file.getFileSystem().getSeparator(), "/");
	}

	/** The class loader the packaged resources are read through. */
	private static ClassLoader loader() {
		return VisualiserResourcesTest.class.getClassLoader();
	}
}
