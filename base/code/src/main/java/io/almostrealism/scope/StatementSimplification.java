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

import io.almostrealism.code.OperationAdapter;
import io.almostrealism.code.Statement;
import io.almostrealism.kernel.KernelStructure;
import io.almostrealism.kernel.KernelStructureContext;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;

import java.util.ArrayList;
import java.util.List;

/**
 * The statements of one {@link Scope}, simplified: what each of them
 * {@link Statement#simplify(KernelStructureContext, int) simplifies} into, in the order the
 * statements run.
 *
 * <p>A statement may simplify into a statement or into a {@link Scope} that does the same thing.
 * The statements that run before the first such scope are the {@link #getLeading() leading}
 * statements, which remain statements of the simplified scope. Everything from that scope onward
 * is {@link #getFollowing() following}: each scope a statement became, in its place, and each run of
 * statements between or after them gathered into a scope of its own, so that the order in which
 * everything runs is the order of the statements. No position or count is assumed: a statement
 * may become a scope or not, and the statements that follow it keep their places either way.</p>
 *
 * <p>When no statement becomes a scope, every statement is a leading statement and nothing
 * follows, which is how a scope was simplified before statements could become scopes.</p>
 *
 * <p>A scope gathering a run of statements is named by
 * {@link OperationAdapter#functionName(Class)}, so its name and the names of the variables
 * declared for it, which are formed from its name, are unique within the kernel. The common
 * sub-expressions of the run are replaced within it ({@link Scope#processReplacements}), as those
 * of the leading statements are by the scope being simplified.</p>
 *
 * @param <T> the return type of the scope whose statements these are
 * @see Scope#simplify(KernelStructureContext, int)
 */
class StatementSimplification<T> {
	/** The scope whose statements are simplified. */
	private final Scope<T> scope;

	/** The context in which the statements are simplified. */
	private final KernelStructureContext context;

	/** The statements that run before the first scope a statement became. */
	private final List<Statement<?>> leading;

	/** The scopes that run after the leading statements, in order. */
	private final List<Scope<T>> following;

	/** The scopes among {@link #following} that gather a run of statements. */
	private final List<Scope<T>> runs;

	/** The run of statements that the next statement joins, or {@code null} to start a new one. */
	private Scope<T> run;

	/**
	 * Simplifies the statements of the given scope. A {@link Scope#isRequiredCall(Statement) call
	 * of a required scope} is not simplified: it becomes the call of the simplified required scope
	 * at the same position, because simplifying a required scope can remove arguments from its
	 * function.
	 *
	 * @param scope    the scope whose statements are simplified
	 * @param required the simplified {@link Scope#getRequiredScopes() required scopes} of the scope,
	 *                 in the same order
	 * @param context  the context in which the statements are simplified
	 */
	StatementSimplification(Scope<T> scope, List<Scope> required, KernelStructureContext context) {
		this.scope = scope;
		this.context = context;
		this.leading = new ArrayList<>();
		this.following = new ArrayList<>();
		this.runs = new ArrayList<>();

		for (Statement<?> statement : scope.getStatements()) {
			int call = scope.requiredScopeIndex(statement);

			if (call >= 0) {
				add(required.get(call).call());
			} else {
				place(statement, simplify(statement));
			}
		}

		for (Scope<T> run : runs) {
			List<Statement<?>> statements = new ArrayList<>(run.getStatements());
			run.getStatements().clear();
			run.getStatements().addAll(run.processReplacements(statements,
					ExpressionCache::getCurrentFrequentExpressions));
		}
	}

	/**
	 * Returns the statements that run before the first scope a statement became: all of them when
	 * none became a scope.
	 *
	 * @return the leading statements, in order, whose common sub-expressions are not yet replaced
	 */
	List<Statement<?>> getLeading() { return leading; }

	/**
	 * Returns the scopes that run after the {@link #getLeading() leading statements}, in order.
	 *
	 * @return the following scopes, empty when no statement became a scope
	 */
	List<Scope<T>> getFollowing() { return following; }

	/**
	 * Simplifies one statement, recording how long it took if {@link Scope#timing} is set.
	 *
	 * @param statement the statement
	 * @return what the statement simplified into
	 */
	private KernelStructure<?> simplify(Statement<?> statement) {
		long start = System.nanoTime();

		OperationMetadata metadata = context instanceof OperationInfo ?
				((OperationInfo) context).getMetadata() : scope.getMetadata();

		try {
			return statement.simplify(context);
		} finally {
			if (Scope.timing != null) {
				Scope.timing.recordDuration(metadata, scope.getMetadata(),
						"simplify", System.nanoTime() - start);
			}
		}
	}

	/**
	 * Places what a statement simplified into after everything placed before it.
	 *
	 * @param statement  the statement that was simplified, which names the failure if the result
	 *                   is neither a statement nor a scope
	 * @param simplified what it simplified into
	 * @throws IllegalStateException if the result is neither a statement nor a scope
	 */
	private void place(Statement<?> statement, KernelStructure<?> simplified) {
		if (simplified instanceof Scope) {
			following.add((Scope<T>) simplified);
			run = null;
		} else if (simplified instanceof Statement) {
			add((Statement<?>) simplified);
		} else {
			throw new IllegalStateException(statement + " simplified into " + simplified +
					", which is neither a statement nor a scope");
		}
	}

	/**
	 * Places a statement after everything placed before it: among the leading statements while no
	 * statement has become a scope, and otherwise in the run of statements that follows the last
	 * scope, which is started if the last thing placed was a scope.
	 *
	 * @param statement the statement
	 */
	private void add(Statement<?> statement) {
		if (following.isEmpty()) {
			leading.add(statement);
			return;
		}

		if (run == null) {
			run = new Scope<>(OperationAdapter.functionName(Scope.class), scope.getMetadata());
			following.add(run);
			runs.add(run);
		}

		run.getStatements().add(statement);
	}
}
