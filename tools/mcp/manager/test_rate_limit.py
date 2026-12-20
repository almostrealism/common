"""Tests for ``auth.RateLimitMiddleware``: one bucket per caller, and a refusal
a client can act on."""

import asyncio
import base64
import json
import os
import sys
import tempfile
import unittest
from unittest.mock import patch

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server  # noqa: E402,F401
import action_log  # noqa: E402
import auth  # noqa: E402
import github_api  # noqa: E402


async def _ok_app(scope, receive, send):
    """A downstream app that always answers 200."""
    await send({"type": "http.response.start", "status": 200, "headers": []})
    await send({"type": "http.response.body", "body": b"{}"})


def _call(middleware, token=None, session=None):
    """Send one request through *middleware*; return ``(status, headers, body)``."""
    headers = []
    if token:
        headers.append((b"authorization", f"Bearer {token}".encode()))
    if session:
        headers.append((b"mcp-session-id", session.encode()))
    scope = {"type": "http", "path": "/", "headers": headers, "client": ("10.0.0.1", 1)}
    sent = []

    async def send(message):
        sent.append(message)

    async def receive():
        return {"type": "http.request"}

    asyncio.run(middleware(scope, receive, send))
    start = sent[0]
    body = b"".join(m.get("body", b"") for m in sent[1:])
    return start["status"], dict(start.get("headers", [])), body


_STATIC = "static-token-value"
_SHARED = "shared-static"
_SECRET = "rate-limit-test-secret"


def _limiter(rpm=60):
    """A limiter that knows the two static tokens these tests use."""
    return auth.RateLimitMiddleware(_ok_app, requests_per_minute=rpm,
                                    tokens=[{"value": _STATIC}, {"value": _SHARED}])


def _forged_temp_token(workstream, job):
    """A temp token whose payload names *workstream* and *job* but whose
    signature is not valid."""
    payload = base64.urlsafe_b64encode(f"{workstream}:{job}:9999999999".encode())
    return "armt_tmp_sig:" + payload.decode().rstrip("=")


class _LimiterTestCase(unittest.TestCase):
    """Signs job tokens with a test secret and points the action log, which a
    refusal writes to, at a temporary file."""

    def setUp(self):
        patcher = patch.object(server, "SHARED_SECRET", _SECRET)
        patcher.start()
        self.addCleanup(patcher.stop)
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        env = patch.dict(os.environ, {
            "AR_MANAGER_ACTION_LOG": os.path.join(self.tmp.name, "log.jsonl")})
        env.start()
        self.addCleanup(env.stop)


class TestRateLimit(_LimiterTestCase):

    def _temp_token(self, workstream, job):
        """A correctly signed temp token for *workstream* and *job*."""
        return auth._mint_temp_token(workstream, job, ttl_seconds=600)

    def test_refusal_is_sent_after_the_lock_is_released(self):
        limiter = _limiter(rpm=1)
        self.assertEqual(200, _call(limiter, token=_STATIC)[0])
        held = []
        scope = {"type": "http", "path": "/", "client": ("10.0.0.1", 1),
                 "headers": [(b"authorization", f"Bearer {_STATIC}".encode())]}

        async def send(message):
            held.append((message.get("status"), limiter._lock.locked()))

        async def receive():
            return {"type": "http.request"}

        asyncio.run(limiter(scope, receive, send))
        self.assertEqual([(429, False), (None, False)], held)
        self.assertEqual(1, len(limiter._buckets[limiter._client_key(scope)]))

    def test_refusal_is_structured_with_retry_after(self):
        limiter = _limiter(rpm=2)
        self.assertEqual(200, _call(limiter, token=_STATIC)[0])
        self.assertEqual(200, _call(limiter, token=_STATIC)[0])
        status, headers, body = _call(limiter, token=_STATIC)
        self.assertEqual(429, status)
        parsed = json.loads(body)
        self.assertFalse(parsed["ok"])
        self.assertTrue(parsed["rate_limited"])
        self.assertGreater(parsed["retry_after"], 0)
        self.assertEqual(str(parsed["retry_after"]).encode(), headers[b"retry-after"])

    def test_two_sessions_on_one_static_token_are_throttled_separately(self):
        limiter = _limiter(rpm=1)
        self.assertEqual(200, _call(limiter, token=_SHARED, session="s-1")[0])
        self.assertEqual(429, _call(limiter, token=_SHARED, session="s-1")[0])
        self.assertEqual(200, _call(limiter, token=_SHARED, session="s-2")[0])

    def test_rotating_session_ids_cannot_exceed_the_token_wide_ceiling(self):
        limiter = _limiter(rpm=1)
        ceiling = auth.SESSIONS_PER_STATIC_TOKEN
        for i in range(ceiling):
            self.assertEqual(200, _call(limiter, token=_SHARED, session=f"rot-{i}")[0])
        status, headers, body = _call(limiter, token=_SHARED, session="rot-fresh")
        self.assertEqual(429, status)
        self.assertGreater(json.loads(body)["retry_after"], 0)
        self.assertEqual(200, _call(limiter, token=_STATIC, session="other-token")[0])

    def test_repeated_refusals_keep_the_full_buckets(self):
        limiter = _limiter(rpm=2)
        for _ in range(2):
            self.assertEqual(200, _call(limiter, token=_SHARED, session="s-1")[0])
        for _ in range(5):
            self.assertEqual(429, _call(limiter, token=_SHARED, session="s-1")[0])
        token_key = f"token:{auth._token_digest(_SHARED)}"
        self.assertEqual(2, len(limiter._buckets[f"{token_key}/session:s-1"]))
        self.assertEqual(2, len(limiter._buckets[token_key]))

    def test_refused_session_requests_leave_no_bucket_behind(self):
        limiter = _limiter(rpm=1)
        for i in range(auth.SESSIONS_PER_STATIC_TOKEN):
            _call(limiter, token=_SHARED, session=f"keep-{i}")
        before = len(limiter._buckets)
        for i in range(10):
            self.assertEqual(429, _call(limiter, token=_SHARED, session=f"drop-{i}")[0])
        self.assertEqual(before, len(limiter._buckets))

    def test_sweep_drops_admitted_buckets_whose_window_has_closed(self):
        limiter = _limiter(rpm=5)
        clock = [1000.0]
        with patch.object(auth.time, "monotonic", side_effect=lambda: clock[0]):
            for i in range(20):
                self.assertEqual(200, _call(limiter, token=_SHARED, session=f"rot-{i}")[0])
                clock[0] += 61.0
            token_key = f"token:{auth._token_digest(_SHARED)}"
            self.assertEqual({f"{token_key}/session:rot-19", token_key},
                             set(limiter._buckets))

    def test_sweep_keeps_buckets_with_a_request_inside_the_window(self):
        limiter = _limiter(rpm=2)
        clock = [1000.0]
        with patch.object(auth.time, "monotonic", side_effect=lambda: clock[0]):
            self.assertEqual(200, _call(limiter, token=_STATIC, session="live")[0])
            self.assertEqual(200, _call(limiter, token=_STATIC, session="live")[0])
            clock[0] += 30.0
            self.assertEqual(200, _call(limiter, token=_SHARED, session="other")[0])
            clock[0] += 31.0
            self.assertEqual(200, _call(limiter, token=_SHARED, session="other")[0])
            self.assertNotIn(f"token:{auth._token_digest(_STATIC)}/session:live",
                             limiter._buckets)
            self.assertEqual(2, len(limiter._buckets[
                f"token:{auth._token_digest(_SHARED)}/session:other"]))
            self.assertEqual(429, _call(limiter, token=_SHARED, session="other")[0])

    def test_token_wide_refusals_are_counted_under_the_token_key(self):
        limiter = _limiter(rpm=1)
        token_key = f"token:{auth._token_digest(_SHARED)}"
        for i in range(auth.SESSIONS_PER_STATIC_TOKEN):
            self.assertEqual(200, _call(limiter, token=_SHARED, session=f"keep-{i}")[0])
        for i in range(25):
            self.assertEqual(429, _call(limiter, token=_SHARED, session=f"rot-{i}")[0])
        self.assertEqual({token_key}, set(limiter._refusals))
        self.assertEqual(24, limiter._refusals[token_key][1])
        records = action_log.query(outcome="refused")
        self.assertEqual(1, len(records))
        self.assertEqual(token_key, records[0]["caller"]["rate_limit_key"])
        self.assertEqual("rot-0", records[0]["caller"]["session_id"])

    def test_own_bucket_refusal_is_counted_under_the_session_key(self):
        limiter = _limiter(rpm=1)
        token_key = f"token:{auth._token_digest(_SHARED)}"
        self.assertEqual(200, _call(limiter, token=_SHARED, session="s-1")[0])
        self.assertEqual(429, _call(limiter, token=_SHARED, session="s-1")[0])
        self.assertEqual({f"{token_key}/session:s-1"}, set(limiter._refusals))

    def test_session_request_counts_against_session_and_token_buckets(self):
        limiter = _limiter(rpm=3)
        scope = {"headers": [(b"authorization", f"Bearer {_SHARED}".encode()),
                             (b"mcp-session-id", b"s-1")]}
        buckets = limiter._client_buckets(scope)
        self.assertEqual(2, len(buckets))
        self.assertTrue(buckets[0][0].endswith("/session:s-1"))
        self.assertEqual(3, buckets[0][1])
        self.assertEqual(buckets[0][0].split("/session:")[0], buckets[1][0])
        self.assertEqual(3 * auth.SESSIONS_PER_STATIC_TOKEN, buckets[1][1])
        no_session = limiter._client_buckets(
            {"headers": [(b"authorization", f"Bearer {_SHARED}".encode())]})
        self.assertEqual([(buckets[1][0], 3)], no_session)

    def test_jobs_are_throttled_separately_and_a_job_shares_one_bucket(self):
        limiter = _limiter(rpm=1)
        first = self._temp_token("ws-1", "job-1")
        self.assertEqual(200, _call(limiter, token=first)[0])
        self.assertEqual(429, _call(limiter, token=first, session="subagent-2")[0])
        self.assertEqual(200, _call(limiter, token=self._temp_token("ws-1", "job-2"))[0])

    def test_key_names_the_job_not_the_token_encoding(self):
        limiter = _limiter()
        scope = {"headers": [(b"authorization",
                              f"Bearer {self._temp_token('ws-9', 'job-9')}".encode())]}
        self.assertEqual("job:ws-9/job-9", limiter._client_key(scope))
        static = limiter._client_key(
            {"headers": [(b"authorization", f"Bearer {_STATIC}".encode())]})
        self.assertTrue(static.startswith("token:"))
        self.assertNotIn(_STATIC, static)

    def test_forged_job_tokens_share_the_source_address_bucket(self):
        limiter = _limiter(rpm=2)
        self.assertEqual(200, _call(limiter, token=_forged_temp_token("ws", "a"))[0])
        self.assertEqual(200, _call(limiter, token=_forged_temp_token("ws", "b"))[0])
        self.assertEqual(429, _call(limiter, token=_forged_temp_token("ws", "c"))[0])

    def test_unknown_token_cannot_mint_session_buckets(self):
        limiter = _limiter(rpm=2)
        self.assertEqual(200, _call(limiter, token="guess-1", session="s-1")[0])
        self.assertEqual(200, _call(limiter, token="guess-2", session="s-2")[0])
        self.assertEqual(429, _call(limiter, token="guess-3", session="s-3")[0])
        scope = {"headers": [(b"authorization", b"Bearer guess-4"),
                             (b"mcp-session-id", b"s-4")], "client": ("10.0.0.9", 1)}
        self.assertEqual("ip:10.0.0.9", limiter._client_key(scope))

    def test_expired_job_token_is_keyed_by_source_address(self):
        expired = auth._mint_temp_token("ws-1", "job-1", ttl_seconds=-10)
        scope = {"headers": [(b"authorization", f"Bearer {expired}".encode())],
                 "client": ("10.0.0.7", 1)}
        self.assertEqual("ip:10.0.0.7", _limiter()._client_key(scope))

    def test_request_without_token_or_client_is_unknown(self):
        self.assertEqual("unknown", _limiter()._client_key({"headers": []}))

    def test_scheme_case_does_not_change_the_bucket(self):
        limiter = _limiter()
        job = self._temp_token("ws-3", "job-3")
        for credential in (_STATIC, job):
            keys = {limiter._client_key({
                "headers": [(b"authorization", f"{scheme} {credential}".encode())],
                "client": ("10.0.0.5", 1)}) for scheme in ("Bearer", "bearer", "BEARER")}
            self.assertEqual(1, len(keys), credential)
            self.assertFalse(next(iter(keys)).startswith("ip:"), credential)

    def test_lowercase_scheme_cannot_escape_the_session_ceiling(self):
        limiter = _limiter(rpm=1)
        for i in range(auth.SESSIONS_PER_STATIC_TOKEN):
            scheme = "bearer" if i % 2 else "Bearer"
            scope = {"type": "http", "path": "/", "client": ("10.0.0.1", 1),
                     "headers": [(b"authorization", f"{scheme} {_SHARED}".encode()),
                                 (b"mcp-session-id", f"mix-{i}".encode())]}
            self.assertEqual(0, limiter._admit(limiter._client_buckets(scope), 1.0))
        scope = {"headers": [(b"authorization", f"bearer {_SHARED}".encode()),
                             (b"mcp-session-id", b"mix-fresh")],
                 "client": ("10.0.0.99", 1)}
        self.assertGreater(limiter._admit(limiter._client_buckets(scope), 1.0), 0)


class TestRateLimitActionLog(_LimiterTestCase):
    """A request the limiter refuses is recorded in the action log, at most
    once per caller per window, with the refusals in between counted."""

    def _limiter(self, rpm=1):
        """A limiter whose static token carries a configured label."""
        return auth.RateLimitMiddleware(_ok_app, requests_per_minute=rpm,
                                        tokens=[{"value": _STATIC, "label": "orchestrator"}])

    def test_admitted_requests_leave_no_record(self):
        limiter = self._limiter(rpm=2)
        for _ in range(2):
            self.assertEqual(200, _call(limiter, token=_STATIC)[0])
        self.assertEqual([], action_log.query(outcome="refused"))

    def test_refusal_is_recorded_with_the_static_token_label(self):
        limiter = self._limiter()
        _call(limiter, token=_STATIC, session="s-1")
        self.assertEqual(429, _call(limiter, token=_STATIC, session="s-1")[0])
        records = action_log.query(outcome="refused")
        self.assertEqual(1, len(records))
        record = records[0]
        self.assertEqual("rate-limited", record["code"])
        self.assertIsNone(record["tool"])
        self.assertEqual({}, record["arguments"])
        self.assertEqual(1, record["refusals"])
        self.assertEqual("orchestrator", record["caller"]["label"])
        self.assertEqual("s-1", record["caller"]["session_id"])
        self.assertEqual("10.0.0.1", record["caller"]["address"])
        self.assertNotIn(_STATIC, json.dumps(record))
        self.assertEqual(1, len(action_log.query(caller="orchestrator")))

    def test_job_refusal_names_the_job(self):
        limiter = self._limiter()
        token = auth._mint_temp_token("ws-7", "job-7", ttl_seconds=600)
        _call(limiter, token=token)
        self.assertEqual(429, _call(limiter, token=token)[0])
        record = action_log.query(outcome="refused")[0]
        self.assertEqual("tmp:ws-7/job-7", record["caller"]["label"])
        self.assertEqual("job:ws-7/job-7", record["caller"]["rate_limit_key"])

    def test_unknown_token_is_recorded_without_a_label(self):
        limiter = self._limiter()
        _call(limiter, token="guess-1")
        self.assertEqual(429, _call(limiter, token="guess-2")[0])
        caller = action_log.query(outcome="refused")[0]["caller"]
        self.assertNotIn("label", caller)
        self.assertEqual("ip:10.0.0.1", caller["rate_limit_key"])
        self.assertNotIn("guess", json.dumps(caller))

    def test_repeated_refusals_write_one_record_per_window(self):
        limiter = self._limiter()
        _call(limiter, token=_STATIC)
        for _ in range(5):
            self.assertEqual(429, _call(limiter, token=_STATIC)[0])
        self.assertEqual(1, len(action_log.query(outcome="refused")))

    def test_next_record_counts_the_refusals_not_recorded(self):
        limiter = self._limiter()
        key = "token:" + auth._token_digest(_STATIC)
        self.assertEqual(1, limiter._refusals_to_record(key, 100.0))
        for offset in (1.0, 2.0, 59.0):
            self.assertEqual(0, limiter._refusals_to_record(key, 100.0 + offset))
        self.assertEqual(4, limiter._refusals_to_record(key, 160.0))
        self.assertEqual(0, limiter._refusals_to_record(key, 161.0))
        self.assertEqual(1, limiter._refusals_to_record("ip:10.0.0.2", 161.0))

    def test_expired_callers_are_forgotten_and_their_pending_refusals_returned(self):
        limiter = self._limiter()
        limiter._refusals_to_record("pending", 0.0, {"rate_limit_key": "pending"}, 5)
        limiter._refusals_to_record("pending", 1.0, {"rate_limit_key": "pending"}, 7)
        limiter._refusals_to_record("pending", 2.0, {"rate_limit_key": "pending"}, 9)
        limiter._refusals_to_record("quiet", 0.0, {"rate_limit_key": "quiet"}, 5)
        limiter._refusals_to_record("fresh", 30.0, {"rate_limit_key": "fresh"}, 5)
        self.assertEqual([], limiter._expired_refusals("other", 10.0))
        self.assertEqual({"pending", "quiet", "fresh"}, set(limiter._refusals))
        self.assertEqual([({"rate_limit_key": "pending"}, 9, 2)],
                         limiter._expired_refusals("other", 70.0))
        self.assertEqual({"fresh"}, set(limiter._refusals))
        self.assertEqual(1, limiter._refusals_to_record("pending", 71.0))

    def test_sweep_of_other_callers_runs_once_a_window(self):
        limiter = self._limiter()
        self.assertEqual([], limiter._expired_refusals("a", 0.0))
        limiter._refusals_to_record("b", 30.0, {"rate_limit_key": "b"}, 3)
        limiter._refusals_to_record("b", 31.0, {"rate_limit_key": "b"}, 3)
        self.assertEqual([], limiter._expired_refusals("a", 61.0))
        self.assertEqual([], limiter._expired_refusals("a", 95.0))
        self.assertEqual({"b"}, set(limiter._refusals))
        self.assertEqual([({"rate_limit_key": "b"}, 3, 1)],
                         limiter._expired_refusals("a", 121.0))
        self.assertEqual({}, limiter._refusals)

    def test_own_expired_entry_is_checked_on_every_request(self):
        limiter = self._limiter()
        limiter._expired_refusals("x", 0.0)
        limiter._refusals_to_record("own", 1.0, {"rate_limit_key": "own"}, 4)
        limiter._refusals_to_record("own", 2.0, {"rate_limit_key": "own"}, 4)
        self.assertEqual([], limiter._expired_refusals("own", 60.0))
        self.assertEqual([({"rate_limit_key": "own"}, 4, 1)],
                         limiter._expired_refusals("own", 61.0))

    def test_burst_then_quiet_caller_is_recorded_by_a_later_request(self):
        limiter = self._limiter()
        clock = [1000.0]
        with patch.object(auth.time, "monotonic", side_effect=lambda: clock[0]):
            _call(limiter, token=_STATIC)
            for _ in range(4):
                self.assertEqual(429, _call(limiter, token=_STATIC)[0])
            self.assertEqual([1], [r["refusals"] for r in action_log.query(outcome="refused")])
            clock[0] += 61.0
            self.assertEqual(200, _call(limiter, token="other-caller")[0])
        records = action_log.query(outcome="refused")
        self.assertEqual([1, 3], [r["refusals"] for r in records])
        self.assertEqual("orchestrator", records[1]["caller"]["label"])
        self.assertNotIn(_STATIC, json.dumps(records))
        self.assertEqual({}, limiter._refusals)

    def test_admitted_request_after_the_window_records_the_callers_own_refusals(self):
        limiter = self._limiter()
        clock = [500.0]
        with patch.object(auth.time, "monotonic", side_effect=lambda: clock[0]):
            _call(limiter, token=_STATIC)
            for _ in range(3):
                _call(limiter, token=_STATIC)
            clock[0] += 61.0
            self.assertEqual(200, _call(limiter, token=_STATIC)[0])
        self.assertEqual([1, 2], [r["refusals"] for r in action_log.query(outcome="refused")])


class TestBearerScheme(unittest.TestCase):
    """Authentication and the limiter read the Authorization header alike."""

    def test_scheme_is_case_insensitive(self):
        for header in ("Bearer abc", "bearer abc", "BEARER  abc ", "bEaReR abc"):
            self.assertEqual("abc", auth._bearer_token(header), header)

    def test_other_schemes_and_malformed_headers_are_not_bearer(self):
        for header in ("", None, "Basic abc", "Bearerabc", "Token abc", "abc"):
            self.assertIsNone(auth._bearer_token(header), header)
        self.assertEqual("", auth._bearer_token("Bearer "))

    def test_authentication_accepts_the_lowercase_scheme(self):
        reached = []

        async def app(scope, receive, send):
            reached.append(scope)
            await _ok_app(scope, receive, send)

        middleware = auth.BearerAuthMiddleware(
            app, [{"value": _STATIC, "scopes": ["read"], "label": "ops"}])
        for scheme, expected in (("bearer", 200), ("Bearer", 200), ("Basic", 401)):
            scope = {"type": "http", "path": "/mcp", "client": ("10.0.0.1", 1),
                     "headers": [(b"authorization", f"{scheme} {_STATIC}".encode()),
                                 (b"host", b"localhost")]}
            sent = []

            async def send(message):
                sent.append(message)

            async def receive():
                return {"type": "http.request"}

            asyncio.run(middleware(scope, receive, send))
            self.assertEqual(expected, sent[0]["status"], scheme)
        self.assertEqual(2, len(reached))


class _Response:
    """A minimal ``urlopen`` response carrying a proxy envelope."""

    def __init__(self, envelope):
        self.body = json.dumps(envelope).encode()

    def read(self):
        return self.body

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


class TestGitHubProxyRateLimit(unittest.TestCase):
    """A GitHub rate-limit refusal reaches the caller as a structured result."""

    def _proxy(self, envelope):
        with patch.object(github_api, "urlopen", return_value=_Response(envelope)):
            return github_api._github_proxy_request("GET", "/repos/o/r/pulls")

    def test_secondary_limit_carries_retry_after(self):
        result = self._proxy({"status": 403, "retryAfter": "45", "body": {
            "message": "You have exceeded a secondary rate limit."}})
        self.assertFalse(result["ok"])
        self.assertTrue(result["rate_limited"])
        self.assertEqual(45, result["retry_after"])

    def test_exhausted_primary_limit_waits_until_reset(self):
        with patch.object(github_api.time, "time", return_value=1000):
            result = self._proxy({"status": 403, "rateLimitRemaining": "0",
                                  "rateLimitReset": "1120", "body": {"message": "API"}})
        self.assertEqual(120, result["retry_after"])

    def test_429_without_headers_uses_the_default_wait(self):
        result = self._proxy({"status": 429, "body": None})
        self.assertEqual(github_api._DEFAULT_RATE_LIMIT_WAIT_SECONDS, result["retry_after"])

    def test_other_403_stays_an_error(self):
        result = self._proxy({"status": 403, "body": {"message": "Resource not accessible"}})
        self.assertFalse(result["ok"])
        self.assertNotIn("rate_limited", result)


if __name__ == "__main__":
    unittest.main()
