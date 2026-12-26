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

import org.almostrealism.io.archive.ArchiveReport;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * Verifies {@link PackImportReport#skippedCount(ArchiveReport.Reason)}: it counts only the
 * skipped entries, by their reason.
 */
public class PackImportReportSkippedCountTest extends TestSuiteBase {

	/** Skipped entries are counted per reason; placed and rejected entries are not counted. */
	@Test(timeout = 10000)
	public void countsSkippedEntriesByReason() {
		ArchiveReport archive = new ArchiveReport(Path.of("/x"), ArchiveReport.Outcome.COMPLETED,
				List.of(entry(ArchiveReport.Reason.ALREADY_PRESENT), entry(ArchiveReport.Reason.ALREADY_PRESENT)),
				List.of(entry(ArchiveReport.Reason.UNSUPPORTED_FORMAT), entry(ArchiveReport.Reason.UNSUPPORTED_FORMAT),
						entry(ArchiveReport.Reason.UNSUPPORTED_FORMAT), entry(ArchiveReport.Reason.ALREADY_PRESENT),
						entry(ArchiveReport.Reason.METADATA)),
				List.of(entry(ArchiveReport.Reason.ALREADY_PRESENT)));
		PackImportReport report = new PackImportReport("Deep Kicks", archive, CompletableFuture.completedFuture(null));

		Assert.assertEquals(1, report.skippedCount(ArchiveReport.Reason.ALREADY_PRESENT));
		Assert.assertEquals(3, report.skippedCount(ArchiveReport.Reason.UNSUPPORTED_FORMAT));
		Assert.assertEquals(1, report.skippedCount(ArchiveReport.Reason.METADATA));
	}

	/** A report that skipped nothing counts zero for every reason. */
	@Test(timeout = 10000)
	public void nothingSkippedCountsZero() {
		ArchiveReport archive = new ArchiveReport(Path.of("/x"), ArchiveReport.Outcome.ABORTED,
				List.of(), List.of(), List.of());
		PackImportReport report = new PackImportReport("P", archive, CompletableFuture.completedFuture(null));

		for (ArchiveReport.Reason reason : ArchiveReport.Reason.values()) {
			Assert.assertEquals(0, report.skippedCount(reason));
		}
	}

	/** Returns a report entry with the given reason. */
	private static ArchiveReport.Entry entry(ArchiveReport.Reason reason) {
		return new ArchiveReport.Entry("e.wav", reason, null, null);
	}
}
