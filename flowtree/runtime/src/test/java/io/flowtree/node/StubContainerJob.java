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

package io.flowtree.node;

import io.flowtree.job.Job;
import org.almostrealism.io.JobOutput;

import java.util.Collections;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * A minimal {@link Job} that records an output consumer, so a container Node's
 * forwarding of container output can be observed. Shared by {@link DockerNodeTest} and
 * {@link ColimaNodeTest}.
 *
 * @author  Michael Murray
 */
final class StubContainerJob implements Job {

	/** The task identifier. */
	private final String taskId;

	/** Completed by {@link #run()}. */
	private final CompletableFuture<Void> future = new CompletableFuture<>();

	/** The registered output consumer, or {@code null}. */
	private Consumer<JobOutput> outputConsumer;

	/** Thrown from {@link #encode()} when set, to simulate an encoding failure. */
	private RuntimeException encodeFailure;

	/**
	 * @param taskId  the task identifier.
	 */
	StubContainerJob(String taskId) {
		this.taskId = taskId;
	}

	/**
	 * Makes this job's wire encoding fail, so a launch can be exercised against a job
	 * that cannot be serialized.
	 *
	 * @param failure  the exception {@link #encode()} should throw.
	 * @return  this job.
	 */
	StubContainerJob failingToEncode(RuntimeException failure) {
		this.encodeFailure = failure;
		return this;
	}

	@Override
	public void run() {
		future.complete(null);
	}

	@Override
	public void set(String key, String value) {
	}

	@Override
	public String encode() {
		if (encodeFailure != null) throw encodeFailure;
		return StubContainerJob.class.getName() + "::id:=" + taskId;
	}

	@Override
	public String getTaskId() {
		return taskId;
	}

	@Override
	public String getTaskString() {
		return "StubContainerJob[" + taskId + "]";
	}

	@Override
	public Map<String, String> getRequiredLabels() {
		return Collections.emptyMap();
	}

	@Override
	public void setOutputConsumer(Consumer<JobOutput> outputConsumer) {
		this.outputConsumer = outputConsumer;
	}

	@Override
	public Consumer<JobOutput> getOutputConsumer() {
		return outputConsumer;
	}

	@Override
	public CompletableFuture<Void> getCompletableFuture() {
		return future;
	}
}
