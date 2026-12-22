"""The Temporal workflows.

PollRepository runs on a schedule per repository: it lists the pull requests to review and starts one
ReviewPullRequest for each, whose workflow id is the review's idempotency key, so Temporal itself never runs
two for one pull request, and the manager's API never starts two runs for one key. FollowRun starts a run of
a workflow and follows it to its end, so every review is one workflow in Temporal's UI with its result.
"""

from datetime import timedelta

from temporalio import workflow
from temporalio.common import RetryPolicy, WorkflowIDReusePolicy
from temporalio.exceptions import WorkflowAlreadyStartedError
from temporalio.workflow import ParentClosePolicy

with workflow.unsafe.imports_passed_through():
    from . import activities

FINISHED = ("completed", "failed", "cancelled")
CALL = {"start_to_close_timeout": timedelta(seconds=60),
        "retry_policy": RetryPolicy(initial_interval=timedelta(seconds=5), maximum_interval=timedelta(minutes=5))}
FOLLOW_EVERY = timedelta(seconds=30)
FOLLOW_FOR = timedelta(hours=6)


def review_workflow_id(key: str) -> str:
    return "review/" + key


@workflow.defn
class FollowRun:
    """Starts a run through the manager and waits for it: {"run-id", "status", "session-url"?, "result"?}.
    Without a key (a schedule's run) this workflow execution is the key, so a retried call starts nothing twice."""

    @workflow.run
    async def run(self, manager: dict, team: str, workflow_id: str, inputs: dict, key: str) -> dict:
        started = await workflow.execute_activity(activities.start_run,
                                                  args=[manager, team, workflow_id, inputs,
                                                        key or f"timer/{workflow.info().run_id}"], **CALL)
        state = started
        deadline = workflow.now() + FOLLOW_FOR
        while state.get("status") not in FINISHED and workflow.now() < deadline:
            await workflow.sleep(FOLLOW_EVERY)
            state = await workflow.execute_activity(activities.run_state,
                                                    args=[manager, started["run-id"]], **CALL)
        return state


@workflow.defn
class PollRepository:
    """One poll of a repository: the keys of the reviews it started."""

    @workflow.run
    async def run(self, manager: dict, repository: dict, not_before: str) -> list[str]:
        found = await workflow.execute_activity(activities.list_pull_requests,
                                                args=[repository, not_before], **CALL)
        started = []
        for item in found:
            try:
                await workflow.start_child_workflow(
                    FollowRun.run,
                    args=[manager, repository["team"], repository["workflow"],
                          {"pull_request": item["pull_request"]["id"]}, item["key"]],
                    id=review_workflow_id(item["key"]),
                    id_reuse_policy=WorkflowIDReusePolicy.ALLOW_DUPLICATE_FAILED_ONLY,
                    parent_close_policy=ParentClosePolicy.ABANDON)
                started.append(item["key"])
            except WorkflowAlreadyStartedError:
                pass
        return started
