"""Interop run: tools/swype.py's live session and pair link against the real Kotlin RemoteLink / PairBootstrap.
Needs the Android build tools. Run: python3 tools/tests/interop_kotlin.py  (not part of the quick unit suite)."""
import hashlib, json, os, subprocess, sys, threading, time, urllib.parse

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
sys.path.insert(0, os.path.join(HERE, ".."))
sys.path.insert(0, HERE)
import fake_relay  # noqa: E402

REAL = os.environ.get("INTEROP_REAL") == "1"  # real https://ntfy.sh + free Cloudflare quick tunnel (cloudflared)
if REAL:
    relay = "https://ntfy.sh"
else:
    srv = fake_relay.start()
    relay = "http://127.0.0.1:%d" % srv.server_address[1]
code = os.urandom(16).hex()  # throwaway code, never the real pair code
os.environ.update(SWYPE_PAIR_CODE=code, SWYPE_RELAY=relay, SWYPE_BOT_NAME="Draven")
if not REAL:
    os.environ["SWYPE_DIRECT_LOCAL"] = "1"
import swype  # noqa: E402

token, link = swype.make_pair_link("Draven", relay)
pair_box = {}
threading.Thread(target=lambda: pair_box.update(code=swype.await_pairing(token, "Draven", relay, wait=120, save=False)), daemon=True).start()

host_token = os.urandom(16).hex()  # a phone-made link ("Send to your agent"): the Kotlin side hosts, Python joins
host_link = "swype://pair?t=%s&from=phone&r=%s" % (host_token, urllib.parse.quote(relay, safe=""))
join_box = {}
threading.Thread(target=lambda: join_box.update(code=swype.join_pairing(host_link, "Nova", wait=150, save=False)), daemon=True).start()
env = dict(os.environ, SWYPE_INTEROP_CODE=code, SWYPE_INTEROP_TOKEN=token, SWYPE_INTEROP_HOST_TOKEN=host_token)
gradle = subprocess.Popen([os.environ.get("GRADLE", "gradle"), "-q", "testDebugUnitTest", "--rerun", "--tests", "*RemoteTest.liveSessionInterop*", "-i"],
                          cwd=ROOT, env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
log = []
threading.Thread(target=lambda: [log.append(l.rstrip()) for l in gradle.stdout], daemon=True).start()

live = swype.Live(tunnel=REAL).start()
print("direct url offered:", bool(live.direct_url), live.direct_url.split(".")[-2:] if live.direct_url else "", flush=True)
res = {}
end = time.time() + 120
while time.time() < end:
    w = live.watch(60)
    if w.get("ok"):
        break
    time.sleep(2)
res["watch_ok"] = w.get("ok")
res["direct"] = w.get("result", {}).get("direct")
t0 = time.time()
a = live.request("act", {"action": "open", "app": "WhatsApp"}, timeout=20)
res["act_ok"], res["act_via"], res["act_ms"] = a.get("ok"), a.get("via"), int((time.time() - t0) * 1000)
ev = live.wait_events(0, 5, ["screen"])
time.sleep(1)
ev = live.wait_events(0, 0, ["screen"])
res["typing_events"] = [e.get("typing") for e in ev["events"]]
res["mirror_lines"] = live.mirror.lines
res["unwatch_ok"] = live.unwatch().get("ok")
gradle.wait(180)
res["gradle_exit"] = gradle.returncode
want = [l for l in log if "kotlin pair result" in l]
res["kotlin_pair"] = want[-1].split("kotlin pair result: ")[-1] if want else None
res["python_pair_code_sha"] = hashlib.sha256(pair_box["code"].encode()).hexdigest()[:12] if pair_box.get("code") else None
hw = [l for l in log if "kotlin host result" in l]
res["kotlin_host"] = hw[-1].split("kotlin host result: ")[-1] if hw else None
res["python_join_code_sha"] = hashlib.sha256(join_box["code"].encode()).hexdigest()[:12] if join_box.get("code") else None
res["kotlin_saw"] = [l.split("kotlin phone got ")[-1] for l in log if "kotlin phone got" in l]
print(json.dumps(res, ensure_ascii=False, indent=2))
ok = (res["watch_ok"] and res["direct"] and res["act_ok"] and res["act_via"] == "direct" and "Hola mamá" in res["typing_events"]
      and res["mirror_lines"][-1] == '[1] field "Hola mamá"' and res["gradle_exit"] == 0
      and res["kotlin_pair"] and res["python_pair_code_sha"] and res["python_pair_code_sha"] in res["kotlin_pair"]
      and res["kotlin_host"] and res["python_join_code_sha"] and res["python_join_code_sha"] in res["kotlin_host"] and "bot=nova" in res["kotlin_host"])
print("INTEROP", "PASS" if ok else "FAIL")
sys.exit(0 if ok else 1)
