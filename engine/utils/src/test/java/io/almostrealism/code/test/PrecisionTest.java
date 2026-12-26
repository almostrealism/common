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

package io.almostrealism.code.test;

import io.almostrealism.code.Precision;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

/**
 * Tests for the numeric literals {@link Precision} emits into generated source.
 */
public class PrecisionTest extends TestSuiteBase {

	/**
	 * Parses a literal the way a target compiler would, tolerating the single
	 * precision suffix and evaluating the parenthesised division a non-finite
	 * value is rendered as.
	 */
	private double parse(String literal) {
		if (literal.startsWith("(") && literal.endsWith(")")) {
			String[] operands = literal.substring(1, literal.length() - 1).split(" / ");
			Assert.assertEquals(literal, 2, operands.length);
			return parse(operands[0]) / parse(operands[1]);
		}

		return Double.parseDouble(literal.endsWith("f")
				? literal.substring(0, literal.length() - 1) : literal);
	}

	/**
	 * Literals below {@link Precision#FP64} must carry the {@code f} suffix. Without it the
	 * literal has no type of its own, a target compiler reads it as a double, and a call
	 * that also takes a single precision operand becomes ambiguous.
	 */
	@Test(timeout = 30000)
	public void singlePrecisionLiteralsAreTyped() {
		Assert.assertEquals("0.5f", Precision.FP32.stringForDouble(0.5));
		Assert.assertEquals("0.5f", Precision.FP16.stringForDouble(0.5));
		Assert.assertEquals("0.5", Precision.FP64.stringForDouble(0.5));
	}

	/**
	 * Every literal must still parse as the value it stands for once the suffix is taken
	 * into account, including the values {@link Precision#epsilon(boolean)} and
	 * {@link Precision#minValue()} produce.
	 */
	@Test(timeout = 30000)
	public void literalsParseBackToTheirValue() {
		for (Precision p : Precision.values()) {
			Assert.assertEquals(p.name(), 0.5, parse(p.stringForDouble(0.5)), 0.0);
			Assert.assertEquals(p.name(), p.epsilon(true),
					parse(p.stringForDouble(p.epsilon(true))), p.epsilon(true) / 1e3);
			Assert.assertTrue(p.name(), parse(p.stringForDouble(p.minValue())) < 0);
		}
	}

	/**
	 * An infinite value stays infinite and keeps its sign, rather than being replaced with
	 * the furthest finite value: a folded constant must read on the device as the value the
	 * device's own arithmetic would have produced.
	 */
	@Test(timeout = 30000)
	public void infiniteValuesStayInfiniteWithTheirSign() {
		for (Precision p : Precision.values()) {
			double positive = parse(p.stringForDouble(Double.POSITIVE_INFINITY));
			double negative = parse(p.stringForDouble(Double.NEGATIVE_INFINITY));

			Assert.assertTrue(p.name(), positive > 0);
			Assert.assertTrue(p.name(), negative < 0);
			Assert.assertEquals(p.name(), positive, -negative, 0.0);
			Assert.assertTrue(p.name(), Double.isInfinite(positive));
			Assert.assertTrue(p.name(), Double.isInfinite(negative));
		}
	}

	/**
	 * A non-finite literal below {@link Precision#FP64} carries the single precision suffix on
	 * both operands of its division, as every other literal at that precision does.
	 */
	@Test(timeout = 30000)
	public void nonFiniteLiteralsAreTyped() {
		Assert.assertEquals("(1.0f / 0.0f)", Precision.FP32.stringForDouble(Double.POSITIVE_INFINITY));
		Assert.assertEquals("(-1.0f / 0.0f)", Precision.FP16.stringForDouble(Double.NEGATIVE_INFINITY));
		Assert.assertEquals("(0.0 / 0.0)", Precision.FP64.stringForDouble(Double.NaN));
		Assert.assertEquals("(0.0 / 0.0)", Precision.FP32.rawStringForDouble(Double.NaN));
	}

	/**
	 * A finite value too large for the target precision saturates the same way, rather than
	 * reaching generated source as an infinity the target cannot express.
	 */
	@Test(timeout = 30000)
	public void valuesBeyondTheTargetRangeSaturateWithTheirSign() {
		Assert.assertTrue(parse(Precision.FP32.stringForDouble(-1.0e300)) < 0);
		Assert.assertTrue(parse(Precision.FP32.stringForDouble(1.0e300)) > 0);
		Assert.assertEquals(parse(Precision.FP32.stringForDouble(1.0e300)),
				-parse(Precision.FP32.stringForDouble(-1.0e300)), 0.0);
	}

	/**
	 * NaN has no literal form shared by the target languages, so it is emitted as the
	 * division that yields it, and stays NaN rather than becoming zero.
	 */
	@Test(timeout = 30000)
	public void notANumberStaysNotANumber() {
		for (Precision p : Precision.values()) {
			Assert.assertTrue(p.name(), Double.isNaN(parse(p.stringForDouble(Double.NaN))));
		}
	}
}
