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

package org.almostrealism.ml.clap;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.algebra.VectorFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.MeanDirection;
import org.almostrealism.ml.StateDictionary;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A CLAP2 contrastive audio-text model: its {@link Clap2AudioEncoder audio tower}, its
 * {@link Clap2TextEncoder text tower}, and the scoring that compares their embeddings.
 *
 * <p>Zero-shot tagging scores a clip against a vocabulary of captions: each caption is embedded
 * once by the text tower, the clip by the audio tower, and the score of a caption is the cosine
 * similarity of the two embeddings ({@link #similarity}), or that similarity times the model's
 * learned temperature ({@link #logits}), whose softmax over the vocabulary is the model's
 * distribution over the captions.</p>
 *
 * <p>The weights are the dictionary the CLAP2 extraction script writes from a released
 * checkpoint ({@code engine/ml/scripts/extract_clap2_weights.py}); the architecture is read from
 * them by {@link Clap2Config#of(StateDictionary, int)}, so every size of the family loads the same
 * way.</p>
 *
 * <h2>Scoring many clips</h2>
 *
 * <p>A client that tags clip after clip against one vocabulary calls
 * {@link #scores(PackedCollection, TagVocabulary)}, which returns the computed scores and reuses
 * one compiled comparison, and one scores buffer, per vocabulary.
 * {@link #score(PackedCollection, TagVocabulary)} returns
 * the comparison as an unevaluated producer instead, for a caller that composes it into a larger
 * computation; evaluating that producer compiles it anew on every call.</p>
 *
 * <h2>Memory</h2>
 *
 * <p>Between scores a model holds its weights, once the first score has moved them to the device,
 * its compiled kernels, and the tag embeddings of the vocabularies it has embedded recently. Each
 * tower also has working memory: a buffer for every layer's activations, which for the audio
 * tower's fixed window comes to hundreds of MB, and more for the larger models. None of it is
 * needed between scores, so by default it is released as each score and each vocabulary embedding
 * completes, through {@link #releaseWorkingMemory()}, and allocated again, without recompiling
 * anything, as the next one runs. A client that scores clips back to back and prefers to keep it
 * allocated can ask for that with {@link #setRetainWorkingMemory(boolean)}, and can still release it
 * with {@link #releaseWorkingMemory()} once it becomes idle.</p>
 */
public class Clap2 implements MatrixFeatures, VectorFeatures, Destroyable {

	/** The key of the learned temperature, stored as its natural logarithm. */
	public static final String LOGIT_SCALE_KEY = "logit_scale";

	/**
	 * The number of vocabularies whose tag embeddings are kept: embedding one more releases the
	 * embeddings of the vocabulary used least recently.
	 */
	public static final int TAG_EMBEDDING_CACHE_SIZE = 8;

	/** The architecture. */
	private final Clap2Config config;

	/** The weights of both towers. */
	private final StateDictionary weights;

	/** The audio tower. */
	private final Clap2AudioEncoder audio;

	/** The text tower. */
	private final Clap2TextEncoder text;

	/**
	 * The tag embeddings of the {@link #TAG_EMBEDDING_CACHE_SIZE} vocabularies
	 * {@link #embed(TagVocabulary)} has used most recently, least recently used first.
	 */
	private final Map<TagVocabulary, PackedCollection> tagEmbeddings;

	/**
	 * The compiled comparison, and its scores buffer, of the audio tower's clip embedding with the
	 * tag embeddings of each vocabulary in {@link #tagEmbeddings}, built by the first
	 * {@link #scores} of that vocabulary and released with its embeddings.
	 */
	private final Map<TagVocabulary, Comparison> scoring;

	/** Whether working memory is kept allocated between scores; see {@link #setRetainWorkingMemory}. */
	private boolean retainWorkingMemory;

	/**
	 * Loads a model from the directory the extraction script writes, without a tokenizer: it
	 * embeds token ids and clips and compares embeddings, but cannot {@link #score} text tags.
	 *
	 * @param weightsDirectory the extracted weights
	 * @param maxTextLength    the number of token positions to compile the text tower for
	 * @throws IOException if the weights cannot be read
	 */
	public Clap2(String weightsDirectory, int maxTextLength) throws IOException {
		this((Clap2Tokenizer) null, weightsDirectory, maxTextLength);
	}

	/**
	 * Loads a model and its tokenizer: the weights from the directory the extraction script writes,
	 * the tokenizer from the rank file the tokenizer export script writes. The tokenizer is read
	 * first, so a missing or malformed rank file fails before any weight is loaded.
	 *
	 * @param weightsDirectory the extracted weights
	 * @param rankFile         the exported {@code r50k_base} rank file
	 * @param maxTextLength    the number of token positions to compile the text tower for
	 * @throws IOException if the weights or the rank file cannot be read
	 */
	public Clap2(String weightsDirectory, String rankFile, int maxTextLength) throws IOException {
		this(new Clap2Tokenizer(Path.of(rankFile)), weightsDirectory, maxTextLength);
	}

	/**
	 * Loads the weights of a model whose tokenizer is already read; the loaded weights are
	 * released if the model cannot be built over them.
	 *
	 * @param tokenizer        the caption tokenizer, or null
	 * @param weightsDirectory the extracted weights
	 * @param maxTextLength    the number of token positions to compile the text tower for
	 * @throws IOException if the weights cannot be read
	 */
	private Clap2(Clap2Tokenizer tokenizer, String weightsDirectory, int maxTextLength) throws IOException {
		this(new StateDictionary(weightsDirectory), tokenizer, maxTextLength,
				Clap2Config.DEFAULT_WINDOW_SECONDS * Clap2Config.SAMPLE_RATE, true);
	}

	/**
	 * Creates a model over the given weights, without a tokenizer.
	 *
	 * @param weights       the weights of both towers
	 * @param maxTextLength the number of token positions to compile the text tower for
	 */
	public Clap2(StateDictionary weights, int maxTextLength) {
		this(weights, null, maxTextLength, Clap2Config.DEFAULT_WINDOW_SECONDS * Clap2Config.SAMPLE_RATE);
	}

	/**
	 * Creates a model over the given weights and tokenizer. If the model cannot be built, whatever
	 * it had built is released and the weights are left to the caller.
	 *
	 * @param weights       the weights of both towers
	 * @param tokenizer     the caption tokenizer, or null for a model that only compares embeddings
	 * @param maxTextLength the number of token positions to compile the text tower for
	 * @param windowSamples the number of samples of the fixed window the audio tower is compiled for
	 * @throws IllegalArgumentException if the weights or the sizes do not describe a valid model
	 */
	public Clap2(StateDictionary weights, Clap2Tokenizer tokenizer, int maxTextLength, int windowSamples) {
		this(weights, tokenizer, maxTextLength, windowSamples, false);
	}

	/**
	 * Creates a model over the given weights and tokenizer, releasing the towers already built,
	 * and the weights if this model loaded them, when the model cannot be built.
	 *
	 * @param weights                 the weights of both towers
	 * @param tokenizer               the caption tokenizer, or null
	 * @param maxTextLength           the number of token positions to compile the text tower for
	 * @param windowSamples           the number of samples of the audio tower's fixed window
	 * @param releaseWeightsOnFailure whether the weights are released if construction fails
	 */
	private Clap2(StateDictionary weights, Clap2Tokenizer tokenizer, int maxTextLength,
				  int windowSamples, boolean releaseWeightsOnFailure) {
		Clap2AudioEncoder audioTower = null;
		try {
			this.config = Clap2Config.of(weights, maxTextLength, windowSamples);
			audioTower = new Clap2AudioEncoder(config, weights);
			this.text = new Clap2TextEncoder(config, weights, tokenizer);
		} catch (RuntimeException e) {
			if (audioTower != null) audioTower.destroy();
			if (releaseWeightsOnFailure) weights.destroy();
			throw e;
		}

		this.weights = weights;
		this.audio = audioTower;
		this.tagEmbeddings = new LinkedHashMap<>(16, 0.75f, true);
		this.scoring = new HashMap<>();
	}

	/**
	 * Sets whether working memory is kept allocated between scores. By default it is released
	 * as each score and each vocabulary embedding completes (see {@link #releaseWorkingMemory()});
	 * keeping it saves allocating it again at the start of the next score, at the cost of holding
	 * it while no score runs.
	 *
	 * <p>Turning retention off releases the working memory retained so far, as
	 * {@link #releaseWorkingMemory()} does, so it must not be done while a score is running.
	 * Without that, the text tower, which only runs when a vocabulary is first embedded, would
	 * keep its working memory for as long as every later score used a cached vocabulary.</p>
	 *
	 * @param retain whether to keep working memory allocated between scores
	 * @return this model
	 */
	public Clap2 setRetainWorkingMemory(boolean retain) {
		boolean release = retainWorkingMemory && !retain;
		this.retainWorkingMemory = retain;
		if (release) releaseWorkingMemory();
		return this;
	}

	/**
	 * Releases the working memory of both towers — the buffers their layers record activations
	 * into — without destroying anything: the weights, the compiled kernels, the cached tag
	 * embeddings and the clip embedding of the last score are kept, so a producer returned by
	 * {@link #score} can still be evaluated, and the next score or embedding allocates the
	 * buffers again before it runs. This is done automatically after each score and each
	 * vocabulary embedding unless {@link #setRetainWorkingMemory(boolean)} asked for the memory to
	 * be kept; a client that asked for that calls this when it becomes idle. It must not be
	 * called while a score is running.
	 */
	public void releaseWorkingMemory() {
		audio.releaseWorkingMemory();
		text.releaseWorkingMemory();
	}

	/** The architecture. */
	public Clap2Config getConfig() { return config; }

	/** The audio tower. */
	public Clap2AudioEncoder getAudioEncoder() { return audio; }

	/** The text tower. */
	public Clap2TextEncoder getTextEncoder() { return text; }

	/** The caption tokenizer, or null for a model loaded without one. */
	public Clap2Tokenizer getTokenizer() { return text.getTokenizer(); }

	/**
	 * The cosine similarity of one clip embedding with each of a set of caption embeddings.
	 *
	 * @param audioEmbedding the clip's embedding, {@code embedDim} values
	 * @param textEmbeddings the captions' embeddings, shape {@code [captions, embedDim]}
	 * @return the similarities, shape {@code [captions]}
	 */
	public CollectionProducer similarity(Producer<PackedCollection> audioEmbedding,
										 Producer<PackedCollection> textEmbeddings) {
		int width = config.getEmbedDim();
		TraversalPolicy textShape = shape(textEmbeddings);
		int captions = textShape.getTotalSize() / width;

		CollectionProducer clip = c(audioEmbedding).reshape(shape(width, 1));
		CollectionProducer captionRows = c(textEmbeddings).reshape(shape(captions, width));
		CollectionProducer dots = matmul(captionRows, clip).reshape(shape(captions));
		CollectionProducer captionNorms = sqrt(sq(captionRows).sum(1)).reshape(shape(captions));
		CollectionProducer clipNorm = sqrt(sq(clip).sum()).repeat(captions).reshape(shape(captions));
		return dots.divide(captionNorms.multiply(clipNorm));
	}

	/**
	 * The model's logits for one clip over a set of captions: the {@link #similarity cosine
	 * similarities} times the learned temperature {@code exp(logit_scale)}.
	 *
	 * @param audioEmbedding the clip's embedding, {@code embedDim} values
	 * @param textEmbeddings the captions' embeddings, shape {@code [captions, embedDim]}
	 * @return the logits, shape {@code [captions]}
	 */
	public CollectionProducer logits(Producer<PackedCollection> audioEmbedding,
									 Producer<PackedCollection> textEmbeddings) {
		CollectionProducer similarity = similarity(audioEmbedding, textEmbeddings);
		int captions = similarity.getShape().getTotalSize();
		CollectionProducer temperature = exp(cp(weights.require(LOGIT_SCALE_KEY)).reshape(shape(1)))
				.repeat(captions).reshape(shape(captions));
		return similarity.multiply(temperature);
	}

	/**
	 * The text embeddings of the tags of a vocabulary, computed on first use and kept while the
	 * vocabulary is among the {@link #TAG_EMBEDDING_CACHE_SIZE} this model has embedded most
	 * recently: the embedding of a tag is the normalized mean of the normalized embeddings of its
	 * captions, each {@link Clap2TextEncoder#tokenize tokenized} by the text tower as
	 * {@code [BOS, ..., EOS]}.
	 *
	 * <p>The text tower's output buffer is overwritten by every caption, so each caption is added
	 * to its tag's {@link MeanDirection} on the device before the next caption is encoded, and the
	 * tag's direction is copied into its row; no embedding is read back to the host. Every caption
	 * is tokenized, and so validated, before any device memory is allocated.</p>
	 *
	 * @param vocabulary the vocabulary
	 * @return the unit-length tag embeddings, shape {@code [tags, embedDim]}, in vocabulary order;
	 *         owned by this model, and released when {@link #TAG_EMBEDDING_CACHE_SIZE} other
	 *         vocabularies have been embedded since it was last used, or by {@link #destroy()}
	 * @throws IllegalStateException    if this model has no tokenizer
	 * @throws IllegalArgumentException if a caption is longer than the compiled text length
	 */
	public PackedCollection embed(TagVocabulary vocabulary) {
		PackedCollection embeddings = tagEmbeddings.get(vocabulary);
		if (embeddings != null) return embeddings;

		int tags = vocabulary.size();
		int[][][] captionIds = new int[tags][][];
		for (int t = 0; t < tags; t++) {
			List<String> captions = vocabulary.getTags().get(t).getCaptions();
			captionIds[t] = new int[captions.size()][];
			for (int c = 0; c < captions.size(); c++) {
				captionIds[t][c] = text.tokenize(captions.get(c));
			}
		}

		int width = config.getEmbedDim();
		embeddings = new PackedCollection(shape(tags, width));
		try (MeanDirection mean = new MeanDirection(width)) {
			for (int t = 0; t < tags; t++) {
				mean.clear();
				for (int[] ids : captionIds[t]) {
					mean.add(text.encode(ids));
				}
				embeddings.setFrom(t * width, mean.direction(), 0, width);
			}
		} catch (RuntimeException e) {
			embeddings.destroy();
			throw e;
		} finally {
			if (!retainWorkingMemory) text.releaseWorkingMemory();
		}

		cacheTagEmbeddings(vocabulary, embeddings);
		return embeddings;
	}

	/**
	 * Keeps the tag embeddings of a vocabulary, releasing those of the vocabulary used least
	 * recently when more than {@link #TAG_EMBEDDING_CACHE_SIZE} would otherwise be kept.
	 *
	 * @param vocabulary the vocabulary
	 * @param embeddings its tag embeddings
	 */
	private void cacheTagEmbeddings(TagVocabulary vocabulary, PackedCollection embeddings) {
		tagEmbeddings.put(vocabulary, embeddings);
		if (tagEmbeddings.size() > TAG_EMBEDDING_CACHE_SIZE) {
			Map.Entry<TagVocabulary, PackedCollection> eldest = tagEmbeddings.entrySet().iterator().next();
			tagEmbeddings.remove(eldest.getKey());
			Destroyable.destroy(scoring.remove(eldest.getKey()));
			eldest.getValue().destroy();
		}
	}

	/**
	 * Embeds a clip with the audio tower, releasing the tower's working memory afterwards unless
	 * it is {@link #setRetainWorkingMemory(boolean) retained}.
	 *
	 * @param waveform the mono waveform at {@link Clap2Config#SAMPLE_RATE}
	 * @return the audio encoder's clip embedding buffer, which the next clip overwrites
	 */
	private PackedCollection encodeClip(PackedCollection waveform) {
		try {
			return audio.encodeClip(waveform);
		} finally {
			if (!retainWorkingMemory) audio.releaseWorkingMemory();
		}
	}

	/**
	 * Scores a clip against every tag of a vocabulary and returns the scores: the values
	 * {@link #score(PackedCollection, TagVocabulary)} describes, evaluated. This is the entry
	 * point for a client that scores many clips: the comparison is compiled once per vocabulary,
	 * on its first score, and reused for every later clip, nothing is allocated per clip, and the
	 * towers' working memory is released when the score completes (see
	 * {@link #releaseWorkingMemory()}).
	 *
	 * @param waveform   the mono waveform at {@link Clap2Config#SAMPLE_RATE}
	 * @param vocabulary the tags
	 * @return the scores, shape {@code [tags]}, in vocabulary order: a buffer this model owns and
	 *         overwrites on the next score against the same vocabulary, so a caller that keeps
	 *         them copies them; released with the vocabulary's tag embeddings
	 * @throws IllegalStateException    if this model has no tokenizer
	 * @throws IllegalArgumentException if the clip is too short or a caption too long
	 */
	public PackedCollection scores(PackedCollection waveform, TagVocabulary vocabulary) {
		PackedCollection tags = embed(vocabulary);
		PackedCollection clip = encodeClip(waveform);
		return scoring.computeIfAbsent(vocabulary, v -> new Comparison(clip, tags)).compare();
	}

	/**
	 * The comparison of the audio tower's clip embedding with the tag embeddings of one
	 * vocabulary, compiled once into an assignment that writes the scores to a buffer it owns.
	 */
	private class Comparison implements Destroyable {
		/** The scores of the last comparison, shape {@code [tags]}. */
		private final PackedCollection scores;

		/** The compiled assignment of the {@link #similarity} of the two embeddings to {@link #scores}. */
		private final Runnable assignment;

		/**
		 * Compiles the comparison of the given embeddings.
		 *
		 * @param clip the audio encoder's clip embedding buffer
		 * @param tags the tag embeddings, shape {@code [tags, embedDim]}
		 */
		Comparison(PackedCollection clip, PackedCollection tags) {
			CollectionProducer similarity = similarity(cp(clip), cp(tags));
			this.scores = new PackedCollection(similarity.getShape());
			this.assignment = Process.optimized(a("clap2Scores", p(scores), similarity)).get();
		}

		/**
		 * Compares the current clip embedding with the tag embeddings.
		 *
		 * @return the scores, which the next comparison overwrites
		 */
		PackedCollection compare() {
			assignment.run();
			return scores;
		}

		@Override
		public void destroy() {
			Destroyable.destroy(assignment);
			scores.destroy();
		}
	}

	/**
	 * Scores a clip against every tag of a vocabulary: the cosine similarity of the clip's
	 * {@link Clap2AudioEncoder#encodeClip fixed-window embedding} with each tag's
	 * {@link #embed(TagVocabulary) embedding}. The clip may be of any length of at least
	 * {@link Clap2Config#MIN_CLIP_SAMPLES}; the tag embeddings are computed once per vocabulary
	 * and kept as {@link #embed(TagVocabulary)} describes.
	 *
	 * <p>The scores are raw cosines. The model's distribution over the tags is the softmax of
	 * {@link #logits} over the same two embeddings, and a consumer that owns a library usually
	 * centers each tag's score by its mean over the library before thresholding, as the model
	 * card advises.</p>
	 *
	 * <p>The audio tower runs here; the returned producer compares the embeddings and reads the
	 * audio encoder's clip buffer, which the next score overwrites, so it must be evaluated first.
	 * The producer is new on every call, so evaluating it compiles the comparison every time; a
	 * client that scores many clips calls {@link #scores(PackedCollection, TagVocabulary)}
	 * instead, which compiles it once per vocabulary.</p>
	 *
	 * @param waveform   the mono waveform at {@link Clap2Config#SAMPLE_RATE}
	 * @param vocabulary the tags
	 * @return the scores, shape {@code [tags]}, in vocabulary order
	 * @throws IllegalStateException    if this model has no tokenizer
	 * @throws IllegalArgumentException if the clip is too short or a caption too long
	 */
	public CollectionProducer score(PackedCollection waveform, TagVocabulary vocabulary) {
		PackedCollection tags = embed(vocabulary);
		return similarity(cp(encodeClip(waveform)), cp(tags));
	}

	/**
	 * Scores a clip against tags each described by one caption, the tag itself; see
	 * {@link #score(PackedCollection, TagVocabulary)}.
	 *
	 * @param waveform the mono waveform at {@link Clap2Config#SAMPLE_RATE}
	 * @param tags     the tags
	 * @return the scores, shape {@code [tags]}, in the order of {@code tags}
	 */
	public CollectionProducer score(PackedCollection waveform, List<String> tags) {
		return score(waveform, TagVocabulary.of(tags));
	}

	@Override
	public void destroy() {
		scoring.values().forEach(Comparison::destroy);
		scoring.clear();
		tagEmbeddings.values().forEach(PackedCollection::destroy);
		tagEmbeddings.clear();
		audio.destroy();
		text.destroy();
		weights.destroy();
	}
}
