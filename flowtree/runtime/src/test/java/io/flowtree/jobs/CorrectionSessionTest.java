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

import io.flowtree.jobs.agent.AgentCapabilities;
import io.flowtree.jobs.agent.AgentRunRequest;
import io.flowtree.jobs.agent.AgentRunResult;
import io.flowtree.jobs.agent.AgentRunner;
import io.flowtree.jobs.agent.AgentRunnerRegistry;
import org.almostrealism.io.ConsoleFeatures;
import org.almostrealism.util.TestSuiteBase;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pins what {@link CorrectionSession#run} does around one agent session: the
 * session sees the correction prompt and activity, the job's own prompt and
 * activity come back afterwards even when the session throws, and the primary
 * session's {@code commit.txt} survives unless the correction wrote its own.
 */
public class CorrectionSessionTest extends TestSuiteBase {

    /** Name under which the scripted runner is registered. */
    private static final String RUNNER = "correction-session-test-runner";

    /** The primary session's commit message. */
    private static final String PRIMARY_MESSAGE = "Primary summary\n";

    /** The runner the job dispatches to. */
    private ScriptedRunner runner;

    /** The job's working directory. */
    private Path workDir;

    /** The job under test. */
    private CodingAgentJob job;

    /** Registers the runner and creates a job with a primary commit message on disk. */
    @Before
    public void setUp() throws IOException {
        runner = new ScriptedRunner();
        AgentRunnerRegistry.register(RUNNER, () -> runner);
        workDir = Files.createTempDirectory("correction-session");
        Files.writeString(workDir.resolve("commit.txt"), PRIMARY_MESSAGE);

        job = new CodingAgentJob("correction-task", "primary prompt");
        job.setWorkingDirectory(workDir.toString());
        job.setRunnerName(RUNNER);
        job.setCurrentActivity("primary");
    }

    /** Deletes the working directory. */
    @After
    public void tearDown() throws IOException {
        try (Stream<Path> walk = Files.walk(workDir)) {
            for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    /**
     * The session runs on the correction prompt under the correction activity,
     * and both are restored; a correction that writes no message gets the
     * primary message back.
     */
    @Test(timeout = 30000)
    public void restoresPromptActivityAndPrimaryCommitMessage() throws IOException {
        CorrectionSession.run(job, "fix the commit message", "commit-message");

        assertEquals(1, runner.prompts.size());
        assertTrue(runner.prompts.get(0), runner.prompts.get(0).contains("fix the commit message"));
        assertFalse(runner.prompts.get(0), runner.prompts.get(0).contains("primary prompt"));
        assertEquals(List.of("commit-message"), runner.activities);

        assertEquals("primary prompt", job.getPrompt());
        assertEquals("primary", job.getCurrentActivity());
        assertEquals(PRIMARY_MESSAGE, Files.readString(workDir.resolve("commit.txt")));
    }

    /** A message written by the correction session describes the real change and is kept. */
    @Test(timeout = 30000)
    public void keepsTheCorrectionSessionsOwnCommitMessage() throws IOException {
        runner.commitMessage = "Correction summary\n";

        CorrectionSession.run(job, "correct it", "deduplication");

        assertEquals("Correction summary\n", Files.readString(workDir.resolve("commit.txt")));
        assertEquals("primary prompt", job.getPrompt());
    }

    /** Without a primary message there is nothing to restore, and none is invented. */
    @Test(timeout = 30000)
    public void noPrimaryMessageMeansNoneIsWritten() throws IOException {
        Files.delete(workDir.resolve("commit.txt"));

        CorrectionSession.run(job, "correct it", "deduplication");

        assertFalse(Files.exists(workDir.resolve("commit.txt")));
    }

    /** When the session throws, the prompt, activity and primary message are still restored. */
    @Test(timeout = 30000)
    public void restoresStateWhenTheSessionThrows() throws IOException {
        runner.failure = new IllegalStateException("runner exploded");

        try {
            CorrectionSession.run(job, "correct it", "deduplication");
            fail("the runner's failure must propagate");
        } catch (IllegalStateException expected) {
            assertEquals("runner exploded", expected.getMessage());
        }

        assertEquals("primary prompt", job.getPrompt());
        assertEquals("primary", job.getCurrentActivity());
        assertEquals(PRIMARY_MESSAGE, Files.readString(workDir.resolve("commit.txt"), StandardCharsets.UTF_8));
    }

    /**
     * A session that ends normally returns the job's execution to the stage it
     * was in; one that throws leaves the stage naming the session, so the job's
     * recorded failure says which session ended it.
     */
    @Test(timeout = 30000)
    public void executionStageNamesOnlyAFailedSession() {
        job.execution().enter("running the job's work");
        CorrectionSession.run(job, "correct it", "deduplication");
        assertEquals("The job ended while running the job's work.", job.execution().describeEnding());

        runner.failure = new IllegalStateException("runner exploded");
        try {
            CorrectionSession.run(job, "review it", "review");
            fail("the runner's failure must propagate");
        } catch (IllegalStateException expected) {
            assertEquals("runner exploded", expected.getMessage());
        }
        assertEquals("The job ended while running the review session.", job.execution().describeEnding());
    }

    /**
     * Every agent session, not only a correction session, names its stage after
     * the {@link io.flowtree.jobs.agent.Phase} its activity resolves to: a rule
     * name is reported as its phase, and a primary session that throws leaves
     * the stage naming the primary session.
     */
    @Test(timeout = 30000)
    public void executionStageNamesThePhaseOfEverySession() {
        job.execution().enter("running the job's work");
        runner.failure = new IllegalStateException("maven session exploded");
        try {
            CorrectionSession.run(job, "undo it", "no-maven-dependency-changes");
            fail("the runner's failure must propagate");
        } catch (IllegalStateException expected) {
            assertEquals("maven session exploded", expected.getMessage());
        }
        assertEquals("The job ended while running the maven-dependency-protection session.",
                job.execution().describeEnding());

        job.execution().enter("running the job's work");
        job.setCurrentActivity(null);
        runner.failure = new IllegalStateException("primary session exploded");
        try {
            job.executeSingleRun();
            fail("the runner's failure must propagate");
        } catch (IllegalStateException expected) {
            assertEquals("primary session exploded", expected.getMessage());
        }
        assertEquals("The job ended while running the primary session.", job.execution().describeEnding());
    }

    /** A runner that records each session and can write a commit message or throw. */
    private final class ScriptedRunner implements AgentRunner {

        /** The prompt of each session, in order. */
        final List<String> prompts = new ArrayList<>();

        /** The job's activity during each session, in order. */
        final List<String> activities = new ArrayList<>();

        /** Commit message the session writes, or {@code null} to write none. */
        String commitMessage;

        /** Failure the session throws, or {@code null} to succeed. */
        RuntimeException failure;

        @Override
        public String getName() { return RUNNER; }

        @Override
        public AgentCapabilities capabilities() {
            return new AgentCapabilities(false, false, false, false, true, true, false,
                    Collections.emptySet());
        }

        @Override
        public AgentRunResult run(AgentRunRequest request, ConsoleFeatures logger) {
            prompts.add(request.getPrompt());
            activities.add(job.getCurrentActivity());
            if (failure != null) throw failure;
            if (commitMessage != null) {
                try {
                    Files.writeString(workDir.resolve("commit.txt"), commitMessage);
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
            }
            return new AgentRunResult(0, false, "", "sess", 10L, 5L, 1, 0.0,
                    "success", false, Collections.emptyList(), Collections.emptyMap());
        }
    }
}
