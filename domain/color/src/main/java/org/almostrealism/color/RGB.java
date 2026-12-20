/*
 * Copyright 2024 Michael Murray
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

package org.almostrealism.color;

import io.almostrealism.code.Memory;
import io.almostrealism.collect.TraversalOrdering;
import io.almostrealism.collect.TraversalPolicy;
import io.almostrealism.relation.Producer;
import io.almostrealism.util.NumberFormats;
import org.almostrealism.collect.DelegateSpec;
import org.almostrealism.collect.PackedCollection;
import org.almostrealism.collect.computations.DynamicCollectionProducer;
import org.almostrealism.hardware.MemoryData;
import org.almostrealism.hardware.NoOpMemoryData;

import java.io.Externalizable;
import java.io.IOException;
import java.io.ObjectInput;
import java.io.ObjectOutput;
import java.util.function.BiFunction;

/**
 * Represents a color in the RGB (Red, Green, Blue) color space.
 *
 * <p>An {@code RGB} object stores three color channels (red, green, blue) as double values
 * in the range 0.0 (no color) to 1.0 (full intensity). Values outside this range are
 * clamped when set via the setter methods.</p>
 *
 * <h2>Color Storage</h2>
 * <p>This class extends {@link PackedCollection} to enable hardware-accelerated color
 * operations. The internal storage uses configurable color depth (default 192-bit for
 * high precision). The shape is always {@code [3]} representing the three color channels.</p>
 *
 * <h2>Construction</h2>
 * <p>Colors can be created in several ways:</p>
 * <ul>
 *   <li>Direct RGB values: {@code new RGB(1.0, 0.0, 0.0)} for red</li>
 *   <li>From wavelength (350-780nm): {@code new RGB(650.0)} for spectral red</li>
 *   <li>From existing memory: {@code new RGB(delegate, offset)} for zero-copy access</li>
 * </ul>
 *
 * <h2>Arithmetic Operations</h2>
 * <p>RGB supports both creating new instances and in-place modifications:</p>
 * <ul>
 *   <li>{@link #add(RGB)} - returns new RGB (consider {@link #addTo(RGB)} for efficiency)</li>
 *   <li>{@link #multiply(double)} - returns new RGB (consider {@link #multiplyBy(double)})</li>
 *   <li>{@link #subtract(RGB)} - returns new RGB</li>
 *   <li>{@link #divide(double)} - returns new RGB (consider {@link #divideBy(double)})</li>
 * </ul>
 *
 * <h2>Serialization</h2>
 * <p>RGB implements {@link Externalizable} for efficient serialization and provides
 * {@link #encode()}/{@link #decode(char[])} methods for custom text-based encoding.</p>
 *
 * <h2>Thread Safety</h2>
 * <p>This class is not thread-safe. External synchronization is required for concurrent
 * access to the same RGB instance.</p>
 *
 * @see RGBA
 * @see RGBFeatures
 * @see PackedCollection
 * @author Michael Murray
 */
public class RGB extends PackedCollection implements Externalizable, Cloneable {
	/**
	 * Internal storage interface for RGB channel data.
	 *
	 * <p>Implementations handle the underlying memory representation of the three
	 * color channels (red, green, blue) and provide arithmetic operations used by
	 * the enclosing {@link RGB} class for in-place modifications.
	 */
	protected interface Data extends MemoryData {
		/**
		 * Sets the channel at index {@code i} to the given value.
		 *
		 * <p>Declared alongside {@link #add(int, double)} and {@link #scale(int, double)}
		 * so that the storage abstraction is expressed in terms of channels rather than
		 * exposing the underlying memory write to callers.</p>
		 *
		 * @param i the channel index (0=red, 1=green, 2=blue)
		 * @param value the value to store
		 */
		void set(int i, double value);

		/**
		 * Adds the given value to the channel at index {@code i}.
		 *
		 * @param i the channel index (0=red, 1=green, 2=blue)
		 * @param r the value to add
		 */
		void add(int i, double r);

		/**
		 * Multiplies the channel at index {@code i} by the given scale factor.
		 *
		 * @param i the channel index (0=red, 1=green, 2=blue)
		 * @param r the scale factor to apply
		 */
		void scale(int i, double r);

		/** Returns the sum of all three channel values. */
		double sum();

		/**
		 * Writes the channel data to the given output stream.
		 *
		 * @param out the output stream to write to
		 * @throws IOException if an I/O error occurs
		 */
		void write(ObjectOutput out) throws IOException;

		/**
		 * Reads the channel data from the given input stream.
		 *
		 * @param in the input stream to read from
		 * @throws IOException if an I/O error occurs
		 */
		void read(ObjectInput in) throws IOException;

		/** Returns the shape of the stored color data as a traversal policy. */
		TraversalPolicy getShape();
	}

//	private static class Data48 implements Data {
//		public static final int depth = 48;
//
//		double max = Short.MAX_VALUE;
//		short rgb[] = new short[3];
//		public void set(int i, double r) { this.rgb[i] = (short) (r * max); }
//		public void add(int i, double r) { this.rgb[i] += (short) (r * max); }
//		public void scale(int i, double r) { this.rgb[i] *= r; }
//		public double get(int i) { return ((double) this.rgb[i]) / max; }
//		public double length() { return (this.rgb[0] + this.rgb[1] + this.rgb[2]) / max; }
//
//		public void read(ObjectInput in) throws IOException {
//			this.rgb[0] = in.readShort();
//			this.rgb[1] = in.readShort();
//			this.rgb[2] = in.readShort();
//		}
//
//		public void write(ObjectOutput out) throws IOException {
//			out.writeShort(this.rgb[0]);
//			out.writeShort(this.rgb[1]);
//			out.writeShort(this.rgb[2]);
//		}
//	}
	
  /** Nibble mask used for extracting 4-bit groups when encoding color channel values as characters. */
  public static final long byteMask = 15;

  /** The default color depth (bits) for newly created RGB objects. */
  public static int defaultDepth = 192;

  /** Threshold below which two color channel values are considered equal. */
  private static final double EPSILON = 1.0 / 1024.0;

  /** Bucket size for hashCode rounding, must be larger than EPSILON. */
  private static final double HASH_BUCKET = 1.0 / 64.0;

  /** The color depth in bits used by this RGB instance. */
  private int colorDepth = RGB.defaultDepth;


  /** The underlying storage implementation for the three channel values. */
  private Data data;

	/**
  	 * Constructs an RGB object with all channels set to 0.0.
  	 */
	public RGB() { this(RGB.defaultDepth); }
	
	/**
	  Constructs an RGB object with all channels set to 0.0.
	*/
	public RGB(int model) {
		this(model, 0.0, 0.0, 0.0);
	}
	
	/**
	 * Constructs an RGB object with the specified red (r), green (g), and blue (b) channel
	 * values. The values are stored verbatim without clamping to the [0.0, 1.0] range; use
	 * {@link #setRed(double)}, {@link #setGreen(double)} and {@link #setBlue(double)} if
	 * clamping is required.
	 */
	public RGB(double r, double g, double b) {
		this(RGB.defaultDepth, r, g, b);
	}

	/**
	 * Constructs an RGB object with the specified red (r), green (g), and blue (b) channel
	 * values. The values are stored verbatim without clamping to the [0.0, 1.0] range; use
	 * {@link #setRed(double)}, {@link #setGreen(double)} and {@link #setBlue(double)} if
	 * clamping is required.
	 */
	public RGB(int model, double r, double g, double b) {
		this(model, r, g, b, true);
	}

	/**
	 * Internal constructor that optionally skips initialization of the memory data.
	 *
	 * @param model  the color depth model (e.g., 192 for 192-bit)
	 * @param r      the red channel value
	 * @param g      the green channel value
	 * @param b      the blue channel value
	 * @param init   when {@code true}, the channel values are written to memory immediately
	 */
	private RGB(int model, double r, double g, double b, boolean init) {
		super(RGB.shape());
		this.initColorModule(model);
		if (init) {
			this.data.set(0, r);
			this.data.set(1, g);
			this.data.set(2, b);
		}
	}
	
	/**
	 * Constructs an RGB object from a visible light wavelength.
	 *
	 * <p>Converts a wavelength in the visible spectrum (350-780nm) to its
	 * approximate RGB representation. Wavelengths outside the visible range
	 * will result in black (0, 0, 0).</p>
	 *
	 * @param nanom the wavelength in nanometers (valid range: 350-780)
	 */
	public RGB(double nanom) {
		this(RGB.defaultDepth, nanom);
	}

	/**
	 * Constructs an RGB object from a visible light wavelength with specified color depth.
	 *
	 * <p>Converts a wavelength in the visible spectrum (350-780nm) to its
	 * approximate RGB representation using the CIE color matching functions.
	 * The conversion applies intensity correction at the spectrum edges.</p>
	 *
	 * <p>Wavelength to color mapping, in half-open bands so that every wavelength in
	 * the visible range (including fractional ones such as 439.5nm) falls in exactly
	 * one band:</p>
	 * <ul>
	 *   <li>[350, 440)nm: Violet to blue (decreasing red, full blue)</li>
	 *   <li>[440, 490)nm: Blue to cyan (increasing green, full blue)</li>
	 *   <li>[490, 510)nm: Cyan to green (full green, decreasing blue)</li>
	 *   <li>[510, 580)nm: Green to yellow (increasing red, full green)</li>
	 *   <li>[580, 645)nm: Yellow to red (full red, decreasing green)</li>
	 *   <li>[645, 780]nm: Red (full red only)</li>
	 * </ul>
	 *
	 * <p>The intensity is ramped up over [350, 420)nm and down over (700, 780]nm.</p>
	 *
	 * @param model the color depth model (e.g., 192 for 192-bit)
	 * @param nanom the wavelength in nanometers (valid range: 350-780)
	 */
	public RGB(int model, double nanom) {
		super(RGB.shape());
		this.initColorModule(model);
		
		double f, r = 0.0, g = 0.0, b = 0.0;

		if (nanom >= 350 && nanom < 440) {
			r = (440.0 - nanom) / (440.0 - 350.0);
			b = 1.0;
		} else if (nanom >= 440 && nanom < 490) {
			g = (nanom - 440.0) / (490.0 - 440.0);
			b = 1.0;
		} else if (nanom >= 490 && nanom < 510) {
			g = 1.0;
			b = (510.0 - nanom) / (510.0 - 490.0);
		} else if (nanom >= 510 && nanom < 580) {
			r = (nanom - 510.0) / (580.0 - 510.0);
			g = 1.0;
		} else if (nanom >= 580 && nanom < 645) {
			r = 1.0;
			g = (645.0 - nanom) / (645.0 - 580.0);
		} else if (nanom >= 645 && nanom <= 780) {
			r = 1.0;
		}

		if (nanom >= 350 && nanom < 420) {
			f = 0.3 + 0.7 * (nanom - 350.0) / (420.0 - 350.0);
		} else if (nanom >= 420 && nanom <= 700) {
			f = 1.0;
		} else if (nanom > 700 && nanom <= 780) {
			f = 0.3 + 0.7 * (780.0 - nanom) / (780.0 - 700.0);
		} else {
			f = 0.0;
		}

		this.setRed(this.adjust(r, f));
		this.setGreen(this.adjust(g, f));
		this.setBlue(this.adjust(b, f));
	}

	/**
	 * Constructs an RGB object that references existing memory data.
	 *
	 * <p>This constructor creates a view into existing memory, enabling zero-copy
	 * access to color data stored in a larger buffer. Changes to this RGB will
	 * modify the underlying delegate memory.</p>
	 *
	 * @param delegate the memory data containing the RGB values
	 * @param delegateOffset the offset within the delegate where RGB data starts
	 */
	public RGB(MemoryData delegate, int delegateOffset) {
		super(RGB.shape());
		initColorModule(192, delegate, delegateOffset);
	}

	/**
	 * Initialises the color module using the given depth model and no delegate memory.
	 *
	 * @param model the color depth model (e.g., 192 for 192-bit)
	 */
	private void initColorModule(int model) {
		initColorModule(model, null, 0);
	}

	/**
	 * Initialises the color module, optionally binding this RGB to a region of an existing
	 * {@link MemoryData} buffer.
	 *
	 * <p>Supported models:</p>
	 * <ul>
	 *   <li>192 — full 192-bit precision via {@link RGBData192}</li>
	 *   <li>48  — not currently available (throws {@link RuntimeException})</li>
	 * </ul>
	 *
	 * @param model           the color depth model
	 * @param delegate        the backing memory buffer, or {@code null} to allocate new memory
	 * @param delegateOffset  the offset within the delegate where this RGB's data starts
	 */
	private void initColorModule(int model, MemoryData delegate, int delegateOffset) {
		if (model == 192) {
			if (delegate == null) {
				this.data = new RGBData192();
			} else {
				this.data = new RGBData192(delegate, delegateOffset);
			}
		} else if (model == 48) {
//			this.data = new Data48();
			throw new RuntimeException("48 bit color temporarily disabled");
		} else {
			throw new RuntimeException(new IllegalArgumentException(model +
					" bit color module not available."));
		}

		this.colorDepth = model;
	}
	
	/**
	 * Applies an intensity factor to a single color channel during wavelength-to-RGB conversion.
	 *
	 * @param c the raw channel value derived from the wavelength mapping
	 * @param f the intensity correction factor (0.0–1.0), reduced near spectrum edges
	 * @return the adjusted channel value
	 */
	private double adjust(double c, double f) {
		return c * f;
//		if (c == 0.0)
//			return 0;
//		else
//			return Math.pow(c * f, this.gamma);
	}

	/**
	 * Returns the {@link TraversalPolicy} shape of this RGB object's backing memory,
	 * delegating to the underlying {@link #data} module.
	 *
	 * @return the shape of the backing data
	 */
	@Override
	public TraversalPolicy getShape() {
		return data.getShape();
	}

	/**
	 * Sets the value of the red channel of this RGB object to the specified double value.
	 * If the value is less than 0.0, the channel is set to 0.0.
	 * If the value is greater than 1.0, the channel is set to 1.0.
	 */
	public void setRed(double r) {
		if (r < 0.0) {
			this.data.set(0, 0.0);
		} else if (r > 1.0) {
			this.data.set(0, 1.0);
		} else {
			this.data.set(0, r);
		}
	}
	
	/**
	 * Sets the value of the green channel of this RGB to the specified double value.
	 * If the value is less than 0.0, the channel is set to 0.0.
	 * If the value is greater than 1.0, the channel is set to 1.0.
	 */
	public void setGreen(double g) {
		if (g < 0.0) {
			this.data.set(1, 0.0);
		} else if (g > 1.0) {
			this.data.set(1, 1.0);
		} else {
			this.data.set(1, g);
		}
	}
	
	/**
	 * Sets the value of the blue channel of this RGB object to the specified double value.
	 * If the value is less than 0.0, the channel is set to 0.0.
	 * If the value is greater than 1.0, the channel is set to 1.0.
	 */
	public void setBlue(double b) {
		if (b < 0.0) {
			this.data.set(2, 0.0);
		} else if (b > 1.0) {
			this.data.set(2, 1.0);
		} else {
			this.data.set(2, b);
		}
	}
	
	/**
	 * @return  The sum of each component of this RGB object.
	 */
	public double length() { return this.data.sum(); }
	
	/**
	  Returns the value of the red channel of this RGB object as a double value.
	*/
	public double getRed() { return this.data.toDouble(0); }
	
	/**
	  Returns the value of the green channel of this RGB object as a double value.
	*/
	public double getGreen() { return this.data.toDouble(1); }
	
	/**
	  Returns the value of the blue channel of this RGB object as a double value.
	*/
	public double getBlue() { return this.data.toDouble(2); }
	
	/**
	 * Returns the sum of the RGB value represented by this RGB object and that of the
	 * specified RGB object as an RGB object. Consider using the addTo method to avoid
	 * creating unnecessary new RGB objects.
	 */
	public RGB add(RGB rgb) {
		RGB sum = new RGB(this.colorDepth,
							this.getRed() + rgb.getRed(),
							this.getGreen() + rgb.getGreen(),
							this.getBlue() + rgb.getBlue());
		
		return sum;
	}
	
	/**
	 * Adds the specified RGB object to this RGB object.
	 * 
	 * @param rgb  Value to add.
	 */
	public void addTo(RGB rgb) {
	    this.data.add(0, rgb.getRed());
	    this.data.add(1, rgb.getGreen());
	    this.data.add(2, rgb.getBlue());
	}
	
	/**
	 * Returns the difference of the RGB value represented by this RGB object and that of the specified RGB object as an RGB object.
	 * Consider using the subtractFrom method to avoid creating unnecessary new RGB objects.
	 */
	public RGB subtract(RGB rgb) {
		RGB difference = new RGB(this.colorDepth,
									this.getRed() - rgb.getRed(),
									this.getGreen() - rgb.getGreen(),
									this.getBlue() - rgb.getBlue());
		
		return difference;
	}
	
	/**
	 * Returns the product of the RGB value represented by this RGB object and the specified double
	 * value as an RGB object. Consider using the multiplyBy method to avoid creating unnecessary
	 * new RGB objects.
	 *
	 * @param value the scalar multiplier
	 * @return the product as a new RGB object
	 */
	public RGB multiply(double value) {
		RGB product = new RGB(this.colorDepth,
								this.getRed() * value,
								this.getGreen() * value,
								this.getBlue() * value);
		
		return product;
	}
	
	/**
	 * Multiplies this RGB object by the specified double value.
	 * 
	 * @param value  Value to multiply by.
	 */
	public void multiplyBy(double value) {
	    this.data.scale(0, value);
	    this.data.scale(1, value);
	    this.data.scale(2, value);
	}
	
	/**
	 * Returns the product of the RGB value represented by this RGB object and that of the
	 * specified RGB object as an RGB object. Consider using the multiplyBy method to avoid
	 * creating unnecessary new RGB objects.
	 */
	public RGB multiply(RGB rgb) {
		RGB product = new RGB(this.colorDepth,
								this.getRed() * rgb.getRed(),
								this.getGreen() * rgb.getGreen(),
								this.getBlue() * rgb.getBlue());
		
		return product;
	}
	
	/**
	 * Multiplies this RGB object by the specified RGB object.
	 * 
	 * @param rgb  Value to multiply by.
	 */
	public void multiplyBy(RGB rgb) {
	    this.data.scale(0, rgb.getRed());
	    this.data.scale(1, rgb.getGreen());
	    this.data.scale(2, rgb.getBlue());
	}
	
	/**
	 * Returns the quotient of the division of the RGB value represented by this RGB object as an RGB object.
	 * Consider using the divideBy method to avoid creating unnecessary new RGB objects.
	 */
	public RGB divide(double value) {
		RGB quotient = new RGB(this.colorDepth,
								this.getRed() / value,
								this.getGreen() / value,
								this.getBlue() / value);
		
		return quotient;
	}
	
	/**
	 * Divides this RGB object by the specified value.
	 * 
	 * @param value  Value to divide by.
	 */
	public void divideBy(double value) {
	    this.data.scale(0, 1.0 / value);
	    this.data.scale(1, 1.0 / value);
	    this.data.scale(2, 1.0 / value);
	}
	
	/**
	 * Returns the quotient of the division of the RGB value represented by this RGB object and that of the specified RGB object as an RGB object.
	 * Consider using the divideBy method to avoid creating unnecessary new RGB objects.
	 */
	public RGB divide(RGB rgb) {
		RGB quotient = new RGB(this.colorDepth,
								this.getRed() / rgb.getRed(),
								this.getGreen() / rgb.getGreen(),
								this.getBlue() / rgb.getBlue());
		
		return quotient;
	}
	
	/**
	 * Divides this RGB object by the specified RGB object.
	 * 
	 * @param rgb  Value to divide by.
	 */
	public void divideBy(RGB rgb) {
	    this.data.scale(0, 1.0 / rgb.getRed());
	    this.data.scale(1, 1.0 / rgb.getGreen());
	    this.data.scale(2, 1.0 / rgb.getBlue());
	}
	
	/**
	 * Returns true if the color represented by this RGB object is the same as the color
	 * represented by the specified RGB object, false otherwise. If o is not an RGB object,
	 * false is returned.
	 */
	@Override
	public boolean equals(Object o) {
		if (o instanceof RGB)
			return this.equals((RGB) o);
		else
			return false;
	}
	
	/**
	 * Returns true if the color represented by this RGB object is the same as the color
	 * represented by the specified RGB object, false otherwise. An epsilon threshold is
	 * used to account for the fact that floating point values are often not identical
	 * but may produce indistinguishable colors.
	 */
	public boolean equals(RGB rgb) {
		return rgb != null
			&& Math.abs(this.getRed() - rgb.getRed()) <= EPSILON
			&& Math.abs(this.getGreen() - rgb.getGreen()) <= EPSILON
			&& Math.abs(this.getBlue() - rgb.getBlue()) <= EPSILON;
	}

	/**
	 * Returns an integer hash code for this RGB object. Uses coarse bucketing
	 * to maintain consistency with the epsilon-based {@link #equals(RGB)} method.
	 *
	 * <p><b>Note:</b> Two colors within {@link #EPSILON} of a bucket boundary may
	 * receive different hash codes despite being {@linkplain #equals(RGB) equal}.
	 * This is an inherent limitation of combining epsilon-based equality with
	 * hash bucketing and is acceptable for typical rendering use cases where
	 * exact hash contract compliance is not required.</p>
	 */
	@Override
	public int hashCode() {
		int r = (int) Math.floor(this.getRed() / HASH_BUCKET);
		int g = (int) Math.floor(this.getGreen() / HASH_BUCKET);
		int b = (int) Math.floor(this.getBlue() / HASH_BUCKET);
		return 31 * (31 * r + g) + b;
	}
	
	/**
	 * Returns an RGB object that represents the same color as this RGB object.
	 *
	 * @return a clone of this RGB object
	 */
	@Override
	public RGB clone() {
		// TODO  Clone mem
		return new RGB(this.colorDepth, this.getRed(), this.getGreen(), this.getBlue());
	}
	
	/**
	 * Returns a String representation of this RGB object.
	 *
	 * @return a string in the format [red, green, blue]
	 */
	@Override
	public String toString() {
		String value = "[" + NumberFormats.formatNumber(this.getRed())  +
						", " + NumberFormats.formatNumber(this.getGreen()) +
						", " + NumberFormats.formatNumber(this.getBlue()) + "]";
		
		return value;
	}

	/**
	 * Returns the shape of an RGB color as a traversal policy.
	 *
	 * @return a {@link TraversalPolicy} with shape {@code [3]} for the three color channels
	 */
	public static TraversalPolicy shape() {
		return new TraversalPolicy(3);
	}
	
	/**
	 * Parses a string representation of an RGB object of the format
	 * produced by the toString method.
	 * 
	 * @param s  String representation of RGB.
	 * @return  An RGB object
	 */
	public static RGB parseRGB(String s) {
		int i = s.indexOf(",");
		
		double r = Double.parseDouble(s.substring(s.indexOf("[") + 1, i));
		s = s.substring(i + 1);
		i = s.indexOf(",");
		double g = Double.parseDouble(s.substring(0, i));
		s = s.substring(i + 1);
		i = s.indexOf("]");
		double b = Double.parseDouble(s.substring(0, i));
		
		return new RGB(r, g, b);
	}
	
	/**
	 * Encodes this RGB color as a 48-character array suitable for compact text serialization.
	 *
	 * <p>Each channel (red, green, blue) is encoded as 16 characters using 4-bit nibble groups
	 * of the raw IEEE 754 double bit representation, offset by 32 for printable characters.</p>
	 *
	 * @return a 48-element char array containing the encoded color data
	 */
	public char[] encode() {
		long lr = Double.doubleToRawLongBits(this.getRed());
		long lg = Double.doubleToRawLongBits(this.getGreen());
		long lb = Double.doubleToRawLongBits(this.getBlue());
		
		char data[] = new char[48];
		
		for (int i = 0; i < 16; i++)
			data[i] = (char) (((lr & (RGB.byteMask << (4 * i))) >> (4 * i)) + 32);
		for (int i = 0; i < 16; i++)
			data[16 + i] = (char) (((lg & (RGB.byteMask << (4 * i))) >> (4 * i)) + 32);
		for (int i = 0; i < 16; i++)
			data[32 + i] = (char) (((lb & (RGB.byteMask << (4 * i))) >> (4 * i)) + 32);
		
		return data;
	}
	
	/**
	 * Decodes an RGB color from a character array produced by {@link #encode()}.
	 *
	 * @param data the 48-element encoded character array
	 * @return the decoded {@link RGB} color
	 */
	public static RGB decode(char data[]) { return RGB.decode(data, 0); }

	/**
	 * Decodes an RGB color from a character array starting at the given index.
	 *
	 * <p>Reads 48 characters starting from {@code index}, interpreting them as
	 * three IEEE 754 double values (16 characters each) in the format produced
	 * by {@link #encode()}.</p>
	 *
	 * @param data  the character array containing encoded data
	 * @param index the starting index within the array
	 * @return the decoded {@link RGB} color
	 */
	public static RGB decode(char data[], int index) {
		long lr = 0, lg = 0, lb = 0;
		
		for (int i = 0; i < 16; i++) lr = lr + ((long) (((byte) data[index + i]) - 32) << (4 * i));
		for (int i = 0; i < 16; i++) lg = lg + ((long) (((byte) data[index + 16 + i]) - 32) << (4 * i));
		for (int i = 0; i < 16; i++) lb = lb + ((long) (((byte) data[index + 32 + i]) - 32) << (4 * i));
		
		double r = Double.longBitsToDouble(lr);
		double g = Double.longBitsToDouble(lg);
		double b = Double.longBitsToDouble(lb);
		
		return new RGB(r, g, b);
	}
	
	/**
	 * @see java.io.Externalizable#writeExternal(java.io.ObjectOutput)
	 */
	@Override
	public void writeExternal(ObjectOutput out) throws IOException {
		out.writeInt(this.colorDepth);
		this.data.write(out);
	}

	/**
	 * @see java.io.Externalizable#readExternal(java.io.ObjectInput)
	 */
	@Override
	public void readExternal(ObjectInput in) throws IOException {
		this.initColorModule(in.readInt());
		this.data.read(in);
	}

	@Override
	public double[] toArray() { return new double[] { getRed(), getGreen(), getBlue() }; }

	@Override
	public void reassign(Memory mem) { data.reassign(mem); }

	@Override
	public Memory getMem() { return data.getMem(); }

	@Override
	public int getOffset() { return data.getOffset(); }

	@Override
	public int getMemLength() { return data.getMemLength(); }

	@Override
	public long getCountLong() {
		return data.getShape().getCountLong();
	}

	@Override
	public int getAtomicMemLength() {
		return data.getAtomicMemLength();
	}

	@Override
	public void setDelegate(MemoryData m, int offset, TraversalOrdering order) {
		if (data != null)
			data.setDelegate(m, offset, order);
	}

	@Override
	public MemoryData getDelegate() { return data == null ? new NoOpMemoryData() : data.getDelegate(); }

	@Override
	public int getDelegateOffset() { return data == null ? 0 : data.getDelegateOffset(); }

	@Override
	public TraversalOrdering getMemOrdering() {
		return data == null ? null : data.getMemOrdering();
	}

	/**
	 * Returns the delegated length of the {@link #data} this color reads, which an inherited
	 * {@link #getMemOrdering() memory ordering} can make longer than the three channels, so that
	 * the layout memory of this color spans every position that ordering reads.
	 *
	 * @return the delegated length of the backing data
	 */
	@Override
	public int getDelegatedLength() {
		return data == null ? super.getDelegatedLength() : data.getDelegatedLength();
	}

	@Override
	public void destroy() { data.destroy(); }

	/**
	 * Creates a producer that generates blank (black) RGB colors.
	 *
	 * <p>This is useful for creating placeholder colors in computation graphs
	 * where the actual color will be computed later.</p>
	 *
	 * @return a {@link Producer} that yields black RGB colors (0, 0, 0)
	 */
	public static Producer<PackedCollection> blank() {
		return new DynamicCollectionProducer(RGB.shape(), args -> new RGB(defaultDepth, 0, 0, 0, false));
	}

	/**
	 * Creates a packed collection of RGB colors (a "bank" of colors).
	 *
	 * <p>This is useful for storing multiple RGB values in contiguous memory,
	 * such as pixel data for an image row or batch of colors for processing.</p>
	 *
	 * @param count the number of RGB colors to allocate space for
	 * @return a {@link PackedCollection} with shape {@code [count, 3]}
	 */
	public static PackedCollection bank(int count) {
		return new PackedCollection(new TraversalPolicy(count, 3), 1, delegateSpec -> {
				DelegateSpec spec = delegateSpec;
				return new RGB(spec.getDelegate(), spec.getOffset());
		});
	}

	/**
	 * Creates a packed collection of RGB colors backed by existing memory.
	 *
	 * <p>This enables zero-copy access to color data in an existing buffer,
	 * useful for working with image data loaded from files or GPU memory.</p>
	 *
	 * @param count the number of RGB colors in the bank
	 * @param delegate the existing memory containing the RGB data
	 * @param delegateOffset the offset within the delegate where data starts
	 * @return a {@link PackedCollection} view into the delegate memory
	 */
	public static PackedCollection bank(int count, MemoryData delegate, int delegateOffset) {
		return new PackedCollection(new TraversalPolicy(count, 3), 1, delegateSpec -> {
				DelegateSpec spec = delegateSpec;
				return new RGB(spec.getDelegate(), spec.getOffset());
		}, delegate, delegateOffset);
	}

	/**
	 * Returns a post-processor function for creating RGB objects from memory.
	 *
	 * <p>This is used internally by the computation framework to wrap
	 * raw memory results as RGB objects after evaluation.</p>
	 *
	 * @return a {@link BiFunction} that creates RGB from memory data and offset
	 */
	public static BiFunction<MemoryData, Integer, RGB> postprocessor() {
		return (output, offset) -> new RGB(output, offset);
	}

	/**
	 * Normalises an evaluated color result to an {@link RGB}, reusing it directly when it
	 * already is one and otherwise constructing a new {@link RGB} from its first three channels.
	 *
	 * <p>Color-producing {@link org.almostrealism.relation.Evaluable}s may yield either an
	 * {@link RGB} or a plain {@link PackedCollection} of at least three channels, depending on
	 * how the surrounding computation graph was assembled. Call sites that need host-side color
	 * values use this factory to obtain an {@link RGB} without copying when the result already
	 * is one.</p>
	 *
	 * @param color the evaluated color result; when it is not already an {@link RGB} it must
	 *              expose at least three channels (red, green, blue) at indices 0, 1 and 2
	 * @return the result itself when it is an {@link RGB}, otherwise a new {@link RGB} built
	 *         from channels 0, 1 and 2. Channel values are stored without clamping, matching
	 *         the {@link #RGB(double, double, double)} constructor.
	 */
	public static RGB of(PackedCollection color) {
		return color instanceof RGB ? (RGB) color :
				new RGB(color.toDouble(0), color.toDouble(1), color.toDouble(2));
	}
}
