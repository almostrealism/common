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

package org.almostrealism.audio.format.test;

/**
 * The Huffman codes of layer III, for writing.
 *
 * <p>Each code table is held as its code words in increasing order, three
 * characters per word: the first value, the second value and the word's length,
 * each a base-36 digit. The code is complete, so the lengths in that order
 * determine the words. {@link Layer3EncoderTest} checks every word of every
 * table against a third-party decoder.</p>
 */
final class Layer3HuffmanCode {
	/** Largest value a table with escapes codes without extra bits. */
	static final int ESCAPE = 15;

	/** Number of tables, some of them undefined. */
	static final int TABLES = 32;

	/** Extra bits of tables 16 to 31; 16 to 23 share the words of table 16, 24 to 31 those of table 24. */
	private static final int[] LINBITS = { 1, 2, 3, 4, 6, 8, 10, 13, 4, 5, 6, 7, 8, 9, 11, 13 };

	/** Lengths of the words of table A for quadruples, by the bits of the four magnitudes. */
	private static final int[] QUAD_LENGTHS = { 1, 4, 4, 5, 4, 6, 5, 6, 4, 5, 5, 6, 5, 6, 6, 6 };

	/** Words of table A for quadruples, by the bits of the four magnitudes. */
	private static final int[] QUAD_WORDS = { 1, 5, 4, 5, 6, 5, 4, 4, 7, 3, 6, 0, 7, 2, 3, 1 };

	/** The tables, by number; null where the standard defines none. */
	private static final Layer3HuffmanCode[] CODES = new Layer3HuffmanCode[TABLES];

	static {
		define(1, "113013102001");
		define(2, "226026125215205113013103001");
		define(3, "226026125215205103112012002");
		define(5, "338238327316137037307227126216026206113013103001");
		define(6, "337037236326306135315225025124214204013112103003");
		define(7, "55a45a54a53a359449259529158518059349508439339248428147417407048238328038137317307227126215026206"
				+ "114013103001");
		define(8, "55b54b45a53935a44a259529059158518349439509339248428148417048408238328138318038308226026206124214"
				+ "112013103002");
		define(9, "559459358538549059448258528158517347437508048247427337407146416236326135315036306225025124214204"
				+ "113013103003");
		define(10, "77b67b76b57b75b66b47a74a56a65a37a73a46a55b54b63a27972964a07a70962945a35a06953a44a17871836926925a"
				+ "52a15951934a43a168618608059509249429339049148418408238328038137317307227126216026206114013103001");
		define(11, "77a67a76a75a66a47a74a57b55b56a65a37973946945a54a35a53a278728649079717178708368638608449259529059"
				+ "158627268068167617518348508439339248428148418048408237327136316037307226215124025205113013103002");
		define(12, "77a67a769579759669479749659568378739559278728468648178718079709368638458548448069059267627617168"
				+ "608358538258528157517347437508048247427147336416236326407037306135315225124214025205004113013103");
		define(13, "fejfcjfdiedhffgefgdfgeegcfgdegbfgfbgcegdcgafhe9hecfddffagcdgbefebf9fff9feafbdfdbf8fff8fccfaeg9eg"
				+ "8ef7fg7egf7edaeadfbcfcbff6f6fee8e5fe9ded9ef5ee7eacebbe4fef4ecafe6ff3e3fd8ded8e2fdf2d6ee9ce0fdc9e"
				+ "5eeabd7ded7e4edc8ed6e3edb9d9beaae1fcf1cf0cbade5de4d8cd6dde3de2c2ed0ed1ece1ce0d5ddd5d7cdc7d4dd8bd"
				+ "b8dd4d9ada9d6cdc6c3dcd3d7bd2dcd2c1dcb7c5cdc5d99d7adc3ca7d97d4bcd1b0dcd0c8aca8c4ccc4c6bcb6c3cb2cb"
				+ "c2b5bbb5c89c1cbc1b98c0ccc0bb4c6aca6c79c3bbb3b88c5ac2bba5c69ca4b78c87c94b77c76cb2a1bab1a0bbb0b96b"
				+ "4ab3aba3b59b95b2aaa2a1aaa1a0ab68ba0a86b49b93a39b58b85b67b29a92a57b75b38a83a66b47b74b56b65b73b199"
				+ "91909a90a48a84a72a46b64b28982918937a27a17971955a07a70a36a63a45a54a26a62a35a818089809169619069609"
				+ "53a44a259529059158518349439509249429339148417048408238328137317037307227126216026206114014103001");
		define(15, "ffdefdfeddfdeecfddcfdfcddededdbfdfbccedecdddcafcfacbecebccdcdcc9fcf9ceacbdcdbc8fcf8cccc9ece9c7fc"
				+ "f7cadcdacbcc6fcaed0fdcbbf6b8ece8c5fc9dcf5b7ebe7bacbcabbbbd9c8dc4fbf4b3fbf3bd8be6b2fbf2b6ecf0c1fb"
				+ "f1b9cbc9b5ebabbbabe5b7dbd7b4ebe4b8cbc8b3eb6dbd6be3b9bbb9b2ebaabe2b1ebe1b0ece0c5dbd5b7cbc7b4db8bb"
				+ "d4ab8b9aba9b6cbc6b3dbd3ad2a2db0db1da7bab7ad1a5cbd0bc5a8aaa8a4cac4a6bab6a99b0cb3cac3a7aaa7aa6ac0b"
				+ "0bbc292ca5bab5a1ca89a98ac1a4bab4a6aa3ba79ab3997a88a2ba5aab29a5a1bab19b0a69a96a4aaa4a78a87a3aaa39"
				+ "5999592a9a291a9a190aaa0a68986949994939993977a09a589859299679769929918199909489849579759389839669"
				+ "479288828188818749089809569659379739469278728648178558718079709368638458548268628168069609358617"
				+ "538448257527157517058508347437247427337416147047236326407037136316306225125215025205113014104003");
		define(16, "efbfebdfbfdbcfbfcbbfbfbbafafab9fbf9bf8b8fa7faf7a6faf6aff85faf5a4f9f49f39f093facegechddhdefe9feag"
				+ "d9geeeedfebfbeecdedcfdbfaeecceadfdaf7efacfcaec9f7df5eebddf282f90f91f8f189edbcecbe8eee8e9dee7ebbe"
				+ "8ded8e6eee6d9cdabebaee5ed7e4ede4e8cec8d3ed6ddd6e9beb9eaaee1dd4db8ea9e7bdb7ed0ee3c0ede0d5ddd5d7cd"
				+ "c7d4dd8bd9ad6cdc6d3dd5cdc5d0dc8ada8d99d4cdb6d7ad3cc5bd89d1ccc0c98d79de2b2ec1ecd3c2dcd2cd1c3bc97d"
				+ "88d1dbc4c6bcc3ca7c2cbc2cb5cc1c0cc4bcb4c6aca6cb3b5aca5c2bbb2b1bbb1b0bcb0c69c96c4aca4c78c87ca3b3ac"
				+ "59c2ab95c68ca1b86c77c94b49c57c67ba2a1aa0aba0b39b93b58b85b29a92a76b09b19a91a90b48b84b75b38b83b66b"
				+ "28b82a47b74b18a81a80a08b56b37a73a65b46b27a72a64b55b07a17971970a36a63a45a54a26a62916961906a60a539"
				+ "35a44a259529518159059349439509249429339148418049409238328137317038308227126216026206114014103001");
		define(24, "ef8fe8df8fd8cf8fc8bf8fb8fa7af89f8f97f878f87f8f776f7f675f7f574f7f473f7f372f7f27f171f8f080f9eebdeb"
				+ "edbcebecbddbbebebbcdbdcbaebeabbdbdbbccb9ebe9badbdabbcbcbb8ebe8b9dbd9b7ebe7bacbff4cabbbb8dbd8b0ec"
				+ "e0c0dbe6a6eb9cbc9a5eabaae5aabb7dbd7ae4a8cac8a4eb2eb3ea6dad6ae3a9bab9aaaae2a1eae1a5dad5a7cac7a4da"
				+ "8bab8ad4a9aaa9a6cac6a3dad3a2dad2a1da7bab7ad1a5cac5a8aaa8a99a4cac4a6bab6ad0b0cb3cac3a7aaa7a2cac2a"
				+ "5bab5a1ca89a98ac1a4bac0b0bb3bab0b0ab1aab496aaa6a79a97aa0b09b90ab398892ba5aab29a5a1bab1a69a969a49"
				+ "4aa78a8793a9a395999592a9a29a19689869779499949399939589859299679769929199919489849579759389839669"
				+ "28982918947974981908a80a56965917907a70a738379279728468648558718368638458548268628168618069609358"
				+ "538448258528158059509517348438247427337147417048408237327136316037307226125215026206114014104004");

		for (int i = 0; i < LINBITS.length; i++) {
			Layer3HuffmanCode base = CODES[i < 8 ? 16 : 24];
			CODES[16 + i] = new Layer3HuffmanCode(base.size, LINBITS[i], base.words, base.lengths);
		}
	}

	/** One more than the largest value the table codes without extra bits. */
	private final int size;

	/** Number of extra bits that follow a value of {@link #ESCAPE}, or 0. */
	private final int linbits;

	/** The code word of each pair, indexed by {@code first * size + second}. */
	private final int[] words;

	/** The length of each code word, indexed as {@link #words}. */
	private final int[] lengths;

	/**
	 * Creates a table.
	 *
	 * @param size    one more than the largest value coded without extra bits
	 * @param linbits the number of extra bits
	 * @param words   the code words
	 * @param lengths their lengths
	 */
	private Layer3HuffmanCode(int size, int linbits, int[] words, int[] lengths) {
		this.size = size;
		this.linbits = linbits;
		this.words = words;
		this.lengths = lengths;
	}

	/**
	 * Defines a table without extra bits from its words in increasing order.
	 *
	 * @param table the table's number
	 * @param text  its words, as the class describes
	 */
	private static void define(int table, String text) {
		int count = text.length() / 3;
		int size = (int) Math.round(Math.sqrt(count));
		int[] words = new int[count];
		int[] lengths = new int[count];
		int next = 0;

		for (int i = 0; i < count; i++) {
			int pair = Character.digit(text.charAt(3 * i), 36) * size + Character.digit(text.charAt(3 * i + 1), 36);
			int length = Character.digit(text.charAt(3 * i + 2), 36);
			words[pair] = next >>> (24 - length);
			lengths[pair] = length;
			next += 1 << (24 - length);
		}

		if (next != 1 << 24) throw new IllegalStateException("Table " + table + " is not a complete code");
		CODES[table] = new Layer3HuffmanCode(size, 0, words, lengths);
	}

	/**
	 * Returns a table.
	 *
	 * @param table the table's number
	 * @return the table, or null if the standard defines none with that number
	 */
	static Layer3HuffmanCode table(int table) { return CODES[table]; }

	/**
	 * Returns the largest value the table codes.
	 *
	 * @return the largest magnitude
	 */
	int maximum() { return size - 1 + (1 << linbits) - 1; }

	/**
	 * Returns how many bits a pair takes, with its signs.
	 *
	 * @param x the first value
	 * @param y the second value
	 * @return the length in bits
	 */
	int length(int x, int y) {
		int a = Math.min(Math.abs(x), size - 1);
		int b = Math.min(Math.abs(y), size - 1);
		return lengths[a * size + b] + extra(a) + extra(b);
	}

	/**
	 * Returns how many bits follow the word for one of its values.
	 *
	 * @param coded the value as the word codes it
	 * @return the number of extra bits and the sign bit
	 */
	private int extra(int coded) {
		return (coded == ESCAPE ? linbits : 0) + (coded == 0 ? 0 : 1);
	}

	/**
	 * Writes a pair.
	 *
	 * @param out the destination
	 * @param x   the first value
	 * @param y   the second value
	 */
	void write(BitWriter out, int x, int y) {
		int pair = Math.min(Math.abs(x), size - 1) * size + Math.min(Math.abs(y), size - 1);
		out.write(words[pair], lengths[pair]);

		for (int value : new int[] { x, y }) {
			if (Math.abs(value) >= ESCAPE) out.write(Math.abs(value) - ESCAPE, linbits);
			if (value != 0) out.write(value < 0 ? 1 : 0, 1);
		}
	}

	/**
	 * Writes four values of magnitude at most 1.
	 *
	 * @param out    the destination
	 * @param tableB whether to use table B, whose words all have 4 bits, rather than table A
	 * @param values the array holding the values
	 * @param offset the index of the first
	 */
	static void writeQuad(BitWriter out, boolean tableB, int[] values, int offset) {
		int magnitudes = 0;
		for (int i = 0; i < 4; i++) magnitudes = 2 * magnitudes + Math.abs(values[offset + i]);

		if (tableB) {
			out.write(15 - magnitudes, 4);
		} else {
			out.write(QUAD_WORDS[magnitudes], QUAD_LENGTHS[magnitudes]);
		}

		for (int i = 0; i < 4; i++) {
			if (values[offset + i] != 0) out.write(values[offset + i] < 0 ? 1 : 0, 1);
		}
	}
}
