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

package org.almostrealism.audio.data.test;

import org.almostrealism.audio.data.WaveDetails;
import org.almostrealism.audio.data.WaveDetailsStore;
import org.almostrealism.audio.data.WaveDetailsStore.NeighborResult;
import org.almostrealism.audio.data.WaveFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.List;

/**
 * Tests the behaviour {@link WaveDetailsStore} gives a store that does not override it.
 */
public class WaveDetailsStoreTest extends TestSuiteBase {
	/** What the store answers every search by embedding with. */
	private static final List<NeighborResult> FOUND = List.of(new NeighborResult("b", 0.5f));

	/** The embedding the store was last searched with, or {@code null}. */
	private PackedCollection searched;

	/** The values {@link #searched} held during the search. */
	private double[] searchedValues;

	/** The number of results the store was last asked for. */
	private int requested;

	/**
	 * A search around a record is a search by the pooled embedding of the frames the record
	 * sounds for, under the model asked for, and that embedding is released after the search,
	 * even when the search fails.
	 */
	@Test(timeout = 60000)
	public void searchAroundARecordUsesItsPooledEmbedding() {
		WaveDetailsStore store = store(false);

		Assert.assertEquals(FOUND, store.searchNeighbors(record(), "m", 7));
		Assert.assertEquals(7, requested);
		Assert.assertArrayEquals(new double[] { 2.0, 3.0 }, searchedValues, 1e-6);
		Assert.assertTrue("the pooled embedding must be released", searched.isDestroyed());

		searched = null;
		Assert.assertThrows(IllegalStateException.class, () -> store(true).searchNeighbors(record(), "m", 7));
		Assert.assertTrue("a failed search must release it too", searched.isDestroyed());
	}

	/** A record without features for the model has no neighbors, and the index is not searched. */
	@Test(timeout = 60000)
	public void searchAroundARecordWithoutFeaturesFindsNothing() {
		Assert.assertEquals(List.of(), store(false).searchNeighbors(record(), "other", 7));
		Assert.assertEquals(List.of(), store(false).searchNeighbors(new WaveDetails("c", 100), null, 7));
		Assert.assertNull(searched);
	}

	/** Returns a record that sounds for the first two of its four feature frames. */
	private WaveDetails record() {
		WaveDetails details = new WaveDetails("a", 100);
		details.setFrameCount(15);
		details.putFeatures(new WaveFeatures("m", 10.0, 1, 2, 4,
				pack(1.0, 2.0, 3.0, 4.0, 50.0, 60.0, 50.0, 60.0).reshape(4, 2)));
		return details;
	}

	/**
	 * Returns a store that implements only the search by embedding, and inherits the rest.
	 *
	 * @param fail whether a search by embedding fails once it has been recorded
	 */
	private WaveDetailsStore store(boolean fail) {
		return (WaveDetailsStore) Proxy.newProxyInstance(WaveDetailsStore.class.getClassLoader(),
				new Class<?>[] { WaveDetailsStore.class }, (proxy, method, args) -> {
					if (method.isDefault()) return InvocationHandler.invokeDefault(proxy, method, args);
					if (!method.getName().equals("searchNeighbors")) throw new UnsupportedOperationException(method.getName());

					searched = (PackedCollection) args[0];
					searchedValues = searched.toArray();
					requested = (int) args[1];
					if (fail) throw new IllegalStateException("the index cannot be searched");
					return FOUND;
				});
	}
}
