import unittest

from poller import config, providers


def repository(**overrides):
    return config.Repository(**{"id": "admin", "provider": "bitbucket", "repository": "acme/infrastructure",
                                "team": "devops", "workflow": "review", **overrides})


class Config(unittest.TestCase):
    def test_a_valid_file(self):
        parsed = config.parse({"manager": {"url": "http://manager:8000", "tenant": "acme"},
                               "repositories": [{"id": "admin", "provider": "bitbucket",
                                                 "repository": "acme/infrastructure", "team": "devops",
                                                 "workflow": "review", "target_branches": ["master"]}],
                               "schedules": [{"id": "nightly", "team": "ops", "workflow": "sweep",
                                              "every_minutes": 1440}]})
        self.assertEqual(("master",), parsed.repositories[0].target_branches)
        self.assertEqual("once", parsed.repositories[0].review)
        self.assertEqual({}, parsed.schedules[0].inputs)

    def test_problems_are_said(self):
        manager = {"url": "http://manager:8000", "tenant": "acme"}
        base = {"id": "a", "provider": "bitbucket", "repository": "w/r", "team": "t", "workflow": "w"}
        for change, message in [({"provider": "svn"}, "provider should be"),
                                ({"provider": "gerrit"}, "needs its url"),
                                ({"review": "sometimes"}, "once or every-commit"),
                                ({"every_minutes": 0}, "at least 1"),
                                ({"token": "secret"}, "unknown fields"),
                                ({"id": "Not An Id"}, "lowercase")]:
            with self.assertRaisesRegex(config.ConfigError, message):
                config.parse({"manager": manager, "repositories": [{**base, **change}]})
        with self.assertRaisesRegex(config.ConfigError, "more than once"):
            config.parse({"manager": manager, "repositories": [base, base]})

    def test_a_secret_that_is_not_set_is_named(self):
        with self.assertRaisesRegex(config.ConfigError, "POLLER_TEST_UNSET"):
            config.secret("POLLER_TEST_UNSET")
        self.assertEqual("", config.secret(""))


class PullRequests(unittest.TestCase):
    def test_every_provider_reads_the_same(self):
        expected = {"id": 12, "commit": "abc", "title": "Fix", "target": "master",
                    "created": "2026-12-01T10:00:00+00:00"}
        self.assertEqual(expected, providers.bitbucket_pull_request(
            {"id": 12, "title": "Fix", "created_on": "2026-12-01T10:00:00.123456+00:00",
             "source": {"commit": {"hash": "abc"}}, "destination": {"branch": {"name": "master"}}}))
        self.assertEqual(expected, providers.github_pull_request(
            {"number": 12, "title": "Fix", "created_at": "2026-12-01T10:00:00Z",
             "head": {"sha": "abc"}, "base": {"ref": "master"}}))
        self.assertEqual(expected, providers.gerrit_change(
            {"_number": 12, "subject": "Fix", "created": "2026-12-01 10:00:00.000000000",
             "current_revision": "abc", "branch": "master"}))

    def test_only_new_ones_on_watched_branches_are_due(self):
        old = {"id": 1, "target": "master", "created": "2026-11-01T00:00:00+00:00"}
        new = {"id": 2, "target": "master", "created": "2026-12-02T00:00:00+00:00"}
        elsewhere = {"id": 3, "target": "feature", "created": "2026-12-02T00:00:00+00:00"}
        since = "2026-12-01T00:00:00+00:00"
        self.assertEqual([new], providers.due(repository(target_branches=("master",)), [old, new, elsewhere], since))
        self.assertEqual([new, elsewhere], providers.due(repository(), [old, new, elsewhere], since))
        self.assertEqual([old, new], providers.due(repository(target_branches=("master",), backfill=True),
                                                    [old, new, elsewhere], since))

    def test_the_key_is_the_pull_request_or_its_commit(self):
        pr = {"id": 12, "commit": "abc"}
        self.assertEqual("admin:acme/infrastructure#12", providers.idempotency_key(repository(), pr))
        self.assertEqual("admin:acme/infrastructure#12@abc",
                         providers.idempotency_key(repository(review="every-commit"), pr))


if __name__ == "__main__":
    unittest.main()
