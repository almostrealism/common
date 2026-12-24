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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/**
 * Pins the branch exemption of {@link MavenDependencyProtectionRule}: a job on a
 * {@code structure/} branch may change the dependency structure, and every other
 * job is still held to the rule, which fails closed when the diff cannot be made.
 *
 * @author Michael Murray
 */
public class MavenDependencyProtectionRuleBranchTest extends TestSuiteBase {

    /**
     * Returns a job targeting {@code branch} whose working directory is not a git
     * repository, so the rule's diff fails and only the branch can clear it.
     */
    private static CodingAgentJob jobOn(String branch, File workDir) {
        CodingAgentJob job = new CodingAgentJob("structure-rule", "change the build");
        job.setTargetBranch(branch);
        job.setWorkingDirectory(workDir.getAbsolutePath());
        return job;
    }

    /** A structure/ branch is never in violation. */
    @Test(timeout = 30000)
    public void structureBranchIsExempt() throws IOException {
        File dir = Files.createTempDirectory("structure-rule").toFile();
        try {
            assertFalse(new MavenDependencyProtectionRule().isViolated(jobOn("structure/drop-unused", dir)));
        } finally {
            dir.delete();
        }
    }

    /** Any other branch is still checked, and an unreadable diff is a violation. */
    @Test(timeout = 30000)
    public void otherBranchesAreStillChecked() throws IOException {
        File dir = Files.createTempDirectory("structure-rule").toFile();
        try {
            assertTrue(new MavenDependencyProtectionRule().isViolated(jobOn("project/drop-unused", dir)));
            assertTrue(new MavenDependencyProtectionRule().isViolated(jobOn("ci/structure/drop-unused", dir)));
            assertTrue(new MavenDependencyProtectionRule().isViolated(jobOn(null, dir)));
        } finally {
            dir.delete();
        }
    }

    /** The predicate matches only the structure/ prefix. */
    @Test(timeout = 30000)
    public void structureBranchPredicate() {
        assertTrue(FileStagingConfig.isStructureBranch("structure/add-module"));
        assertFalse(FileStagingConfig.isStructureBranch("project/structure/add-module"));
        assertFalse(FileStagingConfig.isStructureBranch("structure"));
        assertFalse(FileStagingConfig.isStructureBranch(null));
        assertFalse(FileStagingConfig.isCiBranch("structure/add-module"));
    }
}
