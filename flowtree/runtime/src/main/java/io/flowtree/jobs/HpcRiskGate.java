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

package io.flowtree.jobs;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Cheap, deterministic risk gate that decides whether a changed Java class is worth an
 * {@link HpcDesignReviewRule} review, and which of the project's HPC design rules the review should
 * test it against.
 *
 * <p>The gate reads only what the branch wrote: the lines it added to the class, whether the class
 * is new, and the class's current source. It makes no model call and touches neither git nor the
 * file system, so it is a pure function of its inputs. A class that fires no signal costs nothing
 * more; a class that fires one is reviewed against the rules its signals name
 * ({@link Signal#rules()}).</p>
 *
 * <p>Like {@link ObjectOrientedRiskGate} it errs toward flagging. A false positive costs part of a
 * review session; a false negative lets a violation the owner has rejected again and again reach
 * the pull request. Each signal is a call shape the owner has objected to: a device or memory
 * provider taken from {@code Hardware} and data moved onto it, an evaluation below the top of the
 * call stack, a host loop over collection elements, Java arithmetic over tensor values, manual
 * isolation, a {@code Features} mixin instantiated instead of implemented, a new type or a method
 * beside an existing one of the same name, and a skip added to a test.</p>
 *
 * <p>The CI merge gate ({@code tools/ci/hpc_review_gate.py}) reads these patterns from this source
 * and compiles them with ASCII classes, so a pattern must mean the same in both. Word edges are
 * therefore written as {@code (?<!\w)} and {@code (?!\w)} where they can be: before JDK 19 Java's
 * {@code \b} treats a non-ASCII letter as a word character although {@code \w} does not, so a call
 * next to one ({@code éProcess.isolated(x)}) would otherwise be flagged by one side and not the other.
 * The gate compiles a {@code \b} with Unicode word edges to match Java's; {@code RETURN} keeps it.</p>
 *
 * @see HpcDesignReviewRule
 */
class HpcRiskGate {

    /**
     * A shape the gate recognises in a changed class, with the rules (by their slug in
     * {@link HpcDesignRuleCatalogue}) a review of that shape must test.
     */
    enum Signal {

        /** A device, context or memory provider is obtained, or data is moved between memory providers. */
        DEVICE_CHOICE("device, context or memory provider chosen, or data moved to a memory provider",
                "no-device-choice"),

        /** A producer or evaluable is evaluated, or a compiled operation run, inside the class. */
        EVALUATION("evaluate() or get().run() below the top of the call stack",
                "no-evaluation-below-top", "optimizer-decides-kernels"),

        /** Collection elements are read or written one at a time in a host loop. */
        HOST_ELEMENT_LOOP("element-wise toDouble/setMem/toArray loop over collection data",
                "no-host-staging", "no-java-tensor-math"),

        /** A value read from a collection takes part in Java arithmetic. */
        JAVA_TENSOR_ARITHMETIC("Java arithmetic on values read from a collection",
                "no-java-tensor-math"),

        /** A process is isolated by hand rather than by the optimizer. */
        MANUAL_ISOLATION("Process.isolated or isolate() called by hand",
                "optimizer-decides-kernels"),

        /** A Features mixin is instantiated through getInstance() instead of implemented. */
        FEATURES_INSTANCE("Features getInstance() instead of implementing the mixin",
                "features-implemented"),

        /** The class is new on this branch; it may carry a responsibility an existing type carries. */
        PARALLEL_TYPE("new type that may duplicate an existing one",
                "no-parallel-type"),

        /** An added method shares its name, or nearly its name, with a method the class already declares. */
        PARALLEL_METHOD("new method next to an existing method of the same or a similar name",
                "no-parallel-method"),

        /** A test gained an assumption, a disabling annotation, a skipping property or an environment-keyed return. */
        TEST_SKIP("skip, Assume or disabling annotation added to a test",
                "tests-report-truth");

        /** Human-readable description used in logs and prompts. */
        private final String description;

        /** The slugs of the rules a review of this shape must test. */
        private final List<String> rules;

        /**
         * @param description the human-readable description
         * @param rules       the slugs of the rules the signal touches
         */
        Signal(String description, String... rules) {
            this.description = description;
            this.rules = List.of(rules);
        }

        /**
         * Returns this signal's human-readable description.
         *
         * @return the description
         */
        String description() { return description; }

        /**
         * Returns the slugs of the rules a review of this shape must test.
         *
         * @return rule slugs, as named in the rules catalogue
         */
        List<String> rules() { return rules; }
    }

    /**
     * The rule every flagged class is tested against whatever its signals: a branch that avoided an
     * existing operation instead of fixing it is the shape behind most of the other violations.
     */
    static final String ALWAYS_APPLICABLE_RULE = "fix-the-defect";

    /** Obtaining a context or memory provider, or moving data between memory providers. */
    private static final Pattern DEVICE_CHOICE = Pattern.compile(
            "\\.(?:getComputeContext|getDataContext|getKernelMemoryProvider|getNativeBufferMemoryProvider)\\s*\\("
                    + "|(?<!\\w)moveTo\\w*Memory\\s*\\(|\\.reallocate\\s*\\(");

    /** A call that evaluates a producer or evaluable, or runs a compiled operation. */
    private static final Pattern EVALUATION = Pattern.compile(
            "\\.(?:evaluate|evaluateExplicit)\\s*\\(|\\.get\\(\\s*\\)\\s*\\.run\\(\\s*\\)");

    /** A call that reads or writes collection data on the host one element or array at a time. */
    private static final Pattern HOST_ACCESS = Pattern.compile(
            "\\.(?:toDouble|toFloat|setMem|toArray|doubleStream)\\s*\\(");

    /** The opening of a host loop. */
    private static final Pattern LOOP = Pattern.compile(
            "(?<!\\w)for\\s*\\(|(?<!\\w)while\\s*\\(|(?<!\\w)IntStream\\.|\\.forEach\\s*\\(");

    /**
     * How many earlier added lines an enclosing construct's opening (a loop, or an environment-keyed
     * guard) may sit on and still enclose a host access or a {@code return}.
     */
    private static final int LOOP_REACH = 3;

    /** A call that reads one value out of a collection. */
    private static final Pattern HOST_READ = Pattern.compile("\\.(?:toDouble|toFloat|valueAt)\\s*\\(");

    /** Placeholder that stands in for a host read, its arguments removed, while arithmetic is sought. */
    private static final String READ_MARK = ".HOST_READ";

    /**
     * Java arithmetic: a compound assignment, a binary operator, or a {@code Math} function. A binary
     * {@code +} or {@code -} is recognised spaced ({@code a - b}) or unspaced after an operand
     * ({@code a-b}), but not as an increment, a decrement, or a lambda arrow.
     */
    private static final Pattern ARITHMETIC = Pattern.compile(
            "[-+*/%]=|(?<![-+*/=<>!&|(,])\\s*[*/%](?![=*/])|\\s[-+]\\s|(?<=[\\w)\\]])[-+](?![-+=>])"
                    + "|(?<!\\w)Math\\.\\w+\\s*\\(");

    /** Manual isolation, including through a static import. */
    private static final Pattern MANUAL_ISOLATION = Pattern.compile(
            "(?<!\\w)Process\\s*(?:\\.|::)\\s*isolated(?!\\w)|(?<![\\w.])isolated\\s*\\(|\\.isolate\\s*\\(\\s*\\)");

    /** A {@code Features} mixin obtained as an instance. */
    private static final Pattern FEATURES_INSTANCE = Pattern.compile("(?<!\\w)\\w*Features\\s*\\.\\s*getInstance\\s*\\(");

    /** A test skip: an assumption, a disabling annotation, a skipping property or an environment-keyed return. */
    private static final Pattern TEST_SKIP = Pattern.compile(
            "(?<!\\w)Assume\\s*\\.|(?<!\\w)Assumptions\\s*\\.|(?<!\\w)assume(?:True|False|NotNull|That|NoException)\\s*\\("
                    + "|@Disabled(?!\\w)|@Ignore(?!\\w)"
                    + "|(?<!\\w)(?:knownIssue|highMemory|excludeProfiles|audioDeviceRequired)\\s*="
                    + "|(?<!\\w)getenv\\s*\\(.*(?<!\\w)return(?!\\w)|(?<!\\w)getProperty\\s*\\(.*(?<!\\w)return(?!\\w)");

    /** A condition that probes the environment or a system property, opening a guard a later line may return from. */
    private static final Pattern ENVIRONMENT_GUARD = Pattern.compile(
            "(?<!\\w)if\\s*\\(.*(?<!\\w)(?:getenv|getProperty)\\s*\\(");

    /** A {@code return} statement. */
    private static final Pattern RETURN = Pattern.compile("\\breturn\\b");

    /** A method declaration with at least one modifier; captures the method's name. */
    private static final Pattern METHOD_DECLARATION = Pattern.compile(
            "^(?:@\\w+(?:\\([^)]*\\))?\\s+)*(?:(?:public|protected|private|static|final|abstract|synchronized|default)\\s+)+"
                    + "(?:<[^>]*>\\s+)?[\\w.$<>\\[\\]?, ]+\\s+(\\w+)\\s*\\(");

    /** A string literal, whose contents are never read as code. */
    private static final Pattern STRING_LITERAL = Pattern.compile("\"(?:[^\"\\\\]|\\\\.)*\"");

    /** The shortest name that a longer method name extending it is taken to be a variant of. */
    private static final int MIN_PREFIX_NAME = 5;

    /** The shortest pair of names whose small edit distance marks them as variants of one another. */
    private static final int MIN_SIMILAR_NAME = 8;

    /** The largest edit distance between two names taken to be variants of one another. */
    private static final int MAX_NAME_DISTANCE = 3;

    /**
     * Reports which HPC signals a changed class fires.
     *
     * @param testSource whether the class is a test source; a test is checked only for skips, since
     *                   a test method is the top of the call stack where evaluation belongs
     * @param newClass   whether the class is new on the branch
     * @param addedLines the lines the branch added, with the unified-diff {@code +} removed
     * @param content    the class's current full source, or {@code null} when it cannot be read
     * @return the signals that fired, in {@link Signal} declaration order; empty when none did
     */
    EnumSet<Signal> evaluate(boolean testSource, boolean newClass, List<String> addedLines, String content) {
        EnumSet<Signal> signals = EnumSet.noneOf(Signal.class);
        List<String> code = codeLines(addedLines);
        if (testSource) {
            for (String line : code) {
                if (TEST_SKIP.matcher(line).find()) signals.add(Signal.TEST_SKIP);
            }
            for (int i = 0; i < code.size(); i++) {
                if (RETURN.matcher(code.get(i)).find() && precededBy(code, i, ENVIRONMENT_GUARD)) {
                    signals.add(Signal.TEST_SKIP);
                }
            }
            return signals;
        }

        if (newClass) signals.add(Signal.PARALLEL_TYPE);
        for (int i = 0; i < code.size(); i++) {
            String line = code.get(i);
            if (DEVICE_CHOICE.matcher(line).find()) signals.add(Signal.DEVICE_CHOICE);
            if (EVALUATION.matcher(line).find()) signals.add(Signal.EVALUATION);
            if (HOST_ACCESS.matcher(line).find() && precededBy(code, i, LOOP)) signals.add(Signal.HOST_ELEMENT_LOOP);
            if (hasTensorArithmetic(line)) signals.add(Signal.JAVA_TENSOR_ARITHMETIC);
            if (MANUAL_ISOLATION.matcher(line).find()) signals.add(Signal.MANUAL_ISOLATION);
            if (FEATURES_INSTANCE.matcher(line).find()) signals.add(Signal.FEATURES_INSTANCE);
        }
        if (!newClass && hasParallelMethod(code, content)) signals.add(Signal.PARALLEL_METHOD);
        return signals;
    }

    /**
     * Returns the slugs of the rules a review of the given signals must test: each signal's rules and
     * {@link #ALWAYS_APPLICABLE_RULE}, or nothing when no signal fired.
     *
     * @param signals the signals that fired
     * @return rule slugs, in signal order, without duplicates
     */
    static Set<String> rulesFor(Set<Signal> signals) {
        Set<String> rules = new LinkedHashSet<>();
        if (signals.isEmpty()) return rules;
        for (Signal signal : signals) rules.addAll(signal.rules());
        rules.add(ALWAYS_APPLICABLE_RULE);
        return rules;
    }

    /**
     * Reduces added lines to the code they carry: string literals emptied, line comments removed,
     * and lines that are wholly comment or blank dropped.
     *
     * @param addedLines the lines the branch added
     * @return the code of each line that carries any, in order
     */
    private static List<String> codeLines(List<String> addedLines) {
        List<String> code = new ArrayList<>();
        if (addedLines == null) return code;
        for (String line : addedLines) {
            String trimmed = line.trim();
            if (trimmed.startsWith("*") || trimmed.startsWith("/*") || trimmed.startsWith("//")) continue;
            String stripped = STRING_LITERAL.matcher(trimmed).replaceAll("\"\"");
            int comment = stripped.indexOf("//");
            if (comment >= 0) stripped = stripped.substring(0, comment);
            stripped = stripped.trim();
            if (!stripped.isEmpty()) code.add(stripped);
        }
        return code;
    }

    /**
     * Returns whether a line sits within reach of an added line that opens a construct enclosing it:
     * a host access inside a loop, or a {@code return} inside an environment-keyed guard, where the
     * opening and the enclosed statement are commonly written on separate lines.
     *
     * @param code    the added code lines
     * @param index   the line holding the enclosed statement
     * @param opening the pattern of the enclosing construct's opening
     * @return whether that line, or one of the {@link #LOOP_REACH} added lines before it, matches {@code opening}
     */
    private static boolean precededBy(List<String> code, int index, Pattern opening) {
        for (int i = Math.max(0, index - LOOP_REACH); i <= index; i++) {
            if (opening.matcher(code.get(i)).find()) return true;
        }
        return false;
    }

    /**
     * Reports whether a line computes in Java with a value it read from a collection: each host read
     * is replaced, arguments and all, by a placeholder (so index arithmetic inside the call is not
     * mistaken for arithmetic on the value), and the rest of the line is searched for an operator.
     *
     * @param line one line of code
     * @return whether a host read takes part in Java arithmetic
     */
    private static boolean hasTensorArithmetic(String line) {
        if (!HOST_READ.matcher(line).find()) return false;
        StringBuilder reduced = new StringBuilder();
        int from = 0;
        Matcher read = HOST_READ.matcher(line);
        while (read.find(from)) {
            reduced.append(line, from, read.start()).append(READ_MARK);
            from = closingParenthesis(line, read.end() - 1) + 1;
            if (from > line.length()) break;
        }
        if (from < line.length()) reduced.append(line.substring(from));
        return ARITHMETIC.matcher(reduced).find();
    }

    /**
     * Returns the index of the parenthesis that closes the one at {@code open}.
     *
     * @param line the line
     * @param open the index of an opening parenthesis
     * @return the index of the parenthesis that closes it, or the line's last index when it is unclosed
     */
    private static int closingParenthesis(String line, int open) {
        int depth = 0;
        for (int i = open; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        return line.length() - 1;
    }

    /**
     * Reports whether an added method sits next to an existing method of the class that it may
     * re-express: one with the same name (an overload), one whose name extends or is extended by it,
     * or one whose name differs from it by a few characters.
     *
     * @param code    the added code lines
     * @param content the class's current full source, or {@code null}
     * @return whether a parallel method was found
     */
    private static boolean hasParallelMethod(List<String> code, String content) {
        if (content == null) return false;
        List<String> declared = new ArrayList<>();
        for (String line : content.split("\n")) {
            Matcher m = METHOD_DECLARATION.matcher(line.trim());
            if (m.find()) declared.add(m.group(1));
        }
        for (String line : code) {
            Matcher m = METHOD_DECLARATION.matcher(line);
            if (!m.find()) continue;
            String added = m.group(1);
            int sameName = 0;
            for (String other : declared) {
                if (other.equals(added)) {
                    if (++sameName > 1) return true;
                } else if (isVariant(added, other)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Returns whether two method names are variants of one another.
     *
     * @param a a method name
     * @param b another method name
     * @return whether one name extends the other, or the two differ by only a few characters
     */
    private static boolean isVariant(String a, String b) {
        String shorter = a.length() <= b.length() ? a : b;
        String longer = shorter == a ? b : a;
        if (shorter.length() >= MIN_PREFIX_NAME && longer.startsWith(shorter)) return true;
        return shorter.length() >= MIN_SIMILAR_NAME && distance(a, b) <= MAX_NAME_DISTANCE;
    }

    /**
     * Returns the Levenshtein edit distance between two strings.
     *
     * @param a a string
     * @param b another string
     * @return the Levenshtein edit distance between them
     */
    private static int distance(String a, String b) {
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];
        for (int j = 0; j <= b.length(); j++) previous[j] = j;
        for (int i = 1; i <= a.length(); i++) {
            current[0] = i;
            for (int j = 1; j <= b.length(); j++) {
                int substitution = previous[j - 1] + (a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1);
                current[j] = Math.min(substitution, Math.min(previous[j], current[j - 1]) + 1);
            }
            int[] swap = previous;
            previous = current;
            current = swap;
        }
        return previous[b.length()];
    }
}
