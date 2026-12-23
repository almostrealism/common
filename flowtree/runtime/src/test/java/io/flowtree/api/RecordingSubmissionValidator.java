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

import org.almostrealism.io.Console;

import java.util.List;

/**
 * A {@link TestExecutionLimitsSubmissionValidator} whose log lines are also recorded
 * in a list, so a test can check what a rejection logged.
 */
class RecordingSubmissionValidator extends TestExecutionLimitsSubmissionValidator {

    /** The console the validator logs to; a child of the root console that records each line. */
    private final Console console;

    /**
     * Creates a validator that rejects through a {@link BadRequestResponder} and
     * appends every line it logs to {@code lines}.
     *
     * @param lines the list each logged line is appended to
     */
    RecordingSubmissionValidator(List<String> lines) {
        super(new BadRequestResponder());
        this.console = Console.root().child().addListener(text -> {
            if (!text.isBlank()) lines.add(text);
        });
    }

    /**
     * Returns the recording console.
     *
     * @return the console this validator logs to
     */
    @Override
    public Console console() {
        return console;
    }
}
