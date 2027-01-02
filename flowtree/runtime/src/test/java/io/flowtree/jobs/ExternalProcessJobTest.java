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

import io.flowtree.job.Job;
import io.flowtree.job.JobFactory;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Pins the command encoding of {@link ExternalProcessJob} and how its
 * {@link ExternalProcessJob.Factory} hands out one job per command set.
 */
public class ExternalProcessJobTest extends TestSuiteBase {

    /** The command string joins the commands with the command separator. */
    @Test(timeout = 10000)
    public void commandStringJoinsCommands() {
        ExternalProcessJob job = new ExternalProcessJob("t1", List.of("echo a", "echo b"));
        assertEquals("echo a" + ExternalProcessJob.COMMAND_SEPARATOR + "echo b", job.getCommandString());
        assertEquals("t1", job.getTaskId());
        assertNull(job.getTaskString());
    }

    /**
     * Encoding Base64-wraps the command string, so shell syntax that would
     * collide with the wire separators survives a round trip through
     * {@link ExternalProcessJob#set}.
     */
    @Test(timeout = 10000)
    public void encodeAndSetRoundTripShellSyntax() {
        List<String> commands = List.of("echo 'a::b:=c' | tr a b", "test -n \"$HOME\" && echo ok");
        ExternalProcessJob job = new ExternalProcessJob("t2", commands);

        String encoded = job.encode();
        String prefix = ExternalProcessJob.class.getName() + "::cmd:=";
        assertTrue(encoded, encoded.startsWith(prefix));
        String payload = encoded.substring(prefix.length());
        assertEquals(job.getCommandString(),
                new String(Base64.getDecoder().decode(payload), StandardCharsets.UTF_8));

        ExternalProcessJob decoded = new ExternalProcessJob();
        decoded.set("cmd", payload);
        assertEquals(job.getCommandString(), decoded.getCommandString());
    }

    /**
     * A factory that adds nothing to the inherited encoding keeps its task ID
     * across an encode and decode, so its jobs still belong to the same task.
     */
    @Test(timeout = 10000)
    public void factoryKeepsItsTaskIdOnTheWire() {
        ExternalProcessJob.Factory factory = new ExternalProcessJob.Factory();
        assertEquals(factory.getTaskId(), JobFactory.decode(factory.encode()).getTaskId());
    }

    /** Any key other than {@code cmd} is rejected. */
    @Test(timeout = 10000)
    public void unknownKeyIsRejected() {
        ExternalProcessJob job = new ExternalProcessJob("t3", List.of("true"));
        try {
            job.set("other", "x");
            fail("an unknown key must be rejected");
        } catch (IllegalArgumentException expected) {
            assertEquals("true", job.getCommandString());
        }
    }

    /**
     * A factory emits one job per command set, in order, under its own task
     * id, reports its progress, and then signals exhaustion with {@code null}.
     */
    @Test(timeout = 10000)
    public void factoryEmitsOneJobPerCommandSet() {
        ExternalProcessJob.Factory factory = new ExternalProcessJob.Factory(
                List.of("echo one", "echo two"), List.of("echo three"));
        assertEquals(List.of("echo one" + ExternalProcessJob.COMMAND_SEPARATOR + "echo two", "echo three"),
                factory.getCommands());
        assertEquals(0.0, factory.getCompleteness(), 0.0);

        Job first = factory.nextJob();
        assertEquals(factory.getTaskId(), first.getTaskId());
        assertEquals(List.of("echo one", "echo two"),
                List.of(((ExternalProcessJob) first).getCommandString()
                        .split(ExternalProcessJob.COMMAND_SEPARATOR)));
        assertEquals(0.5, factory.getCompleteness(), 0.0);

        Job second = factory.nextJob();
        assertEquals("echo three", ((ExternalProcessJob) second).getCommandString());
        assertEquals(1.0, factory.getCompleteness(), 0.0);

        assertNull(factory.nextJob());
        assertNull(factory.nextJob());
    }

    /** Each factory gets its own task id, and its string form is its wire encoding. */
    @Test(timeout = 10000)
    public void factoriesHaveDistinctTaskIds() {
        ExternalProcessJob.Factory a = new ExternalProcessJob.Factory(List.of("true"));
        ExternalProcessJob.Factory b = new ExternalProcessJob.Factory(List.of("true"));
        assertNotEquals(a.getTaskId(), b.getTaskId());
        assertEquals(a.encode(), a.toString());
    }
}
