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

package org.almostrealism.audio.data;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Where each piece of content is, and how current that answer is.
 *
 * <p>Content is addressed by what it is rather than by where it is, so
 * resolving an identifier means searching for it. Searching costs a walk of
 * everything, which is affordable once and not once per identifier. This
 * remembers the answers.</p>
 *
 * <p>Every path recorded for an identifier is kept, not only the one a lookup
 * resolves to (the <em>primary</em>), so the index can also say which files hold
 * the same content (see {@link ContentGroups}). The primary is always the first
 * path recorded for its identifier that is still there.</p>
 *
 * <p>It also counts how many times the primary resolution has changed. Anything
 * worked out from an index — which files a set of records names, what is known
 * about each of them — is only as current as the index it was worked out from,
 * and the deriver has no other way to find out that the index moved on. Being
 * told would mean whatever changed the library having to know what had been
 * derived from it, which it has no reason to. Recording a further copy of content
 * that is already indexed does not change what a lookup returns, so it does not
 * count.</p>
 *
 * <p>Replaced wholesale rather than mutated, so a reader either sees the index
 * as it was or as it is.</p>
 */
public class ContentIndex implements ContentGroups {
	/** The current entries, or {@code null} when unindexed. */
	private volatile Snapshot snapshot;

	/** How many times the primary resolution has changed. */
	private volatile long generation;

	/**
	 * Returns the file holding the given content, from the index alone.
	 *
	 * <p>Never searches. A caller that is being asked a question while the
	 * thing it would search is still being built cannot search — see
	 * {@code AudioLibrary.indexedFileFor} for the case this exists for.</p>
	 *
	 * <p>Returns the first recorded path for the identifier that still exists, so a
	 * deleted primary resolves to the next recorded copy of the same content rather
	 * than to nothing. This is a read: resolving around a deleted primary does not
	 * advance {@link #getGeneration()}, which tracks only changes to the recorded
	 * state, so a derivation keyed on the generation must re-derive when a file it
	 * cached no longer exists rather than relying on the generation alone.</p>
	 *
	 * @param identifier the content identifier
	 * @return the file, or {@code null} if the index cannot say
	 */
	public File fileFor(String identifier) {
		if (identifier == null || identifier.isBlank()) return null;

		Snapshot current = snapshot;
		if (current == null) return null;

		return current.paths().getOrDefault(identifier, List.of()).stream()
				.filter(File::isFile)
				.findFirst().orElse(null);
	}

	/**
	 * Adopts a new set of entries, one file per identifier, and records that the
	 * index moved on.
	 *
	 * @param entries where each identifier's content is
	 */
	public synchronized void replace(Map<String, File> entries) {
		this.snapshot = entries == null ? null : new Snapshot(Map.copyOf(entries),
				entries.entrySet().stream().collect(Collectors.toUnmodifiableMap(
						Map.Entry::getKey, e -> List.of(e.getValue()))));
		this.generation++;
	}

	/**
	 * Starts a new index, which replaces this one when {@link Builder#install()
	 * installed}. Used for a full walk of a library, which records every provider
	 * it finds.
	 *
	 * @return an empty builder for this index
	 */
	public Builder builder() { return new Builder(null); }

	/**
	 * Indexes a single file as the content of {@code identifier}, so a reader
	 * finds it from now on rather than only once the whole index is rebuilt —
	 * which, for a large library, is many minutes away. A blank identifier or a
	 * file that is not there indexes nothing. An identifier already indexed keeps
	 * the file it already names <em>while that file still exists</em>, and the
	 * given file is recorded as a further copy of that content; once the indexed
	 * file is gone (deleted, or the same content moved to a new path) the given
	 * file replaces it, so the promised lookup keeps working. Any other identifier
	 * that recorded <em>this same file</em> forgets it, because the file now holds
	 * the given content and no longer holds whatever a different identifier claimed
	 * — content-addressed lookup must never resolve to a file whose content has
	 * moved on. The generation advances only when what some identifier resolves to
	 * changes, so a derivation comparing generations is not told the index moved on
	 * when it did not.
	 *
	 * <p>Like {@link #replace}, a fresh snapshot is published in one assignment, so a
	 * reader sees the index either without this entry or with it, never mid-change.</p>
	 *
	 * @param identifier the content identifier
	 * @param file       the file holding that content
	 */
	public synchronized void put(String identifier, File file) {
		if (!indexable(identifier, file)) return;

		Builder updated = new Builder(snapshot);
		boolean changed = updated.place(identifier, file);
		publish(updated.snapshot(), changed);
	}

	/**
	 * Forgets a file, for a caller that knows it was deleted or moved, so the index
	 * stops recording it now rather than at the next rebuild. When the file was what
	 * its identifier resolved to, the next recorded copy that still exists takes its
	 * place, and the identifier is dropped if none does; only then does the generation
	 * advance.
	 *
	 * @param file the file to forget
	 */
	public synchronized void forget(File file) {
		if (file == null || snapshot == null) return;

		Builder updated = new Builder(snapshot);
		boolean changed = updated.detach(sameFile(file), null);
		publish(updated.snapshot(), changed);
	}

	/**
	 * {@inheritDoc}
	 *
	 * <p>Reads one snapshot and hashes nothing: only identifiers with two or more
	 * recorded paths are examined, and only their members are checked to exist.
	 * Before anything has been indexed there are no groups.</p>
	 */
	@Override
	public List<ContentGroup> duplicateGroups() {
		Snapshot current = snapshot;
		if (current == null) return List.of();

		return current.paths().entrySet().stream()
				.filter(e -> e.getValue().size() > 1)
				.map(e -> new ContentGroup(e.getKey(), e.getValue().stream()
						.filter(File::isFile)
						.sorted(Comparator.comparing(File::getPath))
						.toList()))
				.filter(group -> group.files().size() > 1)
				.sorted(Comparator.comparing(ContentGroup::identifier))
				.toList();
	}

	@Override
	public List<File> filesFor(String identifier) {
		Snapshot current = snapshot;
		if (current == null || identifier == null) return List.of();

		return current.paths().getOrDefault(identifier, List.of()).stream()
				.filter(File::isFile)
				.toList();
	}

	/** Publishes a snapshot, advancing the generation when the primary resolution changed. */
	private synchronized void publish(Snapshot updated, boolean advance) {
		this.snapshot = updated;
		if (advance) this.generation++;
	}

	/**
	 * Returns a test for whether a recorded path names the given file, either as
	 * given or in the canonical form a library walk records, so a file named both
	 * ways is never recorded as two copies of itself.
	 */
	private static Predicate<File> sameFile(File file) {
		File canonical;
		try {
			canonical = file.getCanonicalFile();
		} catch (IOException e) {
			canonical = file;
		}

		File resolved = canonical;
		return recorded -> recorded.equals(file) || recorded.equals(resolved);
	}

	/** Returns whether the given identifier names content at an existing file. */
	private static boolean indexable(String identifier, File file) {
		return identifier != null && !identifier.isBlank() && file != null && file.isFile();
	}

	/** Discards the index, so lookups fall back to searching. */
	public void clear() { replace(null); }

	/** Returns whether anything has been indexed. */
	public boolean isPresent() { return snapshot != null; }

	/**
	 * Returns how many times the primary resolution of this index has changed.
	 *
	 * @return the current generation
	 */
	public long getGeneration() { return generation; }

	/**
	 * Returns how many identifiers are indexed, or {@code -1} when there is no
	 * index.
	 *
	 * @return the number of entries, or {@code -1}
	 */
	public int size() {
		Snapshot current = snapshot;
		return current == null ? -1 : current.primary().size();
	}

	/**
	 * The index at one moment: what each identifier resolves to, and every path
	 * recorded for it with that one first. Both maps, and every list, are
	 * unmodifiable, and they are published together so a reader never sees one
	 * updated without the other.
	 *
	 * @param primary the file each identifier resolves to
	 * @param paths   every file recorded for each identifier, primary first
	 */
	private record Snapshot(Map<String, File> primary, Map<String, List<File>> paths) { }

	/**
	 * An index under construction, which replaces the index it was obtained from
	 * when {@link #install() installed}. Nothing may be recorded after that.
	 */
	public final class Builder {
		/** What each identifier resolves to. */
		private final Map<String, File> primary;

		/** Every path recorded for each identifier, primary first. */
		private final Map<String, List<File>> paths;

		/**
		 * Creates a builder holding a copy of the given snapshot.
		 *
		 * @param from the snapshot to start from, or {@code null} to start empty
		 */
		private Builder(Snapshot from) {
			this.primary = from == null ? new HashMap<>() : new HashMap<>(from.primary());
			this.paths = new HashMap<>();
			if (from != null) from.paths().forEach((id, files) -> paths.put(id, new ArrayList<>(files)));
		}

		/**
		 * Records where a provider's content is, if it is anywhere, applying the same
		 * rule for what can be indexed as {@link ContentIndex#put}. The first path
		 * recorded for an identifier is the one it resolves to; later ones are kept
		 * as copies of that content.
		 *
		 * @param provider the provider whose content is being recorded
		 * @return the provider's content identifier, which may be {@code null}
		 */
		public String record(FileWaveDataProvider provider) {
			String identifier = provider.getIdentifier();
			File file = new File(provider.getKey());
			if (indexable(identifier, file)) add(identifier, file, file::equals);
			return identifier;
		}

		/**
		 * Returns whether anything has been recorded for the identifier.
		 *
		 * @param identifier the content identifier
		 * @return true if the identifier is recorded
		 */
		public boolean contains(String identifier) { return primary.containsKey(identifier); }

		/**
		 * {@link #record Records} every provider and returns those whose content still needs
		 * analysis. Content found under several paths is returned once, so a count of what is
		 * returned counts items rather than paths; a provider with no identifier (an unreadable
		 * file) is always returned.
		 *
		 * @param providers the providers to record
		 * @param analysed  whether an identifier's content has already been analysed; never
		 *                  given {@code null}
		 * @param <P>       the provider type
		 * @return the providers whose content is not yet analysed, one per identifier
		 */
		public <P extends FileWaveDataProvider> List<P> recordPending(Stream<P> providers, Predicate<String> analysed) {
			List<P> pending = new ArrayList<>();
			Set<String> queued = new HashSet<>();
			providers.forEach(provider -> {
				String identifier = record(provider);
				if (identifier == null || (!analysed.test(identifier) && queued.add(identifier))) pending.add(provider);
			});
			return pending;
		}

		/**
		 * Replaces the index this builder came from with what has been recorded,
		 * and records that the index moved on.
		 *
		 * @return the number of identifiers indexed
		 */
		public int install() {
			publish(snapshot(), true);
			return primary.size();
		}

		/**
		 * Records an indexable file as the content of {@code identifier} following the
		 * rules of {@link ContentIndex#put}: the file leaves every other identifier, and
		 * becomes what this one resolves to only when its current primary is gone.
		 *
		 * @param identifier the content identifier
		 * @param file       the file holding that content
		 * @return whether what any identifier resolves to changed
		 */
		private boolean place(String identifier, File file) {
			Predicate<File> same = sameFile(file);
			boolean moved = detach(same, identifier);

			File existing = primary.get(identifier);
			boolean replaced = existing == null || !existing.isFile();
			if (replaced) {
				promote(identifier, file, same);
			} else {
				add(identifier, file, same);
			}

			return moved || replaced;
		}

		/** Records a file for the identifier after any already recorded, unless {@code same} matches one of them. */
		private void add(String identifier, File file, Predicate<File> same) {
			primary.putIfAbsent(identifier, file);
			List<File> files = paths.computeIfAbsent(identifier, id -> new ArrayList<>());
			if (files.stream().noneMatch(same)) files.add(file);
		}

		/** Makes the file what the identifier resolves to, replacing any path {@code same} matches. */
		private void promote(String identifier, File file, Predicate<File> same) {
			primary.put(identifier, file);
			List<File> files = paths.computeIfAbsent(identifier, id -> new ArrayList<>());
			files.removeIf(same);
			files.add(0, file);
		}

		/**
		 * Removes the paths {@code same} matches from every identifier except
		 * {@code except}, promoting the next existing copy where one of them was the
		 * primary and dropping an identifier that has none.
		 *
		 * @return whether what any identifier resolves to changed
		 */
		private boolean detach(Predicate<File> same, String except) {
			boolean changed = false;

			for (String identifier : new ArrayList<>(paths.keySet())) {
				if (identifier.equals(except)) continue;

				List<File> files = paths.get(identifier);
				if (!files.removeIf(same) || !same.test(primary.get(identifier))) continue;

				changed = true;
				File next = files.stream().filter(File::isFile).findFirst().orElse(null);
				if (next == null) {
					primary.remove(identifier);
					paths.remove(identifier);
				} else {
					promote(identifier, next, next::equals);
				}
			}

			return changed;
		}

		/** Returns an unmodifiable copy of what has been recorded. */
		private Snapshot snapshot() {
			return new Snapshot(Map.copyOf(primary), paths.entrySet().stream()
					.collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> List.copyOf(e.getValue()))));
		}
	}
}
