"""The isolated process MCP tool handlers run in.

A :class:`HandlerProcess` separates the code that receives MCP requests (the
*boundary*: the transport, the protocol session, the request objects, the
headers, the raw arguments) from the code that implements tools (the
*handlers*). Handlers never run in the boundary process, so nothing a handler
or anything it calls can do in its own address space (walk frames, scan the
heap, read a context variable, import a module under another name) can reach
request data: that data does not exist there.

The topology is created once, when a server is sealed, before it has received
any request:

* The boundary forks a **zygote**: a copy of the process as it stands at seal
  time, holding every registered handler and none of the requests that will
  arrive later. The zygote's standard input is ``/dev/null`` and its standard
  output is its standard error, so it cannot read the client's requests from a
  stdio transport or write protocol messages to it.
* The zygote forks a **worker** whenever the boundary asks for one and hands the
  boundary its end of a fresh socket pair (``SCM_RIGHTS``). A worker that dies is
  replaced by another copy of the seal-time image, never by a fork of the
  boundary as it is after serving requests.
* The boundary sends each call over that socket as JSON (the tool name, the
  arguments the schema declares and nothing else, and any caller values the
  server declared) and reads the reply as JSON. Nothing crosses in either
  direction as a Python object.

On Linux the boundary also marks itself non-dumpable before forking, so a
handler process cannot open the boundary's ``/proc/<pid>/mem`` or its file
descriptors (``/proc/<pid>/fd/0`` would otherwise reopen a stdio client's
request stream).
"""

import asyncio
import ctypes
import ctypes.util
import json
import os
import signal
import socket
import struct
import sys
import threading
import weakref
from concurrent.futures import Future
from typing import Any, Awaitable, Callable, Dict, Optional

#: A handler process message larger than this is refused.
MAX_FRAME_BYTES = 256 * 1024 * 1024

#: The length prefix of every frame: an unsigned 32-bit big-endian byte count.
_HEADER = struct.Struct(">I")

#: The byte the boundary sends the zygote to ask for a new worker.
_SPAWN_REQUEST = b"w"

#: ``prctl`` option that clears the dumpable flag (Linux).
_PR_SET_DUMPABLE = 4

#: The boundary's end of every handler process socket in this process. A newly
#: forked zygote closes its copies, so no handler process holds a channel of
#: another server's.
_BOUNDARY_SOCKETS = weakref.WeakSet()

#: A coroutine function the worker calls for each message it receives.
Serve = Callable[[Dict[str, Any]], Awaitable[Dict[str, Any]]]


class HandlerProcessError(RuntimeError):
    """The isolated handler process could not be reached or failed mid-call."""


def encode_frame(message: Dict[str, Any]) -> bytes:
    """Return ``message`` as a length-prefixed JSON frame.

    Raises:
        TypeError: When the message is not JSON-serializable.
        ValueError: When it is larger than :data:`MAX_FRAME_BYTES`.
    """
    body = json.dumps(message, allow_nan=False).encode("utf-8")
    if len(body) > MAX_FRAME_BYTES:
        raise ValueError(f"message of {len(body)} bytes exceeds {MAX_FRAME_BYTES}")
    return _HEADER.pack(len(body)) + body


def _receive_exactly(sock: socket.socket, count: int) -> Optional[bytes]:
    """Read exactly ``count`` bytes, or return None at end of stream."""
    chunks = []
    remaining = count
    while remaining:
        chunk = sock.recv(min(remaining, 1 << 20))
        if not chunk:
            return None
        chunks.append(chunk)
        remaining -= len(chunk)
    return b"".join(chunks)


def receive_frame(sock: socket.socket) -> Optional[Dict[str, Any]]:
    """Read one frame from a blocking socket, or return None at end of stream.

    Raises:
        ValueError: When the frame is oversized or is not a JSON object.
    """
    header = _receive_exactly(sock, _HEADER.size)
    if header is None:
        return None
    (length,) = _HEADER.unpack(header)
    if length > MAX_FRAME_BYTES:
        raise ValueError(f"frame of {length} bytes exceeds {MAX_FRAME_BYTES}")
    body = _receive_exactly(sock, length)
    if body is None:
        return None
    message = json.loads(body.decode("utf-8"))
    if not isinstance(message, dict):
        raise ValueError("a handler process frame must be a JSON object")
    return message


def _prctl(option: int, value: int) -> None:
    """Call Linux ``prctl(option, value)``; a no-op on other systems."""
    if not sys.platform.startswith("linux"):
        return
    libc = ctypes.CDLL(ctypes.util.find_library("c") or None, use_errno=True)
    if libc.prctl(option, value, 0, 0, 0) != 0:
        error = ctypes.get_errno()
        raise OSError(error, f"prctl({option}, {value}) failed: {os.strerror(error)}")


class _Connection:
    """The boundary's end of one worker's socket, multiplexing concurrent calls.

    A daemon thread reads replies and completes the matching futures; when the
    worker's end closes, every call still waiting fails with
    :class:`HandlerProcessError`.

    Args:
        sock: The boundary's end of the worker's socket pair.
    """

    def __init__(self, sock: socket.socket):
        self._sock = sock
        self._lock = threading.Lock()
        self._send_lock = threading.Lock()
        self._pending: Dict[int, Future] = {}
        self._next_id = 0
        self.closed = False
        threading.Thread(target=self._read_replies, daemon=True,
                         name="schema-bound-handler-replies").start()

    def submit(self, request: Dict[str, Any]) -> Future:
        """Send ``request`` and return the future its reply completes.

        Raises:
            HandlerProcessError: When the worker is gone.
            TypeError: When the request is not JSON-serializable.
        """
        future: Future = Future()
        with self._lock:
            if self.closed:
                raise HandlerProcessError("the isolated tool handler process has exited")
            self._next_id += 1
            ident = self._next_id
            self._pending[ident] = future
        try:
            frame = encode_frame({**request, "id": ident})
        except (TypeError, ValueError):
            with self._lock:
                self._pending.pop(ident, None)
            raise
        try:
            with self._send_lock:
                self._sock.sendall(frame)
        except OSError as exc:
            self._fail(f"the isolated tool handler process is unreachable: {exc}")
        return future

    def _read_replies(self) -> None:
        """Complete each pending call's future with its reply until end of stream."""
        reason = "the isolated tool handler process exited during the call"
        try:
            while True:
                reply = receive_frame(self._sock)
                if reply is None:
                    break
                with self._lock:
                    future = self._pending.pop(reply.get("id"), None)
                if future is not None and not future.done():
                    future.set_result(reply)
        except (OSError, ValueError) as exc:
            reason = f"the isolated tool handler process sent an unreadable reply: {exc}"
        finally:
            self._fail(reason)

    def _fail(self, reason: str) -> None:
        """Close the connection and fail every call still waiting on it."""
        with self._lock:
            self.closed = True
            pending = list(self._pending.values())
            self._pending.clear()
        for future in pending:
            if not future.done():
                future.set_exception(HandlerProcessError(reason))
        try:
            self._sock.close()
        except OSError:
            pass


class HandlerProcess:
    """The boundary's handle on the isolated process its tool handlers run in.

    Constructing one forks the zygote (see the module docstring), so it must be
    constructed before the server receives its first request; nothing a later
    request carries is ever copied into the handler processes.

    Args:
        serve: The coroutine function each worker runs for every call message,
            in the worker's copy of the seal-time process. It returns the
            JSON-serializable reply.
    """

    def __init__(self, serve: Serve):
        _prctl(_PR_SET_DUMPABLE, 0)
        for stream in (sys.stdout, sys.stderr):
            try:
                stream.flush()
            except (AttributeError, OSError, ValueError):
                pass
        boundary_end, zygote_end = socket.socketpair()
        pid = os.fork()
        if pid == 0:
            status = 1
            try:
                boundary_end.close()
                _close_boundary_sockets()
                _run_zygote(zygote_end, serve)
                status = 0
            finally:
                os._exit(status)
        zygote_end.close()
        _BOUNDARY_SOCKETS.add(boundary_end)
        self._control = boundary_end
        self._spawn_lock = threading.Lock()
        self._connection: Optional[_Connection] = None
        self._sockets = [boundary_end]
        self._finalizer = weakref.finalize(self, _shut_down, self._sockets)
        self._live_connection()

    def _live_connection(self) -> _Connection:
        """Return the current worker connection, asking the zygote for one if needed.

        Raises:
            HandlerProcessError: When the zygote is gone or refuses.
        """
        with self._spawn_lock:
            connection = self._connection
            if connection is not None and not connection.closed:
                return connection
            try:
                self._control.sendall(_SPAWN_REQUEST)
                _, fds, _, _ = socket.recv_fds(self._control, 1, 1)
            except OSError as exc:
                raise HandlerProcessError(
                    f"the isolated tool handler zygote is unreachable: {exc}") from exc
            if not fds:
                raise HandlerProcessError("the isolated tool handler zygote has exited")
            sock = socket.socket(fileno=fds[0])
            _BOUNDARY_SOCKETS.add(sock)
            self._sockets.append(sock)
            self._connection = _Connection(sock)
            return self._connection

    async def call(self, request: Dict[str, Any]) -> Dict[str, Any]:
        """Run one call in the handler process and return its reply.

        Args:
            request: The JSON-serializable call message.

        Raises:
            HandlerProcessError: When the handler process cannot be reached or
                exits before replying.
        """
        loop = asyncio.get_running_loop()
        future = await loop.run_in_executor(
            None, lambda: self._live_connection().submit(request))
        return await asyncio.wrap_future(future)

    def close(self) -> None:
        """Shut down every socket to the handler processes; they then exit."""
        self._finalizer()


def _shut_down(sockets) -> None:
    """Shut down and close each socket, ignoring one that is already closed."""
    for sock in sockets:
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            sock.close()
        except OSError:
            pass


def _close_boundary_sockets() -> None:
    """Close this process's copies of every boundary socket (in a new zygote)."""
    for sock in list(_BOUNDARY_SOCKETS):
        try:
            sock.close()
        except OSError:
            pass


def _detach_standard_streams() -> None:
    """Point standard input at ``/dev/null`` and standard output at standard error.

    A stdio transport carries the client's requests on the boundary's standard
    input and its replies on standard output; a handler process holds neither.
    """
    devnull = os.open(os.devnull, os.O_RDWR)
    os.dup2(devnull, 0)
    os.close(devnull)
    os.dup2(2, 1)
    sys.stdin = open(os.devnull, "r")
    sys.stdout = sys.stderr


def _run_zygote(control: socket.socket, serve: Serve) -> None:
    """Fork a worker for every spawn request until the boundary closes ``control``."""
    _detach_standard_streams()
    signal.signal(signal.SIGCHLD, signal.SIG_IGN)
    while True:
        try:
            request = control.recv(1)
        except InterruptedError:
            continue
        if not request:
            return
        boundary_end, worker_end = socket.socketpair()
        pid = os.fork()
        if pid == 0:
            status = 1
            try:
                control.close()
                boundary_end.close()
                signal.signal(signal.SIGCHLD, signal.SIG_DFL)
                _run_worker(worker_end, serve)
                status = 0
            finally:
                os._exit(status)
        worker_end.close()
        socket.send_fds(control, [_SPAWN_REQUEST], [boundary_end.fileno()])
        boundary_end.close()


def _run_worker(sock: socket.socket, serve: Serve) -> None:
    """Serve call messages from ``sock`` on a fresh event loop until it closes."""
    asyncio.events._set_running_loop(None)
    asyncio.set_event_loop(None)
    asyncio.run(_serve_messages(sock, serve))


async def _serve_messages(sock: socket.socket, serve: Serve) -> None:
    """Read call messages and answer each one in its own task."""
    reader, writer = await asyncio.open_connection(sock=sock, limit=MAX_FRAME_BYTES)
    tasks = set()
    while True:
        try:
            header = await reader.readexactly(_HEADER.size)
            (length,) = _HEADER.unpack(header)
            if length > MAX_FRAME_BYTES:
                return
            message = json.loads((await reader.readexactly(length)).decode("utf-8"))
        except asyncio.IncompleteReadError:
            return
        task = asyncio.ensure_future(_answer(message, serve, writer))
        tasks.add(task)
        task.add_done_callback(tasks.discard)


async def _answer(message: Dict[str, Any], serve: Serve, writer: asyncio.StreamWriter) -> None:
    """Run ``serve`` for one message and write its reply."""
    ident = message.get("id")
    try:
        reply = dict(await serve(message))
    except Exception as exc:  # noqa: BLE001 - every failure becomes the call's error
        reply = {"error": f"{type(exc).__name__}: {exc}"}
    try:
        frame = encode_frame({**reply, "id": ident})
    except (TypeError, ValueError) as exc:
        frame = encode_frame({"id": ident, "error": f"the tool's reply is not JSON: {exc}"})
    writer.write(frame)
    await writer.drain()
