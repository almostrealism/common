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

package org.almostrealism.bioscience.connectome.test;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;

/**
 * The ledger of the shuffled-connectome control: a recorded run is read back exactly, only for a
 * run whose every identifying field matches, and the committed record of the control is readable.
 */
public class ShuffleRunLedgerTest extends TestSuiteBase {
	/** A run of the real connectome. */
	private static final ShuffleRunLedger.Key REAL =
			new ShuffleRunLedger.Key("real", -1, 3, "aa", "bb", 30, 10000, 0.275);

	/** A ledger entry survives being written and read again, with the header written once. */
	@Test(timeout = 60000)
	public void roundTrip() throws IOException {
		File file = Files.createTempFile("shuffle-ledger", ".tsv").toFile();
		Assert.assertTrue(file.delete());
		file.deleteOnExit();

		ShuffleRunLedger ledger = new ShuffleRunLedger(file);
		ShuffleRunLedger.Entry first = new ShuffleRunLedger.Entry(REAL, 66.33333587646484, 163.4,
				"JNI+MTL", "platform", "2026-01-01T00:00:00Z");
		ShuffleRunLedger.Entry second = new ShuffleRunLedger.Entry(
				new ShuffleRunLedger.Key("weights", 7, 0, "cc", "bb", 30, 10000, 0.275), 0.0, 120.0,
				"JNI+MTL", "platform", "2026-01-01T00:05:00Z");
		ledger.record(first);
		ledger.record(second);

		List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
		Assert.assertEquals(3, lines.size());
		Assert.assertEquals(ShuffleRunLedger.HEADER, lines.get(0));

		ShuffleRunLedger reread = new ShuffleRunLedger(file);
		Assert.assertEquals(List.of(first, second), reread.getEntries());
		Assert.assertEquals(first, reread.find(REAL).orElseThrow());
	}

	/** A run that differs in any identifying field is not found. */
	@Test(timeout = 60000)
	public void findRequiresEveryField() throws IOException {
		File file = Files.createTempFile("shuffle-ledger", ".tsv").toFile();
		Assert.assertTrue(file.delete());
		file.deleteOnExit();

		ShuffleRunLedger ledger = new ShuffleRunLedger(file);
		ledger.record(new ShuffleRunLedger.Entry(REAL, 66.0, 160.0, "JNI", "platform", "2026-01-01T00:00:00Z"));

		Assert.assertTrue(ledger.find(REAL).isPresent());
		Assert.assertTrue(ledger.find(new ShuffleRunLedger.Key("real", -1, 3, "aa", "bb", 30, 10000, 0.275)).isPresent());
		Assert.assertFalse(ledger.find(new ShuffleRunLedger.Key("weights", -1, 3, "aa", "bb", 30, 10000, 0.275)).isPresent());
		Assert.assertFalse(ledger.find(new ShuffleRunLedger.Key("real", 0, 3, "aa", "bb", 30, 10000, 0.275)).isPresent());
		Assert.assertFalse(ledger.find(new ShuffleRunLedger.Key("real", -1, 3, "aa", "bb", 30, 9999, 0.275)).isPresent());
		Assert.assertFalse(ledger.find(new ShuffleRunLedger.Key("real", -1, 4, "aa", "bb", 30, 10000, 0.275)).isPresent());
		Assert.assertFalse(ledger.find(new ShuffleRunLedger.Key("real", -1, 3, "ab", "bb", 30, 10000, 0.275)).isPresent());
		Assert.assertFalse(ledger.find(new ShuffleRunLedger.Key("real", -1, 3, "aa", "bc", 30, 10000, 0.275)).isPresent());
		Assert.assertFalse(ledger.find(new ShuffleRunLedger.Key("real", -1, 3, "aa", "bb", 29, 10000, 0.275)).isPresent());
		Assert.assertFalse(ledger.find(new ShuffleRunLedger.Key("real", -1, 3, "aa", "bb", 30, 10000, 0.3)).isPresent());
	}

	/** A line without the ledger's columns is refused rather than skipped. */
	@Test(timeout = 60000)
	public void malformedLineRefused() throws IOException {
		File file = Files.createTempFile("shuffle-ledger", ".tsv").toFile();
		file.deleteOnExit();
		Files.writeString(file.toPath(), ShuffleRunLedger.HEADER + "\nreal\t-1\t0\n", StandardCharsets.UTF_8);
		try {
			new ShuffleRunLedger(file);
			Assert.fail("a line of 3 columns was read");
		} catch (IOException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("found 3"));
		}
	}

	/**
	 * The committed record of the full control reads, and holds the pre-registered sample: 10 real
	 * runs and 100 shuffles of each mode, one entry per run.
	 */
	@Test(timeout = 60000)
	public void committedRecordComplete() throws IOException {
		File file = new File(NeuronConnectomeChecks.resourceDirectory(ShuffleRunLedgerTest.class,
				"/connectome/shuffle-control/flywire-630-sugar-100Hz.tsv"), "flywire-630-sugar-100Hz.tsv");
		ShuffleRunLedger ledger = new ShuffleRunLedger(file);
		Assert.assertEquals(10, ledger.getEntries().stream().filter(e -> e.key().kind().equals("real")).count());
		Assert.assertEquals(100, ledger.getEntries().stream().filter(e -> e.key().kind().equals("weights")).count());
		Assert.assertEquals(100, ledger.getEntries().stream().filter(e -> e.key().kind().equals("degree")).count());
		Assert.assertEquals(210, ledger.getEntries().stream().map(ShuffleRunLedger.Entry::key).distinct().count());
	}
}
