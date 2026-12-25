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

import io.flowtree.Server;
import io.flowtree.node.NodeGroup;
import org.almostrealism.io.Console;
import org.almostrealism.io.SystemUtils;

import java.util.Properties;

/**
 * Configuration of the FlowTree {@link Server} that the {@link FlowTreeController}
 * runs for inbound agent connections.
 *
 * <p>The controller runs no worker Nodes: its built-in relay Node is the only Node
 * agents can peer with, and jobs reach an agent only over such a peer connection.
 * The relay's peer limit therefore bounds the whole fleet. Peers are counted per
 * remote Node rather than per host, so a host running several Nodes uses several
 * slots. The general {@code NodeGroup} default of 10 is far too small for that role,
 * so the controller uses {@link #DEFAULT_RELAY_PEERS_MAX} unless the
 * {@value #RELAY_PEERS_MAX_VARIABLE} environment variable (or system property, per
 * {@link SystemUtils#getProperty(String)}) names another positive integer.</p>
 *
 * <p>The limit is written as {@link NodeGroup#RELAY_PEERS_MAX_PROPERTY}, which applies
 * to the relay Node; {@link NodeGroup#NODE_PEERS_MAX_PROPERTY} applies only to worker
 * Nodes.</p>
 *
 * @author Michael Murray
 */
public class ControllerServerConfig {
	/** Environment variable (or system property) that overrides the relay peer limit. */
	public static final String RELAY_PEERS_MAX_VARIABLE = "FLOWTREE_RELAY_PEERS_MAX";

	/** Relay peer limit used when {@link #RELAY_PEERS_MAX_VARIABLE} is unset, blank or invalid. */
	public static final int DEFAULT_RELAY_PEERS_MAX = 100;

	/** Port on which the Server accepts inbound agent connections. */
	private final int port;

	/** Maximum number of remote Nodes the relay Node will peer with. */
	private final int relayPeersMax;

	/**
	 * Creates a configuration with an explicit relay peer limit.
	 *
	 * @param port          the port on which the Server accepts inbound agent connections
	 * @param relayPeersMax the maximum number of remote Nodes the relay Node will peer with
	 * @throws IllegalArgumentException if {@code relayPeersMax} is not positive
	 */
	public ControllerServerConfig(int port, int relayPeersMax) {
		if (relayPeersMax <= 0) {
			throw new IllegalArgumentException("relayPeersMax must be positive: " + relayPeersMax);
		}

		this.port = port;
		this.relayPeersMax = relayPeersMax;
	}

	/**
	 * Creates the configuration for the given port, reading the relay peer limit from
	 * {@value #RELAY_PEERS_MAX_VARIABLE} through {@link SystemUtils#getInt(String)}. A
	 * missing, blank or invalid value gives {@link #DEFAULT_RELAY_PEERS_MAX}, as does a
	 * value that is not positive, with a warning naming the variable and the value, so a
	 * typo never stops the controller from starting or leaves its relay unable to accept
	 * peers.
	 *
	 * @param port the port on which the Server accepts inbound agent connections
	 * @return the configuration
	 */
	public static ControllerServerConfig fromEnvironment(int port) {
		int limit = SystemUtils.getInt(RELAY_PEERS_MAX_VARIABLE).orElse(DEFAULT_RELAY_PEERS_MAX);
		if (limit <= 0) {
			Console.root().warn("Ignoring " + RELAY_PEERS_MAX_VARIABLE + "=" + limit
					+ ": not positive; using " + DEFAULT_RELAY_PEERS_MAX);
			limit = DEFAULT_RELAY_PEERS_MAX;
		}

		return new ControllerServerConfig(port, limit);
	}

	/** Returns the port on which the Server accepts inbound agent connections. */
	public int getPort() { return port; }

	/** Returns the maximum number of remote Nodes the relay Node will peer with. */
	public int getRelayPeersMax() { return relayPeersMax; }

	/**
	 * Builds the {@link Properties} the controller's {@link Server} is constructed with:
	 * no worker Nodes, so the relay Node is the sole connection point, with its peer
	 * limit set to {@link #getRelayPeersMax()}.
	 *
	 * @return a new properties object describing the Server
	 */
	public Properties toProperties() {
		Properties p = new Properties();
		p.setProperty(Server.PORT_PROPERTY, String.valueOf(port));
		p.setProperty(NodeGroup.INITIAL_NODES_PROPERTY, "0");
		p.setProperty(NodeGroup.NODE_JOBS_MAX_PROPERTY, "100");
		p.setProperty(NodeGroup.RELAY_PEERS_MAX_PROPERTY, String.valueOf(relayPeersMax));
		p.setProperty(NodeGroup.SLEEP_PROPERTY, "2000");
		return p;
	}
}
