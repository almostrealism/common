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

package io.almostrealism.scope;

import io.almostrealism.code.Statement;
import io.almostrealism.expression.Expression;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;

/**
 * Read-only walker that collects every {@link Expression} root reachable from a
 * {@link Scope} tree, so that analyses which operate on a flat collection of
 * expression roots (such as counting the expression nodes a compiled kernel holds)
 * can be applied to compile-pipeline output.
 *
 * <h2>What gets collected</h2>
 * <p>The collector only walks the tree. Each scope reached by walking
 * {@link Scope#getChildren()} says which expressions it holds through
 * {@link Scope#appendExpressionRoots(List)}, and each of its statements through
 * {@link Statement#appendExpressionRoots(List)}: a write (an assignment or an
 * atomic accumulation) contributes its destination and value, a {@link Method} call
 * itself (its arguments are its children), a {@link Cases} scope its branch conditions
 * and a {@link Repeated} loop its condition and stride. Every statement type states
 * its expressions there, so none is skipped.</p>
 *
 * <p>Identity-shared sub-trees are not removed up front: the collector simply
 * appends every Expression it finds, and an analysis that must count a shared
 * node once deduplicates during its own walk.</p>
 *
 * <p>The collector never mutates the scope tree, never calls {@link Expression#simplify}
 * or any other rewriter, and is safe to invoke on an in-use compiled scope.</p>
 */
public class ScopeExpressionCollector {

	/**
	 * Static-only utility.
	 */
	private ScopeExpressionCollector() {
	}

	/**
	 * Walks the given scope tree and returns every {@link Expression} root that a scope
	 * in it {@link Scope#appendExpressionRoots(List) holds}.
	 *
	 * <p>Scope-tree traversal is iterative and identity-deduplicated so that DAG-shared
	 * sub-scopes are visited only once.</p>
	 *
	 * @param root the root scope to walk; {@code null} is treated as an empty result
	 * @return a list of expression roots in walk order (not deduplicated by equals)
	 */
	public static List<Expression<?>> collect(Scope<?> root) {
		List<Expression<?>> roots = new ArrayList<>();
		if (root == null) return roots;

		IdentityHashMap<Scope<?>, Boolean> visited = new IdentityHashMap<>();
		ArrayDeque<Scope<?>> stack = new ArrayDeque<>();
		stack.push(root);

		while (!stack.isEmpty()) {
			Scope<?> s = stack.pop();
			if (visited.put(s, Boolean.TRUE) != null) continue;

			s.appendExpressionRoots(roots);

			for (Scope<?> child : s.getChildren()) {
				if (child != null) stack.push(child);
			}
		}

		return roots;
	}
}
