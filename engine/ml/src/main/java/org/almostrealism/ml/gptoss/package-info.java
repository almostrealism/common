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
 * The gpt-oss open-weight mixture-of-experts decoder, computed by {@code /pdsl/gpt_oss.pdsl}.
 *
 * <ul>
 *   <li>{@link org.almostrealism.ml.gptoss.GptOssConfig}: the sizes, read from a published
 *       {@code config.json};</li>
 *   <li>{@link org.almostrealism.ml.gptoss.GptOssCheckpoint}: a checkpoint with the published
 *       tensor names, its MXFP4 experts decoded on the device into the layout the model reads;</li>
 *   <li>{@link org.almostrealism.ml.gptoss.GptOss}: the compiled decoder.</li>
 * </ul>
 *
 * <p>The design, the status of each part and the stages of the replication are described in
 * {@code README.md} beside these classes.</p>
 */
package org.almostrealism.ml.gptoss;
