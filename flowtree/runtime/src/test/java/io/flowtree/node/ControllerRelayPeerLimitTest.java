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

import io.flowtree.Server;
import io.flowtree.controller.ControllerServerConfig;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.util.Properties;

/**
 * Verifies the relay peer limit of the FlowTree controller's Server: the default of
 * {@link ControllerServerConfig#DEFAULT_RELAY_PEERS_MAX}, the
 * {@value ControllerServerConfig#RELAY_PEERS_MAX_VARIABLE} override, and that a
 * {@link NodeGroup} built from the controller's properties gives its relay Node that
 * limit, or refuses to start when the limit is not positive. The override is supplied as a system property, which
 * {@code SystemUtils.getProperty} consults before the environment. Lives in the node
 * package to reach the package-private relay Node; no Server is started and no port is
 * bound, and offline mode keeps the group from contacting a live controller.
 *
 * @author Michael Murray
 */
public class ControllerRelayPeerLimitTest extends OfflineNodeTestBase {

	/** Value of the override property before each test, restored afterwards. */
	private String originalOverride;

	/** Captures and clears the override so each test starts from an unset variable. */
	@Before
	public void clearOverride() {
		originalOverride = System.getProperty(ControllerServerConfig.RELAY_PEERS_MAX_VARIABLE);
		System.clearProperty(ControllerServerConfig.RELAY_PEERS_MAX_VARIABLE);
	}

	/** Restores the override property to its value before the test. */
	@After
	public void restoreOverride() {
		if (originalOverride == null) {
			System.clearProperty(ControllerServerConfig.RELAY_PEERS_MAX_VARIABLE);
		} else {
			System.setProperty(ControllerServerConfig.RELAY_PEERS_MAX_VARIABLE, originalOverride);
		}
	}

	/**
	 * Returns the relay peer limit the controller's Server properties carry when the
	 * override is set to the given value.
	 *
	 * @param value the override value, or {@code null} to leave it unset
	 * @return the value of {@link NodeGroup#RELAY_PEERS_MAX_PROPERTY}
	 */
	private static int configuredLimit(String value) {
		if (value != null) {
			System.setProperty(ControllerServerConfig.RELAY_PEERS_MAX_VARIABLE, value);
		}

		Properties p = ControllerServerConfig.fromEnvironment(0).toProperties();
		return Integer.parseInt(p.getProperty(NodeGroup.RELAY_PEERS_MAX_PROPERTY));
	}

	/** An unset variable gives the controller default of 100. */
	@Test(timeout = 20000)
	public void unsetVariableGivesDefault() {
		Assert.assertEquals(100, ControllerServerConfig.DEFAULT_RELAY_PEERS_MAX);
		Assert.assertEquals(100, configuredLimit(null));
	}

	/** A blank variable gives the default. */
	@Test(timeout = 20000)
	public void blankVariableGivesDefault() {
		Assert.assertEquals(100, configuredLimit(""));
		Assert.assertEquals(100, configuredLimit("   "));
	}

	/** A valid positive override is used. */
	@Test(timeout = 20000)
	public void validOverrideIsUsed() {
		Assert.assertEquals(250, configuredLimit("250"));
		Assert.assertEquals(7, configuredLimit(" 7 "));
	}

	/** An override that is not an integer gives the default, per {@code SystemUtils.getInt}. */
	@Test(timeout = 20000)
	public void nonIntegerOverrideGivesDefault() {
		Assert.assertEquals(100, configuredLimit("lots"));
		Assert.assertEquals(100, configuredLimit("12.5"));
	}

	/** A zero or negative override is passed through unchanged, for NodeGroup to reject. */
	@Test(timeout = 20000)
	public void nonPositiveOverrideIsPassedThrough() {
		Assert.assertEquals(0, configuredLimit("0"));
		Assert.assertEquals(-3, configuredLimit("-3"));
	}

	/** The controller's Server runs no worker Nodes, so the relay is its only Node. */
	@Test(timeout = 20000)
	public void controllerRunsNoWorkerNodes() {
		Properties p = ControllerServerConfig.fromEnvironment(7766).toProperties();
		Assert.assertEquals("7766", p.getProperty(Server.PORT_PROPERTY));
		Assert.assertEquals("0", p.getProperty(NodeGroup.INITIAL_NODES_PROPERTY));
		Assert.assertEquals("100", p.getProperty(NodeGroup.NODE_JOBS_MAX_PROPERTY));
		Assert.assertEquals(String.valueOf(Node.MIN_SLEEP_MILLIS), p.getProperty(NodeGroup.SLEEP_PROPERTY));
	}

	/** The group built from the controller's properties actually sleeps the requested interval. */
	@Test(timeout = 20000)
	public void groupUsesControllerSleep() {
		NodeGroup group = new NodeGroup(ControllerServerConfig.fromEnvironment(0).toProperties(), null);
		Assert.assertEquals(ControllerServerConfig.GROUP_SLEEP_MILLIS, group.getSleep());
	}

	/** The relay queue depth reaches the relay Node of the group built from the properties. */
	@Test(timeout = 20000)
	public void relayNodeUsesControllerQueueDepth() {
		NodeGroup group = new NodeGroup(ControllerServerConfig.fromEnvironment(0).toProperties(), null);
		Assert.assertEquals(ControllerServerConfig.RELAY_JOBS_MAX, group.getRelayNode().getMaxJobs());
	}

	/** A group built from the default controller properties gives its relay 100 peers. */
	@Test(timeout = 20000)
	public void relayNodeUsesDefaultLimit() {
		NodeGroup group = new NodeGroup(ControllerServerConfig.fromEnvironment(0).toProperties(), null);
		Assert.assertEquals(0, group.getNodes().length);
		Assert.assertEquals(100, group.getRelayNode().getMaxPeers());
	}

	/** A group built from overridden controller properties gives its relay the override. */
	@Test(timeout = 20000)
	public void relayNodeUsesOverriddenLimit() {
		System.setProperty(ControllerServerConfig.RELAY_PEERS_MAX_VARIABLE, "37");
		NodeGroup group = new NodeGroup(ControllerServerConfig.fromEnvironment(0).toProperties(), null);
		Assert.assertEquals(37, group.getRelayNode().getMaxPeers());
	}

	/** A non-positive override stops the controller's group from starting, naming the property. */
	@Test(timeout = 20000)
	public void nonPositiveOverrideIsRejectedByNodeGroup() {
		for (String value : new String[] { "0", "-1" }) {
			System.setProperty(ControllerServerConfig.RELAY_PEERS_MAX_VARIABLE, value);
			Properties p = ControllerServerConfig.fromEnvironment(0).toProperties();
			IllegalArgumentException e = Assert.assertThrows(IllegalArgumentException.class,
					() -> new NodeGroup(p, null));
			Assert.assertTrue(e.getMessage(), e.getMessage().contains(NodeGroup.RELAY_PEERS_MAX_PROPERTY));
		}
	}
}
