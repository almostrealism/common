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

package org.almostrealism.dsl;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Tests the end positions {@link PdslParser} records on {@link PdslNode}s: that they add nothing to
 * a node's value (the parse tree is structurally what it was before the span recording) and that a
 * node's span covers the tokens of its production.
 */
public class PdslParserSpanTest extends TestSuiteBase {

	/** The bundled SwiGLU feed-forward asset. */
	private static final String FEED_FORWARD_ASSET = "/pdsl/feed_forward.pdsl";

	/**
	 * The {@code swiglu_ffn} layer parses to the same tree it always has — five parameters and three
	 * body statements, in order {@code rmsnorm}, {@code product}, {@code dense} — so the end
	 * positions are pure additive metadata that leave the node values untouched.
	 */
	@Test(timeout = 60000)
	public void treeStructureUnchangedBySpans() {
		PdslNode.LayerDef swiglu = swigluDef();

		Assert.assertEquals("five parameters", 5, swiglu.getParameters().size());
		List<PdslNode.Statement> body = swiglu.getBody();
		Assert.assertEquals("three body statements", 3, body.size());

		Assert.assertEquals("rmsnorm", functionName(body.get(0)));
		Assert.assertTrue("product statement", body.get(1) instanceof PdslNode.ProductStatement);
		Assert.assertEquals("dense", functionName(body.get(2)));

		PdslNode.ProductStatement product = (PdslNode.ProductStatement) body.get(1);
		Assert.assertTrue("product left is an inline block",
				product.getLeft() instanceof PdslNode.InlineBlock);
		Assert.assertTrue("product right is an inline block",
				product.getRight() instanceof PdslNode.InlineBlock);
	}

	/**
	 * The {@code swiglu_ffn} definition's span covers every one of its body statements, and the
	 * {@code product} statement's span covers both of its inline-block branches: a node's span
	 * covers the tokens of its production.
	 */
	@Test(timeout = 60000)
	public void spansCoverProductions() {
		PdslNode.LayerDef swiglu = swigluDef();

		Assert.assertTrue("definition span ends after it starts",
				position(swiglu.getEndLine(), swiglu.getEndColumn())
						> position(swiglu.getLine(), swiglu.getColumn()));

		for (PdslNode.Statement stmt : swiglu.getBody()) {
			assertCovers(swiglu, stmt);
		}

		PdslNode.ProductStatement product = (PdslNode.ProductStatement) swiglu.getBody().get(1);
		assertCovers(product, product.getLeft());
		assertCovers(product, product.getRight());
	}

	/**
	 * A string literal's token span covers its quotes. The lexer stores the unescaped value without
	 * its delimiters, so a span taken from the value length would stop short; the token exposes its
	 * true end position, which {@link PdslNode#spanTo} and the token stage both read.
	 */
	@Test(timeout = 60000)
	public void stringTokenSpanCoversQuotes() {
		List<PdslToken> tokens = new PdslLexer("import \"a/b.pdsl\"").tokenize();
		PdslToken string = tokens.stream().filter(t -> t.getType() == PdslToken.Type.STRING)
				.findFirst().orElseThrow();

		Assert.assertEquals("string value has no quotes", "a/b.pdsl", string.getValue());
		Assert.assertEquals("span starts at the opening quote", 8, string.getColumn());
		Assert.assertEquals("span ends one past the closing quote, covering both quotes",
				string.getColumn() + string.getValue().length() + 2, string.getEndColumn());
		Assert.assertEquals("a single-line string stays on its line",
				string.getLine(), string.getEndLine());
	}

	/**
	 * A string literal that spans several source lines advances the lexer's line tracking: the string
	 * token ends on a later line than it began, and a token that follows it carries the line the
	 * newlines inside the string moved the lexer to. A newline-unaware scan would leave the string's
	 * end and every following token stranded on the opening line.
	 */
	@Test(timeout = 60000)
	public void multilineStringSpanTracksNewlines() {
		List<PdslToken> tokens = new PdslLexer("import \"a\nb\" foo").tokenize();
		PdslToken string = tokens.stream().filter(t -> t.getType() == PdslToken.Type.STRING)
				.findFirst().orElseThrow();
		PdslToken following = tokens.stream()
				.filter(t -> t.getType() == PdslToken.Type.IDENTIFIER && t.getValue().equals("foo"))
				.findFirst().orElseThrow();

		Assert.assertEquals("string starts on the first line", 1, string.getLine());
		Assert.assertEquals("string ends on the second line, past the embedded newline",
				2, string.getEndLine());
		Assert.assertEquals("a token after a multiline string is on the line the newline moved to",
				2, following.getLine());
	}

	/**
	 * The inline block assigned by {@code let x = branch { ... }} carries a real span covering its
	 * {@code branch { ... }} production, not a zero-width span collapsed onto the statement's start:
	 * it begins at the {@code branch} keyword and ends past the closing brace, within the let
	 * statement that owns it.
	 */
	@Test(timeout = 60000)
	public void letBranchInlineBlockSpansItsBody() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loader.readResource("/pdsl/trace_fixtures.pdsl"));
		PdslNode.LayerDef withLet = (PdslNode.LayerDef) program.getDefinitions().stream()
				.filter(d -> d.getName().equals("with_let")).findFirst().orElseThrow();
		PdslNode.LetStatement let = (PdslNode.LetStatement) withLet.getBody().get(0);
		PdslNode.InlineBlock block = (PdslNode.InlineBlock) let.getValue();

		Assert.assertTrue("inline block span is non-zero",
				position(block.getEndLine(), block.getEndColumn())
						> position(block.getLine(), block.getColumn()));
		assertCovers(let, block);
	}

	/** Parses the asset and returns its {@code swiglu_ffn} layer definition. */
	private PdslNode.LayerDef swigluDef() {
		PdslLoader loader = new PdslLoader();
		PdslNode.Program program = loader.parse(loader.readResource(FEED_FORWARD_ASSET));
		return (PdslNode.LayerDef) program.getDefinitions().stream()
				.filter(d -> d.getName().equals("swiglu_ffn")).findFirst().orElseThrow();
	}

	/** Returns the called function name of an expression statement. */
	private static String functionName(PdslNode.Statement stmt) {
		PdslNode.Expression expr = ((PdslNode.ExpressionStatement) stmt).getExpression();
		return ((PdslNode.FunctionCall) expr).getName();
	}

	/** Asserts {@code inner}'s span lies within {@code outer}'s span. */
	private static void assertCovers(PdslNode outer, PdslNode inner) {
		Assert.assertTrue("[" + inner.getLine() + ":" + inner.getColumn() + "-"
						+ inner.getEndLine() + ":" + inner.getEndColumn() + "] within ["
						+ outer.getLine() + ":" + outer.getColumn() + "-"
						+ outer.getEndLine() + ":" + outer.getEndColumn() + "]",
				position(outer.getLine(), outer.getColumn()) <= position(inner.getLine(), inner.getColumn())
						&& position(inner.getEndLine(), inner.getEndColumn())
								<= position(outer.getEndLine(), outer.getEndColumn()));
	}

	/** Packs a line and column into one comparable position. */
	private static long position(int line, int column) {
		return line * 1_000_000L + column;
	}
}
