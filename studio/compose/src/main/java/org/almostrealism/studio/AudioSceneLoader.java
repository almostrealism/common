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

package org.almostrealism.studio;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JavaType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.DeserializationProblemHandler;
import com.fasterxml.jackson.databind.deser.ValueInstantiator;
import com.fasterxml.jackson.databind.jsontype.TypeIdResolver;
import com.fasterxml.jackson.databind.module.SimpleModule;
import org.almostrealism.audio.AudioLibrary;
import org.almostrealism.audio.data.FileWaveDataProviderNode;
import org.almostrealism.audio.tone.DefaultKeyboardTuning;
import org.almostrealism.audio.tone.KeyPosition;
import org.almostrealism.audio.tone.WesternChromatic;
import org.almostrealism.music.notes.KeyPositionDeserializer;
import org.almostrealism.music.pattern.ChordProgressionManager;
import org.almostrealism.music.pattern.PatternSystemManager;
import org.almostrealism.studio.arrange.MixdownManager;
import org.almostrealism.studio.generative.GenerationManager;
import org.almostrealism.studio.routing.MixdownRouting;
import org.almostrealism.space.Animation;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.DoubleConsumer;
import java.util.function.Function;
import java.util.function.IntToDoubleFunction;
import java.util.function.IntUnaryOperator;

/**
 * Utility class for loading and saving {@link AudioScene} configurations.
 * Provides JSON serialization support via {@link #defaultMapper()}, convenience
 * factory methods for creating scenes from files, and the {@link Settings} data class.
 */
public class AudioSceneLoader {

	/** Not instantiable. */
	private AudioSceneLoader() {}

	/**
	 * Convenience factory method that creates and fully configures an audio scene from files.
	 *
	 * @param settingsFile path to the JSON settings file, or {@code null} for defaults
	 * @param patternsFile path to the JSON patterns file
	 * @param libraryRoot  path to the root sample library directory, or {@code null}
	 * @param bpm          the initial tempo in beats per minute
	 * @param sampleRate   the audio sample rate in Hz
	 * @return a fully configured {@link AudioScene}
	 * @throws IOException if any file cannot be read
	 */
	public static AudioScene<?> load(String settingsFile, String patternsFile, String libraryRoot, double bpm, int sampleRate) throws IOException {
		return load(null, settingsFile, patternsFile, libraryRoot, bpm, sampleRate);
	}

	/**
	 * Factory method that creates a visually backed audio scene from files.
	 *
	 * @param scene        the optional visual scene; may be {@code null}
	 * @param settingsFile path to the JSON settings file, or {@code null} for defaults
	 * @param patternsFile path to the JSON patterns file
	 * @param libraryRoot  path to the root sample library directory, or {@code null}
	 * @param bpm          the initial tempo in beats per minute
	 * @param sampleRate   the audio sample rate in Hz
	 * @return a fully configured {@link AudioScene}
	 * @throws IOException if any file cannot be read
	 */
	public static AudioScene<?> load(Animation<?> scene, String settingsFile, String patternsFile, String libraryRoot, double bpm, int sampleRate) throws IOException {
		AudioScene<?> audioScene = new AudioScene<>(scene, bpm, sampleRate);
		audioScene.loadPatterns(patternsFile);
		audioScene.setTuning(new DefaultKeyboardTuning());
		audioScene.loadSettings(settingsFile == null ? null : new File(settingsFile));
		if (libraryRoot != null) audioScene.setLibraryRoot(new FileWaveDataProviderNode(new File(libraryRoot)));
		return audioScene;
	}

	/**
	 * Creates a configured {@link ObjectMapper} for JSON serialization and deserialization of
	 * scene settings. Includes custom deserializers for {@link KeyPosition} and
	 * {@link WesternChromatic}.
	 *
	 * <p>An entry the reader cannot turn into an object is skipped rather than
	 * allowed to fail the read. Scene settings and pattern choices are
	 * whole-file documents holding a user's entire configuration, and their
	 * polymorphic entries are tagged with class names, so a single bad entry
	 * would otherwise discard every other setting in the file. Two distinct
	 * failures are covered, because a class name records both what to build and
	 * how to find it:</p>
	 *
	 * <ul>
	 *   <li>the named class exists but cannot be instantiated — written by a
	 *       version that could not read it back;</li>
	 *   <li>the named class cannot be resolved at all — renamed, moved, or
	 *       removed since the file was written. This one arrives long after the
	 *       change that caused it, in a file the user has no way to repair.</li>
	 * </ul>
	 *
	 * <p>Either way the entry becomes {@code null} for its container to drop,
	 * and is reported through the console so the loss is visible rather than
	 * silent.</p>
	 *
	 * @return a configured {@link ObjectMapper}
	 */
	public static ObjectMapper defaultMapper() {
		ObjectMapper mapper = new ObjectMapper();
		mapper.configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

		/* Consulted only after every problem handler declines to resolve the
		   type id; disabling it turns an unresolvable entry into null instead
		   of an exception that ends the read. */
		mapper.configure(DeserializationFeature.FAIL_ON_INVALID_SUBTYPE, false);

		SimpleModule module = new SimpleModule();
		module.addDeserializer(KeyPosition.class, new KeyPositionDeserializer.Named());
		module.addDeserializer(WesternChromatic.class,
				new KeyPositionDeserializer<>(WesternChromatic.class, WesternChromatic::valueOf));
		mapper.registerModule(module);

		mapper.addHandler(new DeserializationProblemHandler() {
			@Override
			public Object handleMissingInstantiator(DeserializationContext context,
													Class<?> targetType,
													ValueInstantiator instantiator,
													JsonParser parser,
													String message) throws IOException {
				AudioScene.console.warn("Skipped a stored " + targetType.getName()
						+ " that cannot be constructed (" + message + ")");
				skipRemainderOfObject(parser);
				return null;
			}

			@Override
			public JavaType handleUnknownTypeId(DeserializationContext context,
												JavaType baseType,
												String subTypeId,
												TypeIdResolver idResolver,
												String message) {
				AudioScene.console.warn("Skipped a stored " + baseType.getRawClass().getName()
						+ " naming the unknown type " + subTypeId + " (" + message + ")");
				return null;
			}
		});

		return mapper;
	}

	/**
	 * Consumes the remaining content of the object the parser is currently
	 * reading, leaving it on that object's closing token.
	 *
	 * <p>A problem handler is invoked partway through an object — the type id
	 * has already been read — so {@link JsonParser#skipChildren()} alone does
	 * not apply: the parser is inside the object rather than on its opening
	 * token, and returning from there leaves the remaining fields to be misread
	 * as the next element. Nested objects and arrays are skipped wholesale so
	 * only the enclosing object's own end is matched.</p>
	 *
	 * @param parser the parser positioned within the object to discard
	 */
	private static void skipRemainderOfObject(JsonParser parser) throws IOException {
		JsonToken current = parser.currentToken();

		if (current == JsonToken.START_OBJECT || current == JsonToken.START_ARRAY) {
			parser.skipChildren();
			return;
		}

		while (current != JsonToken.END_OBJECT) {
			current = parser.nextToken();
			if (current == null) return;

			if (current == JsonToken.START_OBJECT || current == JsonToken.START_ARRAY) {
				parser.skipChildren();
				current = parser.currentToken();
			}
		}
	}

	/**
	 * Serializable settings for an {@link AudioScene}. Captures tempo, structure,
	 * library path, chord progression, pattern system, channel names, and effects routing.
	 * Snapshots are taken with {@link #from(AudioScene)} and restored with
	 * {@link #applyTo(AudioScene, Function, DoubleConsumer)} (exposed on the scene as
	 * {@link AudioScene#getSettings()} and {@link AudioScene#setSettings(Settings)}).
	 */
	public static class Settings {
		/** Tempo in beats per minute. */
		private double bpm = 120;

		/** Number of beats per measure. */
		private int measureSize = 4;

		/** Total number of measures in the composition. */
		private int totalMeasures = 64;

		/** Measure indices at which global clock resets (breaks) occur. */
		private List<Integer> breaks = new ArrayList<>();

		/** Structural sections defining regions of the composition. */
		private List<Section> sections = new ArrayList<>();

		/** Root path of the audio sample library; may be {@code null}. */
		private String libraryRoot;

		/** Chord progression settings. */
		private ChordProgressionManager.Settings chordProgression;

		/** Pattern system settings controlling note scheduling and layers. */
		private PatternSystemManager.Settings patternSystem;

		/** Human-readable channel names. */
		private List<String> channelNames;

		/** Channel indices routed through the wet (effects) bus. */
		private List<Integer> wetChannels;

		/** Channel indices routed through the reverb bus. */
		private List<Integer> reverbChannels;

		/**
		 * Per-channel stereo placement in {@code [-1, 1]} (0 = centre), one entry per
		 * channel. {@code null} or a short list leaves the unlisted channels centred, so
		 * a scene file saved before pan existed loads with every channel centred.
		 */
		private List<Double> pan;

		/** Generation manager settings for ML-based audio generation. */
		private GenerationManager.Settings generation;

		/**
		 * The scene's own mixdown routing document (PDSL text), or {@code null} to use the
		 * bundled default. Kept as an opaque string: it is never parsed while settings are
		 * deserialised, so a malformed document cannot stop the rest of the settings loading.
		 */
		@JsonInclude(JsonInclude.Include.NON_NULL)
		private String routing;

		/**
		 * The routing-format version {@link #routing} was written for, or {@code null} when
		 * there is no routing. An unknown version makes the scene fall back to the bundled
		 * default without parsing the document.
		 */
		@JsonInclude(JsonInclude.Include.NON_NULL)
		private String routingVersion;

		/** Creates a new {@code Settings} instance with default pattern system and generation settings. */
		public Settings() {
			patternSystem = new PatternSystemManager.Settings();
			generation = new GenerationManager.Settings();
		}

		public double getBpm() { return bpm; }
		public void setBpm(double bpm) { this.bpm = bpm; }

		public int getMeasureSize() { return measureSize; }
		public void setMeasureSize(int measureSize) { this.measureSize = measureSize; }

		public int getTotalMeasures() { return totalMeasures; }
		public void setTotalMeasures(int totalMeasures) { this.totalMeasures = totalMeasures; }

		public List<Integer> getBreaks() { return breaks; }
		public void setBreaks(List<Integer> breaks) { this.breaks = breaks; }

		public List<Section> getSections() { return sections; }
		public void setSections(List<Section> sections) { this.sections = sections; }

		public String getLibraryRoot() { return libraryRoot; }
		public void setLibraryRoot(String libraryRoot) { this.libraryRoot = libraryRoot; }

		public ChordProgressionManager.Settings getChordProgression() { return chordProgression; }
		public void setChordProgression(ChordProgressionManager.Settings chordProgression) { this.chordProgression = chordProgression; }

		public PatternSystemManager.Settings getPatternSystem() { return patternSystem; }
		public void setPatternSystem(PatternSystemManager.Settings patternSystem) { this.patternSystem = patternSystem; }

		public List<String> getChannelNames() { return channelNames; }
		public void setChannelNames(List<String> channelNames) { this.channelNames = channelNames; }

		public List<Integer> getWetChannels() { return wetChannels; }
		public void setWetChannels(List<Integer> wetChannels) { this.wetChannels = wetChannels; }

		public List<Integer> getReverbChannels() { return reverbChannels; }
		public void setReverbChannels(List<Integer> reverbChannels) { this.reverbChannels = reverbChannels; }

		/**
		 * Returns the per-channel stereo placement in {@code [-1, 1]} (0 = centre).
		 *
		 * @return one entry per channel, or {@code null} when none was saved
		 */
		public List<Double> getPan() { return pan; }

		/**
		 * Sets the per-channel stereo placement. Channels beyond the end of the list,
		 * or every channel when it is {@code null}, are centred when applied.
		 *
		 * @param pan one entry per channel in {@code [-1, 1]}, or {@code null}
		 */
		public void setPan(List<Double> pan) { this.pan = pan; }

		public GenerationManager.Settings getGeneration() { return generation; }
		public void setGeneration(GenerationManager.Settings generation) { this.generation = generation; }

		/**
		 * Returns the scene's own mixdown routing document.
		 *
		 * @return the PDSL text, or {@code null} for the bundled default
		 */
		public String getRouting() { return routing; }

		/**
		 * Sets the scene's own mixdown routing document.
		 *
		 * @param routing the PDSL text, or {@code null} for the bundled default
		 */
		public void setRouting(String routing) { this.routing = routing; }

		/**
		 * Returns the routing-format version of {@link #getRouting()}.
		 *
		 * @return the version, or {@code null} when there is no routing
		 */
		public String getRoutingVersion() { return routingVersion; }

		/**
		 * Sets the routing-format version of {@link #getRouting()}.
		 *
		 * @param routingVersion the version, or {@code null}
		 */
		public void setRoutingVersion(String routingVersion) { this.routingVersion = routingVersion; }

		/**
		 * A named structural section of the composition, defined by a start measure
		 * position and a duration in measures.
		 */
		public static class Section {
			/** Starting measure index of this section. */
			private int position;

			/** Duration of this section in measures. */
			private int length;

			/** Creates an empty section with position 0 and length 0. */
			public Section() { }

			/**
			 * Creates a section at the given start position with the specified duration.
			 *
			 * @param position the starting measure index
			 * @param length   the section duration in measures
			 */
			public Section(int position, int length) {
				this.position = position;
				this.length = length;
			}

			/**
			 * Returns the starting measure index of this section.
			 *
			 * @return the start position in measures
			 */
			public int getPosition() { return position; }

			/**
			 * Sets the starting measure index of this section.
			 *
			 * @param position the new start position in measures
			 */
			public void setPosition(int position) { this.position = position; }

			/**
			 * Returns the duration of this section in measures.
			 *
			 * @return the section length in measures
			 */
			public int getLength() { return length; }

			/**
			 * Sets the duration of this section in measures.
			 *
			 * @param length the new section length in measures
			 */
			public void setLength(int length) { this.length = length; }
		}

		/**
		 * Captures the given scene's current configuration as a settings snapshot —
		 * the inverse of {@link #applyTo(AudioScene, Function, DoubleConsumer)}.
		 *
		 * @param scene the scene to snapshot
		 * @return a settings snapshot of the scene's current state
		 */
		public static Settings from(AudioScene<?> scene) {
			Settings settings = new Settings();
			settings.setBpm(scene.getBPM());
			settings.setMeasureSize(scene.getMeasureSize());
			settings.setTotalMeasures(scene.getTotalMeasures());
			settings.getBreaks().addAll(scene.getTimeManager().getResets());
			scene.getSectionManager().getSections().stream()
					.map(s -> new Section(s.getPosition(), s.getLength()))
					.forEach(settings.getSections()::add);

			if (scene.getLibrary() != null && scene.getLibrary().getRoot() != null) {
				settings.setLibraryRoot(scene.getLibrary().getRoot().getResourcePath());
			}

			settings.setChordProgression(scene.getChordProgression().getSettings());
			settings.setPatternSystem(scene.getPatternManager().getSettings());
			settings.setChannelNames(scene.getChannelNames());
			settings.setWetChannels(scene.getEfxManager().getWetChannels());
			settings.setReverbChannels(scene.getMixdownManager().getReverbChannels());

			MixdownManager mixdown = scene.getMixdownManager();
			List<Double> pan = new ArrayList<>();
			for (int ch = 0; ch < mixdown.getChannelCount(); ch++) {
				pan.add(mixdown.getPan(ch));
			}
			settings.setPan(pan);

			settings.setGeneration(scene.getGenerationManager().getSettings());

			MixdownRouting routing = scene.getMixdownRouting().getSource();
			if (!routing.isDefault()) {
				settings.setRouting(routing.getDocument());
				settings.setRoutingVersion(routing.getVersion());
			}

			return settings;
		}

		/**
		 * Applies this settings snapshot to the given scene, loading the sample library
		 * through {@code libraryProvider} — the inverse of {@link #from(AudioScene)}.
		 *
		 * @param scene           the scene to configure
		 * @param libraryProvider a function that creates an {@link AudioLibrary} from a root path
		 * @param progress        optional consumer that receives library loading progress; may be {@code null}
		 */
		public void applyTo(AudioScene<?> scene,
							Function<String, AudioLibrary> libraryProvider,
							DoubleConsumer progress) {
			scene.setBPM(getBpm());
			scene.setMeasureSize(getMeasureSize());
			scene.setTotalMeasures(getTotalMeasures());

			scene.getTimeManager().getResets().clear();
			getBreaks().forEach(scene::addBreak);
			getSections().forEach(s -> scene.addSection(s.getPosition(), s.getLength()));

			scene.setLibrary(libraryProvider.apply(getLibraryRoot()), progress);

			scene.getChordProgression().setSettings(getChordProgression());
			scene.getPatternManager().setSettings(getPatternSystem());

			scene.getChannelNames().clear();
			if (getChannelNames() != null) scene.getChannelNames().addAll(getChannelNames());

			scene.getEfxManager().getWetChannels().clear();
			scene.getSectionManager().getWetChannels().clear();
			if (getWetChannels() != null) {
				scene.getEfxManager().getWetChannels().addAll(getWetChannels());
				scene.getSectionManager().getWetChannels().addAll(getWetChannels());
			}

			scene.getMixdownManager().getReverbChannels().clear();
			if (getReverbChannels() != null) {
				scene.getMixdownManager().getReverbChannels().addAll(getReverbChannels());
			}

			MixdownManager mixdown = scene.getMixdownManager();
			for (int ch = 0; ch < mixdown.getChannelCount(); ch++) {
				mixdown.setPan(ch, getPan() != null && ch < getPan().size()
						? getPan().get(ch) : 0.0);
			}

			scene.getGenerationManager().setSettings(getGeneration());
			scene.getMixdownRouting().setSource(MixdownRouting.of(getRoutingVersion(), getRouting()));

			if (scene.getTuning() != null) {
				scene.setTuning(scene.getTuning());
			}
		}

		/**
		 * Creates a standard set of scene settings with default sections, breaks,
		 * chord progression, pattern system configuration, and standard channel routing.
		 *
		 * @param channels           the number of mix channels
		 * @param patternsPerChannel the number of patterns per channel
		 * @param activePatterns     operator returning the number of active patterns per channel
		 * @param layersPerPattern   operator returning the number of layers per channel
		 * @param minLayerScale      function returning the minimum layer scale per channel
		 * @param duration           operator returning the loop duration per channel
		 * @return a fully configured default {@link Settings} instance
		 */
		public static Settings defaultSettings(int channels, int patternsPerChannel,
											   IntUnaryOperator activePatterns,
											   IntUnaryOperator layersPerPattern,
											   IntToDoubleFunction minLayerScale,
											   IntUnaryOperator duration) {
			Settings settings = new Settings();
			settings.getSections().add(new Section(0, 16));
			settings.getSections().add(new Section(16, 16));
			settings.getSections().add(new Section(32, 8));
			settings.getBreaks().add(40);
			settings.getSections().add(new Section(40, 16));
			settings.getSections().add(new Section(56, 16));
			settings.getSections().add(new Section(72, 8));
			settings.getBreaks().add(80);
			settings.getSections().add(new Section(80, 64));
			settings.setTotalMeasures(144);
			settings.setChordProgression(ChordProgressionManager.Settings.defaultSettings());
			settings.setPatternSystem(PatternSystemManager.Settings
					.defaultSettings(channels, patternsPerChannel, activePatterns,
									layersPerPattern, minLayerScale, duration));
			settings.setChannelNames(List.of("Kick", "Drums", "Bass", "Harmony", "Lead", "Atmosphere"));
			settings.setWetChannels(List.of(2, 3, 4, 5));
			settings.setReverbChannels(List.of(1, 2, 3, 4, 5));
			return settings;
		}
	}
}
