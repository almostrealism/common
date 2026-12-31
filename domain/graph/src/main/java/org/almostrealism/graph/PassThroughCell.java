/*
 * Copyright 2023 Michael Murray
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

package org.almostrealism.graph;

/**
 * A minimal {@link Cell} implementation that forwards input unchanged to its receptor.
 *
 * <p>{@code PassThroughCell} acts as a transparent relay in the computation graph.
 * It performs no transformation on the input data and simply forwards it to the
 * configured receptor. This is useful as a placeholder or connector in cell chains.</p>
 *
 * <p>Forwarding is exactly what {@link CellAdapter} does with the data pushed to it, so this
 * type adds nothing to the adapter: a cell without a receptor pushes nothing, and a meter set
 * with {@link #setMeter(Receptor)} observes the data on its way through.</p>
 *
 * @param <T> the type of data passed through
 * @see CellAdapter
 * @author Michael Murray
 */
public class PassThroughCell<T> extends CellAdapter<T> { }
