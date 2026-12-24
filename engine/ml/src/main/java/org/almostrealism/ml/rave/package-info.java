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
 * The RAVE realtime audio variational autoencoder (Caillon and Esling, 2021): a multiband filter
 * bank, a convolutional encoder to a variational latent, and a convolutional decoder whose
 * waveform, loudness and filtered-noise branches synthesize the bands.
 *
 * <p>{@link org.almostrealism.ml.rave.Rave} is the entry point, {@link org.almostrealism.ml.rave.RaveConfig}
 * the published configuration and checkpoint key mapping, and
 * {@link org.almostrealism.ml.rave.RaveEncoder} and {@link org.almostrealism.ml.rave.RaveDecoder}
 * the two halves, whose units are described in the PDSL asset {@code /pdsl/audio/rave.pdsl}. The
 * architecture and the replication's stages are described in {@code engine/ml/docs/rave.md}.</p>
 */
package org.almostrealism.ml.rave;
