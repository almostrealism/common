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

package org.almostrealism.dsl;

import io.almostrealism.relation.Graph;
import io.almostrealism.relation.Tree;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Exercises a parsed PDSL program through the general {@link Tree} and {@link Graph} contracts of
 * {@code base/relation}, which {@link PdslNode} implements, rather than through any PDSL-specific
 * member: the tree operations every {@link Tree} has must agree with the parse tree's own child
 * lists.
 */
public class PdslNodeTreeTest extends TestSuiteBase {

	/** The bundled SwiGLU feed-forward asset. */
	private static final String FEED_FORWARD_ASSET = "/pdsl/feed_forward.pdsl";

	/**
	 * A parsed program held as a {@code Tree<PdslNode>} streams its whole subtree in source
	 * pre-order through {@link Tree#children()}, starting at the program itself; {@link Tree#countNodes()}
	 * counts the same nodes; {@link Graph#neighbors} of every node is that node's child list; and the
	 * tree is nested at least as deep as program, definition, statement and expression.
	 */
	@Test(timeout = 60000)
	public void parsedProgramIsATree() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loader.readResource(FEED_FORWARD_ASSET));
		Tree<PdslNode> tree = program;
		Graph<PdslNode> graph = program;

		List<PdslNode> preOrder = new ArrayList<>();
		appendPreOrder(program, preOrder);

		List<PdslNode> streamed = tree.children().collect(Collectors.toList());
		Assert.assertSame("the subtree stream starts at the root", tree, streamed.get(0));
		Assert.assertEquals("the subtree stream is the source pre-order", preOrder, streamed);
		Assert.assertEquals("countNodes counts every node of the parse tree",
				preOrder.size(), tree.countNodes());
		Assert.assertTrue("a program with definitions has more than one node", tree.countNodes() > 1);

		for (PdslNode node : streamed) {
			Assert.assertEquals("the neighbors of a " + node.getClass().getSimpleName() + " are its children",
					node.getChildren(), new ArrayList<>(graph.neighbors(node)));
		}

		Assert.assertTrue("program, definition, statement and expression nest at least four deep",
				tree.treeDepth() >= 4);
	}

	/**
	 * Appends {@code node} and then, recursively, each of its children in order.
	 *
	 * @param node   the subtree root
	 * @param target the list to append to
	 */
	private static void appendPreOrder(PdslNode node, List<PdslNode> target) {
		target.add(node);
		for (PdslNode child : node.getChildren()) {
			appendPreOrder(child, target);
		}
	}
}
