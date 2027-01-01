# GitHub Webhooks

The controller can receive GitHub webhook deliveries and announce pull request
activity in the Slack channel of the workstream that owns the pull request's
branch. A workstream's channel then shows, within seconds, when its pull
request merges, closes without merging, or changes draft status, without
anyone going to GitHub to find out.

See [Slack Integration](./slack-integration.md) for the controller's other
endpoints and for how workstreams map to channels.

## What is announced

| Event | Action | Message |
|-------|--------|---------|
| `pull_request` | `closed`, merged | `PR #N (title) merged into base by user` |
| `pull_request` | `closed`, not merged | `PR #N (title) closed without merging by user` |
| `pull_request` | `converted_to_draft` | `PR #N (title) converted to draft by user` |
| `pull_request` | `ready_for_review` | `PR #N (title) marked ready for review by user` |

`PR #N` links to the pull request. Every other delivery is acknowledged and
ignored.

The mapping from event to message lives in one place,
`io.flowtree.github.GitHubWebhookEvent`: a map from `event.action` to the
function that renders the message. A new announcement (for example
`pull_request_review.submitted`) is one entry in that map. An event whose
payload has no `pull_request` object, such as `check_suite`, also needs its
branch and repository read in `GitHubWebhookEvent.headBranch()` and
`headRepoUrl()`.

## Archive offer on merge

A merge usually means the workstream is finished, so the merge announcement
also says what should become of the workstream
(`io.flowtree.api.MergeArchiveOffer`). The controller never archives on its
own; the offer is carried out with `/flowtree archive` or `workstream_archive`.

| Workstream | What is added to the merge announcement |
|------------|-----------------------------------------|
| `kind` `standing` or `orchestrator`, or granted the `planner` tracker role (`Workstream#getArchivalExemption()`, the exemption archive triage's lifecycle classifier labels the workstream with) | Nothing: it outlives any one pull request. |
| A job is running (`STARTED`) or accepted but not started (`SUBMITTED`) | No offer; the jobs are named, to archive once they finish. |
| Another pull request on the workstream's branch is still open, in its repository or in a dependent repository the branch is carried into (the merged pull request itself never counts, even while GitHub's listing still shows it open; `PullRequest#isSamePullRequest`) | No offer; the open pull requests are named, to archive once they are merged or closed. |
| Those pull requests cannot be checked: no lookup is configured, a repository is not on GitHub, GitHub cannot be asked or does not answer within `PULL_REQUEST_LOOKUP_MILLIS` (4 s), the listing fills a whole page (`PULL_REQUEST_PAGE_SIZE`) and so may leave an open one unlisted, or a pull request's state cannot be read | No offer: an unknown is never read as "nothing open". |
| Otherwise | The offer to archive, listing the open `backlog` tasks still linked to the workstream. |

Close-out (`TaskCloseOutReconciler`) closes the linked `ready` tasks when the
pull request merges, but leaves `backlog` tasks linked. Each one listed in the
offer should be closed, or unlinked so it can be picked up afresh. The tasks
are read from the tracker (`GET /v1/tasks?workstream_id=...&stage=backlog&status=open`);
when the tracker cannot be reached, refuses, or answers without a `tasks` array
(an empty body included), the offer is still made and says the tasks could not
be listed. The lookup happens before GitHub is answered, so it is a
single request with a two-second deadline for the whole exchange (a tracker
that sends its reply slowly is cut off too), well inside GitHub's ten-second
delivery window. It reads one page of up to 200 tasks;
when more are linked, the offer says how many it left out (and the response
carries `linkedBacklogOmitted`).

A job counts as running or pending when the job store still records it as
`STARTED` or `SUBMITTED` with no completion, however long ago it was accepted.
A job the controller has announced but not yet written to the store (one
submitted from Slack or through the shell-command endpoint) counts too, unless
the store records it as finished. Each job is listed once.

Whether another pull request is open is asked of GitHub by branch
(`GitHubProxyHandler#listPullRequestsForBranch`, the lookup close-out uses) in
the workstream's own repository and in every dependent repository, through
`Workstream#openPullRequests`. The lookup is only made when no earlier row
decides the offer, and it runs with a four-second deadline, so together with
the tracker's two seconds the reply still reaches GitHub inside its window. The
response's `archiveOffer` lists the open pull requests in `openPullRequests`
(`number` and `url`).

The offer is an addition to the merge announcement, never a condition of it:
if deciding the offer fails (a job store query that throws, for example), the
failure is logged and the merge is announced without an offer. Task and job
identifiers in the announcement are escaped like task titles.

The offer is also returned in the response body as `archiveOffer`, so it is
visible in GitHub's *Recent Deliveries*:

```json
{"ok": true, "outcome": "posted",
 "archiveOffer": {"workstreamId": "...", "disposition": "offered",
                  "reason": "no job running or pending", "inFlightJobIds": [],
                  "linkedBacklogTasks": [{"id": "...", "title": "..."}]}}
```

`disposition` is `offered`, `deferred` or `not_eligible`; `linkedBacklogError`
is present when the tracker could not be asked. It holds a fixed description,
never the tracker's own error text, because GitHub keeps the response in the
delivery log; the full error is written to the controller log as a warning.

## Routing a delivery to a workstream

A delivery reaches the workstream whose `defaultBranch` is the pull request's
head branch (`pull_request.head.ref`) **and** whose `repoUrl` names the head
repository (`pull_request.head.repo.clone_url`). The two URLs are compared by
repository identity, so a workstream registered with
`git@github.com:owner/repo.git` matches the HTTPS clone URL GitHub sends. A
workstream with no `repoUrl` never matches. A pull request from a fork names the
fork as its head repository, so it never reaches a workstream that only shares
the branch name.

A delivery that matches no workstream is ignored and logged at debug level
only. A webhook on a repository sees every pull request, and most of them
belong to no workstream.

## Verification and redelivery

- **Signature.** Every delivery must carry an `X-Hub-Signature-256` header
  that matches the HMAC-SHA256 of the raw request body, keyed with the
  configured secret. An unsigned or badly signed delivery is answered `401` and
  not acted on. Until a secret is configured, every delivery is answered `503`.
- **Deduplication.** GitHub redelivers a delivery under the same
  `X-GitHub-Delivery` identifier, both on its own and when someone presses
  *Redeliver*. The controller remembers each identifier it handled for 24 hours
  and answers a repeat with `200` and `"outcome":"duplicate"` without posting
  again. A delivery whose post failed (`500`) or whose body was not JSON
  (`400`) is forgotten, so a redelivery is acted on.
- **Ping.** The `ping` GitHub sends when the webhook is created is verified
  and answered with `"outcome":"pong"`. A green ping in GitHub's *Recent
  Deliveries* list confirms the URL and the secret.

The response body is `{"ok": <bool>, "outcome": "<outcome>"}`, where the outcome
is one of `posted`, `ignored`, `pong`, `duplicate`, `bad_signature`,
`not_configured`, `malformed` or `failed`. A merge of a workstream's pull
request adds `archiveOffer` (see above).

## Setup

1. **Choose a secret** — a long random string, e.g. `openssl rand -hex 32`.

2. **Configure the controller.** Add the top-level key to the controller's
   workstreams YAML and restart the controller (the key is read at startup):

   ```yaml
   githubWebhookSecret: "<the secret>"
   ```

3. **Expose the endpoint.** GitHub must be able to reach
   `POST /api/github/webhook` on the controller's API port (default `7780`),
   for example through a reverse proxy or tunnel that terminates TLS. Only
   that path needs to be public.

4. **Create the webhook** on each repository (or the organization) under
   *Settings → Webhooks → Add webhook*:

   | Field | Value |
   |-------|-------|
   | Payload URL | `https://<public controller host>/api/github/webhook` |
   | Content type | `application/json` (the form-encoded type is not supported) |
   | Secret | the secret from step 1 |
   | SSL verification | enabled |
   | Events | *Let me select individual events* → **Pull requests** |

5. **Check the ping** under the webhook's *Recent Deliveries*. A `503` means
   the controller has no secret configured. A `401` means the secrets differ.

## Related

- `POST /api/pr-events` (`PullRequestEventHandler`) is a separate route. Its
  caller reports a terminal pull request event, and the controller cancels the
  workstream's in-flight jobs. The webhook does not cancel jobs.
