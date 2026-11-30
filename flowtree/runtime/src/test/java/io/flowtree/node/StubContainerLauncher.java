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

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * A {@link ContainerLauncher} that records each request and kill, and returns a
 * configured {@link StubContainerSession} without touching any real runtime. Shared by
 * {@link DockerNodeTest} and {@link ColimaNodeTest}, which drive the same launch seam
 * through different Node kinds.
 *
 * @author  Michael Murray
 */
final class StubContainerLauncher implements ContainerLauncher {

	/** The requests passed to {@link #launch(ContainerRequest)}, in order. */
	final List<ContainerRequest> requests = new ArrayList<>();

	/** The container names passed to {@link #kill(String)}. */
	final List<String> killed = Collections.synchronizedList(new ArrayList<>());

	/** The session returned for every launch. */
	private final StubContainerSession session;

	/** Run inside {@link #launch(ContainerRequest)}, or {@code null} for nothing. */
	Runnable onLaunch;

	/**
	 * @param session  the session every launch returns.
	 */
	StubContainerLauncher(StubContainerSession session) {
		this.session = session;
	}

	@Override
	public ContainerSession launch(ContainerRequest request) {
		requests.add(request);
		if (onLaunch != null) onLaunch.run();
		return session.named(request.name());
	}

	@Override
	public void kill(String containerName) {
		killed.add(containerName);
	}
}
