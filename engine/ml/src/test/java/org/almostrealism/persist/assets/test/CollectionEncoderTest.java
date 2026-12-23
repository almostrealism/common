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

package org.almostrealism.persist.assets.test;

import org.almostrealism.persist.assets.CollectionDataReference;
import org.almostrealism.persist.assets.CollectionEncoder;
import org.almostrealism.persist.assets.EncodedMessage;
import org.almostrealism.protobuf.Collections;
import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.nio.ByteBuffer;

/**
 * Tests that {@link CollectionEncoder} rejects a stored shape carrying a negative dimension
 * itself, naming the axis, rather than leaving it to the shape constructor or, where another
 * axis is zero, silently treating the corrupt collection as an empty one.
 */
public class CollectionEncoderTest extends TestSuiteBase {
	/**
	 * Builds collection data whose shape has the given dimensions and no values.
	 *
	 * @param dims the stored dimensions
	 * @return the collection data
	 */
	private Collections.CollectionData data(int... dims) {
		Collections.TraversalPolicyData.Builder shape = Collections.TraversalPolicyData.newBuilder();
		for (int d : dims) shape.addDims(d);
		return Collections.CollectionData.newBuilder().setTraversalPolicy(shape).build();
	}

	/**
	 * Decodes the given data, expecting it to be rejected, and returns the rejection message.
	 *
	 * @param data the collection data to decode
	 * @return the message of the {@link IllegalArgumentException} the decoder threw
	 */
	private String rejection(Collections.CollectionData data) {
		try {
			CollectionEncoder.decode(data, false);
		} catch (IllegalArgumentException e) {
			return e.getMessage();
		}

		Assert.fail("A shape with a negative dimension was decoded");
		return null;
	}

	/** A negative dimension after the first is reported with its axis and length. */
	@Test(timeout = 30000)
	public void negativeDimensionNamesAxis() {
		String message = rejection(data(2, -3));
		Assert.assertTrue(message, message.contains("axis 1"));
		Assert.assertTrue(message, message.contains("-3"));
	}

	/** A negative first dimension is reported with its axis and length. */
	@Test(timeout = 30000)
	public void negativeFirstDimensionNamesAxis() {
		String message = rejection(data(-4, 2));
		Assert.assertTrue(message, message.contains("axis 0"));
		Assert.assertTrue(message, message.contains("-4"));
	}

	/**
	 * A negative dimension beside a zero-length axis has a total size of zero, which a valid
	 * shape uses to mean an empty collection; it must be rejected rather than read as empty.
	 */
	@Test(timeout = 30000)
	public void negativeDimensionBesideZeroIsNotEmpty() {
		String message = rejection(data(0, -3));
		Assert.assertTrue(message, message.contains("axis 1"));
	}

	/** Decoding the data of a named tensor reports the tensor by name. */
	@Test(timeout = 30000)
	public void negativeDimensionNamesTensor() {
		try {
			CollectionEncoder.decode("decoder.proj.weight", data(2, -3), true);
			Assert.fail("A shape with a negative dimension was decoded");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("decoder.proj.weight"));
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("axis 1"));
		}
	}

	/**
	 * Locating the values of a named tensor without parsing its message, as a library loaded
	 * from a file is read, rejects a negative dimension in the same way.
	 */
	@Test(timeout = 30000)
	public void deferredReferenceNamesTensor() {
		EncodedMessage message = new EncodedMessage(ByteBuffer.wrap(data(0, -3).toByteArray()), 0);

		try {
			CollectionDataReference.of("decoder.proj.weight", message);
			Assert.fail("A shape with a negative dimension was located");
		} catch (IllegalArgumentException e) {
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("decoder.proj.weight"));
			Assert.assertTrue(e.getMessage(), e.getMessage().contains("axis 1"));
		}
	}
}
