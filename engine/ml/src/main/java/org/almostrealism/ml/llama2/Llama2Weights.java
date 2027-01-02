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

package org.almostrealism.ml.llama2;

import io.almostrealism.code.Precision;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.error.Try;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.mem.ByteBufferTransfer;
import org.almostrealism.ml.CheckpointDecoder;
import org.almostrealism.ml.StateDictionary;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.Map;

/**
 * A Llama2 checkpoint in the binary format of llama2.c: its {@link Llama2Config configuration} and
 * its weight tensors, under the names {@code /pdsl/llama2.pdsl} reads them by.
 *
 * <p>Weights are read sequentially from the checkpoint buffer in the order defined by the
 * llama2.c format. Each tensor moves directly from the checkpoint into a staging allocation via
 * {@link ByteBufferTransfer} — no host arrays — and the framework migrates it to a compute device
 * when a kernel first requires it. The format holds each per-layer weight as a single tensor with
 * a leading layer axis, which the model slices one layer at a time:</p>
 * <ul>
 *   <li>{@value CheckpointDecoder#EMBEDDINGS}, the token embedding table {@code [vocab, dim]};</li>
 *   <li>{@value #RMS_ATT} {@code [layers, dim]} and {@value #RMS_FFN} {@code [layers, dim]}, the
 *       pre-attention and pre-feed-forward RMSNorm scales;</li>
 *   <li>{@value #WQ} and {@value #WO} {@code [layers, dim, dim]}, the query and output
 *       projections;</li>
 *   <li>{@value #WK} and {@value #WV} {@code [layers, kv_heads * head_size, dim]}, the key and
 *       value projections, which have fewer rows than {@code dim} for a grouped-query
 *       checkpoint;</li>
 *   <li>{@value #W1} and {@value #W3} {@code [layers, hidden_dim, dim]} and {@value #W2}
 *       {@code [layers, dim, hidden_dim]}, the SwiGLU gate, up and down projections;</li>
 *   <li>{@value #RMS_FINAL} {@code [dim]}, the final RMSNorm scale;</li>
 *   <li>{@value #FREQ_CIS} {@code [seq_len, head_size / 2, 2]}, the rotary frequency table;</li>
 *   <li>{@value #WCLS} {@code [vocab, dim]}, the classifier, which is the token embedding table
 *       itself when the checkpoint shares them.</li>
 * </ul>
 *
 * @author Michael Murray
 */
public class Llama2Weights extends StateDictionary {
	/** The name of the per-layer pre-attention RMSNorm scales. */
	public static final String RMS_ATT = "rms_att";

	/** The name of the per-layer query projections. */
	public static final String WQ = "wq";

	/** The name of the per-layer key projections. */
	public static final String WK = "wk";

	/** The name of the per-layer value projections. */
	public static final String WV = "wv";

	/** The name of the per-layer output projections. */
	public static final String WO = "wo";

	/** The name of the per-layer pre-feed-forward RMSNorm scales. */
	public static final String RMS_FFN = "rms_ffn";

	/** The name of the per-layer SwiGLU gate projections. */
	public static final String W1 = "w1";

	/** The name of the per-layer SwiGLU down projections. */
	public static final String W2 = "w2";

	/** The name of the per-layer SwiGLU up projections. */
	public static final String W3 = "w3";

	/** The name of the final RMSNorm scale. */
	public static final String RMS_FINAL = "rms_final";

	/** The name of the rotary frequency table. */
	public static final String FREQ_CIS = "freq_cis";

	/** The name of the classifier, the projection to one logit per vocabulary entry. */
	public static final String WCLS = "wcls";

	/** The token embedding table, held as {@link CheckpointDecoder#EMBEDDINGS}. */
	public final PackedCollection tokenEmbeddings;

	/** The pre-attention RMSNorm scales, held as {@link #RMS_ATT}. */
	public final PackedCollection rmsAttWeights;

	/** The query projections, held as {@link #WQ}. */
	public final PackedCollection wq;

	/** The key projections, held as {@link #WK}. */
	public final PackedCollection wk;

	/** The value projections, held as {@link #WV}. */
	public final PackedCollection wv;

	/** The output projections, held as {@link #WO}. */
	public final PackedCollection wo;

	/** The pre-feed-forward RMSNorm scales, held as {@link #RMS_FFN}. */
	public final PackedCollection rmsFfn;

	/** The SwiGLU gate projections, held as {@link #W1}. */
	public final PackedCollection w1;

	/** The SwiGLU down projections, held as {@link #W2}. */
	public final PackedCollection w2;

	/** The SwiGLU up projections, held as {@link #W3}. */
	public final PackedCollection w3;

	/** The final RMSNorm scale, held as {@link #RMS_FINAL}. */
	public final PackedCollection rmsFinalWeight;

	/** The rotary frequency table, held as {@link #FREQ_CIS}. */
	public final PackedCollection freqCis;

	/** The classifier, held as {@link #WCLS}; it may be {@link #tokenEmbeddings} itself. */
	public final PackedCollection wcls;

	/** The configuration whose sizes the tensors have. */
	private final Llama2Config config;

	/**
	 * Reads all weight tensors from the checkpoint buffer.
	 *
	 * @param config the model configuration (defines tensor shapes)
	 * @param buffer the checkpoint buffer positioned after the header
	 */
	public Llama2Weights(Llama2Config config, ByteBuffer buffer) {
		super(read(config, buffer));
		this.config = config;
		this.tokenEmbeddings = require(CheckpointDecoder.EMBEDDINGS);
		this.rmsAttWeights = require(RMS_ATT);
		this.wq = require(WQ);
		this.wk = require(WK);
		this.wv = require(WV);
		this.wo = require(WO);
		this.rmsFfn = require(RMS_FFN);
		this.w1 = require(W1);
		this.w2 = require(W2);
		this.w3 = require(W3);
		this.rmsFinalWeight = require(RMS_FINAL);
		this.freqCis = require(FREQ_CIS);
		this.wcls = require(WCLS);
	}

	/**
	 * Reads a checkpoint file: its header, as the configuration, and then its weights.
	 *
	 * @param checkpoint the path of the checkpoint file
	 * @return the checkpoint
	 * @throws IOException if the file cannot be read
	 */
	public static Llama2Weights read(String checkpoint) throws IOException {
		try (FileChannel channel = FileChannel.open(Paths.get(checkpoint), StandardOpenOption.READ)) {
			ByteBuffer buffer = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size());
			buffer.order(ByteOrder.LITTLE_ENDIAN);
			return new Llama2Weights(new Llama2Config(buffer), buffer);
		}
	}

	/**
	 * Reads the tensors of a checkpoint of the given configuration, in the order llama2.c writes
	 * them, under the names the model reads them by. If one cannot be read, as from a truncated
	 * checkpoint, those already read are released before the failure is rethrown.
	 *
	 * @param config the model configuration (defines tensor shapes)
	 * @param buffer the checkpoint buffer positioned after the header
	 * @return the tensors by name
	 */
	private static Map<String, PackedCollection> read(Llama2Config config, ByteBuffer buffer) {
		Map<String, PackedCollection> weights = new HashMap<>();

		try {
			appendTensors(config, buffer, weights);
		} catch (RuntimeException | Error e) {
			weights.values().forEach(tensor -> Try.runAfterFailure(e, tensor::destroy));
			throw e;
		}

		return weights;
	}

	/**
	 * Reads the tensors of a checkpoint into the given map, adding each as soon as it is read, so
	 * that the map holds every tensor allocated if a later one cannot be read.
	 *
	 * @param config  the model configuration (defines tensor shapes)
	 * @param buffer  the checkpoint buffer positioned after the header
	 * @param weights the map the tensors are added to, by name
	 */
	private static void appendTensors(Llama2Config config, ByteBuffer buffer,
									  Map<String, PackedCollection> weights) {
		PackedCollection embeddings = stage(new TraversalPolicy(config.vocabSize, config.dim), buffer);
		weights.put(CheckpointDecoder.EMBEDDINGS, embeddings);
		weights.put(RMS_ATT, stage(new TraversalPolicy(config.layerCount, config.dim), buffer));

		int kvDim = config.kvHeadCount * config.headSize;
		weights.put(WQ, stage(new TraversalPolicy(config.layerCount, config.dim, config.dim), buffer));
		weights.put(WK, stage(new TraversalPolicy(config.layerCount, kvDim, config.dim), buffer));
		weights.put(WV, stage(new TraversalPolicy(config.layerCount, kvDim, config.dim), buffer));
		weights.put(WO, stage(new TraversalPolicy(config.layerCount, config.dim, config.dim), buffer));

		weights.put(RMS_FFN, stage(new TraversalPolicy(config.layerCount, config.dim), buffer));

		weights.put(W1, stage(new TraversalPolicy(config.layerCount, config.hiddenDim, config.dim), buffer));
		weights.put(W2, stage(new TraversalPolicy(config.layerCount, config.dim, config.hiddenDim), buffer));
		weights.put(W3, stage(new TraversalPolicy(config.layerCount, config.hiddenDim, config.dim), buffer));

		weights.put(RMS_FINAL, stage(new TraversalPolicy(config.dim), buffer));

		int freqCount = config.seqLen * (config.headSize / 2);
		weights.put(FREQ_CIS, stage(new TraversalPolicy(config.seqLen, config.headSize / 2, 2),
				take(buffer, freqCount), take(buffer, freqCount)));

		weights.put(WCLS, config.sharedWeights ? embeddings
				: stage(new TraversalPolicy(config.vocabSize, config.dim), buffer));
	}

	/**
	 * Returns the configuration whose sizes the tensors have, which a decoder built over this
	 * checkpoint computes.
	 *
	 * @return the configuration
	 */
	public Llama2Config getConfig() { return config; }

	/**
	 * Returns the tensors as arguments of the {@code llama2} PDSL model, each under the name of the
	 * parameter it fills, for a caller that binds them directly instead of giving the model this
	 * dictionary. The token embedding table is absent: it is looked up per token outside the model
	 * graph.
	 *
	 * @return a new mutable map from PDSL parameter name to weight tensor
	 */
	public Map<String, Object> toPdslArguments() {
		Map<String, Object> args = new HashMap<>();
		for (String name : keySet()) {
			args.put(name, require(name));
		}

		args.remove(CheckpointDecoder.EMBEDDINGS);
		return args;
	}

	/**
	 * Slices the next {@code count} elements off the buffer as an independent
	 * region, advancing the buffer past them. Used when a tensor combines
	 * multiple checkpoint regions, such as the interleaved RoPE frequencies.
	 *
	 * @param buffer the checkpoint buffer positioned at the region's data
	 * @param count  the number of elements in the region
	 * @return a buffer covering exactly the region, in the checkpoint's byte order
	 */
	static ByteBuffer take(ByteBuffer buffer, int count) {
		int bytes = count * Precision.FP32.bytes();
		ByteBuffer slice = buffer.slice().order(buffer.order());
		slice.limit(bytes);
		buffer.position(buffer.position() + bytes);
		return slice;
	}

	/**
	 * Stages the next tensor into a native buffer allocation, interleaving the
	 * given checkpoint regions element by element. With a single source this is
	 * a straight copy of the tensor's data; with several, one element is drawn
	 * from each source in turn, as for tensors stored as separate planes in the
	 * checkpoint but consumed interleaved.
	 *
	 * @param shape   the shape of the tensor being staged
	 * @param sources one or more checkpoint regions holding the tensor's values
	 * @return a collection rooted over the staging allocation
	 * @see PackedCollection#load(TraversalPolicy, ByteBuffer...)
	 */
	static PackedCollection stage(TraversalPolicy shape, ByteBuffer... sources) {
		return PackedCollection.load(shape, sources);
	}
}
