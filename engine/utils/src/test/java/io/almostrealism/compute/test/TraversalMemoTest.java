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

package io.almostrealism.compute.test;

import io.almostrealism.uml.TraversalMemo;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * Tests how {@link TraversalMemo} decides that a node has already been visited, and for how long
 * it remembers.
 */
public class TraversalMemoTest extends TestSuiteBase {
	/** The nodes visited, in order. */
	private final List<Object> visited = new ArrayList<>();

	/** The memo under test. */
	private final TraversalMemo<Object, String> memo = new TraversalMemo<>();

	/**
	 * Visits a node, recording that its value was derived.
	 *
	 * @param node  the node
	 * @param value the value to derive
	 * @return the value the memo returns
	 */
	private String visit(Object node, String value) {
		return memo.visit(node, () -> {
			visited.add(node);
			return value;
		});
	}

	/** Within one traversal a node has one value, even if that value is null. */
	@Test(timeout = 10000)
	public void nodeIsVisitedOncePerTraversal() {
		Object node = new Object();
		Object empty = new Object();

		memo.during(() -> {
			Assert.assertEquals("first", visit(node, "first"));
			Assert.assertEquals("first", visit(node, "second"));
			Assert.assertNull(visit(empty, null));
			Assert.assertNull(visit(empty, "second"));
			return null;
		});

		Assert.assertEquals(List.of(node, empty), visited);
	}

	/** Nodes that are equal without being the same are visited separately. */
	@Test(timeout = 10000)
	public void equalNodesAreDistinct() {
		List<String> a = new ArrayList<>(List.of("node"));
		List<String> b = new ArrayList<>(List.of("node"));
		Assert.assertEquals(a, b);

		memo.during(() -> {
			Assert.assertEquals("a", visit(a, "a"));
			Assert.assertEquals("b", visit(b, "b"));
			return null;
		});
	}

	/** Nothing is remembered after the outermost step returns, or fails. */
	@Test(timeout = 10000)
	public void nothingOutlivesTheTraversal() {
		Object node = new Object();
		Assert.assertEquals("first", visit(node, "first"));
		Assert.assertEquals("second", visit(node, "second"));

		Assert.assertThrows(IllegalStateException.class, () -> memo.during(() -> {
			visit(node, "third");
			throw new IllegalStateException();
		}));
		Assert.assertEquals("fourth", visit(node, "fourth"));
	}
}
