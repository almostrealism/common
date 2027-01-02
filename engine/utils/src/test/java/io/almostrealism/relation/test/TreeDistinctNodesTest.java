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

package io.almostrealism.relation.test;

import io.almostrealism.relation.Tree;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Verifies {@link Tree#countDistinctNodes()}: it counts what collecting {@link Tree#children()}
 * into a set counts, but visits each node object once, so a heavily shared tree, which has
 * exponentially many paths, is counted in time linear in its node objects.
 */
public class TreeDistinctNodesTest extends TestSuiteBase {

	/** A tree node identified, for equality, by its label. */
	private static final class Labelled implements Tree<Labelled> {
		/** The label that identifies this node for equality. */
		private final String label;

		/** The children of this node. */
		private final List<Labelled> children;

		/**
		 * Creates a node.
		 *
		 * @param label    the label that identifies the node for equality
		 * @param children the children of the node
		 */
		Labelled(String label, List<Labelled> children) {
			this.label = label;
			this.children = children;
		}

		@Override
		public Collection<Labelled> getChildren() { return children; }

		@Override
		public boolean equals(Object o) {
			return o instanceof Labelled && Objects.equals(label, ((Labelled) o).label);
		}

		@Override
		public int hashCode() { return label.hashCode(); }

		/**
		 * Builds a chain in which every node reads the node below it twice, so the number of
		 * paths from the top doubles at every level.
		 *
		 * @param depth the number of levels above the bottom node
		 * @return the top of the chain
		 */
		static Labelled sharedChain(int depth) {
			Labelled node = new Labelled("level0", List.of());
			for (int i = 1; i <= depth; i++) {
				node = new Labelled("level" + i, List.of(node, node));
			}

			return node;
		}
	}

	/** A small shared tree is counted exactly as a set of its path-enumerated nodes. */
	@Test(timeout = 10000)
	public void matchesTheSetOfAllNodes() {
		Labelled leaf = new Labelled("leaf", List.of());
		Labelled equalLeaf = new Labelled("leaf", List.of());
		Labelled middle = new Labelled("middle", List.of(leaf, equalLeaf));
		Labelled root = new Labelled("root", List.of(middle, middle, leaf));

		int expected = root.children().collect(Collectors.toSet()).size();
		Assert.assertEquals(3, expected);
		Assert.assertEquals(expected, root.countDistinctNodes());

		Labelled chain = Labelled.sharedChain(8);
		Assert.assertEquals(chain.children().collect(Collectors.toSet()).size(), chain.countDistinctNodes());
	}

	/**
	 * A chain with 2^60 paths from its top is counted by visiting each of its 61 node objects
	 * once; enumerating its paths would never finish.
	 */
	@Test(timeout = 10000)
	public void sharedTreeIsCountedByNodeNotByPath() {
		Assert.assertEquals(61, Labelled.sharedChain(60).countDistinctNodes());
	}

	/**
	 * {@link Tree#findRepeatedNodes} tells apart trees with the same number of distinct nodes that
	 * hold them in different places, treats the nodes its argument identifies as the same, and
	 * visits each node object once.
	 */
	@Test(timeout = 10000)
	public void repeatedNodesAreFoundInTheirPlaces() {
		Labelled a = new Labelled("a", List.of());
		Labelled b = new Labelled("b", List.of());
		Labelled equalToA = new Labelled("a", List.of());

		Labelled first = new Labelled("root", List.of(a, equalToA, b));
		Labelled second = new Labelled("root", List.of(a, b, b));
		Assert.assertEquals(first.countDistinctNodes(), second.countDistinctNodes());
		Assert.assertEquals(List.of(2, 1), first.findRepeatedNodes(node -> node));
		Assert.assertEquals(List.of(3, 2), second.findRepeatedNodes(node -> node));

		Labelled distinct = new Labelled("root", List.of(a, b));
		Assert.assertEquals(List.of(), distinct.findRepeatedNodes(node -> node));
		Assert.assertEquals(List.of(2, 1),
				distinct.findRepeatedNodes(node -> node.getChildren().isEmpty()));

		Assert.assertEquals(120, Labelled.sharedChain(60).findRepeatedNodes(node -> node).size());
	}

	/**
	 * {@link Tree#findPlaces} reports every place that holds an accepted node, with the numbers
	 * {@link Tree#findRepeatedNodes} uses, and visits the children of each node object once.
	 */
	@Test(timeout = 10000)
	public void acceptedNodesAreFoundInTheirPlaces() {
		Labelled a = new Labelled("a", List.of());
		Labelled b = new Labelled("b", List.of());
		Labelled root = new Labelled("root", List.of(new Labelled("inner", List.of(a, b)), a));

		Assert.assertEquals(List.of(2, 3), root.findPlaces(a::equals));
		Assert.assertEquals(List.of(3, 2), root.findRepeatedNodes(node -> node));
		Assert.assertEquals(List.of(4), root.findPlaces(b::equals));
		Assert.assertEquals(List.of(0), root.findPlaces(root::equals));
		Assert.assertEquals(List.of(), root.findPlaces(node -> false));
	}

	/**
	 * {@link Tree#countDistinctInstances(Collection)} counts node objects by identity across
	 * several roots: equal but separate objects are counted separately, an object shared by two
	 * roots is counted once, and a {@code null} root is skipped.
	 */
	@Test(timeout = 10000)
	public void distinctInstancesAreCountedByIdentityAcrossRoots() {
		Labelled leaf = new Labelled("leaf", List.of());
		Labelled equalLeaf = new Labelled("leaf", List.of());
		Labelled middle = new Labelled("middle", List.of(leaf, equalLeaf));
		Labelled root = new Labelled("root", List.of(middle, middle, leaf));
		Labelled other = new Labelled("other", List.of(middle));

		Assert.assertEquals(4, Tree.countDistinctInstances(List.of(root)));
		Assert.assertEquals(5, Tree.countDistinctInstances(Arrays.asList(root, other, null, root)));
		Assert.assertEquals(0, Tree.countDistinctInstances(List.of()));
	}

	/** A shared chain is counted by visiting each node object once, from every root. */
	@Test(timeout = 10000)
	public void sharedTreeInstancesAreCountedByNodeNotByPath() {
		Labelled chain = Labelled.sharedChain(60);
		Assert.assertEquals(61, Tree.countDistinctInstances(List.of(chain, chain)));
	}
}
