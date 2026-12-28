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

import java.util.ArrayList;
import java.util.List;

/**
 * Lexer for the Producer DSL (.pdsl) language.
 * Converts source text into a stream of {@link PdslToken} instances,
 * handling keywords, identifiers, numbers (including scientific notation),
 * strings, operators, and delimiters.
 */
public class PdslLexer {

	/** The complete PDSL source text being lexed. */
	private final String source;

	/** Current character position within {@link #source}. */
	private int pos;

	/** Current 1-based line number, incremented on each newline. */
	private int line;

	/** Current 1-based column number within the current line. */
	private int column;

	/**
	 * Create a lexer for the given source text.
	 *
	 * @param source the PDSL source code
	 */
	public PdslLexer(String source) {
		this.source = source;
		this.pos = 0;
		this.line = 1;
		this.column = 1;
	}

	/**
	 * Splits PDSL source into lines as this lexer counts them (a line ends at {@code \n} and at
	 * nothing else), so that line {@code n} of any token or node is element {@code n - 1}.
	 *
	 * @param source the PDSL source code
	 * @return the lines, without their terminating {@code \n}
	 */
	public static List<String> lines(String source) {
		return List.of(source.split("\n", -1));
	}

	/**
	 * Tokenize the entire source into a list of tokens,
	 * ending with an {@link PdslToken.Type#EOF} token.
	 *
	 * @return the token list
	 */
	public List<PdslToken> tokenize() {
		List<PdslToken> tokens = new ArrayList<>();
		while (pos < source.length()) {
			skipWhitespaceAndComments();
			if (pos >= source.length()) break;

			char ch = source.charAt(pos);

			if (Character.isLetter(ch) || ch == '_') {
				tokens.add(readIdentifierOrKeyword());
			} else if (Character.isDigit(ch)) {
				tokens.add(readNumber());
			} else if (ch == '"') {
				tokens.add(readString());
			} else {
				tokens.add(readOperatorOrDelimiter());
			}
		}
		tokens.add(new PdslToken(PdslToken.Type.EOF, "", line, column));
		return tokens;
	}

	/**
	 * Advances past whitespace characters and both line ({@code //}) and
	 * block ({@code /* ... *\/}) comments, updating {@link #line} and {@link #column}.
	 *
	 * <p>A block comment that is never closed extends to the end of the source: its
	 * content is consumed in full so that no part of a comment escapes into the token
	 * stream (the trailing character of an unterminated comment, in particular, is not
	 * emitted as a stray identifier or operator).</p>
	 */
	private void skipWhitespaceAndComments() {
		while (pos < source.length()) {
			char ch = source.charAt(pos);
			if (ch == ' ' || ch == '\t' || ch == '\r') {
				advance();
			} else if (ch == '\n') {
				advance();
				line++;
				column = 1;
			} else if (ch == '/' && pos + 1 < source.length() && source.charAt(pos + 1) == '/') {
				while (pos < source.length() && source.charAt(pos) != '\n') {
					advance();
				}
			} else if (ch == '/' && pos + 1 < source.length() && source.charAt(pos + 1) == '*') {
				advance();
				advance();
				while (pos + 1 < source.length()
						&& !(source.charAt(pos) == '*' && source.charAt(pos + 1) == '/')) {
					advanceTrackingNewline();
				}
				if (pos + 1 < source.length()) {
					advance();
					advance();
				} else {
					while (pos < source.length()) {
						advanceTrackingNewline();
					}
				}
			} else {
				break;
			}
		}
	}

	/**
	 * Reads a run of alphanumeric and underscore characters, returning either a keyword
	 * token or an {@link PdslToken.Type#IDENTIFIER} token if the word is not reserved.
	 *
	 * @return The recognized keyword or identifier token
	 */
	private PdslToken readIdentifierOrKeyword() {
		int startLine = line;
		int startCol = column;
		StringBuilder sb = new StringBuilder();
		while (pos < source.length()
				&& (Character.isLetterOrDigit(source.charAt(pos)) || source.charAt(pos) == '_')) {
			sb.append(source.charAt(pos));
			advance();
		}
		String word = sb.toString();
		PdslToken.Type type = PdslToken.Type.forWord(word);
		return new PdslToken(type, word, startLine, startCol);
	}

	/**
	 * Reads an integer or floating-point numeric literal, including optional scientific notation
	 * (e.g., {@code 1.5e-3}), and returns a {@link PdslToken.Type#NUMBER} token.
	 *
	 * @return The numeric literal token
	 */
	private PdslToken readNumber() {
		int startLine = line;
		int startCol = column;
		StringBuilder sb = new StringBuilder();

		while (pos < source.length() && Character.isDigit(source.charAt(pos))) {
			sb.append(source.charAt(pos));
			advance();
		}

		if (pos < source.length() && source.charAt(pos) == '.'
				&& pos + 1 < source.length() && source.charAt(pos + 1) != '.') {
			sb.append('.');
			advance();
			while (pos < source.length() && Character.isDigit(source.charAt(pos))) {
				sb.append(source.charAt(pos));
				advance();
			}
		}

		if (pos < source.length()
				&& (source.charAt(pos) == 'e' || source.charAt(pos) == 'E')) {
			sb.append(source.charAt(pos));
			advance();
			if (pos < source.length()
					&& (source.charAt(pos) == '+' || source.charAt(pos) == '-')) {
				sb.append(source.charAt(pos));
				advance();
			}
			while (pos < source.length() && Character.isDigit(source.charAt(pos))) {
				sb.append(source.charAt(pos));
				advance();
			}
		}

		return new PdslToken(PdslToken.Type.NUMBER, sb.toString(), startLine, startCol);
	}

	/**
	 * Reads a double-quoted string literal, handling basic escape sequences
	 * ({@code \n}, {@code \t}, {@code \\}, {@code \"}), and returns a
	 * {@link PdslToken.Type#STRING} token with the unescaped value. A literal
	 * newline inside the string is consumed with newline-aware advancement so
	 * that the token's end position, and every token that follows it, carries
	 * the correct source line and column.
	 *
	 * @return The string literal token
	 */
	private PdslToken readString() {
		int startLine = line;
		int startCol = column;
		advance(); // skip opening quote
		StringBuilder sb = new StringBuilder();
		while (pos < source.length() && source.charAt(pos) != '"') {
			if (source.charAt(pos) == '\\' && pos + 1 < source.length()) {
				advance();
				char escaped = source.charAt(pos);
				switch (escaped) {
					case 'n': sb.append('\n'); break;
					case 't': sb.append('\t'); break;
					case '\\': sb.append('\\'); break;
					case '"': sb.append('"'); break;
					default: sb.append('\\').append(escaped); break;
				}
			} else {
				sb.append(source.charAt(pos));
			}
			advanceTrackingNewline();
		}
		if (pos < source.length()) advance(); // skip closing quote
		return new PdslToken(PdslToken.Type.STRING, sb.toString(), startLine, startCol, line, column);
	}

	/**
	 * Reads a single operator or delimiter token from the current position,
	 * handling two-character sequences such as {@code ->}, {@code ..}, {@code ==},
	 * {@code !=}, {@code <=}, and {@code >=}.
	 *
	 * @return The operator or delimiter token
	 * @throws PdslParseException if the character is not a recognized operator or delimiter
	 */
	private PdslToken readOperatorOrDelimiter() {
		int startLine = line;
		int startCol = column;
		char ch = source.charAt(pos);
		advance();

		switch (ch) {
			case '(': return new PdslToken(PdslToken.Type.LPAREN, "(", startLine, startCol);
			case ')': return new PdslToken(PdslToken.Type.RPAREN, ")", startLine, startCol);
			case '{': return new PdslToken(PdslToken.Type.LBRACE, "{", startLine, startCol);
			case '}': return new PdslToken(PdslToken.Type.RBRACE, "}", startLine, startCol);
			case '[': return new PdslToken(PdslToken.Type.LBRACKET, "[", startLine, startCol);
			case ']': return new PdslToken(PdslToken.Type.RBRACKET, "]", startLine, startCol);
			case ',': return new PdslToken(PdslToken.Type.COMMA, ",", startLine, startCol);
			case ':': return new PdslToken(PdslToken.Type.COLON, ":", startLine, startCol);
			case ';': return new PdslToken(PdslToken.Type.SEMICOLON, ";", startLine, startCol);
			case '+': return new PdslToken(PdslToken.Type.PLUS, "+", startLine, startCol);
			case '*': return new PdslToken(PdslToken.Type.STAR, "*", startLine, startCol);
			case '/': return new PdslToken(PdslToken.Type.SLASH, "/", startLine, startCol);
			case '.':
				if (pos < source.length() && source.charAt(pos) == '.') {
					advance();
					return new PdslToken(PdslToken.Type.DOTDOT, "..", startLine, startCol);
				}
				return new PdslToken(PdslToken.Type.DOT, ".", startLine, startCol);
			case '-':
				if (pos < source.length() && source.charAt(pos) == '>') {
					advance();
					return new PdslToken(PdslToken.Type.ARROW, "->", startLine, startCol);
				}
				return new PdslToken(PdslToken.Type.MINUS, "-", startLine, startCol);
			case '=':
				if (pos < source.length() && source.charAt(pos) == '=') {
					advance();
					return new PdslToken(PdslToken.Type.EQ, "==", startLine, startCol);
				}
				return new PdslToken(PdslToken.Type.EQUALS, "=", startLine, startCol);
			case '!':
				if (pos < source.length() && source.charAt(pos) == '=') {
					advance();
					return new PdslToken(PdslToken.Type.NEQ, "!=", startLine, startCol);
				}
				throw new PdslParseException("Unexpected character '!' at " + startLine + ":" + startCol,
						startLine, startCol);
			case '<':
				if (pos < source.length() && source.charAt(pos) == '=') {
					advance();
					return new PdslToken(PdslToken.Type.LTE, "<=", startLine, startCol);
				}
				return new PdslToken(PdslToken.Type.LT, "<", startLine, startCol);
			case '>':
				if (pos < source.length() && source.charAt(pos) == '=') {
					advance();
					return new PdslToken(PdslToken.Type.GTE, ">=", startLine, startCol);
				}
				return new PdslToken(PdslToken.Type.GT, ">", startLine, startCol);
			default:
				throw new PdslParseException(
						"Unexpected character '" + ch + "' at " + startLine + ":" + startCol,
						startLine, startCol);
		}
	}

	/**
	 * Advances {@link #pos} and {@link #column} by one character.
	 */
	private void advance() {
		pos++;
		column++;
	}

	/**
	 * Advances past the current character while keeping {@link #line} and
	 * {@link #column} consistent, incrementing {@link #line} and resetting
	 * {@link #column} when that character is a newline. Used by the
	 * block-comment scans, including the fallback that consumes an
	 * unterminated comment to the end of the source, so that a token
	 * reported after the comment carries the correct source location.
	 */
	private void advanceTrackingNewline() {
		if (source.charAt(pos) == '\n') {
			line++;
			column = 0;
		}
		advance();
	}
}
