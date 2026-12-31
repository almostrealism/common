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

package org.almostrealism.studio.ml;

import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.model.Model;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests the rate accessors and the unsupported-direction contract of
 * {@link CompiledModelAutoEncoder}. An instance built with no encoder and no decoder reports
 * the configured rates but refuses to encode, decode, or expose an audio shape, and exposes
 * both compiled models as {@code null}. An instance with an encoder returns encodings that a
 * computation can be composed over.
 */
public class CompiledModelAutoEncoderTest extends TestSuiteBase {
	/** Audio sample rate used by the test instances. */
	private static final double SAMPLE_RATE = 44100;

	/** Latent sample rate used by the test instances. */
	private static final double LATENT_RATE = 21.5;

	/** Maximum duration used by the test instances. */
	private static final double MAX_DURATION = 11.0;

	/** The rate accessors return exactly the values supplied to the constructor. */
	@Test(timeout = 60000)
	public void reportsConfiguredRates() {
		CompiledModelAutoEncoder autoencoder = decoderOnly();

		Assert.assertEquals(SAMPLE_RATE, autoencoder.getSampleRate(), 0.0);
		Assert.assertEquals(LATENT_RATE, autoencoder.getLatentSampleRate(), 0.0);
		Assert.assertEquals(MAX_DURATION, autoencoder.getMaximumDuration(), 0.0);
	}

	/**
	 * With no encoder, {@link CompiledModelAutoEncoder#encode} and {@link
	 * CompiledModelAutoEncoder#getAudioShape()} report the missing encoder, and
	 * {@link CompiledModelAutoEncoder#getEncoder()} is {@code null}.
	 */
	@Test(timeout = 60000)
	public void encodingWithoutEncoderIsUnsupported() {
		CompiledModelAutoEncoder autoencoder = decoderOnly();

		Assert.assertNull(autoencoder.getEncoder());

		PackedCollection latent = pack(1, 2, 3);
		try {
			autoencoder.encode(cp(latent));
			Assert.fail("Expected encode without an encoder to be unsupported");
		} catch (UnsupportedOperationException expected) {
			// expected
		}

		try {
			autoencoder.getAudioShape();
			Assert.fail("Expected the audio shape without an encoder to be unsupported");
		} catch (UnsupportedOperationException expected) {
			// expected
		}
	}

	/**
	 * With no decoder, {@link CompiledModelAutoEncoder#decode} reports the missing decoder and
	 * {@link CompiledModelAutoEncoder#getDecoder()} is {@code null}.
	 */
	@Test(timeout = 60000)
	public void decodingWithoutDecoderIsUnsupported() {
		CompiledModelAutoEncoder autoencoder = decoderOnly();

		Assert.assertNull(autoencoder.getDecoder());

		try {
			autoencoder.decode(cp(pack(1, 2, 3)));
			Assert.fail("Expected decode without a decoder to be unsupported");
		} catch (UnsupportedOperationException expected) {
			// expected
		}
	}

	/** Destroying an instance that compiled no models leaves both models {@code null}. */
	@Test(timeout = 60000)
	public void destroyWithoutModelsIsNoOp() {
		CompiledModelAutoEncoder autoencoder = decoderOnly();
		autoencoder.destroy();

		Assert.assertNull(autoencoder.getEncoder());
		Assert.assertNull(autoencoder.getDecoder());
	}

	/**
	 * An encoding has the shape the encoder was compiled to produce, so it can be composed with
	 * before anything is computed, and nothing is until the whole is evaluated.
	 */
	@Test(timeout = 60000)
	public void encodingIsComposedBeforeItIsComputed() {
		Model encoder = new Model(shape(1, 2, 3));
		encoder.add(scale(shape(1, 2, 3), 2.0));
		CompiledModelAutoEncoder autoencoder = new CompiledModelAutoEncoder(encoder.compile(false), null,
				SAMPLE_RATE, LATENT_RATE, MAX_DURATION);

		try {
			PackedCollection audio = new PackedCollection(shape(2, 3)).fill(1.0);
			CollectionProducer encoding = c(autoencoder.encode(
					cp(audio).multiply(cp(pack(1, 2, 3, 4, 5, 6).reshape(2, 3))).reshape(shape(1, 2, 3))));
			Assert.assertEquals(shape(1, 2, 3), encoding.getShape());

			CollectionProducer transposed = encoding.reshape(shape(2, 3)).transpose();
			audio.fill(10.0);
			Assert.assertArrayEquals(new double[] { 20, 80, 40, 100, 60, 120 },
					transposed.evaluate().toArray(), 1e-4);
		} finally {
			autoencoder.destroy();
		}
	}

	/**
	 * Returns an instance built through the decoder-only constructor with a {@code null}
	 * decoder, so that neither direction is available.
	 */
	private CompiledModelAutoEncoder decoderOnly() {
		return new CompiledModelAutoEncoder((CompiledModel) null, SAMPLE_RATE, LATENT_RATE, MAX_DURATION);
	}
}
