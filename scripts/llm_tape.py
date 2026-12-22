"""Records an OpenAI-compatible API behind the app, and plays the recording back as a local mock server.

  python scripts/llm_tape.py record tape.jsonl https://api.anthropic.com/v1 ANTHROPIC_API_KEY
  python scripts/llm_tape.py play tape.jsonl
  adb reverse tcp:8765 tcp:8765      then add http://127.0.0.1:8765/v1 in the app, with no key

The key is read from the environment and added here, so it is neither in the app nor in the tape. Played replies
come in recorded order per model; a request whose message roles differ from the recorded one is reported.
"""
import http.client, json, os, sys, threading, time, urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

mode, tape = sys.argv[1], sys.argv[2]
upstream = urllib.parse.urlsplit(sys.argv[3]) if mode == "record" else None
lock = threading.Lock()


def env(name):
    if os.environ.get(name):
        return os.environ[name]
    import winreg  # a variable set after this shell started
    return winreg.QueryValueEx(winreg.OpenKey(winreg.HKEY_CURRENT_USER, "Environment"), name)[0]


key = env(sys.argv[4]) if mode == "record" else None
entries = [json.loads(l) for l in open(tape, encoding="utf-8")] if mode == "play" else []
used = set()


def shape(request):
    return [m["role"] + ("+calls" if m.get("tool_calls") else "") for m in (request or {}).get("messages", [])]


def take(path, request):
    model = (request or {}).get("model")
    same = [i for i, e in enumerate(entries) if e["path"] == path and (e["request"] or {}).get("model") == model]
    with lock:
        i = next((i for i in same if i not in used), same[-1] if same and request is None else None)
        if i is not None:
            used.add(i)
    return None if i is None else entries[i]


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *a):
        pass

    def answer(self, status, kind, chunks):
        self.send_response(status)
        self.send_header("Content-Type", kind)
        self.send_header("Connection", "close")
        self.end_headers()
        for c in chunks:
            self.wfile.write(c)
            self.wfile.flush()

    def handle_one(self, body):
        path = self.path.split("/v1", 1)[-1]
        request = json.loads(body) if body else None
        if mode == "play":
            e = take(path, request)
            if e is None:
                print("NOT ON TAPE", path, (request or {}).get("model"), shape(request), flush=True)
                return self.answer(500, "application/json", [b'{"error":{"message":"not on tape"}}'])
            differs = shape(request) != shape(e["request"])
            print("play", e["status"], path, (request or {}).get("model"), "DIFFERS" if differs else "", flush=True)
            return self.answer(e["status"], e["type"], (l.encode() for l in e["body"].splitlines(True)))
        c = http.client.HTTPSConnection(upstream.netloc, timeout=300)
        headers = {"Authorization": "Bearer " + key, "Content-Type": "application/json"}
        if self.headers.get("anthropic-version"):
            headers["anthropic-version"] = self.headers["anthropic-version"]
        for left in (2, 1, 0):  # a dropped connection to the API is not what is being recorded
            try:
                c.request(self.command, upstream.path + path, body or None, headers)
                break
            except OSError:
                c.close()
                if not left:
                    raise
        r = c.getresponse()
        kind, seen, start = r.getheader("Content-Type", "application/json"), [], time.time()

        def chunks():
            while part := r.read1(65536):
                seen.append(part)
                yield part

        try:
            self.answer(r.status, kind, chunks())
        finally:
            text = b"".join(seen).decode()
            with lock, open(tape, "a", encoding="utf-8", newline="\n") as f:
                f.write(json.dumps({"path": path, "request": request, "status": r.status, "type": kind, "body": text}, ensure_ascii=False) + "\n")
            print("rec", r.status, path, (request or {}).get("model"), shape(request)[-3:], f"{time.time() - start:.1f}s", text[:300] if r.status != 200 else "", flush=True)

    def do_GET(self):
        self.handle_one(b"")

    def do_POST(self):
        self.handle_one(self.rfile.read(int(self.headers.get("Content-Length", 0))))


print(mode, "on 127.0.0.1:8765", flush=True)
ThreadingHTTPServer(("127.0.0.1", 8765), Handler).serve_forever()
