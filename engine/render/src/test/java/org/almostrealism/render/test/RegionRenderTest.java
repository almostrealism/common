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

package org.almostrealism.render.test;

import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.Pair;
import org.almostrealism.algebra.Vector;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.color.RGB;
import org.almostrealism.color.RealizableImage;
import org.almostrealism.projection.OrthographicCamera;
import org.almostrealism.raytrace.Engine;
import org.almostrealism.raytrace.RenderParameters;
import org.almostrealism.render.RayTracedScene;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Checks that rendering a region of an image gives each pixel the value that pixel has in
 * a render of the whole image.
 *
 * <p>Pixel {@code (i, j)} of the image, with {@code j} counted down from the top row,
 * receives the screen position {@code (i, H - 1 - j)} for an image {@code H} rows high. A
 * region whose top-left pixel is {@code (x, y)} holds image pixel {@code (x + i, y + j)}
 * at its position {@code (i, j)}, and so must receive {@code (x + i, H - 1 - y - j)}.</p>
 */
public class RegionRenderTest extends TestSuiteBase {
	/** Width of the full image. */
	private static final int WIDTH = 6;

	/** Height of the full image. */
	private static final int HEIGHT = 8;

	/** The region's top-left pixel and size. */
	private static final int X = 2, Y = 3, DX = 3, DY = 4;

	/**
	 * Returns the {@link RealizableImage} for the {@code DX} by {@code DY} region whose
	 * top-left pixel is {@code (X, top)} in the full image. Only its pixel coordinates are read,
	 * so it has no colour source.
	 *
	 * @param top the top row of the region
	 * @return the region image
	 */
	private static RealizableImage region(int top) {
		return new RealizableImage((Producer<PackedCollection>) null, new Pair(X, top), new Pair(DX, DY), HEIGHT);
	}

	/**
	 * The pixel coordinates of the region give position {@code (i, j)} of the region the
	 * screen position derived by hand in the class description.
	 */
	@Test(timeout = 30000)
	public void regionReceivesFullImagePositions() {
		PackedCollection input = region(Y).pixelPositions().evaluate();

		for (int i = 0; i < DX; i++) {
			for (int j = 0; j < DY; j++) {
				Assert.assertEquals(X + i, input.toDouble(2 * (j * DX + i)), 0.0);
				Assert.assertEquals(HEIGHT - 1 - Y - j, input.toDouble(2 * (j * DX + i) + 1), 0.0);
			}
		}
	}

	/**
	 * A region that extends below the bottom row of the image is refused rather than given
	 * negative vertical positions.
	 */
	@Test(timeout = 30000)
	public void regionOutsideImageIsRefused() {
		Assert.assertThrows(IllegalArgumentException.class,
				() -> region(HEIGHT - 1).pixelPositions());
	}

	/**
	 * An image with no colour source has nothing to render: evaluating it fails with an
	 * explanation instead of producing pixels, while its pixel coordinates stay readable.
	 */
	@Test(timeout = 30000)
	public void imageWithoutSourceRefusesToRender() {
		RealizableImage image = region(Y);
		Assert.assertEquals(DX * DY, image.pixelPositions().evaluate().getShape().length(0));

		UnsupportedOperationException e = Assert.assertThrows(UnsupportedOperationException.class,
				() -> image.get().evaluate());
		Assert.assertEquals("No color source to render", e.getMessage());
	}

	/**
	 * Renders the whole image and a region of it through {@link RayTracedScene} with an
	 * {@link OrthographicCamera} and an engine whose colour is the ray origin, so each pixel's
	 * colour is the point it was traced from. The region must equal the matching block of the
	 * full render, and the vertical coordinate of a full-render pixel in row {@code j} is the
	 * hand-derived {@code ((H - 1 - j) / H - 0.5) * projectionHeight}.
	 */
	@Test(timeout = 60000)
	public void rayTracedRegionMatchesFullRender() {
		OrthographicCamera camera = new OrthographicCamera(new Vector(0.0, 0.0, 0.0),
				new Vector(0.0, 0.0, 1.0), new Vector(0.0, 1.0, 0.0), 3.0, 4.0);
		Engine engine = r -> origin(r);

		RenderParameters all = new RenderParameters(WIDTH, HEIGHT, 1, 1);
		RGB[][] full = new RayTracedScene(engine, camera, all).realize(all).get().evaluate();

		for (int j = 0; j < HEIGHT; j++) {
			double expected = ((HEIGHT - 1 - j) / (double) HEIGHT - 0.5) * 4.0;
			Assert.assertEquals("row " + j, expected, full[0][j].getGreen(), 1e-6);
		}

		RenderParameters part = new RenderParameters(X, Y, DX, DY, WIDTH, HEIGHT, 1, 1);
		RGB[][] region = new RayTracedScene(engine, camera, part).realize(part).get().evaluate();

		for (int i = 0; i < DX; i++) {
			for (int j = 0; j < DY; j++) {
				RGB expected = full[X + i][Y + j];
				RGB actual = region[i][j];
				Assert.assertEquals("red " + i + "," + j, expected.getRed(), actual.getRed(), 1e-6);
				Assert.assertEquals("green " + i + "," + j, expected.getGreen(), actual.getGreen(), 1e-6);
				Assert.assertEquals("blue " + i + "," + j, expected.getBlue(), actual.getBlue(), 1e-6);
			}
		}
	}
}
