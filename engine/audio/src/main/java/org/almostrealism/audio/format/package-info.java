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
 * Audio container and codec formats that can be read into
 * {@link org.almostrealism.audio.data.WaveData}.
 *
 * <p>{@link org.almostrealism.audio.format.AudioFileType} is the single list of
 * supported formats and extensions (WAV, AIFF/AIFF-C, FLAC, MP3) and dispatches
 * by extension to an {@link org.almostrealism.audio.format.AudioFileDecoder}.
 * Each decoder offers a cheap header probe and a full decode; both are pure
 * host-side reads, and every decoder produces the same planar, normalised PCM at
 * the file's native sample rate and channel count, staged through
 * {@link org.almostrealism.audio.format.PcmStaging}.</p>
 */
package org.almostrealism.audio.format;
