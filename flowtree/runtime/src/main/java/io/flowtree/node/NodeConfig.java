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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The typed configuration of one {@link Node} within a {@link NodeGroup}: its
 * {@link NodeKind kind} and the capability labels it advertises. This replaces the
 * single {@code nodes.initial} count, which could only describe a homogeneous group
 * of identically-labelled native Nodes, with an indexed list in which each Node
 * carries its own kind and its own labels.
 *
 * <p>Entries are read from a {@link Properties} description with the shape:</p>
 * <pre>
 * nodes.0.kind=native
 * nodes.0.labels.platform=macos
 * nodes.1.kind=native
 * nodes.1.labels.platform=linux
 * </pre>
 *
 * <p>The index is the Node's id, and the indices must be a contiguous range
 * beginning at zero so that a Node's id equals its position in the group's roster,
 * the invariant {@link NodeGroup#getNode(int)} relies on. When no
 * {@code nodes.<i>.kind} entry is present, {@link #parse(Properties)} returns an
 * empty list and the group falls back to the legacy {@code nodes.initial} path,
 * leaving existing deployments behaving identically.</p>
 *
 * <p>Labels configured here are applied directly to the one Node the entry
 * describes, never broadcast to the whole group. This is what makes a mixed-kind
 * Server possible: a host Node labelled {@code platform=macos} and a container Node
 * labelled {@code platform=linux} can coexist, where the group-wide broadcast of
 * {@link NodeGroup#setLabel(String, String)} made that impossible.</p>
 *
 * @author  Michael Murray
 * @see NodeKind
 * @see NodeGroup
 */
public class NodeConfig {

	/** The {@code nodes.} prefix every typed entry key begins with. */
	private static final String NODE_PREFIX = "nodes.";

	/** The attribute that marks a typed entry and names its kind. */
	private static final String KIND = "kind";

	/** The attribute naming a container Node's worker image. */
	private static final String IMAGE = "image";

	/** The attribute bounding a container Node's CPU allotment. */
	static final String CPUS = "cpus";

	/** The attribute bounding a container Node's memory allotment. */
	static final String MEMORY = "memory";

	/**
	 * The attribute selecting the container runtime context a Node drives (the value of
	 * a {@code docker --context} flag), so a host that runs more than one daemon — for
	 * example Docker Desktop alongside Colima — sends each Node's container to the
	 * daemon its configured context names rather than the ambient one.
	 */
	private static final String CONTEXT = "context";

	/** The attribute naming the host account an {@link AccountNode} runs its jobs as. */
	private static final String ACCOUNT = "account";

	/** The attribute selecting the {@link ContainerEngine} a docker Node drives. */
	private static final String ENGINE = "engine";

	/** The attribute listing the compute devices a podman Node passes to its containers. */
	private static final String DEVICES = "devices";

	/** The attribute listing the host paths a podman Node mounts read-only. */
	private static final String MOUNTS = "mounts";

	/** The attribute saying whether a podman Node may run without enforced limits. */
	private static final String LIMITS = "limits";

	/** The {@link #LIMITS} value, also the default, that refuses a Node without enforced limits. */
	private static final String LIMITS_REQUIRED = "required";

	/** The {@link #LIMITS} value by which an operator accepts a Node without enforced limits. */
	private static final String LIMITS_OPTIONAL = "optional";

	/** Every attribute a typed entry may carry besides its kind and its labels. */
	private static final Set<String> ATTRIBUTES = Set.of(IMAGE, CPUS, MEMORY, CONTEXT,
			ACCOUNT, ENGINE, DEVICES, MOUNTS, LIMITS);

	/** The attributes that only a podman Node reads. */
	private static final List<String> PODMAN_ATTRIBUTES = List.of(DEVICES, MOUNTS, LIMITS);

	/**
	 * A compute device a Node may name: a device file under {@code /dev}, or the
	 * {@code vendor/class=name} of a Container Device Interface entry.
	 */
	private static final Pattern DEVICE = Pattern.compile(
			Pattern.quote(ContainerRequest.DEVICE_FILE_PREFIX) + "[A-Za-z0-9_][A-Za-z0-9_./-]*"
					+ "|[A-Za-z0-9.-]+/[A-Za-z0-9._-]+=[A-Za-z0-9._:-]+");

	/** A host path a Node may mount: absolute, with no character a volume option would read. */
	private static final Pattern MOUNT = Pattern.compile("/[A-Za-z0-9_][A-Za-z0-9_./-]*");

	/** The longest a host name may be. */
	private static final int MAX_HOSTNAME = 63;

	/** The infix separating a node index from its per-node label key. */
	private static final String LABELS_INFIX = ".labels.";

	/**
	 * The prefix of the legacy group-level label namespace. A key such as
	 * {@code nodes.labels.kind} belongs to this namespace, not to a typed
	 * {@code nodes.<index>.kind} entry, so these keys are left to
	 * {@link NodeGroupNodeConfig#applyNodeLabels(NodeGroup, Properties)}.
	 */
	private static final String GROUP_LABEL_PREFIX = NODE_PREFIX + "labels.";

	/** The Node's id, which is its index in the configuration and the group roster. */
	private final int index;

	/** The kind of Node this entry describes; never {@code null}. */
	private final NodeKind kind;

	/** The capability labels to apply to this Node; never {@code null}. */
	private final Map<String, String> labels;

	/**
	 * The configured {@link #ATTRIBUTES}, keyed by name; one that was not configured is
	 * absent. Never {@code null}.
	 */
	private final Map<String, String> attributes;

	/** The container engine a docker Node drives; never {@code null}. */
	private final ContainerEngine engine;

	/**
	 * Constructs a configuration entry for a single Node that names no account.
	 *
	 * @param index   The Node id / configuration index; must be non-negative.
	 * @param kind    The kind of Node; must not be {@code null}.
	 * @param labels  The capability labels to apply; copied defensively.
	 * @param image   The container image for a container kind, or {@code null}.
	 * @param cpus    The CPU allotment for a container kind, or {@code null}.
	 * @param memory  The memory allotment for a container kind, or {@code null}.
	 * @param context The container runtime context for a container kind, or
	 *                {@code null} to use the kind's default.
	 */
	NodeConfig(int index, NodeKind kind, Map<String, String> labels,
			String image, String cpus, String memory, String context) {
		this(index, kind, labels, image, cpus, memory, context, null);
	}

	/**
	 * Constructs a configuration entry for a single Node.
	 *
	 * @param index   The Node id / configuration index; must be non-negative.
	 * @param kind    The kind of Node; must not be {@code null}.
	 * @param labels  The capability labels to apply; copied defensively.
	 * @param image   The container image for a container kind, or {@code null}.
	 * @param cpus    The CPU allotment for a container kind, or {@code null}.
	 * @param memory  The memory allotment for a container kind, or {@code null}.
	 * @param context The container runtime context for a container kind, or
	 *                {@code null} to use the kind's default.
	 * @param account The host account an account kind runs its jobs as, or {@code null}.
	 */
	NodeConfig(int index, NodeKind kind, Map<String, String> labels,
			String image, String cpus, String memory, String context, String account) {
		this(index, kind, labels, attributes(image, cpus, memory, context, account));
	}

	/**
	 * Constructs a configuration entry for a single Node from its configured attributes.
	 *
	 * @param index       The Node id / configuration index; must be non-negative.
	 * @param kind        The kind of Node; must not be {@code null}.
	 * @param labels      The capability labels to apply; copied defensively.
	 * @param attributes  The configured {@code nodes.<i>.<attribute>} values, keyed by
	 *                    attribute name; copied defensively.
	 * @throws IllegalArgumentException  If an attribute has a value it cannot take, or one
	 *         that the Node's kind and engine would silently ignore.
	 */
	NodeConfig(int index, NodeKind kind, Map<String, String> labels, Map<String, String> attributes) {
		this.index = index;
		this.kind = kind;
		this.labels = new LinkedHashMap<>(labels);
		this.attributes = new LinkedHashMap<>(attributes);
		this.engine = KeyedConstant.forKey("container engine", ContainerEngine.class,
				attributes.getOrDefault(ENGINE, ContainerEngine.DOCKER.key()));
		requireValidAttributes();
	}

	/**
	 * Returns the attributes that are configured among the given values.
	 *
	 * @param image    The container image, or {@code null}.
	 * @param cpus     The CPU allotment, or {@code null}.
	 * @param memory   The memory allotment, or {@code null}.
	 * @param context  The container runtime context, or {@code null}.
	 * @param account  The host account, or {@code null}.
	 * @return  the non-{@code null} values, keyed by attribute name.
	 */
	private static Map<String, String> attributes(String image, String cpus, String memory,
			String context, String account) {
		Map<String, String> attributes = new LinkedHashMap<>();
		attributes.put(IMAGE, image);
		attributes.put(CPUS, cpus);
		attributes.put(MEMORY, memory);
		attributes.put(CONTEXT, context);
		attributes.put(ACCOUNT, account);
		attributes.values().removeIf(Objects::isNull);
		return attributes;
	}

	/**
	 * Rejects attributes this entry's kind and engine would ignore, and values that are
	 * not what the attribute names, so that a setting an operator relies on — a limit, a
	 * device, an engine — is never dropped without a word.
	 *
	 * @throws IllegalArgumentException  If such an attribute is configured.
	 */
	private void requireValidAttributes() {
		if (attributes.containsKey(ENGINE) && kind != NodeKind.DOCKER) {
			throw new IllegalArgumentException(key(ENGINE) + " applies only to a "
					+ NodeKind.DOCKER.key() + " node; this one is " + kind.key());
		}

		if (engine == ContainerEngine.PODMAN) {
			if (attributes.containsKey(CONTEXT)) {
				throw new IllegalArgumentException(key(CONTEXT) + " names a docker "
						+ "context, which podman does not have");
			}
		} else {
			for (String attribute : PODMAN_ATTRIBUTES) {
				if (attributes.containsKey(attribute)) {
					throw new IllegalArgumentException(key(attribute)
							+ " applies only to a node with engine=" + ContainerEngine.PODMAN.key());
				}
			}
		}

		requireForm(DEVICES, DEVICE);
		requireForm(MOUNTS, MOUNT);

		String limits = attributes.getOrDefault(LIMITS, LIMITS_REQUIRED);
		if (!limits.equals(LIMITS_REQUIRED) && !limits.equals(LIMITS_OPTIONAL)) {
			throw new IllegalArgumentException(key(LIMITS) + " must be "
					+ LIMITS_REQUIRED + " or " + LIMITS_OPTIONAL + ": " + limits);
		}
	}

	/**
	 * Rejects a list attribute with an entry of the wrong form, or one that leaves its
	 * directory through a {@code ..} segment.
	 *
	 * @param attribute  the attribute name.
	 * @param form       the form every entry must have.
	 * @throws IllegalArgumentException  If an entry does not have it.
	 */
	private void requireForm(String attribute, Pattern form) {
		for (String value : list(attribute)) {
			if (!form.matcher(value).matches() || List.of(value.split("/")).contains("..")) {
				throw new IllegalArgumentException(key(attribute)
						+ " has an entry it cannot take: " + value);
			}
		}
	}

	/**
	 * Returns the entries of a comma-separated attribute.
	 *
	 * @param attribute  the attribute name.
	 * @return  the trimmed, non-empty entries, in order.
	 */
	private List<String> list(String attribute) {
		return Stream.of(attributes.getOrDefault(attribute, "").split(","))
				.map(String::trim).filter(value -> !value.isEmpty()).toList();
	}

	/**
	 * Returns the full configuration key of one of this Node's attributes, as an operator
	 * writes it, for a message that says which setting to change.
	 *
	 * @param attribute  the attribute name.
	 * @return  {@code nodes.<i>.<attribute>}.
	 */
	String key(String attribute) {
		return NODE_PREFIX + index + "." + attribute;
	}

	/**
	 * Returns this Node's id, which is its configuration index.
	 *
	 * @return  The node index.
	 */
	public int index() {
		return index;
	}

	/**
	 * Returns the kind of Node this entry describes.
	 *
	 * @return  The node kind; never {@code null}.
	 */
	public NodeKind kind() {
		return kind;
	}

	/**
	 * Returns the container image a container Node runs its worker from.
	 *
	 * @return  the configured image, or {@code null} when none was configured
	 *          (always {@code null} for a host-resident kind).
	 */
	public String image() {
		return attributes.get(IMAGE);
	}

	/**
	 * Returns the container image, for a kind that cannot run without one.
	 *
	 * @return  the configured image; never {@code null} or empty.
	 * @throws IllegalArgumentException  If no image was configured.
	 */
	String requireImage() {
		String image = image();
		if (image == null || image.isEmpty()) {
			throw new IllegalArgumentException("A docker node requires a " + key(IMAGE)
					+ "; none was configured");
		}

		return image;
	}

	/**
	 * Returns the CPU allotment to pass to the container runtime.
	 *
	 * @return  the configured CPU limit, or {@code null} to leave it unbounded.
	 */
	public String cpus() {
		return attributes.get(CPUS);
	}

	/**
	 * Returns the memory allotment to pass to the container runtime.
	 *
	 * @return  the configured memory limit, or {@code null} to leave it unbounded.
	 */
	public String memory() {
		return attributes.get(MEMORY);
	}

	/**
	 * Returns the container runtime context this Node drives.
	 *
	 * @return  the configured context, or {@code null} to use the Node kind's default.
	 */
	public String context() {
		return attributes.get(CONTEXT);
	}

	/**
	 * Returns the host account an {@link AccountNode} runs its jobs as.
	 *
	 * @return  the configured account, or {@code null} when none was configured.
	 */
	public String account() {
		return attributes.get(ACCOUNT);
	}

	/**
	 * Returns the container engine a docker Node drives.
	 *
	 * @return  the configured engine, or {@link ContainerEngine#DOCKER} when none was
	 *          configured; never {@code null}.
	 */
	public ContainerEngine engine() {
		return engine;
	}

	/**
	 * Returns the compute devices a podman Node passes to each of its containers: device
	 * files such as {@code /dev/kfd}, and Container Device Interface names such as
	 * {@code nvidia.com/gpu=0}.
	 *
	 * @return  the configured devices, in order; empty when none were configured.
	 */
	public List<String> devices() {
		return list(DEVICES);
	}

	/**
	 * Returns the host paths a podman Node mounts read-only, each at the same path inside
	 * its containers, such as the host's GPU driver installation.
	 *
	 * @return  the configured paths, in order; empty when none were configured.
	 */
	public List<String> mounts() {
		return list(MOUNTS);
	}

	/**
	 * Returns whether a podman Node must refuse to start when its CPU and memory limits
	 * are not enforced. An operator turns that off with {@code nodes.<i>.limits=optional}.
	 *
	 * @return  {@code true} unless the operator accepted a Node without enforced limits.
	 */
	public boolean limitsRequired() {
		return !LIMITS_OPTIONAL.equals(attributes.get(LIMITS));
	}

	/**
	 * Returns the setting that turns {@link #limitsRequired()} off for this Node, as an
	 * operator writes it.
	 *
	 * @return  {@code nodes.<i>.limits=optional}.
	 */
	String optionalLimitsSetting() {
		return key(LIMITS) + "=" + LIMITS_OPTIONAL;
	}

	/**
	 * Returns whether both a CPU and a memory limit are configured.
	 *
	 * @return  {@code true} when neither {@link #cpus()} nor {@link #memory()} is missing
	 *          or empty.
	 */
	boolean hasLimits() {
		return cpus() != null && !cpus().isEmpty() && memory() != null && !memory().isEmpty();
	}

	/**
	 * Returns the host name the containers of this Node see as their own:
	 * {@code <host>-node-<index>}. A job reports the name of the host it runs on, so this
	 * is what tells the Nodes of one machine apart and names the machine they share. The
	 * machine is named as its {@link AutomaticLabel#HOSTNAME} label names it, or
	 * {@code host} when it has no name that identifies it.
	 *
	 * @return  the host name, of the length and characters a host name may have.
	 */
	String workerHostname() {
		String suffix = "-node-" + index;
		String detected = AutomaticLabel.HOSTNAME.detect();
		String host = detected == null ? ""
				: detected.replaceAll("[^A-Za-z0-9-]", "-").replaceAll("^-+", "");
		int length = Math.min(host.length(), MAX_HOSTNAME - suffix.length());
		return (host.isEmpty() ? "host" : host.substring(0, length)) + suffix;
	}

	/**
	 * Begins the request for one of this Node's containers, with what every one of them
	 * has: the image, the host name, the limits, the devices, the host paths, the read-only
	 * SSH keys and a writable transcript directory of its own. A container that checks the
	 * host is therefore mounted exactly as a job's is.
	 *
	 * @param containerName  the unique container name.
	 * @param launchId       the per-launch identifier naming the transcript directory.
	 * @param environment    the host environment, which names the SSH key directory
	 *                       ({@link DockerNode#SSH_KEY_DIR_ENV}) and the transcript root
	 *                       ({@link DockerNode#TRANSCRIPT_ROOT_ENV}).
	 * @return  a builder for the rest of the request.
	 */
	ContainerRequest.Builder containerRequest(String containerName, String launchId,
			Map<String, String> environment) {
		ContainerRequest.Builder builder = new ContainerRequest.Builder(containerName, image())
				.hostname(workerHostname())
				.cpus(cpus())
				.memory(memory())
				.devices(devices())
				.hostPaths(mounts())
				.transcript(DockerNode.transcriptRoot(environment) + "/" + launchId,
						DockerNode.TRANSCRIPT_MOUNT);
		String keys = environment.get(DockerNode.SSH_KEY_DIR_ENV);
		if (keys != null && !keys.isEmpty()) builder.readOnlyMount(keys, DockerNode.SSH_KEY_MOUNT);
		return builder;
	}

	/**
	 * Returns the launcher that runs the containers of the container Node this entry
	 * describes, a docker or a Colima one, through its {@link #engine() engine}. Every
	 * container Node needs an image, so an entry without one is refused here, before any
	 * engine is asked, and the Server and the installer's check refuse it alike.
	 *
	 * @return  The launcher; never {@code null}.
	 * @throws IllegalArgumentException  If no image was configured.
	 * @throws IllegalStateException  If the engine cannot run the Node's containers on this
	 *         host as they are configured.
	 */
	ContainerLauncher containerLauncher() {
		requireImage();
		return engine.launcher(this);
	}

	/**
	 * Constructs the {@link Node} this entry describes as a child of the given group.
	 *
	 * @param group     The owning group.
	 * @param maxJobs   Maximum queued jobs before the Node sheds to peers.
	 * @param maxPeers  Maximum peer connections.
	 * @return  The constructed Node; never {@code null}.
	 */
	Node createNode(NodeGroup group, int maxJobs, int maxPeers) {
		return kind.create(group, maxJobs, maxPeers, this);
	}

	/**
	 * Applies labels to the given Node in order of increasing specificity, so that a
	 * more specific source overrides a less specific one:
	 * <ol>
	 *   <li>for every kind, the {@link NodeKind#LABEL} label naming this entry's kind, and
	 *       for a container kind the {@link ContainerEngine#LABEL} label naming its engine;</li>
	 *   <li>the group-level {@code hostLabels} (from {@code nodes.labels.*} and
	 *       {@code FLOWTREE_NODE_LABELS}), but only for a host-resident kind, since
	 *       they describe the machine the group runs on;</li>
	 *   <li>this entry's own {@code nodes.<i>.labels.*} labels, which override any
	 *       group-level value for the same key;</li>
	 *   <li>for a host-resident kind, the host's detected {@link AutomaticLabel}
	 *       values, assigned only for a key no earlier source already set, exactly as
	 *       {@link AutomaticLabel#applyTo(Node)} guarantees.</li>
	 * </ol>
	 *
	 * <p>A container kind takes neither the group-level host labels nor the automatic
	 * labels: its platform is a property of its image, supplied through
	 * {@code nodes.<i>.labels.platform}. Applying the host's machine labels (such as
	 * {@code hostname} or {@code node-id}) to a container Node would misroute jobs
	 * meant for the host onto the container.</p>
	 *
	 * @param node        The Node to label; must be the one this entry describes.
	 * @param hostLabels  The group-level and environment-provided labels that
	 *                    describe the host; applied only to a host-resident kind.
	 */
	void applyLabels(Node node, Map<String, String> hostLabels) {
		node.setLabel(NodeKind.LABEL, kind.key());

		if (kind.describesHost()) {
			hostLabels.forEach(node::setLabel);
		} else {
			node.setLabel(ContainerEngine.LABEL, engine.key());
		}

		labels.forEach(node::setLabel);

		if (kind.describesHost()) {
			for (AutomaticLabel label : AutomaticLabel.values()) {
				label.applyTo(node);
			}
		}
	}

	/**
	 * Reads the typed Node entries from the given properties, ordered by index.
	 *
	 * @param p  The configuration properties.
	 * @return  The typed entries ordered by ascending index, or an empty list when
	 *          no {@code nodes.<i>.kind} entry is present (the legacy path). Keys in
	 *          the legacy {@code nodes.labels.*} namespace are never read as typed
	 *          entries, so a legacy configuration keeps falling back unchanged.
	 * @throws IllegalArgumentException  If a kind value is unknown, an index is not a
	 *         non-negative integer, the indices are not a contiguous range from zero,
	 *         a {@code nodes.<i>.labels.*} / {@code nodes.<i>.<attribute>} entry has no
	 *         matching {@code nodes.<i>.kind} (a mislabelled or misconfigured Node is
	 *         reported rather than silently dropped), or an attribute is one its Node
	 *         would ignore or has a value it cannot take.
	 */
	public static List<NodeConfig> parse(Properties p) {
		Map<Integer, NodeKind> kinds = new TreeMap<>();
		Map<Integer, Map<String, String>> labelsByIndex = new TreeMap<>();
		Map<Integer, Map<String, String>> attributesByIndex = new TreeMap<>();

		for (Object keyObj : p.keySet()) {
			String key = (String) keyObj;
			if (!key.startsWith(NODE_PREFIX)) continue;
			if (key.startsWith(GROUP_LABEL_PREFIX)) continue;

			// A per-node label may use any key, including "kind" or "image", so the
			// .labels. infix is matched before every scalar suffix: nodes.<i>.labels.kind
			// is the label "kind" on node <i>, not the kind of node <i>.labels.
			int infix = key.indexOf(LABELS_INFIX, NODE_PREFIX.length());
			if (infix >= 0) {
				int index = parseIndex(key.substring(NODE_PREFIX.length(), infix), key);
				String labelKey = key.substring(infix + LABELS_INFIX.length());
				labelsByIndex.computeIfAbsent(index, i -> new LinkedHashMap<>())
						.put(labelKey, p.getProperty(key));
				continue;
			}

			int end = Math.max(key.lastIndexOf('.'), NODE_PREFIX.length());
			String attribute = key.substring(key.lastIndexOf('.') + 1);
			if (attribute.equals(KIND)) {
				kinds.put(parseIndex(key.substring(NODE_PREFIX.length(), end), key),
						KeyedConstant.forKey("node kind", NodeKind.class, p.getProperty(key)));
			} else if (ATTRIBUTES.contains(attribute)) {
				attributesByIndex.computeIfAbsent(
						parseIndex(key.substring(NODE_PREFIX.length(), end), key),
						i -> new LinkedHashMap<>()).put(attribute, p.getProperty(key));
			}
		}

		if (kinds.isEmpty()) {
			if (!labelsByIndex.isEmpty() || !attributesByIndex.isEmpty()) {
				throw new IllegalArgumentException("Typed node attributes were configured "
						+ "but no nodes.<i>.kind entry is present; add the matching kind or "
						+ "move the labels to the legacy nodes.labels.* namespace");
			}

			return new ArrayList<>();
		}

		requireMatchingKind(kinds, labelsByIndex.keySet());
		requireMatchingKind(kinds, attributesByIndex.keySet());

		List<NodeConfig> result = new ArrayList<>(kinds.size());
		int expected = 0;
		for (Map.Entry<Integer, NodeKind> entry : kinds.entrySet()) {
			if (entry.getKey() != expected) {
				throw new IllegalArgumentException("Typed node indices must be a "
						+ "contiguous range beginning at 0; found a gap before index "
						+ entry.getKey());
			}
			expected++;

			result.add(new NodeConfig(entry.getKey(), entry.getValue(),
					labelsByIndex.getOrDefault(entry.getKey(), Map.of()),
					attributesByIndex.getOrDefault(entry.getKey(), Map.of())));
		}

		return result;
	}

	/**
	 * Verifies that every index carrying a typed attribute (a label or a resource
	 * override) also declares a {@code nodes.<i>.kind}, so a misconfigured Node is
	 * reported rather than silently dropped.
	 *
	 * @param kinds            the parsed kinds, keyed by index.
	 * @param attributeIndices the indices that carry an attribute.
	 * @throws IllegalArgumentException  If an attribute index has no matching kind.
	 */
	private static void requireMatchingKind(Map<Integer, NodeKind> kinds,
			Iterable<Integer> attributeIndices) {
		for (Integer index : attributeIndices) {
			if (!kinds.containsKey(index)) {
				throw new IllegalArgumentException("Typed node attributes for index " + index
						+ " have no matching nodes." + index + ".kind entry");
			}
		}
	}

	/**
	 * Parses a node index from the portion of a configuration key between the
	 * {@code nodes.} prefix and its suffix.
	 *
	 * @param text     The index portion of the key.
	 * @param fullKey  The full key, for the error message.
	 * @return  The parsed, non-negative index.
	 * @throws IllegalArgumentException  If the text is not a non-negative integer.
	 */
	private static int parseIndex(String text, String fullKey) {
		int index;
		try {
			index = Integer.parseInt(text);
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Malformed typed node key: " + fullKey, e);
		}

		if (index < 0) {
			throw new IllegalArgumentException("Negative typed node index: " + fullKey);
		}

		return index;
	}
}
