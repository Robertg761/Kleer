"""Local-only deterministic response ordering for core JNI regression tests."""
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

counts = {}
lock = threading.Lock()
gates = {name: threading.Event() for name in ('catalog-old', 'catalog-new', 'manifest-old', 'manifest-new', 'preview')}
class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass
    def do_GET(self):
        path = self.path
        if path.startswith('/release/'):
            gates[path.removeprefix('/release/')].set()
            return self.reply({})
        if path == '/counts':
            with lock:
                return self.reply(dict(counts))
        with lock:
            counts[path] = count = counts.get(path, 0) + 1
        if path == '/retry/manifest.json' and count == 1:
            return self.reply({}, 503)
        if path == '/pending/manifest.json':
            gates['preview'].wait(15)
        if path == '/race/manifest.json':
            gates['manifest-old' if count == 1 else 'manifest-new'].wait(15)
            if count == 1:
                return self.reply({}, 503)
        if path.endswith('/manifest.json'):
            return self.reply({'id':'org.kleer.retry','version':'1.0.0','name':'Retry','types':['movie'], 'resources':['catalog'], 'catalogs':[{'id':'slow','type':'movie','name':'Slow'},{'id':'healthy','type':'movie','name':'Healthy'}]})
        if path == '/catalog/movie/slow.json' and count <= 2:
            gates['catalog-old' if count == 1 else 'catalog-new'].wait(15)
            if count == 1:
                return self.reply({}, 503)
        if '/catalog/movie/' in path:
            return self.reply({'metas':[{'id':'tt1234567' if 'slow' in path else 'tt7654321','type':'movie','name':'New response' if 'slow' in path else 'Healthy'}]})
        self.reply({}, 404)
    def reply(self, body, status=200):
        data=json.dumps(body).encode()
        self.send_response(status)
        self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(data)))
        self.end_headers()
        self.wfile.write(data)
server=ThreadingHTTPServer(('127.0.0.1',0),Handler)
print(f'http://127.0.0.1:{server.server_port}',flush=True)
server.serve_forever()
