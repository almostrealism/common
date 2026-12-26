"""Tests for hpc_review_gate.py, the merge gate over the HPC design review's ledger.

Three groups:

- the rules: the gate reads its patterns from ``HpcRiskGate.java``, refuses a
  rules source that declares anything it does not know, and on the repository's
  own copy flags exactly what ``HpcRiskGateTest`` says the Java gate flags;
- the decision, over scratch git repositories: a settled head, an unresolved
  head, a flagged class no review covered, a job with the review switched off,
  and the bypasses the gate is built to resist;
- the workflow: it runs the target branch's copy and never the head's.
"""

import io
import os
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stdout

_CI_DIR = os.path.dirname(os.path.abspath(__file__))
_REPO_ROOT = os.path.dirname(os.path.dirname(_CI_DIR))
sys.path.insert(0, _CI_DIR)

import hpc_review_gate as gate  # noqa: E402

_RULES = os.path.join(_REPO_ROOT, "flowtree", "runtime", "src", "main", "java", "io", "flowtree", "jobs",
                      "HpcRiskGate.java")
_WORKFLOW = os.path.join(_REPO_ROOT, ".github", "workflows", "pr-target-hpc-review-gate.yaml")
_PARITY = os.path.join(_REPO_ROOT, "flowtree", "runtime", "src", "test", "resources", "io", "flowtree", "jobs",
                       "hpc-gate-parity")

_MAIN = "engine/ml/src/main/java/org/example/Mixer.java"
_TEST = "engine/ml/src/test/java/org/example/MixerTest.java"
_QUIET = "engine/ml/src/main/java/org/example/Quiet.java"


def _read(path):
    with open(path, encoding="utf-8") as handle:
        return handle.read()


class RulesTest(unittest.TestCase):
    """The rules come from the Java source, and only rules this port understands are accepted."""

    def setUp(self):
        self.source = _read(_RULES)

    def test_repository_rules_load(self):
        rules = gate.load_rules(self.source)
        self.assertEqual(set(gate.PATTERNS), set(rules["patterns"]))
        self.assertEqual(set(gate.INTEGERS), set(rules["integers"]))

    def test_an_unknown_pattern_is_refused(self):
        changed = self.source.replace(
            "    /** A {@code return} statement. */",
            '    private static final Pattern NEW_SIGNAL = Pattern.compile("x");\n'
            "    /** A {@code return} statement. */")
        self.assertNotEqual(changed, self.source)
        with self.assertRaisesRegex(gate.GateError, "NEW_SIGNAL"):
            gate.load_rules(changed)

    def test_a_removed_pattern_is_refused(self):
        changed = re.sub(r"private static final Pattern FEATURES_INSTANCE = [^;]*;", "", self.source)
        self.assertNotEqual(changed, self.source)
        with self.assertRaisesRegex(gate.GateError, "FEATURES_INSTANCE"):
            gate.load_rules(changed)

    def test_a_changed_signal_list_is_refused(self):
        changed = self.source.replace("TEST_SKIP(\"skip", "TEST_SKIPPING(\"skip")
        self.assertNotEqual(changed, self.source)
        with self.assertRaisesRegex(gate.GateError, "signals"):
            gate.load_rules(changed)

    def test_a_rule_built_from_a_non_literal_is_refused(self):
        changed = self.source.replace('Pattern.compile("\\\\breturn\\\\b")', "Pattern.compile(RETURN_TEXT)")
        self.assertNotEqual(changed, self.source)
        with self.assertRaises(gate.GateError):
            gate.load_rules(changed)

    def test_a_word_boundary_matches_as_in_java(self):
        rules = gate.load_rules(self.source)
        self.assertTrue(rules["patterns"]["RETURN"].search("if (x) return;"))
        self.assertFalse(rules["patterns"]["RETURN"].search("int \u00e9return = 1;"))
        self.assertEqual("[\\b](?u:\\b)x\\\\b", gate._java_word_edges("[\\b]\\bx\\\\b"))

    def test_string_literal_escapes_are_decoded(self):
        rules = gate.load_rules(self.source.replace(
            'READ_MARK = ', 'READ_MARK = "a\\\\b\\"c" + ', 1))
        self.assertTrue(rules["strings"]["READ_MARK"].startswith('a\\b"c'))

    def test_an_unsupported_escape_is_refused(self):
        with self.assertRaisesRegex(gate.GateError, "unsupported escape"):
            gate.load_rules(self.source.replace('READ_MARK = ', 'READ_MARK = "\\u0041" + ', 1))

    def test_a_source_ending_inside_a_literal_is_refused(self):
        for tail in ('"abc', '"abc\\'):
            with self.subTest(tail=tail):
                with self.assertRaisesRegex(gate.GateError, "unterminated"):
                    gate.load_rules("private static final String READ_MARK = " + tail)

    def test_a_changed_limit_is_read_not_assumed(self):
        changed = self.source.replace("LOOP_REACH = 3;", "LOOP_REACH = 0;")
        risk = gate.RiskGate(gate.load_rules(changed))
        self.assertNotIn("HOST_ELEMENT_LOOP",
                         risk.evaluate(False, False, ["for (int i = 0; i < n; i++) {", "out.setMem(i, v);"], None))


class RiskGateParityTest(unittest.TestCase):
    """The cases of ``HpcRiskGateTest``, against the repository's rules: both gates must agree."""

    @classmethod
    def setUpClass(cls):
        cls.risk = gate.RiskGate(gate.load_rules(_read(_RULES)))

    def production(self, *lines):
        return self.risk.evaluate(False, False, list(lines), None)

    def in_test(self, *lines):
        return self.risk.evaluate(True, False, list(lines), None)

    def test_device_choice(self):
        self.assertIn("DEVICE_CHOICE", self.production(
            "MemoryProvider p = Hardware.getLocalHardware().getDataContext().getKernelMemoryProvider();"))
        self.assertIn("DEVICE_CHOICE", self.production("weight.getRootDelegate().reallocate(kernel);"))
        self.assertIn("DEVICE_CHOICE", self.production("dictionary.moveToKernelMemory();"))
        self.assertIn("DEVICE_CHOICE", self.production(
            "ComputeContext<?> c = Hardware.getLocalHardware().getComputeContext();"))
        self.assertNotIn("DEVICE_CHOICE", self.production(
            "double eps = Hardware.getLocalHardware().getPrecision().epsilon();"))

    def test_evaluation(self):
        self.assertIn("EVALUATION", self.production("PackedCollection out = model.forward(x).evaluate();"))
        self.assertIn("EVALUATION", self.production("op.get().evaluate(args);"))
        self.assertIn("EVALUATION", self.production("Runnable r = () -> setup.get().run();"))
        self.assertNotIn("EVALUATION", self.production("public PackedCollection evaluate(Object... args) {"))

    def test_host_element_loop(self):
        self.assertIn("HOST_ELEMENT_LOOP", self.production(
            "for (int i = 0; i < n; i++) {", "    out.setMem(i, values[i]);", "}"))
        self.assertIn("HOST_ELEMENT_LOOP", self.production(
            "IntStream.range(0, n).forEach(i -> total[i] = data.toDouble(i));"))
        self.assertNotIn("HOST_ELEMENT_LOOP", self.production("double first = data.toDouble(0);"))

    def test_java_tensor_arithmetic(self):
        self.assertIn("JAVA_TENSOR_ARITHMETIC", self.production("sum += weights.toDouble(i) * x.toDouble(j);"))
        self.assertIn("JAVA_TENSOR_ARITHMETIC", self.production("double s = 1.0 / (1.0 + Math.exp(-h.toDouble(i)));"))
        self.assertNotIn("JAVA_TENSOR_ARITHMETIC", self.production("double v = x.toDouble(i * stride + 1);"))

    def test_unspaced_tensor_arithmetic(self):
        self.assertIn("JAVA_TENSOR_ARITHMETIC", self.production("sum = sum+x.toDouble(i);"))
        self.assertIn("JAVA_TENSOR_ARITHMETIC", self.production("double d = a.toDouble(i)-b.toDouble(i);"))
        self.assertIn("JAVA_TENSOR_ARITHMETIC", self.production("double d = offsets[k]-x.toDouble(k);"))
        self.assertIn("JAVA_TENSOR_ARITHMETIC", self.production("double d = (x.toDouble(k))+1;"))
        self.assertNotIn("JAVA_TENSOR_ARITHMETIC", self.production("values[i++] = x.toDouble(j);"))
        self.assertNotIn("JAVA_TENSOR_ARITHMETIC", self.production("values[i--] = x.toDouble(j);"))
        self.assertNotIn("JAVA_TENSOR_ARITHMETIC", self.production("list.forEach(i->out.add(x.toDouble(i)));"))

    def test_manual_isolation(self):
        self.assertIn("MANUAL_ISOLATION", self.production("return Process.isolated(reduction);"))
        self.assertIn("MANUAL_ISOLATION", self.production("list.add(isolated(sum));"))
        self.assertIn("MANUAL_ISOLATION", self.production("return sum.isolate();"))
        self.assertNotIn("MANUAL_ISOLATION", self.production("if (isIsolationTarget(context)) return true;"))

    def test_features_instance(self):
        self.assertIn("FEATURES_INSTANCE", self.production("return CollectionFeatures.getInstance().add(a, b);"))
        self.assertNotIn("FEATURES_INSTANCE", self.production("public class Mixer implements CollectionFeatures {"))

    def test_parallel_type(self):
        self.assertIn("PARALLEL_TYPE", self.risk.evaluate(False, True, ["public class OrderingSegments {"], None))
        self.assertNotIn("PARALLEL_TYPE", self.production("int count = 0;"))

    def test_parallel_method(self):
        overloaded = "\n".join(["class Ops {", "\tpublic Producer indexOfMax(Producer x) {",
                                "\tpublic Producer indexOfMax(Producer x, int axis) {", "}"])
        self.assertIn("PARALLEL_METHOD", self.risk.evaluate(
            False, False, ["\tpublic Producer indexOfMax(Producer x, int axis) {"], overloaded))
        similar = "\n".join(["class Ops {", "\tpublic Producer indexOfMax(Producer x) {",
                             "\tpublic Producer indicesOfMax(Producer x, int k) {", "}"])
        self.assertIn("PARALLEL_METHOD", self.risk.evaluate(
            False, False, ["\tpublic Producer indicesOfMax(Producer x, int k) {"], similar))
        unrelated = "\n".join(["class Ops {", "\tpublic Producer indexOfMax(Producer x) {",
                               "\tpublic void close() {", "}"])
        self.assertNotIn("PARALLEL_METHOD", self.risk.evaluate(
            False, False, ["\tpublic void close() {"], unrelated))

    def test_test_skip(self):
        self.assertIn("TEST_SKIP", self.in_test('Assume.assumeTrue("Checkpoint not available", Files.exists(path));'))
        self.assertIn("TEST_SKIP", self.in_test("assumeTrue(isGpuAvailable());"))
        self.assertIn("TEST_SKIP", self.in_test("@Disabled"))
        self.assertIn("TEST_SKIP", self.in_test("@TestProperties(knownIssue = true)"))
        self.assertIn("TEST_SKIP", self.in_test('if (System.getenv("AR_LIBRARY") == null) return;'))
        self.assertNotIn("TEST_SKIP", self.in_test("assertTrue(Files.exists(path));"))

    def test_test_skip_split_across_lines(self):
        self.assertIn("TEST_SKIP", self.in_test('if (System.getenv("AR_LIBRARY") == null) {', "    return;", "}"))
        self.assertIn("TEST_SKIP", self.in_test('if (SystemUtils.getProperty("AR_MODEL") == null',
                                             "        || !Files.exists(path)) {",
                                             '    log("model missing");', "    return;", "}"))
        self.assertNotIn("TEST_SKIP", self.in_test('String library = System.getenv("AR_LIBRARY");', "return library;"))
        self.assertNotIn("TEST_SKIP", self.in_test("if (count == 0) {", "    return;", "}"))
        self.assertNotIn("TEST_SKIP", self.in_test('if (System.getenv("AR_LIBRARY") != null) {',
                                                "    a();", "    b();", "    c();", "}", "return;"))

    def test_test_sources_are_checked_only_for_skips(self):
        self.assertEqual([], self.in_test("PackedCollection out = model.forward(x).evaluate();"))
        self.assertNotIn("TEST_SKIP", self.production("Assume.assumeTrue(ready);"))

    def test_comments_and_strings_are_ignored(self):
        self.assertEqual([], self.production("// we never call x.evaluate() here",
                                             " * Hardware.getLocalHardware().getDataContext() is not used",
                                             'log("Process.isolated(x) is forbidden");'))


class ScratchRepository:
    """A git repository with a ``master`` branch and a pull request branch on top of it."""

    def __init__(self):
        self.root = tempfile.mkdtemp(prefix="hpc-review-gate-")
        self.git("init", "-q", "-b", "master")
        self.git("config", "user.email", "ci@example.invalid")
        self.git("config", "user.name", "CI")
        self.git("config", "commit.gpgsign", "false")

    def git(self, *args):
        return subprocess.run(["git", "-C", self.root] + list(args), check=True,
                              capture_output=True, text=True).stdout.strip()

    def write(self, rel, text):
        path = os.path.join(self.root, rel)
        os.makedirs(os.path.dirname(path), exist_ok=True)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write(text)

    def commit(self, message):
        self.git("add", "-A")
        self.git("commit", "-q", "-m", message)
        return self.git("rev-parse", "HEAD")

    def blob(self, commit, rel):
        return self.git("rev-parse", commit + ":" + rel)

    def close(self):
        shutil.rmtree(self.root)


_BASE_MIXER = "package org.example;\n\npublic class Mixer {\n    public int size() { return 1; }\n}\n"
_FLAGGED_MIXER = ("package org.example;\n\npublic class Mixer {\n    public int size() { return 1; }\n"
                  "    public PackedCollection mix(Producer x) {\n        return x.evaluate();\n    }\n}\n")
_BASE_TEST = "package org.example;\n\npublic class MixerTest {\n    @Test\n    public void mixes() {\n    }\n}\n"
_SKIPPING_TEST = ("package org.example;\n\npublic class MixerTest {\n    @Test\n    public void mixes() {\n"
                  "        Assume.assumeTrue(gpu());\n    }\n}\n")


class DiffAddedLinesTest(unittest.TestCase):
    """Added lines are read from hunks; a file header is skipped by position, not by its ``+++`` prefix."""

    _HEADER = ("diff --git a/X.java b/X.java\nindex 1111111..2222222 100644\n"
               "--- a/X.java\n+++ b/X.java\n")

    def test_header_is_not_an_added_line(self):
        diff = self._HEADER + "@@ -1,2 +1,3 @@\n a\n+b\n c\n"
        self.assertEqual(["b"], gate.diff_added_lines(diff))

    def test_added_line_starting_with_plus_plus_is_kept(self):
        diff = self._HEADER + "@@ -1 +1,2 @@\n a\n+++i; out = x.evaluate();\n++ +j;\n"
        self.assertEqual(["++i; out = x.evaluate();", "+ +j;"], gate.diff_added_lines(diff))

    def test_removed_and_context_lines_are_not_added(self):
        diff = self._HEADER + "@@ -1,3 +1,2 @@\n-gone\n---x;\n kept\n\\ No newline at end of file\n"
        self.assertEqual([], gate.diff_added_lines(diff))

    def test_second_file_header_is_skipped(self):
        diff = (self._HEADER + "@@ -1 +1,2 @@\n a\n+b\n"
                + self._HEADER.replace("X.java", "Y.java") + "@@ -0,0 +1 @@\n+c\n")
        self.assertEqual(["b", "c"], gate.diff_added_lines(diff))

    def test_new_file_from_dev_null(self):
        diff = ("diff --git a/X.java b/X.java\nnew file mode 100644\nindex 0000000..2222222\n"
                "--- /dev/null\n+++ b/X.java\n@@ -0,0 +1,2 @@\n+first\n+++second;\n")
        self.assertEqual(["first", "++second;"], gate.diff_added_lines(diff))

    def test_empty_diff(self):
        self.assertEqual([], gate.diff_added_lines(""))


class ParityRepository:
    """Answers the gate's git questions from the cases shared with the Java review's parity test."""

    def __init__(self, cases):
        self.cases = {c["path"]: c for c in cases}

    def merge_base(self, base, head):
        return "base"

    def changed_paths(self, merge_base, head):
        return list(self.cases)

    def added_lines(self, merge_base, head, path):
        return gate.diff_added_lines(_read(os.path.join(_PARITY, self.cases[path]["diff"])))

    def exists(self, commit, path):
        return not self.cases[path]["new"]

    def blob(self, commit, path):
        return "0" * 40

    def content(self, commit, path):
        return None


class JavaRuleParityTest(unittest.TestCase):
    """The gate flags the shared cases exactly as ``HpcReviewGateParityTest`` requires of the Java review.

    Both read ``flowtree/runtime/src/test/resources/io/flowtree/jobs/hpc-gate-parity``: a unified diff
    per case and ``expected.tsv``, the signals each must fire. Among them is an added line that begins
    with ``++`` (``+++count; ...`` in the diff), which the Java review once dropped as a file header.
    """

    @staticmethod
    def cases():
        cases = []
        for line in _read(os.path.join(_PARITY, "expected.tsv")).split("\n"):
            if not line.strip() or line.startswith("#"):
                continue
            diff, path, new, signals = line.split("\t")
            cases.append({"diff": diff, "path": path, "new": new == "new",
                          "signals": [] if signals == "-" else signals.split(",")})
        return cases

    def test_shared_cases_flag_what_the_java_review_flags(self):
        cases = self.cases()
        self.assertGreaterEqual(len(cases), 5)
        report = gate.judge(ParityRepository(cases), "head", "master", gate.load_rules(_read(_RULES)), [])
        flagged = {c["path"]: c["signals"] for c in report["flagged"]}
        self.assertEqual({c["path"]: c["signals"] for c in cases if c["signals"]}, flagged)

    def test_the_case_that_exposed_the_difference_is_shared(self):
        diffs = [_read(os.path.join(_PARITY, c["diff"])) for c in self.cases() if c["signals"]]
        self.assertTrue(any("\n+++count; out = p.evaluate();\n" in d for d in diffs))


class DecisionTest(unittest.TestCase):
    """The gate over real commits: what settles a flagged class, and what does not."""

    def setUp(self):
        self.repo = ScratchRepository()
        self.addCleanup(self.repo.close)
        self.repo.write(_MAIN, _BASE_MIXER)
        self.repo.write(_TEST, _BASE_TEST)
        self.repo.write(_QUIET, "package org.example;\n\nclass Quiet {\n}\n")
        self.repo.commit("base")
        self.repo.git("checkout", "-q", "-b", "feature")
        self.repo.write(_MAIN, _FLAGGED_MIXER)
        self.repo.write(_TEST, _SKIPPING_TEST)
        self.repo.write(_QUIET, "package org.example;\n\nclass Quiet {\n    int x;\n}\n")
        self.head = self.repo.commit("flagged changes")
        self.ledgers = tempfile.mkdtemp(prefix="hpc-ledgers-")
        self.addCleanup(shutil.rmtree, self.ledgers)

    def ledger(self, lines, name="feature-hpc.tsv"):
        path = os.path.join(self.ledgers, name)
        with open(path, "w", encoding="utf-8") as handle:
            handle.write("".join(line + "\n" for line in lines))
        return path

    def entry(self, rel, verdict="CLEAN", commit=None):
        return self.repo.blob(commit or self.head, rel) + "\t" + verdict + "\t" + rel

    def run_gate(self, ledgers=(), enforce=True, head=None):
        args = ["--repo", self.repo.root, "--head", head or self.head, "--base", "master", "--rules", _RULES]
        for ledger in ledgers:
            args += ["--ledger", ledger]
        if enforce:
            args.append("--enforce")
        out = io.StringIO()
        with redirect_stdout(out):
            status = gate.main(args)
        return status, out.getvalue()

    def report(self, ledgers=(), head=None):
        rules = gate.load_rules(_read(_RULES))
        return gate.judge(gate.Repository(self.repo.root), head or self.head, "master", rules, list(ledgers))

    def test_only_flagged_classes_are_judged(self):
        report = self.report()
        self.assertEqual({_MAIN: ["EVALUATION"], _TEST: ["TEST_SKIP"]},
                         {c["path"]: c["signals"] for c in report["flagged"]})

    def test_flagged_call_on_a_line_starting_with_plus_plus_is_found(self):
        self.repo.write(_QUIET, "package org.example;\n\nclass Quiet {\n    int x;\n"
                                "    void step(Producer p) {\n++x; p.evaluate();\n    }\n}\n")
        head = self.repo.commit("hidden evaluate")
        flagged = {c["path"]: c["signals"] for c in self.report(head=head)["flagged"]}
        self.assertEqual(["EVALUATION"], flagged.get(_QUIET))

    def test_settled_head_passes(self):
        ledger = self.ledger([self.entry(_MAIN, "CLEAN"), self.entry(_TEST, "FIXED")])
        status, out = self.run_gate([ledger])
        self.assertEqual(0, status, out)
        self.assertIn("PASS", out)

    def test_unresolved_head_fails(self):
        ledger = self.ledger([self.entry(_MAIN, "CLEAN"), self.entry(_TEST, "UNRESOLVED")])
        status, out = self.run_gate([ledger])
        self.assertEqual(1, status, out)
        self.assertIn("::error::HPC design review has not settled " + _TEST, out)
        self.assertNotIn("not settled " + _MAIN, out)

    def test_flagged_class_with_no_review_fails(self):
        ledger = self.ledger([self.entry(_TEST, "CLEAN")])
        status, out = self.run_gate([ledger])
        self.assertEqual(1, status, out)
        self.assertEqual([_MAIN], self.report([ledger])["unsettled"])
        self.assertEqual("unreviewed", self.report([ledger])["flagged"][0]["state"])

    def test_no_ledger_at_all_fails(self):
        status, out = self.run_gate([])
        self.assertEqual(1, status, out)
        self.assertIn("No HPC review ledger was supplied", out)

    def test_review_disabled_job_does_not_satisfy_the_gate(self):
        """A job with the HPC review off writes no HPC ledger line; nothing about the job is consulted."""
        os.environ["HPC_DESIGN_REVIEW_ENABLED"] = "false"
        self.addCleanup(os.environ.pop, "HPC_DESIGN_REVIEW_ENABLED")
        empty_hpc = self.ledger([])
        status, out = self.run_gate([empty_hpc])
        self.assertEqual(1, status, out)
        oop = self.ledger([self.entry(_MAIN), self.entry(_TEST)], name="feature.tsv")
        status, out = self.run_gate([empty_hpc, oop])
        self.assertEqual(2, status, out)
        self.assertIn("is not an HPC review ledger", out)

    def test_class_changed_after_its_verdict_fails(self):
        ledger = self.ledger([self.entry(_MAIN), self.entry(_TEST)])
        self.repo.write(_MAIN, _FLAGGED_MIXER.replace("return x.evaluate();", "return x.evaluate(); // later"))
        later = self.repo.commit("edit after the review")
        status, out = self.run_gate([ledger], head=later)
        self.assertEqual(1, status, out)
        flagged = {c["path"]: c for c in self.report([ledger], head=later)["flagged"]}
        self.assertEqual("changed-after-verdict", flagged[_MAIN]["state"])
        self.assertEqual("settled", flagged[_TEST]["state"])

    def test_verdict_for_another_path_does_not_settle(self):
        blob = self.repo.blob(self.head, _MAIN)
        ledger = self.ledger([blob + "\tCLEAN\tsome/other/Mixer.java", self.entry(_TEST)])
        status, _ = self.run_gate([ledger])
        self.assertEqual(1, status)

    def test_ledger_committed_on_the_branch_is_never_read(self):
        self.repo.write(".flowtree/hpc-review.md", self.entry(_MAIN) + "\n" + self.entry(_TEST) + "\n")
        self.repo.write("feature-hpc.tsv", self.entry(_MAIN) + "\n" + self.entry(_TEST) + "\n")
        head = self.repo.commit("a ledger in the tree")
        status, out = self.run_gate([], head=head)
        self.assertEqual(1, status, out)

    def test_moved_class_is_flagged_and_old_verdict_does_not_follow(self):
        ledger_lines = [self.entry(_MAIN), self.entry(_TEST)]
        moved = "engine/ml/src/main/java/org/example/sub/Mixer.java"
        os.makedirs(os.path.join(self.repo.root, os.path.dirname(moved)))
        self.repo.git("mv", _MAIN, moved)
        head = self.repo.commit("move the class")
        flagged = {c["path"]: c for c in self.report([self.ledger(ledger_lines)], head=head)["flagged"]}
        self.assertIn("PARALLEL_TYPE", flagged[moved]["signals"])
        self.assertIn("EVALUATION", flagged[moved]["signals"])
        self.assertEqual("unreviewed", flagged[moved]["state"])

    def test_non_ascii_path_is_flagged_by_its_own_name(self):
        path = "engine/ml/src/main/java/org/example/Caf\u00e9.java"
        self.repo.write(path, "public class Caf\u00e9 {\n    Object o = Process.isolated(x);\n}\n")
        head = self.repo.commit("a non-ASCII class")
        flagged = {c["path"]: c["signals"] for c in self.report(head=head)["flagged"]}
        self.assertEqual(["MANUAL_ISOLATION", "PARALLEL_TYPE"], flagged.get(path))

    def test_java_outside_the_source_roots_is_reported(self):
        self.repo.write("engine/ml/src/main/groovy/org/example/Hidden.java", "class Hidden { void f() { x.evaluate(); } }\n")
        head = self.repo.commit("outside the roots")
        self.assertEqual(["engine/ml/src/main/groovy/org/example/Hidden.java"],
                         self.report(head=head)["java_outside_source_roots"])

    def test_reporting_only_passes_but_reports(self):
        status, out = self.run_gate([], enforce=False)
        self.assertEqual(0, status, out)
        self.assertIn("reporting only", out)
        self.assertIn("::warning::HPC design review has not settled " + _MAIN, out)

    def test_a_check_that_cannot_run_fails_in_both_modes(self):
        for enforce in (True, False):
            status, out = self.run_gate([], enforce=enforce, head="0" * 40)
            self.assertEqual(2, status, out)

    def test_gate_changes_are_reported(self):
        self.repo.write("tools/ci/hpc_review_gate.py", "print('weaker')\n")
        head = self.repo.commit("touch the gate")
        self.assertEqual(["tools/ci/hpc_review_gate.py"], self.report(head=head)["gate_changes"])

    def test_branch_behind_master_is_judged_on_its_own_changes(self):
        self.repo.git("checkout", "-q", "master")
        self.repo.write("engine/ml/src/main/java/org/example/Other.java",
                        "class Other { void f() { y.evaluate(); } }\n")
        self.repo.commit("master moves on")
        report = self.report()
        self.assertNotIn("engine/ml/src/main/java/org/example/Other.java", [c["path"] for c in report["flagged"]])
        self.assertEqual({_MAIN, _TEST}, {c["path"] for c in report["flagged"]})


class WorkflowTest(unittest.TestCase):
    """The workflow runs the target branch's copy of everything and nothing from the head."""

    def setUp(self):
        import yaml
        self.text = _read(_WORKFLOW)
        self.spec = yaml.safe_load(self.text)
        self.job = self.spec["jobs"]["hpc-review-gate"]

    def test_triggered_by_pull_request_target(self):
        on = self.spec.get(True, self.spec.get("on"))
        self.assertEqual({"pull_request_target"}, set(on))

    def test_checkout_is_the_target_branch(self):
        checkouts = [s for s in self.job["steps"] if str(s.get("uses", "")).startswith("actions/checkout")]
        self.assertEqual(1, len(checkouts))
        self.assertNotIn("ref", checkouts[0].get("with", {}))
        self.assertFalse(checkouts[0]["with"]["persist-credentials"])

    def test_no_secrets_and_read_only(self):
        self.assertNotIn("secrets.", self.text)
        self.assertEqual({"contents": "read"}, self.job["permissions"])
        self.assertEqual({}, self.spec["permissions"])

    def test_runs_the_checked_out_script_and_rules(self):
        run = "\n".join(s.get("run", "") for s in self.job["steps"])
        self.assertIn("python3 -I tools/ci/hpc_review_gate.py", run)
        self.assertIn("--rules flowtree/runtime/src/main/java/io/flowtree/jobs/HpcRiskGate.java", run)
        self.assertIn("--base HEAD", run)
        self.assertNotIn("git checkout", run)
        self.assertNotIn("git worktree", run)

    def test_one_switch_in_the_workflow_file(self):
        self.assertIn(self.job["env"]["HPC_REVIEW_GATE_ENFORCE"], ("true", "false"))
        self.assertNotIn("vars.", self.text)
        self.assertNotIn("inputs.", self.text)

    def test_gate_files_are_tamper_protected(self):
        analysis = _read(os.path.join(_REPO_ROOT, ".github", "workflows", "analysis.yaml"))
        for rel in ("tools/ci/hpc_review_gate.py", "tools/ci/test_hpc_review_gate.py",
                    ".github/workflows/pr-target-hpc-review-gate.yaml"):
            self.assertIn('"' + rel + '"', analysis)


if __name__ == "__main__":
    unittest.main()
