# Memory Channels

A **memory channel** is a named topic, scoped to one workspace, that workstreams publish
memories and messages to and subscribe to. A branch memory is written for the branch that
produced it. A channel memory is written for whoever subscribes to the channel, which makes
channels the way one workstream's findings reach another one.

The controller owns the channel registry, the subscriptions, the channel conversations and
job syndication. ar-memory stores the channel memories and enforces workspace scope. The
agent-facing tools live in ar-manager: `memory_store channel=`, `memory_recall`,
`workstream_context`, `consult`, `send_message channel=`, `await_message channel=`,
`mailbox_peek channel=` and `channel_list`, plus the person-only `channel_update` and
`job_syndicate`. `tools/mcp/manager/README.md` and `tools/mcp/memory/README.md` describe the
tool and storage side.

## Identity

A channel is the pair *(workspace id, name)*. `io.flowtree.channel.ChannelName` validates a
name: after trimming and lower-casing it must match `^[a-z0-9][a-z0-9-]{1,62}$`. The prefixes
`ws-` and `job-` are reserved. The same name in two workspaces is two channels, and nothing
crosses from one workspace to another.

## Registry

`io.flowtree.channel.ChannelRegistry` keeps the channels in the controller database
`channels` in its data directory. A channel has a description, an `archived` flag, and the
workstream and job that created it. A workspace has at most `ChannelRegistry.MAX_LIVE_CHANNELS_PER_WORKSPACE` live channels.
`io.flowtree.channel.MemoryIntegration` opens the registry from
`FlowTreeApiEndpoint.setDataDirectory`. When a workspace is renamed it moves the workspace's
channels and tells ar-memory.

| Method | Path | Purpose |
|--------|------|---------|
| GET | `/api/channels?workspaceId=W` | Lists a workspace's channels, each with `subscriberCount` |
| POST | `/api/channels/{ws}/{name}/use` | Records a write, creating an unknown channel; answers `created` and `archived` |
| POST | `/api/channels/{ws}/{name}` | Sets `description` or `archived` |
| POST | `/api/channels/{ws}/{name}/messages` | Sends a channel message (see below) |
| GET | `/api/channels/{ws}/{name}/mailbox` | Reads a channel's conversation; same parameters as a workstream mailbox |

The listing and update routes are served by `ChannelEndpointHandler`, and the conversation
routes by `ChannelMessageHandler`. A malformed name is a 400 and an unknown channel a 404.
An archived channel stays readable and refuses writes: `memory_store` refuses it after `use`
reports it archived, and a channel message to it is a 409.

## Subscriptions

A workstream carries two lists in `io.flowtree.channel.ChannelSubscriptions`, persisted with
the workstream (`subscribedChannels`, `syndicationChannels`) and set through
`workstream_register` / `workstream_update_config`:

- **`subscribedChannels`** are channels the workstream reads. Their memories are added to
  `memory_recall`, `workstream_context` and `consult` unless `include_subscriptions=false`.
  Their messages are copied into its mailbox. An entry may end in `+slack`
  (`ci-health+slack`); a copy of each message is then also posted to the workstream's
  Slack channel.
- **`syndicationChannels`** are channels the summaries of the workstream's completed jobs
  go to (see Syndication). `+slack` is not allowed here.

Subscribing to a channel creates it. A workstream has at most
`ChannelSubscriptions.MAX_SUBSCRIPTIONS` entries per list, and a channel at most
`ChannelSubscriptions.MAX_SUBSCRIBERS_PER_CHANNEL` subscribers. An empty array clears a list.

## Channel messages

`POST /api/channels/{ws}/{name}/messages` takes `{text, workstreamId, jobId, sender,
activity, messageId}`. `send_message channel=` posts it, after first calling `use` for the
channel, so the first message to an unknown, well-formed channel creates it and reports
`channel_created`. The handler:

1. checks that `text` is present and at most `ChannelMessageHandler.MAX_TEXT_LENGTH`
   characters, and that the sending workstream belongs to the workspace (403 otherwise);
2. checks that the channel exists (404) and is not archived (409);
3. limits each workstream to `ChannelMessageHandler.MAX_SENDS_PER_MINUTE` sends a minute
   (429 with `retryAfterSeconds`), because fan-out multiplies every send;
4. appends the message to the channel's own mailbox,
   `mailbox/channels/<workspace>/<name>.ndjson` under the data directory
   (`MailboxRegistry.channelMailboxFor`). The workspace id is written as a
   `MailboxRegistry.pathSegment`, a reversible encoding that cannot leave the channel
   directory. A retried `messageId` is answered with
   `duplicate:true` and goes no further;
5. archives it to ar-memory in namespace `messages` with the channel as its destination,
   `origin_kind=message` and the sending workstream and job;
6. copies it into the mailbox of every live, unarchived subscriber in the workspace except the
   sender. Each copy carries a `WorkstreamMailbox.Provenance` (`channel`,
   `originWorkstreamId`), which the mailbox JSON reports as `channel` and
   `originWorkstreamId`. The copy's `messageId` is derived from the channel message's, so a
   retried send never delivers twice.

The reply is `{ok, seq, duplicate, fanout}`. A copy wakes a subscriber's `await_message` like any
other message. The subscriber's cursors are unchanged, so channel traffic interleaves with the
workstream's own conversation in `seq` order.

### Slack echo guard

A `+slack` copy is posted by the bot, and its text is whatever an agent wrote, so it may
mention the bot or begin with `/do`. The `app_mention` and DM handlers that
`FlowTreeController.registerEventHandlers` registers drop every event that
`WorkspaceConnection.isOwnPost` attributes to the connection's own bot, by the event's
`user` (the bot user id) or by its `bot_id` (the bot id `auth.test` reports). A bot post is
therefore never turned into a job, however Slack attributes it.

## Syndication

When `syndicationEnabled` is set on a workspace (`workspace_update_config`), a workstream with
`syndicationChannels` has each finished job summarised into those channels.
`io.flowtree.channel.SyndicationListener` is a job-completion listener registered on the
endpoint's notifier registry through `MemoryIntegration`. It:

- resolves the job's workstream to a `SyndicationListener.Target`, made of the syndication
  channels, the workspace's `syndicationEnabled` and its `syndicationDailyLimit`;
- claims `(job id, prompt version)` in `io.flowtree.channel.SyndicationLedger` (the
  controller database `syndication`). A job is therefore summarised at most once per prompt
  version, across restarts;
- skips the job, recording `skipped-limit`, once the workspace has reached its daily limit for
  the UTC day. It alerts once that day;
- otherwise queues the call on one worker thread. The queue holds
  `SyndicationListener.QUEUE_CAPACITY` jobs. When it is full it drops the oldest and records
  that job as `dropped`, so no claim stays pending; a dropped job does not count against the
  daily limit;
- calls ar-manager's `job_syndicate` tool with one JSON-RPC `tools/call` POST to
  `AR_MANAGER_URL`, authenticated with `AR_MANAGER_SYNDICATION_TOKEN`. A failed call is
  retried once after `SyndicationListener.RETRY_DELAY`, on the same worker rather than
  through the queue;
- records the outcome (`stored`, `nothing`, `failed`, ...) and the synthesis cost in the
  ledger, and alerts after `SyndicationListener.FAILURE_ALERT_THRESHOLD` consecutive failures
  in a workspace. `job_syndicate` returns `cost_usd`: `0.0` when it made no synthesis, the
  cost the inference provider stated otherwise, and `null` when the backend states none. A
  retried call records the sum of both attempts, or no cost when either is unknown.

The throughput report (`GET /api/throughput/window`, the `throughput_window` tool) reads the
ledger through `SyndicationLedger.window` into a `syndication` section: counts by outcome and
the summed cost, in total and per workspace, counted in the window containing the claim time.
A job stopped by the limit or dropped spent nothing; any other row without a recorded cost is
unknown, and `costCoverage` says how many costs are known instead of counting them as zero.

`job_syndicate` reads the job's prompt, diff, commit and pull request, asks the inference
model whether anything is worth telling the channel, and stores the answer as a channel
memory with `origin_kind=syndication`. It stores nothing when the answer is the
nothing-to-report marker.

## ar-memory credentials

The controller and ar-manager authenticate to ar-memory with bearer tokens.
`MemoryService.fromEnvironment` reads `AR_MEMORY_TOKEN`, falling back to
`AR_MEMORY_AUTH_TOKEN`. ar-memory reads its token list from `AR_MEMORY_TOKEN_FILE`. Each
entry names the workspaces its holder may reach. A delegating token (ar-manager's) narrows
that per request with the `X-AR-Workspace-Scopes` header. ar-memory accepts that claim
only with a signed `X-AR-Workspace-Delegation` keyed by `AR_MEMORY_DELEGATION_SECRET`, and
gives every unverifiable request an empty scope. See `tools/mcp/memory/README.md`.
The controller pushes the set of known workspaces, with each workspace's archived channel
names, at startup, after every workspace change and after every change to a channel's
archived flag (`MemoryIntegration.pushWorkspaces`). The archived-flag push runs off the
request thread (`MemoryIntegration.requestPush`), coalescing requests made while one is
queued, so the channel update answers without waiting on ar-memory. ar-memory refuses a store into an
archived channel with 409. A failed push is logged and never fatal.

| Variable | Read by | Purpose |
|----------|---------|---------|
| `AR_MEMORY_TOKEN` / `AR_MEMORY_AUTH_TOKEN` | controller, ar-manager | Bearer token for ar-memory |
| `AR_MEMORY_TOKEN_FILE` | ar-memory | Token list with workspace scopes |
| `AR_MEMORY_DELEGATION_SECRET` | ar-memory, ar-manager, controller | Signs and verifies delegated workspace claims |
| `AR_MANAGER_URL` | controller | ar-manager base URL for syndication |
| `AR_MANAGER_SYNDICATION_TOKEN` | controller | ar-manager token carrying the `syndicate` scope |

`flowtree/runtime/controller/docker-compose.yml` passes `AR_MEMORY_CONTROLLER_TOKEN` and
`AR_MEMORY_MANAGER_TOKEN` through as each service's `AR_MEMORY_TOKEN`.
