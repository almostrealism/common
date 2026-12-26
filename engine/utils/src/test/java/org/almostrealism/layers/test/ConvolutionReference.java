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

package org.almostrealism.layers.test;

import org.junit.Assert;

/**
 * A direct host-side definition of a dilated 1D convolution over flat {@code [batch, channels,
 * length]} arrays, written from the textbook formula, against which the tests check the
 * framework's convolution computations. It exists only as a test oracle.
 */
public final class ConvolutionReference {

	/** Not instantiable. */
	private ConvolutionReference() { }

	/**
	 * Computes {@code out[b, o, t] = bias[o] + sum_{c,k} w[o, c, k] * x[b, c, t*stride + k*dilation - padding]},
	 * treating positions outside the input as zero.
	 *
	 * @param x        the input, flat {@code [batch, channels, length]}
	 * @param batch    batch size
	 * @param channels input channels
	 * @param length   input length
	 * @param w        the filters, flat {@code [out, channels, kernel]}
	 * @param bias     the bias, or null
	 * @param out      output channels
	 * @param kernel   kernel size
	 * @param stride   stride
	 * @param padding  zero-padding on each end
	 * @param dilation spacing between taps
	 * @return the output, flat {@code [batch, out, outLength]}
	 */
	public static double[] conv1d(double[] x, int batch, int channels, int length,
								  double[] w, double[] bias, int out, int kernel,
								  int stride, int padding, int dilation) {
		int outLength = outputLength(length, kernel, stride, padding, dilation);
		double[] result = new double[batch * out * outLength];
		for (int b = 0; b < batch; b++) {
			for (int o = 0; o < out; o++) {
				for (int t = 0; t < outLength; t++) {
					double sum = bias == null ? 0.0 : bias[o];
					for (int c = 0; c < channels; c++) {
						for (int k = 0; k < kernel; k++) {
							int p = t * stride + k * dilation - padding;
							if (p >= 0 && p < length) {
								sum += w[(o * channels + c) * kernel + k] * x[(b * channels + c) * length + p];
							}
						}
					}

					result[(b * out + o) * outLength + t] = sum;
				}
			}
		}

		return result;
	}

	/**
	 * Asserts that computed values agree element-wise with reference values within an absolute
	 * tolerance.
	 *
	 * @param expected  the reference values
	 * @param actual    the computed values
	 * @param tolerance the largest permitted absolute difference
	 */
	public static void assertClose(double[] expected, double[] actual, double tolerance) {
		Assert.assertEquals("length", expected.length, actual.length);
		for (int i = 0; i < expected.length; i++) {
			Assert.assertEquals("element " + i, expected[i], actual[i], tolerance);
		}
	}

	/**
	 * The output length of a 1D convolution.
	 *
	 * @param length   input length
	 * @param kernel   kernel size
	 * @param stride   stride
	 * @param padding  zero-padding on each end
	 * @param dilation spacing between taps
	 * @return the output length
	 */
	public static int outputLength(int length, int kernel, int stride, int padding, int dilation) {
		return (length + 2 * padding - dilation * (kernel - 1) - 1) / stride + 1;
	}
}
