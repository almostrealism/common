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

package org.almostrealism.persist.assets;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The typed key-value metadata of a GGUF file: everything a model needs besides its tensors, such
 * as its architecture's hyperparameters ({@code llama.block_count}) and its tokenizer's vocabulary
 * ({@code tokenizer.ggml.tokens}). Keys and their meanings are those of the "Standardized key-value
 * pairs" section of the GGUF specification.
 *
 * <p>Every accessor checks the stored type. A key that is absent, or that holds a value of another
 * type than the accessor reads, fails with a message naming the key and both types, rather than
 * converting the value silently. The specification notes that counts are usually {@code uint64}
 * but may be {@code uint32}; {@link #getLong} therefore reads any integer type.</p>
 */
public class GgufMetadata {
	/** The key holding the architecture name, required by the specification. */
	public static final String ARCHITECTURE = "general.architecture";

	/** The key holding the data alignment, {@code uint32}, defaulting to 32 when absent. */
	public static final String ALIGNMENT = "general.alignment";

	/** The key holding the tokenizer model name, such as {@code llama} or {@code gpt2}. */
	public static final String TOKENIZER_MODEL = "tokenizer.ggml.model";

	/** The key holding the vocabulary, indexed by token id. */
	public static final String TOKENIZER_TOKENS = "tokenizer.ggml.tokens";

	/** The key holding each token's score, the same length as the vocabulary. */
	public static final String TOKENIZER_SCORES = "tokenizer.ggml.scores";

	/** The key holding each token's type, the same length as the vocabulary. */
	public static final String TOKENIZER_TOKEN_TYPE = "tokenizer.ggml.token_type";

	/** The key holding the BPE merges. */
	public static final String TOKENIZER_MERGES = "tokenizer.ggml.merges";

	/** The values, by key, in the order the file lists them. */
	private final Map<String, Object> values;

	/** The type of each value, by key. */
	private final Map<String, GgufValueType> types;

	/** Creates empty metadata, to be filled by {@link #put} as a file is read. */
	GgufMetadata() {
		this.values = new LinkedHashMap<>();
		this.types = new LinkedHashMap<>();
	}

	/**
	 * Adds a value read from the file.
	 *
	 * @param key   the key
	 * @param type  the value's type
	 * @param value the value
	 * @throws IllegalArgumentException if the key has already been read; the reference reader
	 *                                  ({@code src/gguf.cpp}) rejects a duplicate key as well
	 */
	void put(String key, GgufValueType type, Object value) {
		if (values.containsKey(key)) {
			throw new IllegalArgumentException("metadata key '" + key + "' appears more than once");
		}
		values.put(key, value);
		types.put(key, type);
	}

	/** Returns every key, in the order the file lists them. */
	public Set<String> keySet() { return Collections.unmodifiableSet(values.keySet()); }

	/** Returns the number of key-value pairs. */
	public int size() { return values.size(); }

	/**
	 * Returns whether the metadata holds the given key.
	 *
	 * @param key the key
	 * @return true if it is present
	 */
	public boolean containsKey(String key) { return values.containsKey(key); }

	/**
	 * Returns the type of the value under the given key.
	 *
	 * @param key the key
	 * @return the type, or {@code null} if the key is absent
	 */
	public GgufValueType getType(String key) { return types.get(key); }

	/**
	 * Returns the value under a key, requiring it to be present and of an accepted type.
	 *
	 * @param key      the key
	 * @param expected a description of the accepted types, for the failure message
	 * @param accepts  whether a stored type is accepted
	 * @return the value
	 * @throws IllegalArgumentException if the key is absent or holds another type
	 */
	private Object require(String key, String expected, Predicate<GgufValueType> accepts) {
		GgufValueType type = types.get(key);
		if (type == null) {
			throw new IllegalArgumentException("GGUF metadata has no key '" + key + "'");
		} else if (!accepts.test(type)) {
			throw new IllegalArgumentException("GGUF metadata key '" + key + "' holds " + type
					+ ", not " + expected);
		}
		return values.get(key);
	}

	/**
	 * Returns a string value.
	 *
	 * @param key the key
	 * @return the value
	 * @throws IllegalArgumentException if the key is absent or not a string
	 */
	public String getString(String key) {
		return (String) require(key, "a STRING", t -> t == GgufValueType.STRING);
	}

	/**
	 * Returns an integer value of any width, unsigned values included.
	 *
	 * @param key the key
	 * @return the value
	 * @throws IllegalArgumentException if the key is absent, not an integer, or an unsigned 64-bit
	 *                                  value above {@link Long#MAX_VALUE}
	 */
	public long getLong(String key) {
		long value = (Long) require(key, "an integer", GgufValueType::isInteger);
		if (types.get(key) == GgufValueType.UINT64 && value < 0) {
			throw new IllegalArgumentException("GGUF metadata key '" + key + "' holds the UINT64 "
					+ Long.toUnsignedString(value) + ", which exceeds " + Long.MAX_VALUE);
		}
		return value;
	}

	/**
	 * Returns an integer value as an {@code int}, as a count or an id is read.
	 *
	 * @param key the key
	 * @return the value
	 * @throws IllegalArgumentException if the key is absent, not an integer, or out of
	 *                                  {@code int} range
	 */
	public int getInt(String key) {
		long value = getLong(key);
		if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
			throw new IllegalArgumentException("GGUF metadata key '" + key + "' holds " + value
					+ ", which is out of the range of an int");
		}
		return (int) value;
	}

	/**
	 * Returns a floating-point value of either width.
	 *
	 * @param key the key
	 * @return the value
	 * @throws IllegalArgumentException if the key is absent or not {@code FLOAT32} or {@code FLOAT64}
	 */
	public double getDouble(String key) {
		return ((Number) require(key, "a FLOAT32 or FLOAT64",
				t -> t == GgufValueType.FLOAT32 || t == GgufValueType.FLOAT64)).doubleValue();
	}

	/**
	 * Returns a boolean value.
	 *
	 * @param key the key
	 * @return the value
	 * @throws IllegalArgumentException if the key is absent or not a {@code BOOL}
	 */
	public boolean getBoolean(String key) {
		return (Boolean) require(key, "a BOOL", t -> t == GgufValueType.BOOL);
	}

	/**
	 * Returns an array value.
	 *
	 * @param key the key
	 * @return the value
	 * @throws IllegalArgumentException if the key is absent or not an {@code ARRAY}
	 */
	public GgufArray getArray(String key) {
		return (GgufArray) require(key, "an ARRAY", t -> t == GgufValueType.ARRAY);
	}

	/**
	 * Returns the alignment of the file's data section and of each tensor's data within it:
	 * {@link #ALIGNMENT}, which the reference reader requires to be a {@code uint32}, or
	 * {@link GgufFile#DEFAULT_ALIGNMENT} when it is absent. The specification requires a multiple of
	 * eight; the reference reader requires a power of two. Both are required here, as an alignment
	 * satisfying only one would be read differently by one of them.
	 *
	 * @return the alignment
	 * @throws IllegalArgumentException if the alignment is not a {@code uint32}, or not a power of
	 *                                  two that is a multiple of eight
	 */
	public int getAlignment() {
		if (!containsKey(ALIGNMENT)) return GgufFile.DEFAULT_ALIGNMENT;

		if (getType(ALIGNMENT) != GgufValueType.UINT32) {
			throw new IllegalArgumentException(ALIGNMENT + " is " + getType(ALIGNMENT)
					+ ", but must be UINT32");
		}

		long alignment = getLong(ALIGNMENT);
		if (alignment < 8 || alignment % 8 != 0 || Long.bitCount(alignment) != 1
				|| alignment > Integer.MAX_VALUE) {
			throw new IllegalArgumentException(ALIGNMENT + " is " + alignment
					+ ", but must be a power of two and a multiple of 8");
		}
		return (int) alignment;
	}

	/**
	 * Returns the architecture the model implements, such as {@code llama} or {@code qwen2}: the
	 * prefix of its hyperparameter keys.
	 *
	 * @return the value of {@link #ARCHITECTURE}
	 * @throws IllegalArgumentException if the key is absent or not a string
	 */
	public String getArchitecture() { return getString(ARCHITECTURE); }

	/**
	 * Returns the full key of one of the architecture's hyperparameters: {@code block_count} is
	 * {@code llama.block_count} in a {@code llama} model.
	 *
	 * @param name the hyperparameter's name below the architecture prefix
	 * @return the key
	 * @throws IllegalArgumentException if the architecture is absent
	 */
	public String architectureKey(String name) { return getArchitecture() + "." + name; }

	/**
	 * Returns the tokenizer's vocabulary, indexed by token id.
	 *
	 * @return the tokens
	 * @throws IllegalArgumentException if {@link #TOKENIZER_TOKENS} is absent or not an array
	 * @throws IllegalStateException    if its elements are not strings
	 */
	public List<String> getTokens() { return getArray(TOKENIZER_TOKENS).toStringList(); }

	/**
	 * Returns each token's score, which the specification requires to have the vocabulary's
	 * length when present.
	 *
	 * @return the scores, indexed by token id
	 * @throws IllegalArgumentException if {@link #TOKENIZER_SCORES} is absent or not an array, or
	 *                                  its length differs from the vocabulary's
	 * @throws IllegalStateException    if its elements are not {@code FLOAT32}
	 */
	public float[] getTokenScores() {
		return requireVocabularyLength(TOKENIZER_SCORES).toFloatArray();
	}

	/**
	 * Returns each token's type (1 normal, 2 unknown, 3 control, 4 user defined, 5 unused,
	 * 6 byte), which the specification requires to have the vocabulary's length when present.
	 *
	 * @return the types, indexed by token id
	 * @throws IllegalArgumentException if {@link #TOKENIZER_TOKEN_TYPE} is absent or not an array,
	 *                                  or its length differs from the vocabulary's
	 * @throws IllegalStateException    if its elements are not integers
	 */
	public int[] getTokenTypes() {
		return requireVocabularyLength(TOKENIZER_TOKEN_TYPE).toIntArray();
	}

	/**
	 * Returns the tokenizer's BPE merges, each a space-separated pair.
	 *
	 * @return the merges, in priority order
	 * @throws IllegalArgumentException if {@link #TOKENIZER_MERGES} is absent or not an array
	 * @throws IllegalStateException    if its elements are not strings
	 */
	public List<String> getMerges() { return getArray(TOKENIZER_MERGES).toStringList(); }

	/**
	 * Returns an array that the specification requires to have one element per token.
	 *
	 * @param key the array's key
	 * @return the array
	 * @throws IllegalArgumentException if either array is absent, or their lengths differ
	 */
	private GgufArray requireVocabularyLength(String key) {
		GgufArray array = getArray(key);
		int vocabulary = getArray(TOKENIZER_TOKENS).length();
		if (array.length() != vocabulary) {
			throw new IllegalArgumentException("GGUF metadata key '" + key + "' has " + array.length()
					+ " elements, but the vocabulary has " + vocabulary + " tokens");
		}
		return array;
	}
}
