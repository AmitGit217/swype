"""Tests for tools/swype.py. Run: python3 -m unittest discover -s tools/tests"""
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
        p = subprocess.run([sys.executable, TOOL, "mcp"], input="".join(json.dumps(m) + "\n" for m in msgs),
                           env=self.env, capture_output=True, text=True, timeout=90)
        out = {j["id"]: j for j in map(json.loads, p.stdout.splitlines())}
        self.assertEqual({1, 2, 3, 4, 5}, set(out))
        names = {t["name"] for t in out[2]["result"]["tools"]}
        self.assertEqual({"swype_observe", "swype_run_task", "swype_task_status", "swype_stop_task", "swype_ping"}, names)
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


if __name__ == "__main__":
    unittest.main()
