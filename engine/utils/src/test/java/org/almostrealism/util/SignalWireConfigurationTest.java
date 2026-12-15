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

package org.almostrealism.util;

import org.junit.After;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

/**
 * Tests that {@link SignalWireDeliveryProvider#fromConfiguration(URL)} closes the stream it
 * opens, both after a successful read and when the configuration cannot be parsed. The
 * configuration is served from an in-memory URL so that no provider is attached and no file
 * handle is involved. The rate limit a configuration applies is reset to its defaults after
 * each test.
 */
public class SignalWireConfigurationTest extends TestSuiteBase {

	/**
	 * Serves fixed content and records whether the stream it handed out was closed.
	 */
	private static class TrackingHandler extends URLStreamHandler {
		/** The bytes served for every connection. */
		private final byte[] content;

		/** Whether the most recently opened stream has been closed. */
		private boolean closed;

		/** Creates a handler serving the given text. */
		TrackingHandler(String content) {
			this.content = content.getBytes(StandardCharsets.ISO_8859_1);
		}

		/** Returns a URL whose streams come from this handler. */
		URL url() throws IOException {
			return new URL(null, "tracking:signalwire.properties", this);
		}

		@Override
		protected URLConnection openConnection(URL u) {
			return new URLConnection(u) {
				@Override
				public void connect() { }

				@Override
				public InputStream getInputStream() {
					return new ByteArrayInputStream(content) {
						@Override
						public void close() throws IOException {
							closed = true;
							super.close();
						}
					};
				}
			};
		}
	}

	/** Restores the default rate limit that a configuration read by a test may have changed. */
	@After
	public void restoreDefaultLimit() {
		SignalWireDeliveryProvider.configureLimit(new Properties());
	}

	/** A readable configuration yields a configured provider and its stream is closed. */
	@Test(timeout = 10000)
	public void streamIsClosedAfterRead() throws IOException {
		TrackingHandler handler = new TrackingHandler("sw.space=example\nalert.max_messages=5\n");

		SignalWireDeliveryProvider provider = SignalWireDeliveryProvider.fromConfiguration(handler.url());

		Assert.assertNotNull(provider);
		Assert.assertEquals(5, SignalWireDeliveryProvider.messageLimit());
		Assert.assertTrue("The configuration stream was left open", handler.closed);
	}

	/** A configuration that cannot be parsed still has its stream closed. */
	@Test(timeout = 10000)
	public void streamIsClosedWhenReadFails() throws IOException {
		TrackingHandler handler = new TrackingHandler("sw.space=\\u00zz\n");

		try {
			SignalWireDeliveryProvider.fromConfiguration(handler.url());
			Assert.fail("A malformed escape was accepted");
		} catch (IllegalArgumentException expected) {
			Assert.assertTrue("The configuration stream was left open", handler.closed);
		}
	}
}
