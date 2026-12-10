"""Guard: the ``pr-target-*.yaml`` naming convention stays exact.

On a **public** repository GitHub's default Actions event policy blocks
``pull_request_target``. The owner re-enables it with a single event-policy
entry, restricted to trusted actors, whose target field takes **one** path
pattern — not a list. So for one pattern to reach every ``pull_request_target``
workflow and nothing else, they must share a name prefix:
``.github/workflows/pr-target-*.yaml``.

This test keeps the set the pattern matches identical to the set of workflows
that actually use the trigger, in both directions:

- every workflow triggered by ``pull_request_target`` must be named
  ``pr-target-*.yaml`` (otherwise it falls outside the owner's policy and
  GitHub blocks it);
- no workflow that lacks the trigger may take the ``pr-target-`` prefix
  (otherwise the pattern would grant the trigger's permission to a workflow
  that the owner never meant to cover).

A ``workflow_call``-only reusable workflow (such as ``plan-ready.yaml``) carries
no ``pull_request_target`` trigger of its own, so it is not renamed and must not
match the prefix; its file path is a public interface downstream repositories
reference with ``uses: almostrealism/common/.github/workflows/<file>@master``.
"""

import glob
import os
import unittest

import yaml

_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
_WORKFLOW_DIR = os.path.join(_REPO_ROOT, ".github", "workflows")

# The single path pattern the owner's event policy targets. The ``*`` stands for
# the rest of the file name; a workflow matches when its basename starts with the
# prefix and ends with the suffix.
_PREFIX = "pr-target-"
_SUFFIX = ".yaml"

# YAML 1.1 reads the unquoted key `on` as the boolean True; a quoted "on" stays a string.
_ON_KEYS = (True, "on")


def _workflow_files():
    return sorted(glob.glob(os.path.join(_WORKFLOW_DIR, "*.yaml"))
                  + glob.glob(os.path.join(_WORKFLOW_DIR, "*.yml")))


def _matches_policy(name):
    """Whether a workflow basename is matched by ``.github/workflows/pr-target-*.yaml``."""
    return name.startswith(_PREFIX) and name.endswith(_SUFFIX)


def _triggers(spec):
    """The set of trigger names in a workflow's ``on:`` block. GitHub permits
    three shapes — a mapping (``on: {push: ..., pull_request_target: ...}``), a
    sequence (``on: [push, pull_request_target]``) and a bare string
    (``on: pull_request_target``) — so normalise all three to a set of names.
    The key is read both as PyYAML's YAML 1.1 boolean (unquoted ``on``) and as
    the string ``"on"`` (quoted key), since GitHub accepts either."""
    on = None
    for key in _ON_KEYS:
        if key in spec:
            on = spec[key]
            break
    if on is None:
        return set()
    if isinstance(on, dict):
        return set(on.keys())
    if isinstance(on, (list, tuple)):
        return set(on)
    return {on}


class PrTargetWorkflowNamingTests(unittest.TestCase):
    """The naming convention that makes a single event-policy pattern exact."""

    def setUp(self):
        self.workflows = {}
        for path in _workflow_files():
            with open(path) as f:
                self.workflows[os.path.basename(path)] = yaml.safe_load(f)
        self.assertTrue(self.workflows, "no workflow files were found")

    def test_every_pull_request_target_workflow_takes_the_prefix(self):
        """A pull_request_target workflow not named pr-target-* falls outside the
        owner's single-pattern policy, so GitHub would block its trigger."""
        for name, spec in sorted(self.workflows.items()):
            with self.subTest(workflow=name):
                if "pull_request_target" in _triggers(spec):
                    self.assertTrue(
                        _matches_policy(name),
                        "%s is triggered by pull_request_target and must be "
                        "named %s<name>%s so the event-policy pattern "
                        ".github/workflows/%s*%s covers it"
                        % (name, _PREFIX, _SUFFIX, _PREFIX, _SUFFIX))

    def test_no_other_workflow_takes_the_prefix(self):
        """A pr-target-* workflow without the trigger would be granted the
        trigger's permission by the policy pattern without using it."""
        for name, spec in sorted(self.workflows.items()):
            with self.subTest(workflow=name):
                if name.startswith(_PREFIX):
                    self.assertIn(
                        "pull_request_target", _triggers(spec),
                        "%s takes the %s prefix but is not triggered by "
                        "pull_request_target; only pull_request_target "
                        "workflows may match the event-policy pattern"
                        % (name, _PREFIX))

    def test_the_known_pull_request_target_workflows_are_present(self):
        """A floor on the set, so dropping the trigger from one of the three
        (which would make the directional checks above pass vacuously) is
        caught. New pr-target workflows may be added above this floor."""
        triggered = {name for name, spec in self.workflows.items()
                     if "pull_request_target" in _triggers(spec)}
        self.assertLessEqual(
            {"pr-target-register-workstream.yaml",
             "pr-target-ready-plan.yaml",
             "pr-target-cancel-merged-pr-runs.yaml"},
            triggered)


class TriggerParsingTests(unittest.TestCase):
    """The helpers the directional checks rely on read every legal workflow shape."""

    def _parse(self, text):
        return _triggers(yaml.safe_load(text))

    def test_unquoted_on_mapping(self):
        self.assertEqual({"push", "pull_request_target"},
                         self._parse("on:\n  push: {}\n  pull_request_target: {}\n"))

    def test_quoted_on_mapping(self):
        self.assertEqual({"pull_request_target"},
                         self._parse('"on":\n  pull_request_target:\n    types: [opened]\n'))

    def test_single_quoted_on_sequence(self):
        self.assertEqual({"push", "pull_request_target"},
                         self._parse("'on': [push, pull_request_target]\n"))

    def test_bare_string_trigger(self):
        self.assertEqual({"pull_request_target"}, self._parse("on: pull_request_target\n"))

    def test_no_on_key(self):
        self.assertEqual(set(), self._parse("name: x\njobs: {}\n"))

    def test_policy_requires_prefix_and_yaml_suffix(self):
        self.assertTrue(_matches_policy("pr-target-foo.yaml"))
        self.assertFalse(_matches_policy("pr-target-foo.yml"))
        self.assertFalse(_matches_policy("foo.yaml"))
        self.assertFalse(_matches_policy("my-pr-target-foo.yaml"))


if __name__ == "__main__":
    unittest.main()
