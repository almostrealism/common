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

package org.almostrealism.ml;

import org.almostrealism.collect.PackedCollection;
import org.almostrealism.layers.AdapterConfig;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * Checks {@link ModelBundle#requireConfig(String, String)}: a bundle is accepted for a model whose
 * value of a configuration entry is the bundle's, and refused, naming the entry and both values,
 * when the values differ or the bundle records none.
 */
public class ModelBundleRequireConfigTest extends TestSuiteBase {

	/**
	 * An adapter bundle of rank 4 with one recorded entry, {@code first_adapted_layer = 46}.
	 *
	 * @return the bundle, owned by the caller
	 */
	private static ModelBundle bundle() {
		Map<String, PackedCollection> weights = new HashMap<>();
		weights.put("layers.46.q_proj.lora_a", new PackedCollection(4, 8));
		weights.put("layers.46.q_proj.lora_b", new PackedCollection(8, 4));
		return ModelBundle.forAdapter(weights, new AdapterConfig().rank(4), "checkpoint")
				.config("first_adapted_layer", "46").build();
	}

	/** Matching values, including the rank {@link ModelBundle#forAdapter} records, are accepted. */
	@Test(timeout = 60000)
	public void matchingValuesAreAccepted() {
		ModelBundle bundle = bundle();
		try {
			bundle.requireConfig("first_adapted_layer", "46");
			bundle.requireConfig("rank", "4");
			Assert.assertEquals("46", bundle.getConfig().get("first_adapted_layer"));
			Assert.assertEquals("4", bundle.getConfig().get("rank"));
		} finally {
			bundle.destroy();
		}
	}

	/** A different value is refused with the entry and both values in the message. */
	@Test(timeout = 60000)
	public void differentValueIsRefused() {
		ModelBundle bundle = bundle();
		try {
			bundle.requireConfig("rank", "8");
			Assert.fail("A bundle of rank 4 was accepted for adapters of rank 8");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals("The bundle's rank is 4, not 8", expected.getMessage());
		} finally {
			bundle.destroy();
		}
	}

	/** An entry the bundle does not record is refused rather than treated as matching. */
	@Test(timeout = 60000)
	public void missingEntryIsRefused() {
		ModelBundle bundle = bundle();
		try {
			bundle.requireConfig("seq_len", "64");
			Assert.fail("A bundle without a seq_len was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertEquals("The bundle's seq_len is null, not 64", expected.getMessage());
		} finally {
			bundle.destroy();
		}
	}

	/**
	 * Both refusals are told apart from any other refused argument by their type, so that a caller
	 * can say that the bundle belongs to another model.
	 */
	@Test(timeout = 60000)
	public void refusalsAreMismatches() {
		ModelBundle bundle = bundle();
		try {
			Assert.assertThrows(BundleMismatchException.class, () -> bundle.requireConfig("rank", "8"));
			Assert.assertThrows(BundleMismatchException.class, () -> bundle.requireConfig("seq_len", "64"));
		} finally {
			bundle.destroy();
		}
	}
}
