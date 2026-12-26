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

package io.flowtree.jobs;

import io.flowtree.JsonFieldExtractor;

import java.time.Instant;
import java.time.format.DateTimeParseException;

/**
 * One message on a workstream's conversation log: the record the controller stores and
 * serves, and that a job reads back over HTTP when it catches up on the conversation. It is
 * a job-side type so that job code can read the conversation without referring to the
 * controller class that keeps it.
 *
 * @param seq             position in the total order, assigned on append
 * @param createdAtMillis wall-clock time the message was appended
 * @param sender          identity of the sender
 * @param jobId           job the message was sent from, or {@code null}
 * @param activity        enforcement phase, or {@code null} for primary work
 * @param text            the message body
 * @param messageId       caller-supplied identity, by which a retry is
 *                        recognised; {@code null} for a message that
 *                        carried none
 * @param provenance      the channel the message came through, or
 *                        {@code null} for a message posted directly
 */
public record MailboxMessage(long seq, long createdAtMillis, String sender,
                      String jobId, String activity, String text, String messageId,
                      MailboxProvenance provenance) {

    /**
     * Creates a message posted directly to a mailbox, not through a channel.
     *
     * @param seq             position in the total order
     * @param createdAtMillis wall-clock time the message was appended
     * @param sender          identity of the sender
     * @param jobId           job the message was sent from, or {@code null}
     * @param activity        enforcement phase, or {@code null}
     * @param text            the message body
     * @param messageId       caller-supplied identity, or {@code null}
     */
    public MailboxMessage(long seq, long createdAtMillis, String sender,
                   String jobId, String activity, String text, String messageId) {
        this(seq, createdAtMillis, sender, jobId, activity, text, messageId, null);
    }

    /**
     * Creates a message that carries no caller-supplied identity.
     *
     * @param seq             position in the total order
     * @param createdAtMillis wall-clock time the message was appended
     * @param sender          identity of the sender
     * @param jobId           job the message was sent from, or {@code null}
     * @param activity        enforcement phase, or {@code null}
     * @param text            the message body
     */
    public MailboxMessage(long seq, long createdAtMillis, String sender,
                   String jobId, String activity, String text) {
        this(seq, createdAtMillis, sender, jobId, activity, text, null, null);
    }

    /**
     * Renders this message as a JSON object, which is both its wire form
     * and the line stored in the backing file.
     *
     * @return the JSON representation
     */
    public String toJson() {
        StringBuilder out = new StringBuilder("{\"seq\":").append(seq)
                .append(",\"createdAt\":\"")
                .append(Instant.ofEpochMilli(createdAtMillis))
                .append("\",\"sender\":\"").append(JsonFieldExtractor.escapeJson(sender))
                .append('"');

        if (jobId != null && !jobId.isEmpty()) {
            out.append(",\"jobId\":\"").append(JsonFieldExtractor.escapeJson(jobId)).append('"');
        }

        if (messageId != null && !messageId.isEmpty()) {
            out.append(",\"messageId\":\"")
                    .append(JsonFieldExtractor.escapeJson(messageId)).append('"');
        }

        if (activity != null && !activity.isEmpty()) {
            out.append(",\"activity\":\"")
                    .append(JsonFieldExtractor.escapeJson(activity)).append('"');
        }

        if (provenance != null && provenance.channel() != null) {
            out.append(",\"channel\":\"")
                    .append(JsonFieldExtractor.escapeJson(provenance.channel())).append('"');
            if (provenance.originWorkstreamId() != null) {
                out.append(",\"originWorkstreamId\":\"")
                        .append(JsonFieldExtractor.escapeJson(provenance.originWorkstreamId()))
                        .append('"');
            }
        }

        return out.append(",\"text\":\"").append(JsonFieldExtractor.escapeJson(text))
                .append("\"}").toString();
    }

    /**
     * Parses a message from one line of a mailbox file.
     *
     * <p>A line with no usable {@code sender} is attributed to
     * {@code "unknown"}, the same default the mailbox applies when it appends, so that
     * a message's identity does not depend on whether it was read back
     * from disk or is still the one that was appended.</p>
     *
     * @param json the stored JSON object
     * @return the message, or {@code null} when {@code json} is not a
     *         usable message
     */
    public static MailboxMessage fromJson(String json) {
        if (json == null || json.isBlank()) return null;

        long seq = JsonFieldExtractor.extractLong(json, "seq");
        String text = JsonFieldExtractor.extractString(json, "text");
        if (seq <= 0 || text == null || text.isEmpty()) return null;

        String createdAt = JsonFieldExtractor.extractString(json, "createdAt");
        long createdAtMillis;

        try {
            createdAtMillis = createdAt == null
                    ? System.currentTimeMillis() : Instant.parse(createdAt).toEpochMilli();
        } catch (DateTimeParseException e) {
            createdAtMillis = System.currentTimeMillis();
        }

        String sender = JsonFieldExtractor.extractString(json, "sender");
        String channel = JsonFieldExtractor.extractString(json, "channel");
        MailboxProvenance provenance = channel == null || channel.isEmpty() ? null
                : new MailboxProvenance(channel, JsonFieldExtractor.extractString(json, "originWorkstreamId"));
        return new MailboxMessage(seq, createdAtMillis,
                sender == null || sender.isEmpty() ? "unknown" : sender,
                JsonFieldExtractor.extractString(json, "jobId"),
                JsonFieldExtractor.extractString(json, "activity"),
                text,
                JsonFieldExtractor.extractString(json, "messageId"),
                provenance);
    }
}
