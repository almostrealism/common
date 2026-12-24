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
 * The native replication of MAGI-1, an autoregressive video diffusion model that denoises
 * consecutive chunks of frames at staggered noise levels: its configuration and checkpoint
 * layout ({@link org.almostrealism.ml.magi.Magi1Config}) and its transformer denoiser
 * ({@link org.almostrealism.ml.magi.Magi1Denoiser}). The design, the published sources and the
 * stages of the replication are in {@code engine/ml/docs/magi1-video-diffusion.md}.
 */
package org.almostrealism.ml.magi;
