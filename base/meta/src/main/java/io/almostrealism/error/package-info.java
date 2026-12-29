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

/**
 * Attribution of rejected steps to the operations that requested them, and steps that may fail
 * with a checked exception, shared by every AR module.
 *
 * <p>{@link io.almostrealism.error.Try} runs a step on behalf of a named operation, so that a
 * general-purpose check describes a rejection in its own terms and the caller attributes it to the
 * operation that asked for it, instead of every such check accepting an operation name only for its
 * error message.</p>
 *
 * <p>{@link io.almostrealism.error.ThrowingSupplier} is a {@link java.util.function.Supplier}
 * that may throw a checked exception, which it declares as a type argument.</p>
 */
package io.almostrealism.error;
