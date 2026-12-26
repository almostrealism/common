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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;

/**
 * The container engine a {@link DockerNode} drives, selected by
 * {@code nodes.<i>.engine}. An engine decides only how a {@link ContainerRequest} is
 * translated into a command line and what has to hold on the host first; what the
 * container is asked to do is the same for every engine, so podman is a setting of the
 * docker Node kind rather than a {@link NodeKind} of its own.
 *
 * <p>The engine is never detected: an entry that names none uses {@link #DOCKER}, and
 * a host with both installed uses the one its configuration names.</p>
 *
 * <p>{@link #main(String[])} makes the checks a Server makes when it builds its Nodes, so
 * an installer learns that a Node cannot run before it replaces a Server that can.</p>
 *
 * @author  Michael Murray
 * @see NodeConfig#engine()
 * @see DockerCliContainerLauncher
 * @see PodmanCliContainerLauncher
 */
public enum ContainerEngine {
	/** The {@code docker} CLI and its daemon; the default. */
	DOCKER("docker") {
		@Override
		ContainerLauncher launcher(NodeConfig config) {
			return new DockerCliContainerLauncher(config.kind().dockerContext(config));
		}
	},

	/** The {@code podman} CLI and the rootless podman service of the Server's account. */
	PODMAN("podman") {
		@Override
		ContainerLauncher launcher(NodeConfig config) {
			return new PodmanCliContainerLauncher(config);
		}
	};

	/**
	 * The label key under which every container Node advertises its engine, beside the
	 * {@link NodeKind#LABEL} label that a docker Node carries whichever engine it drives.
	 */
	public static final String LABEL = "container-engine";

	/** The {@code nodes.<i>.engine} value that selects this constant. */
	private final String key;

	/**
	 * @param key  The configuration value that selects this engine.
	 */
	ContainerEngine(String key) {
		this.key = key;
	}

	/**
	 * Returns the {@code nodes.<i>.engine} value that selects this constant.
	 *
	 * @return  The configuration key; never {@code null}.
	 */
	public String key() {
		return key;
	}

	/**
	 * Returns the launcher that runs the containers of the Node a configuration entry
	 * describes.
	 *
	 * @param config  The Node's configuration.
	 * @return  The launcher; never {@code null}.
	 * @throws IllegalStateException  If this engine cannot run the Node's containers on
	 *         this host as they are configured.
	 * @see NodeConfig#containerLauncher()
	 */
	abstract ContainerLauncher launcher(NodeConfig config);

	/**
	 * Resolves a {@code nodes.<i>.engine} configuration value to its constant.
	 *
	 * @param key  The configuration value, matched case-insensitively, or {@code null}
	 *             when the entry names no engine.
	 * @return  The matching engine; {@link #DOCKER} for {@code null}.
	 * @throws IllegalArgumentException  If no engine uses the given value.
	 */
	static ContainerEngine forKey(String key) {
		if (key == null) return DOCKER;

		String normalized = key.trim().toLowerCase(Locale.ROOT);
		for (ContainerEngine engine : values()) {
			if (engine.key.equals(normalized)) return engine;
		}
		throw new IllegalArgumentException("Unknown container engine: " + key);
	}

	/**
	 * Checks that every container Node of a node list can run its containers on this host
	 * as this account, by building each one's launcher as the Server does, and fails, which
	 * ends the process with a non-zero status, when one cannot.
	 *
	 * @param args  the path of the {@code nodes.properties} file.
	 * @throws IOException  If the file cannot be read.
	 * @throws IllegalArgumentException  If no file is named.
	 */
	public static void main(String[] args) throws IOException {
		if (args.length != 1) {
			throw new IllegalArgumentException("Usage: ContainerEngine <nodes.properties>");
		}

		Properties nodes = new Properties();
		try (InputStream in = Files.newInputStream(Path.of(args[0]))) {
			nodes.load(in);
		}

		for (NodeConfig config : NodeConfig.parse(nodes)) {
			if (!config.kind().describesHost()) config.containerLauncher();
		}
	}
}
