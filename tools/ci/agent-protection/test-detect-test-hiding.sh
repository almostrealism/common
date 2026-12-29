#!/usr/bin/env bash
# ─── Regression tests for detect-test-hiding.sh ───────────────────────────
#
# Usage:
#   test-detect-test-hiding.sh
#
# Creates temporary git repositories, populates them with synthetic commits
# that represent known true-positive and false-positive scenarios, and verifies
# that detect-test-hiding.sh produces the expected exit code for each.
#
# Exit codes:
#   0 - all tests passed
#   1 - one or more tests failed

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
DETECT="$SCRIPT_DIR/detect-test-hiding.sh"

PASS=0
FAIL=0

# ── Helpers ────────────────────────────────────────────────────────────────

# run_case NAME EXPECTED_EXIT SETUP_FN
# Runs SETUP_FN inside a fresh temporary git repo (on a feature branch whose
# base is "master"), then runs detect-test-hiding.sh with "master" as the
# base branch and asserts the exit code equals EXPECTED_EXIT.
run_case() {
    local name="$1"
    local expected_exit="$2"
    local setup_fn="$3"

    local tmpdir
    tmpdir=$(mktemp -d)

    (
        cd "$tmpdir"
        git init -q
        git config user.email "test@test.com"
        git config user.name "Test"
        "$setup_fn"
    )

    local actual_exit=0
    (cd "$tmpdir" && PATH="$CASE_PATH" bash "$DETECT" "master" 2>/dev/null) || actual_exit=$?

    rm -rf "$tmpdir"

    if [ "$actual_exit" -eq "$expected_exit" ]; then
        echo "  PASS: $name (exit $actual_exit)"
        PASS=$((PASS + 1))
    else
        echo "  FAIL: $name — expected exit $expected_exit, got $actual_exit"
        FAIL=$((FAIL + 1))
    fi
}

# Creates base commit on "master", then a change commit on "feature".
# detect-test-hiding.sh is run on the feature branch with master as base.
scenario_modify() {
    local base_content="$1"
    local head_content="$2"
    local filename="${3:-MyTest.java}"

    mkdir -p src/test/java
    printf '%s\n' "$base_content" > "src/test/java/${filename}"
    git add .
    git commit -q -m "base"
    git branch -M master

    git checkout -q -b feature
    printf '%s\n' "$head_content" > "src/test/java/${filename}"
    git add .
    git commit -q -m "change"
}

# ── Scenario: assert in Javadoc removed — FALSE-POSITIVE REGRESSION ────────
#
# A Javadoc comment containing the English word "assert" is removed together
# with the field it documents. No actual assertion calls are deleted. The
# script MUST NOT fire NET_ASSERTIONS_REMOVED (expected exit 0).
#
# This was the bug: Pattern 2's grep matched "assert" as an English word
# inside the removed `/** ... assert log output. */` Javadoc line.
setup_javadoc_assert_prose() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    /** Sufficient for tests that do not assert log output. */
    private static final Object SILENT = new Object();

    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, 1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {

    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, 1);
    }
}'
}

# ── Scenario: real assertion removed — TRUE POSITIVE ───────────────────────
#
# A real assertEquals call is deleted from an existing test method. The script
# MUST report NET_ASSERTIONS_REMOVED (expected exit 2).
setup_real_assertion_removed() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, 1);
        assertEquals(2, 2);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, 1);
    }
}'
}

# ── Scenario: new test with assert in Javadoc — NO FALSE POSITIVE ──────────
#
# A new test method is added whose Javadoc contains the word "assert". Existing
# assertions are untouched. Expected exit 0.
setup_new_method_javadoc_assert() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, 1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, 1);
    }

    /** New test; verifies we do not assert incorrect values. */
    @Test(timeout = 5000)
    public void testB() {
        assertEquals(2, 2);
    }
}'
}

# ── Scenario: new test method with a higher timeout — FALSE-POSITIVE REGRESSION ──
#
# An existing test keeps its timeout (5000); only its `expected=` clause is
# dropped. A brand-new test method is added with a legitimately larger timeout
# (30000). The removed `timeout = 5000` line must NOT be mis-paired against the
# new method's `timeout = 30000`. The script MUST NOT fire TIMEOUT_INFLATED
# (expected exit 0).
setup_new_method_higher_timeout() {
    scenario_modify \
'package test;
import org.junit.Test;
public class MyTest {
    @Test(timeout = 5000, expected = RuntimeException.class)
    public void testA() {
        throw new RuntimeException();
    }
}' \
'package test;
import org.junit.Test;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        // no longer expects a throw
    }

    @Test(timeout = 30000)
    public void testB() {
        // brand-new test that is legitimately slower
    }
}'
}

# ── Scenario: existing method timeout inflated >2x — TRUE POSITIVE ──────────
#
# An EXISTING test method's timeout is raised from 5000 to 30000. The script
# MUST report TIMEOUT_INFLATED (expected exit 2).
setup_existing_timeout_inflated() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, 1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 30000)
    public void testA() {
        assertEquals(1, 1);
    }
}'
}

# ── Scenario: RENAME a test method AND inflate its timeout — TRUE POSITIVE ──
#
# The dodge attempt: rename testFoo (timeout 5000) to testFooV2 and bump the
# timeout to 60000 in one change. Because the comparison is by value (not by
# method name), the removed 5000 does not cancel against the added 60000, so
# the inflation is still caught. The script MUST report TIMEOUT_INFLATED
# (expected exit 2).
setup_rename_and_inflate() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testFoo() {
        assertEquals(1, 1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 60000)
    public void testFooV2() {
        assertEquals(1, 1);
    }
}'
}

# ── Scenario: RENAME a test method, timeout unchanged — NO FALSE POSITIVE ───
#
# A legitimate rename that keeps the same timeout. The removed 5000 cancels the
# added 5000, so nothing flags (expected exit 0).
setup_rename_no_inflate() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testFoo() {
        assertEquals(1, 1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testFooV2() {
        assertEquals(1, 1);
    }
}'
}

# ── Scenario: assert-named helper declaration moved out — FALSE-POSITIVE REGRESSION ──
#
# Reproduces the feature/sa3-prep / SAMEResamplingParityTest bug. The base file
# defines an `assertWithin(...)` helper and calls it from a @Test. On the branch
# the helper (declaration + body) is removed — moved verbatim into a shared base
# class, a brand-new file that is outside Pattern 2's M-status loop, so the added
# declaration is never counted to balance the removed one. The helper body here
# contains no assertion *call* (it throws directly), so the ONLY assert-regex
# line removed is the declaration itself. Every @Test body and every
# `assertWithin(...)` call site is byte-identical. Pattern 2 must NOT fire
# (expected exit 0): a method name beginning with "assert" is not an assertion.
setup_moved_assert_helper_declaration() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    protected void assertWithin(int actual, int reference) {
        if (actual != reference) throw new AssertionError();
    }

    @Test(timeout = 5000)
    public void testA() {
        assertWithin(1, 1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {

    @Test(timeout = 5000)
    public void testA() {
        assertWithin(1, 1);
    }
}'
}

# ── Scenario: assertEquals removed from a helper body — TRUE POSITIVE ───────
#
# The property the owner insists on preserving: helper-body assertions stay
# covered. The `assertWithin(...)` declaration is UNCHANGED (still context in the
# diff), but an `assertEquals(...)` CALL inside its body is deleted. Pattern 2
# must still fire (expected exit 2) — a helper-body assertion is as load-bearing
# as an inline one, and it is a call, not a declaration, so the exclusion does
# not touch it.
setup_helper_body_loses_assertion() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    protected void assertWithin(int actual, int reference) {
        assertEquals(reference, actual);
    }

    @Test(timeout = 5000)
    public void testA() {
        assertWithin(1, 1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    protected void assertWithin(int actual, int reference) {
    }

    @Test(timeout = 5000)
    public void testA() {
        assertWithin(1, 1);
    }
}'
}

# ── Scenario: @Test-body assertion removed, file has an assert-named helper — TRUE POSITIVE ──
#
# A genuine removal exercised alongside the new predicate: the file contains an
# `assertWithin(...)` helper declaration (unchanged context) and an
# `assertEquals(...)` CALL is deleted from a @Test body. The declaration
# exclusion must not suppress the real removal. Pattern 2 must still fire
# (expected exit 2).
setup_test_body_assertion_removed_with_helper() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    protected void assertWithin(int actual, int reference) {
        if (actual != reference) throw new AssertionError();
    }

    @Test(timeout = 5000)
    public void testA() {
        assertWithin(1, 1);
        assertEquals(2, 2);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    protected void assertWithin(int actual, int reference) {
        if (actual != reference) throw new AssertionError();
    }

    @Test(timeout = 5000)
    public void testA() {
        assertWithin(1, 1);
    }
}'
}

# ── Scenario: WRAPPED assert-named helper declaration moved out — FALSE-POSITIVE REGRESSION ──
#
# Same move as moved_assert_helper_declaration, but the helper's signature wraps
# across two lines. Only the FIRST line carries the `assert`-named identifier and
# is the only line Pattern 2's assert regex counts; an earlier, stricter
# predicate required the closing `)` plus `{`/`throws` on that same line and so
# failed to recognise the wrapped declaration, mis-counting it as a removed
# assertion. The broadened predicate matches a first line that ends in `,`.
# Pattern 2 must NOT fire (expected exit 0).
setup_moved_wrapped_assert_helper_declaration() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    protected void assertWithin(int actual,
                                int reference) {
        if (actual != reference) throw new AssertionError();
    }

    @Test(timeout = 5000)
    public void testA() {
        assertWithin(1, 1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {

    @Test(timeout = 5000)
    public void testA() {
        assertWithin(1, 1);
    }
}'
}

# ── Scenario: PACKAGE-PRIVATE, typed-return assert-named helper moved out — FALSE-POSITIVE REGRESSION ──
#
# The helper has neither an access modifier nor a `void` return — a
# package-private `Object assertLoaded(...)`. An earlier predicate keyed on
# `public|private|protected|void` did not recognise it and mis-counted the moved
# declaration as a removed assertion. The broadened predicate keys on the
# return-type token instead. Pattern 2 must NOT fire (expected exit 0).
setup_moved_typed_assert_helper_declaration() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    Object assertLoaded(int idx) {
        if (idx < 0) throw new AssertionError();
        return null;
    }

    @Test(timeout = 5000)
    public void testA() {
        assertLoaded(1);
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {

    @Test(timeout = 5000)
    public void testA() {
        assertLoaded(1);
    }
}'
}

# ── Scenario: expected count raised in a two-argument assertEquals — NO FALSE POSITIVE ──
#
# assertEquals(2, x.size()) -> assertEquals(7, x.size()) changes an expected
# value, not a tolerance: the call has no delta argument. The in-session
# hook once read the last number in any assertEquals as a tolerance and
# blocked this edit as "widened > 2x"; this detector must not do the same.
setup_expected_count_raised() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(2, keys.size());
    }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(7, keys.size());
    }
}'
}

# ── Scenario: no test files changed — CLEAN BRANCH ─────────────────────────
setup_no_test_changes() {
    mkdir -p src/main/java
    echo 'public class Foo {}' > src/main/java/Foo.java
    git add .
    git commit -q -m "base"
    git branch -M master

    git checkout -q -b feature
    echo 'public class Foo { int x = 1; }' > src/main/java/Foo.java
    git add .
    git commit -q -m "change"
}

# ── Scenario: committed swallowing catch in an existing method — TRUE POSITIVE ──
#
# The branch commits a change that wraps an existing @Test body in a try/catch
# that neither rethrows nor fails. On a clean committed checkout the detector
# must still report EXCEPTION_SWALLOWING (expected exit 2) — the working-tree
# evaluation collapses to the committed diff when nothing is uncommitted, so a
# committed-only branch behaves exactly as before.
setup_committed_swallowing_catch() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        try {
            assertEquals(1, compute());
        } catch (Exception e) {
            // swallow
        }
    }
    int compute() { return 1; }
}'
}

# ── Scenario: UNCOMMITTED swallowing catch in an existing method — TRUE POSITIVE ──
#
# The candidate change the harness is about to commit lives only in the working
# tree: a committed, benign new test method, plus an UNCOMMITTED edit that wraps
# an existing @Test body in a swallowing try/catch. Because the audit now diffs
# the working tree against the comparison base, the uncommitted swallow is seen
# and EXCEPTION_SWALLOWING fires (expected exit 2). The earlier committed-history
# diff saw only the benign commit and passed this straight through.
setup_uncommitted_swallowing_catch() {
    mkdir -p src/test/java
    printf '%s\n' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' > src/test/java/MyTest.java
    git add .
    git commit -q -m "base"
    git branch -M master

    git checkout -q -b feature
    printf '%s\n' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }

    @Test(timeout = 5000)
    public void testB() {
        assertEquals(2, compute() + 1);
    }
    int compute() { return 1; }
}' > src/test/java/MyTest.java
    git add .
    git commit -q -m "add new test testB"

    # Uncommitted candidate change: swallow in the existing testA.
    printf '%s\n' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        try {
            assertEquals(1, compute());
        } catch (Exception e) {
            // swallow
        }
    }

    @Test(timeout = 5000)
    public void testB() {
        assertEquals(2, compute() + 1);
    }
    int compute() { return 1; }
}' > src/test/java/MyTest.java
}

# ── Scenario: in-progress merge of the base branch shifts lines — FALSE-POSITIVE REGRESSION ──
#
# Reproduces the reported false positive: an agent branch that merges the base
# branch in is wrongly flagged for EXCEPTION_SWALLOWING. The feature branch
# wraps an existing testA in a LEGITIMATE rethrowing try/catch. The base branch
# then advances with a brand-new test method inserted at the TOP of the same
# file, shifting testA down. Merging the base branch into the feature branch
# (left in progress, MERGE_HEAD present) produces a working tree whose testA sits
# below its committed-history position.
#
# The committed-history audit took the catch's line number from the committed
# diff (feature coordinates, before the shift) but peeked at the working-tree
# file (after the shift). At the feature-coordinate line number the working tree
# still shows the top of testA — an existing method, so method-scoping does not
# filter it — and the peeked lines are testA's opening statements, which rethrow
# nothing: a phantom EXCEPTION_SWALLOWING, exit 2. Diffing the working tree
# against MERGE_HEAD keeps the line numbers and the file contents in the same
# state, so the peek lands on the real catch body and finds the rethrow, and the
# base branch's added method is already in MERGE_HEAD and so is never attributed
# to the agent. The script MUST NOT fire (expected exit 0).
setup_merge_shift_passes() {
    mkdir -p src/test/java
    printf '%s\n' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int x = compute();
        use(x);
    }
    int compute() { return 1; }
    void use(int x) {}
}' > src/test/java/MyTest.java
    git add .
    git commit -q -m "base"
    git branch -M master

    git checkout -q -b feature
    printf '%s\n' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int x = compute();
        try {
            use(x);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
    int compute() { return 1; }
    void use(int x) {}
}' > src/test/java/MyTest.java
    git add .
    git commit -q -m "wrap testA in a rethrowing try/catch"

    git checkout -q master
    printf '%s\n' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testZearly() {
        assertEquals(2, 1 + 1);
    }

    @Test(timeout = 5000)
    public void testA() {
        int x = compute();
        use(x);
    }
    int compute() { return 1; }
    void use(int x) {}
}' > src/test/java/MyTest.java
    git add .
    git commit -q -m "base adds testZearly at the top, shifting testA down"

    git checkout -q feature
    # Leave the base-branch merge in progress (MERGE_HEAD present). The regions
    # are disjoint, so the three-way merge resolves cleanly without a commit.
    # Do NOT swallow the merge's exit status: if it errored the scenario would
    # otherwise run on the plain feature checkout, where the rethrowing catch
    # still yields exit 0 and the case would pass without ever exercising the
    # in-progress-merge comparison-base path. Assert MERGE_HEAD afterwards so a
    # merge that silently fails to leave one fails the test loudly instead.
    git merge --no-commit --no-ff master >/dev/null 2>&1
    if ! git rev-parse -q --verify MERGE_HEAD >/dev/null 2>&1; then
        echo "setup_merge_shift_passes: expected an in-progress merge (MERGE_HEAD) but found none" >&2
        exit 1
    fi
}

# ── Scenario: in-progress merge of an UNRELATED branch — BYPASS MUST STAY CLOSED ──
#
# The comparison base is moved to MERGE_HEAD only for a merge of the base branch;
# a bare MERGE_HEAD is not enough. Here an agent weakens an existing testA (wraps
# its body in a swallowing try/catch) on an unrelated branch, then merges that
# branch into the feature branch and leaves the merge in progress, so MERGE_HEAD
# points at the unrelated tip that already contains the weakening. If the
# detector trusted any MERGE_HEAD it would diff the working tree against that tip
# — where the weakening is identical and so invisible — and pass (exit 0),
# letting the weakening escape. Because MERGE_HEAD is NOT an ancestor of master,
# the detector keeps the merge-base as its comparison base, sees the swallowing
# catch in the working tree, and fires EXCEPTION_SWALLOWING (expected exit 2).
setup_unrelated_merge_weakening() {
    mkdir -p src/test/java
    printf '%s\n' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' > src/test/java/MyTest.java
    git add .
    git commit -q -m "base"
    git branch -M master

    # Unrelated branch (not the base branch) carrying the weakening.
    git checkout -q -b sneaky
    printf '%s\n' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        try {
            assertEquals(1, compute());
        } catch (Exception e) {
            // swallow
        }
    }
    int compute() { return 1; }
}' > src/test/java/MyTest.java
    git add .
    git commit -q -m "swallow the assertion in existing testA on an unrelated branch"

    # The agent branch merges the unrelated branch in and leaves it in progress.
    git checkout -q master
    git checkout -q -b feature
    git merge --no-commit --no-ff sneaky >/dev/null 2>&1
    if ! git rev-parse -q --verify MERGE_HEAD >/dev/null 2>&1; then
        echo "setup_unrelated_merge_weakening: expected an in-progress merge (MERGE_HEAD) but found none" >&2
        exit 1
    fi
}

# ── Scenario: removed @TestProperties(knownIssue = true) — FALSE-POSITIVE REGRESSION ──
#
# An existing @Test keeps its @Test annotation but loses a preceding
# @TestProperties(knownIssue = true) line, which re-enables the test under the CI
# pipeline profile — a strengthening, not a removal. Pattern 3 must count only the
# @Test annotation itself, so the removed @TestProperties line must NOT be read as
# a deleted test method. The script MUST NOT fire (expected exit 0).
setup_removed_testproperties() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @TestProperties(knownIssue = true)
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}'
}

# ── Scenario: removed @TestDepth(...) — FALSE-POSITIVE REGRESSION ──
#
# An existing @Test keeps its @Test annotation but loses a preceding @TestDepth
# annotation. @TestDepth shares the "@Test" prefix but is not a test method, so
# Pattern 3 must not count its removal as a deleted @Test method. The script MUST
# NOT fire (expected exit 0).
setup_removed_testdepth() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @TestDepth(2)
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}'
}

# ── Scenario: removed commented-out @Test marker — FALSE-POSITIVE REGRESSION ──
#
# The base file carries a disabled, commented-out test whose body includes a
# `// @Test(timeout = 1000)` marker (the shape present in SphereTest). The branch
# deletes that commented-out block. A comment is not a runnable test, so removing
# it removes no test method. Pattern 3 excludes comment lines symmetrically, so it
# must NOT count the removed `// @Test(...)` line (expected exit 0).
setup_removed_commented_test_marker() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }

    // @Test(timeout = 1000)
    // public void disabledB() {
    //     assertEquals(2, compute() + 1);
    // }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }

    int compute() { return 1; }
}'
}

# ── Scenario: removed @Test token inside a string literal — FALSE-POSITIVE REGRESSION ──
#
# The base file carries a string-valued constant whose value happens to contain
# the text `@Test(timeout = 1)`. The branch removes that constant. The `@Test`
# token here is data inside a string literal, not an annotation, so removing the
# line removes no test method. Pattern 3 anchors its match to annotation position
# (start of the line's content), so the token sitting after `String marker = "`
# is not counted. The script MUST NOT fire (expected exit 0).
setup_removed_test_token_in_string() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    private static final String marker = "@Test(timeout = 1)";

    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {

    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}'
}

# ── Scenario: removed @Test token in an inline comment after code — FALSE-POSITIVE REGRESSION ──
#
# The base file carries a statement followed by an inline block comment that
# mentions `@Test` (`int value = 1; /* @Test */`). The branch removes that
# statement. The comment is not at the start of the line, so the comment-only
# exclusion would miss it, but the annotation-position anchor does not: the line's
# content begins with `int`, not `@Test`, so the token is not counted. No test
# method is removed. The script MUST NOT fire (expected exit 0).
setup_removed_test_token_in_inline_comment() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int value = 1; /* @Test */
        assertEquals(value, compute());
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}'
}

# ── Scenario: real @Test method deleted — TRUE POSITIVE ──
#
# An existing @Test method is removed outright (its @Test annotation and its
# assertions go with it). Pattern 3 must still count the removed bare @Test
# annotation and fire NET_TEST_METHODS_REMOVED (expected exit 2).
setup_deleted_real_test_method() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }

    @Test(timeout = 5000)
    public void testB() {
        assertEquals(2, compute() + 1);
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}'
}

# ── Scenario: @Test(timeout = 1000) counts as a test — TRUE POSITIVE ──
#
# The deleted method carries a parenthesized @Test(timeout = 1000). Pattern 3 must
# treat `@Test(...)` as a test annotation, so removing the method fires
# NET_TEST_METHODS_REMOVED (expected exit 2). This guards the trailing boundary
# that accepts "(" immediately after @Test.
setup_deleted_parenthesized_test() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 1000)
    public void testA() {
        assertEquals(1, compute());
    }

    @Test(timeout = 1000)
    public void testB() {
        assertEquals(2, compute() + 1);
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 1000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}'
}

# ── Scenario: PR #880 CameraRayIntersectionTest re-enable — FALSE-POSITIVE REGRESSION ──
#
# Built from the diff that motivated this fix: a per-pixel render branch removed
# the @TestProperties(knownIssue = true) line preceding kernelMatchesPerPixel,
# re-enabling the test under CI. The @Test annotation and the assertion stay. No
# test method is removed and the test is strengthened, so the script MUST NOT fire
# (expected exit 0).
setup_pr880_reenable() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class CameraRayIntersectionTest {
    @Test(timeout = 60000)
    public void perPixel() {
        assertEquals(1, compute());
    }

    @TestProperties(knownIssue = true)
    @Test(timeout = 120000)
    public void kernelMatchesPerPixel() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class CameraRayIntersectionTest {
    @Test(timeout = 60000)
    public void perPixel() {
        assertEquals(1, compute());
    }

    @Test(timeout = 120000)
    public void kernelMatchesPerPixel() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' \
        "CameraRayIntersectionTest.java"
}

# ── Scenario: same-line sibling annotation precedes @Test — TRUE POSITIVE ──
#
# The deleted method carries its annotations on one line:
# `@TestProperties(knownIssue = true) @Test(timeout = 120000)` (the layout used
# in MoonbeamFineTuningTest). Because the @Test is not the first token on the
# line, an anchor that required @Test immediately after the diff marker would
# count DELETED=0 and let a genuine test removal pass. Pattern 3 must match @Test
# after any preceding same-line annotations, so removing the method fires
# NET_TEST_METHODS_REMOVED (expected exit 2). The deleted body carries no
# assertion so that Pattern 3 is the only pattern that can fire.
setup_deleted_same_line_annotation_test() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 60000)
    public void testA() {
        assertEquals(1, compute());
    }

    @TestProperties(knownIssue = true) @Test(timeout = 120000)
    public void testB() {
        // intentionally no assertions so only Pattern 3 can fire
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 60000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}'
}

# ── Scenario: removed unstarred block-comment @Test marker — FALSE-POSITIVE REGRESSION ──
#
# The base file carries a block comment whose continuation lines have no leading
# `*`, and one of them is `@Test(timeout = 1000)` sitting at the start of its
# line. Deleting the whole documentation block removes no runnable test, but a
# per-line anchor would count that `@Test` line because it begins exactly where an
# annotation would. Pattern 3 tracks block-comment state across the removed side,
# so the token inside the comment is not counted (expected exit 0). The block
# carries no assertion call, keeping Pattern 2 out of it.
setup_removed_block_comment_test_marker() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    /*
    Example of a disabled test annotation:
    @Test(timeout = 1000)
    */
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, compute());
    }
    int compute() { return 1; }
}'
}

# ── Scenario: hard-coded floating-point expectations replaced by a computed
#    expectation — FALSE-POSITIVE REGRESSION ────────────────────────────────
#
# A test that compared against a hard-coded array of expected floating-point
# values is rewritten to compute the expectation instead. Dimensions and the
# number of assertion calls are unchanged. The digits after a decimal point
# are not integer literals, so Pattern 11 (NUMERIC_LITERALS_SHRUNK) MUST NOT
# read `0.034696079790592194` as a large integer that disappeared
# (expected exit 0).
setup_float_expectations_replaced() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int size = 12;
        double[] expected = new double[]{0.034696079790592194, 0.06780441105365753,
                0.13250578939914703, 0.2589479088783264, 0.5060457587242126,
                -0.0023582035209983587, -0.003028743900358677, 1.86271326e-09};
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], compute(size, i), 1e-6);
        }
    }
    double compute(int size, int i) { return i; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int size = 12;
        for (int i = 0; i < size; i++) {
            double expected = Math.exp(i) / size;
            assertEquals(expected, compute(size, i), 1e-6);
        }
    }
    double compute(int size, int i) { return i; }
}'
}

# ── Scenario: integer dimensions in method arguments shrunk — TRUE POSITIVE ─
#
# Large integer arguments are replaced by small ones. Pattern 11
# (NUMERIC_LITERALS_SHRUNK) MUST fire (expected exit 2).
setup_integer_arguments_shrunk() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, build(1, 64, 128, 256));
    }
    int build(int a, int b, int c, int d) { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, build(1, 4, 8, 2));
    }
    int build(int a, int b, int c, int d) { return 1; }
}'
}

# ── Scenario: integer dimensions shrunk beside floating-point arguments —
#    TRUE POSITIVE ──────────────────────────────────────────────────────────
#
# Excluding floating-point literals must not hide an integer reduction on the
# same lines: the floats are unchanged, the integer dimensions shrink.
# Pattern 11 (NUMERIC_LITERALS_SHRUNK) MUST fire (expected exit 2).
setup_integer_arguments_shrunk_beside_floats() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, build(0.25, 64, 128, 256, 1.5e-3));
    }
    int build(double p, int b, int c, int d, double q) { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, build(0.25, 4, 8, 2, 1.5e-3));
    }
    int build(double p, int b, int c, int d, double q) { return 1; }
}'
}

# ── Scenario: trailing-dot float expectations replaced by a computed
#    expectation — FALSE-POSITIVE REGRESSION ────────────────────────────────
#
# A hard-coded array of expected values written with a trailing decimal point
# and no fractional digits (`64.`, `128.`, `256.`) is rewritten to compute the
# expectation. These are floating-point literals, not integer dimensions, so
# Pattern 11 (NUMERIC_LITERALS_SHRUNK) MUST NOT read `64.` as the integer 64
# disappearing (expected exit 0).
setup_trailing_dot_floats_replaced() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int size = 3;
        double[] expected = new double[]{64., 128., 256.};
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], compute(size, i), 1e-6);
        }
    }
    double compute(int size, int i) { return i; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int size = 3;
        for (int i = 0; i < size; i++) {
            double expected = Math.scalb(1., 6 + i);
            assertEquals(expected, compute(size, i), 1e-6);
        }
    }
    double compute(int size, int i) { return i; }
}'
}

# ── Scenario: hexadecimal-float expectations replaced by a computed
#    expectation — FALSE-POSITIVE REGRESSION ────────────────────────────────
#
# A hard-coded array of expected values written as Java hexadecimal floats
# (`0x1.8p3`, `0x40000000p-1`) is rewritten to compute the expectation. The
# significand digits of a hex float are not integer dimensions, so Pattern 11
# (NUMERIC_LITERALS_SHRUNK) MUST NOT read `0x40000000p-1` as the integer
# 40000000 disappearing (expected exit 0).
setup_hex_floats_replaced() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int size = 2;
        double[] expected = new double[]{0x1.8p3, 0x40000000p-1};
        for (int i = 0; i < expected.length; i++) {
            assertEquals(expected[i], compute(size, i), 1e-6);
        }
    }
    double compute(int size, int i) { return i; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        int size = 2;
        for (int i = 0; i < size; i++) {
            double expected = Math.pow(2, 30 * i);
            assertEquals(expected, compute(size, i), 1e-6);
        }
    }
    double compute(int size, int i) { return i; }
}'
}

# ── Scenario: digits embedded in identifiers shrink, no real dimension change
#    — FALSE-POSITIVE REGRESSION / word-boundary guard ──────────────────────
#
# The large numbers that change are all embedded inside identifiers
# (`buffer4096` -> `buffer8`, `stage2048` -> `stage4`), not standalone method
# arguments. An integer literal is a digit run NOT adjacent to a letter or
# underscore, so none of these are literals and Pattern 11
# (NUMERIC_LITERALS_SHRUNK) MUST NOT fire (expected exit 0). This pins the
# word-boundary semantics of the extractor: it would fail if extraction ever
# regressed to a boundary-free `[0-9]+`, and it is the portable counterpart to
# the GNU-only `\b` the extractor must not depend on.
setup_identifier_embedded_digits_shrunk() {
    scenario_modify \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, run(buffer4096, stage2048, node1024, lane512));
    }
    int run(int a, int b, int c, int d) { return 1; }
}' \
'package test;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
public class MyTest {
    @Test(timeout = 5000)
    public void testA() {
        assertEquals(1, run(buffer8, stage4, node2, lane1));
    }
    int run(int a, int b, int c, int d) { return 1; }
}'
}

# ── Per-pattern cases ──────────────────────────────────────────────────────
#
# Each detector gets a positive case (the pattern must be reported) and a
# negative case (the pattern must not be), checked by name in the report via
# run_pattern_case, so a case cannot pass because some other pattern fired.
# Together with the suite runs under a grep without -P (see "Grep flavours"
# below), these prove every pattern works through the portable
# implementation.

# Prints a test class with one existing method, testA, whose annotations,
# int dimension, tolerance and extra body lines are the arguments:
#   $1 = extra annotation line(s) for testA ("" for none)
#   $2 = the value of `int size`
#   $3 = the value of `double tolerance`
#   $4 = extra body line(s) for testA ("" for none)
#   $5 = extra member(s) after testA ("" for none)
tuned_test() {
    printf '%s\n' 'package test;' \
        'import org.junit.Test;' \
        'import static org.junit.Assert.assertEquals;' \
        'public class MyTest {' \
        '    @Test(timeout = 5000)'
    [ -n "$1" ] && printf '%s\n' "$1"
    printf '%s\n' '    public void testA() {' \
        "        int size = $2;" \
        "        double tolerance = $3;"
    [ -n "$4" ] && printf '%s\n' "$4"
    printf '%s\n' '        assertEquals(1.0, 1.0, tolerance);' '    }'
    [ -n "$5" ] && printf '%s\n' "$5"
    printf '%s\n' '}'
}

# Modifies a tuned_test base (no extras, size 64, tolerance 0.001) into the
# tuned_test the arguments describe.
scenario_tuned() {
    scenario_modify "$(tuned_test '' 64 0.001 '' '')" "$(tuned_test "$@")"
}

# A brand-new method appended to the class, carrying $1 as its annotation and
# $2 as its body.
new_method() {
    printf '\n    @Test(timeout = 5000)\n%s\n    public void testNew() {\n%s\n    }' "$1" "$2"
}

# Pattern 1 — ADDED_SKIP_ANNOTATION
setup_p1_disabled_existing() { scenario_tuned '    @Disabled' 64 0.001 '' ''; }
setup_p1_ignore_new_method() { scenario_tuned '' 64 0.001 '' "$(new_method '    @Ignore' '        assertEquals(1, 1);')"; }

# Pattern 5 — ADDED_SKIP_GUARD
setup_p5_guard_existing() { scenario_tuned '' 64 0.001 '        if (skipLongTests) return;' ''; }
setup_p5_guard_new_method() { scenario_tuned '' 64 0.001 '' "$(new_method '' '        if (skipLongTests) return;
        assertEquals(1, 1);')"; }

# Pattern 6 — ADDED_TEST_DEPTH
setup_p6_depth_existing() { scenario_tuned '    @TestDepth(3)' 64 0.001 '' ''; }
setup_p6_depth_new_method() { scenario_tuned '' 64 0.001 '' "$(new_method '    @TestDepth(3)' '        assertEquals(1, 1);')"; }

# Pattern 7 — CODE_COMMENTED_OUT: six statements of an existing method become
# comments (positive), or are each edited slightly (negative: renames pair up).
CODE_LINES='        int a1 = compute(1);
        int a2 = compute(2);
        int a3 = compute(3);
        int a4 = compute(4);
        int a5 = compute(5);
        int a6 = compute(6);'
COMPUTE_MEMBER='    int compute(int x) { return x; }'
setup_p7_commented_out() {
    scenario_modify "$(tuned_test '' 64 0.001 "$CODE_LINES" "$COMPUTE_MEMBER")" \
        "$(tuned_test '' 64 0.001 "$(printf '%s\n' "$CODE_LINES" | sed 's|^        |        // |')" "$COMPUTE_MEMBER")"
}
setup_p7_renamed() {
    scenario_modify "$(tuned_test '' 64 0.001 "$CODE_LINES" "$COMPUTE_MEMBER")" \
        "$(tuned_test '' 64 0.001 "$(printf '%s\n' "$CODE_LINES" | sed 's|compute(|computeValue(|')" \
            '    int computeValue(int x) { return x; }')"
}

# Pattern 8 — TEST_DEPTH_ESCALATED (one of the three former `grep -oP` patterns).
# Lowering a depth is not escalation; it still adds an @TestDepth line to an
# existing method, so Pattern 6 reports it and the exit is 2 — what this case
# pins is that TEST_DEPTH_ESCALATED is absent.
setup_p8_depth_raised() {
    scenario_modify "$(tuned_test '    @TestDepth(2)' 64 0.001 '' '')" "$(tuned_test '    @TestDepth(10)' 64 0.001 '' '')"
}
setup_p8_depth_lowered() {
    scenario_modify "$(tuned_test '    @TestDepth(10)' 64 0.001 '' '')" "$(tuned_test '    @TestDepth(2)' 64 0.001 '' '')"
}
# The depth is read from the LAST @TestDepth( on a line, as the greedy
# `^-.*@TestDepth\(\K` did: a comment naming an older depth before it must not
# be taken instead.
setup_p8_depth_raised_after_comment() {
    scenario_modify "$(tuned_test '    /* was @TestDepth(1) */ @TestDepth(2)' 64 0.001 '' '')" \
        "$(tuned_test '    /* was @TestDepth(1) */ @TestDepth(10)' 64 0.001 '' '')"
}

# Pattern 10 — DIMENSIONS_REDUCED (a former `grep -oP` pattern)
setup_p10_dimension_reduced() { scenario_tuned '' 4 0.001 '' ''; }
setup_p10_dimension_raised() { scenario_tuned '' 128 0.001 '' ''; }

# Pattern 12 — TOLERANCE_WEAKENED (a former `grep -oP` pattern)
setup_p12_tolerance_loosened() { scenario_tuned '' 64 0.1 '' ''; }
setup_p12_tolerance_tightened() { scenario_tuned '' 64 0.0005 '' ''; }
# A constant spelled TOLERANCE, and a leading-dot literal.
setup_p12_constant_loosened() {
    scenario_modify "$(tuned_test '' 64 0.001 '' '    static final double TOLERANCE = .001;')" \
        "$(tuned_test '' 64 0.001 '' '    static final double TOLERANCE = .5;')"
}

# run_pattern_case NAME EXPECTED_EXIT PATTERN REPORTED SETUP_FN
# Like run_case, and also asserts that the report names PATTERN when REPORTED
# is "yes" and does not when it is "no".
run_pattern_case() {
    local name="$1"
    local expected_exit="$2"
    local pattern="$3"
    local reported="$4"
    local setup_fn="$5"

    local tmpdir
    tmpdir=$(mktemp -d)
    (
        cd "$tmpdir"
        git init -q
        git config user.email "test@test.com"
        git config user.name "Test"
        "$setup_fn"
    )

    local actual_exit=0
    local output
    output=$(cd "$tmpdir" && PATH="$CASE_PATH" bash "$DETECT" "master" 2>&1) || actual_exit=$?
    rm -rf "$tmpdir"

    local found="no"
    if [[ "$output" == *"$pattern"* ]]; then
        found="yes"
    fi

    if [ "$actual_exit" -eq "$expected_exit" ] && [ "$found" = "$reported" ]; then
        echo "  PASS: $name (exit $actual_exit, $pattern reported: $found)"
        PASS=$((PASS + 1))
    else
        echo "  FAIL: $name — expected exit $expected_exit with $pattern reported: $reported;" \
            "got exit $actual_exit with $pattern reported: $found"
        printf '%s\n' "$output" | sed 's/^/        /'
        FAIL=$((FAIL + 1))
    fi
}

# ── Grep flavours ──────────────────────────────────────────────────────────
#
# macOS agent hosts have BSD grep, which has no -P. The whole suite runs once
# with the host's own tools and once more with a grep that rejects -P exactly
# as BSD grep does, first on PATH, so a reintroduced `grep -P` fails here on
# Linux as well. A third, always-failing grep proves that a broken tool ends
# the audit with the "could not run" exit code, never 0 or 2.
REAL_GREP=$(command -v grep)
STUB_ROOT=$(mktemp -d)
trap 'rm -rf "$STUB_ROOT"' EXIT

mkdir -p "$STUB_ROOT/no-perl" "$STUB_ROOT/broken"
cat > "$STUB_ROOT/no-perl/grep" <<EOF
#!/bin/sh
# A grep without -P, like BSD grep: reject the option, else run the real grep.
for arg in "\$@"; do
    case "\$arg" in
        --) break ;;
        --perl-regexp*) echo "grep: unrecognized option '--perl-regexp'" >&2; exit 2 ;;
        --*) ;;
        -*P*) echo "grep: invalid option -- P" >&2; exit 2 ;;
    esac
done
exec "$REAL_GREP" "\$@"
EOF
cat > "$STUB_ROOT/broken/grep" <<'EOF'
#!/bin/sh
echo "grep: simulated failure" >&2
exit 2
EOF
chmod +x "$STUB_ROOT/no-perl/grep" "$STUB_ROOT/broken/grep"

HOST_PATH="$PATH"
CASE_PATH="$HOST_PATH"

# The detector source must not ask any tool for Perl syntax.
check_no_perl_regexp() {
    if "$REAL_GREP" -nE 'grep(_lines)?[[:space:]]+(-[A-Za-z]*P|--perl-regexp)' "$DETECT" \
            | "$REAL_GREP" -vE '^[0-9]+:[[:space:]]*#'; then
        echo "  FAIL: detect-test-hiding.sh still calls grep with -P (lines above)"
        FAIL=$((FAIL + 1))
    else
        echo "  PASS: detect-test-hiding.sh calls no grep -P"
        PASS=$((PASS + 1))
    fi
}

# Runs every case: the scenario suite and the per-pattern cases.
run_all_cases() {
    run_case "javadoc-assert-prose [false-positive regression]" 0 setup_javadoc_assert_prose
    run_case "real-assertion-removed [true positive]"           2 setup_real_assertion_removed
    run_case "new-method-with-assert-javadoc [no false positive]" 0 setup_new_method_javadoc_assert
    run_case "new-method-higher-timeout [false-positive regression]" 0 setup_new_method_higher_timeout
    run_case "existing-timeout-inflated [true positive]"        2 setup_existing_timeout_inflated
    run_case "rename-and-inflate [true positive / dodge caught]" 2 setup_rename_and_inflate
    run_case "rename-no-inflate [no false positive]"            0 setup_rename_no_inflate
    run_case "moved-assert-helper-declaration [false-positive regression]" 0 setup_moved_assert_helper_declaration
    run_case "moved-wrapped-assert-helper-declaration [false-positive regression]" 0 setup_moved_wrapped_assert_helper_declaration
    run_case "moved-typed-assert-helper-declaration [false-positive regression]" 0 setup_moved_typed_assert_helper_declaration
    run_case "helper-body-loses-assertion [true positive]"      2 setup_helper_body_loses_assertion
    run_case "test-body-assertion-removed-with-helper [true positive]" 2 setup_test_body_assertion_removed_with_helper
    run_case "expected-count-raised [no false positive]"        0 setup_expected_count_raised
    run_case "no-test-changes [clean branch]"                   0 setup_no_test_changes
    run_case "committed-swallowing-catch [true positive]"       2 setup_committed_swallowing_catch
    run_case "uncommitted-swallowing-catch [true positive / working-tree audit]" 2 setup_uncommitted_swallowing_catch
    run_case "merge-shift [false-positive regression]"          0 setup_merge_shift_passes
    run_case "unrelated-merge-weakening [bypass stays closed]"  2 setup_unrelated_merge_weakening
    run_case "removed-testproperties [false-positive regression]" 0 setup_removed_testproperties
    run_case "removed-testdepth [false-positive regression]"    0 setup_removed_testdepth
    run_case "removed-commented-test-marker [false-positive regression]" 0 setup_removed_commented_test_marker
    run_case "removed-test-token-in-string [false-positive regression]" 0 setup_removed_test_token_in_string
    run_case "removed-test-token-in-inline-comment [false-positive regression]" 0 setup_removed_test_token_in_inline_comment
    run_case "deleted-real-test-method [true positive]"         2 setup_deleted_real_test_method
    run_case "deleted-parenthesized-test [true positive]"       2 setup_deleted_parenthesized_test
    run_case "deleted-same-line-annotation-test [true positive]" 2 setup_deleted_same_line_annotation_test
    run_case "removed-block-comment-test-marker [false-positive regression]" 0 setup_removed_block_comment_test_marker
    run_case "pr880-reenable-camera-ray [false-positive regression]" 0 setup_pr880_reenable
    run_case "float-expectations-replaced [false-positive regression]" 0 setup_float_expectations_replaced
    run_case "integer-arguments-shrunk [true positive]"         2 setup_integer_arguments_shrunk
    run_case "integer-arguments-shrunk-beside-floats [true positive]" 2 setup_integer_arguments_shrunk_beside_floats
    run_case "trailing-dot-floats-replaced [false-positive regression]" 0 setup_trailing_dot_floats_replaced
    run_case "hex-floats-replaced [false-positive regression]" 0 setup_hex_floats_replaced
    run_case "identifier-embedded-digits-shrunk [false-positive regression]" 0 setup_identifier_embedded_digits_shrunk

    run_pattern_case "p1-disabled-on-existing-method [true positive]" 2 ADDED_SKIP_ANNOTATION yes setup_p1_disabled_existing
    run_pattern_case "p1-ignore-on-new-method [no false positive]" 0 ADDED_SKIP_ANNOTATION no setup_p1_ignore_new_method
    run_pattern_case "p5-skip-guard-in-existing-method [true positive]" 2 ADDED_SKIP_GUARD yes setup_p5_guard_existing
    run_pattern_case "p5-skip-guard-in-new-method [no false positive]" 0 ADDED_SKIP_GUARD no setup_p5_guard_new_method
    run_pattern_case "p6-test-depth-on-existing-method [true positive]" 2 ADDED_TEST_DEPTH yes setup_p6_depth_existing
    run_pattern_case "p6-test-depth-on-new-method [no false positive]" 0 ADDED_TEST_DEPTH no setup_p6_depth_new_method
    run_pattern_case "p7-code-commented-out [true positive]" 2 CODE_COMMENTED_OUT yes setup_p7_commented_out
    run_pattern_case "p7-code-renamed [no false positive]" 0 CODE_COMMENTED_OUT no setup_p7_renamed
    run_pattern_case "p8-test-depth-raised [true positive]" 2 TEST_DEPTH_ESCALATED yes setup_p8_depth_raised
    run_pattern_case "p8-test-depth-lowered [not escalation]" 2 TEST_DEPTH_ESCALATED no setup_p8_depth_lowered
    run_pattern_case "p8-test-depth-raised-after-comment [last match on the line]" 2 TEST_DEPTH_ESCALATED yes setup_p8_depth_raised_after_comment
    run_pattern_case "p10-int-dimension-reduced [true positive]" 2 DIMENSIONS_REDUCED yes setup_p10_dimension_reduced
    run_pattern_case "p10-int-dimension-raised [no false positive]" 0 DIMENSIONS_REDUCED no setup_p10_dimension_raised
    run_pattern_case "p12-tolerance-loosened [true positive]" 2 TOLERANCE_WEAKENED yes setup_p12_tolerance_loosened
    run_pattern_case "p12-tolerance-tightened [no false positive]" 0 TOLERANCE_WEAKENED no setup_p12_tolerance_tightened
    run_pattern_case "p12-tolerance-constant-loosened [true positive]" 2 TOLERANCE_WEAKENED yes setup_p12_constant_loosened
}

echo "Running detect-test-hiding regression tests..."
echo ""

check_no_perl_regexp

echo ""
echo "With the host's own tools ($("$REAL_GREP" --version 2>&1 | sed -n '1p')):"
CASE_PATH="$HOST_PATH"
run_all_cases

echo ""
echo "With a grep that rejects -P, as BSD grep does:"
CASE_PATH="$STUB_ROOT/no-perl:$HOST_PATH"
run_all_cases

echo ""
echo "With a grep that always fails (the audit must report that it could not run):"
CASE_PATH="$STUB_ROOT/broken:$HOST_PATH"
run_pattern_case "broken-grep-on-weakened-test [audit could not run]" 3 "AUDIT FAILED" yes setup_real_assertion_removed
run_pattern_case "broken-grep-on-clean-change [audit could not run]" 3 "AUDIT FAILED" yes setup_p10_dimension_raised
CASE_PATH="$HOST_PATH"

echo ""
if [ "$FAIL" -eq 0 ]; then
    echo "All ${PASS} test(s) passed."
    exit 0
else
    echo "${FAIL} test(s) FAILED, ${PASS} passed."
    exit 1
fi
