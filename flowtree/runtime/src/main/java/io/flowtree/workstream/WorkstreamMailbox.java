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

package io.flowtree.workstream;

import io.flowtree.JsonFieldExtractor;
import org.almostrealism.io.ConsoleFeatures;

import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The ordered message log of a single workstream, and the means by which two
 * agent sessions hold a conversation.
 *
 * <p>Every message posted to a workstream is appended here and assigned a
 * monotonically increasing {@code seq}, so the log is totally ordered. Readers
 * hold no state on this side: each read names the {@code seq} it has already
 * seen and receives everything after it, together with the {@code seq} to name
 * next. That makes a reader's cursor its own business, and lets a job submitted
 * days later replay the whole conversation by starting from zero.</p>
 *
 * <p>{@link #read} may block. A reader that has caught up waits on this
 * mailbox's monitor and is woken by the next {@link #append}, so a message
 * reaches a waiting peer in a round trip rather than at the end of a polling
 * interval. The wait is bounded by {@link #MAX_WAIT_SECONDS} because the caller
 * is an HTTP request thread; longer waits are the caller's business to compose
 * out of several reads.</p>
 *
 * <p>Messages are persisted as NDJSON, one file per workstream, so a controller
 * restart does not lose an instruction that nobody has read yet. They are
 * retained for {@link #RETENTION_MILLIS} — a conversation is not an archive,
 * and the {@code messages} memory namespace already keeps one.</p>
 *
 * @author Michael Murray
 * @see MailboxRegistry
 */
public class WorkstreamMailbox implements ConsoleFeatures {

    /** Longest a single {@link #read} will block, in seconds. */
    public static final int MAX_WAIT_SECONDS = 120;

    /** Age at which a message is dropped from the log. */
    public static final long RETENTION_MILLIS = 7L * 24 * 60 * 60 * 1000;

    /**
     * Window within which a message carrying the same {@code messageId} as an
     * earlier one is a retry of it rather than a new message. A sender
     * retries a timed-out post promptly; a repeat this long after the
     * original is a repeat the sender meant.
     */
    public static final long DEDUPE_WINDOW_MILLIS = 15L * 60 * 1000;

    /**
     * Readers permitted to wait on one mailbox at a time. Each waiter occupies
     * an HTTP request thread, so the ceiling keeps a runaway client from
     * exhausting the server's pool.
     */
    public static final int MAX_WAITERS = 32;

    /** The {@code limit} that places no bound on how many messages a read delivers. */
    public static final int UNLIMITED = 0;

    /** Identifier of the workstream this mailbox belongs to. */
    private final String workstreamId;

    /** Backing NDJSON file, or {@code null} when this mailbox is memory-only. */
    private final File file;

    /** The retained messages, oldest first. Guarded by {@code this}. */
    private final List<Message> messages;

    /** The {@code seq} the next appended message will receive. Guarded by {@code this}. */
    private long nextSeq;

    /** Readers currently blocked in {@link #read}. Guarded by {@code this}. */
    private int waiters;

    /**
     * Constructs a mailbox, loading any persisted messages that are still
     * within the retention window.
     *
     * @param workstreamId identifier of the owning workstream
     * @param file         backing NDJSON file, or {@code null} for a
     *                     memory-only mailbox
     */
    public WorkstreamMailbox(String workstreamId, File file) {
        if (workstreamId == null || workstreamId.isEmpty()) {
            throw new IllegalArgumentException("workstreamId must not be null or empty");
        }

        this.workstreamId = workstreamId;
        this.file = file;
        this.messages = new ArrayList<>();
        this.nextSeq = 1;

        load();
    }

    /**
     * Returns the identifier of the workstream this mailbox belongs to.
     *
     * @return the workstream identifier; never {@code null}
     */
    public String getWorkstreamId() { return workstreamId; }

    /**
     * Returns the highest {@code seq} assigned so far, which is also the
     * cursor a reader names to receive only messages sent from now on.
     *
     * @return the highest assigned {@code seq}, or {@code 0} when empty
     */
    public synchronized long head() { return nextSeq - 1; }

    /**
     * Returns the number of retained messages.
     *
     * @return the retained message count
     */
    public synchronized int size() { return messages.size(); }

    /**
     * Appends a message and wakes every reader waiting for one.
     *
     * @param text     the message body; must not be {@code null} or empty
     * @param sender   identity of the sender, used by readers to skip their own
     *                 messages; {@code null} becomes {@code "unknown"}
     * @param jobId    job the message was sent from, or {@code null}
     * @param activity enforcement phase the message belongs to, or {@code null}
     * @return the appended message, carrying its assigned {@code seq}
     */
    public synchronized Message append(String text, String sender, String jobId, String activity) {
        return append(text, sender, jobId, activity, null);
    }

    /**
     * Appends a message that carries an identity, and wakes every reader
     * waiting for one. The identity is what {@link #recent(String)} matches a
     * retry against; this method does not itself refuse a repeat, so the
     * caller decides whether a match is a duplicate.
     *
     * @param text      the message body; must not be {@code null} or empty
     * @param sender    identity of the sender; {@code null} becomes {@code "unknown"}
     * @param jobId     job the message was sent from, or {@code null}
     * @param activity  enforcement phase the message belongs to, or {@code null}
     * @param messageId caller-supplied identity of the message, or {@code null}
     * @return the appended message, carrying its assigned {@code seq}
     */
    public synchronized Message append(String text, String sender, String jobId,
                                       String activity, String messageId) {
        return append(text, sender, jobId, activity, messageId, null);
    }

    /**
     * Appends a message that carries an identity and a {@link Provenance}, and
     * wakes every reader waiting for one.
     *
     * @param text       the message body; must not be {@code null} or empty
     * @param sender     identity of the sender; {@code null} becomes {@code "unknown"}
     * @param jobId      job the message was sent from, or {@code null}
     * @param activity   enforcement phase the message belongs to, or {@code null}
     * @param messageId  caller-supplied identity of the message, or {@code null}
     * @param provenance the channel the message was posted to and the
     *                   workstream that posted it, or {@code null} for a
     *                   message posted directly to this mailbox
     * @return the appended message, carrying its assigned {@code seq}
     */
    public synchronized Message append(String text, String sender, String jobId,
                                       String activity, String messageId, Provenance provenance) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("text must not be null or empty");
        }

        Message message = new Message(nextSeq++, System.currentTimeMillis(),
                sender == null || sender.isEmpty() ? "unknown" : sender,
                jobId, activity, text, messageId, provenance);
        messages.add(message);

        if (pruneExpired()) {
            rewrite();
        } else {
            persist(message);
        }

        notifyAll();
        return message;
    }

    /**
     * Reads the messages that follow {@code since}, blocking for up to
     * {@code waitSeconds} when there are none.
     *
     * <p>A negative {@code since} means "from here on": it resolves to the
     * current {@link #head()} before waiting, so a reader joining a long
     * conversation is not handed its whole history.</p>
     *
     * <p>{@code excludeSender} is how a participant avoids hearing its own
     * echo. Excluded messages still advance {@link Delivery#nextSince()}, so a
     * reader that only ever talks to itself does not rescan them forever.</p>
     *
     * @param since         the highest {@code seq} already seen, or negative to
     *                      start from the current head
     * @param excludeSender sender whose messages to skip, or {@code null} to
     *                      receive every message
     * @param waitSeconds   how long to block when nothing new is available;
     *                      clamped to {@link #MAX_WAIT_SECONDS}
     * @return the delivery, possibly empty when the wait elapsed
     */
    public synchronized Delivery read(long since, String excludeSender, int waitSeconds) {
        return read(since, excludeSender, waitSeconds, UNLIMITED);
    }

    /**
     * Reads at most {@code limit} of the messages that follow {@code since},
     * blocking for up to {@code waitSeconds} when there are none.
     *
     * <p>This behaves as {@link #read(long, String, int)} does, except that
     * collection stops once {@code limit} messages have been found. The
     * delivery's {@link Delivery#nextSince()} is then the {@code seq} of the
     * last message delivered, so a reader that names it next receives the
     * rest; comparing it with {@link Delivery#head()} tells the reader whether
     * anything was held back.</p>
     *
     * @param since         the highest {@code seq} already seen, or negative to
     *                      start from the current head
     * @param excludeSender sender whose messages to skip, or {@code null} to
     *                      receive every message
     * @param waitSeconds   how long to block when nothing new is available;
     *                      clamped to {@link #MAX_WAIT_SECONDS}
     * @param limit         most messages to deliver, or {@link #UNLIMITED}
     *                      (any value below one) for no bound
     * @return the delivery, possibly empty when the wait elapsed
     */
    public synchronized Delivery read(long since, String excludeSender, int waitSeconds, int limit) {
        long cursor = since < 0 ? head() : since;
        long deadline = System.currentTimeMillis()
                + Math.min(Math.max(waitSeconds, 0), MAX_WAIT_SECONDS) * 1000L;

        while (true) {
            Delivery delivery = since(cursor, excludeSender, limit);
            if (!delivery.messages().isEmpty()) return delivery;

            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0 || waiters >= MAX_WAITERS) return delivery;

            waiters++;

            try {
                wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return delivery;
            } finally {
                waiters--;
            }
        }
    }

    /**
     * Returns the most recent {@code limit} retained messages, without waiting.
     *
     * <p>The head and the messages are taken under one lock, so a message
     * appended while the tail is being read cannot leave the delivery showing
     * an older window than the head it reports. The delivery's
     * {@link Delivery#nextSince()} is the head, so a reader that names it next
     * hears only what is sent afterwards.</p>
     *
     * <p>A reader that wants to know whether older messages are still
     * retained asks for one more than it will show: it holds older messages
     * back exactly when the extra one is delivered. Retention pruning and
     * gaps in {@code seq} cannot mislead that test, since it counts messages
     * actually held rather than inferring them from the head.</p>
     *
     * @param excludeSender sender whose messages to skip, or {@code null} to
     *                      receive every message
     * @param limit         most messages to deliver, or {@link #UNLIMITED}
     *                      (any value below one) for every retained message
     * @return the delivery, oldest first; empty when nothing is retained
     */
    public synchronized Delivery tail(String excludeSender, int limit) {
        List<Message> found = new ArrayList<>();

        for (int i = messages.size() - 1; i >= 0; i--) {
            if (limit > 0 && found.size() >= limit) break;

            Message message = messages.get(i);
            if (excludeSender != null && excludeSender.equals(message.sender())) continue;

            found.add(message);
        }

        Collections.reverse(found);
        return new Delivery(Collections.unmodifiableList(found), head(), head());
    }

    /**
     * Atomically checks {@code messageId} against recent duplicates and
     * appends only when none is found, under a single lock acquisition.
     *
     * <p>{@link #recent} and {@link #append} are each independently
     * synchronized, but calling them as two separate steps leaves a window in
     * which two concurrent retries of the same {@code messageId} can both
     * observe no earlier match and both append — this method closes that
     * window by performing the check and the append as one critical
     * section.</p>
     *
     * @param text      the message body; must not be {@code null} or empty
     * @param sender    identity of the sender; {@code null} becomes {@code "unknown"}
     * @param jobId     job the message was sent from, or {@code null}
     * @param activity  enforcement phase the message belongs to, or {@code null}
     * @param messageId caller-supplied identity of the message, or {@code null}
     *                  to always append as new
     * @return the outcome: the resulting message and whether it was newly
     *         appended by this call
     */
    public synchronized Dedupe appendIfNew(String text, String sender, String jobId,
                                           String activity, String messageId) {
        return appendIfNew(text, sender, jobId, activity, messageId, null);
    }

    /**
     * Atomically checks {@code messageId} against recent duplicates and
     * appends a message with the given {@link Provenance} only when none is
     * found.
     *
     * @param text       the message body; must not be {@code null} or empty
     * @param sender     identity of the sender
     * @param jobId      job the message was sent from, or {@code null}
     * @param activity   enforcement phase, or {@code null}
     * @param messageId  caller-supplied identity, or {@code null} to always append
     * @param provenance channel and origin workstream, or {@code null}
     * @return the outcome: the resulting message and whether it was newly
     *         appended by this call
     */
    public synchronized Dedupe appendIfNew(String text, String sender, String jobId,
                                           String activity, String messageId,
                                           Provenance provenance) {
        Message existing = recent(messageId);
        if (existing != null) return new Dedupe(existing, false);
        return new Dedupe(append(text, sender, jobId, activity, messageId, provenance), true);
    }

    /**
     * Finds the message a retry would repeat: the most recent one carrying
     * {@code messageId}, provided it was appended within
     * {@link #DEDUPE_WINDOW_MILLIS}.
     *
     * @param messageId the identity to look for; {@code null} or empty
     *                  matches nothing, since an unnamed message is never a
     *                  retry
     * @return the recent message with that identity, or {@code null}
     */
    public synchronized Message recent(String messageId) {
        if (messageId == null || messageId.isEmpty()) return null;

        long oldest = System.currentTimeMillis() - DEDUPE_WINDOW_MILLIS;

        for (int i = messages.size() - 1; i >= 0; i--) {
            Message message = messages.get(i);
            if (message.createdAtMillis() < oldest) return null;
            if (messageId.equals(message.messageId())) return message;
        }

        return null;
    }

    /**
     * Collects up to {@code limit} of the retained messages that follow
     * {@code cursor} without waiting.
     *
     * @param cursor        the highest {@code seq} already seen
     * @param excludeSender sender whose messages to skip, or {@code null}
     * @param limit         most messages to collect, or {@link #UNLIMITED}
     * @return the delivery; empty when nothing follows {@code cursor}
     */
    private synchronized Delivery since(long cursor, String excludeSender, int limit) {
        List<Message> found = new ArrayList<>();
        long next = cursor;

        for (Message message : messages) {
            if (limit > 0 && found.size() >= limit) break;
            if (message.seq() <= cursor) continue;

            next = message.seq();
            if (excludeSender != null && excludeSender.equals(message.sender())) continue;

            found.add(message);
        }

        return new Delivery(Collections.unmodifiableList(found), head(), Math.max(next, cursor));
    }

    /**
     * Drops messages that have outlived {@link #RETENTION_MILLIS}.
     *
     * @return {@code true} when at least one message was dropped
     */
    private synchronized boolean pruneExpired() {
        long oldest = System.currentTimeMillis() - RETENTION_MILLIS;
        return messages.removeIf(message -> message.createdAtMillis() < oldest);
    }

    /** Loads persisted messages, discarding any that have expired or cannot be parsed. */
    private synchronized void load() {
        if (file == null || !file.isFile()) return;

        List<String> lines;

        try {
            lines = Files.readAllLines(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            warn("Unable to read mailbox for " + workstreamId + ": " + e.getMessage());
            return;
        }

        for (String line : lines) {
            Message message = Message.fromJson(line);
            if (message == null) continue;

            messages.add(message);
            nextSeq = Math.max(nextSeq, message.seq() + 1);
        }

        if (pruneExpired()) {
            rewrite();
        }
    }

    /**
     * Appends one message to the backing file.
     *
     * @param message the message to write
     */
    private void persist(Message message) {
        if (file == null) return;

        try {
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();

            try (BufferedWriter writer = Files.newBufferedWriter(file.toPath(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                writer.write(message.toJson());
                writer.newLine();
            }
        } catch (IOException e) {
            warn("Unable to persist mailbox message for " + workstreamId + ": " + e.getMessage());
        }
    }

    /** Rewrites the backing file from the retained messages, compacting away expired ones. */
    private synchronized void rewrite() {
        if (file == null) return;

        try {
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();

            try (BufferedWriter writer = Files.newBufferedWriter(file.toPath(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
                for (Message message : messages) {
                    writer.write(message.toJson());
                    writer.newLine();
                }
            }
        } catch (IOException e) {
            warn("Unable to compact mailbox for " + workstreamId + ": " + e.getMessage());
        }
    }

    /**
     * What a {@link WorkstreamMailbox#read} returned: the messages the reader
     * had not seen, and the cursor to name on its next read.
     *
     * <p>{@code nextSince} advances past messages that were filtered out as
     * well as those delivered, so it is not simply the {@code seq} of the last
     * entry in {@code messages}.</p>
     *
     * <p>{@code head} is the mailbox's {@link WorkstreamMailbox#head()} when
     * the read was answered. It differs from {@code nextSince} when a limited
     * read held messages back, or when the reader named a cursor beyond the
     * head, which {@code nextSince} echoes.</p>
     *
     * @param messages  the delivered messages, oldest first
     * @param head      the highest {@code seq} assigned when the read was answered
     * @param nextSince the cursor for the reader's next read
     */
    public record Delivery(List<Message> messages, long head, long nextSince) {

        /**
         * Renders this delivery as the body of a mailbox read response.
         *
         * @return a JSON object with {@code ok}, {@code messages}, {@code head}
         *         and {@code nextSince}
         */
        public String toJson() {
            StringBuilder out = new StringBuilder("{\"ok\":true,\"messages\":[");

            for (int i = 0; i < messages.size(); i++) {
                if (i > 0) out.append(',');
                out.append(messages.get(i).toJson());
            }

            return out.append("],\"head\":").append(head)
                    .append(",\"nextSince\":").append(nextSince).append('}').toString();
        }
    }

    /**
     * The outcome of {@link WorkstreamMailbox#appendIfNew}.
     *
     * @param message  the resulting message — either the message newly
     *                 appended by this call, or the earlier one it repeats
     * @param appended whether {@code message} was newly appended by this call
     */
    public record Dedupe(Message message, boolean appended) {
    }

    /**
     * Where a message delivered through a FlowTree memory channel came from.
     *
     * <p>A message posted to a channel is appended to the channel's own
     * mailbox and copied into the mailbox of every subscribing workstream;
     * both carry the channel name and the workstream that posted it, so a
     * reader can tell a channel message from one addressed to its own
     * workstream, and the poster's own copy can be recognised.</p>
     *
     * @param channel            the channel the message was posted to
     * @param originWorkstreamId the workstream that posted it, or {@code null}
     */
    public record Provenance(String channel, String originWorkstreamId) {
    }

    /**
     * One message on a workstream's log.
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
    public record Message(long seq, long createdAtMillis, String sender,
                          String jobId, String activity, String text, String messageId,
                          Provenance provenance) {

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
        public Message(long seq, long createdAtMillis, String sender,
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
        public Message(long seq, long createdAtMillis, String sender,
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
         * {@code "unknown"}, the same default {@link #append} applies, so that
         * a message's identity does not depend on whether it was read back
         * from disk or is still the one that was appended.</p>
         *
         * @param json the stored JSON object
         * @return the message, or {@code null} when {@code json} is not a
         *         usable message
         */
        public static Message fromJson(String json) {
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
            Provenance provenance = channel == null || channel.isEmpty() ? null
                    : new Provenance(channel, JsonFieldExtractor.extractString(json, "originWorkstreamId"));
            return new Message(seq, createdAtMillis,
                    sender == null || sender.isEmpty() ? "unknown" : sender,
                    JsonFieldExtractor.extractString(json, "jobId"),
                    JsonFieldExtractor.extractString(json, "activity"),
                    text,
                    JsonFieldExtractor.extractString(json, "messageId"),
                    provenance);
        }
    }
}
