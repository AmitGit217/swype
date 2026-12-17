"""Tiny in-memory stand-in for an ntfy relay (POST /topic, GET /topic/json?since=...). Test use only."""
import json, sys, threading, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

MSGS = []  # dicts: id, time, topic, message
COND = threading.Condition()


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, *a):
        pass

    def do_POST(self):
        topic = urlparse(self.path).path.strip("/")
        body = self.rfile.read(int(self.headers.get("Content-Length", 0))).decode()
        m = {"id": uuid.uuid4().hex[:12], "time": int(time.time()), "event": "message", "topic": topic, "message": body}
        with COND:
            MSGS.append(m)
            COND.notify_all()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.end_headers()
        self.wfile.write(json.dumps(m).encode())

    def do_GET(self):
        u = urlparse(self.path)
        parts = u.path.strip("/").split("/")
        if len(parts) != 2 or parts[1] != "json":
            self.send_response(404); self.end_headers(); return
        topic, since = parts[0], parse_qs(u.query).get("since", ["0"])[0]
        self.send_response(200)
        self.send_header("Content-Type", "application/x-ndjson")
        self.end_headers()
        with COND:
            ids = [m["id"] for m in MSGS]
            if since in ids:
                pos = ids.index(since) + 1
            else:
                ts = int(since) if since.isdigit() else 0
                pos = next((i for i, m in enumerate(MSGS) if m["time"] >= ts), len(MSGS))
        try:
            self.wfile.write((json.dumps({"event": "open", "topic": topic}) + "\n").encode()); self.wfile.flush()
            while True:
                with COND:
                    new = MSGS[pos:]
                    pos = len(MSGS)
                    if not new:
                        COND.wait(5)
                for m in new:
                    if m["topic"] == topic:
                        self.wfile.write((json.dumps(m) + "\n").encode())
                if new:
                    self.wfile.flush()
                else:
                    self.wfile.write((json.dumps({"event": "keepalive"}) + "\n").encode()); self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError):
            pass


def start(port=0):
    srv = ThreadingHTTPServer(("127.0.0.1", port), H)
    srv.daemon_threads = True
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


if __name__ == "__main__":
    s = start(int(sys.argv[1]) if len(sys.argv) > 1 else 0)
    print("fake relay on http://127.0.0.1:%d" % s.server_address[1], flush=True)
    threading.Event().wait()
