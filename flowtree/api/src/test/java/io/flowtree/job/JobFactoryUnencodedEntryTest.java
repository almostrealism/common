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

package io.flowtree.job;

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Verifies {@link JobFactory#requireUnencodedEntry(String, String)} and the
 * required-label check built on it: every entry the check accepts decodes back
 * exactly as written, without disturbing the entries around it, and every key
 * or value that would move an entry boundary is refused before it is stored.
 *
 * @author Michael Murray
 */
public class JobFactoryUnencodedEntryTest extends TestSuiteBase {

	/** Label values that contain separator characters but leave every entry boundary in place. */
	private static final String[] ACCEPTED_VALUES = {
			"macos", "", "1:2", "a:=b", ":lead", "a/b", "/lead", "a\\b", "=", "a=:b"
	};

	/** Label values that would move an entry boundary if written unencoded. */
	private static final String[] REFUSED_VALUES = {
			"a::b", "::", "a::/b", "a\\::b", "trailing:", ":", "trailing\\", "\\"
	};

	/** Label keys that would move an entry boundary, or split the key from its value elsewhere. */
	private static final String[] REFUSED_LABEL_KEYS = {
			"a::b", "a:=b", "trailing:"
	};

	/**
	 * Every accepted label value survives an encode and decode of its factory
	 * unchanged, and the entries written before and after it are unchanged too.
	 */
	@Test(timeout = 10000)
	public void acceptedLabelsDecodeAsWritten() {
		LabelledFactory factory = new LabelledFactory();
		factory.set("before", "first");
		Map<String, String> labels = new LinkedHashMap<>();
		for (int i = 0; i < ACCEPTED_VALUES.length; i++) {
			labels.put("label" + i, ACCEPTED_VALUES[i]);
			factory.setRequiredLabel("label" + i, ACCEPTED_VALUES[i]);
		}
		factory.set("after", "last");

		LabelledFactory decoded = (LabelledFactory) JobFactory.decode(factory.encode());

		Assert.assertNotNull("the factory must decode", decoded);
		Assert.assertEquals(labels, decoded.getRequiredLabels());
		Assert.assertEquals("first", decoded.get("before"));
		Assert.assertEquals("last", decoded.get("after"));
		Assert.assertEquals(factory.encode(), decoded.encode());
	}

	/**
	 * A label value that would move an entry boundary is refused, and the
	 * factory's encoded form is left exactly as it was.
	 */
	@Test(timeout = 10000)
	public void unencodableLabelValuesAreRefused() {
		LabelledFactory factory = new LabelledFactory();
		factory.setRequiredLabel("platform", "macos");
		String encoded = factory.encode();

		for (String value : REFUSED_VALUES) {
			assertRefused(() -> factory.setRequiredLabel("platform", value), value);
			assertRefused(() -> factory.setRequiredLabel("other", value), value);
		}

		Assert.assertEquals(encoded, factory.encode());
		Assert.assertEquals(Map.of("platform", "macos"), factory.getRequiredLabels());
	}

	/** A label key that would move an entry boundary or the key/value split is refused. */
	@Test(timeout = 10000)
	public void unencodableLabelKeysAreRefused() {
		LabelledFactory factory = new LabelledFactory();

		for (String key : REFUSED_LABEL_KEYS) {
			assertRefused(() -> factory.setRequiredLabel(key, "macos"), key);
			assertRefused(() -> AbstractJobFactory.requireEncodableLabel(key, "macos"), key);
		}

		Assert.assertTrue(factory.getRequiredLabels().isEmpty());
		Assert.assertEquals(LabelledFactory.class.getName(), factory.encode());
	}

	/**
	 * A {@code null} label key is refused rather than written as the literal
	 * key {@code "null"}, which would decode as a different label.
	 */
	@Test(timeout = 10000)
	public void nullLabelKeyIsRefused() {
		LabelledFactory factory = new LabelledFactory();

		assertRefused(() -> factory.setRequiredLabel(null, "macos"), "null");
		assertRefused(() -> AbstractJobFactory.requireEncodableLabel(null, "macos"), "null");

		Assert.assertTrue(factory.getRequiredLabels().isEmpty());
		Assert.assertEquals(LabelledFactory.class.getName(), factory.encode());
	}

	/**
	 * A required label without a value is refused through every setter, since
	 * {@link AbstractJobFactory#encode()} omits a valueless property and the
	 * receiving node would silently lose the routing requirement. A label with a
	 * value is still accepted afterwards.
	 */
	@Test(timeout = 10000)
	public void nullLabelValueIsRefused() {
		LabelledFactory factory = new LabelledFactory();

		assertRefused(() -> factory.setRequiredLabel("platform", null), "null");
		assertRefused(() -> factory.set("req.platform", null), "null");
		assertRefused(() -> AbstractJobFactory.requireEncodableLabel("platform", null), "null");

		Assert.assertTrue(factory.getRequiredLabels().isEmpty());
		Assert.assertEquals(LabelledFactory.class.getName(), factory.encode());

		factory.setRequiredLabel("platform", "macos");
		Assert.assertEquals(Map.of("platform", "macos"), factory.getRequiredLabels());
		Assert.assertEquals(LabelledFactory.class.getName() + "::req.platform:=macos", factory.encode());
	}

	/**
	 * A required label set through the generic {@link AbstractJobFactory#set(String, String)},
	 * the path decoding uses, is checked like one set through
	 * {@link AbstractJobFactory#setRequiredLabel(String, String)}: a refused label
	 * stores nothing, and an encoded payload carrying one does not decode.
	 */
	@Test(timeout = 10000)
	public void unencodableLabelsAreRefusedThroughGenericSetAndDecode() {
		LabelledFactory factory = new LabelledFactory();
		for (String value : REFUSED_VALUES) {
			assertRefused(() -> factory.set("req.platform", value), value);
		}

		Assert.assertTrue(factory.getRequiredLabels().isEmpty());
		Assert.assertNull(factory.get("req.platform"));
		Assert.assertEquals(LabelledFactory.class.getName(), factory.encode());

		String prefix = LabelledFactory.class.getName() + "::before:=first";
		Assert.assertNull("an escaped separator in a label value must not decode",
				JobFactory.decode(prefix + "::req.platform:=a\\::b"));
		Assert.assertNull("a trailing label value ending with : must not decode",
				JobFactory.decode(prefix + "::req.platform:=trailing:"));
		Assert.assertNull("a trailing label value ending with \\ must not decode",
				JobFactory.decode(prefix + "::req.platform:=trailing\\"));

		LabelledFactory decoded = (LabelledFactory) JobFactory.decode(prefix + "::req.platform:=macos");
		Assert.assertNotNull("an encodable label must still decode", decoded);
		Assert.assertEquals(Map.of("platform", "macos"), decoded.getRequiredLabels());
		Assert.assertEquals("first", decoded.get("before"));
	}

	/**
	 * A key a subclass declares with {@link AbstractJobFactory#declareUnencodedKey(String)}
	 * is checked by the generic {@link AbstractJobFactory#set(String, String)} before
	 * anything is stored: a refused value leaves the previous value and the encoded
	 * form unchanged, a payload carrying one does not decode, and an undeclared key
	 * still accepts the same value because it is not written unencoded by contract.
	 */
	@Test(timeout = 10000)
	public void declaredUnencodedKeysAreRefusedBeforeStoring() {
		ModeFactory factory = new ModeFactory();
		factory.set("mode", "local");
		String encoded = factory.encode();

		for (String value : REFUSED_VALUES) {
			assertRefused(() -> factory.set("mode", value), value);
			Assert.assertEquals("local", factory.get("mode"));
			Assert.assertEquals(encoded, factory.encode());
		}

		LabelledFactory undeclared = new LabelledFactory();
		undeclared.set("mode", "trailing:");
		Assert.assertEquals("trailing:", undeclared.get("mode"));

		String prefix = ModeFactory.class.getName() + "::before:=first";
		Assert.assertNull("a declared key ending with : must not decode",
				JobFactory.decode(prefix + "::mode:=trailing:"));
		ModeFactory decoded = (ModeFactory) JobFactory.decode(prefix + "::mode:=spawn");
		Assert.assertNotNull("an encodable value must still decode", decoded);
		Assert.assertEquals("spawn", decoded.get("mode"));
		Assert.assertEquals("first", decoded.get("before"));
	}

	/**
	 * The general check refuses keys that are empty, start with {@code /} (which
	 * would join the entry to the one before it) or carry a separator, and
	 * accepts a {@code null} value, which is never written.
	 */
	@Test(timeout = 10000)
	public void generalEntryCheckCoversKeysAndNullValues() {
		for (String key : new String[] { null, "", "/path", "a::b", "a:=b", "trailing:" }) {
			assertRefused(() -> JobFactory.requireUnencodedEntry(key, "value"), String.valueOf(key));
		}

		JobFactory.requireUnencodedEntry("dedupMode", null);
		JobFactory.requireUnencodedEntry("dedupMode", "local");
		JobFactory.requireUnencodedEntry(":lead", "value");
	}

	/**
	 * Asserts that {@code action} throws {@link IllegalArgumentException}.
	 *
	 * @param action the call expected to refuse its input
	 * @param input  the refused input, named in the failure message
	 */
	private static void assertRefused(Runnable action, String input) {
		try {
			action.run();
			Assert.fail("expected '" + input + "' to be refused");
		} catch (IllegalArgumentException expected) {
			// refused before anything was stored
		}
	}

	/**
	 * A minimal {@link AbstractJobFactory} for round trips. It must be public
	 * with a public no-argument constructor so {@link JobFactory#decode(String)}
	 * can instantiate it by name.
	 */
	public static class LabelledFactory extends AbstractJobFactory {
		/** Public no-argument constructor required for decoding. */
		public LabelledFactory() { }

		/** {@inheritDoc} This factory produces no jobs. */
		@Override
		public Job nextJob() { return null; }

		/** {@inheritDoc} This factory is never complete. */
		@Override
		public double getCompleteness() { return 0.0; }
	}

	/**
	 * A {@link LabelledFactory} that writes its {@code mode} property unencoded,
	 * and so declares it with {@link AbstractJobFactory#declareUnencodedKey(String)}.
	 */
	public static class ModeFactory extends LabelledFactory {
		/** Public no-argument constructor required for decoding. */
		public ModeFactory() {
			declareUnencodedKey("mode");
		}
	}
}
