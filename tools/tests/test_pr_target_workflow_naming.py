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
# the rest of the file name; a workflow matches when its basename starts here.
_PREFIX = "pr-target-"

# YAML 1.1 reads the unquoted key `on` as the boolean True; PyYAML follows it.
_ON = True


def _workflow_files():
    return sorted(glob.glob(os.path.join(_WORKFLOW_DIR, "*.yaml"))
                  + glob.glob(os.path.join(_WORKFLOW_DIR, "*.yml")))


def _triggers(spec):
    """The set of trigger names in a workflow's ``on:`` block. GitHub permits
    three shapes — a mapping (``on: {push: ..., pull_request_target: ...}``), a
    sequence (``on: [push, pull_request_target]``) and a bare string
    (``on: pull_request_target``) — so normalise all three to a set of names."""
    on = spec.get(_ON)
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
                        name.startswith(_PREFIX),
                        "%s is triggered by pull_request_target and must be "
                        "renamed to %s%s so the event-policy pattern "
                        ".github/workflows/%s*.yaml covers it"
                        % (name, _PREFIX, name, _PREFIX))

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


if __name__ == "__main__":
    unittest.main()
