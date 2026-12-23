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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.flowtree.JsonFieldExtractor;
import io.flowtree.git.RepositoryUrl;
import org.almostrealism.io.ConsoleFeatures;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * The controller's permanent record of every workstream registration: the
 * justification each caller gave, who gave it, when, for which branch and
 * repository, what the registration gate decided, and what the owner later
 * judged of it.
 *
 * <p>The record is append-only. It exposes {@link #append(Entry)} and read
 * methods and nothing else: there is no method that edits or removes an entry,
 * and the controller serves no endpoint that would. When it is rooted in a file
 * ({@link #RegistrationLedger(File)}) every entry is written as one JSON line
 * and synced before {@link #append} returns, so an entry survives a restart;
 * the file lives in the controller's data directory, which no agent session can
 * reach.</p>
 *
 * <p>The owner's judgement of a past registration is itself an appended
 * {@link Kind#VERDICT} entry, so the historical violation rate the registration
 * gate quotes back to callers ({@link #violationCount()},
 * {@link #registrationCount()}) is computed from the same record and stays
 * current as the owner reviews it.</p>
 *
 * @author Michael Murray
 */
public final class RegistrationLedger implements ConsoleFeatures {

    /** Name of the ledger file within the controller's data directory. */
    public static final String FILE_NAME = "workstream-registrations.jsonl";

    /** Caller recorded for a registration that did not come through the token boundary. */
    public static final String UNATTRIBUTED = "unattributed";

    /** Verdict value marking a registration the owner judged a split of existing work. */
    public static final String VIOLATION = "violation";

    /** Verdict value marking a registration the owner judged legitimate. */
    public static final String LEGITIMATE = "legitimate";

    /** What an entry records. */
    public enum Kind {
        /** A first registration call: refused pending confirmation, with a token issued. */
        ATTEMPT,
        /** A second call carrying a valid token and a statement of the workstreams checked. */
        CONFIRMED,
        /** A registration call the gate refused. */
        REFUSED,
        /** A workstream created by a registration. */
        CREATED,
        /** A registration call answered with a workstream that already existed. */
        EXISTING,
        /** A gated call cleared to dispatch a workflow that registers the workstream itself. */
        CLEARED,
        /** An owner's one-time approval of a registration the duplicate check would refuse. */
        OVERRIDE,
        /** An owner's judgement of a past registration. */
        VERDICT;

        /**
         * Returns the wire name of this kind.
         *
         * @return the lower-case name
         */
        public String wireName() { return name().toLowerCase(Locale.ROOT); }

        /**
         * Parses a wire name.
         *
         * @param name the lower-case name
         * @return the kind
         * @throws IllegalArgumentException when the name is unknown
         */
        public static Kind of(String name) { return valueOf(name.toUpperCase(Locale.ROOT)); }
    }

    /** The file entries are appended to, or {@code null} for a memory-only ledger. */
    private final File file;

    /** Every entry, oldest first. */
    private final List<Entry> entries = new ArrayList<>();

    /** Creates a memory-only ledger, used until the controller's data directory is known. */
    public RegistrationLedger() {
        this.file = null;
    }

    /**
     * Creates a ledger rooted in {@code file}, loading the entries already in it.
     * A line that cannot be parsed is reported and skipped rather than ending the
     * load, so one damaged line does not hide the rest of the record.
     *
     * @param file the ledger file; created on the first append when absent
     */
    public RegistrationLedger(File file) {
        this.file = file;
        if (file == null || !file.isFile()) return;
        try {
            for (String line : Files.readAllLines(file.toPath(), StandardCharsets.UTF_8)) {
                if (line.isBlank()) continue;
                try {
                    entries.add(Entry.fromJson(JsonFieldExtractor.MAPPER.readTree(line)));
                } catch (IOException | IllegalArgumentException e) {
                    warn("Skipping unreadable registration ledger line: " + e.getMessage());
                }
            }
        } catch (IOException e) {
            warn("Could not read registration ledger " + file + ": " + e.getMessage());
        }
    }

    /**
     * Appends an entry, writing it to the ledger file first when there is one.
     *
     * @param entry the entry to record
     * @return the entry
     * @throws IllegalStateException when the entry could not be written; a
     *         registration that cannot be recorded must not proceed
     */
    public synchronized Entry append(Entry entry) {
        if (file != null) {
            try {
                File parent = file.getParentFile();
                if (parent != null) Files.createDirectories(parent.toPath());
                try (FileOutputStream out = new FileOutputStream(file, true)) {
                    out.write((entry.toJson().toString() + "\n").getBytes(StandardCharsets.UTF_8));
                    out.getFD().sync();
                }
            } catch (IOException e) {
                throw new IllegalStateException("Could not record the registration in " + file, e);
            }
        }
        entries.add(entry);
        return entry;
    }

    /**
     * Returns every entry, oldest first.
     *
     * @return an unmodifiable copy
     */
    public synchronized List<Entry> entries() {
        return Collections.unmodifiableList(new ArrayList<>(entries));
    }

    /**
     * Returns the entries of one kind, oldest first.
     *
     * @param kind the kind
     * @return the matching entries
     */
    public synchronized List<Entry> entries(Kind kind) {
        List<Entry> matching = new ArrayList<>();
        for (Entry e : entries) {
            if (e.kind() == kind) matching.add(e);
        }
        return matching;
    }

    /**
     * Returns the number of workstreams registered through the token boundary:
     * {@link Kind#CREATED} entries whose caller is attributed.
     *
     * @return the count of attributed registrations
     */
    public synchronized int registrationCount() {
        int count = 0;
        for (Entry e : entries) {
            if (e.kind() == Kind.CREATED && !UNATTRIBUTED.equals(e.caller())) count++;
        }
        return count;
    }

    /**
     * Returns the latest owner verdict for each judged workstream.
     *
     * @return workstream id to verdict, in the order first judged
     */
    public synchronized Map<String, String> verdicts() {
        Map<String, String> latest = new LinkedHashMap<>();
        for (Entry e : entries) {
            if (e.kind() == Kind.VERDICT && e.workstreamId() != null) {
                latest.put(e.workstreamId(), e.verdict());
            }
        }
        return latest;
    }

    /**
     * Returns the number of workstreams whose latest owner verdict is
     * {@link #VIOLATION}.
     *
     * @return the violation count
     */
    public int violationCount() {
        int count = 0;
        for (String verdict : verdicts().values()) {
            if (VIOLATION.equals(verdict)) count++;
        }
        return count;
    }

    /**
     * Returns the {@link Kind#ATTEMPT} entry that issued {@code token},
     * provided no {@link Kind#CONFIRMED} or {@link Kind#CLEARED} entry has
     * consumed it. Entries hold only the token's hash, so the lookup hashes it.
     *
     * @param token the confirmation token
     * @return the attempt, or {@code null} when none is pending
     */
    public synchronized Entry pendingAttempt(String token) {
        String tokenHash = hash(token);
        if (tokenHash == null) return null;
        Entry attempt = null;
        for (Entry e : entries) {
            if (!tokenHash.equals(e.tokenHash())) continue;
            if (e.kind() == Kind.ATTEMPT) attempt = e;
            if (e.kind() == Kind.CONFIRMED || e.kind() == Kind.CLEARED) return null;
        }
        return attempt;
    }

    /**
     * Consumes the confirmation token {@code token}: when an
     * {@link Kind#ATTEMPT} issued it and nothing has consumed it yet, appends
     * {@code consumption} carrying the token's hash, in one step with the
     * check, so two concurrent calls presenting one token cannot both succeed.
     *
     * @param token       the confirmation token presented
     * @param consumption the {@link Kind#CONFIRMED} or {@link Kind#CLEARED} entry to record
     * @return the recorded entry, or {@code null} when the token was not pending
     * @throws IllegalArgumentException when {@code consumption} is not a consuming kind
     * @throws IllegalStateException    when the entry could not be written
     */
    public synchronized Entry consume(String token, Entry consumption) {
        if (consumption.kind() != Kind.CONFIRMED && consumption.kind() != Kind.CLEARED) {
            throw new IllegalArgumentException("A token is consumed only by a confirmed or cleared entry");
        }
        if (pendingAttempt(token) == null) return null;
        return append(consumption.withToken(token));
    }

    /**
     * Returns the owner override for {@code (repoUrl, branch)} that no
     * registration has used yet, or {@code null}. The repository is matched as
     * every other repository lookup in the controller matches it, by
     * {@link RepositoryUrl#isSameRepository}, so an override recorded with the
     * HTTPS form of a repository applies to a registration sending its SSH
     * form. An override is used by the
     * {@link Kind#CREATED} or {@link Kind#CLEARED} entry that names its id in
     * {@link Entry#override()}.
     *
     * @param repoUrl the repository
     * @param branch  the branch
     * @return the unused override, or {@code null}
     */
    public synchronized Entry unusedOverride(String repoUrl, String branch) {
        Entry found = null;
        for (Entry e : entries) {
            if (e.kind() == Kind.OVERRIDE && sameRepository(repoUrl, e.repoUrl()) && same(branch, e.branch())) {
                found = e;
            }
            if (found != null && found.id().equals(e.override())) found = null;
        }
        return found;
    }

    /**
     * Returns the entry that recorded the creation of {@code workstreamId}.
     *
     * @param workstreamId the workstream
     * @return the matching {@link Kind#CREATED} entry, or {@code null}
     */
    public synchronized Entry creationOf(String workstreamId) {
        for (Entry e : entries) {
            if (e.kind() == Kind.CREATED && workstreamId.equals(e.workstreamId())) return e;
        }
        return null;
    }

    /**
     * Returns the SHA-256 of a confirmation token, as recorded in place of the
     * token itself so the readable ledger never holds a usable token.
     *
     * @param token the token
     * @return the lower-case hex digest, or {@code null} for a {@code null} token
     */
    private static String hash(String token) {
        if (token == null) return null;
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Compares two optional repository URLs as the same repository: both
     * absent (null or empty) match, otherwise they match when
     * {@link RepositoryUrl#isSameRepository} says so, so an SSH and an HTTPS
     * form of one repository are equal.
     */
    private static boolean sameRepository(String a, String b) {
        if ((a == null || a.isEmpty()) && (b == null || b.isEmpty())) return true;
        return new RepositoryUrl(a).isSameRepository(new RepositoryUrl(b));
    }

    /**
     * Compares two optional strings for equality, treating {@code null} and empty alike.
     */
    private static boolean same(String a, String b) {
        String left = a == null ? "" : a;
        String right = b == null ? "" : b;
        return left.equals(right);
    }

    /**
     * Writes the whole ledger as a JSON array.
     *
     * @return the entries as JSON, oldest first
     */
    public synchronized ArrayNode toJson() {
        ArrayNode array = JsonFieldExtractor.MAPPER.createArrayNode();
        for (Entry e : entries) array.add(e.toJson());
        return array;
    }

    /**
     * One immutable record in the ledger. Built with {@link #of(Kind)} and the
     * fluent {@code with} methods, which each return a copy.
     *
     * @param id            unique id of the entry
     * @param time          when it was recorded
     * @param kind          what it records
     * @param caller        who made the call: the verified token identity ar-manager
     *                      attached, or {@link #UNATTRIBUTED}
     * @param workspaceId   the workspace the registration targeted, or {@code null}
     * @param repoUrl       the repository, or {@code null}
     * @param branch        the branch, or {@code null}
     * @param justification the caller's justification, verbatim, or {@code null}
     * @param statement     the second-call statement of the workstreams checked, or {@code null}
     * @param workstreamId  the workstream created, matched or judged, or {@code null}
     * @param refusal       the refusal code, or {@code null}
     * @param overlaps      ids of the existing workstreams the gate found overlapping
     * @param tokenHash     hash of the confirmation token issued or presented, or {@code null}
     * @param verdict       the owner's verdict, or {@code null}
     * @param override      id of the owner override this registration used, or {@code null}
     * @param note          free text: the owner's reason, or the refusal message
     */
    public record Entry(String id, Instant time, Kind kind, String caller, String workspaceId,
                        String repoUrl, String branch, String justification, String statement,
                        String workstreamId, String refusal, List<String> overlaps, String tokenHash,
                        String verdict, String override, String note) {

        /**
         * Normalizes the overlap list to an unmodifiable copy.
         */
        public Entry {
            overlaps = overlaps == null ? List.of() : List.copyOf(overlaps);
        }

        /**
         * Starts a new entry of the given kind, stamped with a fresh id and the current time.
         *
         * @param kind the kind
         * @return the entry
         */
        public static Entry of(Kind kind) {
            return new Entry(UUID.randomUUID().toString(), Instant.now(), kind, UNATTRIBUTED,
                    null, null, null, null, null, null, null, List.of(), null, null, null, null);
        }

        /**
         * Returns whether {@code otherCaller} is the caller this entry was
         * recorded for, comparing only the verified token label. ar-manager
         * appends the client-sent MCP session id after a {@code #}; that part
         * is not authenticated, so no check may key on it.
         *
         * @param otherCaller the caller identity to compare, or {@code null}
         * @return {@code true} when both carry the same verified label
         */
        public boolean sameCaller(String otherCaller) {
            return caller != null && otherCaller != null && verifiedLabel(caller).equals(verifiedLabel(otherCaller));
        }

        /** Returns {@code identity} without its unauthenticated {@code #<session>} suffix. */
        private static String verifiedLabel(String identity) {
            int hash = identity.indexOf('#');
            return hash < 0 ? identity : identity.substring(0, hash);
        }

        /** Returns a copy recorded at {@code value}. */
        public Entry withTime(Instant value) {
            return new Entry(id, value, kind, caller, workspaceId, repoUrl, branch, justification,
                    statement, workstreamId, refusal, overlaps, tokenHash, verdict, override, note);
        }

        /** Returns a copy attributed to {@code value}; a blank caller is {@link #UNATTRIBUTED}. */
        public Entry withCaller(String value) {
            String c = value == null || value.isBlank() ? UNATTRIBUTED : value;
            return new Entry(id, time, kind, c, workspaceId, repoUrl, branch, justification,
                    statement, workstreamId, refusal, overlaps, tokenHash, verdict, override, note);
        }

        /** Returns a copy naming the target workspace, repository and branch. */
        public Entry withTarget(String workspace, String repo, String branchName) {
            return new Entry(id, time, kind, caller, workspace, repo, branchName, justification,
                    statement, workstreamId, refusal, overlaps, tokenHash, verdict, override, note);
        }

        /** Returns a copy carrying the justification and the second-call statement. */
        public Entry withText(String justificationText, String statementText) {
            return new Entry(id, time, kind, caller, workspaceId, repoUrl, branch, justificationText,
                    statementText, workstreamId, refusal, overlaps, tokenHash, verdict, override, note);
        }

        /** Returns a copy naming the workstream created, matched or judged. */
        public Entry withWorkstream(String value) {
            return new Entry(id, time, kind, caller, workspaceId, repoUrl, branch, justification,
                    statement, value, refusal, overlaps, tokenHash, verdict, override, note);
        }

        /** Returns a copy carrying a refusal code and its message. */
        public Entry withRefusal(String code, String message) {
            return new Entry(id, time, kind, caller, workspaceId, repoUrl, branch, justification,
                    statement, workstreamId, code, overlaps, tokenHash, verdict, override, message);
        }

        /** Returns a copy listing the overlapping workstreams. */
        public Entry withOverlaps(List<String> value) {
            return new Entry(id, time, kind, caller, workspaceId, repoUrl, branch, justification,
                    statement, workstreamId, refusal, value, tokenHash, verdict, override, note);
        }

        /**
         * Returns a copy carrying the hash of {@code token}; the token itself is
         * never recorded.
         *
         * @param token the confirmation token issued or presented, or {@code null}
         * @return the entry
         */
        public Entry withToken(String token) {
            return withTokenHash(hash(token));
        }

        /** Returns a copy carrying the hash of a confirmation token, as another entry recorded it. */
        public Entry withTokenHash(String value) {
            return new Entry(id, time, kind, caller, workspaceId, repoUrl, branch, justification,
                    statement, workstreamId, refusal, overlaps, value, verdict, override, note);
        }

        /** Returns a copy carrying an owner verdict and its note. */
        public Entry withVerdict(String value, String noteText) {
            return new Entry(id, time, kind, caller, workspaceId, repoUrl, branch, justification,
                    statement, workstreamId, refusal, overlaps, tokenHash, value, override, noteText);
        }

        /** Returns a copy naming the owner override it used. */
        public Entry withOverride(String overrideId) {
            return new Entry(id, time, kind, caller, workspaceId, repoUrl, branch, justification,
                    statement, workstreamId, refusal, overlaps, tokenHash, verdict, overrideId, note);
        }

        /** Returns a copy carrying a note. */
        public Entry withNote(String value) {
            return new Entry(id, time, kind, caller, workspaceId, repoUrl, branch, justification,
                    statement, workstreamId, refusal, overlaps, tokenHash, verdict, override, value);
        }

        /**
         * Writes this entry as a JSON object, omitting absent fields.
         *
         * @return the JSON object
         */
        public ObjectNode toJson() {
            ObjectNode node = JsonFieldExtractor.MAPPER.createObjectNode();
            node.put("id", id);
            node.put("time", time.toString());
            node.put("kind", kind.wireName());
            node.put("caller", caller);
            putIfPresent(node, "workspaceId", workspaceId);
            putIfPresent(node, "repoUrl", repoUrl);
            putIfPresent(node, "branch", branch);
            putIfPresent(node, "justification", justification);
            putIfPresent(node, "statement", statement);
            putIfPresent(node, "workstreamId", workstreamId);
            putIfPresent(node, "refusal", refusal);
            if (!overlaps.isEmpty()) {
                ArrayNode array = node.putArray("overlaps");
                overlaps.forEach(array::add);
            }
            putIfPresent(node, "tokenHash", tokenHash);
            putIfPresent(node, "verdict", verdict);
            putIfPresent(node, "override", override);
            putIfPresent(node, "note", note);
            return node;
        }

        /**
         * Reads an entry written by {@link #toJson()}.
         *
         * @param node the JSON object
         * @return the entry
         * @throws IllegalArgumentException when the id, time or kind is missing or invalid
         */
        public static Entry fromJson(JsonNode node) {
            String id = text(node, "id");
            String time = text(node, "time");
            String kind = text(node, "kind");
            if (id == null || time == null || kind == null) {
                throw new IllegalArgumentException("entry lacks id, time or kind");
            }
            List<String> overlaps = new ArrayList<>();
            node.path("overlaps").forEach(n -> overlaps.add(n.asText()));
            return new Entry(id, Instant.parse(time), Kind.of(kind), text(node, "caller"),
                    text(node, "workspaceId"), text(node, "repoUrl"), text(node, "branch"),
                    text(node, "justification"), text(node, "statement"), text(node, "workstreamId"),
                    text(node, "refusal"), overlaps, text(node, "tokenHash"), text(node, "verdict"),
                    text(node, "override"), text(node, "note"));
        }

        /** Puts {@code value} under {@code field} when it is non-null. */
        private static void putIfPresent(ObjectNode node, String field, String value) {
            if (value != null) node.put(field, value);
        }

        /** Reads a text field, or {@code null} when absent. */
        private static String text(JsonNode node, String field) {
            JsonNode value = node.get(field);
            return value == null || value.isNull() ? null : value.asText();
        }
    }
}
