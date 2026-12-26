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

package org.almostrealism.layers;

import io.almostrealism.collect.Shape;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.relation.Factor;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.OperationList;

import java.util.ArrayList;
import java.util.List;

/**
 * A linear layer whose frozen base weight {@code W} ({@code [out, in]}) is adapted by one of the
 * {@link LowRankAdapter.Type forms} of the LoRA family that rescale or factor the weight, for
 * training: DoRA over rows or columns, BoRA, or LoRA-XS (alone or with magnitudes). Plain LoRA is
 * {@link LoRALinear}'s, which applies its delta to the activations without forming the weight.
 *
 * <p>The layer owns the adapter's factors and holds them as a {@link LowRankAdapter}, whose
 * {@link LowRankAdapter#adapt(CollectionProducer) adapted weight} is the weight of the forward
 * pass: built in the computation graph on every forward pass, in the factor layout an adapter
 * checkpoint holds, so the weight trained here is the one a checkpoint applies at inference, and
 * {@code getAdapter().adapt(cp(getBaseWeights()))} is a producer of the trained weight, for deploying
 * it as a plain dense layer. The output is {@code V @ x + bias}, with the base bias, which is not
 * adapted.</p>
 *
 * <p>New factors are initialized by the layer's {@link #setup() setup} operation, which runs when
 * the model holding the layer is compiled or reset, as for {@link LayerFeatures#dense dense} layers;
 * compiling or resetting the model again therefore discards what the factors have learned. A layer
 * created {@linkplain #LoRAVariantLinear(TraversalPolicy, PackedCollection, PackedCollection,
 * LowRankAdapter) over trained factors} keeps them.
 * Once new factors are set up, the layer computes what the base layer computes: the delta is exactly zero
 * (the up projection, or the LoRA-XS core, starts at zero), and each magnitude starts at
 * {@linkplain LowRankAdapter#rowDivisors the norm} the forward pass divides it by, computed by the same
 * graph, so every rescaling factor is one. The forms without a column magnitude reproduce the
 * base output bit for bit, as every form does on a backend with strict arithmetic. The setup and
 * forward kernels write the column norm as the same expression, but the forward kernel divides by
 * it in place, and a backend that compiles with fast math (Metal) may round that division
 * differently, which moves the output by a few units of single-precision rounding.</p>
 *
 * <p>Only the adapter's own trained factors are among this layer's {@link #getWeights() weights}:
 * the down and up projections (or the core alone, for LoRA-XS) and the magnitudes. Its backward
 * pass forms no gradient for the base weight, bias or the fixed LoRA-XS bases. The base weight and
 * bias are shared with the caller by reference: the layer never copies them, never releases them,
 * and does not freeze them; a model that owns the base
 * {@link org.almostrealism.model.Model#freeze(java.util.Collection) freezes} it, as with
 * {@link LoRALinear}.</p>
 *
 * @see LowRankAdapter
 * @see LoRAVariantProjectionFactory
 * @see LoRALinear
 */
public class LoRAVariantLinear extends AdapterLinear {

	/** The adapter over the factors this layer owns and trains. */
	private final LowRankAdapter adapter;

	/** The layer that backs the forward and backward cells, built and so owned by this layer. */
	@Owned
	private CellularLayer delegate;

	/** The fixed LoRA-XS bases this layer created, and so releases; empty for the other forms. */
	private final List<PackedCollection> ownedBases;

	/**
	 * Creates an adapted linear layer with freshly initialized factors and, for the LoRA-XS forms,
	 * random fixed bases.
	 *
	 * @param inputShape shape of the input (the last dimension is the input size)
	 * @param baseWeights the frozen base weight, {@code [out, in]}
	 * @param baseBias the frozen base bias, {@code [out]}, or {@code null}
	 * @param type the form of the adapter
	 * @param rank the rank of the delta
	 * @param alpha the scaling numerator; the delta is scaled by {@code alpha / rank}
	 */
	public LoRAVariantLinear(TraversalPolicy inputShape, PackedCollection baseWeights,
							 PackedCollection baseBias, LowRankAdapter.Type type, int rank, double alpha) {
		this(inputShape, baseWeights, baseBias, type, rank, alpha, null, null);
	}

	/**
	 * Creates an adapted linear layer with freshly initialized trained factors.
	 *
	 * <p>For the LoRA-XS forms the fixed bases may be supplied; LoRA-XS takes them from the truncated
	 * singular value decomposition of the base weight ({@code U} the leading left singular vectors,
	 * {@code V^T} the leading right ones). Supplied bases are shared with the caller by reference, as
	 * the base weight is: the layer never trains, modifies or releases them, so they must remain
	 * valid while the layer is used. A basis that is not supplied is created by the layer, filled
	 * with random Gaussian values by its setup, and released by {@link #destroy()}.</p>
	 *
	 * @param inputShape shape of the input (the last dimension is the input size)
	 * @param baseWeights the frozen base weight, {@code [out, in]}
	 * @param baseBias the frozen base bias, {@code [out]}, or {@code null}
	 * @param type the form of the adapter
	 * @param rank the rank of the delta
	 * @param alpha the scaling numerator; the delta is scaled by {@code alpha / rank}
	 * @param downBasis the fixed basis {@code V^T}, {@code [rank, in]}, or {@code null}
	 * @param upBasis the fixed basis {@code U}, {@code [out, rank]}, or {@code null}
	 * @throws IllegalArgumentException if the form is plain LoRA, the base weight is not a matrix,
	 *         the rank is not positive, bases are given to a form without a core, or their shapes
	 *         do not match
	 */
	public LoRAVariantLinear(TraversalPolicy inputShape, PackedCollection baseWeights,
							 PackedCollection baseBias, LowRankAdapter.Type type, int rank, double alpha,
							 PackedCollection downBasis, PackedCollection upBasis) {
		super(type.getName(), rank, inputShape, baseWeights, baseBias);
		type.requireVariant();

		if (rank < 1) {
			throw new IllegalArgumentException("The rank must be positive, was " + rank);
		}

		int out = getOutputSize();
		int in = getInputSize();

		if ((downBasis != null || upBasis != null) && !type.hasCore()) {
			throw new IllegalArgumentException(type.getName() + " trains both projections and takes no fixed bases");
		}

		if (downBasis != null) Shape.requireShape("LoRA-XS down basis", downBasis, shape(rank, in));
		if (upBasis != null) Shape.requireShape("LoRA-XS up basis", upBasis, shape(out, rank));

		OperationList setup = new OperationList(getName() + " init");
		this.ownedBases = new ArrayList<>();

		PackedCollection down = downBasis;
		if (down == null) {
			down = new PackedCollection(shape(rank, in));
			setup.add(randnInit(down, 1.0 / Math.sqrt(in)));
			if (type.hasCore()) ownedBases.add(down);
		}

		PackedCollection up = upBasis;
		if (up == null) {
			up = new PackedCollection(shape(out, rank));
			setup.add(type.hasCore() ? randnInit(up, 1.0 / Math.sqrt(rank)) : a(p(up.each()), c(0.0)));
			if (type.hasCore()) ownedBases.add(up);
		}

		PackedCollection core = type.hasCore() ? new PackedCollection(shape(rank, rank)) : null;
		if (core != null) setup.add(a(p(core.each()), c(0.0)));

		PackedCollection rowMagnitude = type.hasRowMagnitude() ? new PackedCollection(shape(out)) : null;
		PackedCollection columnMagnitude = type.hasColumnMagnitude() ? new PackedCollection(shape(in)) : null;
		this.adapter = new LowRankAdapter(down, up, core, rowMagnitude, columnMagnitude, alpha);

		if (rowMagnitude != null) {
			setup.add(a(p(rowMagnitude.each()), adapter.rowDivisors(cp(baseWeights)).traverseEach()));
		}

		if (columnMagnitude != null) {
			setup.add(a(p(columnMagnitude.each()), adapter.columnDivisors(cp(baseWeights)).traverseEach()));
		}

		this.delegate = createDelegate(inputShape, setup);
	}

	/**
	 * Creates an adapted linear layer over trained factors, such as those of an adapter checkpoint or
	 * of another layer, to use them or to go on training them. Its setup leaves the factors as they
	 * are, so they are kept however often the model is compiled or reset.
	 *
	 * <p>Ownership of the trained factors transfers to this layer, as for the trained matrices given
	 * to {@link LoRALinear}: they are its {@link #getWeights() weights} and are released by
	 * {@link #destroy()}. The fixed bases of a LoRA-XS adapter remain the caller's.</p>
	 *
	 * @param inputShape shape of the input (the last dimension is the input size)
	 * @param baseWeights the frozen base weight, {@code [out, in]}
	 * @param baseBias the frozen base bias, {@code [out]}, or {@code null}
	 * @param adapter the adapter over the trained factors, of any form but plain LoRA
	 * @throws IllegalArgumentException if the adapter is plain LoRA, the base weight is not a matrix,
	 *         or its shape does not match the factors
	 */
	public LoRAVariantLinear(TraversalPolicy inputShape, PackedCollection baseWeights,
							 PackedCollection baseBias, LowRankAdapter adapter) {
		super(adapter.getType().requireVariant().getName(), adapter.getRank(), inputShape, baseWeights, baseBias);
		this.adapter = adapter;
		this.ownedBases = List.of();
		this.delegate = createDelegate(inputShape, new OperationList(getName() + " init"));
	}

	/**
	 * Creates the layer that computes with the adapted weight.
	 *
	 * @param inputShape shape of the input
	 * @param setup the operation that initializes the factors
	 * @return the delegate, whose weights are the trained factors
	 */
	private CellularLayer createDelegate(TraversalPolicy inputShape, OperationList setup) {
		Factor<PackedCollection> operator = denseOperator(inputShape, getBaseWeights().getShape(),
				adapter.adapt(cp(getBaseWeights())), getBaseBias());
		return layer(getName(), getInputShape(), getOutputShape(), operator, getWeights(), setup);
	}

	@Override
	protected CellularLayer getDelegate() { return delegate; }

	/**
	 * Returns the adapter's trained factors only: the down and up projections (or, for LoRA-XS, the
	 * core alone), then the row and column magnitudes the form has. The base weight, bias and fixed
	 * bases are never among them.
	 *
	 * @return the trainable factors
	 */
	@Override
	public List<PackedCollection> getWeights() {
		List<PackedCollection> weights = new ArrayList<>();
		if (adapter.getCore() == null) {
			weights.add(adapter.getDown());
			weights.add(adapter.getUp());
		} else {
			weights.add(adapter.getCore());
		}

		if (adapter.getRowMagnitude() != null) weights.add(adapter.getRowMagnitude());
		if (adapter.getColumnMagnitude() != null) weights.add(adapter.getColumnMagnitude());
		return weights;
	}

	/**
	 * Returns the adapter over this layer's factors, which this layer owns and trains: the down and
	 * up projections (or the fixed LoRA-XS bases), the LoRA-XS core and the magnitudes.
	 *
	 * @return the adapter
	 */
	public LowRankAdapter getAdapter() { return adapter; }

	/**
	 * Releases what this layer owns: its trained factors (held by the delegate as its weights) and,
	 * for the LoRA-XS forms, the fixed bases it created, which are not among the weights. The base
	 * weight and bias, and any bases the caller supplied, are the caller's and are left untouched.
	 */
	@Override
	public void destroy() {
		super.destroy();
		ownedBases.forEach(PackedCollection::destroy);
	}
}
