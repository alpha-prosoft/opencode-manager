"""The workflows and the schedule sync against a local Temporal server (downloaded on first use);
the manager and the provider are replaced by activities with the same names."""

import asyncio
import unittest
import uuid

from temporalio import activity
from temporalio.client import WorkflowFailureError
from temporalio.exceptions import ApplicationError
from temporalio.testing import WorkflowEnvironment
from temporalio.worker import Worker

from poller import __main__ as main
from poller import config
from poller.workflows import FollowRun, PollRepository, review_workflow_id

MANAGER = {"url": "http://manager:8000", "tenant": "acme", "token_env": "POLLER_TOKEN"}
REPOSITORY = {"id": "admin", "provider": "bitbucket", "repository": "acme/infrastructure",
              "team": "devops", "workflow": "review"}


class Temporal(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.environment = await WorkflowEnvironment.start_local()
        self.started = []
        self.refuse = False
        self.open = [{"pull_request": {"id": 12}, "key": f"acme/infrastructure#12-{uuid.uuid4()}"}]

        @activity.defn(name="list_pull_requests")
        async def list_pull_requests(repository: dict, not_before: str) -> list[dict]:
            return self.open

        @activity.defn(name="start_run")
        async def start_run(manager: dict, team: str, workflow: str, inputs: dict, key: str) -> dict:
            if self.refuse:
                raise ApplicationError("The manager answered 401", non_retryable=True)
            self.started.append((team, workflow, inputs, key))
            return {"run-id": "run-1", "status": "queued"}

        @activity.defn(name="run_state")
        async def run_state(manager: dict, run_id: str) -> dict:
            return {"run-id": run_id, "status": "completed", "result": {"comments": 2}}

        self.queue = f"test-{uuid.uuid4()}"
        self.worker = Worker(self.environment.client, task_queue=self.queue,
                             workflows=[PollRepository, FollowRun],
                             activities=[list_pull_requests, start_run, run_state])

    async def asyncTearDown(self):
        await self.environment.shutdown()

    async def poll(self):
        return await self.environment.client.execute_workflow(
            PollRepository.run, args=[MANAGER, REPOSITORY, ""], id=f"poll-{uuid.uuid4()}", task_queue=self.queue)

    async def test_a_pull_request_is_reviewed_once_and_followed_to_its_end(self):
        async with self.worker:
            key = self.open[0]["key"]
            self.assertEqual([key], await self.poll())
            self.assertEqual([], await self.poll())
            result = await self.environment.client.get_workflow_handle(review_workflow_id(key)).result()
        self.assertEqual({"run-id": "run-1", "status": "completed", "result": {"comments": 2}}, result)
        self.assertEqual([("devops", "review", {"pull_request": 12}, key)], self.started)

    async def test_schedules_follow_the_configuration(self):
        main.PREFIX = f"test-{uuid.uuid4()}/"
        client = self.environment.client

        async def scheduled():
            return sorted([s.id.removeprefix(main.PREFIX) async for s in await client.list_schedules()
                           if s.id.startswith(main.PREFIX)])

        def settings(*ids, every=5):
            return config.parse({"manager": MANAGER,
                                 "repositories": [{**REPOSITORY, "id": i, "every_minutes": every} for i in ids],
                                 "schedules": [{"id": "nightly", "team": "ops", "workflow": "sweep",
                                                "every_minutes": 1440}]})

        await main.sync_schedules(client, settings("admin", "config"))
        since = await main._since(client, main.PREFIX + "admin")
        self.assertTrue(since)

        await main.sync_schedules(client, settings("admin", every=10))
        described = await client.get_schedule_handle(main.PREFIX + "admin").describe()
        self.assertEqual(600, described.schedule.spec.intervals[0].every.total_seconds())
        self.assertEqual(since, described.schedule.action.args[2],
                         "a changed configuration keeps when the repository was first scheduled")
        for _ in range(20):
            if await scheduled() == ["admin", "nightly"]:
                break
            await asyncio.sleep(0.5)
        self.assertEqual(["admin", "nightly"], await scheduled())


    async def test_a_schedules_run_has_a_key_and_a_refused_review_is_taken_up_again(self):
        async with self.worker:
            client = self.environment.client
            await client.execute_workflow(FollowRun.run, args=[MANAGER, "ops", "sweep", {}, ""],
                                          id=f"timer-{uuid.uuid4()}", task_queue=self.queue)
            self.assertTrue(self.started[0][3].startswith("timer/"))
            key = self.open[0]["key"]
            self.refuse = True
            await self.poll()
            with self.assertRaises(WorkflowFailureError):
                await client.get_workflow_handle(review_workflow_id(key)).result()
            self.refuse = False
            self.assertEqual([key], await self.poll())


if __name__ == "__main__":
    unittest.main()
