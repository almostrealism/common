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

import io.flowtree.job.AbstractJobFactory;

/**
 * The factory of {@link GitManagedJob}s: what every such job needs to know
 * before it runs, whatever it then does. That is the repository it works in,
 * the branch, where to check out, and the workstream it reports to.
 *
 * <p>Each value is a property of the {@link AbstractJobFactory factory's}
 * encoded form, under the key and encoding {@link GitManagedJob} uses, so it
 * reaches the node that runs the job. The controller reads the same values to
 * record what a job it dispatches commits to.</p>
 *
 * @author Michael Murray
 * @see GitManagedJob
 */
public abstract class GitManagedJobFactory extends AbstractJobFactory {

    /**
     * Creates a factory for the given task.
     *
     * @param taskId the network-wide unique identifier of the task
     */
    protected GitManagedJobFactory(String taskId) {
        super(taskId);
    }

    /**
     * Returns the repository a job works in, its primary checkout.
     *
     * @return the repository URL, or {@code null} when jobs check none out
     */
    public String getRepoUrl() {
        return GitManagedJob.base64Decode(get("repoUrl"));
    }

    /**
     * Sets the repository to check out when no working directory is set.
     *
     * @param repoUrl the git clone URL
     */
    public void setRepoUrl(String repoUrl) {
        set("repoUrl", GitManagedJob.base64Encode(repoUrl));
    }

    /**
     * Returns the branch a job checks out and, when it commits, commits to.
     *
     * @return the branch, or {@code null} when none is set
     */
    public String getTargetBranch() {
        return GitManagedJob.base64Decode(get("branch"));
    }

    /**
     * Sets the branch a job checks out and, when it commits, commits to.
     *
     * @param targetBranch the branch name, such as {@code feature/my-work}
     */
    public void setTargetBranch(String targetBranch) {
        set("branch", GitManagedJob.base64Encode(targetBranch));
    }

    /**
     * Returns the directory a job runs in.
     *
     * @return the path, or {@code null} to resolve one from the repository
     */
    public String getWorkingDirectory() {
        return GitManagedJob.base64Decode(get("workDir"));
    }

    /**
     * Sets the directory a job runs in.
     *
     * @param workingDirectory the absolute path
     */
    public void setWorkingDirectory(String workingDirectory) {
        set("workDir", GitManagedJob.base64Encode(workingDirectory));
    }

    /**
     * Returns the directory repositories are cloned under when no working directory is set.
     *
     * @return the path, or {@code null} when none is set
     */
    public String getDefaultWorkspacePath() {
        return GitManagedJob.base64Decode(get("defaultWsPath"));
    }

    /**
     * Sets the directory repositories are cloned under when no working directory is set.
     *
     * @param defaultWorkspacePath the absolute path
     */
    public void setDefaultWorkspacePath(String defaultWorkspacePath) {
        set("defaultWsPath", GitManagedJob.base64Encode(defaultWorkspacePath));
    }

    /**
     * Returns the controller URL of the workstream a job reports its status and messages to.
     *
     * @return the URL, or {@code null} when jobs report to none
     */
    public String getWorkstreamUrl() {
        return GitManagedJob.base64Decode(get("workstreamUrl"));
    }

    /**
     * Sets the controller URL of the workstream a job reports its status and messages to.
     *
     * @param workstreamUrl the workstream URL
     */
    public void setWorkstreamUrl(String workstreamUrl) {
        set("workstreamUrl", GitManagedJob.base64Encode(workstreamUrl));
    }
}
