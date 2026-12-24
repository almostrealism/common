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

package org.almostrealism.time;

import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import org.almostrealism.algebra.MatrixFeatures;
import org.almostrealism.collect.CollectionProducer;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.geometry.GeometryFeatures;
import org.almostrealism.time.computations.FourierTransform;

import java.util.stream.IntStream;

/**
 * Multidimensional spectral tools for fields sampled on regular periodic grids: N-dimensional
 * FFTs built from batched 1-D passes of {@link FourierTransform}, wavenumber grids, power and
 * radially averaged power spectra, dominant wavelength estimation and a spectral Poisson solver,
 * together with the element-wise operations on interleaved complex data (real and imaginary parts,
 * power, magnitude and phase) that they are built from.
 *
 * <p>Every operation on data returns a {@link CollectionProducer}; nothing is evaluated on the
 * host. The geometry of a grid (its dimensions and sample spacing, and the radial bin width and
 * count derived from them) is a {@link SpectralGrid}, which sizes and parameterises the graphs
 * built here without reading any grid data. {@link TemporalFeatures} extends this interface, so
 * every type with the temporal operations also has these.</p>
 *
 * <h2>Conventions</h2>
 * <ul>
 *   <li>A <em>grid</em> is a real collection of shape {@code [n0, n1, ...]}; a <em>complex grid</em>
 *       has a trailing interleaved (real, imaginary) dimension: {@code [n0, n1, ..., 2]}. Every
 *       transformed axis length must be a power of 2.</li>
 *   <li>{@code spacing} gives the physical distance between samples along each axis, in axis order
 *       (for a {@code [rows, cols]} grid where rows run along y, {@code spacing = (dy, dx)}). A single
 *       value applies to every axis. See {@link SpectralGrid}.</li>
 *   <li>Forward transforms are unnormalised, {@code X[k] = sum_n x[n] e^(-2 pi i k.n / N)}; the inverse
 *       carries the full {@code 1 / (n0 * n1 * ...)} factor, so {@code inverse(forward(x)) == x}.</li>
 *   <li>Frequency index {@code m} along an axis of length {@code n} is the signed index
 *       {@code m < n/2 ? m : m - n} (the Nyquist index {@code n/2} maps to {@code -n/2}), and its
 *       angular wavenumber is {@code 2 pi m / (n d)}.</li>
 * </ul>
 *
 * @see FourierTransform
 * @author Michael Murray
 */
public interface SpectralFeatures extends GeometryFeatures, MatrixFeatures {

	/**
	 * Transforms a complex grid along one axis, with no transposition: every line along the
	 * axis is transformed by one kernel thread of a single {@link FourierTransform}.
	 *
	 * @param complex the complex grid, shaped {@code [n0, ..., nk, 2]}
	 * @param axis    the grid axis to transform, in {@code [0, k]}
	 * @param inverse true for the inverse transform (which divides by the axis length)
	 * @return a producer with the shape of {@code complex}
	 * @throws IllegalArgumentException if {@code complex} is not a complex grid (including a view
	 *                                  that permutes its axes), the axis is out of range, or its
	 *                                  length is not a power of 2
	 */
	default CollectionProducer fftAxis(Producer<PackedCollection> complex, int axis, boolean inverse) {
		TraversalPolicy shape = complexGridShape(complex);
		int gridDimensions = shape.getDimensions() - 1;

		if (axis < 0 || axis >= gridDimensions) {
			throw new IllegalArgumentException("Axis " + axis + " is not a grid axis of " + shape);
		}

		int bins = shape.length(axis);
		int stride = 1;
		for (int a = axis + 1; a < gridDimensions; a++) {
			stride *= shape.length(a);
		}

		int lines = shape.getTotalSize() / (2 * bins);
		TraversalPolicy lineShape = new TraversalPolicy(lines, 2, bins).traverse(1);
		return new FourierTransform(lines, bins, stride, inverse, reshape(lineShape, complex)).reshape(shape);
	}

	/**
	 * Transforms a complex grid along every grid axis (an N-dimensional FFT). Each axis is one
	 * {@link #fftAxis(Producer, int, boolean) batched pass}, so a 2D transform is two kernels and a
	 * 3D transform three.
	 *
	 * @param complex the complex grid, shaped {@code [n0, ..., nk, 2]}
	 * @param inverse true for the inverse transform, normalised by {@code 1 / (n0 * ... * nk)}
	 * @return a producer with the shape of {@code complex}
	 */
	default CollectionProducer fftn(Producer<PackedCollection> complex, boolean inverse) {
		int gridDimensions = complexGridShape(complex).getDimensions() - 1;

		CollectionProducer result = null;
		for (int axis = 0; axis < gridDimensions; axis++) {
			result = fftAxis(result == null ? complex : result, axis, inverse);
		}

		return result;
	}

	/**
	 * Forward 2D FFT of a {@code [rows, cols, 2]} complex grid.
	 *
	 * @param complex the complex grid
	 * @return the unnormalised spectrum, shaped {@code [rows, cols, 2]}
	 * @throws IllegalArgumentException if {@code complex} is not a 2D complex grid
	 */
	default CollectionProducer fft2d(Producer<PackedCollection> complex) {
		return fftn(require2d(complex), false);
	}

	/**
	 * Inverse 2D FFT of a {@code [rows, cols, 2]} spectrum, normalised by {@code 1 / (rows * cols)}.
	 *
	 * @param spectrum the complex spectrum
	 * @return the complex grid, shaped {@code [rows, cols, 2]}
	 * @throws IllegalArgumentException if {@code spectrum} is not a 2D complex grid
	 */
	default CollectionProducer ifft2d(Producer<PackedCollection> spectrum) {
		return fftn(require2d(spectrum), true);
	}

	/**
	 * Converts a real grid into a complex grid with zero imaginary part.
	 *
	 * @param real the real grid, shaped {@code [n0, ..., nk]}
	 * @return the complex grid, shaped {@code [n0, ..., nk, 2]}
	 * @throws IllegalArgumentException if {@code real} is a view that permutes its axes
	 */
	default CollectionProducer toComplex(Producer<PackedCollection> real) {
		TraversalPolicy shape = gridShape(real);
		return complexFromParts(real, zeros(shape)).reshape(shape.appendDimension(2));
	}

	/**
	 * Extracts the real part of interleaved complex data.
	 *
	 * @param complex complex data shaped {@code [..., 2]}
	 * @return the real parts, with the last dimension removed (shape {@code [1]} for a single value)
	 */
	default CollectionProducer realPart(Producer<PackedCollection> complex) {
		return complexComponent(complex, 0);
	}

	/**
	 * Extracts the imaginary part of interleaved complex data.
	 *
	 * @param complex complex data shaped {@code [..., 2]}
	 * @return the imaginary parts, with the last dimension removed (shape {@code [1]} for a single value)
	 */
	default CollectionProducer imaginaryPart(Producer<PackedCollection> complex) {
		return complexComponent(complex, 1);
	}

	/**
	 * Computes the power spectrum (magnitude squared) of complex data.
	 *
	 * <p>For complex data with interleaved [re, im] pairs, this computes:
	 * power[k] = re[k]^2 + im[k]^2</p>
	 *
	 * <p>This is more efficient than computing the magnitude (which requires
	 * a square root) when the actual magnitude value isn't needed, such as
	 * for power spectral density or energy calculations.</p>
	 *
	 * <h3>Example Usage</h3>
	 * <pre>{@code
	 * // Compute FFT and get power spectrum
	 * Producer<PackedCollection> signal = ...;
	 * FourierTransform fft = fft(1024, signal);
	 *
	 * // Reshape to [1024, 2] for complex pairs
	 * CollectionProducer complex = fft.reshape(1024, 2);
	 *
	 * // Compute power spectrum
	 * CollectionProducer power = powerSpectrum(complex);
	 * // Output shape: [1024]
	 * }</pre>
	 *
	 * <p>Data of any rank is accepted: a {@code [rows, cols, 2]} spectrum produces a
	 * {@code [rows, cols]} power spectrum.</p>
	 *
	 * @param complex Producer of complex data with shape [..., 2] where the last
	 *                dimension contains [real, imaginary] pairs
	 * @return A producer that outputs the power spectrum with the last dimension removed
	 */
	default CollectionProducer powerSpectrum(Producer<PackedCollection> complex) {
		return add(sq(realPart(complex)), sq(imaginaryPart(complex)));
	}

	/**
	 * Computes the phase angle (argument) of complex data.
	 *
	 * <p>For complex data with interleaved [re, im] pairs, this computes:
	 * phase[k] = atan2(im[k], re[k])</p>
	 *
	 * <p>The result is in radians, ranging from -PI to PI. This represents
	 * the angle of each complex value in the complex plane.</p>
	 *
	 * @param complex Producer of complex data with shape [..., 2] where the last
	 *                dimension contains [real, imaginary] pairs
	 * @return A producer that outputs phase angles in radians with the last dimension removed
	 * @see #atan2(Producer, Producer)
	 */
	default CollectionProducer phase(Producer<PackedCollection> complex) {
		return atan2(imaginaryPart(complex), realPart(complex));
	}

	/**
	 * Computes the log magnitude (power in dB) of complex data.
	 *
	 * <p>For complex data with interleaved [re, im] pairs, this computes:
	 * logMag[k] = 10 * log10(re[k]^2 + im[k]^2)</p>
	 *
	 * <p>The result is in decibels (dB). A floor of {@code 1e-10} is added to the power
	 * to avoid log(0).</p>
	 *
	 * @param complex Producer of complex data with shape [..., 2] where the last
	 *                dimension contains [real, imaginary] pairs
	 * @return A producer that outputs log magnitude in dB with the last dimension removed
	 */
	default CollectionProducer logMagnitude(Producer<PackedCollection> complex) {
		CollectionProducer safePower = add(powerSpectrum(complex), c(1e-10));
		return multiply(c(10.0 / Math.log(10.0)), log(safePower));
	}

	/**
	 * Computes the magnitude (absolute value) of complex data.
	 *
	 * <p>For complex data with interleaved [re, im] pairs, this computes:
	 * magnitude[k] = sqrt(re[k]^2 + im[k]^2)</p>
	 *
	 * @param complex Producer of complex data with shape [..., 2] where the last
	 *                dimension contains [real, imaginary] pairs
	 * @return A producer that outputs the magnitude with the last dimension removed
	 */
	default CollectionProducer complexMagnitude(Producer<PackedCollection> complex) {
		return sqrt(powerSpectrum(complex));
	}

	/**
	 * Averages a power spectrum over shells of constant {@code |k|}. Bin {@code b} holds the mean
	 * power of the cells whose wavenumber magnitude is nearest to {@code b * dk}, where {@code dk} is
	 * the {@link SpectralGrid#getRadialBinWidth() radial bin width}; cells beyond the last bin (the corners of the
	 * spectrum) are ignored. Bin {@code b} therefore represents angular wavenumber {@code b * dk},
	 * i.e. wavelength {@code 2 pi / (b * dk)}.
	 *
	 * <p>The shell averages are the grid's {@link SpectralGrid#radialAverage radial average},
	 * computed from its dense {@link SpectralGrid#radialMembership() membership matrix}, so the
	 * intermediate size grows as
	 * {@code bins * cells}; a grid whose membership matrix cannot be addressed with an {@code int}
	 * index is rejected rather than allowed to overflow.</p>
	 *
	 * @param power   a power spectrum in FFT order (as produced by
	 *                {@link #powerSpectrum(Producer) powerSpectrum} of an {@link #fftn fftn}), shaped
	 *                like the grid
	 * @param spacing the sample spacing along each axis (or one value for all axes)
	 * @return a producer of the {@link SpectralGrid#getRadialBinCount() radial bin count}
	 *         radially averaged powers
	 * @throws IllegalArgumentException if {@code power} is a view that permutes its axes,
	 *                                  {@code bins * cells} exceeds {@link Integer#MAX_VALUE},
	 *                                  or the grid has more than {@link SpectralGrid#MAX_EXACT_INDEX} cells
	 */
	default CollectionProducer radialPowerSpectrum(Producer<PackedCollection> power, double... spacing) {
		return new SpectralGrid(gridShape(power), spacing).radialAverage(power);
	}

	/**
	 * Returns the index of the largest bin of a radial spectrum other than bin 0 (the mean).
	 * Bin 0 is excluded by replacing it with zero, which is below every other bin of
	 * a power spectrum because power is never negative.
	 *
	 * @param radialSpectrum a radial spectrum, shaped {@code [bins]}, with non-negative values
	 * @return a single-element producer of the peak bin index
	 */
	default CollectionProducer spectralPeakBin(Producer<PackedCollection> radialSpectrum) {
		int bins = shape(radialSpectrum).getTotalSize();
		CollectionProducer bin = integers(0, bins);
		CollectionProducer candidates = c(radialSpectrum).reshape(bins)
				.multiply(greaterThan(bin, c(0.5), c(1.0), c(0.0)));
		return indexOfMax(candidates.reshape(shape(1, bins).traverse(1))).reshape(1);
	}

	/**
	 * Locates the peak of a radial spectrum, excluding bin 0 (the mean), with sub-bin precision by
	 * fitting a parabola through the {@link #spectralPeakBin peak bin} and its two neighbours. The
	 * interpolated offset is applied only where the three bins form a true maximum, and is clamped
	 * to half a bin.
	 *
	 * <p>The spectrum is read by the maximum search and three gathers. Whether it is computed
	 * once, as its own kernel, is decided by {@link io.almostrealism.compute.Process#optimize()},
	 * so evaluate the result through an optimizing path such as
	 * {@link io.almostrealism.relation.Producer#evaluate}.</p>
	 *
	 * <p>A parabola through bin centres is exact for a spectrum that is locally quadratic in the
	 * bin index. For the spectrum of a field on a grid, {@link #dominantWavenumber} is more
	 * accurate, because it uses the exact wavenumber of every cell rather than the bin centres.</p>
	 *
	 * @param radialSpectrum a radial spectrum, shaped {@code [bins]}
	 * @param binWidth       the wavenumber represented by one bin (see {@link SpectralGrid#getRadialBinWidth()})
	 * @return a single-element producer of the peak wavenumber, {@code (b + delta) * binWidth}
	 * @throws IllegalArgumentException if {@code binWidth} is not positive and finite
	 */
	default CollectionProducer spectralPeak(Producer<PackedCollection> radialSpectrum, double binWidth) {
		if (!(binWidth > 0) || Double.isInfinite(binWidth)) {
			throw new IllegalArgumentException("Radial bin width must be positive and finite, not " + binWidth);
		}

		int bins = shape(radialSpectrum).getTotalSize();
		CollectionProducer spectrum = c(radialSpectrum).reshape(bins);
		CollectionProducer peak = spectralPeakBin(spectrum);

		CollectionProducer left = greaterThan(peak, c(0.5), peak.subtract(c(1.0)), peak);
		CollectionProducer right = greaterThan(peak, c(bins - 1.5), peak, peak.add(c(1.0)));

		CollectionProducer pl = c(shape(1), spectrum, left);
		CollectionProducer pc = c(shape(1), spectrum, peak);
		CollectionProducer pr = c(shape(1), spectrum, right);

		CollectionProducer curvature = pl.subtract(pc.multiply(c(2.0))).add(pr);
		CollectionProducer safeCurvature = greaterThan(c(0.0), curvature, curvature, c(-1.0));
		CollectionProducer offset = greaterThan(c(0.0), curvature,
				pl.subtract(pr).multiply(c(0.5)).divide(safeCurvature), c(0.0));
		CollectionProducer clamped = greaterThan(offset, c(0.5), c(0.5),
				greaterThan(c(-0.5), offset, c(-0.5), offset));

		return peak.add(clamped).multiply(c(binWidth));
	}

	/**
	 * Estimates the dominant angular wavenumber of a real field. The field's mean is removed and
	 * its {@link #radialPowerSpectrum radial power spectrum} locates the {@link #spectralPeakBin
	 * peak bin}. The estimate is then the power-weighted mean of the exact wavenumber magnitude
	 * {@code |k|} of the cells near the peak, computed twice:
	 * <pre>
	 * k1 = sum(P |k|) / sum(P)   over cells with |bin(k) - peak| &lt;= 1
	 * k* = sum(P |k|) / sum(P)   over cells with ||k| - k1| &lt;= 1.5 dk
	 * </pre>
	 * <p>Bin indices are integers, so the first window is evaluated as {@code |bin(k) - peak| < 1.5},
	 * which selects exactly the peak bin and its two neighbours.</p>
	 * <p>Using the exact {@code |k|} of each cell, rather than bin centres, gives sub-bin precision
	 * that does not depend on how the grid's discrete wavevectors fall into shells, which matters
	 * for grids whose axes have different lengths or spacings. The second pass re-centres the
	 * window on the first estimate, removing the bias of a window centred on a whole bin when the
	 * true wavenumber lies between bins.</p>
	 * <p>The estimate does not depend on the amplitude of the field, so the centred field is
	 * divided by its largest absolute value before its power is formed. Without this, the power
	 * of a small-amplitude field (squared FFT magnitudes) underflows to zero on a single-precision
	 * backend and the estimate becomes {@code NaN}. A constant field has no power away from
	 * {@code k = 0} and therefore no dominant wavenumber; the result for it is {@code NaN}.</p>
	 * <p>The graph contains several reductions over every grid cell, each read by many
	 * consumers. {@link io.almostrealism.compute.Process#optimize()} gives each of them its own
	 * kernel, so evaluate the result through an optimizing path such as
	 * {@link io.almostrealism.relation.Producer#evaluate}; a path that does not
	 * optimize embeds every reduction in each of its readers.</p>
	 *
	 * @param field   the real field, shaped like a grid
	 * @param spacing the sample spacing along each axis (or one value for all axes)
	 * @return a single-element producer of the dominant wavenumber, in radians per unit length
	 * @throws IllegalArgumentException if {@code field} is a view that permutes its axes
	 */
	default CollectionProducer dominantWavenumber(Producer<PackedCollection> field, double... spacing) {
		SpectralGrid grid = new SpectralGrid(gridShape(field), spacing);
		int cells = grid.getCellCount();
		double dk = grid.getRadialBinWidth();

		CollectionProducer values = c(field).reshape(cells);
		CollectionProducer mean = values.sum().divide(c(cells));
		CollectionProducer deviation = values.subtract(mean);
		CollectionProducer extent = max(abs(deviation));
		CollectionProducer centred = deviation.divide(extent).reshape(grid.getShape());
		CollectionProducer power = powerSpectrum(fftn(toComplex(centred), false)).reshape(cells);
		CollectionProducer peak = spectralPeakBin(grid.radialAverage(power));

		CollectionProducer k = grid.wavenumber().reshape(cells);
		CollectionProducer bin = grid.radialBin().reshape(cells);
		CollectionProducer first = powerCentroid(power, k,
				greaterThan(abs(bin.subtract(peak)), c(1.5), c(0.0), c(1.0)));
		return powerCentroid(power, k,
				greaterThan(abs(k.subtract(first)), c(1.5 * dk), c(0.0), c(1.0)));
	}

	/**
	 * Returns the power-weighted mean wavenumber magnitude over the cells selected by a window.
	 *
	 * @param power  the power of each cell, shaped {@code [cells]}
	 * @param k      the wavenumber magnitude of each cell, shaped {@code [cells]}
	 * @param window 1 for selected cells and 0 elsewhere, shaped {@code [cells]}
	 * @return a single-element producer of {@code sum(P w |k|) / sum(P w)}
	 */
	private CollectionProducer powerCentroid(CollectionProducer power, CollectionProducer k,
											 CollectionProducer window) {
		int cells = shape(power).getTotalSize();
		CollectionProducer weight = power.multiply(window).reshape(cells);
		return weight.multiply(k).reshape(cells).sum().divide(weight.sum());
	}

	/**
	 * Estimates the dominant wavelength of a real field, {@code 2 pi} divided by its
	 * {@link #dominantWavenumber dominant wavenumber}, in the units of {@code spacing}.
	 *
	 * @param field   the real field, shaped like a grid
	 * @param spacing the sample spacing along each axis (or one value for all axes)
	 * @return a single-element producer of the dominant wavelength
	 */
	default CollectionProducer dominantWavelength(Producer<PackedCollection> field, double... spacing) {
		return c(2 * Math.PI).divide(dominantWavenumber(field, spacing));
	}

	/**
	 * Solves the periodic Poisson equation {@code laplacian(p) = f} spectrally: every Fourier mode
	 * of {@code f} is divided by {@code -|k|^2}. The {@code k = 0} mode is set to zero explicitly,
	 * so the solution has zero mean; a periodic solution exists only when {@code f} has zero mean,
	 * and any mean in {@code f} is discarded.
	 *
	 * <p>The symbol is the grid's {@link SpectralGrid#inverseLaplacian() inverse Laplacian},
	 * computed per interleaved complex element, so the grid may have at most
	 * {@code SpectralGrid.MAX_EXACT_INDEX / 2} cells.</p>
	 *
	 * @param source  the right-hand side {@code f}, shaped like a grid
	 * @param spacing the sample spacing along each axis (or one value for all axes)
	 * @return a producer of the zero-mean solution {@code p}, shaped like {@code source}
	 * @throws IllegalArgumentException if the grid has more than {@code SpectralGrid.MAX_EXACT_INDEX / 2} cells
	 */
	default CollectionProducer poissonSolve(Producer<PackedCollection> source, double... spacing) {
		SpectralGrid grid = new SpectralGrid(shape(source), spacing);
		CollectionProducer spectrum = fftn(toComplex(source), false).multiply(grid.inverseLaplacian());
		return realPart(fftn(spectrum, true));
	}

	/**
	 * Builds a constant chroma filter bank that folds an FFT magnitude or power spectrum onto the
	 * twelve pitch classes of twelve-tone equal temperament. The matrix has shape
	 * {@code [numFreqBins, 12]} with {@code numFreqBins = fftSize / 2 + 1}, so that a spectrum
	 * {@code [frames, numFreqBins]} times it is the chromagram {@code [frames, 12]}, the same
	 * orientation as {@link SpectrogramFeatures#htkMelFilterbank}. Pitch class {@code 0} is C, so that
	 * class {@code c} is the integer semitone {@code c} above C in every octave.
	 *
	 * <p>Bin {@code k} sits at {@code k * sampleRate / fftSize} Hz. Its continuous pitch class is
	 * {@code (69 + 12 * log2(f / 440)) mod 12}, measuring semitones from A4 = 440 Hz, and it is
	 * weighted into the two pitch classes either side of it by a triangular kernel of half-width one
	 * semitone: a bin whose continuous pitch class is a circular distance {@code d < 1} from an
	 * integer class contributes {@code 1 - d} to it, and nothing to classes a full semitone or more
	 * away. The two non-zero weights of every bin therefore sum to one. The band is inclusive: a bin
	 * at exactly {@code fMin} or {@code fMax} is kept, and bins strictly below {@code fMin} or
	 * strictly above {@code fMax} are given zero weight, which keeps sub-bass rumble and high noise
	 * out of the chromagram. {@code fMin} must be positive: the DC bin at 0 Hz has no pitch and
	 * so no pitch class, and admitting it would give it an arbitrary one.</p>
	 *
	 * @param fftSize    the FFT size, giving {@code fftSize / 2 + 1} frequency bins (need not be a
	 *                   power of two here, but the spectrum it folds will have been produced by one)
	 * @param sampleRate the sample rate in Hz
	 * @param fMin       the lowest frequency admitted to the chromagram, in Hz; must be positive
	 * @param fMax       the highest frequency admitted to the chromagram, in Hz
	 * @return the chroma filter bank, shape {@code [numFreqBins, 12]}
	 * @throws IllegalArgumentException if {@code fftSize} or {@code fMin} is not positive, or the
	 *                                  band is empty
	 */
	default CollectionProducer chromaFilterBank(int fftSize, int sampleRate, double fMin, double fMax) {
		if (fftSize <= 0) {
			throw new IllegalArgumentException("FFT size must be positive: " + fftSize);
		}
		if (!(fMin > 0)) {
			throw new IllegalArgumentException("Chroma band must exclude the DC bin, fMin must be positive: " + fMin);
		}
		if (!(fMax > fMin)) {
			throw new IllegalArgumentException("Chroma band is empty: fMin " + fMin + ", fMax " + fMax);
		}

		int numFreqBins = fftSize / 2 + 1;
		int pitchClasses = 12;
		double binHz = (double) sampleRate / fftSize;

		CollectionProducer index = integers(0, numFreqBins * pitchClasses);
		CollectionProducer k = floor(index.divide(c((double) pitchClasses)));
		CollectionProducer pitchClass = mod(index, c((double) pitchClasses));

		CollectionProducer frequency = k.multiply(c(binHz));
		CollectionProducer safeFrequency = max(frequency, c(1.0));
		CollectionProducer midi = log(safeFrequency.divide(c(440.0))).divide(c(Math.log(2.0)))
				.multiply(c(12.0)).add(c(69.0));
		CollectionProducer continuousClass = mod(midi.add(c(1200.0)), c((double) pitchClasses));

		CollectionProducer distance = abs(pitchClass.subtract(continuousClass));
		CollectionProducer circular = min(distance, c((double) pitchClasses).subtract(distance));
		CollectionProducer weight = max(c(1.0).subtract(circular), c(0.0));

		CollectionProducer mask = greaterThanOrEqual(frequency, c(fMin))
				.multiply(lessThanOrEqual(frequency, c(fMax)));
		return mask.multiply(weight).reshape(shape(numFreqBins, pitchClasses));
	}

	/**
	 * Builds the constant matrix that turns a filter's magnitude response into its impulse response.
	 * The response is given at {@code bins} frequencies evenly spaced from 0 to the Nyquist frequency,
	 * and the filter is the inverse real FFT of it, of length {@code 2 (bins - 1)} with zero phase,
	 * under a Hann window centered on time zero. The matrix has shape {@code [taps, bins]}, so the
	 * impulse response of a magnitude response {@code [bins]} is one matrix product, and a filter
	 * whose response changes from frame to frame costs one product per frame rather than an FFT.
	 *
	 * <p>The {@code taps} are a circular time axis: tap {@code n} below {@code bins - 1} is time
	 * {@code n}, the last {@code bins - 1} taps are the times just before zero, and the taps between
	 * are zero.</p>
	 *
	 * @param bins the number of frequencies the magnitude response is given at, at least two
	 * @param taps the length of the impulse response, at least {@code 2 (bins - 1)}
	 * @return the matrix, shape {@code [taps, bins]}
	 * @throws IllegalArgumentException if there are fewer than two bins, or the taps cannot hold the
	 *                                  impulse response
	 */
	default CollectionProducer zeroPhaseFilterBasis(int bins, int taps) {
		int half = bins - 1;
		if (bins < 2 || taps < 2 * half) {
			throw new IllegalArgumentException("A response at " + bins + " frequencies requires at least "
					+ Math.max(2, 2 * half) + " taps and two frequencies, not " + taps + " taps");
		}

		CollectionProducer index = integers(0, taps * bins);
		CollectionProducer tap = floor(index.divide(c((double) bins)));
		CollectionProducer bin = mod(index, c((double) bins));

		CollectionProducer time = min(tap, c((double) taps).subtract(tap));
		CollectionProducer angle = time.multiply(c(Math.PI / half));
		CollectionProducer window = cos(angle).add(c(1.0)).multiply(c(0.5))
				.multiply(lessThan(time, c((double) half)));
		CollectionProducer interior = greaterThan(bin, c(0.0)).multiply(lessThan(bin, c((double) half)));
		CollectionProducer weight = interior.add(c(1.0)).divide(c(2.0 * half));

		return cos(angle.multiply(bin)).multiply(weight).multiply(window).reshape(shape(taps, bins));
	}

	/**
	 * Computes the circular autocorrelation of a real signal by the Wiener&ndash;Khinchin theorem,
	 * {@code ifft(|fft(x)|^2)}: a forward FFT, the power spectrum, and an inverse FFT. Lag {@code 0}
	 * is the signal energy {@code sum(x^2)}, and lag {@code l} is {@code sum_i x[i] x[(i + l) mod n]}
	 * over a signal of {@code n} samples.
	 * A signal zero-padded to at least twice its own length before this call therefore has a linear
	 * (non-wrapping) autocorrelation for every lag shorter than that padding.
	 *
	 * <p>The whole transform is one computation graph of a fixed shape: for a signal of a given
	 * length it compiles to the same kernels whatever the signal contains, which is what lets a
	 * periodicity estimator analyse clips of every length with a single compiled evaluable.</p>
	 *
	 * @param signal the real signal, read as its flat sequence of samples; its length must be a
	 *               power of two
	 * @return the autocorrelation, shape {@code [n]} for a signal of {@code n} samples
	 * @throws IllegalArgumentException if the signal length is not a power of two
	 */
	default CollectionProducer autocorrelation(Producer<PackedCollection> signal) {
		int n = shape(signal).getTotalSize();
		if (n <= 0 || (n & (n - 1)) != 0) {
			throw new IllegalArgumentException("Autocorrelation requires a power-of-two length, not " + n);
		}

		CollectionProducer real = c(signal).reshape(shape(n));
		CollectionProducer power = powerSpectrum(fftAxis(toComplex(real), 0, false)).reshape(shape(n));
		return realPart(fftAxis(toComplex(power), 0, true)).reshape(shape(n));
	}

	/**
	 * Returns the dense, row-major {@linkplain TraversalPolicy#extentShape() extent} of a grid:
	 * its logical dimensions and traversal axis, with no {@link io.almostrealism.collect.TraversalOrdering}.
	 * An input may carry an ordering that maps its logical indices to its memory, which the
	 * transform reads through, but every intermediate and result a spectral operation produces is
	 * dense and in plain row-major order; reshaping one of those with the input's shape would
	 * reattach the input's ordering to data it does not describe, so every shape derived from an
	 * input is taken from here.
	 *
	 * <p>A shape that permutes its axes or traverses them at a rate other than one is a view
	 * whose kernel argument is the backing memory of another layout, which a kernel reading the
	 * grid would see in that memory's order rather than the view's, so it is rejected; the view
	 * can be transformed once it is made dense by a computation such as
	 * {@code cp(collection).permute(...)}.</p>
	 *
	 * @param grid the grid, which may carry an ordering
	 * @return its dense extent shape
	 * @throws IllegalArgumentException if the shape permutes its axes or has a traversal rate
	 */
	private TraversalPolicy gridShape(Producer<PackedCollection> grid) {
		TraversalPolicy shape = shape(grid);
		if (shape.isPermuted() || !shape.withOrder(null).isRegular()) {
			throw new IllegalArgumentException("A spectral grid must not permute its axes or have a traversal rate, not " +
					shape + "; make the view dense with a computation such as permute first");
		}

		return shape.extentShape();
	}

	/**
	 * Returns the shape of a complex grid, validating that its last dimension holds
	 * interleaved (real, imaginary) pairs.
	 *
	 * @param complex the complex grid
	 * @return its {@link #gridShape grid shape}
	 * @throws IllegalArgumentException if the shape is not {@code [n0, ..., nk, 2]} with k >= 0
	 */
	private TraversalPolicy complexGridShape(Producer<PackedCollection> complex) {
		TraversalPolicy shape = gridShape(complex);
		if (shape.getDimensions() < 2 || shape.length(shape.getDimensions() - 1) != 2) {
			throw new IllegalArgumentException("A complex grid must have shape [n0, ..., nk, 2], not " + shape);
		}

		return shape;
	}

	/**
	 * Validates that a producer is a 2D complex grid.
	 *
	 * @param complex the complex grid
	 * @return the same producer
	 * @throws IllegalArgumentException if the shape is not {@code [rows, cols, 2]}
	 */
	private Producer<PackedCollection> require2d(Producer<PackedCollection> complex) {
		if (complexGridShape(complex).getDimensions() != 3) {
			throw new IllegalArgumentException("A 2D complex grid must have shape [rows, cols, 2], not " +
					shape(complex));
		}

		return complex;
	}

	/**
	 * Extracts one component of every value of interleaved complex data, as a strided
	 * subset of the {@code [count, 2]} view of the data.
	 *
	 * @param complex   complex data shaped {@code [..., 2]}
	 * @param component 0 for the real part, 1 for the imaginary part
	 * @return the component, shaped like {@code complex} without its last dimension
	 *         ({@code [1]} for a single value)
	 * @throws IllegalArgumentException if the last dimension of {@code complex} is not 2
	 */
	private CollectionProducer complexComponent(Producer<PackedCollection> complex, int component) {
		TraversalPolicy shape = shape(complex);
		int dims = shape.getDimensions();
		if (shape.length(dims - 1) != 2) {
			throw new IllegalArgumentException("Complex data must have an interleaved final dimension of 2, not " + shape);
		}

		int count = shape.getTotalSize() / 2;
		TraversalPolicy result = dims == 1 ? shape(1) :
				shape(IntStream.range(0, dims - 1).map(shape::length).toArray());
		return subset(shape(count, 1), reshape(shape(count, 2), complex), 0, component).reshape(result);
	}
}
