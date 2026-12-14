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

/**
 * Background analysis of audio samples that derives musical attributes from the signal: the
 * {@link org.almostrealism.audio.analysis.KeyEstimator} estimates a sample's musical key from its
 * chroma, and the {@link org.almostrealism.audio.analysis.TempoEstimator} estimates its tempo from
 * an onset-strength envelope. Both are built on the spectral and temporal primitives of
 * {@code compute/time}, report their results as the value types in
 * {@link org.almostrealism.audio.data}, and report no value for material that lacks the attribute
 * (atonal or percussive material has no key; one-shots and material without a steady pulse have no
 * tempo).
 */
package org.almostrealism.audio.analysis;
