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

package org.almostrealism.studio.arrange.test;

import org.almostrealism.audio.line.OutputLine;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;
import org.almostrealism.heredity.Chromosome;
import org.almostrealism.heredity.ProjectedChromosome;
import org.almostrealism.heredity.ProjectedGenome;
import org.almostrealism.music.arrange.ChannelSection;
import org.almostrealism.music.data.ChannelInfo;
import org.almostrealism.studio.arrange.SceneSection;
import org.almostrealism.studio.arrange.SceneSectionManager;
import org.almostrealism.time.Frequency;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;
import java.util.stream.IntStream;

/**
 * Pins the section-registration bookkeeping of {@link SceneSectionManager}: wet-channel
 * configuration round-trips, {@link SceneSectionManager#getSections()} exposes an unmodifiable
 * view, {@link SceneSectionManager#addSection(int, int)} creates a section at the requested
 * position/length and draws the next chromosome each time, {@link
 * SceneSectionManager#getChannelSections(ChannelInfo)} gathers one channel section per registered
 * section, and {@link SceneSectionManager#removeSection(int)} drops a section. No computation
 * graph is evaluated — only the manager's section accounting is exercised.
 */
public class SceneSectionManagerTest extends TestSuiteBase {

	/** Single pattern channel keeps gene allocation small while still exercising the paths. */
	private static final int CHANNELS = 1;

	/**
	 * Builds a manager backed by a fresh genome with the requested number of per-section
	 * chromosomes and a fixed tempo/measure duration.
	 *
	 * @param sectionCapacity the number of sections that can be added (one chromosome each)
	 * @return the prepared manager
	 */
	private SceneSectionManager manager(int sectionCapacity) {
		ProjectedGenome genome = new ProjectedGenome(512);
		List<ProjectedChromosome> chromosomes = new ArrayList<>();
		for (int i = 0; i < sectionCapacity; i++) {
			chromosomes.add(genome.addChromosome());
		}
		return new SceneSectionManager(chromosomes, CHANNELS,
				() -> Frequency.forBPM(120.0), () -> 2.0, OutputLine.sampleRate);
	}

	/**
	 * Wet-channel configuration starts empty and must round-trip through the setter, since the
	 * channel-section factory reads it to decide which channels get filter processing.
	 */
	@Test(timeout = 60000)
	public void wetChannelsRoundTrip() {
		SceneSectionManager manager = manager(0);
		Assert.assertTrue("wet channels start empty", manager.getWetChannels().isEmpty());

		manager.setWetChannels(List.of(0, 2));
		Assert.assertEquals(List.of(0, 2), manager.getWetChannels());
	}

	/**
	 * The {@link SceneSectionManager#DEFAULT_REPEAT_CHANNELS} predicate selects every channel
	 * except channel 5, which is the arrangement's non-looping channel.
	 */
	@Test(timeout = 60000)
	public void defaultRepeatChannelsExcludesChannelFive() {
		Assert.assertFalse("channel 5 does not loop",
				SceneSectionManager.DEFAULT_REPEAT_CHANNELS.test(5));
		Assert.assertTrue("channel 0 loops", SceneSectionManager.DEFAULT_REPEAT_CHANNELS.test(0));
		Assert.assertTrue("channel 4 loops", SceneSectionManager.DEFAULT_REPEAT_CHANNELS.test(4));
	}

	/**
	 * {@link SceneSectionManager#getSections()} must expose the live section list as an
	 * unmodifiable view, so callers cannot mutate the manager's state behind its back.
	 */
	@Test(timeout = 60000)
	public void getSectionsIsUnmodifiable() {
		SceneSectionManager manager = manager(1);
		Assert.assertTrue("no sections before any are added", manager.getSections().isEmpty());
		try {
			manager.getSections().add(null);
			Assert.fail("the section view must be unmodifiable");
		} catch (UnsupportedOperationException expected) {
			// expected
		}
	}

	/**
	 * Each {@link SceneSectionManager#addSection(int, int)} registers a section at the requested
	 * position and length and appends it, and the per-channel gather returns one channel section
	 * per registered section carrying that section's position.
	 */
	@Test(timeout = 120000)
	public void addSectionRegistersPositionedSections() {
		SceneSectionManager manager = manager(2);

		SceneSection first = manager.addSection(0, 4);
		Assert.assertEquals("first section position", 0, first.getPosition());
		Assert.assertEquals("first section length", 4, first.getLength());
		Assert.assertEquals(1, manager.getSections().size());

		SceneSection second = manager.addSection(4, 8);
		Assert.assertEquals("second section position", 4, second.getPosition());
		Assert.assertEquals("second section length", 8, second.getLength());
		Assert.assertEquals(2, manager.getSections().size());
		Assert.assertSame("sections are returned in registration order",
				first, manager.getSections().get(0));

		List<ChannelSection> perChannel = manager.getChannelSections(new ChannelInfo(0));
		Assert.assertEquals("one channel section per registered section", 2, perChannel.size());
		Assert.assertEquals("channel section of the first section carries its position",
				0, perChannel.get(0).getPosition());
		Assert.assertEquals("channel section of the second section carries its position",
				4, perChannel.get(1).getPosition());
	}

	/**
	 * {@link SceneSectionManager#removeSection(int)} must drop the section at the given index so
	 * the registered count falls and the remaining section is the one that was not removed. It
	 * must also destroy the removed section (its channel list is released, so a lookup on it no
	 * longer resolves) while leaving the remaining section usable, and drop the removed section's
	 * entry from the aggregated setup operations.
	 */
	@Test(timeout = 120000)
	public void removeSectionDropsRegisteredSection() {
		SceneSectionManager manager = manager(2);
		SceneSection first = manager.addSection(0, 4);
		SceneSection second = manager.addSection(4, 4);
		Assert.assertEquals(2, manager.getSections().size());
		OperationList setup = (OperationList) manager.setup();
		Assert.assertEquals("one setup entry per registered section", 2, setup.size());

		manager.removeSection(1);
		Assert.assertEquals("removing a section lowers the count", 1, manager.getSections().size());
		Assert.assertSame("the un-removed section remains", first, manager.getSections().get(0));
		Assert.assertEquals("the removed section's setup entry is dropped", 1, setup.size());

		try {
			second.getChannelSection(new ChannelInfo(0));
			Assert.fail("the removed section must be destroyed, releasing its channel list");
		} catch (NullPointerException expected) {
			// expected
		}
		Assert.assertNotNull("the remaining section is not destroyed",
				first.getChannelSection(new ChannelInfo(0)));
	}

	/**
	 * {@link SceneSectionManager#resizeSection(int, int)} changes the section's length in place,
	 * moves only the later sections by the change (keeping the gap between them), leaves the
	 * earlier section untouched, and keeps every section reading the very same gene chromosomes
	 * with no gene added to any chromosome. One setup entry per section remains.
	 */
	@Test(timeout = 120000)
	public void resizeSectionKeepsGenesAndMovesLaterSections() {
		ProjectedGenome genome = new ProjectedGenome(512);
		List<ProjectedChromosome> chromosomes = new ArrayList<>();
		for (int i = 0; i < 3; i++) chromosomes.add(genome.addChromosome());
		SceneSectionManager manager = new SceneSectionManager(chromosomes, CHANNELS,
				() -> Frequency.forBPM(120.0), () -> 2.0, OutputLine.sampleRate);

		SceneSection first = manager.addSection(0, 4);
		manager.addSection(4, 8);
		manager.addSection(14, 4);

		List<List<Chromosome<PackedCollection>>> genesBefore = genes(manager);
		List<Integer> geneCounts = chromosomes.stream().map(ProjectedChromosome::length).toList();

		manager.resizeSection(1, 3);
		Assert.assertEquals(List.of(0, 4, 9), positions(manager));
		Assert.assertEquals(List.of(4, 3, 4), lengths(manager));
		Assert.assertSame("the earlier section is untouched", first, manager.getSections().get(0));

		manager.resizeSection(1, 10);
		Assert.assertEquals(List.of(0, 4, 16), positions(manager));
		Assert.assertEquals(List.of(4, 10, 4), lengths(manager));

		List<List<Chromosome<PackedCollection>>> genesAfter = genes(manager);
		for (int i = 0; i < genesBefore.size(); i++) {
			for (int g = 0; g < genesBefore.get(i).size(); g++) {
				Assert.assertSame("section " + i + " genes " + g,
						genesBefore.get(i).get(g), genesAfter.get(i).get(g));
			}
		}
		Assert.assertEquals("no chromosome gains or loses a gene", geneCounts,
				chromosomes.stream().map(ProjectedChromosome::length).toList());
		Assert.assertEquals("one setup entry per section", 3, ((OperationList) manager.setup()).size());
		Assert.assertEquals("the resized section's channel section has its new length",
				10, manager.getChannelSections(new ChannelInfo(0)).get(1).getLength());
	}

	/**
	 * A resize {@link SceneSectionManager} cannot make (no such section, a length under one
	 * measure, or a later section pushed before measure zero) throws and changes nothing.
	 */
	@Test(timeout = 120000)
	public void refusedResizeChangesNothing() {
		SceneSectionManager manager = manager(2);
		manager.addSection(0, 8);
		manager.addSection(2, 4);   // overlaps, so shortening the first would push it before zero

		assertRefused(() -> manager.resizeSection(2, 4));
		assertRefused(() -> manager.resizeSection(-1, 4));
		assertRefused(() -> manager.resizeSection(0, 0));
		assertRefused(() -> manager.resizeSection(0, 5));

		Assert.assertEquals(List.of(0, 2), positions(manager));
		Assert.assertEquals(List.of(8, 4), lengths(manager));
	}

	/**
	 * After {@link SceneSectionManager#destroy()}, a section added to the same manager reports,
	 * and is resized from, its own genes: the destroyed sections' factories must not linger at
	 * the indices the new sections take, nor their setup operations beside the new ones.
	 */
	@Test(timeout = 120000)
	public void sectionsAddedAfterDestroyUseTheirOwnGenes() {
		SceneSectionManager manager = manager(2);
		manager.addSection(0, 4);
		manager.addSection(4, 4);
		List<Chromosome<PackedCollection>> destroyedGenes = manager.getGenes(0);

		manager.destroy();
		Assert.assertTrue("destroy removes every section", manager.getSections().isEmpty());
		OperationList setup = (OperationList) manager.setup();
		Assert.assertTrue("destroy removes every section's setup", setup.isEmpty());

		manager.addSection(0, 2);
		Assert.assertEquals("only the new section is set up", 1, setup.size());
		Supplier<Runnable> addedSetup = setup.get(0);
		List<Chromosome<PackedCollection>> genes = manager.getGenes(0);
		for (int g = 0; g < genes.size(); g++) {
			Assert.assertNotSame("genes " + g + " belong to the new section, not a destroyed one",
					destroyedGenes.get(g), genes.get(g));
		}

		manager.resizeSection(0, 6);
		Assert.assertEquals(List.of(6), lengths(manager));
		Assert.assertEquals("a resize replaces the section's setup", 1, setup.size());
		Assert.assertNotSame("the replaced section's setup is gone", addedSetup, setup.get(0));
		for (int g = 0; g < genes.size(); g++) {
			Assert.assertSame("the resize keeps the new section's genes " + g,
					genes.get(g), manager.getGenes(0).get(g));
		}
		Assert.assertEquals("the resized section's channel section has its new length",
				6, manager.getChannelSections(new ChannelInfo(0)).get(0).getLength());
	}

	/** Asserts that the given resize is refused with an {@link IllegalArgumentException}. */
	private static void assertRefused(Runnable resize) {
		try {
			resize.run();
			Assert.fail("the resize must be refused");
		} catch (IllegalArgumentException expected) {
			// expected
		}
	}

	/** Returns the gene chromosomes of every section, in order. */
	private static List<List<Chromosome<PackedCollection>>> genes(SceneSectionManager manager) {
		return IntStream.range(0, manager.getSections().size())
				.mapToObj(manager::getGenes).toList();
	}

	/** Returns the starting measure of every section, in order. */
	private static List<Integer> positions(SceneSectionManager manager) {
		return manager.getSections().stream().map(SceneSection::getPosition).toList();
	}

	/** Returns the length of every section, in order. */
	private static List<Integer> lengths(SceneSectionManager manager) {
		return manager.getSections().stream().map(SceneSection::getLength).toList();
	}
}
