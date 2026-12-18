"""What the workflows do in the outside world: read a provider, call the manager's automation API."""

from dataclasses import asdict

import httpx
from temporalio import activity
from temporalio.exceptions import ApplicationError

from . import config, providers

TIMEOUT = 30
FINISHED = ("completed", "failed", "cancelled")


def _manager(settings: dict) -> tuple[str, dict]:
    manager = config.Manager(**settings)
    return (f"{manager.url.rstrip('/')}/api/v1/{manager.tenant}",
            {"Authorization": f"Bearer {config.secret(manager.token_env)}"})


def _checked(response: httpx.Response) -> dict:
    """The answer's JSON. What the manager refuses for good (4xx) is not retried; anything else is."""
    if 400 <= response.status_code < 500 and response.status_code != 429:
        detail = response.json().get("detail", response.text) if response.content else response.reason_phrase
        raise ApplicationError(f"The manager answered {response.status_code}: {detail}", non_retryable=True)
    response.raise_for_status()
    return response.json()


@activity.defn
async def list_pull_requests(repository: dict, not_before: str) -> list[dict]:
    """[{"pull_request": {...}, "key": idempotency key}] of the pull requests to review now."""
    watched = config.Repository(**{**repository, "target_branches": tuple(repository.get("target_branches", ()))})
    found = await providers.open_pull_requests(watched,
                                               config.secret(watched.credential_env),
                                               config.secret(watched.username_env))
    return [{"pull_request": pr, "key": providers.idempotency_key(watched, pr)}
            for pr in providers.due(watched, found, not_before)]


@activity.defn
async def start_run(manager: dict, team: str, workflow: str, inputs: dict, key: str) -> dict:
    """Starts the run, or answers the one this key already started: {"run-id", "status"?, "existing"?}."""
    base, headers = _manager(manager)
    if key:
        headers["Idempotency-Key"] = key
    async with httpx.AsyncClient(timeout=TIMEOUT) as http:
        return _checked(await http.post(f"{base}/teams/{team}/workflows/{workflow}/runs",
                                        json={"inputs": inputs}, headers=headers))


@activity.defn
async def run_state(manager: dict, run_id: str) -> dict:
    base, headers = _manager(manager)
    async with httpx.AsyncClient(timeout=TIMEOUT) as http:
        return _checked(await http.get(f"{base}/runs/{run_id}", headers=headers))


def as_dict(value) -> dict:
    return asdict(value)
