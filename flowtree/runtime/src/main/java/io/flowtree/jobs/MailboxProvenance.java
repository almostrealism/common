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
public record MailboxProvenance(String channel, String originWorkstreamId) {
}
