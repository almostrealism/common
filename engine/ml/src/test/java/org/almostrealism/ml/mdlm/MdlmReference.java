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

package org.almostrealism.ml.mdlm;

import org.almostrealism.ml.StateDictionary;

/**
 * The reference MDLM forward pass, {@code DITBackbone.forward} of the published
 * {@code modeling_mdlm.py}, transcribed line by line into host arithmetic as an independent oracle
 * for {@link MaskedDiffusionLanguageModelTest}. It exists only in tests: it is the expected value the
 * device computation is checked against, and is deliberately written as plain loops in the
 * reference's own order of operations rather than with the framework, so that it shares no code
 * with what it checks.
 *
 * <p>The transcription follows the reference with {@code time_conditioning = False} (the noise
 * level is zero), inference mode (no dropout), and an attention without a mask.</p>
 */
public class MdlmReference {
	/** The architecture. */
	private final MaskedDiffusionConfig config;

	/** The weights, under their published names. */
	private final StateDictionary weights;

	/**
	 * Creates the oracle.
	 *
	 * @param config  the architecture
	 * @param weights the weights, under their published names
	 */
	public MdlmReference(MaskedDiffusionConfig config, StateDictionary weights) {
		this.config = config;
		this.weights = weights;
	}

	/**
	 * Computes the logits of one sequence.
	 *
	 * @param tokens the token ids
	 * @return the logits, {@code seqLen * vocabSize} values, position by position
	 */
	public double[] logits(double[] tokens) {
		int n = config.seqLen;
		int dim = config.dim;
		double[] embedding = weight(MaskedDiffusionConfig.EMBEDDING_KEY);
		double[][] x = new double[n][dim];
		for (int p = 0; p < n; p++) {
			System.arraycopy(embedding, (int) tokens[p] * dim, x[p], 0, dim);
		}

		double[] c = conditioning();
		for (int b = 0; b < config.layerCount; b++) {
			x = block(b, x, c);
		}

		String prefix = MaskedDiffusionConfig.OUTPUT_PREFIX;
		double[] modulation = linear(weight(prefix + "adaLN_modulation.weight"),
				weight(prefix + "adaLN_modulation.bias"), c);
		double[] linearWeight = weight(prefix + "linear.weight");
		double[] linearBias = weight(prefix + "linear.bias");
		double[] out = new double[n * config.vocabSize];
		for (int p = 0; p < n; p++) {
			double[] h = modulate(layerNorm(x[p], weight(prefix + "norm_final.weight")), modulation, 0, 1);
			System.arraycopy(linear(linearWeight, linearBias, h), 0, out, p * config.vocabSize, config.vocabSize);
		}

		return out;
	}

	/**
	 * {@code F.silu(sigma_map(0))}: {@code TimestepEmbedder} of a zero noise level, then SiLU.
	 *
	 * @return the conditioning vector
	 */
	private double[] conditioning() {
		int half = MaskedDiffusionConfig.FREQUENCY_EMBEDDING_SIZE / 2;
		double sigma = 0.0;
		double[] features = new double[2 * half];
		for (int i = 0; i < half; i++) {
			double freq = Math.exp(-Math.log(MaskedDiffusionConfig.MAX_PERIOD) * i / half);
			features[i] = Math.cos(sigma * freq);
			features[half + i] = Math.sin(sigma * freq);
		}

		String prefix = MaskedDiffusionConfig.SIGMA_MAP_PREFIX;
		double[] hidden = silu(linear(weight(prefix + "0.weight"), weight(prefix + "0.bias"), features));
		return silu(linear(weight(prefix + "2.weight"), weight(prefix + "2.bias"), hidden));
	}

	/**
	 * {@code DDiTBlock.forward} without a mask.
	 *
	 * @param b the block index
	 * @param x the residual stream, {@code [seqLen][dim]}
	 * @param c the conditioning vector
	 * @return the residual stream after the block
	 */
	private double[][] block(int b, double[][] x, double[] c) {
		int n = config.seqLen;
		int dim = config.dim;
		int heads = config.headCount;
		int d = config.headSize;
		double[] mod = linear(weight(config.blockKey(b, "adaLN_modulation.weight")),
				weight(config.blockKey(b, "adaLN_modulation.bias")), c);

		double[][] q = new double[n][dim];
		double[][] k = new double[n][dim];
		double[][] v = new double[n][dim];
		double[] qkvWeight = weight(config.blockKey(b, "attn_qkv.weight"));
		for (int p = 0; p < n; p++) {
			double[] h = modulate(layerNorm(x[p], weight(config.blockKey(b, "norm1.weight"))), mod, 0, 1);
			double[] qkv = linear(qkvWeight, null, h);
			System.arraycopy(qkv, 0, q[p], 0, dim);
			System.arraycopy(qkv, dim, k[p], 0, dim);
			System.arraycopy(qkv, 2 * dim, v[p], 0, dim);
			rotate(q[p], p);
			rotate(k[p], p);
		}

		double[][] attended = new double[n][dim];
		for (int h = 0; h < heads; h++) {
			for (int i = 0; i < n; i++) {
				double[] scores = new double[n];
				double max = Double.NEGATIVE_INFINITY;
				for (int j = 0; j < n; j++) {
					double dot = 0.0;
					for (int e = 0; e < d; e++) dot += q[i][h * d + e] * k[j][h * d + e];
					scores[j] = dot / Math.sqrt(d);
					max = Math.max(max, scores[j]);
				}

				double sum = 0.0;
				for (int j = 0; j < n; j++) {
					scores[j] = Math.exp(scores[j] - max);
					sum += scores[j];
				}

				for (int j = 0; j < n; j++) {
					for (int e = 0; e < d; e++) attended[i][h * d + e] += scores[j] / sum * v[j][h * d + e];
				}
			}
		}

		double[] outWeight = weight(config.blockKey(b, "attn_out.weight"));
		double[][] result = new double[n][];
		for (int p = 0; p < n; p++) {
			double[] afterAttention = gatedResidual(x[p], linear(outWeight, null, attended[p]), mod, 2);
			double[] h = modulate(layerNorm(afterAttention, weight(config.blockKey(b, "norm2.weight"))), mod, 3, 4);
			double[] hidden = linear(weight(config.blockKey(b, "mlp.0.weight")), weight(config.blockKey(b, "mlp.0.bias")), h);
			for (int i = 0; i < hidden.length; i++) hidden[i] = gelu(hidden[i]);
			double[] mlp = linear(weight(config.blockKey(b, "mlp.2.weight")), weight(config.blockKey(b, "mlp.2.bias")), hidden);
			result[p] = gatedResidual(afterAttention, mlp, mod, 5);
		}

		return result;
	}

	/**
	 * The rotary embedding of {@code apply_rotary_pos_emb} in its non-interleaved form, applied
	 * in place to every head of one position: feature {@code i} of a head pairs with feature
	 * {@code i + headSize / 2}.
	 *
	 * @param features the query or key of one position, every head
	 * @param position the position
	 */
	private void rotate(double[] features, int position) {
		double[] invFreq = weight(MaskedDiffusionConfig.INV_FREQ_KEY);
		int d = config.headSize;
		int half = d / 2;
		for (int h = 0; h < config.headCount; h++) {
			for (int i = 0; i < half; i++) {
				double angle = position * invFreq[i];
				double a = features[h * d + i];
				double b = features[h * d + half + i];
				features[h * d + i] = a * Math.cos(angle) - b * Math.sin(angle);
				features[h * d + half + i] = b * Math.cos(angle) + a * Math.sin(angle);
			}
		}
	}

	/**
	 * {@code F.layer_norm} over the last axis without bias, then the weight.
	 *
	 * @param x      the features
	 * @param weight the scale
	 * @return the normalized features
	 */
	private static double[] layerNorm(double[] x, double[] weight) {
		double mean = 0.0;
		for (double value : x) mean += value;
		mean /= x.length;

		double variance = 0.0;
		for (double value : x) variance += (value - mean) * (value - mean);
		variance /= x.length;

		double[] out = new double[x.length];
		for (int i = 0; i < x.length; i++) {
			out[i] = (x[i] - mean) / Math.sqrt(variance + MaskedDiffusionConfig.NORM_EPSILON) * weight[i];
		}

		return out;
	}

	/**
	 * {@code modulate_fused}: {@code x * (1 + scale) + shift}, with the shift and scale taken as
	 * chunks of a modulation vector.
	 *
	 * @param x     the features
	 * @param mod   the modulation vector
	 * @param shift the chunk holding the shift
	 * @param scale the chunk holding the scale
	 * @return the modulated features
	 */
	private static double[] modulate(double[] x, double[] mod, int shift, int scale) {
		double[] out = new double[x.length];
		for (int i = 0; i < x.length; i++) {
			out[i] = x[i] * (1.0 + mod[scale * x.length + i]) + mod[shift * x.length + i];
		}

		return out;
	}

	/**
	 * {@code bias_dropout_add_scale} at inference: {@code residual + gate * x}.
	 *
	 * @param residual the residual stream
	 * @param x        the branch output
	 * @param mod      the modulation vector
	 * @param gate     the chunk holding the gate
	 * @return the updated residual stream
	 */
	private static double[] gatedResidual(double[] residual, double[] x, double[] mod, int gate) {
		double[] out = new double[x.length];
		for (int i = 0; i < x.length; i++) {
			out[i] = residual[i] + mod[gate * x.length + i] * x[i];
		}

		return out;
	}

	/**
	 * {@code nn.Linear}: {@code weight @ x + bias}, with the weight stored {@code [out, in]}.
	 *
	 * @param weight the weight
	 * @param bias   the bias, or null
	 * @param x      the input
	 * @return the output
	 */
	private static double[] linear(double[] weight, double[] bias, double[] x) {
		int out = weight.length / x.length;
		double[] y = new double[out];
		for (int o = 0; o < out; o++) {
			double sum = bias == null ? 0.0 : bias[o];
			for (int i = 0; i < x.length; i++) sum += weight[o * x.length + i] * x[i];
			y[o] = sum;
		}

		return y;
	}

	/**
	 * SiLU of every element.
	 *
	 * @param x the input
	 * @return {@code x * sigmoid(x)}
	 */
	private static double[] silu(double[] x) {
		double[] y = new double[x.length];
		for (int i = 0; i < x.length; i++) y[i] = x[i] / (1.0 + Math.exp(-x[i]));
		return y;
	}

	/**
	 * {@code nn.GELU(approximate='tanh')}.
	 *
	 * @param x the input
	 * @return the activation
	 */
	private static double gelu(double x) {
		return 0.5 * x * (1.0 + Math.tanh(Math.sqrt(2.0 / Math.PI) * (x + 0.044715 * x * x * x)));
	}

	/**
	 * Copies a weight to the host.
	 *
	 * @param key the published name
	 * @return the values
	 */
	private double[] weight(String key) {
		return weights.get(key).toArray();
	}
}
