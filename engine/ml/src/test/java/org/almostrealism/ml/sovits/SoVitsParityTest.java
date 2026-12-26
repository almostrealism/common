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

package org.almostrealism.ml.sovits;

import io.almostrealism.compute.Process;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.ml.StateDictionary;
import org.almostrealism.model.CompiledModel;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.util.Arrays;

/**
 * Numerical parity of {@link SoVitsModel} against the published so-vits-svc 4.1 code, over
 * the fixture {@code engine/ml/scripts/dump_sovits_references.py} writes: the reference model at
 * the published default configuration with seeded random weights (no pretrained or voice
 * weights), synthetic inputs, the random tensors its inference drew, and its outputs at each
 * stage. See {@code engine/ml/docs/so-vits-svc.md} for how the owner produces the fixture.
 *
 * <p>The fixture directory holds {@code weights/} (the reference state dictionary under its
 * published names) and {@code references/} (inputs, recorded noise and stage outputs). It is
 * found through {@code AR_SOVITS_REFERENCES} or the git-ignored build-output default; without it
 * the test is skipped with a message naming what is missing.</p>
 *
 * <p>The tolerances are relative to the largest reference magnitude of each stage. They have not
 * yet been calibrated against a produced fixture; the first run on a host with the fixture logs
 * the actual errors of every stage.</p>
 */
public class SoVitsParityTest extends TestSuiteBase {

	/** The environment variable or system property naming the fixture directory. */
	private static final String FIXTURE_PROPERTY = "AR_SOVITS_REFERENCES";

	/** Candidate locations of the fixture. */
	private static final String[] FIXTURE_DIRS = {
			System.getProperty(FIXTURE_PROPERTY, System.getenv(FIXTURE_PROPERTY)),
			"target/test-classes/sovits-references",
			"engine/ml/target/test-classes/sovits-references"
	};

	/** Permitted error of the encoder and flow stages, relative to the stage's largest magnitude. */
	private static final double LATENT_TOLERANCE = 1e-3;

	/** Permitted error of the excitation and the waveform, relative to the stage's largest magnitude. */
	private static final double WAVEFORM_TOLERANCE = 1e-2;

	/**
	 * The prior statistics, the flow output, the merged excitation, the decoder output and the
	 * compiled model's waveform match the reference given its inputs and recorded random tensors.
	 * Each stage is fed the reference's input to that stage, so a discrepancy is located in the
	 * first stage that reports it.
	 *
	 * @throws IOException if the fixture cannot be read
	 */
	@Test(timeout = 40 * 60000)
	public void matchesReference() throws IOException {
		File fixture = null;
		for (String candidate : FIXTURE_DIRS) {
			if (candidate != null && new File(candidate, "references").isDirectory()
					&& new File(candidate, "weights").isDirectory()) {
				fixture = new File(candidate);
				break;
			}
		}

		requireLocalResource("so-vits-svc reference fixture with weights/ and references/ (tried "
				+ Arrays.toString(FIXTURE_DIRS) + "; produce it with engine/ml/scripts/dump_sovits_references.py)",
				FIXTURE_PROPERTY, fixture != null);

		StateDictionary weights = new StateDictionary(new File(fixture, "weights").getPath());
		StateDictionary references = new StateDictionary(new File(fixture, "references").getPath());
		try {
			PackedCollection content = references.require("content");
			PackedCollection f0 = references.require("f0");
			PackedCollection uv = references.require("uv");
			PackedCollection speaker = references.require("speaker");
			int frames = f0.getShape().length(1);
			SoVitsModel model = new SoVitsModel(SoVitsConfig.published(), weights, 1, frames);
			Process.optimized(model.setup()).get().run();

			PackedCollection x = model.priorInput(cp(content), cp(f0), cp(uv)).evaluate();
			for (int i = 0; i < model.getConfig().getEncoderLayers(); i++) {
				x = model.encoderLayer(i, cp(x)).evaluate();
			}

			assertMatches("prior", model.priorStatistics(cp(x)), references.require("prior_stats"), LATENT_TOLERANCE);

			CollectionProducer g = model.speakerEmbedding(cp(speaker));
			PackedCollection z = model.priorSample(cp(references.require("prior_stats")),
					cp(references.require("prior_noise"))).evaluate();
			for (int c = model.getConfig().getFlowCouplings() - 1; c > 0; c--) {
				z = model.couplingInverse(c, cp(z), g).evaluate();
			}

			assertMatches("flow", model.couplingInverse(0, cp(z), g), references.require("flow_output"), LATENT_TOLERANCE);
			assertMatches("source", model.harmonicSource(cp(f0), cp(references.require("initial_phase")),
					cp(references.require("excitation_noise"))), references.require("source"), WAVEFORM_TOLERANCE);

			PackedCollection source = references.require("source");
			PackedCollection y = model.decoderInput(cp(references.require("flow_output")), g).evaluate();
			for (int i = 0; i < model.getConfig().getUpsampleStages(); i++) {
				y = model.decoderStage(i, cp(y), cp(source)).evaluate();
			}

			assertMatches("decoder", model.decoderOutput(cp(y)), references.require("output"), WAVEFORM_TOLERANCE);

			CompiledModel compiled = model.compile(false);
			PackedCollection output = compiled.forward(content, references.require("excitation_noise"), f0, uv,
					speaker, references.require("prior_noise"), references.require("initial_phase"));
			assertMatches("endToEnd", cp(output), references.require("output"), WAVEFORM_TOLERANCE);
			compiled.destroy();
			model.destroy();
		} finally {
			references.destroy();
			weights.destroy();
		}
	}

	/**
	 * Logs and asserts the largest error of a stage relative to the reference's largest magnitude.
	 *
	 * @param stage     the stage name
	 * @param actual    the computed stage
	 * @param expected  the reference stage
	 * @param tolerance the permitted relative error
	 */
	private void assertMatches(String stage, CollectionProducer actual, PackedCollection expected, double tolerance) {
		double[] a = actual.evaluate().doubleStream().toArray();
		double[] e = expected.doubleStream().toArray();
		Assert.assertEquals(stage + " length", e.length, a.length);

		double peak = 0;
		double error = 0;
		for (int i = 0; i < e.length; i++) {
			peak = Math.max(peak, Math.abs(e[i]));
			error = Math.max(error, Math.abs(a[i] - e[i]));
		}

		double relative = error / Math.max(peak, 1e-12);
		log(stage + "MaxError=" + error + " " + stage + "Peak=" + peak + " " + stage + "Relative=" + relative);
		Assert.assertTrue(stage + " differs from the reference by " + relative + " of its peak", relative <= tolerance);
	}
}
