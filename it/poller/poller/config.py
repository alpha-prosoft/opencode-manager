"""The poller's configuration: one JSON file (POLLER_CONFIG).

{
  "manager": {"url": "http://manager-public:8000", "tenant": "acme", "token_env": "REVIEW_POLLER_TOKEN"},
  "repositories": [
    {"id": "admin", "provider": "bitbucket", "repository": "acme/infrastructure",
     "team": "devops", "workflow": "review", "credential_env": "BITBUCKET_TOKEN",
     "every_minutes": 5, "review": "once", "target_branches": ["master"], "backfill": false}
  ],
  "schedules": [
    {"id": "nightly", "team": "ops", "workflow": "scheduled-workspace", "every_minutes": 1440, "inputs": {}}
  ]
}

Secrets are never in the file: token_env and credential_env name environment variables (username_env too, for
providers with basic authentication). review is "once" per pull request or "every-commit". Without backfill
only pull requests opened after the repository was first scheduled are reviewed.
"""

import json
import os
import re
from dataclasses import dataclass, field

PROVIDERS = ("bitbucket", "github", "gerrit")
IDENTIFIER = re.compile(r"^[a-z0-9][a-z0-9-]{0,62}$")


class ConfigError(ValueError):
    pass


@dataclass(frozen=True)
class Manager:
    url: str
    tenant: str
    token_env: str = "POLLER_TOKEN"


@dataclass(frozen=True)
class Repository:
    id: str
    provider: str
    repository: str
    team: str
    workflow: str
    credential_env: str = ""
    username_env: str = ""
    url: str = ""
    every_minutes: int = 5
    review: str = "once"
    target_branches: tuple[str, ...] = ()
    backfill: bool = False


@dataclass(frozen=True)
class Timer:
    id: str
    team: str
    workflow: str
    every_minutes: int
    inputs: dict = field(default_factory=dict)


@dataclass(frozen=True)
class Config:
    manager: Manager
    repositories: tuple[Repository, ...]
    schedules: tuple[Timer, ...]


def _known(cls, entry: dict, label: str) -> dict:
    unknown = sorted(set(entry) - set(cls.__dataclass_fields__))
    if unknown:
        raise ConfigError(f"{label}: unknown fields {unknown}")
    return entry


def _repository(entry: dict) -> Repository:
    label = f"repository {entry.get('id', '?')}"
    repository = Repository(**{**_known(Repository, entry, label),
                               "target_branches": tuple(entry.get("target_branches", ()))})
    if not IDENTIFIER.match(repository.id):
        raise ConfigError(f"{label}: id should be lowercase letters, digits and dashes")
    if repository.provider not in PROVIDERS:
        raise ConfigError(f"{label}: provider should be one of {', '.join(PROVIDERS)}")
    if repository.provider == "gerrit" and not repository.url:
        raise ConfigError(f"{label}: a Gerrit repository needs its url")
    if repository.review not in ("once", "every-commit"):
        raise ConfigError(f"{label}: review should be once or every-commit")
    if repository.every_minutes < 1:
        raise ConfigError(f"{label}: every_minutes should be at least 1")
    return repository


def _timer(entry: dict) -> Timer:
    label = f"schedule {entry.get('id', '?')}"
    timer = Timer(**_known(Timer, entry, label))
    if not IDENTIFIER.match(timer.id):
        raise ConfigError(f"{label}: id should be lowercase letters, digits and dashes")
    if timer.every_minutes < 1:
        raise ConfigError(f"{label}: every_minutes should be at least 1")
    return timer


def parse(document: dict) -> Config:
    try:
        manager = Manager(**_known(Manager, document.get("manager") or {}, "manager"))
        repositories = tuple(_repository(entry) for entry in document.get("repositories", []))
        schedules = tuple(_timer(entry) for entry in document.get("schedules", []))
    except TypeError as error:
        raise ConfigError(str(error)) from error
    ids = [entry.id for entry in (*repositories, *schedules)]
    repeated = sorted({i for i in ids if ids.count(i) > 1})
    if repeated:
        raise ConfigError(f"ids used more than once: {repeated}")
    return Config(manager, repositories, schedules)


def load(path: str | None = None) -> Config:
    with open(path or os.environ.get("POLLER_CONFIG", "/config/poller.json"), encoding="utf-8") as file:
        return parse(json.load(file))


def secret(name: str) -> str:
    value = os.environ.get(name, "") if name else ""
    if name and not value:
        raise ConfigError(f"environment variable {name} is not set")
    return value
