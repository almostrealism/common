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

package io.flowtree.aws;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Test;

import java.security.KeyPair;
import java.security.interfaces.RSAPublicKey;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * Locks the RSA key-size floor of {@link KMSEngine#genKeyPair(String, int)}, which
 * {@link Encryptor} uses for its S3 encryption materials. RSA-1024 was once generated
 * here; these tests fail if a sub-floor key can be produced again or if the requested
 * size is silently ignored.
 */
public class KMSEngineKeySizeTest extends TestSuiteBase {

	/** The floor is at least the 3072-bit level that gives roughly 128-bit classical security. */
	@Test(timeout = 60000)
	public void floorIsAtLeast3072() {
		assertTrue(KMSEngine.MIN_RSA_KEY_SIZE >= 3072);
	}

	/** A key generated at the floor has exactly the requested modulus length. */
	@Test(timeout = 120000)
	public void generatesRequestedRsaModulus() throws Exception {
		KeyPair pair = KMSEngine.genKeyPair(KMSEngine.RSA, KMSEngine.MIN_RSA_KEY_SIZE);
		RSAPublicKey key = (RSAPublicKey) pair.getPublic();
		assertEquals(KMSEngine.MIN_RSA_KEY_SIZE, key.getModulus().bitLength());
	}

	/** The legacy 1024-bit size that {@link Encryptor} once used is refused. */
	@Test(timeout = 60000)
	public void refusesRsa1024() throws Exception {
		assertRefused(KMSEngine.RSA, 1024);
	}

	/** The 2048-bit size is below the floor as well, whatever the algorithm name's case. */
	@Test(timeout = 60000)
	public void refusesRsa2048() throws Exception {
		assertRefused("rsa", 2048);
	}

	/**
	 * Asserts that generating a key of the given size is refused.
	 *
	 * @param algorithm the key algorithm name
	 * @param bits the requested key size
	 * @throws Exception if the algorithm is unavailable
	 */
	private void assertRefused(String algorithm, int bits) throws Exception {
		try {
			KMSEngine.genKeyPair(algorithm, bits);
			fail(algorithm + " key of " + bits + " bits should have been refused");
		} catch (IllegalArgumentException expected) {
			assertTrue(expected.getMessage().contains(String.valueOf(KMSEngine.MIN_RSA_KEY_SIZE)));
		}
	}
}
