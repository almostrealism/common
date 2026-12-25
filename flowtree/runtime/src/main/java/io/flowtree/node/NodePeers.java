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

import io.flowtree.msg.Connection;
import io.flowtree.msg.NodeProxy;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * The peer {@link Connection}s of a {@link Node}: the links to individual Nodes on other Servers
 * through which it sends and receives jobs, bounded to a maximum count.
 *
 * <p>Every operation is atomic with respect to the others, so the Node's activity thread and the
 * message threads that add and drop connections can share one set.</p>
 *
 * @author Michael Murray
 * @see Node
 */
public final class NodePeers {

	/** The connections, in the order they were made. Also the monitor operations hold. */
	private final Set<Connection> connections = new LinkedHashSet<>();

	/** The most connections kept. */
	private final int max;

	/**
	 * Creates an empty set that keeps at most {@code max} connections.
	 *
	 * @param max  the most connections kept
	 */
	public NodePeers(int max) {
		this.max = max;
	}

	/**
	 * Returns the most connections kept.
	 *
	 * @return  the maximum
	 */
	public int max() { return max; }

	/**
	 * Returns the number of connections.
	 *
	 * @return  the number
	 */
	public int size() {
		synchronized (connections) {
			return connections.size();
		}
	}

	/**
	 * Returns a copy of the connections.
	 *
	 * @return  the connections, in the order they were made
	 */
	public Connection[] toArray() {
		synchronized (connections) {
			return connections.toArray(new Connection[0]);
		}
	}

	/**
	 * Returns whether a connection runs over {@code proxy}.
	 *
	 * @param proxy  the server connection
	 * @return  whether one does
	 */
	public boolean usesProxy(NodeProxy proxy) {
		synchronized (connections) {
			for (Connection c : connections) {
				if (c.getNodeProxy() == proxy) return true;
			}
		}
		return false;
	}

	/**
	 * Adds {@code c} unless the set is full or already holds a connection to the same remote Node
	 * over the same proxy.
	 *
	 * @param c  the connection
	 * @return  whether it was added
	 */
	public boolean add(Connection c) {
		synchronized (connections) {
			if (connections.size() >= max) return false;
			for (Connection pc : connections) {
				if (c.getRemoteNodeId() == pc.getRemoteNodeId()
						&& c.getNodeProxy() == pc.getNodeProxy()) return false;
			}
			return connections.add(c);
		}
	}

	/**
	 * Removes {@code c}.
	 *
	 * @param c  the connection
	 * @return  the number of connections removed
	 */
	public int remove(Connection c) {
		synchronized (connections) {
			return connections.remove(c) ? 1 : 0;
		}
	}

	/**
	 * Removes every connection that runs over {@code proxy}.
	 *
	 * @param proxy  the server connection
	 * @return  the number of connections removed
	 */
	public int removeAll(NodeProxy proxy) {
		synchronized (connections) {
			int before = connections.size();
			connections.removeIf(c -> c.getNodeProxy() == proxy);
			return before - connections.size();
		}
	}

	/**
	 * Returns a connection chosen at random, optionally favouring the least busy by the activity
	 * rating each remote group reports: a connection whose rating is {@code r} is weighted
	 * {@code max(0, 1 - r)}, and when every weight is zero the choice is uniform.
	 *
	 * @param weighted  whether to weight the choice by activity rating
	 * @return  the chosen connection, or {@code null} when there are none
	 */
	public Connection random(boolean weighted) {
		Connection[] c = toArray();
		if (c.length == 0) return null;

		double r = Math.random();
		if (weighted) {
			double[] w = new double[c.length];
			double sum = 0.0;
			for (int i = 0; i < c.length; i++) {
				w[i] = Math.max(0, 1 - c[i].getActivityRating());
				sum += w[i];
			}

			double t = 0.0;
			for (int i = 0; i < w.length && sum > 0; i++) {
				t += w[i] / sum;
				if (r < t) return c[i];
			}
		}
		return c[(int) (r * c.length)];
	}
}
