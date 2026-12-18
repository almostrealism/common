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

package org.almostrealism.collect;

import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.collect.TraversalPolicy;

/**
 * The {@link TraversalPolicy} layer of the {@link CollectionFeatures} hierarchy: shape
 * creation and dimension manipulation in the Almost Realism framework.
 *
 * <p>The operations this layer offers are declared, and implemented exactly once, on
 * {@link ShapeFeatures}:</p>
 * <ul>
 *   <li>Creating {@link TraversalPolicy} instances from integer or long dimensions</li>
 *   <li>Creating position policies</li>
 *   <li>Extracting shapes from {@link TraversableExpression} objects</li>
 *   <li>Querying element counts via {@code size()}</li>
 *   <li>Padding shapes to a target number of dimensions</li>
 * </ul>
 *
 * <p>This interface does not re-declare them. A subinterface of {@link ShapeFeatures} that
 * repeated one of those bodies would shadow the original for every type below it, so a
 * correction made on {@link ShapeFeatures} would silently fail to reach any
 * {@link CollectionFeatures} implementation.</p>
 *
 * <p>Like all {@code Features} interfaces, this is a mixin: a type that needs these
 * operations should <em>implement</em> this interface (the methods are stateless
 * {@code default} methods) rather than accept or hold a {@code Features} instance —
 * passing one around as an object defeats the purpose of the pattern.</p>
 *
 * @author  Michael Murray
 * @see ShapeFeatures
 * @see TraversalPolicy
 * @see CollectionFeatures
 */
public interface TraversalPolicyFeatures extends ShapeFeatures {
}
