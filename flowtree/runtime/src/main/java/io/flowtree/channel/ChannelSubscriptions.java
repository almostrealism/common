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
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.workstream.Workstream;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The FlowTree memory channels a workstream reads from and syndicates into.
 *
 * <p>A subscribed channel is added to the workstream's default recall scope; an
 * entry may end in {@link #SLACK_SUFFIX} to also deliver the channel's messages
 * to the workstream's Slack channel. A syndication channel receives a summary
 * of each of the workstream's finished jobs. Every name is checked with
 * {@link ChannelName}; a malformed name is rejected, never rewritten.</p>
 *
 * <p>Instances are immutable; a workstream replaces its instance when either
 * list changes.</p>
 */
public final class ChannelSubscriptions {

    /** Suffix on a subscription that also delivers channel messages to Slack. */
    public static final String SLACK_SUFFIX = "+slack";

    /** Most channels one workstream may subscribe to. */
    public static final int MAX_SUBSCRIPTIONS = 20;

    /** Most workstreams of one workspace that may subscribe to one channel. */
    public static final int MAX_SUBSCRIBERS_PER_CHANNEL = 50;

    /** The subscriptions of a workstream that has none. */
    public static final ChannelSubscriptions NONE =
            new ChannelSubscriptions(Collections.emptyList(), Collections.emptyList());

    /** Normalized subscription entries, each possibly ending in {@link #SLACK_SUFFIX}. */
    private final List<String> subscribed;

    /** Normalized syndication channel names. */
    private final List<String> syndication;

    /**
     * Validates and normalizes both lists. Blank entries are dropped and a
     * repeated entry is kept once.
     *
     * @param subscribed  subscription entries, or {@code null} for none
     * @param syndication syndication channel names, or {@code null} for none
     * @throws IllegalArgumentException when a name is malformed, a syndication
     *                                  entry carries {@link #SLACK_SUFFIX}, or
     *                                  there are more than {@link #MAX_SUBSCRIPTIONS}
     *                                  subscriptions
     */
    public ChannelSubscriptions(List<String> subscribed, List<String> syndication) {
        this.subscribed = normalize(subscribed, true);
        this.syndication = normalize(syndication, false);
        if (this.subscribed.size() > MAX_SUBSCRIPTIONS) {
            throw new IllegalArgumentException("A workstream may subscribe to at most "
                    + MAX_SUBSCRIPTIONS + " channels (the per-workstream limit); "
                    + this.subscribed.size() + " were given");
        }
    }

    /** Returns the subscription entries, {@link #SLACK_SUFFIX} included where given. */
    public List<String> subscribed() {
        return subscribed;
    }

    /** Returns the syndication channel names. */
    public List<String> syndication() {
        return syndication;
    }

    /**
     * Returns a copy with the subscription entries replaced.
     *
     * @param entries the new entries, or {@code null} to clear them
     * @return the new subscriptions
     */
    public ChannelSubscriptions withSubscribed(List<String> entries) {
        return new ChannelSubscriptions(entries, syndication);
    }

    /**
     * Returns a copy with the syndication channels replaced.
     *
     * @param names the new names, or {@code null} to clear them
     * @return the new subscriptions
     */
    public ChannelSubscriptions withSyndication(List<String> names) {
        return new ChannelSubscriptions(subscribed, names);
    }

    /**
     * Returns whether a channel is among the subscriptions, with or without
     * Slack delivery.
     *
     * @param name the channel name
     * @return {@code true} when subscribed
     */
    public boolean subscribesTo(String name) {
        for (String entry : subscribed) {
            if (stripSlack(entry).equals(name)) return true;
        }
        return false;
    }

    /**
     * Returns whether a channel is subscribed with {@link #SLACK_SUFFIX}, so its
     * messages are also delivered to the workstream's Slack channel.
     *
     * @param name the channel name
     * @return {@code true} when subscribed with Slack delivery
     */
    public boolean deliversToSlack(String name) {
        return subscribed.contains(name + SLACK_SUFFIX);
    }

    /** Returns every channel named by either list, without {@link #SLACK_SUFFIX}. */
    public Set<String> channelNames() {
        Set<String> names = new LinkedHashSet<>();
        for (String entry : subscribed) names.add(stripSlack(entry));
        names.addAll(syndication);
        return names;
    }

    /**
     * Refuses subscriptions that would give a channel more than
     * {@link #MAX_SUBSCRIBERS_PER_CHANNEL} subscribers in a workspace.
     *
     * @param workstreamId the workstream these subscriptions belong to
     * @param workspaceId  its workspace
     * @param live         the controller's live workstreams
     * @return an error naming the limit, or {@code null} when within it
     */
    public String checkSubscriberLimit(String workstreamId, String workspaceId, NotifierRegistry live) {
        for (String entry : subscribed) {
            String name = stripSlack(entry);
            int others = 0;
            for (Workstream ws : live.subscribersOf(workspaceId, name)) {
                if (!ws.getWorkstreamId().equals(workstreamId)) others++;
            }
            if (others + 1 > MAX_SUBSCRIBERS_PER_CHANNEL) {
                return "Channel '" + name + "' already has " + others + " subscribers; at most "
                        + MAX_SUBSCRIBERS_PER_CHANNEL + " workstreams may subscribe to one channel "
                        + "(the per-channel limit)";
            }
        }
        return null;
    }

    /**
     * Creates, in a workspace, every named channel that does not exist yet.
     * Naming a channel in a subscription or syndication list is a use of it.
     *
     * @param registry     the channel registry
     * @param workspaceId  the workstream's workspace
     * @param workstreamId the workstream, recorded as the creator
     * @throws IOException           when the registry cannot be written
     * @throws IllegalStateException when the per-workspace channel cap is reached
     */
    public void createChannels(ChannelRegistry registry, String workspaceId,
                               String workstreamId) throws IOException {
        for (String name : channelNames()) {
            registry.use(workspaceId, new ChannelName(name), workstreamId, null);
        }
    }

    /**
     * Appends {@code ,"subscribedChannels":[...],"syndicationChannels":[...]}
     * to a JSON object being built. Both arrays are always present.
     *
     * @param json the JSON object being built
     */
    public void appendJson(StringBuilder json) {
        json.append(",\"subscribedChannels\":").append(JsonFieldExtractor.toJsonArray(subscribed));
        json.append(",\"syndicationChannels\":").append(JsonFieldExtractor.toJsonArray(syndication));
    }

    /** Removes a trailing {@link #SLACK_SUFFIX}. */
    private static String stripSlack(String entry) {
        return entry.endsWith(SLACK_SUFFIX)
                ? entry.substring(0, entry.length() - SLACK_SUFFIX.length()) : entry;
    }

    /** Validates, normalizes and de-duplicates one list. */
    private static List<String> normalize(List<String> entries, boolean allowSlack) {
        Set<String> result = new LinkedHashSet<>();
        if (entries != null) {
            for (String entry : entries) {
                if (entry == null || entry.isBlank()) continue;
                String trimmed = entry.trim().toLowerCase(Locale.ROOT);
                boolean slack = trimmed.endsWith(SLACK_SUFFIX);
                if (slack && !allowSlack) {
                    throw new IllegalArgumentException("Syndication channel '" + trimmed
                            + "' may not carry the " + SLACK_SUFFIX + " suffix");
                }
                String name = ChannelName.of(slack ? stripSlack(trimmed) : trimmed).value();
                result.add(slack ? name + SLACK_SUFFIX : name);
            }
        }
        return Collections.unmodifiableList(new ArrayList<>(result));
    }
}
