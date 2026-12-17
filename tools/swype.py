#!/usr/bin/env python3
"""Swype remote: lets an agent on another computer control a phone running Swype.

Freefall-style tools over a free relay (https://ntfy.sh by default). Both sides connect outward over
HTTPS; the phone needs no open port. Every message is gzip + AES-256-GCM sealed with a key derived from
the pair code shown in Swype, so the relay only sees random topic names and ciphertext.

  swype.py pair                 read the pair code from stdin (never from argv) and save it, mode 600
  swype.py ping | observe | status | stop
  swype.py run "open WhatsApp" [--wait 60]
  swype.py mcp                  MCP server on stdio: swype_observe, swype_run_task, swype_task_status,
                                swype_stop_task, swype_ping
  swype.py sim-phone [--seconds 120]   fake phone for testing the relay without a device

Config: ~/.config/swype/pair.json  ({"code": "...", "relay": "https://ntfy.sh"}), or SWYPE_PAIR_CODE / SWYPE_RELAY.
Needs: python3 and the 'cryptography' package.
"""
import argparse, base64, gzip, hashlib, json, os, sys, threading, time, urllib.request, uuid

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

AAD = b"swype-relay-v1"
CHUNK = 3000
DEFAULT_RELAY = "https://ntfy.sh"
CONF = os.path.expanduser("~/.config/swype/pair.json")


def _h(s):
    return hashlib.sha256(s.encode()).digest()


def command_topic(code):
    return "swype-" + _h("swype-cmd:" + code.strip()).hex()[:32]


def reply_topic(code):
    return "swype-" + _h("swype-reply:" + code.strip()).hex()[:32]


def seal(code, plain, iv=None):
    iv = iv or os.urandom(12)
    ct = AESGCM(_h("swype-key:" + code.strip())).encrypt(iv, gzip.compress(plain.encode()), AAD)
    return base64.b64encode(iv + ct).decode()


def open_sealed(code, sealed):
    try:
        raw = base64.b64decode(sealed.strip())
        return gzip.decompress(AESGCM(_h("swype-key:" + code.strip())).decrypt(raw[:12], raw[12:], AAD)).decode()
    except Exception:
        return None


def frames(msg_id, sealed):
    pieces = [sealed[i:i + CHUNK] for i in range(0, len(sealed), CHUNK)] or [""]
    return ["s1|%s|%d|%d|%s" % (msg_id, i, len(pieces), p) for i, p in enumerate(pieces)]


class Assembler:
    def __init__(self):
        self.open = {}

    def add(self, frame):
        p = frame.split("|", 4)
        if len(p) != 5 or p[0] != "s1":
            return None
        try:
            i, n = int(p[2]), int(p[3])
        except ValueError:
            return None
        if not 1 <= n <= 200 or not 0 <= i < n:
            return None
        parts = self.open.setdefault(p[1], [None] * n)
        if len(parts) != n:
            return None
        parts[i] = p[4]
        if any(x is None for x in parts):
            while len(self.open) > 20:
                self.open.pop(next(iter(self.open)))
            return None
        del self.open[p[1]]
        return "".join(parts)


def parse_pair_text(text):
    """Finds the pair code (hex) and optional relay URL in what Swype shares."""
    code, relay = "", ""
    for line in text.splitlines():
        line = line.strip()
        low = line.lower()
        if low.startswith("relay:"):
            relay = line[6:].strip()
        elif not code:
            cand = line.split(":", 1)[1].strip() if low.startswith("swype pair code:") else line
            cand = cand.split()[0] if cand.split() else ""
            if len(cand) >= 16 and all(ch in "0123456789abcdefABCDEF" for ch in cand):
                code = cand.lower()
    return code, relay.rstrip("/")


def load_conf():
    code = os.environ.get("SWYPE_PAIR_CODE", "").strip()
    relay = os.environ.get("SWYPE_RELAY", "").strip()
    if not code and os.path.exists(CONF):
        with open(CONF) as f:
            c = json.load(f)
        code, relay = c.get("code", ""), relay or c.get("relay", "")
    if not code:
        sys.exit("No pair code. Run: swype.py pair   (then paste the code from Swype)")
    return code, (relay or DEFAULT_RELAY).rstrip("/")


def post(relay, topic, body):
    req = urllib.request.Request(relay + "/" + topic, data=body.encode(), method="POST",
                                 headers={"User-Agent": "swype-agent"})
    with urllib.request.urlopen(req, timeout=20) as r:
        r.read()


def send_sealed(relay, topic, code, plain):
    for f in frames(uuid.uuid4().hex[:12], seal(code, plain)):
        post(relay, topic, f)


def stream(relay, topic, since, on_plain, code, stop, timeout=90):
    """Reads a topic's JSON stream; calls on_plain(text) for each message that decrypts. Returns when stop is set."""
    asm = Assembler()
    while not stop.is_set():
        try:
            req = urllib.request.Request("%s/%s/json?since=%s" % (relay, topic, since), headers={"User-Agent": "swype-agent"})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                for line in r:
                    if stop.is_set():
                        return
                    try:
                        ev = json.loads(line)
                    except ValueError:
                        continue
                    if ev.get("event") != "message":
                        continue
                    since = ev.get("id") or since
                    sealed = asm.add(ev.get("message", ""))
                    if sealed is None:
                        continue
                    plain = open_sealed(code, sealed)
                    if plain is not None:
                        on_plain(plain)
        except Exception:
            if stop.is_set():
                return
            time.sleep(2)


def call(tool, args=None, timeout=30):
    """Sends one tool call to the phone and waits for its reply."""
    code, relay = load_conf()
    req_id = uuid.uuid4().hex[:16]
    got, stop = {}, threading.Event()

    def on_plain(text):
        try:
            j = json.loads(text)
        except ValueError:
            return
        if j.get("id") == req_id:
            got["reply"] = j
            stop.set()

    since = str(int(time.time()) - 2)
    t = threading.Thread(target=stream, args=(relay, reply_topic(code), since, on_plain, code, stop), daemon=True)
    t.start()
    time.sleep(0.8)  # let the reply stream open before the command goes out
    send_sealed(relay, command_topic(code), code,
                json.dumps({"id": req_id, "ts": int(time.time() * 1000), "tool": tool, "args": args or {}}))
    if not stop.wait(timeout):
        stop.set()
        return {"id": req_id, "ok": False, "error": "no reply from the phone in %ds (is Swype's remote control on and the phone online?)" % timeout}
    return got["reply"]


def run_and_wait(task, wait):
    r = call("run_task", {"task": task})
    if not r.get("ok") or not r["result"].get("accepted") or wait <= 0:
        return r
    end = time.time() + wait
    while time.time() < end:
        time.sleep(5)  # gentle on the free relay's daily message limit
        s = call("task_status")
        if s.get("ok") and not s["result"].get("busy"):
            return s
        if s.get("ok") and s["result"].get("waiting_for_user_confirm"):
            return s
    return call("task_status")


# ---------- simulated phone (for testing the relay path without a device) ----------

def sim_phone(seconds):
    code, relay = load_conf()
    state = {"busy": False, "n": 0, "task": "", "result": ""}
    seen, stop = set(), threading.Event()

    def handle(text):
        try:
            j = json.loads(text)
        except ValueError:
            return
        rid, tool = j.get("id"), j.get("tool")
        if not rid or rid in seen:
            return
        seen.add(rid)
        if abs(time.time() * 1000 - j.get("ts", 0)) > 300000:
            out = {"id": rid, "ok": False, "error": "stale or future command"}
        elif tool == "ping":
            out = {"id": rid, "ok": True, "result": {"app": "Swype (simulated)", "controller": True}}
        elif tool == "observe":
            out = {"id": rid, "ok": True, "result": {"app": "com.whatsapp", "busy": state["busy"],
                                                      "screen": "[0] button \"Search\"\n[1] text \"Chats\"\n" + "[2] text \"filler\"\n" * 400}}
        elif tool == "run_task":
            state.update(n=state["n"] + 1, task=j["args"].get("task", ""), result="✓ Done")
            out = {"id": rid, "ok": True, "result": {"accepted": True, "task_number": state["n"]}}
        elif tool == "task_status":
            out = {"id": rid, "ok": True, "result": {"busy": False, "task_number": state["n"], "task": state["task"],
                                                      "result": state["result"], "waiting_for_user_confirm": False}}
        elif tool == "stop_task":
            out = {"id": rid, "ok": True, "result": {"stopped": True}}
        else:
            out = {"id": rid, "ok": False, "error": "unknown tool"}
        print("sim-phone handled", tool, flush=True)
        send_sealed(relay, reply_topic(code), code, json.dumps(out))

    threading.Timer(seconds, stop.set).start()
    print("sim-phone listening", flush=True)
    stream(relay, command_topic(code), str(int(time.time()) - 5), handle, code, stop, timeout=10)


# ---------- MCP server (stdio, JSON-RPC 2.0), Freefall-style tool shape ----------

MCP_TOOLS = [
    {"name": "swype_observe", "description": "Read the phone's current screen: foreground app and the numbered list of visible elements.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_run_task", "description": "Start a task on the phone, e.g. 'open WhatsApp, tap Search, type \"Mom\"'. Risky steps (send, delete, pay, purchase, password) wait for the user to tap Confirm on the phone.",
     "inputSchema": {"type": "object", "properties": {"task": {"type": "string"}, "wait_seconds": {"type": "integer", "default": 0}}, "required": ["task"]}},
    {"name": "swype_task_status", "description": "Status of the current or last task: busy, result, waiting_for_user_confirm, recent log.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_stop_task", "description": "Stop the running task.", "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_ping", "description": "Check that the phone is online and Swype's remote control is on.",
     "inputSchema": {"type": "object", "properties": {}}},
]


def mcp():
    for line in sys.stdin:
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        mid, method = msg.get("id"), msg.get("method")
        if mid is None:
            continue
        if method == "initialize":
            res = {"protocolVersion": msg.get("params", {}).get("protocolVersion", "2024-11-05"),
                   "capabilities": {"tools": {}}, "serverInfo": {"name": "swype", "version": "0.2.0"}}
        elif method == "tools/list":
            res = {"tools": MCP_TOOLS}
        elif method == "tools/call":
            p = msg.get("params", {})
            name, a = p.get("name"), p.get("arguments") or {}
            try:
                if name == "swype_observe":
                    r = call("observe")
                elif name == "swype_run_task":
                    if not str(a.get("task", "")).strip():
                        r = {"ok": False, "error": "task is required"}
                    else:
                        r = run_and_wait(str(a["task"]), min(int(a.get("wait_seconds") or 0), 300))
                elif name == "swype_task_status":
                    r = call("task_status")
                elif name == "swype_stop_task":
                    r = call("stop_task")
                elif name == "swype_ping":
                    r = call("ping")
                else:
                    r = {"ok": False, "error": "unknown tool"}
            except SystemExit as e:
                r = {"ok": False, "error": str(e)}
            except Exception as e:
                r = {"ok": False, "error": "relay error: %s" % (e.__class__.__name__,)}
            res = {"content": [{"type": "text", "text": json.dumps(r.get("result", r), ensure_ascii=False)}], "isError": not r.get("ok")}
        elif method == "ping":
            res = {}
        else:
            sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": mid, "error": {"code": -32601, "message": "method not found"}}) + "\n")
            sys.stdout.flush()
            continue
        sys.stdout.write(json.dumps({"jsonrpc": "2.0", "id": mid, "result": res}, ensure_ascii=False) + "\n")
        sys.stdout.flush()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["pair", "ping", "observe", "run", "status", "stop", "mcp", "sim-phone"])
    ap.add_argument("task", nargs="?")
    ap.add_argument("--wait", type=int, default=0)
    ap.add_argument("--relay", default="")
    ap.add_argument("--seconds", type=int, default=120)
    a = ap.parse_args()
    if a.relay:
        os.environ["SWYPE_RELAY"] = a.relay
    if a.cmd == "pair":
        code, relay = parse_pair_text(sys.stdin.read())
        if not code:
            sys.exit("No pair code on stdin. Paste the text Swype shares, or just the code.")
        os.makedirs(os.path.dirname(CONF), mode=0o700, exist_ok=True)
        fd = os.open(CONF, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
        with os.fdopen(fd, "w") as f:
            json.dump({"code": code, "relay": a.relay or relay or DEFAULT_RELAY}, f)
        os.chmod(CONF, 0o600)
        print("Saved pair code to", CONF, "(the code itself is not printed)")
        return
    if a.cmd == "mcp":
        return mcp()
    if a.cmd == "sim-phone":
        return sim_phone(a.seconds)
    if a.cmd == "run":
        if not a.task:
            sys.exit("run needs a task")
        r = run_and_wait(a.task, a.wait)
    else:
        r = call({"ping": "ping", "observe": "observe", "status": "task_status", "stop": "stop_task"}[a.cmd])
    print(json.dumps(r, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
