"""Tests that an error answered by ar-memory is never reported as a success.

ar-memory answers its 4xx errors with a JSON body such as
``{"ok": false, "error": "..."}``. ``MemoryHTTPClient._request`` used to parse
and return that body, so ``memory_store`` reported a rejected write as stored.
These tests drive the real client with ``urlopen`` patched to raise.
"""

import io
import os
import socket
import sys
import unittest
from unittest.mock import MagicMock, patch
from urllib.error import HTTPError, URLError

_MANAGER_DIR = os.path.dirname(os.path.abspath(__file__))
if _MANAGER_DIR not in sys.path:
    sys.path.insert(0, _MANAGER_DIR)

from manager_test_support import server, _grant_all_scopes  # noqa: E402
import memory_http_client  # noqa: E402
from memory_http_client import (  # noqa: E402
    MemoryHTTPClient, MemoryResponseError, MemoryServerError,
)


def _http_error(status: int, body: bytes) -> HTTPError:
    """Build the HTTPError ``urlopen`` raises for an error status."""
    return HTTPError("http://memory/api", status, "Error", {}, io.BytesIO(body))


class TestClientRaisesOnErrorStatus(unittest.TestCase):
    """``_request`` raises for every status of 400 or above."""

    def setUp(self):
        self.client = MemoryHTTPClient(base_url="http://memory")

    def test_json_4xx_body_is_raised_not_returned(self):
        with patch.object(memory_http_client, "urlopen",
                          side_effect=_http_error(401, b'{"ok":false,"error":"x"}')) as op:
            with self.assertRaises(MemoryServerError) as caught:
                self.client.store(content="c", repo_url="r", branch="b")
        self.assertEqual(401, caught.exception.status)
        self.assertEqual("x", caught.exception.message)
        self.assertEqual(1, op.call_count, "a 4xx answer must not be retried")

    def test_json_5xx_body_is_raised_after_retries(self):
        reads = [
            lambda: self.client.search(query="q"),
            lambda: self.client.search_by_branch(repo_url="r", branch="b"),
            lambda: self.client.list_entries(),
            lambda: self.client.delete("some-id"),
        ]
        for read in reads:
            with patch.object(memory_http_client, "time"), \
                    patch.object(memory_http_client, "urlopen",
                                 side_effect=_http_error(500, b'{"ok":false,"error":"boom"}')) as op:
                with self.assertRaises(MemoryServerError) as caught:
                    read()
            self.assertEqual(500, caught.exception.status)
            self.assertEqual(memory_http_client._MAX_RETRIES + 1, op.call_count)

    def test_5xx_answer_to_a_write_is_not_retried(self):
        writes = [
            lambda: self.client.store(content="c", repo_url="r", branch="b"),
            lambda: self.client.bulk_import([{"content": "c"}]),
        ]
        for write in writes:
            with patch.object(memory_http_client, "time") as clock, \
                    patch.object(memory_http_client, "urlopen",
                                 side_effect=_http_error(503, b'{"ok":false,"error":"busy"}')) as op:
                with self.assertRaises(MemoryServerError) as caught:
                    write()
            self.assertEqual(503, caught.exception.status)
            self.assertEqual("busy", caught.exception.message)
            self.assertEqual(1, op.call_count, "a write may already be committed")
            clock.sleep.assert_not_called()

    def test_timeout_on_a_write_is_not_retried(self):
        failures = [
            TimeoutError("read timed out"),
            URLError(socket.timeout("timed out")),
            ConnectionResetError("reset by peer"),
            URLError(ConnectionResetError("reset by peer")),
        ]
        for failure in failures:
            with patch.object(memory_http_client, "time") as clock, \
                    patch.object(memory_http_client, "urlopen", side_effect=failure) as op:
                with self.assertRaises(ConnectionError) as caught:
                    self.client.store(content="c", repo_url="r", branch="b")
            self.assertNotIsInstance(caught.exception, MemoryServerError)
            self.assertEqual(1, op.call_count, f"{failure!r} may follow a committed write")
            clock.sleep.assert_not_called()

    def test_write_never_sent_is_retried(self):
        failures = [
            URLError(ConnectionRefusedError("refused")),
            ConnectionRefusedError("refused"),
            URLError(socket.gaierror("no such host")),
        ]
        for failure in failures:
            with patch.object(memory_http_client, "time"), \
                    patch.object(memory_http_client, "urlopen", side_effect=failure) as op:
                with self.assertRaises(ConnectionError):
                    self.client.bulk_import([{"content": "c"}])
            self.assertEqual(memory_http_client._MAX_RETRIES + 1, op.call_count)

    def test_write_succeeds_after_a_refused_connection(self):
        response = MagicMock()
        response.__enter__.return_value.read.return_value = b'{"id":"e1"}'
        side_effects = [URLError(ConnectionRefusedError("refused")), response]
        with patch.object(memory_http_client, "time"), \
                patch.object(memory_http_client, "urlopen", side_effect=side_effects) as op:
            entry = self.client.store(content="c", repo_url="r", branch="b")
        self.assertEqual({"id": "e1"}, entry)
        self.assertEqual(2, op.call_count)

    def test_timeout_on_a_read_is_retried(self):
        with patch.object(memory_http_client, "time"), \
                patch.object(memory_http_client, "urlopen",
                             side_effect=TimeoutError("read timed out")) as op:
            with self.assertRaises(ConnectionError):
                self.client.search(query="q")
        self.assertEqual(memory_http_client._MAX_RETRIES + 1, op.call_count)

    def test_non_json_body_is_carried_as_the_message(self):
        with patch.object(memory_http_client, "urlopen",
                          side_effect=_http_error(403, b"forbidden by proxy")):
            with self.assertRaises(MemoryServerError) as caught:
                self.client.store(content="c", repo_url="r", branch="b")
        self.assertEqual(403, caught.exception.status)
        self.assertEqual("forbidden by proxy", caught.exception.message)

    def test_empty_body_falls_back_to_the_reason(self):
        with patch.object(memory_http_client, "urlopen",
                          side_effect=_http_error(404, b"")):
            with self.assertRaises(MemoryServerError) as caught:
                self.client.delete("missing-id")
        self.assertEqual(404, caught.exception.status)
        self.assertEqual("Error", caught.exception.message)

    def test_json_body_without_error_field_keeps_the_raw_body(self):
        with patch.object(memory_http_client, "urlopen",
                          side_effect=_http_error(404, b'{"deleted":false}')):
            with self.assertRaises(MemoryServerError) as caught:
                self.client.delete("missing-id")
        self.assertEqual('{"deleted":false}', caught.exception.message)

    def test_listing_calls_raise_on_error_status(self):
        calls = [
            lambda: self.client.search(query="q"),
            lambda: self.client.search_by_branch(repo_url="r", branch="b"),
            lambda: self.client.namespace_stats(),
            lambda: self.client.list_entries(),
        ]
        for call in calls:
            with patch.object(memory_http_client, "urlopen",
                              side_effect=_http_error(400, b'{"ok":false,"error":"bad"}')):
                with self.assertRaises(ConnectionError):
                    call()

    def test_listing_calls_reject_a_body_without_the_list(self):
        with patch.object(MemoryHTTPClient, "_request",
                          return_value={"ok": False, "error": "bad"}):
            with self.assertRaises(MemoryResponseError) as caught:
                self.client.search(query="q")
            self.assertEqual("bad", caught.exception.message)
            with self.assertRaises(MemoryResponseError):
                self.client.namespace_stats()

    def test_malformed_success_body_is_not_reported_as_an_http_status(self):
        with patch.object(MemoryHTTPClient, "_request", return_value={"rows": []}):
            with self.assertRaises(MemoryResponseError) as caught:
                self.client.list_entries()
        self.assertNotIsInstance(caught.exception, MemoryServerError)
        self.assertIsInstance(caught.exception, ConnectionError)
        self.assertEqual("response has no 'entries' list", caught.exception.message)
        self.assertNotIn("HTTP", str(caught.exception))

    def test_listing_calls_accept_a_bare_list_or_the_keyed_list(self):
        with patch.object(MemoryHTTPClient, "_request", return_value=[{"id": "a"}]):
            self.assertEqual([{"id": "a"}], self.client.search(query="q"))
        with patch.object(MemoryHTTPClient, "_request",
                          return_value={"entries": [{"id": "b"}]}):
            self.assertEqual([{"id": "b"}], self.client.list_entries())


class TestRetriedDeleteIsIdempotent(unittest.TestCase):
    """A 404 answered to a repeated DELETE whose earlier attempt may have committed is a success."""

    def setUp(self):
        self.client = MemoryHTTPClient(base_url="http://memory")

    def _delete_after(self, first_failure):
        side_effects = [first_failure, _http_error(404, b'{"deleted":false,"error":"gone"}')]
        with patch.object(memory_http_client, "time"), \
                patch.object(memory_http_client, "urlopen", side_effect=side_effects) as op:
            result = self.client.delete("e1", namespace="bugs")
        self.assertEqual(2, op.call_count)
        return result

    def test_404_after_a_5xx_reports_the_delete_as_done(self):
        result = self._delete_after(_http_error(503, b'{"ok":false,"error":"busy"}'))
        self.assertEqual({"deleted": True, "id": "e1", "namespace": "bugs", "repeated": True}, result)

    def test_404_after_a_timeout_reports_the_delete_as_done(self):
        for failure in (TimeoutError("read timed out"), URLError(socket.timeout("timed out")),
                        ConnectionResetError("reset by peer")):
            with self.subTest(failure=failure):
                self.assertTrue(self._delete_after(failure)["deleted"])

    def test_404_after_a_request_that_never_arrived_is_still_an_error(self):
        side_effects = [URLError(ConnectionRefusedError("refused")),
                        _http_error(404, b'{"deleted":false,"error":"gone"}')]
        with patch.object(memory_http_client, "time"), \
                patch.object(memory_http_client, "urlopen", side_effect=side_effects):
            with self.assertRaises(MemoryServerError) as caught:
                self.client.delete("e1")
        self.assertEqual(404, caught.exception.status)

    def test_404_on_the_first_attempt_is_still_an_error(self):
        with patch.object(memory_http_client, "urlopen",
                          side_effect=_http_error(404, b'{"deleted":false,"error":"gone"}')) as op:
            with self.assertRaises(MemoryServerError) as caught:
                self.client.delete("e1")
        self.assertEqual(404, caught.exception.status)
        self.assertEqual(1, op.call_count)

    def test_404_to_a_repeated_read_is_still_an_error(self):
        side_effects = [_http_error(503, b'{"ok":false,"error":"busy"}'),
                        _http_error(404, b'{"ok":false,"error":"no route"}')]
        with patch.object(memory_http_client, "time"), \
                patch.object(memory_http_client, "urlopen", side_effect=side_effects):
            with self.assertRaises(MemoryServerError) as caught:
                self.client.search(query="q")
        self.assertEqual(404, caught.exception.status)


class TestToolsSurfaceTheError(unittest.TestCase):
    """The ar-manager memory tools report the failure instead of ``ok: True``."""

    def setUp(self):
        _grant_all_scopes()
        self.client = MemoryHTTPClient(base_url="http://memory")

    def test_memory_store_reports_failure_on_401(self):
        with patch.object(server, "_get_memory_client", return_value=self.client), \
                patch.object(memory_http_client, "urlopen",
                             side_effect=_http_error(401, b'{"ok":false,"error":"x"}')):
            result = server.memory_store(content="c", repo_url="r", branch="b",
                                         reformulate=False)
        self.assertIs(result["ok"], False)
        self.assertIn("x", result["error"])

    def test_memory_store_refuses_an_entry_with_ok_false(self):
        with patch.object(server, "_get_memory_client", return_value=self.client), \
                patch.object(MemoryHTTPClient, "store",
                             return_value={"ok": False, "error": "rejected"}):
            result = server.memory_store(content="c", repo_url="r", branch="b",
                                         reformulate=False)
        self.assertIs(result["ok"], False)
        self.assertIn("rejected", result["error"])

    def test_memory_namespaces_reports_failure_on_401(self):
        with patch.object(server, "_get_memory_client", return_value=self.client), \
                patch.object(memory_http_client, "urlopen",
                             side_effect=_http_error(401, b'{"ok":false,"error":"x"}')):
            result = server.memory_namespaces(scope="all")
        self.assertIs(result["ok"], False)

    def test_memory_recall_reports_failure_on_401(self):
        with patch.object(server, "_get_memory_client", return_value=self.client), \
                patch.object(memory_http_client, "urlopen",
                             side_effect=_http_error(401, b'{"ok":false,"error":"x"}')):
            result = server.memory_recall(query="q", scope="all")
        self.assertIs(result["ok"], False)


if __name__ == "__main__":
    unittest.main()
