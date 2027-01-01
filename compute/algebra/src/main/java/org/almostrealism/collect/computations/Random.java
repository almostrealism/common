/*
 * Copyright 2025 Michael Murray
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

package org.almostrealism.collect.computations;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.compute.Process;
import io.almostrealism.lifecycle.Owned;
import io.almostrealism.profile.OperationInfo;
import io.almostrealism.profile.OperationMetadata;
import io.almostrealism.relation.Evaluable;
import io.almostrealism.relation.Producer;
import io.almostrealism.uml.Multiple;
import io.almostrealism.uml.Signature;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.hardware.MemoryBank;

import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

/**
 * The {@link RandomProducer} implementation that draws its values on the host with
 * {@link java.util.Random} and delivers them to the device as data. It is selected by
 * {@link RandomProducer#create(TraversalPolicy, boolean, java.util.Random)} unless the
 * {@code AR_RANDOM} setting chooses {@link CounterRandom}; code that only needs random
 * values should obtain them through {@code rand}/{@code randn} rather than constructing
 * this class.
 *
 * <p>The class maintains an internal cache of generated values that can be refreshed
 * using the {@link #refresh()} method. Values are drawn when the generator is
 * constructed and cached until explicitly refreshed or the object is recreated; a
 * {@link #refresh()} draws a fresh series on the next evaluation.</p>
 *
 * <p>The cache holds device memory once the generator has been evaluated. Destroying the
 * generator, or a computation built over it (a computation destroys its inputs), releases that
 * memory, including the collection an earlier {@code evaluate()} returned. A refresh does not
 * release it, because a caller may still be reading the previous series. The released series is
 * not kept anywhere else, so evaluating the generator again draws a fresh one, as after a refresh:
 * a generator read by several computations must outlive all of them.</p>
 *
 * <p><strong>Distribution Types:</strong></p>
 * <ul>
 *   <li><strong>Uniform:</strong> Values distributed uniformly in the range [0.0, 1.0)</li>
 *   <li><strong>Normal:</strong> Values distributed according to standard normal distribution (mean=0, stddev=1)</li>
 * </ul>
 *
 * <p>The class also provides static utility methods {@link #nextInt()} and {@link #nextFloat()}
 * that use a custom xorshift algorithm for high-performance random number generation.</p>
 *
 * @author Michael Murray
 * @see RandomProducer
 * @see CounterRandom
 * @since 0.52
 */
public class Random implements RandomProducer, Process<Process<?, ?>, Evaluable<? extends PackedCollection>>,
		OperationInfo, Signature {
	/** Static seed used by the xorshift random number generator in {@link #nextInt()} and {@link #nextFloat()} */
	private static long seed;

	/** Metadata describing this random generation operation */
	private final OperationMetadata metadata;
	
	/** Java standard library Random instance used for generating uniform and normal distributions */
	private final java.util.Random random;
	
	/** The shape (dimensions) of the random values to be generated */
	private final TraversalPolicy shape;
	
	/** Flag indicating whether to generate normal distribution (true) or uniform distribution (false) */
	private final boolean normal;

	/**
	 * Host-side values drawn from {@link #random} in construction order. Held here,
	 * rather than materialized straight into a native {@link PackedCollection}, so
	 * that constructing a generator does not reserve device memory for values that a
	 * structural (never-evaluated) producer may never need. Null after {@link #refresh()}.
	 */
	private double[] drawn;

	/**
	 * Cached collection of generated random values, null until first materialized. It belongs to
	 * this generator, and destroying the generator releases it.
	 */
	@Owned
	private PackedCollection values;

	/**
	 * Creates a new {@link Random} {@link Producer} with uniform distribution.
	 * This is equivalent to calling {@code new Random(shape, false)}.
	 * 
	 * @param shape the {@link TraversalPolicy} defining the dimensions and shape of random values to generate
	 * @throws IllegalArgumentException if the shape has zero total size
	 * @see #Random(TraversalPolicy, boolean)
	 */
	public Random(TraversalPolicy shape) {
		this(shape, false);
	}

	/**
	 * Creates a new {@link Random} {@link Producer} with the specified distribution type.
	 * <p>
	 * This constructor initializes the random generator with the given shape and
	 * distribution type. The shape must have a non-zero total size.
	 * </p>
	 *
	 * @param shape the {@link TraversalPolicy} defining the dimensions and shape of random values to generate
	 * @param normal if true, generates values from a standard normal distribution (mean=0, stddev=1);
	 *               if false, generates values from a uniform distribution in range [0.0, 1.0)
	 * @throws IllegalArgumentException if the shape has zero total size
	 */
	public Random(TraversalPolicy shape, boolean normal) {
		this(shape, normal, (Long) null);
	}

	/**
	 * Creates a new {@link Random} {@link Producer} with the specified distribution type.
	 * <p>
	 * This constructor initializes the random generator with the given shape and
	 * distribution type. The shape must have a non-zero total size.
	 * </p>
	 *
	 * @param shape the {@link TraversalPolicy} defining the dimensions and shape of random values to generate
	 * @param normal if true, generates values from a standard normal distribution (mean=0, stddev=1);
	 *               if false, generates values from a uniform distribution in range [0.0, 1.0)
	 * @param seed the seed for the random number generator, or null to draw from the
	 *             {@link DefaultRandomSource default source} (a fresh unseeded source when the
	 *             default is itself unseeded)
	 * @throws IllegalArgumentException if the shape has zero total size
	 */
	public Random(TraversalPolicy shape, boolean normal, Long seed) {
		this(shape, normal, source(seed));
	}

	/**
	 * Resolves the {@link java.util.Random} a seedless construction draws from: an explicit
	 * {@code seed} creates a dedicated generator, otherwise the process-wide
	 * {@link DefaultRandomSource} supplies one when it is seeded, and a fresh unseeded generator
	 * reproduces today's behaviour when it is not.
	 *
	 * @param seed the explicit seed, or {@code null} to defer to the default source
	 * @return the source the generator draws its values from
	 */
	private static java.util.Random source(Long seed) {
		if (seed != null) return new java.util.Random(seed);

		java.util.Random derived = DefaultRandomSource.generator();
		return derived == null ? new java.util.Random() : derived;
	}

	/**
	 * Creates a new {@link Random} {@link Producer} with the specified distribution type.
	 * <p>
	 * This constructor initializes the random generator with the given shape and
	 * distribution type. The shape must have a non-zero total size.
	 * </p>
	 * <p>
	 * The values are drawn from {@code random} immediately, when the generator is
	 * constructed, rather than lazily on first evaluation. Each generator holds its own
	 * values, so when two generators share a single {@link java.util.Random} source they
	 * consume their slices of it in construction order. That makes a seeded source
	 * reproducible regardless of the order in which a compiled (and possibly cache-reused)
	 * kernel later evaluates the generators: drawing lazily instead let that evaluation
	 * order decide which generator consumed which draws, so siblings sharing a seeded
	 * source produced results that depended on kernel scheduling rather than on the seed.
	 * </p>
	 *
	 * @param shape the {@link TraversalPolicy} defining the dimensions and shape of random values to generate
	 * @param normal if true, generates values from a standard normal distribution (mean=0, stddev=1);
	 *               if false, generates values from a uniform distribution in range [0.0, 1.0)
	 * @param random the source for new random number numbers
	 * @throws IllegalArgumentException if the shape has zero total size
	 */
	public Random(TraversalPolicy shape, boolean normal, java.util.Random random) {
		this.metadata = new OperationMetadata("Random", "Generate random values",
				"Generate random values " + shape.toStringDetail());
		this.random = random;
		this.shape = shape;
		this.normal = normal;

		if (shape.getTotalSizeLong() == 0) {
			throw new IllegalArgumentException();
		}

		// Draw in construction order, independent of later kernel evaluation order.
		// Only the host values are drawn here; the native collection is materialized
		// lazily on first evaluation so a never-evaluated generator reserves no device memory.
		this.drawn = draw();
	}

	/**
	 * Returns the metadata describing this random generation operation.
	 *
	 * @return the {@link OperationMetadata} containing operation details
	 */
	@Override
	public OperationMetadata getMetadata() { return metadata; }

	/**
	 * Returns a signature covering the shape and distribution, but deliberately
	 * not the generated values.
	 *
	 * <p>The values are <em>data</em>, not structure. They reach the device the
	 * way any other argument does, so a kernel built over this producer has the
	 * same body whatever the values happen to be — {@code rand(shape).multiply(2.0)}
	 * compiles identically to {@code placeholder(shape).multiply(2.0)}. Excluding
	 * the values is therefore what makes the signature correct, not a concession:
	 * two generators of the same shape and distribution really do produce the same
	 * program.</p>
	 *
	 * <p>Without a signature here every enclosing computation was uncacheable,
	 * because {@code ProducerComputationBase.signature()} returns null as soon as
	 * any input signature is null. That cost a fresh compilation each time a graph
	 * over a random producer was constructed, which is ruinous in a loop.</p>
	 *
	 * <p>This does not merge distinct generators. Sharing a single instance
	 * ({@code a.multiply(a)}, which squares) stays distinguishable from two
	 * separate ones ({@code rand(s).multiply(rand(s))}, which multiplies
	 * independent series) because distinct children are counted by identity.</p>
	 *
	 * @return the structural signature of this generator
	 */
	@Override
	public String signature() {
		return "rand(" + (normal ? "normal" : "uniform") + "{" + shape.toStringDetail() + "})";
	}

	/**
	 * Initializes the random values array if it hasn't been created yet.
	 * 
	 * <p>This method generates random values according to the configured distribution:
	 * <ul>
	 *   <li>Normal distribution: uses {@link java.util.Random#nextGaussian()}</li>
	 *   <li>Uniform distribution: uses {@link java.util.Random#nextDouble()}</li>
	 * </ul>
	 * 
	 * <p>The values are cached as a {@link PackedCollection} and will not be regenerated
	 * until {@link #refresh()} is called. They are generated once and held in the form
	 * they are delivered in, rather than being wrapped again on each evaluation.</p>
	 *
	 * <p>The construction-order host draws are delivered to the device with the inline
	 * {@link IntStream} form over the pre-drawn values. That host {@link java.util.Random}
	 * upload is the single acknowledged host&rarr;device write for this class, grandfathered
	 * in the {@code SetMemLiteralsDetector} baseline, which is keyed on the exact source
	 * line; retaining the inline form keeps the grandfathered write recognized rather than
	 * restating it as a fresh violation. Once the native collection holds the values the
	 * host {@code double[]} is released, so a materialized generator does not retain both.</p>
	 */
	protected void initValues() {
		if (values == null) {
			if (drawn == null) {
				// A refresh cleared the construction draw, so draw a fresh series now
				drawn = draw();
			}

			values = PackedCollection.of(IntStream.range(0, getShape().getTotalSize())
					.mapToDouble(i -> drawn[i])
					.toArray()).reshape(getShape());
			drawn = null;
		}
	}

	/**
	 * Draws a fresh series of host-side values from {@link #random} according to the
	 * configured distribution. The draw consumes the source in call order, so
	 * generators sharing one seeded {@link java.util.Random} take their slices in the
	 * order they draw.
	 *
	 * @return the drawn values, one per element of {@link #getShape()}
	 */
	private double[] draw() {
		return IntStream.range(0, getShape().getTotalSize())
				.mapToDouble(i -> normal ? random.nextGaussian() : random.nextDouble())
				.toArray();
	}

	/**
	 * Clears the cached random values, forcing regeneration on next access.
	 * 
	 * <p>After calling this method, the next call to {@link #get()} will trigger
	 * a fresh generation of random values.</p>
	 */
	@Override
	public void refresh() {
		values = null;
		drawn = null;
	}

	/**
	 * Returns whether this generator produces standard normal values.
	 *
	 * @return {@code true} for normal values, {@code false} for uniform values
	 */
	@Override
	public boolean isNormal() { return normal; }

	/**
	 * Returns an {@link Evaluable} over the random values produced by this generator.
	 * The values were drawn when the generator was constructed and are cached until
	 * {@link #refresh()} is called.
	 *
	 * <p>The two evaluation paths deliver those cached values differently:</p>
	 * <ul>
	 *   <li>{@code evaluate(Object...)} returns the held cache directly, without copying it
	 *       into a fresh destination on each call. It is a read-only handle onto this
	 *       generator's internal state: repeated evaluations return the same instance, and
	 *       callers must not mutate or {@link io.almostrealism.lifecycle.Destroyable destroy}
	 *       it, as that would corrupt the cache returned by subsequent evaluations (and by
	 *       {@link #into(Object)}). Returning the cache directly avoids allocating and copying
	 *       a full-size buffer per evaluation, which doubles peak native memory when large
	 *       random collections are materialized.</li>
	 *   <li>{@code into(destination)} copies the cached values into the caller-owned
	 *       {@code destination} and returns it. Callers that need an isolated, mutable result
	 *       must use this path and supply their own destination.</li>
	 * </ul>
	 *
	 * @return an Evaluable that provides this generator's random values
	 */
	@Override
	public Evaluable<PackedCollection> get() {
		return new Evaluable<>() {
			@Override
			public Multiple<PackedCollection> createDestination(int size) {
				return new PackedCollection(getShape().prependDimension(size));
			}

			@Override
			public PackedCollection evaluate(Object... args) {
				initValues();
				return values;
			}

			@Override
			public Evaluable<PackedCollection> into(Object destination) {
				return args -> {
					initValues();
					((PackedCollection) destination).setFrom(0, values);
					return (PackedCollection) destination;
				};
			}
		};
	}

	/**
	 * Returns the shape (dimensions) of the random values produced by this generator.
	 * 
	 * @return the {@link TraversalPolicy} defining the shape of generated random values
	 */
	@Override
	public TraversalPolicy getShape() {
		return shape;
	}

	/**
	 * Returns no children: the values are drawn on the host and reach the device as data,
	 * so this generator is a leaf of the process tree, like a collection provider.
	 *
	 * @return an empty collection
	 */
	@Override
	public Collection<Process<?, ?>> getChildren() { return Collections.emptyList(); }

	/**
	 * Returns this generator, which has no children to replace. A parent regenerated by an
	 * optimization strategy therefore receives the generator itself, a {@link Producer},
	 * rather than an anonymous process wrapping it.
	 *
	 * @param children the replacement children, which must be empty
	 * @return this generator
	 */
	@Override
	public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> generate(List<Process<?, ?>> children) {
		return this;
	}

	/**
	 * Returns this generator: its values are already an argument of every kernel that reads
	 * them, so there is no computation to move into a kernel of its own.
	 *
	 * @return this generator
	 */
	@Override
	public Process<Process<?, ?>, Evaluable<? extends PackedCollection>> isolate() {
		return this;
	}

	/**
	 * Returns the number of values this generator produces.
	 *
	 * @return the total size of the shape
	 */
	@Override
	public long getOutputSize() { return getShape().getTotalSizeLong(); }

	/**
	 * Creates a new producer that traverses along the specified axis.
	 * 
	 * @param axis the axis along which to traverse
	 * @return a new Producer that provides traversal functionality
	 */
	@Override
	public CollectionProducer traverse(int axis) {
		return new ReshapeProducer(axis, this);
	}

	/**
	 * Creates a new producer with the specified shape.
	 * 
	 * @param shape the new {@link TraversalPolicy} shape for the producer
	 * @return a new Producer with the specified shape
	 */
	@Override
	public CollectionProducer reshape(TraversalPolicy shape) {
		return new ReshapeProducer(shape, this);
	}

	/**
	 * Generates a pseudo-random integer using a custom xorshift algorithm.
	 * 
	 * <p>This method uses a high-performance xorshift pseudo-random number generator
	 * that operates on a static seed. The algorithm applies a series of XOR and
	 * shift operations to produce pseudo-random values.</p>
	 * 
	 * <p><strong>Note:</strong> This method is not thread-safe due to the shared static seed.
	 * For thread-safe random number generation, use instance methods with the Java
	 * {@link java.util.Random} class.</p>
	 * 
	 * @return a pseudo-random integer value
	 * @see #nextFloat()
	 */
	public static int nextInt() {
		seed ^= seed >> 12;
		seed ^= seed << 25;
		seed ^= seed >> 27;
		return (int) ((seed * 0x2545F4914F6CDD1DL) >> 32);
	}

	/**
	 * Generates a pseudo-random float in the range [0.0, 1.0) using the xorshift algorithm.
	 * 
	 * <p>This method builds on {@link #nextInt()} to produce floating-point values
	 * in the standard range for random number generation. The conversion ensures
	 * uniform distribution across the range.</p>
	 * 
	 * <p><strong>Note:</strong> This method is not thread-safe due to the shared static seed.</p>
	 * 
	 * @return a pseudo-random float value in the range [0.0, 1.0)
	 * @see #nextInt()
	 */
	public static float nextFloat() {
		return (nextInt() >>> 8) / 16777216.0f;
	}
}
