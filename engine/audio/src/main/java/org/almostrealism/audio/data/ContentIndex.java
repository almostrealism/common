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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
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
 * <p>It also counts how many times what a lookup returns has changed. Anything
 * worked out from an index — which files a set of records names, what is known
 * about each of them — is only as current as the index it was worked out from,
 * and the deriver has no other way to find out that the index moved on. Being
 * told would mean whatever changed the library having to know what had been
 * derived from it, which it has no reason to. Recording a further copy of content
 * that is already indexed does not change what a lookup returns, so it does not
 * count. A file deleted (or restored) on disk without the index being told does
 * change what a lookup returns, because a lookup skips a recorded file that is
 * gone; the index notices this for every identifier looked up since the entries
 * last changed, as described on {@link #getGeneration()}.</p>
 *
 * <p>A file is recorded once however it is spelled: a path that is not in
 * canonical form remembers its canonical form when it is recorded, so another
 * spelling of the same file is recognised as that file without resolving any
 * recorded path again.</p>
 *
 * <p>Replaced wholesale rather than mutated, so a reader either sees the index
 * as it was or as it is.</p>
 */
public class ContentIndex implements ContentGroups {
	/** The current entries, or {@code null} when unindexed. */
	private volatile Snapshot snapshot;

	/** How many times what a lookup returns has changed. */
	private final AtomicLong generation = new AtomicLong();

	/**
	 * What {@link #fileFor} last returned for each identifier looked up since the
	 * entries last changed, {@link #UNRESOLVED} standing for {@code null}.
	 */
	private final Map<String, File> resolved = new ConcurrentHashMap<>();

	/** Stands for a lookup that returned {@code null} in {@link #resolved}. */
	private static final File UNRESOLVED = new File("");

	/**
	 * Returns the file holding the given content, from the index alone.
	 *
	 * <p>Never searches. A caller that is being asked a question while the
	 * thing it would search is still being built cannot search — see
	 * {@code AudioLibrary.indexedFileFor} for the case this exists for.</p>
	 *
	 * <p>Returns the first recorded path for the identifier that still exists, so a
	 * deleted primary resolves to the next recorded copy of the same content rather
	 * than to nothing. The recorded paths are left as they are. What is returned is
	 * remembered, and a lookup that returns something different from the previous
	 * lookup of the same identifier advances {@link #getGeneration()}, as does a
	 * read of the generation that finds a remembered answer no longer holds.</p>
	 *
	 * <p>An identifier with no recorded path is not remembered: it can only come to
	 * resolve to something by being recorded, and recording it advances the
	 * generation anyway, so remembering it would only grow what every read of the
	 * generation has to check.</p>
	 *
	 * @param identifier the content identifier
	 * @return the file, or {@code null} if the index cannot say
	 */
	public File fileFor(String identifier) { return fileFor(identifier, file -> true); }

	/**
	 * Returns the file holding the given content that a caller accepts, from the
	 * index alone: the file {@link #fileFor(String)} returns when it is accepted, and
	 * otherwise the next recorded copy that still exists and is.
	 *
	 * <p>What is remembered for {@link #getGeneration()} is what the identifier
	 * resolves to for every caller, not what this one accepts of it.</p>
	 *
	 * @param identifier the content identifier
	 * @param included   which files the caller accepts
	 * @return the file, or {@code null} if the index holds no accepted file for it
	 */
	public File fileFor(String identifier, Predicate<File> included) {
		if (identifier == null || identifier.isBlank()) return null;

		Snapshot current = snapshot;
		if (current == null || !current.paths().containsKey(identifier)) return null;

		File file = resolve(current.paths(), identifier);
		remember(identifier, file, false);
		if (file == null || included.test(file)) return file;
		return existing(current.paths(), identifier).filter(included).findFirst().orElse(null);
	}

	/**
	 * Adopts a new set of entries, one file per identifier, and records that the
	 * index moved on.
	 *
	 * @param entries where each identifier's content is
	 */
	public synchronized void replace(Map<String, File> entries) {
		publish(entries == null ? null : new Snapshot(
				entries.entrySet().stream().collect(Collectors.toUnmodifiableMap(
						Map.Entry::getKey, e -> List.of(e.getValue()))), Map.of(), true), true);
	}

	/**
	 * Starts a new index, which replaces this one when {@link Builder#install()
	 * installed}. Used for a full walk of a library, which records every provider
	 * it finds.
	 *
	 * @return an empty builder for this index
	 */
	public Builder builder() { return new Builder(null, true); }

	/**
	 * Indexes a single file as the content of {@code identifier}, so a reader
	 * finds it from now on rather than only once the whole index is rebuilt —
	 * which, for a large library, is many minutes away. A blank identifier or a
	 * file that is not there indexes nothing. An identifier that already resolves
	 * to a file goes on resolving to it, and the given file is recorded as a further
	 * copy of that content; once every file recorded for it is gone (deleted, or the
	 * same content moved to a new path) the given file is what it resolves to, so
	 * the promised lookup keeps working. Any other identifier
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

		Builder updated = new Builder(snapshot, isComplete());
		boolean changed = updated.place(identifier, file);
		publish(updated.snapshot(), changed);
	}

	/**
	 * Forgets a file, for a caller that knows it was deleted or moved, so the index
	 * stops recording it now rather than at the next rebuild. When the file was what
	 * its identifier resolved to, whether as the first path recorded or because those
	 * before it are gone, the next recorded copy that still exists takes its place, and
	 * the identifier is dropped if none does; only then does the generation advance.
	 *
	 * @param file the file to forget
	 */
	public synchronized void forget(File file) {
		if (file == null || snapshot == null) return;

		Builder updated = new Builder(snapshot, isComplete());
		boolean changed = updated.detach(updated.sameFile(file, canonicalForm(file)), null);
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
				.map(e -> new ContentGroup(e.getKey(), existing(current.paths(), e.getKey())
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

		return existing(current.paths(), identifier).toList();
	}

	/**
	 * Publishes a snapshot, advancing the generation when what an identifier
	 * resolves to changed. Lookups remembered before an advance are forgotten: whatever was
	 * derived from them is out of date anyway.
	 */
	private synchronized void publish(Snapshot updated, boolean advance) {
		this.snapshot = updated;
		if (advance) {
			resolved.clear();
			advance();
		}
	}

	/**
	 * Advances the generation because what a lookup returns has changed. This is
	 * the only place the generation moves. A change to the entries
	 * ({@link #publish}) also forgets the remembered lookups; a change noticed on
	 * disk ({@link #remember}) does not, because the remembered lookups then
	 * already hold the new answers. It takes no lock, so it can be called while
	 * {@link #resolved} is being updated.
	 */
	private void advance() {
		generation.incrementAndGet();
	}

	/**
	 * Advances the generation once if any lookup remembered since the entries last
	 * changed would now return something else, and remembers the new answers. Only those
	 * identifiers are checked, one existence check each for an identifier whose
	 * primary is still there, and no lock is held while they are checked.
	 */
	private void noticeResolutionChanges() {
		Snapshot current = snapshot;
		boolean advanced = false;

		for (String identifier : resolved.keySet()) {
			advanced = remember(identifier, current == null ? null : resolve(current.paths(), identifier), advanced);
		}
	}

	/**
	 * Remembers what a lookup of the identifier returns now and, when that differs
	 * from what was remembered for it, {@link #advance() advances} the generation
	 * unless the caller already has. The advance happens within the same update of
	 * {@link #resolved}, so a reader that sees the new answer remembered also sees
	 * the generation it moved to: a concurrent {@link #getGeneration()} can never
	 * find the change already remembered and report the generation from before it.
	 *
	 * <p>Racing a {@link #publish} can leave an answer from the entries it replaced
	 * remembered. That can only advance the generation once more than was needed,
	 * never leave a change unreported.</p>
	 *
	 * @param identifier the content identifier
	 * @param file       what it resolves to, or {@code null} for nothing
	 * @param advanced   whether the caller has already advanced the generation for
	 *                   a change it noticed in the same check
	 * @return whether the generation has been advanced, by this call or before it
	 */
	private boolean remember(String identifier, File file, boolean advanced) {
		File answer = file == null ? UNRESOLVED : file;
		AtomicBoolean moved = new AtomicBoolean(advanced);
		resolved.compute(identifier, (id, previous) -> {
			if (previous != null && !previous.equals(answer) && !moved.getAndSet(true)) advance();
			return answer;
		});
		return moved.get();
	}

	/**
	 * Returns those of the paths recorded for the identifier that still exist, in
	 * the order lookups try them.
	 *
	 * @param paths      every path recorded for each identifier
	 * @param identifier the content identifier
	 * @return the recorded paths that still exist
	 */
	private static Stream<File> existing(Map<String, List<File>> paths, String identifier) {
		return paths.getOrDefault(identifier, List.of()).stream().filter(File::isFile);
	}

	/**
	 * Returns what a lookup of the identifier returns: the first path recorded for
	 * it that still exists, or {@code null} if none does. This is the one definition
	 * of what an identifier resolves to, for a published index and for one under
	 * construction alike.
	 *
	 * @param paths      every path recorded for each identifier
	 * @param identifier the content identifier
	 * @return the file, or {@code null}
	 */
	private static File resolve(Map<String, List<File>> paths, String identifier) {
		return existing(paths, identifier).findFirst().orElse(null);
	}

	/**
	 * Returns the canonical form of a file, or the file itself when it cannot be
	 * resolved.
	 */
	private static File canonicalForm(File file) {
		try {
			return file.getCanonicalFile();
		} catch (IOException e) {
			return file;
		}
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
	 * Returns whether the index was built as a whole, from a {@link #builder() walk} or
	 * by {@link #replace}, since it was last {@link #clear() cleared}. An index started
	 * by {@link #put} alone holds only the files put into it, so what it does not hold
	 * (a further copy, for example) is not known to be absent.
	 *
	 * @return whether the entries cover everything the index was built from
	 */
	public boolean isComplete() {
		Snapshot current = snapshot;
		return current != null && current.complete();
	}

	/**
	 * Returns how many times what a lookup of this index returns has changed:
	 * by recording, forgetting or replacing entries, and by a recorded file being
	 * deleted or restored on disk while the index was not told.
	 *
	 * <p>A change on disk is noticed for the identifiers looked up with
	 * {@link #fileFor} since the entries last changed: reading the generation checks
	 * that each of them would still resolve as it last did, and advances the
	 * generation once if any would not. A derivation that reads the generation,
	 * looks identifiers up with {@link #fileFor}, and compares the generation later
	 * is therefore told when a file it was given has since gone.</p>
	 *
	 * <p>The generation says nothing about the {@link ContentGroups} view. Recording
	 * or losing a further copy changes {@link #filesFor} and {@link #duplicateGroups}
	 * without changing what a lookup returns, so their answers are read again when
	 * they are needed rather than kept against a generation.</p>
	 *
	 * <p>The check costs one existence test per identifier looked up since the
	 * entries last changed, so a read after most of a large library has been
	 * looked up is proportional to the library's size.</p>
	 *
	 * @return the current generation
	 */
	public long getGeneration() {
		if (!resolved.isEmpty()) noticeResolutionChanges();
		return generation.get();
	}

	/**
	 * Returns how many identifiers are indexed, or {@code -1} when there is no
	 * index.
	 *
	 * @return the number of entries, or {@code -1}
	 */
	public int size() {
		Snapshot current = snapshot;
		return current == null ? -1 : current.paths().size();
	}

	/**
	 * The index at one moment: every path recorded for each identifier, in the order
	 * lookups try them. The maps, and every list, are unmodifiable, and they are
	 * published together so a reader never sees one updated without the other.
	 *
	 * @param paths     every file recorded for each identifier, never an empty list
	 * @param canonical the canonical form of each recorded path that was recorded
	 *                  in another form
	 * @param complete  whether the entries came from building the index as a whole
	 */
	private record Snapshot(Map<String, List<File>> paths, Map<File, File> canonical, boolean complete) { }

	/**
	 * An index under construction, which replaces the index it was obtained from
	 * when {@link #install() installed}. Nothing may be recorded after that.
	 */
	public final class Builder {
		/** Every path recorded for each identifier, in the order lookups try them. */
		private final Map<String, List<File>> paths;

		/** The canonical form of each recorded path that was recorded in another form. */
		private final Map<File, File> canonical;

		/** What the index held when this builder was created. */
		private final Snapshot before = ContentIndex.this.snapshot;

		/** Whether the entries, once recorded, cover everything the index is built from. */
		private final boolean complete;

		/**
		 * Creates a builder holding a copy of the given snapshot.
		 *
		 * @param from     the snapshot to start from, or {@code null} to start empty
		 * @param complete whether the resulting index is {@link ContentIndex#isComplete() complete}
		 */
		private Builder(Snapshot from, boolean complete) {
			this.complete = complete;
			this.paths = new HashMap<>();
			this.canonical = from == null ? new HashMap<>() : new HashMap<>(from.canonical());
			if (from != null) from.paths().forEach((id, files) -> paths.put(id, new ArrayList<>(files)));
		}

		/**
		 * Returns a test for whether a recorded path names the given file: as given,
		 * in canonical form (the form a library walk records), or through the
		 * canonical form remembered for a path recorded in another form. So a file
		 * is never recorded as two copies of itself, however each was spelled, and
		 * no recorded path is resolved again to find out.
		 *
		 * @param file     the file
		 * @param resolved its canonical form, from {@link ContentIndex#canonicalForm}
		 * @return the test
		 */
		private Predicate<File> sameFile(File file, File resolved) {
			return recorded -> recorded.equals(file) || recorded.equals(resolved)
					|| resolved.equals(canonical.get(recorded));
		}

		/**
		 * Returns the canonical form of a file about to be recorded, remembering it when
		 * the file is spelled another way so {@link #sameFile} can recognise it later.
		 *
		 * @param file the file
		 * @return its canonical form
		 */
		private File rememberCanonical(File file) {
			File resolved = canonicalForm(file);
			if (!resolved.equals(file)) canonical.put(file, resolved);
			return resolved;
		}

		/**
		 * Records where a provider's content is, if it is anywhere, applying the same
		 * rule for what can be indexed as {@link ContentIndex#put}. The first path
		 * recorded for an identifier is the one it resolves to; later ones are kept
		 * as copies of that content. A file already recorded for the identifier under
		 * another spelling is not recorded again.
		 *
		 * @param provider the provider whose content is being recorded
		 * @return the provider's content identifier, which may be {@code null}
		 */
		public String record(FileWaveDataProvider provider) {
			String identifier = provider.getIdentifier();
			File file = new File(provider.getKey());
			if (indexable(identifier, file)) add(identifier, file, sameFile(file, rememberCanonical(file)));
			return identifier;
		}

		/**
		 * Returns whether anything has been recorded for the identifier.
		 *
		 * @param identifier the content identifier
		 * @return true if the identifier is recorded
		 */
		public boolean contains(String identifier) { return paths.containsKey(identifier); }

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
		 * and records that the index moved on. A file {@link ContentIndex#put} into the
		 * index since this builder was created is kept, because the walk may have passed
		 * its folder before it was written.
		 *
		 * @return the number of identifiers indexed
		 */
		public int install() {
			synchronized (ContentIndex.this) {
				keepAddedSince();
				publish(snapshot(), true);
				return paths.size();
			}
		}

		/** Records the files indexed since this builder was created that it has not recorded itself. */
		private void keepAddedSince() {
			Snapshot current = ContentIndex.this.snapshot;
			if (current == null || current == before) return;

			current.paths().forEach((identifier, files) -> {
				List<File> earlier = before == null ? List.of() : before.paths().getOrDefault(identifier, List.of());
				files.stream().filter(file -> !earlier.contains(file))
						.filter(file -> !paths.getOrDefault(identifier, List.of()).contains(file))
						.filter(file -> indexable(identifier, file))
						.forEach(file -> place(identifier, file));
			});
		}

		/**
		 * Records an indexable file as the content of {@code identifier} following the
		 * rules of {@link ContentIndex#put}: the file leaves every other identifier, and
		 * becomes what this one resolves to only when it resolves to nothing.
		 *
		 * @param identifier the content identifier
		 * @param file       the file holding that content
		 * @return whether what any identifier resolves to changed
		 */
		private boolean place(String identifier, File file) {
			Predicate<File> same = sameFile(file, rememberCanonical(file));
			boolean moved = detach(same, identifier);
			boolean replaced = resolve(paths, identifier) == null;
			if (replaced) {
				promote(identifier, file, same);
			} else {
				add(identifier, file, same);
			}

			return moved || replaced;
		}

		/** Records a file for the identifier after any already recorded, unless {@code same} matches one of them. */
		private void add(String identifier, File file, Predicate<File> same) {
			List<File> files = paths.computeIfAbsent(identifier, id -> new ArrayList<>());
			if (files.stream().noneMatch(same)) files.add(file);
		}

		/** Makes the file what the identifier resolves to, replacing any path {@code same} matches. */
		private void promote(String identifier, File file, Predicate<File> same) {
			List<File> files = paths.computeIfAbsent(identifier, id -> new ArrayList<>());
			files.removeIf(same);
			files.add(0, file);
		}

		/**
		 * Removes the paths {@code same} matches from every identifier except
		 * {@code except}, dropping an identifier that has no existing copy left.
		 *
		 * <p>What an identifier resolves to changes when no path recorded before the
		 * removed one still exists. The removed file itself counts as having been there,
		 * because it is usually deleted before the index is told to forget it.</p>
		 *
		 * @return whether what any identifier resolves to changed
		 */
		private boolean detach(Predicate<File> same, String except) {
			boolean changed = false;

			for (String identifier : new ArrayList<>(paths.keySet())) {
				List<File> files = paths.get(identifier);
				if (identifier.equals(except) || files.stream().noneMatch(same)) continue;

				File current = files.stream().filter(same.or(File::isFile)).findFirst().orElseThrow();
				files.removeIf(same);
				if (!same.test(current)) continue;

				changed = true;
				if (resolve(paths, identifier) == null) paths.remove(identifier);
			}

			return changed;
		}

		/**
		 * Returns an unmodifiable copy of what has been recorded, remembering
		 * canonical forms only for paths that are still recorded.
		 */
		private Snapshot snapshot() {
			Map<File, File> kept = new HashMap<>();
			paths.values().forEach(files -> files.forEach(file -> {
				File resolved = canonical.get(file);
				if (resolved != null) kept.put(file, resolved);
			}));

			return new Snapshot(paths.entrySet().stream()
					.collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, e -> List.copyOf(e.getValue()))),
					Map.copyOf(kept), complete);
		}
	}
}
