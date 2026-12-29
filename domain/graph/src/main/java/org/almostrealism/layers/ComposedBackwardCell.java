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

import io.almostrealism.lifecycle.Destroyable;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Producer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.graph.CellularPropagation;
import org.almostrealism.graph.Receptor;
import org.almostrealism.hardware.OperationList;

import java.util.function.Supplier;

/**
 * The backward cell of a layer that composes its main input with the output of an auxiliary
 * branch. It propagates the gradient it receives to both operands: first to the branch, then to
 * the main input, whose downstream receptor is the one {@link #setReceptor set} on this cell.
 *
 * <p>The cell owns the {@link BackPropagationCell} of each operand, and destroying it destroys
 * both. It borrows the branch itself, to which it only forwards the parameter update.</p>
 *
 * @see LayerRoutingFeatures
 */
public class ComposedBackwardCell implements LayerFeatures.LearningCell, Destroyable {
	/** The name of the composed layer. */
	private final String name;

	/** The auxiliary branch, which is not owned by this cell. */
	private final CellularPropagation<PackedCollection> branch;

	/** Propagates the gradient to the main input. */
	@Owned
	private BackPropagationCell main;

	/** Propagates the gradient to the auxiliary branch. */
	@Owned
	private BackPropagationCell auxiliary;

	/**
	 * Creates the backward cell of a composed layer.
	 *
	 * @param name      the name of the composed layer
	 * @param branch    the auxiliary branch, which receives parameter updates if it is {@link Learning}
	 * @param main      propagates the gradient to the main input; owned by this cell from now on
	 * @param auxiliary propagates the gradient to the backward cell of {@code branch}, which is
	 *                  already its receptor; owned by this cell from now on
	 */
	public ComposedBackwardCell(String name, CellularPropagation<PackedCollection> branch,
								BackPropagationCell main, BackPropagationCell auxiliary) {
		this.name = name;
		this.branch = branch;
		this.main = main;
		this.auxiliary = auxiliary;
	}

	@Override
	public void setParameterUpdate(ParameterUpdate<PackedCollection> update) {
		if (branch instanceof Learning) {
			((Learning) branch).setParameterUpdate(update);
		}
	}

	@Override
	public Supplier<Runnable> push(Producer<PackedCollection> input) {
		OperationList op = new OperationList(name + " Composed Backward");
		op.add(auxiliary.push(input));
		op.add(main.push(input));
		return op;
	}

	@Override
	public void setReceptor(Receptor<PackedCollection> r) { main.setReceptor(r); }
}
