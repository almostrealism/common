package org.almostrealism.ml.tokenization;

import org.almostrealism.ml.Tokenizer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Abstract base class for byte-level BPE (Byte Pair Encoding) tokenizers.
 *
 * <p>This class implements the complete tokenization pipeline used by modern language models
 * like GPT-2, Llama, Qwen, and others. Byte-level BPE operates on UTF-8 byte sequences
 * rather than characters, allowing it to handle any text including rare Unicode characters.</p>
 *
 * <h2>Tokenization Pipeline</h2>
 * <ol>
 *   <li><strong>Pre-tokenization:</strong> Split text into segments (words, punctuation, etc.)</li>
 *   <li><strong>Byte-level encoding:</strong> Convert each segment's UTF-8 bytes to Unicode characters</li>
 *   <li><strong>BPE merging:</strong> Iteratively merge character pairs according to learned rules</li>
 *   <li><strong>Token ID lookup:</strong> Map final tokens to vocabulary IDs</li>
 * </ol>
 *
 * <h2>Subclass Requirements</h2>
 * <p>Subclasses must provide:</p>
 * <ul>
 *   <li><strong>Vocabulary:</strong> Token string to ID mapping via {@link #vocabMap} and {@link #vocab}</li>
 *   <li><strong>BPE merges:</strong> Pair to merged token mapping via {@link #bpeMerges}</li>
 *   <li><strong>Special tokens:</strong> Override {@link #getBOSToken()}, {@link #getEOSToken()}, etc.</li>
 * </ul>
 *
 * <h2>Usage Example</h2>
 * <pre>{@code
 * class Qwen3Tokenizer extends ByteLevelBPETokenizer {
 *     public Qwen3Tokenizer(String tokenizerPath) throws IOException {
 *         super(new RegexPreTokenizer());
 *         loadVocabulary(tokenizerPath);
 *         loadMerges(mergesPath);
 *     }
 *
 *     protected int getBOSToken() { return 151643; }
 *     protected int getEOSToken() { return 151645; }
 *     // ...
 * }
 *
 * // Use the tokenizer
 * int[] tokens = tokenizer.encode("Hello, world!", true);
 * String decoded = tokenizer.decode(tokens);
 * }</pre>
 *
 * <h2>Relationship to {@link Tokenizer}</h2>
 * <p>A byte-level BPE tokenizer <em>is a</em> {@link Tokenizer}: converting text to and from a
 * sequence of integer token ids is exactly the {@code Tokenizer} contract. This class satisfies
 * that contract once, for every subclass, by adapting its own {@code int[]}-valued pipeline to the
 * {@code long[]}-valued {@link Tokenizer#encodeAsLong(String)} / {@link Tokenizer#decodeAsLong(long[])}
 * methods. The richer {@link #encode(String, boolean)} entry point (with its special-token flag)
 * remains available for callers that need it; {@code encodeAsLong} is the special-token-free view the
 * {@code Tokenizer} contract defines. Subclasses such as {@link SentencePieceBPETokenizer} and the
 * Qwen3 tokenizer therefore need not restate the relationship.</p>
 *
 * @see PreTokenizer
 * @see ByteLevelEncoder
 * @see RegexPreTokenizer
 * @see Tokenizer
 * @author Michael Murray
 */
public abstract class ByteLevelBPETokenizer implements Tokenizer {

    /** The pre-tokenization strategy used to split input text into segments. */
    protected final PreTokenizer preTokenizer;

    /** Maps token strings to their vocabulary IDs. */
    protected Map<String, Integer> vocabMap;

    /** Array of token strings indexed by vocabulary ID. */
    protected String[] vocab;

    /** BPE merge rules mapping "token1 token2" to "merged_token". */
    protected Map<String, String> bpeMerges;

    /**
     * Added tokens matched against the raw input, content to id. Each occurrence of an added
     * token's content becomes that one id before pre-tokenization and BPE run, exactly as the
     * HuggingFace added vocabulary matches a token that is not normalized. Empty unless a
     * subclass populates it.
     */
    protected Map<String, Integer> addedTokens;

    /**
     * Added tokens matched only in the text that remains once {@link #addedTokens} have been
     * split out, content to id: the HuggingFace added vocabulary matches a normalized token in a
     * second pass. A subclass may populate this only with contents its normalization leaves
     * unchanged, since the match is made against the text before normalization.
     */
    protected Map<String, Integer> normalizedAddedTokens;

    /**
     * Ids of added tokens that are control markers rather than text, such as a chat template's
     * role and modality markers: the HuggingFace added vocabulary flags these {@code special},
     * and {@link #decode(int[])} omits them as it omits BOS, EOS, PAD and UNK. Empty unless a
     * subclass populates it.
     */
    protected Set<Integer> specialAddedTokens;

    /**
     * Creates a byte-level BPE tokenizer with the given pre-tokenization strategy.
     *
     * <p>The tokenizer is initialized with empty vocabulary and merge maps.
     * Subclasses must populate these during construction.</p>
     *
     * @param preTokenizer Pre-tokenization strategy for splitting input text
     */
    public ByteLevelBPETokenizer(PreTokenizer preTokenizer) {
        this.preTokenizer = preTokenizer;
        this.vocabMap = new HashMap<>();
        this.vocab = new String[0];
        this.bpeMerges = new HashMap<>();
        this.addedTokens = new HashMap<>();
        this.normalizedAddedTokens = new HashMap<>();
        this.specialAddedTokens = new HashSet<>();
    }

    /**
     * Encode text to token IDs.
     *
     * @param text Input text
     * @param addSpecialTokens Whether to add BOS/EOS tokens
     * @return Array of token IDs
     */
    public int[] encode(String text, boolean addSpecialTokens) {
        List<Integer> tokenIds = new ArrayList<>();

        if (addSpecialTokens) {
            int bosToken = getBOSToken();
            if (bosToken >= 0) {
                tokenIds.add(bosToken);
            }
        }

        // Step 0: Split out added tokens, raw ones first and then normalized ones
        splitAddedTokens(text, addedTokens, tokenIds,
                piece -> splitAddedTokens(piece, normalizedAddedTokens, tokenIds,
                        rest -> encodeText(rest, tokenIds)));

        if (addSpecialTokens) {
            int eosToken = getEOSToken();
            if (eosToken >= 0) {
                tokenIds.add(eosToken);
            }
        }

        // Convert to array
        int[] result = new int[tokenIds.size()];
        for (int i = 0; i < tokenIds.size(); i++) {
            result[i] = tokenIds.get(i);
        }

        return result;
    }

    /**
     * Encodes text to token ids as a {@code long} array, without adding special tokens.
     *
     * <p>This is the {@link Tokenizer#encodeAsLong(String)} view of {@link #encode(String, boolean)}:
     * it runs the full BPE pipeline with {@code addSpecialTokens = false} and widens the resulting
     * {@code int} ids to {@code long}. A caller that wants beginning- or end-of-sequence tokens uses
     * {@link #encode(String, boolean)} directly.</p>
     *
     * @param text the text to encode
     * @return the token ids
     */
    @Override
    public long[] encodeAsLong(String text) {
        int[] tokens = encode(text, false);

        long[] result = new long[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            result[i] = tokens[i];
        }

        return result;
    }

    /**
     * Decodes {@code long} token ids. An id outside the {@code int} range cannot name a vocabulary
     * entry, so it is mapped to {@code -1} and ignored by {@link #decode(int[])} like any other
     * invalid id, rather than narrowed by a cast that could wrap it onto a real token.
     *
     * @param tokens the token ids to decode
     * @return the decoded text
     */
    @Override
    public String decodeAsLong(long[] tokens) {
        int[] ids = new int[tokens.length];
        for (int i = 0; i < tokens.length; i++) {
            long id = tokens[i];
            ids[i] = id < Integer.MIN_VALUE || id > Integer.MAX_VALUE ? -1 : (int) id;
        }

        return decode(ids);
    }

    /**
     * Pre-tokenizes and BPE-encodes text that contains no added token, appending its ids.
     *
     * @param text     the text
     * @param tokenIds the destination
     */
    protected void encodeText(String text, List<Integer> tokenIds) {
        // Step 1: Pre-tokenize
        List<String> segments = preTokenizer.preTokenize(text);

        // Step 2 & 3: For each segment, byte-level encode and apply BPE
        for (String segment : segments) {
            List<String> tokens = applyBPEMerges(toSymbols(segment));

            // Convert to token IDs
            for (String token : tokens) {
                Integer tokenId = vocabMap.get(token);
                if (tokenId == null) {
                    // Unknown token - use UNK or first token as fallback
                    tokenId = getUNKToken();
                }
                tokenIds.add(tokenId);
            }
        }
    }

    /**
     * Splits text around occurrences of added tokens. Scanning left to right, the longest added
     * token starting at the earliest position is taken -- the leftmost-longest rule the
     * HuggingFace added vocabulary uses -- and its id is appended; each non-empty stretch between
     * matches is handed to {@code remainder}. With no added tokens the whole text is handed on
     * unchanged.
     *
     * <p>Candidates are indexed by their first character and, within a character, ordered longest
     * first, so each input position is compared only against the tokens that can begin there and
     * the leftmost-longest match is the first one found. The comparison uses
     * {@link String#regionMatches(int, String, int, int)} rather than a per-length substring, so
     * matching costs the input length plus the actual candidate lengths examined, not every prefix
     * substring of the window -- a long accepted token no longer makes a non-matching input scan
     * quadratically or allocate throwaway substrings.</p>
     *
     * @param text      the text to split
     * @param tokens    added-token content to id; contents must be non-empty
     * @param tokenIds  the destination for matched ids, shared with {@code remainder}
     * @param remainder encodes a stretch that contains none of {@code tokens}
     */
    protected static void splitAddedTokens(String text, Map<String, Integer> tokens,
                                           List<Integer> tokenIds, Consumer<String> remainder) {
        if (tokens.isEmpty()) {
            remainder.accept(text);
            return;
        }

        Map<Character, List<String>> byFirstChar = new HashMap<>();
        for (String content : tokens.keySet()) {
            byFirstChar.computeIfAbsent(content.charAt(0), c -> new ArrayList<>()).add(content);
        }
        for (List<String> candidates : byFirstChar.values()) {
            candidates.sort((a, b) -> Integer.compare(b.length(), a.length()));
        }

        int start = 0;
        int i = 0;
        while (i < text.length()) {
            String match = null;
            List<String> candidates = byFirstChar.get(text.charAt(i));
            if (candidates != null) {
                for (String content : candidates) {
                    if (i + content.length() <= text.length()
                            && text.regionMatches(i, content, 0, content.length())) {
                        match = content;
                        break;
                    }
                }
            }

            if (match == null) {
                i++;
                continue;
            }

            if (i > start) remainder.accept(text.substring(start, i));
            tokenIds.add(tokens.get(match));
            i += match.length();
            start = i;
        }

        if (start < text.length()) remainder.accept(text.substring(start));
    }

    /**
     * Converts one pre-tokenized segment into the symbols that BPE merging starts from.
     *
     * <p>This is the step where tokenizer families differ. A byte-level tokenizer maps the
     * segment through {@link ByteLevelEncoder} so that every byte becomes a printable
     * character, and merges over those characters; a SentencePiece-style tokenizer instead
     * marks word boundaries and falls back to byte tokens only for characters its vocabulary
     * does not contain. The merge algorithm itself is identical either way, so a subclass
     * that overrides this and {@link #fromSymbols(List)} inherits everything else.</p>
     *
     * @param segment one segment produced by the pre-tokenizer
     * @return the initial symbols, in order
     */
    protected List<String> toSymbols(String segment) {
        String encoded = ByteLevelEncoder.encode(segment);

        List<String> symbols = new ArrayList<>();
        for (int i = 0; i < encoded.length(); i++) {
            symbols.add(String.valueOf(encoded.charAt(i)));
        }

        return symbols;
    }

    /**
     * Converts the vocabulary strings of a token sequence back into text, reversing
     * {@link #toSymbols(String)}.
     *
     * <p>The tokens are passed individually rather than pre-concatenated so a subclass whose
     * decoding depends on where one token ends and the next begins -- a SentencePiece-style
     * tokenizer folds a run of {@code <0xNN>} tokens only when each is a whole byte token -- can
     * honor those boundaries. The byte-level default has no such dependency and concatenates
     * them.</p>
     *
     * @param tokens the vocabulary strings of the token sequence, in order
     * @return the decoded text
     */
    protected String fromSymbols(List<String> tokens) {
        StringBuilder encoded = new StringBuilder();
        for (String token : tokens) {
            encoded.append(token);
        }

        return ByteLevelEncoder.decode(encoded.toString());
    }

    /**
     * Applies BPE merges to a list of tokens.
     *
     * <p>This method iteratively merges adjacent token pairs. At each step it finds the adjacent
     * pair with the best (lowest) {@link #getMergePriority(String, String) merge priority},
     * taking the leftmost on a tie, and replaces it with the concatenation of the two tokens.
     * This continues until no adjacent pair merges.</p>
     *
     * @param tokens List of single-character or previously-merged tokens
     * @return List of tokens after all applicable merges have been applied
     */
    protected List<String> applyBPEMerges(List<String> tokens) {
        if (tokens.size() <= 1) {
            return tokens;
        }

        while (true) {
            // Find the highest priority merge
            int bestIdx = -1;
            int bestPriority = Integer.MAX_VALUE;

            for (int i = 0; i < tokens.size() - 1; i++) {
                int priority = getMergePriority(tokens.get(i), tokens.get(i + 1));
                if (priority < bestPriority) {
                    bestPriority = priority;
                    bestIdx = i;
                }
            }

            // No more merges possible
            if (bestIdx == -1) {
                break;
            }

            // Apply the best merge
            List<String> newTokens = new ArrayList<>();
            for (int i = 0; i < tokens.size(); i++) {
                if (i == bestIdx) {
                    newTokens.add(tokens.get(i) + tokens.get(i + 1));
                } else if (i != bestIdx + 1) {
                    newTokens.add(tokens.get(i));
                }
            }
            tokens = newTokens;
        }

        return tokens;
    }

    /**
     * The priority of merging two adjacent tokens into their concatenation, lower being merged
     * first, or {@link Integer#MAX_VALUE} when the pair does not merge.
     *
     * <p>The default reads the learned merge list: a pair merges when {@link #bpeMerges} holds it,
     * with the priority {@link #getMergePriority(String)} gives it. A tokenizer whose vocabulary
     * ranks are themselves the merge order (a tiktoken encoding, where a pair merges when its
     * concatenation is a vocabulary token, and the token's rank is the priority) overrides this
     * instead of materializing a merge list.</p>
     *
     * @param left  the left token
     * @param right the right token
     * @return the merge priority, or {@link Integer#MAX_VALUE} if the pair does not merge
     */
    protected int getMergePriority(String left, String right) {
        String pair = left + " " + right;
        return bpeMerges.containsKey(pair) ? getMergePriority(pair) : Integer.MAX_VALUE;
    }

    /**
     * Decode token IDs to text.
     *
     * @param tokenIds Array of token IDs
     * @return Decoded text
     */
    public String decode(int[] tokenIds) {
        List<String> tokens = new ArrayList<>();

        for (int tokenId : tokenIds) {
            // Skip special tokens
            if (isSpecialToken(tokenId)) {
                continue;
            }

            if (tokenId >= 0 && tokenId < vocab.length && vocab[tokenId] != null) {
                tokens.add(vocab[tokenId]);
            }
        }

        return fromSymbols(tokens);
    }

    /**
     * Returns the priority of a merge rule.
     *
     * <p>Lower values indicate higher priority. Merges learned earlier during
     * BPE training have lower indices and should be applied first. Subclasses
     * should override this to return the actual priority from the merges file.</p>
     *
     * @param pair The merge pair in format "token1 token2"
     * @return The priority (lower = higher priority), or 0 if using default priority
     */
    protected int getMergePriority(String pair) {
        // Default: all merges have equal priority
        return 0;
    }

    /**
     * Checks if a token ID is a special token (BOS, EOS, PAD, UNK, or one of the
     * {@link #specialAddedTokens}).
     *
     * <p>Special tokens are typically skipped during decoding to produce clean text output.</p>
     *
     * @param tokenId The token ID to check
     * @return true if the token is a special token, false otherwise
     */
    protected boolean isSpecialToken(int tokenId) {
        return tokenId == getBOSToken() ||
               tokenId == getEOSToken() ||
               tokenId == getPADToken() ||
               tokenId == getUNKToken() ||
               specialAddedTokens.contains(tokenId);
    }

    // Abstract methods for subclasses to implement

    /**
     * Returns the BOS (beginning of sequence) token ID.
     *
     * @return The BOS token ID, or -1 if this tokenizer doesn't use a BOS token
     */
    protected abstract int getBOSToken();

    /**
     * Returns the EOS (end of sequence) token ID.
     *
     * @return The EOS token ID, or -1 if this tokenizer doesn't use an EOS token
     */
    protected abstract int getEOSToken();

    /**
     * Returns the PAD (padding) token ID.
     *
     * @return The PAD token ID, or -1 if this tokenizer doesn't use padding
     */
    protected abstract int getPADToken();

    /**
     * Returns the UNK (unknown) token ID for handling out-of-vocabulary tokens.
     *
     * @return The UNK token ID, typically 0 or a designated special token
     */
    protected abstract int getUNKToken();

    // Getters

    /**
     * Returns the vocabulary as an array of token strings.
     *
     * @return Array where index i contains the string for token ID i
     */
    public String[] getVocab() {
        return vocab;
    }

    /**
     * Returns the size of the vocabulary.
     *
     * @return Number of tokens in the vocabulary
     */
    public int getVocabSize() {
        return vocab.length;
    }

    /**
     * Returns the pre-tokenizer used by this tokenizer.
     *
     * @return The pre-tokenization strategy
     */
    public PreTokenizer getPreTokenizer() {
        return preTokenizer;
    }
}
