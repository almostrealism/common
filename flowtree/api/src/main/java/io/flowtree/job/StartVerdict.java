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

package io.flowtree.job;

/**
 * The answer a worker receives when, just before starting a {@link Job}, it asks whether that
 * copy of the job may start ({@link Job#claimStart(String)}).
 *
 * <p>A job can be offered to more than one worker, and only one of them may run it. The
 * dispatcher that offered the job grants the first claim and refuses every later one, so the
 * worker holding a refused copy drops it. When the dispatcher cannot be asked, the worker keeps
 * the job and asks again rather than starting it without permission or losing it.</p>
 *
 * @author Michael Murray
 */
public enum StartVerdict {
	/** The job may start on the worker that asked. */
	GRANTED,
	/** The job has already started elsewhere or was withdrawn; the worker drops its copy. */
	REFUSED,
	/** The dispatcher could not be asked; the worker keeps the job and asks again later. */
	RETRY
}
