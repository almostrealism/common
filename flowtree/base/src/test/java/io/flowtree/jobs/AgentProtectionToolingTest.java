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

import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertNull;

/**
 * Tests for {@link AgentProtectionTooling}: how a job whose own repository
 * does not carry the framework's agent-protection scripts finds them in the
 * repositories checked out beside it, and that it reads them only from a
 * revision the job's branch cannot change.
 */
public class AgentProtectionToolingTest extends TestSuiteBase {

    /** The script name the tests read. */
    private static final String SCRIPT = "detect-test-hiding.sh";

    /** The script's repository-relative path. */
    private static final String SCRIPT_PATH = AgentProtectionTooling.DIRECTORY + SCRIPT;

    /**
     * The script is read from the checkout's merge-base, not from a commit on
     * the job's branch nor from the working tree, either of which the agent
     * could have edited.
     */
    @Test(timeout = 30000)
    public void readsTheMergeBaseNotTheBranchOrWorkingTree() throws Exception {
        try (CheckoutFixture framework = CheckoutFixture.framework(SCRIPT, "merge-base copy")) {
            framework.commitOnBranch(SCRIPT_PATH, "branch copy");
            framework.writeWorkingTree(SCRIPT_PATH, "working-tree copy");

            AgentProtectionTooling tooling = new AgentProtectionTooling(framework.asRepositories(), "master");
            assertEquals("merge-base copy", tooling.read(SCRIPT, quietLogger()));
        }
    }

    /**
     * A repository that does not carry the script is passed over, and the
     * first one that does supplies it.
     */
    @Test(timeout = 30000)
    public void firstRepositoryThatCarriesTheScriptSuppliesIt() throws Exception {
        try (CheckoutFixture unrelated = CheckoutFixture.framework("other-script.sh", "other");
             CheckoutFixture first = CheckoutFixture.framework(SCRIPT, "first copy");
             CheckoutFixture second = CheckoutFixture.framework(SCRIPT, "second copy")) {
            AgentProtectionTooling tooling = new AgentProtectionTooling(
                    List.of(unrelated.root(), first.root(), second.root()), "master");
            assertEquals("first copy", tooling.read(SCRIPT, quietLogger()));
        }
    }

    /**
     * A listed repository that is not on disk is passed over rather than
     * failing the read, so the next repository still supplies the script.
     */
    @Test(timeout = 30000)
    public void repositoryMissingFromDiskIsPassedOver() throws Exception {
        try (CheckoutFixture framework = CheckoutFixture.framework(SCRIPT, "merge-base copy")) {
            String missing = framework.root() + "-missing";
            AgentProtectionTooling tooling = new AgentProtectionTooling(List.of(missing, framework.root()), "master");
            assertEquals("merge-base copy", tooling.read(SCRIPT, quietLogger()));
        }
    }

    /**
     * A repository that does not carry the judged repository's base branch and
     * records no default branch — here it has neither {@code origin/main} nor
     * {@code refs/remotes/origin/HEAD} — supplies nothing.
     */
    @Test(timeout = 30000)
    public void repositoryWithoutTheBaseBranchSuppliesNothing() throws Exception {
        try (CheckoutFixture framework = CheckoutFixture.framework(SCRIPT, "merge-base copy")) {
            AgentProtectionTooling tooling = new AgentProtectionTooling(framework.asRepositories(), "main");
            assertNull(tooling.read(SCRIPT, quietLogger()));
        }
    }

    /**
     * When the checkout does not carry the judged repository's base branch —
     * a framework checkout whose default branch is {@code master} beside a
     * consumer on {@code main} — the script is read at the merge-base with the
     * checkout's own default branch instead of being skipped, so a consumer
     * whose base-branch name differs from the framework's is still protected.
     */
    @Test(timeout = 30000)
    public void fallsBackToTheCheckoutsDefaultBranchWhenTheBaseBranchIsAbsent() throws Exception {
        try (CheckoutFixture framework = CheckoutFixture.framework(SCRIPT, "merge-base copy")) {
            framework.setDefaultBranch("master");
            AgentProtectionTooling tooling = new AgentProtectionTooling(framework.asRepositories(), "main");
            assertEquals("merge-base copy", tooling.read(SCRIPT, quietLogger()));
        }
    }

    /**
     * A file anywhere in a checkout, not only a script in
     * {@link AgentProtectionTooling#DIRECTORY}, is read the same way: from the
     * checkout's merge-base, never from its branch or working tree. This is how
     * the new-type audit reaches the framework's type-equivalence search for a
     * consumer repository that does not carry it.
     */
    @Test(timeout = 30000)
    public void readFileReadsAnyPathAtTheMergeBase() throws Exception {
        String scanner = ".claude/hooks/lib/type_equivalence.py";
        try (CheckoutFixture framework = CheckoutFixture.create(
                Map.of(scanner, "merge-base copy", SCRIPT_PATH, "merge-base script"))) {
            framework.commitOnBranch(scanner, "branch copy");
            framework.writeWorkingTree(scanner, "working-tree copy");

            AgentProtectionTooling tooling = new AgentProtectionTooling(framework.asRepositories(), "master");
            assertEquals("merge-base copy", tooling.readFile(scanner, quietLogger()));
            assertEquals("merge-base script", tooling.readFile(SCRIPT_PATH, quietLogger()));
            assertEquals("merge-base script", tooling.read(SCRIPT, quietLogger()));
            assertNull(tooling.readFile(".claude/hooks/lib/absent.py", quietLogger()));
        }
    }

    /**
     * With no repositories — the framework's own repository, whose checks
     * never need one — nothing is read.
     */
    @Test(timeout = 30000)
    public void noRepositoriesSupplyNothing() throws Exception {
        assertNull(new AgentProtectionTooling(Collections.emptyList(), "master").read(SCRIPT, quietLogger()));
        assertNull(new AgentProtectionTooling(null, "master").read(SCRIPT, quietLogger()));
    }

    /**
     * A {@link ConsoleFeatures} sink that discards every message.
     *
     * @return the discarding logger
     */
    private static ConsoleFeatures quietLogger() {
        return new ConsoleFeatures() { };
    }
}
