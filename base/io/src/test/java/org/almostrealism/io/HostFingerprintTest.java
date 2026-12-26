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

package org.almostrealism.io;

import org.junit.Assert;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;

/**
 * Locks the {@link HostFingerprint#node()} contract directly in base/io: the
 * concise node identity is always a non-empty {@code "hostname (address)"}
 * string that never throws, and it is exactly the identity segment of the full
 * {@link HostFingerprint#describe()} block (everything before the {@code " | "}
 * separator), so the heartbeat payload's node and the diagnostic fingerprint
 * can never disagree on who the host is.
 */
public class HostFingerprintTest {

	/** Stands in for the root of a container's file system. */
	@Rule
	public final TemporaryFolder folder = new TemporaryFolder();

	/** The node identity is a non-empty single line shaped {@code hostname (address)}. */
	@Test(timeout = 10000)
	public void nodeIsNonEmptySingleLine() {
		String node = HostFingerprint.node();
		Assert.assertNotNull("node() must never return null", node);
		Assert.assertFalse("node() must never be empty", node.isEmpty());
		Assert.assertFalse("node() is a single line", node.contains("\n"));
		Assert.assertTrue("node() carries the address in parentheses",
				node.contains(" (") && node.endsWith(")"));
	}

	/** The node identity matches the identity segment of the full fingerprint. */
	@Test(timeout = 10000)
	public void nodeMatchesDescribeIdentitySegment() {
		String describe = HostFingerprint.describe();
		int sep = describe.indexOf(" | ");
		Assert.assertTrue("describe() starts with the identity segment", sep > 0);
		Assert.assertEquals("node() is exactly describe()'s identity segment",
				describe.substring(0, sep), HostFingerprint.node());
	}

	/**
	 * The host name in the node identity is the local host's name as a direct
	 * {@link InetAddress#getLocalHost()} lookup reports it, or {@code "unknown"}
	 * when that lookup fails.
	 */
	@Test(timeout = 10000)
	public void nodeStartsWithLocalHostName() {
		Assert.assertTrue("node() begins with the local host name",
				HostFingerprint.node().startsWith(expectedHostname() + " ("));
	}

	/**
	 * {@link HostFingerprint#hostname()}, the shared lookup that log lines naming
	 * the host also use, reports the local host name (or {@code "unknown"}) and is
	 * exactly the name that leads the node identity.
	 */
	@Test(timeout = 10000)
	public void hostnameMatchesLocalHostLookup() {
		Assert.assertEquals(expectedHostname(), HostFingerprint.hostname());
		Assert.assertTrue("node() begins with hostname()",
				HostFingerprint.node().startsWith(HostFingerprint.hostname() + " ("));
	}

	/** The container engine is told from the marker file each one leaves in its containers. */
	@Test(timeout = 10000)
	public void containerEngineIsNamedFromItsMarker() throws IOException {
		File root = folder.getRoot();
		Assert.assertEquals("no container", HostFingerprint.container(root));

		Assert.assertTrue(new File(root, ".dockerenv").createNewFile());
		Assert.assertEquals("docker", HostFingerprint.container(root));

		Assert.assertTrue(new File(folder.newFolder("run"), ".containerenv").createNewFile());
		Assert.assertEquals("podman", HostFingerprint.container(root));
	}

	/**
	 * Returns the host name a direct lookup reports, with the fallback the
	 * fingerprint documents for an unresolvable host.
	 *
	 * @return the expected local host name
	 */
	private static String expectedHostname() {
		try {
			return InetAddress.getLocalHost().getHostName();
		} catch (UnknownHostException e) {
			return "unknown";
		}
	}
}
