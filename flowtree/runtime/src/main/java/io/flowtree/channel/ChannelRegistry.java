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

import io.flowtree.controller.ControllerDatabase;
import io.flowtree.JsonFieldExtractor;

import java.io.IOException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * The registry of FlowTree memory channels, kept in an HSQLDB file database in
 * the controller's data directory.
 *
 * <p>A channel is identified by (workspace id, {@link ChannelName}). Agents
 * create channels at run time, implicitly, on the first write naming an
 * unknown, well-formed name ({@link #use}); that is why the registry lives
 * here rather than in {@code workstreams.yaml}, which is operator
 * configuration. An archived channel stays readable and refuses new writes.
 * At most {@link #MAX_LIVE_CHANNELS_PER_WORKSPACE} live channels may exist in
 * one workspace; reaching the cap is an error that names it.</p>
 */
public class ChannelRegistry extends ControllerDatabase {

    /** Database file name within the controller data directory. */
    public static final String DATABASE_NAME = "channels";

    /** Most live (non-archived) channels one workspace may hold. */
    public static final int MAX_LIVE_CHANNELS_PER_WORKSPACE = 200;

    /** Table definition. */
    private static final String CREATE_TABLE =
            "CREATE CACHED TABLE IF NOT EXISTS channels ("
                    + "workspace_id VARCHAR(255) NOT NULL, "
                    + "name VARCHAR(64) NOT NULL, "
                    + "description VARCHAR(4096), "
                    + "created_at TIMESTAMP NOT NULL, "
                    + "created_by_workstream VARCHAR(255), "
                    + "created_by_job VARCHAR(255), "
                    + "archived BOOLEAN DEFAULT FALSE NOT NULL, "
                    + "PRIMARY KEY (workspace_id, name))";

    /** Columns read by every select. */
    private static final String COLUMNS =
            "workspace_id, name, description, created_at, created_by_workstream, created_by_job, archived";

    /**
     * One channel record.
     *
     * @param workspaceId         the workspace the channel belongs to
     * @param name                the channel name
     * @param description         an optional description, or {@code null}
     * @param createdAt           when the channel was created
     * @param createdByWorkstream the workstream whose write created it, or {@code null}
     * @param createdByJob        the job whose write created it, or {@code null}
     * @param archived            whether the channel refuses new writes
     */
    public record Channel(String workspaceId, String name, String description, Instant createdAt,
                          String createdByWorkstream, String createdByJob, boolean archived) {

        /**
         * Serialises the record for the channel endpoints.
         *
         * @param subscriberCount the number of live workstreams subscribed to it
         * @return a JSON object
         */
        public String toJson(int subscriberCount) {
            return "{\"workspaceId\":" + quote(workspaceId)
                    + ",\"name\":" + quote(name)
                    + ",\"description\":" + quote(description)
                    + ",\"createdAt\":" + quote(createdAt == null ? null : createdAt.toString())
                    + ",\"createdByWorkstream\":" + quote(createdByWorkstream)
                    + ",\"createdByJob\":" + quote(createdByJob)
                    + ",\"archived\":" + archived
                    + ",\"subscriberCount\":" + subscriberCount + "}";
        }

        /** JSON string literal, or {@code null}. */
        private static String quote(String value) {
            return value == null ? "null" : "\"" + JsonFieldExtractor.escapeJson(value) + "\"";
        }
    }

    /**
     * The outcome of {@link #use}.
     *
     * @param channel the channel written to
     * @param created whether this call created it
     */
    public record Use(Channel channel, boolean created) { }

    /**
     * Creates a registry backed by the HSQLDB file at {@code dbPath}.
     *
     * @param dbPath path to the database file without extension
     */
    public ChannelRegistry(String dbPath) {
        super(dbPath);
    }

    @Override
    protected void prepare() throws SQLException {
        try (Statement stmt = connection().createStatement()) {
            stmt.execute("SET FILES WRITE DELAY FALSE");
            stmt.execute(CREATE_TABLE);
        }
    }

    /**
     * Records a write to a channel, creating the channel when it is unknown.
     *
     * @param workspaceId         the workspace
     * @param name                the channel name
     * @param createdByWorkstream the writing workstream, recorded on creation
     * @param createdByJob        the writing job, recorded on creation
     * @return the channel and whether this call created it
     * @throws IOException           when the database cannot be read or written
     * @throws IllegalStateException when creating it would exceed
     *                               {@link #MAX_LIVE_CHANNELS_PER_WORKSPACE}
     */
    public synchronized Use use(String workspaceId, ChannelName name,
                                String createdByWorkstream, String createdByJob) throws IOException {
        Channel existing = find(workspaceId, name);
        if (existing != null) return new Use(existing, false);
        requireWorkspace(workspaceId);
        if (liveCount(workspaceId) >= MAX_LIVE_CHANNELS_PER_WORKSPACE) {
            throw new IllegalStateException("Workspace '" + workspaceId + "' already has "
                    + MAX_LIVE_CHANNELS_PER_WORKSPACE + " live channels (the per-workspace cap); "
                    + "archive one before creating another");
        }
        Channel created = new Channel(workspaceId, name.value(), null, Instant.now(),
                blankToNull(createdByWorkstream), blankToNull(createdByJob), false);
        try (PreparedStatement ps = connection().prepareStatement(
                "INSERT INTO channels (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, created.workspaceId());
            ps.setString(2, created.name());
            ps.setString(3, null);
            ps.setTimestamp(4, Timestamp.from(created.createdAt()));
            ps.setString(5, created.createdByWorkstream());
            ps.setString(6, created.createdByJob());
            ps.setBoolean(7, false);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("Failed to create channel " + name + " in " + workspaceId, e);
        }
        return new Use(created, true);
    }

    /**
     * Looks up one channel.
     *
     * @param workspaceId the workspace
     * @param name        the channel name
     * @return the channel, or {@code null} when unknown
     * @throws IOException when the database cannot be read
     */
    public synchronized Channel find(String workspaceId, ChannelName name) throws IOException {
        requireOpen();
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT " + COLUMNS + " FROM channels WHERE workspace_id = ? AND name = ?")) {
            ps.setString(1, workspaceId);
            ps.setString(2, name.value());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? read(rs) : null;
            }
        } catch (SQLException e) {
            throw new IOException("Failed to read channel " + name + " of " + workspaceId, e);
        }
    }

    /**
     * Lists every channel of a workspace, archived ones included, by name.
     *
     * @param workspaceId the workspace
     * @return the channels; empty when there are none
     * @throws IOException when the database cannot be read
     */
    public synchronized List<Channel> list(String workspaceId) throws IOException {
        requireOpen();
        List<Channel> result = new ArrayList<>();
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT " + COLUMNS + " FROM channels WHERE workspace_id = ? ORDER BY name")) {
            ps.setString(1, workspaceId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(read(rs));
            }
        } catch (SQLException e) {
            throw new IOException("Failed to list channels of " + workspaceId, e);
        }
        return result;
    }

    /**
     * Lists the names of a workspace's archived channels, which ar-memory
     * refuses writes into.
     *
     * @param workspaceId the workspace
     * @return the archived channel names in name order; empty when there are none
     * @throws IOException when the database cannot be read
     */
    public synchronized List<String> archivedNames(String workspaceId) throws IOException {
        requireOpen();
        List<String> result = new ArrayList<>();
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT name FROM channels WHERE workspace_id = ? AND archived = TRUE ORDER BY name")) {
            ps.setString(1, workspaceId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) result.add(rs.getString(1));
            }
        } catch (SQLException e) {
            throw new IOException("Failed to list archived channels of " + workspaceId, e);
        }
        return result;
    }

    /**
     * Changes a channel's description or archived flag.
     *
     * @param workspaceId the workspace
     * @param name        the channel name
     * @param description the new description, or {@code null} to keep it
     * @param archived    the new archived flag, or {@code null} to keep it
     * @return the updated channel, or {@code null} when it is unknown
     * @throws IOException           when the database cannot be read or written
     * @throws IllegalStateException when unarchiving would exceed the per-workspace cap
     */
    public synchronized Channel update(String workspaceId, ChannelName name,
                                       String description, Boolean archived) throws IOException {
        Channel current = find(workspaceId, name);
        if (current == null) return null;
        boolean nextArchived = archived == null ? current.archived() : archived;
        if (current.archived() && !nextArchived
                && liveCount(workspaceId) >= MAX_LIVE_CHANNELS_PER_WORKSPACE) {
            throw new IllegalStateException("Workspace '" + workspaceId + "' already has "
                    + MAX_LIVE_CHANNELS_PER_WORKSPACE + " live channels (the per-workspace cap)");
        }
        String nextDescription = description == null ? current.description() : description;
        try (PreparedStatement ps = connection().prepareStatement(
                "UPDATE channels SET description = ?, archived = ? WHERE workspace_id = ? AND name = ?")) {
            ps.setString(1, nextDescription);
            ps.setBoolean(2, nextArchived);
            ps.setString(3, workspaceId);
            ps.setString(4, name.value());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("Failed to update channel " + name + " of " + workspaceId, e);
        }
        return new Channel(current.workspaceId(), current.name(), nextDescription, current.createdAt(),
                current.createdByWorkstream(), current.createdByJob(), nextArchived);
    }

    /**
     * Moves every channel of a renamed workspace to its new id. Called in the
     * same operation that rewrites {@code workspaceId} on workstream entries.
     *
     * @param oldId the workspace's previous id
     * @param newId its new id
     * @return the number of channels moved
     * @throws IOException when the database cannot be written
     */
    public synchronized int renameWorkspace(String oldId, String newId) throws IOException {
        requireOpen();
        try (PreparedStatement ps = connection().prepareStatement(
                "UPDATE channels SET workspace_id = ? WHERE workspace_id = ?")) {
            ps.setString(1, newId);
            ps.setString(2, oldId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IOException("Failed to move channels of " + oldId + " to " + newId, e);
        }
    }

    /** Number of live channels in a workspace. */
    private int liveCount(String workspaceId) throws IOException {
        try (PreparedStatement ps = connection().prepareStatement(
                "SELECT COUNT(*) FROM channels WHERE workspace_id = ? AND archived = FALSE")) {
            ps.setString(1, workspaceId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        } catch (SQLException e) {
            throw new IOException("Failed to count channels of " + workspaceId, e);
        }
    }

    /** Reads the current row. */
    private static Channel read(ResultSet rs) throws SQLException {
        Timestamp created = rs.getTimestamp(4);
        return new Channel(rs.getString(1), rs.getString(2), rs.getString(3),
                created == null ? null : created.toInstant(), rs.getString(5), rs.getString(6),
                rs.getBoolean(7));
    }

    /** Rejects a missing workspace id. */
    private static void requireWorkspace(String workspaceId) {
        if (workspaceId == null || workspaceId.isBlank()) {
            throw new IllegalArgumentException("A channel belongs to a workspace: workspaceId is required");
        }
    }

    /** Fails when the database is not open. */
    private void requireOpen() throws IOException {
        if (!isOpen()) throw new IOException("ChannelRegistry is not open: " + getDbPath());
    }

    /** Returns {@code null} for a blank value. */
    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
