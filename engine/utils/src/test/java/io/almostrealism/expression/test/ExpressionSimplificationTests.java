/*
 * Copyright 2025 Michael Murray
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

package io.almostrealism.expression.test;

import io.almostrealism.code.ExpressionFeatures;
import io.almostrealism.expression.ArithmeticGenerator;
import io.almostrealism.expression.BooleanConstant;
import io.almostrealism.expression.Constant;
import io.almostrealism.expression.Difference;
import io.almostrealism.expression.Expression;
import io.almostrealism.expression.IntegerConstant;
import io.almostrealism.expression.Mask;
import io.almostrealism.expression.Mod;
import io.almostrealism.expression.Product;
import io.almostrealism.expression.Quotient;
import io.almostrealism.expression.Sum;
import io.almostrealism.sequence.DefaultIndex;
import io.almostrealism.kernel.DefaultKernelStructureContext;
import io.almostrealism.sequence.IndexSequence;
import io.almostrealism.sequence.IndexValues;
import io.almostrealism.kernel.KernelIndex;
import io.almostrealism.kernel.NoOpKernelStructureContext;
import io.almostrealism.lang.LanguageOperations;
import io.almostrealism.lang.LanguageOperationsStub;
import io.almostrealism.scope.ArrayVariable;
import org.almostrealism.util.TestDepth;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.IntStream;

/**
 * Tests for expression simplification and kernel index operations.
 */
public class ExpressionSimplificationTests extends TestSuiteBase implements ExpressionFeatures {

	/** Language operations instance for expression rendering. */
	private LanguageOperations lang = new LanguageOperationsStub();

	/**
	 * Tests that boolean constants with different values are not equal.
	 */
	@Test(timeout = 30000)
	public void notEqual() {
		Assert.assertFalse(new BooleanConstant(true).equals(new BooleanConstant(false)));
	}

	/**
	 * Tests mod bounded equality with limit.
	 */
	@Test(timeout = 30000)
	public void modBoundedEquality() {
		assertEquals(5, kernel().withLimit(6).add(3).imod(6).upperBound().orElse(-1));
		assertTrue(kernel().withLimit(6).add(3).imod(6).eq(5).booleanValue().isEmpty());
	}

	/**
	 * Tests mod limit behavior.
	 */
	@Test(timeout = 30000)
	public void modLimit() {
		Assert.assertEquals(25, new IntegerConstant(25).upperBound(null).orElse(-1));
		Assert.assertEquals(100, kernel().withLimit(100).getLimit().orElse(-1));
		Assert.assertEquals(50, kernel().withLimit(100).imod(50).getLimit().orElse(-1));
		Assert.assertEquals(10, kernel().withLimit(100).divide(10).getLimit().orElse(-1));
	}

	/**
	 * Tests kernel index options retrieval.
	 */
	@Test(timeout = 30000)
	public void kernelIndexOptions() {
		Assert.assertEquals(20, kernel().withLimit(20).getIndexOptions(kernel()).orElseThrow().distinctCount());
	}

	/**
	 * Tests mod index options retrieval.
	 */
	@Test(timeout = 30000)
	public void modIndexOptions() {
		KernelIndex k = kernel();
		Expression<?> r = k.imod(20);
		Assert.assertEquals(20, r.getIndexOptions(k).orElseThrow().distinctCount());
		Assert.assertEquals(20, r.divide(5).getIndexOptions(k).orElseThrow().distinctCount());
		Assert.assertEquals(20, r.divide(5).imod(2).getIndexOptions(k).orElseThrow().distinctCount());
		Assert.assertEquals(20, r.divide(5).imod(2).add(r).getIndexOptions(k).orElseThrow().distinctCount());
	}

	/**
	 * Tests divide index options retrieval.
	 */
	@Test(timeout = 30000)
	public void divideIndexOptions1() {
		KernelIndex k = kernel().withLimit(100);
		Expression<?> r = k.divide(20);
		Assert.assertEquals(r.sequence().distinct().length, r.getIndexOptions(k).orElseThrow().distinctCount());
		Assert.assertEquals(5, r.multiply(25).getIndexOptions(k).orElseThrow().distinctCount());
		Assert.assertTrue(r.getIndexOptions(k).orElseThrow().contains(20));
	}

	/**
	 * Tests divide index options with smaller limit.
	 */
	@Test(timeout = 30000)
	public void divideIndexOptions2() {
		KernelIndex k = kernel().withLimit(6);
		Expression<?> r = k.divide(4);

		IndexSequence options = r.getIndexOptions(k).orElseThrow();
		Assert.assertEquals(r.sequence().distinct().length, options.distinctCount());
		Assert.assertTrue(options.contains(4));
	}

	/**
	 * Tests product to int conversion.
	 */
	@Test(timeout = 30000)
	public void productToInt() {
		Expression a = new IntegerConstant(1);
		Expression b = new IntegerConstant(2);
		Expression c = new IntegerConstant(3);
		Expression out = a.add(b).multiply(c).toInt();

		log(String.valueOf(out.getSimpleExpression(lang)));
	}

	/**
	 * Tests divide operation on expressions.
	 */
	@Test(timeout = 30000)
	public void divide() {
		String e = e(1).divide(e(2)).getSimpleExpression(lang);
		log(String.valueOf(e));
		Assert.assertTrue(e.length() < 12);
	}

	/**
	 * Tests constant sum simplification.
	 */
	@Test(timeout = 30000)
	public void constantSum() {
		// 1 + (- ((2.0 - 0) / 4.0))
		Expression<?> out = e(1).add(e(2.0).subtract(e(0)).divide(e(4.0)).minus());
		log(String.valueOf(out.getExpression(lang)));

		out = out.simplify(new NoOpKernelStructureContext());
		Assert.assertEquals("0.5", out.getExpression(lang));
	}

	/**
	 * Tests cast sum divide operation 1.
	 */
	@Test(timeout = 30000)
	public void castSumDivide1() {
		Expression d = e(1).divide(e(2));
		Expression out = e(25).add(d).toInt();

		log(String.valueOf(out.getSimpleExpression(lang)));
		Assert.assertEquals("25", out.getSimpleExpression(lang));
	}

	/**
	 * Tests cast sum divide operation 2.
	 */
	@Test(timeout = 30000)
	public void castSumDivide2() {
		Expression d = e(1).divide(e(2));
		Expression c = e(3).add(e(4).multiply(e(5)));
		Expression b = c.add(e(2));
		Expression out = b.add(d).toInt();

		log(String.valueOf(out.getSimpleExpression(lang)));
		Assert.assertEquals("25", out.getSimpleExpression(lang));
	}

	/**
	 * Tests mod cast sum combined operations.
	 */
	@Test(timeout = 30000)
	public void modCastSum() {
		Expression d = e(1).divide(e(2)).add(e(2).multiply(e(4)));
		Expression c = e(3).add(e(4).multiply(e(5)));
		Expression b = c.add(e(2));
		Expression a = d.multiply(e(4));
		Expression out = b.add(a).toInt();
		out = Mod.of(out, e(5), false);

		String simple = out.getSimpleExpression(lang);
		log(simple);
	}

	/**
	 * Tests cast floor divide operation.
	 */
	@Test(timeout = 30000)
	public void castFloorDivide() {
		Expression exp = e(0.0).divide(e(4.0)).floor()
				.multiply(e(4)).add(e(0.0).toInt()
						.mod(e(4), false)).toInt();
		log(String.valueOf(exp.getExpression(lang)));
		Assert.assertEquals("0", exp.getSimpleExpression(lang));
	}

	/**
	 * Tests kernel product mod 1 operation.
	 */
	@Test(timeout = 30000)
	public void kernelProductMod1() {
		Expression<?> e =
				kernel().multiply(64800)
				.add(kernel().imod(64800))
				.imod(64800L * 64800L);
		String simple = e.getSimplified().getExpression(lang);
		log(simple);
		// Assert.assertEquals("kernel0 % " + 64800L * 64800L, simple);
		Assert.assertEquals("(kernel0 % 64800) * 64801", simple);
	}

	/**
	 * Tests kernel quotient operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelQuotient1() {
		Expression e = kernel().withLimit(10).divide(10);
		e = e.getSimplified();

		log(e.getExpression(lang));
		Assert.assertEquals("0", e.getExpression(lang));
	}

	/**
	 * Tests kernel quotient operation 2.
	 */
	@Test(timeout = 30000)
	public void kernelQuotient2() {
		Expression e = kernel().withLimit(100).divide(10).divide(10);
		e = e.getSimplified();

		log(e.getExpression(lang));
		Assert.assertEquals("0", e.getExpression(lang));
	}

	/**
	 * Tests kernel sum quotient operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelSumQuotient1() {
		int n = 4;

		Expression<?> e =
				kernel().multiply(n)
						.add(kernel().imod(n))
						.divide(n * n);
		String simple = e.getSimplified().getExpression(lang);
		log(simple);
		Assert.assertEquals("kernel0 / " + n, simple);
	}

	/**
	 * Tests kernel sum quotient operation 2.
	 */
	@Test(timeout = 30000)
	public void kernelSumQuotient2() {
		Expression e = kernel().divide(5).multiply(5).add(1).divide(5);
		log(e.getExpression(lang));
		Assert.assertEquals("kernel0 / 5", e.getExpression(lang));
	}

	/**
	 * Tests kernel sum quotient operation 3.
	 */
	@Test(timeout = 30000)
	public void kernelSumQuotient3() {
		// (((kernel0 + ((kernel0 / 12) * -12)) / 3) + 3) * 10
		KernelIndex idx = kernel().withLimit(24);
		Expression e = idx.add(idx.divide(12).multiply(-12)).divide(3);
		e = e.getSimplified();
		log(e.getExpression(lang));
		Assert.assertFalse(e instanceof Constant);
		// Assert.assertEquals("(kernel0 + ((kernel0 / 12) * -12)) / 3", e.getExpression(lang));
	}

	/**
	 * Tests kernel mod quotient operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelModQuotient1() {
		KernelIndex kernel = kernel().withLimit(2100);

		// (((((kernel0 / 210) * 10) % 100) / 10) * 10) + 7
		Expression e = kernel
				.divide(210).multiply(10)
				.imod(100).divide(10)
				.multiply(10).add(7);
		Assert.assertEquals("((kernel0 / 210) * 10) + 7", e.getSimpleExpression(lang));
	}

	/**
	 * Tests kernel mod quotient operation 2.
	 */
	@Test(timeout = 30000)
	public void kernelModQuotient2() {
		// (kernel0 % 9) / 3
		Expression e = kernel().imod(9).divide(3);
		log(e.getExpression(lang));

		e = e.getSimplified(new DefaultKernelStructureContext(9));
		log(e.getExpression(lang));

		Assert.assertEquals("kernel0 / 3", e.getExpression(lang));
	}

	/**
	 * Tests kernel mod product operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelModProduct1() {
		Expression kernel0 = new KernelIndex();
		Expression result = kernel0.multiply(e(4)).imod(e(8)).imod(e(4));
		log(Arrays.toString(result.sequence(new KernelIndex(), 4).toArray()));
		Assert.assertTrue(result.isValue(new IndexValues(0)));

		String simple = new DefaultKernelStructureContext(64).simplify(result).getExpression(lang);
		log(simple);
		Assert.assertEquals("0", simple);
	}

	/**
	 * Tests kernel mod product operation 2.
	 */
	@Test(timeout = 30000)
	public void kernelModProduct2() {
		Expression e = kernel().imod(16).multiply(17).divide(16);
		e = e.getSimplified();
		log(e.getExpression(lang));
		Assert.assertEquals("kernel0 % 16", e.getExpression(lang));
	}

	/**
	 * Tests kernel mod product operation 3.
	 */
	@Test(timeout = 30000)
	public void kernelModProduct3() {
		// (((kernel0 * 64) + _52_i) % 64) * 72

		KernelIndex kernel = kernel().withLimit(288);
		DefaultIndex child = new DefaultIndex("_52_i", 64);
		Expression e = kernel.multiply(64).add(child).imod(64).multiply(72);

		log(e.getExpression(lang));
		Assert.assertFalse(e.isPossiblyNegative());
	}

	/**
	 * Tests kernel mod product operation 4.
	 */
	@Test(timeout = 30000)
	public void kernelModProduct4() {
		int n = 64;
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(256 * n + 1);
		KernelIndex kernel = kernel(ctx);
		Expression e = kernel.imod(256).add(985*n)
				.divide(18 * n);
		log(e.getExpression(lang));

		Assert.assertEquals("54", e.getExpression(lang));
	}

	/**
	 * Tests kernel mod product operation 5.
	 */
	@Test(timeout = 30000)
	public void kernelModProduct5() {
		int n = 64;
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(256 * n + 1);
		KernelIndex kernel = kernel(ctx);
		Expression e = kernel.imod(256).add(985*n)
				.imod(324 * n)
				.divide(18 * n);
		log(e.getExpression(lang));

		Assert.assertEquals("0", e.getExpression(lang));
	}

	/**
	 * Tests kernel mod sum operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelModSum1() {
		int m = 257;
		int n = 128;
		int k = 64;
		int d1 = m * n;
		int d2 = m * k;
		int d3 = m * n * 4;

//		((((kernel0 % d1) / n) * k) + ((kernel0 / d1) * d2) + (kernel0 % n)) / d3;
		KernelIndex kernel = kernel().withLimit(d3 * 2);
		Expression<?> e = kernel.imod(d1).divide(n).multiply(k)
				.add(kernel.divide(d1).multiply(d2))
				.add(kernel.imod(n)).divide(d3);
		log(e);
		// TODO  This can potentially be simplified to an expression of the form a >= x > b
	}

	/**
	 * Tests mod sum sequence operation 1.
	 */
	@Test(timeout = 30000)
	public void modSumSeq1() {
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.multiply(2).add(idx.imod(2));
		log(String.valueOf(e.getExpression(lang)));
		compareSimplifiedSequence(e);
	}

	/**
	 * Tests mod sum sequence operation 2.
	 */
	@Test(timeout = 30000)
	public void modSumSeq2() {
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.multiply(2).add(idx).imod(4);
		log(String.valueOf(e.getExpression(lang)));
		compareSimplifiedSequence(e);
	}

	/**
	 * Tests mod sum sequence operation 3.
	 */
	@Test(timeout = 30000)
	public void modSumSeq3() {
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.add(idx.imod(2)).imod(4);
		log(String.valueOf(e.getExpression(lang)));
		compareSimplifiedSequence(e);
	}

	/**
	 * Tests mod sum sequence operation 5.
	 */
	@Test(timeout = 30000)
	public void modSumSeq5() {
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.multiply(2).add(idx.imod(2)).imod(4);
		log(String.valueOf(e.getExpression(lang)));
		compareSimplifiedSequence(e);
	}

	/**
	 * Tests mod sum sequence operation 6.
	 */
	@Test(timeout = 30000)
	public void modSumSeq6() {
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.multiply(2).add(idx.imod(2)).imod(4).divide(2);
		log(String.valueOf(e.getExpression(lang)));
		compareSimplifiedSequence(e);
	}

	/**
	 * Tests mod sum sequence operation 7.
	 */
	@Test(timeout = 30000)
	public void modSumSeq7() {
		// (((((ind0 * 2) + (ind0 % 2)) % 4) / 2) % 2)
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.multiply(2).add(idx.imod(2)).imod(4).divide(2).imod(2);
		log(String.valueOf(e.getExpression(lang)));
		compareSimplifiedSequence(e);
	}

	/**
	 * Tests mod sum sequence operation 8.
	 */
	@Test(timeout = 30000)
	public void modSumSeq8() {
		// (((((ind0 * 4) + (ind0 % 4)) % 4)
		DefaultIndex idx = new DefaultIndex("ind0", 16);
		Expression<?> e = idx.multiply(4).add(idx.imod(4)).imod(4);
		log(String.valueOf(e.getExpression(lang)));
		compareSimplifiedSequence(e);

		Assert.assertEquals("ind0 % 4", e.getSimpleExpression(lang));
	}

	/**
	 * Tests mod sum sequence operation 9.
	 */
	@Test(timeout = 30000)
	public void modSumSeq9() {
		// ((ind0 % 1024) + 1024) % 256
		DefaultIndex idx = new DefaultIndex("ind0", 2048);
		Expression<?> e = idx.imod(1024).add(1024).imod(256);
		e.simplify();

		log(e.getExpression(lang));
		compareSimplifiedSequence(e);

		Assert.assertEquals("ind0 % 256", e.getSimpleExpression(lang));
	}

	/**
	 * Tests that a modulus of a modulus, where the inner divisor is a multiple of the outer
	 * one, is simplified by the same rules as a modulus taken directly: the multiple of the
	 * outer divisor is dropped from the index, and a remainder already below the divisor
	 * needs no modulus at all.
	 */
	@Test(timeout = 30000)
	public void nestedModulusSimplifiesAsDirectModulus() {
		KernelIndex kernel = kernel().withLimit(142737408);
		DefaultIndex idx = new DefaultIndex("ind0", 288);
		Expression<?> position = kernel.multiply(288).add(idx);
		Expression<?> inner = position.imod(5308416);

		Assert.assertTrue(inner instanceof Mod);
		Assert.assertEquals("ind0", inner.imod(288).getExpression(lang));
		Assert.assertEquals("ind0 % 32", inner.imod(32).getExpression(lang));
	}

	/**
	 * Tests mod sum operation 1.
	 */
	@Test(timeout = 30000)
	public void modSum1() {
		// (((((ind0 * 2) + (ind0 % 2)) % 4) / 2) % 2)
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.multiply(2).add(idx.imod(2)).imod(4).divide(2).imod(2);
		log(String.valueOf(e.getExpression(lang)));

		IndexSequence seq = e.sequence(idx, 4, 4);
		log(Arrays.toString(seq.intValues().toArray()));

		e = e.getSimplified();
		log(String.valueOf(e.getExpression(lang)));

		seq = e.sequence(idx, 4, 4);
		log(Arrays.toString(seq.intValues().limit(4).toArray()));
	}

	/**
	 * Tests equals operation 1.
	 */
	@Test(timeout = 30000)
	public void equals1() {
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.imod(4).eq(idx.imod(8));
		log(String.valueOf(e.getExpression(lang)));

		Expression se = new DefaultKernelStructureContext().getSeriesProvider().getSeries(e);
		log(String.valueOf(se.getExpression(lang)));
		Assert.assertEquals("true", se.getExpression(lang));

		e = e.getSimplified();
		log(String.valueOf(e.getExpression(lang)));
		Assert.assertEquals("true", e.getExpression(lang));
	}

	/**
	 * Tests equals operation 2.
	 */
	@Test(timeout = 30000)
	public void equals2() {
		// (((((ind0 * 2) + (ind0 % 2)) % 4) / 2) % 2) == (((ind0 * 2) + (ind0 % 2)) % 2)
		DefaultIndex idx = new DefaultIndex("ind0", 4);
		Expression<?> e = idx.multiply(2).add(idx.imod(2)).imod(4).divide(2).imod(2)
							.eq(idx.multiply(2).add(idx.imod(2)).imod(2));
		log(String.valueOf(e.getExpression(lang)));

		IndexSequence seq = e.sequence(idx, 4, 4);
		log(Arrays.toString(seq.toArray()));
		Assert.assertEquals("1", seq.getExpression(idx).getExpression(lang));

		e = e.getSimplified(new DefaultKernelStructureContext());
		log(String.valueOf(e.getExpression(lang)));

		seq = e.sequence(idx, 4, 4);
		log(Arrays.toString(seq.toArray()));
		Assert.assertEquals("1", seq.getExpression(idx).getExpression(lang));

		Assert.assertEquals("true", e.getExpression(lang));
	}

	/**
	 * Tests sequence max value operation 1.
	 */
	@Test(timeout = 30000)
	public void sequenceMax1() {
		Expression e = kernel().withLimit(3).multiply(Integer.MAX_VALUE);
		IndexSequence seq = e.sequence();
		log(Arrays.toString(seq.longStream().toArray()));
		Assert.assertEquals(2L * Integer.MAX_VALUE, seq.longStream().toArray()[2]);
	}

	/**
	 * Tests sequence max value operation 2.
	 */
	@Test(timeout = 30000)
	public void sequenceMax2() {
		Expression e = kernel().withLimit(3).multiply(Integer.MAX_VALUE);
		IndexSequence seq = e.sequence();
		log(Arrays.toString(seq.longStream().toArray()));
		Assert.assertEquals(2L * Integer.MAX_VALUE, seq.longStream().toArray()[2]);
	}

	/**
	 * Tests sequence max value operation 3.
	 */
	@Test(timeout = 30000)
	public void sequenceMax3() {
		int n = 1600;


		Expression e = kernel().withLimit(n*n).multiply(n).add(kernel().imod(n));
		long o = e.value(new IndexValues().put(kernel(), 1342178)).longValue();
		log(String.valueOf(o));
		Assert.assertTrue(o > 0);

		IndexSequence seq = e.sequence();

		OptionalLong negative = e.sequence().longStream().filter(l -> l < 0).findAny();
		if (negative.isPresent()) {
			warn("unexpected value -> " + negative.getAsLong());
			Number v[] = seq.toArray();
			int index = IntStream.range(0, v.length).filter(i -> v[i].longValue() < 0).findFirst().orElse(-1);
			Assert.fail("negative value at index " + index);
		}
	}

	/**
	 * Tests sequence max value operation 4.
	 */
	@Test(timeout = 30000)
	public void sequenceMax4() {
		int n = 1400;

		Expression e = kernel().withLimit(n*n).multiply(n).add(kernel().imod(n)).imod(n*n);
		long o = e.value(new IndexValues().put(kernel(), 1342178)).longValue();
		log(String.valueOf(o));
		Assert.assertTrue(o > 0);

		IndexSequence seq = e.sequence();

		OptionalLong negative = seq.longStream().filter(l -> l < 0).findAny();
		if (negative.isPresent()) {
			warn("unexpected value -> " + negative.getAsLong());
			Number v[] = seq.toArray();
			int index = IntStream.range(0, v.length).filter(i -> v[i].longValue() < 0).findFirst().orElse(-1);
			Assert.fail("negative value at index " + index);
		}
	}

	/**
	 * Tests sum product quotient operation 1.
	 */
	@Test(timeout = 30000)
	public void sumProductQuotient1() {
		// (
		// 		((v92[0] + (- ((v92[0] + v92[1]) / 2.0))) * (v92[0] + (- ((v92[0] + v92[1]) / 2.0)))) +
		// 		((v92[1] + (- ((v92[0] + v92[1]) / 2.0))) * (v92[1] + (- ((v92[0] + v92[1]) / 2.0))))
		// ) / 2.0
		ArrayVariable v92 = new ArrayVariable(Double.class, "v92", e(4));
		Expression ref0 = v92.valueAt(0);
		Expression ref1 = v92.valueAt(1);
		Expression e = ref0.add(ref0.add(ref1).divide(2.0).minus()).multiply(ref0.add(ref0.add(ref1).divide(2.0).minus()))
				.add(ref1.add(ref0.add(ref1).divide(2.0).minus()).multiply(ref1.add(ref0.add(ref1).divide(2.0).minus())))
				.divide(2.0);
		log(String.valueOf(e.getExpression(lang)));
		log(String.valueOf(e.getSimplified().getExpression(lang)));
	}

	/**
	 * {@link Expression#simplifyAbove(int)} returns the expression itself when its node
	 * count is at or below the threshold, and the result of {@link Expression#simplify()}
	 * once the node count exceeds it.
	 */
	@Test(timeout = 30000)
	public void simplifyAboveThreshold() {
		ArrayVariable v = new ArrayVariable(Double.class, "v", e(4));
		Expression ref0 = v.valueAt(0);
		Expression ref1 = v.valueAt(1);
		Expression<?> e = ref0.add(ref0.add(ref1).divide(2.0).minus())
				.multiply(ref1.add(ref0.add(ref1).divide(2.0).minus()));
		int nodes = e.countNodes();
		Assert.assertTrue("expression too small to exercise the threshold: " + nodes, nodes > 2);

		Assert.assertSame(e, e.simplifyAbove(nodes));
		Assert.assertSame(e, e.simplifyAbove(Integer.MAX_VALUE));

		String simplified = e.simplify().getExpression(lang);
		Assert.assertEquals(simplified, e.simplifyAbove(nodes - 1).getExpression(lang));
		Assert.assertEquals(simplified, e.simplifyAbove(0).getExpression(lang));
		Assert.assertEquals(simplified, e.simplifyAbove(-1).getExpression(lang));
	}

	/**
	 * Tests kernel multi sum operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelMultiSum1() {
		Expression kernel = kernel().withLimit(2100);

		// kernel0 + ((kernel0 / 210) * -210) + ((kernel0 / 210) * 210)
		Expression e = Sum.of(kernel,
				kernel.divide(210).multiply(-210),
				kernel.divide(210).multiply(210));
		Assert.assertEquals("kernel0", e.getExpression(lang));
	}

	/**
	 * Tests kernel conditional operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelConditional1() {
		// ((0 == (kernel0 / 3)) ? 1 : 0)
		Expression e = e(0).eq(kernel().divide(3)).conditional(e(1), e(0));
		log(String.valueOf(e.getExpression(lang)));
		log(Arrays.toString(e.sequence(9).toArray()));

		log(String.valueOf(new DefaultKernelStructureContext(9).getSeriesProvider().getSeries(e).getExpression(lang)));
	}

	/**
	 * Tests kernel sum mod operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod1() {
		// (((((kernel0 % 3) * 3) + (kernel0 / 3) + ((kernel0 / 9) * 9)) / 3) % 3)
		Expression e = kernel().imod(3).multiply(3).add(kernel().divide(3)).add(kernel().divide(9).multiply(9)).divide(3).imod(3);
		log(String.valueOf(e.getExpression(lang)));
		log(Arrays.toString(e.sequence(9).toArray()));

		e = new DefaultKernelStructureContext(9).getSeriesProvider().getSeries(e);
		log(String.valueOf(e.getExpression(lang)));
		Assert.assertEquals("kernel0 % 3", e.getSimpleExpression(lang));
	}

	/**
	 * Tests kernel sum mod operation 2.
	 */
	@Test(timeout = 30000)
	@TestDepth(1)
	public void kernelSumMod2() {
//		int n = 4;
		int n = 1400;

		// (((kernel0 * n) + (kernel0 % n)) % n^2) / n
		Expression e = kernel().withLimit(n*n).multiply(n).add(kernel().imod(n)).imod(n * n).divide(n);
		compareSimplifiedSequence(e);

		log(e.getExpression(lang));
	}

	/**
	 * Tests kernel sum mod operation 3.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod3() {
		int n = 1300;

		// ((kernel0 * 1300) + (kernel0 % 1300)) % 1300
		Expression e = kernel().withLimit(n*n).multiply(n).add(kernel().withLimit(n*n).imod(n)).imod(n);
		log(e.getExpression(lang));

		Assert.assertTrue(e.value(new IndexValues().put(kernel(), 1651910)).doubleValue() > 0);
		compareSimplifiedSequence(e);
	}

	/**
	 * Tests kernel sum mod operation 4.
	 */
	@Test(timeout = 30000)
	@TestDepth(1)
	public void kernelSumMod4() {
		int n = 1300;

		Expression idx = kernel().withLimit(n*n);

		// (((((kernel0 * n) + (kernel0 % n)) / n^2) * n) + (((kernel0 * n) + (kernel0 % n)) % n)) % n^2
		Expression e = idx.multiply(n).add(idx.imod(n)).divide(n * n).multiply(n)
				.add(idx.multiply(n).add(idx.imod(n)).imod(n)).imod(n * n);
		log(e.getExpression(lang));
		compareSimplifiedSequence(e);
	}

	/**
	 * Tests kernel sum mod operation 5.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod5() {
		// (((((kernel0 * 64) + _52_i) / 64) * 4608) +
		// ((((kernel0 * 64) + _52_i) % 64) * 72)) % 4608
		KernelIndex kernel = kernel().withLimit(288);
		DefaultIndex child = new DefaultIndex("_52_i", 64);

		Expression e = kernel.multiply(64).add(child).divide(64).multiply(4608)
				.add(kernel.multiply(64).add(child).imod(64).multiply(72)).imod(4608);

		log(e.getExpression(lang));
		Assert.assertFalse(e.isPossiblyNegative());
	}

	/**
	 * Tests kernel sum mod operation 6.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod6() {
		//((((((kernel0 * 64) + _52_i) / 64) * 4608) +
		// ((((((kernel0 * 64) + _52_i) / 64) * 4608) +
		// ((((kernel0 * 64) + _52_i) % 64) * 72)) % 4608)) % 4608) * 4609

		KernelIndex kernel = kernel().withLimit(288);
		DefaultIndex child = new DefaultIndex("_52_i", 64);
		Expression e = kernel.multiply(64).add(child).divide(64).multiply(4608)
				.add(kernel.multiply(64).add(child).divide(64).multiply(4608)
						.add(kernel.multiply(64).add(child).imod(64)
								.multiply(72)).imod(4608)).imod(4608).multiply(4609);

		log(e.getExpression(lang));
		Assert.assertFalse(e.isPossiblyNegative());
	}

	/**
	 * Tests kernel sum mod operation 7.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod7() {
		KernelIndex kernel = kernel().withLimit(441000);

		// ((((kernel0 % 2100) * 2100) % 4410000) / 2100) * -2100
		Expression e =
				kernel.imod(2100).multiply(2100)
						.imod(4410000).divide(2100)
						.multiply(-2100);

		Assert.assertEquals("(kernel0 % 2100) * -2100", e.getSimpleExpression(lang));
	}

	/**
	 * Tests kernel sum mod options operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelSumModOptions1() {
		// ((kernel0 / 4) * 2) + (kernel0 % 2)
		KernelIndex kernel = kernel().withLimit(8);
		Expression<?> e = kernel.divide(4).multiply(2)
								.add(kernel.imod(2));
		log(e.getExpression(lang));

		Optional<IndexSequence> options = e.getIndexOptions(kernel);

		// Ideally it would identify 5, but if it cannot
		// - it should at least be explicitly uncertain
		Assert.assertTrue(options.isEmpty() || options.get().contains(5));
	}

	/**
	 * Tests kernel sum mod options operation 2.
	 */
	@Test(timeout = 30000)
	public void kernelSumModOptions2() {
		// ((((kernel0 % 4) / 2) * 4) + ((kernel0 / 4) * 2) + (kernel0 % 2))
		KernelIndex kernel = kernel().withLimit(8);
		Expression<?> e = kernel.imod(4).divide(2).multiply(4)
				.add(kernel.divide(4).multiply(2))
				.add(kernel.imod(2));
		log(e.getExpression(lang));

		Optional<IndexSequence> options = e.getIndexOptions(kernel);

		// Ideally it would identify 7, but if it cannot
		// - it should at least be explicitly uncertain
		Assert.assertTrue(options.isEmpty() || options.get().contains(7));
	}

	/**
	 * Tests sum product quotient operation 2.
	 */
	@Test(timeout = 30000)
	public void sumProductQuotient2() {
		// kernel0 + ((kernel0 / 256) * -256)
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(82944);
		KernelIndex kernel = kernel(ctx);
		Expression<?> e = kernel.add(kernel.divide(256).multiply(-256));
		log(e.getExpression(lang));

		Assert.assertEquals("kernel0 % 256", e.getExpression(lang));
	}

	/**
	 * Tests sum product quotient operation 3.
	 */
	@Test(timeout = 30000)
	public void sumProductQuotient3() {
		// (kernel0 + ((kernel0 / 256) * -256)) / 256
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(82944);
		KernelIndex kernel = kernel(ctx);
		Expression<?> e = kernel.add(kernel.divide(256).multiply(-256)).divide(256);
		log(e.getExpression(lang));

		Assert.assertEquals("0", e.getExpression(lang));
	}

	/**
	 * Tests kernel multi sum operation 2.
	 */
	@Test(timeout = 30000)
	public void kernelMultiSum2() {
		// ((kernel0 / 256) * 400) + (((kernel0 + ((kernel0 / 256) * -256)) / 256) * 400)
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(82944);
		KernelIndex kernel = kernel(ctx);
		Expression<?> e = kernel.divide(256).multiply(400)
				.add(kernel.add(kernel.divide(256).multiply(-256))
						.divide(256).multiply(400));
		log(e.getExpression(lang));

		Assert.assertEquals("(kernel0 / 256) * 400", e.getExpression(lang));
	}

	/**
	 * Tests kernel sum mod operation 8.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod8() {
		// (((kernel0 / 256) * 400) + (((kernel0 + ((kernel0 / 256) * -256)) / 256) * 400)) % 129600
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(82944);
		KernelIndex kernel = kernel(ctx);
		Expression<?> e = kernel.divide(256).multiply(400)
				.add(kernel.add(kernel.divide(256).multiply(-256))
						.divide(256).multiply(400)).imod(129600);
		log(e.getExpression(lang));

		Assert.assertEquals("(kernel0 / 256) * 400", e.getExpression(lang));
	}

	/**
	 * Tests kernel sum mod operation 9.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod9() {
		// (((kernel0 % 1024) / 256) * 256) + (((kernel0 % 256) / 16) * 16)
		int n = 2;
		int m = 2;
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(4624 * m * n);
		KernelIndex kernel = kernel(ctx);
		Expression<?> e = kernel.imod(4 * m * n).divide(m * n).multiply(m * n)
				.add(kernel.imod(m * n).divide(n).multiply(n));
		log(e.getExpression(lang));

		if (!Quotient.enableArithmeticGenerator) {
			e = ctx.getSeriesProvider().getSeries(e);
			log(e.getExpression(lang));
		}

		Assert.assertEquals("((kernel0 % " + (4 * m * n) + ") / " + n + ") * " + n, e.getExpression(lang));
	}

	/**
	 * A product built by repeatedly multiplying the previous product is one product of all
	 * the factors, not a product nested once per multiplication, so the generated code has no
	 * bracket per multiplication and stays within the nesting limit native compilers impose.
	 */
	@Test(timeout = 30000)
	public void repeatedMultiplicationIsOneProduct() {
		Expression<?> x = new DefaultIndex("x", 1000);
		Expression<?> e = x;

		for (int i = 0; i < 500; i++) {
			e = e.multiply(x);
		}

		Assert.assertTrue(e instanceof Product);
		Assert.assertEquals(501, e.getChildren().size());
		Assert.assertTrue(e.getChildren().stream().noneMatch(c -> c instanceof Product));
		Assert.assertEquals(-1, e.getExpression(lang).indexOf('('));
	}

	/**
	 * A product is merged into the product it is a factor of wherever it appears among the
	 * factors, and the constants of the two are folded into one.
	 */
	@Test(timeout = 30000)
	public void nestedProductIsMergedAndItsConstantsFolded() {
		DefaultIndex a = new DefaultIndex("a", 10);
		DefaultIndex b = new DefaultIndex("b", 10);
		DefaultIndex c = new DefaultIndex("c", 10);

		Expression<?> rightNested = Product.of(a, Product.of(b, c));
		Assert.assertEquals(3, rightNested.getChildren().size());
		Assert.assertEquals("a * b * c", rightNested.getExpression(lang));

		Expression<?> constants = Product.of(Product.of(a, e(2)), b, e(3));
		Assert.assertEquals("a * b * 6", constants.getExpression(lang));
	}

	/**
	 * A sum built by adding to a previous sum is one sum of all the terms.
	 */
	@Test(timeout = 30000)
	public void nestedSumIsMerged() {
		Expression<?> a = new DefaultIndex("a", 10);
		Expression<?> b = new DefaultIndex("b", 10);
		Expression<?> c = new DefaultIndex("c", 10);

		Expression<?> sum = a.add(b).add(c);
		Assert.assertEquals(3, sum.getChildren().size());
		Assert.assertEquals("a + b + c", sum.getExpression(lang));

		Expression<?> rightNested = Sum.of(a, Sum.of(b, c));
		Assert.assertEquals(3, rightNested.getChildren().size());
	}

	/**
	 * An integer product that is a factor of a floating-point product is not merged into it.
	 * The integer product wraps on overflow before its result is widened; merged, its factors
	 * could be multiplied by the floating-point factor first and would not wrap, which is a
	 * different value. The nested product therefore stays an operand of its own, and keeps
	 * the brackets that say so.
	 */
	@Test(timeout = 30000)
	public void integerProductIsNotMergedIntoFloatingPointProduct() {
		DefaultIndex a = new DefaultIndex("a", 100000);
		DefaultIndex b = new DefaultIndex("b", 100000);

		Expression<?> product = Product.of(Product.of(a, b), e(0.5));
		Assert.assertEquals(2, product.getChildren().size());
		Assert.assertTrue(product.getChildren().stream().anyMatch(c -> c instanceof Product));
		Assert.assertTrue(product.getExpression(lang).contains("(a * b)"));
	}

	/**
	 * An integer product that is a factor of a wider integer product is not merged into it.
	 * The narrower product wraps on overflow at its own width before its result is widened to
	 * join the wider factor; merged, its factors could be combined with the wider factor first
	 * and would not wrap, which is a different value. The nested product therefore stays an
	 * operand of its own.
	 */
	@Test(timeout = 30000)
	public void integerProductIsNotMergedIntoWiderIntegerProduct() {
		DefaultIndex a = new DefaultIndex("a", 100000);
		DefaultIndex b = new DefaultIndex("b", 100000);

		Expression<?> product = Product.of(Product.of(a, b), e(3000000000L));
		Assert.assertEquals(2, product.getChildren().size());
		Assert.assertTrue(product.getChildren().stream().anyMatch(c -> c instanceof Product));
		Assert.assertTrue(product.getExpression(lang).contains("(a * b)"));
	}

	/**
	 * An integer product whose constants, folded across levels, would no longer fit in an
	 * {@code int} is not merged. Folded, the constant would be a {@code long} and the whole
	 * product would become a {@code long} product that does not wrap, where the nested
	 * {@code int} products wrap at every level.
	 */
	@Test(timeout = 30000)
	public void integerProductIsNotMergedWhenFoldedConstantWouldWiden() {
		DefaultIndex a = new DefaultIndex("a", 100000);

		Expression<?> inner = Product.of(a, e(50000));
		Expression<?> product = Product.of(inner, e(50000));
		Assert.assertEquals(Integer.class, product.getType());
		Assert.assertEquals(2, product.getChildren().size());
		Assert.assertTrue(product.getChildren().contains(inner));
		Assert.assertTrue(product.getExpression(lang).contains("(a * 50000)"));
	}

	/**
	 * An integer sum whose constants, folded across levels, would no longer fit in an
	 * {@code int} is not merged, for the same reason as a product. Three terms are used
	 * because a two-term sum with a constant is flattened earlier, by the repeated-sum rule.
	 */
	@Test(timeout = 30000)
	public void integerSumIsNotMergedWhenFoldedConstantWouldWiden() {
		DefaultIndex a = new DefaultIndex("a", 100000);
		DefaultIndex b = new DefaultIndex("b", 100000);

		Expression<?> inner = Sum.of(a, e(1500000000));
		Expression<?> sum = Sum.of(inner, b, e(1500000000));
		Assert.assertEquals(Integer.class, sum.getType());
		Assert.assertEquals(3, sum.getChildren().size());
		Assert.assertTrue(sum.getChildren().contains(inner));

		Expression<?> kept = Sum.of(Sum.of(a, e(1000000000)), b, e(1000000000));
		Assert.assertEquals(Integer.class, kept.getType());
		Assert.assertEquals(3, kept.getChildren().size());
		Assert.assertTrue(kept.getChildren().stream().noneMatch(c -> c instanceof Sum));
	}

	/**
	 * Integer products whose folded constant still fits in an {@code int} are merged, and
	 * {@code long} products are merged even when their folded constant wraps, since wrapping
	 * at one width is the same at every level.
	 */
	@Test(timeout = 30000)
	public void integerProductIsMergedWhenWidthIsKept() {
		DefaultIndex a = new DefaultIndex("a", 100000);

		Expression<?> product = Product.of(Product.of(a, e(40000)), e(50000));
		Assert.assertEquals(Integer.class, product.getType());
		Assert.assertEquals("a * 2000000000", product.getExpression(lang));

		Expression<?> wide = Product.of(Product.of(a, e(3000000000L)), e(3000000000L));
		Assert.assertEquals(Long.class, wide.getType());
		Assert.assertEquals(2, wide.getChildren().size());
		Assert.assertTrue(wide.getChildren().stream().noneMatch(c -> c instanceof Product));
		Assert.assertEquals(OptionalLong.of(3000000000L * 3000000000L),
				wide.getChildren().stream().filter(c -> c.longValue().isPresent())
						.findFirst().orElseThrow().longValue());
	}

	/**
	 * Subtraction and division are not associative, so a difference of a difference and a
	 * quotient of a quotient are not merged and keep their brackets on either side.
	 */
	@Test(timeout = 30000)
	public void nonAssociativeOperationsAreNotMerged() {
		DefaultIndex a = new DefaultIndex("a", 10);
		DefaultIndex b = new DefaultIndex("b", 10);
		DefaultIndex c = new DefaultIndex("c", 10);

		Assert.assertEquals("(a - b) - c",
				new Difference<>(new Difference<>(a, b), c).getExpression(lang));
		Assert.assertEquals("a - (b - c)",
				new Difference<>(a, new Difference<>(b, c)).getExpression(lang));
		Assert.assertEquals("a / (b / c)",
				Quotient.of(a, Quotient.of(b, c)).getExpression(lang));
		Assert.assertEquals("(a - b) + c",
				Sum.of(new Difference<>(a, b), c).getExpression(lang));
	}

	/**
	 * Tests kernel sum mod operation 10.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod10() {
		// (((kernel0 % 1024) / 256) * 256) + (((kernel0 % 256) / 16) * 16) + -17408
		KernelIndex kernel = kernel();
		Expression<?> e = Sum.of(
						kernel.imod(1024).divide(256).multiply(256),
						kernel.imod(256).divide(16).multiply(16),
						e(-17408));
		log(e.getExpression(lang));
		Assert.assertEquals("(((kernel0 % 1024) / 16) * 16) + -17408", e.getExpression(lang));
	}

	/**
	 * Tests kernel sum mod operation 11.
	 */
	@Test(timeout = 30000)
	public void kernelSumMod11() {
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(1183744);
		KernelIndex kernel = kernel(ctx);
		Expression<?> e = kernel.divide(1024)
				.add(kernel.divide(295936).multiply(-289))
				.add(kernel.imod(295936).divide(1024).multiply(1).divide(17).multiply(-17));

		log(e.getExpression(lang));

		e = ctx.getSeriesProvider().getSeries(e);
		String result = e.getExpression(lang);
		log(result);

		// Either result is acceptable (see ArithmeticGenerator)
		if (!"((kernel0 % 17408) / 1024) * 1".equals(result)) {
			Assert.assertEquals("(kernel0 % 17408) / 1024", e.getExpression(lang));
		}
	}

	/**
	 * Tests kernel conditional sum operation 1.
	 */
	@Test(timeout = 30000)
	public void kernelConditionalSum1() {
//		int a = ((0 == (kernel0 / 3)) ? 1 : 0);
//		int b = ((1 == (kernel0 / 3)) ? 1 : 0);
//		int c = ((2 == (kernel0 / 3)) ? 1 : 0);
//		double r = (((a + b + c) * 3.0) / 9.0);
		Expression e = e(0).eq(kernel().divide(3)).conditional(e(1), e(0))
				.add(e(1).eq(kernel().divide(3)).conditional(e(1), e(0)))
				.add(e(2).eq(kernel().divide(3)).conditional(e(1), e(0)))
				.multiply(3.0).divide(9.0);
		log(String.valueOf(e.getExpression(lang)));
		log(Arrays.toString(e.sequence(9).toArray()));

		e = new DefaultKernelStructureContext(9).getSeriesProvider().getSeries(e);

		log(String.valueOf(e.getExpression(lang)));
		Assert.assertEquals(String.valueOf(1.0 / 3.0), e.getSimpleExpression(lang));
	}

	/**
	 * Tests kernel conditional sum operation 2.
	 */
	@Test(timeout = 30000)
	public void kernelConditionalSum2() {
		// (((((((kernel0 % 3) * 3) + (kernel0 / 3) + ((kernel0 / 9) * 9)) / 3) % 3) == (kernel0 / 3)) ? 1 : 0)
		Expression e = kernel().imod(3).multiply(3)
				.add(kernel().divide(3))
				.add(kernel().divide(9).multiply(9))
				.divide(3).imod(3)
				.eq(kernel().divide(3)).conditional(e(1), e(0));
		log(e.getExpression(lang));

		e = e.getSimplified();
		log(e.getExpression(lang));
		log(Arrays.toString(e.sequence(9).toArray()));

		e = e.getSimplified(new DefaultKernelStructureContext(9));
		// Assert.assertEquals("((kernel0 % 3) == (kernel0 / 3)) ? 1 : 0", e.getExpression(lang));
		Assert.assertEquals("(((- (kernel0 / 3)) + (kernel0 % 3)) == 0) ? 1 : 0", e.getExpression(lang));
	}

	/**
	 * Tests kernel conditional sum operation 3.
	 */
	@Test(timeout = 30000)
	public void kernelConditionalSum3() {
		// ((((kernel0 % 295936) / 17408) * 18) + ((kernel0 % 17408) / 1024) + 972) == 1
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(1183744);
		KernelIndex kernel = kernel(ctx);
		Expression<?> e = kernel.imod(295936).divide(17408).multiply(18)
				.add(kernel.imod(17408).divide(1024))
				.add(972).eq(1);
		log(e.getExpression(lang));

		Assert.assertEquals("false", e.getExpression(lang));
	}

	/**
	 * Tests kernel conditional sum operation 4.
	 */
	@Test(timeout = 30000)
	public void kernelConditionalSum4() {
		// ((((kernel0 % 295936) / 17408) * 18) + ((kernel0 % 17408) / 1024) + 1) == 18
		DefaultKernelStructureContext ctx = new DefaultKernelStructureContext(1183744);
		KernelIndex kernel = kernel(ctx);
		Expression<?> e = kernel.imod(295936).divide(17408).multiply(18)
				.add(kernel.imod(17408).divide(1024))
				.add(1).eq(18);
		log(e.getExpression(lang));

		Assert.assertEquals("((((kernel0 % 295936) / 17408) * 18) + ((kernel0 % 17408) / 1024)) == 17", e.getExpression(lang));
	}

	/**
	 * Tests redundant quotient product operation 1.
	 */
	@Test(timeout = 30000)
	public void redundantQuotientProduct1() {
		// ((((((kernel0 % 20) / 5) * 5) + 1) / 5) * 5) % 20
		Expression e = kernel().withLimit(400)
						.imod(20).divide(5).multiply(5).add(1)
						.divide(5).multiply(5)
						.imod(20);

		String result = e.getExpression(lang);
		log(result);

		if (result.equals("((((kernel0 % 20) / 5) * 1) + 0) * 5")) {
			warn("Unnecessary addition/multiplication");
			return;
		}

		Assert.assertEquals("((kernel0 % 20) / 5) * 5", e.getExpression(lang));
	}

	/**
	 * Compares the simplified sequence of an expression against itself.
	 */
	protected void compareSimplifiedSequence(Expression e) {
		compareSequences(e, e.getSimplified());
	}

	/**
	 * Compares two expressions by evaluating their sequences.
	 */
	protected void compareSequences(Expression a, Expression b) {
		log(b.getExpression(lang));

		long seqA[] = a.sequence().longValues().toArray();

		IndexSequence s;
		if (b.getStructureContext() == null || b.getStructureContext().getKernelMaximum().isEmpty()) {
			s = b.sequence();
		} else {
			s = b.sequence(Math.toIntExact(b.getStructureContext().getKernelMaximum().orElseThrow()));
		}

		long seqB[] = IntStream.range(0, seqA.length).mapToLong(i -> s.valueAt(i).longValue()).toArray();

		if (seqA.length < 100) {
			log(Arrays.toString(seqA));
			log(Arrays.toString(seqB));
		}

		Assert.assertArrayEquals(seqA, seqB);
	}

	/**
	 * Regression test for integer {@code imod} constant folding. The generated code uses
	 * {@code floorMod} for a possibly-negative dividend, so the folded constant must use the
	 * same semantics; a truncated fold leaves a negative index that reads memory out of bounds
	 * during compilation (observed via masked-branch reads in concatenation expressions).
	 */
	@Test(timeout = 30000)
	public void negativeConstantImodFloors() {
		Assert.assertEquals(3, new IntegerConstant(-1).imod(4).intValue().orElseThrow());
		Assert.assertEquals(2, new IntegerConstant(-6).imod(4).intValue().orElseThrow());
		Assert.assertEquals(0, new IntegerConstant(-8).imod(4).intValue().orElseThrow());

		// Non-negative dividends are unaffected, since floorMod and % agree there.
		Assert.assertEquals(1, new IntegerConstant(5).imod(4).intValue().orElseThrow());
		Assert.assertEquals(0, new IntegerConstant(8).imod(4).intValue().orElseThrow());
	}

	/**
	 * Tests that an equality reports the operand it compares against a constant only for
	 * that constant, and that non-equality expressions report no operand.
	 */
	@Test(timeout = 30000)
	public void equalityOperand() {
		Expression<?> index = kernel().withLimit(6);
		Expression<?> equality = index.eq(3);

		Optional<Expression<?>> operand = equality.equalityOperand(3);
		Assert.assertTrue(operand.isPresent());
		Assert.assertEquals(equality, operand.get().eq(3));

		Assert.assertTrue(equality.equalityOperand(2).isEmpty());
		Assert.assertTrue(index.equalityOperand(3).isEmpty());
		Assert.assertTrue(index.greaterThan(new IntegerConstant(3)).equalityOperand(3).isEmpty());
	}

	/**
	 * Tests that an index separated into a position and assembled again is the index itself, for
	 * any number of axes, and that the lower axes alone are its remainder.
	 */
	@Test(timeout = 30000)
	public void positionAndIndexCancel() {
		for (KernelIndex k : new KernelIndex[] { kernel(), kernel().withLimit(24) }) {
			Assert.assertEquals(k, shape(8, 3).index(shape(8, 3).position(k)));
			Assert.assertEquals(k, shape(4, 2, 3).index(shape(4, 2, 3).position(k)));

			Expression<?> row = k.imod(6).divide(3).multiply(3);
			Assert.assertEquals(k.imod(6), Sum.of(row, k.imod(3)));
			Assert.assertEquals(k.imod(6), Sum.of(k.imod(3), row));
		}
	}

	/**
	 * Tests that adjacent places of an index are joined wherever they are among the terms of a
	 * wider sum: a sum of every place of the index, given as one flat sum, is the index, and the
	 * other terms of a sum are kept beside the joined places.
	 */
	@Test(timeout = 30000)
	public void placesAreJoinedAmongOtherTerms() {
		KernelIndex k = kernel();
		Expression<?> upper = k.divide(6).multiply(6);
		Expression<?> middle = k.imod(6).divide(3).multiply(3);
		Expression<?> lower = k.imod(3);

		Assert.assertEquals(k, Sum.of(upper, middle, lower));
		Assert.assertEquals(k, Sum.of(lower, upper, middle));
		Assert.assertEquals(k.add(5), Sum.of(upper, new IntegerConstant(5), middle, lower));

		Expression<?> other = k.divide(2);
		Expression<?> sum = Sum.of(middle, other, lower);
		Assert.assertEquals(Sum.of(k.imod(6), other), sum);

		for (int i = 0; i < 24; i++) {
			Assert.assertEquals(i % 6 + i / 2, sum.value(new IndexValues().put(k, i)).longValue());
		}
	}

	/**
	 * Tests that the places of an index are joined however the terms of the sum are grouped and
	 * ordered, and when a place is divided over several terms, so that one request is one
	 * expression.
	 */
	@Test(timeout = 30000)
	public void placesAreJoinedForEveryGrouping() {
		KernelIndex k = kernel();
		Expression<?> upper = k.divide(6).multiply(6);
		Expression<?> middle = k.imod(6).divide(3).multiply(3);
		Expression<?> lower = k.imod(3);
		Expression<?> other = k.divide(2);
		Expression<?> expected = Sum.of(k, other);

		Assert.assertEquals(expected, Sum.of(upper, middle, lower, other));
		Assert.assertEquals(expected, Sum.of(Sum.of(upper, other), Sum.of(middle, lower)));
		Assert.assertEquals(expected, Sum.of(middle, Sum.of(upper, Sum.of(other, lower))));
		Assert.assertEquals(expected, Sum.of(Sum.of(upper, Sum.of(other, lower)), middle));
		Assert.assertEquals(expected, middle.add(other).add(upper).add(lower));
		Assert.assertEquals(expected, lower.add(other).add(middle).add(upper));

		Expression<?> row = k.imod(6).divide(3);
		Assert.assertEquals(k.imod(6), Sum.of(row.multiply(2), lower, row));
		Assert.assertEquals(k.imod(6), row.multiply(2).add(lower).add(row));
	}

	/**
	 * Tests that adding an {@link ArithmeticGenerator} to another expression is one request
	 * whichever operand is added to the other, whether the sum is requested from the operand or
	 * from {@link Sum#of(Expression...)}, and whether or not a zero is among the terms.
	 */
	@Test(timeout = 30000)
	public void generatorSumIsOneExpressionForEveryRequest() {
		DefaultIndex x = new DefaultIndex("x", 64);
		DefaultIndex y = new DefaultIndex("y", 4);
		Expression<?> generator = ArithmeticGenerator.create(x, 4, 4, 16);
		Expression<?> zero = new IntegerConstant(0);

		Expression<?>[] operands = {
				x.imod(4), x.imod(16), y, y.imod(2), new IntegerConstant(5), generator.minus(),
				ArithmeticGenerator.create(x, 3, 4, 16), ArithmeticGenerator.create(x, 16, 16, 64),
				ArithmeticGenerator.create(y, 3, 2, 4), x.imod(16).divide(4).multiply(y)
		};

		for (Expression<?> operand : operands) {
			Expression<?> sum = Sum.of(generator, operand, zero);
			Assert.assertEquals(sum, Sum.of(operand, zero, generator));
			Assert.assertEquals(sum, Sum.of(generator, operand));
			Assert.assertEquals(sum, Sum.of(operand, generator));
			Assert.assertEquals(sum, generator.add(operand));
			Assert.assertEquals(sum, operand.add(generator));

			for (int i = 0; i < 64; i++) {
				IndexValues values = new IndexValues().put(x, i).put(y, i % 4);
				Assert.assertEquals(generator.value(values).longValue() + operand.value(values).longValue(),
						sum.value(values).longValue());
			}
		}

		Assert.assertEquals(x.imod(4), Sum.of(ArithmeticGenerator.create(x, -4, 4, 16), x.imod(16)));
		Assert.assertEquals(ArithmeticGenerator.create(x, 7, 4, 16),
				Sum.of(generator, ArithmeticGenerator.create(x, 3, 4, 16)));
	}

	/**
	 * Tests that the places of a value that may be negative are joined below an upper place,
	 * where both are taken of the same non-negative remainder.
	 */
	@Test(timeout = 30000)
	public void placesOfNegativeValueAreJoinedBelowUpperPlace() {
		KernelIndex k = kernel();
		Expression<?> negative = k.add(-5);
		Expression<?> row = negative.imod(6).divide(3).multiply(3);
		Expression<?> sum = Sum.of(row, negative.imod(3));
		Assert.assertEquals(negative.imod(6), sum);

		for (int i = 0; i < 24; i++) {
			IndexValues values = new IndexValues().put(k, i);
			Assert.assertEquals(row.value(values).longValue() + negative.imod(3).value(values).longValue(),
					sum.value(values).longValue());
		}
	}

	/**
	 * Tests that a quotient and a remainder of one value are added as they are when they do not
	 * hold adjacent places of it, or when it may be negative and has no upper place, where the
	 * quotient truncates and the remainder does not.
	 */
	@Test(timeout = 30000)
	public void separatePlacesAreNotJoined() {
		KernelIndex k = kernel();
		Expression<?> negative = k.add(-5);

		Expression<?>[] sums = {
				Sum.of(k.divide(3).multiply(3), k.imod(4)),
				Sum.of(k.divide(3).multiply(4), k.imod(4)),
				Sum.of(k.imod(7).divide(3).multiply(3), k.imod(3)),
				Sum.of(negative.divide(3).multiply(3), negative.imod(3))
		};

		for (int i = 0; i < 24; i++) {
			long[] expected = {
					i / 3 * 3 + i % 4,
					i / 3 * 4 + i % 4,
					i % 7 / 3 * 3 + i % 3,
					(i - 5) / 3 * 3 + Math.floorMod(i - 5, 3)
			};

			for (int s = 0; s < sums.length; s++) {
				Assert.assertEquals("sum " + s + " at " + i, expected[s],
						sums[s].value(new IndexValues().put(k, i)).longValue());
			}
		}
	}

	/**
	 * Tests that a mask compared against the constant it masks reduces to the mask itself,
	 * that a comparison against any other constant does not, and that only an equality between
	 * the kernel index itself and a constant is recognized as selecting a single index.
	 */
	@Test(timeout = 30000)
	public void equalityReducedByLeftOperand() {
		Expression<?> mask = Mask.of(kernel().eq(2), e(5));
		Assert.assertEquals(mask, mask.eq(5));
		Assert.assertNotEquals(mask, mask.eq(4));

		Assert.assertTrue(kernel().eq(2).isSingleIndex());
		Assert.assertFalse(kernel().multiply(2).eq(4).isSingleIndex());
	}

	/**
	 * Tests that an equality against an integer quotient keeps integer-division semantics:
	 * {@code k / 4 == 3} must hold for every {@code k} in {@code [12, 15]}, so it can never be
	 * rewritten as {@code k == 12}. A floating-point quotient is not expanded either.
	 */
	@Test(timeout = 30000)
	public void equalityAgainstQuotientPreservesIntegerDivision() {
		Expression<?> equality = kernel().divide(4).eq(3);
		Assert.assertNotEquals(kernel().eq(12), equality);

		for (int k = 0; k < 24; k++) {
			long expected = k / 4 == 3 ? 1 : 0;
			Assert.assertEquals("k=" + k, expected,
					equality.value(new IndexValues().put(kernel(), k)).longValue());
		}

		Expression<?> fp = kernel().divide(e(4.0));
		Assert.assertEquals(fp, fp.eq(e(3.0)).getChildren().get(0));
	}
}