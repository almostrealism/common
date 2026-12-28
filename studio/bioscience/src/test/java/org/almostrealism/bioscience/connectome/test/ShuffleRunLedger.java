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

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * The recorded runs of the shuffled-connectome control: one line per measured run, appended as
 * soon as the run finishes, so a control too long for one test invocation is completed by several
 * invocations that each measure the runs not yet recorded.
 *
 * <p>A run is identified by its {@link Key}: what was run (the real connectome or a shuffle mode),
 * the shuffle seed and the Poisson seed, the SHA-256 of the connectome tensors and of the Brian2
 * reference manifest that defines the experiment, and the trials, steps and synapse weight the
 * experiment ran with. A recorded rate is reused only when every part of its key equals the run
 * being asked for; a run of different data or a different experiment is measured again. Whether a
 * rate activates MN9 is never recorded, only the rate: activation is decided from the threshold
 * at the time the control is evaluated.</p>
 *
 * <p>The file is tab-separated with a header line. Lines are appended under a file lock, so
 * invocations measuring different runs may share one ledger.</p>
 */
public class ShuffleRunLedger {
	/** The header line of a ledger file. */
	public static final String HEADER = String.join("\t", "kind", "shuffleSeed", "poissonSeed",
			"connectomeSha256", "referenceSha256", "trials", "steps", "synapseWeight",
			"mn9Rate", "wallSeconds", "backend", "platform", "recordedAt");

	/** The number of columns of a ledger line. */
	private static final int COLUMNS = HEADER.split("\t").length;

	/** The ledger file. */
	private final File file;

	/** The entries read from the file or recorded since. */
	private final List<Entry> entries;

	/**
	 * Opens a ledger, reading the entries the file already holds.
	 *
	 * @param file the ledger file, which need not exist yet
	 * @throws IOException if an existing file cannot be read or holds a malformed line
	 */
	public ShuffleRunLedger(File file) throws IOException {
		this.file = file;
		this.entries = new ArrayList<>();
		if (file.exists()) {
			List<String> lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
			for (int i = 0; i < lines.size(); i++) {
				String line = lines.get(i);
				if (line.isBlank() || line.equals(HEADER)) continue;
				entries.add(Entry.parse(file + " line " + (i + 1), line));
			}
		}
	}

	/** Returns the ledger file. */
	public File getFile() { return file; }

	/** Returns the entries, in the order they were recorded. */
	public List<Entry> getEntries() { return Collections.unmodifiableList(entries); }

	/**
	 * Returns the most recently recorded entry of a run.
	 *
	 * @param key the run
	 * @return the entry, or empty when the run has not been recorded
	 */
	public Optional<Entry> find(Key key) {
		for (int i = entries.size() - 1; i >= 0; i--) {
			if (entries.get(i).key().equals(key)) return Optional.of(entries.get(i));
		}

		return Optional.empty();
	}

	/**
	 * Appends an entry to the file, writing the header first when the file is new.
	 *
	 * @param entry the measured run
	 * @throws IOException if the file cannot be written
	 */
	public void record(Entry entry) throws IOException {
		File parent = file.getAbsoluteFile().getParentFile();
		if (parent != null) Files.createDirectories(parent.toPath());

		try (FileChannel channel = FileChannel.open(file.toPath(), StandardOpenOption.CREATE,
				StandardOpenOption.WRITE, StandardOpenOption.APPEND);
			 FileLock lock = channel.lock()) {
			String text = (channel.size() == 0 ? HEADER + "\n" : "") + entry.line() + "\n";
			channel.write(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
		}

		entries.add(entry);
	}

	/**
	 * The identity of one run of the control.
	 *
	 * @param kind             {@code real}, or the shuffle mode
	 * @param shuffleSeed      the shuffle seed, or -1 for the real connectome
	 * @param poissonSeed      the Poisson seed
	 * @param connectomeSha256 the SHA-256 of the connectome tensors
	 * @param referenceSha256  the SHA-256 of the Brian2 reference manifest
	 * @param trials           the number of trials
	 * @param steps            the number of steps of one trial
	 * @param synapseWeight    the synaptic potential of one synapse, in millivolts
	 */
	public record Key(String kind, int shuffleSeed, int poissonSeed, String connectomeSha256,
					  String referenceSha256, int trials, int steps, double synapseWeight) {
	}

	/**
	 * One measured run.
	 *
	 * @param key         the run
	 * @param mn9Rate     MN9's trial-averaged rate, in hertz
	 * @param wallSeconds the wall-clock time of the simulation, in seconds
	 * @param backend     the data contexts configured for the run, in order, joined by {@code +}
	 * @param platform    the operating system, architecture and processor count of the host
	 * @param recordedAt  the time the run finished, as an ISO-8601 instant
	 */
	public record Entry(Key key, double mn9Rate, double wallSeconds, String backend,
						String platform, String recordedAt) {
		/**
		 * Returns the ledger line of this entry.
		 *
		 * @return the tab-separated line, without a line terminator
		 */
		String line() {
			return String.join("\t", key.kind(), String.valueOf(key.shuffleSeed()),
					String.valueOf(key.poissonSeed()), key.connectomeSha256(), key.referenceSha256(),
					String.valueOf(key.trials()), String.valueOf(key.steps()),
					String.valueOf(key.synapseWeight()), String.valueOf(mn9Rate),
					String.valueOf(wallSeconds), backend, platform, recordedAt);
		}

		/**
		 * Reads an entry from a ledger line.
		 *
		 * @param where the file and line number, for the error message
		 * @param line  the line
		 * @return the entry
		 * @throws IOException if the line does not have the ledger's columns
		 */
		static Entry parse(String where, String line) throws IOException {
			String[] c = line.split("\t", -1);
			if (c.length != COLUMNS) {
				throw new IOException(where + ": expected " + COLUMNS + " columns, found " + c.length);
			}

			try {
				Key key = new Key(c[0], Integer.parseInt(c[1]), Integer.parseInt(c[2]), c[3], c[4],
						Integer.parseInt(c[5]), Integer.parseInt(c[6]), Double.parseDouble(c[7]));
				return new Entry(key, Double.parseDouble(c[8]), Double.parseDouble(c[9]), c[10], c[11], c[12]);
			} catch (NumberFormatException e) {
				throw new IOException(where + ": " + e.getMessage(), e);
			}
		}
	}
}
