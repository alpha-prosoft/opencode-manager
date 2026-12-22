# 6. Automate the work

This page is for team admins who want agent work to start without someone pressing a button. You connect a scheduler that starts workflows on an interval and for new pull requests, deliver changes as pull requests and follow their builds, and let other systems start workflows through webhooks. At the end your team's routine work starts without anyone in the UI, and you know with whose credentials it runs.

## Who an automated run is

A run that nobody started runs **as the platform, in the team's scope**. That has three consequences:

- **Credentials.** It uses the team's value of a credential, else the tenant's. It never uses a person's. A workflow with `"trigger": {"type": "api"}` that needs a credential only people provide (`"provided_by": ["user"]`) is marked invalid at sync.
- **Ownership.** Its session is a **team session**: it belongs to the team, not to a person. Only the team's members and tenant admins may work in it, however widely it is shared. Others who can see it fork it and continue in their own copy, in a team of their own, with their own credentials.
- **Requirements.** Required credentials are asked of people, not of the platform, so they never stop an automated run.
- **Session limit.** The team's `max_running_sessions` still counts: an automated run that would exceed it fails when it tries to create its session, with the limit's message.

A team admin can also start a team session by hand with **Team session** on the team's page; it follows the same rules and is shared with the team or the tenant, never with **Only me**.

## Bring your own scheduler

The platform runs sessions. It never decides when a workflow starts: there is no schedule and no repository polling inside the manager. A scheduler of yours decides, and starts the work through the [automation API](../reference/api.md) or a [webhook](#webhooks-from-other-systems). It can be anything that sends an HTTP request: a Temporal worker, a CI job, cron.

Three things are needed: a workflow that says an outside system starts it, an API client the scheduler authenticates as, and the scheduler itself.

### A workflow an outside system starts

`"trigger": {"type": "api"}` says that an outside system starts the workflow. It then runs as the platform, so the sync refuses it when it needs a credential only people provide. People can still start it by hand.

A pull request review takes the input `pull_request` and gets its source from `options.scm` or, when the repository is a [project](team.md#projects) of your `team.json`, from the project. The Demo team's `.platform/workflows/gerrit-review.json`:

```json
{
  "name": "Review Gerrit changes",
  "description": "Reviews a change of the demo-service project in Gerrit and posts the review there: a summary, inline comments and a Code-Review vote. The poller (it/poller) starts it for every new change.",
  "activity": "review",
  "agent": "reviewer",
  "harness": "read-only",
  "project": "demo-service",
  "trigger": { "type": "api" },
  "options": { "guidelines_file": "context/review-guidelines.md", "post_mode": "auto", "max_comments": 10 }
}
```

The provider, repository, address and credential come from the project. Without a project the workflow names them itself, as the Demo team's `github-review.json` does:

```json
"options": {
  "scm": { "provider": "github", "repository": "your-org/your-repo", "credentials": "GITHUB_TOKEN" },
  "guidelines_file": "context/review-guidelines.md",
  "post_mode": "dry-run",
  "max_comments": 20
}
```

A workflow of any activity can be started this way. The Operations team's `scheduled-workspace.json` is a `session` workflow with `"trigger": {"type": "api"}` that the scheduler opens on an interval.

**What gets posted** is decided by `post_mode`, and by the platform, never by the agent. The agent submits a structured review; the platform turns it into at most `max_comments` comments (a summary plus inline comments, anchored only to lines that are in the diff, highest severity first).

| `post_mode` | Effect |
|---|---|
| `off`, `dry-run` (default) | Nothing is posted. The review and the comments the platform would post are on the run's page only. Start here. |
| `auto` | The comments are posted on the pull request. |

### Bitbucket, GitHub and Gerrit

The three providers are interchangeable wherever pull requests appear.

| | Bitbucket, GitHub | Gerrit |
|---|---|---|
| What is reviewed | Open pull requests | Open changes of the project; the latest patch set |
| A review in `auto` mode | A summary comment and inline comments | One review on the latest patch set: summary, inline comments and a Code-Review vote from the verdict (approve +1, approve with nits 0, request changes -1) |
| Credential | A token | `kind: basic`: the Gerrit username and its HTTP password |

The credential's `hosts` must include the provider's API host (`api.bitbucket.org`, `api.github.com`, or the host of a Gerrit's `url`).

### An API client

The scheduler authenticates as an API client of the tenant. A tenant admin declares it in `tenant.json`:

```json
"api_clients": [
  { "id": "poller", "name": "Temporal poller", "secret": "POLLER_TOKEN", "teams": "*" }
]
```

`secret` names the tenant secret that holds the client's bearer token. `teams` limits the teams the client may start work in. The fields are described in the [tenant.json reference](../reference/tenant-json.md#api_clients).

The scheduler then starts a run and follows it:

```text
POST /api/v1/<tenant>/teams/<team>/workflows/<workflow>/runs
Authorization: Bearer <token>
Idempotency-Key: demo-service#42

{ "inputs": { "pull_request": 42 } }
```

```text
GET /api/v1/<tenant>/runs/<run-id>
```

Every answer is in the [Automation API reference](../reference/api.md).

A pull request usually gets more than one push. To review each push in the session that holds the earlier findings, instead of a new one, run the workflow in a [space](../reference/team-json.md#spaces) and send `"continues": "<run-id>"` with the next start; see [Continue a session](../reference/api.md#continue-a-session).

### The reference scheduler

The repository ships a scheduler that does this for pull requests: `it/poller`, a small Temporal worker written in Python. Use it as it is or as a model for your own. Its configuration is one JSON file. This is `it/poller/examples/acme-ci.json`:

```json
{
  "manager": {
    "url": "http://manager-public:8000",
    "tenant": "acme",
    "token_env": "POLLER_TOKEN"
  },
  "repositories": [
    {
      "id": "demo-service",
      "provider": "gerrit",
      "url": "http://gerrit:8080",
      "repository": "demo-service",
      "team": "demo",
      "workflow": "gerrit-review",
      "credential_env": "GERRIT_PASSWORD",
      "username_env": "GERRIT_USER",
      "every_minutes": 1
    }
  ],
  "schedules": [
    {
      "id": "ops-workspace",
      "team": "ops",
      "workflow": "scheduled-workspace",
      "every_minutes": 5
    }
  ]
}
```

Secrets are never in the file: `token_env`, `credential_env` and `username_env` name environment variables.

| Field | Meaning |
|---|---|
| `manager` | The manager's `url`, the `tenant` and `token_env`, the variable holding the API client's token (default `POLLER_TOKEN`). |
| `repositories[].provider` | `bitbucket`, `github` or `gerrit`. A Gerrit entry needs its `url`. |
| `repositories[].repository` | The repository at the provider, or the Gerrit project name. |
| `repositories[].team`, `workflow` | The review workflow to start. |
| `repositories[].credential_env`, `username_env` | The variables holding the credential the poller lists pull requests with. |
| `repositories[].every_minutes` | How often to look. Default `5`. |
| `repositories[].review` | `once` (default) reviews each pull request once, `every-commit` again for every new commit. |
| `repositories[].target_branches` | Only pull requests into these branches. Default: all. |
| `repositories[].backfill` | `true` also reviews pull requests that were open before the repository was first scheduled. Default `false`. |
| `schedules[]` | Starts `workflow` of `team` every `every_minutes` with the fixed `inputs`. |

The poller keeps one Temporal schedule per repository. Each time it fires, it lists the open pull requests and starts one review per pull request with the input `pull_request`, then follows the run to its end. A `schedules` entry is a Temporal schedule that starts its workflow on the interval. An entry removed from the file removes its Temporal schedule.

In the evaluation stack (`it/compose.yml`) the poller runs as acme's API client `poller` with `it/poller/examples/acme.json`, which opens the Operations team's **Scheduled workspace** every 5 minutes.

### One key, one run

With an `Idempotency-Key` the run's id is derived from the tenant, the client and the key. A key that already started a run is answered with that run, and nothing new starts. Retries, restarts and overlapping polls therefore never start a second session for the same work.

The poller's key is `<entry id>:<repository>#<pull request>`, so each pull request is reviewed once. With `"review": "every-commit"` the key is `<repository>#<pull request>@<commit>`, so each new commit is reviewed once. A new patch set of a Gerrit change counts as a new commit.

### Where to watch

- **Temporal's UI** (<http://localhost:8233> in the evaluation stack) shows the poller's schedules and one workflow per review, with the run's final state as its result.
- **Runs** in the platform lists the runs, labelled **Started through the API by poller**. The run's page links to its session and shows the review.
- **Admin → Background jobs** lists only the manager's own jobs. Nothing there starts a workflow.

## Deliver changes and follow their builds

By default an `implement` workflow returns a patch. With `options.pull_request` it hands the change over as a pull request, and with `options.ci` it follows the build.

```json
"options": {
  "repository": { "url": "https://bitbucket.org/acme/service.git", "branch": "main", "credentials": "BITBUCKET_TOKEN" },
  "pull_request": { "provider": "bitbucket", "repository": "acme/service" },
  "ci": { "mcp_server": "jenkins", "job": "acme/service/PR-{pr}", "timeout_minutes": 120, "on_failure": "build-failure" }
}
```

With a project, all of this comes from `team.json`. The Demo team's `.platform/workflows/implement-gerrit.json`:

```json
{
  "name": "Implement a change in Gerrit",
  "description": "Describe a change; the agent implements it, the platform pushes it to Gerrit for review and follows its Jenkins build.",
  "activity": "implement",
  "agent": "engineer",
  "harness": "sandboxed",
  "project": "demo-service",
  "options": {
    "guidelines_file": "context/coding-guidelines.md",
    "ci": { "timeout_minutes": 30, "on_failure": "build-failure" }
  }
}
```

What happens:

1. **The platform pushes, never the agent.** After the agent submits, the platform commits the working tree as the person who started the run, pushes a branch `agent/<run id>` with that person's credential (or the shared one), and opens a pull request. For Gerrit it pushes to `refs/for/<branch>` instead. Nothing is ever merged.
2. **Unverified work is marked.** If the agent reports that its checks didn't pass, the pull request is opened as a draft and says so.
3. **Continuing on a pull request.** In the run form you can pick an open pull request (the list is read with your credential). Its branch is checked out and the change is pushed to it, without a new pull request. On Gerrit, the change gets a new patch set.
4. **Following the build.** With `ci`, the run gets a **Following build** step. Every minute the platform reads the job through the MCP server's `get_build` tool until the build passes, fails, or `timeout_minutes` runs out. The run's page shows the build number, its stages and a link.
5. **Analysing a failure.** With `ci.on_failure`, a failed build starts that workflow (a manual `analysis` or `session` workflow of the same team) for the same person, with the failed stages and the end of the console log. The original run links to it.

**Which build is followed.** A `job` containing `{pr}` (`acme/service/PR-{pr}`) is a job per pull request; its last build is followed. A job without `{pr}` is shared, like a Gerrit verify job that builds every patch set. The platform then follows the newest build whose description names the pushed commit (the first 12 characters are enough), so the job must put the commit into its build description. Shared jobs need the MCP server's `get_builds` tool too.

The CI's MCP server must allow the tools this needs (`get_build`, `get_build_log` for `on_failure`, `get_builds` for shared jobs); otherwise the workflow is invalid and the message names them.

### Try it locally

The CI overlay adds a Gerrit and a Jenkins to the evaluation stack, with accounts, a project and jobs already set up:

```bash
./scripts/seed-local-repos.sh
docker compose -f compose.yml -f it/compose.yml -f it/compose.ci.yml up -d --build
```

Nothing needs configuring by hand; every step is automatic and safe to repeat:

- **Gerrit** starts with its admin account. A one-shot `gerrit-init` container sets the admin's HTTP password, creates the platform's account `platform` and the project `demo-service` from `it/examples/demo-service`.
- **Jenkins** (configuration in `it/deploy/jenkins`) has the users `admin` and `platform` (with a fixed API token), the job `demo-service-verify` (checks out a patch set, runs `python3 -m unittest`, names the commit in the build description) and `gerrit-poll`, which every minute starts the verify job for each new patch set of an open change.
- The manager gets `MANAGER_HTTP_GIT_HOSTS=gerrit`, because this Gerrit speaks plain http on the compose network, and the acme tenant's values of the `GERRIT_TOKEN` and `JENKINS_TOKEN` credentials as operator secrets. The `mcp-jenkins` server gets `JENKINS_URL=http://jenkins:8080`.

| URL | What |
|---|---|
| <http://gerrit.localhost:8080> | Gerrit. **Sign in** lets you become any account; the API takes `admin` / `gerrit-admin-secret` or `platform` / `gerrit-platform-secret`. |
| <http://jenkins.localhost:8080> | Jenkins (`admin` / `jenkins-admin-secret`) |

The passwords are local defaults; the variables `GERRIT_ADMIN_PASSWORD`, `GERRIT_PLATFORM_PASSWORD`, `JENKINS_ADMIN_PASSWORD`, `JENKINS_PLATFORM_PASSWORD` and `JENKINS_PLATFORM_TOKEN` override them. Both services are routed by Traefik; the manager and the MCP servers reach them as `gerrit:8080` and `jenkins:8080`.

With this overlay the poller runs with `it/poller/examples/acme-ci.json`, shown above: every minute it lists the open changes of `demo-service` in Gerrit as the account `platform` and starts **Review Gerrit changes** for each new one. Push a change to see it reviewed:

```bash
git clone http://gerrit.localhost:8080/demo-service && cd demo-service
curl -so .git/hooks/commit-msg http://gerrit.localhost:8080/tools/hooks/commit-msg && chmod +x .git/hooks/commit-msg
# edit, commit, then:
git push http://admin:gerrit-admin-secret@gerrit.localhost:8080/a/demo-service HEAD:refs/for/main
```

Without this overlay the Demo team's two Gerrit workflows have nothing to talk to: the poller's configuration names no Gerrit repository, so no review starts, and **Implement a change in Gerrit** is invalid.

The repository's automated check for these two flows, and the command that removes the overlay with its data:

```bash
(cd service && MANAGER_URL=http://localhost:8080 clojure -M:e2e-ci)
docker compose -f compose.yml -f it/compose.yml -f it/compose.ci.yml down -v
```

## Webhooks from other systems

A webhook is a URL that starts a workflow when another system calls it: an issue tracker when a ticket is created, a CI system when a build fails, a Git host on a push. You create webhooks in the UI under **Webhooks**, not in the repository.

### Scope and target

| Scope | Managed by | May target |
|---|---|---|
| Tenant | Tenant admins | Any team's workflow |
| Team | The team's admins and tenant admins | A workflow of the team |
| Project | The team's admins and tenant admins | A workflow of the project or one of the team's own, never another project's |

The scope can't be changed afterwards. Members of the team see a webhook, its URL, its mapping and its recent calls, but never the secret, and they can't edit it.

### The endpoint

```text
POST or PUT  https://<manager>/hooks/<tenant>/<webhook-id>
```

The caller needs no login. A successful call is answered `202` with the id of the run it started. The run starts as the platform in the target team's scope, as described at the top of this page.

### How the caller authenticates

The types you will use most:

| Type | The caller sends |
|---|---|
| **Header auth** | The secret in a header you name, for example `X-Webhook-Token` |
| **Bearer token** | `Authorization: Bearer <token>` |
| **HMAC signature** | A hex HMAC of the raw body in a header you name, as GitHub's `X-Hub-Signature-256` does |

**Basic auth** and **None** exist too; all five, with `curl` commands, are in the [Webhooks reference](../reference/webhooks.md#authentication). Each webhook's page shows the commands filled in for its URL and type.

You enter the secret or let the UI generate one. It is stored encrypted and afterwards visible only as a hint. **Regenerate secret** creates a new random one, shows it once, and stops the old one at once.

!!! note "Rules for signed (HMAC) webhooks"
    A signature covers the request body and nothing else. So a signed webhook:

    - maps its inputs **from the body only**, not from query parameters or headers;
    - **can't allow GET**, because a GET request has no body to sign.

    Saving a webhook that breaks either rule is refused. With a **timestamp header**, the signed text is `<timestamp>.<body>` and the timestamp (unix seconds) must be within the tolerance of the manager's clock (300 seconds by default), which limits how long a captured call can be replayed.

For sources on the internet, prefer HMAC with a timestamp. For internal sources, add allowed addresses.

### Mapping the request to inputs

Every input of the target workflow gets a row saying where its value comes from: a **Body path** (`$.pull_request.title`, `commits.0.id` or `/issue/fields/summary`), a **Header**, a **Query parameter**, a **Fixed value**, or the **Whole body as text** for free-text inputs such as an analysis brief. The path notations and how values are converted are in the [Webhooks reference](../reference/webhooks.md#input-mapping).

Inputs you don't map are left out, so the workflow's defaults apply. The workflow's input schema decides whether the result is valid; an invalid call is answered `422` with the errors per field.

### Test before you connect the other system

The **Test** section of a webhook's page takes a sample body, headers and query.

- **Preview inputs** shows what each input would be, and its validation error, without starting anything.
- **Send test** makes the manager call the webhook itself, authenticated with the stored secret, and shows the answer and a link to the run it started. It checks the secret, the mapping and the workflow. It does not check the way in from outside: the call goes straight to the manager's own listener, not through your DNS, TLS or proxy, and it skips the allowed addresses. Make one real call from the other system before you rely on it.

The last 50 calls are listed under **Recent calls**, with the time, the source address, the answer, the run and the reason for a refusal. The caller is never told why a call was refused; you read it there.

Limits, every status code and the mapping syntax are in the [Webhooks reference](../reference/webhooks.md).

## You now have

- A scheduler outside the platform that starts workflows on an interval and for every new pull request or Gerrit change.
- Implementation runs that open pull requests and follow their builds.
- Webhooks other systems can call, tested from the platform's side.
- A clear answer to "as whom does this run?": the platform, with the team's credentials.

**Next:** [7. Govern and operate](operate.md)
