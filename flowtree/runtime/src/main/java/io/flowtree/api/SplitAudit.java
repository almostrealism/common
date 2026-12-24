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

package io.flowtree.api;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.workstream.RegistrationLedger;
import io.flowtree.workstream.RegistrationLedger.Entry;
import io.flowtree.workstream.Workstream;

import java.time.Instant;
import java.util.List;

/**
 * A report of the open workstreams that look like one body of work split
 * across several, with the justification each was registered on.
 *
 * <p>A workstream is reported when, judged by the same rules the
 * {@link RegistrationGate} applies to a new registration, another open
 * workstream is the likelier home of its work: its recorded justification,
 * plan instructions or planning document names the other workstream, its
 * branch or a tracker task linked to it; the two own the same planning
 * document; or the other workstream already existed, shares its project tag
 * and had run a job within {@link RegistrationGate#RELATED_ACTIVITY_WINDOW} of
 * the moment this one was registered. The report goes to the owner, who
 * records a verdict on each with the controller's owner-only verdict endpoint;
 * every verdict of {@link RegistrationLedger#VIOLATION} raises the historical
 * rate the gate quotes to the next caller.</p>
 *
 * @author Michael Murray
 */
final class SplitAudit {

    /**
     * One reported workstream.
     *
     * @param workstream the workstream that looks like a split
     * @param created    its registration record, or {@code null} when it predates the record
     * @param related    the open workstreams that look like the home of its work
     * @param verdict    the owner's latest verdict on it, or {@code null}
     */
    record Suspect(Workstream workstream, Entry created, List<RegistrationGate.Overlap> related, String verdict) { }

    /** The reported workstreams. */
    private final List<Suspect> suspects;

    /** When the audit ran. */
    private final Instant time;

    /**
     * Creates a report; {@link RegistrationGate#audit()} builds it.
     *
     * @param suspects the reported workstreams
     * @param time     when the audit ran
     */
    SplitAudit(List<Suspect> suspects, Instant time) {
        this.suspects = List.copyOf(suspects);
        this.time = time;
    }

    /** Returns the reported workstreams. */
    List<Suspect> suspects() { return suspects; }

    /**
     * Writes the report as JSON.
     *
     * @return the report
     */
    ObjectNode toJson() {
        ObjectNode report = JsonFieldExtractor.MAPPER.createObjectNode();
        report.put("ok", true);
        report.put("time", time.toString());
        ArrayNode array = report.putArray("suspects");
        for (Suspect s : suspects) {
            ObjectNode node = array.addObject();
            node.put("workstreamId", s.workstream().getWorkstreamId());
            node.put("branch", String.valueOf(s.workstream().getDefaultBranch()));
            if (s.created() != null) {
                node.put("registeredAt", s.created().time().toString());
                node.put("caller", s.created().caller());
                if (s.created().justification() != null) node.put("justification", s.created().justification());
                if (s.created().statement() != null) node.put("statement", s.created().statement());
            }
            node.put("verdict", s.verdict() == null ? "not yet judged" : s.verdict());
            ArrayNode related = node.putArray("related");
            for (RegistrationGate.Overlap o : s.related()) {
                ObjectNode r = related.addObject();
                r.put("workstreamId", o.id());
                r.put("branch", String.valueOf(o.workstream().getDefaultBranch()));
                ArrayNode reasons = r.putArray("reasons");
                o.reasons().forEach(reasons::add);
            }
        }
        return report;
    }

    /**
     * Writes the report as a message for the owner.
     *
     * @return the message text
     */
    String toText() {
        StringBuilder text = new StringBuilder("Workstream split audit, ").append(time).append(": ");
        if (suspects.isEmpty()) return text.append("no open workstream looks like a split.").toString();
        text.append(suspects.size()).append(" open workstream(s) look like a split of existing work.");
        for (Suspect s : suspects) {
            text.append("\n\n").append(s.workstream().getWorkstreamId()).append(" (")
                    .append(s.workstream().getDefaultBranch()).append("), verdict: ")
                    .append(s.verdict() == null ? "not yet judged" : s.verdict());
            if (s.created() != null && s.created().justification() != null) {
                text.append("\nRegistered by ").append(s.created().caller()).append(" with the justification:\n> ")
                        .append(s.created().justification().replace("\n", "\n> "));
            } else {
                text.append("\nRegistered before the justification record, or by an automated path.");
            }
            for (RegistrationGate.Overlap o : s.related()) {
                text.append("\n- likelier home ").append(o.id()).append(" (").append(o.workstream().getDefaultBranch())
                        .append("): ").append(String.join("; ", o.reasons()));
            }
        }
        text.append("\n\nRecord a verdict on each with POST /api/workstream-registrations/verdict.");
        return text.toString();
    }
}
