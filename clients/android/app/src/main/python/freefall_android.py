"""The Freefall brain inside the Android app.

The app (Brain.kt) calls `start` once it has the settings: the brain then
serves the app's session on a free loopback port, in a thread of its own,
until `stop`. Keys come in as environment variables, as on every other
platform (config.py); they are never written to disk here.
"""

from __future__ import annotations

import asyncio
import os
import socket
import threading
import traceback

_state: dict = {"thread": None, "loop": None, "task": None, "port": 0, "error": ""}

# Every variable `start` may set, so a key removed in the app is also gone
# from the next brain.
_MANAGED = (
    "FREEFALL_PROVIDER",
    "FREEFALL_DECIDER",
    "FREEFALL_STT",
    "FREEFALL_STT_LANGUAGE",
    "OPENAI_API_KEY",
    "ANTHROPIC_API_KEY",
    "GEMINI_API_KEY",
    "OPENROUTER_API_KEY",
    "DEEPSEEK_API_KEY",
    "AI_GATEWAY_API_KEY",
    "OPENAI_COMPATIBLE_API_KEY",
    "OLLAMA_API_KEY",
)


def _free_port() -> int:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def start(home: str, owner_token: str, settings) -> int:
    """Start the brain; returns its port. `settings` maps environment names
    (FREEFALL_PROVIDER, ANTHROPIC_API_KEY, ...) to values; empty values unset."""
    stop()
    os.environ["HOME"] = home
    os.environ.setdefault("TMPDIR", os.path.join(home, "tmp"))
    os.makedirs(os.environ["TMPDIR"], exist_ok=True)
    for name in _MANAGED:
        os.environ.pop(name, None)
    for name in settings.keySet() if hasattr(settings, "keySet") else settings:
        value = settings.get(name)
        name, value = str(name), "" if value is None else str(value)
        if name in _MANAGED and value:
            os.environ[name] = value
    # The brain pops it at start and then serves only this app (server/__init__.py).
    os.environ["FREEFALL_OWNER_TOKEN"] = owner_token

    from freefall.config import load_config
    from freefall.server import serve

    cfg = load_config()
    port = _free_port()
    ready = threading.Event()
    _state.update(port=port, error="")

    def run():
        loop = asyncio.new_event_loop()
        asyncio.set_event_loop(loop)
        _state["loop"] = loop
        task = loop.create_task(serve("127.0.0.1", port, cfg))
        _state["task"] = task
        loop.call_soon(ready.set)
        try:
            loop.run_until_complete(task)
        except asyncio.CancelledError:
            pass
        except BaseException:
            _state["error"] = traceback.format_exc(limit=6)
        finally:
            ready.set()
            loop.close()
            _state.update(loop=None, task=None)

    t = threading.Thread(target=run, name="freefall-brain", daemon=True)
    _state["thread"] = t
    t.start()
    ready.wait(10)
    return port


def stop() -> None:
    loop, task, t = _state["loop"], _state["task"], _state["thread"]
    if loop is not None and task is not None:
        loop.call_soon_threadsafe(task.cancel)
    if t is not None:
        t.join(5)
    _state.update(thread=None)


def error() -> str:
    """The traceback of a brain that stopped by itself; "" while it runs."""
    return _state["error"]


def running() -> bool:
    t = _state["thread"]
    return t is not None and t.is_alive()
