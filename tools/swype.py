#!/usr/bin/env python3
"""Swype remote: the link between a bot on a computer (e.g. Draven) and a phone running Swype.

Live session, Freefall / Skydive style: the phone pushes screen changes as they happen (including text
being typed, before it is sent), task results and Confirm / Cancel questions; the bot acts with direct
commands (tap, type, scroll, back, home, open) and gets the new screen in the same reply.

Transport: a free relay (https://ntfy.sh by default) that both sides reach outward over HTTPS, plus an
optional direct WebSocket (through a free Cloudflare quick tunnel when `cloudflared` is installed) that
removes per-message setup and the relay's daily message limit. Every message on either path is gzip +
AES-256-GCM sealed with a key derived from the pair code, so relays and tunnels only see ciphertext.

  swype.py pair-link [--bot Draven] [--qr] [--png qr.png]
                                      one-time link for the user to tap on the phone, or scan as a QR with the
                                      phone camera (no code to copy); waits up to 10 min for the phone, then
                                      saves the pair code (mode 600)
  swype.py qr "text" [--png qr.png]   print any text as a QR code (stdlib encoder, no extra packages)
  swype.py pair                       manual fallback: read a pair code from stdin and save it
  swype.py mcp                        MCP server on stdio, backed by the live session (see MCP_TOOLS)
  swype.py session [--no-tunnel]      keep a live session open for the CLI commands below
  swype.py screen | events [--wait N] | act tap 3 | act type "hola" [--into 7] | act open WhatsApp | ...
  swype.py ping | observe | status | stop | run "open WhatsApp" [--wait 60] | wake-name Draven
  swype.py mini | handoff "open WhatsApp, tap Search" [--seconds 60] | teach NAME "steps" [--phrase ...]
                                      the small on-phone version of the paired bot (named after it)
  swype.py pair-join "swype://pair?...&from=phone"   pair a new phone from the note it forwarded
  swype.py sim-phone [--seconds 120]  fake phone for tests

The session (and the MCP server's swype_stream tool) also runs a mini server for live streaming on
127.0.0.1: a page and a server-sent-event feed of the phone's screen, pushed as it changes.

Config: ~/.config/swype/pair.json  ({"code": "...", "relay": "https://ntfy.sh", "bot": "Draven"}),
or SWYPE_PAIR_CODE / SWYPE_RELAY / SWYPE_BOT_NAME. Needs python3, 'cryptography', and for the direct
link 'websockets' (optional).
"""
import argparse, asyncio, base64, gzip, hashlib, json, os, re, shutil, socket, subprocess, sys, tempfile, threading, time, urllib.parse, urllib.request, uuid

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


VERSION = "0.3.10"
_DETECTED_BOT = ""
_KNOWN_CLIENTS = (
    ("claude", "Claude"),
    ("chatgpt", "ChatGPT"),
    ("openai", "ChatGPT"),
    ("grok", "Grok"),
    ("cursor", "Cursor"),
    ("gemini", "Gemini"),
    ("copilot", "Copilot"),
    ("windsurf", "Windsurf"),
    ("cline", "Cline"),
    ("codex", "Codex"),
    ("draven", "Draven"),
    ("windsurf", "Windsurf"),
    ("cline", "Cline"),
    ("roo", "Roo"),
    ("goose", "Goose"),
    ("gemini", "Gemini"),
    ("grok", "Grok"),
    ("openclaw", "OpenClaw"),
    ("continue", "Continue"),
    ("zed", "Zed"),
    ("perplexity", "Perplexity"),
    ("copilot", "Copilot"),
)
_GENERIC_CLIENTS = {"mcp", "client", "mcp-client", "unknown", "test", "inspector"}


def infer_bot_name(client_name):
    """Maps an MCP clientInfo.name (e.g. 'claude-desktop', 'cursor-vscode') to a short spoken AI name."""
    raw = str(client_name or "").strip()
    if not raw:
        return ""
    low = raw.lower()
    for needle, label in _KNOWN_CLIENTS:
        if needle in low:
            return label
    if low in _GENERIC_CLIENTS:
        return ""
    tok = re.split(r"[^A-Za-z0-9]+", raw)[0].strip()
    if not tok or tok.lower() in _GENERIC_CLIENTS:
        return ""
    return tok[:24].capitalize() if tok.islower() else tok[:24]


def bot_name():
    n = os.environ.get("SWYPE_BOT_NAME", "").strip()
    if not n and os.path.exists(CONF):
        try:
            with open(CONF) as f:
                n = str(json.load(f).get("bot", "")).strip()
        except ValueError:
            n = ""
    return n or _DETECTED_BOT


def save_conf(code, relay, bot=None):
    os.makedirs(os.path.dirname(CONF), mode=0o700, exist_ok=True)
    old = {}
    if os.path.exists(CONF):
        try:
            with open(CONF) as f:
                old = json.load(f)
        except ValueError:
            old = {}
    data = {"code": code, "relay": relay or DEFAULT_RELAY, "bot": bot if bot is not None else old.get("bot", "")}
    fd = os.open(CONF, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(fd, "w") as f:
        json.dump(data, f)
    os.chmod(CONF, 0o600)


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


def is_paired():
    if os.environ.get("SWYPE_PAIR_CODE", "").strip():
        return True
    if not os.path.exists(CONF):
        return False
    try:
        with open(CONF) as f:
            return bool(str(json.load(f).get("code", "")).strip())
    except (OSError, ValueError):
        return False


def pair_status(pending=None):
    relay = os.environ.get("SWYPE_RELAY", "").strip()
    if not relay and os.path.exists(CONF):
        try:
            with open(CONF) as f:
                relay = str(json.load(f).get("relay", "")).strip()
        except (OSError, ValueError):
            relay = ""
    out = {
        "paired": is_paired(),
        "bot": bot_name() or "",
        "relay": (relay or DEFAULT_RELAY).rstrip("/"),
    }
    if pending is not None:
        out["pairing_in_progress"] = bool(pending.get("active"))
    return out


def extract_pair_link(text):
    """Extracts a swype://pair?... deep link from a bare URL, forwarded note, or Markdown link."""
    raw = str(text or "").strip()
    m = re.search(r"""swype://pair\?[^\s"'<>()\[\]]+""", raw, re.IGNORECASE)
    return m.group(0) if m else raw.strip('"').strip("'")


def mcp_config_snippet(client="generic", script_path=None):
    """Builds a zero-setup MCP client config snippet for any AI (Claude Desktop, Cursor, ChatGPT, etc.)."""
    tool_path = os.path.abspath(script_path or __file__)
    entry = {"command": "python3", "args": [tool_path, "mcp"]}
    if client in ("claude", "cursor", "windsurf", "generic"):
        return {"mcpServers": {"swype": entry}}
    return {"servers": {"swype": entry}}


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


def with_bot(args):
    """Every request tells the phone the bot's name (its default wake name)."""
    a = dict(args or {})
    n = bot_name()
    if n and "bot_name" not in a:
        a["bot_name"] = n
    return a


def call(tool, args=None, timeout=30):
    """Sends one tool call to the phone and waits for its reply (one-shot; the live session is faster)."""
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

    # No warm-up sleep: the relay caches messages and `since` replays anything that arrives before the
    # stream is open, so the command can go out at once.
    since = str(int(time.time()) - 2)
    threading.Thread(target=stream, args=(relay, reply_topic(code), since, on_plain, code, stop), daemon=True).start()
    send_sealed(relay, command_topic(code), code,
                json.dumps({"id": req_id, "ts": int(time.time() * 1000), "tool": tool, "args": with_bot(args)}))
    if not stop.wait(timeout):
        stop.set()
        return {"id": req_id, "ok": False, "error": "no reply from the phone in %ds (is Swype's remote control on and the phone online?)" % timeout}
    return got["reply"]


def run_and_wait(task, wait, caller=None, live=None):
    caller = caller or call
    after = live.seq if live is not None else 0
    r = caller("run_task", {"task": task})
    if not r.get("ok") or not r["result"].get("accepted") or wait <= 0:
        return r
    task_num = r["result"].get("task_number")
    end = time.time() + wait
    while time.time() < end:
        if live is not None:
            rem = max(0.05, min(5.0, end - time.time()))
            ev = live.wait_events(after=after, wait=rem, kinds={"task", "confirm"})
            after = ev["last"]
            matched = False
            for e in ev["events"]:
                if e.get("kind") == "confirm":
                    matched = True
                    break
                if e.get("kind") == "task":
                    ev_num = e.get("task_number")
                    if task_num is None or ev_num is None or ev_num == task_num:
                        matched = True
                        break
            if matched:
                return caller("task_status")
        else:
            time.sleep(min(5.0, max(0.05, end - time.time())))  # gentle on the free relay's daily message limit
        s = caller("task_status")
        if s.get("ok") and not s["result"].get("busy"):
            return s
        if s.get("ok") and s["result"].get("waiting_for_user_confirm"):
            return s
    return caller("task_status")


# ---------- one-time pair link (no pair code in the chat) ----------

def pair_topic(token):
    return "swype-pair-" + hashlib.sha256(("swype-pair:" + token).encode()).hexdigest()[:32]


def derive_pair_code(private_key, their_pub_b64, token):
    from cryptography.hazmat.primitives.asymmetric import ec
    from cryptography.hazmat.primitives.serialization import load_der_public_key
    shared = private_key.exchange(ec.ECDH(), load_der_public_key(base64.b64decode(their_pub_b64)))
    return hashlib.sha256(b"swype-pair-code:" + shared + token.encode()).hexdigest()[:32]


def pub_b64(private_key):
    from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat
    return base64.b64encode(private_key.public_key().public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)).decode()


def make_pair_link(bot="", relay=""):
    token = os.urandom(16).hex()
    q = {"t": token}
    if bot:
        q["b"] = bot
    if relay and relay.rstrip("/") != DEFAULT_RELAY:
        q["r"] = relay.rstrip("/")
    return token, "swype://pair?" + urllib.parse.urlencode(q)


def await_pairing(token, bot="", relay="", wait=600, save=True):
    """Bot side: waits for the phone's key on the token's topic, answers, derives and saves the pair code.
    Returns the code, or None after `wait` seconds. The token is useless after this."""
    from cryptography.hazmat.primitives.asymmetric import ec
    relay = (relay or os.environ.get("SWYPE_RELAY") or DEFAULT_RELAY).rstrip("/")
    key = ec.generate_private_key(ec.SECP256R1())
    got, stop = {}, threading.Event()
    since = str(int(time.time()) - 5)

    def on_event(line_obj):
        plain = open_sealed(token, line_obj.get("message", ""))
        if not plain:
            return
        try:
            j = json.loads(plain)
        except ValueError:
            return
        if j.get("type") != "pair_hello" or "pub" not in j or got:
            return
        got["code"] = derive_pair_code(key, j["pub"], token)
        post(relay, pair_topic(token), seal(token, json.dumps({"type": "pair_ok", "pub": pub_b64(key), "to": j["pub"], "bot": bot})))
        stop.set()

    def reader():
        while not stop.is_set():
            try:
                req = urllib.request.Request("%s/%s/json?since=%s" % (relay, pair_topic(token), since), headers={"User-Agent": "swype-agent"})
                with urllib.request.urlopen(req, timeout=60) as r:
                    for line in r:
                        if stop.is_set():
                            return
                        try:
                            ev = json.loads(line)
                        except ValueError:
                            continue
                        if ev.get("event") == "message":
                            on_event(ev)
            except Exception:
                time.sleep(2)

    threading.Thread(target=reader, daemon=True).start()
    stop.wait(wait)
    stop.set()
    if got.get("code") and save:
        save_conf(got["code"], relay, bot or bot_name())
    return got.get("code")


# ---------- QR code (stdlib only): byte mode, ECC L/M/Q/H, versions 1..40 ----------
# Show the pair link as a QR: the phone camera scans it and opens Swype, nothing to type.

_QR_ECL = {"L": 1, "M": 0, "Q": 3, "H": 2}  # format-info bits
_QR_ECC_PER_BLOCK = {
    "L": (7, 10, 15, 20, 26, 18, 20, 24, 30, 18, 20, 24, 26, 30, 22, 24, 28, 30, 28, 28, 28, 28, 30, 30, 26, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30),
    "M": (10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26, 26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28),
    "Q": (13, 22, 18, 26, 18, 24, 18, 22, 20, 24, 28, 26, 24, 20, 30, 24, 28, 28, 26, 30, 28, 30, 30, 30, 30, 28, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30),
    "H": (17, 28, 22, 16, 22, 28, 26, 26, 24, 28, 24, 28, 22, 24, 24, 30, 28, 28, 26, 28, 30, 24, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30, 30)}
_QR_BLOCKS = {
    "L": (1, 1, 1, 1, 1, 2, 2, 2, 2, 4, 4, 4, 4, 4, 6, 6, 6, 6, 7, 8, 8, 9, 9, 10, 12, 12, 12, 13, 14, 15, 16, 17, 18, 19, 19, 20, 21, 22, 24, 25),
    "M": (1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16, 17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49),
    "Q": (1, 1, 2, 2, 4, 4, 6, 6, 8, 8, 8, 10, 12, 16, 12, 17, 16, 18, 21, 20, 23, 23, 25, 27, 29, 34, 34, 35, 38, 40, 43, 45, 48, 51, 53, 56, 59, 62, 65, 68),
    "H": (1, 1, 2, 4, 4, 4, 5, 6, 8, 8, 11, 11, 16, 16, 18, 16, 19, 21, 25, 25, 25, 34, 30, 32, 35, 37, 40, 42, 45, 48, 51, 54, 57, 60, 63, 66, 70, 74, 77, 81)}
_GF_EXP, _GF_LOG = [0] * 512, [0] * 256
_v = 1
for _i in range(255):
    _GF_EXP[_i], _GF_LOG[_v] = _v, _i
    _v = (_v << 1) ^ (0x11D if _v & 0x80 else 0)
for _i in range(255, 512):
    _GF_EXP[_i] = _GF_EXP[_i - 255]


def _gf_mul(a, b):
    return _GF_EXP[_GF_LOG[a] + _GF_LOG[b]] if a and b else 0


def rs_ecc(data, n):
    """Reed-Solomon error-correction codewords (GF(256), poly 0x11D, generator roots 2^0..2^(n-1))."""
    gen = [1]
    for i in range(n):  # gen *= (x - 2^i), highest power first
        gen = [a ^ _gf_mul(b, _GF_EXP[i]) for a, b in zip(gen + [0], [0] + gen)]
    rem = [0] * n
    for d in data:
        f = d ^ rem[0]
        rem = rem[1:] + [0]
        for j in range(n):
            rem[j] ^= _gf_mul(gen[j + 1], f)
    return rem


def _qr_raw_modules(ver):
    r = (16 * ver + 128) * ver + 64
    if ver >= 2:
        na = ver // 7 + 2
        r -= (25 * na - 10) * na - 55
        if ver >= 7:
            r -= 36
    return r


def qr_capacity(ver, ecl):
    """Data codewords (bytes) for a version and ECC level."""
    return _qr_raw_modules(ver) // 8 - _QR_ECC_PER_BLOCK[ecl][ver - 1] * _QR_BLOCKS[ecl][ver - 1]


def _qr_align(ver):
    if ver == 1:
        return []
    na, size = ver // 7 + 2, ver * 4 + 17
    step = (ver * 8 + na * 3 + 5) // (na * 4 - 4) * 2
    return [6] + sorted(size - 7 - i * step for i in range(na - 1))


def qr_format_bits(ecl, mask):
    d = _QR_ECL[ecl] << 3 | mask
    r = d
    for _ in range(10):
        r = (r << 1) ^ ((r >> 9) * 0x537)
    return (d << 10 | r) ^ 0x5412


def _qr_version_bits(ver):
    r = ver
    for _ in range(12):
        r = (r << 1) ^ ((r >> 11) * 0x1F25)
    return ver << 12 | r


_QR_MASKS = (lambda x, y: (x + y) % 2 == 0, lambda x, y: y % 2 == 0, lambda x, y: x % 3 == 0,
             lambda x, y: (x + y) % 3 == 0, lambda x, y: (x // 3 + y // 2) % 2 == 0,
             lambda x, y: x * y % 2 + x * y % 3 == 0, lambda x, y: (x * y % 2 + x * y % 3) % 2 == 0,
             lambda x, y: ((x + y) % 2 + x * y % 3) % 2 == 0)


def qr_penalty(m):
    """Standard mask penalty (N1=3, N2=3, N3=40, N4=10)."""
    n, p = len(m), 0
    lines = [row for row in m] + [[m[y][x] for y in range(n)] for x in range(n)]
    for ln in lines:
        run = 1
        for i in range(1, n + 1):
            if i < n and ln[i] == ln[i - 1]:
                run += 1
            else:
                if run >= 5:
                    p += run - 2
                run = 1
        s = "".join("1" if c else "0" for c in ln)
        p += 40 * (_count(s, "10111010000") + _count(s, "00001011101"))
    for y in range(n - 1):
        for x in range(n - 1):
            if m[y][x] == m[y][x + 1] == m[y + 1][x] == m[y + 1][x + 1]:
                p += 3
    dark = sum(map(sum, m))
    return p + 10 * (abs(dark * 100 // (n * n) - 50) // 5)


def _count(s, pat):
    return sum(1 for i in range(len(s) - len(pat) + 1) if s.startswith(pat, i))


def qr_matrix(data, ecl="M", version=None, mask=None):
    """QR code for `data` (str -> UTF-8 bytes) in byte mode. Returns (matrix, version, ecl, mask);
    matrix[y][x] is True for dark. Picks the smallest version (falls back M -> L if too long)
    and the mask with the lowest penalty unless forced."""
    data = data.encode("utf-8") if isinstance(data, str) else bytes(data)
    levels = [ecl] + (["L"] if ecl != "L" and version is None else [])
    for ecl in levels:
        vers = [version] if version else range(1, 41)
        ver = next((v for v in vers if 4 + (8 if v < 10 else 16) + 8 * len(data) <= 8 * qr_capacity(v, ecl)), None)
        if ver:
            break
    else:
        raise ValueError("data too long for a QR code (%d bytes)" % len(data))
    cap = qr_capacity(ver, ecl)
    bits = []

    def put(val, n):
        bits.extend((val >> i) & 1 for i in range(n - 1, -1, -1))
    put(4, 4)
    put(len(data), 8 if ver < 10 else 16)
    for b in data:
        put(b, 8)
    put(0, min(4, cap * 8 - len(bits)))
    put(0, -len(bits) % 8)
    cw = [int("".join(map(str, bits[i:i + 8])), 2) for i in range(0, len(bits), 8)]
    cw += [(0xEC, 0x11)[i % 2] for i in range(cap - len(cw))]
    # split into blocks, add ECC, interleave
    nb, ne, raw = _QR_BLOCKS[ecl][ver - 1], _QR_ECC_PER_BLOCK[ecl][ver - 1], _qr_raw_modules(ver) // 8
    nshort, slen = nb - raw % nb, raw // nb
    blocks, k = [], 0
    for i in range(nb):
        d = cw[k:k + slen - ne + (0 if i < nshort else 1)]
        k += len(d)
        blocks.append((d, rs_ecc(d, ne)))
    out = [b[0][i] for i in range(slen - ne + 1) for b in blocks if i < len(b[0])]
    out += [b[1][i] for i in range(ne) for b in blocks]
    # function patterns
    size = ver * 4 + 17
    m = [[False] * size for _ in range(size)]
    fn = [[False] * size for _ in range(size)]

    def setf(x, y, dark):
        m[y][x], fn[y][x] = bool(dark), True
    for i in range(size):
        setf(6, i, i % 2 == 0)
        setf(i, 6, i % 2 == 0)
    for cx, cy in ((3, 3), (size - 4, 3), (3, size - 4)):
        for dy in range(-4, 5):
            for dx in range(-4, 5):
                if 0 <= cx + dx < size and 0 <= cy + dy < size:
                    setf(cx + dx, cy + dy, max(abs(dx), abs(dy)) not in (2, 4))
    al = _qr_align(ver)
    for i in al:
        for j in al:
            if (i, j) not in ((6, 6), (6, size - 7), (size - 7, 6)):
                for dy in range(-2, 3):
                    for dx in range(-2, 3):
                        setf(i + dx, j + dy, max(abs(dx), abs(dy)) != 1)

    def draw_format(msk):
        f = qr_format_bits(ecl, msk)
        b = [(f >> i) & 1 for i in range(15)]
        for i in range(6):
            setf(8, i, b[i])
        setf(8, 7, b[6])
        setf(8, 8, b[7])
        setf(7, 8, b[8])
        for i in range(9, 15):
            setf(14 - i, 8, b[i])
        for i in range(8):
            setf(size - 1 - i, 8, b[i])
        for i in range(8, 15):
            setf(8, size - 15 + i, b[i])
        setf(8, size - 8, True)
    draw_format(0)  # reserve
    if ver >= 7:
        vb = _qr_version_bits(ver)
        for i in range(18):
            a, b = size - 11 + i % 3, i // 3
            setf(a, b, (vb >> i) & 1)
            setf(b, a, (vb >> i) & 1)
    # data, zigzag from the bottom right
    i, nbits = 0, len(out) * 8
    for right in range(size - 1, 0, -2):
        if right <= 6:
            right -= 1
        up = ((right + 1) & 2) == 0
        for vert in range(size):
            y = size - 1 - vert if up else vert
            for x in (right, right - 1):
                if not fn[y][x] and i < nbits:
                    m[y][x] = bool((out[i >> 3] >> (7 - (i & 7))) & 1)
                    i += 1

    def masked(msk):
        f = _QR_MASKS[msk]
        mm = [[m[y][x] ^ (not fn[y][x] and f(x, y)) for x in range(size)] for y in range(size)]
        saved = [r[:] for r in m]
        draw_format(msk)
        for y in range(size):
            for x in range(size):
                if fn[y][x]:
                    mm[y][x] = m[y][x]
        m[:] = saved
        return mm
    if mask is None:
        mask = min(range(8), key=lambda k: qr_penalty(masked(k)))
    return masked(mask), ver, ecl, mask


def qr_text(matrix, border=4, ansi=False):
    """Terminal QR with half blocks (two module rows per text line). Plain text draws the LIGHT modules
    as blocks (like `qrencode -t UTF8`: white quiet zone on a dark terminal). ansi=True forces black on
    white with escape codes, so it scans on dark and light terminals alike."""
    n = len(matrix)
    total = n + 2 * border

    def light(x, y):
        if y >= total:
            return None  # padding below the last row: leave the terminal background
        x, y = x - border, y - border
        return not (0 <= x < n and 0 <= y < n and matrix[y][x])
    rows = []
    for y in range(0, total, 2):
        line = []
        for x in range(total):
            t, b = light(x, y), light(x, y + 1)
            if ansi:  # draw dark modules in black on a white background
                t, b = t is False, b is False
            line.append(" ▄▀█"[(2 if t else 0) | (1 if b else 0)])
        s = "".join(line)
        rows.append("\x1b[30;107m" + s + "\x1b[0m" if ansi else s)
    return "\n".join(rows)


def qr_png_bytes(matrix, scale=8, border=4):
    """1-bit grayscale PNG (stdlib zlib/struct)."""
    import struct, zlib
    n = len(matrix)
    w = (n + 2 * border) * scale
    raw = bytearray()
    for y in range(w):
        my = y // scale - border
        bits = [not (0 <= my < n and 0 <= x // scale - border < n and matrix[my][x // scale - border]) for x in range(w)]
        bits += [False] * (-w % 8)
        raw.append(0)
        raw += bytes(int("".join("1" if b else "0" for b in bits[i:i + 8]), 2) for i in range(0, len(bits), 8))

    def chunk(kind, body):
        return struct.pack(">I", len(body)) + kind + body + struct.pack(">I", zlib.crc32(kind + body) & 0xFFFFFFFF)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, w, 1, 0, 0, 0, 0))
            + chunk(b"IDAT", zlib.compress(bytes(raw), 9)) + chunk(b"IEND", b""))


def write_qr_png(data, path, scale=8, border=4):
    path = os.path.abspath(os.path.expanduser(path))
    with open(path, "wb") as f:
        f.write(qr_png_bytes(qr_matrix(data)[0], scale, border))
    return path


# ---------- live session ----------

class ScreenMirror:
    """The phone's screen as last pushed: full payloads replace it, deltas patch it (mirrors ScreenDiff.apply)."""

    def __init__(self):
        self.app, self.lines, self.typing, self.updated = "", [], None, 0.0

    def apply(self, ev):
        mode = ev.get("mode")
        if mode == "full" or "lines" in ev:
            self.lines = list(ev.get("lines", []))
        elif mode == "delta":
            n = int(ev["len"])
            out = (self.lines + [""] * n)[:n]
            for k, v in ev.get("changed", {}).items():
                if 0 <= int(k) < n:
                    out[int(k)] = v
            self.lines = out
        if ev.get("app"):
            self.app = ev["app"]
        if "typing" in ev:
            self.typing = ev["typing"]
        self.updated = time.time()

    def as_dict(self):
        return {"app": self.app, "lines": self.lines, "typing": self.typing,
                "age_seconds": round(time.time() - self.updated, 1) if self.updated else None}


def find_cloudflared():
    return os.environ.get("SWYPE_CLOUDFLARED") or shutil.which("cloudflared") or ""


class Live:
    """One live session with the phone: replies, pushed events and a mirrored screen.

    Requests go over the direct WebSocket when the phone is connected to it, else over the relay.
    Watching is a lease the phone ends by itself; this keeps renewing it while the session is open.
    """

    def __init__(self, tunnel=True, port=0, lease=600, renew=240):
        self.code, self.relay = load_conf()
        self.waiters, self.events, self.cond = {}, [], threading.Condition()
        self.mirror, self.seq = ScreenMirror(), 0
        self.ws, self.loop, self.direct_url, self.tunnel_proc = None, None, "", None
        self.want_tunnel, self.port, self.lease, self.renew = tunnel, port, lease, renew
        self.stop_ev, self.watching = threading.Event(), False
        self.started = False

    # --- lifecycle ---
    def start(self):
        if self.started:
            return self
        self.started = True
        since = str(int(time.time()) - 2)
        threading.Thread(target=stream, args=(self.relay, reply_topic(self.code), since, self._on_plain, self.code, self.stop_ev),
                         daemon=True).start()
        self._start_direct()
        return self

    def close(self):
        if self.watching:
            try:
                self.request("unwatch", timeout=5)
            except Exception:
                pass
        self.stop_ev.set()
        if self.tunnel_proc:
            self.tunnel_proc.terminate()

    def _start_direct(self):
        try:
            from websockets.asyncio.server import serve  # noqa: F401
        except Exception:
            return  # no websockets package: relay only
        ready = threading.Event()

        def run():
            self.loop = asyncio.new_event_loop()
            asyncio.set_event_loop(self.loop)
            self.loop.run_until_complete(self._serve(ready))

        threading.Thread(target=run, daemon=True).start()
        ready.wait(20)
        if not self.port:
            return
        local = "ws://127.0.0.1:%d" % self.port
        self.direct_url = os.environ.get("SWYPE_DIRECT_URL", "")
        cf = find_cloudflared() if self.want_tunnel else ""
        if not self.direct_url and cf:
            self.direct_url = self._tunnel(cf)
        if not self.direct_url and os.environ.get("SWYPE_DIRECT_LOCAL") == "1":
            self.direct_url = local  # tests, or a phone on the same machine (adb reverse)

    async def _serve(self, ready):
        from websockets.asyncio.server import serve
        async with serve(self._ws_handler, "127.0.0.1", self.port, max_size=8 * 1024 * 1024) as srv:
            self.port = srv.sockets[0].getsockname()[1]
            ready.set()
            await asyncio.Future()

    async def _ws_handler(self, ws):
        try:
            first = await asyncio.wait_for(ws.recv(), 10)
            plain = open_sealed(self.code, first)
            if not plain or json.loads(plain).get("type") != "hello":
                await ws.close(1008, "not paired")
                return
            self.ws = ws
            self._event({"type": "event", "kind": "direct", "up": True, "ts": int(time.time() * 1000)})
            async for msg in ws:
                p = open_sealed(self.code, msg)
                if p:
                    self._on_plain(p)
        except Exception:
            pass
        finally:
            if self.ws is ws:
                self.ws = None
                self._event({"type": "event", "kind": "direct", "up": False, "ts": int(time.time() * 1000)})

    def _tunnel(self, cf):
        try:
            self.tunnel_proc = subprocess.Popen([cf, "tunnel", "--no-autoupdate", "--protocol", "http2", "--url", "http://127.0.0.1:%d" % self.port],
                                                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
        except OSError:
            return ""
        # Offer the URL only once the tunnel is really registered with Cloudflare's edge (some networks
        # block it; then everything simply stays on the relay).
        end, url, registered = time.time() + 30, "", False
        while time.time() < end and not (url and registered):
            line = self.tunnel_proc.stderr.readline()
            if not line:
                break
            m = re.search(r"https://[a-z0-9-]+\.trycloudflare\.com", line)
            if m and "api.trycloudflare.com" not in m.group(0):
                url = "wss://" + m.group(0)[len("https://"):]
            if "Registered tunnel connection" in line:
                registered = True
        if not (url and registered):
            self.tunnel_proc.terminate()
            self.tunnel_proc = None
            return ""
        if url:
            threading.Thread(target=lambda: [None for _ in self.tunnel_proc.stderr], daemon=True).start()  # drain
            time.sleep(2)  # let the edge route the new hostname
        return url

    # --- messages ---
    def _on_plain(self, text):
        try:
            j = json.loads(text)
        except ValueError:
            return
        if j.get("type") == "event":
            self._event(j)
            return
        rid = j.get("id")
        with self.cond:
            if rid in self.waiters and self.waiters[rid] is None:
                self.waiters[rid] = j
                self.cond.notify_all()

    def _event(self, ev):
        with self.cond:
            if ev.get("kind") == "screen":
                self.mirror.apply(ev)
            self.seq += 1
            ev["n"] = self.seq
            self.events.append(ev)
            del self.events[:-500]
            self.cond.notify_all()

    def _send(self, plain):
        sealed = seal(self.code, plain)
        ws, loop = self.ws, self.loop
        if ws is not None and loop is not None:
            try:
                asyncio.run_coroutine_threadsafe(ws.send(sealed), loop).result(5)
                return "direct"
            except Exception:
                pass
        for f in frames(uuid.uuid4().hex[:12], sealed):
            post(self.relay, command_topic(self.code), f)
        return "relay"

    def request(self, tool, args=None, timeout=30):
        self.start()
        rid = uuid.uuid4().hex[:16]
        with self.cond:
            self.waiters[rid] = None
        via = self._send(json.dumps({"id": rid, "ts": int(time.time() * 1000), "tool": tool, "args": with_bot(args)}))
        end = time.time() + timeout
        with self.cond:
            while self.waiters[rid] is None and time.time() < end:
                self.cond.wait(end - time.time())
            r = self.waiters.pop(rid)
        if r is None:
            return {"id": rid, "ok": False, "error": "no reply from the phone in %ds (is Swype's remote control on and the phone online?)" % timeout}
        r["via"] = via
        if tool in ("watch", "act") and r.get("ok") and "lines" in r.get("result", {}):
            with self.cond:
                self.mirror.apply(dict(r["result"], mode="full"))
        return r

    # --- watching ---
    def watch(self, seconds=None):
        r = self.request("watch", {"seconds": seconds or self.lease, "direct": self.direct_url})
        if r.get("ok") and not self.watching:
            self.watching = True
            threading.Thread(target=self._renew_loop, daemon=True).start()
        if r.get("ok"):
            # The phone dials the direct link after it replies; give it a moment so the caller sees it.
            if self.direct_url:
                end = time.time() + 6
                while self.ws is None and time.time() < end:
                    time.sleep(0.1)
            r["result"]["direct"] = self.ws is not None
        return r

    def _renew_loop(self):
        while self.watching and not self.stop_ev.wait(self.renew):
            self.request("watch", {"seconds": self.lease, "direct": self.direct_url}, timeout=20)

    def unwatch(self):
        self.watching = False
        return self.request("unwatch")

    def wait_events(self, after=0, wait=0.0, kinds=None):
        end = time.time() + max(0.0, wait)
        with self.cond:
            while True:
                out = [e for e in self.events if e["n"] > after and (not kinds or e.get("kind") in kinds)]
                if out or time.time() >= end:
                    return {"events": out, "last": self.seq}
                self.cond.wait(end - time.time())

    def status(self):
        return {"watching": self.watching, "direct": self.ws is not None, "direct_url_offered": bool(self.direct_url),
                "screen_age_seconds": self.mirror.as_dict()["age_seconds"], "events": self.seq}


# ---------- session daemon (for the CLI; the MCP server hosts its own Live) ----------

def sock_path():
    return os.environ.get("SWYPE_SESSION_SOCK") or os.path.join(os.path.dirname(CONF), "session.sock")


def serve_session(tunnel=True):
    live = Live(tunnel=tunnel).start()
    w = live.watch()
    srv_stream = StreamServer(live, int(os.environ.get("SWYPE_STREAM_PORT", "0") or 0))
    live.stream_url = srv_stream.url()
    print(json.dumps({"session": "open", "watch_ok": w.get("ok"), "stream": srv_stream.url(), **live.status()}), flush=True)
    path = sock_path()
    os.makedirs(os.path.dirname(path), mode=0o700, exist_ok=True)
    if os.path.exists(path):
        os.unlink(path)
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(path)
    os.chmod(path, 0o600)
    srv.listen(8)

    def handle(conn):
        with conn:
            data = b""
            while not data.endswith(b"\n"):
                chunk = conn.recv(65536)
                if not chunk:
                    break
                data += chunk
            try:
                out = dispatch(live, json.loads(data or b"{}"))
            except Exception as e:
                out = {"ok": False, "error": "%s: %s" % (e.__class__.__name__, e)}
            conn.sendall((json.dumps(out, ensure_ascii=False) + "\n").encode())

    try:
        while True:
            c, _ = srv.accept()
            threading.Thread(target=handle, args=(c,), daemon=True).start()
    except KeyboardInterrupt:
        pass
    finally:
        live.close()
        srv.close()
        if os.path.exists(path):
            os.unlink(path)


def dispatch(live, m):
    op = m.get("op")
    if op == "call":
        tool = m.get("tool")
        if tool == "watch":
            return live.watch(m.get("args", {}).get("seconds"))
        if tool == "unwatch":
            return live.unwatch()
        return live.request(tool, m.get("args") or {}, timeout=m.get("timeout", 30))
    if op == "screen":
        return {"ok": True, "result": dict(live.mirror.as_dict(), **live.status())}
    if op == "events":
        return {"ok": True, "result": live.wait_events(m.get("after", 0), min(float(m.get("wait", 0)), 120), m.get("kinds"))}
    if op == "status":
        return {"ok": True, "result": dict(live.status(), stream=getattr(live, "stream_url", ""))}
    return {"ok": False, "error": "unknown op"}


def session_call(m, timeout=150):
    """Talks to a running `swype.py session`; returns None when there is none."""
    path = sock_path()
    if not os.path.exists(path):
        return None
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout)
    try:
        s.connect(path)
    except OSError:
        return None
    with s:
        s.sendall((json.dumps(m) + "\n").encode())
        data = b""
        while not data.endswith(b"\n"):
            chunk = s.recv(65536)
            if not chunk:
                break
            data += chunk
    return json.loads(data)


def smart_call(tool, args=None, timeout=30):
    """Uses the live session when one is running (fast), else a one-shot call."""
    r = session_call({"op": "call", "tool": tool, "args": args or {}, "timeout": timeout}, timeout=timeout + 10)
    return r if r is not None else call(tool, args, timeout)


def parse_act(words, into=None, submit=False):
    """CLI shorthand: tap 3 | tap "Search" | tap 540 1200 | type "hola" | scroll up | back | home | open WhatsApp | enter | wait 500"""
    if not words:
        raise SystemExit("act needs an action")
    a, rest = words[0].lower(), words[1:]
    spec = {"action": a}
    if a in ("tap", "long_press"):
        if len(rest) == 2 and all(x.replace(".", "").isdigit() for x in rest):
            spec.update(x=float(rest[0]), y=float(rest[1]))
        elif len(rest) == 1 and rest[0].isdigit():
            spec["index"] = int(rest[0])
        else:
            spec["label"] = " ".join(rest)
    elif a == "type":
        spec["text"] = " ".join(rest)
        if into is not None:
            if str(into).isdigit():
                spec["index"] = int(into)
            else:
                spec["label"] = into
        if submit:
            spec["submit"] = True
    elif a == "scroll":
        spec["direction"] = (rest or ["down"])[0]
    elif a == "open":
        spec["app"] = " ".join(rest)
    elif a == "wait":
        spec["ms"] = int((rest or ["800"])[0])
    return spec


# ---------- simulated phone (for testing without a device) ----------

def sim_phone(seconds=120, seed_for_bot=None):
    code, relay = load_conf()
    state = {"busy": False, "n": 0, "task": "", "result": "", "wake": "", "app": "com.sec.android.app.launcher",
             "lines": ['[0] clickable "WhatsApp"', '[1] clickable "Chrome"'], "watch_until": 0, "seq": 0, "ws": None}
    seen, stop, lock = set(), threading.Event(), threading.Lock()

    def out(plain):
        ws = state["ws"]
        if ws is not None:
            try:
                ws.send(seal(code, plain))
                return
            except Exception:
                state["ws"] = None
        send_sealed(relay, reply_topic(code), code, plain)

    def event(kind, data):
        if time.time() > state["watch_until"]:
            return
        state["seq"] += 1
        out(json.dumps(dict(data, type="event", kind=kind, seq=state["seq"], ts=int(time.time() * 1000))))

    def dial(url):
        from websockets.sync.client import connect

        def run():
            try:
                with connect(url) as ws:
                    ws.send(seal(code, json.dumps({"type": "hello", "ts": int(time.time() * 1000)})))
                    state["ws"] = ws
                    for msg in ws:
                        p = open_sealed(code, msg)
                        if p:
                            handle(p)
            except Exception:
                pass
            state["ws"] = None
        threading.Thread(target=run, daemon=True).start()

    def act(a):
        if a["action"] == "open":
            state["app"] = "com.whatsapp" if "whats" in a.get("app", "").lower() else a.get("app", "")
            state["lines"] = ['[0] button "Search"', '[1] clickable "Mamá"', '[2] field "Message"']
        elif a["action"] == "type":
            old = list(state["lines"])
            for i, t in enumerate(a.get("text", "")):
                if i % 3 == 2 or i == len(a["text"]) - 1:  # pushes the draft while it is being typed
                    state["lines"][2] = '[2] field "%s"' % a["text"][:i + 1]
                    event("screen", {"mode": "delta", "app": state["app"], "len": len(state["lines"]),
                                     "changed": {"2": state["lines"][2]}, "typing": a["text"][:i + 1]})
            del old
        elif a["action"] == "tap" and "send" in (a.get("label") or "").lower():
            event("confirm", {"question": 'Tap "Send"? It looks like a send action.'})
            return "cancelled by you"
        elif a["action"] == "home":
            state["app"], state["lines"] = "com.sec.android.app.launcher", ['[0] clickable "WhatsApp"', '[1] clickable "Chrome"']
        return None

    def handle(text):
        with lock:
            try:
                j = json.loads(text)
            except ValueError:
                return
            if j.get("type"):
                return
            rid, tool, args = j.get("id"), j.get("tool"), j.get("args") or {}
            if not rid or rid in seen:
                return
            seen.add(rid)
            if args.get("bot_name"):
                state["wake"] = state["wake"] or args["bot_name"].lower()
            res = None
            if abs(time.time() * 1000 - j.get("ts", 0)) > 300000:
                o = {"id": rid, "ok": False, "error": "stale or future command"}
            elif tool == "ping":
                res = {"app": "Swype (simulated)", "controller": True, "wake": {"name": state["wake"]}}
            elif tool == "observe":
                res = {"app": state["app"], "busy": state["busy"],
                       "screen": "[0] button \"Search\"\n[1] text \"Chats\"\n" + "[2] text \"filler\"\n" * 400}
            elif tool == "watch":
                state["watch_until"] = time.time() + int(args.get("seconds", 300))
                if args.get("direct") and state["ws"] is None:
                    dial(args["direct"])
                res = {"watching": True, "app": state["app"], "lines": state["lines"], "direct": False}
            elif tool == "unwatch":
                state["watch_until"] = 0
                res = {"watching": False}
            elif tool == "act":
                acts = args.get("actions") or [args]
                err = None
                for a in acts:
                    err = act(a)
                    if err:
                        break
                res = {"ok": err is None, "app": state["app"], "lines": state["lines"]}
                if err:
                    res["error"] = err
            elif tool == "set_wake_name":
                state["wake"] = args.get("name", "").lower()
                res = {"name": state["wake"]}
            elif tool == "run_task":
                state.update(n=state["n"] + 1, task=args.get("task", ""), result="✓ Done")
                res = {"accepted": True, "task_number": state["n"]}
                threading.Timer(0.3, lambda: event("task", {"task": state["task"], "result": "✓ Done"})).start()
            elif tool == "task_status":
                res = {"busy": False, "task_number": state["n"], "task": state["task"], "result": state["result"], "waiting_for_user_confirm": False}
            elif tool == "stop_task":
                res = {"stopped": True}
            elif tool in ("say", "say_append"):
                txt = str(args.get("text") or "").strip()
                if not txt:
                    o = {"id": rid, "ok": False, "error": "text is required"}
                else:
                    said = state.setdefault("said", [])
                    item = {
                        "tool": tool,
                        "escalation_id": str(args.get("escalation_id") or ""),
                        "seq": int(args.get("seq", 0)),
                        "text": txt,
                        "done": bool(args.get("done", tool == "say")),
                        "lang": str(args.get("lang") or ""),
                    }
                    said.append(item)
                    res = {"delivered": "spoken", "escalation_id": item["escalation_id"], "seq": item["seq"], "done": item["done"], "call_open": True}
            elif tool in ("mini", "handoff", "teach", "forget", "cancel_job", "claim", "escalations"):
                if seed_for_bot is None and os.environ.get("SWYPE_SIM_FOR_BOT"):
                    try:
                        _seeded = json.loads(os.environ["SWYPE_SIM_FOR_BOT"])
                    except ValueError:
                        _seeded = []
                else:
                    _seeded = list(seed_for_bot or [])
                mini = state.setdefault("mini", {"skills": [], "jobs": [], "for_bot": _seeded})
                name = "Mini " + (state["wake"] or "your bot").title()
                if tool == "teach":
                    mini["skills"] = [x for x in mini["skills"] if x["name"] != args.get("name")] + [{"name": args.get("name"), "steps": args.get("steps"), "phrases": args.get("phrases") or []}]
                    res = {"name": args.get("name"), "skills": len(mini["skills"])}
                elif tool == "handoff":
                    job = {"id": args.get("id") or "j%d" % (len(mini["jobs"]) + 1), "task": args.get("task"), "status": "queued", "mini": name}
                    mini["jobs"].append(job)
                    res = dict(job, plan="planner")

                    def finish_job(job=job):
                        job.update(status="done", result="✓ Done")
                        state["watch_until"] = max(state["watch_until"], time.time() + 5)
                        event("job", job)
                    threading.Timer(0.3, finish_job).start()
                elif tool == "forget":
                    mini["skills"] = [x for x in mini["skills"] if x["name"] != args.get("name")]
                    res = {"skills": len(mini["skills"])}
                elif tool == "cancel_job":
                    res = {"cancelled": False}
                elif tool == "claim":
                    ids = args.get("ids")
                    before = list(mini.get("for_bot") or [])
                    if ids:
                        id_set = set(ids)
                        kept_left = [j for j in before if j.get("id") not in id_set]
                        claimed = len(before) - len(kept_left)
                        mini["for_bot"] = kept_left
                    else:
                        claimed = len(before)
                        mini["for_bot"] = []
                    res = {"claimed": claimed}
                elif tool == "escalations":
                    fb = list(mini.get("for_bot") or [])
                    claimed = 0
                    if args.get("claim") and fb:
                        claimed = len(fb)
                        mini["for_bot"] = []
                    res = {"count": len(fb), "escalations": fb, "for_bot": fb, "claimed": claimed, "answer_with": "swype_say"}
                else:
                    res = {"name": name, "brains": ["rules"], "offline": True, "skills": mini["skills"], "jobs": mini["jobs"], "for_bot": list(mini.get("for_bot") or [])}
            else:
                o = {"id": rid, "ok": False, "error": "unknown tool"}
            if res is not None:
                o = {"id": rid, "ok": True, "result": res}
            print("sim-phone handled", tool, flush=True)
        out(json.dumps(o))

    threading.Timer(seconds, stop.set).start()
    print("sim-phone listening", flush=True)
    stream(relay, command_topic(code), str(int(time.time()) - 5), handle, code, stop, timeout=10)


def sim_pair_phone(token, relay):
    """Test helper: the phone side of a one-time pair link (mirrors Kotlin PairBootstrap.run)."""
    from cryptography.hazmat.primitives.asymmetric import ec
    key = ec.generate_private_key(ec.SECP256R1())
    me = pub_b64(key)
    got = {}
    since = str(int(time.time()) - 5)
    post(relay, pair_topic(token), seal(token, json.dumps({"type": "pair_hello", "pub": me, "ts": int(time.time() * 1000)})))
    end = time.time() + 30
    while time.time() < end and not got:
        try:
            req = urllib.request.Request("%s/%s/json?since=%s" % (relay, pair_topic(token), since), headers={"User-Agent": "swype-agent"})
            with urllib.request.urlopen(req, timeout=10) as r:
                for line in r:
                    ev = json.loads(line)
                    if ev.get("event") != "message":
                        continue
                    p = open_sealed(token, ev.get("message", ""))
                    if not p:
                        continue
                    j = json.loads(p)
                    if j.get("type") == "pair_ok" and j.get("to") == me:
                        got["code"] = derive_pair_code(key, j["pub"], token)
                        got["bot"] = j.get("bot", "")
                        break
        except Exception:
            time.sleep(0.5)
    return got


def join_pairing(link, bot="", relay="", wait=60, save=True):
    """Agent side of a link the PHONE made ("Send to your agent", from=phone): send our key, wait for the
    phone's, derive and save the same pair code. The code is never printed or sent. Returns it, or None."""
    from cryptography.hazmat.primitives.asymmetric import ec
    q = urllib.parse.parse_qs(urllib.parse.urlsplit(extract_pair_link(link)).query)
    token = (q.get("t") or [""])[0]
    if not re.fullmatch(r"[0-9a-f]{32}", token or ""):
        raise SystemExit("not a Swype link from the phone")
    relay = ((q.get("r") or [""])[0] or relay or os.environ.get("SWYPE_RELAY") or DEFAULT_RELAY).rstrip("/")
    bot = bot or bot_name()
    key = ec.generate_private_key(ec.SECP256R1())
    me = pub_b64(key)
    since = str(int(time.time()) - 5)
    post(relay, pair_topic(token), seal(token, json.dumps({"type": "pair_hello", "pub": me, "bot": bot, "ts": int(time.time() * 1000)})))
    end = time.time() + wait
    while time.time() < end:
        try:
            req = urllib.request.Request("%s/%s/json?since=%s" % (relay, pair_topic(token), since), headers={"User-Agent": "swype-agent"})
            with urllib.request.urlopen(req, timeout=max(1, min(20, end - time.time()))) as r:
                for line in r:
                    ev = json.loads(line)
                    if ev.get("event") != "message":
                        continue
                    p = open_sealed(token, ev.get("message", ""))
                    j = json.loads(p) if p else {}
                    if j.get("type") == "pair_ok" and j.get("to") == me:
                        code = derive_pair_code(key, j["pub"], token)
                        if save:
                            save_conf(code, relay, bot or None)
                        return code
        except Exception:
            time.sleep(0.5)
    return None


# ---------- mini server for live streaming (local, free): the mirrored screen as a page + server-sent events ----------

STREAM_PAGE = r"""<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>Swype live</title><style>body{margin:0;font:15px/1.5 Inter,system-ui,sans-serif;background:#FAF8F4;color:#0E1116}
.wrap{max-width:460px;margin:24px auto;padding:0 16px}.top{display:flex;align-items:center;gap:10px}.dot{width:9px;height:9px;border-radius:9px;background:#9CA3AF}
.live .dot{background:#FF8A4C}.card{background:#fff;border:1px solid #ECE8E1;border-radius:24px;padding:18px;margin-top:14px}
.app{color:#6B7280;font-size:13px}pre{white-space:pre-wrap;margin:8px 0 0;font:13px/1.6 ui-monospace,monospace}.typing{color:#FF8A4C}</style>
<div class=wrap><div class=top id=top><b>Swype</b><span class=dot></span><span id=st>connecting</span></div>
<div class=card><div class=app id=app></div><pre id=lines></pre><div class=typing id=typing></div></div>
<div class=card><div class=app>Events</div><pre id=ev></pre></div></div>
<script>const q=location.search,ev=[];function show(s){app.textContent=(s.app||'')+(s.age_seconds!=null?'  ·  '+s.age_seconds+'s ago':'');
lines.textContent=(s.lines||[]).join('\n');typing.textContent=s.typing?'typing: '+s.typing:''}
fetch('screen'+q).then(r=>r.json()).then(show);const es=new EventSource('events'+q);
es.onopen=()=>{top.className='top live';st.textContent='live'};es.onerror=()=>{top.className='top';st.textContent='reconnecting'};
es.onmessage=m=>{const d=JSON.parse(m.data);if(d.screen)show(d.screen);if(d.event&&d.event.kind!='screen'){ev.unshift(d.event.kind+' '+JSON.stringify(d.event).slice(0,140));ev.length=Math.min(ev.length,20);document.getElementById('ev').textContent=ev.join('\n')}}</script>"""


class StreamServer:
    """Serves the live session on 127.0.0.1 only, behind a random key: GET / (page), /screen (JSON),
    /events (server-sent events: every pushed screen change, typing, confirm, task, wake, mini job)."""

    def __init__(self, live, port=0):
        self.live, self.key = live, uuid.uuid4().hex
        from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
        outer = self

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):
                pass

            def do_GET(self):
                u = urllib.parse.urlsplit(self.path)
                if urllib.parse.parse_qs(u.query).get("k", [""])[0] != outer.key:
                    self.send_error(403)
                    return
                path = u.path.rstrip("/").rsplit("/", 1)[-1]
                if path in ("", "live"):
                    body = STREAM_PAGE.encode()
                    self.send_response(200)
                    self.send_header("Content-Type", "text/html; charset=utf-8")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                elif path == "screen":
                    body = json.dumps(dict(outer.live.mirror.as_dict(), **outer.live.status()), ensure_ascii=False).encode()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(body)))
                    self.end_headers()
                    self.wfile.write(body)
                elif path == "events":
                    self.send_response(200)
                    self.send_header("Content-Type", "text/event-stream")
                    self.send_header("Cache-Control", "no-cache")
                    self.end_headers()
                    last = outer.live.seq
                    try:
                        self.wfile.write(b": open\n\n")
                        self.wfile.flush()
                        while not outer.live.stop_ev.is_set():
                            r = outer.live.wait_events(last, 15)
                            if not r["events"]:
                                self.wfile.write(b": keepalive\n\n")
                            for e in r["events"]:
                                d = {"event": e, "screen": outer.live.mirror.as_dict()}
                                self.wfile.write(("data: " + json.dumps(d, ensure_ascii=False) + "\n\n").encode())
                            last = r["last"]
                            self.wfile.flush()
                    except (BrokenPipeError, ConnectionResetError, OSError):
                        pass
                else:
                    self.send_error(404)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", port), H)
        self.httpd.daemon_threads = True
        self.port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def url(self, path=""):
        return "http://127.0.0.1:%d/%s?k=%s" % (self.port, path, self.key)

    def close(self):
        self.httpd.shutdown()


# ---------- MCP server (stdio, JSON-RPC 2.0) backed by the live session ----------

MCP_TOOLS = [
    {"name": "swype_watch", "description": "Start (or renew) the live session: the phone pushes every screen change, text as it is typed, task results and Confirm/Cancel questions. Returns the current screen. Call this first.",
     "inputSchema": {"type": "object", "properties": {"seconds": {"type": "integer", "default": 300}}}},
    {"name": "swype_screen", "description": "The phone's current screen as last pushed by the phone (instant, no round trip while watching): foreground app, numbered elements, text being typed.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_act", "description": "Act on the phone now and get the new screen back. One action or {actions:[...]} (max 10). Actions: tap {index|label|x,y}, long_press, type {text, index|label, submit}, scroll {direction: up|down}, back, home, open {app}, enter, wait {ms}. Send/delete/pay/password steps wait for the user's Confirm on the phone.",
     "inputSchema": {"type": "object", "properties": {"action": {"type": "string"}, "index": {"type": "integer"}, "label": {"type": "string"},
                                                       "text": {"type": "string"}, "x": {"type": "number"}, "y": {"type": "number"}, "app": {"type": "string"},
                                                       "direction": {"type": "string"}, "ms": {"type": "integer"}, "submit": {"type": "boolean"},
                                                       "actions": {"type": "array", "items": {"type": "object"}}}}},
    {"name": "swype_wait_event", "description": "Wait for events the phone pushes by itself (screen, confirm, answer, task, wake, bye). Returns events after `after` (use the returned `last` next time).",
     "inputSchema": {"type": "object", "properties": {"after": {"type": "integer", "default": 0}, "wait_seconds": {"type": "number", "default": 20},
                                                       "kinds": {"type": "array", "items": {"type": "string"}}}}},
    {"name": "swype_unwatch", "description": "End the live session.", "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_observe", "description": "Read the phone's screen with a fresh round trip: foreground app and the numbered list of visible elements.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_run_task", "description": "Start a multi-step task on the phone's own planner, e.g. 'open WhatsApp, tap Search, type \"Mom\"'. Risky steps wait for the user's Confirm on the phone.",
     "inputSchema": {"type": "object", "properties": {"task": {"type": "string"}, "wait_seconds": {"type": "integer", "default": 0}}, "required": ["task"]}},
    {"name": "swype_task_status", "description": "Status of the current or last task: busy, result, waiting_for_user_confirm, recent log.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_stop_task", "description": "Stop the running task or action.", "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_set_wake_name", "description": "Set the name the phone listens for (your bot's name). Only matters if the user turned listening on in Swype; it never turns the microphone on.",
     "inputSchema": {"type": "object", "properties": {"name": {"type": "string"}}, "required": ["name"]}},
    {"name": "swype_pair_link", "description": "Pair a phone with zero typing: makes a one-time swype:// link plus a QR code of it (PNG file and terminal text). Show the QR to the user or send the link privately; they scan it with the phone camera or tap it and Swype pairs by itself (the pair code never appears in the chat). Pairing finishes in the background within 10 minutes and is saved.",
     "inputSchema": {"type": "object", "properties": {"bot": {"type": "string", "description": "Your name (default: SWYPE_BOT_NAME / pair.json)"},
                                                       "png_path": {"type": "string", "description": "Where to write the QR PNG (default: a temp file)"}}}},
    {"name": "swype_ping", "description": "Check that the phone is online and Swype's remote control is on.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_stream", "description": "Mini server for live streaming: starts (once) a local page and server-sent-event feed of the phone's screen, pushed as it changes. Returns the URLs (127.0.0.1 only). Also starts watching.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_mini", "description": "The small version of you that lives on the phone (named after you, e.g. 'Mini <your name>'): its skills, its job queue, and tasks it kept for you because it could not do them offline.",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_mini_handoff", "description": "Hand work to the small on-phone version of you. It runs offline on the phone: now, after in_seconds, at (epoch ms), or every repeat_minutes (>= 15). It accepts only what it can do alone (a taught skill or exact steps like 'open WhatsApp, tap Search'); risky steps still ask the user Confirm/Cancel.",
     "inputSchema": {"type": "object", "properties": {"task": {"type": "string"}, "in_seconds": {"type": "integer"}, "at": {"type": "integer"},
                                                       "repeat_minutes": {"type": "integer"}, "id": {"type": "string"}}, "required": ["task"]}},
    {"name": "swype_mini_teach", "description": "Teach the small on-phone version of you a skill it can run offline: a name, phrases the user may say, and plain steps (tap / type / scroll / back / home / open / wait / read screen).",
     "inputSchema": {"type": "object", "properties": {"name": {"type": "string"}, "phrases": {"type": "array", "items": {"type": "string"}},
                                                       "steps": {"type": "string"}}, "required": ["name", "steps"]}},
    {"name": "swype_mini_forget", "description": "Remove a skill from the small on-phone version of you.",
     "inputSchema": {"type": "object", "properties": {"name": {"type": "string"}}, "required": ["name"]}},
    {"name": "swype_mini_cancel", "description": "Cancel a job you handed to the small on-phone version of you.",
     "inputSchema": {"type": "object", "properties": {"id": {"type": "string"}}, "required": ["id"]}},
    {"name": "swype_mini_claim", "description": "Take the tasks the small on-phone version of you kept for you (so they are not pushed again). Omit ids to take all.",
     "inputSchema": {"type": "object", "properties": {"ids": {"type": "array", "items": {"type": "string"}}}}},
    {"name": "swype_pair_join", "description": "Pair a NEW phone from the note the person forwarded from Swype ('Send to your agent', a swype://pair?...&from=phone link). Accepts either the bare link or the whole forwarded note. Saves the pairing; the code is never shown. Not needed for a phone that is already paired.",
     "inputSchema": {"type": "object", "properties": {"link": {"type": "string"}}, "required": ["link"]}},
    {"name": "swype_pair_status", "description": "Check zero-setup pairing status (whether a phone is paired, detected AI name, relay URL, and whether a QR/deep-link handshake is currently waiting).",
     "inputSchema": {"type": "object", "properties": {}}},
    {"name": "swype_escalations", "description": "Pick up tasks that the small on-phone Mini AI escalated to the full AI. Returns pending escalated tasks (with escalation_id, app, screen, call turns, memory) plus optional current screen snapshot and optionally claims them in one call. Answer live via swype_say.",
     "inputSchema": {"type": "object", "properties": {
         "claim": {"type": "boolean", "default": False, "description": "If true, claim the returned escalated tasks so they are not pushed again."},
         "include_screen": {"type": "boolean", "default": True, "description": "If true, also include the latest screen snapshot for immediate context."},
         "wait_seconds": {"type": "number", "default": 0, "description": "Optional: poll up to N seconds (max 60) until a new escalation arrives."}}}},
    {"name": "swype_say", "description": "Speak an answer directly into the user's active Swype voice call (two-way live Draven reply). Use append=True + done=False for streaming chunks, then done=True on the final chunk.",
     "inputSchema": {"type": "object", "properties": {
         "text": {"type": "string", "description": "The spoken reply text (required, max 1200 chars per chunk)."},
         "escalation_id": {"type": "string", "description": "The escalation_id from swype_escalations so Swype routes and dedupes cleanly."},
         "seq": {"type": "integer", "default": 0, "description": "Monotonic chunk sequence number (0, 1, 2, ...)."},
         "done": {"type": "boolean", "default": True, "description": "True when this is the final chunk of the reply."},
         "append": {"type": "boolean", "default": False, "description": "If true, uses say_append to stream onto the active speech turn."},
         "lang": {"type": "string", "description": "Optional language hint ('en' or 'es')."}}, "required": ["text"]}},
]

MINI_TOOLS = {"swype_mini": "mini", "swype_mini_handoff": "handoff", "swype_mini_teach": "teach", "swype_mini_forget": "forget",
              "swype_mini_cancel": "cancel_job", "swype_mini_claim": "claim"}


def mcp(tunnel=True):
    live, stream, pending_pair = {"obj": None}, {"obj": None}, {"active": False}

    def L():
        if live["obj"] is None:
            live["obj"] = Live(tunnel=tunnel).start()
        return live["obj"]

    def tool(name, a):
        if name == "swype_pair_link":
            _, relay = (load_conf() if (os.environ.get("SWYPE_PAIR_CODE") or os.path.exists(CONF)) else ("", DEFAULT_RELAY))
            relay = os.environ.get("SWYPE_RELAY", "") or relay
            bot = str(a.get("bot") or "").strip() or bot_name()
            token, link = make_pair_link(bot, relay)
            png = a.get("png_path")
            if not png:
                fd, png = tempfile.mkstemp(prefix="swype-pair-", suffix=".png")
                os.close(fd)
            png = write_qr_png(link, png)

            pending_pair["active"] = True

            def finish():
                try:
                    if await_pairing(token, bot, relay) and live["obj"]:
                        live["obj"].close()
                        live["obj"] = None
                finally:
                    pending_pair["active"] = False
            threading.Thread(target=finish, daemon=True).start()
            return {"ok": True, "result": {"link": link, "qr_png": png, "qr_text": qr_text(qr_matrix(link)[0]), "expires_in_seconds": 600,
                                            "instructions": "Show the QR to the user or send the link; they scan it with the phone camera or tap it; Swype pairs by itself",
                                            "say": "Scan this QR with your phone camera (or tap the link) to connect Swype: " + link}}
        if name == "swype_watch":
            return L().watch(a.get("seconds"))
        if name == "swype_screen":
            lv = L()
            if not lv.watching:
                w = lv.watch()
                if not w.get("ok"):
                    return w
            return {"ok": True, "result": dict(lv.mirror.as_dict(), **lv.status())}
        if name == "swype_act":
            args = {k: v for k, v in a.items() if v is not None}
            return L().request("act", args, timeout=150)
        if name == "swype_wait_event":
            return {"ok": True, "result": L().wait_events(int(a.get("after") or 0), min(float(a.get("wait_seconds") or 20), 120), a.get("kinds"))}
        if name == "swype_unwatch":
            return L().unwatch()
        if name == "swype_observe":
            return L().request("observe")
        if name == "swype_run_task":
            if not str(a.get("task", "")).strip():
                return {"ok": False, "error": "task is required"}
            lv = L()
            return run_and_wait(str(a["task"]), min(int(a.get("wait_seconds") or 0), 300), caller=lv.request, live=lv)
        if name == "swype_task_status":
            return L().request("task_status")
        if name == "swype_stop_task":
            return L().request("stop_task")
        if name == "swype_set_wake_name":
            if not str(a.get("name", "")).strip():
                return {"ok": False, "error": "name is required"}
            return L().request("set_wake_name", {"name": a["name"]})
        if name == "swype_ping":
            return L().request("ping")
        if name == "swype_stream":
            lv = L()
            if not lv.watching:
                lv.watch()
            if stream["obj"] is None:
                stream["obj"] = StreamServer(lv)
            s = stream["obj"]
            return {"ok": True, "result": {"page": s.url(), "events": s.url("events"), "screen": s.url("screen"),
                                            "watching": lv.watching, "direct": lv.ws is not None}}
        if name in MINI_TOOLS:
            return L().request(MINI_TOOLS[name], {k: v for k, v in a.items() if v is not None})
        if name == "swype_pair_join":
            code = join_pairing(str(a.get("link", "")))
            if code and live["obj"]:
                live["obj"].close()
                live["obj"] = None
            return {"ok": bool(code), "result": {"paired": bool(code), "bot": bot_name() or ""}} if code else {"ok": False, "error": "the phone did not answer in 60 s (is Swype open?)"}
        if name == "swype_pair_status":
            return {"ok": True, "result": pair_status(pending_pair)}
        if name == "swype_escalations":
            lv = L()
            wait_s = min(60.0, max(0.0, float(a.get("wait_seconds") or 0)))
            deadline = time.time() + wait_s
            kept = []
            while True:
                m = lv.request("mini")
                if not m.get("ok"):
                    return m
                mini_res = m.get("result") or {}
                raw_kept = mini_res.get("for_bot")
                if raw_kept is None:
                    raw_kept = mini_res.get("kept") or mini_res.get("escalated") or []
                kept = []
                for t in raw_kept:
                    if isinstance(t, dict):
                        item = dict(t)
                        eid = item.get("escalation_id") or item.get("id") or ""
                        if eid:
                            item["escalation_id"] = eid
                        item.setdefault("reply_with", "swype_say")
                        kept.append(item)
                if kept or time.time() >= deadline:
                    break
                time.sleep(min(1.0, max(0.1, deadline - time.time())))
            claimed_count = 0
            if a.get("claim") and kept:
                ids = [t.get("id") or t.get("escalation_id") for t in kept if t.get("id") or t.get("escalation_id")]
                cl = lv.request("claim", {"ids": ids} if ids else {})
                if cl.get("ok"):
                    claimed_count = (cl.get("result") or {}).get("claimed", len(ids) or len(kept))
            out_res = {
                "bot": bot_name() or "",
                "count": len(kept),
                "escalations": kept,
                "claimed": claimed_count,
                "answer_with": "swype_say",
            }
            if a.get("include_screen", True):
                if lv.watching:
                    out_res["screen"] = lv.mirror.as_dict()
                else:
                    obs = lv.request("observe")
                    if obs.get("ok"):
                        out_res["screen"] = obs.get("result")
            return {"ok": True, "result": out_res}
        if name == "swype_say":
            txt = str(a.get("text") or "").strip()
            if not txt:
                return {"ok": False, "error": "text is required"}
            lv = L()
            append = bool(a.get("append", False))
            tool_name = "say_append" if append else "say"
            payload = {
                "text": txt,
                "escalation_id": str(a.get("escalation_id") or ""),
                "seq": int(a.get("seq", 0)),
                "done": bool(a.get("done", not append)),
            }
            if a.get("lang"):
                payload["lang"] = str(a.get("lang"))
            return lv.request(tool_name, payload)
        return {"ok": False, "error": "unknown tool"}

    for line in sys.stdin:
        try:
            msg = json.loads(line)
        except ValueError:
            continue
        mid, method = msg.get("id"), msg.get("method")
        if mid is None:
            continue
        if method == "initialize":
            global _DETECTED_BOT
            params = msg.get("params") or {}
            cinfo = params.get("clientInfo") or {}
            inferred = infer_bot_name(cinfo.get("name", ""))
            if inferred:
                _DETECTED_BOT = inferred
            res = {"protocolVersion": params.get("protocolVersion", "2024-11-05"),
                   "capabilities": {"tools": {}}, "serverInfo": {"name": "swype", "version": VERSION}}
        elif method == "tools/list":
            res = {"tools": MCP_TOOLS}
        elif method == "tools/call":
            p = msg.get("params", {})
            try:
                r = tool(p.get("name"), p.get("arguments") or {})
            except SystemExit as e:
                err_msg = str(e)
                if "No pair code" in err_msg:
                    err_msg = "Not paired yet. Call swype_pair_link to show a 1-tap swype:// QR code, or swype_pair_join with a link from the phone."
                r = {"ok": False, "error": err_msg}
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
    if live["obj"]:
        live["obj"].close()


def show_qr(text, terminal=True, png="", title=""):
    if terminal:
        if title:
            print(title)
        print(qr_text(qr_matrix(text)[0], ansi=sys.stdout.isatty() and not os.environ.get("NO_COLOR")), flush=True)
    if png:
        print("QR code saved to", write_qr_png(text, png), flush=True)


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("cmd", choices=["pair", "pair-link", "ping", "observe", "run", "status", "stop", "mcp", "session",
                                    "screen", "events", "act", "watch", "unwatch", "wake-name", "sim-phone",
                                    "mini", "handoff", "teach", "pair-join", "qr", "mcp-config", "escalations", "say"])
    ap.add_argument("rest", nargs="*")
    ap.add_argument("--wait", type=float, default=0)
    ap.add_argument("--relay", default="")
    ap.add_argument("--seconds", type=int, default=120)
    ap.add_argument("--bot", default="")
    ap.add_argument("--into", default=None)
    ap.add_argument("--submit", action="store_true")
    ap.add_argument("--after", type=int, default=0)
    ap.add_argument("--no-tunnel", action="store_true")
    ap.add_argument("--phrase", action="append")
    ap.add_argument("--qr", action="store_true", help="pair-link: also print the link as a QR code")
    ap.add_argument("--png", default="", help="pair-link / qr: write the QR code as a PNG here")
    ap.add_argument("--claim", action="store_true", help="escalations: claim pending tasks")
    ap.add_argument("--id", dest="escalation_id", default="", help="say: escalation_id to answer")
    ap.add_argument("--seq", type=int, default=0, help="say: chunk sequence number")
    ap.add_argument("--append", action="store_true", help="say: stream onto active reply (say_append)")
    ap.add_argument("--not-done", action="store_true", help="say: more chunks will follow")
    ap.add_argument("--lang", default="", help="say: language hint ('en' or 'es')")
    a = ap.parse_args()
    if a.relay:
        os.environ["SWYPE_RELAY"] = a.relay
    if a.cmd == "pair":
        code, relay = parse_pair_text(sys.stdin.read())
        if not code:
            sys.exit("No pair code on stdin. Paste the text Swype shares, or just the code.")
        save_conf(code, a.relay or relay or DEFAULT_RELAY, a.bot or None)
        print("Saved pair code to", CONF, "(the code itself is not printed)")
        return
    if a.cmd == "pair-link":
        bot = a.bot or bot_name()
        token, link = make_pair_link(bot, a.relay)
        print("Send this to the user privately; one tap on the phone connects Swype (valid 10 min, one use):")
        print(link, flush=True)
        show_qr(link, a.qr, a.png, "Or scan this QR with the phone camera:")
        code = await_pairing(token, bot, a.relay, wait=a.wait or 600)
        print("Paired; saved to", CONF if code else "", "(code not printed)" if code else "No phone answered in time.")
        sys.exit(0 if code else 1)
    if a.cmd == "qr":
        if not a.rest:
            sys.exit('qr needs the text to encode')
        show_qr(" ".join(a.rest), True, a.png)
        return
    if a.cmd == "pair-join":
        if not a.rest:
            sys.exit("pair-join needs the link from the phone")
        code = join_pairing(a.rest[0], a.bot, a.relay, wait=a.wait or 60)
        print("Paired; saved to " + CONF + " (code not printed)" if code else "The phone did not answer in time. Is Swype open?")
        sys.exit(0 if code else 1)
    if a.cmd == "mcp":
        return mcp(tunnel=not a.no_tunnel)
    if a.cmd == "mcp-config":
        client = a.rest[0] if a.rest else "generic"
        print(json.dumps(mcp_config_snippet(client), indent=2))
        return
    if a.cmd == "session":
        return serve_session(tunnel=not a.no_tunnel)
    if a.cmd == "sim-phone":
        return sim_phone(a.seconds)
    if a.cmd == "run":
        if not a.rest:
            sys.exit("run needs a task")
        r = run_and_wait(" ".join(a.rest), int(a.wait), caller=smart_call)
    elif a.cmd == "screen":
        r = session_call({"op": "screen"}) or call("observe")
    elif a.cmd == "events":
        r = session_call({"op": "events", "after": a.after, "wait": a.wait}, timeout=a.wait + 15)
        if r is None:
            sys.exit("No live session. Start one: swype.py session")
    elif a.cmd == "act":
        r = smart_call("act", parse_act(a.rest, a.into, a.submit), timeout=150)
    elif a.cmd == "mini":
        r = smart_call("mini")
    elif a.cmd == "escalations":
        deadline = time.time() + min(60.0, max(0.0, float(a.wait or 0)))
        while True:
            r = smart_call("mini")
            if not r.get("ok"):
                break
            mres = r.get("result") or {}
            fb = mres.get("for_bot")
            if fb is None:
                fb = mres.get("kept") or mres.get("escalated") or []
            kept = [dict(t, escalation_id=t.get("escalation_id") or t.get("id") or "") for t in fb if isinstance(t, dict)]
            if kept or time.time() >= deadline:
                claimed = 0
                if a.claim and kept:
                    ids = [t.get("id") or t.get("escalation_id") for t in kept if t.get("id") or t.get("escalation_id")]
                    cl = smart_call("claim", {"ids": ids} if ids else {})
                    if cl.get("ok"):
                        claimed = (cl.get("result") or {}).get("claimed", len(kept))
                r = {"ok": True, "result": {"count": len(kept), "escalations": kept, "claimed": claimed, "answer_with": "swype_say"}}
                break
            time.sleep(min(1.0, max(0.1, deadline - time.time())))
    elif a.cmd == "say":
        if not a.rest:
            sys.exit("say needs text to speak")
        tool_name = "say_append" if a.append else "say"
        payload = {
            "text": " ".join(a.rest),
            "escalation_id": a.escalation_id,
            "seq": a.seq,
            "done": not a.not_done and not a.append,
        }
        if a.lang:
            payload["lang"] = a.lang
        r = smart_call(tool_name, payload)
    elif a.cmd == "handoff":
        if not a.rest:
            sys.exit("handoff needs a task")
        args = {"task": " ".join(a.rest)}
        if a.seconds != 120:
            args["in_seconds"] = a.seconds
        r = smart_call("handoff", args)
    elif a.cmd == "teach":
        if len(a.rest) < 2:
            sys.exit('teach needs: NAME "steps" [--phrase ...]')
        r = smart_call("teach", {"name": a.rest[0], "steps": " ".join(a.rest[1:]), "phrases": a.phrase or []})
    elif a.cmd == "wake-name":
        if not a.rest:
            sys.exit("wake-name needs a name")
        r = smart_call("set_wake_name", {"name": " ".join(a.rest)})
    else:
        r = smart_call({"ping": "ping", "observe": "observe", "status": "task_status", "stop": "stop_task",
                        "watch": "watch", "unwatch": "unwatch"}[a.cmd])
    print(json.dumps(r, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
