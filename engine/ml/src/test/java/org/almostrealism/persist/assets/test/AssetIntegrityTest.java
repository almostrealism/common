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

package org.almostrealism.persist.assets.test;

import org.almostrealism.io.SystemUtils;
import org.almostrealism.persist.assets.Asset;
import org.almostrealism.persist.assets.AssetInfo;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

/**
 * Tests that asset downloads are verified and fail closed: a download whose digest
 * does not match the asset's checksum is deleted and never returned, a SHA-256
 * checksum is preferred over a legacy MD5 one, and an MD5-only asset is still
 * rejected on mismatch. Downloads use local {@code file:} URLs, so no network is used.
 */
public class AssetIntegrityTest extends TestSuiteBase {

	/** Content of the published source file. */
	private static final String CONTENT = "asset integrity test content";

	/** Working directory holding the source and destination files. */
	private Path dir;

	/** The file standing in for the remote asset. */
	private Path source;

	/** Where each test downloads the asset to. */
	private File dest;

	/**
	 * Creates the source file and a fresh destination path.
	 *
	 * @throws IOException if the temporary files cannot be created
	 */
	@Before
	public void setUp() throws IOException {
		dir = Files.createTempDirectory("asset-integrity");
		source = dir.resolve("source.bin");
		Files.write(source, CONTENT.getBytes(StandardCharsets.UTF_8));
		dest = dir.resolve("dest.bin").toFile();
	}

	/**
	 * Removes the working directory.
	 *
	 * @throws IOException if a file cannot be deleted
	 */
	@After
	public void tearDown() throws IOException {
		try (Stream<Path> paths = Files.walk(dir)) {
			for (Path p : (Iterable<Path>) paths.sorted(Comparator.reverseOrder())::iterator) {
				Files.deleteIfExists(p);
			}
		}
	}

	/** A download whose SHA-256 matches is returned with the source content. */
	@Test(timeout = 30000)
	public void matchingSha256IsAccepted() throws IOException {
		Asset asset = asset(SystemUtils.digest(SystemUtils.SHA_256, source.toFile()), null);
		File file = asset.getFile();
		Assert.assertNotNull(file);
		Assert.assertEquals(CONTENT, Files.readString(file.toPath()));
		Assert.assertTrue(asset.isLoaded());
	}

	/** A download whose SHA-256 does not match is deleted and not returned. */
	@Test(timeout = 30000)
	public void mismatchedSha256IsRejected() {
		Asset asset = asset("00".repeat(32), null);
		Assert.assertNull(asset.getFile());
		Assert.assertFalse(dest.exists());
		Assert.assertFalse(asset.isLoaded());
	}

	/** A legacy MD5-only asset fails closed on mismatch too. */
	@Test(timeout = 30000)
	public void mismatchedMd5IsRejected() {
		Asset asset = asset(null, "00".repeat(16));
		Assert.assertNull(asset.getFile());
		Assert.assertFalse(dest.exists());
	}

	/** When both checksums are present, SHA-256 is the one verified. */
	@Test(timeout = 30000)
	public void sha256PreferredOverMd5() {
		Asset asset = asset(SystemUtils.digest(SystemUtils.SHA_256, source.toFile()), "00".repeat(16));
		Assert.assertEquals(SystemUtils.SHA_256, asset.getDigestAlgorithm());
		Assert.assertNotNull(asset.getFile());

		Asset md5Wins = asset("00".repeat(32), SystemUtils.md5(source.toFile()));
		Assert.assertTrue(dest.delete());
		Assert.assertNull(md5Wins.getFile());
	}

	/** An existing local file that does not match the SHA-256 is not considered loaded. */
	@Test(timeout = 30000)
	public void corruptedLocalFileIsNotLoaded() throws IOException {
		Files.write(dest.toPath(), "tampered".getBytes(StandardCharsets.UTF_8));
		Asset asset = asset(SystemUtils.digest(SystemUtils.SHA_256, source.toFile()), null);
		Assert.assertFalse(asset.isLoaded());
	}

	/** The SHA-256 checksum carried by {@link AssetInfo} reaches the {@link Asset}. */
	@Test(timeout = 30000)
	public void assetInfoCarriesSha256() {
		AssetInfo info = new AssetInfo("weights.pb");
		info.setSha256("ab".repeat(32));
		Asset asset = new Asset("group", info);
		Assert.assertEquals("ab".repeat(32), asset.getSha256());
		Assert.assertEquals("ab".repeat(32), asset.getExpectedDigest());
		Assert.assertEquals(SystemUtils.SHA_256, asset.getDigestAlgorithm());
	}

	/**
	 * Builds an asset backed by {@link #dest} that downloads from {@link #source}.
	 *
	 * @param sha256 the expected SHA-256, or null
	 * @param md5 the expected MD5, or null
	 * @return the configured asset
	 */
	private Asset asset(String sha256, String md5) {
		Asset asset = new Asset(dest);
		asset.setUrl(source.toUri().toString());
		asset.setSha256(sha256);
		asset.setMd5(md5);
		return asset;
	}
}
