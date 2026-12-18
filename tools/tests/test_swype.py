"""Tests for tools/swype.py. Run: python3 -m unittest discover -s tools/tests"""
import urllib.parse
import json, os, subprocess, sys, tempfile, threading, time, unittest

HERE = os.path.dirname(os.path.abspath(__file__))
TOOL = os.path.join(HERE, "..", "swype.py")
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, HERE)
import swype  # noqa: E402
import fake_relay  # noqa: E402

CODE = "0123456789abcdef0123456789abcdef"


class Crypto(unittest.TestCase):
    def test_topics_match_kotlin(self):
        self.assertEqual("swype-3b1eea4153383c6ede01ba9863e946a8", swype.command_topic(CODE))
        self.assertEqual("swype-dfe2697b06b2c22ae504fedd30b8dccc", swype.reply_topic(CODE))

    def test_known_vector_matches_kotlin_fixture(self):
        sealed = swype.seal(CODE, '{"hello":"mundo ñ"}', iv=bytes(range(12)))
        self.assertEqual('{"hello":"mundo ñ"}', swype.open_sealed(CODE, sealed))
        kotlin_fixture = "AAECAwQFBgcICQoLUzt9vcM6UOO1DN/IyJ4jBfMi4T7zPFvG2W3bV56cHoiNnlZTTvm16zxsG8gKbNvsdOVtdwUT+Tw="
        self.assertEqual('{"hello":"mundo ñ"}', swype.open_sealed(CODE, kotlin_fixture))

    def test_wrong_code_and_tamper_fail(self):
        s = swype.seal(CODE, "screen")
        self.assertIsNone(swype.open_sealed("f" * 32, s))
        self.assertIsNone(swype.open_sealed(CODE, s[:20] + ("B" if s[20] == "A" else "A") + s[21:]))

    def test_frames_reassemble_out_of_order(self):
        big = "\n".join('[%d] text "%s"' % (i, os.urandom(8).hex()) for i in range(3000))
        f = swype.frames("m1", swype.seal(CODE, big))
        self.assertGreater(len(f), 1)
        self.assertTrue(all(len(x) < 4096 for x in f))
        a, out = swype.Assembler(), None
        for x in reversed(f):
            out = a.add(x) or out
        self.assertEqual(big, swype.open_sealed(CODE, out))
        self.assertIsNone(swype.Assembler().add("garbage"))
        self.assertIsNone(swype.Assembler().add("s1|x|0|999999999|p"))


class Pair(unittest.TestCase):
    def test_parse_share_text(self):
        self.assertEqual((CODE, ""), swype.parse_pair_text("Swype pair code: " + CODE))
        self.assertEqual((CODE, "https://relay.example"), swype.parse_pair_text("Swype pair code: %s\nRelay: https://relay.example/" % CODE))
        self.assertEqual((CODE, ""), swype.parse_pair_text("  " + CODE.upper() + "  \n"))
        self.assertEqual(("", ""), swype.parse_pair_text("hello there"))

    def test_pair_saves_mode_600_without_printing_code(self):
        with tempfile.TemporaryDirectory() as home:
            env = dict(os.environ, HOME=home)
            env.pop("SWYPE_PAIR_CODE", None)
            p = subprocess.run([sys.executable, TOOL, "pair"], input="Swype pair code: " + CODE, env=env,
                               capture_output=True, text=True, timeout=30)
            self.assertEqual(0, p.returncode, p.stderr)
            self.assertNotIn(CODE, p.stdout + p.stderr)
            conf = os.path.join(home, ".config", "swype", "pair.json")
            self.assertEqual(0o600, os.stat(conf).st_mode & 0o777)
            self.assertEqual(CODE, json.load(open(conf))["code"])


class EndToEnd(unittest.TestCase):
    """Agent CLI and MCP server against the simulated phone, through a local fake relay."""

    @classmethod
    def setUpClass(cls):
        cls.srv = fake_relay.start()
        cls.relay = "http://127.0.0.1:%d" % cls.srv.server_address[1]
        # A private, unused session socket: a real `swype.py session` on this machine must not answer the CLI.
        cls.env = dict(os.environ, SWYPE_PAIR_CODE=CODE, SWYPE_RELAY=cls.relay,
                       SWYPE_SESSION_SOCK=os.path.join(tempfile.gettempdir(), "swype-test-%d.sock" % os.getpid()))
        cls.phone = subprocess.Popen([sys.executable, TOOL, "sim-phone", "--seconds", "60"], env=cls.env,
                                     stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        cls.phone.stdout.readline()  # "sim-phone listening"
        time.sleep(0.5)

    @classmethod
    def tearDownClass(cls):
        cls.phone.kill()
        cls.srv.shutdown()

    def cli(self, *args):
        p = subprocess.run([sys.executable, TOOL] + list(args), env=self.env, capture_output=True, text=True, timeout=60)
        self.assertEqual(0, p.returncode, p.stderr)
        return json.loads(p.stdout)

    def test_cli_tools(self):
        self.assertTrue(self.cli("ping")["ok"])
        obs = self.cli("observe")
        self.assertIn("Search", obs["result"]["screen"])
        r = self.cli("run", "open WhatsApp", "--wait", "20")
        self.assertTrue(r["ok"])
        self.assertEqual("open WhatsApp", r["result"]["task"])
        self.assertTrue(self.cli("status")["ok"])
        self.assertTrue(self.cli("stop")["result"]["stopped"])

    def test_mcp(self):
        msgs = [
            {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"protocolVersion": "2024-11-05"}},
            {"jsonrpc": "2.0", "method": "notifications/initialized"},
            {"jsonrpc": "2.0", "id": 2, "method": "tools/list"},
            {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "swype_observe", "arguments": {}}},
            {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "swype_run_task", "arguments": {"task": ""}}},
            {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "swype_stop_task", "arguments": {}}},
        ]
        p = subprocess.run([sys.executable, TOOL, "mcp", "--no-tunnel"], input="".join(json.dumps(m) + "\n" for m in msgs),
                           env=self.env, capture_output=True, text=True, timeout=90)
        out = {j["id"]: j for j in map(json.loads, p.stdout.splitlines())}
        self.assertEqual({1, 2, 3, 4, 5}, set(out))
        names = {t["name"] for t in out[2]["result"]["tools"]}
        self.assertTrue({"swype_observe", "swype_run_task", "swype_task_status", "swype_stop_task", "swype_ping",
                         "swype_watch", "swype_screen", "swype_act", "swype_wait_event", "swype_set_wake_name", "swype_pair_link"} <= names)
        self.assertFalse(out[3]["result"]["isError"])
        self.assertTrue(out[4]["result"]["isError"])
        self.assertFalse(out[5]["result"]["isError"])

    def test_no_phone_times_out_cleanly(self):
        env = dict(self.env, SWYPE_PAIR_CODE="f" * 32)
        os.environ.update(env)
        try:
            r = swype.call("ping", timeout=3)
        finally:
            os.environ["SWYPE_PAIR_CODE"] = CODE
        self.assertFalse(r["ok"])
        self.assertIn("no reply", r["error"])


class Mirror(unittest.TestCase):
    def test_full_then_deltas(self):
        m = swype.ScreenMirror()
        m.apply({"mode": "full", "app": "com.whatsapp", "lines": ["a", "b", "c"]})
        m.apply({"mode": "delta", "app": "com.whatsapp", "len": 3, "changed": {"1": "B"}, "typing": "Hol"})
        self.assertEqual(["a", "B", "c"], m.lines)
        self.assertEqual("Hol", m.typing)
        m.apply({"mode": "delta", "app": "com.whatsapp", "len": 2, "changed": {}})
        self.assertEqual(["a", "B"], m.lines)
        m.apply({"mode": "delta", "app": "com.whatsapp", "len": 4, "changed": {"3": "d"}})
        self.assertEqual(["a", "B", "", "d"], m.lines)
        m.apply({"mode": "same", "app": "com.whatsapp", "typing": "Hola"})
        self.assertEqual(["a", "B", "", "d"], m.lines)
        self.assertEqual("Hola", m.typing)


class ActShorthand(unittest.TestCase):
    def test_parse(self):
        self.assertEqual({"action": "tap", "index": 3}, swype.parse_act(["tap", "3"]))
        self.assertEqual({"action": "tap", "label": "New chat"}, swype.parse_act(["tap", "New", "chat"]))
        self.assertEqual({"action": "tap", "x": 540.0, "y": 1200.0}, swype.parse_act(["tap", "540", "1200"]))
        self.assertEqual({"action": "type", "text": "hola", "index": 7, "submit": True}, swype.parse_act(["type", "hola"], "7", True))
        self.assertEqual({"action": "scroll", "direction": "up"}, swype.parse_act(["scroll", "up"]))
        self.assertEqual({"action": "open", "app": "WhatsApp"}, swype.parse_act(["open", "WhatsApp"]))


class Pairing(unittest.TestCase):
    """One-time pair link: phone and bot derive the same code; the code never appears in the link."""

    def test_link_pairs_without_showing_the_code(self):
        srv = fake_relay.start()
        relay = "http://127.0.0.1:%d" % srv.server_address[1]
        try:
            with tempfile.TemporaryDirectory() as home:
                old = swype.CONF
                swype.CONF = os.path.join(home, "pair.json")
                try:
                    token, link = swype.make_pair_link("Draven", relay)
                    self.assertIn("t=" + token, link)
                    self.assertIn("b=Draven", link)
                    box = {}
                    t = threading.Thread(target=lambda: box.update(code=swype.await_pairing(token, "Draven", relay, wait=20)))
                    t.start()
                    time.sleep(0.5)
                    phone = swype.sim_pair_phone(token, relay)
                    t.join(25)
                    self.assertEqual(32, len(phone["code"]))
                    self.assertEqual(phone["code"], box["code"])
                    self.assertEqual("Draven", phone["bot"])
                    self.assertNotIn(phone["code"], link)
                    conf = json.load(open(swype.CONF))
                    self.assertEqual((phone["code"], "Draven"), (conf["code"], conf["bot"]))
                    self.assertEqual(0o600, os.stat(swype.CONF).st_mode & 0o777)
                finally:
                    swype.CONF = old
        finally:
            srv.shutdown()


class PhoneMadeLink(unittest.TestCase):
    """A new phone shares one note ("Send to your agent"); the agent joins and both derive the same code."""

    def host_phone(self, token, relay, box):
        # Mirrors Kotlin PairBootstrap.host: wait for the agent's key, answer with ours.
        from cryptography.hazmat.primitives.asymmetric import ec
        import urllib.request
        key = ec.generate_private_key(ec.SECP256R1())
        since = str(int(time.time()) - 5)
        end = time.time() + 20
        while time.time() < end:
            with urllib.request.urlopen("%s/%s/json?since=%s" % (relay, swype.pair_topic(token), since), timeout=10) as r:
                for line in r:
                    ev = json.loads(line)
                    p = swype.open_sealed(token, ev.get("message", "")) if ev.get("event") == "message" else None
                    j = json.loads(p) if p else {}
                    if j.get("type") == "pair_hello":
                        box["code"] = swype.derive_pair_code(key, j["pub"], token)
                        box["bot"] = j.get("bot")
                        swype.post(relay, swype.pair_topic(token), swype.seal(token, json.dumps(
                            {"type": "pair_ok", "pub": swype.pub_b64(key), "to": j["pub"], "phone": True})))
                        return

    def test_agent_joins_from_forwarded_note(self):
        srv = fake_relay.start()
        relay = "http://127.0.0.1:%d" % srv.server_address[1]
        try:
            with tempfile.TemporaryDirectory() as home:
                old = swype.CONF
                swype.CONF = os.path.join(home, "pair.json")
                try:
                    token = os.urandom(16).hex()
                    link = "swype://pair?t=%s&from=phone&r=%s" % (token, urllib.parse.quote(relay, safe=""))
                    box = {}
                    t = threading.Thread(target=self.host_phone, args=(token, relay, box))
                    t.start()
                    time.sleep(0.3)
                    code = swype.join_pairing('"%s"' % link, bot="Jarvis", wait=20)
                    t.join(10)
                    self.assertEqual(32, len(code))
                    self.assertEqual(box["code"], code)
                    self.assertEqual("Jarvis", box["bot"])  # the phone learns the agent's name: the mini follows it
                    self.assertNotIn(code, link)
                    self.assertEqual("Jarvis", json.load(open(swype.CONF))["bot"])
                    with self.assertRaises(SystemExit):
                        swype.join_pairing("swype://pair?t=nothex")
                finally:
                    swype.CONF = old
        finally:
            srv.shutdown()


def _unhex(rows):
    rows = rows.split()
    return [[bool(int(r, 16) >> (len(rows) - 1 - x) & 1) for x in range(len(rows))] for r in rows]


def _png_info(data):
    import struct, zlib
    assert data[:8] == b"\x89PNG\r\n\x1a\n"
    pos, chunks = 8, {}
    while pos < len(data):
        n, = struct.unpack(">I", data[pos:pos + 4])
        kind, body = data[pos + 4:pos + 8], data[pos + 8:pos + 8 + n]
        assert struct.unpack(">I", data[pos + 8 + n:pos + 12 + n])[0] == zlib.crc32(kind + body) & 0xFFFFFFFF
        chunks[kind] = chunks.get(kind, b"") + body
        pos += 12 + n
    w, h, depth, color = struct.unpack(">IIBB", chunks[b"IHDR"][:10])
    raw, stride = zlib.decompress(chunks[b"IDAT"]), (w * depth + 7) // 8 + 1
    rows = [raw[i * stride + 1:(i + 1) * stride] for i in range(h)]
    assert all(raw[i * stride] == 0 for i in range(h))
    px = lambda x, y: (rows[y][x // 8] >> (7 - x % 8)) & 1  # 1 = white
    return w, h, depth, color, px


# Expected matrices (hex rows, MSB = left column), verified bit-for-bit against python-qrcode and segno.
HELLO_1M_MASK2 = ("1fc17f 104a41 175d5d 17555d 17555d 105a41 1fd57f 001400 17c67c 0c2fec 1661ce 0e9f9c 116d85 001d08 "
                  "1fca46 105caf 175225 1751f8 175924 10459c 1fd716")
ALPHA_1L_MASK0 = ("1fc77f 104841 175e5d 17415d 17455d 104041 1fd57f 001b00 1df6c4 0a3aea 107b73 193410 1eea75 0012ea "
                  "1fdbfb 105a30 175275 1746e0 175f35 105902 1fd877")
V7M_MASK3 = ("1fd190aaf97f 10502a887a41 174c30ca125d 1752cd504b5d 174837ff0f5d 10469f1fc041 1fd55555557f 001bcd17a000 "
             "16e6ffff074b 00284400e107 06d401e0cf2f 103c5adeb6a1 077b54588a00 17396d1e88fe 156633646258 0db4c42b301c "
             "0bc953e03fe5 0b9dcc789419 04e7f77e8ce2 1336f1af22da 1dfe9bf345fc 11182b11431f 05552b505d57 1718db1a9d18 "
             "19fc77f0edf8 11a4c2eca28a 15fcb7554920 08030cd172cc 076f7716ba54 1439a02284b3 1f4b05e48ca4 1d219e8fa180 "
             "12f946e705a6 01100750c2cf 01590990dfc7 0f166a2ab751 1366a5f081f0 001cdb1c891e 1fd245556958 105fb31b711c "
             "1746c1f0bff5 1751024b9789 175b985c8f62 1046babfa069 1fdc1883c5fc")


class QrCode(unittest.TestCase):
    """Stdlib QR encoder: byte mode, RS over GF(256), interleaving, format/version info, masks."""

    def test_reed_solomon_known_vector(self):
        # The classic "HELLO WORLD" 1-M example (alphanumeric data codewords -> 10 ECC codewords).
        data = [32, 91, 11, 120, 209, 114, 220, 77, 67, 64, 236, 17, 236, 17, 236, 17]
        self.assertEqual([196, 35, 39, 119, 235, 215, 231, 226, 93, 23], swype.rs_ecc(data, 10))

    def test_format_and_version_bch(self):
        self.assertEqual(0b110011000101111, swype.qr_format_bits("L", 4))
        self.assertEqual(0b101010000010010, swype.qr_format_bits("M", 0))
        self.assertEqual(0b000111110010010100, swype._qr_version_bits(7))
        self.assertEqual(0b101000110001101001, swype._qr_version_bits(40))

    def test_capacity_and_version_selection(self):
        self.assertEqual((16, 19, 64, 669), (swype.qr_capacity(1, "M"), swype.qr_capacity(1, "L"),
                                             swype.qr_capacity(4, "M"), swype.qr_capacity(20, "M")))
        self.assertEqual((1, "M"), swype.qr_matrix("x" * 14)[1:3])
        self.assertEqual((2, "M"), swype.qr_matrix("x" * 15)[1:3])
        self.assertEqual((10, "M"), swype.qr_matrix("x" * 181)[1:3])  # v9-M holds 180 bytes
        self.assertEqual((10, "M"), swype.qr_matrix("x" * 213)[1:3])  # 216 codewords - 16-bit length field
        self.assertEqual((11, "M"), swype.qr_matrix("x" * 214)[1:3])
        self.assertEqual((40, "L"), swype.qr_matrix("x" * 2953)[1:3])  # too long for M: falls back to L
        with self.assertRaises(ValueError):
            swype.qr_matrix("x" * 2954)

    def test_known_matrices(self):
        for data, ecl, ver, mask, rows in ((b"HELLO WORLD", "M", 1, 2, HELLO_1M_MASK2), (b"ABCDEFGHIJKLMNOPQ", "L", 1, 0, ALPHA_1L_MASK0),
                                           (b"swype qr v7 " * 10, "M", 7, 3, V7M_MASK3)):
            m, v, e, k = swype.qr_matrix(data, ecl, ver, mask)
            self.assertEqual((ver, ecl, mask), (v, e, k))
            self.assertEqual(_unhex(rows), m, (data, ver))

    def test_structure_and_format_decode(self):
        for text in ("a", "swype://pair?t=" + "ab" * 16 + "&b=Draven", "x" * 300):
            m, ver, ecl, mask = swype.qr_matrix(text)
            n = len(m)
            self.assertEqual(4 * ver + 17, n)
            for cx, cy in ((0, 0), (n - 7, 0), (0, n - 7)):  # finder patterns
                for dy in range(7):
                    for dx in range(7):
                        self.assertEqual(max(abs(dx - 3), abs(dy - 3)) != 2, m[cy + dy][cx + dx])
            for i in range(8, n - 8):  # timing
                self.assertEqual(i % 2 == 0, m[6][i])
                self.assertEqual(i % 2 == 0, m[i][6])
            self.assertTrue(m[n - 8][8])  # dark module
            bits = [m[i][8] for i in (0, 1, 2, 3, 4, 5, 7, 8)] + [m[8][x] for x in (7, 5, 4, 3, 2, 1, 0)]
            word = sum(b << i for i, b in enumerate(bits))
            self.assertEqual(swype.qr_format_bits(ecl, mask), word)
            copy = [m[8][n - 1 - i] for i in range(8)] + [m[n - 15 + i][8] for i in range(8, 15)]
            self.assertEqual(word, sum(b << i for i, b in enumerate(copy)))
            self.assertEqual(mask, min(range(8), key=lambda k: swype.qr_penalty(swype.qr_matrix(text, ecl, ver, k)[0])))

    def test_png_and_text_render(self):
        m = swype.qr_matrix("HELLO WORLD", "M", 1, 2)[0]
        w, h, depth, color, px = _png_info(swype.qr_png_bytes(m, scale=3, border=4))
        self.assertEqual((87, 87, 1, 0), (w, h, depth, color))
        for y in range(h):
            for x in range(w):
                mx, my = x // 3 - 4, y // 3 - 4
                dark = 0 <= mx < 21 and 0 <= my < 21 and m[my][mx]
                self.assertEqual(0 if dark else 1, px(x, y))
        plain = swype.qr_text(m).split("\n")
        self.assertEqual(15, len(plain))  # (21 + 8) rows, two per line
        self.assertTrue(all(len(r) == 29 for r in plain))
        self.assertEqual("█" * 29, plain[0])  # light quiet zone drawn as blocks
        self.assertEqual("████ ▄▄▄▄▄ ", plain[2][:11])
        ansi = swype.qr_text(m, ansi=True).split("\n")
        self.assertTrue(ansi[0].startswith("\x1b[30;107m") and ansi[0].endswith("\x1b[0m"))
        self.assertEqual(" " * 29, ansi[0][len("\x1b[30;107m"):-len("\x1b[0m")])

    def test_pair_link_round_trip(self):
        token, link = swype.make_pair_link("Grok Bot", "https://relay.example/")
        m, ver, ecl, mask = swype.qr_matrix(link)
        self.assertEqual("M", ecl)
        # Read the data codewords back out of the matrix (unmask + zigzag) and parse the link again.
        fresh = swype.qr_matrix(link, ecl, ver, mask)[0]
        self.assertEqual(m, fresh)
        n, f = len(m), swype._QR_MASKS[mask]
        fn = self._function_map(ver)
        bits = []
        for right in range(n - 1, 0, -2):
            right -= right <= 6
            up = ((right + 1) & 2) == 0
            for vert in range(n):
                y = n - 1 - vert if up else vert
                bits += [int(m[y][x] ^ f(x, y)) for x in (right, right - 1) if not fn[y][x]]
        cw = [int("".join(map(str, bits[i:i + 8])), 2) for i in range(0, len(bits) - 7, 8)]
        nb = swype._QR_BLOCKS[ecl][ver - 1]
        cap = swype.qr_capacity(ver, ecl)
        short = cap // nb
        nlong = cap % nb
        blocks = [[] for _ in range(nb)]
        it = iter(cw)
        for i in range(short + 1):
            for b in range(nb):
                if i < short or b >= nb - nlong:
                    blocks[b].append(next(it))
        stream = sum(blocks, [])
        bitstr = "".join("{:08b}".format(c) for c in stream)
        self.assertEqual("0100", bitstr[:4])
        length = int(bitstr[4:12], 2)
        payload = bytes(int(bitstr[12 + 8 * i:20 + 8 * i], 2) for i in range(length)).decode()
        self.assertEqual(link, payload)
        q = urllib.parse.parse_qs(urllib.parse.urlparse(payload).query)
        self.assertEqual(([token], ["Grok Bot"], ["https://relay.example"]), (q["t"], q["b"], q["r"]))

    @staticmethod
    def _function_map(ver):
        """Non-data modules, straight from the spec: finders + separators + format areas, timing,
        alignment patterns, version info (v7+)."""
        n = 4 * ver + 17
        fn = [[False] * n for _ in range(n)]
        for y in range(n):
            for x in range(n):
                fn[y][x] = (x < 9 and y < 9) or (x >= n - 8 and y < 9) or (x < 9 and y >= n - 8) or x == 6 or y == 6 \
                    or (ver >= 7 and ((x >= n - 11 and y < 6) or (y >= n - 11 and x < 6)))
        al = swype._qr_align(ver)
        for cy in al:
            for cx in al:
                if not fn[cy][cx]:
                    for y in range(cy - 2, cy + 3):
                        for x in range(cx - 2, cx + 3):
                            fn[y][x] = True
        return fn

    def test_cli_qr_and_png(self):
        with tempfile.TemporaryDirectory() as d:
            path = os.path.join(d, "q.png")
            p = subprocess.run([sys.executable, TOOL, "qr", "HELLO WORLD", "--png", path], capture_output=True, text=True, timeout=30,
                               env=dict(os.environ, NO_COLOR="1"))
            self.assertEqual(0, p.returncode, p.stderr)
            self.assertIn(swype.qr_text(swype.qr_matrix("HELLO WORLD")[0]), p.stdout)
            self.assertIn(path, p.stdout)
            with open(path, "rb") as f:
                w, h, _, _, px = _png_info(f.read())
            m = swype.qr_matrix("HELLO WORLD")[0]
            self.assertEqual(((len(m) + 8) * 8,) * 2, (w, h))
            self.assertEqual(0, px(4 * 8, 4 * 8))  # finder corner dark
            self.assertEqual(1, px(0, 0))  # quiet zone light
            p = subprocess.run([sys.executable, TOOL, "qr"], capture_output=True, text=True, timeout=30)
            self.assertNotEqual(0, p.returncode)

    def test_cli_pair_link_qr_png(self):
        srv = fake_relay.start()
        relay = "http://127.0.0.1:%d" % srv.server_address[1]
        try:
            with tempfile.TemporaryDirectory() as home:
                path = os.path.join(home, "pair.png")
                env = dict(os.environ, HOME=home, NO_COLOR="1")
                env.pop("SWYPE_PAIR_CODE", None)
                p = subprocess.run([sys.executable, TOOL, "pair-link", "--bot", "Claude", "--relay", relay, "--qr", "--png", path, "--wait", "1"],
                                   env=env, capture_output=True, text=True, timeout=30)
                self.assertEqual(1, p.returncode)  # no phone answered: unchanged behaviour
                link = next(l for l in p.stdout.splitlines() if l.startswith("swype://pair?"))
                self.assertIn(swype.qr_text(swype.qr_matrix(link)[0]), p.stdout)
                self.assertIn("No phone answered in time.", p.stdout)
                self.assertTrue(os.path.exists(path))
                self.assertFalse(os.path.exists(os.path.join(home, ".config", "swype", "pair.json")))
        finally:
            srv.shutdown()

    def test_mcp_pair_link_pairs_in_background(self):
        srv = fake_relay.start()
        relay = "http://127.0.0.1:%d" % srv.server_address[1]
        try:
            with tempfile.TemporaryDirectory() as home:
                env = dict(os.environ, HOME=home, SWYPE_RELAY=relay)
                env.pop("SWYPE_PAIR_CODE", None)
                env.pop("SWYPE_BOT_NAME", None)
                png = os.path.join(home, "qr.png")
                mcp = subprocess.Popen([sys.executable, TOOL, "mcp", "--no-tunnel"], env=env, stdin=subprocess.PIPE,
                                       stdout=subprocess.PIPE, text=True)
                try:
                    mcp.stdin.write(json.dumps({"jsonrpc": "2.0", "id": 1, "method": "tools/list"}) + "\n")
                    mcp.stdin.write(json.dumps({"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {
                        "name": "swype_pair_link", "arguments": {"bot": "ChatGPT", "png_path": png}}}) + "\n")
                    mcp.stdin.flush()
                    tools = json.loads(mcp.stdout.readline())["result"]["tools"]
                    schema = next(t for t in tools if t["name"] == "swype_pair_link")["inputSchema"]["properties"]
                    self.assertEqual({"bot", "png_path"}, set(schema))
                    res = json.loads(mcp.stdout.readline())["result"]
                    self.assertFalse(res["isError"])
                    r = json.loads(res["content"][0]["text"])
                    self.assertEqual(png, r["qr_png"])
                    self.assertTrue(r["instructions"].startswith("Show the QR to the user"))
                    self.assertEqual(swype.qr_text(swype.qr_matrix(r["link"])[0]), r["qr_text"])
                    with open(png, "rb") as f:
                        self.assertEqual(b"\x89PNG", f.read(4))
                    q = urllib.parse.parse_qs(urllib.parse.urlparse(r["link"]).query)
                    self.assertEqual(["ChatGPT"], q["b"])
                    phone = swype.sim_pair_phone(q["t"][0], relay)
                    self.assertEqual("ChatGPT", phone["bot"])
                    conf = os.path.join(home, ".config", "swype", "pair.json")
                    end = time.time() + 15
                    while time.time() < end and not os.path.exists(conf):
                        time.sleep(0.2)
                    with open(conf) as f:
                        saved = json.load(f)
                    self.assertEqual((phone["code"], "ChatGPT"), (saved["code"], saved["bot"]))
                    self.assertNotIn(phone["code"], json.dumps(r))
                finally:
                    mcp.stdin.close()
                    mcp.wait(15)
                    mcp.stdout.close()
        finally:
            srv.shutdown()


class LiveSession(unittest.TestCase):
    """The live session against the simulated phone: watch, direct link, pushed events, direct actions."""

    @classmethod
    def setUpClass(cls):
        cls.srv = fake_relay.start()
        cls.relay = "http://127.0.0.1:%d" % cls.srv.server_address[1]
        cls.code = os.urandom(16).hex()
        cls.env = dict(os.environ, SWYPE_PAIR_CODE=cls.code, SWYPE_RELAY=cls.relay, SWYPE_BOT_NAME="Draven", SWYPE_DIRECT_LOCAL="1")
        cls.phone = subprocess.Popen([sys.executable, TOOL, "sim-phone", "--seconds", "90"], env=cls.env,
                                     stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        cls.phone.stdout.readline()
        time.sleep(0.5)

    @classmethod
    def tearDownClass(cls):
        cls.phone.kill()
        cls.srv.shutdown()

    def mcp(self, calls, timeout=90):
        msgs = [{"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}}]
        for i, (name, args) in enumerate(calls):
            msgs.append({"jsonrpc": "2.0", "id": 10 + i, "method": "tools/call", "params": {"name": name, "arguments": args}})
        p = subprocess.run([sys.executable, TOOL, "mcp", "--no-tunnel"], input="".join(json.dumps(m) + "\n" for m in msgs),
                           env=self.env, capture_output=True, text=True, timeout=timeout)
        out = {j["id"]: j for j in map(json.loads, p.stdout.splitlines())}
        return [(not out[10 + i]["result"]["isError"], json.loads(out[10 + i]["result"]["content"][0]["text"])) for i in range(len(calls))]

    def test_mcp_live_session(self):
        r = self.mcp([
            ("swype_watch", {"seconds": 60}),
            ("swype_act", {"action": "open", "app": "WhatsApp"}),
            ("swype_screen", {}),
            ("swype_act", {"action": "type", "text": "Hola mamá", "index": 2}),
            ("swype_wait_event", {"after": 0, "wait_seconds": 3, "kinds": ["screen"]}),
            ("swype_act", {"action": "tap", "label": "Send"}),
            ("swype_wait_event", {"after": 0, "wait_seconds": 3, "kinds": ["confirm"]}),
            ("swype_set_wake_name", {"name": "Jarvis"}),
            ("swype_ping", {}),
            ("swype_run_task", {"task": "open Chrome"}),
            ("swype_wait_event", {"after": 0, "wait_seconds": 5, "kinds": ["task"]}),
        ])
        ok = [x[0] for x in r]
        self.assertEqual([True] * 11, ok, r)
        watch, opened, screen, typed, typing_events, send, confirm, wake, ping, task, task_ev = [x[1] for x in r]
        self.assertTrue(watch["watching"])
        self.assertTrue(watch["direct"], "phone should have dialed the direct link")
        self.assertEqual("com.whatsapp", opened["app"])
        self.assertEqual("com.whatsapp", screen["app"])
        self.assertTrue(screen["direct"])
        drafts = [e.get("typing") for e in typing_events["events"]]
        self.assertIn("Hola mamá", drafts)
        self.assertGreater(len(drafts), 1, "draft text should stream while typing")
        self.assertEqual("cancelled by you", send["error"])
        self.assertIn("Send", confirm["events"][0]["question"])
        self.assertEqual("jarvis", wake["name"])
        self.assertEqual("jarvis", ping["wake"]["name"])
        self.assertEqual("✓ Done", task_ev["events"][0]["result"])

    def test_mini_agent_and_stream_through_mcp(self):
        r = self.mcp([
            ("swype_mini_teach", {"name": "call mom", "phrases": ["llama a mamá"], "steps": "open WhatsApp, tap \"Mamá\""}),
            ("swype_mini_handoff", {"task": "open WhatsApp, tap Search"}),
            ("swype_wait_event", {"after": 0, "wait_seconds": 5, "kinds": ["job"]}),
            ("swype_mini", {}),
            ("swype_stream", {}),
            ("swype_set_wake_name", {"name": "Nova"}),
            ("swype_mini", {}),
        ])
        self.assertEqual([True] * 7, [x[0] for x in r], r)
        taught, job, job_ev, mini, stream, _, mini2 = [x[1] for x in r]
        self.assertEqual(1, taught["skills"])
        self.assertEqual("queued", job["status"])
        self.assertEqual("done", job_ev["events"][0]["status"])
        self.assertTrue(mini["name"].startswith("Mini "))
        self.assertEqual("Mini Nova", mini2["name"])  # follows whichever bot is connected, never hardcoded
        self.assertTrue(stream["page"].startswith("http://127.0.0.1:"))
        self.assertIn("k=", stream["events"])

    def test_session_daemon_for_cli(self):
        with tempfile.TemporaryDirectory() as d:
            env = dict(self.env, SWYPE_SESSION_SOCK=os.path.join(d, "s.sock"))
            daemon = subprocess.Popen([sys.executable, TOOL, "session", "--no-tunnel"], env=env, stdout=subprocess.PIPE, text=True)
            try:
                first = json.loads(daemon.stdout.readline())
                self.assertTrue(first["watch_ok"])

                def cli(*args):
                    p = subprocess.run([sys.executable, TOOL] + list(args), env=env, capture_output=True, text=True, timeout=60)
                    self.assertEqual(0, p.returncode, p.stderr)
                    return json.loads(p.stdout)
                t0 = time.time()
                act = cli("act", "open", "WhatsApp")
                self.assertTrue(act["ok"])
                self.assertEqual("direct", act["via"])
                self.assertEqual("com.whatsapp", cli("screen")["result"]["app"])
                cli("act", "type", "hola", "--into", "2")
                ev = cli("events", "--wait", "2")
                self.assertTrue(any(e.get("typing") == "hola" for e in ev["result"]["events"]))
                self.assertLess(time.time() - t0, 20)

                # Mini server for live streaming: the page, the screen, and pushed events, all local.
                import urllib.request, urllib.error
                url = first["stream"]
                self.assertTrue(url.startswith("http://127.0.0.1:"))
                with self.assertRaises(urllib.error.HTTPError):
                    urllib.request.urlopen(url.split("?")[0], timeout=5)  # no key: refused
                self.assertIn("Swype live", urllib.request.urlopen(url, timeout=5).read().decode())
                base, q = url.split("?")
                self.assertEqual("com.whatsapp", json.loads(urllib.request.urlopen(base + "screen?" + q, timeout=5).read())["app"])
                feed = urllib.request.urlopen(base + "events?" + q, timeout=15)
                threading.Timer(0.5, lambda: cli("act", "type", "streamed", "--into", "2")).start()
                got = None
                end = time.time() + 15
                while time.time() < end and got is None:
                    line = feed.readline().decode()
                    if line.startswith("data: "):
                        d = json.loads(line[6:])
                        if d["event"].get("typing") == "streamed":
                            got = d
                feed.close()
                self.assertIsNotNone(got, "typing should stream to the page as it happens")
                self.assertIn('[2] field "streamed"', got["screen"]["lines"])
            finally:
                daemon.terminate()
                daemon.wait(10)




class McpBridge(unittest.TestCase):
    def test_infer_bot_name(self):
        self.assertEqual("Claude", swype.infer_bot_name("claude-desktop"))
        self.assertEqual("Claude", swype.infer_bot_name("claude-code"))
        self.assertEqual("ChatGPT", swype.infer_bot_name("chatgpt-desktop"))
        self.assertEqual("ChatGPT", swype.infer_bot_name("openai-codex"))
        self.assertEqual("Grok", swype.infer_bot_name("grok-bot"))
        self.assertEqual("Cursor", swype.infer_bot_name("cursor-vscode"))
        self.assertEqual("Gemini", swype.infer_bot_name("gemini-cli"))
        self.assertEqual("Perplexity", swype.infer_bot_name("perplexity-app"))
        self.assertEqual("", swype.infer_bot_name("mcp-client"))
        self.assertEqual("", swype.infer_bot_name(""))

    def test_mcp_initialize_autonames_pair_link(self):
        with tempfile.TemporaryDirectory() as td:
            env = {k: v for k, v in os.environ.items() if not k.startswith("SWYPE_")}
            env["HOME"] = td
            env["SWYPE_RELAY"] = "https://ntfy.sh"
            msgs = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize",
                 "params": {"protocolVersion": "2024-11-05", "clientInfo": {"name": "claude-desktop", "version": "1.0"}}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call",
                 "params": {"name": "swype_pair_link", "arguments": {"png_path": os.path.join(td, "qr.png")}}},
            ]
            p = subprocess.run([sys.executable, TOOL, "mcp", "--no-tunnel"],
                               input="".join(json.dumps(m) + "\n" for m in msgs),
                               env=env, capture_output=True, text=True, timeout=30)
            out = {j["id"]: j for j in map(json.loads, p.stdout.splitlines())}
            self.assertEqual(swype.VERSION, out[1]["result"]["serverInfo"]["version"])
            self.assertFalse(out[2]["result"]["isError"])
            res = json.loads(out[2]["result"]["content"][0]["text"])
            self.assertIn("b=Claude", res["link"])

    def test_run_and_wait_wakes_immediately_on_task_event(self):
        class FakeLive:
            def __init__(self):
                self.seq = 10
                self.cond = threading.Condition()
                self.events = []

            def push(self, ev):
                with self.cond:
                    self.seq += 1
                    e = dict(ev, n=self.seq)
                    self.events.append(e)
                    self.cond.notify_all()

            def wait_events(self, after=0, wait=0.0, kinds=None):
                end = time.time() + max(0.0, wait)
                with self.cond:
                    while True:
                        out = [e for e in self.events if e["n"] > after and (not kinds or e.get("kind") in kinds)]
                        if out or time.time() >= end:
                            return {"events": out, "last": self.seq}
                        self.cond.wait(end - time.time())

        live = FakeLive()
        calls = []

        def fake_caller(tool, args=None):
            calls.append(tool)
            if tool == "run_task":
                threading.Timer(0.08, lambda: live.push({"kind": "task", "task_number": 7, "result": "✓ Done"})).start()
                return {"ok": True, "result": {"accepted": True, "task_number": 7, "busy": True}}
            if tool == "task_status":
                return {"ok": True, "result": {"busy": False, "task_number": 7, "result": "✓ Done", "waiting_for_user_confirm": False}}
            raise AssertionError(tool)

        t0 = time.time()
        res = swype.run_and_wait("open WhatsApp", 15, caller=fake_caller, live=live)
        elapsed = time.time() - t0
        self.assertTrue(res["ok"])
        self.assertEqual("✓ Done", res["result"]["result"])
        self.assertLess(elapsed, 1.5)
        self.assertEqual(["run_task", "task_status"], calls)

    def test_run_and_wait_wakes_immediately_on_confirm_event(self):
        class FakeLive:
            def __init__(self):
                self.seq = 3
                self.cond = threading.Condition()
                self.events = []

            def push(self, ev):
                with self.cond:
                    self.seq += 1
                    self.events.append(dict(ev, n=self.seq))
                    self.cond.notify_all()

            def wait_events(self, after=0, wait=0.0, kinds=None):
                end = time.time() + max(0.0, wait)
                with self.cond:
                    while True:
                        out = [e for e in self.events if e["n"] > after and (not kinds or e.get("kind") in kinds)]
                        if out or time.time() >= end:
                            return {"events": out, "last": self.seq}
                        self.cond.wait(end - time.time())

        live = FakeLive()

        def fake_caller(tool, args=None):
            if tool == "run_task":
                threading.Timer(0.08, lambda: live.push({"kind": "confirm", "question": "Tap Send?"})).start()
                return {"ok": True, "result": {"accepted": True, "task_number": 8, "busy": True}}
            return {"ok": True, "result": {"busy": True, "task_number": 8, "waiting_for_user_confirm": True}}

        t0 = time.time()
        res = swype.run_and_wait("tap Send", 15, caller=fake_caller, live=live)
        elapsed = time.time() - t0
        self.assertTrue(res["result"]["waiting_for_user_confirm"])
        self.assertLess(elapsed, 1.5)


if __name__ == "__main__":
    unittest.main()


class ZeroSetupMcp(unittest.TestCase):
    def test_extract_pair_link_from_forwarded_note(self):
        link = "swype://pair?t=0123456789abcdef0123456789abcdef&from=phone"
        self.assertEqual(link, swype.extract_pair_link(link))
        note = "Tap to connect my phone to Swype:\n" + link + "\nSent from Swype"
        self.assertEqual(link, swype.extract_pair_link(note))
        md = "[Connect phone](" + link + ")"
        self.assertEqual(link, swype.extract_pair_link(md))

    def test_infer_bot_name_expanded_clients(self):
        self.assertEqual("Windsurf", swype.infer_bot_name("windsurf-ide"))
        self.assertEqual("Gemini", swype.infer_bot_name("gemini-cli"))
        self.assertEqual("Grok", swype.infer_bot_name("grok-bot"))
        self.assertEqual("Cline", swype.infer_bot_name("cline-vscode"))
        self.assertEqual("OpenClaw", swype.infer_bot_name("openclaw-agent"))

    def test_mcp_config_snippet(self):
        cfg = swype.mcp_config_snippet("claude")
        self.assertIn("mcpServers", cfg)
        self.assertEqual("python3", cfg["mcpServers"]["swype"]["command"])
        self.assertEqual("mcp", cfg["mcpServers"]["swype"]["args"][-1])

    def test_mcp_pair_status_and_unpaired_guidance(self):
        with tempfile.TemporaryDirectory() as home:
            env = dict(os.environ, HOME=home)
            env.pop("SWYPE_PAIR_CODE", None)
            msgs = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "windsurf-ide"}}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "swype_pair_status", "arguments": {}}},
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "swype_ping", "arguments": {}}},
            ]
            p = subprocess.run([sys.executable, TOOL, "mcp", "--no-tunnel"],
                               input="\n".join(json.dumps(m) for m in msgs) + "\n",
                               env=env, capture_output=True, text=True, timeout=30)
            self.assertEqual(0, p.returncode, p.stderr)
            out = [json.loads(line) for line in p.stdout.splitlines() if line.strip()]
            st = json.loads(out[1]["result"]["content"][0]["text"])
            self.assertFalse(st["paired"])
            self.assertEqual("Windsurf", st["bot"])
            self.assertTrue(out[2]["result"]["isError"])
            self.assertIn("swype_pair_link", out[2]["result"]["content"][0]["text"])

    def test_mcp_escalations_roundtrip(self):
        srv = fake_relay.start()
        relay = "http://127.0.0.1:%d" % srv.server_address[1]
        tmp_home = tempfile.TemporaryDirectory()
        env = dict(os.environ, HOME=tmp_home.name, SWYPE_PAIR_CODE=CODE, SWYPE_RELAY=relay,
                   SWYPE_SESSION_SOCK=os.path.join(tempfile.gettempdir(), "swype-esc-%d.sock" % os.getpid()))
        env.pop("SWYPE_BOT_NAME", None)
        phone = subprocess.Popen([sys.executable, TOOL, "sim-phone", "--seconds", "20"], env=env,
                                 stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        try:
            phone.stdout.readline()
            time.sleep(0.3)
            msgs = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "claude-desktop"}}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "swype_escalations", "arguments": {"claim": True, "include_screen": True}}},
            ]
            p = subprocess.run([sys.executable, TOOL, "mcp", "--no-tunnel"],
                               input="\n".join(json.dumps(m) for m in msgs) + "\n",
                               env=env, capture_output=True, text=True, timeout=30)
            self.assertEqual(0, p.returncode, p.stderr)
            out = [json.loads(line) for line in p.stdout.splitlines() if line.strip()]
            self.assertFalse(out[1]["result"]["isError"], out[1])
            esc = json.loads(out[1]["result"]["content"][0]["text"])
            self.assertEqual("Claude", esc["bot"])
            self.assertIn("escalations", esc)
            self.assertIn("screen", esc)
        finally:
            phone.kill()
            srv.shutdown()

    def test_mcp_for_bot_escalation_claim_and_say(self):
        srv = fake_relay.start()
        relay = "http://127.0.0.1:%d" % srv.server_address[1]
        tmp_home = tempfile.TemporaryDirectory()
        seeded = [{"id": "esc-live-1", "task": "Draft my Sevilla trip", "source": "call", "status": "for_bot"}]
        env = dict(os.environ, HOME=tmp_home.name, SWYPE_PAIR_CODE=CODE, SWYPE_RELAY=relay,
                   SWYPE_SIM_FOR_BOT=json.dumps(seeded),
                   SWYPE_SESSION_SOCK=os.path.join(tempfile.gettempdir(), "swype-live-%d.sock" % os.getpid()))
        env.pop("SWYPE_BOT_NAME", None)
        phone = subprocess.Popen([sys.executable, TOOL, "sim-phone", "--seconds", "20"], env=env,
                                 stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        try:
            phone.stdout.readline()
            time.sleep(0.3)
            msgs = [
                {"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {"clientInfo": {"name": "draven-agent"}}},
                {"jsonrpc": "2.0", "id": 2, "method": "tools/call", "params": {"name": "swype_escalations", "arguments": {"claim": True, "include_screen": False}}},
                {"jsonrpc": "2.0", "id": 3, "method": "tools/call", "params": {"name": "swype_escalations", "arguments": {"claim": False, "include_screen": False}}},
                {"jsonrpc": "2.0", "id": 4, "method": "tools/call", "params": {"name": "swype_say", "arguments": {"text": "First chunk", "escalation_id": "esc-live-1", "seq": 0, "append": True, "done": False, "lang": "en"}}},
                {"jsonrpc": "2.0", "id": 5, "method": "tools/call", "params": {"name": "swype_say", "arguments": {"text": "Final chunk", "escalation_id": "esc-live-1", "seq": 1, "append": True, "done": True, "lang": "en"}}},
                {"jsonrpc": "2.0", "id": 6, "method": "tools/call", "params": {"name": "swype_say", "arguments": {"text": "   "}}},
            ]
            p = subprocess.run([sys.executable, TOOL, "mcp", "--no-tunnel"],
                               input="\n".join(json.dumps(m) for m in msgs) + "\n",
                               env=env, capture_output=True, text=True, timeout=30)
            self.assertEqual(0, p.returncode, p.stderr)
            out = [json.loads(line) for line in p.stdout.splitlines() if line.strip()]
            esc1 = json.loads(out[1]["result"]["content"][0]["text"])
            self.assertEqual(1, esc1["count"])
            self.assertEqual(1, esc1["claimed"])
            self.assertEqual("swype_say", esc1["answer_with"])
            self.assertEqual("esc-live-1", esc1["escalations"][0]["escalation_id"])

            esc2 = json.loads(out[2]["result"]["content"][0]["text"])
            self.assertEqual(0, esc2["count"])

            say0 = json.loads(out[3]["result"]["content"][0]["text"])
            self.assertEqual("spoken", say0["delivered"])
            self.assertEqual(0, say0["seq"])
            self.assertFalse(say0["done"])

            say1 = json.loads(out[4]["result"]["content"][0]["text"])
            self.assertEqual("spoken", say1["delivered"])
            self.assertEqual(1, say1["seq"])
            self.assertTrue(say1["done"])

            self.assertTrue(out[5]["result"]["isError"])
        finally:
            phone.kill()
            srv.shutdown()
