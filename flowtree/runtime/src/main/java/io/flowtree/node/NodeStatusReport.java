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

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * A peer node's self-reported routing status: the capability {@link Node#getLabels() labels}
 * it advertises and whether it is currently executing a job.
 *
 * <p>A worker reports this alongside its activity and job-time figures in the
 * {@link io.flowtree.msg.Message#ServerStatus} payload, so the controller can tell a
 * submitter where a job with given {@code requiredLabels} would land and why a job might be
 * waiting. The worker never knew its labels were visible to the controller before this report
 * existed; the controller stores the latest report on the {@link io.flowtree.msg.NodeProxy}
 * for the peer and renders it from {@code GET /api/agents}.</p>
 *
 * <p>Both fields are tri-state to stay backward compatible with a node running an older build
 * that reports neither: {@link #busy()} is {@code null} and {@link #labels()} is {@code null}
 * when the field was absent from the payload, which renders as JSON {@code null} ("unknown")
 * rather than as {@code false} ("idle") or {@code {}} ("no labels"). A node that reports an
 * empty label set is distinguished from one that reported nothing: the former carries an empty,
 * non-null map.</p>
 *
 * @author  Michael Murray
 * @see AutomaticLabel
 * @see io.flowtree.msg.NodeProxy#getStatus()
 */
public final class NodeStatusReport {

	/** Status-payload key carrying the busy flag. */
	public static final String BUSY_KEY = "busy";

	/** Status-payload key carrying the encoded label set. */
	public static final String LABELS_KEY = "labels";

	/** Separator between {@code key:value} status fields within the payload. */
	private static final String FIELD_SEPARATOR = ";";

	/** Separator between a status field's key and its value. */
	private static final String VALUE_SEPARATOR = ":";

	/** Separator between {@code key=value} label pairs within the labels field. */
	private static final String LABEL_SEPARATOR = ",";

	/** Separator between a label's key and its value. */
	private static final String LABEL_ASSIGNMENT = "=";

	/**
	 * The structural delimiter characters of the status payload and the labels field. A label
	 * key or value that contains any of them cannot be represented unambiguously in this flat
	 * wire format (it would split into extra pairs or forge a status field), so a label set
	 * containing one is reported as unknown rather than emitted and corrupting the payload.
	 */
	private static final String RESERVED = FIELD_SEPARATOR + VALUE_SEPARATOR
			+ LABEL_SEPARATOR + LABEL_ASSIGNMENT;

	/** Status-payload key carrying the free and total execution slots, as {@code free/total}. */
	public static final String SLOTS_KEY = "slots";

	/** Status-payload key carrying the task ids of every job the peer holds. */
	public static final String JOBS_KEY = "jobs";

	/**
	 * Status-payload key saying the peer asks the controller before it starts a job
	 * ({@link io.flowtree.job.Job#claimStart(String)}), so a job offered to it as well as to
	 * another worker starts once.
	 */
	public static final String CLAIMS_KEY = "claims";

	/** Separator between the free and total counts within the slots field. */
	private static final String SLOT_SEPARATOR = "/";

	/** Whether the peer is executing a job; {@code null} when the peer did not report. */
	private final Boolean busy;

	/** The peer's labels; {@code null} when the peer did not report, possibly empty otherwise. */
	private final Map<String, String> labels;

	/** Execution slots not running a job; {@code null} when the peer did not report. */
	private final Integer freeSlots;

	/** All execution slots of the peer; {@code null} when the peer did not report. */
	private final Integer totalSlots;

	/**
	 * Task ids of the jobs the peer holds, queued or running; {@code null} when the peer did not
	 * report them, possibly empty otherwise.
	 */
	private final Set<String> heldJobs;

	/**
	 * Whether the peer claims each start from the controller before running a job; {@code null}
	 * when the peer did not say, which is how a build that does not claim reads.
	 */
	private final Boolean claimsStarts;

	/**
	 * Constructs a report of the busy flag and labels alone; the slots and held jobs are unknown.
	 *
	 * @param busy    {@code true}/{@code false} when the busy state is known, or {@code null}
	 *                when it is unknown.
	 * @param labels  the reported labels, or {@code null} when they are unknown. A non-null map
	 *                is copied defensively and may be empty to mean "known to have no labels".
	 */
	public NodeStatusReport(Boolean busy, Map<String, String> labels) {
		this(busy, labels, null, null, null);
	}

	/**
	 * Constructs a full report.
	 *
	 * @param busy        the busy flag, or {@code null} when unknown
	 * @param labels      the reported labels, or {@code null} when unknown
	 * @param freeSlots   execution slots not running a job, or {@code null} when unknown
	 * @param totalSlots  all execution slots, or {@code null} when unknown
	 * @param heldJobs    task ids of every job the peer holds, queued or running, or
	 *                    {@code null} when unknown; copied defensively
	 */
	public NodeStatusReport(Boolean busy, Map<String, String> labels, Integer freeSlots,
							Integer totalSlots, Collection<String> heldJobs) {
		this(busy, labels, freeSlots, totalSlots, heldJobs, null);
	}

	/**
	 * Constructs a full report, including whether the peer claims its starts.
	 *
	 * @param busy          the busy flag, or {@code null} when unknown
	 * @param labels        the reported labels, or {@code null} when unknown
	 * @param freeSlots     execution slots not running a job, or {@code null} when unknown
	 * @param totalSlots    all execution slots, or {@code null} when unknown
	 * @param heldJobs      task ids of every job the peer holds, or {@code null} when unknown
	 * @param claimsStarts  {@code true} when the peer claims each start from the controller,
	 *                      {@code null} when it did not say
	 */
	public NodeStatusReport(Boolean busy, Map<String, String> labels, Integer freeSlots,
							Integer totalSlots, Collection<String> heldJobs, Boolean claimsStarts) {
		this.claimsStarts = claimsStarts;
		this.busy = busy;
		this.labels = labels == null
				? null
				: Collections.unmodifiableMap(new LinkedHashMap<>(labels));
		this.freeSlots = freeSlots;
		this.totalSlots = totalSlots;
		this.heldJobs = heldJobs == null
				? null
				: Collections.unmodifiableSet(new LinkedHashSet<>(heldJobs));
	}

	/**
	 * Returns a report in which neither field is known, used as the initial status of a peer
	 * before it has reported and as the status of a peer running a build that reports neither.
	 *
	 * @return  an all-unknown report.
	 */
	public static NodeStatusReport unknown() {
		return new NodeStatusReport(null, null);
	}

	/**
	 * Returns whether the peer is executing a job, or {@code null} when that is unknown.
	 *
	 * @return  the busy flag, or {@code null}.
	 */
	public Boolean busy() { return busy; }

	/**
	 * Returns the peer's labels, or {@code null} when they are unknown.
	 *
	 * @return  an unmodifiable label map (possibly empty), or {@code null}.
	 */
	public Map<String, String> labels() { return labels; }

	/**
	 * Returns the number of the peer's execution slots not running a job.
	 *
	 * @return  the free slot count, or {@code null} when the peer did not report it.
	 */
	public Integer freeSlots() { return freeSlots; }

	/**
	 * Returns the number of the peer's execution slots.
	 *
	 * @return  the total slot count, or {@code null} when the peer did not report it.
	 */
	public Integer totalSlots() { return totalSlots; }

	/**
	 * Returns the task ids of every job the peer holds, queued or running.
	 *
	 * @return  an unmodifiable set (possibly empty), or {@code null} when the peer did not report it.
	 */
	public Set<String> heldJobs() { return heldJobs; }

	/**
	 * Returns whether the peer said it claims each start from the controller before running a
	 * job, so a job it holds can safely be offered to another worker as well. A peer that did not
	 * say is treated as one that does not, so a job it may hold is never offered twice.
	 *
	 * @return  {@code true} only when the peer reported that it claims its starts
	 */
	public boolean isClaimingStarts() { return Boolean.TRUE.equals(claimsStarts); }

	/**
	 * Returns whether the peer can start a job now: from its free slot count when it reported one,
	 * otherwise from its busy flag.
	 *
	 * @return  {@code true} when a slot is free, {@code false} when none is, {@code null} when
	 *          the peer reported neither.
	 */
	public Boolean hasFreeSlot() {
		Integer free = startableSlots();
		return free == null ? null : free > 0;
	}

	/**
	 * Returns how many jobs the peer can start now: its free slot count when it reported one,
	 * otherwise one when its busy flag says it is idle and none when it says it is busy.
	 *
	 * @return  the number of jobs the peer can start, or {@code null} when it reported neither
	 */
	public Integer startableSlots() {
		if (freeSlots != null) return freeSlots;
		return busy == null ? null : busy ? 0 : 1;
	}

	/**
	 * Returns whether the peer's labels satisfy {@code requiredLabels}, the rule
	 * {@link Node#satisfies(Map)} applies to a node.
	 *
	 * @param requiredLabels  the labels a job requires; {@code null} or empty when any will do
	 * @return  whether the reported labels satisfy them, or {@code null} when the labels are unknown
	 */
	public Boolean canRun(Map<String, String> requiredLabels) {
		return labels == null ? null : NodeLabelMatcher.satisfies(labels, requiredLabels);
	}

	/**
	 * Returns a one-line description of this report for diagnostics, with {@code ?} for every
	 * field the peer did not report.
	 *
	 * @return  e.g. {@code labels={platform=linux} busy=true slots=0/1 jobs=[a1b2]}
	 */
	public String describe() {
		return "labels=" + (labels == null ? "?" : labels)
				+ " busy=" + (busy == null ? "?" : busy)
				+ " slots=" + (freeSlots == null || totalSlots == null
						? "?" : freeSlots + SLOT_SEPARATOR + totalSlots)
				+ " jobs=" + (heldJobs == null ? "?" : heldJobs)
				+ " claims=" + (claimsStarts == null ? "?" : claimsStarts);
	}

	/**
	 * Encodes this report's busy and label fields for appending to a
	 * {@link io.flowtree.msg.Message#ServerStatus} payload. The returned text is the busy field,
	 * followed by the labels field, each written only when it can be represented (see below),
	 * joined by {@value #FIELD_SEPARATOR}, with no leading separator, so the caller joins it to the
	 * rest of the payload with one. A node builds a report of its own state
	 * ({@code new NodeStatusReport(group.isWorking(), group.getLabels())}) to report it, and a node
	 * reporting its own state always knows whether it is busy, so for such a report the busy field
	 * is always present.
	 *
	 * <p>Each field is written only when its value is known and representable, so the field is left
	 * out — leaving the receiver to read it as unknown — rather than emitted as an authoritative
	 * value that would collapse the unknown state into {@code false} ("idle") or an empty label set.
	 * The busy field is omitted when {@link #busy()} is {@code null}; the labels field is omitted
	 * when {@link #labels()} is {@code null}, or any label carries a {@link #RESERVED structural
	 * delimiter} or an empty key (see {@link #encodeLabels}). An all-unknown report encodes to the
	 * empty string, which {@link #parse} reads back as "nothing reported".</p>
	 *
	 * @return  the encoded fields, e.g. {@code "busy:false;labels:platform=linux,hostname=halo"},
	 *          {@code "busy:false"} when the labels cannot be reported faithfully, or the empty
	 *          string when neither field is known.
	 */
	public String encode() {
		StringBuilder out = new StringBuilder();
		if (busy != null) {
			out.append(BUSY_KEY).append(VALUE_SEPARATOR).append(busy.booleanValue());
		}

		String encodedLabels = encodeLabels(labels);
		if (encodedLabels != null) {
			if (out.length() > 0) out.append(FIELD_SEPARATOR);
			out.append(LABELS_KEY).append(VALUE_SEPARATOR).append(encodedLabels);
		}

		if (freeSlots != null && totalSlots != null) {
			if (out.length() > 0) out.append(FIELD_SEPARATOR);
			out.append(SLOTS_KEY).append(VALUE_SEPARATOR)
					.append(freeSlots).append(SLOT_SEPARATOR).append(totalSlots);
		}

		String encodedJobs = encodeJobs(heldJobs);
		if (encodedJobs != null) {
			if (out.length() > 0) out.append(FIELD_SEPARATOR);
			out.append(JOBS_KEY).append(VALUE_SEPARATOR).append(encodedJobs);
		}

		if (claimsStarts != null) {
			if (out.length() > 0) out.append(FIELD_SEPARATOR);
			out.append(CLAIMS_KEY).append(VALUE_SEPARATOR).append(claimsStarts.booleanValue());
		}
		return out.toString();
	}

	/**
	 * Encodes held task ids separated by {@value #LABEL_SEPARATOR}. As with labels, an id this
	 * flat format cannot carry (empty, or containing a {@link #RESERVED structural delimiter})
	 * makes the whole set unknown rather than silently incomplete, since an incomplete set would
	 * tell the controller the peer had dropped a job it actually holds.
	 *
	 * @param jobs  the held task ids; may be {@code null}.
	 * @return  the encoded ids (the empty string for an empty set), or {@code null} when unknown
	 *          or not all representable.
	 */
	private static String encodeJobs(Set<String> jobs) {
		if (jobs == null) return null;
		for (String id : jobs) {
			if (id == null || id.isEmpty() || !isEncodable(id)) return null;
		}
		return String.join(LABEL_SEPARATOR, jobs);
	}

	/**
	 * Decodes a jobs field value: a blank value is an empty set, and an empty id anywhere makes
	 * the field malformed, so it decodes to {@code null} ("unknown").
	 *
	 * @param value  the encoded ids.
	 * @return  the held task ids, or {@code null} when malformed.
	 */
	private static Set<String> decodeJobs(String value) {
		Set<String> jobs = new LinkedHashSet<>();
		if (value == null || value.isEmpty()) return jobs;
		for (String id : value.split(LABEL_SEPARATOR, -1)) {
			if (id.isEmpty()) return null;
			jobs.add(id);
		}
		return jobs;
	}

	/**
	 * Decodes a slots field value of the form {@code free/total}.
	 *
	 * @param value  the encoded slot counts.
	 * @return  {@code {free, total}}, or {@code null} when malformed or inconsistent.
	 */
	private static int[] decodeSlots(String value) {
		int sep = value.indexOf(SLOT_SEPARATOR);
		if (sep <= 0) return null;
		try {
			int free = Integer.parseInt(value.substring(0, sep));
			int total = Integer.parseInt(value.substring(sep + SLOT_SEPARATOR.length()));
			return free < 0 || total < free ? null : new int[] {free, total};
		} catch (NumberFormatException e) {
			return null;
		}
	}

	/**
	 * Encodes a label map as {@code key=value} pairs separated by {@value #LABEL_SEPARATOR}. This
	 * flat format cannot carry a label whose key or value contains a {@link #RESERVED structural
	 * delimiter}, nor one whose key is empty — {@link #decodeLabels} requires a non-empty key ahead
	 * of the {@value #LABEL_ASSIGNMENT} and treats an empty one as malformed, so the two paths agree
	 * on what is representable. Silently dropping such a label would present the remaining labels as
	 * the node's complete capability set; so when any label is unrepresentable the whole set is
	 * reported as unknown instead.
	 *
	 * @param labels  the labels to encode; may be {@code null} or empty.
	 * @return  the encoded labels (the empty string for an empty set), or {@code null} when the
	 *          labels are unknown or cannot all be encoded.
	 */
	private static String encodeLabels(Map<String, String> labels) {
		if (labels == null) return null;

		StringBuilder out = new StringBuilder();
		for (Map.Entry<String, String> entry : labels.entrySet()) {
			String key = entry.getKey();
			if (key == null || key.isEmpty()
					|| !isEncodable(key) || !isEncodable(entry.getValue())) {
				return null;
			}
			if (out.length() > 0) out.append(LABEL_SEPARATOR);
			out.append(key).append(LABEL_ASSIGNMENT).append(entry.getValue());
		}
		return out.toString();
	}

	/**
	 * Returns whether a label component (a key or a value) can be encoded without corrupting the
	 * payload — that is, it contains none of the {@link #RESERVED structural delimiters}.
	 *
	 * @param component  a label key or value; may be {@code null}.
	 * @return  {@code true} when the component carries no reserved character.
	 */
	private static boolean isEncodable(String component) {
		if (component == null) return false;
		for (int i = 0; i < RESERVED.length(); i++) {
			if (component.indexOf(RESERVED.charAt(i)) >= 0) return false;
		}
		return true;
	}

	/**
	 * Decodes a labels field value into a map. A blank value yields an empty map rather than
	 * {@code null}, since the field was present and simply carried no labels. Whitespace within a
	 * key or value is preserved: {@link #encodeLabels} writes no padding around the {@value
	 * #LABEL_ASSIGNMENT} and {@value #LABEL_SEPARATOR} separators, so any surrounding whitespace is
	 * part of the label the peer actually routes on, and trimming it would report a capability that
	 * differs from the one in use. A malformed pair — one without a non-empty key ahead of its
	 * {@value #LABEL_ASSIGNMENT} — makes the whole field unreliable, so the labels decode to
	 * {@code null} ("unknown") rather than to a partial or empty set that would read as
	 * authoritative; this mirrors the strict {@link #parseFlag} contract. Empty pairs, including a
	 * trailing one left by a dangling {@value #LABEL_SEPARATOR}, are malformed too, as is a pair
	 * whose key or value carries a {@link #RESERVED structural delimiter} (for example
	 * {@code platform=linux:gpu} or {@code os=mac=arm}): {@link #encodeLabels} never emits such a
	 * label, so decode accepts exactly what encode can produce.
	 *
	 * @param value  the encoded labels, e.g. {@code "platform=linux,hostname=halo"}.
	 * @return  the decoded labels; an empty map when the field was blank, or {@code null} when a
	 *          pair was malformed.
	 */
	private static Map<String, String> decodeLabels(String value) {
		Map<String, String> labels = new LinkedHashMap<>();
		if (value == null || value.isEmpty()) return labels;

		for (String pair : value.split(LABEL_SEPARATOR, -1)) {
			int eq = pair.indexOf(LABEL_ASSIGNMENT);
			if (eq <= 0) return null;

			String key = pair.substring(0, eq);
			String val = pair.substring(eq + LABEL_ASSIGNMENT.length());
			if (!isEncodable(key) || !isEncodable(val)) return null;
			labels.put(key, val);
		}
		return labels;
	}

	/**
	 * Returns whether the given status-payload field is one this report owns (the busy or
	 * labels field), so the message handler can leave it for {@link #parse(String)} rather than
	 * rejecting it as unrecognised.
	 *
	 * @param field  a single {@code key:value} field from a status payload.
	 * @return  {@code true} if the field is a busy or labels field.
	 */
	public static boolean isReportField(String field) {
		return field != null
				&& (field.startsWith(BUSY_KEY + VALUE_SEPARATOR)
						|| field.startsWith(LABELS_KEY + VALUE_SEPARATOR)
						|| field.startsWith(SLOTS_KEY + VALUE_SEPARATOR)
						|| field.startsWith(JOBS_KEY + VALUE_SEPARATOR)
						|| field.startsWith(CLAIMS_KEY + VALUE_SEPARATOR));
	}

	/**
	 * Parses the busy and label fields out of a full status payload.
	 *
	 * @param payload  the {@value #FIELD_SEPARATOR}-delimited status payload.
	 * @return  a report carrying whichever of the two fields were present, or {@code null} when
	 *          neither was — so a caller leaves a peer's existing status untouched rather than
	 *          overwriting it with an all-unknown report.
	 */
	public static NodeStatusReport parse(String payload) {
		if (payload == null) return null;

		Boolean busy = null;
		Map<String, String> labels = null;
		int[] slots = null;
		Set<String> jobs = null;
		Boolean claims = null;
		boolean present = false;

		for (String field : payload.split(FIELD_SEPARATOR)) {
			int sep = field.indexOf(VALUE_SEPARATOR);
			if (sep < 0) continue;

			String key = field.substring(0, sep);
			String value = field.substring(sep + VALUE_SEPARATOR.length());

			if (BUSY_KEY.equals(key)) {
				busy = parseFlag(value);
				present = true;
			} else if (LABELS_KEY.equals(key)) {
				labels = decodeLabels(value);
				present = true;
			} else if (SLOTS_KEY.equals(key)) {
				slots = decodeSlots(value);
				present = true;
			} else if (JOBS_KEY.equals(key)) {
				jobs = decodeJobs(value);
				present = true;
			} else if (CLAIMS_KEY.equals(key)) {
				claims = parseFlag(value);
				present = true;
			}
		}

		if (!present) return null;
		return slots == null ? new NodeStatusReport(busy, labels, null, null, jobs, claims)
				: new NodeStatusReport(busy, labels, slots[0], slots[1], jobs, claims);
	}

	/**
	 * Decodes a boolean field value ({@code busy} or {@code claims}) into a tri-state flag. Only
	 * the exact tokens {@code true} and {@code false} that {@link #encode()} emits are accepted;
	 * any other value —
	 * a malformed report from a misbehaving or incompatible peer — decodes to {@code null}
	 * ("unknown") rather than to {@code false} ("idle"), so a garbled field never makes a peer
	 * appear idle and mislead a submitter about why a matching job is waiting.
	 *
	 * @param value  the raw field value.
	 * @return  {@link Boolean#TRUE} or {@link Boolean#FALSE} for a recognised token, else
	 *          {@code null}.
	 */
	private static Boolean parseFlag(String value) {
		if (Boolean.TRUE.toString().equals(value)) return Boolean.TRUE;
		if (Boolean.FALSE.toString().equals(value)) return Boolean.FALSE;
		return null;
	}

	/**
	 * Renders this report's own fields — {@code busy}, {@code labels}, {@code freeSlots},
	 * {@code slots} and {@code heldJobs} — as a JSON object.
	 * The owning {@link io.flowtree.msg.NodeProxy#toJson() node} adds its {@code address} and
	 * merges these in, so a report renders only the state it owns and never a field (such as the
	 * network address) that belongs to the node it describes.
	 *
	 * @return  an object with {@code busy} (boolean), {@code labels} (an object),
	 *          {@code freeSlots} and {@code slots} (numbers) and {@code heldJobs} (an array of
	 *          task ids), each {@code null} when unknown.
	 */
	public ObjectNode toJson() {
		ObjectNode json = JsonFieldExtractor.MAPPER.createObjectNode();

		if (busy == null) {
			json.putNull(BUSY_KEY);
		} else {
			json.put(BUSY_KEY, busy.booleanValue());
		}

		if (labels == null) {
			json.putNull(LABELS_KEY);
		} else {
			ObjectNode labelsJson = json.putObject(LABELS_KEY);
			for (Map.Entry<String, String> entry : labels.entrySet()) {
				labelsJson.put(entry.getKey(), entry.getValue());
			}
		}

		putCount(json, "freeSlots", freeSlots);
		putCount(json, "slots", totalSlots);
		if (heldJobs == null) {
			json.putNull("heldJobs");
		} else {
			heldJobs.forEach(json.putArray("heldJobs")::add);
		}
		if (claimsStarts == null) {
			json.putNull("claimsStarts");
		} else {
			json.put("claimsStarts", claimsStarts.booleanValue());
		}

		return json;
	}

	/**
	 * Puts a count that may be unknown into a JSON object, as JSON {@code null} when unknown.
	 *
	 * @param json   the object to write into.
	 * @param field  the field name.
	 * @param count  the count, or {@code null} when unknown.
	 */
	private static void putCount(ObjectNode json, String field, Integer count) {
		if (count == null) {
			json.putNull(field);
		} else {
			json.put(field, count.intValue());
		}
	}
}
