"""Launch gate: a process that starts with this directory on ``PYTHONPATH``
serves MCP tools only through a sealed ``SchemaBoundMCP``.

Python imports ``sitecustomize`` at interpreter startup from the first
``sys.path`` entry that has one, and ``PYTHONPATH`` entries precede the
installed packages. A process launched with this directory on ``PYTHONPATH``
(the ar-manager image sets it, as do the test harnesses that start servers)
therefore runs this module before the server module, whether or not that
module ever imports ``schema_bound``. A server launched without it is gated
only by its own use of ``SchemaBoundMCP``.

It does not import the MCP SDK itself: most processes never load it. Instead
:class:`SchemaBoundLaunchGate` waits on ``sys.meta_path`` for the FastMCP server
module and, once that module has executed, wraps each of ``FastMCP``'s serving
entry points (:data:`SERVING_ENTRY_POINTS`). A wrapped entry point raises
:class:`UnboundServerError` unless the instance is a ``SchemaBoundMCP`` from the
``schema_bound`` module beside this file and is in that module's registry of
sealed servers, so a server module built on plain FastMCP exits non-zero instead
of serving. Class attributes such as ``__schema_bound__`` or ``sealed`` are not
trusted: any class can declare them. The wrapper does not expose the original
entry point as ``__wrapped__``.

A ``sitecustomize`` this module shadows (one in the virtualenv, say) is not
run; the MCP virtualenvs in this repository do not have one.
"""

import importlib.abc
import importlib.machinery
import os
import sys

#: The SDK module that defines ``FastMCP``.
GATED_MODULE = "mcp.server.fastmcp.server"

#: The shared module whose ``SchemaBoundMCP`` class and sealed-server registry
#: the gate trusts: the one in this directory, and no other.
SCHEMA_BOUND_MODULE = "schema_bound"
SCHEMA_BOUND_PATH = os.path.realpath(
    os.path.join(os.path.dirname(os.path.abspath(__file__)), "schema_bound.py"))

#: The ``FastMCP`` methods that start serving or build a serving app.
SERVING_ENTRY_POINTS = (
    "run",
    "run_stdio_async",
    "run_sse_async",
    "run_streamable_http_async",
    "sse_app",
    "streamable_http_app",
)


class UnboundServerError(RuntimeError):
    """A FastMCP server that is not a sealed ``SchemaBoundMCP`` tried to serve."""


def require_schema_bound(server) -> None:
    """Refuse ``server`` unless it is a sealed ``SchemaBoundMCP``.

    The class is checked against the ``SchemaBoundMCP`` of the ``schema_bound``
    module loaded from this directory, and sealing against that module's
    registry of sealed servers, so neither can be claimed by declaring an
    attribute.

    Args:
        server: The FastMCP instance about to serve.

    Raises:
        UnboundServerError: When the server is not a ``SchemaBoundMCP`` from the
            shared module, or that module has not recorded it as sealed.
    """
    module = _shared_schema_bound_module()
    if module is None or not isinstance(server, module.SchemaBoundMCP):
        raise UnboundServerError(
            f"{type(server).__module__}.{type(server).__qualname__} is not a "
            "SchemaBoundMCP; every MCP server in this repository builds its tools "
            "on tools/mcp/common/schema_bound.py")
    if server not in module._SEALED_SERVERS:
        raise UnboundServerError(f"{server.name}: refusing to serve before seal()")


def _shared_schema_bound_module():
    """Return the loaded ``schema_bound`` module when it is the one beside this file."""
    module = sys.modules.get(SCHEMA_BOUND_MODULE)
    location = getattr(module, "__file__", None)
    if not location or os.path.realpath(location) != SCHEMA_BOUND_PATH:
        return None
    return module


def gate_fastmcp(fastmcp_class) -> None:
    """Wrap each serving entry point of ``fastmcp_class`` with the gate.

    Args:
        fastmcp_class: The SDK's ``FastMCP`` class.
    """
    for name in SERVING_ENTRY_POINTS:
        original = getattr(fastmcp_class, name, None)
        if original is None or getattr(original, "__schema_bound_gate__", False):
            continue
        setattr(fastmcp_class, name, _gated(original))


def _gated(original):
    """Return ``original`` behind :func:`require_schema_bound`.

    The wrapper copies the original's name and documentation but, unlike
    ``functools.wraps``, sets no ``__wrapped__`` that would hand the ungated
    entry point back to a caller.
    """
    if _is_coroutine_function(original):
        async def gated_async(self, *args, **kwargs):
            require_schema_bound(self)
            return await original(self, *args, **kwargs)
        return _named_like(gated_async, original)

    def gated(self, *args, **kwargs):
        require_schema_bound(self)
        return original(self, *args, **kwargs)
    return _named_like(gated, original)


def _named_like(wrapper, original):
    """Give ``wrapper`` the identity of ``original`` and mark it as gated."""
    for attribute in ("__module__", "__name__", "__qualname__", "__doc__"):
        setattr(wrapper, attribute, getattr(original, attribute, None))
    wrapper.__schema_bound_gate__ = True
    return wrapper


def _is_coroutine_function(fn) -> bool:
    """Return True when ``fn`` is declared ``async def``."""
    import inspect
    return inspect.iscoroutinefunction(fn)


class _GatingLoader(importlib.abc.Loader):
    """Loads the FastMCP server module through its own loader, then gates it.

    Args:
        loader: The loader the import system found for the module.
    """

    def __init__(self, loader):
        self._loader = loader

    def create_module(self, spec):
        """Delegate module creation to the wrapped loader."""
        return self._loader.create_module(spec)

    def exec_module(self, module):
        """Execute the module, then gate its ``FastMCP`` class."""
        self._loader.exec_module(module)
        gate_fastmcp(module.FastMCP)

    def __getattr__(self, name):
        return getattr(self._loader, name)


class SchemaBoundLaunchGate(importlib.abc.MetaPathFinder):
    """Finds the FastMCP server module through the other finders and gates it."""

    def find_spec(self, fullname, path, target=None):
        """Return the module's spec with a gating loader, for the gated module only."""
        if fullname != GATED_MODULE:
            return None
        spec = importlib.machinery.PathFinder.find_spec(fullname, path, target)
        if spec is None or spec.loader is None:
            return spec
        spec.loader = _GatingLoader(spec.loader)
        return spec


def install() -> None:
    """Install the gate, or gate ``FastMCP`` now when it is already imported."""
    module = sys.modules.get(GATED_MODULE)
    if module is not None:
        gate_fastmcp(module.FastMCP)
        return
    if not any(isinstance(finder, SchemaBoundLaunchGate) for finder in sys.meta_path):
        sys.meta_path.insert(0, SchemaBoundLaunchGate())


install()
