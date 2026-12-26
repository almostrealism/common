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

/**
 * A masked diffusion language model (MDLM): a bidirectional transformer denoiser that predicts the
 * tokens of masked positions, and the reverse process that generates text by unmasking a sequence of
 * mask tokens over several steps rather than left to right.
 *
 * <p>{@link org.almostrealism.ml.mdlm.MaskedDiffusionConfig} holds the architecture and the
 * published checkpoint key mapping, {@link org.almostrealism.ml.mdlm.MaskedDiffusionLanguageModel}
 * is the denoiser, and {@link org.almostrealism.ml.mdlm.MaskedDiffusionSamplingStrategy} is the
 * reverse process run by {@link org.almostrealism.ml.diffusion.DiffusionSampler}. The design, the model
 * survey and the sources of every structural detail are in this package's {@code README.md}.</p>
 */
package org.almostrealism.ml.mdlm;
