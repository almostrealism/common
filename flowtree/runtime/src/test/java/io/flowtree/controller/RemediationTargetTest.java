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
 * works on, and the key its record is kept under.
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
     * The workstream's own pull request keeps the workstream id as its key,
     * however the repository is named, so existing records still apply.
     */
    @Test(timeout = 10000)
    public void theWorkstreamsOwnPullRequestIsKeyedByItsId() {
        Assert.assertEquals("ws-1", RemediationTarget.of(workstream(), null).key());
        Assert.assertEquals("ws-1", RemediationTarget.of(workstream(), "").key());
        Assert.assertEquals("ws-1", RemediationTarget.of(workstream(), "git@github.com:acme/widgets.git").key());
        Assert.assertEquals("a workstream with no repository has one pull request", "ws-2",
                RemediationTarget.of(new Workstream("ws-2", "C2", "#none"), COMPANION).key());

        RemediationTarget own = RemediationTarget.parse("ws-1");
        Assert.assertEquals(PRIMARY, own.repository(workstream()));
        Assert.assertEquals(List.of(COMPANION), own.companions(workstream()));
    }

    /**
     * A companion pull request has one key of its own for every spelling of its
     * repository, and reads back to that repository with the workstream's own
     * as its companion.
     */
    @Test(timeout = 10000)
    public void aCompanionPullRequestHasItsOwnKey() {
        String key = RemediationTarget.of(workstream(), COMPANION).key();
        Assert.assertNotEquals("ws-1", key);
        Assert.assertEquals(key, RemediationTarget.of(workstream(), "git@github.com:acme/gadgets.git").key());

        RemediationTarget read = RemediationTarget.parse(key);
        Assert.assertEquals("ws-1", read.workstreamId());
        Assert.assertEquals(COMPANION, read.repository(workstream()));
        Assert.assertEquals(List.of(PRIMARY), read.companions(workstream()));
    }

    /**
     * A repository the workstream does not list is still a pull request of its
     * own: it is keyed by the name it was given, without surrounding blanks,
     * and every repository the workstream lists is its companion.
     */
    @Test(timeout = 10000)
    public void anUnlistedRepositoryIsKeyedByTheNameItWasGiven() {
        String other = "https://github.com/acme/sprockets.git";
        RemediationTarget target = RemediationTarget.of(workstream(), "  " + other + " ");
        Assert.assertEquals("ws-1", target.workstreamId());
        Assert.assertEquals(other, target.repoUrl());
        Assert.assertEquals("ws-1 " + other, target.key());

        RemediationTarget read = RemediationTarget.parse(target.key());
        Assert.assertEquals(target, read);
        Assert.assertEquals(other, read.repository(workstream()));
        Assert.assertEquals(List.of(PRIMARY, COMPANION), read.companions(workstream()));
    }
}
