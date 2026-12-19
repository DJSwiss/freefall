"""Remote: drive the Freefall on this computer from a phone or tablet.

`freefall remote` serves a touch page (an installable web app, for iPhone,
iPad and Android alike) and a small JSON API. Both talk to the brain that
the Freefall app on this computer started, through the same control socket
as `freefall mcp`: a remote task is an outside task (origin model), runs in
the app's current mode and goes through the same safety checks and
confirmations, which the user answers on this computer.

Nothing runs without the running app: there is no fallback session here.

Access needs the pairing token (32 random bytes, kept in the data folder,
`--new-token` replaces it). It travels in the pairing link's fragment, which
browsers never send, and then as a Bearer header. The server listens on
loopback unless the user names another address (`--listen 0.0.0.0:8767`);
on a network, `--cert` and `--key` serve HTTPS, which a browser also needs
before it lets the page use the microphone.
"""

from __future__ import annotations

import base64
import hmac
import ipaddress
import json
import os
import secrets
import socket
import ssl
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

DEFAULT_LISTEN = "127.0.0.1:8767"
TOKEN_FILE = "remote-token"
MAX_BODY = 16 * 1024
MAX_TEXT = 2000
MODES = ("dry-run", "background", "drive", "guide")
# Wrong tokens per client address and minute before it is refused for a while.
MAX_BAD_TOKENS = 10
CONTROL_TIMEOUT_S = 60.0


class NotRunning(RuntimeError):
    """No Freefall app is connected to a brain on this computer."""


class Refused(ValueError):
    """The brain refused the request; the message is the brain's."""


def _brain_port() -> int:
    return int(os.getenv("FREEFALL_PORT", "8765"))


def control_call(op: str, timeout: float = CONTROL_TIMEOUT_S, **args):
    """One request on the brain's control socket. Never starts a session of its own."""
    from .server import socket_path

    path = socket_path(_brain_port())
    request = dict(op=op, **args)
    try:
        if sys.platform == "win32":
            endpoint = json.loads(Path(path).read_text(encoding="utf-8"))
            request["token"] = str(endpoint["token"])
            sock = socket.create_connection(("127.0.0.1", int(endpoint["port"])), timeout=5)
        else:
            sock = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            sock.settimeout(5)
            sock.connect(str(path))
    except (OSError, ValueError, KeyError, TypeError) as exc:
        raise NotRunning("Freefall is not running on this computer: open the Freefall app first") from exc
    try:
        sock.settimeout(timeout)
        sock.sendall(json.dumps(request).encode() + b"\n")
        buf = bytearray()
        while not buf.endswith(b"\n"):
            chunk = sock.recv(1 << 16)
            if not chunk:
                break
            buf += chunk
            if len(buf) > 64 << 20:
                raise Refused("answer too large")
    except OSError as exc:
        raise NotRunning("the brain did not answer") from exc
    finally:
        sock.close()
    try:
        response = json.loads(buf)
    except ValueError as exc:
        raise NotRunning("the brain did not answer") from exc
    if response.get("offline"):
        raise NotRunning("the Freefall app is not connected to its brain")
    if "error" in response:
        raise Refused(str(response["error"]))
    return response.get("value")


def load_token(data_dir: Path, renew: bool = False) -> str:
    """The pairing token, made on first use and kept private in the data folder."""
    data_dir.mkdir(mode=0o700, parents=True, exist_ok=True)
    path = data_dir / TOKEN_FILE
    if not renew:
        try:
            token = path.read_text(encoding="ascii").strip()
            if len(token) >= 32:
                return token
        except (OSError, UnicodeError):
            pass
    token = secrets.token_urlsafe(32)
    fd = os.open(path, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w", encoding="ascii") as fh:
        fh.write(token + "\n")
    return token


def parse_listen(value: str) -> tuple[str, int]:
    host, _, port = value.rpartition(":")
    host = host.strip("[]") or "127.0.0.1"
    try:
        ipaddress.ip_address(host)
        number = int(port)
    except ValueError as exc:
        raise ValueError(f"--listen needs ADDRESS:PORT, e.g. 0.0.0.0:8767 (got {value!r})") from exc
    if not 0 < number < 65536:
        raise ValueError(f"port must be 1-65535 (got {number})")
    return host, number


def lan_addresses() -> list[str]:
    """This computer's addresses a phone on the same network can reach (best effort)."""
    found: list[str] = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("192.0.2.1", 9))  # TEST-NET: nothing is sent
            found.append(s.getsockname()[0])
    except OSError:
        pass
    return [a for a in found if not a.startswith("127.")]


class Guard:
    """Wrong-token counting per client address."""

    def __init__(self):
        self.lock = threading.Lock()
        self.bad: dict[str, list[float]] = {}

    def blocked(self, addr: str) -> bool:
        now = time.monotonic()
        with self.lock:
            hits = [t for t in self.bad.get(addr, []) if now - t < 60]
            self.bad[addr] = hits
            return len(hits) >= MAX_BAD_TOKENS

    def wrong(self, addr: str) -> None:
        with self.lock:
            self.bad.setdefault(addr, []).append(time.monotonic())


def _task_view(t: dict) -> dict:
    keep = ("task_id", "title", "state", "outcome", "notes", "origin")
    return {k: t[k] for k in keep if k in t}


class Handler(BaseHTTPRequestHandler):
    server_version = "FreefallRemote/1"
    token = ""
    guard = Guard()
    call = staticmethod(control_call)

    def log_message(self, fmt, *args):  # no request log: paths and bodies stay private
        pass

    # ---- plumbing ----

    def _send(self, code: int, body: bytes, kind: str, cache: bool = False):
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "max-age=300" if cache else "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        self.send_header("X-Frame-Options", "DENY")
        if kind.startswith("text/html"):
            self.send_header(
                "Content-Security-Policy",
                "default-src 'self'; img-src 'self' blob: data:; style-src 'unsafe-inline'; "
                "script-src 'unsafe-inline'; connect-src 'self'; frame-ancestors 'none'",
            )
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(body)

    def _json(self, code: int, value) -> None:
        self._send(code, json.dumps(value).encode(), "application/json; charset=utf-8")

    def _authorized(self) -> bool:
        addr = self.client_address[0]
        if self.guard.blocked(addr):
            self._json(429, {"error": "too many wrong tokens; wait a minute"})
            return False
        header = self.headers.get("Authorization", "")
        presented = header[7:].strip() if header.startswith("Bearer ") else ""
        if presented and hmac.compare_digest(presented.encode(), self.token.encode()):
            return True
        self.guard.wrong(addr)
        self._json(401, {"error": "pair this device again: open the link freefall remote printed"})
        return False

    def _body(self) -> dict:
        try:
            length = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            length = -1
        if not 0 <= length <= MAX_BODY:
            raise Refused("request too large")
        raw = self.rfile.read(length) if length else b"{}"
        try:
            value = json.loads(raw or b"{}")
        except ValueError as exc:
            raise Refused("not JSON") from exc
        if not isinstance(value, dict):
            raise Refused("expected a JSON object")
        return value

    def _api(self, fn) -> None:
        if not self._authorized():
            return
        try:
            self._json(200, fn())
        except NotRunning as exc:
            self._json(503, {"error": str(exc)})
        except Refused as exc:
            self._json(400, {"error": str(exc)})
        except Exception:
            self._json(500, {"error": "remote request failed"})

    # ---- routes ----

    def do_HEAD(self):
        self.do_GET()

    def do_GET(self):
        path = urlsplit(self.path).path
        if path in ("/", "/index.html"):
            return self._send(200, PAGE.encode(), "text/html; charset=utf-8")
        if path == "/manifest.webmanifest":
            return self._send(200, json.dumps(MANIFEST).encode(), "application/manifest+json", cache=True)
        if path == "/icon.svg":
            return self._send(200, ICON.encode(), "image/svg+xml", cache=True)
        if path == "/api/tasks":
            return self._api(lambda: [_task_view(t) for t in self.call("tasks")])
        if path.startswith("/api/task/"):
            try:
                task_id = int(path.rsplit("/", 1)[1])
                if not 0 < task_id < 2**53:
                    raise ValueError
            except ValueError:
                return self._json(404, {"error": "unknown task"})
            return self._api(lambda: _task_view(self.call("task_status", id=task_id)))
        if path == "/api/screen":
            if not self._authorized():
                return
            try:
                seen = self.call("observe")
                jpeg = base64.b64decode(seen.pop("jpeg"))
            except NotRunning as exc:
                return self._json(503, {"error": str(exc)})
            except (Refused, KeyError, ValueError, TypeError) as exc:
                return self._json(400, {"error": str(exc) or "no screen"})
            self.send_response(200)
            self.send_header("Content-Type", "image/jpeg")
            self.send_header("Content-Length", str(len(jpeg)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Freefall-Label", str(seen.get("label", ""))[:80].encode("ascii", "replace").decode())
            self.send_header("X-Freefall-Mode", str(seen.get("mode", "")))
            self.end_headers()
            self.wfile.write(jpeg)
            return
        self._json(404, {"error": "not found"})

    def do_POST(self):
        path = urlsplit(self.path).path
        if path == "/api/task":

            def run():
                body = self._body()
                text = body.get("text")
                if not isinstance(text, str) or not text.strip():
                    raise Refused("say what to do")
                if len(text) > MAX_TEXT:
                    raise Refused("that is too long")
                mode = body.get("mode")
                if mode is not None and mode not in MODES:
                    raise Refused("unknown mode")
                return self.call("run_task", text=text.strip(), mode=mode, provider=None, decider=None)

            return self._api(run)
        if path == "/api/stop":
            return self._api(lambda: self.call("stop", timeout=10))
        if path == "/api/mode":

            def mode():
                m = self._body().get("mode")
                if m not in MODES:
                    raise Refused("unknown mode")
                return self.call("set_mode", mode=m)

            return self._api(mode)
        if path == "/api/tap":

            def tap():
                body = self._body()
                x, y = body.get("x"), body.get("y")
                if not all(isinstance(v, (int, float)) and not isinstance(v, bool) for v in (x, y)):
                    raise Refused("x and y are numbers")
                if not (0 <= x < 20000 and 0 <= y < 20000):
                    raise Refused("outside the screen")
                verb = "double" if body.get("double") is True else "click"
                return self.call("act", lines=[f"{verb} {round(x)} {round(y)}"])

            return self._api(tap)
        self._json(404, {"error": "not found"})


def _say(line: str) -> None:
    print(line, flush=True)


def serve(listen: str, token: str, cert: str | None = None, key: str | None = None, out=_say):
    host, port = parse_listen(listen)
    handler = type("RemoteHandler", (Handler,), {"token": token, "guard": Guard()})
    family = socket.AF_INET6 if ":" in host else socket.AF_INET
    server_cls = type("RemoteServer", (ThreadingHTTPServer,), {"address_family": family, "daemon_threads": True})
    httpd = server_cls((host, port), handler)
    scheme = "http"
    if cert:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(cert, key)
        httpd.socket = ctx.wrap_socket(httpd.socket, server_side=True)
        scheme = "https"
    bound = httpd.server_address[1]
    hosts = lan_addresses() if host in ("0.0.0.0", "::") else [host]
    out(f"Freefall remote listening on {scheme}://{host}:{bound}")
    for h in hosts or ["127.0.0.1"]:
        shown = f"[{h}]" if ":" in h else h
        out(f"  pair a phone: open {scheme}://{shown}:{bound}/#t={token}")
    out("  then use Share > Add to Home Screen. The link is the key: share it with no one.")
    if scheme == "http" and host not in ("127.0.0.1", "::1"):
        out("  note: plain HTTP on a network. Anyone on it can read the pairing token in transit;")
        out("  use --cert and --key on a network you do not trust. The microphone needs HTTPS.")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()


def cmd_remote(args) -> int:
    from .config import load_config

    cfg = load_config()
    if bool(args.cert) != bool(args.key):
        print("error: --cert and --key go together", file=sys.stderr)
        return 2
    token = load_token(Path(cfg.data_dir).expanduser(), renew=args.new_token)
    try:
        serve(args.listen, token, args.cert, args.key)
    except (ValueError, OSError, ssl.SSLError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    return 0


MANIFEST = {
    "name": "Freefall Remote",
    "short_name": "Freefall",
    "start_url": "/",
    "display": "standalone",
    "background_color": "#111111",
    "theme_color": "#ff6a00",
    "icons": [{"src": "/icon.svg", "sizes": "any", "type": "image/svg+xml", "purpose": "any"}],
}

ICON = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 108 108"><rect width="108" height="108" rx="24" fill="#ff6a00"/><path fill="#fff" d="M54 24C54 24 36 46 36 61a18 18 0 0 0 36 0C72 46 54 24 54 24z"/></svg>"""

PAGE = r"""<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover">
<meta name="apple-mobile-web-app-capable" content="yes">
<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent">
<meta name="apple-mobile-web-app-title" content="Freefall">
<meta name="theme-color" content="#ff6a00">
<link rel="manifest" href="/manifest.webmanifest">
<link rel="icon" href="/icon.svg">
<link rel="apple-touch-icon" href="/icon.svg">
<title>Freefall Remote</title>
<style>
:root{color-scheme:light dark;--bg:#f4f4f5;--card:#fff;--fg:#111;--mut:#666;--acc:#ff6a00;--red:#d92d20}
@media(prefers-color-scheme:dark){:root{--bg:#111;--card:#1c1c1e;--fg:#f2f2f2;--mut:#999}}
*{box-sizing:border-box;-webkit-tap-highlight-color:transparent}
body{margin:0;font:16px/1.4 -apple-system,system-ui,Segoe UI,Roboto,sans-serif;background:var(--bg);color:var(--fg);
padding:max(12px,env(safe-area-inset-top)) 12px max(16px,env(safe-area-inset-bottom))}
h1{font-size:22px;margin:4px 0 2px}.mut{color:var(--mut);font-size:13px}
.card{background:var(--card);border-radius:16px;padding:12px;margin:12px 0}
textarea{width:100%;min-height:84px;font:inherit;border-radius:12px;border:1px solid #8884;padding:10px;background:transparent;color:inherit;resize:vertical}
.row{display:flex;gap:8px;align-items:center;margin-top:8px}
button{font:inherit;border:0;border-radius:12px;padding:12px 16px;background:#8882;color:inherit;min-height:48px}
button.go{background:var(--acc);color:#fff;flex:1;font-weight:600}
button.stop{background:var(--red);color:#fff;width:100%;font-weight:700;font-size:18px}
select{font:inherit;border-radius:10px;padding:8px;background:transparent;color:inherit;border:1px solid #8884}
#screen{width:100%;border-radius:12px;display:none;touch-action:manipulation}
.task{padding:8px 0;border-top:1px solid #8883}.task:first-child{border-top:0}
.badge{font-size:12px;padding:2px 8px;border-radius:99px;background:#8883;margin-left:6px}
#msg{min-height:20px}
</style>
</head>
<body>
<h1>Freefall</h1>
<div class="mut" id="sub"></div>
<div class="card">
  <textarea id="text"></textarea>
  <div class="row">
    <button id="mic" aria-label="mic">🎤</button>
    <button class="go" id="send"></button>
  </div>
  <div class="row"><span class="mut" id="modeL"></span>
    <select id="mode"><option value="">–</option><option value="dry-run"></option><option value="background"></option><option value="drive"></option><option value="guide"></option></select>
  </div>
  <div class="mut" id="msg"></div>
</div>
<button class="stop" id="stop"></button>
<div class="card">
  <div class="row" style="margin:0"><b id="screenH" style="flex:1"></b><button id="live"></button></div>
  <img id="screen" alt="">
  <div class="mut" id="tapHint"></div>
</div>
<div class="card"><b id="tasksH"></b><div id="tasks"></div></div>
<script>
"use strict";
const de=(navigator.language||"").toLowerCase().startsWith("de");
const T=de?{sub:"Fernbedienung für Freefall auf deinem Rechner",ph:"Was soll Freefall tun? z. B. Öffne den Kalender und zeig mir morgen",send:"Los",stop:"Stopp",mode:"Modus:",m:{"dry-run":"Probelauf","background":"Hintergrund","drive":"Ausführen","guide":"Erklären"},screen:"Bildschirm",live:"Live an",liveOff:"Live aus",tap:"Tippen auf das Bild klickt dort (nach den Sicherheitsregeln).",tasks:"Aufgaben",sent:"Gesendet.",pair:"Nicht gekoppelt: öffne den Link, den »freefall remote« ausgibt.",stopped:"Gestoppt.",nomic:"Diktieren: Mikrofon auf der Tastatur nutzen (Spracheingabe im Browser braucht HTTPS).",st:{active:"läuft",queued:"wartet",done:"fertig",stopped:"gestoppt"},oc:{needs_input:"braucht dich",completed:"erledigt",stopped:"gestoppt"}}
:{sub:"Remote for Freefall on your computer",ph:"What should Freefall do? e.g. open Calendar and show me tomorrow",send:"Go",stop:"Stop",mode:"Mode:",m:{"dry-run":"Dry run","background":"Background","drive":"Drive","guide":"Guide"},screen:"Screen",live:"Live on",liveOff:"Live off",tap:"Tapping the picture clicks there (safety rules apply).",tasks:"Tasks",sent:"Sent.",pair:"Not paired: open the link that \"freefall remote\" printed.",stopped:"Stopped.",nomic:"To dictate, use the keyboard's microphone (in-browser speech needs HTTPS).",st:{active:"running",queued:"queued",done:"done",stopped:"stopped"},oc:{needs_input:"needs you",completed:"completed",stopped:"stopped"}};
const $=id=>document.getElementById(id);
$("sub").textContent=T.sub;$("text").placeholder=T.ph;$("send").textContent=T.send;$("stop").textContent=T.stop;
$("modeL").textContent=T.mode;$("screenH").textContent=T.screen;$("live").textContent=T.live;$("tasksH").textContent=T.tasks;
for(const o of $("mode").options){if(o.value)o.textContent=T.m[o.value];}
const h=new URLSearchParams(location.hash.slice(1));
if(h.get("t")){localStorage.setItem("ff_token",h.get("t"));history.replaceState(null,"",location.pathname);}
const token=()=>localStorage.getItem("ff_token")||"";
const msg=t=>{$("msg").textContent=t||"";};
async function api(path,body){
  const r=await fetch(path,{method:body===undefined?"GET":"POST",headers:{"Authorization":"Bearer "+token(),"Content-Type":"application/json"},body:body===undefined?undefined:JSON.stringify(body),cache:"no-store"});
  if(r.status===401){msg(T.pair);throw new Error("401");}
  if(path==="/api/screen"&&r.ok)return r;
  const v=await r.json().catch(()=>({}));
  if(!r.ok){msg(v.error||r.statusText);throw new Error(v.error||"error");}
  return v;
}
if(!token())msg(T.pair);
$("send").onclick=async()=>{
  const text=$("text").value.trim();if(!text)return;
  const mode=$("mode").value||undefined;
  try{await api("/api/task",{text,mode});$("text").value="";msg(T.sent);refresh();}catch(e){}
};
$("stop").onclick=async()=>{try{await api("/api/stop",{});msg(T.stopped);refresh();}catch(e){}};
$("mode").onchange=async()=>{const m=$("mode").value;if(m){try{await api("/api/mode",{mode:m});}catch(e){}}};
const SR=window.SpeechRecognition||window.webkitSpeechRecognition;
$("mic").onclick=()=>{
  if(!SR||!window.isSecureContext){msg(T.nomic);$("text").focus();return;}
  const r=new SR();r.lang=navigator.language||"en-US";r.interimResults=false;
  r.onresult=e=>{$("text").value=e.results[0][0].transcript;$("send").click();};
  r.onerror=()=>msg(T.nomic);r.start();
};
let live=false,timer=null,url=null;
async function shot(){
  try{const r=await api("/api/screen");const b=await r.blob();
    if(url)URL.revokeObjectURL(url);url=URL.createObjectURL(b);$("screen").src=url;$("screen").style.display="block";
    $("tapHint").textContent=T.tap;}catch(e){}
  if(live)timer=setTimeout(shot,1500);
}
$("live").onclick=()=>{live=!live;$("live").textContent=live?T.liveOff:T.live;clearTimeout(timer);if(live)shot();};
$("screen").addEventListener("click",async e=>{
  const im=$("screen"),b=im.getBoundingClientRect();
  const x=(e.clientX-b.left)*im.naturalWidth/b.width,y=(e.clientY-b.top)*im.naturalHeight/b.height;
  try{await api("/api/tap",{x,y});setTimeout(shot,400);}catch(e){}
});
function esc(s){const d=document.createElement("div");d.textContent=String(s);return d.innerHTML;}
async function refresh(){
  try{const ts=await api("/api/tasks");
    $("tasks").innerHTML=ts.slice().reverse().slice(0,20).map(t=>{
      const notes=Array.isArray(t.notes)?t.notes.join(" · "):(t.notes||"");
      const st=t.outcome?(T.oc[t.outcome]||t.outcome):(T.st[t.state]||t.state);
      return '<div class="task">'+esc(t.title)+'<span class="badge">'+esc(st)+'</span>'+(notes?'<div class="mut">'+esc(notes)+'</div>':'')+'</div>';
    }).join("");
  }catch(e){}
}
refresh();setInterval(()=>{if(!document.hidden)refresh();},2500);
</script>
</body>
</html>
"""
