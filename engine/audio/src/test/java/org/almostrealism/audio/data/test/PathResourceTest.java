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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.PathResource;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Verifies the {@link PathResource#getRealPath()} and {@link PathResource#isWithin(Path)}
 * defaults that confine a library walk to its root: links are resolved, a missing or
 * absent path has no real location, and containment is decided by path components rather
 * than by string prefix.
 */
public class PathResourceTest extends TestSuiteBase {

	/**
	 * Returns a resource for the given path.
	 *
	 * @param path the resource path, possibly null
	 * @return the resource
	 */
	private static PathResource resource(String path) {
		return () -> path;
	}

	/**
	 * Creates a fresh directory with its symbolic links resolved.
	 *
	 * @return the real path of the directory
	 * @throws IOException if it cannot be created
	 */
	private static Path directory() throws IOException {
		return Files.createTempDirectory("ar-pathresource").toRealPath();
	}

	/**
	 * A resource with no path, or with a path that does not exist, has no real
	 * location and is within nothing.
	 *
	 * @throws IOException if the fixture cannot be created
	 */
	@Test(timeout = 30000)
	public void absentResourcesHaveNoRealPath() throws IOException {
		Path dir = directory();

		Assert.assertNull(resource(null).getRealPath());
		Assert.assertFalse(resource(null).isWithin(dir));

		String missing = dir.resolve("missing.wav").toString();
		Assert.assertNull(resource(missing).getRealPath());
		Assert.assertFalse(resource(missing).isWithin(dir));
	}

	/**
	 * A file is within the directory that holds it and within the directory itself
	 * when it is that directory, but not within a null root.
	 *
	 * @throws IOException if the fixture cannot be created
	 */
	@Test(timeout = 30000)
	public void plainFilesAreWithinTheirDirectory() throws IOException {
		Path dir = directory();
		Path file = Files.writeString(dir.resolve("take.wav"), "take");

		Assert.assertEquals(file, resource(file.toString()).getRealPath());
		Assert.assertTrue(resource(file.toString()).isWithin(dir));
		Assert.assertTrue(resource(dir.toString()).isWithin(dir));
		Assert.assertFalse(resource(file.toString()).isWithin(null));
	}

	/**
	 * A sibling directory whose name starts with the root's name is not within the
	 * root: containment compares path components, not characters.
	 *
	 * @throws IOException if the fixture cannot be created
	 */
	@Test(timeout = 30000)
	public void siblingWithSharedPrefixIsNotWithin() throws IOException {
		Path base = directory();
		Path root = Files.createDirectory(base.resolve("lib"));
		Path sibling = Files.createDirectory(base.resolve("library"));
		Path file = Files.writeString(sibling.resolve("take.wav"), "take");

		Assert.assertFalse(resource(file.toString()).isWithin(root));
		Assert.assertTrue(resource(file.toString()).isWithin(base));
	}

	/**
	 * A link inside the root that leads outside it resolves to its target, so it is
	 * not within the root; a link inside the root to a file also inside the root is,
	 * and a spelling that leaves and re-enters the root is normalized before the check.
	 *
	 * @throws IOException if the fixture cannot be created
	 */
	@Test(timeout = 30000)
	public void linksAreJudgedByTheirTarget() throws IOException {
		Path base = directory();
		Path root = Files.createDirectory(base.resolve("root"));
		Path outside = Files.createDirectory(base.resolve("outside"));
		Path inner = Files.writeString(root.resolve("inner.wav"), "inner");
		Path secret = Files.writeString(outside.resolve("secret.wav"), "secret");

		Path out = Files.createSymbolicLink(root.resolve("out.wav"), secret);
		Path in = Files.createSymbolicLink(root.resolve("in.wav"), inner);

		Assert.assertEquals(secret, resource(out.toString()).getRealPath());
		Assert.assertFalse(resource(out.toString()).isWithin(root));
		Assert.assertEquals(inner, resource(in.toString()).getRealPath());
		Assert.assertTrue(resource(in.toString()).isWithin(root));

		String reentering = root.resolve("..").resolve("root").resolve("inner.wav").toString();
		Assert.assertEquals(inner, resource(reentering).getRealPath());
		Assert.assertTrue(resource(reentering).isWithin(root));
	}
}
