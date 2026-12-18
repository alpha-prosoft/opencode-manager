"""Keeps Temporal's schedules in step with the configuration, then works its task queue."""

import asyncio
import logging
import os
from dataclasses import asdict
from datetime import datetime, timedelta, timezone

from temporalio.client import (Client, Schedule, ScheduleActionStartWorkflow, ScheduleIntervalSpec,
                               ScheduleOverlapPolicy, SchedulePolicy, ScheduleSpec, ScheduleUpdate,
                               ScheduleUpdateInput)
from temporalio.service import RPCError, RPCStatusCode
from temporalio.worker import Worker

from . import activities, config
from .workflows import FollowRun, PollRepository

TASK_QUEUE = os.environ.get("POLLER_TASK_QUEUE", "review-poller")
PREFIX = os.environ.get("POLLER_SCHEDULE_PREFIX", "poller/")
log = logging.getLogger("poller")


def _now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def _schedule(action: ScheduleActionStartWorkflow, every_minutes: int) -> Schedule:
    return Schedule(action=action,
                    spec=ScheduleSpec(intervals=[ScheduleIntervalSpec(every=timedelta(minutes=every_minutes))]),
                    policy=SchedulePolicy(overlap=ScheduleOverlapPolicy.SKIP))


def poll_action(settings: config.Config, repository: config.Repository, not_before: str):
    return ScheduleActionStartWorkflow(PollRepository.run,
                                       args=[asdict(settings.manager), asdict(repository), not_before],
                                       id=f"poll/{repository.id}", task_queue=TASK_QUEUE)


def timer_action(settings: config.Config, timer: config.Timer):
    return ScheduleActionStartWorkflow(FollowRun.run,
                                       args=[asdict(settings.manager), timer.team, timer.workflow, timer.inputs, ""],
                                       id=f"timer/{timer.id}", task_queue=TASK_QUEUE)


async def _since(client: Client, schedule_id: str) -> str | None:
    """When the repository was first scheduled: what an existing schedule remembers, so that changing the
    configuration never turns old pull requests into new ones."""
    try:
        described = await client.get_schedule_handle(schedule_id).describe()
        return described.schedule.action.args[2]
    except RPCError as error:
        if error.status == RPCStatusCode.NOT_FOUND:
            return None
        raise


async def _put(client: Client, schedule_id: str, schedule: Schedule, exists: bool) -> None:
    if exists:
        async def replace(_: ScheduleUpdateInput) -> ScheduleUpdate:
            return ScheduleUpdate(schedule=schedule)
        await client.get_schedule_handle(schedule_id).update(replace)
    else:
        await client.create_schedule(schedule_id, schedule)


async def sync_schedules(client: Client, settings: config.Config) -> None:
    wanted = {}
    for repository in settings.repositories:
        schedule_id = f"{PREFIX}{repository.id}"
        since = await _since(client, schedule_id)
        wanted[schedule_id] = (_schedule(poll_action(settings, repository, since or _now()),
                                         repository.every_minutes), since is not None)
    for timer in settings.schedules:
        schedule_id = f"{PREFIX}{timer.id}"
        exists = await _since(client, schedule_id) is not None
        wanted[schedule_id] = (_schedule(timer_action(settings, timer), timer.every_minutes), exists)
    for schedule_id, (schedule, exists) in wanted.items():
        await _put(client, schedule_id, schedule, exists)
        log.info("Schedule %s %s", schedule_id, "updated" if exists else "created")
    async for listed in await client.list_schedules():
        if listed.id.startswith(PREFIX) and listed.id not in wanted:
            await client.get_schedule_handle(listed.id).delete()
            log.info("Schedule %s removed: no longer configured", listed.id)


async def _connect(address: str, namespace: str) -> Client:
    while True:
        try:
            return await Client.connect(address, namespace=namespace)
        except Exception as error:
            log.info("Temporal at %s is not ready (%s), retrying", address, error)
            await asyncio.sleep(3)


async def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(name)s %(message)s")
    settings = config.load()
    client = await _connect(os.environ.get("TEMPORAL_ADDRESS", "temporal:7233"),
                            os.environ.get("TEMPORAL_NAMESPACE", "default"))
    await sync_schedules(client, settings)
    log.info("Watching %d repositories and %d schedules of tenant %s",
             len(settings.repositories), len(settings.schedules), settings.manager.tenant)
    await Worker(client, task_queue=TASK_QUEUE, workflows=[PollRepository, FollowRun],
                 activities=[activities.list_pull_requests, activities.start_run, activities.run_state]).run()


if __name__ == "__main__":
    asyncio.run(main())
