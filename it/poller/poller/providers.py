"""Open pull requests of a repository, the same for every provider:
[{"id", "commit", "title", "target", "created"}], created as an ISO-8601 UTC timestamp."""

import json
from datetime import datetime, timezone
from urllib.parse import quote

import httpx

from .config import Repository

TIMEOUT = 30


def _utc(text: str) -> str:
    parsed = datetime.fromisoformat(text.replace("Z", "+00:00").replace(" ", "T")[:26].rstrip("."))
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed.astimezone(timezone.utc).isoformat(timespec="seconds")


def bitbucket_pull_request(pr: dict) -> dict:
    return {"id": pr["id"],
            "commit": ((pr.get("source") or {}).get("commit") or {}).get("hash", ""),
            "title": pr.get("title", ""),
            "target": ((pr.get("destination") or {}).get("branch") or {}).get("name", ""),
            "created": _utc(pr["created_on"])}


def github_pull_request(pr: dict) -> dict:
    return {"id": pr["number"],
            "commit": (pr.get("head") or {}).get("sha", ""),
            "title": pr.get("title", ""),
            "target": (pr.get("base") or {}).get("ref", ""),
            "created": _utc(pr["created_at"])}


def gerrit_change(change: dict) -> dict:
    return {"id": change["_number"],
            "commit": change.get("current_revision", ""),
            "title": change.get("subject", ""),
            "target": change.get("branch", ""),
            "created": _utc(change["created"])}


async def _bitbucket(repository: Repository, secret: str, username: str) -> list[dict]:
    headers = {"Authorization": f"Bearer {secret}"}
    url = f"https://api.bitbucket.org/2.0/repositories/{repository.repository}/pullrequests?state=OPEN&pagelen=50"
    found = []
    async with httpx.AsyncClient(timeout=TIMEOUT, headers=headers) as http:
        while url:
            response = await http.get(url)
            response.raise_for_status()
            page = response.json()
            found += [bitbucket_pull_request(pr) for pr in page.get("values", [])]
            url = page.get("next")
    return found


async def _github(repository: Repository, secret: str, username: str) -> list[dict]:
    headers = {"Authorization": f"Bearer {secret}", "Accept": "application/vnd.github+json"}
    url = f"https://api.github.com/repos/{repository.repository}/pulls?state=open&per_page=100"
    async with httpx.AsyncClient(timeout=TIMEOUT, headers=headers) as http:
        response = await http.get(url)
        response.raise_for_status()
        return [github_pull_request(pr) for pr in response.json()]


async def _gerrit(repository: Repository, secret: str, username: str) -> list[dict]:
    base = repository.url.rstrip("/") + ("/a" if secret else "")
    query = quote(f"status:open project:{repository.repository}")
    auth = httpx.BasicAuth(username, secret) if secret else None
    async with httpx.AsyncClient(timeout=TIMEOUT, auth=auth) as http:
        response = await http.get(f"{base}/changes/?q={query}&n=100&o=CURRENT_REVISION")
        response.raise_for_status()
        return [gerrit_change(change) for change in json.loads(response.text.removeprefix(")]}'"))]


_LISTERS = {"bitbucket": _bitbucket, "github": _github, "gerrit": _gerrit}


async def open_pull_requests(repository: Repository, secret: str, username: str = "") -> list[dict]:
    return await _LISTERS[repository.provider](repository, secret, username)


def due(repository: Repository, pull_requests: list[dict], not_before: str) -> list[dict]:
    """The pull requests to review: on a watched target branch and, without backfill, opened since not_before."""
    return [pr for pr in pull_requests
            if (not repository.target_branches or pr["target"] in repository.target_branches)
            and (repository.backfill or not not_before or pr["created"] >= not_before)]


def idempotency_key(repository: Repository, pull_request: dict) -> str:
    """What one review is for: the entry that watches the repository (two may, for two workflows) and the pull
    request, or with review every-commit, its current commit."""
    key = f"{repository.id}:{repository.repository}#{pull_request['id']}"
    if repository.review == "every-commit" and pull_request.get("commit"):
        return f"{key}@{pull_request['commit']}"
    return key
