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

import org.almostrealism.io.ConsoleFeatures;
import io.flowtree.jobs.JobCompletionEvent;
import io.flowtree.jobs.JobCompletionListener;
import io.flowtree.slack.NotifierRegistry;
import io.flowtree.workstream.WorkspaceEntry;
import io.flowtree.workstream.Workstream;
import io.flowtree.workstream.WorkstreamConfig;

import java.io.File;
import java.io.IOException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The controller's side of FlowTree memory: the ar-memory server it writes
 * to, the registry of memory channels it keeps, and the set of workspaces it
 * keeps ar-memory informed of.
 *
 * <p>ar-memory checks workspace-scoped tokens and channel reads against the
 * set of workspaces the controller pushes to it, so that set is pushed at
 * startup ({@link #pushWorkspaces()}) and again after every workspace change
 * ({@link #workspaceChanged(String, String)}). A push that fails is logged and
 * never fatal: ar-memory keeps the last set it received.</p>
 *
 * <p>It also owns job syndication: {@link #openChannels(File)} opens the
 * {@link SyndicationLedger} beside the channel registry and creates the
 * {@link SyndicationListener}, and {@link #onJobCompleted} hands every
 * completed job to it. Before a data directory is set no job is syndicated.</p>
 */
public class MemoryIntegration implements JobCompletionListener, ConsoleFeatures {

    /** The ar-memory server; unconfigured until {@link #setService} is called. */
    private MemoryService service = new MemoryService(null, null);

    /** The channel registry, or {@code null} until {@link #openChannels(File)}. */
    private ChannelRegistry channels;

    /** The controller's workstream configuration, the source of its workspaces; {@code null} until set. */
    private volatile WorkstreamConfig config;

    /** The controller's live workstreams and the workspaces they belong to. */
    private final NotifierRegistry workstreams;

    /** The syndication ledger, or {@code null} until {@link #openChannels(File)}. */
    private SyndicationLedger ledger;

    /** The syndication listener, or {@code null} until {@link #openChannels(File)}. */
    private volatile SyndicationListener syndication;

    /**
     * Creates the integration for a controller's live workstreams.
     *
     * @param workstreams the controller's live workstreams, which the
     *                    syndication target of a completed job is resolved from
     */
    public MemoryIntegration(NotifierRegistry workstreams) {
        this.workstreams = workstreams;
    }

    /** Returns the ar-memory server; never {@code null}, possibly unconfigured. */
    public MemoryService getService() { return service; }

    /**
     * Sets the ar-memory server.
     *
     * @param service the server, or {@code null} to leave memory unconfigured
     */
    public void setService(MemoryService service) {
        this.service = service == null ? new MemoryService(null, null) : service;
    }

    /** Returns the channel registry, or {@code null} when none is open. */
    public ChannelRegistry getChannels() { return channels; }

    /**
     * Opens the channel registry in the controller's data directory, closing
     * any registry opened earlier.
     *
     * @param dataDirectory the controller's data directory
     */
    public synchronized void openChannels(File dataDirectory) {
        if (channels != null) channels.close();
        channels = new ChannelRegistry(new File(dataDirectory, ChannelRegistry.DATABASE_NAME).getAbsolutePath());
        channels.initialize();
        if (syndication != null) syndication.close();
        if (ledger != null) ledger.close();
        ledger = new SyndicationLedger(new File(dataDirectory, SyndicationLedger.DATABASE_NAME).getAbsolutePath());
        ledger.initialize();
        syndication = SyndicationListener.fromEnvironment(this::syndicationTarget, ledger);
    }

    /**
     * Returns where a workstream's completed jobs are syndicated: its
     * syndication channels, and whether and how often its workspace allows it.
     *
     * @param workstreamId the workstream
     * @return the target, or {@code null} when the workstream is unknown
     */
    public SyndicationListener.Target syndicationTarget(String workstreamId) {
        Workstream workstream = workstreams.workstreamFor(workstreamId);
        if (workstream == null) return null;
        String workspaceId = workstreams.workspaceOf(workstream);
        WorkspaceEntry entry = null;
        for (WorkspaceEntry candidate : workspaces()) {
            if (candidate.getId() != null && candidate.getId().equals(workspaceId)) entry = candidate;
        }
        return new SyndicationListener.Target(workspaceId,
                workstream.getChannelSubscriptions().syndication(),
                entry != null && entry.isSyndicationEnabled(),
                entry == null ? 0 : entry.getSyndicationDailyLimit());
    }

    /** Hands a completed job to the syndication listener, once one is open. */
    @Override
    public void onJobCompleted(String workstreamId, JobCompletionEvent event) {
        SyndicationListener listener = syndication;
        if (listener != null) listener.onJobCompleted(workstreamId, event);
    }

    /**
     * Sets the workstream configuration whose workspaces the controller knows.
     *
     * @param config the configuration; {@code null} knows no workspace
     */
    public void setWorkspaces(WorkstreamConfig config) {
        this.config = config;
    }

    /** Returns every workspace the controller knows; empty before a configuration is set. */
    private List<WorkspaceEntry> workspaces() {
        WorkstreamConfig current = config;
        return current == null ? Collections.emptyList() : current.getWorkspaces();
    }

    /**
     * Pushes the set of known workspaces, with each workspace's archived
     * channels, to ar-memory. Called at startup, after every workspace change
     * and after every change to a channel's archived flag. Does nothing when
     * no server is configured; a failure is logged.
     *
     * @return {@code true} when the push succeeded
     */
    public synchronized boolean pushWorkspaces() {
        if (!service.isConfigured()) return false;
        List<WorkspaceEntry> known = workspaces();
        Map<String, List<String>> archived = new HashMap<>();
        if (channels != null && channels.isOpen()) {
            for (WorkspaceEntry ws : known) {
                if (ws.getId() == null || ws.getId().isEmpty()) continue;
                try {
                    archived.put(ws.getId(), channels.archivedNames(ws.getId()));
                } catch (IOException e) {
                    warn("Not pushing workspaces to ar-memory: archived channels of " + ws.getId()
                            + " could not be read: " + e.getMessage());
                    return false;
                }
            }
        }
        String error = service.putWorkspaces(known, archived);
        if (error != null) warn("Could not push workspaces to ar-memory: " + error);
        return error == null;
    }

    /**
     * Applies a workspace update: on a rename, moves the workspace's channels
     * and tells ar-memory, then pushes the workspace set.
     *
     * @param oldId the workspace's id before the update
     * @param newId its id after the update; equal to {@code oldId} without a rename
     */
    public void workspaceChanged(String oldId, String newId) {
        if (!oldId.equals(newId)) {
            if (channels != null && channels.isOpen()) {
                try {
                    channels.renameWorkspace(oldId, newId);
                } catch (IOException e) {
                    warn("Could not move channels of workspace " + oldId + " to " + newId + ": " + e.getMessage());
                }
            }
            if (service.isConfigured()) {
                String error = service.renameWorkspace(oldId, newId);
                if (error != null) warn("Could not rename workspace " + oldId + " in ar-memory: " + error);
            }
        }
        pushWorkspaces();
    }
}
