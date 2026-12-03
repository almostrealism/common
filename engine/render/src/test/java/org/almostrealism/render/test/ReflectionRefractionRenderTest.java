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

package org.almostrealism.render.test;

import io.almostrealism.collect.TraversableExpression;
import io.almostrealism.compute.Isolated;
import io.almostrealism.compute.Process;
import io.almostrealism.relation.Producer;
import io.almostrealism.relation.ProducerWithRank;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.DiffuseShader;
import org.almostrealism.color.PointLight;
import org.almostrealism.color.RGB;
import org.almostrealism.color.RGBFeatures;
import org.almostrealism.color.ShadableSurface;
import org.almostrealism.color.Shader;
import org.almostrealism.primitives.Sphere;
import org.almostrealism.projection.PinholeCamera;
import org.almostrealism.rayshade.ReflectionShader;
import org.almostrealism.rayshade.RefractionShader;
import org.almostrealism.raytrace.FogParameters;
import org.almostrealism.raytrace.LightingEngineAggregator;
import org.almostrealism.raytrace.RayIntersectionEngine;
import org.almostrealism.raytrace.RenderParameters;
import org.almostrealism.render.RayTracedScene;
import org.almostrealism.space.Plane;
import org.almostrealism.space.Scene;
import org.almostrealism.util.TestProperties;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Renders a sphere carrying only a {@link ReflectionShader} or only a {@link RefractionShader},
 * above a lit diffuse floor and against a black background. Either shader should show the floor
 * somewhere in the sphere's disc, so the disc must not be entirely black.
 *
 * <p>Known issue: the refraction case does not yet render. The refracted ray is traced into the
 * sphere, out through its far side and on to the floor, and the colour seen along it is the
 * closest hit among the other surfaces, selected by a ranked choice. The refraction sub-graph is
 * heavily shared: the exit ray feeds the selection's rank twice and its colour once. In kernel
 * mode {@link LightingEngineAggregator} compiles the chosen engine's colour per pixel through
 * the unoptimized {@link Producer#get()}, which inlines that sub-graph once per reader and
 * exceeds the expression size limit. The optimizer can now fold it:
 * {@link #refractionSelectionKernelsAreBounded()} shows that the optimized colour's kernels are
 * small. But evaluating the optimized colour one pixel at a time splits it into a very large
 * number of tiny kernels and is far too slow (for the mirror sphere it costs tens of seconds
 * per pixel), so the aggregator keeps its current path until per-pixel surface selection is
 * kernelized.</p>
 */
public class ReflectionRefractionRenderTest extends TestSuiteBase implements RGBFeatures {
	/** The width and height of the image, in pixels. */
	private static final int SIZE = 32;

	/** The radius of the sphere's disc in the image, in pixels; the view is 8 units across. */
	private static final double DISC_RADIUS = SIZE / 8.0;

	/**
	 * The most graph positions a single kernel of the optimized refraction colour may inline.
	 * The optimized graph inlines on the order of a hundred; the unoptimized one inlines tens
	 * of millions into a single kernel.
	 */
	private static final long REFRACTION_KERNEL_BOUND = 1_000;

	/**
	 * Builds the scene: a unit sphere with the given shader above a lit diffuse floor, viewed
	 * by a pinhole camera.
	 *
	 * @param shader the sphere's only shader
	 * @return the scene, with the sphere as its first surface
	 */
	private Scene<ShadableSurface> scene(Shader shader) {
		Scene<ShadableSurface> scene = new Scene<>();

		Sphere sphere = new Sphere(new Vector(0.0, 0.0, 0.0), 1.0, new RGB(0.3, 0.3, 0.3));
		sphere.setShaders(new Shader[] { shader });
		sphere.calculateTransform();
		scene.add(sphere);

		Plane floor = new Plane(Plane.XZ, new RGB(0.9, 0.9, 0.9));
		floor.setLocation(new Vector(0.0, -1.5, 0.0));
		floor.setShaders(new Shader[] { DiffuseShader.defaultDiffuseShader });
		scene.add(floor);

		scene.addLight(new PointLight(new Vector(0.0, 10.0, 5.0), 1.0, new RGB(1.0, 1.0, 1.0)));

		PinholeCamera camera = new PinholeCamera();
		camera.setLocation(new Vector(0.0, 0.0, 10.0));
		camera.setViewDirection(new Vector(0.0, 0.0, -1.0));
		camera.setFocalLength(0.05);
		camera.setProjectionDimensions(0.04, 0.04);
		scene.setCamera(camera);
		return scene;
	}

	/**
	 * Renders the scene with the given shader on the sphere.
	 *
	 * @param shader the sphere's only shader
	 * @return the image, indexed by column and then row
	 */
	private RGB[][] render(Shader shader) {
		Scene<ShadableSurface> scene = scene(shader);
		PinholeCamera camera = (PinholeCamera) scene.getCamera();

		RenderParameters params = new RenderParameters();
		params.width = SIZE;
		params.height = SIZE;
		params.dx = SIZE;
		params.dy = SIZE;
		params.ssWidth = 1;
		params.ssHeight = 1;

		RayTracedScene r = new RayTracedScene(new RayIntersectionEngine(scene, new FogParameters()), camera, params);
		return r.realize(params).get().evaluate();
	}

	/**
	 * Asserts that the image is the expected size, has no NaN components, and is not entirely black
	 * within the sphere's disc.
	 *
	 * @param image the rendered image
	 */
	private void assertDiscShowsScene(RGB[][] image) {
		assertEquals(SIZE, image.length);

		int lit = 0;
		double centre = (SIZE - 1) / 2.0;

		for (int x = 0; x < image.length; x++) {
			assertEquals(SIZE, image[x].length);

			for (int y = 0; y < image[x].length; y++) {
				RGB c = image[x][y];
				assertNotNull(c);
				assertFalse("NaN at " + x + ", " + y,
						Double.isNaN(c.getRed()) || Double.isNaN(c.getGreen()) || Double.isNaN(c.getBlue()));

				boolean inDisc = Math.hypot(x - centre, y - centre) < DISC_RADIUS;
				if (inDisc && c.getRed() + c.getGreen() + c.getBlue() > 0.03) lit++;
			}
		}

		log("Lit pixels in the sphere's disc: " + lit);
		assertTrue("The sphere's disc is entirely black", lit > 0);
	}

	/** A mirror sphere reflects the lit floor. */
	@Test(timeout = 120000)
	public void reflectiveSphereShowsFloor() {
		assertDiscShowsScene(render(new ReflectionShader(0.8, rgb(0.8))));
	}

	/**
	 * Builds the colour the kernel-mode aggregator selects when a pixel's closest surface is
	 * the sphere: the producer of the sphere's lighting engine, over a ray that depends on the
	 * pixel position argument, exactly as {@link RayIntersectionEngine} wires it.
	 *
	 * @param shader the sphere's only shader
	 * @return the sphere's colour producer
	 */
	private Producer<PackedCollection> sphereColor(Shader shader) {
		Scene<ShadableSurface> scene = scene(shader);
		PinholeCamera camera = (PinholeCamera) scene.getCamera();
		Producer<?> ray = camera.rayAt(v(shape(-1, 2), 0), pair(SIZE, SIZE));

		List<ShadableSurface> surfaces = new ArrayList<>();
		scene.forEach(surfaces::add);

		LightingEngineAggregator aggregator =
				new LightingEngineAggregator(ray, surfaces, scene.getLights(), null, true);
		return (Producer<PackedCollection>) aggregator.get(0).getProducer();
	}

	/**
	 * Returns the largest number of graph positions any single kernel of the graph inlines,
	 * counting a node shared by several readers once per reader, as inlining does. A position
	 * stops inlining (and starts a kernel of its own) where its node is {@link Isolated}, or is
	 * not a {@link TraversableExpression} and is therefore read as an argument. A ranked producer
	 * ({@link ProducerWithRank}) supplies its value from a wrapped producer evaluated in a kernel
	 * of its own, so that wrapped producer is queued as a kernel root and the walk reaches it. Its
	 * rank is not: the rank drives selection, not the value's kernel, and the optimizer leaves it
	 * inline (optimizing the rank is a separate, deferred concern that currently yields wrong
	 * ranks), so the walk does not descend into it. Counts are memoized by node identity, so the
	 * walk is linear in the number of distinct nodes even when the inlined count is exponential,
	 * and saturate rather than overflow.
	 *
	 * @param root the root of the graph
	 * @return the largest inlined position count of any kernel
	 */
	private long largestInlinedKernel(Object root) {
		IdentityHashMap<Object, Long> inlined = new IdentityHashMap<>();
		Set<Object> kernels = Collections.newSetFromMap(new IdentityHashMap<>());
		Deque<Object> pending = new ArrayDeque<>();
		pending.add(root);

		long largest = 0;
		while (!pending.isEmpty()) {
			Object kernel = pending.poll();
			if (!kernels.add(kernel)) continue;

			largest = Math.max(largest, inlinedPositions(kernel, inlined, pending));
		}

		return largest;
	}

	/**
	 * Counts the positions inlined into the kernel that evaluates {@code node}, queueing every
	 * kernel boundary it reaches.
	 *
	 * @param node     the node whose inlined positions are counted
	 * @param inlined  the memoized counts, by node identity
	 * @param boundaries the queue that receives the nodes that start kernels of their own
	 * @return the number of inlined positions, saturating at {@code Long.MAX_VALUE / 2}
	 */
	private long inlinedPositions(Object node, IdentityHashMap<Object, Long> inlined, Deque<Object> boundaries) {
		Long known = inlined.get(node);
		if (known != null) return known;

		long count = 1;
		if (node instanceof ProducerWithRank<?, ?> ranked) {
			Object producer = ranked.getProducer();
			if (producer != null && producer != node) {
				boundaries.add(producer);
				count += 1;
			}
		} else if (node instanceof Process<?, ?> process) {
			for (Object child : process.getChildren()) {
				if (child instanceof Isolated || !(child instanceof TraversableExpression)) {
					boundaries.add(child);
					count += 1;
				} else {
					count += inlinedPositions(child, inlined, boundaries);
				}

				count = Math.min(count, Long.MAX_VALUE / 2);
			}
		}

		inlined.put(node, count);
		return count;
	}

	/**
	 * The refraction colour the aggregator selects can be optimized, and the optimizer folds it
	 * into kernels that each inline at most {@link #REFRACTION_KERNEL_BOUND} graph positions,
	 * while the same graph without optimization inlines more than that into one kernel (tens of
	 * millions of positions, past the expression size limit). The bound covers the kernels inside
	 * a ranked producer's wrapped colour producer, which the walk descends into, not only the top
	 * of the graph. It does not cover the ranked producer's rank, which the optimizer deliberately
	 * leaves inline because optimizing it currently yields wrong ranks; that is tracked separately.
	 * Optimizing this graph used to crash: bulk isolation reached the ranked choice's zero default,
	 * whose isolation throws, and the ranked producer was presented to its parent through a wrapper
	 * that is not a producer.
	 */
	@Test(timeout = 120000)
	public void refractionSelectionKernelsAreBounded() {
		Producer<PackedCollection> color = sphereColor(new RefractionShader());

		long unoptimized = largestInlinedKernel(color);
		long optimized = largestInlinedKernel(Process.optimized(color));
		log("Largest inlined kernel: unoptimized=" + unoptimized + " optimized=" + optimized);

		assertTrue("optimized=" + optimized, optimized <= REFRACTION_KERNEL_BOUND);
		assertTrue("unoptimized=" + unoptimized, unoptimized > REFRACTION_KERNEL_BOUND);
	}

	/** A refractive sphere shows the lit floor through it. */
	@TestProperties(knownIssue = true)
	@Test(timeout = 120000)
	public void refractiveSphereShowsFloor() {
		assertDiscShowsScene(render(new RefractionShader()));
	}
}
