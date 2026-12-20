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

import org.almostrealism.util.TestSuiteBase;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Exercises {@link NodeConfig#parse(Properties)}, the parser that turns the typed
 * {@code nodes.<i>.kind}/{@code nodes.<i>.labels.*} description into an ordered list
 * of per-Node configuration entries. These tests assert the back-compat fallback
 * (an empty list when no typed entry is present), the index/kind/label extraction,
 * and the validation that rejects malformed indices, unknown kinds, and gaps.
 *
 * @author Michael Murray
 */
public class NodeConfigTest extends TestSuiteBase {

	/** Without any {@code nodes.<i>.kind} entry, the parser yields the legacy empty list. */
	@Test(timeout = 10000)
	public void noTypedEntriesFallsBackToLegacy() {
		Properties p = new Properties();
		p.setProperty("nodes.initial", "3");
		p.setProperty("nodes.labels.gpu", "cuda");

		Assert.assertTrue("a scalar count must not be read as a typed entry",
				NodeConfig.parse(p).isEmpty());
	}

	/** Each {@code nodes.<i>.kind} entry becomes a config with that index and kind. */
	@Test(timeout = 10000)
	public void readsIndexAndKind() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.1.kind", "native");

		List<NodeConfig> configs = NodeConfig.parse(p);

		Assert.assertEquals(2, configs.size());
		Assert.assertEquals(0, configs.get(0).index());
		Assert.assertEquals(1, configs.get(1).index());
		Assert.assertEquals(NodeKind.NATIVE, configs.get(0).kind());
	}

	/** Per-node labels are applied to the one Node the entry describes. */
	@Test(timeout = 10000)
	public void perNodeLabelsAreApplied() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.0.labels.platform", "macos");
		p.setProperty("nodes.0.labels.gpu", "metal");

		NodeConfig config = NodeConfig.parse(p).get(0);
		Node node = new Node(null, 0, 4, 4);
		config.applyLabels(node, Collections.emptyMap());

		Assert.assertEquals("macos", node.getLabels().get("platform"));
		Assert.assertEquals("metal", node.getLabels().get("gpu"));
	}

	/**
	 * A host-resident Node takes the group-level host labels, and a per-node label
	 * overrides a host label of the same key.
	 */
	@Test(timeout = 10000)
	public void hostLabelsApplyToHostNodeAndPerNodeWins() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.0.labels.gpu", "metal");

		Map<String, String> hostLabels = new HashMap<>();
		hostLabels.put("node-id", "host-5");
		hostLabels.put("gpu", "cuda");

		NodeConfig config = NodeConfig.parse(p).get(0);
		Node node = new Node(null, 0, 4, 4);
		config.applyLabels(node, hostLabels);

		Assert.assertEquals("a host label reaches a native node", "host-5",
				node.getLabels().get("node-id"));
		Assert.assertEquals("the per-node label overrides the host label", "metal",
				node.getLabels().get("gpu"));
	}

	/**
	 * A typed {@code nodes.<i>.labels.*} entry with no matching {@code nodes.<i>.kind}
	 * is reported rather than silently dropped.
	 */
	@Test(timeout = 10000)
	public void labelsWithoutMatchingKindRejected() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.1.labels.platform", "linux");

		try {
			NodeConfig.parse(p);
			Assert.fail("a typed label for an index with no kind must be rejected");
		} catch (IllegalArgumentException expected) {
			// a mislabelled node must surface rather than lose its label
		}
	}

	/**
	 * Typed labels present with no {@code nodes.<i>.kind} entry at all are reported
	 * rather than falling through to the legacy path and discarding them.
	 */
	@Test(timeout = 10000)
	public void typedLabelsWithNoKindEntriesRejected() {
		Properties p = new Properties();
		p.setProperty("nodes.0.labels.platform", "linux");

		try {
			NodeConfig.parse(p);
			Assert.fail("typed labels with no kind entry must be rejected");
		} catch (IllegalArgumentException expected) {
			// the typed namespace is incomplete; do not silently drop the labels
		}
	}

	/**
	 * A per-node label may use any key, including {@code kind}:
	 * {@code nodes.<i>.labels.kind} is the label "kind" on that Node, not the Node's
	 * {@link NodeKind}, so it must not be misread as a typed kind entry.
	 */
	@Test(timeout = 10000)
	public void perNodeLabelNamedKindIsNotAKindEntry() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.0.labels.kind", "gpu-box");

		NodeConfig config = NodeConfig.parse(p).get(0);
		Node node = new Node(null, 0, 4, 4);
		config.applyLabels(node, Collections.emptyMap());

		Assert.assertEquals("the typed list builds exactly its one kind entry",
				1, NodeConfig.parse(p).size());
		Assert.assertEquals(NodeKind.NATIVE, config.kind());
		Assert.assertEquals("a per-node label named kind is stored as a label", "gpu-box",
				node.getLabels().get("kind"));
	}

	/**
	 * A legacy {@code nodes.labels.*} key is not read as a typed entry, even when it
	 * ends in {@code .kind}: a valid legacy configuration still falls back unchanged.
	 */
	@Test(timeout = 10000)
	public void legacyGroupLabelNamespaceIsNotTyped() {
		Properties p = new Properties();
		p.setProperty("nodes.initial", "2");
		p.setProperty("nodes.labels.kind", "gpu-box");
		p.setProperty("nodes.labels.role", "worker");

		Assert.assertTrue("a nodes.labels.* key must not be read as a typed entry",
				NodeConfig.parse(p).isEmpty());
	}

	/** Entries are returned ordered by ascending index regardless of property order. */
	@Test(timeout = 10000)
	public void entriesAreOrderedByIndex() {
		Properties p = new Properties();
		p.setProperty("nodes.2.kind", "native");
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.1.kind", "native");

		List<NodeConfig> configs = NodeConfig.parse(p);

		Assert.assertEquals(0, configs.get(0).index());
		Assert.assertEquals(1, configs.get(1).index());
		Assert.assertEquals(2, configs.get(2).index());
	}

	/** A gap in the index range is rejected: ids must map to roster positions. */
	@Test(timeout = 10000)
	public void nonContiguousIndicesRejected() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.2.kind", "native");

		try {
			NodeConfig.parse(p);
			Assert.fail("a gap in the typed node indices must be rejected");
		} catch (IllegalArgumentException expected) {
			// indices must be contiguous from zero so id == roster position
		}
	}

	/** An unknown kind value is rejected rather than silently defaulting. */
	@Test(timeout = 10000)
	public void unknownKindRejected() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "quantum");

		try {
			NodeConfig.parse(p);
			Assert.fail("an unrecognised node kind must be rejected");
		} catch (IllegalArgumentException expected) {
			// only configured kinds may be named
		}
	}

	/** A docker entry carries its image and resource overrides through to the config. */
	@Test(timeout = 10000)
	public void readsDockerResourceOverrides() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "docker");
		p.setProperty("nodes.0.image", "flowtree/agent:latest");
		p.setProperty("nodes.0.cpus", "4");
		p.setProperty("nodes.0.memory", "4g");

		NodeConfig config = NodeConfig.parse(p).get(0);

		Assert.assertEquals(NodeKind.DOCKER, config.kind());
		Assert.assertEquals("flowtree/agent:latest", config.image());
		Assert.assertEquals("4", config.cpus());
		Assert.assertEquals("4g", config.memory());
	}

	/**
	 * A container kind takes neither the group host labels nor the host's automatic
	 * labels — its platform is a property of its image — but keeps its own labels.
	 */
	@Test(timeout = 10000)
	public void containerKindTakesNoHostLabels() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "docker");
		p.setProperty("nodes.0.image", "flowtree/agent:latest");
		p.setProperty("nodes.0.labels.platform", "linux");

		Map<String, String> hostLabels = new HashMap<>();
		hostLabels.put("hostname", "build-host");

		NodeConfig config = NodeConfig.parse(p).get(0);
		Node node = new Node(null, 0, 4, 4);
		config.applyLabels(node, hostLabels);

		Assert.assertEquals("the container keeps its configured platform", "linux",
				node.getLabels().get("platform"));
		Assert.assertNull("a host label is not copied onto a container node",
				node.getLabels().get("hostname"));
	}

	/**
	 * Every typed Node advertises its kind, a container kind included, so runtimes
	 * that share a platform can be told apart by a job's required labels.
	 */
	@Test(timeout = 10000)
	public void everyKindIsLabelledWithItsKind() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "native");
		p.setProperty("nodes.1.kind", "docker");
		p.setProperty("nodes.1.image", "flowtree/agent:latest");
		p.setProperty("nodes.1.labels.platform", "linux");
		p.setProperty("nodes.2.kind", "colima");
		p.setProperty("nodes.2.image", "flowtree/agent:latest");

		List<NodeConfig> configs = NodeConfig.parse(p);
		String[] expected = {"native", "docker", "colima"};
		for (int i = 0; i < expected.length; i++) {
			Node node = new Node(null, i, 4, 4);
			configs.get(i).applyLabels(node, Collections.singletonMap("hostname", "build-host"));
			Assert.assertEquals("node " + i + " is labelled with its kind", expected[i],
					node.getLabels().get(NodeKind.LABEL));
		}
	}

	/** A configured {@code node-kind} label is kept, as a configured value always is. */
	@Test(timeout = 10000)
	public void configuredKindLabelIsNotOverwritten() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "docker");
		p.setProperty("nodes.0.image", "flowtree/agent:latest");
		p.setProperty("nodes.0.labels.node-kind", "sandbox");

		Node node = new Node(null, 0, 4, 4);
		NodeConfig.parse(p).get(0).applyLabels(node, Collections.emptyMap());

		Assert.assertEquals("sandbox", node.getLabels().get(NodeKind.LABEL));
	}

	/**
	 * A colima entry carries its image and the {@code docker} context it drives through
	 * to the config, so a host with more than one daemon selects Colima's deterministically.
	 */
	@Test(timeout = 10000)
	public void readsColimaContext() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "colima");
		p.setProperty("nodes.0.image", "flowtree/agent:latest");
		p.setProperty("nodes.0.context", "colima");

		NodeConfig config = NodeConfig.parse(p).get(0);

		Assert.assertEquals(NodeKind.COLIMA, config.kind());
		Assert.assertEquals("flowtree/agent:latest", config.image());
		Assert.assertEquals("the configured docker context is read", "colima",
				config.context());
	}

	/** A container entry with no {@code nodes.<i>.context} leaves the context unset. */
	@Test(timeout = 10000)
	public void contextIsNullWhenUnset() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "docker");
		p.setProperty("nodes.0.image", "flowtree/agent:latest");

		Assert.assertNull("an unset context leaves the Node kind to pick its default",
				NodeConfig.parse(p).get(0).context());
	}

	/**
	 * A {@code nodes.<i>.context} with no matching {@code nodes.<i>.kind} is reported
	 * rather than silently dropped, exactly as an orphan image is.
	 */
	@Test(timeout = 10000)
	public void contextWithoutKindRejected() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "colima");
		p.setProperty("nodes.0.image", "flowtree/agent:latest");
		p.setProperty("nodes.1.context", "colima");

		try {
			NodeConfig.parse(p);
			Assert.fail("a context for an index with no kind must be rejected");
		} catch (IllegalArgumentException expected) {
			// a misconfigured node must surface rather than lose its context
		}
	}

	/**
	 * A per-node label named {@code context} is stored as a label, not misread as the
	 * {@code nodes.<i>.context} daemon selector.
	 */
	@Test(timeout = 10000)
	public void perNodeLabelNamedContextIsNotTheContextSelector() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "colima");
		p.setProperty("nodes.0.image", "flowtree/agent:latest");
		p.setProperty("nodes.0.labels.context", "edge");

		NodeConfig config = NodeConfig.parse(p).get(0);
		Node node = new Node(null, 0, 4, 4);
		config.applyLabels(node, Collections.emptyMap());

		Assert.assertNull("a label named context is not the daemon selector",
				config.context());
		Assert.assertEquals("a per-node label named context is stored as a label", "edge",
				node.getLabels().get("context"));
	}

	/**
	 * A {@code nodes.<i>.image} with no matching {@code nodes.<i>.kind} is reported
	 * rather than silently dropped, exactly as an orphan label is.
	 */
	@Test(timeout = 10000)
	public void resourceOverrideWithoutKindRejected() {
		Properties p = new Properties();
		p.setProperty("nodes.0.kind", "docker");
		p.setProperty("nodes.0.image", "flowtree/agent:latest");
		p.setProperty("nodes.1.cpus", "8");

		try {
			NodeConfig.parse(p);
			Assert.fail("a resource override for an index with no kind must be rejected");
		} catch (IllegalArgumentException expected) {
			// a misconfigured node must surface rather than lose its override
		}
	}

	/** A non-numeric index is reported as a malformed key rather than ignored. */
	@Test(timeout = 10000)
	public void malformedIndexRejected() {
		Properties p = new Properties();
		p.setProperty("nodes.x.kind", "native");

		try {
			NodeConfig.parse(p);
			Assert.fail("a non-numeric typed node index must be rejected");
		} catch (IllegalArgumentException expected) {
			// the index portion must parse as a non-negative integer
		}
	}
}
