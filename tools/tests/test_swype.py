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
        cls.env = dict(os.environ, SWYPE_PAIR_CODE=CODE, SWYPE_RELAY=cls.relay)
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


if __name__ == "__main__":
    unittest.main()
