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

/**
 * FlowTree memory channels, on the controller's side.
 *
 * <p>A FlowTree memory channel (not a Slack channel) is a named place inside a
 * workspace where any agent can store memories and send messages, and that
 * any workstream can subscribe to. The controller owns the channel registry
 * ({@link io.flowtree.channel.ChannelRegistry}), the name rule
 * ({@link io.flowtree.channel.ChannelName}), each workstream's subscriptions
 * ({@link io.flowtree.channel.ChannelSubscriptions}), and its connection to the
 * ar-memory server ({@link io.flowtree.channel.MemoryService},
 * {@link io.flowtree.channel.MemoryIntegration}).</p>
 */
package io.flowtree.channel;
