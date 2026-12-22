# Automation API

This page is for whoever connects another system to the platform: a scheduler that polls repositories for pull requests, a CI step, a script. The platform runs sessions; *when* work starts is up to you. A caller starts a run of a team's workflow, gets its id, and follows it to its result.

Use this API when the caller is yours and configured with the tenant. Use a [webhook](webhooks.md) when a third-party service calls with its own body and signature.

## API clients

A tenant declares who may call in [`tenant.json`](tenant-json.md#api_clients):

```json
"api_clients": [
  { "id": "review-poller", "secret": "REVIEW_POLLER_TOKEN", "teams": ["devops"] }
]
```

`secret` names a tenant secret, set like an LLM connection's: by a tenant admin under **Admin › Credentials**, or by the operator as a secret file. Its value is the client's bearer token; use a long random one. `teams` limits where the client may start work (default: every team).

## Start a run

```
POST /api/v1/<tenant>/teams/<team>/workflows/<workflow>/runs
Authorization: Bearer <token>
Idempotency-Key: acme/infrastructure#412
Content-Type: application/json

{ "inputs": { "pull_request": 412 } }
```

`inputs` are the workflow's inputs, the same ones the **Run** dialog asks for. A review workflow whose source covers a whole workspace (`"repository": "acme/*"`) also takes `"repository"`: the repository the pull request is in. The run starts as the platform in the team's scope, so it uses the team's and the tenant's credentials, and its session is visible as the workflow says.

| Answer | Meaning |
|---|---|
| `202` `{"run-id": "…"}` | The run started. |
| `200` `{"run-id": "…", "status": "…", "existing": true, …}` | This `Idempotency-Key` already started the run; nothing new started. |
| `401` | No token, a wrong one, or an unknown tenant. |
| `403` `{"detail": "…"}` | The client isn't granted the team. |
| `422` `{"detail": "…"}` | Unknown workflow, invalid inputs, a key over 200 characters. A run that can't get a session because the team is at its session limit is accepted and fails afterwards with that message. |

**Idempotency.** With an `Idempotency-Key` the run's id is derived from the tenant, the client and the key, so one key is one run however often it is sent: retries, restarts and overlapping polls never start a second session. Name what the run is for: `<repository>#<pull request>` reviews a pull request once, `<repository>#<pull request>@<commit>` once per commit. Without the header every call starts a run.

## Continue a session

A pull request lives longer than one review: commits are pushed, and the next review should start from what the last one found. A run that names an earlier one continues its session instead of opening another:

```json
{ "inputs": { "pull_request": 412 }, "continues": "<run-id of the finished run>" }
```

The new run works in the same conversation and the same folder as the run it continues, with the branch checked out anew, and the agent is asked to say which of its earlier findings are fixed before it reviews what changed. A chain of such runs is one session for as long as the pull request lives.

- The workflow must run in a [space](team-json.md#spaces): that is where the session is kept.
- The earlier run must be the caller's own, of the same workflow, and finished: `409` while it still works, `404` when it isn't the caller's.
- Runs that continue the same session take turns: one started while another still works waits for it.
- When the space's session was deleted meanwhile, the run starts a new conversation and reviews from the beginning.
- Give each push its own `Idempotency-Key`, for example `acme/infrastructure#412@<commit>`, so a repeated call for the same commit starts nothing.

## Follow a run

```
GET /api/v1/<tenant>/runs/<run-id>
Authorization: Bearer <token>
```

```json
{
  "run-id": "…", "status": "completed", "team-id": "devops", "workflow-id": "review",
  "session-id": "…", "session-url": "https://opencode.example.com/acme/sessions/…",
  "result": { }
}
```

`status` is `queued`, `preparing`, `running`, `awaiting-result`, `finalizing` or `following-ci` while the run works, then `completed`, `failed` or `cancelled`. `session-id`, `session-url` and `result` appear once there is one; a failed run says why in `error`. A client reads only runs it started; any other answers `404`.

## A reference scheduler

`it/poller` in the repository is a small Temporal worker that does exactly this for pull requests: one Temporal schedule per repository lists the open pull requests and starts a review for each with an idempotency key. The local stack and the end-to-end tests use it the way a customer would.
