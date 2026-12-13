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

package io.flowtree.cli;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.net.InetAddress;

import static org.junit.Assert.assertEquals;

/**
 * Unit test for {@link FlowTreeCli#getHostName()}, which resolves the local host
 * address used to build the interactive prompt. The interactive &AElig;sh console
 * loop started by {@link FlowTreeCli#start()} needs a real terminal and is not
 * driven here; only the host-name resolution, which is independent of the
 * console, is asserted.
 */
public class FlowTreeCliTest extends TestSuiteBase {

	/**
	 * {@link FlowTreeCli#getHostName()} returns the local host address, matching a
	 * direct {@link InetAddress#getLocalHost()} lookup, or falls back to
	 * {@code "localhost"} when the address cannot be resolved — in which case the
	 * direct lookup fails the same way and the test proves the fallback contract.
	 */
	@Test(timeout = 30000)
	public void getHostNameMatchesLocalHostLookup() {
		FlowTreeCli cli = new FlowTreeCli();

		String expected;
		try {
			expected = InetAddress.getLocalHost().getHostAddress();
		} catch (Exception e) {
			expected = "localhost";
		}

		assertEquals(expected, cli.getHostName());
	}
}
