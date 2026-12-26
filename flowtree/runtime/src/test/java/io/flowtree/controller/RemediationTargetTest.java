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

package io.flowtree.controller;

import io.flowtree.workstream.Workstream;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.List;

/**
 * Tests for {@link RemediationTarget}: the pull request a remediation pass
 * works on, whose workstream and repository name its record.
 */
public class RemediationTargetTest extends TestSuiteBase {

    /** The workstream's own repository. */
    private static final String PRIMARY = "https://github.com/acme/widgets.git";
    /** The dependent repository. */
    private static final String COMPANION = "https://github.com/acme/gadgets.git";

    /** A workstream on {@link #PRIMARY} that carries {@link #COMPANION}. */
    private static Workstream workstream() {
        Workstream workstream = new Workstream("ws-1", "C1", "#widgets");
        workstream.setRepoUrl(PRIMARY);
        workstream.setDependentRepos(List.of(COMPANION));
        return workstream;
    }

    /**
     * The workstream's own pull request is the workstream's alone, however the
     * repository is named, so one record covers every spelling.
     */
    @Test(timeout = 10000)
    public void theWorkstreamsOwnPullRequestNamesNoRepository() {
        RemediationTarget own = new RemediationTarget("ws-1", null);
        Assert.assertEquals(own, RemediationTarget.of(workstream(), null));
        Assert.assertEquals(own, RemediationTarget.of(workstream(), ""));
        Assert.assertEquals(own, RemediationTarget.of(workstream(), "git@github.com:acme/widgets.git"));

        Assert.assertEquals("a blank repository is the workstream's own", own, new RemediationTarget("ws-1", " "));
        Assert.assertEquals(PRIMARY, workstream().repositoryNamed(own.repoUrl()));
        Assert.assertEquals(List.of(COMPANION), workstream().companions(own.repoUrl()));
    }

    /**
     * On a workstream with no repository, a pass that names one works on that
     * repository's pull request, and a pass that names none on the workstream's
     * own.
     */
    @Test(timeout = 10000)
    public void aRepositoryNamedOnAWorkstreamWithoutOneIsKept() {
        Workstream none = new Workstream("ws-2", "C2", "#none");
        Assert.assertEquals(new RemediationTarget("ws-2", null), RemediationTarget.of(none, null));
        Assert.assertEquals(new RemediationTarget("ws-2", COMPANION), RemediationTarget.of(none, COMPANION));
        Assert.assertNotEquals(RemediationTarget.of(none, PRIMARY), RemediationTarget.of(none, COMPANION));
    }

    /**
     * A companion pull request is one target for every spelling of its
     * repository, with the workstream's own repository as its companion.
     */
    @Test(timeout = 10000)
    public void aCompanionPullRequestIsItsOwnTarget() {
        RemediationTarget target = RemediationTarget.of(workstream(), COMPANION);
        Assert.assertNotEquals(new RemediationTarget("ws-1", null), target);
        Assert.assertEquals(target, RemediationTarget.of(workstream(), "git@github.com:acme/gadgets.git"));

        Assert.assertEquals("ws-1", target.workstreamId());
        Assert.assertEquals(COMPANION, workstream().repositoryNamed(target.repoUrl()));
        Assert.assertEquals(List.of(PRIMARY), workstream().companions(target.repoUrl()));
    }

    /**
     * A repository the workstream does not list is still a pull request of its
     * own, one for every spelling of its URL, and every repository the
     * workstream lists is its companion.
     */
    @Test(timeout = 10000)
    public void anUnlistedRepositoryIsOneTargetForEverySpelling() {
        String other = "https://github.com/acme/sprockets";
        RemediationTarget target = RemediationTarget.of(workstream(), "  " + other + ".git ");
        Assert.assertEquals(target, RemediationTarget.of(workstream(), "git@github.com:acme/sprockets.git"));
        Assert.assertEquals("ws-1", target.workstreamId());
        Assert.assertEquals(other, target.repoUrl());
        Assert.assertEquals(other, workstream().repositoryNamed(target.repoUrl()));
        Assert.assertEquals(List.of(PRIMARY, COMPANION), workstream().companions(target.repoUrl()));
    }

    /** Listing a dependent repository in another spelling keeps the target, and so its record. */
    @Test(timeout = 10000)
    public void relistingARepositoryInAnotherSpellingKeepsItsTarget() {
        String ssh = "git@github.com:acme/gadgets.git";
        RemediationTarget before = RemediationTarget.of(workstream(), COMPANION);
        Workstream relisted = workstream();
        relisted.setDependentRepos(List.of(ssh));
        Assert.assertEquals(before, RemediationTarget.of(relisted, COMPANION));
        Assert.assertEquals(ssh, relisted.repositoryNamed(before.repoUrl()));
    }
}
