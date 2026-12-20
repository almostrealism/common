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

package org.almostrealism.music.pattern;

import io.almostrealism.error.Try;

import org.almostrealism.audio.AudioTestFeatures;
import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.audio.tone.Scale;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.Heap;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.music.arrange.AudioSceneContext;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.music.data.ParameterSet;
import org.almostrealism.music.midi.MidiNoteEvent;
import org.almostrealism.music.notes.FileNoteSource;
import org.almostrealism.music.notes.NoteAudioChoice;
import org.almostrealism.music.notes.PatternNote;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleUnaryOperator;
import java.util.stream.Collectors;

/**
 * Tests for the structural behaviour of {@link PatternLayerManager}: its settings,
 * the explicit-element path, note spacing, MIDI export, and the deterministic
 * growth of its layer hierarchy when every selection function is fixed.
 */
public class PatternLayerManagerTest extends TestSuiteBase implements AudioTestFeatures {

	/**
	 * Creates a manager on channel 0 over the given choices.
	 *
	 * @param choices  the available note choices
	 * @param measures the pattern duration
	 * @param melodic  whether the pattern is melodic
	 * @return the manager
	 */
	private static PatternLayerManager manager(List<NoteAudioChoice> choices, double measures,
											   boolean melodic) {
		return new PatternLayerManager(choices, new ProjectedGenome(8).addChromosome(),
				0, measures, melodic);
	}

	/**
	 * Creates a percussive element with a three-layer note at the given position.
	 *
	 * @param position    the position in measures
	 * @param repetitions the repeat count
	 * @return the element
	 */
	private static PatternElement hit(double position, int repetitions) {
		PatternElement element = new PatternElement(new PatternNote(0.1, 0.5, 0.9), position);
		element.setRepeatCount(repetitions);
		element.setRepeatDuration(0.5);
		return element;
	}

	/**
	 * Creates a percussive choice backed by a short generated sample on channel 0.
	 *
	 * @return the choice
	 */
	private NoteAudioChoice percussion() {
		return percussion("Percussion");
	}

	/**
	 * Creates a named percussive choice backed by a short generated sample on channel 0.
	 *
	 * @param name the choice name
	 * @return the choice
	 */
	private NoteAudioChoice percussion(String name) {
		NoteAudioChoice choice = NoteAudioChoice.fromSource(name,
				new FileNoteSource(getNamedTestWavPath("plm_hit.wav", 220.0, 0.25, true),
						WesternChromatic.C1), 0, 9, false);
		choice.setTuning(new DefaultKeyboardTuning());
		return choice;
	}

	/**
	 * Returns the positions of the given elements, sorted.
	 *
	 * @param elements the elements
	 * @return sorted positions
	 */
	private static List<Double> sortedPositions(List<PatternElement> elements) {
		return elements.stream().map(PatternElement::getPosition).sorted().collect(Collectors.toList());
	}

	/** A new manager uses the documented defaults and reports them through its settings. */
	@Test(timeout = 60000)
	public void settingsReflectConfiguration() {
		PatternLayerManager plm = manager(List.of(), 4.0, true);

		PatternLayerManager.Settings settings = plm.getSettings();
		Assert.assertEquals(0, settings.getChannel());
		Assert.assertEquals(4.0, settings.getDuration(), 0.0);
		Assert.assertTrue(settings.isMelodic());
		Assert.assertEquals(ScaleTraversalStrategy.CHORD, settings.getScaleTraversalStrategy());
		Assert.assertEquals(1, settings.getScaleTraversalDepth());
		Assert.assertEquals(0.0625, settings.getMinLayerScale(), 0.0);
		Assert.assertEquals(0, settings.getLayerCount());
		Assert.assertSame(plm.getElementFactory(), settings.getElementFactory());
		Assert.assertNotNull(settings.getFactorySelection());
		Assert.assertNotNull(settings.getActiveSelection());
		Assert.assertEquals(1.0, plm.getSeedBiasAdjustment(), 0.0);
	}

	/** Applying settings replaces the configuration; absent selection functions are kept. */
	@Test(timeout = 60000)
	public void settingsAreApplied() {
		PatternLayerManager plm = manager(List.of(), 4.0, true);
		PatternElementFactory originalFactory = plm.getElementFactory();

		PatternLayerManager.Settings settings = new PatternLayerManager.Settings();
		settings.setChannel(3);
		settings.setDuration(8.0);
		settings.setMelodic(false);
		settings.setScaleTraversalStrategy(ScaleTraversalStrategy.SEQUENCE);
		settings.setScaleTraversalDepth(4);
		settings.setMinLayerScale(0.5);
		plm.setSettings(settings);

		Assert.assertEquals(3, plm.getChannel());
		Assert.assertEquals(8.0, plm.getDuration(), 0.0);
		Assert.assertFalse(plm.isMelodic());
		Assert.assertEquals(ScaleTraversalStrategy.SEQUENCE, plm.getScaleTraversalStrategy());
		Assert.assertEquals(4, plm.getScaleTraversalDepth());
		Assert.assertEquals(0.5, plm.getMinLayerScale(), 0.0);
		Assert.assertSame("a null factory in the settings keeps the current one",
				originalFactory, plm.getElementFactory());

		PatternElementFactory factory = new PatternElementFactory();
		settings.setElementFactory(factory);
		plm.setSettings(settings);
		Assert.assertSame(factory, plm.getElementFactory());

		settings.setLayers(List.of(new ParameterSet(),
				new ParameterSet()));
		Assert.assertEquals(2, settings.getLayerCount());
		settings.setLayers(null);
		Assert.assertEquals("null layers leave the count unchanged", 2, settings.getLayerCount());
	}

	/** A negative layer count is rejected without changing the manager. */
	@Test(timeout = 60000)
	public void negativeLayerCountIsRejected() {
		PatternLayerManager plm = manager(List.of(), 4.0, false);

		try {
			plm.setLayerCount(-1);
			Assert.fail("negative layer counts are invalid");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage().contains("-1"));
		}

		Assert.assertEquals(0, plm.getLayerCount());
		Assert.assertEquals(0, plm.depth());
	}

	/**
	 * Explicit elements replace the hierarchy with a single root owned by the given
	 * choice, copied so later changes to the caller's list have no effect.
	 */
	@Test(timeout = 60000)
	public void explicitElementsFormSingleRoot() {
		PatternLayerManager plm = manager(List.of(), 4.0, false);
		NoteAudioChoice choice = new NoteAudioChoice("explicit");
		List<PatternElement> elements = new ArrayList<>(List.of(hit(0.0, 1), hit(1.0, 2), hit(3.0, 1)));

		plm.setExplicitElements(choice, elements);
		elements.clear();

		Assert.assertEquals(1, plm.getLayerCount());
		Assert.assertEquals(1, plm.rootCount());
		Assert.assertEquals(1, plm.depth());
		Assert.assertEquals(List.of(0.0, 1.0), sortedPositions(plm.getAllElements(0.0, 2.0)));

		Map<NoteAudioChoice, List<PatternElement>> byChoice = plm.getAllElementsByChoice(0.0, 4.0);
		Assert.assertEquals(1, byChoice.size());
		Assert.assertEquals(3, byChoice.get(choice).size());

		plm.clear();
		Assert.assertEquals(0, plm.depth());
		Assert.assertTrue(plm.getAllElements(0.0, 4.0).isEmpty());
	}

	/**
	 * The next note position is the earliest later onset among elements with an
	 * onset at or after the query, including their repetitions, or the pattern
	 * duration when no later note exists.
	 */
	@Test(timeout = 60000)
	public void nextNotePositionIncludesRepetitions() {
		PatternLayerManager plm = manager(List.of(), 4.0, false);
		plm.setExplicitElements(new NoteAudioChoice("explicit"),
				List.of(hit(0.0, 1), hit(1.0, 2), hit(3.0, 1)));

		Assert.assertEquals(1.0, plm.nextNotePosition(0.0), 0.0);
		Assert.assertEquals("the repetition of the element at 1.0", 1.5, plm.nextNotePosition(1.0), 0.0);
		Assert.assertEquals(3.0, plm.nextNotePosition(1.5), 0.0);
		Assert.assertEquals("nothing follows the last note", 4.0, plm.nextNotePosition(3.0), 0.0);
	}

	/**
	 * A repetition is found even when the element's base position precedes the
	 * query: from {@code 1.2}, the element at {@code 1.0} repeating at {@code 1.5}
	 * supplies the next onset, rather than the following element at {@code 3.0}.
	 */
	@Test(timeout = 60000)
	public void nextNotePositionFindsRepetitionOfEarlierElement() {
		PatternLayerManager plm = manager(List.of(), 4.0, false);
		plm.setExplicitElements(new NoteAudioChoice("explicit"),
				List.of(hit(0.0, 1), hit(1.0, 2), hit(3.0, 1)));

		Assert.assertEquals(1.5, plm.nextNotePosition(1.2), 0.0);
		Assert.assertEquals(3.0, plm.nextNotePosition(1.6), 0.0);
	}

	/**
	 * The snapshot lookup used by streaming renders answers every query exactly as
	 * {@link PatternLayerManager#nextNotePosition(double)} does — at onsets, between
	 * them, before the first and past the duration — including the case where the
	 * only element present at the query sounds next beyond the pattern duration.
	 */
	@Test(timeout = 60000)
	public void nextNotePositionsMatchesNextNotePosition() {
		PatternElement late = hit(3.5, 2);
		late.setRepeatDuration(1.0);

		PatternLayerManager plm = manager(List.of(), 4.0, false);
		plm.setExplicitElements(new NoteAudioChoice("explicit"),
				List.of(hit(0.0, 1), hit(1.0, 2), hit(1.25, 3), hit(3.0, 1), late));

		DoubleUnaryOperator lookup = plm.nextNotePositions();
		Assert.assertEquals(1.0, lookup.applyAsDouble(0.0), 0.0);
		Assert.assertEquals(1.25, lookup.applyAsDouble(1.0), 0.0);
		Assert.assertEquals(3.0, lookup.applyAsDouble(2.25), 0.0);
		Assert.assertEquals("the repetition of the element at 3.5 lies past the duration",
				4.5, lookup.applyAsDouble(3.5), 0.0);
		Assert.assertEquals(4.0, lookup.applyAsDouble(3.75), 0.0);
		Assert.assertEquals(4.0, lookup.applyAsDouble(5.0), 0.0);

		for (int i = -4; i <= 24; i++) {
			double position = i * 0.25;
			Assert.assertEquals("position " + position, plm.nextNotePosition(position),
					lookup.applyAsDouble(position), 0.0);
		}
	}

	/**
	 * MIDI export emits one event per repetition of each element within the pattern,
	 * sorted by onset, on the drum instrument for percussive patterns, and shifted
	 * by the requested offset.
	 */
	@Test(timeout = 60000)
	public void midiExportCoversPatternDuration() {
		PatternLayerManager plm = manager(List.of(), 2.0, false);
		plm.setExplicitElements(new NoteAudioChoice("explicit"),
				List.of(hit(1.0, 2), hit(0.0, 1), hit(2.5, 1)));

		int measureFrames = 2 * OutputLine.sampleRate;
		AudioSceneContext context = new AudioSceneContext();
		context.setMeasures(4);
		context.setFrames(4 * measureFrames);
		context.setFrameForPosition(pos -> (int) (pos * measureFrames));
		context.setTimeForDuration(d -> d * 2.0);
		context.setScaleForPosition(pos -> Scale.of(WesternChromatic.C4));

		List<MidiNoteEvent> events = plm.toMidiEvents(context);
		Assert.assertEquals("the element at 2.5 lies beyond the 2-measure pattern",
				List.of(0L, 200L, 300L),
				events.stream().map(MidiNoteEvent::getOnset).collect(Collectors.toList()));
		events.forEach(e -> {
			Assert.assertEquals(60, e.getPitch());
			Assert.assertEquals(MidiNoteEvent.DRUM_INSTRUMENT, e.getInstrument());
		});

		Assert.assertEquals(List.of(400L, 600L, 700L),
				plm.toMidiEvents(context, 2.0).stream().map(MidiNoteEvent::getOnset)
						.collect(Collectors.toList()));
	}

	/**
	 * Without any usable note choices, each requested layer still adds a level to
	 * the hierarchy (with no elements), and lowering the layer count removes levels.
	 */
	@Test(timeout = 120000)
	public void layersWithoutChoicesAreEmpty() {
		PatternLayerManager plm = manager(List.of(new NoteAudioChoice("no sources")), 4.0, false);
		Assert.assertTrue("choices without valid notes are filtered out", plm.getChoices().isEmpty());
		Assert.assertNull(plm.choose(1.0, new ParameterSet()));
		Assert.assertNull(plm.getSeeds(new ParameterSet()));

		plm.setLayerCount(2);
		Assert.assertEquals(2, plm.depth());
		Assert.assertEquals(1, plm.rootCount());
		Assert.assertTrue(plm.getAllElements(0.0, 4.0).isEmpty());

		plm.setLayerCount(1);
		Assert.assertEquals(1, plm.depth());

		plm.setLayerCount(0);
		Assert.assertEquals(0, plm.depth());
		Assert.assertEquals(0, plm.rootCount());
	}

	/**
	 * Each {@code layer()} allocates one manager-owned automation parameter collection.
	 * A refresh that lowers the layer count reaches {@code clear()}, which destroys the
	 * collections referenced by the removed layers rather than leaking their native
	 * memory across the refresh.
	 */
	@Test(timeout = 120000)
	public void refreshReleasesAutomationParameterData() {
		PatternLayerManager plm = manager(List.of(new NoteAudioChoice("no sources")), 4.0, false);

		plm.setLayerCount(2);
		List<PackedCollection> allocated = new ArrayList<>(plm.getAutomationParameterData());
		Assert.assertTrue("one automation parameter collection is allocated per layer",
				allocated.size() == 2);
		allocated.forEach(c -> Assert.assertFalse("a live layer's automation parameters are not destroyed",
				c.isDestroyed()));

		plm.setLayerCount(0);

		Assert.assertTrue("the tracking list is emptied on refresh", plm.getAutomationParameterData().isEmpty());
		allocated.forEach(c -> Assert.assertTrue("the removed layers' automation parameters are released",
				c.isDestroyed()));
	}

	/**
	 * {@code destroy()} releases every manager-owned automation parameter collection and
	 * empties the tracking list, and is idempotent across a repeated teardown.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesAutomationParameterData() {
		PatternLayerManager plm = manager(List.of(new NoteAudioChoice("no sources")), 4.0, false);

		plm.setLayerCount(2);
		List<PackedCollection> allocated = new ArrayList<>(plm.getAutomationParameterData());
		Assert.assertTrue("one automation parameter collection is allocated per layer",
				allocated.size() == 2);

		plm.destroy();

		Assert.assertTrue("the tracking list is emptied on teardown", plm.getAutomationParameterData().isEmpty());
		allocated.forEach(c -> Assert.assertTrue("teardown releases the automation parameters",
				c.isDestroyed()));

		plm.destroy();
		Assert.assertTrue("a repeated teardown is a no-op", plm.getAutomationParameterData().isEmpty());
	}

	/**
	 * A cache entry whose {@code destroy()} always throws, used to simulate a manager whose
	 * note-audio cache fails during teardown. It releases its own native memory before
	 * failing, so the simulated failure does not itself leak.
	 */
	private static class FailingDestroyCollection extends PackedCollection {
		/** Allocates a single-entry collection whose teardown is rigged to fail. */
		private FailingDestroyCollection() {
			super(16);
		}

		@Override
		public void destroy() {
			super.destroy();
			throw new IllegalStateException("simulated teardown failure");
		}
	}

	/**
	 * {@code destroy()} releases the manager-owned automation parameter collections even when
	 * the note-audio cache fails to tear down. The cache is released first, so a failing
	 * cache entry previously stranded the automation parameters behind the rethrown failure;
	 * aggregating the independent releases through {@code Try.runAll} frees them
	 * regardless, and the original cache failure is the one rethrown.
	 */
	@Test(timeout = 120000)
	public void destroyReleasesAutomationParametersDespiteCacheFailure() {
		PatternLayerManager plm = manager(List.of(new NoteAudioChoice("no sources")), 4.0, false);

		plm.setLayerCount(2);
		List<PackedCollection> allocated = new ArrayList<>(plm.getAutomationParameterData());
		Assert.assertTrue("one automation parameter collection is allocated per layer",
				allocated.size() == 2);

		plm.getNoteAudioCache().put(0, null, new FailingDestroyCollection());

		try {
			plm.destroy();
			Assert.fail("destroy rethrows the cache teardown failure");
		} catch (IllegalStateException e) {
			Assert.assertEquals("simulated teardown failure", e.getMessage());
		}

		Assert.assertTrue("the automation parameter tracking list is emptied despite the cache failure",
				plm.getAutomationParameterData().isEmpty());
		allocated.forEach(c -> Assert.assertTrue(
				"the automation parameters are released despite the cache failure",
				c.isDestroyed()));
	}

	/**
	 * Building layers while a {@link Heap} is active must not make the manager-owned
	 * automation parameter collections heap aliases: an alias cannot be freed by the
	 * tracked {@code destroy()} release ({@code MemoryDataAdapter.destroy()} reports an
	 * attempt to destroy an alias and leaves the memory owned by the heap stage). The
	 * collection is long-lived (shared by every element of the layer across render
	 * stages), so {@link PatternLayerManager#layer} allocates it independently. This
	 * asserts the deterministic release still holds under an active heap: the release and
	 * assertions run while the heap is still alive, so a heap-aliased collection would
	 * report {@code isDestroyed() == false} and fail here.
	 */
	@Test(timeout = 120000)
	public void automationParameterDataIsReleasableUnderActiveHeap() {
		PatternLayerManager plm = manager(List.of(new NoteAudioChoice("no sources")), 4.0, false);

		Heap heap = new Heap(16 * 1024 * 1024);

		try {
			heap.use(() -> {
				plm.setLayerCount(2);

				List<PackedCollection> allocated = new ArrayList<>(plm.getAutomationParameterData());
				Assert.assertTrue("one automation parameter collection is allocated per layer",
						allocated.size() == 2);
				allocated.forEach(c -> Assert.assertNull(
						"a layer built under an active heap is allocated independently, not as a heap alias",
						c.getDelegate()));

				plm.destroy();

				allocated.forEach(c -> Assert.assertTrue(
						"the independently allocated automation parameters are released under an active heap",
						c.isDestroyed()));
			});
		} finally {
			heap.destroy();
		}
	}

	/**
	 * Detaching the deepest layer with {@code removeLayer()} releases exactly that
	 * layer's automation parameter collection, leaving the surviving layer's collection
	 * tracked and live, so every detachment path keeps the tracking list aligned with
	 * the active layers rather than deferring the release to teardown.
	 */
	@Test(timeout = 120000)
	public void removeLayerReleasesDetachedAutomationParameterData() {
		PatternLayerManager plm = manager(List.of(new NoteAudioChoice("no sources")), 4.0, false);

		plm.setLayerCount(2);
		List<PackedCollection> allocated = new ArrayList<>(plm.getAutomationParameterData());
		Assert.assertTrue("one automation parameter collection is allocated per layer",
				allocated.size() == 2);

		plm.removeLayer();
		Assert.assertTrue("removing a layer drops exactly its tracked collection",
				plm.getAutomationParameterData().size() == 1);
		Assert.assertTrue("the detached layer's automation parameters are released",
				allocated.get(1).isDestroyed());
		Assert.assertFalse("the surviving layer's automation parameters are retained",
				allocated.get(0).isDestroyed());
		Assert.assertSame("the surviving collection stays tracked",
				allocated.get(0), plm.getAutomationParameterData().get(0));

		plm.removeLayer();
		Assert.assertTrue("removing the last layer drops its collection too",
				plm.getAutomationParameterData().isEmpty());
		allocated.forEach(c -> Assert.assertTrue("every detached collection is released",
				c.isDestroyed()));
	}

	/**
	 * Installing explicit elements discards any genome-generated layers, so it releases
	 * the automation parameter collections those layers allocated before replacing the
	 * hierarchy. The explicit content carries no manager-allocated collection of its own.
	 */
	@Test(timeout = 120000)
	public void setExplicitElementsReleasesGeneratedAutomationParameterData() {
		PatternLayerManager plm = manager(List.of(new NoteAudioChoice("no sources")), 4.0, false);

		plm.setLayerCount(2);
		List<PackedCollection> allocated = new ArrayList<>(plm.getAutomationParameterData());
		Assert.assertTrue("one automation parameter collection is allocated per layer",
				allocated.size() == 2);

		plm.setExplicitElements(new NoteAudioChoice("explicit"), List.of(hit(0.0, 1)));

		Assert.assertTrue("installing explicit elements releases the generated collections",
				plm.getAutomationParameterData().isEmpty());
		allocated.forEach(c -> Assert.assertTrue("each generated collection is released",
				c.isDestroyed()));
		Assert.assertEquals("explicit content installs a single root layer", 1, plm.getLayerCount());
	}

	/**
	 * With every selection function fixed, the first layer seeds one root per
	 * measure and the second layer adds a note half a measure either side of every
	 * seed, discarding those before the start of the pattern. Every element carries
	 * the automation parameters of its layer.
	 */
	@Test(timeout = 180000)
	public void layersGrowDeterministically() {
		NoteAudioChoice choice = percussion();
		choice.setBias(0.5);
		choice.setGranularitySelection(ParameterizedPositionFunctionTest.constantFunction(0.5));

		PatternLayerManager plm = manager(List.of(choice), 4.0, false);
		Assert.assertEquals(List.of(choice), plm.getChoices());

		PatternElementFactory factory = new PatternElementFactory();
		factory.setNoteSelection(ParameterizedPositionFunctionTest.constantAtWholeMeasures(0.3));
		factory.setNoteLayerSelections(List.of(
				ParameterizedPositionFunctionTest.constantAtWholeMeasures(0.1),
				ParameterizedPositionFunctionTest.constantAtWholeMeasures(0.2),
				ParameterizedPositionFunctionTest.constantAtWholeMeasures(0.3)));
		plm.setElementFactory(factory);

		plm.setLayerCount(1);
		Assert.assertEquals(5, plm.rootCount());
		Assert.assertEquals("one seed per measure; the seed at 4.0 lies outside the pattern",
				List.of(0.0, 1.0, 2.0, 3.0), sortedPositions(plm.getAllElements(0.0, 4.0)));

		plm.setLayerCount(2);
		Assert.assertEquals(2, plm.depth());
		Assert.assertEquals(5, plm.rootCount());
		Assert.assertEquals(List.of(0.0, 0.5, 0.5, 1.0, 1.5, 1.5, 2.0, 2.5, 2.5, 3.0, 3.5, 3.5),
				sortedPositions(plm.getAllElements(0.0, 4.0)));

		plm.getAllElements(0.0, 4.0).forEach(e -> {
			Assert.assertNotNull(e.getAutomationParameters());
			Assert.assertEquals(PatternLayerManager.AUTOMATION_GENE_LENGTH,
					e.getAutomationParameters().getMemLength());
		});

		plm.removeLayer();
		Assert.assertEquals(1, plm.depth());
		Assert.assertEquals(4, plm.getAllElements(0.0, 4.0).size());
	}

	/**
	 * When each layer of the hierarchy is drawn from a different choice, the elements
	 * grouped by choice are keyed in layer order (the order the traversal first reaches
	 * each choice), not in the order the choices are listed and not in identity-hash
	 * order, so the render order of choices is the same in every JVM run. Each choice
	 * is admitted at exactly one layer scale: the seed at whole measures, then one
	 * choice each at half, quarter and eighth measures.
	 */
	@Test(timeout = 180000)
	public void elementsByChoiceAreKeyedInLayerOrder() {
		NoteAudioChoice seed = percussion("Seed");
		seed.setBias(0.5);
		seed.setMinScale(1.0);
		seed.setGranularitySelection(ParameterizedPositionFunctionTest.constantFunction(0.5));

		List<NoteAudioChoice> layerChoices = new ArrayList<>();
		layerChoices.add(seed);
		for (double scale : new double[] { 0.5, 0.25, 0.125 }) {
			NoteAudioChoice choice = percussion("Layer " + scale);
			choice.setSeed(false);
			choice.setBias(0.5);
			choice.setMinScale(0.75 * scale);
			choice.setMaxScale(1.25 * scale);
			layerChoices.add(choice);
		}

		List<NoteAudioChoice> listed = new ArrayList<>(layerChoices);
		Collections.reverse(listed);
		PatternLayerManager plm = manager(listed, 4.0, false);

		PatternLayerManager.Settings settings = plm.getSettings();
		settings.setFactorySelection(ParameterizedPositionFunctionTest.constantFunction(0.3));
		plm.setSettings(settings);

		PatternElementFactory factory = new PatternElementFactory();
		factory.setNoteSelection(ParameterizedPositionFunctionTest.constantAtWholeMeasures(0.3));
		factory.setNoteLayerSelections(List.of(
				ParameterizedPositionFunctionTest.constantAtWholeMeasures(0.1),
				ParameterizedPositionFunctionTest.constantAtWholeMeasures(0.2),
				ParameterizedPositionFunctionTest.constantAtWholeMeasures(0.3)));
		plm.setElementFactory(factory);

		plm.setLayerCount(4);
		Assert.assertEquals(4, plm.depth());

		Map<NoteAudioChoice, List<PatternElement>> byChoice = plm.getAllElementsByChoice(0.0, 4.0);
		Assert.assertEquals(layerChoices, new ArrayList<>(byChoice.keySet()));
		Assert.assertEquals(List.of(0.0, 1.0, 2.0, 3.0), sortedPositions(byChoice.get(seed)));
	}

	/** Channel and destination bookkeeping only registers the manager's own channel. */
	@Test(timeout = 60000)
	public void destinationRegistersOwnChannelOnly() {
		PatternLayerManager plm = manager(List.of(), 4.0, false);
		plm.setChannel(2);

		AudioSceneContext context = new AudioSceneContext();
		plm.updateDestination(context);
		Assert.assertNull("no channels means nothing is registered", plm.getDestination());

		PackedCollection destination = new PackedCollection(16);
		context.setDestination(destination);
		context.setChannels(List.of(
				new ChannelInfo(2, ChannelInfo.Voicing.MAIN, ChannelInfo.StereoChannel.LEFT),
				new ChannelInfo(2, ChannelInfo.Voicing.WET, ChannelInfo.StereoChannel.RIGHT),
				new ChannelInfo(5, ChannelInfo.Voicing.MAIN, ChannelInfo.StereoChannel.LEFT)));
		plm.updateDestination(context);

		Assert.assertEquals(2, plm.getDestination().size());
		Assert.assertSame(destination, plm.getDestination().get(
				new ChannelInfo(ChannelInfo.Voicing.WET, ChannelInfo.StereoChannel.RIGHT)));
		Assert.assertNull(plm.getDestination().get(
				new ChannelInfo(ChannelInfo.Voicing.MAIN, ChannelInfo.StereoChannel.RIGHT)));

		BatchedPatternLayerRenderer renderer = plm.getBatchedLayerRenderer();
		Assert.assertSame("the batched renderer is created once", renderer, plm.getBatchedLayerRenderer());
		Assert.assertEquals(OutputLine.sampleRate, renderer.getSampleRate());
	}

	/**
	 * A render operation built by {@link PatternLayerManager#sum} runs while the manager
	 * is live, but once the manager is {@link PatternLayerManager#destroy() destroyed} —
	 * which releases its automation parameter collections and batched renderer — running
	 * the operation throws {@link IllegalStateException} rather than rendering against the
	 * released memory. This closes the window the {@link PatternSystemManager#sum}
	 * generation guard leaves open: a render-ahead tick can pass that guard and only then
	 * have the owning thread destroy this manager through {@link PatternSystemManager#clear()}.
	 * The manager's {@code renderLock} makes the check and the teardown mutually exclusive,
	 * so the operation either completes before the teardown or observes it and refuses to run.
	 */
	@Test(timeout = 60000)
	public void renderOperationIsRejectedAfterManagerDestroyed() {
		PatternLayerManager plm = manager(List.of(), 2.0, false);
		AudioSceneContext context = emptyRenderContext();

		Runnable render = plm.sum(() -> context, ChannelInfo.Voicing.MAIN,
				ChannelInfo.StereoChannel.LEFT, () -> 0, context.getFrames()).get();

		// An empty manager renders silence while live, exercising the live path without audio.
		render.run();

		plm.destroy();

		try {
			render.run();
			Assert.fail("a render operation built before destroy() must be rejected afterwards");
		} catch (IllegalStateException expected) {
			Assert.assertTrue("the rejection explains the operation is stale",
					expected.getMessage().contains("stale"));
		}
	}

	/**
	 * Teardown on the owning thread waits for a render already in progress on another
	 * thread (a render-ahead producer) instead of releasing the manager's caches and
	 * automation data underneath it.
	 *
	 * <p>The render is held inside {@link PatternLayerManager#sum} deterministically: its
	 * context supplier, which the render consults after taking the manager's render lock,
	 * blocks on a latch. While it is held, a {@link PatternLayerManager#destroy()} on a
	 * second thread must be blocked on that lock; once the render is released it completes
	 * normally, the teardown then runs, and the operation is rejected from then on.</p>
	 *
	 * @throws InterruptedException if the test thread is interrupted while waiting
	 */
	@Test(timeout = 60000)
	public void destroyWaitsForInFlightRender() throws InterruptedException {
		PatternLayerManager plm = manager(List.of(), 2.0, false);
		AudioSceneContext context = emptyRenderContext();

		CountDownLatch rendering = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		Runnable render = plm.sum(() -> {
					rendering.countDown();
					awaitLatch(release);
					return context;
				}, ChannelInfo.Voicing.MAIN, ChannelInfo.StereoChannel.LEFT,
				() -> 0, context.getFrames()).get();

		AtomicReference<Throwable> renderFailure = new AtomicReference<>();
		Thread renderer = new Thread(() -> {
			try {
				render.run();
			} catch (Throwable t) {
				renderFailure.set(t);
			}
		}, "render-under-test");
		renderer.start();
		Assert.assertTrue("the render should reach its context lookup",
				rendering.await(30, TimeUnit.SECONDS));

		Thread destroyer = new Thread(plm::destroy, "destroy-under-test");
		destroyer.start();
		awaitState(destroyer, Thread.State.BLOCKED);
		Assert.assertTrue("destroy() must wait while a render is in flight", destroyer.isAlive());

		release.countDown();
		renderer.join(30000);
		destroyer.join(30000);
		Assert.assertFalse("the render should have finished", renderer.isAlive());
		Assert.assertFalse("destroy() should have finished", destroyer.isAlive());
		Assert.assertNull("the in-flight render must complete against live state",
				renderFailure.get());

		try {
			render.run();
			Assert.fail("the operation must be rejected once the teardown has run");
		} catch (IllegalStateException expected) {
			Assert.assertTrue(expected.getMessage().contains("stale"));
		}
	}

	/**
	 * Builds a four-measure render context with two-second measures and no channels, for
	 * render-lifecycle tests that do not need audio.
	 *
	 * @return the context
	 */
	private static AudioSceneContext emptyRenderContext() {
		int measureFrames = 2 * OutputLine.sampleRate;
		AudioSceneContext context = new AudioSceneContext();
		context.setMeasures(4);
		context.setFrames(4 * measureFrames);
		context.setFrameForPosition(pos -> (int) (pos * measureFrames));
		context.setTimeForDuration(d -> d * 2.0);
		context.setScaleForPosition(pos -> Scale.of(WesternChromatic.C4));
		return context;
	}

	/**
	 * Waits on the latch, converting an interrupt into a failure of the waiting render.
	 *
	 * @param latch the latch to await
	 */
	private static void awaitLatch(CountDownLatch latch) {
		try {
			if (!latch.await(30, TimeUnit.SECONDS)) {
				throw new IllegalStateException("latch was not released");
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(e);
		}
	}

	/**
	 * Waits until the thread reaches the given state, failing after thirty seconds.
	 *
	 * @param thread the thread to observe
	 * @param state  the state to wait for
	 * @throws InterruptedException if the test thread is interrupted while waiting
	 */
	private static void awaitState(Thread thread, Thread.State state) throws InterruptedException {
		long deadline = System.currentTimeMillis() + 30000;
		while (thread.getState() != state) {
			Assert.assertTrue("thread " + thread.getName() + " did not reach " + state
					+ " (state " + thread.getState() + ")", System.currentTimeMillis() < deadline);
			Thread.sleep(10);
		}
	}
}
