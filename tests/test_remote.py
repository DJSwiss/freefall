"""freefall remote: the touch page and API that drive the app on this computer
from a phone. Only the paired device gets in, and every request goes to the
running app's brain over the control socket, never to a session of its own."""

import json
import os
import threading
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer

import pytest

from freefall import remote

TOKEN = "t" * 43


class FakeBrain:
    def __init__(self):
        self.calls = []

    def __call__(self, op, timeout=None, **args):
        self.calls.append((op, args))
        if op == "tasks":
            return [
                {
                    "task_id": 7,
                    "title": "open mail",
                    "state": "done",
                    "outcome": "completed",
                    "notes": [],
                    "secret": "x",
                }
            ]
        if op == "run_task":
            return {"task_id": 8}
        if op == "observe":
            return {"jpeg": "/9j/AA==", "seq": 3, "label": "Working", "mode": "background", "tasks": []}
        if op == "act":
            return ["ok"]
        if op == "stop":
            return {"stopped": True}
        if op == "set_mode":
            if args["mode"] == "drive":
                raise remote.Refused("drive needs consent in the app")
            return {"mode": args["mode"]}
        raise AssertionError(op)


@pytest.fixture
def server():
    brain = FakeBrain()
    handler = type("H", (remote.Handler,), {"token": TOKEN, "guard": remote.Guard(), "call": staticmethod(brain)})
    httpd = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    t = threading.Thread(target=httpd.serve_forever, daemon=True)
    t.start()
    yield f"http://127.0.0.1:{httpd.server_address[1]}", brain
    httpd.shutdown()
    httpd.server_close()


def request(url, path, body=None, token=TOKEN):
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(url + path, data=data, method="GET" if body is None else "POST")
    if token:
        req.add_header("Authorization", "Bearer " + token)
    req.add_header("Content-Type", "application/json")
    try:
        with urllib.request.urlopen(req, timeout=5) as r:
            return r.status, r.headers, r.read()
    except urllib.error.HTTPError as e:
        return e.code, e.headers, e.read()


def test_the_page_is_public_but_carries_no_token(server):
    url, _ = server
    code, headers, body = request(url, "/", token=None)
    assert code == 200 and b"Freefall" in body and TOKEN.encode() not in body
    assert "frame-ancestors 'none'" in headers["Content-Security-Policy"]
    assert request(url, "/manifest.webmanifest", token=None)[0] == 200


def test_the_api_needs_the_pairing_token(server):
    url, brain = server
    assert request(url, "/api/tasks", token=None)[0] == 401
    assert request(url, "/api/tasks", token="wrong")[0] == 401
    assert request(url, "/api/task", {"text": "hi"}, token="wrong")[0] == 401
    assert brain.calls == [], "nothing reaches the brain without the token"


def test_wrong_tokens_lock_the_address_out(server):
    url, brain = server
    for _ in range(remote.MAX_BAD_TOKENS):
        request(url, "/api/tasks", token="nope")
    assert request(url, "/api/tasks")[0] == 429, "even the right token waits after a guessing run"
    assert brain.calls == []


def test_tasks_tap_stop_and_mode_go_to_the_running_brain(server):
    url, brain = server
    code, _, body = request(url, "/api/tasks")
    assert code == 200 and json.loads(body) == [
        {"task_id": 7, "title": "open mail", "state": "done", "outcome": "completed", "notes": []}
    ]
    assert json.loads(request(url, "/api/task", {"text": "  open mail ", "mode": "guide"})[2]) == {"task_id": 8}
    assert brain.calls[-1] == ("run_task", {"text": "open mail", "mode": "guide", "provider": None, "decider": None})
    request(url, "/api/tap", {"x": 10.4, "y": 20.6})
    assert brain.calls[-1] == ("act", {"lines": ["click 10 21"]})
    request(url, "/api/tap", {"x": 1, "y": 2, "double": True})
    assert brain.calls[-1] == ("act", {"lines": ["double 1 2"]})
    assert json.loads(request(url, "/api/stop", {})[2]) == {"stopped": True}
    code, _, body = request(url, "/api/mode", {"mode": "drive"})
    assert code == 400 and "consent" in json.loads(body)["error"]
    code, headers, body = request(url, "/api/screen")
    assert code == 200 and headers["Content-Type"] == "image/jpeg" and body.startswith(b"\xff\xd8")
    assert headers["X-Freefall-Mode"] == "background"


@pytest.mark.parametrize(
    "path,body",
    [
        ("/api/task", {"text": ""}),
        ("/api/task", {"text": "x" * (remote.MAX_TEXT + 1)}),
        ("/api/task", {"text": "hi", "mode": "god"}),
        ("/api/tap", {"x": "1", "y": 2}),
        ("/api/tap", {"x": True, "y": 2}),
        ("/api/tap", {"x": -1, "y": 2}),
        ("/api/mode", {"mode": "fast"}),
    ],
)
def test_bad_requests_never_reach_the_brain(server, path, body):
    url, brain = server
    assert request(url, path, body)[0] == 400
    assert brain.calls == []


def test_without_the_app_it_says_so(monkeypatch, tmp_path):
    monkeypatch.setenv("HOME", str(tmp_path))
    monkeypatch.setenv("FREEFALL_PORT", "65001")
    with pytest.raises(remote.NotRunning):
        remote.control_call("tasks")


def test_the_token_is_kept_private_and_renewable(tmp_path):
    a = remote.load_token(tmp_path / "data")
    assert len(a) >= 32 and remote.load_token(tmp_path / "data") == a
    if os.name != "nt":  # Windows has no POSIX mode bits; the profile folder guards it
        assert (tmp_path / "data" / remote.TOKEN_FILE).stat().st_mode & 0o077 == 0
    assert remote.load_token(tmp_path / "data", renew=True) != a


def test_listen_addresses():
    assert remote.parse_listen("0.0.0.0:8767") == ("0.0.0.0", 8767)
    assert remote.parse_listen("[::1]:9000") == ("::1", 9000)
    for bad in ("localhost:80", "1.2.3.4", "1.2.3.4:0", "1.2.3.4:x"):
        with pytest.raises(ValueError):
            remote.parse_listen(bad)
