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

package io.flowtree.slack;

import io.flowtree.controller.JobStatsStore;
import io.flowtree.controller.WeeklyStats;
import io.flowtree.jobs.HarnessStatusReporter;
import io.flowtree.workstream.Workstream;

import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * The job-activity reports the {@code /flowtree stats} and {@code /flowtree active}
 * commands reply with, rendered as Slack mrkdwn from the controller's
 * {@link JobStatsStore}.
 *
 * <p>The stats store is global (shared across all workspaces); the workstreams
 * supply the channel names the reports label each workstream with, and the
 * notifier lookup supplies the workspace-specific notifier used for message
 * permalinks.</p>
 *
 * @author Michael Murray
 * @see SlackListener
 */
final class JobActivityReport {

    /** The heading of the active-workstreams report, also its empty form. */
    private static final String ACTIVE_HEADING =
            ":globe_with_meridians: *Active Workstreams — Last 7 Days*";

    /** The reply when no workstream had activity in the last 7 days. */
    private static final String NO_ACTIVITY = ":zzz: No workstreams had activity in the last 7 days.";

    /**
     * Cap on Slack permalink API calls across one active-workstreams report, to
     * avoid rate limiting. Later links fall back to constructed archive URLs,
     * which resolve in standard Slack workspaces.
     */
    private static final int MAX_PERMALINK_API_CALLS = 9;

    /** The controller's job statistics. */
    private final JobStatsStore statsStore;

    /** Every registered workstream. */
    private final Collection<Workstream> workstreams;

    /** Resolves the notifier of a workspace id (which may be {@code null}). */
    private final Function<String, SlackNotifier> notifiers;

    /**
     * Creates a report over the given statistics and workstreams.
     *
     * @param statsStore  the controller's job statistics
     * @param workstreams every registered workstream
     * @param notifiers   resolves the notifier of a workspace id
     */
    JobActivityReport(JobStatsStore statsStore, Collection<Workstream> workstreams,
                      Function<String, SlackNotifier> notifiers) {
        this.statsStore = statsStore;
        this.workstreams = workstreams;
        this.notifiers = notifiers;
    }

    /**
     * Returns this week's and last week's job statistics, for one workstream or
     * across all of them with a per-workstream breakdown of this week.
     *
     * @param ws the workstream to report on, or {@code null} for all workstreams
     * @return the report
     */
    String weekly(Workstream ws) {
        LocalDate today = LocalDate.now(ZoneId.of("UTC"));
        LocalDate thisWeekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate lastWeekStart = thisWeekStart.minusWeeks(1);

        StringBuilder sb = new StringBuilder();
        if (ws != null) {
            WeeklyStats thisWeek = statsStore.getWeeklyStats(ws.getWorkstreamId(), thisWeekStart);
            WeeklyStats lastWeek = statsStore.getWeeklyStats(ws.getWorkstreamId(), lastWeekStart);

            sb.append(":bar_chart: *Agent Activity — ").append(ws.getChannelName()).append("*\n\n");
            sb.append(thisWeek.toSlackMrkdwn("This Week", thisWeekStart));
            sb.append("\n");
            sb.append(lastWeek.toSlackMrkdwn("Last Week", lastWeekStart));
            return sb.toString();
        }

        Map<String, String> wsToChannel = new HashMap<>();
        for (Workstream each : workstreams) {
            wsToChannel.put(each.getWorkstreamId(), each.getChannelName());
        }

        sb.append(":bar_chart: *Agent Activity — All Workstreams*\n\n");
        WeeklyStats thisWeekTotal = statsStore.getWeeklyStats(thisWeekStart);
        WeeklyStats lastWeekTotal = statsStore.getWeeklyStats(lastWeekStart);
        sb.append(thisWeekTotal.toSlackMrkdwn("This Week (total)", thisWeekStart));
        sb.append("\n");
        sb.append(lastWeekTotal.toSlackMrkdwn("Last Week (total)", lastWeekStart));

        Map<String, WeeklyStats> thisWeekByWs = statsStore.getWeeklyStatsByWorkstream(thisWeekStart);
        if (!thisWeekByWs.isEmpty()) {
            sb.append("\n:mag: *This Week by Workstream*\n");
            for (Map.Entry<String, WeeklyStats> entry : thisWeekByWs.entrySet()) {
                String label = wsToChannel.getOrDefault(entry.getKey(), entry.getKey());
                WeeklyStats stats = entry.getValue();
                sb.append("  *").append(label).append("*: ");
                sb.append(stats.jobCount).append(" jobs, ");
                sb.append(HarnessStatusReporter.formatDuration(stats.totalWallClockMs)).append(", ");
                sb.append("$").append(String.format("%.2f", stats.totalCostUsd)).append("\n");
            }
        }
        return sb.toString();
    }

    /**
     * Returns the workstreams that completed jobs in the last 7 days, with their
     * job counts and links to up to three recent job threads each.
     *
     * <p>In multi-workspace mode only workstreams belonging to {@code workspaceId}
     * (or workstreams with no workspace ID, for backward compatibility) are shown.
     * When {@code workspaceId} is {@code null} all workstreams are shown.</p>
     *
     * @param workspaceId the Slack team ID to scope results, or {@code null} for all
     * @return the report, or a line saying nothing was active
     */
    String active(String workspaceId) {
        Instant since = Instant.now().minusSeconds(7 * 24 * 3600);
        Map<String, JobStatsStore.WorkstreamActivity> active = statsStore.getActiveWorkstreams(since);
        if (active.isEmpty()) return NO_ACTIVITY;

        Map<String, Workstream> wsById = new HashMap<>();
        for (Workstream ws : workstreams) {
            if (workspaceId == null
                    || ws.getWorkspaceId() == null
                    || workspaceId.equals(ws.getWorkspaceId())) {
                wsById.put(ws.getWorkstreamId(), ws);
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append(ACTIVE_HEADING).append("\n\n");
        int permalinkApiCalls = 0;

        for (JobStatsStore.WorkstreamActivity activity : active.values()) {
            Workstream ws = wsById.get(activity.workstreamId);
            if (ws == null) continue;  // filtered out (different workspace)

            String branch = ws.getDefaultBranch() != null
                ? "`" + ws.getDefaultBranch() + "`"
                : "(no branch)";
            String channelId = ws.getChannelId();

            sb.append("*").append(ws.getChannelName()).append("*");
            sb.append(" — branch: ").append(branch).append("\n");
            sb.append("  :hammer: ").append(activity.jobCount).append(" jobs");
            sb.append(" (:white_check_mark: ").append(activity.successCount);
            sb.append("  :x: ").append(activity.failedCount);
            if (activity.cancelledCount > 0) {
                sb.append("  :no_entry_sign: ").append(activity.cancelledCount);
            }
            sb.append(")\n");

            if (!activity.recentJobs.isEmpty() && channelId != null) {
                sb.append("  :link: Recent: ");
                int linkCount = 0;
                SlackNotifier wsNotifier = notifiers.apply(ws.getWorkspaceId());
                for (String[] jobEntry : activity.recentJobs) {
                    String slackTs = jobEntry[1];
                    if (slackTs == null || slackTs.isEmpty()) continue;
                    if (linkCount > 0) sb.append(", ");
                    String permalink = null;
                    if (permalinkApiCalls < MAX_PERMALINK_API_CALLS) {
                        permalink = wsNotifier.getPermalink(channelId, slackTs);
                        permalinkApiCalls++;
                    }
                    if (permalink != null) {
                        sb.append("<").append(permalink).append("|job>");
                    } else {
                        sb.append("<https://slack.com/archives/").append(channelId)
                          .append("/p").append(slackTs.replace(".", "")).append("|job>");
                    }
                    linkCount++;
                    if (linkCount >= 3) break;
                }
                sb.append("\n");
            }

            sb.append("\n");
        }

        String report = sb.toString().trim();
        return report.equals(ACTIVE_HEADING) ? NO_ACTIVITY : report;
    }
}
