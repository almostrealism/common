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

package io.flowtree.api;

import fi.iki.elonen.NanoHTTPD.Response;
import io.flowtree.controller.PostCompletionCommandValidator;
import io.flowtree.controller.PromptTestInstructionLinter;
import io.flowtree.github.GitHubProxyHandler;
import org.almostrealism.io.Console;
import org.almostrealism.io.ConsoleFeatures;

/**
 * Enforces the "no broad test runs" rule against a job submission's shell command(s) and
 * free-text prompt, on behalf of {@link FlowTreeApiEndpoint#handleSubmit}.
 *
 * <p>Extracted from {@code FlowTreeApiEndpoint} so the {@code command}/{@code
 * postCompletionCommand} check ({@link PostCompletionCommandValidator}) and the {@code prompt}
 * check ({@link PromptTestInstructionLinter}) -- both halves of the same "no bypass" rule --
 * have a single home instead of inflating the endpoint's already-long dispatch method; see
 * {@code flowtree/CLAUDE.md}'s guidance that a file near its length cap should be refactored
 * into a cohesive collaborator rather than compressed, following the same pattern already used
 * by {@link ShellCommandSubmissionHandler} and {@link WorkstreamRegistrationHandler}.</p>
 *
 * @author Michael Murray
 * @see FlowTreeApiEndpoint
 * @see PostCompletionCommandValidator
 * @see PromptTestInstructionLinter
 */
final class TestExecutionLimitsSubmissionValidator implements ConsoleFeatures {

    /** Builds the 400 response that rejects a submission. */
    private final GitHubProxyHandler.ErrorResponder badRequest;

    /** The console every rejection is logged to. */
    private final Console console;

    /**
     * Constructs a new validator that rejects a submission through the given responder
     * and logs each rejection to the given console.
     *
     * @param badRequest builds the 400 response carrying a rejection message
     * @param console    the console each rejection is logged to; the submitting
     *                   endpoint passes its own, so rejections appear in its log
     */
    TestExecutionLimitsSubmissionValidator(GitHubProxyHandler.ErrorResponder badRequest, Console console) {
        this.badRequest = badRequest;
        this.console = console;
    }

    /**
     * Returns the console this validator logs rejections to.
     *
     * @return the console supplied at construction
     */
    @Override
    public Console console() {
        return console;
    }

    /**
     * Validates {@code command}, {@code postCompletionCommand}, and {@code prompt} against the
     * "no broad test runs" rule. There is no bypass for either check; see
     * {@link PostCompletionCommandValidator} and {@link PromptTestInstructionLinter}.
     *
     * @param workstreamId          the resolved workstream identifier, for logging
     * @param command               a shell-command job's command, or {@code null}
     * @param postCompletionCommand a coding-agent job's post-completion command, or {@code null}
     * @param prompt                the job's free-text prompt, or {@code null}
     * @return an error {@link Response} to reject the submission, or {@code null} to continue
     */
    Response validate(String workstreamId, String command, String postCompletionCommand, String prompt) {
        for (String candidate : new String[] {command, postCompletionCommand}) {
            PostCompletionCommandValidator validator = new PostCompletionCommandValidator(candidate).validate();
            if (validator.hasViolations()) {
                log("Rejected job submission for workstream " + workstreamId
                        + ": broad test-run command (" + validator.getViolations().get(0) + ")");
                return badRequest.respond(validator.formatRejection());
            }
        }
        // A direct /api/submit caller has no other path to the prompt-instruction check
        // ar-manager's workstream_submit_task applies; see PromptTestInstructionLinter's javadoc.
        PromptTestInstructionLinter promptLinter = new PromptTestInstructionLinter(prompt).lint();
        if (promptLinter.hasViolations()) {
            log("Rejected job submission for workstream " + workstreamId
                    + ": broad test-run prompt instruction (" + promptLinter.getViolations().get(0) + ")");
            return badRequest.respond(promptLinter.formatRejection());
        }
        return null;
    }
}
