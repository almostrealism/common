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

package org.almostrealism.layers;

import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Composition;
import io.almostrealism.relation.Producer;
import org.almostrealism.CodeFeatures;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.CellularPropagation;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;

import java.util.function.Supplier;

/**
 * The backward cell of a layer that composes its input with the output of an auxiliary branch
 * (see {@link LayerRoutingFeatures#compose}): the gradient it receives is pushed through two
 * {@link BackPropagationCell}s, one for each operand of the composition. The auxiliary cell
 * delivers its gradient into the branch's own backward cell, and the main cell into whatever
 * receptor this cell is given, which is the backward cell of the preceding layer.
 *
 * <p>This cell creates both propagation cells and owns them, so destroying it destroys them and
 * releases the gradient buffers their propagations allocated. The branch and the input records
 * belong to others and are left alone.</p>
 */
public class ComposedBackwardCell implements LayerFeatures.LearningCell, CodeFeatures {
	/** A human-readable label for the composed layer, used to name the backward operation. */
	private final String name;

	/** Propagates the gradient to the main input. */
	@Owned
	private BackPropagationCell main;

	/** Propagates the gradient to the auxiliary branch. */
	@Owned
	private BackPropagationCell auxiliary;

	/** The auxiliary branch, which receives parameter updates, or {@code null} if it does not learn. */
	private final Learning branch;

	/**
	 * Creates the backward cell of a composed layer, along with the propagation cell of each
	 * operand. The auxiliary propagation delivers into the backward cell of {@code aux}.
	 *
	 * @param name      a human-readable label for the composed layer
	 * @param operator  the composition of the main input and the output of the branch
	 * @param mainInput supplies the record of the main input, read when a backward pass is pushed
	 * @param auxInput  the record of the output of the branch
	 * @param aux       the auxiliary branch, which receives the parameter update of this cell if
	 *                  it is {@link Learning}
	 */
	public ComposedBackwardCell(String name, Composition<PackedCollection> operator,
								Supplier<PackedCollection> mainInput, PackedCollection auxInput,
								CellularPropagation<PackedCollection> aux) {
		this.name = name;
		this.branch = aux instanceof Learning ? (Learning) aux : null;

		String mainName = name + " main";
		this.main = new BackPropagationCell(mainName,
				DefaultGradientPropagation.create(mainName, in -> operator.compose(in, p(auxInput))));
		this.main.setForwardInput(mainInput);

		String auxName = name + " aux";
		this.auxiliary = new BackPropagationCell(auxName,
				DefaultGradientPropagation.create(auxName, in -> operator.compose(p(mainInput.get()), in)));
		this.auxiliary.setForwardInput(auxInput);
		this.auxiliary.setReceptor(aux.getBackward());
	}

	/** Passes the parameter update to the auxiliary branch, if it learns. */
	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		if (branch != null) branch.setParameterUpdate(update);
	}

	/**
	 * Pushes the gradient through the auxiliary propagation and then the main propagation.
	 *
	 * @param input the gradient with respect to the output of the composed layer
	 * @return the operation that performs both propagations
	 */
	@Override
	public Supplier<Runnable> push(Producer<PackedCollection> input) {
		OperationList op = new OperationList(name + " Composed Backward");
		op.add(auxiliary.push(input));
		op.add(main.push(input));
		return op;
	}

	/** Sets the receptor of the main propagation, which is the backward cell of the preceding layer. */
	@Override
	public void setReceptor(Receptor<PackedCollection> r) {
		main.setReceptor(r);
	}

	/** Returns the receptor of the main propagation. */
	@Override
	public Receptor<PackedCollection> getReceptor() { return main.getReceptor(); }
}
