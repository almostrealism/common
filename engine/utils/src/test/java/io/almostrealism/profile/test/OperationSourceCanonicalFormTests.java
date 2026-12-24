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

package io.almostrealism.profile.test;

import io.almostrealism.profile.OperationSource;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Tests that {@link OperationSource#canonicalForm()} renumbers exactly the identifiers the code
 * generator numbers per compilation, so that two compilations of one program share a canonical
 * form and two different programs do not.
 */
public class OperationSourceCanonicalFormTests extends TestSuiteBase {

	/** Generator-numbered names are replaced by {@code id<n>} in order of first appearance. */
	@Test(timeout = 10000)
	public void generatorNamesRenumberedInOrder() {
		OperationSource source = new OperationSource(
				"void f_add_17(float *_v3) { _v3[0] = _42_i + _v3[1]; }",
				List.of("key"), List.of("_v3"));

		Assert.assertEquals("arguments: id0\nvoid id1(float *id0) { id0[0] = id2 + id0[1]; }",
				source.canonicalForm());
	}

	/** Two compilations that differ only in generator numbers share one canonical form. */
	@Test(timeout = 10000)
	public void recompilationSharesCanonicalForm() {
		OperationSource first = new OperationSource(
				"void f_add_17(float *_v3) { _v3[0] = exp(_v3[1]); }", List.of("a"), List.of("_v3"));
		OperationSource second = new OperationSource(
				"void f_add_91(float *_v28) { _v28[0] = exp(_v28[1]); }", List.of("b"), List.of("_v28"));

		Assert.assertEquals(first.canonicalForm(), second.canonicalForm());
	}

	/** Two generator names in swapped roles are a different program, not a renumbering. */
	@Test(timeout = 10000)
	public void swappedGeneratorNamesDiffer() {
		OperationSource first = new OperationSource("_v1[0] = _v2[0] - _v1[1];", null, null);
		OperationSource second = new OperationSource("_v1[0] = _v2[0] - _v2[1];", null, null);

		Assert.assertNotEquals(first.canonicalForm(), second.canonicalForm());
	}

	/**
	 * Numbered builtins are part of the program: {@code exp2} and {@code log2} in the same
	 * position must not canonicalize to the same text.
	 */
	@Test(timeout = 10000)
	public void numberedBuiltinsKept() {
		OperationSource exp = new OperationSource("_v1[0] = exp2(_v1[1]);", null, null);
		OperationSource log = new OperationSource("_v1[0] = log2(_v1[1]);", null, null);

		Assert.assertEquals("arguments: \nid0[0] = exp2(id0[1]);", exp.canonicalForm());
		Assert.assertNotEquals(exp.canonicalForm(), log.canonicalForm());
	}

	/** Numbered types such as {@code float4} and {@code int64_t} are kept and distinguished. */
	@Test(timeout = 10000)
	public void numberedTypesKept() {
		OperationSource wide = new OperationSource("int64_t _7_i = atan2(_v1[0], log10(_v1[1]));", null, null);
		OperationSource vector = new OperationSource("float4 _7_i = atan2(_v1[0], log10(_v1[1]));", null, null);

		Assert.assertEquals("arguments: \nint64_t id0 = atan2(id1[0], log10(id1[1]));", wide.canonicalForm());
		Assert.assertNotEquals(wide.canonicalForm(), vector.canonicalForm());
	}

	/** Argument names are part of the canonical form; a source without numbers is unchanged. */
	@Test(timeout = 10000)
	public void argumentNamesAndPlainSource() {
		OperationSource plain = new OperationSource("x = y;", null, null);
		Assert.assertEquals("arguments: \nx = y;", plain.canonicalForm());

		OperationSource named = new OperationSource("x = y;", null, List.of("a", "b"));
		Assert.assertEquals("arguments: a, b\nx = y;", named.canonicalForm());
		Assert.assertNotEquals(plain.canonicalForm(), named.canonicalForm());
	}

	/**
	 * The canonical source leaves out the argument names, so programs that bind differently named
	 * producers share it, while a difference in the source itself remains.
	 */
	@Test(timeout = 10000)
	public void canonicalSourceOmitsArgumentNames() {
		OperationSource first = new OperationSource(
				"void f_add_17(float *_v3) { _v3[0] = exp(_v3[1]); }", List.of("a"), List.of("_v3", "x"));
		OperationSource second = new OperationSource(
				"void f_add_91(float *_v28) { _v28[0] = exp(_v28[1]); }", List.of("b"), List.of("_v28", "y"));
		OperationSource other = new OperationSource(
				"void f_add_91(float *_v28) { _v28[0] = log(_v28[1]); }", List.of("b"), List.of("_v28", "y"));

		Assert.assertEquals("void id0(float *id1) { id1[0] = exp(id1[1]); }", first.canonicalSource());
		Assert.assertEquals(first.canonicalSource(), second.canonicalSource());
		Assert.assertNotEquals(first.canonicalForm(), second.canonicalForm());
		Assert.assertNotEquals(first.canonicalSource(), other.canonicalSource());
	}
}
