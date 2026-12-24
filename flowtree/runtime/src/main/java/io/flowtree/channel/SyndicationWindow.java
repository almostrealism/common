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

package io.flowtree.channel;

import io.flowtree.JsonFieldExtractor;

import java.util.Map;
import java.util.TreeMap;

/**
 * Job syndication over one throughput window: how many finished jobs were
 * syndicated with each outcome, and what the summaries cost, in total and per
 * workspace.
 *
 * <p>A syndication is counted in the window that contains its claim time, the
 * {@code recorded_at} the {@link SyndicationLedger} writes when the controller
 * handles the job's completion; the window is half-open, so a claim exactly at
 * the window end belongs to the next window. This matches the throughput rule
 * that a job's outcome and spend land in the window containing its
 * completion. A summary whose synthesis finishes after the window end is still
 * counted, with its cost, in the window it was claimed in.</p>
 *
 * <p>Cost is reported with coverage rather than as a bare sum. Only an outcome
 * that could have spent anything is in the coverage denominator: a job stopped
 * by the daily limit or dropped from the queue made no call and spent nothing.
 * A spending row with no recorded cost (one still {@code pending}, one written
 * before cost was recorded, or one whose backend reports no cost) is unknown,
 * so the cost is {@code null} when no spending row has a known cost and the
 * coverage label says how many of them do.</p>
 *
 * @author Michael Murray
 * @see SyndicationLedger#window
 */
public class SyndicationWindow {

    /** Key used for a row with no workspace recorded. */
    public static final String UNKNOWN_WORKSPACE = "unknown";

    /** Outcome counts and cost of a set of syndication rows. */
    public static class Tally {

        /** Row count by outcome, sorted by outcome name. */
        private final Map<String, Long> outcomes = new TreeMap<>();

        /** Rows whose outcome could have spent anything. */
        private int spending;

        /** Of {@link #spending}, the rows with a recorded cost. */
        private int costKnown;

        /** Sum of the recorded costs, in USD. */
        private double knownCostUsd;

        /**
         * Adds one row.
         *
         * @param outcome the recorded outcome
         * @param costUsd the recorded cost, or {@code null} when none was recorded
         */
        void add(String outcome, Double costUsd) {
            outcomes.merge(outcome, 1L, Long::sum);
            if (SyndicationLedger.SKIPPED_LIMIT.equals(outcome) || SyndicationLedger.DROPPED.equals(outcome)) {
                return;
            }
            spending++;
            if (costUsd != null) {
                costKnown++;
                knownCostUsd += costUsd;
            }
        }

        /** Returns the row count by outcome. */
        public Map<String, Long> outcomes() { return outcomes; }

        /** Returns the total number of rows. */
        public long total() {
            return outcomes.values().stream().mapToLong(Long::longValue).sum();
        }

        /**
         * Returns the summed cost: {@code 0.0} when no row could have spent
         * anything, {@code null} when spending rows exist but none has a known
         * cost, otherwise the sum of the known costs (see {@link #costCoverage}).
         *
         * @return the cost in USD, or {@code null} when unknown
         */
        public Double costUsd() {
            if (spending > 0 && costKnown == 0) return null;
            return knownCostUsd;
        }

        /**
         * Returns how many spending rows have a known cost: {@code "full"},
         * {@code "none"} or {@code "partial:<known>/<spending>"}.
         *
         * @return the coverage label
         */
        public String costCoverage() {
            if (costKnown == spending) return "full";
            if (costKnown == 0) return "none";
            return "partial:" + costKnown + "/" + spending;
        }

        /** Appends this tally's members, without braces, to {@code json}. */
        void appendMembers(StringBuilder json) {
            json.append("\"total\":").append(total());
            JsonFieldExtractor.appendLongMapJson(json, "outcomes", outcomes);
            Double cost = costUsd();
            json.append(",\"costUsd\":").append(cost == null ? "null" : cost.toString());
            json.append(",\"costCoverage\":\"").append(costCoverage()).append("\"");
        }
    }

    /** The tally over every row in the window. */
    private final Tally total = new Tally();

    /** The tally per workspace, sorted by workspace id. */
    private final Map<String, Tally> byWorkspace = new TreeMap<>();

    /** Why the ledger could not be read, or {@code null} when this window was tallied from it. */
    private final String unavailableReason;

    /** Creates an empty window, to be tallied from the ledger. */
    public SyndicationWindow() {
        this(null);
    }

    /**
     * Creates a window with the given unavailability reason.
     *
     * @param unavailableReason why the ledger could not be read, or {@code null}
     */
    private SyndicationWindow(String unavailableReason) {
        this.unavailableReason = unavailableReason;
    }

    /**
     * Returns the window reported when the ledger cannot be read, so a missing
     * ledger is never mistaken for a window with no syndication.
     *
     * @param reason why the ledger could not be read
     * @return an unavailable window
     */
    public static SyndicationWindow unavailable(String reason) {
        return new SyndicationWindow(reason);
    }

    /** Returns whether this window was tallied from a readable ledger. */
    public boolean isAvailable() { return unavailableReason == null; }

    /**
     * Adds one ledger row to the totals and to its workspace.
     *
     * @param workspaceId the row's workspace, or {@code null}
     * @param outcome     the recorded outcome
     * @param costUsd     the recorded cost, or {@code null}
     */
    void add(String workspaceId, String outcome, Double costUsd) {
        total.add(outcome, costUsd);
        String key = workspaceId == null || workspaceId.isEmpty() ? UNKNOWN_WORKSPACE : workspaceId;
        byWorkspace.computeIfAbsent(key, k -> new Tally()).add(outcome, costUsd);
    }

    /** Returns the tally over every row in the window. */
    public Tally total() { return total; }

    /** Returns the tally per workspace. */
    public Map<String, Tally> byWorkspace() { return byWorkspace; }

    /**
     * Renders this window as a JSON object; an unavailable window renders only
     * its availability and reason.
     *
     * @return the JSON object string
     */
    public String toJson() {
        if (!isAvailable()) {
            return "{\"available\":false,\"reason\":\"" + JsonFieldExtractor.escapeJson(unavailableReason) + "\"}";
        }
        StringBuilder json = new StringBuilder("{\"available\":true,");
        total.appendMembers(json);
        json.append(",\"byWorkspace\":{");
        boolean first = true;
        for (Map.Entry<String, Tally> entry : byWorkspace.entrySet()) {
            if (!first) json.append(',');
            first = false;
            json.append('"').append(JsonFieldExtractor.escapeJson(entry.getKey())).append("\":{");
            entry.getValue().appendMembers(json);
            json.append('}');
        }
        return json.append("}}").toString();
    }
}
